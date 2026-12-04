package triple.recorder.yost

import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Opens links to sensors. On the phone this connects over Bluetooth, and tests return simulated sensors. */
interface LinkFactory {
    fun open(id: String, name: String, timeoutMs: Long): Transport
    fun close(link: Transport)
}

/** Where a finished session's files go (used by the session API below, while the engine writes its own files). */
interface SessionWriter {
    fun begin(session: String)
    /** Returns where the file ended up, for the log. */
    fun csv(sensor: String, header: String, rows: Sequence<String>): String
    fun text(name: String, text: String)
}

interface RecorderEvents {
    fun info(text: String)
    fun warning(text: String)
    fun unitChanged(unit: SensorUnit)
    fun status(text: String)
}

data class SensorRef(val id: String, val name: String)

/**
 * One sensor, and everything learnt about it. The engine keeps one per sensor for as long as the
 * app runs (originals, held link, set-up). The fields under "one recording" are reset by
 * [newSession].
 *
 * [io] serializes everything done on the sensor's link: a request, or a whole step (set-up,
 * start, stop, download) that must not be interleaved with the live chart's reads.
 */
class SensorUnit(val ref: SensorRef) {
    val name get() = ref.name
    val io = ReentrantLock()
    @Volatile var state = "found"
    /** Shown after the state with a warning colour, for example "link lost, reconnecting". Null means nothing is wrong. */
    @Volatile var note: String? = null
    @Volatile var battery: Int? = null
    /** From Check: the sensor ids it has ("accel" -> "7,9") and the channels it can record. */
    @Volatile var validIds: Map<String, String> = emptyMap()
    @Volatile var streamable: Set<Int>? = null
    @Volatile var link: Transport? = null
    @Volatile var sensor: Tss3Sensor? = null
    /** The sensor's own reply header and log settings, read once (never after the app changed them). */
    @Volatile var originalHeader: Int? = null
    @Volatile var originalLog: Map<String, String>? = null
    @Volatile var foldersBefore: Set<String> = emptySet()
    @Volatile var labels: List<String> = emptyList()
    @Volatile var slots: List<Slot> = emptyList()
    @Volatile var recordSize = 0
    @Volatile var hz = 100.0
    @Volatile var intervalUs = 10_000L
    @Volatile var ready = false

    //------------------------------------------------------------ kept between recordings (engine)
    @Volatile var rssi: Int? = null
    @Volatile var chosen = true
    @Volatile var firmware: String? = null
    /** Answered at the last Connect. */
    @Volatile var checked = false
    /** The engine holds this sensor's link between recordings. A keeper looks after it. */
    @Volatile var held = false
    /** Set by a reconnect that found the sensor had been switched off and on (used for the warnings, while [epoch] decides). */
    @Volatile var restarted = false
    /**
     * Restarts (switched off and on) noticed on this sensor. A set-up counts only in the epoch it
     * was made in ([armedFor]), and a start whose epoch changed under it is set up again first.
     */
    @Volatile var epoch = 0
    @Volatile var armedEpoch = -1
    /** The app's reply header is on the sensor (set, not put back): a new link that finds another one means it restarted. */
    @Volatile var appHeaderOnSensor = false
    /** How long a dropped link may take to come back during the step running now (change it with [within]). */
    @Volatile var reconnectLimitMs = Recorder.RECONNECT_MS

    /** Run a step with its own reconnect limit, holding [io] so no other thread can change the limit meanwhile. */
    inline fun <T> within(limitMs: Long, f: () -> T): T = io.withLock {
        val before = reconnectLimitMs
        reconnectLimitMs = limitMs
        try { f() } finally { reconnectLimitMs = before }
    }

    /** Set up for these settings ([YostSettings.fingerprint]) and not switched off and on since. */
    fun armedFor(fp: String?): Boolean = ready && fp != null && armedFp == fp && armedEpoch == epoch
    /** The sensor's own value of every setting the app writes for the user, read once before the first write. */
    val originals = LinkedHashMap<String, String>()
    /** Settings the app wrote and has not put back: key -> value. */
    val written = LinkedHashMap<String, String>()
    /** Written settings whose own value could not be read (write-only): they cannot be put back. */
    val notRestorable = LinkedHashSet<String>()
    @Volatile var refused: List<String> = emptyList()
    /** The sensor's settings as read at Connect (the sensor's own values for those the app wrote). */
    @Volatile var known: Map<String, String> = emptyMap()
    /** What the sensor is set up for (YostSettings.fingerprint), or null if it is not set up. */
    @Volatile var armedFp: String? = null
    /** Labels of the live chart's Euler channel, as the sensor names them. */
    @Volatile var eulerLabels: List<String>? = null

    //------------------------------------------------------------ one recording
    @Volatile var started = false
    @Volatile var recording = false
    /** Start tried and finished (started or left out): the engine's allRecording waits for it. */
    @Volatile var startResolved = false
    /** Session time (us) at which logging was confirmed. */
    @Volatile var startedAtUs = 0L
    /** When the app stopped this sensor, on the shared clock (us), or 0 if not known. */
    @Volatile var stoppedAtUs = 0L
    /** When the app first asked this sensor to stop. It cannot have stopped earlier than this. */
    @Volatile var stopRequestedUs = 0L
    @Volatile var error: String? = null
    @Volatile var reconnects = 0
    @Volatile var sourceFolder: String? = null
    @Volatile var syncStart: ClockSync? = null
    @Volatile var syncEnd: ClockSync? = null
    @Volatile var batteryAtStart: Int? = null
    /** Downloaded records, recordSize bytes each, and the window chosen for the CSV. */
    @Volatile var records: Records = MemRecords.EMPTY
    var first = 0
    var last = -1
    /** Time zero of this sensor's CSV (session API): the shared start, or its own first sample if its clock was not set. */
    var windowStart = 0L
    @Volatile var downloaded = 0L
    @Volatile var total = 0L
    @Volatile var downloadOk = false
    @Volatile var stats: DownloadStats? = null
    @Volatile var downloadSecs = 0.0
    /** Its recording ended well before it was stopped (switched off, battery). */
    @Volatile var endedEarly = false
    /** What was put back on the sensor after the recording, in words. */
    @Volatile var restoredText = ""
    /** The app closed this sensor's link while it records (the ring stream keeps the radio). The link is opened again at Stop. */
    @Volatile var letGo = false
    /** Not reachable at Stop within the time allowed: not stopped and not downloaded. Its recording stays on it. */
    @Volatile var unreachable = false
    val count get() = records.count
    fun ts(i: Int) = records.ts(i)

