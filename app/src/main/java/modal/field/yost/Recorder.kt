package modal.field.yost

import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Opens links to sensors. On the phone this connects over Bluetooth; tests return simulated sensors. */
interface LinkFactory {
    fun open(id: String, name: String, timeoutMs: Long): Transport
    fun close(link: Transport)
}

/** Where a finished session's files go. */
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

/** One sensor taking part in a session, and everything learnt about it. */
class SensorUnit(val ref: SensorRef) {
    val name get() = ref.name
    @Volatile var state = "found"
    @Volatile var battery: Int? = null
    /** From Check sensors: the sensor ids it has ("accel" -> "7,9") and the channels it can record. */
    var validIds: Map<String, String> = emptyMap()
    var streamable: Set<Int>? = null
    @Volatile var link: Transport? = null
    var sensor: Tss3Sensor? = null
    var originalHeader: Int? = null
    var originalLog: Map<String, String>? = null
    var foldersBefore: Set<String> = emptySet()
    var labels: List<String> = emptyList()
    var slots: List<Slot> = emptyList()
    var recordSize = 0
    var intervalUs = 10_000L
    @Volatile var ready = false
    @Volatile var started = false
    @Volatile var recording = false
    /** When the app stopped this sensor, on the shared clock (us); 0 if not known. */
    @Volatile var stoppedAtUs = 0L
    /** When the app first asked this sensor to stop. It cannot have stopped earlier than this. */
    @Volatile var stopRequestedUs = 0L
    @Volatile var error: String? = null
    var reconnects = 0
    var sourceFolder: String? = null
    /** Downloaded records, recordSize bytes each, and the window chosen for the CSV. */
    var data = ByteArray(0)
    var first = 0
    var last = -1
    /** Time zero of this sensor's CSV: the shared start, or its own first sample if its clock was not set. */
    var windowStart = 0L
    @Volatile var downloaded = 0L
    @Volatile var total = 0L
    val count get() = if (recordSize == 0) 0 else data.size / recordSize
    fun ts(i: Int) = Tss3.readU64(data, i * recordSize)
}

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
        private val DATA_FILE = Regex("data(\\d+)\\.bin")
    }

    var units: List<SensorUnit> = emptyList()
        private set
    private var syncRef = 0L
    var sessionName = ""
        private set
    private var keepConnected = true
    /** How long one reply may take before the command is sent again (the sensor library uses 5 s). */
    var replyTimeoutMs = 5000L
    /** How long the line must stay quiet before a repeated request (late bytes are thrown away first). */
    var retryQuietMs = 200L
    /** Pause between connection attempts. */
    var retryPauseMs = 1500L
    /** The shared clock in microseconds (tests replace it with their simulated time). */
    var nowUs: () -> Long = { System.nanoTime() / 1000 }
    private var cap = 7

    //-------------------------------------------------------------------- link handling
    /**
     * Connections are set up one at a time. Measured on a Galaxy A26: opening 7 at the same moment
     * made Android fail some of them with status 133 although the sensors were close and strong.
     * Once open, the links still run side by side.
     */
    private val connectLock = Object()

    private fun connect(u: SensorUnit) {
        u.state = "connecting"; ev.unitChanged(u)
        var lastError: Exception? = null
        for (attempt in 1..CONNECT_ATTEMPTS) {
            try {
                val link = synchronized(connectLock) { factory.open(u.ref.id, u.name, CONNECT_TIMEOUT_MS) }
                u.link = link
                u.sensor = Tss3Sensor(link).also { it.replyTimeoutMs = replyTimeoutMs; it.retryQuietMs = retryQuietMs }
                if (attempt > 1) ev.info("${u.name} connected on try $attempt.")
                return
            } catch (e: Exception) {
                lastError = e
                if (attempt == 1) ev.info("${u.name} did not connect on the first try (${e.message}); trying again")
                if (attempt < CONNECT_ATTEMPTS) Thread.sleep(retryPauseMs * attempt)
            }
        }
        throw LinkLostException("${u.name} did not connect after $CONNECT_ATTEMPTS tries (${lastError?.message ?: "no answer"})")
    }

    private fun disconnect(u: SensorUnit) {
        u.link?.let { try { factory.close(it) } catch (_: Exception) {} }
        u.link = null
        u.sensor = null
    }

    private fun linkError(e: Exception, u: SensorUnit) =
        e is LinkLostException || u.link?.connected != true

    private fun reconnect(u: SensorUnit, limitMs: Long = RECONNECT_MS) {
        val t0 = System.currentTimeMillis()
        //The link can drop again straight after coming back: keep trying until it holds or the limit passes
        while (true) {
            try {
                val link = u.link
                if (link == null) connect(u)
                else synchronized(connectLock) { link.reconnect(minOf(CONNECT_TIMEOUT_MS, maxOf(1000L, limitMs - (System.currentTimeMillis() - t0)))) }
                u.sensor!!.resync()
                break
            } catch (e: Exception) {
                if (!linkError(e, u) && e !is LinkLostException) throw e
                if (System.currentTimeMillis() - t0 > limitMs)
                    throw LinkLostException("${u.name}: lost the Bluetooth link and could not reconnect within ${limitMs / 1000}s")
                Thread.sleep(500)
            }
        }
        u.reconnects++
        ev.info("${u.name}: the Bluetooth link dropped and was re-established after " +
                "${(System.currentTimeMillis() - t0) / 1000}s; carrying on where it stopped.")
    }

    /** Run f; reconnect a dropped link and repeat; clear a late reply and repeat (up to LATE_RETRIES). */
    private fun <T> call(u: SensorUnit, f: (Tss3Sensor) -> T): T {
        val t0 = System.currentTimeMillis()
        var late = 0
        while (true) {
            try {
                return f(u.sensor ?: throw LinkLostException("${u.name} is not connected"))
            } catch (e: Exception) {
                if (linkError(e, u)) {
                    if (System.currentTimeMillis() - t0 > RECONNECT_MS) throw e
                    reconnect(u)
                    continue
                }
                if (e is LateReplyException && late < LATE_RETRIES) {
                    late++
                    try { u.sensor?.drain(retryQuietMs * 5, 20_000) } catch (_: Exception) {}
                    continue
                }
                throw e
            }
        }
    }

    private fun recover(u: SensorUnit, e: Exception): Boolean {
        if (!linkError(e, u) && e !is LinkLostException) return false
        reconnect(u)
        return true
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

    //-------------------------------------------------------------------- roll call
    /** Connect each sensor once, read its battery, and let it go. */
    fun check(refs: List<SensorRef>, maxLinks: Int): List<SensorUnit> {
        cap = maxOf(1, maxLinks)
        val list = refs.map { SensorUnit(it) }
        parallel(list) { u ->
            connect(u)
            try {
                val orig = call(u) { it.init() }
                u.battery = call(u) { it.batteryPercent() }
                try {
                    val r = call(u) { it.readSettings("valid_accels", "valid_gyros", "valid_mags", "valid_baros", "streamable_commands") }
                    u.validIds = mapOf("accel" to "valid_accels", "gyro" to "valid_gyros", "mag" to "valid_mags", "baro" to "valid_baros")
                        .mapNotNull { (kind, key) -> r[key]?.takeIf { it.isNotBlank() && it != "<KEY_ERROR>" }?.let { kind to it } }.toMap()
                    u.streamable = r["streamable_commands"]?.takeIf { it != "<KEY_ERROR>" }
                        ?.split(',')?.mapNotNull { it.trim().toIntOrNull() }?.toSet()?.takeIf { it.isNotEmpty() }
                } catch (e: Exception) { if (linkError(e, u)) throw e }
                if (orig != Tss3.APP_HEADER) call(u) { it.writeSettings(listOf("header" to orig.toString())) }
                u.state = "ready"; ev.unitChanged(u)
            } finally { disconnect(u) }
        }
        return list
    }

    //-------------------------------------------------------------------- start
    fun start(refs: List<SensorRef>, hz: Double, slots: List<Slot>, maxLinks: Int): Boolean =
        start(refs, hz, { slots }, maxLinks)

    /** slotsFor gives each sensor its channel list (the general list, or that sensor's own). */
    fun start(refs: List<SensorRef>, hz: Double, slotsFor: (SensorRef) -> List<Slot>, maxLinks: Int): Boolean {
        cap = maxOf(1, maxLinks)
        keepConnected = refs.size <= cap
        sessionName = java.text.SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(java.util.Date())
        //The sensor's own microsecond clock is always the first field: it lines the sensors up
        //and the download checks every record against it
        fun ordered(list: List<Slot>) = listOf(Channels.TIMESTAMP) + list.filter { it.cmd != 94 }
        units = refs.map { SensorUnit(it).apply { this.slots = ordered(slotsFor(it)); intervalUs = Math.round(1e6 / hz) } }
        syncRef = nowUs()
        ev.status("Starting ${units.size} sensor(s)")
        parallel(units) { u ->
            connect(u)
            prepare(u, hz)
            //Every sensor's clock is set to its elapsed time against one reference instant
            call(u) { it.writeSettings(listOf("timestamp" to (nowUs() - syncRef).toString())) }
            begin(u)
            if (!keepConnected) disconnect(u)
            u.state = "recording"; ev.unitChanged(u)
        }
        val failed = units.filter { !it.started }
        for (u in failed) {
            ev.warning("${u.name} could not be started (${u.error}). It is left out of this recording; the others are recording.")
            if (u.link != null) { try { restore(u) } catch (_: Exception) {} ; disconnect(u) }
        }
        units = units.filter { it.started }
        if (units.isEmpty()) { ev.warning("No sensor could be started."); return false }
        ev.info("Recording on ${units.size} sensor(s). The data is stored on each sensor while you record " +
                "and is downloaded and written to CSV when you press Stop." +
                if (!keepConnected) " Sensors are released while recording (more than $cap) and reconnected at Stop." else "")
        return true
    }

    private fun prepare(u: SensorUnit, hz: Double) {
        u.state = "setting up"; ev.unitChanged(u)
        if (u.originalHeader == null) u.originalHeader = call(u) { it.init() }
        if (u.originalLog == null) u.originalLog = call(u) { it.readSettings(*LOG_KEYS.toTypedArray()) }
        val slotText = Slot.listText(u.slots)
        val (err, _) = call(u) {
            it.writeSettings(listOf("log_slots" to slotText, "log_hz" to hz.toString(), "log_data_mode" to "2",
                "log_header_enabled" to "0", "log_file_mode" to "1", "log_folder_mode" to "1",
                "log_start_event" to "2", "log_stop_event" to "2", "log_immediate_output" to "0"))
        }
        if (err != 0) throw CommandFailedException("${u.name} rejected the recording settings (error $err)")
        u.recordSize = u.slots.sumOf { Tss3.formatSize(Tss3.OUT_FORMATS[it.cmd] ?: throw IllegalArgumentException("channel ${it.cmd} cannot be recorded")) }
        u.labels = u.slots.flatMap { slot ->
            val fields = Tss3.OUT_FORMATS[slot.cmd]!!.length
            val label = try { call(u) { it.streamingLabel(slot.cmd) } } catch (e: Exception) { if (linkError(e, u)) throw e; "" }
            val parts = label.ifBlank { Tss3.DEFAULT_LABELS[slot.cmd] ?: "" }.split(',').filter { it.isNotBlank() }
            //One CSV column per value: fall back to numbered names if the sensor's label does not match
            if (parts.size == fields) parts else (1..fields).map { i -> "c${slot.cmd}" + (slot.param?.let { "_$it" } ?: "") + if (fields > 1) "_$i" else "" }
        }
        u.foldersBefore = call(u) { dataFolders(it) }
        u.battery = try { call(u) { it.batteryPercent() } } catch (e: Exception) { if (linkError(e, u)) throw e; null }
        u.ready = true
    }

    private fun dataFolders(s: Tss3Sensor): Set<String> = try {
        s.listDirectory("/DATA").filter { it.isDir }.map { it.name }.toSet()
    } catch (e: CommandFailedException) { emptySet() }   //no /DATA yet

    private fun begin(u: SensorUnit) {
        var sent = false
        call(u) {
            //If an earlier try's reply was late or the link dropped after sending, the sensor may
            //already be recording: never start a second recording.
            if (sent && it.loggingStatus() != 0) return@call
            sent = true
            it.startLogging()
        }
        u.recording = true
        val status = call(u) { it.loggingStatus() }
        if (status == 0) throw CommandFailedException("${u.name} did not start recording (status $status)")
        u.started = true
    }

    //-------------------------------------------------------------------- stop + download
    /**
     * Stop one sensor's recording. A repeated stop (after a lost reply or a dropped link) is
     * refused by a sensor that has already stopped: that counts as stopped, not as a failure.
     */
    private fun halt(u: SensorUnit) {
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
                    if (u.link == null) connect(u)
                    if (u.sensor?.header?.usable != true) call(u) { it.init() }
                    halt(u)
                } catch (e: Exception) {
                    ev.info("${u.name}: stop will be retried before its download (${e.message})")
                } finally {
                    if (!keepConnected) disconnect(u)
                }
            }
        }
        ev.info("Recording stopped. Downloading the recordings from ${units.size} sensor(s). Every chunk is checked " +
                "and re-read if it arrives damaged. The CSV files are written when all are done.")
        parallel(units) { u -> download(u) }
        ev.status("Writing the files")
        val ok = write(writer)
        ev.info("Session finished in ${(System.currentTimeMillis() - stoppedAt) / 1000}s.")
        return ok
    }

    private fun download(u: SensorUnit) {
        val t0 = System.currentTimeMillis()
        try {
            if (u.link == null) connect(u)
            if (u.sensor?.header?.usable != true) call(u) { it.init() }
            u.state = "downloading"; ev.unitChanged(u)
            if (u.recording) halt(u)
            val newFolders = (call(u) { dataFolders(it) } - u.foldersBefore).sorted()
            if (newFolders.isEmpty()) throw DownloadError("no new recording was found on the sensor")
            u.sourceFolder = newFolders.last()
            val files = call(u) { s -> s.listDirectory("/DATA/${u.sourceFolder}") }
                .filter { !it.isDir && DATA_FILE.matches(it.name) }
                .sortedBy { DATA_FILE.find(it.name)!!.groupValues[1].toInt() }
            if (files.isEmpty()) throw DownloadError("/DATA/${u.sourceFolder} holds no data file")
            u.total = files.sumOf { it.size }
            val out = java.io.ByteArrayOutputStream()
            val stats = DownloadStats()
            for (f in files) {
                val base = out.size().toLong()
                val bytes = Download.file(u.sensor!!, "/DATA/${u.sourceFolder}/${f.name}", u.recordSize, u.intervalUs,
                    progress = { done, _ -> u.downloaded = base + done; ev.unitChanged(u) },
                    log = { ev.info("${u.name}: $it") },
                    recover = { e -> recover(u, e) }, stats = stats)
                out.write(bytes)
            }
            u.data = out.toByteArray()
            u.first = 0; u.last = u.count - 1
            val secs = (System.currentTimeMillis() - t0) / 1000.0
            ev.info(String.format(Locale.US, "%s: downloaded %d kB in %.1fs (%.1f kB/s), %d requests, %s%s",
                u.name, u.data.size / 1024, secs, u.data.size / 1024.0 / maxOf(secs, 0.001), stats.requests,
                if (stats.retried > 0) "${stats.retried} re-read" else "none needed re-reading",
                if (u.reconnects > 0) ", link re-established ${u.reconnects} time(s)" else ""))
            u.state = "downloaded"; ev.unitChanged(u)
        } catch (e: Exception) {
            u.error = e.message ?: e.javaClass.simpleName
            u.state = "failed"; ev.unitChanged(u)
            ev.warning("${u.name}: download failed (${u.error}). The recording is still on the sensor" +
                       (u.sourceFolder?.let { " in /DATA/$it" } ?: "") + ".")
        } finally {
            try { if (u.link != null) restore(u) } catch (_: Exception) {}
            disconnect(u)
        }
    }

    /** Put the sensor's own log settings and reply header back as they were. Nothing is saved to flash. */
    private fun restore(u: SensorUnit) {
        u.originalLog?.let { orig ->
            val pairs = LOG_KEYS.mapNotNull { k -> orig[k]?.takeIf { it != "<KEY_ERROR>" }?.let { k to it } }
            if (pairs.isNotEmpty()) call(u) { it.writeSettings(pairs) }
        }
        u.originalHeader?.let { h -> if (h != Tss3.APP_HEADER) call(u) { it.writeSettings(listOf("header" to h.toString())) } }
    }

    //-------------------------------------------------------------------- window + CSV
    /** Cut every file to the stretch all sensors recorded, line up the ends, even the row counts. */
    fun align(list: List<SensorUnit>): Pair<Long, Long>? {
        val usable = list.filter { it.count > 0 }
        if (usable.isEmpty()) return null
        val firsts = usable.map { it.ts(0) }.sorted()
        val median = firsts[firsts.size / 2]
        val unsynced = usable.filter { Math.abs(it.ts(0) - median) > 60_000_000L }
        for (u in unsynced) ev.warning("${u.name}: its clock does not match the other sensors, so its file is written as recorded.")
        val synced = usable - unsynced.toSet()
        if (synced.isEmpty()) return null
        val ends = synced.map { it.ts(it.count - 1) }.sorted()
        val typical = ends[ends.size / 2]
        //A sensor is healthy if it recorded up to (about) the moment the app stopped it. Sensors are
        //stopped one after another, seconds apart, so comparing with the other sensors' ends would
        //flag the first-stopped ones; without a stop time, fall back to the typical end.
        fun recordedToTheEnd(u: SensorUnit): Boolean {
            val last = u.ts(u.count - 1)
            return if (u.stoppedAtUs > 0) u.stoppedAtUs - last <= END_TOLERANCE_US + 1_000_000L
                   else typical - last <= END_TOLERANCE_US
        }
        val healthy = synced.filter { recordedToTheEnd(it) }
        val start = synced.maxOf { it.ts(0) }
        var end = healthy.minOf { it.ts(it.count - 1) }
        fun window(u: SensorUnit, s: Long, e: Long) {
            var a = 0; while (a < u.count && u.ts(a) < s) a++
            var b = u.count - 1; while (b >= a && u.ts(b) > e) b--
            u.first = a; u.last = b
        }
        for (u in synced) {
            if (u !in healthy) {
                val early = (if (u.stoppedAtUs > 0) u.stoppedAtUs else typical) - u.ts(u.count - 1)
                ev.warning(String.format(Locale.US, "%s: its recording ended %.1fs before it was stopped (the sensor may have " +
                    "switched off). Kept as recorded; the other files were not shortened.", u.name, early / 1e6))
            }
            window(u, start, if (u in healthy) end else u.ts(u.count - 1))
        }
        if (healthy.size >= 2) {
            end = healthy.minOf { it.ts(it.last) }
            for (u in healthy) window(u, start, end)
            val shortest = healthy.minOf { it.last - it.first + 1 }
            if (healthy.maxOf { it.last - it.first + 1 } - shortest <= ROW_EVEN_MAX_DIFF)
                for (u in healthy) u.last = u.first + shortest - 1
        }
        for (u in synced) u.windowStart = start
        for (u in unsynced) { u.first = 0; u.last = u.count - 1; u.windowStart = u.ts(0) }
        return start to end
    }

    fun rows(u: SensorUnit, windowStart: Long): Sequence<String> = sequence {
        val formats = u.slots.map { Tss3.OUT_FORMATS[it.cmd]!! }
        val bb = java.nio.ByteBuffer.wrap(u.data).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        val sb = StringBuilder(160)
        for (i in u.first..u.last) {
            sb.setLength(0)
            var off = i * u.recordSize
            val rel = bb.getLong(off) - windowStart
            sb.append(String.format(Locale.US, "%.8f", rel / 1e6)).append(',').append(rel)
            off += 8
            for (f in formats.drop(1)) for (c in f) {
                sb.append(',')
                when (c) {
                    'f' -> { sb.append(String.format(Locale.US, "%.6f", bb.getFloat(off))); off += 4 }
                    'd' -> { sb.append(String.format(Locale.US, "%.8f", bb.getDouble(off))); off += 8 }
                    'b' -> { sb.append(bb.get(off).toInt() and 0xFF); off += 1 }
                    'i' -> { sb.append(bb.get(off).toInt()); off += 1 }
                    'B' -> { sb.append(bb.getShort(off).toInt() and 0xFFFF); off += 2 }
                    'I' -> { sb.append(bb.getShort(off).toInt()); off += 2 }
                    'u' -> { sb.append(bb.getInt(off).toLong() and 0xFFFFFFFFL); off += 4 }
                    'l' -> { sb.append(bb.getInt(off)); off += 4 }
                    'U', 'L' -> { sb.append(bb.getLong(off)); off += 8 }
                }
            }
            yield(sb.toString())
        }
    }

    private fun write(writer: SessionWriter): Boolean {
        val usable = units.filter { it.count > 0 }
        if (usable.isEmpty()) { ev.warning("Nothing was downloaded, so no files were written."); return false }
        val (start, end) = align(units) ?: return false
        writer.begin(sessionName)
        for (u in usable) {
            val where = writer.csv(u.name, (listOf("Time (s)") + u.labels).joinToString(","), rows(u, u.windowStart))
            u.state = "saved"; ev.unitChanged(u)
            if (where.isNotEmpty()) ev.info("${u.name}: ${u.last - u.first + 1} rows -> $where")
        }
        val counts = usable.map { it.last - it.first + 1 }.toSet()
        val rowsText = if (counts.size == 1) "${counts.first()} rows each" else usable.joinToString { "${it.name} ${it.last - it.first + 1} rows" }
        ev.info(String.format(Locale.US, "Wrote %d file(s) covering %.2fs on the shared clock: %s", usable.size, (end - start) / 1e6, rowsText))
        return true
    }
}
