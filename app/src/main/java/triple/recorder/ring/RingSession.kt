package triple.recorder.ring

import java.io.BufferedWriter
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

interface SessionEvents {
    fun info(text: String)
    fun warning(text: String)
    fun ringChanged(s: RingSession)
    /** The ring is on its charger and refuses to stream: tell the user to lift it off. */
    fun liftNeeded(s: RingSession)
    /** The ring cannot be reached: after a lost link it stops advertising until it touches its charger. */
    fun ringSilent(s: RingSession) {}
}

/** All waits in one place so the tests can run them fast. */
class Timing(
    val connectTimeoutMs: Long = 25_000,
    val reconnectTimeoutMs: Long = 60_000,
    val watchdogMs: Long = 4_000,
    val batteryWaitMs: Long = 3_000,
    val chargerPollMs: Long = 2_000,
    val rssiEveryMs: Long = 5_000,
    val tickMs: Long = 250,
    val retryPauseMs: Long = 2_000,
    /** Unreachable this long: ask the user to touch the ring to its charger (repeated every 60 s). */
    val silentAlertMs: Long = 20_000,
    val silentRepeatMs: Long = 60_000,
    /** Between recordings: ask for the battery this often to keep the link in use. */
    val keepAliveMs: Long = 5_000,
)

/** The newest samples (x, y, z in g) for the screen's live chart. */
class LiveTrace(private val capacity: Int = CAPACITY) {
    companion object { const val CAPACITY = 6000 }   //60 s at 100 Hz: the widest chart setting
    private val x = FloatArray(capacity)
    private val y = FloatArray(capacity)
    private val z = FloatArray(capacity)
    private var next = 0
    private var size = 0

    @Synchronized fun add(xg: Double, yg: Double, zg: Double) {
        x[next] = xg.toFloat(); y[next] = yg.toFloat(); z[next] = zg.toFloat()
        next = (next + 1) % capacity
        if (size < capacity) size++
    }

    /** Copy up to [max] newest samples into the arrays, oldest first. Returns how many were copied. */
    @Synchronized fun snapshot(max: Int, ox: FloatArray, oy: FloatArray, oz: FloatArray): Int {
        val n = minOf(max, size, ox.size, oy.size, oz.size)
        for (i in 0 until n) {
            val k = (next - n + i + capacity) % capacity
            ox[i] = x[k]; oy[i] = y[k]; oz[i] = z[k]
        }
        return n
    }
}

/**
 * One ring's files, written as the data arrive (nothing is held back in memory):
 * accel.csv, optical.csv (PPG and SpO2 raw), packets.csv (every notification as hex), info.txt.
 * Times: unix_ms and time_iso are the phone's clock, and t_s counts from the session start.
 */
