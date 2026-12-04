package triple.recorder.ring

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.SharedPreferences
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
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/**
 * The COLMI ring(s) in Quadruple Recorder: Modal Ring's Core, minus its own session, folder and timer
 * (the Hub owns those now).
 *
 * Connect: a [RingKeeper] per chosen ring holds its link between recordings (a ring that loses its
 * link stops advertising until it touches its charger, so the app never lets it go by itself).
 * Record: each keeper hands its open link to a [RingSession], which starts the stream at once.
 * Stop: the session hands the link back and the keeper holds it again until Disconnect.
 *
 * Choosing: rings are chosen when found, except a ring first found while the rings are already
 * held (a later scan): that one waits until the user taps it in, so nothing joins a recording
 * unasked. While connected, every chosen ring is held and a ring left out is let go.
 *
 * The ring's own heart-rate log is paused for a recording (its measurements cost samples at 100 Hz)
 * and put back when the keeper holds the ring again. The setting to put back is kept in
 * SharedPreferences "hr_restore" until it is back, so an app killed mid-recording restores it at
 * the next Connect.
 */
class RingEngine internal constructor(
    private val events: EngineEvents,
    private val deps: Deps,
) : DeviceEngine {

    constructor(ctx: Context, events: EngineEvents) : this(events, Deps.android(ctx.applicationContext ?: ctx))

    /** What the engine needs from Android. The tests give fakes. */
    internal class Deps(
        /** Called once, on first use. */
        val factory: () -> TransportFactory,
        /** The session clock (SystemClock.elapsedRealtimeNanos on the phone, the same as the packet times). */
        val clock: () -> Long,
        /** SharedPreferences "hr_restore": ring address -> heart-rate log setting to put back (hex). */
        val prefs: () -> SharedPreferences?,
        val settings: () -> RingSettings,
        /** Rings paired with this phone. */
        val bonded: () -> List<RingRef>,
        val timing: (RingSettings) -> Timing = { it.timing() },
    ) {
        companion object {
            fun android(ctx: Context) = Deps(
                factory = { BleFactory(ctx) },
                clock = { SystemClock.elapsedRealtimeNanos() },
                prefs = { ctx.getSharedPreferences(HR_PREFS, Context.MODE_PRIVATE) },
                settings = { RingSettings.load(ctx) },
                bonded = { pairedRings(ctx) },
            )

            /**
             * A ring paired by the QRing app is kept connected by Android and never advertises, so a
             * scan cannot see it. It is listed from the paired devices and connected by address.
             */
            @SuppressLint("MissingPermission")
            private fun pairedRings(ctx: Context): List<RingRef> = try {
                ctx.getSystemService(BluetoothManager::class.java)?.adapter?.bondedDevices.orEmpty().mapNotNull { d ->
                    val n = d.name
                    if (Protocol.looksLikeRing(n)) RingRef(d.address, n) else null
                }
            } catch (_: Exception) { emptyList() }      //no Bluetooth permission yet, adapter off
        }
    }

    override val kind = Kind.RING

    //------------------------------------------------------------------ state
    private class Found(val address: String, val name: String, @Volatile var rssi: Int?,
                        @Volatile var paired: Boolean, @Volatile var chosen: Boolean)

    /** One ring of a recording: what start() prepared for it. */
    private class Planned(val ref: RingRef, val keeper: RingKeeper, val folder: String, val files: RingFiles)

    /** One recording, from start() to the end of finish(). */
    private class Run(val sc: SessionContext, val rings: List<Planned>, val settings: RingSettings, val timing: Timing) {
        val sessions = CopyOnWriteArrayList<RingSession>()
        /** Guards adding a session against Stop: a session started after Stop would never stop. */
        val startLock = Any()
        @Volatile var stopping = false
        @Volatile var starter: Thread? = null
        val hrPaused: MutableSet<String> = Collections.synchronizedSet(HashSet())
    }

    private val factory: TransportFactory by lazy { deps.factory() }
    /** Found rings in the order found, guarded by itself. */
    private val found = LinkedHashMap<String, Found>()
    /** Rings held connected (between Connect and Disconnect). */
    private val keepers = CopyOnWriteArrayList<RingKeeper>()
    /** Android fails parallel direct connects (status 133): keepers and sessions take turns. */
    private val connectLock = triple.recorder.Radio.connectLock
    /** Serialises connect / disconnect / choose / start, so keepers never change under a starting recording. */
    private val holdLock = Any()
    /** Connect was pressed and Disconnect not since: chosen rings are held. */
    @Volatile private var wantHold = false
    @Volatile private var current: Run? = null
    @Volatile private var showId: String? = null
    @Volatile private var liveCache: RingLive? = null
    /** Rings whose keeper still has a heart-rate log setting to put back (its prefs entry goes when it is back). */
    private val pendingHr: MutableSet<String> = Collections.synchronizedSet(HashSet())

    private fun foundList(): List<Found> = synchronized(found) { found.values.toList() }
    private fun chosenRings(): List<Found> = foundList().filter { it.chosen }
    private fun keeperOf(address: String): RingKeeper? = keepers.firstOrNull { it.ref.address == address }

    override val active: Boolean get() = foundList().any { it.chosen }
    override val connected: Boolean get() = keepers.isNotEmpty()

    //------------------------------------------------------------------ events from keepers and sessions
    private val seenState = ConcurrentHashMap<String, String>()
    private val lastChangedNanos = AtomicLong(0L)

    private val ringEvents = object : SessionEvents, KeeperEvents {
        override fun info(text: String) = events.info(text)
        override fun warning(text: String) = events.warning(text)

        //called for every sample (100 a second): pass state changes at once, the counters 4 times a second
        override fun ringChanged(s: RingSession) {
            val state = s.state
            val before = seenState.put(s.ref.address, state)
            val now = System.nanoTime()
            if (before != state || now - lastChangedNanos.get() >= 250_000_000L) {
                lastChangedNanos.set(now)
                events.changed()
            }
        }

        override fun liftNeeded(s: RingSession) =
            alert("${s.ref.name} is charging and will not stream. Lift it off the charger now.")

        override fun ringSilent(s: RingSession) =
            alert("${s.ref.name} cannot be reached. After a lost link the ring stops advertising until it touches " +
                  "its charger: put it on the charger for a few seconds. The app reconnects automatically. Then lift the ring off the charger.")

        override fun keeperChanged(k: RingKeeper) {
            if (k.hrRestore == null && pendingHr.remove(k.ref.address)) forgetPending(k.ref.address)
            events.changed()
        }

        override fun keeperSilent(k: RingKeeper) =
            alert("${k.ref.name} cannot be reached. After a lost link the ring stops advertising until it touches " +
                  "its charger: put it on the charger for a moment. The app reconnects automatically.")
    }

    private fun alert(text: String) {
        val on = try { deps.settings().alerts } catch (_: Exception) { true }
        if (on) events.alert(text) else events.warning(text)
    }

    //------------------------------------------------------------------ heart-rate log to put back
    private fun prefs(): SharedPreferences? = try { deps.prefs() } catch (_: Exception) { null }

    private fun pendingRestore(address: String): ByteArray? = try {
        prefs()?.getString(address, null)?.let { Protocol.unhex(it) }?.takeIf { it.size == 2 }
    } catch (_: Exception) { null }

    /** commit, not apply: it must be on disk before the ring's log is left paused. Never on the main thread. */
    private fun savePending(address: String, hr: ByteArray) {
        try { prefs()?.edit()?.putString(address, Protocol.hex(hr))?.commit() } catch (_: Exception) {}
    }

    private fun forgetPending(address: String) {
        try { prefs()?.edit()?.remove(address)?.apply() } catch (_: Exception) {}
    }

    //------------------------------------------------------------------ scan / choose
    /** Adds a ring not known yet (true) or refreshes one already known (false). */
    private fun remember(address: String, name: String, rssi: Int?, paired: Boolean): Boolean {
        val added = synchronized(found) {
            val f = found[address]
            if (f != null) {
                if (rssi != null) f.rssi = rssi
                if (paired) f.paired = true
                false
            } else {
                found[address] = Found(address, name, rssi, paired, chosen = !wantHold)
                true
            }
        }
        if (added && wantHold) events.info("$name found. Tap it to include it in the recordings.")
        return added
    }

    override fun offer(address: String, name: String, rssi: Int): Boolean {
        if (!Protocol.looksLikeRing(name)) return false
        remember(address, name, rssi, paired = false)
        return true
    }

    override fun scanStarted() {
        if (addPaired() > 0) events.changed()
    }

    private fun addPaired(): Int {
        val list = try { deps.bonded() } catch (_: Exception) { emptyList() }
        var n = 0
        for (r in list) if (remember(r.address, r.name, null, paired = true)) {
            n++
            events.info("${r.name} is paired with this phone, so it is listed without a scan.")
        }
        return n
    }

    override fun choose(id: String, chosen: Boolean) {
        val f = synchronized(found) { found[id] } ?: return
        if (f.chosen == chosen) return
        f.chosen = chosen
        reconcile()
        events.changed()
    }

    //------------------------------------------------------------------ connect
    override fun connect() {
        synchronized(holdLock) {
            if (current != null) return
            //Connect without a scan: the rings paired with this phone (listed before wantHold, so they are chosen)
            if (foundList().isEmpty()) addPaired()
            wantHold = true
            val fresh = holdChosen()
            if (fresh.isNotEmpty())
                events.info("Connecting ${fresh.joinToString { it.name }}. The app keeps the ring connected so Record starts at once.")
        }
        events.changed()
    }

    /** A keeper for every chosen ring that has none. Call with holdLock held. */
    private fun holdChosen(): List<RingRef> {
        val fresh = ArrayList<RingRef>()
        val timing = try { deps.timing(deps.settings()) } catch (_: Exception) { Timing() }
        for (f in chosenRings()) {
            if (keeperOf(f.address) != null) continue
            try {
                val ref = RingRef(f.address, f.name)
                val k = RingKeeper(ref, factory, ringEvents, connectLock, timing)
                //a heart-rate log paused by a recording that never reached Stop (app killed) is put back now
                pendingRestore(f.address)?.let { k.hrRestore = it; pendingHr.add(f.address) }
                keepers.add(k)
                k.start()
                fresh.add(ref)
            } catch (e: Exception) {
                events.warning("${f.name}: could not start holding the link (${e.message ?: e.javaClass.simpleName}).")
            }
        }
        return fresh
    }

    /** Between recordings: while connected hold every chosen ring, and let a ring left out go. */
    private fun reconcile() {
        val out: List<RingKeeper>
        synchronized(holdLock) {
            if (current != null) return
            if (wantHold) holdChosen()
            out = keepers.filter { k -> synchronized(found) { found[k.ref.address]?.chosen } != true }
            keepers.removeAll(out.toSet())
        }
        if (out.isNotEmpty()) thread(name = "ring-let-go") {
            for (k in out) try { k.release() } catch (_: Exception) {}
            events.info("Released ${out.joinToString { it.ref.name }} (left out of the recordings).")
            events.changed()
        }
    }

    override fun disconnect() {
        val list: List<RingKeeper>
        synchronized(holdLock) {
            if (current != null) return
            wantHold = false
            list = keepers.toList()
            keepers.clear()
        }
        if (list.isEmpty()) return
        //release joins each keeper's thread: not on the caller's (main) thread
        thread(name = "ring-disconnect") {
            for (k in list) try { k.release() } catch (_: Exception) {}
            events.info("Disconnected ${list.joinToString { it.ref.name }}.")
            events.changed()
        }
        events.changed()
    }

    override fun notReadyReason(): String? {
        val r = current
        if (r != null) return if (r.stopping) "The last recording is still being saved." else "A recording is running."
        val chosen = chosenRings()
        if (chosen.isEmpty()) return "No ring is chosen."
        for (f in chosen) {
            val k = keeperOf(f.address) ?: return "${f.name} is not connected. Press Connect."
            k.notReadyReason()?.let { return it }
        }
        return null
    }

    //------------------------------------------------------------------ record
    /**
     * Checks every chosen ring now (a ring just put on its charger is refused here, Record never waits
     * for a lift), opens the files, and leaves the rest to a thread: pausing the heart-rate log takes
     * a few Bluetooth round trips per ring.
     */
    override fun start(s: SessionContext): String? {
        synchronized(holdLock) {
            notReadyReason()?.let { return it }
            val keeps = chosenRings().map { f -> keeperOf(f.address) ?: return "${f.name} is not connected. Press Connect." }
            for (k in keeps) if (!k.confirmReady()) return k.notReadyReason() ?: "${k.ref.name} did not answer. Press Record again."
            val st = try { deps.settings() } catch (_: Exception) { RingSettings() }
            val timing = try { deps.timing(st) } catch (_: Exception) { Timing() }
            val planned = ArrayList<Planned>()
            try {
                val dir = s.folder(Kind.RING)
                for (k in keeps) {
                    val name = folderName(k.ref)
                    planned.add(Planned(k.ref, k, name, RingFiles(File(dir, name), s.t0Nanos, s.wallMsAtT0, st.saveOptical, st.savePackets)))
                }
            } catch (e: Exception) {
                for (p in planned) try { p.files.close() } catch (_: Exception) {}
                return "could not open the ring files (${e.message ?: e.javaClass.simpleName})"
            }
            val r = Run(s, planned, st, timing)
            seenState.clear()
            liveCache = null
            current = r
            events.info("Ring: ${planned.size} ring(s) at ${RingSettings.fmt(st.rateHz)} Hz" +
                        (if (st.pauseHr) ", the ring's heart-rate log paused until Stop." else "."))
            r.starter = thread(name = "ring-start") { startSessions(r) }
        }
        events.changed()
        return null
    }

    private fun startSessions(r: Run) {
        for (p in r.rings) {
            if (r.stopping) break
            startOne(r, p)
        }
        events.changed()
    }

    private fun startOne(r: Run, p: Planned) {
        val k = p.keeper
        var hr: ByteArray? = null
        var handed = false
        var held: Relay? = null
        var started = false
        try {
            //the ring's own heart-rate measurements cost samples at 100 Hz: pause its log until Stop
            if (r.settings.pauseHr) hr = try { k.pauseHeartRateLog() } catch (_: Exception) { null }
            //on disk before the hand-over: if the app dies from here on, the next Connect puts the log back
            if (hr != null) savePending(p.ref.address, hr)
            held = k.handOver()
            handed = true
            val session = RingSession(p.ref, HandoverFactory(factory, held), p.files, ringEvents, connectLock,
                deps.clock, r.timing, r.settings.layoutOverride(), r.settings.countsPerG.takeIf { it > 0 },
                r.settings.rateHz, keepLink = { t -> k.start(t as? Relay) })
            synchronized(r.startLock) {
                if (r.stopping) return                 //Stop came first: the finally gives the link back
                r.sessions.add(session)
                if (hr != null) r.hrPaused.add(p.ref.address)
                session.start()
                started = true
            }
        } catch (e: Exception) {
            events.warning("${p.ref.name}: could not start recording (${e.javaClass.simpleName} ${e.message}).")
        } finally {
            //only after the hand-over: a keeper still holding the ring puts the log back at once (which is
            //also right when this ring does not record after all)
            if (hr != null) { k.hrRestore = hr; pendingHr.add(p.ref.address) }
            if (handed && !started) try { k.start(held) } catch (_: Exception) {}
        }
    }

    override val allRecording: Boolean
        get() {
            val r = current ?: return false
            return r.sessions.size == r.rings.size && r.sessions.all { it.samples > 0 }
        }

    override val dataSeconds: Double
        get() {
            val r = current ?: return 0.0
            if (r.sessions.size < r.rings.size || r.sessions.isEmpty()) return 0.0
            return r.sessions.minOf { it.dataSeconds }
        }

    override fun requestStop() {
        val r = current ?: return
        synchronized(r.startLock) {
            r.stopping = true
            for (s in r.sessions) s.requestStop()
        }
        events.changed()
    }

    //------------------------------------------------------------------ finish
    private class RingResult(val lossless: Boolean?, val summary: String, val details: String, val ok: Boolean,
                             val source: SyncSource? = null)

    override fun finish(s: SessionContext, progress: (String) -> Unit): EngineReport {
        val r = current ?: return EngineReport(Kind.RING, false, null, "no ring recording", "No ring recording was running.")
        try {
            requestStop()
            progress("stopping the stream")
            r.starter?.join(20_000)
            for (x in r.sessions) x.requestStop()
            for (x in r.sessions) x.join(10_000)
            //each session gave its open link back to its keeper. A ring whose link was down reconnects now
            for (k in keepers) try { k.start() } catch (_: Exception) {}
            val results = r.rings.map { p ->
                progress("writing ${p.ref.name}")
                try {
                    finishRing(r, p, r.sessions.firstOrNull { it.ref.address == p.ref.address })
                } catch (e: Exception) {
                    events.warning("${p.ref.name}: finishing failed (${e.javaClass.simpleName} ${e.message}).")
                    RingResult(null, "${p.ref.name}: finishing failed", "${p.ref.name}: finishing failed: ${e.message}", false)
                }
            }
            val lossless = when {
                results.any { it.lossless == false } -> false
                results.any { it.lossless == null } -> null
                else -> true
            }
            val st = r.settings
            val details = buildString {
                appendLine("settings: requested rate ${RingSettings.fmt(st.rateHz)} Hz · heart-rate log paused while recording: " +
                           "${yes(st.pauseHr)} · optical.csv: ${yes(st.saveOptical)} · packets.csv: ${yes(st.savePackets)} · " +
                           "decoding: ${st.layout}" + (if (st.countsPerG > 0) ", ${RingSettings.fmt(st.countsPerG)} counts/g" else "") +
                           " · watchdog ${RingSettings.fmt(st.watchdogS)} s")
                for (x in results) appendLine(x.details.trimEnd())
            }
            return EngineReport(Kind.RING, results.all { it.ok }, lossless, results.joinToString(". ") { it.summary }, details,
                results.mapNotNull { it.source })
        } finally {
            current = null
            liveCache = null
            reconcile()
            events.changed()
        }
    }

    private fun finishRing(r: Run, p: Planned, s: RingSession?): RingResult {
        try { p.files.close() } catch (_: Exception) {}
        val where = "raw/ring/${p.folder}/"
        if (s == null) {
            val text = "${p.ref.name}: not recorded (Stop came before its stream started)."
            try { p.files.info("Quadruple Recorder: COLMI ring\nring: ${p.ref.name}\naddress: ${p.ref.address}\nsession: ${r.sc.name}\n$text\n") } catch (_: Exception) {}
            return RingResult(false, "${p.ref.name}: not started", "${p.ref.name} (${p.ref.address}) -> $where\n  $text", true)
        }
        events.info(s.summary())
        val accel = File(p.files.dir, "accel.csv")
        val delay = DoubleArray(1)
        val segs: List<RingFiles.Segment>? = try {
            Retime.run(accel, r.sc.wallMsAtT0, s.streamHz, delay)
        } catch (e: Throwable) {          //also an OutOfMemoryError: the rows keep their arrival-based times
            events.warning("${p.ref.name}: could not re-time samples: ${e.message ?: e.javaClass.simpleName}")
            null
        }
        if (!segs.isNullOrEmpty()) events.info("${p.ref.name}: ${segs.size} segment(s), rates " +
            segs.joinToString { String.format(Locale.US, "%.2f", it.rateHz) } + " Hz.")
        val v = verdict(s.samples, s.batchStream, s.missed, s.drops, segs?.size, s.wakeDropped, firstSeq(accel), delay[0])
        val span = (s.lastSampleNanos - s.firstSampleNanos) / 1e9
        val rate = segs?.maxByOrNull { it.samples }?.rateHz ?: if (s.samples > 1 && span > 0) (s.samples - 1) / span else 0.0
        val summary = String.format(Locale.US, "%s: %d samples · %.2f Hz · %d missed", p.ref.name, s.samples, rate, s.missed) +
            (if (v.leftAtStart > 0) " · ${v.leftAtStart} left out at start" else "") +
            (if (v.leftLater > 0) " · ${v.leftLater} left out later" else "") +
            (if (s.drops > 0) " · ${s.drops} drop(s)" else "") +
            (if (delay[0] > QUEUE_S) String.format(Locale.US, " · queue overflowed (delay %.1f s)", delay[0]) else "") +
            (if ((segs?.size ?: 0) > 1) " · ${segs?.size} segments" else "") +
            (if (!s.batchStream && s.samples > 0) " · stock firmware" else "")
        val paused = p.ref.address in r.hrPaused
        try { p.files.info(infoText(r, s, segs, v)) }
        catch (e: Exception) { events.warning("${p.ref.name}: could not write info.txt: ${e.message}") }
        val details = buildString {
            appendLine("${p.ref.name} (${p.ref.address}) -> $where")
            appendLine("  ${s.summary()}")
            appendLine("  verdict: ${verdictText(v)}")
            for ((k, g) in segs.orEmpty().withIndex()) appendLine(String.format(Locale.US,
                "  segment %d: %.1f - %.1f s, %d samples, %.3f Hz %s", k + 1, g.startS, g.endS, g.samples, g.rateHz,
                if (g.fitted) "(measured)" else "(too short to measure: nominal)"))
            if (paused) appendLine("  ring heart-rate log: paused during the recording, restored once the ring's link is held again")
        }
        //the accelerometer in g goes onto the common grid (one file per ring: ring.csv, or ring_<folder>.csv for
        //several: the folder name carries the address digits, rings of one model advertise the same name)
        val source = if (accel.exists() && s.samples > 1) SyncSource(Kind.RING,
            if (r.rings.size == 1) "ring" else "ring_" + p.folder, accel, "t_s",
            listOf(ColSpec("x_g", ColMode.SIGNAL, accel = true), ColSpec("y_g", ColMode.SIGNAL, accel = true),
                   ColSpec("z_g", ColMode.SIGNAL, accel = true), ColSpec("mag_g", ColMode.SIGNAL))) else null
        return RingResult(v.lossless, summary, details, accel.exists(), source)
    }

    private fun infoText(r: Run, s: RingSession, segs: List<RingFiles.Segment>?, v: Verdict): String = buildString {
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS Z", Locale.US)
        appendLine("Quadruple Recorder: COLMI ring recording")
        appendLine("ring: ${s.ref.name}")
        appendLine("address: ${s.ref.address}")
        appendLine("firmware: ${s.firmware ?: "unknown (never connected)"}")
        appendLine("hardware: ${s.hardware ?: "unknown"}")
        appendLine("accelerometer packing: ${s.layout.label}, ${s.countsPerG} counts per g")
        appendLine("session: ${r.sc.name}")
        appendLine("session start (t = 0): ${fmt.format(Date(r.sc.wallMsAtT0))} (phone clock)")
        appendLine("  t = 0 is the start of the recording (Record, or the end of its countdown). Every device of the session counts from it, on the")
        appendLine("  phone's elapsed-time clock (SystemClock.elapsedRealtimeNanos), so all files are aligned in time.")
        appendLine("requested rate: ${RingSettings.fmt(r.settings.rateHz)} Hz" +
                   (if (Protocol.rateSelectable(s.firmware)) "" else " (this firmware ignores it and keeps its own rate)"))
        appendLine("result: ${s.summary()}")
        appendLine("verdict: ${verdictText(v)}")
        appendLine("battery at last reply: ${s.battery} %")
        if (s.ref.address in r.hrPaused) appendLine("ring heart-rate log: paused during this recording (its measurements cause lost samples), restored at Stop")
        appendLine()
        appendLine("stream: " + if (s.batchStream) String.format(Locale.US,
                "every buffered sample (patched firmware), nominal %s Hz, %d missed, %d samples left out (%s)",
                RingSettings.fmt(s.streamHz), s.missed, s.wakeDropped,
                if (s.selfMarking) "chip setup changed by the ring" else "wake-mode bursts") else "1 sample per second (stock firmware)")
        if (s.selfMarking) appendLine("  (left out: occasionally the ring's own firmware changes the chip setup. The ring marks those\n" +
                "  packets, and the app discards them together with 3 settling samples. They are kept only in\n" +
                "  packets.csv. Samples left out at the very start, before the first kept sample, are not a loss:\n" +
                "  the chip was still in the ring's own setup when the stream began)")
        else if (s.batchStream) appendLine("  (wake-mode samples: while the ring's firmware pauses the stream, it runs the accelerometer at\n" +
                "  +-2 g and a higher rate. Those samples arrive as one burst afterwards and are kept only in packets.csv)")
        for ((k, g) in segs.orEmpty().withIndex()) appendLine(String.format(Locale.US,
            "  segment %d: %.1f - %.1f s, %d samples, %.3f Hz %s", k + 1, g.startS, g.endS, g.samples, g.rateHz,
            if (g.fitted) "(measured)" else "(too short to measure: nominal)"))
        if (segs == null) appendLine("  (re-timing failed: t_s is the arrival-based time of each sample)")
        appendLine()
        appendLine("accel.csv: one row per accelerometer sample.")
        appendLine("  time_iso, unix_ms = t_s on the phone's wall clock (local time, ms).")
        appendLine("  t_s = sample time in s from t = 0. Patched firmware: evenly spaced within each segment at that")
        appendLine("  segment's measured rate (listed above), fitted to the packet arrival times. Segments break where")
        appendLine("  seq jumps, or at an arrival pause over 1.3 s after which the timeline shifts later by over 0.25 s.")
        appendLine("  Such a pause is also a break when it cannot be judged: fewer than 500 samples follow it before the\n" +
                   "  next seq jump or the end (5 s at 100 Hz, 20 s at 25 Hz), or no timeline can be fitted before or after\n" +
                   "  it. Stock firmware: arrival time.")
        appendLine("  The first samples can have t_s slightly below 0: they were already in the ring's buffer")
        appendLine("  when its first packet was sent.")
        appendLine("  x_g, y_g, z_g = acceleration in g along the accelerometer chip's axes. mag_g = |a| in g.")
        appendLine("  roll_deg, pitch_deg = tilt from gravity in degrees, valid only when still = 1 (|a| within")
        appendLine("  0.1 g of 1 g). The ring has no gyroscope, so yaw is not available.")
        appendLine("  x_counts, y_counts, z_counts = raw chip counts (g = counts / counts per g, above).")
        appendLine("  link = the connection over which the row arrived (1 = the first, and a higher number means the link dropped).")
        appendLine("  seq = sample number (jumps where samples were missed or left out). slot = position in the")
        appendLine("  ring's buffer (-1 on stock firmware). rx_t_s = when the packet arrived, s from t = 0.")
        if (!s.selfMarking) appendLine("  When the ring is still, its firmware may stop the accelerometer, so the file has no rows for that period.")
        appendLine("optical.csv: time_iso, unix_ms, t_s (arrival), kind (ppg | spo2), value, max, min, diff (raw sensor")
        appendLine("  numbers as the ring sends them, no unit), link.")
        appendLine("packets.csv: unix_ms, t_s (arrival), hex (every 16-byte notification from the ring), link. The file is intended for verification.")
    }

    //------------------------------------------------------------------ screen
    override fun statuses(): List<DeviceStatus> {
        val r = current
        val askedHz = try { deps.settings().rateHz } catch (_: Exception) { 100.0 }
        return foundList().map { f ->
            val k = keeperOf(f.address)
            if (r != null && r.rings.any { it.ref.address == f.address })
                recordingStatus(f, k, r.sessions.firstOrNull { it.ref.address == f.address }, r)
            else idleStatus(f, k, askedHz)
        }
    }

    private fun idleStatus(f: Found, k: RingKeeper?, askedHz: Double): DeviceStatus {
        if (k == null) return DeviceStatus(Kind.RING, f.address, f.name, Tone.OFF, "found", rssi = f.rssi,
            detail = if (f.paired) "paired with this phone" else "", chosen = f.chosen)
        val (tone, state) = when (k.state) {
            RingKeeper.State.READY -> Tone.READY to "ready"
            RingKeeper.State.ON_CHARGER -> Tone.WARN to "on charger: lift it"
            RingKeeper.State.CONNECTING -> Tone.BUSY to "connecting"
            RingKeeper.State.UNREACHABLE -> Tone.ERROR to "not reachable: touch it to its charger"
            RingKeeper.State.RECORDING -> Tone.BUSY to "saving"
            RingKeeper.State.RELEASED -> Tone.OFF to "found"
        }
        val detail = listOf(firmwareDetail(k.firmware, askedHz), if (k.hrRestore != null) "heart-rate log to restore" else "")
            .filter { it.isNotEmpty() }.joinToString(" · ")
        return DeviceStatus(Kind.RING, f.address, f.name, tone, state, k.battery, k.charging, k.rssi ?: f.rssi, detail, f.chosen)
    }

    private fun recordingStatus(f: Found, k: RingKeeper?, s: RingSession?, r: Run): DeviceStatus {
        val st = s?.state ?: ""
        val (tone, state) = when {
            s == null -> Tone.BUSY to (if (r.stopping) "saving" else "starting")
            r.stopping || st == "stopped" -> Tone.BUSY to "saving"
            st == "recording" -> if (s.samples > 0) Tone.RECORDING to "recording" else Tone.BUSY to "starting the stream"
            st.startsWith("ON CHARGER") -> Tone.WARN to "on charger: lift it"
            st.startsWith("SILENT") -> Tone.ERROR to "not reachable: touch it to its charger"
            st == "reconnecting" -> Tone.WARN to "reconnecting"
            else -> Tone.BUSY to "starting"
        }
        val detail = if (s == null) "" else String.format(Locale.US, "%d samples · %.1f Hz · %d missed",
            s.samples, if (s.batchStream) s.odrHz else s.rateHz, s.missed) + (if (s.drops > 0) " · ${s.drops} drop(s)" else "")
        return DeviceStatus(Kind.RING, f.address, f.name, tone, state, s?.battery ?: k?.battery, s?.charging ?: k?.charging,
            s?.rssi ?: k?.rssi ?: f.rssi, detail, f.chosen)
    }

    /** The newest samples of one ring for the live chart. */
    private class RingLive(val s: RingSession, private val clock: () -> Long) : LiveSource {
        override val title = "${s.ref.name} · accel"
        override val unit = "g"
        override val channels = listOf("x", "y", "z")
        override fun snapshot(max: Int, out: Array<FloatArray>): Int =
            if (out.size < 3 || max <= 0) 0 else s.live.snapshot(max, out[0], out[1], out[2])
        override val rateHz: Double get() = s.rateHz
        /** The accelerometer's measured rate (the arrival rate swings with Bluetooth bursts). */
        override val sampleHz: Double get() = if (s.samples > 200 && s.odrHz > 0) s.odrHz else s.rateHz
        override val ageMs: Long
            get() {
                val t = s.lastSampleNanos
                return if (t == 0L) Long.MAX_VALUE else maxOf(0L, (clock() - t) / 1_000_000L)
            }
    }

    override fun live(): LiveSource? {
        val r = current ?: return null
        val s = showId?.let { id -> r.sessions.firstOrNull { it.ref.address == id } } ?: r.sessions.firstOrNull() ?: return null
        val c = liveCache
        if (c != null && c.s === s) return c
        return RingLive(s, deps.clock).also { liveCache = it }
    }

    override fun showLive(id: String) { showId = id }

    companion object {
        const val HR_PREFS = "hr_restore"

        /** Each ring's folder inside ring/: its name plus the last 4 digits of its address. */
        fun folderName(r: RingRef): String =
            (r.name + "_" + r.address.replace(":", "").takeLast(4)).replace(Regex("[^A-Za-z0-9_-]"), "_")

        private fun yes(b: Boolean) = if (b) "yes" else "no"
    }
}

