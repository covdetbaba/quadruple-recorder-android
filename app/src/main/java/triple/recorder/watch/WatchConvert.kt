package triple.recorder.watch

import triple.recorder.ColMode
import triple.recorder.ColSpec
import triple.recorder.Kind
import triple.recorder.SyncSource
import triple.recorder.link.FileHeader
import triple.recorder.link.FileStream
import triple.recorder.link.FileSummary
import triple.recorder.link.Status
import triple.recorder.link.WatchFileReader
import triple.recorder.link.WatchLink
import triple.recorder.phone.PhoneRecorder
import triple.recorder.phone.PhoneStream
import triple.recorder.phone.RecStream
import triple.recorder.phone.StreamResult
import triple.recorder.phone.StreamSpec
import triple.recorder.yost.ClockFit
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.util.Locale

/** The phone stream (file and columns) of a watch stream number, or null for a number this app does not know. */
fun phoneStreamOf(stream: Int): PhoneStream? = when (stream) {
    WatchLink.ACCEL -> PhoneStream.ACCEL
    WatchLink.GYRO -> PhoneStream.GYRO
    WatchLink.ORIENTATION -> PhoneStream.ORIENTATION
    else -> null
}

/** The clock check record of one stream: its first event as the watch saw it. */
class ClockCheckRecord(val stream: Int, val eventNs: Long, val nowNs: Long, val offsetNs: Long)

/** What turning one watch file into CSV files gave. */
class WatchConversion(
    /** What the reader found (null: the file could not be read at all, see [failure]). */
    val summary: FileSummary?,
    /** The header's streams that became files, in the file's order. */
    val streams: List<FileStream>,
    /** One per entry of [streams], in the same order. */
    val results: List<StreamResult>,
    /** Why the files are incomplete or missing (reader, writer), or null. */
    val failure: String?,
    val clockChecks: Map<Int, ClockCheckRecord>,
    /** Accuracy changes per stream number, as "t = 1.234 s high". */
    val accuracy: Map<Int, List<String>>,
    /** Header streams that were left out (an unknown stream number, or a stream named twice). */
    val skipped: List<String>,
)

/**
 * Turns a watch recording file into the same CSV files as the phone's own sensors, through the phone's writer
 * ([PhoneRecorder]). This thread reads the file and is the only producer. Every watch timestamp is mapped to the
 * phone clock with [fit] ([WatchClock.phoneNs]), so t_s counts from the session's time zero like every other device.
 *
 * Reading is much faster than writing CSV rows, so the reader waits when more than [maxPending] samples are queued
 * for the writer (memory stays bounded for a recording of any length).
 */
