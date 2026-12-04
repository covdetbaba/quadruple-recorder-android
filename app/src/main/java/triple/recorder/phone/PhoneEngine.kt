package triple.recorder.phone

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import triple.recorder.AppSettings
import triple.recorder.DeviceEngine
import triple.recorder.DeviceStatus
import triple.recorder.EngineEvents
import triple.recorder.EngineReport
import triple.recorder.Kind
import triple.recorder.ColMode
import triple.recorder.ColSpec
import triple.recorder.SyncSource
import triple.recorder.LiveSource
import triple.recorder.SessionContext
import triple.recorder.Tone
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * The phone's own accelerometer, gyroscope, orientation (rotation vector) and magnetometer.
 *
 * Why it is built this way: on this phone (Galaxy A26) the accelerometer and gyroscope have no
 * hardware FIFO, so every event must be taken the moment Android delivers it. The listeners run on
 * their own high-priority thread and only copy the timestamp and values into a buffer
 * ([PhoneRecorder]). A separate writer thread formats the CSV files. The Hub holds a partial wake
 * lock while recording, because a sleeping CPU would lose samples.
 *
 * Nothing is held between recordings (connected is always false). While the screen is visible and
 * no recording runs, only the chart's sensor runs at 50 Hz as a preview.
 */
class PhoneEngine(private val ctx: Context, private val events: EngineEvents) : DeviceEngine {
    override val kind = Kind.PHONE

    companion object {
        /** Chart preview before Record: only the chart's sensor, 50 Hz. */
        private const val PREVIEW_PERIOD_US = 20_000
        /** A recording sensor silent this long is reported as stalled. */
        private const val STALL_NS = 1_000_000_000L
        /** A recording sensor with no first event after this long is reported. */
        private const val NO_DATA_NS = 2_000_000_000L
        /** finish() gives up on a writer that has not moved for this long. */
        private const val WRITER_STALL_MS = 30_000L
    }

    private val sm: SensorManager? = try { ctx.getSystemService(SensorManager::class.java) } catch (_: Exception) { null }
    private val modelName = PhoneText.readableModel(Build.MANUFACTURER, Build.MODEL)
    private val lock = Any()

    @Volatile private var chosen = true
    @Volatile private var rec: Recording? = null
    @Volatile private var previewWanted = false
    @Volatile private var previewStream: PhoneStream? = null
    @Volatile private var preview: Preview? = null       //changed under lock only
    @Volatile private var handler: Handler? = null       //created once under lock, never quits
    @Volatile private var sensorThreadPriority = "default"

    private val clock: () -> Long = { SystemClock.elapsedRealtimeNanos() }
    private val accelTrace = Trace("Phone · accel", "g", listOf("x", "y", "z"), nowNs = clock)
    private val gyroTrace = Trace("Phone · gyro", "rad/s", listOf("x", "y", "z"), nowNs = clock)
    private val orientTrace = Trace("Phone · orientation", "deg", listOf("yaw", "pitch", "roll"), nowNs = clock)
    //scratch for the chart's Euler angles (sensor thread only)
    private val chartR = DoubleArray(9)
    private val chartE = DoubleArray(3)
    private val applyPreviewTask = Runnable { applyPreview() }

    //------------------------------------------------------------------ sensors and settings
    private val sensorCache = HashMap<Int, Sensor?>()

    private fun sensor(type: Int): Sensor? = synchronized(sensorCache) {
        if (sensorCache.containsKey(type)) return sensorCache[type]
        val s = try { sm?.getDefaultSensor(type) } catch (_: Exception) { null }
        sensorCache[type] = s
        s
    }

    /** One chosen stream: what Settings asked for and what this phone has for it. */
    private class Choice(val spec: StreamSpec, val type: Int, val what: String, val sensor: Sensor?, val settingHz: Double) {
        val stream: PhoneStream get() = spec.stream
        /** The sensor's top rate (1e6 / min delay), 0 when Android does not say. */
        val topHz: Double = sensor?.minDelay?.let { if (it > 0) 1e6 / it else 0.0 } ?: 0.0
        /** Rate asked of Android: the setting, or the sensor's top rate when that is lower. */
        val hz: Double = if (topHz > 0) min(settingHz, topHz) else settingHz
        /** Sampling period for registerListener, never 0..3 (those mean Android's named delays). */
        val periodUs: Int = max((1e6 / hz).roundToInt(), max(sensor?.minDelay ?: 0, 4))
    }