//---------------------------------------------------------------------- pure helpers (tested on the PC)

/** "RT12CR2_1.01.13_260929" -> "1.01.13". */
internal fun shortFirmware(fw: String?): String? {
    if (fw.isNullOrBlank()) return null
    return Regex("""\d+\.\d+\.\d+""").find(fw)?.value ?: fw.trim()
}

/** The rate this firmware will stream at when [askedHz] is asked for. Null = stock firmware (about 1 sample/s). */
internal fun expectedHz(fw: String?, askedHz: Double): Double? = when {
    fw == null -> null
    Protocol.rateSelectable(fw) -> askedHz
    fw.contains("_1.00.95_") || fw.contains("_1.00.97_") -> Protocol.STAGE_B_HZ
    fw.contains("_1.00.91_") || fw.contains("_1.00.93_") -> Protocol.ODR_HZ
    else -> null
}

/** "fw 1.01.13 · 100 Hz" for the device card. Empty while the firmware is not known yet. */
internal fun firmwareDetail(fw: String?, askedHz: Double): String {
    val short = shortFirmware(fw) ?: return ""
    val hz = expectedHz(fw, askedHz)
    return "fw $short · " + (if (hz != null) "${RingSettings.fmt(hz)} Hz" else "stock firmware, about 1 sample/s")
}

