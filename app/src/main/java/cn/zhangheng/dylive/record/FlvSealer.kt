package cn.zhangheng.dylive.record

import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import cn.zhangheng.dylive.core.AacConfig
import cn.zhangheng.dylive.core.AvcSps
import cn.zhangheng.dylive.core.quietly
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer

/**
 * 自己拆 flv 直接写 mp4（不经过系统 MediaExtractor）。
 *
 * 为什么不用系统那套：Android 17（Redmi K70 Ultra / API 37）上
 * `MediaExtractor.setDataSource(flv)` 直接抛 `IOException: Failed to instantiate extractor`
 * —— 系统里已经没有能打开 flv 的 extractor 了。而我们的 flv 是按标准自己写的，结构固定，
 * 直接读 tag 喂 MediaMuxer 反而更稳，也顺带避开 csd/索引这些老坑。
 *
 * 只做转封装：视频按 AVCC（4 字节长度前缀）原样搬，音频 AAC raw 原样搬，不重编码。
 * 返回 null 表示成功，否则返回失败原因（给日志看）。
 */
object FlvSealer {

    private class Probe(
        val sps: ByteArray,
        val pps: ByteArray,
        val width: Int,
        val height: Int,
        val audioConfig: ByteArray?,
        val sampleRate: Int,
        val channels: Int
    )

    fun seal(src: File, dst: File): String? {
        val p = try {
            probe(src) ?: return "没找到 AVC 配置（可能不是 H.264 流）"
        } catch (t: Throwable) {
            return "读头失败 ${t.javaClass.simpleName}: ${t.message}"
        }
        if (p.width <= 0 || p.height <= 0) return "SPS 里拿不到宽高"

        dst.parentFile?.mkdirs()
        if (dst.exists()) dst.delete()

        val muxer = try {
            MediaMuxer(dst.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        } catch (t: Throwable) {
            return "建 muxer 失败 ${t.javaClass.simpleName}: ${t.message}"
        }

        try {
            val vFmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, p.width, p.height)
            vFmt.setByteBuffer("csd-0", ByteBuffer.wrap(withStartCode(p.sps)))
            vFmt.setByteBuffer("csd-1", ByteBuffer.wrap(withStartCode(p.pps)))
            val vTrack = muxer.addTrack(vFmt)

            var aTrack = -1
            val asc = p.audioConfig
            if (asc != null && p.sampleRate > 0 && p.channels in 1..8) {
                val aFmt = MediaFormat.createAudioFormat(
                    MediaFormat.MIMETYPE_AUDIO_AAC, p.sampleRate, p.channels
                )
                aFmt.setByteBuffer("csd-0", ByteBuffer.wrap(asc))
                aTrack = muxer.addTrack(aFmt)
            }

            muxer.start()
            copySamples(src, muxer, vTrack, aTrack)
            muxer.stop()
            return null
        } catch (t: Throwable) {
            quietlyDelete(dst)
            return "写样本失败 ${t.javaClass.simpleName}: ${t.message}"
        } finally {
            quietly { muxer.release() }
        }
    }

    // ------------------------------------------------------------------ 第一遍：找配置

    private fun probe(src: File): Probe? {
        var sps: ByteArray? = null
        var pps: ByteArray? = null
        var width = 0
        var height = 0
        var asc: ByteArray? = null
        var rate = 0
        var channels = 0

        DataInputStream(BufferedInputStream(FileInputStream(src), 1 shl 16)).use { ins ->
            skipHeader(ins)
            while (true) {
                val type = ins.read()
                if (type < 0) break
                val size = readU24(ins)
                readTimestamp(ins)
                skipFully(ins, 3) // streamId

                if (type == 9 && size >= 5) {
                    val head = ins.read()
                    val avcType = ins.read()
                    skipFully(ins, 3) // composition time
                    val rest = size - 5
                    if ((head and 0x0f) == 7 && avcType == 0 && rest > 8) {
                        val rec = ByteArray(rest)
                        ins.readFully(rec)
                        val pair = parseAvcConfig(rec)
                        if (pair != null) {
                            sps = pair.first
                            pps = pair.second
                            val info = AvcSps.parse(pair.first)
                            if (info != null) {
                                width = info.width
                                height = info.height
                            }
                        }
                    } else {
                        skipFully(ins, rest)
                    }
                } else if (type == 8 && size >= 2) {
                    val b0 = ins.read()
                    val b1 = ins.read()
                    val rest = size - 2
                    val fmt = (b0 shr 4) and 0x0f
                    if (fmt == 10 && rest >= 2 && (b1 and 0xff) == 0) {
                        val a = ByteArray(rest)
                        ins.readFully(a)
                        asc = a
                        val rateIndex = ((a[0].toInt() and 0x07) shl 1) or ((a[1].toInt() and 0x80) shr 7)
                        rate = AacConfig.sampleRate(rateIndex)
                        channels = (a[1].toInt() shr 3) and 0x0f
                    } else {
                        skipFully(ins, rest)
                    }
                } else {
                    skipFully(ins, size)
                }
                skipFully(ins, 4) // PreviousTagSize

                if (sps != null && pps != null && asc != null) break
            }
        }

        val s = sps ?: return null
        val p = pps ?: return null
        return Probe(s, p, width, height, asc, rate, channels)
    }

    // ------------------------------------------------------------------ 第二遍：搬样本