    fun newSession() {
        started = false; recording = false; startResolved = false; error = null
        startedAtUs = 0L; stoppedAtUs = 0L; stopRequestedUs = 0L; reconnects = 0; sourceFolder = null
        syncStart = null; syncEnd = null; batteryAtStart = null
        try { records.close() } catch (_: Exception) {}
        records = MemRecords.EMPTY; first = 0; last = -1; windowStart = 0L
        downloaded = 0L; total = 0L; downloadOk = false; stats = null; downloadSecs = 0.0
        endedEarly = false; restoredText = ""; letGo = false; unreachable = false
        if (note?.startsWith("NOT") == true || note?.startsWith("restarted") == true) note = null
    }
}

/**
 * The record-on-sensor workflow, step by step. Each step holds the sensor's [SensorUnit.io] for
 * its whole length, reconnects a dropped link and carries on, and repeats a request whose reply
 * came late. The Quadruple Recorder engine calls the steps itself. [check] / [start] / [stop] run a
 * whole session the way the TSS-3 Recorder app did (kept for the tests that prove the steps).
 */
class Recorder(private val factory: LinkFactory, private val ev: RecorderEvents) {

    companion object {
        val LOG_KEYS = listOf("log_slots", "log_hz", "log_data_mode", "log_header_enabled", "log_file_mode",
                              "log_folder_mode", "log_start_event", "log_stop_event", "log_immediate_output")
        /** The desktop suite's default: timestamp, tared orientation, corrected accel, corrected gyro. */
        val DEFAULT_SLOTS = listOf(Slot(94), Slot(0), Slot(39), Slot(38))
        const val CONNECT_TIMEOUT_MS = 30_000L
        const val CONNECT_ATTEMPTS = 6
        const val RECONNECT_MS = 300_000L
        const val LATE_RETRIES = 4
        const val END_TOLERANCE_US = 2_000_000L
        const val ROW_EVEN_MAX_DIFF = 5
        /** Tries of the clock measurement. The shortest round trip wins. */
        const val CLOCK_SAMPLES = 5
        /** Slack of the clock tries' agreement (rounding, drift over the tries). */
        const val CLOCK_SLACK_US = 1000L

        /**
         * The clock tries ([offset, at, rtt], microseconds) a late reply cannot have produced. A true
         * try lies within half its round trip of the true offset. A late one lies below it by about
         * the reply timeout. So the highest offset is a true one, and a try further below it than
         * their two half round trips is late. A single answered try has nothing to be compared with:
         * with [expectUs] it is kept only within [tolUs] (plus half its round trip) of it.
         */
        internal fun plausibleClockTries(got: List<LongArray>, expectUs: Long? = null, tolUs: Long = 0L): List<LongArray> {
            if (got.size < 2) return if (expectUs == null) got else got.filter { Math.abs(it[0] - expectUs) <= tolUs + it[2] / 2 }
            val top = got.maxByOrNull { it[0] } ?: return got
            return got.filter { top[0] - it[0] <= (top[2] + it[2]) / 2 + CLOCK_SLACK_US }
        }
        /** Settings read per request (a long reply line is more likely to be cut). */
        const val READ_GROUP = 6
        const val UNSYNCED_US = 60_000_000L
        private val DATA_FILE = Regex("data(\\d+)\\.bin")

        /** The sensor's own microsecond clock is always the first field: it lines the sensors up
         *  and the download checks every record against it. */
        fun ordered(list: List<Slot>): List<Slot> = listOf(Channels.TIMESTAMP) + list.filter { it.cmd != 94 }

        fun safeName(name: String): String = name.replace(Regex("[^A-Za-z0-9_.-]"), "_")
    }

    var units: List<SensorUnit> = emptyList()
        private set
    /** Time zero on the shared clock (us). Sensor clocks are set to count microseconds from it. */
    @Volatile var syncRef = 0L
    var sessionName = ""
        private set
    private var keepConnected = true
    /** How long one reply may take before the command is sent again (the sensor library uses 5 s). */
    var replyTimeoutMs = 5000L
    /** How long the line must stay quiet before a repeated request (late bytes are thrown away first). */
    var retryQuietMs = 200L
    /** Pause between connection attempts. */
    var retryPauseMs = 1500L
    /** The shared clock in microseconds: the engine gives it elapsedRealtimeNanos / 1000, tests their simulated time. */
    @Volatile var nowUs: () -> Long = { System.nanoTime() / 1000 }
    /** Where downloads are spooled, one file per sensor, or null to keep them in memory. */
    @Volatile var spoolDir: File? = null
    private var cap = 7

    //-------------------------------------------------------------------- link handling
    /**
     * Connections are set up one at a time. Measured on a Galaxy A26: opening 7 at the same moment
     * made Android fail some of them with status 133 although the sensors were close and strong.
     * Once open, the links still run side by side.
     */
    private val connectLock = triple.recorder.Radio.connectLock

    /**
     * One connection attempt. The shared connect lock is held only while this one link opens,
     * never across pauses or further tries: a sensor that is off must not keep the ring (or the
     * other sensors) from connecting.
     */
    private fun openOnce(u: SensorUnit, timeoutMs: Long): Transport =
        synchronized(connectLock) { factory.open(u.ref.id, u.name, timeoutMs) }