class WatchConverter(
    private val dir: File,
    private val t0Nanos: Long,
    private val fit: ClockFit,
    private val maxPending: Long = 200_000,
    private val writerStallMs: Long = 30_000,
    private val chunkSize: Int = 4096,
) {
    fun phoneNs(watchNs: Long): Long = WatchClock.phoneNs(fit, t0Nanos, watchNs)

    /** Read [input] (closed at the end) of [length] bytes (0 = not known), write the files, report. [progress] gets short texts. */
    fun convert(input: InputStream, length: Long = 0, progress: (String) -> Unit = {}): WatchConversion {
        var rec: PhoneRecorder? = null
        val index = IntArray(16) { -1 }
        val used = ArrayList<FileStream>()
        val skipped = ArrayList<String>()
        val checks = LinkedHashMap<Int, ClockCheckRecord>()
        val accLog = LinkedHashMap<Int, MutableList<String>>()
        var summary: FileSummary? = null
        var failure: String? = null
        val counted = CountingStream(input)
        var lastPct = -1
        var sinceCheck = 0
        val visitor = object : WatchFileReader.Visitor {
            override fun header(h: FileHeader) {
                for (fs in h.streams) {
                    val ps = phoneStreamOf(fs.stream)
                    when {
                        ps == null -> skipped.add("stream number ${fs.stream} (not known to this app)")
                        index[fs.stream] >= 0 -> skipped.add("${ps.key} named twice in the header (the second one)")
                        else -> { index[fs.stream] = used.size; used.add(fs) }
                    }
                }
                val r = PhoneRecorder(dir, t0Nanos, used.map { StreamSpec(phoneStreamOf(it.stream)!!, it.extra) }, chunkSize)
                //throws when a file cannot be made (a full phone): caught below, the failure names the CSV files
                try { r.open() } catch (e: Exception) { failure = "could not create the CSV files: ${e.message ?: e.javaClass.simpleName}"; throw e }
                r.startWriter()
                rec = r
            }

            override fun sample(stream: Int, tNs: Long, v: FloatArray) {
                val r = rec ?: return
                val i = if (stream in 0..15) index[stream] else -1
                if (i < 0) return
                val s: RecStream = r.streams[i]
                s.put(phoneNs(tNs), v, v.size)
                if (++sinceCheck >= 2048) {
                    sinceCheck = 0
                    throttle(r)
                    if (length > 0) {
                        val pct = (counted.count * 100 / length).toInt().coerceIn(0, 100)
                        if (pct != lastPct) { lastPct = pct; progress("writing files $pct %") }
                    }
                }
            }

            override fun accuracy(stream: Int, nowNs: Long, accuracy: Int) {
                val list = accLog.getOrPut(stream) { ArrayList() }
                if (list.size < 40) list.add(String.format(Locale.US, "t = %.3f s %s", (phoneNs(nowNs) - t0Nanos) / 1e9, accuracyWord(accuracy)))
            }

            override fun clockCheck(stream: Int, eventNs: Long, nowNs: Long, offsetNs: Long) {
                if (!checks.containsKey(stream)) checks[stream] = ClockCheckRecord(stream, eventNs, nowNs, offsetNs)
            }
        }
        try {
            summary = counted.use { WatchFileReader.read(it, visitor) }
        } catch (e: Exception) {
            failure = failure ?: "the watch file could not be read: ${e.message ?: e.javaClass.simpleName}"
        } catch (e: OutOfMemoryError) {
            failure = "out of memory while reading the watch file"
        }
        val r = rec ?: return WatchConversion(summary, emptyList(), emptyList(), failure ?: "the watch file has no header", checks, accLog, skipped)
        r.closeProducers()
        progress("writing files")
        if (!joinWriter(r, progress)) failure = failure ?: "the CSV writer made no progress for ${writerStallMs / 1000} s and was stopped, so the files are incomplete"
        r.failure?.let { failure = failure ?: it }
        return WatchConversion(summary, used, r.results(), failure, checks, accLog, skipped)
    }

    /** Wait while the writer is far behind. */
    private fun throttle(r: PhoneRecorder) {
        if (r.pending <= maxPending) return
        val lastMove = longArrayOf(System.nanoTime(), r.pending)
        while (r.pending > maxPending / 2 && r.writerAlive) {
            try { Thread.sleep(5) } catch (_: InterruptedException) { Thread.currentThread().interrupt(); return }
            val p = r.pending
            if (p < lastMove[1]) { lastMove[0] = System.nanoTime(); lastMove[1] = p }
            else if (System.nanoTime() - lastMove[0] > writerStallMs * 1_000_000L) return     //joinWriter reports the stall
        }
    }

    /** Wait for the writer to finish. False when it stopped moving and was given up. */
    private fun joinWriter(r: PhoneRecorder, progress: (String) -> Unit): Boolean {
        var lastPending = Long.MAX_VALUE
        var lastMove = System.nanoTime()
        while (r.writerAlive) {
            try { r.joinWriter(500) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
            if (!r.writerAlive) break
            val pending = r.pending
            progress("writing files: $pending rows left")
            val now = System.nanoTime()
            if (pending < lastPending) { lastPending = pending; lastMove = now }
            else if (now - lastMove > writerStallMs * 1_000_000L) {
                r.interruptWriter()
                try { r.joinWriter(3000) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
                return false
            }
        }
        return true
    }

    /** Counts the bytes read, for the progress line. */
    private class CountingStream(input: InputStream) : FilterInputStream(input) {
        @Volatile var count = 0L
        override fun read(): Int = super.read().also { if (it >= 0) count++ }
        override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { if (it > 0) count += it }
        override fun skip(n: Long): Long = super.skip(n).also { count += it }
    }

    companion object {
        /** Android's accuracy codes (SensorManager.SENSOR_STATUS_*) in words. */
        fun accuracyWord(a: Int) = when (a) {
            3 -> "high"
            2 -> "medium"
            1 -> "low"
            0 -> "unreliable"
            -1 -> "no contact"
            else -> "code $a"
        }
    }
}

/** The lossless rule of the watch, and when its file may be deleted. */
object WatchVerdict {
    /**
     * The whole file arrived ([fetchOk]: length and CRC-32 match), it ends with its end record and holds every
     * sample that record announces, every stream the phone asked for is in it ([missingStreams] = 0), and every
     * stream is lossless by the phone's own rule ([StreamResult.lossless]: every sample is a row, no gap in the
     * timestamps, orientation counted as derived).
     */
    fun lossless(fetchOk: Boolean, c: WatchConversion?, missingStreams: Int = 0): Boolean {
        val s = c?.summary ?: return false
        return fetchOk && s.complete && s.countsMatch && s.badTag == null && missingStreams == 0 &&
            c.failure == null && c.results.isNotEmpty() && c.results.all { it.lossless }
    }

    /**
     * The phone holds everything the watch recorded: the whole file arrived and every one of its samples is a row in
     * the CSV files. Only then the phone sends DONE (the watch deletes its copy) and deletes watch.trw. Gaps the
     * sensor itself left are no reason to keep the file: the watch's copy holds the same samples.
     */
    fun delivered(fetchOk: Boolean, c: WatchConversion?): Boolean {
        val s = c?.summary ?: return false
        return fetchOk && s.complete && s.countsMatch && s.badTag == null && c.failure == null && c.results.isNotEmpty() &&
            c.results.all { r -> r.error == null && r.unwritten == 0L && r.lateDrops == 0L && r.rows == r.quality.samples &&
                r.rows == (s.counts[watchStreamOf(r.spec.stream)] ?: -1L) }
    }

    /**
     * For a file fetched later ([WatchEngine.fetchKept]): the whole file arrived and every sample it holds is a row in
     * the CSV files. Unlike [delivered], the end record may be missing (the watch app stopped while it recorded) and
     * its counts may differ: the watch's copy is the same file, so it holds nothing more. Reading must not have
     * stopped early (an unknown record).
     */
    fun allRead(fetchOk: Boolean, c: WatchConversion?): Boolean {
        val s = c?.summary ?: return false
        return fetchOk && s.badTag == null && c.failure == null && c.results.isNotEmpty() &&
            c.results.all { r -> r.error == null && r.unwritten == 0L && r.lateDrops == 0L && r.rows == r.quality.samples &&
                r.rows == (s.counts[watchStreamOf(r.spec.stream)] ?: -1L) }
    }

    /**
     * A START the watch refused: FAILED for this session before any RECORDING, with no counts (a busy or closed app,
     * a missing sensor, another protocol). It made no file, so there is nothing to measure or fetch. A recording that
     * failed after its file was opened sends its counts, and its file is fetched. [recordingAtNs] = 0: no RECORDING
     * status of this session came.
     */
    fun refusedStart(recordingAtNs: Long, st: Status?): Boolean =
        recordingAtNs == 0L && st != null && st.state == WatchLink.FAILED && st.counts.isEmpty()

    /**
     * The Hub may stop waiting for the watch ([WatchEngine.allRecording]): the last status of this session ([st]) is
     * RECORDING with a sample in every stream the phone asked for ([streams]), or the start is settled as failed. That
     * is a refusal or a stop on the watch ([failed]), a start command that did not reach it ([sendFailed]), or no answer
     * 10 s after Record ([lateAlerted]). Otherwise the Hub would wait forever: no GO and no stop by duration.
     */
    fun startSettled(st: Status?, streams: List<Int>, failed: Boolean, sendFailed: Boolean, lateAlerted: Boolean): Boolean {
        if (failed || sendFailed || lateAlerted) return true
        if (st == null) return false
        return st.state == WatchLink.RECORDING && streams.all { (st.count(it)?.count ?: 0L) > 0L }
    }

    /**
     * After finish(): the watch still keeps its copy of the recording, so a later fetch needs the pending record.
     * [delivered] and [confirmed] = the phone holds every sample and DONE went out, [watchRecorded] = the watch made a
     * file, [noSuch] = the watch answered the fetch with no such file, [stopConfirmed] = it had said the session is
     * closed (otherwise its "no such file" means the file was still open).
     */
    fun keptOnWatch(delivered: Boolean, confirmed: Boolean, watchRecorded: Boolean, noSuch: Boolean, stopConfirmed: Boolean): Boolean = when {
        delivered -> !confirmed
        !watchRecorded -> false
        noSuch -> !stopConfirmed
        else -> true
    }

    private fun watchStreamOf(p: PhoneStream): Int = when (p) {
        PhoneStream.ACCEL -> WatchLink.ACCEL
        PhoneStream.GYRO -> WatchLink.GYRO
        PhoneStream.ORIENTATION -> WatchLink.ORIENTATION
        PhoneStream.MAG -> -1
    }
}

/**
 * How the synchronizer reads one watch file: as the phone's ([triple.recorder.phone.PhoneEngine] syncSource), with
 * the label watch_<stream>. The quaternion is kept unit, the angles are unwrapped, and the accelerometer's x_g, y_g
 * and z_g go into all_accel.csv.
 */
fun watchSyncSource(dir: File, sp: StreamSpec): SyncSource {
    val cols = sp.header.split(',').drop(1).map { name ->
        when {
            name in setOf("qw", "qx", "qy", "qz") -> ColSpec(name, ColMode.QUAT)
            name.endsWith("_deg") && name != "heading_accuracy_deg" -> ColSpec(name, ColMode.ANGLE_DEG)
            name == "heading_accuracy_deg" -> ColSpec(name, ColMode.NEAREST)
            else -> ColSpec(name, ColMode.SIGNAL, accel = sp.stream == PhoneStream.ACCEL && name in setOf("x_g", "y_g", "z_g"))
        }
    }
    return SyncSource(Kind.WATCH, "watch_" + sp.stream.key, File(dir, sp.stream.fileName), "t_s", cols)
}