    private fun copySamples(src: File, muxer: MediaMuxer, vTrack: Int, aTrack: Int) {
        val info = MediaCodec.BufferInfo()
        var buf = ByteBuffer.allocateDirect(1 shl 20)
        var shared = ByteArray(1 shl 16)

        DataInputStream(BufferedInputStream(FileInputStream(src), 1 shl 16)).use { ins ->
            skipHeader(ins)
            while (true) {
                val type = ins.read()
                if (type < 0) break
                val size = readU24(ins)
                val ts = readTimestamp(ins)
                skipFully(ins, 3)

                if (type == 9 && size > 5) {
                    val head = ins.read()
                    val avcType = ins.read()
                    val c0 = ins.read()
                    val c1 = ins.read()
                    val c2 = ins.read()
                    val rest = size - 5
                    if ((head and 0x0f) == 7 && avcType == 1 && rest > 0) {
                        if (rest > shared.size) shared = ByteArray(rest)
                        ins.readFully(shared, 0, rest)
                        if (rest > buf.capacity()) buf = ByteBuffer.allocateDirect(rest)
                        buf.clear()
                        buf.put(shared, 0, rest)
                        buf.flip()

                        val ctsRaw = ((c0 and 0xff) shl 16) or ((c1 and 0xff) shl 8) or (c2 and 0xff)
                        val cts = if (ctsRaw and 0x800000 != 0) ctsRaw - 0x1000000 else ctsRaw
                        val key = ((head shr 4) and 0x0f) == 1
                        info.set(
                            0, rest, (ts + cts) * 1000L,
                            if (key) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                        )
                        muxer.writeSampleData(vTrack, buf, info)
                    } else {
                        skipFully(ins, rest)
                    }
                } else if (type == 8 && size > 2 && aTrack >= 0) {
                    val b0 = ins.read()
                    val b1 = ins.read()
                    val rest = size - 2
                    if (((b0 shr 4) and 0x0f) == 10 && (b1 and 0xff) == 1 && rest > 0) {
                        if (rest > shared.size) shared = ByteArray(rest)
                        ins.readFully(shared, 0, rest)
                        if (rest > buf.capacity()) buf = ByteBuffer.allocateDirect(rest)
                        buf.clear()
                        buf.put(shared, 0, rest)
                        buf.flip()
                        info.set(0, rest, ts * 1000L, 0)
                        muxer.writeSampleData(aTrack, buf, info)
                    } else {
                        skipFully(ins, rest)
                    }
                } else {
                    skipFully(ins, size)
                }
                skipFully(ins, 4)
            }
        }
    }

    // ------------------------------------------------------------------ 小工具

    private fun skipHeader(ins: DataInputStream) {
        val head = ByteArray(9)
        ins.readFully(head)
        if (head[0] != 'F'.code.toByte() || head[1] != 'L'.code.toByte() || head[2] != 'V'.code.toByte()) {
            throw IllegalStateException("不是 flv 文件")
        }
        val offset = ((head[5].toInt() and 0xff) shl 24) or
            ((head[6].toInt() and 0xff) shl 16) or
            ((head[7].toInt() and 0xff) shl 8) or
            (head[8].toInt() and 0xff)
        skipFully(ins, ((offset - 9).coerceAtLeast(0) + 4).toLong())
    }

    private fun readU24(ins: DataInputStream): Int {
        val a = ins.read()
        val b = ins.read()
        val c = ins.read()
        if (a < 0 || b < 0 || c < 0) return -1
        return (a shl 16) or (b shl 8) or c
    }

    private fun readTimestamp(ins: DataInputStream): Long {
        val low = readU24(ins).toLong().coerceAtLeast(0)
        val high = ins.read()
        return low or ((if (high < 0) 0L else high.toLong()) shl 24)
    }

    private fun skipFully(ins: DataInputStream, n: Int) {
        var left = n
        while (left > 0) {
            val skipped = ins.skipBytes(left)
            if (skipped <= 0) {
                if (ins.read() < 0) return
                left--
            } else {
                left -= skipped
            }
        }
    }

    private fun skipFully(ins: DataInputStream, n: Long) = skipFully(ins, n.toInt())

    /** AVCDecoderConfigurationRecord → (SPS, PPS)，都不带起始码 */
    private fun parseAvcConfig(rec: ByteArray): Pair<ByteArray, ByteArray>? {
        if (rec.size < 8) return null
        val numSps = rec[5].toInt() and 0x1f
        if (numSps <= 0) return null
        var p = 6
        val spsLen = ((rec[p].toInt() and 0xff) shl 8) or (rec[p + 1].toInt() and 0xff)
        p += 2
        if (spsLen <= 0 || p + spsLen > rec.size) return null
        val sps = rec.copyOfRange(p, p + spsLen)
        p += spsLen
        if (p >= rec.size) return null
        val numPps = rec[p].toInt() and 0xff
        p += 1
        if (numPps <= 0 || p + 2 > rec.size) return null
        val ppsLen = ((rec[p].toInt() and 0xff) shl 8) or (rec[p + 1].toInt() and 0xff)
        p += 2
        if (ppsLen <= 0 || p + ppsLen > rec.size) return null
        val pps = rec.copyOfRange(p, p + ppsLen)
        return sps to pps
    }

    private fun withStartCode(nal: ByteArray): ByteArray {
        val out = ByteArray(nal.size + 4)
        out[3] = 1
        nal.copyInto(out, 4)
        return out
    }

    private fun quietlyDelete(f: File) {
        quietly { if (f.exists()) f.delete() }
    }
}
