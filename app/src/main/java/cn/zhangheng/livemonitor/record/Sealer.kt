package cn.zhangheng.livemonitor.record

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import cn.zhangheng.livemonitor.core.quietly
import java.io.File
import java.nio.ByteBuffer

/**
 * flv -> mp4 转封装（不重编码）。用系统 MediaExtractor/MediaMuxer，
 * 不引入 ffmpeg，包体小、无 GPL 问题。
 *
 * 只对"完整段"做封片；转完删掉 flv 省空间，失败则保留 flv 不丢内容。
 */
object Sealer {

    fun seal(src: File, dst: File): Boolean {
        // 先走自己的 flv 解析：Android 17 已经没有能打开 flv 的系统 extractor 了
        val err = FlvSealer.seal(src, dst)
        if (err == null) return true
        cn.zhangheng.livemonitor.core.AppState.log("自解析封片失败（$err），改用系统解封装再试")
        return sealByExtractor(src, dst)
    }

    private fun sealByExtractor(src: File, dst: File): Boolean {
        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        try {
            extractor.setDataSource(src.absolutePath)

            var vIdx = -1
            var aIdx = -1
            var vFormat: MediaFormat? = null
            var aFormat: MediaFormat? = null

            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/") && vIdx < 0) {
                    vIdx = i
                    vFormat = f
                } else if (mime.startsWith("audio/") && aIdx < 0) {
                    aIdx = i
                    aFormat = f
                }
            }

            val vf = vFormat ?: return false
            if (vIdx < 0) return false

            dst.parentFile?.mkdirs()
            if (dst.exists()) dst.delete()

            muxer = MediaMuxer(dst.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val vOut = muxer.addTrack(vf)
            val af = aFormat
            val aOut = if (aIdx >= 0 && af != null) muxer.addTrack(af) else -1
            muxer.start()

            extractor.selectTrack(vIdx)
            copyTrack(extractor, muxer, vf, vOut)

            if (aOut >= 0 && af != null) {
                extractor.unselectTrack(vIdx)
                extractor.selectTrack(aIdx)
                copyTrack(extractor, muxer, af, aOut)
            }

            muxer.stop()
            return true
        } catch (t: Throwable) {
            quietly { if (dst.exists()) dst.delete() }
            // 失败原因一定要落日志：Android 17 上 MediaExtractor/MediaMuxer 比旧版严格，
            // 只写「封片失败」根本查不出是 flv 截断还是 addTrack 缺 csd
            cn.zhangheng.livemonitor.core.AppState.log(
                "封片异常 ${src.name}: ${t.javaClass.simpleName}: ${t.message}"
            )
            return false
        } finally {
            quietly { muxer?.release() }
            quietly { extractor.release() }
        }
    }

    private fun copyTrack(
        extractor: MediaExtractor,
        muxer: MediaMuxer,
        format: MediaFormat,
        outTrack: Int
    ) {
        var cap = if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
            format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE)
        } else {
            0
        }
        if (cap < 4 * 1024 * 1024) cap = 4 * 1024 * 1024

        val buf = ByteBuffer.allocateDirect(cap)
        val info = MediaCodec.BufferInfo()

        while (true) {
            buf.clear()
            val size = extractor.readSampleData(buf, 0)
            if (size < 0) break
            info.offset = 0
            info.size = size
            info.presentationTimeUs = extractor.sampleTime
            info.flags =
                if (extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) {
                    MediaCodec.BUFFER_FLAG_KEY_FRAME
                } else {
                    0
                }
            muxer.writeSampleData(outTrack, buf, info)
            if (!extractor.advance()) break
        }
    }
}
