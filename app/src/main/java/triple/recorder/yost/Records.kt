package triple.recorder.yost

import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The records downloaded from one sensor, [size] bytes each, the 64-bit microsecond timestamp
 * first. Kept in memory for short tests, or in a spool file so an hour-long recording of many
 * sensors never has to fit in the phone's memory.
 */
interface Records : Closeable {
    val count: Int
    fun ts(i: Int): Long
    /** Calls f(buffer, offset) for each record from first to last (inclusive); the buffer is little-endian. */
    fun scan(first: Int, last: Int, f: (ByteBuffer, Int) -> Unit)
    override fun close() {}
}

class MemRecords(private val data: ByteArray, private val size: Int) : Records {
    override val count: Int = if (size <= 0) 0 else data.size / size
    override fun ts(i: Int): Long = Tss3.readU64(data, i * size)
    override fun scan(first: Int, last: Int, f: (ByteBuffer, Int) -> Unit) {
        val bb = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        for (i in first..last) f(bb, i * size)
    }
    companion object { val EMPTY = MemRecords(ByteArray(0), 1) }
}

class FileRecords(val file: File, private val size: Int) : Records {
    private val raf = RandomAccessFile(file, "r")
    override val count: Int = (raf.length() / size).toInt()
    private val one = ByteArray(8)

    @Synchronized override fun ts(i: Int): Long {
        raf.seek(i.toLong() * size)
        raf.readFully(one)
        return Tss3.readU64(one)
    }

    @Synchronized override fun scan(first: Int, last: Int, f: (ByteBuffer, Int) -> Unit) {
        if (last < first) return
        val per = maxOf(1, 65536 / size)
        val buf = ByteArray(per * size)
        val bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN)
        raf.seek(first.toLong() * size)
        var i = first
        while (i <= last) {
            val n = minOf(per, last - i + 1)
            raf.readFully(buf, 0, n * size)
            for (k in 0 until n) f(bb, k * size)
            i += n
        }
    }

    @Synchronized override fun close() { try { raf.close() } catch (_: Exception) {} }
}
