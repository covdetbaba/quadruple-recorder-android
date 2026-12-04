package triple.recorder

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import triple.recorder.phone.PhoneEngine
import triple.recorder.ring.RingEngine
import triple.recorder.watch.WatchEngine
import triple.recorder.yost.YostEngine
import java.io.File
import java.io.FileOutputStream
import java.io.Writer
import java.nio.file.Files
import java.nio.file.StandardCopyOption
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
    /** A recording was saved (ok) or could not be copied to Documents (not ok). Also called when the recovery copied it later. */
    fun saved(session: String, reports: List<EngineReport>, files: List<Uri>, ok: Boolean)
}

/**
 * The one place that starts and stops every device type together. It lives outside the screen,
 * so recordings go on with the screen off or the activity rebuilt (the foreground service keeps
 * the process alive).
 *
 * Record: every taking-part engine starts at once on one clock (t = 0 is the start of the recording: the moment
 * Record starts the devices, after the countdown when one is set). Stop: every engine stops, then each finishes in
 * parallel (the Yost sensors download their onboard files, the phone fetches the watch's file), then the synchronized
 * files, session.txt and log.txt are written and the session is copied to Documents/<folder>.
 *
 * What a recording the app does not live to save keeps (app killed, phone restarted): session.txt is written at
 * Record and again once every device has finished, and log.txt and raw/markers.csv grow line by line. The next start
 * of the app (or of any of its screens) copies the folder to Documents/<folder>/<name>_recovered and lists it in History.
 */
object Hub : EngineEvents {
    enum class Phase { IDLE, STARTING, RECORDING, SAVING }

    @Volatile var phase = Phase.IDLE; private set
    @Volatile var listener: HubListener? = null
    @Volatile private var app: Context? = null

    lateinit var yost: YostEngine; private set
    lateinit var ring: RingEngine; private set
    lateinit var phone: PhoneEngine; private set
    lateinit var watch: WatchEngine; private set
    val engines: List<DeviceEngine> get() = listOf(yost, ring, phone, watch)
    val ready get() = app != null

    @Volatile var scanning = false; private set
    private var scanner: Scanner? = null
    private val main = Handler(Looper.getMainLooper())

    @Volatile var session: SessionContext? = null; private set
    /** Engines taking part in the current recording. */
    @Volatile var parts: List<DeviceEngine> = emptyList(); private set
    /** elapsedRealtimeNanos when every taking-part engine was recording (0 = not yet). */
    @Volatile var allRecordingNanos = 0L; private set
    /** Saving progress, one line per kind (the devices' own steps, while the Hub's are in [saveStep]). */
    private val progressLines = ProgressLines()
    val progress: Map<Kind, String> get() = progressLines.map
    /**
     * What the Hub itself does while saving, once the devices are done: "synchronizing", "writing session.txt",
     * "copying to Documents" (null: nothing of its own now).
     */
    @Volatile var saveStep: String? = null; private set
    /** Run-only duration (debug hook). null = from Settings. */
    @Volatile var durationOverrideS: Double? = null
    @Volatile var durationS = 0.0; private set

    //---- the last saved recording, for the result card. A Record that fails to start leaves all of it as it was
    @Volatile var lastSession = ""; private set
    @Volatile var lastFolder = ""; private set
    @Volatile var lastReports: List<EngineReport> = emptyList(); private set
    @Volatile var lastFiles: List<Uri> = emptyList(); private set
    /** The last session reached Documents (false: it is still in the app's storage). */
    @Volatile var lastSaveOk = true; private set
    /** The synchronized files of the last session (null: none written). */
    @Volatile var lastSync: Synchronizer.Result? = null; private set
    /**
     * Why the last session has no synchronized files, in a few words ("not written: the devices recorded together for
     * too short a time"). null when they were written (problems: lastSync.problems) or switched off. Set at every save.
     */
    @Volatile var lastSyncNote: String? = null; private set
    /** Marks of the last saved session. */
    @Volatile var lastMarkCount = 0; private set
    private val lastLock = Any()

    /** Fixed at Record, so a change made in Settings during a recording applies to the next one. */
    @Volatile private var sessionFolder = "Quadruple_Recorder"
    @Volatile private var sessionTest = ""
    @Volatile private var sessionRun = 0
    @Volatile private var sessionNote = ""
    @Volatile private var sessionSyncOn = true
    @Volatile private var sessionSyncHz = 100.0
    @Volatile private var sessionCues = true

    private val logLines = ArrayList<String>()
    /** log.txt of the running session, a line at a time (guarded by logLines). null between recordings. */
    private var logFile: Writer? = null
    private var logFileBroken = false

    //------------------------------------------------------------------ setup
    /**
     * Called when MainActivity, RecordingsActivity or SettingsActivity is created, when MainActivity or
     * RecordingsActivity is resumed, and by the debug hooks ([Debug.handle]). AboutActivity and SoundsActivity do not
     * call it. The first call builds the engines once and copies out any recording an earlier run of the app left
     * unsaved. Later calls try again to copy one whose copy to Documents failed (between recordings, at most every
     * 20 s, see [retryLeftovers]).
     */
    fun init(ctx: Context) {
        if (app == null) setUp(ctx) else retryLeftovers()
    }

    private fun setUp(ctx: Context) {
        if (app != null) return                 //fast path: never waits behind a starting recording
        synchronized(this) {
            if (app != null) return
            val a = ctx.applicationContext
            yost = YostEngine(a, this)
            ring = RingEngine(a, this)
            phone = PhoneEngine(a, this)
            watch = WatchEngine(a, this)
            //With the watch taking part only the chart's Yost link is held (the watch's Bluetooth link needs the radio time)
            yost.watchTakesPart = { enabled(Kind.WATCH) && watch.active }
            app = a                              //only once the engines exist
            recoverLeftovers(a)
        }
    }

    fun settings(): AppSettings = AppSettings.load(app!!)

