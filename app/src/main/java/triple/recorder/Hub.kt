package triple.recorder

import android.content.Context
import android.media.AudioManager
import android.media.ToneGenerator
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Log
import triple.recorder.phone.PhoneEngine
import triple.recorder.ring.RingEngine
import triple.recorder.yost.YostEngine
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

const val TAG = "TRIPLE"

/** What the screen hears from the Hub. Called on any thread. */
interface HubListener {
    /** Something changed (phase, a device's status): redraw. */
    fun changed()
    fun logLine(line: String, warn: Boolean)
    /** A recording was saved (ok) or could not be copied to Documents (not ok). */
    fun saved(session: String, reports: List<EngineReport>, files: List<Uri>, ok: Boolean)
}

/**
 * The one place that starts and stops every device type together. It lives outside the screen,
 * so recordings go on with the screen off or the activity rebuilt (the foreground service keeps
 * the process alive).
 *
 * Record: every taking-part engine starts at once on one clock (t = 0 is the press). Stop: every
 * engine stops, then each finishes in parallel (the Yost sensors download their onboard files),
 * then session.txt and log.txt are written and the session is copied to Documents/<folder>.
 */
object Hub : EngineEvents {
    enum class Phase { IDLE, STARTING, RECORDING, SAVING }

    @Volatile var phase = Phase.IDLE; private set
    @Volatile var listener: HubListener? = null
    @Volatile private var app: Context? = null

    lateinit var yost: YostEngine; private set
    lateinit var ring: RingEngine; private set
    lateinit var phone: PhoneEngine; private set
    val engines: List<DeviceEngine> get() = listOf(yost, ring, phone)
    val ready get() = app != null

    @Volatile var scanning = false; private set
    private var scanner: Scanner? = null
    private val main = Handler(Looper.getMainLooper())

    @Volatile var session: SessionContext? = null; private set
    /** Engines taking part in the current recording. */
    @Volatile var parts: List<DeviceEngine> = emptyList(); private set
    /** elapsedRealtimeNanos when every taking-part engine was recording (0 = not yet). */
    @Volatile var allRecordingNanos = 0L; private set
    /** Saving progress, one line per kind. */
    @Volatile var progress: Map<Kind, String> = emptyMap(); private set
    /** Run-only duration (debug hook); null = from Settings. */
    @Volatile var durationOverrideS: Double? = null
    @Volatile var durationS = 0.0; private set

    @Volatile var lastSession = ""; private set
    @Volatile var lastFolder = ""; private set
    @Volatile var lastReports: List<EngineReport> = emptyList(); private set
    @Volatile var lastFiles: List<Uri> = emptyList(); private set
    /** The last session reached Documents (false: it is still in the app's storage). */
    @Volatile var lastSaveOk = true; private set
    /** Fixed at Record, so a change made in Settings during a recording applies to the next one. */
    @Volatile private var sessionFolder = "Triple_Recorder"
    @Volatile private var sessionTest = ""
    @Volatile private var sessionRun = 0

    private val logLines = ArrayList<String>()
    private var tone: ToneGenerator? = null

    //------------------------------------------------------------------ setup
    fun init(ctx: Context) {
        if (app != null) return                 //fast path: never waits behind a starting recording
        synchronized(this) {
            if (app != null) return
            val a = ctx.applicationContext
            yost = YostEngine(a, this)
            ring = RingEngine(a, this)
            phone = PhoneEngine(a, this)
            app = a                              //only once the engines exist
            recoverLeftovers(a)
        }
    }

    fun settings(): AppSettings = AppSettings.load(app!!)

    fun enabled(k: Kind): Boolean {
        val s = settings()
        return when (k) { Kind.YOST -> s.yostOn; Kind.RING -> s.ringOn; Kind.PHONE -> s.phoneOn }
    }

    /** Engines that would take part in Record now. */
    fun takingPart(): List<DeviceEngine> = engines.filter { enabled(it.kind) && it.active }