class RingFiles(val dir: File, private val t0Nanos: Long, private val wallAtT0Ms: Long,
                saveOptical: Boolean = true, savePackets: Boolean = true) {
    private val iso = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS", Locale.US)
    private var closed = false
    private val accel: BufferedWriter
    private val optical: BufferedWriter?
    private val packets: BufferedWriter?

    init {
        dir.mkdirs()
        accel = open("accel.csv", "time_iso,unix_ms,t_s,x_g,y_g,z_g,mag_g,roll_deg,pitch_deg,still,x_counts,y_counts,z_counts,link,seq,slot,rx_t_s")
        optical = if (saveOptical) open("optical.csv", "time_iso,unix_ms,t_s,kind,value,max,min,diff,link") else null
        packets = if (savePackets) open("packets.csv", "unix_ms,t_s,hex,link") else null
    }

    private fun open(name: String, header: String) =
        File(dir, name).bufferedWriter().also { it.write(header); it.write("\n"); it.flush() }

    private fun stamp(tNanos: Long): Triple<String, Long, String> {
        val dtMs = (tNanos - t0Nanos) / 1_000_000.0
        val unix = wallAtT0Ms + dtMs.toLong()
        return Triple(iso.format(Date(unix)), unix, String.format(Locale.US, "%.3f", dtMs / 1000.0))
    }

    /**
     * One sample. [tNanos] = sample time (Stage A: on the 25 Hz grid, stock 1 Hz: arrival time),
     * [rxNanos] = when its packet arrived, [seq] = sample number (counts missed ones), [slot] = ring buffer slot or -1.
     */
    @Synchronized
    fun accel(tNanos: Long, a: Protocol.Reply.Accel, m: Protocol.Motion, link: Int, seq: Long, slot: Int, rxNanos: Long) {
        if (closed) return
        val (t, unix, ts) = stamp(tNanos)
        accel.write(String.format(Locale.US, "%s,%d,%s,%.5f,%.5f,%.5f,%.4f,%.1f,%.1f,%d,%d,%d,%d,%d,%d,%d,%.3f\n",
            t, unix, ts, m.xg, m.yg, m.zg, m.mag, m.rollDeg, m.pitchDeg, if (m.still) 1 else 0, a.x, a.y, a.z, link,
            seq, slot, (rxNanos - t0Nanos) / 1e9))
        accel.flush()
    }

    @Synchronized
    fun optical(tNanos: Long, kind: String, v: Int, max: Int, min: Int, diff: Int, link: Int) {
        val w = optical ?: return
        if (closed) return
        val (t, unix, ts) = stamp(tNanos)
        w.write("$t,$unix,$ts,$kind,$v,$max,$min,$diff,$link\n")
    }

    @Synchronized
    fun packet(tNanos: Long, p: ByteArray, link: Int) {
        val w = packets ?: return
        if (closed) return
        val (_, unix, ts) = stamp(tNanos)
        w.write("$unix,$ts,${Protocol.hex(p)},$link\n")
    }

    @Synchronized
    fun info(text: String) {
        File(dir, "info.txt").writeText(text)
    }

    /** Least-squares line y = a + b x through (x, y) points. Returns null if degenerate. */
    private fun lineFit(p: List<Pair<Double, Double>>): Pair<Double, Double>? {
        if (p.size < 2) return null
        val mx = p.sumOf { it.first } / p.size; val my = p.sumOf { it.second } / p.size
        val sxx = p.sumOf { (it.first - mx) * (it.first - mx) }
        if (sxx <= 0) return null
        val b = p.sumOf { (it.first - mx) * (it.second - my) } / sxx
        return (my - b * mx) to b
    }

    /** A stretch of continuous buffered samples (no pause over 1.3 s) and its sample rate. */
    data class Segment(val startS: Double, val endS: Double, val samples: Int, val rateHz: Double, val fitted: Boolean)

    /**
     * After Stop: give the patched-firmware samples evenly spaced times. Samples arrive in bursts with
     * +-60 ms Bluetooth jitter, so per segment a straight line rx = a + seq/rate is fitted to the newest
     * sample of each burst (it was read just before sending), and every sample gets t = a + seq/rate.
     * Segments break at pauses over 1.3 s (the chip's 32-sample buffer may have overflowed: the sample
     * count no longer tells the time). Short segments (< 4 s) use [nominalHz]. Stock 1 Hz rows are left alone.
     */
    @Synchronized
    fun retime(nominalHz: Double = Protocol.ODR_HZ): List<Segment> {
        val f = File(dir, "accel.csv")
        if (!f.exists()) return emptyList()
        val lines = f.readLines()
        if (lines.size < 3) return emptyList()
        val head = lines[0].split(',')
        val iT = head.indexOf("t_s"); val iU = head.indexOf("unix_ms"); val iIso = head.indexOf("time_iso")
        val iSeq = head.indexOf("seq"); val iSlot = head.indexOf("slot"); val iRx = head.indexOf("rx_t_s")
        if (listOf(iT, iU, iIso, iSeq, iSlot, iRx).any { it < 0 }) return emptyList()
        val rows = lines.drop(1).filter { it.isNotBlank() }.map { it.split(',').toMutableList() }
        val buffered = rows.indices.filter { rows[it][iSlot].toInt() >= 0 }
        if (buffered.isEmpty()) return emptyList()
        //split into segments at pauses between bursts and wherever samples are missing (missed or
        //left-out wake samples: the sample count no longer tells the time across them)
        val segs = ArrayList<MutableList<Int>>()
        var prevRx = Double.NaN
        var prevSeq = Long.MIN_VALUE
        for (i in buffered) {
            val rx = rows[i][iRx].toDouble()
            val sq = rows[i][iSeq].toLong()
            if (segs.isEmpty() || (rx != prevRx && rx - prevRx > 1.3) || sq != prevSeq + 1) segs.add(ArrayList())
            segs.last().add(i); prevRx = rx; prevSeq = sq
        }
        val out = ArrayList<Segment>()
        for (seg in segs) {
            //newest sample of each burst: last row of each run of equal rx
            val pts = ArrayList<Pair<Double, Double>>()                  //(seq, rx)
            for ((k, i) in seg.withIndex()) {
                val last = k == seg.size - 1 || rows[seg[k + 1]][iRx] != rows[i][iRx]
                if (last) pts.add(rows[i][iSeq].toDouble() to rows[i][iRx].toDouble())
            }
            val span = pts.last().second - pts.first().second
            var rate = nominalHz; var fitted = false
            var a = pts.sumOf { it.second - it.first / rate } / pts.size
            if (span >= 4.0 && pts.size >= 10) {   //(~25 bursts at 100 Hz too: bursts come every 200 ms)
                //lower edge: Bluetooth only ever delays a burst, so fit the least-delayed 30 % (refit 4 times)
                var use: List<Pair<Double, Double>> = pts
                var fit: Pair<Double, Double>? = null                   //(intercept, seconds per sample)
                repeat(4) {
                    val f = lineFit(use) ?: return@repeat
                    fit = f
                    use = pts.sortedBy { it.second - (f.first + f.second * it.first) }.take(maxOf(6, pts.size * 3 / 10))
                }
                fit = lineFit(use) ?: fit
                val f = fit
                //the chip's clock is within a few % of nominal (99.4-100.0 Hz measured over long runs). A fit
                //further off comes from late bursts at the start (link still slowing/speeding up), not the chip
                if (f != null && f.second > 0 && 1 / f.second in (0.97 * nominalHz)..(1.03 * nominalHz)) { rate = 1 / f.second; a = f.first; fitted = true }
                else a = pts.minOf { it.second - it.first / rate }      //nominal rate on the least-delayed burst
            }
            var first = Double.NaN; var last = Double.NaN
            for (i in seg) {
                val t = a + rows[i][iSeq].toDouble() / rate
                val unix = wallAtT0Ms + Math.round(t * 1000)
                rows[i][iT] = String.format(Locale.US, "%.3f", t)
                rows[i][iU] = unix.toString()
                rows[i][iIso] = iso.format(Date(unix))
                if (first.isNaN()) first = t
                last = t
            }
            out.add(Segment(first, last, seg.size, rate, fitted))
        }
        f.writeText(lines[0] + "\n" + rows.joinToString("\n") { it.joinToString(",") } + "\n")
        return out
    }

    @Synchronized
    fun close() {
        if (closed) return
        closed = true
        for (w in listOfNotNull(accel, optical, packets)) try { w.flush(); w.close() } catch (_: Exception) {}
    }
}