/** Whether one ring's recording kept every sample. */
internal class Verdict(
    /** true = kept every sample, false = lost some, null = cannot tell. */
    val lossless: Boolean?,
    val problems: List<String>,
    /** Left out before the first kept sample (the chip still had the ring's own setup): not a loss. */
    val leftAtStart: Long,
    /** Left out later: each one also splits the recording into segments. */
    val leftLater: Long,
    /** Why it cannot tell, when [lossless] is null. */
    val note: String = "",
)

/**
 * Lossless = some samples, none missed, no link drop, and one segment (no gap inside the recording).
 * Samples left out before the first kept one are reported but are not a loss. [segments] null = the
 * re-timing failed. [firstSeq] = seq of the first row of accel.csv.
 */
/**
 * Seconds of samples the ring can hold back: its send queue (128 packets of 2 samples, 2.56 s at 100 Hz) plus its
 * 82-slot sample buffer (0.82 s) and one tick. A sample later than this behind the timeline means something
 * overflowed. (A full send queue also shows as a jump in seq: 256 samples look like 10 missed.)
 */
internal const val QUEUE_S = 3.6

internal fun verdict(samples: Int, batchStream: Boolean, missed: Long, drops: Int, segments: Int?,
                     wakeDropped: Long, firstSeq: Long?, maxDelayS: Double = 0.0): Verdict {
    val atStart = if (firstSeq != null && firstSeq > 1) minOf(wakeDropped, firstSeq - 1) else 0L
    val later = maxOf(0L, wakeDropped - atStart)
    val problems = ArrayList<String>()
    if (samples == 0) problems.add("no samples")
    if (missed > 0) problems.add("$missed missed")
    if (maxDelayS > QUEUE_S) problems.add(String.format(java.util.Locale.US,
        "samples arrived up to %.1f s late: the ring's send queue (about %.1f s) overflowed while its Bluetooth link was starved", maxDelayS, QUEUE_S))
    if (drops > 0) problems.add("$drops link drop(s)")
    if (segments != null && segments > 1) problems.add("$segments segments (gaps inside the recording)")
    return when {
        problems.isNotEmpty() -> Verdict(false, problems, atStart, later)
        !batchStream -> Verdict(null, problems, atStart, later, "stock firmware sends no sample numbers to check")
        segments == null -> Verdict(null, problems, atStart, later, "the re-timing failed, so gaps were not checked")
        else -> Verdict(true, problems, atStart, later)
    }
}

internal fun verdictText(v: Verdict): String = when (v.lossless) {
    true -> "lossless" + (if (v.leftAtStart > 0) " (${v.leftAtStart} samples left out at the start, while the chip " +
                          "still had the ring's own setup: not a loss)" else "")
    false -> "SAMPLES LOST: " + v.problems.joinToString(", ")
    null -> "not checked: ${v.note}"
}

/** seq of the first sample row of accel.csv, or null. */
internal fun firstSeq(accel: File): Long? = try {
    accel.bufferedReader().use { r ->
        val i = r.readLine()?.split(',')?.indexOf("seq") ?: -1
        var v: Long? = null
        if (i >= 0) while (true) {
            val line = r.readLine() ?: break
            if (line.isBlank()) continue
            v = line.split(',').getOrNull(i)?.toLongOrNull()
            break
        }
        v
    }
} catch (_: Exception) { null }
