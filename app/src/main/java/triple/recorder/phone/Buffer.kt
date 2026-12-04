package triple.recorder.phone

import java.util.concurrent.ArrayBlockingQueue

/**
 * One sensor's samples on their way from the sensor thread (the only producer) to the writer
 * thread (the only consumer).
 *
 * Why this shape: the phone's accelerometer and gyroscope have no hardware FIFO, so the sensor
 * callback must return at once or Android drops events on the way to the app. put() only copies a
 * timestamp and a few floats into preallocated chunks and publishes them with one volatile write:
 * no lock, no allocation per event, no I/O. A full chunk links a fresh one (a chunk the writer has
 * finished with when there is one), so the buffer grows instead of losing samples while storage is
 * slow for a moment.
 */
class SampleBuffer(val width: Int, private val chunkSize: Int = 4096) {
    init {
        require(width in 1..16) { "width $width" }
        require(chunkSize >= 2) { "chunkSize $chunkSize" }
    }

    /** What the writer does with each sample: [v] holds [width] values from [off]. Do not keep [v]. */
    fun interface Sink { fun accept(tNs: Long, v: FloatArray, off: Int) }

    private class Chunk(width: Int, size: Int) {
        val t = LongArray(size)
        val v = FloatArray(size * width)
        /** Entries published by the producer (only the producer writes it). */
        @Volatile var count = 0
        /** The chunk after this one, linked by the producer when this one is full. */
        @Volatile var next: Chunk? = null
    }

    /** Chunks the writer is done with, handed back to the producer (no allocation in steady state). */
    private val spare = ArrayBlockingQueue<Chunk>(4)

    //producer side (sensor thread only)
    private var tail = Chunk(width, chunkSize)
    //consumer side (writer thread only)
    private var head = tail
    private var readIdx = 0

    /** No more samples are taken (set on the producer's thread once its listener is gone). */
    @Volatile var closed = false; private set
    /** Samples offered after close() and refused (stays 0 when the stop was clean). */
    @Volatile var lateDrops = 0L; private set
    /** Samples taken in so far (producer). */
    @Volatile var added = 0L; private set
    /** Samples handed to the writer so far (consumer). */
    @Volatile var taken = 0L; private set
    /** Samples waiting for the writer. */
    val pending: Long get() = (added - taken).coerceAtLeast(0)

    /** Producer: copy one sample. Values past [n] (or past the array) become NaN. False after close(). */
    fun put(tNs: Long, values: FloatArray, n: Int): Boolean {
        if (closed) { lateDrops++; return false }
        var c = tail
        var i = c.count
        if (i == chunkSize) {
            val fresh = spare.poll() ?: Chunk(width, chunkSize)
            fresh.count = 0
            fresh.next = null
            c.next = fresh          //published after its reset: the writer sees an empty chunk
            tail = fresh
            c = fresh
            i = 0
        }
        c.t[i] = tNs
        val base = i * width
        var m = if (n < width) n else width
        if (m > values.size) m = values.size
        if (m < 0) m = 0
        for (k in 0 until m) c.v[base + k] = values[k]
        for (k in m until width) c.v[base + k] = Float.NaN
        c.count = i + 1             //the volatile write that hands the sample to the writer
        added++
        return true
    }

    /** Consumer: hand every published sample to [sink], oldest first. Returns how many were handed over. */
    fun drain(sink: Sink): Int {
        var n = 0
        while (true) {
            val c = head
            val cnt = c.count
            if (readIdx < cnt) {
                while (readIdx < cnt) {
                    sink.accept(c.t[readIdx], c.v, readIdx * width)
                    readIdx++
                    n++
                }
                continue
            }
            if (readIdx < chunkSize) break           //waiting for the producer
            val nx = c.next ?: break                 //full, the next one is not linked yet
            head = nx
            readIdx = 0
            spare.offer(c)                           //the producer no longer touches it
        }
        if (n > 0) taken += n
        return n
    }

    /** No more samples. Call it on the producer's thread (or once the producer is surely gone). */
    fun close() { closed = true }
}
