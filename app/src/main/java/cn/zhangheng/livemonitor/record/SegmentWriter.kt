package cn.zhangheng.livemonitor.record

import cn.zhangheng.livemonitor.core.quietly
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream

/** 单段落盘：直接写 flv 原始字节，不解码，CPU 占用接近 0。 */
class SegmentWriter(file: File) : Closeable {

    private val out = BufferedOutputStream(FileOutputStream(file, false), 512 * 1024)
    private val startAt = System.currentTimeMillis()

    var bytes = 0L
        private set

    fun write(buf: ByteArray, len: Int) {
        out.write(buf, 0, len)
        bytes += len
    }

    val elapsedMs: Long get() = System.currentTimeMillis() - startAt

    override fun close() {
        quietly { out.flush() }
        quietly { out.close() }
    }
}