    private fun choices(ps: PhoneSettings): List<Choice> {
        val hz = if (ps.rateHz.isFinite() && ps.rateHz > 0) ps.rateHz else 200.0
        val out = ArrayList<Choice>(4)
        if (ps.accel) {
            val t = if (ps.accelUncal) Sensor.TYPE_ACCELEROMETER_UNCALIBRATED else Sensor.TYPE_ACCELEROMETER
            out.add(Choice(StreamSpec(PhoneStream.ACCEL, ps.accelUncal), t,
                if (ps.accelUncal) "uncalibrated accelerometer" else "accelerometer", sensor(t), hz))
        }
        if (ps.gyro) {
            val t = if (ps.gyroUncal) Sensor.TYPE_GYROSCOPE_UNCALIBRATED else Sensor.TYPE_GYROSCOPE
            out.add(Choice(StreamSpec(PhoneStream.GYRO, ps.gyroUncal), t,
                if (ps.gyroUncal) "uncalibrated gyroscope" else "gyroscope", sensor(t), hz))
        }
        if (ps.orientation) {
            val rot = ps.orientationType == "rotation"
            val t = if (rot) Sensor.TYPE_ROTATION_VECTOR else Sensor.TYPE_GAME_ROTATION_VECTOR
            out.add(Choice(StreamSpec(PhoneStream.ORIENTATION, rot), t,
                if (rot) "rotation vector sensor" else "game rotation vector sensor", sensor(t), hz))
        }
        if (ps.magnetometer) {
            out.add(Choice(StreamSpec(PhoneStream.MAG), Sensor.TYPE_MAGNETIC_FIELD, "magnetometer", sensor(Sensor.TYPE_MAGNETIC_FIELD), hz))
        }
        return out
    }

    /** Settings read at most once a second (statuses() and live() are asked often), with their sensors. */
    private class Cached(val phone: PhoneSettings, val phoneOn: Boolean, val atMs: Long) {
        @Volatile var choices: List<Choice>? = null
    }
    @Volatile private var cached: Cached? = null

    private fun choices(c: Cached): List<Choice> = c.choices ?: choices(c.phone).also { c.choices = it }

    private fun settings(fresh: Boolean = false): Cached {
        val now = SystemClock.elapsedRealtime()
        val c = cached
        if (!fresh && c != null && now - c.atMs < 1000) return c
        val n = try { Cached(PhoneSettings.load(ctx), AppSettings.load(ctx).phoneOn, now) }
                catch (_: Exception) { Cached(PhoneSettings(), true, now) }
        cached = n
        return n
    }

    //------------------------------------------------------------------ DeviceEngine: state
    override val active: Boolean
        get() = chosen && choices(settings()).any { it.sensor != null }

    override fun choose(id: String, chosen: Boolean) {
        if (id != "phone") return
        this.chosen = chosen
        postApplyPreview()
        events.changed()
    }

    override fun notReadyReason(): String? {
        val missing = choices(settings()).firstOrNull { it.sensor == null } ?: return null
        return "This phone has no ${missing.what}."
    }

    override val allRecording: Boolean
        get() = rec?.parts?.all { it.stream.count > 0 } ?: false

    override val dataSeconds: Double
        get() {
            val r = rec ?: return 0.0
            var m = Double.MAX_VALUE
            for (p in r.parts) {
                val n = p.stream.count
                val s = if (n < 1) 0.0 else (p.stream.lastNs - p.stream.firstNs) / 1e9
                m = min(m, s)
            }
            return if (m == Double.MAX_VALUE) 0.0 else max(0.0, m)
        }

    override fun statuses(): List<DeviceStatus> {
        val c = settings()
        val (bat, chg) = battery()
        val r = rec
        val tone: Tone
        val state: String
        val detail: String
        if (r != null) {
            val now = SystemClock.elapsedRealtimeNanos()
            detail = r.parts.joinToString(" · ") { p ->
                val st = p.stream
                if (st.count < 2) "${p.choice.stream.short} waiting" else "${p.choice.stream.short} ${PhoneText.hz(st.rateNow())} Hz"
            }
            val silent = r.parts.firstOrNull { p ->
                val n = p.stream.count
                (n == 0L && now - r.startNs > NO_DATA_NS) || (n > 0 && now - p.stream.lastNs > STALL_NS)
            }
            when {
                r.stopRequested -> { tone = Tone.BUSY; state = "saving" }
                silent != null -> { tone = Tone.WARN; state = "${silent.choice.stream.short} silent" }
                else -> { tone = Tone.RECORDING; state = "recording" }
            }
        } else {
            val cs = choices(c)
            detail = cs.joinToString(" · ") { ch ->
                ch.stream.short + (if (ch.spec.extra && ch.stream != PhoneStream.ORIENTATION) " (uncal)" else "") + " ${PhoneText.hz(ch.hz)} Hz"
            }.ifEmpty { "no phone sensor switched on in Settings" }
            val missing = cs.firstOrNull { it.sensor == null }
            when {
                !chosen -> { tone = Tone.OFF; state = "left out" }
                cs.isEmpty() -> { tone = Tone.OFF; state = "no sensor chosen" }
                missing != null -> { tone = Tone.ERROR; state = "no ${missing.what}" }
                else -> { tone = Tone.READY; state = "ready" }
            }
        }
        return listOf(DeviceStatus(Kind.PHONE, "phone", modelName, tone, state, bat, chg, null, detail, chosen))
    }

    @Volatile private var batteryAtMs = 0L
    @Volatile private var batteryPct: Int? = null
    @Volatile private var batteryCharging: Boolean? = null

    /** Battery % and charging, asked of Android at most every 10 s. */
    private fun battery(): Pair<Int?, Boolean?> {
        val now = SystemClock.elapsedRealtime()
        if (batteryAtMs == 0L || now - batteryAtMs > 10_000) {
            batteryAtMs = now
            try {
                val bm = ctx.getSystemService(BatteryManager::class.java)
                val c = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
                batteryPct = if (c in 0..100) c else null
                batteryCharging = bm.isCharging
            } catch (_: Exception) {}
        }
        return batteryPct to batteryCharging
    }

