package triple.recorder.yost

import android.content.Context
import android.os.SystemClock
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
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.concurrent.withLock

/** Where the Yost settings live: SharedPreferences on the phone, memory in tests. */
interface YostStore {
    fun load(): YostSettings
    fun save(s: YostSettings)
}

private class PrefsStore(private val ctx: Context) : YostStore {
    override fun load(): YostSettings = YostSettings.load(ctx)
    override fun save(s: YostSettings) = YostSettings.save(ctx, s)
}

/**
 * Yost TSS-3 IMUs. Live Bluetooth streaming of many sensors is not lossless (link capacity), so
 * the sensors RECORD ONBOARD and their files are downloaded after Stop, every chunk checked.
 *
 * Connect: every chosen sensor is checked (one connection opened at a time: Android fails
 * parallel connects with status 133). Up to YostSettings.maxLinks sensors are then HELD: a keeper
 * thread per sensor reads the battery and, between recordings, brings a dropped link back. The
 * sensors are set up for recording at once (pre-armed), so Record only sets the clocks and starts.
 *
 * Record: every held sensor at once, each on its own thread: set up if it is not, then at high
 * connection priority its clock is set, it starts logging (never twice) and its clock is measured.
 * Then every link is CLOSED except the shown sensor's (the live chart's), which is read a few
 * times a second. Measured on the Galaxy A26 with the ring streaming at 100 Hz: the ring lost
 * samples while 13 Yost links were held (balanced or low power) and while connections opened, but
 * stayed lossless next to one link read 10 times a second. [radioQuiet] turns true once every
 * sensor has started (or failed) and only that one link is left. The Hub starts the ring stream
 * only then. Stop (the ring is stopped first): the closed links are opened again one at a time,
 * each sensor's clock is measured and it is stopped, every file is downloaded, and all links stay
 * held for the next recording.
 *
 * More chosen sensors than links: they are checked and released at Connect, started in batches at
 * Record (connect, set up, start, release) and reconnected at Stop. The shown sensor is held all
 * along for the chart (one extra link).
 *
 * When a Galaxy Watch takes part ([watchTakesPart], decided at Connect), the engine uses the same batch path,
 * whatever the number of sensors, so only the chart's sensor is held between recordings. The sensors' own
 * firmware keeps every held link at a 30 ms interval (it renegotiates any longer one within about
 * 4 s), and on the Galaxy A26 13 such links next to the ring starved the watch's classic Bluetooth
 * link until it timed out (supervision timeout at full signal strength). At Connect, Record and Stop no more
 * than [watchLinks] sensors are then checked, started, stopped or downloaded at once, next to the chart's
 * held link (which is not counted). With 12 at a time the watch link timed out during the download in 1 of
 * 7 recordings, and with all 13 at once in 9 of 10. The measurements were made on 2026-12-03 and
 * 2026-12-04 (see docs/TESTS.md). Record then took 26 to 34 s instead of about 5 s to start 13 sensors.
 *
 * Clock: every sensor's clock is set to the session time (microseconds since Record) and then
 * measured against the phone's clock at the start and again just before the stop. The CSV time
 * column is the sensor's timestamp mapped through both (offset and drift, see ClockFit).
 *
 * Live chart: one reading at a time from the shown sensor, never during set-up, start, stop or
 * download, and never at the same time as anything else on that link (SensorUnit.io).
 *
 * Threads: start(), requestStop(), connect(), disconnect() return at once. The work runs on the
 * engine's own threads, each wrapped so that no exception can end the app or a recording.
 */
