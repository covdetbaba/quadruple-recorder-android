package triple.recorder.ring

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * A fake ring that behaves like the real one: refuses A1 04 while charging (A1 FF), streams
 * A1 01/02/03/05 when on, answers the battery command, and can drop its link or ignore a command.
 */
class FakeRing(@Volatile var charging: Boolean = false, private val periodMs: Long = 15) : TransportFactory {
    @Volatile var failConnects = 0
    @Volatile var dropAfterPackets = -1         //drop the link after this many accel packets (once)
    @Volatile var ignoreNextStart = false        //lose the next A1 04 (to test the watchdog)
    @Volatile var connects = 0
    @Volatile var hangConnects = false           //connect waits for its timeout (a dead request)
    @Volatile var awayUntilMs = 0L               //connects fail until then (ring out of reach)
    @Volatile var atDrop: (() -> Unit)? = null    //runs just before the fake link drops
    @Volatile var batch = false                   //Stage A firmware: A1 13 pairs, the newest 8 samples per tick
    @Volatile var perTick = 5                     //new samples per tick (25 Hz, 200 ms)
    @Volatile var loseOnce = 0                    //samples that never reach a packet, once
    private var newest = 0
    private fun sampleBytes(slot: Int): IntArray {        //x = 16*slot, y = -16*slot, z = 8192 (1 g)
        val x = 16 * slot; val y = -16 * slot; val z = 8192
        return intArrayOf(x shr 8 and 0xFF, x and 0xFF, y shr 8 and 0xFF, y and 0xFF, z shr 8 and 0xFF, z and 0xFF)
    }
    //Stage A2 behaviour: only new whole pairs (A1 14, little-endian). The accelerometer can pause and then
    //dump a burst of wake-mode samples (+-2 g: 1 g reads 16384)
    @Volatile var a2 = false
    @Volatile var pauseTicks = 0
    @Volatile var burstOnResume = 0
    @Volatile var a2Subtype = 0x14                 //0x16 = Stage B (100 Hz)
    @Volatile var foreignNext = false              //Stage B: next tick's packets say the chip setup changed (A1 17)
    @Volatile var fw = "RT12CR2_1.00.02_260929"   //firmware string the ring reports
    @Volatile var rateCode = -1                    //byte 2 of the last A1 04 (Stage B3: the CTRL1 code asked for)
    private var bufSamples = 0L                         //samples in the ring buffer so far
    private var nextUnsent = 0L
    private val wakeSlots = HashSet<Long>()
    fun a2Packets(): List<ByteArray> {
        if (pauseTicks > 0) { pauseTicks--; return emptyList() }
        if (burstOnResume > 0) { repeat(burstOnResume) { wakeSlots.add(bufSamples); bufSamples++ }; burstOnResume = 0 }
        bufSamples += perTick
        val out = ArrayList<ByteArray>()
        val sub = if (foreignNext) 0x17 else a2Subtype
        foreignNext = false
        while (bufSamples - nextUnsent >= 2) {
            val b = IntArray(12)
            for (k in 0..1) {
                val n = nextUnsent + k
                val slot = (n % Protocol.RING_SLOTS).toInt()
                val x = 16 * slot; val y = -16 * slot; val z = if (n in wakeSlots) 16384 else 8192
                intArrayOf(x and 0xFF, x shr 8 and 0xFF, y and 0xFF, y shr 8 and 0xFF, z and 0xFF, z shr 8 and 0xFF).copyInto(b, 6 * k)
            }
            out.add(Protocol.packet(0xA1, sub, (nextUnsent % Protocol.RING_SLOTS).toInt() * 3, *b))
            nextUnsent += 2
        }
        return out
    }