    //------------------------------------------------------------------ EngineEvents
    private fun stamp() = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())

    private fun log(level: String, text: String) {
        Log.i(TAG, "[$level] $text")
        val line = "${stamp()} [$level] $text"
        synchronized(logLines) { logLines.add(line); if (logLines.size > 5000) logLines.removeAt(0) }
        listener?.logLine(line, level == "WARN")
    }

    override fun info(text: String) = log("INFO", text)
    override fun warning(text: String) = log("WARN", text)
    override fun changed() { listener?.changed() }
    override fun alert(text: String) {
        warning(text)
        if (app == null || !settings().alerts) return
        try {
            if (tone == null) tone = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 90)
            tone?.startTone(ToneGenerator.TONE_PROP_BEEP2, 400)
        } catch (_: Exception) {}
        try {
            app?.getSystemService(Vibrator::class.java)?.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 250, 150, 250), -1))
        } catch (_: Exception) {}
    }

    fun logSnapshot(): List<String> = synchronized(logLines) { ArrayList(logLines) }

    //------------------------------------------------------------------ scan / connect
    /** One Bluetooth scan for all device types. Returns a problem or null. */
    fun scan(ctx: Context, seconds: Int = 8): String? {
        init(ctx)
        if (phase != Phase.IDLE) return "Not while recording."
        val sc = scanner ?: Scanner(ctx.applicationContext).also { scanner = it }
        if (!sc.bluetoothOn) return "Bluetooth is off. Switch it on, then Scan."
        engines.forEach { it.scanStarted() }
        if (scanning) {
            //already scanning: extend it instead of restarting (Android silently refuses a 5th start within 30 s)
            main.removeCallbacksAndMessages("scan")
            main.postAtTime({ stopScan() }, "scan", SystemClock.uptimeMillis() + seconds * 1000L)
            return null
        }
        try {
            sc.start(onFound = { address, name, rssi ->
                for (e in engines) if (enabled(e.kind) && e.offer(address, name, rssi)) { changed(); break }
            }, onFailed = { code ->
                warning("Bluetooth scan failed (Android error $code). Wait half a minute, then Scan again.")
                main.post { stopScan() }
            })
        } catch (e: Exception) { return "Scan failed: ${e.message}" }
        scanning = true
        changed()
        main.removeCallbacksAndMessages("scan")
        main.postAtTime({ stopScan() }, "scan", SystemClock.uptimeMillis() + seconds * 1000L)
        return null
    }

    fun stopScan() {
        scanner?.stop()
        if (scanning) { scanning = false; changed() }
    }

    val anyConnected: Boolean get() = ready && engines.any { it.connected }

    /** Hold every chosen device connected (Yost: checked and held up to the link limit; ring: held). */
    fun connect(ctx: Context) {
        init(ctx)
        if (phase != Phase.IDLE) return
        stopScan()
        for (e in engines) if (enabled(e.kind)) try { e.connect() } catch (x: Exception) { warning("${e.kind.label}: ${x.message}") }
        if (anyConnected) FieldService.start(ctx)        //only when something is held
        changed()
    }

    fun disconnect(ctx: Context) {
        if (phase != Phase.IDLE || !ready) return
        for (e in engines) try { e.disconnect() } catch (x: Exception) { warning("${e.kind.label}: ${x.message}") }
        stopServiceWhenFree(ctx.applicationContext, 60)
        changed()
    }

    /** Stop the foreground service once nothing is held any more (checked every second, letting go can take a while). */
    private fun stopServiceWhenFree(a: Context, triesLeft: Int) {
        main.postDelayed({
            if (phase != Phase.IDLE) return@postDelayed
            if (!anyConnected) FieldService.stop(a) else if (triesLeft > 0) stopServiceWhenFree(a, triesLeft - 1)
        }, 1000)
    }

    fun setPreview(on: Boolean) { if (ready) engines.forEach { try { it.setPreview(on) } catch (_: Exception) {} } }

    /** Why Record cannot start now, or null. */
    fun notReadyReason(): String? {
        if (!ready) return "Starting up."
        if (phase != Phase.IDLE) return if (phase == Phase.SAVING) "Still saving the last recording." else "A recording is running."
        val parts = takingPart()
        if (parts.isEmpty()) return "No device to record. Press Scan, then Connect, or switch the phone sensors on in Settings."
        for (e in parts) e.notReadyReason()?.let { return "${e.kind.label}: $it" }
        return null
    }

    //------------------------------------------------------------------ record
    /** Start every taking-part device at once. Returns null when started, otherwise why not (nothing started). */
    fun record(ctx: Context): String? {
        init(ctx)
        val a = ctx.applicationContext
        synchronized(this) {
            notReadyReason()?.let { return it }
            stopScan()
            val s = settings()
            val list = takingPart()
            val name = s.sessionName(SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(Date()))
            val dir = File(a.filesDir, "active/$name")
            dir.deleteRecursively()
            dir.mkdirs()
            synchronized(logLines) { logLines.clear() }
            durationS = durationOverrideS ?: s.durationS
            sessionFolder = AppSettings.cleanFolder(s.folder)
            sessionTest = AppSettings.cleanName(s.testName)
            sessionRun = s.runNumber
            sessionNote = s.note.trim()
            synchronized(marks) { marks.clear() }
            lastSync = null
            val t0 = SystemClock.elapsedRealtimeNanos()
            val sc = SessionContext(name, dir, t0, System.currentTimeMillis(), this)
            session = sc
            parts = list
            allRecordingNanos = 0L
            progress = emptyMap()
            phase = Phase.STARTING
            FieldService.start(a)
            FieldService.setAwake(true)
            info("Session $name: " + list.joinToString(" + ") { it.kind.label } +
                 (if (durationS > 0) ", stops by itself ${AppSettings.fmt(durationS)} s after every device records." else ", until Stop."))
            //Yost first: its sensors need a few round trips each, on their own threads. The ring's stream
            //waits until every other engine's Bluetooth start-up is over (radioQuiet): measured on the
            //Galaxy A26, a streaming ring loses samples while other links are busy.
            val started = ArrayList<DeviceEngine>()
            //decided before anything starts: engines report radioQuiet = true until their start begins
            val ringWaits = list.any { it.kind == Kind.RING } && list.any { it.kind == Kind.YOST }
            pendingRing = if (ringWaits) list.first { it.kind == Kind.RING } else null
            pendingSince = t0
            if (ringWaits) info("Ring: its stream starts once the Yost sensors are started.")
            for (e in list.sortedBy { it.kind.ordinal }) {
                if (e === pendingRing) continue
                val problem = try { e.start(sc) } catch (x: Exception) { x.message ?: x.javaClass.simpleName }
                if (problem != null) {
                    warning("${e.kind.label} could not start: $problem. Nothing was recorded.")
                    for (o in started) try { o.requestStop() } catch (_: Exception) {}
                    //SAVING until the started devices are stopped again: Connect, Disconnect and Record wait for it
                    phase = Phase.SAVING
                    session = null
                    pendingRing = null
                    thread(name = "abort") {
                        for (o in started) try { o.finish(sc) {} } catch (_: Exception) {}
                        dir.deleteRecursively()
                        phase = Phase.IDLE
                        if (anyConnected) FieldService.setAwake(false) else FieldService.stop(a)
                        changed()
                    }
                    changed()
                    return "${e.kind.label}: $problem"
                }
                started.add(e)
            }
            changed()
            thread(name = "watch") { watch(a, sc) }
            return null
        }
    }

    /** Start the waiting ring stream once every other engine is quiet (or after 3 min, with a warning). */
    private fun startPendingRing(sc: SessionContext, now: Long) {
        val r = pendingRing ?: return
        val others = parts.filter { it !== r }
        val quiet = others.all { it.radioQuiet }
        val tooLong = now - pendingSince > 180_000_000_000L
        if (!quiet && !tooLong) return
        synchronized(this) {
            if (pendingRing !== r || session !== sc || phase != Phase.STARTING) return
            pendingRing = null
        }
        if (!quiet) warning("Ring: the other devices were still starting after 3 min; its stream starts now anyway.")
        val problem = try { r.start(sc) } catch (x: Exception) { x.message ?: x.javaClass.simpleName }
        if (problem != null) {
            synchronized(this) { parts = parts.filter { it !== r } }
            alert("Ring could not start: $problem. The other devices go on recording.")
        } else info(String.format(Locale.US, "Ring: stream started at t = %.2f s.", (SystemClock.elapsedRealtimeNanos() - sc.t0Nanos) / 1e9))
        changed()
    }

    /** Marks the moment every device records, auto-stops, keeps the notification current. */
    private fun watch(ctx: Context, sc: SessionContext) {
        var lastNote = 0L
        var fgChecked = false
        while (session === sc && (phase == Phase.STARTING || phase == Phase.RECORDING)) {
            Thread.sleep(200)
            if (session !== sc) break
            val now = SystemClock.elapsedRealtimeNanos()
            startPendingRing(sc, now)
            var marked = false
            synchronized(this) {
                //only from STARTING: a Stop pressed meanwhile (SAVING) must never be turned back into RECORDING
                if (session === sc && phase == Phase.STARTING && allRecordingNanos == 0L && parts.all { it.allRecording }) {
                    allRecordingNanos = now
                    phase = Phase.RECORDING
                    marked = true
                }
            }
            if (marked) {
                info(String.format(Locale.US, "Every device is recording (t = %.2f s).", (now - sc.t0Nanos) / 1e9))
                cue(1)
                changed()
            }
            if (!fgChecked && now - sc.t0Nanos > 1_500_000_000L) {
                fgChecked = true
                FieldService.foregroundProblem?.let {
                    alert("Android did not let the app run in the background ($it). Keep the screen on until Stop, or the phone's sensors may stop.")
                }
            }
            if (durationS > 0 && allRecordingNanos > 0 && (now - allRecordingNanos) / 1e9 >= durationS) {
                info("Duration reached: ${AppSettings.fmt(durationS)} s.")
                stop(ctx, byDuration = true)
                break
            }
            if (System.currentTimeMillis() - lastNote > 2000) {
                lastNote = System.currentTimeMillis()
                val secs = (now - sc.t0Nanos) / 1_000_000_000L
                FieldService.update(ctx, String.format(Locale.US, "%d:%02d  ", secs / 60, secs % 60) +
                    parts.joinToString("  ·  ") { e -> "${e.kind.label}: " + e.statuses().filter { it.chosen }.joinToString(", ") { it.state } })
            }
        }
    }

    /** Stop every device, download, write and copy the session. Returns at once; saving runs on its own thread. */
    @Volatile private var stoppedByDuration = false
    /** Marks of the current recording (Mark button / hammer taps): session time in ns and a label. */
    private val marks = ArrayList<Pair<Long, String>>()
    /** Marks made so far in the current recording. */
    val markCount: Int get() = synchronized(marks) { marks.size }
    /** The note and settings fixed at Record for session.txt. */
    @Volatile private var sessionNote = ""
    /** The synchronized files of the last session (null: none written). */
    @Volatile var lastSync: Synchronizer.Result? = null; private set

    /**
     * Mark this moment (a hammer tap, the start of a walk...): written to markers.csv with its session time and, in the
     * synchronized files, its sample number. Returns the session time in s, or null when nothing is recording.
     */
    fun mark(label: String = "mark"): Double? {
        val sc = session ?: return null
        if (phase != Phase.STARTING && phase != Phase.RECORDING) return null
        val now = SystemClock.elapsedRealtimeNanos()
        val n = synchronized(marks) { marks.add((now - sc.t0Nanos) to label.ifBlank { "mark" }); marks.size }
        val t = (now - sc.t0Nanos) / 1e9
        info(String.format(Locale.US, "Mark %d (%s) at t = %.3f s.", n, label.ifBlank { "mark" }, t))
        changed()
        return t
    }

    private fun cue(times: Int) {
        if (app == null || !settings().cues) return
        try {
            if (tone == null) tone = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 90)
            tone?.startTone(if (times > 1) ToneGenerator.TONE_PROP_BEEP2 else ToneGenerator.TONE_PROP_BEEP, if (times > 1) 500 else 250)
        } catch (_: Exception) {}
    }

    /** The ring, while its stream waits for the other engines' Bluetooth start-up (null otherwise). */
    @Volatile private var pendingRing: DeviceEngine? = null
    @Volatile private var pendingSince = 0L

    fun stop(ctx: Context, byDuration: Boolean = false) {
        val a = ctx.applicationContext
        val sc: SessionContext
        val list: List<DeviceEngine>
        synchronized(this) {
            if (phase != Phase.STARTING && phase != Phase.RECORDING) return
            sc = session ?: return
            phase = Phase.SAVING
            stoppedByDuration = byDuration
            pendingRing?.let { r -> pendingRing = null; parts = parts.filter { it !== r }; info("Ring: not started (Stop came first).") }
            list = parts
        }
        val stopNanos = SystemClock.elapsedRealtimeNanos()
        info(String.format(Locale.US, if (byDuration) "Stopped by the duration at t = %.2f s." else "Stop pressed at t = %.2f s.", (stopNanos - sc.t0Nanos) / 1e9))
        FieldService.update(a, "Saving ${sc.name}: stopping the devices")
        cue(2)
        changed()
        thread(name = "stop") {
            //Stream-type devices (ring, phone) stop first; engines that reconnect at Stop (Yost) go after the
            //ring has stopped streaming, so their Bluetooth work never costs the ring samples.
            val first = list.filter { it.kind == Kind.RING || it.kind == Kind.PHONE }
            val later = list - first.toSet()
            for (e in first) try { e.requestStop() } catch (x: Exception) { warning("${e.kind.label}: ${x.message}") }
            val reports = arrayOfNulls<EngineReport>(list.size)
            fun finishOn(e: DeviceEngine): Thread {
                val i = list.indexOf(e)
                return thread(name = "finish-${e.kind.folder}") {
                    reports[i] = try {
                        e.finish(sc) { p -> setProgress(e.kind, p) }
                    } catch (x: Exception) {
                        warning("${e.kind.label}: finishing failed (${x.message ?: x.javaClass.simpleName}).")
                        EngineReport(e.kind, false, null, "failed: ${x.message}", "failed: ${x.message ?: x.javaClass.simpleName}")
                    }
                    setProgress(e.kind, "done")
                }
            }
            val firstWorkers = first.map { finishOn(it) }
            //the ring's stream is off once its finish has joined the sessions (seconds); wait for that, at most 20 s
            first.filter { it.kind == Kind.RING }.forEach { r -> firstWorkers[first.indexOf(r)].join(20_000) }
            for (e in later) try { e.requestStop() } catch (x: Exception) { warning("${e.kind.label}: ${x.message}") }
            val workers = firstWorkers + later.map { finishOn(it) }
            workers.forEach { it.join() }
            val done = reports.filterNotNull()
            for (r in done) info("${r.kind.label}: ${r.summary}")
            val markList = synchronized(marks) { marks.map { it.first / 1e9 to it.second } }
            try {
                if (markList.isNotEmpty()) File(sc.dir, "raw").also { it.mkdirs() }.let { d ->
                    File(d, "markers.csv").writeText("mark,label,t_s\n" + markList.withIndex().joinToString("") { (i, m) ->
                        String.format(Locale.US, "%d,%s,%.6f\n", i + 1, m.second.replace(',', ' '), m.first) })
                }
            } catch (x: Exception) { warning("Could not write markers.csv: ${x.message}") }
            //every device on one grid starting at 0 (synced/), from the files as recorded (raw/)
            val st = settings()
            val sync = if (st.syncOn) try {
                setProgress(Kind.PHONE, "synchronizing")
                Synchronizer.run(sc, done, markList, st.syncHz) { info(it) }
            } catch (x: Throwable) { warning("Could not write the synchronized files: ${x.message ?: x.javaClass.simpleName}"); null } else null
            lastSync = sync
            try { File(sc.dir, "session.txt").writeText(sessionText(sc, done, stopNanos, sync, markList)) }
            catch (x: Exception) { warning("Could not write session.txt: ${x.message}") }
            synchronized(logLines) { try { File(sc.dir, "log.txt").writeText(logLines.joinToString("\n") + "\n") } catch (_: Exception) {} }
            val folder = sessionFolder
            val (files, ok) = export(a, sc.dir, "$folder/${sc.name}")
            //count the run up only if the test name and run are still the ones this recording used
            val now = settings()
            if (now.autoRun && sessionTest.isNotEmpty() && AppSettings.cleanName(now.testName) == sessionTest && now.runNumber == sessionRun) {
                now.runNumber = sessionRun + 1
                AppSettings.save(a, now)
            }
            lastSession = sc.name
            lastFolder = folder
            lastReports = done
            lastFiles = files
            lastSaveOk = ok
            try { History.add(a, History.Entry(sc.name, folder, sc.wallMsAtT0, (stopNanos - sc.t0Nanos) / 1e9, done.map { it.kind.label to it.lossless },
                done.map { it.kind.label to it.summary }, files.map { it.toString() }, ok, sync?.rows ?: 0, markList.size)) } catch (_: Exception) {}
            session = null
            parts = emptyList()
            progress = emptyMap()
            phase = Phase.IDLE
            if (anyConnected) { FieldService.setAwake(false); FieldService.update(a, "Devices connected. Saved ${sc.name}.") }
            else FieldService.stop(a)
            listener?.saved(sc.name, done, files, ok)
            changed()
        }
    }

    private fun setProgress(k: Kind, text: String) {
        progress = progress + (k to text)
        changed()
    }

    private fun sessionText(sc: SessionContext, reports: List<EngineReport>, stopNanos: Long, sync: Synchronizer.Result?,
                            markList: List<Pair<Double, String>>): String = buildString {
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS Z", Locale.US)
        appendLine("Triple Recorder session ${sc.name}")
        appendLine("started: ${fmt.format(Date(sc.wallMsAtT0))} (phone clock)")
        appendLine("time zero: every t_s column in every file counts from the moment Record was pressed (t = 0),")
        appendLine("           on the phone's elapsed-time clock; all devices share it.")
        if (allRecordingNanos > 0) appendLine(String.format(Locale.US, "every device recording from t = %.3f s", (allRecordingNanos - sc.t0Nanos) / 1e9))
        appendLine(String.format(Locale.US, (if (stoppedByDuration) "stopped by the duration" else "Stop pressed") + " at t = %.3f s", (stopNanos - sc.t0Nanos) / 1e9))
        appendLine("duration setting: " + if (durationS > 0) "${AppSettings.fmt(durationS)} s after every device recorded" else "until Stop")
        appendLine("(the 'every device recording' moment is checked every 0.2 s)")
        appendLine("app: Triple Recorder ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}); phone ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}")
        if (sessionNote.isNotEmpty()) appendLine("note: $sessionNote")
        appendLine()
        appendLine("SYNCHRONIZED FILES (synced/)")
        if (sync == null) appendLine("  not written" + if (settings().syncOn) " (see log.txt)" else " (switched off in Settings)")
        else appendLine(sync.lines.trimEnd().prependIndent("  "))
        if (markList.isNotEmpty()) {
            appendLine()
            appendLine("MARKS (raw/markers.csv" + (if (sync != null) ", synced/markers.csv" else "") + ")")
            for ((i, m) in markList.withIndex()) appendLine(String.format(Locale.US, "  %d %s: t = %.3f s", i + 1, m.second, m.first) +
                (sync?.let { String.format(Locale.US, " -> synced sample %d (%.2f s)", Math.round((m.first - it.startS) * it.hz), m.first - it.startS) } ?: ""))
        }
        appendLine()
        appendLine("RESULT")
        for (r in reports) appendLine("  ${r.kind.label}: " + when (r.lossless) { true -> "lossless"; false -> "SAMPLES LOST"; null -> "not checked" } + " - ${r.summary}")
        for (r in reports) {
            appendLine()
            appendLine("== ${r.kind.label} (folder ${r.kind.folder}/) ==")
            appendLine(r.details.trimEnd())
        }
    }

    /** Copy a finished session from app storage to Documents/<folder>/<session>, then delete the copy. */
    private fun export(ctx: Context, dir: File, rel: String): Pair<List<Uri>, Boolean> = try {
        val uris = Storage.exportDir(ctx, dir, rel)
        dir.deleteRecursively()
        info("Saved to Documents/$rel (${uris.size} files).")
        uris to true
    } catch (e: Exception) {
        warning("Could not copy to Documents: ${e.message}. The data are still in the app's storage and will be copied when the app opens next.")
        emptyList<Uri>() to false
    }

    /** A session that never reached the end of saving (app killed, phone restarted) is copied out now. */
    private fun recoverLeftovers(ctx: Context) {
        val dirs = File(ctx.filesDir, "active").listFiles()?.filter { it.isDirectory } ?: return
        if (dirs.isEmpty()) return
        val folder = AppSettings.cleanFolder(AppSettings.load(ctx).folder)
        thread(name = "recover") {
            for (d in dirs) {
                val name = d.name + "_recovered"
                try {
                    val uris = Storage.exportDir(ctx, d, "$folder/$name")
                    d.deleteRecursively()
                    lastSession = name; lastFolder = folder; lastFiles = uris; lastSaveOk = true
                    warning("Recovered an unfinished recording: Documents/$folder/$name. Yost recordings of it are still on the sensors (/DATA).")
                } catch (e: Exception) {
                    warning("Could not recover ${d.name}: ${e.message}")
                }
            }
            changed()
        }
    }
}
