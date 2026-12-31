package cn.zhangheng.livemonitor.core

/**
 * 直播流的规格：分辨率 / 帧率 / 视频编码 / 音频编码 / 采样率 / 声道 / 码率。
 * 录制侧由 FLV 标签头解析（不解码），播放侧由 ExoPlayer 的 Format + 帧回调统计。
 */
data class StreamSpec(
    val width: Int = 0,
    val height: Int = 0,
    val fps: Int = 0,
    val videoCodec: String = "",
    val audioCodec: String = "",
    val sampleRate: Int = 0,
    val channels: Int = 0,
    val kbps: Int = 0
) {

    val isEmpty: Boolean
        get() = width <= 0 && fps <= 0 && videoCodec.isBlank() && kbps <= 0

    /** 一行给界面看：「1280x720 · 30fps · H.264 High · 2560 kbps · AAC 44.1kHz 立体声」 */
    fun text(): String = buildList {
        if (width > 0 && height > 0) add("${width}x$height")
        if (fps > 0) add("${fps}fps")
        if (videoCodec.isNotBlank()) add(videoCodec)
        // 单位与 PC 端 FlvStreamRecorder.getBitrate 一致：kbps（1024 进制），显示成「6120 kbps」
        if (kbps > 0) add("$kbps kbps")
        if (audioCodec.isNotBlank()) {
            val sr = if (sampleRate > 0) " %.1fkHz".format(sampleRate / 1000.0) else ""
            val ch = when (channels) {
                1 -> " 单声道"
                2 -> " 立体声"
                else -> ""
            }
            add("$audioCodec$sr$ch")
        }
    }.joinToString(" · ")
}

/** H.264 的 SPS 解析：只取宽高和 profile/level，够界面显示即可 */
object AvcSps {

    data class Info(val width: Int, val height: Int, val profile: Int)

    fun profileName(profile: Int, constraint: Int): String = when (profile) {
        66 -> if (constraint and 0x40 != 0) "Constrained Baseline" else "Baseline"
        77 -> "Main"
        88 -> "Extended"
        100 -> if (constraint and 0x0c != 0) "Constrained High" else "High"
        110 -> "High 10"
        122 -> "High 4:2:2"
        244 -> "High 4:4:4"
        else -> "Profile$profile"
    }

    fun parse(sps: ByteArray): Info? {
        // SPS 可能带 Annex-B 起始码，也可能直接是 NAL（AVCDecoderConfigurationRecord 里就不带起始码）；
        // 真正编码参数在 NAL 头（0x67）之后，少跳这一字节会把 0x67 当 profile_idc，宽高全错。
        var start = 0
        if (sps.size > 4 && sps[0].toInt() == 0 && sps[1].toInt() == 0 &&
            sps[2].toInt() == 0 && sps[3].toInt() == 1
        ) {
            start = 4
        } else if (sps.size > 3 && sps[0].toInt() == 0 && sps[1].toInt() == 0 && sps[2].toInt() == 1) {
            start = 3
        }
        if (start < sps.size && (sps[start].toInt() and 0x1f) == 7) start++
        if (sps.size - start < 8) return null
        // 去掉防竞争字节 00 00 03
        val rbsp = ByteArray(sps.size - start)
        var n = 0
        var zeros = 0
        for (i in start until sps.size) {
            val v = sps[i].toInt() and 0xff
            if (zeros >= 2 && v == 0x03) {
                zeros = 0
                continue
            }
            rbsp[n++] = sps[i]
            zeros = if (v == 0) zeros + 1 else 0
        }
        val r = Bits(rbsp, n)
        return runCatching {
            val profile = r.u(8)
            val constraint = r.u(8)
            r.u(8) // level_idc
            r.ue() // seq_parameter_set_id
            var chroma = 1
            if (profile in intArrayOf(100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135)) {
                chroma = r.ue()
                if (chroma == 3) r.u(1)
                r.ue() // bit_depth_luma_minus8
                r.ue() // bit_depth_chroma_minus8
                r.u(1) // qpprime_y_zero_transform_bypass_flag
                if (r.u(1) == 1) {
                    val lists = if (chroma != 3) 8 else 12
                    for (i in 0 until lists) {
                        if (r.u(1) == 1) skipScalingList(r, if (i < 6) 16 else 64)
                    }
                }
            }
            r.ue() // log2_max_frame_num_minus4
            val pocType = r.ue()
            if (pocType == 0) {
                r.ue()
            } else if (pocType == 1) {
                r.u(1)
                r.se()
                r.se()
                val cycle = r.ue()
                for (i in 0 until cycle) r.se()
            }
            r.ue() // max_num_ref_frames
            r.u(1) // gaps_in_frame_num_value_allowed_flag
            val wMbs = r.ue() + 1
            val hMap = r.ue() + 1
            val frameMbsOnly = r.u(1)
            if (frameMbsOnly == 0) r.u(1)
            r.u(1) // direct_8x8_inference_flag
            var cropL = 0
            var cropR = 0
            var cropT = 0
            var cropB = 0
            if (r.u(1) == 1) {
                cropL = r.ue()
                cropR = r.ue()
                cropT = r.ue()
                cropB = r.ue()
            }
            val cropX = if (chroma == 1 || chroma == 2) 2 else 1
            val cropY = (if (chroma == 1) 2 else 1) * (2 - frameMbsOnly)
            val width = wMbs * 16 - (cropL + cropR) * cropX
            val height = (2 - frameMbsOnly) * hMap * 16 - (cropT + cropB) * cropY
            if (width <= 0 || height <= 0) null else Info(width, height, profile)
        }.getOrNull()
    }

    private fun skipScalingList(r: Bits, size: Int) {
        var last = 8
        var next = 8
        for (i in 0 until size) {
            if (next != 0) next = (last + r.se() + 256) % 256
            if (next != 0) last = next
        }
    }

    /** 指数哥伦布读位器 */
    private class Bits(private val b: ByteArray, private val len: Int) {
        private var pos = 0

        fun u(n: Int): Int {
            var v = 0
            for (i in 0 until n) {
                val byteIdx = pos shr 3
                if (byteIdx >= len) return v
                val bit = (b[byteIdx].toInt() shr (7 - (pos and 7))) and 1
                v = (v shl 1) or bit
                pos++
            }
            return v
        }

        fun ue(): Int {
            var zeros = 0
            while (pos < len * 8 && u(1) == 0) zeros++
            if (zeros == 0) return 0
            return (1 shl zeros) - 1 + u(zeros)
        }

        fun se(): Int {
            val v = ue()
            return if (v and 1 == 1) (v + 1) / 2 else -(v / 2)
        }
    }
}

/** AAC 的 AudioSpecificConfig：采样率索引 + 声道配置 */
object AacConfig {

    private val rates = intArrayOf(
        96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350
    )

    fun sampleRate(index: Int): Int = rates.getOrElse(index) { 0 }
}