/**
 * Records one ring until stopped: connect, wait until it is off the charger, start the raw stream,
 * restart it when it goes quiet, reconnect when the link drops.
 */
class RingSession(
    val ref: RingRef,
    private val factory: TransportFactory,
    val files: RingFiles,
    private val events: SessionEvents,
    private val connectLock: Any,
    private val clock: () -> Long,
    private val timing: Timing = Timing(),
    /** Settings overrides. Null = decide from the ring's firmware. */
    private val layoutOverride: Protocol.Layout? = null,
    private val countsPerGOverride: Double? = null,
    /** Sampling rate asked of the ring at Start (patched firmware 1.00.99 obeys it). */
    val requestedHz: Double = 100.0,
    /** At Stop: give the still-open link to this instead of closing it (it keeps the ring connected). */
    private val keepLink: ((RingTransport) -> Unit)? = null,
) {
    /** Counts per g used for x_g / y_g / z_g. */
    val countsPerG get() = countsPerGOverride ?: layout.countsPerG
    @Volatile var state = "waiting"; private set
    @Volatile var samples = 0; private set
    @Volatile var lastMotion: Protocol.Motion? = null; private set
    /** The last few seconds for the live chart. */
    val live = LiveTrace()
    @Volatile var battery: Int? = null; private set
    @Volatile var charging: Boolean? = null; private set
    @Volatile var firmware: String? = null; private set
    @Volatile var hardware: String? = null; private set
    @Volatile var layout = Protocol.Layout.R02; private set
    @Volatile var rssi: Int? = null; private set
    /** Bluetooth connection interval while recording (ms), the slowest seen, and how often it had to be sped up again. */
    @Volatile var linkIntervalMs: Double? = null; private set
    @Volatile var maxIntervalMs = 0.0; private set
    @Volatile var slowLinkEvents = 0; private set
    @Volatile var link = 0; private set
    @Volatile var drops = 0; private set
    @Volatile var refusals = 0; private set
    @Volatile var firstSampleNanos = 0L; private set
    @Volatile var lastSampleNanos = 0L; private set
    /** Seconds covered by data: time between samples, not counting gaps over 5 s (dropouts). */
    @Volatile private var dataNanos = 0L
    val dataSeconds get() = dataNanos / 1e9
    @Volatile private var layoutKnown = false
    /** Stage A firmware detected (A1 13 batches at 25 Hz). */
    @Volatile var batchStream = false; private set
    /** Samples the ring buffered but we never received (seen as jumps in the slot numbers). */
    @Volatile var missed = 0L; private set
    @Volatile private var seq = 0L
    @Volatile private var lastSlot = -1
    /** Samples of the tick being received: seq, slot, sample, arrival time of the packet that carried it. */
    private class TickSample(val seq: Long, val slot: Int, val a: Protocol.Reply.Accel, val rxNanos: Long)
    private val tick = ArrayList<TickSample>()
    private var tickRx = 0L
    private var lastPairRx = 0L
    private var segSeq = -1L                              //newest sample of the first tick of the moving segment
    private var segRx = 0L
    private var lastTickT = 0L
    private var lastNewTickRx = 0L
    private var lastTickWasWake = false
    private var tickForeign = false
    private var settle = 0                                //samples still to skip after a setup change
    @Volatile var selfMarking = false; private set        //Stage B firmware marks setup changes itself (A1 16/17)
    /** Nominal rate of the stream: 25 Hz (Stage A firmware) or 100 Hz (Stage B). */
    @Volatile var streamHz = Protocol.ODR_HZ; private set
    /** Samples left out because they came from the chip's wake-mode setup (see flushTick). */
    @Volatile var wakeDropped = 0L; private set
    /** Measured accelerometer rate (samples per second of phone time). It starts at the nominal 25 Hz. */
    @Volatile var odrHz = Protocol.ODR_HZ; private set
    @Volatile private var lastAccelPacketNanos = 0L       //any accelerometer packet, new samples or not
    @Volatile private var lastRefusedNanos = 0L
    @Volatile private var batteryAt = 0L
    @Volatile private var linkDown = false
    @Volatile private var stopRequested = false
    @Volatile private var transport: RingTransport? = null
    private val recent = ArrayDeque<Long>()
    private val sleeper = Object()
    private var worker: Thread? = null

    val rateHz: Double
        get() = synchronized(recent) {
            if (recent.size < 2) 0.0 else (recent.size - 1) / ((recent.last() - recent.first()) / 1e9)
        }

    fun start() { worker = thread(name = "ring-${ref.name}") { run() } }

    /** Send one command during the recording (debug). Returns false when not connected. */
    fun send(packet: ByteArray): Boolean {
        val t = transport ?: return false
        return try { t.write(packet); true } catch (e: LinkLostException) { false }
    }

    fun requestStop() {
        stopRequested = true
        synchronized(sleeper) { sleeper.notifyAll() }
    }

    fun join(ms: Long) { worker?.join(ms) }

    private fun nap(ms: Long) {
        if (stopRequested) return
        synchronized(sleeper) { sleeper.wait(ms) }
    }

    private fun setState(s: String) { state = s; events.ringChanged(this) }

    //------------------------------------------------------------------ main loop
    private fun run() {
        try {
            var first = true
            while (!stopRequested) {
                val t = connect(first) ?: break
                first = false
                try {
                    record(t)
                } catch (e: LinkLostException) {
                    if (stopRequested) break
                    drops++
                    val got = if (samples > 0) "after $samples samples" else "before any data"
                    events.warning("${ref.name}: link lost $got. Reconnecting. If the link is not restored, put the ring on its charger for a moment so that it advertises again.")
                    try { t.close() } catch (_: Exception) {}
                    transport = null
                }
            }
        } catch (e: Exception) {
            events.warning("${ref.name}: stopped by an error: ${e.javaClass.simpleName} ${e.message}")
        } finally {
            val t = transport
            if (t != null && t.connected) {
                //A1 02 stops the stream. A1 05 also clears the firmware's "raw mode on" byte, so the ring
                //advertises again after any later lost link (older firmware, without Stage C)
                try { t.write(Protocol.RAW_OFF); t.write(Protocol.RAW_STOP); Thread.sleep(300) } catch (_: Exception) {}
            }
            transport = null
            val keep = keepLink
            if (keep != null && t != null && t.connected) {
                try { keep(t) } catch (_: Exception) {}
            } else try { t?.close() } catch (_: Exception) {}
            //Stopped before the held link was taken: give it back too, never leave it open and unowned
            (factory as? HandoverFactory)?.takeBack()?.let { h ->
                if (keep != null && h.connected && t == null) try { keep(h) } catch (_: Exception) {}
                else try { h.close() } catch (_: Exception) {}
            }
            flushPending()
            setState("stopped")
        }
    }

    /** Connect (or reconnect). Returns null when stopped first. */
    private fun connect(first: Boolean): RingTransport? {
        var attempt = 0
        var since = System.currentTimeMillis()
        var lastAlert = 0L
        //Checked while a connect attempt waits, so the alert comes on time even during a long wait
        val cancel = {
            val now = System.currentTimeMillis()
            if (!stopRequested && now - since > Protocol.silentAlertMs(firmware, timing.silentAlertMs) &&
                (lastAlert == 0L || now - lastAlert > timing.silentRepeatMs)) {
                lastAlert = now
                setState("SILENT: touch it to the charger")
                events.ringSilent(this)
            }
            stopRequested
        }
        while (!stopRequested) {
            attempt++
            //Direct connections first (instant when Android already holds the ring, e.g. paired),
            //then alternate with waiting for the ring's next advertisement (every few seconds)
            val waitAdvert = if (first) attempt > 2 else attempt % 2 == 0
            if (lastAlert == 0L) setState(if (first) "connecting" else "reconnecting")
            linkDown = false
            try {
                val t = if (waitAdvert) {
                    factory.connect(ref, timing.reconnectTimeoutMs, true, ::onPacket, ::onDown, cancel)
                } else if ((factory as? HandoverFactory)?.hasHeld == true) {
                    //the keeper's open link: taken at once, never queued behind another device's connect
                    factory.connect(ref, timing.connectTimeoutMs, false, ::onPacket, ::onDown, cancel)
                } else run {
                    val waitFrom = System.currentTimeMillis()
                    synchronized(connectLock) {     //Android fails parallel direct connects (status 133)
                    since += System.currentTimeMillis() - waitFrom   //waiting for another device is not the ring's silence
                    if (stopRequested) return null
                    factory.connect(ref, timing.connectTimeoutMs, false, ::onPacket, ::onDown, cancel)
                    }
                }
                if (stopRequested) { t.close(); return null }
                link++
                transport = t
                rssi = t.rssi()
                if (!layoutKnown) {
                    firmware = t.readText(Uuids.DEVICE_INFO, Uuids.FIRMWARE)
                    hardware = t.readText(Uuids.DEVICE_INFO, Uuids.HARDWARE)
                    layout = layoutOverride ?: Protocol.Layout.forFirmware(firmware, hardware)
                    layoutKnown = true
                    events.info("${ref.name}: connected, firmware $firmware, hardware $hardware, " +
                                "accelerometer ${layout.label}, ${countsPerG.toInt()} counts per g" +
                                (if (layoutOverride != null || countsPerGOverride != null) " (set in Settings)." else "."))
                } else events.info("${ref.name}: reconnected (link $link).")
                return t
            } catch (e: LinkLostException) {
                if (stopRequested) return null
                events.info("${ref.name}: connection attempt $attempt failed: ${e.message}")
                val until = System.currentTimeMillis() + minOf(timing.retryPauseMs * attempt, 10_000L)
                while (!stopRequested && System.currentTimeMillis() < until) { cancel(); nap(100) }
            }
        }
        return null
    }

    private fun checkLink(t: RingTransport) {
        if (linkDown || !t.connected) throw LinkLostException("${ref.name}: link lost")
    }

    private fun askBattery(t: RingTransport): Boolean {
        val asked = clock()
        t.write(Protocol.BATTERY)
        val until = System.currentTimeMillis() + timing.batteryWaitMs
        while (batteryAt < asked && System.currentTimeMillis() < until && !stopRequested) {
            checkLink(t)
            nap(50)
        }
        return batteryAt >= asked
    }

    private fun waitOffCharger(t: RingTransport) {
        if (charging != true) return
        setState("ON CHARGER: lift it off")
        events.liftNeeded(this)
        while (!stopRequested && charging == true) {
            nap(timing.chargerPollMs)
            checkLink(t)
            askBattery(t)
        }
        if (!stopRequested) events.info("${ref.name}: off the charger.")
    }

    private fun record(t: RingTransport) {
        t.fastLink(true)                    //a held link runs at the power-saving interval
        if (!askBattery(t)) events.info("${ref.name}: no battery reply, starting the stream regardless.")
        waitOffCharger(t)
        if (stopRequested) return
        var lastEnable = clock()            //stamp BEFORE sending: a fast A1 FF must count as newer
        t.write(Protocol.rawOn(requestedHz))
        var lastRssi = clock()
        setState("recording")
        while (!stopRequested) {
            nap(timing.tickMs)
            checkLink(t)
            val now = clock()
            if (now - maxOf(lastAccelPacketNanos, lastEnable) > timing.watchdogMs * 1_000_000L) {
                if (lastRefusedNanos > lastEnable) {
                    askBattery(t)
                    if (charging == true) {
                        waitOffCharger(t)
                        setState("recording")
                    } else events.info("${ref.name}: the ring refused the stream, resending the start command.")
                } else events.info("${ref.name}: no data for ${timing.watchdogMs / 1000} s, sending the start command again.")
                if (stopRequested) return
                lastEnable = clock()
                t.write(Protocol.rawOn(requestedHz))
            }
            if (now - lastRssi > timing.rssiEveryMs * 1_000_000L) {
                rssi = t.rssi() ?: rssi
                t.intervalMs?.let { linkIntervalMs = it; if (it > maxIntervalMs) maxIntervalMs = it }
                slowLinkEvents = maxOf(slowLinkEvents, t.slowEvents)
                lastRssi = now
                events.ringChanged(this)
            }
        }
    }

    //------------------------------------------------------------------ incoming data
    private fun onDown() {
        linkDown = true
        synchronized(sleeper) { sleeper.notifyAll() }
    }

    private fun onPacket(p: ByteArray, tNanos: Long) {
        files.packet(tNanos, p, link)
        when (val r = Protocol.parse(p, layout)) {
            is Protocol.Reply.Battery -> { battery = r.percent; charging = r.charging; batteryAt = clock() }
            is Protocol.Reply.Accel -> {
                if (!layoutKnown) return          //left over from an earlier run, before we know the packing
                lastAccelPacketNanos = tNanos
                seq++
                synchronized(tick) { record(r, tNanos, -1, tNanos, seq) }
            }
            is Protocol.Reply.AccelPair -> {
                if (!layoutKnown) return
                //100 Hz firmware 1.00.95/97 always streams at 100 Hz, and 1.00.99 at the rate asked at Start
                val nominal = if (r.nominalHz == Protocol.STAGE_B_HZ && Protocol.rateSelectable(firmware)) requestedHz else r.nominalHz
                if (!batchStream || streamHz != nominal) {
                    batchStream = true
                    if (streamHz != nominal) { streamHz = nominal; odrHz = nominal }
                    events.info("${ref.name}: firmware streams every buffered sample (about ${RingSettings.fmt(nominal)} Hz).")
                }
                synchronized(tick) {
                    //packets more than 80 ms apart belong to different ticks (a tick, every 104 ms, sends its
                    //packets back to back). A ring catching up after a Bluetooth pause (Stage H firmware) sends
                    //its backlog back to back for seconds: a tick is also cut after 150 ms, so its first packet's
                    //time is never given to samples that came much later.
                    if (tick.isNotEmpty() && (tNanos - lastPairRx > 80_000_000L || tNanos - tickRx > 150_000_000L)) flushTick()
                    //a long silence (ring still: its accelerometer sleeps) means slot numbers may have gone
                    //round the buffer: start again
                    if (lastSlot >= 0 && tNanos - lastAccelPacketNanos > 2_000_000_000L) { lastSlot = -1; segSeq = -1L }
                    if (tick.isEmpty()) { tickRx = tNanos; tickForeign = false }
                    if (r.foreign) tickForeign = true
                    if (r.nominalHz == Protocol.STAGE_B_HZ) selfMarking = true
                    lastPairRx = tNanos
                    lastAccelPacketNanos = tNanos
                    takeSlot(r.slot, r.a, tNanos)
                    takeSlot((r.slot + 1) % Protocol.RING_SLOTS, r.b, tNanos)
                }
            }
            is Protocol.Reply.Ppg -> files.optical(tNanos, "ppg", r.value, r.max, r.min, r.diff, link)
            is Protocol.Reply.Spo2 -> files.optical(tNanos, "spo2", r.value, r.max, r.min, r.diff, link)
            Protocol.Reply.Refused -> { refusals++; lastRefusedNanos = tNanos }
            else -> {}
        }
    }

    /**
     * One buffered sample from an A1 13 packet. Packets overlap (each tick resends the last 8), so a slot
     * already taken is skipped. A jump of more than one slot means samples were missed.
     */
    private fun takeSlot(slot: Int, a: Protocol.Reply.Accel, rxNanos: Long) {
        if (lastSlot >= 0) {
            val d = (slot - lastSlot + Protocol.RING_SLOTS) % Protocol.RING_SLOTS
            if (d == 0 || d > Protocol.RING_SLOTS / 2) return          //already have it (or older)
            if (d > 1) { missed += d - 1; seq += d - 1 }
        }
        seq++
        lastSlot = slot
        tick.add(TickSample(seq, slot, a, rxNanos))
    }

    /**
     * Time one tick's samples. The ring drains its accelerometer just before sending, so the newest sample
     * of a tick is about the tick's arrival time. Earlier ones step back at the measured sample rate.
     * The rate (nominally 25 Hz, the chip's clock runs a few % off) is measured from the newest sample of
     * each tick over the current moving segment, once it is longer than 5 s.
     */
    private fun flushTick() {
        if (tick.isEmpty()) return
        //Wake-mode burst: while the ring's firmware pauses the 25 Hz stream it runs the chip in its
        //wake/gesture setup (+-2 g, ~200 Hz) and the chip buffer fills with those samples. They come
        //out as one big tick when streaming resumes. Different scale and rate: leave them out.
        //Stage B marks such ticks itself (A1 17: the firmware had changed the chip setup)
        val wake = tickForeign || (!selfMarking && tick.size >= 8 && (tickRx - lastNewTickRx >= 300_000_000L || lastTickWasWake))
        lastNewTickRx = tickRx
        lastTickWasWake = wake
        if (wake) {
            wakeDropped += tick.size
            tick.clear()
            segSeq = -1L                      //the time base starts again after the chip was reset
            if (selfMarking) settle = 3          //Stage B: the chip settles for a few samples after its setup is put back
            return
        }
        if (settle > 0) {
            val n = minOf(settle, tick.size)
            repeat(n) { tick.removeAt(0) }
            settle -= n; wakeDropped += n
            if (tick.isEmpty()) return
        }
        val newest = tick.last().seq
        if (segSeq < 0) { segSeq = newest; segRx = tickRx }
        else if (tickRx - segRx > 5_000_000_000L)
            odrHz = ((newest - segSeq) / ((tickRx - segRx) / 1e9)).coerceIn(0.8 * streamHz, 1.28 * streamHz)
        val step = 1e9 / odrHz
        for (x in tick) {
            var t = tickRx - ((newest - x.seq) * step).toLong()
            if (t <= lastTickT) t = lastTickT + (step / 2).toLong()      //never go back in time
            lastTickT = t
            //rx_t_s = when the sample's own packet arrived (the re-timing at Stop fits these)
            record(x.a, t, x.slot, x.rxNanos, x.seq)
        }
        tick.clear()
    }

    /** Write out a tick still waiting (at Stop). */
    fun flushPending() = synchronized(tick) { flushTick() }

    private fun record(a: Protocol.Reply.Accel, tNanos: Long, slot: Int, rxNanos: Long, sampleSeq: Long) {
        val m = Protocol.motion(a, layout, countsPerG)
        files.accel(tNanos, a, m, link, sampleSeq, slot, rxNanos)
        samples++
        if (firstSampleNanos == 0L) firstSampleNanos = tNanos
        else if (tNanos - lastSampleNanos in 0 until 5_000_000_000L) dataNanos += tNanos - lastSampleNanos
        lastSampleNanos = tNanos
        lastMotion = m
        live.add(m.xg, m.yg, m.zg)
        synchronized(recent) { recent.addLast(tNanos); while (recent.size > 26) recent.removeFirst() }
        events.ringChanged(this)
    }

    fun summary(): String {
        val span = if (samples > 1) (lastSampleNanos - firstSampleNanos) / 1e9 else 0.0
        return String.format(Locale.US, "%s: %d samples over %.0f s (%.0f s with data, %.2f Hz%s), %d link(s), %d drop(s), firmware %s",
            ref.name, samples, span, dataSeconds, if (span > 0) (samples - 1) / span else 0.0,
            if (batchStream) String.format(Locale.US, ", %d missed, %d left out (%s), measured rate %.2f Hz",
                missed, wakeDropped, if (selfMarking) "chip setup changes" else "wake mode", odrHz) else "",
            link, drops, firmware) + (linkIntervalMs?.let { String.format(Locale.US, ", link interval %.1f ms (slowest %.1f, shortened %d times)", it, maxIntervalMs, slowLinkEvents) } ?: "")
    }
}