    /**
     * Open a new link: up to [attempts] tries, all within [limitMs], each waiting at most [openMs].
     * The link is not trusted yet: the first exchange ([ensureLinked]) checks the reply header,
     * which tells whether the sensor kept its set-up or was switched off and on.
     */
    fun connect(u: SensorUnit, attempts: Int = CONNECT_ATTEMPTS, limitMs: Long = Long.MAX_VALUE, openMs: Long = CONNECT_TIMEOUT_MS) {
        u.io.withLock {
            u.state = "connecting"; ev.unitChanged(u)
            val t0 = System.currentTimeMillis()
            var lastError: Exception? = null
            var attempt = 0
            while (attempt < attempts) {
                attempt++
                val left = limitMs - (System.currentTimeMillis() - t0)
                if (attempt > 1 && left <= 0) break
                try {
                    val link = openOnce(u, minOf(openMs, maxOf(1000L, left)))
                    u.link = link
                    u.sensor = Tss3Sensor(link, u.io).also { it.replyTimeoutMs = replyTimeoutMs; it.retryQuietMs = retryQuietMs }
                    if (attempt > 1) ev.info("${u.name} connected on attempt $attempt.")
                    return
                } catch (e: InterruptedException) {
                    throw e
                } catch (e: Exception) {
                    lastError = e
                    if (attempt == 1 && attempts > 1) ev.info("${u.name} did not connect on the first attempt (${e.message}). The app retries the connection.")
                    if (attempt < attempts) {
                        val pause = minOf(retryPauseMs * attempt, limitMs - (System.currentTimeMillis() - t0))
                        if (pause > 0) Thread.sleep(pause)
                    }
                }
            }
            throw LinkLostException("${u.name} did not connect after $attempt ${if (attempt == 1) "attempt" else "attempts"} (${lastError?.message ?: "no answer"})")
        }
    }

    /**
     * The first exchange on a new link: [h] is the reply header the sensor had. If the app's header
     * is still on it, it kept its set-up (nothing is saved to flash, so a sensor switched off and on
     * comes back with its own). If its own came back, it restarted. Otherwise nothing is known and
     * it is set up again before it records.
     */
    private fun adopt(u: SensorUnit, h: Int) {
        if (u.originalHeader == null) u.originalHeader = h
        val telling = u.appHeaderOnSensor && u.originalHeader != Tss3.APP_HEADER
        when {
            telling && h == Tss3.APP_HEADER -> {}
            telling -> restartSeen(u)
            else -> { u.ready = false; u.armedFp = null }
        }
        u.appHeaderOnSensor = true
    }

    private fun restartSeen(u: SensorUnit) {
        u.epoch++
        u.restarted = true
        u.ready = false
        ev.warning("${u.name} had been switched off and on: its settings had returned to its own values and any onboard recording had ended.")
    }

    /** After a link came back: check the header (a usable sensor object) or take the first exchange (a new one). */
    private fun resyncOrAdopt(u: SensorUnit) {
        val s = u.sensor ?: throw LinkLostException("${u.name} is not connected")
        if (s.header.usable) { if (s.resync()) restartSeen(u) }
        else adopt(u, s.init())
    }

    fun disconnect(u: SensorUnit) {
        u.io.withLock {
            u.link?.let { try { factory.close(it) } catch (_: Exception) {} }
            u.link = null
            u.sensor = null
        }
    }

    private fun linkError(e: Exception, u: SensorUnit) =
        e is LinkLostException || u.link?.connected != true

    /**
     * Re-establish a dropped link and check the sensor kept its settings (a restart moves
     * [SensorUnit.epoch] on). Up to [attempts] tries within [limitMs], each waiting at most [openMs].
     * Each try holds the shared connect lock only for its own open, and the pauses are outside it.
     */
    fun reconnect(u: SensorUnit, limitMs: Long = u.reconnectLimitMs, openMs: Long = CONNECT_TIMEOUT_MS, attempts: Int = Int.MAX_VALUE) {
        u.io.withLock {
            val t0 = System.currentTimeMillis()
            var tries = 0
            //The link can drop again straight after coming back: keep trying until it holds or the limit passes
            while (true) {
                tries++
                try {
                    val link = u.link
                    val left = maxOf(1000L, limitMs - (System.currentTimeMillis() - t0))
                    if (link == null) connect(u, 1, left, openMs)
                    else synchronized(connectLock) { link.reconnect(minOf(openMs, left)) }
                    resyncOrAdopt(u)
                    break
                } catch (e: InterruptedException) {
                    throw e
                } catch (e: Exception) {
                    if (!linkError(e, u) && e !is LinkLostException) throw e
                    val spent = System.currentTimeMillis() - t0
                    if (tries >= attempts || spent > limitMs)
                        throw LinkLostException("${u.name}: lost the Bluetooth link and could not reconnect" +
                            if (tries >= attempts && spent <= limitMs) " (${e.message})" else " within ${limitMs / 1000}s")
                    Thread.sleep(minOf(500L, maxOf(1L, limitMs - spent)))
                }
            }
            u.reconnects++
            ev.info("${u.name}: the Bluetooth link dropped and was re-established after " +
                    "${(System.currentTimeMillis() - t0) / 1000}s. The step resumes where it stopped.")
        }
    }

    /** Run f. After a dropped link, reconnect and repeat. After a late reply, clear it and repeat (up to lateRetries). */
    fun <T> call(u: SensorUnit, lateRetries: Int = LATE_RETRIES, f: (Tss3Sensor) -> T): T {
        u.io.lock()
        try {
            val t0 = System.currentTimeMillis()
            var late = 0
            while (true) {
                try {
                    return f(u.sensor ?: throw LinkLostException("${u.name} is not connected"))
                } catch (e: Exception) {
                    if (linkError(e, u)) {
                        if (System.currentTimeMillis() - t0 > u.reconnectLimitMs) throw e
                        reconnect(u)
                        continue
                    }
                    if (e is LateReplyException && late < lateRetries) {
                        late++
                        try { u.sensor?.drain(retryQuietMs * 5, 20_000) } catch (_: Exception) {}
                        continue
                    }
                    throw e
                }
            }
        } finally {
            u.io.unlock()
        }
    }

    private fun recover(u: SensorUnit, e: Exception): Boolean {
        if (!linkError(e, u) && e !is LinkLostException) return false
        reconnect(u)
        return true
    }

    /**
     * The link is up and the sensor answers with the app's reply header (connects or reconnects as
     * needed, within [connectLimitMs] for a new link and the unit's reconnect limit for a dropped one).
     */
    fun ensureLinked(u: SensorUnit, attempts: Int = CONNECT_ATTEMPTS, connectLimitMs: Long = u.reconnectLimitMs) {
        u.io.withLock {
            val link = u.link
            if (link == null) connect(u, attempts, connectLimitMs) else if (!link.connected) reconnect(u)
            if (u.sensor?.header?.usable != true) {
                val h = call(u) { it.init() }
                adopt(u, h)
            }
        }
    }