class YostEngine internal constructor(
    private val events: EngineEvents,
    private val factory: LinkFactory,
    private val store: YostStore,
    /** The shared clock, nanoseconds: SystemClock.elapsedRealtimeNanos() on the phone. */
    private val clockNanos: () -> Long,
) : DeviceEngine {

    constructor(ctx: Context, events: EngineEvents) : this(events, BleFactory(ctx.applicationContext),
        PrefsStore(ctx.applicationContext), { SystemClock.elapsedRealtimeNanos() })

    override val kind = Kind.YOST

    private enum class Phase { IDLE, STARTING, RECORDING, STOPPING, FINISHING }

    //------------------------------------------------------------ timing (tests shorten these)
    /** Pause before the first connection, so the radio has left scanning. */
    internal var settleMs = 600L
    internal var keeperTickMs = 1000L
    internal var batteryEveryMs = 60_000L
    /** How often the sensor that keeps its link while recording is asked whether it still records. */
    internal var statusEveryMs = 10_000L
    internal var pollTimeoutMs = 800L
    /** How long a check or a set-up between recordings waits for a dropped link. */
    internal var keeperReconnectMs = 30_000L
    /** One try of a keeper to bring a dropped link back (between recordings only). */
    internal var keeperOpenMs = 10_000L
    /** The keeper's pause after a failed try, doubling up to the maximum (the connect lock stays free meanwhile). */
    internal var keeperBackoffMs = 10_000L
    internal var keeperBackoffMaxMs = 60_000L
    /** How long a start or a stop waits for a link. A sensor not reachable at Stop within this time is left on its own. */
    internal var stepReconnectMs = 60_000L
    /** One try to open a closed link at Stop (a switched-off sensor must not hold up the others for long). */
    internal var stepOpenMs = 10_000L
    /** Connection attempts at Connect (a switched-off sensor should not hold Connect for minutes). */
    internal var checkAttempts = 3
    /** Sensors checked, started, stopped or downloaded at once while the watch takes part, next to the chart's held link (measured, see the class comment). */
    internal var watchLinks = 12

    private val recEvents = object : RecorderEvents {
        override fun info(text: String) = events.info(text)
        override fun warning(text: String) = events.warning(text)
        override fun unitChanged(unit: SensorUnit) = changedSoon()
        override fun status(text: String) {}
    }
    internal val rec = Recorder(factory, recEvents).also { r -> r.nowUs = { clockNanos() / 1000 } }

    private val units = LinkedHashMap<String, SensorUnit>()
    private fun all(): List<SensorUnit> = synchronized(units) { units.values.toList() }
    private fun unit(id: String): SensorUnit? = synchronized(units) { units[id] }
    private fun chosenUnits(): List<SensorUnit> = all().filter { it.chosen }.sortedBy { it.name }

    @Volatile private var phase = Phase.IDLE
    private val jobLock = Any()
    @Volatile private var job: Thread? = null
    @Volatile private var jobName = ""
    @Volatile private var cancelJob = false
    /** Disconnect was pressed and has not finished: Record must not start on links about to close. */
    @Volatile private var disconnectPending = false
    /** Links are held: every chosen sensor (no more than maxLinks at the last Connect), or only the chart's (more). */
    @Volatile private var holding = false
    /**
     * Whether a Galaxy Watch takes part in Record (set by the Hub). It is asked at Connect: while the watch
     * takes part only the chart's sensor is held between recordings (see the class comment).
     */
    @Volatile internal var watchTakesPart: () -> Boolean = { false }
    /** The watch took part at the last Connect: only the chart's sensor is held and [watchLinks] applies (kept until the next Connect or Disconnect). */
    @Volatile private var chartOnlyForWatch = false
    /** The watch is the only reason for holding only the chart's sensor (no more sensors than links). This flag selects the texts. */
    @Volatile private var watchIsTheReason = false
    @Volatile private var preview = false
    /** The sensor the user asked to chart (shownUnit() says which one is charted). */
    @Volatile private var shownId: String? = null
    /** The latest settings seen, for the cards' second line (never loaded in statuses()). */
    @Volatile private var lastSettings = YostSettings()

    //------------------------------------------------------------ the current recording
    @Volatile private var session: SessionContext? = null
    @Volatile private var sessionUnits: List<SensorUnit> = emptyList()
    /** Every sensor of the recording was held at Record (not more sensors than links). */
    @Volatile private var sessionHeld = false
    /** The recording started without held links because the watch took part: [watchLinks] applies. */
    @Volatile private var sessionWatchCap = false
    /** The watch was the only reason for starting without held links (not the link limit). This flag selects the texts. */
    @Volatile private var sessionForWatch = false
    @Volatile private var sessionSettings = YostSettings()
    /** The one sensor whose link stays open while recording (the live chart's), or null for none. */
    @Volatile private var sessionShown: SensorUnit? = null
    @Volatile private var stopping = false
    @Volatile private var startReported = false
    private val workers = ArrayList<Thread>()
    private val starters = ArrayList<Thread>()
    /** Links opened again at Stop so far, and how many there are (progress). */
    @Volatile private var relinkDone = 0
    @Volatile private var relinkTotal = 0

    private val liveBuf = LiveBuffer()
    @Volatile private var liveChannel = 39
    @Volatile private var poller: Thread? = null
    private val keepers = HashMap<String, Thread>()

    @Volatile private var lastChangedMs = 0L
    private fun changed() {
        lastChangedMs = System.currentTimeMillis()
        try { events.changed() } catch (_: Throwable) {}
    }
    private fun changedSoon() { if (System.currentTimeMillis() - lastChangedMs >= 250) changed() }

    /** A daemon thread whose failure is logged, never thrown (an uncaught exception would end the app). */
    private fun spawn(name: String, body: () -> Unit): Thread = thread(name = name, isDaemon = true) {
        try { body() } catch (_: InterruptedException) {
        } catch (t: Throwable) {
            try { events.warning("Yost: ${t.message ?: t.javaClass.simpleName} ($name)") } catch (_: Throwable) {}
        }
    }

    /** Run task for each sensor, at most cap at a time. The call blocks until all are done. */
    private fun pool(list: List<SensorUnit>, cap: Int, task: (SensorUnit) -> Unit) {
        if (list.isEmpty()) return
        val ex = Executors.newFixedThreadPool(maxOf(1, minOf(cap, list.size))) { r -> Thread(r, "yost-step").apply { isDaemon = true } }
        for (u in list) ex.execute {
            try { task(u) } catch (t: Throwable) {
                u.error = t.message ?: t.javaClass.simpleName
                u.state = "failed"
                changed()
            }
        }
        ex.shutdown()
        while (!ex.awaitTermination(1, TimeUnit.HOURS)) { /* every step has its own time limits */ }
    }

    private fun runJob(name: String, body: () -> Unit): Boolean {
        synchronized(jobLock) {
            if (job?.isAlive == true) return false
            jobName = name
            cancelJob = false
            job = spawn("yost-$name") { try { body() } finally { changed() } }
            return true
        }
    }

    private val jobRunning: Boolean get() = job?.isAlive == true

    private fun maxLinks(st: YostSettings) = st.maxLinks.coerceIn(1, 20)

    private fun watchNow(): Boolean = try { watchTakesPart() } catch (_: Throwable) { false }

    /** Sensors connected at once when they are started, stopped or downloaded without held links. */
    private fun batchCap(st: YostSettings, forWatch: Boolean) =
        if (forWatch) minOf(maxLinks(st), watchLinks.coerceAtLeast(1)) else maxLinks(st)

    /** High connection priority (true) or balanced (false). Links that cannot choose ignore it. */
    private fun fast(u: SensorUnit, on: Boolean) { try { u.link?.fast(on) } catch (_: Exception) {} }

    private fun linkProblem(u: SensorUnit, t: Throwable) = t is LinkLostException || u.link?.connected != true

    //================================================================= DeviceEngine: devices
    override val active: Boolean get() = all().any { it.chosen }

    override val connected: Boolean get() = holding || jobRunning || all().any { it.link != null }

    /**
     * Recording: true once every sensor has started (or failed) and no link is open but the chart
     * sensor's. Stopping: false (links open again). Between recordings: true, this engine has no
     * start-up running (it must never keep another engine from starting).
     */
    override val radioQuiet: Boolean get() {
        if (session == null) return true
        if (phase != Phase.STARTING && phase != Phase.RECORDING) return false
        if (!sessionUnits.all { it.startResolved }) return false
        val keep = sessionShown
        return all().all { it === keep || it.link?.connected != true }
    }

    override fun offer(address: String, name: String, rssi: Int): Boolean {
        if (!name.startsWith("YL-TSS-")) return false
        synchronized(units) {
            val u = units[address]
            if (u == null) units[address] = SensorUnit(SensorRef(address, name)).also { it.rssi = rssi }
            else u.rssi = rssi
        }
        return true
    }

    override fun choose(id: String, chosen: Boolean) {
        val u = unit(id) ?: return
        u.chosen = chosen
        changed()
    }

    /**
     * While recording, only the sensor that kept its link can be charted (the others record with
     * their links closed). Between recordings, any held sensor can be charted. With more sensors than
     * links, only the chart's sensor is held: another one is held from the next Connect.
     */
    override fun showLive(id: String) {
        val u = unit(id) ?: return
        if (session != null) {
            val cur = sessionShown
            if (u !== cur) events.info("${u.name} cannot be charted while it records: " +
                (cur?.let { "only ${it.name} keeps its link" } ?: "no sensor keeps its link") +
                " (the others record onboard with their links closed, so that the radio remains available to the ring stream). The chart remains unchanged.")
            return
        }
        shownId = id
        if (holding && !u.held && u.chosen)
            events.info("${u.name} is charted from the next Connect: " +
                (if (watchIsTheReason) "while the Galaxy Watch takes part" else "with more sensors than links") + ", only the chart's sensor is held.")
        changed()
    }

    /** The chart reads this sensor now (false: it is charted from the next Connect, or not while recording). */
    fun charts(id: String): Boolean = shownUnit()?.ref?.id == id

    /** A recording of the Yost sensors is open (started and not yet saved). */
    val recordingOpen: Boolean get() = session != null

    override fun setPreview(on: Boolean) {
        preview = on
        if (!on) return
        //Back from the Settings screen: set the held sensors up again now if the settings changed,
        //so Record does not have to
        rearmStale()
    }

    override fun statuses(): List<DeviceStatus> = all().sortedBy { it.name }.map { u ->
        DeviceStatus(Kind.YOST, u.ref.id, u.name, toneOf(u), stateOf(u), u.battery, null, u.rssi, detailOf(u), u.chosen)
    }

    private fun stateOf(u: SensorUnit): String {
        val s = u.state
        val base = when (s) {
            "failed" -> "failed: ${u.error ?: "unknown error"}"
            "downloading" -> if (u.total > 0) "downloading ${minOf(100L, 100 * u.downloaded / u.total)} %" else "downloading"
            "connecting" -> "connecting"
            else -> s
        }
        return u.note?.let { "$base · $it" } ?: base
    }

    private fun toneOf(u: SensorUnit): Tone = when {
        u.state == "failed" -> Tone.ERROR
        u.note != null -> Tone.WARN
        u.state.startsWith("recording") -> Tone.RECORDING
        u.state == "found" -> Tone.OFF
        u.state in READY_STATES -> Tone.READY
        else -> Tone.BUSY
    }

    private fun detailOf(u: SensorUnit): String {
        val parts = ArrayList<String>()
        u.firmware?.let { parts.add("fw ${shortFirmware(it)}") }
        val inSession = sessionUnits.any { it === u } && session != null
        val st = if (inSession) sessionSettings else lastSettings
        val hz = if (u.recordSize > 0) u.hz else st.hz
        val chans = if (u.recordSize > 0) u.slots.size - 1 else st.slotsFor(u.name).count { it.cmd != 94 }
        parts.add("${YostSettings.fmt(hz)} Hz")
        parts.add("$chans channel${if (chans == 1) "" else "s"}")
        if (u.refused.isNotEmpty()) parts.add("${u.refused.size} setting(s) refused")
        return parts.joinToString(" · ")
    }

    //================================================================= connect / disconnect
    override fun connect() {
        if (phase != Phase.IDLE) return
        if (runJob("connect") { connectJob() }) changed()
    }

    private fun connectJob() {
        val st = store.load()
        BleLink.idlePriority = if (st.idleLowPower) android.bluetooth.BluetoothGatt.CONNECTION_PRIORITY_LOW_POWER
                               else android.bluetooth.BluetoothGatt.CONNECTION_PRIORITY_BALANCED
        lastSettings = st
        val cap = maxLinks(st)
        val list = all()
        val chosen = list.filter { it.chosen }.sortedBy { it.name }
        //A watch taking part: only the chart's sensor is held (the watch's Bluetooth link needs the radio time)
        val forWatch = chosen.size >= 2 && watchNow()     //also with more sensors than links: the watch's cap applies
        chartOnlyForWatch = forWatch
        watchIsTheReason = forWatch && chosen.size <= cap
        val holdAll = chosen.size in 1..cap && !forWatch
        //Sensors connected at once during the check (no more than the watch's cap while it takes part)
        val atOnce = batchCap(st, forWatch)
        //More sensors than links: only the chart's sensor is held (one extra link)
        val chart = if (holdAll || chosen.isEmpty()) null else chosen.firstOrNull { it.ref.id == shownId } ?: chosen.first()
        fun keep(u: SensorUnit) = holdAll || u === chart
        //Let go of what should no longer be held (left out, or now more sensors than links or a watch)
        val drop = list.filter { it.held && (!it.chosen || !keep(it)) }
        if (drop.isNotEmpty()) pool(drop, atOnce) { release(it, st) }
        if (chosen.isEmpty()) { holding = false; return }
        if (!holdAll) holding = false
        Thread.sleep(settleMs)
        events.info("Checking ${chosen.size} Yost sensor(s)" + when {
            holdAll -> ". Their links are held."
            watchIsTheReason -> ". The Galaxy Watch takes part, so their links are released and reconnected at Record to start the sensors " +
                "(${chart?.name} stays connected for the chart). More held links leave the watch's Bluetooth link too little radio time."
            else -> ". There are more than $cap, so their links are released and the sensors are started in batches at Record (${chart?.name} stays connected for the chart)."
        })
        for (u in chosen) { u.state = "checking"; u.error = null; u.checked = false }
        changed()
        fun checkOne(u: SensorUnit) {
            if (cancelJob) { u.state = "found"; return }
            u.io.withLock {
                try {
                    u.within(keeperReconnectMs) { rec.checkSensor(u, checkAttempts) { ids -> YostOptions.readableKeys(ids) } }
                    if (keep(u)) {
                        u.held = true
                        u.state = if (u.armedFor(st.fingerprint(u.name))) "ready" else "checked"
                        startKeeper(u)
                    } else {
                        u.within(keeperReconnectMs) { u.restoredText = rec.restore(u, header = true, settings = st.restoreAfter) }
                        rec.disconnect(u)
                        u.state = "checked (batch)"
                    }
                } catch (t: Throwable) {
                    u.checked = false
                    u.error = t.message ?: t.javaClass.simpleName
                    u.state = "failed"
                    u.held = false
                    u.ready = false
                    u.armedFp = null
                    try { if (u.link?.connected == true) u.within(keeperReconnectMs) { rec.restore(u, header = true, settings = st.restoreAfter) } } catch (_: Exception) {}
                    try { rec.disconnect(u) } catch (_: Exception) {}
                }
            }
            changed()
        }
        pool(chosen, atOnce) { checkOne(it) }
        //Android now and then refuses a connection (status 133) even to a near, charged sensor: one more round
        //for those after a short pause, so a field test does not need a second Connect (seen with 13 sensors)
        val again = chosen.filter { !it.checked && !cancelJob }
        if (again.isNotEmpty()) {
            events.info("Yost: trying ${again.joinToString { it.name }} once more.")
            Thread.sleep(2000)
            pool(again, atOnce) { checkOne(it) }
        }
        val ok = chosen.filter { it.checked }
        try { mergeIntoSettings(ok) } catch (e: Exception) { events.warning("Yost: could not save what the sensors reported (${e.message}).") }
        reportCheck(chosen, ok, st)
        holding = !cancelJob && ok.any { it.held }
        if (holding) {
            ensurePoller()
            //Set the held sensors up now, so Record only has to set the clocks and start
            val st2 = store.load()
            lastSettings = st2
            val blocked = st2.checkedWrites().second
            if (blocked.isNotEmpty()) events.warning("Yost settings not written (they are reserved for the app or would change the sensor permanently): ${blocked.joinToString()}.")
            val held = ok.filter { it.held }
            pool(held, atOnce) { armHeld(it, st2) }
            if (holdAll && ok.all { it.ready }) events.info("Yost: ${ok.size} sensor(s) ready. Record starts them at once.")
        }
    }

    private fun reportCheck(chosen: List<SensorUnit>, ok: List<SensorUnit>, st: YostSettings) {
        val bad = chosen.filter { !it.checked }
        if (bad.isEmpty()) events.info("All ${chosen.size} Yost sensor(s) answered.")
        else events.warning("Not reachable: ${bad.joinToString { "${it.name} (${it.error})" }}. Check that it is switched on, " +
                            "charged and near the phone, then press Disconnect and Connect, or leave it out.")
        for (u in ok) {
            val supported = u.streamable ?: continue
            val missing = st.slotsFor(u.name).filter { it.cmd !in supported }
            if (missing.isNotEmpty()) events.warning("${u.name} cannot record: ${missing.joinToString { Channels.name(it) }}. Change its channels in Settings.")
        }
        val low = ok.filter { (it.battery ?: 100) < 20 }
        if (low.isNotEmpty()) events.warning("Low battery: ${low.joinToString { "${it.name} ${it.battery}%" }}. Charge the sensor(s) before a long recording.")
    }

    /** What the sensors reported goes into the settings, for the Settings screen's rows. */
    private fun mergeIntoSettings(ok: List<SensorUnit>) {
        if (ok.isEmpty()) return
        val st = store.load()
        for (u in ok) for ((kind, ids) in u.validIds) {
            val merged = (st.validIds[kind]?.split(',').orEmpty() + ids.split(',')).map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            if (merged.isNotEmpty()) st.validIds[kind] = merged.joinToString(",")
        }
        val keys = ok.flatMap { it.known.keys }.distinct()
        for (k in keys) {
            val vals = ok.sortedBy { it.name }.mapNotNull { it.known[k]?.trim() }.filter { it.isNotEmpty() }.distinct()
            if (vals.isEmpty()) continue
            st.known[k] = if (k.startsWith("valid_")) vals.flatMap { it.split(',') }.map { it.trim() }.filter { it.isNotEmpty() }.distinct().joinToString(",")
                          else vals.joinToString(" / ")         //sensors that differ show every value
        }
        store.save(st)
    }

    /**
     * Set a held sensor up for recording if it is not set up for these settings yet. Everything,
     * the failure report included, runs while holding the sensor's lock: a start waiting for it then
     * finds its state and its reconnect limit as they should be.
     */
    private fun armHeld(u: SensorUnit, st: YostSettings) {
        u.io.withLock {
            try {
                if (!u.held || phase != Phase.IDLE || cancelJob) return
                if (u.armedFor(st.fingerprint(u.name))) return
                u.state = "arming"; changed()
                u.within(keeperReconnectMs) { arm(u, st) }
                u.error = null
                u.state = "ready"
                try { u.link?.idle() } catch (_: Exception) {}
            } catch (t: Throwable) {
                u.error = "not set up (${t.message ?: t.javaClass.simpleName})"
                u.state = "failed"
                events.warning("${u.name} could not be set up for recording (${t.message ?: t.javaClass.simpleName}). The set-up is repeated at Record.")
            } finally {
                changed()
            }
        }
    }

    private fun arm(u: SensorUnit, st: YostSettings) =
        rec.arm(u, st.hz, st.slotsFor(u.name), st.checkedWrites().first, st.fingerprint(u.name))

    override fun disconnect() {
        if (phase != Phase.IDLE) return
        holding = false
        chartOnlyForWatch = false
        watchIsTheReason = false
        cancelJob = true
        disconnectPending = true
        spawn("yost-disconnect") {
            try { job?.join(120_000) } catch (_: InterruptedException) {}
            val ran = runJob("disconnect") {
                try {
                    if (phase != Phase.IDLE) return@runJob
                    val st = store.load()
                    val list = all().filter { it.held || it.link != null }
                    pool(list, maxOf(1, list.size)) { release(it, st) }
                    if (list.isNotEmpty()) events.info("Yost: ${list.size} sensor(s) released" +
                        if (st.restoreAfter) ". Their own settings were restored." else ".")
                } finally { disconnectPending = false }
            }
            if (!ran) { disconnectPending = false; events.warning("Yost: Disconnect could not run (still busy). Press it again.") }
        }
        changed()
    }

    /** Stop holding a sensor: put back what the app changed (header always), close the link. */
    private fun release(u: SensorUnit, st: YostSettings) {
        u.held = false
        u.io.withLock {
            u.letGo = false
            u.within(20_000L) {
                if (u.link != null) {
                    u.restoredText = try { rec.restore(u, header = true, settings = st.restoreAfter) }
                    catch (e: Exception) {
                        events.warning("${u.name}: its settings could not be restored (${e.message}). Nothing was saved on it: " +
                                       "switching it off and on restores its own settings.")
                        "not restored (${e.message})"
                    }
                }
                rec.disconnect(u)
                u.ready = false
                u.armedFp = null
            }
            u.note = null
            if (u.state != "failed") u.state = "found"
        }
        changed()
    }

    //================================================================= keepers and live chart
    private fun startKeeper(u: SensorUnit) {
        synchronized(keepers) {
            if (keepers[u.ref.id]?.isAlive == true) return
            keepers[u.ref.id] = spawn("yost-keep-${u.name}") { keep(u) }
        }
    }

    private fun recordingNow(u: SensorUnit) =
        phase == Phase.RECORDING && u.started && u.recording && sessionUnits.any { it === u }

    /**
     * Looks after one held link: battery, a dropped link (brought back between recordings only:
     * opening a connection while the ring streams costs it samples), and (while recording) that
     * the chart's sensor still logs. One reconnect try at a time, with growing pauses after a
     * failed one, so a sensor that is off leaves the shared connect lock free.
     */
    private fun keep(u: SensorUnit) {
        var lastBattery = System.currentTimeMillis()
        var lastStatus = System.currentTimeMillis()
        var lostAt = 0L
        var nextTry = 0L
        var backoff = keeperBackoffMs
        while (u.held) {
            try {
                Thread.sleep(keeperTickMs)
                if (!u.held) break
                //Closed on purpose while it records: opened again at Stop
                if (u.letGo) { lostAt = 0L; continue }
                val link = u.link
                if (link == null || !link.connected) {
                    val now = System.currentTimeMillis()
                    if (lostAt == 0L) {
                        lostAt = now
                        if (phase == Phase.IDLE || phase == Phase.RECORDING) {
                            val inRec = recordingNow(u)
                            u.note = if (inRec) LOST_RECORDING else LOST_IDLE
                            events.warning("${u.name}: Bluetooth link lost. " +
                                if (inRec) "It keeps recording onboard and is reconnected at Stop." else "It is being reconnected.")
                            changed()
                        }
                    }
                    if (phase == Phase.IDLE && u.note == LOST_RECORDING) { u.note = LOST_IDLE; changed() }
                    //Only when nothing else uses the link: a start, stop or download reconnects by itself
                    if (phase == Phase.IDLE && now >= nextTry && u.io.tryLock()) {
                        var ok = false
                        try {
                            if (!u.held || u.letGo || u.link?.connected == true) ok = true
                            else {
                                val before = u.state
                                try { rec.reconnect(u, keeperOpenMs, keeperOpenMs, attempts = 1); ok = true }
                                catch (e: InterruptedException) { throw e }
                                catch (_: Exception) { /* tried again after the pause */ }
                                if (ok && (before == "failed" || u.state == "connecting" || u.state == "failed")) {
                                    u.state = if (u.armedFor(lastSettings.fingerprint(u.name))) "ready" else "checked"
                                    u.error = null
                                } else if (!ok && u.state == "connecting") u.state = before
                            }
                        } finally { u.io.unlock() }
                        if (ok) backoff = keeperBackoffMs
                        else { nextTry = System.currentTimeMillis() + backoff; backoff = minOf(backoff * 2, keeperBackoffMaxMs) }
                    }
                    continue
                }
                if (lostAt != 0L) {
                    if (u.note == LOST_IDLE || u.note == LOST_RECORDING) u.note = null
                    events.info("${u.name}: link re-established after ${(System.currentTimeMillis() - lostAt) / 1000} s.")
                    lostAt = 0L
                    nextTry = 0L
                    backoff = keeperBackoffMs
                    changed()
                }
                if (u.restarted) afterRestart(u)
                val now = System.currentTimeMillis()
                if (recordingNow(u) && now - lastStatus >= statusEveryMs) { lastStatus = now; checkLogging(u) }
                if (now - lastBattery >= batteryEveryMs && (phase == Phase.IDLE || phase == Phase.RECORDING)) {
                    lastBattery = now
                    readBattery(u)
                }
            } catch (_: InterruptedException) {
                break
            } catch (_: Throwable) { /* a keeper must never die */ }
        }
    }

    /**
     * The sensor was switched off and on: its settings are its own again, and a recording on it has
     * ended. This runs only when no step is using the link (a step deals with a restart itself).
     * Otherwise it runs at the next tick.
     */
    private fun afterRestart(u: SensorUnit) {
        if (!u.io.tryLock()) return
        var inRecording = false
        try {
            if (!u.restarted) return
            u.restarted = false
            u.armedFp = null
            u.ready = false
            inRecording = sessionUnits.any { it === u } && u.recording && phase != Phase.IDLE
            if (inRecording) u.note = "restarted: its recording ended"
        } finally { u.io.unlock() }
        if (inRecording) events.alert("${u.name} was switched off and on, which ended its onboard recording. The recorded part is downloaded at Stop.")
        else events.warning("${u.name} was switched off and on. It is set up again before it records.")
        changed()
    }

    private fun checkLogging(u: SensorUnit) {
        if (!u.io.tryLock(300, TimeUnit.MILLISECONDS)) return
        try {
            val s = u.sensor ?: return
            if (!recordingNow(u)) return
            val status = try { s.loggingStatus(timeoutMs = 1500, tries = 1) }
                         catch (e: LateReplyException) { try { s.drain(100, 1000) } catch (_: Exception) {}; return }
            if (status == 0) {
                //Already reported when the sensor came back after being switched off and on
                if (u.note?.startsWith("NOT") != true && u.note?.startsWith("restarted") != true) {
                    u.note = "NOT recording onboard"
                    events.alert("${u.name} is no longer recording (its battery may be discharged, or it may have been switched off). What it recorded is downloaded at Stop.")
                }
            } else {
                if (u.state == "recording") u.state = "recording ✓"
                if (u.note?.startsWith("NOT") == true) u.note = null
            }
            changed()
        } catch (_: Exception) {
        } finally { u.io.unlock() }
    }

    private fun readBattery(u: SensorUnit) {
        if (!u.io.tryLock(300, TimeUnit.MILLISECONDS)) return
        try {
            val s = u.sensor ?: return
            if (!s.header.usable || u.link?.connected != true) return
            u.battery = s.batteryPercent(timeoutMs = 1500, tries = 1)
            if ((u.battery ?: 100) < 10 && u.note == null) events.warning("${u.name}: battery ${u.battery} %.")
            changedSoon()
        } catch (e: LateReplyException) {
            try { u.sensor?.drain(100, 1000) } catch (_: Exception) {}
        } catch (_: Exception) {
        } finally { u.io.unlock() }
    }

    private fun ensurePoller() {
        synchronized(keepers) {
            if (poller?.isAlive == true) return
            poller = spawn("yost-live") { pollLoop() }
        }
    }

    /** The charted sensor: while recording, the one that kept its link. Otherwise the wanted one if it is held, else the first held one. */
    private fun shownUnit(): SensorUnit? {
        if (session != null) return sessionShown
        val list = all()
        shownId?.let { id -> list.firstOrNull { it.ref.id == id && it.held }?.let { return it } }
        return list.filter { it.held && it.chosen }.minByOrNull { it.name } ?: list.filter { it.held }.minByOrNull { it.name }
    }

    private fun channelOf(st: YostSettings) = st.liveChannel.takeIf { it == 39 || it == 38 || it == 7 } ?: 39

    private fun pollAllowed(u: SensorUnit, st: YostSettings): Boolean {
        if (!u.held || u.letGo || !u.ready || u.link?.connected != true || u.sensor?.header?.usable != true) return false
        return when (phase) {
            Phase.IDLE -> preview
            Phase.RECORDING -> st.liveDuringRecording && u === sessionShown && recordingNow(u)
            else -> false              //never during set-up, start, stop or download
        }
    }

    private fun pollLoop() {
        var st = store.load()
        var loadedAt = System.currentTimeMillis()
        liveChannel = channelOf(st)
        while (holding) {
            val t0 = System.currentTimeMillis()
            try {
                if (t0 - loadedAt > 2000) { st = store.load(); loadedAt = t0; liveChannel = channelOf(st) }
                val u = shownUnit()
                if (u != null && pollAllowed(u, st)) pollOnce(u, st)
            } catch (_: InterruptedException) {
                break
            } catch (_: Throwable) { }
            val period = (1000.0 / st.livePollHz.coerceIn(0.5, 50.0)).toLong()
            try { Thread.sleep(maxOf(5L, period - (System.currentTimeMillis() - t0))) } catch (_: InterruptedException) { break }
        }
    }

    /** One live reading, only if nothing else is using the link right now. */
    private fun pollOnce(u: SensorUnit, st: YostSettings) {
        if (!u.io.tryLock()) return
        try {
            if (!pollAllowed(u, st)) return
            val s = u.sensor ?: return
            val ch = channelOf(st)
            if (ch == Tss3.CMD_UNTARED_EULER && u.eulerLabels == null) {
                //The sensor's own names for its Euler angles, once (one request instead of a reading)
                val label = try { s.streamingLabel(ch, timeoutMs = pollTimeoutMs, tries = 1) } catch (e: CommandFailedException) { "" }
                val parts = label.split(',').map { it.trim() }.filter { it.isNotEmpty() }
                u.eulerLabels = if (parts.size == 3) parts else listOf("pitch", "yaw", "roll")
                return
            }
            val v = s.vector3(ch, timeoutMs = pollTimeoutMs, tries = 1)
            if (ch == Tss3.CMD_UNTARED_EULER) for (i in 0..2) v[i] = Math.toDegrees(v[i].toDouble()).toFloat()
            liveBuf.add(liveKey(u, ch), clockNanos() / 1_000_000L, v)
        } catch (e: LateReplyException) {
            try { u.sensor?.drain(100, 1000) } catch (_: Exception) {}
        } catch (_: Exception) {
        } finally { u.io.unlock() }
    }

    private fun liveKey(u: SensorUnit, ch: Int) = "${u.ref.id}/$ch"

    private val liveSource = object : LiveSource {
        override val title: String get() {
            val name = shownUnit()?.name ?: "Yost"
            return "$name · " + when (liveChannel) { 38 -> "gyro"; 7 -> "orientation"; else -> "accel" }
        }
        override val unit: String get() = when (liveChannel) { 38 -> "rad/s"; 7 -> "deg"; else -> "g" }
        override val channels: List<String> get() =
            if (liveChannel == 7) shownUnit()?.eulerLabels ?: listOf("pitch", "yaw", "roll") else listOf("x", "y", "z")
        override fun snapshot(max: Int, out: Array<FloatArray>): Int {
            val u = shownUnit() ?: return 0
            return liveBuf.snapshot(liveKey(u, liveChannel), max, out)
        }
        override val rateHz: Double get() {
            val u = shownUnit() ?: return 0.0
            return liveBuf.rateHz(liveKey(u, liveChannel), clockNanos() / 1_000_000L)
        }
        override val ageMs: Long get() {
            val u = shownUnit() ?: return Long.MAX_VALUE
            return liveBuf.ageMs(liveKey(u, liveChannel), clockNanos() / 1_000_000L)
        }
    }

    override fun live(): LiveSource? {
        val u = shownUnit() ?: return null
        return if (u.held || u === sessionShown) liveSource else null
    }

    //================================================================= record
    override fun notReadyReason(): String? {
        if (disconnectPending) return "releasing the sensors"
        if (jobRunning && jobName != "arm") return if (jobName == "disconnect") "releasing the sensors" else "still checking the sensors"
        if (phase != Phase.IDLE) return "still saving the last recording"
        val st = try { store.load() } catch (e: Exception) { return "settings could not be read (${e.message})" }
        lastSettings = st
        return notReady(chosenUnits(), st)
    }

    private fun notReady(list: List<SensorUnit>, st: YostSettings): String? {
        if (list.isEmpty()) return "no sensor chosen"
        val failed = list.filter { !it.checked && it.error != null }
        if (failed.isNotEmpty()) return "${failed.joinToString { it.name }} did not answer at Connect: press Disconnect and Connect, or leave it out"
        val unchecked = list.filter { !it.checked }
        if (unchecked.isNotEmpty()) return "press Connect first (${unchecked.joinToString { it.name }} not checked yet)"
        val held = list.count { it.held }
        //All held (no more than the link limit, no watch at Connect), or at most the chart's one
        if (list.size <= maxLinks(st) && !chartOnlyForWatch) { if (held != list.size) return "the chosen sensors changed: press Disconnect and Connect" }
        else if (held > 1) return "more sensors chosen than the link limit: press Disconnect and Connect"
        for (u in list) {
            val p = Channels.problems(listOf(Channels.TIMESTAMP) + st.slotsFor(u.name))
            if (p.isNotEmpty()) return "${u.name}: ${p.first()}"
        }
        return null
    }

    override fun start(s: SessionContext): String? {
        synchronized(this) {
            if (phase != Phase.IDLE) return "still busy with the last recording"
            if (disconnectPending) return "releasing the sensors"
            if (jobRunning && jobName != "arm") return "still checking the sensors"
            val st = store.load()
            lastSettings = st
            val list = chosenUnits()
            notReady(list, st)?.let { return it }
            val held = list.filter { it.held }
            //The chart's sensor keeps its link while recording, and every other link is closed
            val shown = if (!st.liveDuringRecording) null
                        else held.firstOrNull { it.ref.id == shownId } ?: held.firstOrNull()
            for (u in list) u.newSession()
            rec.syncRef = s.t0Nanos / 1000
            rec.spoolDir = null
            sessionSettings = st
            sessionUnits = list
            sessionHeld = held.size == list.size
            sessionWatchCap = !sessionHeld && chartOnlyForWatch
            sessionForWatch = !sessionHeld && watchIsTheReason
            sessionShown = shown
            session = s
            stopping = false
            startReported = false
            relinkDone = 0; relinkTotal = 0
            synchronized(workers) { workers.clear(); starters.clear() }
            phase = Phase.STARTING
            val blocked = st.checkedWrites().second
            if (blocked.isNotEmpty()) events.warning("Yost settings not written (they are reserved for the app or would change the sensor permanently): ${blocked.joinToString()}.")
            //The watch was switched on or off after Connect: this recording runs as Connect left it
            val watch = watchNow()
            if (watch && sessionHeld && list.size > 1)
                events.info("Yost: the Galaxy Watch takes part but every Yost link is held (it was not taking part at Connect). " +
                    "Press Disconnect and Connect before the next recording, so that only the chart's sensor is held and the watch's Bluetooth link keeps its radio time.")
            if (!watch && sessionForWatch)
                events.info("Yost: the Galaxy Watch no longer takes part. Press Disconnect and Connect before the next recording to hold every Yost link again (Record then starts them in a few seconds).")
            events.info("Yost: starting ${list.size} sensor(s) at ${YostSettings.fmt(st.hz)} Hz, recording onboard" +
                (if (sessionHeld) "" else ", ${minOf(batchCap(st, sessionWatchCap), list.count { !it.held })} at a time") + ". While recording, " +
                when {
                    shown == null -> "every link is closed until Stop."
                    list.size == 1 -> "its link stays open for the chart."
                    else -> "only ${shown.name} keeps its link (for the chart), and the others are reconnected at Stop."
                })
            //Held but left out of this recording: released now, so no other link stays open
            for (u in all().filter { !it.chosen && (it.held || it.link != null) }) addWorker(spawn("yost-release-${u.name}") { release(u, st) })
            for (u in held) addStarter(spawn("yost-start-${u.name}") { startHeld(u, st, keep = u === shown) })
            val batch = list.filter { !it.held }
            if (batch.isNotEmpty()) addStarter(spawn("yost-start") { pool(batch, batchCap(st, sessionWatchCap)) { startReleased(it, st) } })
        }
        changed()
        return null
    }

    private fun addWorker(t: Thread) { synchronized(workers) { workers.add(t) } }
    private fun addStarter(t: Thread) { synchronized(workers) { starters.add(t) } }

    /**
     * A held sensor: it is set up if needed, then the clock setting, the tare (if any), the start and
     * the clock measurement run at high priority. Then its link is closed (it records onboard and is
     * reconnected at Stop) unless it is the chart's, which goes back to balanced priority and stays open.
     */
    private fun startHeld(u: SensorUnit, st: YostSettings, keep: Boolean) {
        try {
            u.within(stepReconnectMs) {
                if (stopping) throw CommandFailedException(STOPPED_BEFORE_START)
                u.state = "starting"; changed()
                //Its keeper could not bring the link back: one short try, since the ring stream waits for every start
                if (u.link?.connected != true) u.within(stepOpenMs) { rec.ensureLinked(u) }
                rec.ensureLinked(u)
                startSteps(u, st)
                u.state = "recording"; changed()
                measureStart(u)
            }
        } catch (t: Throwable) {
            leaveOut(u, t.message ?: t.javaClass.simpleName)
        } finally {
            u.io.withLock {
                fast(u, false)
                //Closed also when its start failed: no link but the chart's stays open while recording
                if (!keep) letGoNow(u)
            }
            startResolved(u)
        }
    }

    /** Close a held sensor's link while it records. The reply header stays the app's for the download. */
    private fun letGoNow(u: SensorUnit) {
        u.letGo = true
        try { rec.disconnect(u) } catch (_: Exception) {}
        if (u.started && u.recording) u.state = "recording (onboard)"
        changed()
    }

    /**
     * Set up if needed, then clock, (tare) and start, all in one epoch: a sensor found switched off
     * and on meanwhile (its recording settings are gone) is set up again before it starts.
     */
    private fun startSteps(u: SensorUnit, st: YostSettings) {
        val fp = st.fingerprint(u.name)
        var redo = 0
        while (true) {
            if (!u.armedFor(fp)) {
                u.state = "arming"; changed()
                arm(u, st)
                u.state = "starting"; changed()
            }
            if (stopping) throw CommandFailedException(STOPPED_BEFORE_START)
            val e = u.epoch
            fast(u, true)
            u.batteryAtStart = u.battery
            rec.setClock(u)
            if (st.tareAtStart) rec.tare(u)
            if (u.epoch == e && u.armedFor(fp)) {
                try { rec.begin(u, e); return } catch (_: SensorRestartedException) { }
            }
            if (++redo >= 3) throw CommandFailedException("${u.name} was switched off and on repeatedly while it was being started")
            events.info("${u.name} was switched off and on while it was being started. It is set up again before it starts.")
        }
    }

    /** More sensors than links: connect, set up, start, measure the clock, release. */
    private fun startReleased(u: SensorUnit, st: YostSettings) {
        try {
            u.within(stepReconnectMs) {
                if (stopping) throw CommandFailedException(STOPPED_BEFORE_START)
                u.state = "starting"; changed()
                rec.ensureLinked(u)
                startSteps(u, st)
                measureStart(u)
                //Let go while recording (the reply header stays the app's until the download)
                fast(u, false)
                rec.disconnect(u)
                u.state = "recording (onboard)"; changed()
            }
        } catch (t: Throwable) {
            leaveOut(u, t.message ?: t.javaClass.simpleName)
            u.io.withLock {
                //Not recording: its own settings go back now. One that may be recording is stopped at Stop.
                if (!u.recording) try {
                    if (u.link?.connected == true) u.within(stepReconnectMs) { u.restoredText = rec.restore(u, header = true, settings = st.restoreAfter) }
                } catch (_: Exception) {}
                try { rec.disconnect(u) } catch (_: Exception) {}
            }
        } finally {
            startResolved(u)
        }
    }

    private fun measureStart(u: SensorUnit) {
        //The clock was just set to the session time, so its offset is near 0: a late reply is off by the reply timeout
        u.syncStart = try { rec.measureClock(u, expectUs = 0L, tolUs = rec.replyTimeoutMs * 1000 / 2) } catch (_: Exception) { null }
        if (u.syncStart == null)
            events.warning("${u.name}: its clock could not be measured at the start. Its session times rely on the clock setting alone.")
    }

    private fun leaveOut(u: SensorUnit, why: String) {
        u.error = why
        u.state = "failed"
        events.warning("${u.name} could not be started ($why). It is left out of this recording, and the others continue recording.")
        changed()
    }

    private fun startResolved(u: SensorUnit) {
        u.startResolved = true
        changed()
        val list = sessionUnits
        synchronized(this) {
            if (startReported || !list.all { it.startResolved }) return
            startReported = true
            if (phase == Phase.STARTING) phase = Phase.RECORDING
        }
        val ok = list.filter { it.started }
        if (ok.isEmpty()) events.warning("No Yost sensor could be started. The other devices continue recording.")
        else events.info("Yost: ${ok.size} of ${list.size} sensor(s) recording onboard. Their data are downloaded after Stop.")
    }

    override val allRecording: Boolean get() {
        val list = sessionUnits
        return session != null && list.isNotEmpty() && list.all { it.startResolved }
    }

    override val dataSeconds: Double get() {
        if (session == null) return 0.0
        val list = sessionUnits.filter { it.started && it.recording }
        if (list.isEmpty()) return 0.0
        val now = clockNanos() / 1000 - rec.syncRef
        return maxOf(0.0, list.minOf { (now - it.startedAtUs) / 1e6 })
    }

    //================================================================= stop + files
    override fun requestStop() {
        val list: List<SensorUnit>
        synchronized(this) {
            if (phase != Phase.STARTING && phase != Phase.RECORDING) return
            phase = Phase.STOPPING
            stopping = true
            list = sessionUnits
            relinkDone = 0; relinkTotal = 0
        }
        //The Hub has stopped the ring by now, so links may open again. Batch sensors are stopped in finish().
        addWorker(spawn("yost-stop") { stopHeldUnits(list.filter { it.held }) })
        changed()
    }

    /** Held sensors: the one with its link open stops at once, and the closed links are opened again one at a time. */
    private fun stopHeldUnits(held: List<SensorUnit>) {
        joinStarters()                  //a start running now sees `stopping` and ends soon
        val open = held.filter { it.link?.connected == true }
        for (u in open) addWorker(spawn("yost-stop-${u.name}") { stopHeld(u) })
        relinkAll(held.filter { u -> open.none { it === u } })
    }

    private fun joinStarters() {
        while (true) {
            val t = synchronized(workers) { starters.firstOrNull { it.isAlive } } ?: return
            t.join()
        }
    }

    /**
     * Open the links closed while recording, ONE connection at a time (Android fails parallel
     * connects with status 133, and the shared connect lock also keeps them apart from the ring's).
     * Each sensor is then stopped on its own thread, so the next connection does not wait for it.
     * A recording sensor that cannot be reached is tried again until stepReconnectMs after Stop
     * and then left on its own (its recording stays on it). One that is not recording gets one
     * try (its keeper brings it back later).
     */
    private fun relinkAll(list: List<SensorUnit>) {
        if (list.isEmpty()) return
        val queue = java.util.ArrayDeque(list.sortedBy { if (it.started) 0 else 1 })
        relinkTotal = queue.size
        val deadline = System.currentTimeMillis() + stepReconnectMs
        val tried = HashSet<String>()
        var failedInARow = 0
        while (queue.isNotEmpty()) {
            val u = queue.removeFirst()
            val first = tried.add(u.ref.id)
            val left = deadline - System.currentTimeMillis()
            val why: String? = try {
                u.io.withLock {
                    if (u.link?.connected != true) {
                        if (u.link != null) rec.disconnect(u)
                        //Every sensor's first try gets the whole open time, even if the ones before used the time up
                        val openMs = if (first) stepOpenMs else minOf(stepOpenMs, maxOf(1000L, left))
                        rec.connect(u, attempts = 1, limitMs = openMs, openMs = openMs)
                    }
                }
                null
            } catch (e: InterruptedException) {
                throw e
            } catch (e: Exception) {
                e.message ?: e.javaClass.simpleName
            }
            if (why == null) {
                failedInARow = 0
                relinkDone++
                u.letGo = false
                addWorker(spawn("yost-stop-${u.name}") { stopHeld(u) })
                changed()
                continue
            }
            if (u.started && System.currentTimeMillis() < deadline) {
                queue.addLast(u)
                //Every sensor still waiting failed once more: pause before the next round
                if (++failedInARow >= queue.size) {
                    failedInARow = 0
                    val pause = minOf(rec.retryPauseMs, 1000L, deadline - System.currentTimeMillis())
                    if (pause > 0) Thread.sleep(pause)
                }
                continue
            }
            relinkDone++
            u.letGo = false
            if (u.started) unreachable(u, why)
            else {
                if (u.state == "connecting") u.state = "failed"
                events.info("${u.name} could not be reconnected after the recording ($why). It is reconnected later.")
                changed()
            }
        }
    }

    /** Measure the clock once more and stop, at high priority (a link opened again at Stop gets its first exchange here). */
    private fun stopHeld(u: SensorUnit) {
        try {
            u.within(stepReconnectMs) {
                rec.ensureLinked(u)
                noticeRestart(u)
                if (!u.recording) return
                u.state = "stopping"; changed()
                fast(u, true)
                //A link that cannot be brought back here was this sensor's one bounded attempt: no second one for the stop
                u.syncEnd = try { rec.measureClock(u) } catch (e: Exception) { if (linkProblem(u, e)) throw e; null }
                rec.halt(u)
            }
        } catch (t: Throwable) {
            if (u.recording) {
                if (linkProblem(u, t)) unreachable(u, t.message ?: t.javaClass.simpleName)
                else events.info("${u.name}: the stop is tried again before its download (${t.message ?: t.javaClass.simpleName}).")
            }
        } finally {
            fast(u, false)
            changed()
        }
    }

    /** A restart found when the link came back at Stop (caller holds the sensor's lock). */
    private fun noticeRestart(u: SensorUnit) {
        if (!u.restarted) return
        u.restarted = false
        u.ready = false
        u.armedFp = null
        if (u.started && u.recording) {
            u.note = "restarted: its recording ended"
            events.alert("${u.name} was switched off and on while it recorded, which ended its onboard recording. The recorded part is downloaded now.")
        }
        changed()
    }

    /** Not reachable at Stop within the time allowed: given up for this session. Its recording stays on it. */
    private fun unreachable(u: SensorUnit, why: String) {
        u.unreachable = true
        u.armedFp = null              //set up again before it records: that also stops its leftover recording
        u.ready = false
        u.error = "not reachable at Stop ($why)"
        u.state = "failed"
        events.warning("${u.name} could not be reached at Stop. Its recording stays on the sensor in /DATA. It may still be " +
                       "recording (switch it off, or it is stopped when it is set up for the next recording).")
        changed()
    }

    /** A sensor still recording at finish(): released (batch), or held but its stop did not get through. */
    private fun stopLate(u: SensorUnit, st: YostSettings) {
        try {
            u.within(stepReconnectMs) {
                u.state = "stopping"; changed()
                rec.ensureLinked(u)
                noticeRestart(u)
                fast(u, true)
                if (u.syncEnd == null) u.syncEnd = try { rec.measureClock(u) } catch (e: Exception) { if (linkProblem(u, e)) throw e; null }
                rec.halt(u)
                fast(u, false)
                if (!u.held) {
                    //Not downloaded (its start failed): its own settings go back now
                    if (!u.started) u.restoredText = rec.restore(u, header = true, settings = st.restoreAfter)
                    rec.disconnect(u)       //every sensor stops before any download, and the downloads reconnect
                }
            }
        } catch (t: Throwable) {
            if (linkProblem(u, t)) unreachable(u, t.message ?: t.javaClass.simpleName)
            else events.info("${u.name}: the stop is tried again before its download (${t.message ?: t.javaClass.simpleName}).")
            if (!u.held) try { rec.disconnect(u) } catch (_: Exception) {}
        }
    }

    override fun finish(s: SessionContext, progress: (String) -> Unit): EngineReport {
        if (session == null) return EngineReport(kind, false, null, "nothing recorded", "No Yost recording was running.")
        requestStop()
        val list = sessionUnits
        val st = sessionSettings
        val cap = batchCap(st, sessionWatchCap)
        val dir = s.folder(Kind.YOST)
        try {
            joinWorkers(progress)
            phase = Phase.FINISHING
            dir.mkdirs()
            rec.spoolDir = dir
            val late = list.filter { it.recording && !it.unreachable }
            if (late.isNotEmpty()) {
                progress("stopping ${late.size} sensor(s)")
                pool(late, cap) { u -> stopLate(u, st) }
            }
            val get = list.filter { it.started && !it.unreachable }
            if (get.isNotEmpty()) {
                progress("downloading 0 %")
                events.info("Yost: downloading ${get.size} recording(s). Every chunk is checked and re-read if it arrives damaged.")
                download(get, cap, st, progress)
            }
            progress("writing files")
            return writeFiles(dir, list, st)
        } catch (t: Throwable) {
            val why = t.message ?: t.javaClass.simpleName
            events.warning("Yost: finishing failed ($why).")
            return EngineReport(kind, false, false, "failed: $why", "Finishing failed: $why")
        } finally {
            for (u in list) { try { u.records.close() } catch (_: Exception) {}; u.records = MemRecords.EMPTY; u.letGo = false }
            try { dir.listFiles()?.filter { it.name.endsWith(".raw") }?.forEach { it.delete() } } catch (_: Exception) {}
            rec.spoolDir = null
            synchronized(this) { session = null; sessionShown = null; stopping = false; phase = Phase.IDLE }
            changed()
            //The links were reopened at Stop, so their set-up counts as stale: set them up again now, in the
            //background, so the next Record starts as fast as the first (measured: 6.3 s instead of 3.4 s)
            spawn("yost-rearm") { try { Thread.sleep(500); rearmStale() } catch (_: Throwable) {} }
        }
    }

    /** Set up again every held, linked sensor whose set-up is stale (settings changed, link reopened). */
    private fun rearmStale() {
        if (phase != Phase.IDLE || !holding || jobRunning) return
        val st = try { store.load() } catch (_: Exception) { return }
        lastSettings = st
        //Only linked ones: a lost link is brought back by its keeper, and Record sets it up then
        val stale = all().filter { it.held && it.chosen && it.link?.connected == true && !it.armedFor(st.fingerprint(it.name)) }
        if (stale.isEmpty()) return
        runJob("arm") {
            val s2 = store.load()
            pool(stale, maxLinks(s2)) { armHeld(it, s2) }
        }
    }

    /** Wait for the start and stop threads, telling how the reconnection goes ("reconnecting 5 / 13"). */
    private fun joinWorkers(progress: (String) -> Unit) {
        var last = ""
        while (true) {
            val t = synchronized(workers) { (starters + workers).firstOrNull { it.isAlive } } ?: return
            val total = relinkTotal
            val text = if (total > 0 && relinkDone < total) "reconnecting ${minOf(relinkDone + 1, total)} / $total" else "stopping"
            if (text != last) { last = text; try { progress(text) } catch (_: Throwable) {} }
            t.join(100)
        }
    }

    private fun download(get: List<SensorUnit>, cap: Int, st: YostSettings, progress: (String) -> Unit) {
        val done = java.util.concurrent.atomic.AtomicBoolean(false)
        val monitor = spawn("yost-progress") {
            var last = ""
            while (!done.get()) {
                val total = get.sumOf { maxOf(it.total, it.downloaded) }
                val got = get.sumOf { it.downloaded }
                val text = if (total > 0) "downloading ${minOf(100L, 100 * got / total)} %" else "downloading"
                if (text != last) { last = text; try { progress(text) } catch (_: Throwable) {} }
                Thread.sleep(500)
            }
        }
        try {
            pool(get, cap) { u ->
                //Getting the link is bounded (it was reachable at Stop), but a drop during the download may take longer
                u.within(Recorder.RECONNECT_MS) {
                    rec.download(u, release = !u.held, restoreSettings = st.restoreAfter, firstLinkMs = stepReconnectMs)
                }
                if (u.held) u.restoredText =
                    if (st.restoreAfter) "settings kept on the sensor for the next recording (link held) and restored at Disconnect"
                    else "settings kept on the sensor (restore is off), with only the reply header restored at Disconnect"
            }
        } finally {
            done.set(true)
            monitor.interrupt()
        }
    }

    //------------------------------------------------------------ files
    private class Written(val u: SensorUnit, val file: String, val rows: Int, val firstT: Double, val lastT: Double,
                          val gaps: Int, val missing: Long, val largestGapUs: Long, val largestGapAt: Double,
                          val backwards: Int, val fit: ClockFit)

    private fun writeFiles(dir: File, list: List<SensorUnit>, st: YostSettings): EngineReport {
        val got = list.filter { it.started && it.downloadOk && it.count > 0 }
        val fits = got.associateWith { ClockFit(it.syncStart, it.syncEnd) }
        //Cut on the session clock (measured offsets and drift), so every file covers the same real
        //stretch. The clocks were set and measured: a late start is not a clock problem.
        if (got.isNotEmpty()) rec.align(got, unsyncedUs = Long.MAX_VALUE / 4) { u, ts -> Math.round(fits.getValue(u).sessionUs(ts)) }
        val out = ArrayList<Written>()
        for (u in got) {
            val name = Recorder.safeName(u.name) + ".csv"
            try {
                out.add(writeCsv(u, File(dir, name), name, fits.getValue(u)))
                u.state = "saved"
            } catch (e: Exception) {
                u.error = "could not write $name (${e.message})"
                u.state = "failed"
                events.warning("${u.name}: ${u.error}.")
            }
            changed()
        }
        val leftOut = list.filter { !it.started }
        val notDownloaded = list.filter { it.started && !it.downloadOk }
        //Started and downloaded, but its file held nothing: lost, not lossless
        val empty = list.filter { it.started && it.downloadOk && it.count == 0 }
        for (u in empty) events.warning("${u.name}: its file on the sensor contained no data" + (u.sourceFolder?.let { " (/DATA/$it)" } ?: "") + ".")
        val notWritten = got.filter { g -> out.none { it.u === g } }
        val lossless = leftOut.isEmpty() && notDownloaded.isEmpty() && empty.isEmpty() && notWritten.isEmpty() && out.isNotEmpty() &&
                       out.all { it.gaps == 0 && it.backwards == 0 && !it.u.endedEarly }
        val summary = summaryOf(list, out, leftOut, notDownloaded + notWritten, empty)
        val details = detailsText(list, out, st, lossless)
        try { File(dir, "info.txt").writeText(infoHeader(st) + "\n" + details) }
        catch (e: Exception) { events.warning("Yost: could not write info.txt (${e.message}).") }
        if (out.isNotEmpty()) events.info("Yost: wrote ${out.size} file(s): $summary.")
        return EngineReport(kind, out.isNotEmpty(), lossless, summary, details, out.map { syncSource(it.u, File(dir, it.file)) })
    }

    /**
     * How the synchronizer reads one sensor's CSV: every recorded value except the sensor's own timestamp, by its
     * position (column 0 is t_s). Quaternions are kept unit and sign-continuous, Euler angles unwrapped, whole-number
     * channels (for example battery, button and date) take the nearest sample, and the corrected accelerometer goes into
     * all_accel.csv.
     */
    internal fun syncSource(u: SensorUnit, f: File): SyncSource {
        val cols = ArrayList<ColSpec>()
        var at = 1
        for ((si, slot) in u.slots.withIndex()) {
            val fmt = Tss3.OUT_FORMATS[slot.cmd] ?: ""
            for (j in fmt.indices) {
                val idx = at++
                if (slot.cmd == 94) continue
                val name = u.labels.getOrElse(idx - 1) { "c$idx" }
                val real = fmt[j] == 'f' || fmt[j] == 'd'
                val mode = when {
                    !real || slot.cmd == 17 -> ColMode.NEAREST
                    slot.cmd in QUAT_CMDS -> ColMode.QUAT
                    slot.cmd == 1 || slot.cmd == 7 -> ColMode.ANGLE_RAD
                    else -> ColMode.SIGNAL
                }
                val accel = slot.cmd == 39 || slot.cmd == 55 || (slot.cmd == 37 && j in 3..5)
                cols.add(ColSpec(name, mode, name, group = si, accel = accel, index = idx))
            }
        }
        return SyncSource(Kind.YOST, "yost_" + Recorder.safeName(u.name), f, "t_s", cols)
    }

    /** The CSV: t_s on the session clock, then the sensor's own timestamp and values. Also counts gaps. */
    private fun writeCsv(u: SensorUnit, f: File, name: String, fit: ClockFit): Written {
        val formats = u.slots.map { Tss3.OUT_FORMATS[it.cmd]!! }
        val gapUs = u.intervalUs * 1.5
        var prev = Long.MIN_VALUE
        var gaps = 0; var missing = 0L; var largest = 0L; var largestAt = 0.0; var backwards = 0
        var firstT = Double.NaN; var lastT = Double.NaN
        var rows = 0
        f.bufferedWriter(Charsets.US_ASCII, 1 shl 16).use { w ->
            w.write("t_s," + u.labels.joinToString(","))
            w.write("\n")
            val sb = StringBuilder(256)
            if (u.last >= u.first) u.records.scan(u.first, u.last) { bb, at ->
                val ts = bb.getLong(at)
                val t = fit.sessionUs(ts)
                if (prev != Long.MIN_VALUE) {
                    val step = ts - prev
                    if (step > gapUs) {
                        gaps++
                        missing += maxOf(1L, Math.round(step.toDouble() / u.intervalUs) - 1)
                        if (step > largest) { largest = step; largestAt = t / 1e6 }
                    } else if (step <= 0) backwards++
                }
                prev = ts
                if (rows == 0) firstT = t / 1e6
                lastT = t / 1e6
                rows++
                sb.setLength(0)
                appendSeconds(sb, t)
                var off = at
                for (fm in formats) for (c in fm) { sb.append(','); off = appendValue(sb, bb, off, c) }
                sb.append('\n')
                w.append(sb)
            }
        }
        return Written(u, name, rows, firstT, lastT, gaps, missing, largest, largestAt, backwards, fit)
    }

    private fun summaryOf(list: List<SensorUnit>, out: List<Written>, leftOut: List<SensorUnit>, lost: List<SensorUnit>,
                          empty: List<SensorUnit>): String {
        if (out.isEmpty()) return if (list.isEmpty()) "nothing recorded" else "no Yost file written" +
            (if (empty.isNotEmpty()) " (no data: ${empty.joinToString { it.name }})" else "")
        val parts = ArrayList<String>()
        parts.add(if (out.size == list.size) "${out.size} sensor${if (out.size == 1) "" else "s"}" else "${out.size} of ${list.size} sensors")
        val counts = out.map { it.rows }.toSet()
        parts.add(if (counts.size == 1) "${counts.first()} rows each" else "${counts.minOrNull()}-${counts.maxOrNull()} rows")
        val gapped = out.filter { it.gaps > 0 }
        parts.add(if (gapped.isEmpty()) "no gaps" else gapped.joinToString { "${it.u.name}: ${it.gaps} gap(s), ${it.missing} samples missing" })
        if (leftOut.isNotEmpty()) parts.add("left out: ${leftOut.joinToString { it.name }}")
        if (lost.isNotEmpty()) parts.add("not downloaded: ${lost.joinToString { it.name }}")
        if (empty.isNotEmpty()) parts.add("no data: ${empty.joinToString { it.name }}")
        val early = out.filter { it.u.endedEarly }
        if (early.isNotEmpty()) parts.add("ended early: ${early.joinToString { it.u.name }}")
        return parts.joinToString(" · ")
    }

    private fun infoHeader(st: YostSettings): String = buildString {
        appendLine("Quadruple Recorder: Yost TSS-3 inertial measurement units (IMUs)")
        appendLine()
        appendLine("FILES (this folder, raw/yost/ of the session)")
        appendLine("  <sensor>.csv  one file per sensor, comma separated. The first line names the columns.")
        appendLine("  info.txt      this file")
        appendLine()
        appendLine("COLUMNS")
        appendLine("  t_s      seconds from the start of the recording (t = 0: the moment Record started the devices,")
        appendLine("           after the countdown when one was set), on the phone's elapsed-time clock that every")
        appendLine("           device of the session shares. It is the sensor's own timestamp mapped with the clock")
        appendLine("           offsets measured at the start and at the stop (CLOCK, below). The synchronized files")
        appendLine("           (synced/) count from their own sample 0 instead.")
        appendLine("  next     the sensor's own timestamp in microseconds, as recorded (named as the sensor names")
        appendLine("           it, e.g. time64). Its clock was set to the session time at the start of the recording.")
        appendLine("  then     the logged channels, one column per value, named as the sensor names them, e.g.")
        appendLine("           cAx,cAy,cAz  corrected acceleration, g (1 g = 9.80665 m/s^2)")
        appendLine("           cGx,cGy,cGz  corrected angular rate, rad/s")
        appendLine("           qx,qy,qz,qw  tared orientation, unit quaternion")
        appendLine("           other channels: see the TSS-3 manual (command numbers under CHANNELS per sensor).")
        appendLine("  Values are written exactly as the sensor stored them (32-bit floats in their shortest exact")
        appendLine("  decimal form, which can use E notation for very small numbers).")
        appendLine()
        appendLine("RECORDING")
        appendLine("  Each sensor records onboard (binary log, its own timestamp first) and its file is downloaded")
        appendLine("  over Bluetooth after Stop. Every chunk is checked: each record's timestamp must follow the")
        appendLine("  previous one by one sample interval (within 20 %), and each request re-reads the last record of")
        appendLine("  the one before, which must match byte for byte. Damaged chunks are read again.")
        appendLine("  While recording, every sensor's Bluetooth link is closed except the live chart's (the ring's")
        appendLine("  100 Hz stream requires the radio). The links are reconnected one at a time at Stop. The onboard")
        appendLine("  recording does not require the link.")
        appendLine("  The files are cut to the time interval that every sensor recorded (latest first sample to")
        appendLine("  earliest last sample). The whole recording stays on each sensor in /DATA.")
        appendLine("  Gap: a step between two consecutive timestamps longer than 1.5 sample intervals.")
        appendLine("  CLOCK: before it starts, each sensor's clock is set to the session time. Then its clock is")
        appendLine("  read 5 times between two phone clock readings, and the shortest round trip gives its offset")
        appendLine("  (error under half that round trip). The measurement is repeated immediately before the sensor")
        appendLine("  is stopped. A reading that does not fit the others (a late reply) is not used. The offset is")
        appendLine("  taken to change linearly between the two (clock drift), and t_s = (ts - o1 + k m1) / (1 + k),")
        appendLine("  with o1 the start offset measured at session time m1 and k the drift. Each sensor's t_s is")
        appendLine("  within half its measurement round trip of the session clock (\"timing\" per sensor below). Two")
        appendLine("  sensors agree within the sum of their two values.")
        appendLine("  Settings: ${st.summary()}")
    }

    private fun detailsText(list: List<SensorUnit>, out: List<Written>, st: YostSettings, lossless: Boolean): String = buildString {
        val shown = sessionShown
        appendLine("Yost: " + (if (lossless) "lossless" else "NOT lossless") + ". " +
            (if (sessionHeld) "The links were held between recordings."
             else if (sessionForWatch) "Only the chart's link was held between recordings (the Galaxy Watch took part): the other links were reconnected at Record to start the sensors."
             else "There were more sensors than links (${maxLinks(st)}), so the sensors were started in batches.") +
            " While recording, " + (shown?.let { "only ${it.name}'s link stayed open (for the live chart)" } ?: "every link was closed") +
            ", and the closed links were reconnected at Stop." +
            " The sampling rate was ${YostSettings.fmt(st.hz)} Hz." + (if (st.tareAtStart) " The sensors were tared at Record." else "") +
            (if (shown != null) " The live chart read ${shown.name} ${YostSettings.fmt(st.livePollHz)} times a second while it recorded." else ""))
        for (u in list) {
            appendLine()
            appendLine("SENSOR ${u.name} (${u.ref.id})")
            appendLine("  firmware: ${u.firmware ?: "not reported"}, battery at Record: ${u.batteryAtStart?.let { "$it %" } ?: "not read"}" +
                       (u.battery?.let { ", last read $it %" } ?: ""))
            if (!u.started) { appendLine("  LEFT OUT: ${u.error ?: "not started"}"); continue }
            appendLine("  rate: ${YostSettings.fmt(u.hz)} Hz (interval ${u.intervalUs} us)")
            appendLine("  channels: " + u.slots.joinToString { "${it.text} ${Channels.name(it)}" })
            appendLine("  columns: t_s," + u.labels.joinToString(","))
            val w = out.firstOrNull { it.u === u }
            if (w == null) {
                val why = when {
                    u.unreachable -> u.error ?: "not reachable at Stop"
                    u.downloadOk && u.count == 0 -> "no data in its file"
                    else -> u.error ?: "no data"
                }
                appendLine("  NOT WRITTEN: $why" + (u.sourceFolder?.let { ". The recording is on the sensor in /DATA/$it" }
                    ?: if (u.unreachable) ". The recording is on the sensor in /DATA" else ""))
            } else {
                appendLine(String.format(Locale.US, "  file: %s, %d rows, t_s from %.6f to %.6f s", w.file, w.rows, w.firstT, w.lastT))
                appendLine("  gaps: " + if (w.gaps == 0) "none" else String.format(Locale.US,
                    "%d (%d samples missing, longest gap %.1f ms at t = %.3f s)", w.gaps, w.missing, w.largestGapUs / 1e3, w.largestGapAt))
                if (w.backwards > 0) appendLine("  timestamps going backwards or repeated: ${w.backwards}")
                if (u.endedEarly) appendLine("  its recording ended before it was stopped (possibly because it was switched off or its battery was discharged)")
                val f = w.fit
                appendLine("  clock: set to the session time at Record, offset at start " + (f.start?.text() ?: "not measured") +
                           " and at stop " + (u.syncEnd?.text() ?: "not measured"))
                appendLine("  drift: " + (f.driftPpm?.let { String.format(Locale.US, "%+.2f ppm, corrected linearly", it) }
                    ?: ("not corrected" + (f.endIgnored?.let { " ($it)" } ?: ""))))
                appendLine("  timing: " + (f.uncertaintyUs?.let { String.format(Locale.US,
                    "t_s within +-%.1f ms of the session clock (half the measurement round trip)", it / 1e3) }
                    ?: "not measured: t_s relies on the clock setting alone (its delay is not known)"))
            }
            u.stats?.let { s ->
                appendLine(String.format(Locale.US, "  download: %d kB in %.1f s, %d requests, %s, link re-established %d time(s), from /DATA/%s",
                    u.count.toLong() * u.recordSize / 1024, u.downloadSecs, s.requests,
                    if (s.retried > 0) "${s.retried} re-read (${s.short} short, ${s.damaged} damaged, ${s.errors} errors)" else "none re-read",
                    u.reconnects, u.sourceFolder ?: "?"))
            }
            val written = u.written.entries.joinToString { (k, v) -> "$k=$v (its own ${u.originals[k]?.takeIf { it != Tss3Sensor.KEY_ERROR } ?: "not readable"})" }
            appendLine("  sensor settings written: " + written.ifEmpty { "none" } +
                       (if (u.refused.isNotEmpty()) ". Refused: ${u.refused.joinToString()}" else ""))
            if (u.restoredText.isNotEmpty()) appendLine("  afterwards: ${u.restoredText}")
        }
    }

    companion object {
        /** Channels that are quaternions (tared, difference, untared orientation). */
        val QUAT_CMDS = setOf(0, 5, 6)
        private val READY_STATES = setOf("ready", "checked", "checked (batch)", "saved", "downloaded")
        private const val STOPPED_BEFORE_START = "Stop was pressed before it started"
        private const val LOST_IDLE = "link lost, reconnecting"
        private const val LOST_RECORDING = "link lost, reconnected at Stop"

        /** Seconds with 6 decimals (microseconds), without the cost of String.format per row. */
        internal fun appendSeconds(sb: StringBuilder, us: Double) {
            val v = Math.round(us)
            if (v < 0) sb.append('-')
            val a = Math.abs(v)
            sb.append(a / 1_000_000L).append('.')
            val frac = (a % 1_000_000L).toString()
            for (i in frac.length until 6) sb.append('0')
            sb.append(frac)
        }

        private val FW_DATE = Regex("^([A-Za-z]{3})\\s+(\\d{1,2})\\s+(\\d{4})(\\s.*)?$")
        private val MONTHS = listOf("jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec")

        /** The firmware's build date as a short date for the card ("Nov 06 2026 20:50:51" becomes "2026-11-06"). Anything else is returned as it is. */
        internal fun shortFirmware(fw: String): String {
            val t = fw.trim()
            val m = FW_DATE.matchEntire(t) ?: return t
            val month = MONTHS.indexOf(m.groupValues[1].lowercase(Locale.US)) + 1
            if (month == 0) return t
            return String.format(Locale.US, "%s-%02d-%02d", m.groupValues[3], month, m.groupValues[2].toInt())
        }
    }
}