    fun pairPackets(): List<ByteArray> {
        val extra = loseOnce; loseOnce = 0
        newest = (newest + perTick + extra) % Protocol.RING_SLOTS
        return (0 until 4).map { k ->
            val first = (newest - 7 + 2 * k + Protocol.RING_SLOTS) % Protocol.RING_SLOTS
            val a = sampleBytes(first); val b = sampleBytes((first + 1) % Protocol.RING_SLOTS)
            Protocol.packet(0xA1, 0x13, first * 3, *a, *b)
        }
    }
    val modes = CopyOnWriteArrayList<Boolean>()  //waitForAdvert of every connect call
    val written = CopyOnWriteArrayList<String>()
    private var sent = 0
    private val accel = listOf("a1030ff0f8e01b3c00000000000000d2", "a103f04cfd00e41400000000000000d5", "a10305e41988127800000000000000b8")

    override fun connect(ref: RingRef, timeoutMs: Long, waitForAdvert: Boolean,
                         onPacket: (ByteArray, Long) -> Unit, onDown: () -> Unit,
                         cancel: () -> Boolean): RingTransport {
        modes.add(waitForAdvert)
        if (hangConnects) {
            val until = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < until && !cancel()) Thread.sleep(5)
            throw LinkLostException(if (cancel()) "stopped" else "fake: timeout")
        }
        if (System.currentTimeMillis() < awayUntilMs) { Thread.sleep(5); throw LinkLostException("fake: out of reach") }
        if (failConnects > 0) { failConnects--; Thread.sleep(5); throw LinkLostException("fake: no answer") }
        connects++
        return Link(onPacket, onDown).also { lastLink = it }
    }

    @Volatile var lastLink: Link? = null
    val speeds = CopyOnWriteArrayList<Boolean>()  //every fastLink() call: true = streaming interval

    /** The link drops by itself now (ring out of range), streaming or not. */
    fun dropNow() {
        val l = lastLink ?: return
        atDrop?.invoke()
        l.connected = false
        l.onDown()
    }

    inner class Link(val onPacket: (ByteArray, Long) -> Unit, val onDown: () -> Unit) : RingTransport {
        @Volatile override var connected = true
        @Volatile var streaming = false
        override fun fastLink(on: Boolean) { speeds.add(on) }

        init {
            thread(isDaemon = true) {
                while (connected) {
                    Thread.sleep(periodMs)
                    if (!connected || !streaming) continue
                    if (charging) { streaming = false; continue }
                    val t = System.nanoTime()
                    onPacket(Protocol.unhex("a1010020006e001a005401000000009f"), t)
                    onPacket(Protocol.unhex("a102284b28aa25d702d30000000000b9"), t)
                    if (a2) for (p in a2Packets()) onPacket(p, System.nanoTime())
                    else if (batch) for (p in pairPackets()) onPacket(p, System.nanoTime())
                    else onPacket(Protocol.unhex(accel[sent % accel.size]), t)
                    sent++
                    if (dropAfterPackets in 1..sent) {
                        dropAfterPackets = -1
                        atDrop?.invoke()
                        connected = false
                        onDown()
                    }
                }
            }
        }

        override fun write(packet: ByteArray) {
            if (!connected) throw LinkLostException("fake: not connected")
            val hex = Protocol.hex(packet)
            written.add(hex)
            when {
                packet.contentEquals(Protocol.BATTERY) ->
                    onPacket(Protocol.packet(0x03, 0x64, if (charging) 1 else 0), System.nanoTime())
                packet[0] == 0xA1.toByte() && packet[1] == 0x04.toByte() -> { rateCode = packet[2].toInt() and 0xFF; when {
                    ignoreNextStart -> ignoreNextStart = false
                    charging -> onPacket(Protocol.packet(0xA1, 0xFF), System.nanoTime())
                    else -> streaming = true
                } }
                packet.contentEquals(Protocol.RAW_OFF) -> streaming = false
            }
        }

        override fun readText(service: UUID, characteristic: UUID): String? = when (characteristic) {
            Uuids.FIRMWARE -> fw
            Uuids.HARDWARE -> "RT12CR2_V1.0"
            else -> null
        }

        override fun rssi(): Int? = -60
        override fun close() { connected = false }
    }
}

