package cn.zhangheng.livemonitor.core

/**
 * FLV 增量探测器：录制时把写进文件的原始字节顺手喂进来，
 * 读出「分辨率 / 视频编码 / 音频编码 / 采样率 / 声道 / 实测帧率」，全程不解码、CPU 可忽略。
 *
 * 只关心三样东西：
 * 1. 头部 9 字节 + 第一个 PreviousTagSize；
 * 2. 视频 tag 里的 AVC sequence header（SPS 里就有宽高）；
 * 3. 每个视频 tag 的时间戳（数一下最近一秒有几个，就是实测帧率）。
 */
class FlvProbe {

    private var buf = ByteArray(64 * 1024)
    private var size = 0
    private var headerDone = false
    private var broken = false

    private val frameTimes = ArrayDeque<Long>()

    var width = 0
        private set
    var height = 0
        private set
    var videoCodec = ""
        private set
    var audioCodec = ""
        private set
    var sampleRate = 0
        private set
    var channels = 0
        private set

    fun feed(src: ByteArray, len: Int) {
        if (broken || len <= 0) return
        if (size + len > buf.size) {
            val next = ByteArray(maxOf(buf.size * 2, size + len))
            buf.copyInto(next, 0, 0, size)
            buf = next
        }
        src.copyInto(buf, size, 0, len)
        size += len
        runCatching { parse() }.onFailure { broken = true }
    }

    /** 实测帧率：最近 200 帧的时间戳跨度，样本不足就先不给 */
    fun fps(): Int {
        if (frameTimes.size < 12) return 0
        val span = frameTimes.last() - frameTimes.first()
        if (span < 800) return 0
        return Math.round((frameTimes.size - 1) * 1000.0 / span).toInt()
    }

    fun snapshot(kbps: Int): StreamSpec = StreamSpec(
        width = width,
        height = height,
        fps = fps(),
        videoCodec = videoCodec,
        audioCodec = audioCodec,
        sampleRate = sampleRate,
        channels = channels,
        kbps = kbps
    )

    // ------------------------------------------------------------------ 解析

    private fun parse() {
        if (!headerDone) {
            if (size < 9) return
            if (buf[0] != 'F'.code.toByte() || buf[1] != 'L'.code.toByte() || buf[2] != 'V'.code.toByte()) {
                broken = true
                return
            }
            val offset = u32(5)
            if (offset < 9 || offset > 4096 || size < offset + 4) return
            drop(offset + 4)
            headerDone = true
        }

        while (size >= 11) {
            val type = buf[0].toInt() and 0xff
            val dataSize = u24(1)
            val ts = u24(4).toLong() or ((buf[7].toLong() and 0xff) shl 24)
            if (dataSize < 0 || dataSize > 3 * 1024 * 1024) {
                broken = true
                return
            }
            val total = 11 + dataSize + 4
            if (size < total) return

            when (type) {
                9 -> onVideo(ts, dataSize)
                8 -> onAudio(dataSize)
            }
            drop(total)
        }
    }

    private fun onVideo(ts: Long, dataSize: Int) {
        if (dataSize < 5) return
        val head = buf[11].toInt() and 0xff
        val frameType = head shr 4
        val codecId = head and 0x0f
        if (frameType == 5) return // 视频信息/命令帧
        // 抖音 flv 用 7（AVC）；12 是增强型 flv 的 HEVC，宽高以后再从播放器侧拿
        if (codecId == 12) {
            videoCodec = "H.265"
        } else if (codecId == 7) {
            if (dataSize >= 11 && (buf[12].toInt() and 0xff) == 0) parseAvcConfig(dataSize)
            addFrame(ts)
        }
    }

    private fun parseAvcConfig(dataSize: Int) {
        // data: [frameType|codecId(1)][AVCPacketType(1)][composition(3)][AVCDecoderConfigurationRecord…]
        val off = 11 + 5
        val end = 11 + dataSize
        if (off + 6 > end) return
        val profile = buf[off + 1].toInt() and 0xff
        val constraint = buf[off + 2].toInt() and 0xff
        val numSps = buf[off + 5].toInt() and 0x1f
        if (videoCodec.isBlank()) videoCodec = "H.264 " + AvcSps.profileName(profile, constraint)
        if (numSps <= 0) return
        var p = off + 6
        if (p + 2 > end) return
        val spsLen = ((buf[p].toInt() and 0xff) shl 8) or (buf[p + 1].toInt() and 0xff)
        p += 2
        if (spsLen < 4 || p + spsLen > end) return
        val sps = buf.copyOfRange(p, p + spsLen)
        val info = AvcSps.parse(sps) ?: return
        width = info.width
        height = info.height
        videoCodec = "H.264 " + AvcSps.profileName(info.profile, constraint)
    }

    private fun onAudio(dataSize: Int) {
        if (dataSize < 2) return
        val soundFormat = (buf[11].toInt() shr 4) and 0x0f
        if (soundFormat != 10) return // 只认 AAC
        audioCodec = "AAC"
        if (dataSize < 4 || (buf[12].toInt() and 0xff) != 0) return
        val b0 = buf[13].toInt() and 0xff
        val b1 = buf[14].toInt() and 0xff
        val rateIndex = ((b0 and 0x07) shl 1) or ((b1 and 0x80) shr 7)
        channels = (b1 shr 3) and 0x0f
        sampleRate = AacConfig.sampleRate(rateIndex)
    }

    private fun addFrame(ts: Long) {
        frameTimes.addLast(ts)
        while (frameTimes.size > 200) frameTimes.removeFirst()
    }

    private fun drop(n: Int) {
        if (n >= size) {
            size = 0
            return
        }
        buf.copyInto(buf, 0, n, size)
        size -= n
    }

    private fun u24(off: Int): Int =
        ((buf[off].toInt() and 0xff) shl 16) or
            ((buf[off + 1].toInt() and 0xff) shl 8) or
            (buf[off + 2].toInt() and 0xff)

    private fun u32(off: Int): Int =
        ((buf[off].toInt() and 0xff) shl 24) or
            ((buf[off + 1].toInt() and 0xff) shl 16) or
            ((buf[off + 2].toInt() and 0xff) shl 8) or
            (buf[off + 3].toInt() and 0xff)
}