    fun enabled(k: Kind): Boolean {
        val s = settings()
        return when (k) { Kind.YOST -> s.yostOn; Kind.RING -> s.ringOn; Kind.PHONE -> s.phoneOn; Kind.WATCH -> s.watchOn }
    }

    /** Engines that would take part in Record now. */
    fun takingPart(): List<DeviceEngine> = engines.filter { enabled(it.kind) && it.active }

    //------------------------------------------------------------------ EngineEvents
    private fun stamp() = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())

    private fun log(level: String, text: String) {
        Log.i(TAG, "[$level] $text")
        val line = "${stamp()} [$level] $text"
        synchronized(logLines) {
            logLines.add(line); if (logLines.size > 5000) logLines.removeAt(0)
            logFile?.let { w ->
                try { w.write(line); w.write("\n"); w.flush() }
                catch (_: Exception) { try { w.close() } catch (_: Exception) {}; logFile = null; logFileBroken = true }
            }
        }
        listener?.logLine(line, level == "WARN")
    }

    override fun info(text: String) = log("INFO", text)
    override fun warning(text: String) = log("WARN", text)
    override fun changed() { listener?.changed() }
    override fun alert(text: String) {
        warning(text)
        if (app == null || !settings().alerts) return
        AlertCue.play(app)
    }

    fun logSnapshot(): List<String> = synchronized(logLines) { ArrayList(logLines) }

    /** A new recording: the log starts empty, and its lines also go to the session's log.txt as they come. */
    private fun openSessionLog(dir: File) = synchronized(logLines) {
        closeSessionLog()
        logLines.clear()
        logFileBroken = false
        logFile = try { File(dir, "log.txt").bufferedWriter() } catch (_: Exception) { logFileBroken = true; null }
    }

    private fun closeSessionLog() = synchronized(logLines) {
        logFile?.let { try { it.close() } catch (_: Exception) { logFileBroken = true } }
        logFile = null
    }

    /** End of saving: log.txt holds every line of the recording (written whole from memory if the line-by-line file failed). */
    private fun finishSessionLog(dir: File) = synchronized(logLines) {
        closeSessionLog()
        val f = File(dir, "log.txt")
        if (logFileBroken || !f.isFile) try { f.writeText(logLines.joinToString("\n") + "\n") } catch (_: Exception) {}
    }

    //------------------------------------------------------------------ scan / connect
    /** One Bluetooth scan for all device types. Returns a problem or null. */
    fun scan(ctx: Context, seconds: Int = 8): String? {
        setUp(ctx)
        if (phase != Phase.IDLE) return "Scanning is not possible while recording."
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
                warning("Bluetooth scan failed (Android error $code). Wait 30 s, then Scan again.")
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

    /** Hold every chosen device connected (Yost: checked and held up to the link limit, ring: held). */
    fun connect(ctx: Context) {
        setUp(ctx)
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
        if (!ready) return "The app is still starting."
        if (phase != Phase.IDLE) return if (phase == Phase.SAVING) "The last recording is still being saved." else "A recording is running."
        if (recovering) return "Copying an earlier recording to Documents. Try again in a moment."
        if (fetchingKept) return WatchHelp.KEPT_BUSY
        val parts = takingPart()
        if (parts.isEmpty()) return WatchHelp.NOTHING_TO_RECORD
        for (e in parts) e.notReadyReason()?.let { return "${e.kind.label}: $it" }
        return null
    }

    //------------------------------------------------------------------ record
    /**
     * Start every taking-part device at once. Returns null when started, otherwise why not (nothing started, and the
     * last recording's result, synchronized files and marks stay as they were).
     */
    fun record(ctx: Context): String? {
        setUp(ctx)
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
            openSessionLog(dir)
            durationS = durationOverrideS ?: s.durationS
            sessionFolder = AppSettings.cleanFolder(s.folder)
            sessionTest = AppSettings.cleanName(s.testName)
            sessionRun = s.runNumber
            sessionNote = s.note.trim()
            sessionSyncOn = s.syncOn
            sessionSyncHz = s.syncHz
            sessionCues = s.cues
            stoppedByDuration = false
            val t0 = SystemClock.elapsedRealtimeNanos()
            val sc = SessionContext(name, dir, t0, System.currentTimeMillis(), this)
            session = sc
            book = MarkBook(sc)
            parts = list
            allRecordingNanos = 0L
            progressLines.clear()
            saveStep = null
            phase = Phase.STARTING
            FieldService.start(a)
            FieldService.setAwake(true)
            info("Session $name: " + list.joinToString(" + ") { it.kind.label } +
                 (if (durationS > 0) ", stops automatically ${AppSettings.fmt(durationS)} s after every device is recording." else ", until Stop."))
            //Yost first: its sensors need a few round trips each, on their own threads. The ring's stream
            //waits until every other engine's Bluetooth start-up is over (radioQuiet): measured on the
            //Galaxy A26, a streaming ring loses samples while other links are busy. The watch's start-up
            //(its start message and the clock check that follows) also uses Bluetooth, so the ring waits for it too.
            val started = ArrayList<DeviceEngine>()
            //decided before anything starts: engines report radioQuiet = true until their start begins
            val waitFor = list.filter { it.kind == Kind.YOST || it.kind == Kind.WATCH }
            val ringWaits = list.any { it.kind == Kind.RING } && waitFor.isNotEmpty()
            pendingRing = if (ringWaits) list.first { it.kind == Kind.RING } else null
            pendingSince = t0
            if (ringWaits) {
                val names = waitFor.map { if (it.kind == Kind.YOST) "the Yost sensors" else "the watch" }
                info("Ring: its stream starts once ${names.joinToString(" and ")} ${if (names == listOf("the watch")) "is" else "are"} started.")
            }
            for (e in list.sortedBy { it.kind.ordinal }) {
                if (e === pendingRing) continue
                val problem = try { e.start(sc) } catch (x: Exception) { x.message ?: x.javaClass.simpleName }
                if (problem != null) {
                    warning("${e.kind.label} could not start: $problem. Nothing was recorded.")
                    for (o in started) try { o.requestStop() } catch (_: Exception) {}
                    //SAVING until the started devices are stopped again: Connect, Disconnect and Record wait for it.
                    //The last recording's result (lastSession, lastSync, lastSyncNote, lastMarkCount and the rest) is left alone.
                    phase = Phase.SAVING
                    session = null
                    book = null
                    pendingRing = null
                    thread(name = "abort") {
                        for (o in started) try { o.finish(sc) {} } catch (_: Exception) {}
                        closeSessionLog()
                        dir.deleteRecursively()
                        parts = emptyList()
                        progressLines.clear()
                        phase = Phase.IDLE
                        if (anyConnected) FieldService.setAwake(false) else FieldService.stop(a)
                        changed()
                    }
                    changed()
                    return "${e.kind.label}: $problem"
                }
                started.add(e)
            }
            //what a recording the app does not live to save says about itself (written again at the end of saving)
            writeSessionText(sc, SessionText.build(facts(sc, list.map { it.kind.label }, null),
                SessionText.STATUS_RECORDING, null, null, false, emptyList(), null, emptyList()))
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
        if (!quiet) warning("Ring: the other devices were still starting after 3 min. Its stream starts now regardless.")
        val problem = try { r.start(sc) } catch (x: Exception) { x.message ?: x.javaClass.simpleName }
        if (problem != null) {
            synchronized(this) { parts = parts.filter { it !== r } }
            alert("Ring could not start: $problem. The other devices continue recording.")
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
                cue(Cue.GO)
                changed()
            }
            if (!fgChecked && now - sc.t0Nanos > 1_500_000_000L) {
                fgChecked = true
                FieldService.foregroundProblem?.let {
                    alert("Android did not allow the app to run in the background ($it). Keep the screen on until Stop, or the phone's sensors may stop.")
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

    //------------------------------------------------------------------ marks
    /** The marks of one recording: in memory, and line by line in its raw/markers.csv. */
    private class MarkBook(val sc: SessionContext) {
        /** Session time in ns and the label. */
        val list = ArrayList<Pair<Long, String>>()
        /** Saving has taken the list: no more marks. */
        var closed = false
    }

    /** Marks of the recording running or being saved (null between recordings, and after a Record that did not start). */
    @Volatile private var book: MarkBook? = null

    /** Marks of the recording running or being saved. Between recordings, those of the last one saved. */
    val markCount: Int get() = book?.let { b -> synchronized(b) { b.list.size } } ?: lastMarkCount

    /**
     * Mark this moment (for example a hammer tap or the start of a walk): appended to raw/markers.csv at once with its session
     * time (the file outlives the app) and, in the synchronized files, given its sample number. Returns the session
     * time in s, or null when nothing is recording.
     */
    fun mark(label: String = "mark"): Double? {
        val sc = session ?: return null
        if (phase != Phase.STARTING && phase != Phase.RECORDING) return null
        val b = book?.takeIf { it.sc === sc } ?: return null
        val now = SystemClock.elapsedRealtimeNanos()
        val text = MarkFile.clean(label)
        val t = (now - sc.t0Nanos) / 1e9
        var problem: String? = null
        val n = synchronized(b) {
            if (b.closed) return null
            b.list.add((now - sc.t0Nanos) to text)
            try { MarkFile.append(File(sc.dir, MarkFile.PATH), b.list.size, text, t) }
            catch (x: Exception) { problem = x.message ?: x.javaClass.simpleName }
            b.list.size
        }
        info(String.format(Locale.US, "Mark %d (%s) at t = %.3f s.", n, text, t))
        problem?.let { warning("Mark $n is currently kept only in memory (raw/markers.csv: $it). It is written at the end of saving.") }
        changed()
        return t
    }

    /** Settings > Start and stop beeps: the long go beep when every device records, two beeps at Stop (see [Cue]). */
    private fun cue(c: Cue) {
        if (app == null || !sessionCues) return
        CuePlayer.play(c)
    }

    /** The ring, while its stream waits for the other engines' Bluetooth start-up (null otherwise). */
    @Volatile private var pendingRing: DeviceEngine? = null
    @Volatile private var pendingSince = 0L
    @Volatile private var stoppedByDuration = false

    //------------------------------------------------------------------ stop and save
    /** Stop every device, download, write and copy the session. Returns at once, and saving runs on its own thread. */
    fun stop(ctx: Context, byDuration: Boolean = false) {
        val a = ctx.applicationContext
        val sc: SessionContext
        val list: List<DeviceEngine>
        synchronized(this) {
            if (phase != Phase.STARTING && phase != Phase.RECORDING) return
            sc = session ?: return
            phase = Phase.SAVING
            stoppedByDuration = byDuration
            pendingRing?.let { r -> pendingRing = null; parts = parts.filter { it !== r }; info("Ring: not started (the recording was stopped before its stream started).") }
            list = parts
        }
        val stopNanos = SystemClock.elapsedRealtimeNanos()
        info(String.format(Locale.US, if (byDuration) "Stopped by the duration at t = %.2f s." else "Stop pressed at t = %.2f s.", (stopNanos - sc.t0Nanos) / 1e9))
        FieldService.update(a, "Saving ${sc.name}: stopping the devices")
        cue(Cue.STOP)
        changed()
        thread(name = "stop") { save(a, sc, list, stopNanos) }
    }

    private fun save(a: Context, sc: SessionContext, list: List<DeviceEngine>, stopNanos: Long) {
        var done: List<EngineReport> = emptyList()
        var markList: List<Pair<Double, String>> = emptyList()
        var sync: Synchronizer.Result? = null
        var syncNote: String? = null
        var files: List<Uri> = emptyList()
        var ok = false
        val folder = sessionFolder
        try {
            writeSessionText(sc, SessionText.build(facts(sc, list.map { it.kind.label }, stopNanos), SessionText.STATUS_STOPPING,
                null, null, false, emptyList(), null, emptyList()))
            done = finishAll(sc, list)
            for (r in done) info("${r.kind.label}: ${r.summary}")
            markList = closeMarks(sc)
            val devices = done.map { it.kind.label }
            if (sessionSyncOn) {
                //every device has finished: what the session says now survives the app stopping while synchronizing
                writeSessionText(sc, SessionText.build(facts(sc, devices, stopNanos), SessionText.STATUS_SYNCING,
                    null, null, true, markList, done, ringFolders(sc)))
                setStep(a, sc, "synchronizing")
                val (result, note) = synchronize(sc, done, markList, (stopNanos - sc.t0Nanos) / 1e9)
                sync = result
                syncNote = note
            }
            setStep(a, sc, "writing session.txt")
            writeSessionText(sc, SessionText.build(facts(sc, devices, stopNanos), null, sync?.let { SessionText.Sync.of(it) },
                syncNote, false, markList, done, ringFolders(sc)))
            finishSessionLog(sc.dir)
            setStep(a, sc, "copying to Documents")
            val (f, k) = export(a, sc.dir, "$folder/${sc.name}")
            files = f; ok = k
        } catch (x: Throwable) {
            //whatever stopped the save, the recording stays in the app's storage and is copied out later
            warning("Saving stopped: ${x.message ?: x.javaClass.simpleName}. The recording remains in the app's storage. It is copied to Documents between recordings, when the main screen or Recordings comes to the foreground or Settings opens (at most one attempt every 20 s).")
            if (markList.isEmpty()) markList = closeMarks(sc)
            closeSessionLog()
        } finally {
            //count the run up only if the test name and run are still the ones this recording used
            try {
                val now = settings()
                if (now.autoRun && sessionTest.isNotEmpty() && AppSettings.cleanName(now.testName) == sessionTest && now.runNumber == sessionRun) {
                    now.runNumber = sessionRun + 1
                    AppSettings.save(a, now)
                }
            } catch (_: Exception) {}
            synchronized(lastLock) {
                lastSession = sc.name
                lastFolder = folder
                lastReports = done
                lastFiles = files
                lastSaveOk = ok
                lastSync = sync
                lastSyncNote = syncNote
                lastMarkCount = markList.size
                if (!ok) lastRecoveryMs = SystemClock.elapsedRealtime()
            }
            try {
                History.add(a, History.Entry(sc.name, folder, sc.wallMsAtT0, (stopNanos - sc.t0Nanos) / 1e9,
                    done.map { it.kind.label to it.lossless }, done.map { it.kind.label to it.summary }, files.map { it.toString() }, ok,
                    sync?.rows ?: 0, markList.size, SessionText.historyNote(syncNote, sync?.problems.orEmpty())))
            } catch (_: Exception) {}
            saveStep = null
            session = null
            book = null
            parts = emptyList()
            progressLines.clear()
            phase = Phase.IDLE
            if (anyConnected) { FieldService.setAwake(false); FieldService.update(a, "Devices connected. Saved ${sc.name}.") }
            else FieldService.stop(a)
            listener?.saved(sc.name, done, files, ok)
            changed()
        }
    }

    /** Stop and finish every engine (stream-type devices first), each on its own thread. Returns their reports. */
    private fun finishAll(sc: SessionContext, list: List<DeviceEngine>): List<EngineReport> {
        //Stream-type devices (ring, phone) stop first, and the watch with them: its stop is one small message.
        //Engines with Bluetooth work at Stop go after the ring has stopped streaming, so that work never costs the
        //ring samples. The watch's file is fetched before the Yost sensors are stopped: measured on the Galaxy A26,
        //the phone's Bluetooth link to the watch drops while the 13 Yost sensors reconnect and download, and comes
        //back only after their links are quiet. The Yost sensors record into their own memory, so stopping them
        //later only makes their files a little longer.
        val first = list.filter { it.kind == Kind.RING || it.kind == Kind.PHONE }
        val watch = list.filter { it.kind == Kind.WATCH }
        val later = list - first.toSet() - watch.toSet()
        for (e in first + watch) try { e.requestStop() } catch (x: Exception) { warning("${e.kind.label}: ${x.message}") }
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
        //the ring's stream is off once its finish has joined the sessions (seconds). Wait for that, at most 20 s
        first.filter { it.kind == Kind.RING }.forEach { r -> firstWorkers[first.indexOf(r)].join(20_000) }
        //the watch's stop, clock measurement and file fetch, before the Yost sensors reconnect (at most 15 min:
        //the watch engine gives up by itself long before that when the watch does not answer)
        val watchWorkers = watch.map { finishOn(it) }
        watchWorkers.forEach { it.join(15 * 60_000L) }
        for (e in later) try { e.requestStop() } catch (x: Exception) { warning("${e.kind.label}: ${x.message}") }
        val workers = firstWorkers + watchWorkers + later.map { finishOn(it) }
        workers.forEach { it.join() }
        return reports.filterNotNull()
    }

    /** No more marks for [sc]: their list, and raw/markers.csv holding exactly them (each appended once as it was made). */
    private fun closeMarks(sc: SessionContext): List<Pair<Double, String>> {
        val b = book?.takeIf { it.sc === sc } ?: return emptyList()
        val list = synchronized(b) { b.closed = true; b.list.map { it.first / 1e9 to it.second } }
        if (list.isNotEmpty()) try { MarkFile.settle(File(sc.dir, MarkFile.PATH), list) }
        catch (x: Exception) { warning("Could not write markers.csv: ${x.message}") }
        return list
    }

    /**
     * The synchronized files with the settings fixed at Record, and the note when they are not written. A problem here
     * never touches the devices' verdicts or the raw files, and nothing half-written is copied to Documents.
     */
    private fun synchronize(sc: SessionContext, done: List<EngineReport>, markList: List<Pair<Double, String>>, stopS: Double): Pair<Synchronizer.Result?, String?> {
        val reasons = ArrayList<String>()
        val result = try {
            Synchronizer.run(sc, done, markList, sessionSyncHz, log = { info(it) }, warn = { synchronized(reasons) { reasons.add(it) }; warning(it) }, stopS = stopS)
        } catch (x: Throwable) {
            //run() promises not to throw. If it does anyway (memory), the save goes on without synchronized files
            val why = "Could not write the synchronized files: ${x.message ?: x.javaClass.simpleName}"
            synchronized(reasons) { reasons.add(why) }
            warning(why)
            null
        }
        if (result != null) return result to null
        try { File(sc.dir, "synced").deleteRecursively(); File(sc.dir, Synchronizer.WORK_DIR).deleteRecursively() } catch (_: Throwable) {}
        return null to SessionText.notWritten(synchronized(reasons) { reasons.toList() })
    }

    /** Several finish threads report at the same time (the watch about every 1 %), so each change is atomic ([ProgressLines]). */
    private fun setProgress(k: Kind, text: String) {
        progressLines.set(k, text)
        changed()
    }

    private fun setStep(a: Context, sc: SessionContext, step: String) {
        saveStep = step
        FieldService.update(a, "Saving ${sc.name}: $step")
        changed()
    }

    private fun writeSessionText(sc: SessionContext, text: String) {
        try { File(sc.dir, "session.txt").writeText(text) } catch (x: Exception) { warning("Could not write session.txt: ${x.message}") }
    }

    private fun facts(sc: SessionContext, devices: List<String>, stopNanos: Long?) = SessionText.Facts(
        name = sc.name,
        started = SimpleDateFormat(SessionText.STARTED_FORMAT, Locale.US).format(Date(sc.wallMsAtT0)),
        devices = devices,
        allRecordingS = allRecordingNanos.takeIf { it > 0 }?.let { (it - sc.t0Nanos) / 1e9 },
        stopS = stopNanos?.let { (it - sc.t0Nanos) / 1e9 },
        byDuration = stoppedByDuration,
        durationSetting = durationS,
        syncOn = sessionSyncOn,
        syncHz = sessionSyncHz,
        appLine = "Quadruple Recorder ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}), phone ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}",
        note = sessionNote,
    )

    /** The rings' own folders inside raw/ring/. */
    private fun ringFolders(sc: SessionContext): List<String> =
        File(sc.dir, "raw/" + Kind.RING.folder).listFiles()?.filter { it.isDirectory }?.map { it.name }?.sorted() ?: emptyList()

    /** Copy a finished session from app storage to Documents/<folder>/<session>, then delete the copy. */
    private fun export(ctx: Context, dir: File, rel: String): Pair<List<Uri>, Boolean> = try {
        val uris = Storage.exportDir(ctx, dir, rel)
        dir.deleteRecursively()
        info("Saved to Documents/$rel (${uris.size} files).")
        uris to true
    } catch (e: Exception) {
        warning("Could not copy to Documents: ${e.message}. No partial copy was left there. The data remain in the app's storage " +
            "and are copied between recordings, when the main screen or Recordings comes to the foreground or Settings opens " +
            "(at most one attempt every 20 s).")
        emptyList<Uri>() to false
    }

    //------------------------------------------------------------------ recovery
    @Volatile private var recovering = false
    /** elapsedRealtime of the last try to copy a leftover session out (0: none). */
    @Volatile private var lastRecoveryMs = 0L

    /**
     * Try again to copy out a session that is still in the app's storage (its copy to Documents failed): through
     * [init], when MainActivity or RecordingsActivity is created or resumed or SettingsActivity is created, between
     * recordings, at most every 20 s. The app may stay alive for days while devices are held connected, so the first
     * start of the process is not enough.
     */
    private fun retryLeftovers() {
        if (lastRecoveryMs != 0L && SystemClock.elapsedRealtime() - lastRecoveryMs < 20_000) return
        recoverNow()
    }

    /** Copy out any session left in the app's storage now (between recordings, also used as a debug hook). */
    fun recoverNow() {
        val a = app ?: return
        if (phase != Phase.IDLE || recovering) return
        if (File(a.filesDir, "active").listFiles()?.any { it.isDirectory } != true) return
        recoverLeftovers(a)
    }

    /**
     * A session that never reached the end of saving (app killed, phone restarted), or whose copy to Documents failed,
     * is copied out now (as <name>_recovered) and its History entry added or brought up to date. On its own thread:
     * the caller (a screen being created) never waits behind a Record that holds the Hub.
     */
    private fun recoverLeftovers(a: Context) {
        thread(name = "recover") {
            val dirs: List<File>
            synchronized(this) {
                //between recordings only, so the folder of a running or saving session is never taken
                if (recovering || phase != Phase.IDLE || session != null) return@thread
                dirs = File(a.filesDir, "active").listFiles()?.filter { it.isDirectory } ?: emptyList()
                if (dirs.isEmpty()) return@thread
                recovering = true
                lastRecoveryMs = SystemClock.elapsedRealtime()
            }
            try { for (d in dirs) recover(a, d) } finally { recovering = false; changed() }
        }
    }

    private fun recover(a: Context, d: File) {
        val old = try { History.list(a).firstOrNull { it.name == d.name } } catch (_: Exception) { null }
        val folder = old?.folder?.takeIf { it.isNotBlank() } ?: AppSettings.cleanFolder(AppSettings.load(a).folder)
        val name = d.name + "_recovered"
        try {
            val left = History.Leftover.read(d)
            //synchronized files the app did not finish writing are incomplete: they are not copied (raw/ is the record)
            if (left.syncInterrupted) File(d, "synced").deleteRecursively()
            //the synchronizer's work folder is never complete (it becomes synced/ only when everything is written)
            File(d, Synchronizer.WORK_DIR).deleteRecursively()
            val uris = Storage.exportDir(a, d, "$folder/$name")
            d.deleteRecursively()
            try { History.put(a, History.recovered(old, left, name, folder, uris.map { it.toString() }), replaces = d.name) } catch (_: Exception) {}
            if (old != null || left.text?.finished == true)
                warning("Copied ${d.name} to Documents/$folder/$name: it could not be copied when it was saved.")
            else warning("Recovered an unfinished recording: Documents/$folder/$name." +
                (if (left.yostOnSensors) " The Yost recordings of this session are still on the sensors (/DATA)." else "") +
                (if (left.watchOnWatch) " " + History.WATCH_KEPT else ""))
            //the Share tile follows when nothing else is shown. The result card follows only when it shows this very recording
            //(a recording recovered after the app was killed has no result card: no "Saved" for it)
            val follows = synchronized(lastLock) {
                val same = lastSession == d.name
                if (lastSession.isEmpty() || same) { lastSession = name; lastFolder = folder; lastFiles = uris; lastSaveOk = true }
                same
            }
            if (follows && phase == Phase.IDLE) listener?.saved(name, lastReports, uris, true) else changed()
        } catch (e: Exception) {
            warning("Could not copy ${d.name} to Documents: ${e.message}. It remains in the app's storage. The app retries the copy between recordings, when the main screen or Recordings comes to the foreground or Settings opens (at most one attempt every 20 s).")
        }
    }

    //------------------------------------------------------------------ recordings kept on the watch
    /** The recordings kept on the watch are being fetched (Settings > Watch). Record waits until it ends. */
    @Volatile var fetchingKept = false; private set
    /**
     * What that fetch says: its progress while it runs, then its summary or why it did not run (null: no fetch since
     * the app started). Here and not in Settings, so a Settings screen rebuilt meanwhile still shows it.
     */
    @Volatile var keptText: String? = null; private set

    /**
     * Fetch the recordings kept on the watch, on a worker thread, between recordings only. The check and the flag are
     * taken under the Hub's lock on that thread: a Record cannot start in between, and the caller (the main thread)
     * never waits behind a Record that holds the lock. Progress and the summary go to [keptText].
     */
    fun fetchKept() {
        if (!ready || fetchingKept) return
        thread(name = "watch-kept") {
            synchronized(this) {
                if (fetchingKept) return@thread
                //firing: the count has ended and its Record is on its way to this lock (phase is still IDLE)
                val why = when {
                    phase != Phase.IDLE || StartCountdown.running || StartCountdown.firing -> WatchHelp.KEPT_NOT_NOW
                    recovering -> "Copying an earlier recording to Documents. Try again in a moment."
                    else -> null
                }
                if (why != null) { keptText = why; changed(); return@thread }
                fetchingKept = true
                keptText = "starting"
            }
            //the flag goes down whatever happens: while it is up, Record refuses to start
            try {
                changed()
                val summary = try {
                    watch.fetchKept { p -> keptText = "$p"; changed() }
                } catch (x: Throwable) {
                    "Fetching failed: ${x.message ?: x.javaClass.simpleName}."
                }
                keptText = "$summary"
                //the first line only: the engine logs the line of each recording itself
                info("Watch: ${"$summary".lineSequence().firstOrNull().orEmpty()}")
            } finally {
                fetchingKept = false
                changed()
            }
        }
    }
}

/**
 * The saving progress, one line per kind. Finish threads of several kinds run at the same time (the phone's and the
 * ring's, and the watch's next to them, which reports about every 1 %). A read-modify-write of the map without a lock
 * loses a line: the last "done" of a kind can vanish and leave its card on an old step. Readers take [map] without the lock.
 */
internal class ProgressLines {
    @Volatile var map: Map<Kind, String> = emptyMap(); private set

    @Synchronized fun set(k: Kind, text: String) { map = map + (k to text) }

    @Synchronized fun clear() { map = emptyMap() }
}

/**
 * raw/markers.csv: one line per mark, appended the moment the mark is made (a recording the app does not live to save
 * keeps its marks). The end of saving makes sure it holds each mark exactly once.
 */
internal object MarkFile {
    const val PATH = "raw/markers.csv"
    const val HEADER = "mark,label,t_s\n"

    /** A label as one CSV field: no comma, quote or line break. */
    fun clean(label: String): String = label.replace(Regex("[,\"\\r\\n]+"), " ").trim().ifEmpty { "mark" }

    fun line(n: Int, label: String, tS: Double): String = String.format(Locale.US, "%d,%s,%.6f\n", n, clean(label), tS)

    fun text(marks: List<Pair<Double, String>>): String =
        HEADER + marks.withIndex().joinToString("") { (i, m) -> line(i + 1, m.second, m.first) }

    /** Append mark number [n]. The header goes first when the file is new. */
    fun append(f: File, n: Int, label: String, tS: Double) {
        f.parentFile?.mkdirs()
        val fresh = !f.isFile || f.length() == 0L
        FileOutputStream(f, true).use { o ->
            if (fresh) o.write(HEADER.toByteArray(Charsets.US_ASCII))
            o.write(line(n, label, tS).toByteArray(Charsets.UTF_8))
        }
    }

    /** The file holds exactly [marks]: left as it is when it does, otherwise replaced whole (never appended to). */
    fun settle(f: File, marks: List<Pair<Double, String>>) {
        val want = text(marks)
        val have = try { if (f.isFile) f.readText() else null } catch (_: Exception) { null }
        if (have == want) return
        f.parentFile?.mkdirs()
        val tmp = File(f.parentFile, f.name + ".tmp")
        tmp.writeText(want)
        Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING)
    }
}

/**
 * session.txt, kept apart from the Hub's Android parts so what it says can be checked on a PC. The Hub writes it at
 * Record (with a status line: not finished), again once every device has finished (before the synchronized files),
 * and a last time at the end of saving. The recovery of a session the app did not finish reads it back ([parse]).
 */
object SessionText {
    const val STARTED_FORMAT = "yyyy-MM-dd HH:mm:ss.SSS Z"
    const val STATUS = "status: NOT FINISHED"
    const val STATUS_RECORDING = "recording."
    const val STATUS_STOPPING = "stopped. The devices are finishing (downloading and writing their files)."
    const val STATUS_SYNCING = "every device has finished, and the synchronized files are being written."
    const val BEING_WRITTEN = "being written"
    /** Starts each line naming a problem of the synchronized files. */
    const val PROBLEM = "problem: "
    const val NOTE_SWITCHED_OFF = "not written: switched off in Settings"
    const val NOTE_INTERRUPTED = "not written: the app stopped while writing them"
    const val NOTE_UNFINISHED = "not written: the app stopped before the end of saving"

    /** What the Hub knows about the recording. Times in s on the session clock. */
    class Facts(
        val name: String,
        /** The start of the recording on the phone's clock, as [STARTED_FORMAT]. */
        val started: String,
        /** Labels of the device types taking part. */
        val devices: List<String>,
        val allRecordingS: Double?,
        val stopS: Double?,
        val byDuration: Boolean,
        /** 0 = until Stop. */
        val durationSetting: Double,
        val syncOn: Boolean,
        val syncHz: Double,
        val appLine: String,
        val note: String,
    )

    /** The synchronized files as session.txt describes them. */
    class Sync(val startS: Double, val rows: Int, val hz: Double, val files: List<String>, val lines: String, val problems: List<String>) {
        companion object {
            fun of(r: Synchronizer.Result) = Sync(r.startS, r.rows, r.hz, r.files, r.lines, r.problems)
        }
    }

    /** Why the synchronized files are missing, from the synchronizer's warnings (the last one is why it gave up). */
    fun notWritten(reasons: List<String>): String {
        val r = reasons.asReversed().map { reason(it) }.firstOrNull { it.isNotEmpty() }
        return "not written: " + (r ?: "no reason was given (see log.txt)")
    }

    /** "Synchronized files: The devices recorded together for too short a time." -> "the devices recorded together for too short a time". */
    fun reason(text: String): String {
        var t = text.trim().replace(Regex("\\s+"), " ")
        t = t.replace(Regex("^(?i)(could not write the |could not write )?(synchronized|synced) files?( not written)?\\s*:\\s*"), "")
        return t.trimEnd('.', ' ')
    }

    /** History's note: the note when the files are missing, else the problems found while writing them. */
    fun historyNote(note: String?, problems: List<String>): String = when {
        note != null -> note
        problems.isNotEmpty() -> "synced: " + problems.joinToString(". ") { reason(it) }
        else -> ""
    }

    private fun fmt(v: Double): String = if (v == Math.rint(v)) v.toLong().toString() else v.toString()

    /** Where a device type's files are: raw/yost/, raw/ring/<ring>/, raw/phone/, raw/watch/. */
    fun folderOf(kind: Kind, ringFolders: List<String>): String = when {
        kind != Kind.RING -> "raw/${kind.folder}/"
        ringFolders.size == 1 -> "raw/${kind.folder}/${ringFolders[0]}/"
        ringFolders.isEmpty() -> "raw/${kind.folder}/<ring>/"
        else -> "raw/${kind.folder}/<ring>/: " + ringFolders.joinToString(", ") { "$it/" }
    }

    /**
     * The whole file. [status] non-null: not finished yet (said in the file, for a recovery). [reports] null: written
     * at Record (nothing about the result yet). [syncPending]: the synchronized files are being written now.
     */
    fun build(f: Facts, status: String?, sync: Sync?, syncNote: String?, syncPending: Boolean,
              marks: List<Pair<Double, String>>, reports: List<EngineReport>?, ringFolders: List<String>): String = buildString {
        appendLine("Quadruple Recorder session ${f.name}")
        appendLine("started: ${f.started} (phone clock)")
        appendLine("devices: " + f.devices.joinToString(" + ").ifEmpty { "none" })
        if (status != null) {
            appendLine("$STATUS: $status")
            appendLine("        This file is written again at the end of saving. If this status line remains, the app stopped (it was")
            appendLine("        closed by Android, or the phone restarted) before then. The files contain what was written until then.")
        }
        appendLine("time zero: t = 0 is the start of the recording, the moment Record started the devices (after the")
        appendLine("           countdown, when one was set), on the phone's elapsed-time clock. Every t_s column in raw/")
        appendLine("           counts from it, for every device.")
        if (sync != null) appendLine(String.format(Locale.US,
               "           In synced/, t_s counts from sample 0 instead: synced t_s = t - %.4f s.", sync.startS))
        else if (reports != null) appendLine("           In synced/ (when written), t_s counts from sample 0 instead (SYNCHRONIZED FILES, below).")
        else appendLine("           In synced/ (written at the end of saving), t_s counts from sample 0 instead.")
        f.allRecordingS?.let { appendLine(String.format(Locale.US, "every device recording from t = %.3f s", it)) }
        f.stopS?.let { appendLine(String.format(Locale.US, (if (f.byDuration) "stopped by the duration" else "Stop pressed") + " at t = %.3f s", it)) }
        appendLine("duration setting: " + if (f.durationSetting > 0) "${fmt(f.durationSetting)} s after every device recorded" else "until Stop")
        if (f.allRecordingS != null) appendLine("(the 'every device recording' moment is checked every 0.2 s)")
        appendLine("synchronized files: " + (if (f.syncOn) "on, ${fmt(f.syncHz)} Hz" else "off") + " (as set at Record)")
        appendLine("app: ${f.appLine}")
        if (f.note.isNotEmpty()) appendLine("note: ${f.note}")
        appendLine()
        appendLine("FOLDERS")
        appendLine("  raw/      the files as recorded, t_s from t = 0: raw/yost/, raw/ring/<ring>/, raw/phone/, raw/watch/.")
        appendLine("            raw/markers.csv has the marks, one line per mark as it was made")
        appendLine("  synced/   every device on one grid from sample 0 (made from raw/ at the end of saving)")
        appendLine("  log.txt   the app's log of this recording")
        if (reports == null) return@buildString

        appendLine()
        appendLine("SYNCHRONIZED FILES (synced/)")
        when {
            sync != null -> {
                appendLine(String.format(Locale.US, "  rows: %d at %s Hz, sample 0 = session time t = %.4f s", sync.rows, fmt(sync.hz), sync.startS))
                if (sync.lines.isNotBlank()) appendLine(sync.lines.trimEnd().prependIndent("  "))
                if (sync.problems.isEmpty()) appendLine("  problems: none")
                else for (p in sync.problems) appendLine("  $PROBLEM$p")
            }
            syncPending -> appendLine("  $BEING_WRITTEN. If this line remains, the app stopped while writing them, and synced/ is left out")
            !f.syncOn -> appendLine("  $NOTE_SWITCHED_OFF")
            else -> appendLine("  " + (syncNote ?: "not written: no reason was given (see log.txt)"))
        }
        if (marks.isNotEmpty()) {
            appendLine()
            appendLine("MARKS (raw/markers.csv" + (if (sync != null && "markers.csv" in sync.files) ", synced/markers.csv" else "") + ")")
            for ((i, m) in marks.withIndex()) appendLine(String.format(Locale.US, "  %d %s: t = %.3f s", i + 1, m.second, m.first) +
                (sync?.let { String.format(Locale.US, " -> synced sample %d (%.2f s)", Math.round((m.first - it.startS) * it.hz), m.first - it.startS) } ?: ""))
        }
        appendLine()
        appendLine("RESULT")
        for (r in reports) appendLine("  ${r.kind.label}: " + when (r.lossless) { true -> "lossless"; false -> "SAMPLES LOST"; null -> "not checked" } + " - ${r.summary}")
        for (r in reports) {
            appendLine()
            appendLine("== ${r.kind.label} (folder ${folderOf(r.kind, ringFolders)}) ==")
            appendLine(r.details.trimEnd())
        }
    }

    //------------------------------------------------------------------ reading it back (recovery)
    /** What a session.txt says (null / empty: not in it). */
    class Parsed(
        val devices: List<String>,
        val wallMs: Long?,
        val stopS: Double?,
        /** The status line is gone: the end of saving wrote this file. */
        val finished: Boolean,
        val syncOn: Boolean?,
        /** The synchronized files were being written. */
        val syncPending: Boolean,
        val syncRows: Int,
        /** As History keeps it ("" = written without a problem, or switched off). */
        val syncNote: String,
        val verdicts: List<Pair<String, Boolean?>>,
        val summaries: List<Pair<String, String>>,
    )

    private val RESULT_LINE = Regex("^  (.+?): (lossless|SAMPLES LOST|not checked) - (.*)$")
    private val STOP_LINE = Regex("^(?:Stop pressed|stopped by the duration) at t = (-?[0-9.]+) s")
    private val ROWS_LINE = Regex("^  rows: (\\d+) at ")

    fun parse(text: String): Parsed {
        val lines = text.replace("\r\n", "\n").split('\n')
        var devices = emptyList<String>()
        var wall: Long? = null
        var stop: Double? = null
        var status = false
        var syncOn: Boolean? = null
        var section = ""
        var pending = false
        var rows = 0
        var note: String? = null
        val problems = ArrayList<String>()
        val verdicts = ArrayList<Pair<String, Boolean?>>()
        val summaries = ArrayList<Pair<String, String>>()
        for (l in lines) {
            if (l.isNotEmpty() && !l[0].isWhitespace()) section = when {
                l.startsWith("SYNCHRONIZED FILES") -> "sync"
                l == "RESULT" -> "result"
                l.startsWith("==") || l.startsWith("MARKS") || l.startsWith("FOLDERS") -> "other"
                else -> section
            }
            when {
                l.startsWith("devices: ") -> devices = l.removePrefix("devices: ").split(" + ").map { it.trim() }.filter { it.isNotEmpty() && it != "none" }
                l.startsWith("started: ") -> wall = try {
                    SimpleDateFormat(STARTED_FORMAT, Locale.US).parse(l.removePrefix("started: ").substringBefore(" (").trim())?.time
                } catch (_: Exception) { null }
                l.startsWith(STATUS) -> status = true
                l.startsWith("synchronized files: ") -> syncOn = l.removePrefix("synchronized files: ").startsWith("on")
                STOP_LINE.containsMatchIn(l) -> stop = STOP_LINE.find(l)!!.groupValues[1].toDoubleOrNull()
                section == "sync" -> {
                    val t = l.trim()
                    when {
                        ROWS_LINE.containsMatchIn(l) -> rows = ROWS_LINE.find(l)!!.groupValues[1].toInt()
                        t.startsWith(BEING_WRITTEN) -> pending = true
                        l.startsWith("  not written") -> note = t
                        l.startsWith("  $PROBLEM") -> problems.add(l.removePrefix("  $PROBLEM").trim())
                    }
                }
                section == "result" -> RESULT_LINE.matchEntire(l)?.let { m ->
                    val (label, word, summary) = m.destructured
                    verdicts.add(label to when (word) { "lossless" -> true; "SAMPLES LOST" -> false; else -> null })
                    summaries.add(label to summary)
                }
            }
        }
        val syncNote = when {
            pending -> NOTE_INTERRUPTED
            note == NOTE_SWITCHED_OFF -> ""
            else -> historyNote(note, problems)
        }
        return Parsed(devices, wall, stop, !status && verdicts.isNotEmpty(), syncOn, pending, if (pending) 0 else rows, syncNote, verdicts, summaries)
    }
}