    private fun parallel(list: List<SensorUnit>, task: (SensorUnit) -> Unit) {
        if (list.isEmpty()) return
        val pool = Executors.newFixedThreadPool(minOf(cap, list.size))
        for (u in list) pool.execute {
            try { task(u) } catch (e: Exception) {
                u.error = e.message ?: e.javaClass.simpleName
                u.state = "failed"; ev.unitChanged(u)
            }
        }
        pool.shutdown()
        pool.awaitTermination(6, TimeUnit.HOURS)
    }

    //-------------------------------------------------------------------- check
    /**
     * Connect (or keep the held link), take the sensor's header, and read its battery, component
     * ids, channels, firmware and the current values of [readable] settings. Keeps the link open.
     */
    fun checkSensor(u: SensorUnit, attempts: Int = CONNECT_ATTEMPTS, connectLimitMs: Long = Long.MAX_VALUE,
                    readable: (Map<String, String>) -> List<String> = { emptyList() }) {
        u.io.withLock {
            ensureLinked(u, attempts, connectLimitMs)
            u.battery = call(u) { it.batteryPercent() }
            stopLeftover(u)
            fun good(r: Map<String, String>, k: String) = r[k]?.trim()?.takeIf { it.isNotEmpty() && it != Tss3Sensor.KEY_ERROR }
            try {
                val r = call(u) { it.readSettings("valid_accels", "valid_gyros", "valid_mags", "valid_baros", "streamable_commands") }
                u.validIds = mapOf("accel" to "valid_accels", "gyro" to "valid_gyros", "mag" to "valid_mags", "baro" to "valid_baros")
                    .mapNotNull { (kind, key) -> good(r, key)?.let { kind to it } }.toMap()
                u.streamable = good(r, "streamable_commands")?.split(',')?.mapNotNull { it.trim().toIntOrNull() }?.toSet()?.takeIf { it.isNotEmpty() }
            } catch (e: Exception) { if (linkError(e, u)) throw e }
            //On its own: a version string the reply check does not accept must not cost the ids above
            try { u.firmware = good(call(u, lateRetries = 0) { it.readSettings("version_firmware") }, "version_firmware") }
            catch (e: Exception) { if (linkError(e, u)) throw e }
            val got = readMany(u, readable(u.validIds)).filterValues { it != Tss3Sensor.KEY_ERROR }
            //What the Settings screen shows as "the sensor has": its own values, also for those the app changed
            u.known = got + u.written.keys.mapNotNull { k -> u.originals[k]?.takeIf { it != Tss3Sensor.KEY_ERROR }?.let { k to it } }
            u.checked = true
        }
    }

