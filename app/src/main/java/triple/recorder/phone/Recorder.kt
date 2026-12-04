package triple.recorder.phone

import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStreamWriter
import java.io.Writer

/** One stream of a recording: the sensor thread puts samples in, the writer thread writes its file. */
class RecStream(val spec: StreamSpec, val file: File, chunkSize: Int) {
    val buffer = SampleBuffer(spec.width, chunkSize)

    //producer-side counters for the screen and the Hub (written by the sensor thread only)
    @Volatile var count = 0L; private set
    @Volatile var firstNs = 0L; private set
    @Volatile var lastNs = 0L; private set

    /** Producer: one sample with its timestamp on the elapsedRealtimeNanos clock. False after close. */
    fun put(tNs: Long, values: FloatArray, n: Int): Boolean {
        if (!buffer.put(tNs, values, n)) return false
        if (count == 0L) firstNs = tNs
        lastNs = tNs
        count++                      //written last: a reader that sees count > 0 sees firstNs too
        return true
    }

    /** Mean rate so far (Hz), 0 before two samples. */
    fun rateNow(): Double {
        val n = count
        if (n < 2) return 0.0
        val span = lastNs - firstNs
        return if (span > 0) (n - 1) * 1e9 / span else 0.0
    }

    //writer side (writer thread only, read by others after it ended)
    internal val stats = IntervalStats()
    internal val fmt = RowFormatter(spec)
    internal val line = Line()
    internal var out: Writer? = null
    @Volatile var rows = 0L; internal set
    @Volatile var error: String? = null; internal set
}

/** What one stream gave after the writer ended. */
class StreamResult(
    val spec: StreamSpec,
    val quality: StreamQuality,
    /** Rows in the file. */
    val rows: Long,
    /** Why the file is incomplete, or null. */
    val error: String?,
    /** Samples refused after the stop (a late event, 0 when the stop was clean). */
    val lateDrops: Long,
    /** Samples still in memory that never reached the file (writer died or stalled). */
    val unwritten: Long,
) {
    /**
     * Android's own sensor fusion (orientation), not a measurement: measured on the Galaxy A26 it
     * runs near 125 Hz and now and then skips one update (16 ms instead of 8). Those skips are
     * reported, but they are not lost measurements: the raw accelerometer and gyroscope are complete.
     */
    val derived: Boolean get() = spec.stream.key == "orientation"

    /** Every sample this sensor delivered is in the file, at the expected spacing (fusion output: every one delivered). */
    val lossless: Boolean
        get() = error == null && quality.samples > 0 && (derived || quality.gaps == 0L) &&
            unwritten == 0L && lateDrops == 0L && rows == quality.samples
}

/**
 * The phone's recording core without Android: one buffer per stream, filled by the sensor thread,
 * and one writer thread that formats the rows into <dir>/<stream>.csv through 64 KB buffered
 * writers, keeps the timing statistics, and flushes about once a second (so an app killed
 * mid-recording loses at most a second).
 *
 * Order of use: open() (files + headers), startWriter(), put() on each stream from the sensor
 * thread, closeProducers() on the sensor thread, joinWriter(), results().
 */
class PhoneRecorder(
    val dir: File,
    /** Time zero of the session (elapsedRealtimeNanos at Record). */
    val t0Nanos: Long,
    specs: List<StreamSpec>,
    chunkSize: Int = 4096,
    private val idleMs: Long = 10,
    private val flushMs: Long = 1000,
) {
    val streams: List<RecStream> = specs.map { RecStream(it, File(dir, it.stream.fileName), chunkSize) }
    private var thread: Thread? = null
    /** The writer thread itself failed (for example interrupted or out of memory), or null. */
    @Volatile var failure: String? = null; private set

    /** Create the files and write their headers. Throws when a file cannot be made (nothing recorded). */
    fun open() {
        try {
            dir.mkdirs()
            for (s in streams) {
                val w = BufferedWriter(OutputStreamWriter(FileOutputStream(s.file), Charsets.US_ASCII), 65536)
                s.out = w
                w.write(s.spec.header)
                w.write("\n")
            }
        } catch (e: Exception) {
            closeFiles()
            throw e
        }
    }

    fun startWriter() {
        thread = Thread({ loop() }, "phone-writer").apply { isDaemon = true; start() }
    }

    /** No more samples on any stream. Call it on the sensor thread, after its listeners are gone. */
    fun closeProducers() { for (s in streams) s.buffer.close() }

    val writerAlive: Boolean get() = thread?.isAlive == true
    fun joinWriter(ms: Long) { thread?.join(ms) }
    fun interruptWriter() { thread?.interrupt() }
    /** Samples waiting for the writer, all streams. */
    val pending: Long get() = streams.sumOf { it.buffer.pending }

    private fun loop() {
        var lastFlush = System.nanoTime()
        try {
            while (true) {
                //read 'closed' before draining: what was put before close() is then surely drained
                var allClosed = true
                for (s in streams) if (!s.buffer.closed) allClosed = false
                var n = 0
                for (i in streams.indices) n += drain(i)
                if (allClosed) break
                val now = System.nanoTime()
                if (now - lastFlush >= flushMs * 1_000_000L) { flushFiles(); lastFlush = now }
                if (n == 0) Thread.sleep(idleMs)
            }
        } catch (e: InterruptedException) {
            failure = "the writer was stopped before it had written everything"
        } catch (t: Throwable) {
            failure = "the writer failed: ${t.javaClass.simpleName} ${t.message ?: ""}".trim()
        } finally {
            closeFiles()
        }
    }

    private fun drain(i: Int): Int = streams[i].buffer.drain(sinks[i])

    /** One sink per stream, made once: draining allocates nothing. */
    private val sinks: List<SampleBuffer.Sink> = streams.map { makeSink(it) }

    private fun makeSink(s: RecStream): SampleBuffer.Sink =
        SampleBuffer.Sink { t, v, off ->
            s.stats.add(t)
            val o = s.out
            if (o != null) {
                try {
                    s.fmt.row(s.line, t - t0Nanos, v, off)
                    o.write(s.line.buf, 0, s.line.len)
                    s.rows++
                } catch (e: IOException) {
                    //storage full or gone: say so, keep counting (the buffer must still empty)
                    s.error = "could not write ${s.file.name}: ${e.message}"
                    try { o.close() } catch (_: Exception) {}
                    s.out = null
                }
            }
        }

    private fun flushFiles() {
        for (s in streams) {
            val o = s.out ?: continue
            try { o.flush() } catch (e: IOException) {
                s.error = "could not write ${s.file.name}: ${e.message}"
                try { o.close() } catch (_: Exception) {}
                s.out = null
            }
        }
    }

    private fun closeFiles() {
        for (s in streams) {
            val o = s.out ?: continue
            try { o.flush(); o.close() } catch (e: IOException) {
                if (s.error == null) s.error = "could not finish ${s.file.name}: ${e.message}"
            }
            s.out = null
        }
    }

    /** After the writer ended: what each stream gave. */
    fun results(): List<StreamResult> = streams.map { s ->
        StreamResult(s.spec, s.stats.quality(), s.rows, s.error ?: failure, s.buffer.lateDrops, s.buffer.pending)
    }
}