class SessionTest {
    private val fast = Timing(connectTimeoutMs = 500, reconnectTimeoutMs = 500, watchdogMs = 200, batteryWaitMs = 300,
                              chargerPollMs = 40, rssiEveryMs = 100, tickMs = 10, retryPauseMs = 10)

    private class Events : SessionEvents {
        val lines = CopyOnWriteArrayList<String>()
        @Volatile var lifts = 0
        @Volatile var silents = 0
        override fun info(text: String) { lines.add("I $text") }
        override fun warning(text: String) { lines.add("W $text") }
        override fun ringChanged(s: RingSession) {}
        override fun liftNeeded(s: RingSession) { lifts++ }
        override fun ringSilent(s: RingSession) { silents++ }
    }

    private fun session(ring: FakeRing, ev: Events): Pair<RingSession, File> {
        val dir = Files.createTempDirectory("ringtest").toFile()
        val files = RingFiles(File(dir, "ring"), System.nanoTime(), System.currentTimeMillis())
        return RingSession(RingRef("32:32:46:31:51:03", "COLMI Ring 2"), ring, files, ev, Any(), System::nanoTime, fast) to dir
    }

    private fun waitFor(ms: Long, cond: () -> Boolean): Boolean {
        val until = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < until) { if (cond()) return true; Thread.sleep(10) }
        return cond()
    }

    private fun finish(s: RingSession) { s.requestStop(); s.join(3000); s.files.close() }

    private fun accelRows(dir: File) = File(dir, "ring/accel.csv").readLines().drop(1)

    @Test fun recordsAndStopsCleanly() {
        val ring = FakeRing(); val ev = Events()
        val (s, dir) = session(ring, ev)
        s.start()
        assertTrue(waitFor(3000) { s.samples >= 20 })
        finish(s)
        assertEquals("stopped", s.state)
        assertEquals(Protocol.Layout.INT16, s.layout)
        assertTrue(Protocol.hex(Protocol.RAW_OFF) in ring.written)
        val rows = accelRows(dir)
        assertTrue(rows.size >= 20)
        //second fake packet is the still reading. Chip axes x, y, z = -0.491 / -0.094 / -0.873 g
        val cols = rows[1].split(',')
        assertEquals("-0.49072", cols[3]); assertEquals("-0.09375", cols[4]); assertEquals("-0.87256", cols[5])
        assertEquals("1", cols[9])
        assertTrue(File(dir, "ring/optical.csv").readLines().size > 20)
        assertTrue(File(dir, "ring/packets.csv").readLines().size > 40)
    }

    @Test fun waitsUntilLiftedOffTheCharger() {
        val ring = FakeRing(charging = true); val ev = Events()
        val (s, _) = session(ring, ev)
        s.start()
        assertTrue(waitFor(2000) { s.state.startsWith("ON CHARGER") })
        assertEquals(1, ev.lifts)
        Thread.sleep(200)
        assertEquals(0, s.samples)
        assertTrue(ring.written.none { it.startsWith("a104") })   //never asked while charging
        ring.charging = false
        assertTrue(waitFor(2000) { s.samples >= 5 })
        assertEquals("recording", s.state)
        finish(s)
    }

    @Test fun putBackOnChargerMidRecordingAsksToLiftAgain() {
        val ring = FakeRing(); val ev = Events()
        val (s, _) = session(ring, ev)
        s.start()
        assertTrue(waitFor(2000) { s.samples >= 5 })
        ring.charging = true
        assertTrue(waitFor(3000) { s.state.startsWith("ON CHARGER") })
        val before = s.samples
        ring.charging = false
        assertTrue(waitFor(3000) { s.samples >= before + 5 })
        finish(s)
    }

    @Test fun reconnectsAfterADrop() {
        val ring = FakeRing(); val ev = Events()
        ring.dropAfterPackets = 8
        val (s, dir) = session(ring, ev)
        s.start()
        assertTrue(waitFor(4000) { s.link == 2 && s.samples >= 20 })
        assertEquals(1, s.drops)
        finish(s)
        val links = col(accelRows(dir), "link").toSet()
        assertEquals(setOf("1", "2"), links)
        assertTrue(ev.lines.any { it.startsWith("W") && "link lost" in it })
    }

    @Test fun watchdogRestartsAQuietStream() {
        val ring = FakeRing(); val ev = Events()
        ring.ignoreNextStart = true
        val (s, _) = session(ring, ev)
        s.start()
        assertTrue(waitFor(3000) { s.samples >= 5 })
        assertTrue(ring.written.count { it == Protocol.hex(Protocol.rawOn(100.0)) } >= 2)
        assertTrue(ev.lines.any { "sending the start command again" in it })
        finish(s)
    }

    @Test fun retriesFailedConnects() {
        val ring = FakeRing(); val ev = Events()
        ring.failConnects = 3
        val (s, _) = session(ring, ev)
        s.start()
        assertTrue(waitFor(3000) { s.samples >= 3 })
        assertEquals(1, ring.connects)
        assertEquals(3, ev.lines.count { "connection attempt" in it })
        finish(s)
    }

    @Test fun reconnectAlternatesDirectAndAdvertWaits() {
        val ring = FakeRing(); val ev = Events()
        ring.dropAfterPackets = 4
        ring.atDrop = { ring.failConnects = 3 }
        val (s, _) = session(ring, ev)
        s.start()
        assertTrue(waitFor(4000) { s.link == 2 && s.samples >= 8 })
        finish(s)
        //the first connect is direct. Reconnect attempts alternate between direct and waiting (direct, wait, direct, wait)
        assertEquals(listOf(false, false, true, false, true), ring.modes.toList())
    }

    @Test fun stopCancelsAHangingConnect() {
        val ring = FakeRing(); val ev = Events()
        ring.hangConnects = true
        val dir = Files.createTempDirectory("ringtest").toFile()
        val slow = Timing(connectTimeoutMs = 30_000, reconnectTimeoutMs = 30_000, tickMs = 10)
        val s = RingSession(RingRef("32:32:46:31:51:03", "COLMI Ring 2"), ring,
            RingFiles(File(dir, "ring"), System.nanoTime(), System.currentTimeMillis()), ev, Any(), System::nanoTime, slow)
        s.start()
        Thread.sleep(200)
        val t0 = System.currentTimeMillis()
        finish(s)
        assertEquals("stopped", s.state)
        assertTrue("stop took ${System.currentTimeMillis() - t0} ms", System.currentTimeMillis() - t0 < 1000)
    }

    @Test fun dataSecondsSkipADropout() {
        val ring = FakeRing(periodMs = 50); val ev = Events()
        ring.dropAfterPackets = 10
        ring.atDrop = { ring.awayUntilMs = System.currentTimeMillis() + 5_500 }   //out of reach for 5.5 s
        val (s, _) = session(ring, ev)
        s.start()
        assertTrue(waitFor(12_000) { s.link == 2 && s.samples >= 20 })
        finish(s)
        val span = (s.lastSampleNanos - s.firstSampleNanos) / 1e9
        assertTrue("span $span data ${s.dataSeconds}", span - s.dataSeconds > 5.0)
        assertTrue(s.dataSeconds > 0.5)
    }

    @Test fun silentRingAsksForTheChargerThenResumes() {
        val ring = FakeRing(); val ev = Events()
        ring.dropAfterPackets = 5
        ring.hangConnects = false
        ring.atDrop = { ring.awayUntilMs = System.currentTimeMillis() + 1_500 }
        val dir = Files.createTempDirectory("ringtest").toFile()
        val t = Timing(connectTimeoutMs = 300, reconnectTimeoutMs = 300, watchdogMs = 200, batteryWaitMs = 300,
                       chargerPollMs = 40, rssiEveryMs = 100, tickMs = 10, retryPauseMs = 10, silentAlertMs = 500, silentRepeatMs = 10_000)
        val s = RingSession(RingRef("32:32:46:31:51:03", "COLMI Ring 2"), ring,
            RingFiles(File(dir, "ring"), System.nanoTime(), System.currentTimeMillis()), ev, Any(), System::nanoTime, t)
        s.start()
        assertTrue(waitFor(3000) { s.state.startsWith("SILENT") })
        assertEquals(1, ev.silents)
        assertTrue(waitFor(5000) { s.link == 2 && s.state == "recording" && s.samples >= 8 })
        assertEquals(1, ev.silents)            //not repeated within silentRepeatMs
        finish(s)
    }

    @Test fun settingsCanDropOpticalAndPacketFilesAndOverrideScale() {
        val ring = FakeRing(); val ev = Events()
        val dir = Files.createTempDirectory("ringtest").toFile()
        val files = RingFiles(File(dir, "ring"), System.nanoTime(), System.currentTimeMillis(), saveOptical = false, savePackets = false)
        val s = RingSession(RingRef("32:32:46:31:51:03", "COLMI Ring 2"), ring, files, ev, Any(), System::nanoTime, fast,
                            null, 4096.0)
        s.start()
        assertTrue(waitFor(3000) { s.samples >= 5 })
        finish(s)
        assertTrue(File(dir, "ring/accel.csv").exists())
        assertTrue(!File(dir, "ring/optical.csv").exists() && !File(dir, "ring/packets.csv").exists())
        assertEquals(4096.0, s.countsPerG, 0.0)
        //second fake packet, -4020 counts on x, at 4096 counts per g
        assertEquals("-0.98145", File(dir, "ring/accel.csv").readLines()[2].split(',')[3])
    }

    private fun col(rows: List<String>, name: String): List<String> {
        val idx = "time_iso,unix_ms,t_s,x_g,y_g,z_g,mag_g,roll_deg,pitch_deg,still,x_counts,y_counts,z_counts,link,seq,slot,rx_t_s".split(',').indexOf(name)
        return rows.map { it.split(',')[idx] }
    }

    @Test fun stageAPairsAreDeduplicatedInOrder() {
        val ring = FakeRing(periodMs = 200); val ev = Events()          //real tick rate: 5 new samples per 200 ms
        ring.batch = true
        val (s, dir) = session(ring, ev)
        s.start()
        assertTrue(waitFor(6000) { s.samples >= 60 })
        finish(s)
        assertTrue(s.batchStream)
        assertEquals(0L, s.missed)
        val rows = accelRows(dir)
        val seq = col(rows, "seq").map { it.toLong() }
        val slot = col(rows, "slot").map { it.toInt() }
        val x = col(rows, "x_counts").map { it.toInt() }
        for (i in 1 until rows.size) {
            assertEquals("seq step at row $i", 1L, seq[i] - seq[i - 1])
            assertEquals("slot step at row $i", (slot[i - 1] + 1) % Protocol.RING_SLOTS, slot[i])
        }
        for (i in rows.indices) assertEquals(16 * slot[i], x[i])            //each value belongs to its slot
        val t = col(rows, "t_s").map { it.toDouble() }
        //newest of each tick at its arrival, earlier ones 40 ms apart: steps of 40 ms (+- tick jitter)
        for (i in 2 until rows.size) assertEquals("step at row $i", 0.04, t[i] - t[i - 1], 0.02)
        assertTrue(ev.lines.any { "streams every buffered sample" in it })
    }

    @Test fun stageAMissedSamplesAreCounted() {
        val ring = FakeRing(periodMs = 100); val ev = Events()           //ticks must be > 60 ms apart
        ring.batch = true
        val (s, dir) = session(ring, ev)
        s.start()
        assertTrue(waitFor(3000) { s.samples >= 30 })
        ring.loseOnce = 6                                                  //one tick jumps 6 samples beyond the window
        assertTrue(waitFor(3000) { s.samples >= 70 })
        finish(s)
        assertEquals(3L, s.missed)                                          //11 new, 8 sent -> 3 never seen
        val seq = col(accelRows(dir), "seq").map { it.toLong() }
        val jumps = seq.zipWithNext { a, b -> b - a }.filter { it != 1L }
        assertEquals(listOf(4L), jumps)
    }

    @Test fun wakeModeBurstsAreLeftOut() {
        val ring = FakeRing(periodMs = 200); val ev = Events()
        ring.a2 = true; ring.perTick = 6
        val (s, dir) = session(ring, ev)
        s.start()
        assertTrue(waitFor(4000) { s.samples >= 30 })
        ring.burstOnResume = 32; ring.pauseTicks = 3                     //0.6 s pause, then 32 wake samples
        assertTrue(waitFor(6000) { s.wakeDropped > 0 && s.samples >= 60 })
        finish(s)
        assertTrue("dropped ${s.wakeDropped}", s.wakeDropped >= 32)
        val z = col(accelRows(dir), "z_counts").map { it.toInt() }
        assertTrue("no +-2 g sample kept", z.none { it == 16384 })
        assertEquals(0L, s.missed)
    }

    @Test fun stageBStreamsAt100HzAndDropsForeignTicks() {
        val ring = FakeRing(periodMs = 200); val ev = Events()
        ring.a2 = true; ring.a2Subtype = 0x16; ring.perTick = 20            //100 Hz: 20 samples per 200 ms tick
        val (s, dir) = session(ring, ev)
        s.start()
        assertTrue(waitFor(4000) { s.samples >= 100 })
        ring.foreignNext = true                                               //one tick under the firmware's own setup
        assertTrue(waitFor(4000) { s.wakeDropped > 0 && s.samples >= 200 })
        finish(s)
        assertEquals(100.0, s.streamHz, 0.0)
        assertEquals(20L + 3L, s.wakeDropped)                                 //that tick + 3 settling samples
        assertEquals(0L, s.missed)
        val segs = s.files.retime(s.streamHz)
        assertTrue(segs.size >= 2)                                            //the dropped tick splits the record
        val t = col(accelRows(dir), "t_s").map { it.toDouble() }
        assertTrue(t.zipWithNext().all { (a, b) -> b > a })
    }

    @Test fun stageB3StreamsAtTheRateAskedFor() {
        //firmware 1.00.99 takes the rate from A1 04 <CTRL1 code>. At 25 Hz its A1 16 ticks must not be read as wake bursts
        val ring = FakeRing(periodMs = 200); val ev = Events()
        ring.a2 = true; ring.a2Subtype = 0x16; ring.perTick = 5; ring.fw = "RT12CR2_1.00.99_260929"
        val dir = Files.createTempDirectory("ringtest").toFile()
        val files = RingFiles(File(dir, "ring"), System.nanoTime(), System.currentTimeMillis())
        val s = RingSession(RingRef("32:32:46:31:51:03", "COLMI Ring 2"), ring, files, ev, Any(), System::nanoTime, fast,
                            requestedHz = 25.0)
        s.start()
        assertTrue(waitFor(4000) { s.samples >= 30 })
        finish(s)
        assertEquals(0x34, ring.rateCode)
        assertEquals(25.0, s.streamHz, 0.0)
        assertEquals(0L, s.wakeDropped)
        assertEquals(0L, s.missed)
    }

    @Test fun olderStageBFirmwareKeeps100Hz() {
        //1.00.97 ignores the rate byte and always streams at 100 Hz
        val ring = FakeRing(periodMs = 200); val ev = Events()
        ring.a2 = true; ring.a2Subtype = 0x16; ring.perTick = 20; ring.fw = "RT12CR2_1.00.97_260929"
        val dir = Files.createTempDirectory("ringtest").toFile()
        val files = RingFiles(File(dir, "ring"), System.nanoTime(), System.currentTimeMillis())
        val s = RingSession(RingRef("32:32:46:31:51:03", "COLMI Ring 2"), ring, files, ev, Any(), System::nanoTime, fast,
                            requestedHz = 25.0)
        s.start()
        assertTrue(waitFor(4000) { s.samples >= 60 })
        finish(s)
        assertEquals(100.0, s.streamHz, 0.0)
    }

    @Test fun retimeGivesEvenSpacingAtTheMeasuredRate() {
        //synthetic recording: chip at 25.6 Hz (2.4 % fast), bursts every 0.2 s arriving with +-60 ms jitter, two segments
        val dir = Files.createTempDirectory("ringtest").toFile()
        val files = RingFiles(File(dir, "ring"), 0L, 1_000_000L)
        files.close()
        val rnd = java.util.Random(7)
        val sb = StringBuilder("time_iso,unix_ms,t_s,x_g,y_g,z_g,mag_g,roll_deg,pitch_deg,still,x_counts,y_counts,z_counts,link,seq,slot,rx_t_s\n")
        var seq = 0L
        fun segment(start: Double, seconds: Double) {
            var tick = start
            var sent = (start * 25.6).toLong()
            while (tick < start + seconds) {
                tick += 0.2
                val due = (tick * 25.6).toLong()
                val rx = tick + 0.03 + (rnd.nextDouble() - 0.5) * 0.12
                while (sent < due) { sent++; seq++; sb.append("x,0,0,0,0,1,1,0,0,1,0,0,8192,1,$seq,${seq % 82},${"%.3f".format(java.util.Locale.US, rx)}\n") }
            }
        }
        segment(2.0, 20.0)
        seq += 40                                                         //lost in the chip during a pause
        segment(30.0, 2.0)                                                //short segment: nominal rate
        File(dir, "ring/accel.csv").writeText(sb.toString())
        val segs = files.retime()
        assertEquals(2, segs.size)
        assertTrue(segs[0].fitted)
        assertEquals(25.6, segs[0].rateHz, 0.15)
        assertTrue(!segs[1].fitted)
        assertEquals(25.0, segs[1].rateHz, 1e-9)
        val rows = File(dir, "ring/accel.csv").readLines().drop(1)
        val t = rows.map { it.split(',')[2].toDouble() }
        val n0 = segs[0].samples
        for (i in 1 until n0) assertEquals("even spacing at $i", 1.0 / segs[0].rateHz, t[i] - t[i - 1], 0.0011)
        assertTrue(t[n0] > t[n0 - 1] + 5)                                 //second segment starts after the pause
        assertEquals(t[0], segs[0].startS, 1e-3)
    }

    @Test fun stopWhileWaitingOnChargerEndsQuickly() {
        val ring = FakeRing(charging = true); val ev = Events()
        val (s, _) = session(ring, ev)
        s.start()
        assertTrue(waitFor(2000) { s.state.startsWith("ON CHARGER") })
        val t0 = System.currentTimeMillis()
        finish(s)
        assertEquals("stopped", s.state)
        assertTrue(System.currentTimeMillis() - t0 < 2000)
    }

    @Test fun liveTraceKeepsTheNewestSamplesInOrder() {
        val t = LiveTrace(5)
        val x = FloatArray(10); val y = FloatArray(10); val z = FloatArray(10)
        assertEquals(0, t.snapshot(10, x, y, z))
        for (i in 1..7) t.add(i.toDouble(), -i.toDouble(), 0.5 * i)
        assertEquals(5, t.snapshot(10, x, y, z))              //only the capacity is kept
        assertEquals(listOf(3f, 4f, 5f, 6f, 7f), x.take(5))
        assertEquals(-7f, y[4]); assertEquals(3.5f, z[4])
        assertEquals(2, t.snapshot(2, x, y, z))               //the newest two, oldest first
        assertEquals(listOf(6f, 7f), x.take(2))
        //a recording feeds it
        val ring = FakeRing(); val ev = Events()
        val (s, _) = session(ring, ev)
        s.start()
        assertTrue(waitFor(3000) { s.samples >= 5 })
        finish(s)
        assertTrue(s.live.snapshot(LiveTrace.CAPACITY, FloatArray(600), FloatArray(600), FloatArray(600)) >= 5)
    }
}