    /** Read many settings, a few per request. A group that fails is read key by key. Missing keys are left out. */
    fun readMany(u: SensorUnit, keys: List<String>): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (group in keys.distinct().chunked(READ_GROUP)) {
            try { out.putAll(call(u, lateRetries = 1) { it.readSettings(*group.toTypedArray()) }) }
            catch (e: Exception) {
                if (linkError(e, u)) throw e
                for (k in group) {
                    try { out.putAll(call(u, lateRetries = 1) { it.readSettings(k) }) }
                    catch (e2: Exception) { if (linkError(e2, u)) throw e2 }
                }
            }
        }
        return out
    }

    /** A recording still running from an earlier run blocks new settings: stop it (its file stays on the sensor). */
    private fun stopLeftover(u: SensorUnit) {
        if (call(u) { it.loggingStatus() } == 0) return
        ev.warning("${u.name} was still recording from an earlier run. That recording is stopped (its file stays on the sensor in /DATA).")
        call(u) { s ->
            try { s.stopLogging() } catch (e: CommandFailedException) { if (s.loggingStatus() != 0) throw e }
            Unit
        }
    }

    /** Connect each sensor once, read its battery, and let it go (session API). */
    fun check(refs: List<SensorRef>, maxLinks: Int): List<SensorUnit> {
        cap = maxOf(1, maxLinks)
        val list = refs.map { SensorUnit(it) }
        parallel(list) { u ->
            try {
                checkSensor(u)
                restore(u)
                u.state = "ready"; ev.unitChanged(u)
            } finally { disconnect(u) }
        }
        return list
    }

    //-------------------------------------------------------------------- set-up
    /**
     * Set a sensor up for recording. Its own values of everything the app will change are read
     * first (once: never again after the app changed them, or the restore would be wrong). Then
     * the recording settings (onboard binary log of [slots] at [hz]) and the user's sensor
     * settings [writes] are written, the channel labels read and /DATA listed. Throws if the
     * sensor refuses the recording settings. A refused user setting is reported and the sensor
     * records with its own value. A sensor switched off and on during the set-up (its epoch moved)
     * is set up once more, and a second restart throws.
     */
    fun arm(u: SensorUnit, hz: Double, slots: List<Slot>, writes: List<Pair<String, String>>, fingerprint: String?) {
        u.io.withLock {
            var again = 0
            while (true) {
                val e0 = armOnce(u, hz, slots, writes)
                if (u.epoch == e0) {
                    u.armedFp = fingerprint
                    u.armedEpoch = e0
                    u.ready = true
                    return
                }
                if (++again >= 2) throw CommandFailedException("${u.name} was switched off and on again while it was being set up")
                ev.info("${u.name} was switched off and on while it was being set up. It is set up again.")
            }
        }
    }

    /** One set-up pass. Returns the epoch it began in (the set-up holds only if it is still the sensor's epoch). */
    private fun armOnce(u: SensorUnit, hz: Double, slots: List<Slot>, writes: List<Pair<String, String>>): Int {
        u.io.withLock {
            u.ready = false
            ensureLinked(u)
            u.slots = ordered(slots)
            u.hz = hz
            u.intervalUs = Math.round(1e6 / hz)
            u.recordSize = u.slots.sumOf { Tss3.formatSize(Tss3.OUT_FORMATS[it.cmd] ?: throw IllegalArgumentException("channel ${it.cmd} cannot be recorded")) }
            stopLeftover(u)
            //A restart seen so far is dealt with by this set-up. One seen from here on undoes it.
            u.restarted = false
            val e0 = u.epoch
            if (u.originalLog == null) u.originalLog = call(u) { it.readSettings(*LOG_KEYS.toTypedArray()) }
            val want = LinkedHashMap<String, String>()
            for ((k, v) in writes) want[k] = v
            //Written for an earlier recording but no longer wanted: back to the sensor's own value first
            for (k in u.written.keys.toList()) if (k !in want) putBack(u, k)
            val fresh = want.keys.filter { it !in u.originals }
            if (fresh.isNotEmpty()) {
                val got = readMany(u, fresh)
                for (k in fresh) u.originals[k] = got[k] ?: Tss3Sensor.KEY_ERROR
            }
            val (err, _) = call(u) { it.writeSettings(logPairs(u)) }
            if (err != 0) throw CommandFailedException("${u.name} rejected the recording settings (error $err)")
            //One at a time, so a refused setting can be named
            val refused = ArrayList<String>()
            for ((k, v) in want) {
                val (e, n) = call(u) { it.writeSettings(listOf(k to v)) }
                if (e == 0 && n >= 1) {
                    u.written[k] = v
                    if (u.originals[k].let { it == null || it == Tss3Sensor.KEY_ERROR || it.isEmpty() }) u.notRestorable.add(k)
                } else refused.add("$k=$v (error $e)")
            }
            u.refused = refused
            if (refused.isNotEmpty())
                ev.warning("${u.name} refused ${refused.joinToString()}. It records with its own value${if (refused.size > 1) "s" else ""}.")
            u.labels = readLabels(u)
            u.foldersBefore = call(u) { dataFolders(it) }
            u.battery = try { call(u) { it.batteryPercent() } } catch (e: Exception) { if (linkError(e, u)) throw e; u.battery }
            return e0
        }
    }

    private fun logPairs(u: SensorUnit) = listOf(
        "log_slots" to Slot.listText(u.slots), "log_hz" to u.hz.toString(), "log_data_mode" to "2",
        "log_header_enabled" to "0", "log_file_mode" to "1", "log_folder_mode" to "1",
        "log_start_event" to "2", "log_stop_event" to "2", "log_immediate_output" to "0")

    /** One CSV column per value: the sensor's own names, numbered names if they do not fit. */
    private fun readLabels(u: SensorUnit): List<String> {
        val repeated = u.slots.groupBy { it.cmd }.filterValues { it.size > 1 }.keys
        return u.slots.flatMap { slot ->
            val fields = Tss3.OUT_FORMATS[slot.cmd]!!.length
            val label = try { call(u) { it.streamingLabel(slot.cmd) } } catch (e: Exception) { if (linkError(e, u)) throw e; "" }
            val parts = label.ifBlank { Tss3.DEFAULT_LABELS[slot.cmd] ?: "" }.split(',').map { it.trim() }.filter { it.isNotEmpty() }
            val names = if (parts.size == fields) parts
                        else (1..fields).map { i -> "c${slot.cmd}" + (slot.param?.let { "_$it" } ?: "") + if (fields > 1) "_$i" else "" }
            //The same channel for two component ids (accel 7 and accel 9) would give equal column names
            if (slot.cmd in repeated && slot.param != null && parts.size == fields) names.map { "${it}_${slot.param}" } else names
        }
    }

    private fun dataFolders(s: Tss3Sensor): Set<String> = try {
        s.listDirectory("/DATA").filter { it.isDir }.map { it.name }.toSet()
    } catch (e: CommandFailedException) { emptySet() }   //no /DATA yet

    //-------------------------------------------------------------------- clock + start
    /** Set the sensor's clock to the session time: microseconds since [syncRef]. */
    fun setClock(u: SensorUnit) {
        val (err, _) = call(u) { it.writeSettings(listOf("timestamp" to (nowUs() - syncRef).toString())) }
        if (err != 0) throw CommandFailedException("${u.name} refused the clock setting (error $err)")
    }

    /**
     * Measure the sensor's clock against the session clock ([ClockSync]). Each try is sent once,
     * after the line has gone quiet, and a reply that came too late is waited out before the next
     * try. A late reply can still arrive together with the next one and be taken for it: the
     * sensor read that clock BEFORE the new request went out, so such a try's offset comes out too
     * low (by about the reply timeout), never too high. [plausibleClockTries] drops those. A lone
     * answer is checked against [expectUs] (the clock was just set: the offset is known within [tolUs]).
     * Returns null if no try is left.
     */
    fun measureClock(u: SensorUnit, tries: Int = CLOCK_SAMPLES, expectUs: Long? = null, tolUs: Long = 0L): ClockSync? {
        u.io.withLock {
            val got = ArrayList<LongArray>()        //offset, at, rtt
            repeat(tries) {
                try {
                    val r = call(u, lateRetries = 0) { s ->
                        s.drain(minOf(retryQuietMs, 50L), 1000)
                        val t1 = nowUs()
                        val ts = s.timestamp(tries = 1)
                        longArrayOf(t1, ts, nowUs())
                    }
                    val mid = (r[0] + r[2]) / 2 - syncRef
                    got.add(longArrayOf(r[1] - mid, mid, r[2] - r[0]))
                } catch (e: InterruptedException) {
                    throw e
                } catch (e: Exception) {
                    if (linkError(e, u)) throw e
                    //As call() does: let a late reply arrive and go before the next try
                    try { u.sensor?.drain(retryQuietMs * 5, 20_000) } catch (_: Exception) {}
                }
            }
            val ok = plausibleClockTries(got, expectUs, tolUs)
            if (ok.size < got.size)
                ev.info("${u.name}: ${got.size - ok.size} of ${got.size} clock readings did not fit (a late reply) and were not used.")
            val b = ok.minByOrNull { it[2] } ?: return null
            return ClockSync(b[0], b[1], b[2], ok.size)
        }
    }

    fun tare(u: SensorUnit) { call(u) { it.tare() } }

    /**
     * Start logging, never twice: a start whose reply was lost is checked, not sent again. With
     * [epoch], a sensor found switched off and on (its epoch moved: its recording settings are gone)
     * is not started: SensorRestartedException, so the caller sets it up again first.
     */
    fun begin(u: SensorUnit, epoch: Int? = null) {
        u.io.withLock {
            var sent = false
            call(u) { s ->
                if (epoch != null && u.epoch != epoch)
                    throw SensorRestartedException("${u.name} was switched off and on before it started")
                //If an earlier try's reply was late or the link dropped after sending, the sensor may
                //already be recording: never start a second recording.
                if (sent && s.loggingStatus() != 0) return@call
                sent = true
                try { s.startLogging(tries = 1) }
                catch (e: CommandFailedException) { if (s.loggingStatus() == 0) throw e }   //refused: an earlier send started it
            }
            u.recording = true
            val status = call(u) { it.loggingStatus() }
            if (status == 0) throw CommandFailedException("${u.name} did not start recording (status $status)")
            u.started = true
            u.startedAtUs = nowUs() - syncRef
        }
    }

    //-------------------------------------------------------------------- session API: start
    fun start(refs: List<SensorRef>, hz: Double, slots: List<Slot>, maxLinks: Int): Boolean =
        start(refs, hz, { slots }, maxLinks)

    /** slotsFor gives each sensor its channel list (the general list, or that sensor's own). */
    fun start(refs: List<SensorRef>, hz: Double, slotsFor: (SensorRef) -> List<Slot>, maxLinks: Int): Boolean {
        cap = maxOf(1, maxLinks)
        keepConnected = refs.size <= cap
        sessionName = java.text.SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(java.util.Date())
        units = refs.map { SensorUnit(it).apply { this.slots = ordered(slotsFor(it)); intervalUs = Math.round(1e6 / hz) } }
        syncRef = nowUs()
        ev.status("Starting ${units.size} sensor(s)")
        parallel(units) { u ->
            connect(u)
            arm(u, hz, u.slots, emptyList(), null)
            //Every sensor's clock is set to its elapsed time against one reference instant
            setClock(u)
            begin(u)
            if (!keepConnected) disconnect(u)
            u.state = "recording"; ev.unitChanged(u)
        }
        val failed = units.filter { !it.started }
        for (u in failed) {
            ev.warning("${u.name} could not be started (${u.error}). It is left out of this recording, and the other sensors continue to record.")
            if (u.link != null) { try { restore(u) } catch (_: Exception) {} ; disconnect(u) }
        }
        units = units.filter { it.started }
        if (units.isEmpty()) { ev.warning("No sensor could be started."); return false }
        ev.info("Recording on ${units.size} sensor(s). The data are stored on each sensor during the recording " +
                "and are downloaded and written to CSV files at Stop." +
                if (!keepConnected) " Sensors are released while recording (more than $cap sensors) and reconnected at Stop." else "")
        return true
    }

    //-------------------------------------------------------------------- stop + download
    /**
     * Stop one sensor's recording. A repeated stop (after a lost reply or a dropped link) is
     * refused by a sensor that has already stopped: that counts as stopped, not as a failure.
     */
    fun halt(u: SensorUnit) {
        u.io.withLock {
            //The stop moment is the FIRST request: a stop whose reply was lost took effect then, even if
            //the repeat that confirmed it got through seconds later
            if (u.stopRequestedUs == 0L) u.stopRequestedUs = nowUs() - syncRef
            call(u) { s ->
                try { s.stopLogging() }
                catch (e: CommandFailedException) { if (s.loggingStatus() != 0) throw e }
                Unit
            }
            u.recording = false
            u.stoppedAtUs = u.stopRequestedUs
        }
    }

    fun stop(writer: SessionWriter): Boolean {
        val stoppedAt = System.currentTimeMillis()
        //Sensors still connected stop at once, together
        val connected = units.filter { it.link?.connected == true }
        val quick = Executors.newFixedThreadPool(maxOf(1, connected.size))
        for (u in connected) quick.execute {
            try { halt(u) } catch (_: Exception) {}   //finished below with reconnects
        }
        quick.shutdown(); quick.awaitTermination(30, TimeUnit.SECONDS)
        //Sensors released while recording are reconnected and stopped now, before any download,
        //so every recording ends within seconds of the others (not after the first batch's download)
        val released = units.filter { it.recording }
        if (released.isNotEmpty()) {
            ev.status("Stopping ${released.size} sensor(s)")
            parallel(released) { u ->
                try {
                    ensureLinked(u)
                    halt(u)
                } catch (e: Exception) {
                    ev.info("${u.name}: the stop will be retried before its download (${e.message})")
                } finally {
                    if (!keepConnected) disconnect(u)
                }
            }
        }
        ev.info("Recording stopped. Downloading the recordings from ${units.size} sensor(s). Every chunk is checked " +
                "and re-read if it arrives damaged. The CSV files are written when all downloads are complete.")
        parallel(units) { u -> download(u) }
        ev.status("Writing the files")
        val ok = write(writer)
        ev.info("Session finished in ${(System.currentTimeMillis() - stoppedAt) / 1000}s.")
        return ok
    }

    /**
     * Download the newest recording of one sensor (stopping it first if it still records).
     * High connection priority while it runs, balanced afterwards. With [release] the sensor's
     * settings are put back (the reply header always, and with [restoreSettings] also the log and
     * user settings) and the link closed. [firstLinkMs] bounds getting the link before the download
     * starts (a sensor that cannot be reached must not hold the session for minutes). A link that
     * drops during it may take the unit's reconnect limit. Returns true if the data arrived.
     */
    fun download(u: SensorUnit, release: Boolean = true, restoreSettings: Boolean = true, firstLinkMs: Long = u.reconnectLimitMs): Boolean {
        val t0 = System.currentTimeMillis()
        u.io.lock()
        try {
            u.downloadOk = false
            u.within(firstLinkMs) { ensureLinked(u, connectLimitMs = firstLinkMs) }
            u.state = "downloading"; u.downloaded = 0L; u.total = 0L; ev.unitChanged(u)
            if (u.recording) halt(u)
            try { u.link?.fast(true) } catch (_: Exception) {}
            val newFolders = (call(u) { dataFolders(it) } - u.foldersBefore).sorted()
            if (newFolders.isEmpty()) throw DownloadError("no new recording was found on the sensor")
            if (newFolders.size > 1) ev.info("${u.name}: ${newFolders.size} new folders on the sensor (${newFolders.joinToString()}). The last folder is downloaded.")
            u.sourceFolder = newFolders.last()
            val files = call(u) { s -> s.listDirectory("/DATA/${u.sourceFolder}") }
                .filter { !it.isDir && DATA_FILE.matches(it.name) }
                .sortedBy { DATA_FILE.find(it.name)!!.groupValues[1].toInt() }
            if (files.isEmpty()) throw DownloadError("/DATA/${u.sourceFolder} holds no data file")
            u.total = files.sumOf { it.size }
            val stats = DownloadStats()
            val spool = spoolDir?.let { File(it, ".${safeName(u.name)}.raw") }
            val mem = if (spool == null) ByteArrayOutputStream() else null
            val sink: OutputStream = if (spool != null) BufferedOutputStream(FileOutputStream(spool), 1 shl 16) else mem!!
            try { u.records.close() } catch (_: Exception) {}
            u.records = MemRecords.EMPTY
            sink.use { out ->
                var base = 0L
                for (f in files) {
                    val start = base
                    base += Download.fileTo(u.sensor!!, "/DATA/${u.sourceFolder}/${f.name}", u.recordSize, u.intervalUs, out,
                        progress = { done, _ -> u.downloaded = start + done; ev.unitChanged(u) },
                        log = { ev.info("${u.name}: $it") },
                        recover = { e -> val r = recover(u, e); if (r) try { u.link?.fast(true) } catch (_: Exception) {}; r },
                        stats = stats)
                }
            }
            u.records = if (spool != null) FileRecords(spool, u.recordSize) else MemRecords(mem!!.toByteArray(), u.recordSize)
            u.first = 0; u.last = u.count - 1
            //The next recording on a held link compares against this listing
            u.foldersBefore = u.foldersBefore + newFolders
            val secs = (System.currentTimeMillis() - t0) / 1000.0
            u.stats = stats
            u.downloadSecs = secs
            val bytes = u.count.toLong() * u.recordSize
            ev.info(String.format(Locale.US, "%s: downloaded %d kB in %.1fs (%.1f kB/s), %d requests, %s%s",
                u.name, bytes / 1024, secs, bytes / 1024.0 / maxOf(secs, 0.001), stats.requests,
                if (stats.retried > 0) "${stats.retried} re-read" else "none needed re-reading",
                if (u.reconnects > 0) ", link re-established ${u.reconnects} time(s)" else ""))
            u.downloadOk = true
            u.state = "downloaded"; ev.unitChanged(u)
            return true
        } catch (e: Exception) {
            u.error = e.message ?: e.javaClass.simpleName
            u.state = "failed"; ev.unitChanged(u)
            //Its recording stays on the sensor. List /DATA again before the next one.
            u.armedFp = null
            ev.warning("${u.name}: download failed (${u.error}). The recording is still on the sensor" +
                       (u.sourceFolder?.let { " in /DATA/$it" } ?: "") + ".")
            return false
        } finally {
            try { u.link?.takeIf { it.connected }?.idle() } catch (_: Exception) {}
            if (release) {
                try { if (u.link != null) u.restoredText = restore(u, header = true, settings = restoreSettings) } catch (_: Exception) {}
                disconnect(u)
            }
            u.io.unlock()
        }
    }

    //-------------------------------------------------------------------- restore
    /**
     * Put back what the app changed, nothing is ever saved to flash: the user's settings and the
     * log settings ([settings]) and the reply header ([header], only right before the link is
     * closed, since the app cannot read replies after it). When everything is back the stored
     * originals are forgotten, so the next connection reads the sensor's own values afresh.
     * Returns what was done, in words.
     */
    fun restore(u: SensorUnit, header: Boolean = true, settings: Boolean = true): String {
        u.io.withLock {
            val back = ArrayList<String>()
            val failed = ArrayList<String>()
            val unknown = ArrayList<String>()
            if (settings) {
                for (k in u.written.keys.toList()) {
                    when (putBack(u, k)) { 1 -> back.add(k); 0 -> unknown.add(k); else -> failed.add(k) }
                }
                u.originalLog?.let { orig ->
                    val pairs = LOG_KEYS.mapNotNull { k -> orig[k]?.takeIf { it != Tss3Sensor.KEY_ERROR }?.let { k to it } }
                    if (pairs.isNotEmpty()) {
                        val (e, _) = call(u) { it.writeSettings(pairs) }
                        if (e == 0) back.add("log settings") else failed.add("log settings (error $e)")
                    }
                }
                u.armedFp = null
                u.ready = false
            }
            if (header) u.originalHeader?.let { h ->
                if (h != Tss3.APP_HEADER) {
                    val (e, _) = call(u) { it.writeSettings(listOf("header" to h.toString())) }
                    if (e == 0) { back.add("reply header"); u.appHeaderOnSensor = false } else failed.add("reply header (error $e)")
                } else u.appHeaderOnSensor = false
            }
            if (settings && header && failed.isEmpty()) {
                u.originals.clear(); u.originalLog = null; u.originalHeader = null; u.notRestorable.clear()
            }
            return buildString {
                append(if (back.isEmpty()) "no setting needed restoring" else "restored: ${back.joinToString()}")
                if (unknown.isNotEmpty()) append(". Not restored (the sensor does not report its own value): ${unknown.joinToString()}")
                if (failed.isNotEmpty()) append(". Refused: ${failed.joinToString()}")
                if (!settings) append(". The recording and sensor settings are kept on the sensor (they are not saved: switching the sensor off restores its own values)")
            }
        }
    }

    /** 1 = put back, 0 = its own value is not known (write-only setting), -1 = refused. */
    private fun putBack(u: SensorUnit, k: String): Int {
        val orig = u.originals[k]
        if (orig == null || orig == Tss3Sensor.KEY_ERROR || orig.isEmpty()) { u.written.remove(k); u.notRestorable.add(k); return 0 }
        val (e, n) = call(u) { it.writeSettings(listOf(k to orig)) }
        if (e != 0 || n < 1) return -1
        u.written.remove(k)
        return 1
    }

    //-------------------------------------------------------------------- window + CSV
    /**
     * Cut every file to the stretch all sensors recorded, line up the ends, even the row counts.
     * [timeOf] maps a sensor's timestamp to the shared clock (the engine passes the measured clock
     * fit, so the cut is the same stretch of real time for every sensor). A sensor whose first
     * sample is more than [unsyncedUs] from the others' had no usable clock and is written as recorded.
     */
    fun align(list: List<SensorUnit>, unsyncedUs: Long = UNSYNCED_US,
              timeOf: (SensorUnit, Long) -> Long = { _, ts -> ts }): Pair<Long, Long>? {
        fun t(u: SensorUnit, i: Int) = timeOf(u, u.ts(i))
        val usable = list.filter { it.count > 0 }
        if (usable.isEmpty()) return null
        val firsts = usable.map { t(it, 0) }.sorted()
        val median = firsts[firsts.size / 2]
        val unsynced = usable.filter { Math.abs(t(it, 0) - median) > unsyncedUs }
        for (u in unsynced) ev.warning("${u.name}: its clock does not match the other sensors, so its file is written as recorded.")
        val synced = usable - unsynced.toSet()
        if (synced.isEmpty()) return null
        val ends = synced.map { t(it, it.count - 1) }.sorted()
        val typical = ends[ends.size / 2]
        //A sensor is healthy if it recorded up to (about) the moment the app stopped it. Sensors are
        //stopped one after another, seconds apart, so comparing with the other sensors' ends would
        //flag the first-stopped ones. Without a stop time, fall back to the typical end.
        fun recordedToTheEnd(u: SensorUnit): Boolean {
            val last = t(u, u.count - 1)
            return if (u.stoppedAtUs > 0) u.stoppedAtUs - last <= END_TOLERANCE_US + 1_000_000L
                   else typical - last <= END_TOLERANCE_US
        }
        val healthy = synced.filter { recordedToTheEnd(it) }
        val start = synced.maxOf { t(it, 0) }
        var end = if (healthy.isEmpty()) synced.minOf { t(it, it.count - 1) } else healthy.minOf { t(it, it.count - 1) }
        fun window(u: SensorUnit, s: Long, e: Long) {
            var a = 0; while (a < u.count && t(u, a) < s) a++
            var b = u.count - 1; while (b >= a && t(u, b) > e) b--
            u.first = a; u.last = b
        }
        for (u in synced) {
            if (u !in healthy) {
                u.endedEarly = true
                val early = (if (u.stoppedAtUs > 0) u.stoppedAtUs else typical) - t(u, u.count - 1)
                ev.warning(String.format(Locale.US, "%s: its recording ended %.1fs before it was stopped (the sensor may have " +
                    "switched off). Its file is kept as recorded, and the other files were not shortened.", u.name, early / 1e6))
            }
            window(u, start, if (u in healthy) end else t(u, u.count - 1))
        }
        if (healthy.size >= 2) {
            end = healthy.minOf { t(it, it.last) }
            for (u in healthy) window(u, start, end)
            val shortest = healthy.minOf { it.last - it.first + 1 }
            if (healthy.maxOf { it.last - it.first + 1 } - shortest <= ROW_EVEN_MAX_DIFF)
                for (u in healthy) u.last = u.first + shortest - 1
        }
        for (u in synced) u.windowStart = start
        for (u in unsynced) { u.first = 0; u.last = u.count - 1; u.windowStart = t(u, 0) }
        return start to end
    }

    /** Session API rows: time from the window start in seconds, then the raw values. */
    fun rows(u: SensorUnit, windowStart: Long): Sequence<String> {
        val out = ArrayList<String>(maxOf(0, u.last - u.first + 1))
        val formats = u.slots.map { Tss3.OUT_FORMATS[it.cmd]!! }
        val sb = StringBuilder(160)
        if (u.last >= u.first) u.records.scan(u.first, u.last) { bb, at ->
            sb.setLength(0)
            var off = at
            val rel = bb.getLong(off) - windowStart
            sb.append(String.format(Locale.US, "%.8f", rel / 1e6)).append(',').append(rel)
            off += 8
            for (f in formats.drop(1)) for (c in f) {
                sb.append(',')
                off = appendValue(sb, bb, off, c)
            }
            out.add(sb.toString())
        }
        return out.asSequence()
    }

    private fun write(writer: SessionWriter): Boolean {
        val usable = units.filter { it.count > 0 }
        if (usable.isEmpty()) { ev.warning("Nothing was downloaded, so no files were written."); return false }
        val (start, end) = align(units) ?: return false
        writer.begin(sessionName)
        for (u in usable) {
            val where = writer.csv(u.name, (listOf("Time (s)") + u.labels).joinToString(","), rows(u, u.windowStart))
            u.state = "saved"; ev.unitChanged(u)
            if (where.isNotEmpty()) ev.info("${u.name}: ${u.last - u.first + 1} rows written to $where")
        }
        val counts = usable.map { it.last - it.first + 1 }.toSet()
        val rowsText = if (counts.size == 1) "${counts.first()} rows each" else usable.joinToString { "${it.name} ${it.last - it.first + 1} rows" }
        ev.info(String.format(Locale.US, "Wrote %d file(s) covering %.2fs on the shared clock: %s", usable.size, (end - start) / 1e6, rowsText))
        return true
    }
}

/**
 * One logged value as text. Returns the offset after it. Floats are written in their shortest
 * exact form (Float.toString), so the CSV holds exactly what the sensor stored.
 */
internal fun appendValue(sb: StringBuilder, bb: java.nio.ByteBuffer, at: Int, c: Char): Int {
    var off = at
    when (c) {
        'f' -> { sb.append(bb.getFloat(off)); off += 4 }
        'd' -> { sb.append(bb.getDouble(off)); off += 8 }
        'b' -> { sb.append(bb.get(off).toInt() and 0xFF); off += 1 }
        'i' -> { sb.append(bb.get(off).toInt()); off += 1 }
        'B' -> { sb.append(bb.getShort(off).toInt() and 0xFFFF); off += 2 }
        'I' -> { sb.append(bb.getShort(off).toInt()); off += 2 }
        'u' -> { sb.append(bb.getInt(off).toLong() and 0xFFFFFFFFL); off += 4 }
        'l' -> { sb.append(bb.getInt(off)); off += 4 }
        'U', 'L' -> { sb.append(bb.getLong(off)); off += 8 }
    }
    return off
}
