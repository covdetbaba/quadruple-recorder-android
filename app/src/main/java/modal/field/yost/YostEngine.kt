package modal.field.yost

import android.content.Context
import android.os.SystemClock
import modal.field.DeviceEngine
import modal.field.DeviceStatus
import modal.field.EngineEvents
import modal.field.EngineReport
import modal.field.Kind
import modal.field.LiveSource
import modal.field.SessionContext
import modal.field.Tone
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
 * thread per sensor reads the battery, brings a dropped link back, and while recording checks
 * the sensor still logs; the sensors are set up for recording at once (pre-armed), so Record only
 * sets the clocks and starts. More sensors than that are let go again and started in batches at
 * Record (connect, set up, start, let go), and reconnected at Stop.
 *
 * Clock: every sensor's clock is set to the session time (microseconds since Record) and then
 * measured against the phone's clock at the start and again just before the stop; the CSV time
 * column is the sensor's timestamp mapped through both (offset and drift, see ClockFit).
 *
 * Live chart: one reading at a time from the shown sensor, never during set-up, start, stop or
 * download, and never at the same time as anything else on that link (SensorUnit.io).
 *
 * Threads: start(), requestStop(), connect(), disconnect() return at once; the work runs on the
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
    /** How often a held sensor is asked whether it still records. */
    internal var statusEveryMs = 10_000L
    internal var pollTimeoutMs = 800L
    /** How long a keeper or a set-up waits for a dropped link before trying again later. */
    internal var keeperReconnectMs = 30_000L
    /** How long a start or a stop waits for a dropped link (the download waits longer). */
    internal var stepReconnectMs = 60_000L
    /** Connection attempts at Connect (a switched-off sensor should not hold Connect for minutes). */
    internal var checkAttempts = 3

    private val recEvents = object : RecorderEvents {
        override fun info(text: String) = events.info(text)
        override fun warning(text: String) = events.warning(text)
        override fun unitChanged(unit: SensorUnit) = changedSoon()
        override fun status(text: String) {}
    }
    internal val rec = Recorder(factory, recEvents).also { r -> r.nowUs = { clockNanos() / 1000 } }

    private val units = LinkedHashMap<String, SensorUnit>()
    private fun all(): List<SensorUnit> = synchronized(units) { units.values.toList() }
    private fun chosenUnits(): List<SensorUnit> = all().filter { it.chosen }.sortedBy { it.name }

    @Volatile private var phase = Phase.IDLE
    private val jobLock = Any()
    @Volatile private var job: Thread? = null
    @Volatile private var jobName = ""
    @Volatile private var cancelJob = false
    /** Disconnect was pressed and has not finished: Record must not start on links about to close. */
    @Volatile private var disconnectPending = false
    /** Links are held (chosen sensors <= maxLinks at the last Connect). */
    @Volatile private var holding = false
    @Volatile private var preview = false
    @Volatile private var shownId: String? = null
    /** The latest settings seen, for the cards' second line (never loaded in statuses()). */
    @Volatile private var lastSettings = YostSettings()

    //------------------------------------------------------------ the current recording
    @Volatile private var session: SessionContext? = null
    @Volatile private var sessionUnits: List<SensorUnit> = emptyList()
    @Volatile private var sessionHeld = false
    @Volatile private var sessionSettings = YostSettings()
    @Volatile private var stopping = false
    @Volatile private var startReported = false
    private val workers = ArrayList<Thread>()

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

    /** Run task for each sensor, at most cap at a time; blocks until all are done. */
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

    //================================================================= DeviceEngine: devices
    override val active: Boolean get() = all().any { it.chosen }

    override val connected: Boolean get() = holding || jobRunning || all().any { it.link != null }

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
        val u = synchronized(units) { units[id] } ?: return
        u.chosen = chosen
        changed()
    }

    override fun showLive(id: String) {
        if (synchronized(units) { units.containsKey(id) }) { shownId = id; changed() }
    }

    override fun setPreview(on: Boolean) {
        preview = on
        if (!on || phase != Phase.IDLE || !holding || jobRunning) return
        //Back from the Settings screen: set the held sensors up again now if the settings changed,
        //so Record does not have to
        val st = try { store.load() } catch (_: Exception) { return }
        lastSettings = st
        val stale = all().filter { it.held && it.chosen && (it.armedFp != st.fingerprint(it.name) || !it.ready || it.restarted) }
        if (stale.isEmpty()) return
        runJob("arm") {
            val s2 = store.load()
            pool(stale, maxLinks(s2)) { armHeld(it, s2) }
        }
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
        u.firmware?.let { parts.add("fw $it") }
        val inSession = sessionUnits.any { it === u } && session != null
        val st = if (inSession) sessionSettings else lastSettings
        val hz = if (u.recordSize > 0) u.hz else st.hz
        val chans = if (u.recordSize > 0) u.slots.size - 1 else st.slotsFor(u.name).count { it.cmd != 94 }
        parts.add("${YostSettings.fmt(hz)} Hz")
        parts.add("$chans channel${if (chans == 1) "" else "s"}")
        if (inSession && !sessionHeld && u.started && u.recording) parts.add("let go while recording")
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
        val hold = chosen.size in 1..cap
        //Let go of what should no longer be held (left out, or now more sensors than links)
        val drop = list.filter { it.held && (!it.chosen || !hold) }
        if (drop.isNotEmpty()) pool(drop, cap) { release(it, st) }
        if (chosen.isEmpty()) { holding = false; return }
        if (!hold) holding = false
        Thread.sleep(settleMs)
        events.info("Checking ${chosen.size} Yost sensor(s)" +
            if (hold) "; their links are held." else "; more than $cap, so they are let go again and started in batches at Record.")
        for (u in chosen) { u.state = "checking"; u.error = null; u.checked = false }
        changed()
        pool(chosen, cap) { u ->
            if (cancelJob) { u.state = "found"; return@pool }
            u.reconnectLimitMs = keeperReconnectMs
            try {
                rec.checkSensor(u, checkAttempts) { ids -> YostOptions.readableKeys(ids) }
                if (hold) {
                    u.held = true
                    u.state = if (u.ready && u.armedFp != null) "ready" else "checked"
                    startKeeper(u)
                } else {
                    u.restoredText = rec.restore(u, header = true, settings = st.restoreAfter)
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
                try { if (u.link?.connected == true) rec.restore(u, header = true, settings = st.restoreAfter) } catch (_: Exception) {}
                try { rec.disconnect(u) } catch (_: Exception) {}
            } finally {
                u.reconnectLimitMs = Recorder.RECONNECT_MS
            }
            changed()
        }
        val ok = chosen.filter { it.checked }
        try { mergeIntoSettings(ok) } catch (e: Exception) { events.warning("Yost: could not save what the sensors reported (${e.message}).") }
        reportCheck(chosen, ok, st)
        holding = hold && !cancelJob && ok.any { it.held }
        if (holding) {
            ensurePoller()
            //Set the held sensors up now, so Record only has to set the clocks and start
            val st2 = store.load()
            lastSettings = st2
            val blocked = st2.checkedWrites().second
            if (blocked.isNotEmpty()) events.warning("Yost settings not written (they belong to the app or would change the sensor for good): ${blocked.joinToString()}.")
            pool(ok.filter { it.held }, cap) { armHeld(it, st2) }
            if (ok.all { it.ready }) events.info("Yost: ${ok.size} sensor(s) ready; Record starts them at once.")
        }
    }

    private fun reportCheck(chosen: List<SensorUnit>, ok: List<SensorUnit>, st: YostSettings) {
        val bad = chosen.filter { !it.checked }
        if (bad.isEmpty()) events.info("All ${chosen.size} Yost sensor(s) answered.")
        else events.warning("Not reachable: ${bad.joinToString { "${it.name} (${it.error})" }}. Check it is switched on, " +
                            "charged and near the phone, then press Connect again, or leave it out.")
        for (u in ok) {
            val supported = u.streamable ?: continue
            val missing = st.slotsFor(u.name).filter { it.cmd !in supported }
            if (missing.isNotEmpty()) events.warning("${u.name} cannot record: ${missing.joinToString { Channels.name(it) }}. Change its channels in Settings.")
        }
        val low = ok.filter { (it.battery ?: 100) < 20 }
        if (low.isNotEmpty()) events.warning("Low battery: ${low.joinToString { "${it.name} ${it.battery}%" }}. Charge before a long recording.")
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

    /** Set a held sensor up for recording if it is not set up for these settings yet. */
    private fun armHeld(u: SensorUnit, st: YostSettings) {
        try {
            u.io.withLock {
                if (!u.held || phase != Phase.IDLE || cancelJob) return
                if (u.ready && !u.restarted && u.armedFp == st.fingerprint(u.name)) return
                u.state = "arming"; changed()
                u.reconnectLimitMs = keeperReconnectMs
                arm(u, st)
                u.error = null
                u.state = "ready"
                try { u.link?.idle() } catch (_: Exception) {}
            }
        } catch (t: Throwable) {
            u.error = "not set up (${t.message ?: t.javaClass.simpleName})"
            u.state = "failed"
            events.warning("${u.name} could not be set up for recording (${t.message ?: t.javaClass.simpleName}). Record tries again.")
        } finally {
            u.reconnectLimitMs = Recorder.RECONNECT_MS
            changed()
        }
    }

    private fun arm(u: SensorUnit, st: YostSettings) =
        rec.arm(u, st.hz, st.slotsFor(u.name), st.checkedWrites().first, st.fingerprint(u.name))

    override fun disconnect() {
        if (phase != Phase.IDLE) return
        holding = false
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
                    if (list.isNotEmpty()) events.info("Yost: ${list.size} sensor(s) let go" +
                        if (st.restoreAfter) "; their own settings were put back." else ".")
                } finally { disconnectPending = false }
            }
            if (!ran) { disconnectPending = false; events.warning("Yost: Disconnect could not run (still busy); press it again.") }
        }
        changed()
    }

    /** Stop holding a sensor: put back what the app changed (header always), close the link. */
    private fun release(u: SensorUnit, st: YostSettings) {
        u.held = false
        try {
            u.io.withLock {
                u.reconnectLimitMs = 20_000L
                if (u.link != null) {
                    u.restoredText = try { rec.restore(u, header = true, settings = st.restoreAfter) }
                    catch (e: Exception) {
                        events.warning("${u.name}: its settings could not be put back (${e.message}). Nothing was saved on it: " +
                                       "switching it off and on brings back its own.")
                        "not put back (${e.message})"
                    }
                }
                rec.disconnect(u)
                u.ready = false
                u.armedFp = null
            }
        } finally { u.reconnectLimitMs = Recorder.RECONNECT_MS }
        u.note = null
        if (u.state != "failed") u.state = "found"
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

    /** Looks after one held link: battery, a dropped link, and (while recording) that the sensor still logs. */
    private fun keep(u: SensorUnit) {
        var lastBattery = System.currentTimeMillis()
        var lastStatus = System.currentTimeMillis()
        var lostAt = 0L
        while (u.held) {
            try {
                Thread.sleep(keeperTickMs)
                if (!u.held) break
                val link = u.link
                if (link == null || !link.connected) {
                    val quietPhase = phase == Phase.IDLE || phase == Phase.RECORDING
                    if (lostAt == 0L) {
                        lostAt = System.currentTimeMillis()
                        if (quietPhase) {
                            u.note = "link lost, reconnecting"
                            events.warning("${u.name}: Bluetooth link lost; reconnecting." +
                                if (recordingNow(u)) " It keeps recording onboard." else "")
                            changed()
                        }
                    }
                    //Only when nothing else uses the link: a start, stop or download reconnects by itself
                    if (quietPhase && u.io.tryLock()) {
                        try {
                            if (u.held && u.link?.connected != true) {
                                u.reconnectLimitMs = keeperReconnectMs
                                try { rec.reconnect(u, keeperReconnectMs) } catch (_: Exception) { /* again next tick */ }
                                finally { u.reconnectLimitMs = Recorder.RECONNECT_MS }
                            }
                        } finally { u.io.unlock() }
                    }
                    continue
                }
                if (lostAt != 0L) {
                    if (u.note == "link lost, reconnecting") u.note = null
                    events.info("${u.name}: link back after ${(System.currentTimeMillis() - lostAt) / 1000} s.")
                    lostAt = 0L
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

    /** The sensor was switched off and on: its settings are its own again, a recording on it has ended. */
    private fun afterRestart(u: SensorUnit) {
        u.restarted = false
        u.armedFp = null
        u.ready = false
        if (sessionUnits.any { it === u } && u.recording && phase != Phase.IDLE) {
            u.note = "restarted: its recording ended"
            events.alert("${u.name} was switched off and on: its onboard recording ended then. The part recorded is downloaded at Stop.")
        } else {
            events.warning("${u.name} was switched off and on; it is set up again before it records.")
        }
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
                    events.alert("${u.name} is not recording any more (battery flat or switched off?). What it recorded is downloaded at Stop.")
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

    private fun shownUnit(): SensorUnit? {
        val list = all()
        shownId?.let { id -> list.firstOrNull { it.ref.id == id }?.let { return it } }
        return list.filter { it.held && it.chosen }.minByOrNull { it.name } ?: list.filter { it.held }.minByOrNull { it.name }
    }

    private fun channelOf(st: YostSettings) = st.liveChannel.takeIf { it == 39 || it == 38 || it == 7 } ?: 39

    private fun pollAllowed(u: SensorUnit, st: YostSettings): Boolean {
        if (!u.held || !u.ready || u.link?.connected != true || u.sensor?.header?.usable != true) return false
        return when (phase) {
            Phase.IDLE -> preview
            Phase.RECORDING -> st.liveDuringRecording && recordingNow(u)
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
        return if (u.held) liveSource else null
    }

    //================================================================= record
    override fun notReadyReason(): String? {
        if (disconnectPending) return "letting the sensors go"
        if (jobRunning && jobName != "arm") return if (jobName == "disconnect") "letting the sensors go" else "still checking the sensors"
        if (phase != Phase.IDLE) return "still saving the last recording"
        val st = try { store.load() } catch (e: Exception) { return "settings could not be read (${e.message})" }
        lastSettings = st
        return notReady(chosenUnits(), st)
    }

    private fun notReady(list: List<SensorUnit>, st: YostSettings): String? {
        if (list.isEmpty()) return "no sensor chosen"
        val failed = list.filter { !it.checked && it.error != null }
        if (failed.isNotEmpty()) return "${failed.joinToString { it.name }} did not answer at Connect: press Connect again, or leave it out"
        val unchecked = list.filter { !it.checked }
        if (unchecked.isNotEmpty()) return "press Connect first (${unchecked.joinToString { it.name }} not checked yet)"
        val held = list.count { it.held }
        if (held in 1 until list.size) return "the chosen sensors changed: press Connect again"
        if (held > maxLinks(st)) return "more sensors chosen than the link limit: press Connect again"
        for (u in list) {
            val p = Channels.problems(listOf(Channels.TIMESTAMP) + st.slotsFor(u.name))
            if (p.isNotEmpty()) return "${u.name}: ${p.first()}"
        }
        return null
    }

    override fun start(s: SessionContext): String? {
        synchronized(this) {
            if (phase != Phase.IDLE) return "still busy with the last recording"
            if (disconnectPending) return "letting the sensors go"
            if (jobRunning && jobName != "arm") return "still checking the sensors"
            val st = store.load()
            lastSettings = st
            val list = chosenUnits()
            notReady(list, st)?.let { return it }
            val held = list.all { it.held }
            for (u in list) u.newSession()
            rec.syncRef = s.t0Nanos / 1000
            rec.spoolDir = null
            sessionSettings = st
            sessionUnits = list
            sessionHeld = held
            session = s
            stopping = false
            startReported = false
            synchronized(workers) { workers.clear() }
            phase = Phase.STARTING
            val blocked = st.checkedWrites().second
            if (blocked.isNotEmpty()) events.warning("Yost settings not written (they belong to the app or would change the sensor for good): ${blocked.joinToString()}.")
            events.info("Yost: starting ${list.size} sensor(s) at ${YostSettings.fmt(st.hz)} Hz, recording onboard" +
                if (held) "." else ", ${maxLinks(st)} at a time (let go while recording).")
            if (held) for (u in list) addWorker(spawn("yost-start-${u.name}") { startHeld(u, st) })
            else addWorker(spawn("yost-start") { pool(list, maxLinks(st)) { startReleased(it, st) } })
        }
        changed()
        return null
    }

    private fun addWorker(t: Thread) { synchronized(workers) { workers.add(t) } }

    /** A held, set-up sensor: clock, (tare), start, measure the clock. */
    private fun startHeld(u: SensorUnit, st: YostSettings) {
        try {
            u.io.withLock {
                if (stopping) { leaveOut(u, "Stop was pressed before it started"); return }
                u.reconnectLimitMs = stepReconnectMs
                u.state = "starting"; changed()
                if (!u.ready || u.restarted || u.armedFp != st.fingerprint(u.name)) {
                    u.state = "arming"; changed()
                    arm(u, st)
                }
                if (stopping) { leaveOut(u, "Stop was pressed before it started"); return }
                beginOne(u, st)
                u.state = "recording"; changed()
                measureStart(u)
                try { u.link?.idle() } catch (_: Exception) {}
            }
        } catch (t: Throwable) {
            leaveOut(u, t.message ?: t.javaClass.simpleName)
        } finally {
            u.reconnectLimitMs = Recorder.RECONNECT_MS
            startResolved(u)
        }
    }

    /** More sensors than links: connect, set up, start, measure the clock, let go. */
    private fun startReleased(u: SensorUnit, st: YostSettings) {
        try {
            u.io.withLock {
                if (stopping) { leaveOut(u, "Stop was pressed before it started"); return }
                u.reconnectLimitMs = stepReconnectMs
                u.state = "starting"; changed()
                rec.ensureLinked(u)
                u.state = "arming"; changed()
                arm(u, st)
                if (stopping) {
                    leaveOut(u, "Stop was pressed before it started")
                    u.restoredText = rec.restore(u, header = true, settings = st.restoreAfter)
                    rec.disconnect(u)
                    return
                }
                beginOne(u, st)
                measureStart(u)
                //Let go while recording (the reply header stays the app's until the download)
                rec.disconnect(u)
                u.state = "recording"; changed()
            }
        } catch (t: Throwable) {
            leaveOut(u, t.message ?: t.javaClass.simpleName)
            //Not recording: put its own settings back now. One that may be recording is stopped at Stop.
            if (!u.recording) {
                try { if (u.link?.connected == true) u.restoredText = rec.restore(u, header = true, settings = st.restoreAfter) } catch (_: Exception) {}
                try { rec.disconnect(u) } catch (_: Exception) {}
            }
        } finally {
            u.reconnectLimitMs = Recorder.RECONNECT_MS
            startResolved(u)
        }
    }

    private fun beginOne(u: SensorUnit, st: YostSettings) {
        u.batteryAtStart = u.battery
        rec.setClock(u)
        if (st.tareAtStart) rec.tare(u)
        rec.begin(u)
    }

    private fun measureStart(u: SensorUnit) {
        u.syncStart = try { rec.measureClock(u) } catch (_: Exception) { null }
        if (u.syncStart == null)
            events.warning("${u.name}: its clock could not be measured at the start; its times rely on the clock setting alone.")
    }

    private fun leaveOut(u: SensorUnit, why: String) {
        u.error = why
        u.state = "failed"
        events.warning("${u.name} could not be started ($why). It is left out of this recording; the others are recording.")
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
        if (ok.isEmpty()) events.warning("No Yost sensor could be started; the other devices go on recording.")
        else events.info("Yost: ${ok.size} of ${list.size} sensor(s) recording onboard; their data are downloaded after Stop.")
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
        }
        //Held sensors stop at once, each on its own thread; released ones are reconnected in finish()
        if (sessionHeld) for (u in list) addWorker(spawn("yost-stop-${u.name}") { stopHeld(u) })
        changed()
    }

    /** Measure the clock once more, then stop. */
    private fun stopHeld(u: SensorUnit) {
        try {
            u.io.withLock {
                if (!u.recording) return
                u.reconnectLimitMs = stepReconnectMs
                u.state = "stopping"; changed()
                u.syncEnd = try { rec.measureClock(u) } catch (_: Exception) { null }
                rec.halt(u)
            }
        } catch (t: Throwable) {
            events.info("${u.name}: the stop is tried again before its download (${t.message ?: t.javaClass.simpleName}).")
        } finally {
            u.reconnectLimitMs = Recorder.RECONNECT_MS
            changed()
        }
    }

    /** A sensor still recording at finish(): released (batch), or held but its stop did not get through. */
    private fun stopLate(u: SensorUnit, st: YostSettings) {
        try {
            u.io.withLock {
                u.state = "stopping"; changed()
                rec.ensureLinked(u)
                if (u.syncEnd == null) u.syncEnd = try { rec.measureClock(u) } catch (_: Exception) { null }
                rec.halt(u)
                if (!sessionHeld) {
                    //Not downloaded (its start failed): its own settings go back now
                    if (!u.started) u.restoredText = rec.restore(u, header = true, settings = st.restoreAfter)
                    rec.disconnect(u)       //every sensor stops before any download; downloads reconnect
                }
            }
        } catch (t: Throwable) {
            events.info("${u.name}: the stop is tried again before its download (${t.message ?: t.javaClass.simpleName}).")
            if (!sessionHeld) try { rec.disconnect(u) } catch (_: Exception) {}
        }
    }

    override fun finish(s: SessionContext, progress: (String) -> Unit): EngineReport {
        if (session == null) return EngineReport(kind, false, null, "nothing recorded", "No Yost recording was running.")
        requestStop()
        val list = sessionUnits
        val st = sessionSettings
        val cap = maxLinks(st)
        val dir = File(s.dir, Kind.YOST.folder)
        try {
            joinWorkers()
            phase = Phase.FINISHING
            dir.mkdirs()
            rec.spoolDir = dir
            val late = list.filter { it.recording }
            if (late.isNotEmpty()) {
                progress("stopping ${late.size} sensor(s)")
                pool(late, cap) { u -> stopLate(u, st) }
            }
            val get = list.filter { it.started }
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
            for (u in list) { try { u.records.close() } catch (_: Exception) {}; u.records = MemRecords.EMPTY }
            try { dir.listFiles()?.filter { it.name.endsWith(".raw") }?.forEach { it.delete() } } catch (_: Exception) {}
            rec.spoolDir = null
            synchronized(this) { session = null; stopping = false; phase = Phase.IDLE }
            changed()
        }
    }

    private fun joinWorkers() {
        while (true) {
            val t = synchronized(workers) { workers.firstOrNull { it.isAlive } } ?: return
            t.join()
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
                u.reconnectLimitMs = Recorder.RECONNECT_MS
                rec.download(u, release = !sessionHeld, restoreSettings = st.restoreAfter)
                if (sessionHeld) u.restoredText =
                    if (st.restoreAfter) "settings kept on the sensor for the next recording (link held); put back at Disconnect"
                    else "settings kept on the sensor (restore is off); only the reply header is put back at Disconnect"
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
        val notWritten = got.filter { g -> out.none { it.u === g } }
        val lossless = leftOut.isEmpty() && notDownloaded.isEmpty() && notWritten.isEmpty() && out.isNotEmpty() &&
                       out.all { it.gaps == 0 && it.backwards == 0 && !it.u.endedEarly }
        val summary = summaryOf(list, out, leftOut, notDownloaded + notWritten)
        val details = detailsText(list, out, st, lossless)
        try { File(dir, "info.txt").writeText(infoHeader(st) + "\n" + details) }
        catch (e: Exception) { events.warning("Yost: could not write info.txt (${e.message}).") }
        if (out.isNotEmpty()) events.info("Yost: wrote ${out.size} file(s): $summary.")
        return EngineReport(kind, out.isNotEmpty(), lossless, summary, details)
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

    private fun summaryOf(list: List<SensorUnit>, out: List<Written>, leftOut: List<SensorUnit>, lost: List<SensorUnit>): String {
        if (out.isEmpty()) return if (list.isEmpty()) "nothing recorded" else "no Yost file written"
        val parts = ArrayList<String>()
        parts.add(if (out.size == list.size) "${out.size} sensor${if (out.size == 1) "" else "s"}" else "${out.size} of ${list.size} sensors")
        val counts = out.map { it.rows }.toSet()
        parts.add(if (counts.size == 1) "${counts.first()} rows each" else "${counts.minOrNull()}-${counts.maxOrNull()} rows")
        val gapped = out.filter { it.gaps > 0 }
        parts.add(if (gapped.isEmpty()) "no gaps" else gapped.joinToString { "${it.u.name}: ${it.gaps} gap(s), ${it.missing} samples missing" })
        if (leftOut.isNotEmpty()) parts.add("left out: ${leftOut.joinToString { it.name }}")
        if (lost.isNotEmpty()) parts.add("not downloaded: ${lost.joinToString { it.name }}")
        val early = out.filter { it.u.endedEarly }
        if (early.isNotEmpty()) parts.add("ended early: ${early.joinToString { it.u.name }}")
        return parts.joinToString(" · ")
    }

    private fun infoHeader(st: YostSettings): String = buildString {
        appendLine("Yost TSS-3 IMUs - Modal Field")
        appendLine()
        appendLine("FILES")
        appendLine("  <sensor>.csv  one per sensor; comma separated; the first line names the columns")
        appendLine("  info.txt      this file")
        appendLine()
        appendLine("COLUMNS")
        appendLine("  t_s      seconds from the moment Record was pressed (t = 0), on the phone's elapsed-time clock")
        appendLine("           that every device of the session shares. It is the sensor's own timestamp mapped")
        appendLine("           with the clock offsets measured at the start and at the stop (CLOCK, below).")
        appendLine("  next     the sensor's own timestamp in microseconds, as recorded (named as the sensor names")
        appendLine("           it, e.g. time64); its clock was set to the session time when Record was pressed.")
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
        appendLine("  the one before, which must match byte for byte; damaged chunks are read again.")
        appendLine("  The files are cut to the stretch every sensor recorded (latest first sample to earliest last")
        appendLine("  sample); the whole recording stays on each sensor in /DATA.")
        appendLine("  Gap: a step between two consecutive timestamps longer than 1.5 sample intervals.")
        appendLine("  CLOCK: before it starts, each sensor's clock is set to the session time; then its clock is")
        appendLine("  read 5 times between two phone clock readings and the quickest round trip gives its offset")
        appendLine("  (error under half that round trip); again just before it is stopped. The offset is taken to")
        appendLine("  change linearly between the two (clock drift), and t_s = (ts - o1 + k m1) / (1 + k), with")
        appendLine("  o1 the start offset measured at session time m1 and k the drift. Each sensor's t_s is within")
        appendLine("  half its measurement round trip of the session clock (\"timing\" per sensor below); two sensors")
        appendLine("  agree within the sum of their two values.")
        appendLine("  Settings: ${st.summary()}")
    }

    private fun detailsText(list: List<SensorUnit>, out: List<Written>, st: YostSettings, lossless: Boolean): String = buildString {
        appendLine("Yost: " + (if (lossless) "lossless" else "NOT lossless") + "; " +
            (if (sessionHeld) "links held during the recording" else "more sensors than links (${maxLinks(st)}): let go while recording, reconnected at Stop") +
            "; rate ${YostSettings.fmt(st.hz)} Hz" + (if (st.tareAtStart) "; tared at Record" else "") +
            (if (st.liveDuringRecording && sessionHeld) "; live chart read the shown sensor ${YostSettings.fmt(st.livePollHz)} times a second while it recorded" else ""))
        for (u in list) {
            appendLine()
            appendLine("SENSOR ${u.name} (${u.ref.id})")
            appendLine("  firmware: ${u.firmware ?: "not reported"}; battery at Record: ${u.batteryAtStart?.let { "$it %" } ?: "not read"}" +
                       (u.battery?.let { "; last read $it %" } ?: ""))
            if (!u.started) { appendLine("  LEFT OUT: ${u.error ?: "not started"}"); continue }
            appendLine("  rate: ${YostSettings.fmt(u.hz)} Hz (interval ${u.intervalUs} us)")
            appendLine("  channels: " + u.slots.joinToString { "${it.text} ${Channels.name(it)}" })
            appendLine("  columns: t_s," + u.labels.joinToString(","))
            val w = out.firstOrNull { it.u === u }
            if (w == null) {
                appendLine("  NOT WRITTEN: ${u.error ?: "no data"}" + (u.sourceFolder?.let { "; the recording is on the sensor in /DATA/$it" } ?: ""))
            } else {
                appendLine(String.format(Locale.US, "  file: %s, %d rows, t_s from %.6f to %.6f s", w.file, w.rows, w.firstT, w.lastT))
                appendLine("  gaps: " + if (w.gaps == 0) "none" else String.format(Locale.US,
                    "%d (%d samples missing; longest %.1f ms at t = %.3f s)", w.gaps, w.missing, w.largestGapUs / 1e3, w.largestGapAt))
                if (w.backwards > 0) appendLine("  timestamps going backwards or repeated: ${w.backwards}")
                if (u.endedEarly) appendLine("  its recording ended before it was stopped (switched off or battery?)")
                val f = w.fit
                appendLine("  clock: set to the session time at Record; offset at start " + (f.start?.text() ?: "not measured") +
                           "; at stop " + (u.syncEnd?.text() ?: "not measured"))
                appendLine("  drift: " + (f.driftPpm?.let { String.format(Locale.US, "%+.2f ppm, corrected linearly", it) }
                    ?: ("not corrected" + (f.endIgnored?.let { " ($it)" } ?: ""))))
                appendLine("  timing: " + (f.uncertaintyUs?.let { String.format(Locale.US,
                    "t_s within +-%.1f ms of the session clock (half the measurement round trip)", it / 1e3) }
                    ?: "not measured: t_s relies on the clock setting alone (its delay is not known)"))
            }
            u.stats?.let { s ->
                appendLine(String.format(Locale.US, "  download: %d kB in %.1f s, %d requests, %s, link re-established %d time(s); from /DATA/%s",
                    u.count.toLong() * u.recordSize / 1024, u.downloadSecs, s.requests,
                    if (s.retried > 0) "${s.retried} re-read (${s.short} short, ${s.damaged} damaged, ${s.errors} errors)" else "none re-read",
                    u.reconnects, u.sourceFolder ?: "?"))
            }
            val written = u.written.entries.joinToString { (k, v) -> "$k=$v (its own ${u.originals[k]?.takeIf { it != Tss3Sensor.KEY_ERROR } ?: "not readable"})" }
            appendLine("  sensor settings written: " + written.ifEmpty { "none" } +
                       (if (u.refused.isNotEmpty()) "; refused: ${u.refused.joinToString()}" else ""))
            if (u.restoredText.isNotEmpty()) appendLine("  afterwards: ${u.restoredText}")
        }
    }

    companion object {
        private val READY_STATES = setOf("ready", "checked", "checked (batch)", "saved", "downloaded")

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
    }
}
