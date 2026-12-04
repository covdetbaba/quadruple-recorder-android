package triple.recorder.wear

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorEventListener2
import android.hardware.SensorManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import triple.recorder.link.FileHeader
import triple.recorder.link.FileStream
import triple.recorder.link.Preview
import triple.recorder.link.SensorInfo
import triple.recorder.link.Start
import triple.recorder.link.StreamCount
import triple.recorder.link.StreamRequest
import triple.recorder.link.WatchFileWriter
import triple.recorder.link.WatchLink
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max

/**
 * The watch's sensors: the recording and the chart preview.
 *
 * Every listener runs on one high-priority thread ("sensors"), and that thread alone writes the recording
 * file ([WatchFileWriter]). So the file needs no lock, and an event costs one buffered write. [state],
 * [session] and [message] also change on that thread only. The link thread asks for a start or a stop and
 * waits a moment for the result, so its reply to the phone already carries the new state.
 *
 * The file is flushed about once a second. A partial wake lock keeps the CPU awake while recording: a
 * sleeping CPU would hold back the events of sensors with a FIFO and lose those of sensors without one.
 * The lock has a timeout, and the recording renews it, so a recording may last as long as it needs.
 *
 * [changed] is called on the sensor thread after every change of state. It must return at once.
 */
class SensorRecorder(private val ctx: Context, private val changed: () -> Unit) {
    companion object {
        /** Chart preview before Record: only the chart's sensor, 50 Hz. */
        const val PREVIEW_PERIOD_US = 20_000
        /** Stop waits this long for the FIFOs to be drained (onFlushCompleted of every sensor). */
        private const val FLUSH_WAIT_MS = 1500L
        /** The link thread waits this long for a start on the sensor thread. */
        private const val START_WAIT_MS = 3000L
        /**
         * Safety net: a wake lock that nothing renews ends by itself after this long (a sensor thread that
         * stopped working). A recording renews it every [WAKE_RENEW_MS].
         */
        internal const val WAKE_TIMEOUT_MS = 10 * 60 * 1000L
        /** A recording renews its wake lock this often, well before [WAKE_TIMEOUT_MS]. */
        internal const val WAKE_RENEW_MS = 60 * 1000L
        /** A recording needs at least this much free storage at Start. */
        private const val MIN_FREE_BYTES = 20L shl 20

        /** The wake lock taken or renewed at [lastMs] (elapsedRealtime) is due for renewal at [nowMs]. */
        internal fun wakeRenewDue(lastMs: Long, nowMs: Long): Boolean = nowMs - lastMs >= WAKE_RENEW_MS
    }

    private val sm: SensorManager? = try { ctx.getSystemService(SensorManager::class.java) } catch (_: Exception) { null }
    private val thread = HandlerThread("sensors", Process.THREAD_PRIORITY_DEFAULT).apply { start() }
    private val handler = Handler(thread.looper)

    /** Chart points for the phone, from the recording or from the preview. */
    val live = LiveBuffer()

    /** The priority the sensor thread got, in words. */
    @Volatile var threadPriority = "default (0)"; private set