    //------------------------------------------------------------------ sensor thread
    /** The thread every listener runs on. It is created once and raised to the highest priority Android allows. */
    private fun sensorHandler(): Handler = synchronized(lock) {
        handler?.let { return it }
        //HandlerThread sets its priority itself and would die if that threw: start at default, raise below
        val t = HandlerThread("phone-sensors", Process.THREAD_PRIORITY_DEFAULT)
        t.start()
        val h = Handler(t.looper)
        h.post {
            sensorThreadPriority = try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO); "urgent audio (-19)"
            } catch (_: Exception) {
                try { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY); "urgent display (-8)" }
                catch (_: Exception) { "default (0)" }
            }
        }
        handler = h
        h
    }

    private fun traceOf(stream: PhoneStream?): Trace? = when (stream) {
        PhoneStream.ACCEL -> accelTrace
        PhoneStream.GYRO -> gyroTrace
        PhoneStream.ORIENTATION -> orientTrace
        else -> null
    }

    /** Feed the chart (sensor thread). Only every k-th event is turned into a point. */
    private fun feedTrace(stream: PhoneStream, tNs: Long, v: FloatArray) {
        if (v.size < 3) return
        when (stream) {
            PhoneStream.ACCEL -> if (accelTrace.tick(tNs))
                accelTrace.push((v[0] / G).toFloat(), (v[1] / G).toFloat(), (v[2] / G).toFloat())
            PhoneStream.GYRO -> if (gyroTrace.tick(tNs)) gyroTrace.push(v[0], v[1], v[2])
            PhoneStream.ORIENTATION -> if (orientTrace.tick(tNs)) {
                val x = v[0].toDouble(); val y = v[1].toDouble(); val z = v[2].toDouble()
                val w = if (v.size >= 4 && !v[3].isNaN()) v[3].toDouble() else Rotation.w(x, y, z)
                Rotation.eulerDeg(x, y, z, w, chartR, chartE)
                orientTrace.push(chartE[0].toFloat(), chartE[1].toFloat(), chartE[2].toFloat())
            }
            PhoneStream.MAG -> {}
        }
    }

    //------------------------------------------------------------------ recording
    /** One recording stream on the engine side. */
    private class Part(val choice: Choice, val stream: RecStream) {
        //sensor thread only
        var clockChecked = false
        var offsetNs = 0L
        //monitor thread only
        var noDataWarned = false
        var stalled = false
        /** elapsedRealtimeNanos() at the first callback minus the first timestamp (delivery delay). */
        @Volatile var firstDelayNs = Long.MIN_VALUE
        @Volatile var accuracy = Int.MIN_VALUE
        @Volatile var stalls = 0
        val accuracyLog = ArrayList<String>()           //guarded by itself, a few entries at most
    }

    private inner class Recording(val s: SessionContext, val core: PhoneRecorder, val parts: List<Part>) {
        val startNs = SystemClock.elapsedRealtimeNanos()
        @Volatile var stopRequested = false
        /** elapsedRealtimeNanos when the stop was asked (0 = not yet). */
        @Volatile var stopNs = 0L
        /** Counted down on the sensor thread once its listener is gone and the buffers are closed. */
        val closed = CountDownLatch(1)
        @Volatile var allSeen = false
        @Volatile var callbackErrors = 0
        @Volatile var lastCallbackError: String? = null

        val listener = object : SensorEventListener {
            override fun onSensorChanged(e: SensorEvent?) = onEvent(this@Recording, e)
            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = onAccuracy(this@Recording, sensor, accuracy)
        }

        /**
         * Once a second, on its own thread (never the sensor thread: the log and screen callbacks it
         * triggers may take time): first data, stalls.
         */
        fun startMonitor() {
            val t = Thread({
                try {
                    while (rec === this && !stopRequested) {
                        Thread.sleep(1000)
                        if (rec !== this || stopRequested) break
                        try { check(this) } catch (_: Exception) {}
                    }
                } catch (_: InterruptedException) {}
            }, "phone-monitor")
            t.isDaemon = true
            t.start()
        }

        fun part(sensor: Sensor?): Part? {
            for (p in parts) if (p.choice.sensor === sensor) return p
            if (sensor != null) for (p in parts) if (p.choice.type == sensor.type) return p
            return null
        }
    }

    /** The sensor callback: copy and return. No allocation, no I/O, never throws. */
    private fun onEvent(r: Recording, e: SensorEvent?) {
        if (e == null) return
        try {
            val p = r.part(e.sensor) ?: return
            val ts = e.timestamp
            if (!p.clockChecked) {
                val now = SystemClock.elapsedRealtimeNanos()
                p.firstDelayNs = now - ts
                p.offsetNs = ClockCheck.offset(ts, now)
                p.clockChecked = true
            }
            val t = ts + p.offsetNs
            val v = e.values ?: return
            if (!p.stream.put(t, v, v.size)) return
            feedTrace(p.choice.stream, t, v)
        } catch (x: Throwable) {
            r.callbackErrors++
            r.lastCallbackError = x.toString()
        }
    }

    private fun onAccuracy(r: Recording, sensor: Sensor?, accuracy: Int) {
        try {
            val p = r.part(sensor) ?: return
            if (p.accuracy == accuracy) return
            p.accuracy = accuracy
            val t = (SystemClock.elapsedRealtimeNanos() - r.s.t0Nanos) / 1e9
            synchronized(p.accuracyLog) {
                if (p.accuracyLog.size < 40) p.accuracyLog.add(String.format(Locale.US, "t = %.3f s %s", t, accuracyWord(accuracy)))
            }
        } catch (_: Throwable) {}
    }

    private fun accuracyWord(a: Int) = when (a) {
        SensorManager.SENSOR_STATUS_ACCURACY_HIGH -> "high"
        SensorManager.SENSOR_STATUS_ACCURACY_MEDIUM -> "medium"
        SensorManager.SENSOR_STATUS_ACCURACY_LOW -> "low"
        SensorManager.SENSOR_STATUS_UNRELIABLE -> "unreliable"
        SensorManager.SENSOR_STATUS_NO_CONTACT -> "no contact"
        else -> "code $a"
    }

    /** Monitor thread, once a second while recording. */
    private fun check(r: Recording) {
        val now = SystemClock.elapsedRealtimeNanos()
        var changed = false
        for (p in r.parts) {
            val n = p.stream.count
            if (n == 0L) {
                if (!p.noDataWarned && now - r.startNs > NO_DATA_NS) {
                    p.noDataWarned = true
                    events.warning("Phone ${p.choice.what}: no data 2 s after Record.")
                    changed = true
                }
                continue
            }
            val quiet = now - p.stream.lastNs
            if (quiet > STALL_NS && !p.stalled) {
                p.stalled = true
                p.stalls++
                events.warning(String.format(Locale.US, "Phone %s: no data since t = %.2f s.", p.choice.what, (p.stream.lastNs - r.s.t0Nanos) / 1e9))
                changed = true
            } else if (quiet <= STALL_NS && p.stalled) {
                p.stalled = false
                events.info("Phone ${p.choice.what}: data resumed.")
                changed = true
            }
        }
        if (!r.allSeen && r.parts.all { it.stream.count > 0 }) { r.allSeen = true; changed = true }
        if (changed) events.changed()
    }

    override fun start(s: SessionContext): String? {
        val sm = sm ?: return "Android provided no sensor service."
        var refused: Choice? = null
        //the lock covers the switch from preview to recording. Log and screen calls come after it
        val r = synchronized(lock) {
            if (rec != null) return "The phone is still saving the last recording."
            val c = settings(fresh = true)
            val cs = choices(c)
            if (cs.isEmpty()) return "No phone sensor is switched on in Settings."
            cs.firstOrNull { it.sensor == null }?.let { return "This phone has no ${it.what}." }
            val h = sensorHandler()
            val core = PhoneRecorder(s.folder(Kind.PHONE), s.t0Nanos, cs.map { it.spec })
            try { core.open() } catch (e: Exception) {
                return "Could not create the phone files (${e.message ?: e.javaClass.simpleName})."
            }
            val made = Recording(s, core, cs.mapIndexed { i, ch -> Part(ch, core.streams[i]) })
            core.startWriter()
            rec = made                  //before the preview goes: its late events see a recording and stop feeding
            stopPreviewLocked()
            //chart thinning for the recording rate, set on the sensor thread before its first event
            h.post { for (p in made.parts) traceOf(p.choice.stream)?.expect(p.choice.hz) }
            for (p in made.parts) {
                val ch = p.choice
                val ok = try { sm.registerListener(made.listener, ch.sensor, ch.periodUs, 0, h) } catch (_: Exception) { false }
                if (!ok) { refused = ch; rec = null; break }
            }
            made
        }
        refused?.let { ch ->
            abortStart(r)
            postApplyPreview()
            return "Android refused the phone ${ch.what} at ${PhoneText.hz(ch.hz)} Hz."
        }
        r.startMonitor()
        events.info("Phone: " + r.parts.joinToString(", ") { p ->
            "${p.choice.what} ${PhoneText.hz(p.choice.hz)} Hz (${p.choice.sensor?.name})"
        } + ".")
        events.changed()
        return null
    }

    /** Registration failed: undo everything (the Hub deletes the session folder). */
    private fun abortStart(r: Recording) {
        r.stopRequested = true
        try { sm?.unregisterListener(r.listener) } catch (_: Exception) {}
        closeOnSensorThread(r)
        if (!r.closed.await(500, TimeUnit.MILLISECONDS)) r.core.closeProducers()
        r.core.joinWriter(1000)
        for (st in r.core.streams) try { st.file.delete() } catch (_: Exception) {}
    }

    /** Close the buffers on the sensor thread, after any event already queued there. */
    private fun closeOnSensorThread(r: Recording) {
        val h = handler
        val posted = h != null && h.post { r.core.closeProducers(); r.closed.countDown() }
        if (!posted) { r.core.closeProducers(); r.closed.countDown() }
    }

    override fun requestStop() {
        val r = rec ?: return
        synchronized(r) {
            if (r.stopRequested) return
            r.stopNs = SystemClock.elapsedRealtimeNanos()
            r.stopRequested = true
        }
        try { sm?.unregisterListener(r.listener) } catch (_: Exception) {}
        closeOnSensorThread(r)
        events.changed()
    }

    /** How the synchronizer reads one phone file: quaternion kept unit, angles unwrapped, accelerometer into all_accel.csv. */
    internal fun syncSource(dir: File, sp: StreamSpec): SyncSource {
        val cols = sp.header.split(',').drop(1).map { name ->
            when {
                name in setOf("qw", "qx", "qy", "qz") -> ColSpec(name, ColMode.QUAT)
                name.endsWith("_deg") && name != "heading_accuracy_deg" -> ColSpec(name, ColMode.ANGLE_DEG)
                name == "heading_accuracy_deg" -> ColSpec(name, ColMode.NEAREST)
                else -> ColSpec(name, ColMode.SIGNAL, accel = sp.stream == PhoneStream.ACCEL && name in setOf("x_g", "y_g", "z_g"))
            }
        }
        return SyncSource(Kind.PHONE, "phone_" + sp.stream.key, File(dir, sp.stream.fileName), "t_s", cols)
    }

    override fun finish(s: SessionContext, progress: (String) -> Unit): EngineReport {
        val r = rec ?: return EngineReport(kind, false, null, "not recording", "The phone sensors were not recording.")
        try {
            requestStop()
            val stopNs = if (r.stopNs != 0L) r.stopNs else SystemClock.elapsedRealtimeNanos()
            progress("stopping sensors")
            var forcedClose = false
            if (!awaitQuietly(r.closed, 3000)) {
                //the sensor thread did not answer: close from here (a late event would be refused and counted)
                r.core.closeProducers()
                forcedClose = true
            }
            progress("writing files")
            var writerStalled = false
            var lastPending = Long.MAX_VALUE
            var lastMoveMs = SystemClock.elapsedRealtime()
            while (r.core.writerAlive) {
                try { r.core.joinWriter(500) } catch (_: InterruptedException) {}
                if (!r.core.writerAlive) break
                val pending = r.core.pending
                progress("writing files: $pending rows left")
                val now = SystemClock.elapsedRealtime()
                if (pending < lastPending) { lastPending = pending; lastMoveMs = now }
                else if (now - lastMoveMs > WRITER_STALL_MS) {
                    writerStalled = true
                    r.core.interruptWriter()
                    try { r.core.joinWriter(3000) } catch (_: InterruptedException) {}
                    break
                }
            }
            val results = r.core.results()
            val warnings = warningsFor(r, results, forcedClose, writerStalled)
            val failure = r.core.failure ?: if (writerStalled) "the writer stopped making progress" else null
            val lossless = results.isNotEmpty() && results.all { it.lossless } && failure == null
            val info = infoText(r, results, stopNs, lossless, failure, warnings)
            val dir = s.folder(Kind.PHONE)
            val infoOk = try { File(dir, "info.txt").writeText(info); true } catch (e: Exception) {
                events.warning("Phone: could not write info.txt (${e.message}).")
                false
            }
            for (w in warnings) events.warning("Phone: $w")
            val ok = infoOk && failure == null && results.none { it.error != null }
            val sources = results.filter { it.rows > 1 }.map { syncSource(dir, it.spec) }
            return EngineReport(kind, ok, lossless, PhoneText.summary(results, failure), info, sources)
        } catch (e: Exception) {
            events.warning("Phone: finishing failed (${e.message ?: e.javaClass.simpleName}).")
            return EngineReport(kind, false, null, "failed: ${e.message}", "Phone sensors: finishing failed (${e.message ?: e.javaClass.simpleName}).")
        } finally {
            synchronized(lock) { if (rec === r) rec = null }
            postApplyPreview()
            events.changed()
        }
    }

    private fun awaitQuietly(latch: CountDownLatch, ms: Long): Boolean =
        try { latch.await(ms, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) { latch.count == 0L }

    /** Problems worth a line in the log (and in info.txt). */
    private fun warningsFor(r: Recording, results: List<StreamResult>, forcedClose: Boolean, writerStalled: Boolean): List<String> {
        val out = ArrayList<String>()
        for ((i, res) in results.withIndex()) {
            val p = r.parts[i]
            val q = res.quality
            val name = p.choice.what
            if (q.samples == 0L) { out.add("the $name delivered no data."); continue }
            if (q.gaps > 0 && !res.derived) {
                out.add("$name: ${q.gaps} gap(s), about ${q.missing} samples missing, longest ${PhoneText.f(q.longestNs / 1e6, 1)} ms at t = ${PhoneText.t(q.longestAtNs, r.s.t0Nanos)} s.")
            }
            if (q.samples > 20 && q.rateHz < 0.9 * p.choice.hz) {
                val capped = p.choice.hz > 205 && q.rateHz in 180.0..220.0
                out.add("$name ran at ${PhoneText.f(q.rateHz, 1)} Hz, although ${PhoneText.hz(p.choice.hz)} Hz was requested." +
                    if (capped) " Android caps motion sensors at 200 Hz while the microphone is blocked in Quick settings (Android 12 and later): allow the microphone and record again." else "")
            }
            if (p.stalls > 0) out.add("$name stopped delivering ${p.stalls} time(s) for more than 1 s.")
            res.error?.let { out.add("$name: $it") }
        }
        if (forcedClose) out.add("the sensor thread did not respond to the stop request within 3 s, so the buffers were closed from the saving thread.")
        if (writerStalled) out.add("writing made no progress for 30 s and was abandoned, so the files are incomplete.")
        if (r.callbackErrors > 0) out.add("${r.callbackErrors} sensor event(s) could not be handled (${r.lastCallbackError}).")
        return out
    }

    //------------------------------------------------------------------ preview and chart
    /** Chart stream: the one Settings names if it is recorded (or would be), else the first chartable one. */
    private fun chartStream(ps: PhoneSettings, available: List<PhoneStream>): PhoneStream? {
        val want = when (ps.chart) {
            "gyro" -> PhoneStream.GYRO
            "orientation", "orient" -> PhoneStream.ORIENTATION
            else -> PhoneStream.ACCEL
        }
        val charted = available.filter { it != PhoneStream.MAG }
        return if (want in charted) want else charted.firstOrNull()
    }

    override fun live(): LiveSource? {
        val r = rec
        val c = settings()
        if (r != null) return traceOf(chartStream(c.phone, r.parts.map { it.choice.stream }))
        val stream = chartStream(c.phone, choices(c).filter { it.sensor != null }.map { it.stream })
        if (previewWanted && stream != previewStream) {
            //the chart was changed in Settings: move the preview (at most once a second, live() runs per frame)
            val now = SystemClock.elapsedRealtime()
            if (now - lastPreviewNudgeMs > 1000) { lastPreviewNudgeMs = now; postApplyPreview() }
        }
        return traceOf(stream)
    }

    @Volatile private var lastPreviewNudgeMs = 0L

    override fun setPreview(on: Boolean) {
        previewWanted = on
        if (sm == null) return
        sensorHandler()
        postApplyPreview()
    }

    private fun postApplyPreview() {
        val h = handler ?: return
        h.removeCallbacks(applyPreviewTask)
        h.post(applyPreviewTask)
    }

    /** The light listener that feeds the chart before Record. */
    private inner class Preview(val choice: Choice) {
        private var checked = false             //sensor thread only
        private var offsetNs = 0L
        val listener = object : SensorEventListener {
            override fun onSensorChanged(e: SensorEvent?) {
                if (e == null || rec != null) return    //a recording feeds the chart itself
                try {
                    if (!checked) { offsetNs = ClockCheck.offset(e.timestamp, SystemClock.elapsedRealtimeNanos()); checked = true }
                    val v = e.values ?: return
                    feedTrace(choice.stream, e.timestamp + offsetNs, v)
                } catch (_: Throwable) {}
            }
            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
        }
    }

    /** Sensor thread: run the preview listener exactly when it is wanted. */
    private fun applyPreview() {
        val sm = sm ?: return
        if (rec != null && preview == null) return      //recording, nothing to undo: no settings read on this thread
        synchronized(lock) {
            val c = settings()
            val want = previewWanted && rec == null && chosen && c.phoneOn
            val choice = if (!want) null else {
                val cs = choices(c).filter { it.sensor != null }
                val stream = chartStream(c.phone, cs.map { it.stream })
                cs.firstOrNull { it.stream == stream }
            }
            val cur = preview
            if (cur != null && (choice == null || cur.choice.sensor !== choice.sensor)) stopPreviewLocked()
            if (choice != null && preview == null) {
                traceOf(choice.stream)?.expect(1e6 / PREVIEW_PERIOD_US)   //this is the sensor thread
                val p = Preview(choice)
                val ok = try { sm.registerListener(p.listener, choice.sensor, PREVIEW_PERIOD_US, 0, handler) } catch (_: Exception) { false }
                if (ok) { preview = p; previewStream = choice.stream }
            }
        }
    }

    private fun stopPreviewLocked() {
        val p = preview ?: return
        try { sm?.unregisterListener(p.listener) } catch (_: Exception) {}
        preview = null
        previewStream = null
    }

    //------------------------------------------------------------------ texts
    private fun describe(s: Sensor): String {
        val top = if (s.minDelay > 0) "maximum ${PhoneText.hz(1e6 / s.minDelay)} Hz" else "on change"
        val fifo = if (s.fifoMaxEventCount > 0) "FIFO ${s.fifoMaxEventCount} events" else "no FIFO (no batching)"
        val wake = if (s.isWakeUpSensor) "wake-up" else "non-wake-up"
        return "${s.name} · ${s.vendor} · $top · $fifo · $wake"
    }

    /** Sensors this phone has for the chosen kinds, with names and top rates (for Settings). */
    fun sensorInfo(): String {
        if (sm == null) return "Android provided no sensor service."
        val rows = listOf(
            Sensor.TYPE_ACCELEROMETER to "Accelerometer",
            Sensor.TYPE_ACCELEROMETER_UNCALIBRATED to "Accelerometer, uncalibrated",
            Sensor.TYPE_GYROSCOPE to "Gyroscope",
            Sensor.TYPE_GYROSCOPE_UNCALIBRATED to "Gyroscope, uncalibrated",
            Sensor.TYPE_GAME_ROTATION_VECTOR to "Orientation, no compass (game rotation vector)",
            Sensor.TYPE_ROTATION_VECTOR to "Orientation with compass (rotation vector)",
            Sensor.TYPE_MAGNETIC_FIELD to "Magnetometer",
            Sensor.TYPE_STEP_DETECTOR to "Step detector",
        )
        return buildString {
            appendLine("$modelName (${Build.MANUFACTURER} ${Build.MODEL}), Android ${Build.VERSION.RELEASE}")
            for ((type, label) in rows) {
                val s = sensor(type)
                appendLine("$label: " + (if (s == null) "none" else describe(s)))
            }
            append("Above 200 Hz, Android requires the microphone to be allowed in Quick settings (Android 12 and later cap motion sensors at 200 Hz while it is blocked).")
        }
    }

    private fun units(stream: PhoneStream): String = when (stream) {
        PhoneStream.ACCEL -> "m/s^2"
        PhoneStream.GYRO -> "rad/s"
        PhoneStream.MAG -> "uT"
        PhoneStream.ORIENTATION -> "(unitless)"
    }

    /** Compares Rotation's Euler angles with Android's own SensorManager on a few rotations (once). */
    private val eulerCheck: String by lazy {
        try {
            val qs = listOf(floatArrayOf(0.1f, -0.3f, 0.2f), floatArrayOf(0.2f, 0.4f, -0.1f), floatArrayOf(0f, 0f, 0.7071068f), floatArrayOf(-0.6f, 0.1f, 0.3f))
            var worst = 0.0
            val r = DoubleArray(9); val e = DoubleArray(3)
            val rf = FloatArray(9); val ef = FloatArray(3)
            for (q in qs) {
                val w = Rotation.w(q[0].toDouble(), q[1].toDouble(), q[2].toDouble())
                val v = floatArrayOf(q[0], q[1], q[2], w.toFloat())
                SensorManager.getRotationMatrixFromVector(rf, v)
                SensorManager.getOrientation(rf, ef)
                Rotation.eulerDeg(v[0].toDouble(), v[1].toDouble(), v[2].toDouble(), v[3].toDouble(), r, e)
                for (k in 0..2) {
                    val d = abs(((Math.toDegrees(ef[k].toDouble()) - e[k] + 540.0) % 360.0) - 180.0)
                    worst = max(worst, d)
                }
            }
            if (worst < 0.001) "matches Android's SensorManager (largest difference ${PhoneText.f(worst, 6)} deg)"
            else "DIFFERS from Android's SensorManager by up to ${PhoneText.f(worst, 4)} deg"
        } catch (e: Exception) { "not checked (${e.message})" }
    }

    private fun infoText(r: Recording, results: List<StreamResult>, stopNs: Long, lossless: Boolean,
                         failure: String?, warnings: List<String>): String = buildString {
        val s = r.s
        val t0 = s.t0Nanos
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS Z", Locale.US)
        appendLine("Quadruple Recorder: phone sensors")
        appendLine("phone: ${Build.MANUFACTURER} ${Build.MODEL} ($modelName), Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
        appendLine("session: ${s.name}, recording started ${fmt.format(Date(s.wallMsAtT0))} (phone clock), stop requested at t = ${PhoneText.t(stopNs, t0)} s")
        appendLine("summary: ${PhoneText.summary(results, failure)}")
        appendLine()
        appendLine("RESULT: " + if (lossless) "lossless: no gap in any chosen sensor's timestamps, and every delivered sample is a row." else "NOT LOSSLESS (see below).")
        failure?.let { appendLine("  writer: $it") }
        for (w in warnings) appendLine("  $w")
        appendLine()

        appendLine("TIME")
        appendLine("  t_s = (event timestamp - t0) / 1e9, seconds with 9 decimals.")
        appendLine("  t0 = SystemClock.elapsedRealtimeNanos() at the start of the recording (the moment Record started the devices,")
        appendLine("  after the countdown when one was set). Every device's raw file counts from it. The synchronized files (synced/)")
        appendLine("  count from their own sample 0 instead.")
        appendLine("  The event timestamp is the sample time set by the sensor driver, not the time the app received it.")
        appendLine("  Rows are in the order Android delivered them. Every delivered event is one row, including any event shortly before t = 0.")
        for (p in r.parts) {
            val d = p.firstDelayNs
            val line = when {
                d == Long.MIN_VALUE -> "no event, clock not checked"
                p.offsetNs == 0L -> "timestamps on elapsedRealtimeNanos (first event delivered ${PhoneText.f(d / 1e6, 3)} ms after its timestamp)"
                else -> "timestamps differed from elapsedRealtimeNanos by ${PhoneText.f(d / 1e9, 3)} s at the first event: " +
                    "an offset of ${p.offsetNs} ns (measured, includes the delivery delay) was added to every timestamp"
            }
            appendLine("  ${p.choice.stream.key}: $line")
        }
        appendLine()

        appendLine("AXES AND UNITS")
        appendLine("  Android device axes: x to the right, y up along the screen, z out of the screen (towards the user).")
        appendLine("  Phone flat on its back, screen up, at rest: accelerometer z = +1 g (it measures the reaction to gravity).")
        appendLine("  Gyroscope: rad/s, positive counter-clockwise about each axis (right-hand rule).")
        appendLine()

        appendLine("FILES (this folder, raw/phone/ of the session)")
        for (res in results) {
            val sp = res.spec
            appendLine("  ${sp.stream.fileName}: ${sp.header}")
            when (sp.stream) {
                PhoneStream.ACCEL -> {
                    appendLine("    acceleration including gravity, in g (Android's m/s^2 divided by 9.80665), 7 decimals.")
                    if (sp.extra) appendLine("    uncalibrated: x_g, y_g, z_g without Android's bias removal. bias_x_g, bias_y_g, bias_z_g = Android's bias estimate (calibrated = x_g - bias_x_g).")
                }
                PhoneStream.GYRO -> {
                    appendLine("    angular rate in rad/s, 7 decimals.")
                    if (sp.extra) appendLine("    uncalibrated: x_rad_s, y_rad_s, z_rad_s without drift removal. drift_x_rad_s, drift_y_rad_s, drift_z_rad_s = Android's drift estimate (calibrated = x - drift_x).")
                }
                PhoneStream.ORIENTATION -> {
                    if (sp.extra) appendLine("    rotation vector (accelerometer + gyroscope + compass): world frame x = east, y = magnetic north, z = up.")
                    else appendLine("    game rotation vector (accelerometer + gyroscope, no compass): world z = up, the heading (yaw) zero is arbitrary, no magnetic jumps.")
                    appendLine("    qw, qx, qy, qz: unit quaternion rotating device axes into world axes (qw from the sensor, or computed as sqrt(1 - qx^2 - qy^2 - qz^2) if missing), 7 decimals.")
                    appendLine("    yaw_deg, pitch_deg, roll_deg: SensorManager.getOrientation of the same rotation, 4 decimals.")
                    appendLine("      yaw (azimuth) = rotation about -z, increases clockwise as seen from above like a compass heading, -180..180.")
                    appendLine("      pitch = rotation about -x, positive when the top edge tips down, -90..90.")
                    appendLine("      roll = rotation about y, positive when the right edge tips down, -180..180.")
                    if (sp.extra) appendLine("    heading_accuracy_deg: Android's estimated heading accuracy (NaN when none is provided), 3 decimals.")
                }
                PhoneStream.MAG -> appendLine("    magnetic field in microtesla (uT), calibrated by Android (hard iron removed), 4 decimals.")
            }
        }
        appendLine("  info.txt: this file.")
        appendLine()

        appendLine("SENSORS")
        for ((i, res) in results.withIndex()) {
            val p = r.parts[i]
            val ch = p.choice
            val sn = ch.sensor
            appendLine("  ${res.spec.stream.key}: ${ch.what}")
            if (sn != null) {
                val u = units(ch.stream)
                val inG = if (ch.stream == PhoneStream.ACCEL) " (${PhoneText.f(sn.resolution / G, 8)} g)" else ""
                val rangeG = if (ch.stream == PhoneStream.ACCEL) " (+-${PhoneText.f(sn.maximumRange / G, 2)} g)" else ""
                appendLine("    ${sn.name}, ${sn.vendor}, version ${sn.version}, Android type ${sn.stringType}")
                appendLine("    resolution ${sn.resolution} $u$inG, max range +-${sn.maximumRange} $u$rangeG")
                appendLine("    maximum rate " + (if (sn.minDelay > 0) "${PhoneText.f(1e6 / sn.minDelay, 1)} Hz (min delay ${sn.minDelay} us)" else "not given") +
                    (if (sn.maxDelay > 0) ", slowest ${PhoneText.f(1e6 / sn.maxDelay, 2)} Hz" else "") +
                    ", FIFO ${sn.fifoReservedEventCount} reserved / ${sn.fifoMaxEventCount} max events" +
                    (if (sn.fifoMaxEventCount == 0) " (no batching)" else "") +
                    ", " + (if (sn.isWakeUpSensor) "wake-up" else "non-wake-up"))
            }
            appendLine("    requested ${PhoneText.f(ch.hz, 1)} Hz (setting ${PhoneText.hz(ch.settingHz)} Hz" +
                (if (ch.topHz > 0 && ch.topHz < ch.settingHz) ", sensor maximum ${PhoneText.hz(ch.topHz)} Hz" else "") +
                "): sampling period ${ch.periodUs} us, max report latency 0 (no batching)")
            for (l in PhoneText.qualityLines(res, t0)) appendLine("    $l")
            val acc = synchronized(p.accuracyLog) { p.accuracyLog.toList() }
            if (acc.isNotEmpty()) appendLine("    accuracy reported by Android: " + acc.joinToString(", "))
        }
        appendLine()

        appendLine("RECORDING")
        appendLine("  The listeners run on their own thread (priority $sensorThreadPriority), and each event is only copied there.")
        appendLine("  A separate thread writes the files (64 KB buffers, flushed about every second).")
        appendLine("  The CPU was held awake for the whole recording (partial wake lock): this phone's motion sensors have no FIFO.")
        appendLine("  Quaternion-to-Euler conversion: $eulerCheck.")
        appendLine("  Gap rule: an interval (rounded to 1 us) longer than ${IntervalStats.GAP_FACTOR} x the median interval of that sensor.")
    }
}