    init {
        //HandlerThread sets its priority itself and would die if that threw: start at default, raise here
        handler.post {
            threadPriority = try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO); "urgent audio (-19)"
            } catch (_: Exception) {
                try { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY); "urgent display (-8)" }
                catch (_: Exception) { "default (0)" }
            }
        }
    }

    /** The types of [WatchLink.TYPES_OF_INTEREST] as Android describes them. The list does not change while the app runs. */
    val sensorInfos: List<SensorInfo> by lazy { WatchInfo.sensors(sm) }

    private val sensorCache = HashMap<Int, Sensor?>()

    private fun sensor(type: Int): Sensor? = synchronized(sensorCache) {
        if (sensorCache.containsKey(type)) return sensorCache[type]
        val s = try { sm?.getDefaultSensor(type) } catch (_: Exception) { null }
        sensorCache[type] = s
        s
    }

    //------------------------------------------------------------------ state (written on the sensor thread)
    /** [WatchLink.IDLE], [WatchLink.RECORDING], [WatchLink.STOPPING] or [WatchLink.FAILED]. */
    @Volatile var state = WatchLink.IDLE; private set
    /** The session of the current or last recording, or of the refused Start. */
    @Volatile var session = ""; private set
    /** The last problem in words, empty when there is none. */
    @Volatile var message = ""; private set
    /** elapsedRealtime() when the current or last recording started. */
    @Volatile var startedMs = 0L; private set
    /** The file being written, null when none. It is never served to the phone and never deleted. */
    @Volatile var openFile: File? = null; private set
    /** The current or last recording (its counts stay in the status after the stop). */
    @Volatile private var rec: Recording? = null

    val busy: Boolean get() = state == WatchLink.RECORDING || state == WatchLink.STOPPING

    /** The service has ended: no recording and no preview starts any more (a message may still be on its way). */
    @Volatile private var ended = false

    /** One stream of the current or last recording, for the screen. */
    class Row(val stream: Int, val extra: Boolean, val count: StreamCount)

    fun counts(): List<StreamCount> = rec?.parts?.map { it.countNow() } ?: emptyList()

    fun rows(): List<Row> = rec?.parts?.map { Row(it.stream, it.req.extra, it.countNow()) } ?: emptyList()

    /**
     * Run [work] on the sensor thread and wait at most [timeoutMs] for its result ([late] when it did not come).
     * [cancelLate]: a [work] that has not begun by then never runs, so the answer [late] stays true. A [work]
     * that has begun gets [timeoutMs] more, because its result is then what really happened.
     */
    private fun <T> onSensorThread(timeoutMs: Long, late: T, cancelLate: Boolean = false, work: () -> T): T {
        if (Looper.myLooper() === thread.looper) return work()
        val done = CountDownLatch(1)
        val begun = AtomicBoolean(false)
        var out = late
        if (!handler.post { if (begun.compareAndSet(false, true)) try { out = work() } finally { done.countDown() } }) return late
        return try {
            when {
                done.await(timeoutMs, TimeUnit.MILLISECONDS) -> out
                !cancelLate -> late
                begun.compareAndSet(false, true) -> late
                done.await(timeoutMs, TimeUnit.MILLISECONDS) -> out
                else -> late
            }
        } catch (_: InterruptedException) { late }
    }

    //------------------------------------------------------------------ wake lock
    private var wake: PowerManager.WakeLock? = null
    /** elapsedRealtime() of the last acquire of [wake]. */
    private var wakeAtMs = 0L

    /** On: take the lock for [WAKE_TIMEOUT_MS], or renew it (the lock is not counted, so a new acquire only moves its end). */
    @Synchronized
    private fun holdAwake(on: Boolean) {
        try {
            if (on) {
                val w = wake ?: ctx.getSystemService(PowerManager::class.java)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "QuadrupleRecorder:recording")
                    .apply { setReferenceCounted(false) }
                wake = w
                wakeAtMs = SystemClock.elapsedRealtime()
                w.acquire(WAKE_TIMEOUT_MS)
            } else {
                wake?.let { if (it.isHeld) it.release() }
            }
        } catch (_: Exception) {}
    }

    /** Sensor thread, from the recording's tick: renew the lock about once a minute, never after [shutdown]. */
    @Synchronized
    private fun renewAwake() {
        if (!ended && wakeRenewDue(wakeAtMs, SystemClock.elapsedRealtime())) holdAwake(true)
    }

    //------------------------------------------------------------------ recording
    /** One recorded stream. */
    private class Part(val req: StreamRequest, val sensor: Sensor, val type: Int, val periodUs: Int, val latencyUs: Int) {
        val stream: Int get() = req.stream
        //sensor thread only
        var checked = false
        var offsetNs = 0L
        var accuracy = Int.MIN_VALUE
        var flushed = false
        //written on the sensor thread, read by the link thread for the status (count is written last)
        @Volatile var firstNs = 0L
        @Volatile var lastNs = 0L
        @Volatile var count = 0L

        fun countNow(): StreamCount {
            val n = count
            return StreamCount(stream, n, firstNs, lastNs)
        }
    }

    private inner class Recording(val start: Start, val file: File, val writer: WatchFileWriter, val parts: List<Part>,
                                  val streams: List<FileStream>) {
        /** elapsedRealtimeNanos when the stop was asked (0 = not yet). */
        var stopNs = 0L
        /** The listener is gone and the file is closed. */
        var closed = false
        var errors = 0
        val chartPart: Part? = parts.firstOrNull { it.stream == start.chartStream }
        val chartWidth = chartPart?.req?.width ?: 0
        val thinner: Thinner? = chartPart?.let { if (start.chartHz > 0f) Thinner(start.chartHz.toDouble(), 1e6 / it.periodUs) else null }

        val listener = object : SensorEventListener2 {
            override fun onSensorChanged(event: SensorEvent?) = onEvent(this@Recording, event)
            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = onAccuracy(this@Recording, sensor, accuracy)
            override fun onFlushCompleted(sensor: Sensor?) = onFlushed(this@Recording, sensor)
        }

        /** About once a second: write the buffer to the file, so a crash loses at most a second, and renew the wake lock. */
        val tick: Runnable = object : Runnable {
            override fun run() {
                if (closed) return
                try { writer.flush() } catch (e: IOException) { fail(this@Recording, e); return }
                renewAwake()
                handler.postDelayed(this, 1000)
            }
        }

        /** The FIFOs did not report drained in time: close anyway. */
        val flushTimeout = Runnable { finish(this@Recording) }

        fun part(s: Sensor?): Part? {
            for (p in parts) if (p.sensor === s) return p
            if (s != null) for (p in parts) if (p.type == s.type) return p
            return null
        }
    }

    /** The sensor callback: write and return. Never throws. */
    private fun onEvent(r: Recording, e: SensorEvent?) {
        if (e == null || r.closed) return
        try {
            val p = r.part(e.sensor) ?: return
            val v = e.values ?: return
            val ts = e.timestamp
            if (!p.checked) {
                val now = SystemClock.elapsedRealtimeNanos()
                p.offsetNs = WatchInfo.clockOffset(ts, now)
                p.checked = true
                r.writer.clockCheck(p.stream, ts, now, p.offsetNs)
            }
            val t = ts + p.offsetNs
            r.writer.sample(p.stream, t, v, v.size)
            if (p.count == 0L) p.firstNs = t
            p.lastNs = t
            p.count = p.count + 1
            if (p === r.chartPart && r.thinner?.take(t) == true) live.add(p.stream, r.chartWidth, t, v)
        } catch (x: IOException) {
            fail(r, x)
        } catch (_: Throwable) {
            r.errors++
        }
    }

    private fun onAccuracy(r: Recording, s: Sensor?, accuracy: Int) {
        if (r.closed) return
        try {
            val p = r.part(s) ?: return
            if (p.accuracy == accuracy) return
            p.accuracy = accuracy
            r.writer.accuracy(p.stream, SystemClock.elapsedRealtimeNanos(), accuracy)
        } catch (x: IOException) {
            fail(r, x)
        } catch (_: Throwable) {}
    }

    private fun onFlushed(r: Recording, s: Sensor?) {
        if (r.closed || r.stopNs == 0L) return
        val p = r.part(s) ?: return
        p.flushed = true
        if (r.parts.all { it.flushed }) finish(r)
    }

    /**
     * Link thread: start recording [st]. Returns null when the recording runs (also when this session
     * already runs: the phone asked again because an answer was lost), else why not. A refusal sets
     * [state] FAILED, except when a recording runs: that one goes on untouched.
     */
    fun start(st: Start): String? =
        onSensorThread<String?>(START_WAIT_MS, "The watch sensors did not answer within 3 s.", cancelLate = true) { startNow(st) }

    /** Link thread: refuse a Start that could not be read (another protocol version). */
    fun refuse(session: String, why: String) { onSensorThread(1000L, why) { refuseNow(session, why) } }

    private fun refuseNow(session: String, why: String): String {
        if (!busy) {
            state = WatchLink.FAILED
            this.session = session
            message = why
            rec = null
            changed()
        }
        return why
    }

    private fun startNow(st: Start): String? {
        if (ended) return "The watch app is closing."
        val cur = rec
        if (state == WatchLink.RECORDING && cur != null && cur.start.session == st.session) return null
        if (busy) return "A recording runs on the watch ($session)."
        val sm = sm ?: return refuseNow(st.session, "Android returned no sensor service.")
        if (st.version != WatchLink.VERSION)
            return refuseNow(st.session, "Phone protocol ${st.version}, watch protocol ${WatchLink.VERSION}. Install the same app version on the phone and the watch.")
        if (st.streams.isEmpty()) return refuseNow(st.session, "The phone asked for no watch sensor.")
        val parts = ArrayList<Part>(st.streams.size)
        for (req in st.streams) {
            if (req.stream !in WatchLink.STREAM_KEYS.indices)
                return refuseNow(st.session, "The phone asked for stream ${req.stream}, which this watch app does not recognize.")
            val key = WatchLink.STREAM_KEYS[req.stream]
            if (parts.any { it.stream == req.stream }) return refuseNow(st.session, "The phone asked twice for the $key stream.")
            val type = WatchLink.sensorType(req.stream, req.extra)
            if (req.sensorType != type)
                return refuseNow(st.session, "The phone asked for sensor type ${req.sensorType} for the $key stream, but the protocol specifies type $type.")
            val s = sensor(type) ?: return refuseNow(st.session, "This watch has no ${WatchInfo.what(req.stream, req.extra)}.")
            //never 0..3: those numbers mean Android's named delays, not a period
            val period = if (req.periodUs >= 4) req.periodUs else max(s.minDelay, 4)
            //batching only where the sensor has a hardware FIFO, else Android would ignore it or refuse
            val latency = if (s.fifoMaxEventCount > 0) max(st.maxLatencyUs, 0) else 0
            parts.add(Part(req, s, type, period, latency))
        }
        val file = Recordings.file(ctx, st.session)
        if (file.exists()) return refuseNow(st.session, "The watch already has a recording named ${Recordings.safeName(st.session)}.")
        val free = WatchInfo.freeBytes(ctx)
        if (free in 1 until MIN_FREE_BYTES)
            return refuseNow(st.session, "The watch has ${free shr 20} MB free, but a recording needs at least ${MIN_FREE_BYTES shr 20} MB.")

        stopPreview()
        val writer = try {
            Recordings.dir(ctx).mkdirs()
            WatchFileWriter(FileOutputStream(file))
        } catch (e: Exception) {
            applyPreview()
            return refuseNow(st.session, "Could not create the watch file (${e.message ?: e.javaClass.simpleName}).")
        }
        val streams = parts.map { FileStream(it.stream, it.req.extra, it.type, it.periodUs, it.latencyUs, WatchInfo.sensorInfo(it.type, it.sensor)) }
        val r = Recording(st, file, writer, parts, streams)
        val startNs = SystemClock.elapsedRealtimeNanos()
        try {
            writer.header(FileHeader(WatchLink.VERSION, st.session, BuildConfig.VERSION_NAME, Build.MODEL ?: "",
                Build.VERSION.RELEASE ?: "", startNs, streams))
            writer.flush()
        } catch (e: IOException) {
            abandon(r)
            return refuseNow(st.session, "Could not write the watch file (${e.message ?: e.javaClass.simpleName}).")
        }
        //this thread: no event can arrive before startNow returns, so the header is always first in the file
        for (p in parts) {
            val ok = try { sm.registerListener(r.listener, p.sensor, p.periodUs, p.latencyUs, handler) } catch (_: Exception) { false }
            if (!ok) {
                abandon(r)
                return refuseNow(st.session, "Android refused the watch ${WatchInfo.what(p.stream, p.req.extra)} at ${WatchInfo.hz(1e6 / p.periodUs)} Hz.")
            }
        }
        live.clear()
        rec = r
        openFile = file
        session = st.session
        message = ""
        startedMs = SystemClock.elapsedRealtime()
        state = WatchLink.RECORDING
        holdAwake(true)
        handler.postDelayed(r.tick, 1000)
        Recordings.prune(ctx, file)
        changed()
        return null
    }

    /** A start that failed half-way: no listener, no file. */
    private fun abandon(r: Recording) {
        r.closed = true
        try { sm?.unregisterListener(r.listener) } catch (_: Exception) {}
        try { r.writer.close() } catch (_: Exception) {}
        try { r.file.delete() } catch (_: Exception) {}
        applyPreview()
    }

    /**
     * Link thread: stop the recording [name], asked at [atNs] (elapsedRealtimeNanos). False when no recording
     * of that name runs: the phone then gets the status as it is.
     */
    fun stop(name: String, atNs: Long): Boolean = onSensorThread(1000L, false) { beginStop(name, atNs) }

    private fun beginStop(name: String, atNs: Long): Boolean {
        val r = rec ?: return false
        if (state != WatchLink.RECORDING || r.closed || r.start.session != name) return false
        r.stopNs = atNs
        state = WatchLink.STOPPING
        changed()
        //drain the FIFOs first: a sensor with batching still holds up to maxLatencyUs of samples
        val ok = try { sm?.flush(r.listener) == true } catch (_: Exception) { false }
        if (ok) handler.postDelayed(r.flushTimeout, FLUSH_WAIT_MS) else finish(r)
        return true
    }

    /** Sensor thread: unregister, write the end record, close the file. */
    private fun finish(r: Recording) {
        if (r.closed) return
        r.closed = true
        handler.removeCallbacks(r.flushTimeout)
        handler.removeCallbacks(r.tick)
        try { sm?.unregisterListener(r.listener) } catch (_: Exception) {}
        if (r.stopNs == 0L) r.stopNs = SystemClock.elapsedRealtimeNanos()
        var problem = if (r.errors > 0) "${r.errors} sensor event(s) could not be handled." else ""
        var failed = false
        try {
            r.writer.end(r.stopNs, r.streams)
            r.writer.close()
        } catch (e: IOException) {
            problem = "Could not finish the watch file (${e.message ?: e.javaClass.simpleName})."
            failed = true
            try { r.writer.close() } catch (_: Exception) {}
        }
        openFile = null
        holdAwake(false)
        live.clear()
        message = problem
        state = if (failed) WatchLink.FAILED else WatchLink.IDLE
        applyPreview()
        changed()
    }

    /** Sensor thread: the file cannot be written. Stop at once and keep what is on disk (the phone can still fetch it). */
    private fun fail(r: Recording, e: Exception) {
        if (r.closed) return
        r.closed = true
        handler.removeCallbacks(r.flushTimeout)
        handler.removeCallbacks(r.tick)
        try { sm?.unregisterListener(r.listener) } catch (_: Exception) {}
        if (r.stopNs == 0L) r.stopNs = SystemClock.elapsedRealtimeNanos()
        try { r.writer.close() } catch (_: Exception) {}
        openFile = null
        holdAwake(false)
        live.clear()
        message = "Could not write the watch file (${e.message ?: e.javaClass.simpleName}). The recording stopped."
        state = WatchLink.FAILED
        applyPreview()
        changed()
    }

    //------------------------------------------------------------------ preview
    /** The last PREVIEW of the phone (null: none wanted) and until when it holds (elapsedRealtime ms). */
    @Volatile private var previewWant: Preview? = null
    @Volatile private var previewUntilMs = 0L
    /** The running preview listener (changed on the sensor thread only). */
    @Volatile private var preview: PreviewRun? = null
    private val applyPreviewTask = Runnable { applyPreview() }

    /** A preview is wanted and has not expired (it may still be waiting for its sensor). */
    val previewWanted: Boolean get() = previewWant != null && SystemClock.elapsedRealtime() < previewUntilMs

    /** Link thread: the phone wants chart points of one stream for a while (stream -1: no more). */
    fun preview(p: Preview) {
        if (p.stream !in WatchLink.STREAM_KEYS.indices) {
            previewWant = null
        } else {
            val s = if (p.seconds > 0) minOf(p.seconds, 120) else 10
            previewWant = p
            previewUntilMs = SystemClock.elapsedRealtime() + s * 1000L
        }
        handler.removeCallbacks(applyPreviewTask)
        handler.post(applyPreviewTask)
    }

    /** The light 50 Hz listener that feeds the chart while no recording runs. */
    private inner class PreviewRun(val stream: Int, val extra: Boolean, val type: Int, val hz: Double) {
        val width = WatchLink.width(stream, extra)
        val thinner = Thinner(hz, 1e6 / PREVIEW_PERIOD_US)
        private var checked = false             //sensor thread only
        private var offsetNs = 0L
        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent?) {
                if (event == null || preview !== this@PreviewRun) return
                try {
                    val v = event.values ?: return
                    if (!checked) { offsetNs = WatchInfo.clockOffset(event.timestamp, SystemClock.elapsedRealtimeNanos()); checked = true }
                    val t = event.timestamp + offsetNs
                    if (thinner.take(t)) live.add(stream, width, t, v)
                } catch (_: Throwable) {}
            }
            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
        }
    }

    /** Sensor thread: run the preview listener exactly while it is wanted, it has not expired and no recording runs. */
    private fun applyPreview() {
        handler.removeCallbacks(applyPreviewTask)
        val sm = sm ?: return
        val want = previewWant
        val now = SystemClock.elapsedRealtime()
        val active = want != null && now < previewUntilMs && !busy && !ended
        val type = if (want != null && active) WatchLink.sensorType(want.stream, want.extra) else -1
        val hz = if (want != null && want.hz > 0f && want.hz.isFinite()) minOf(want.hz.toDouble(), 1e6 / PREVIEW_PERIOD_US) else 25.0
        val cur = preview
        if (cur != null && (!active || cur.type != type || cur.hz != hz)) stopPreview()
        if (want != null && active) {
            if (preview == null) {
                val s = sensor(type)
                if (s != null) {
                    val p = PreviewRun(want.stream, want.extra, type, hz)
                    preview = p
                    val ok = try { sm.registerListener(p.listener, s, PREVIEW_PERIOD_US, 0, handler) } catch (_: Exception) { false }
                    if (!ok) preview = null
                }
            }
            handler.postDelayed(applyPreviewTask, previewUntilMs - now + 20)
        }
    }

    private fun stopPreview() {
        val p = preview ?: return
        preview = null
        try { sm?.unregisterListener(p.listener) } catch (_: Exception) {}
        live.clear()
    }

    //------------------------------------------------------------------ end
    /**
     * The service ends: close a running recording as well as possible (no FIFO drain), stop the preview,
     * end the thread. Waits at most 1.5 s.
     */
    fun shutdown() {
        ended = true
        onSensorThread(1500L, Unit) {
            previewWant = null
            stopPreview()
            val r = rec
            if (r != null && !r.closed) finish(r)
        }
        holdAwake(false)
        thread.quitSafely()
    }
}
