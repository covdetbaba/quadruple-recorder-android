package triple.recorder.ring

import triple.recorder.Kind
import triple.recorder.SessionContext
import triple.recorder.Tone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** The ring engine as the Hub drives it: scan, connect, record, stop, finish, on fake rings. */
class RingEngineTest {
    private val fast = Timing(connectTimeoutMs = 500, reconnectTimeoutMs = 500, watchdogMs = 1000, batteryWaitMs = 300,
                              chargerPollMs = 40, rssiEveryMs = 100, tickMs = 10, retryPauseMs = 10, keepAliveMs = 50)
    private val addr = "32:32:46:31:51:03"
    private val name = "COLMI Ring 2"

    private fun waitFor(ms: Long, cond: () -> Boolean): Boolean {
        val until = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < until) { if (cond()) return true; Thread.sleep(10) }
        return cond()
    }

    private fun engine(ring: TransportFactory, ev: FakeEvents, prefs: FakePrefs = FakePrefs(),
                       settings: RingSettings = RingSettings().apply { pauseHr = false },
                       bonded: List<RingRef> = emptyList(), timing: Timing = fast) =
        RingEngine(ev, RingEngine.Deps({ ring }, System::nanoTime, { prefs }, { settings }, { bonded }, { timing }))

    private fun session(ev: FakeEvents): SessionContext {
        val dir = Files.createTempDirectory("ringengine").toFile()
        return SessionContext("2026-11-27_16-05-12_test", dir, System.nanoTime(), System.currentTimeMillis(), ev)
    }

    /** Patched firmware Stage C/G (1.01.13): every sample once at 100 Hz, 20 per 200 ms tick. */
    private fun stageG(): FakeRing = FakeRing(periodMs = 200).apply {
        a2 = true; a2Subtype = 0x16; perTick = 20; fw = "RT12CR2_1.01.13_260929"
    }

    private fun status(e: RingEngine) = e.statuses().first { it.id == addr }

    private fun ringDir(sc: SessionContext) = File(File(sc.dir, "raw/ring"), "COLMI_Ring_2_5103")

    private fun connectReady(e: RingEngine) {
        assertTrue(e.offer(addr, name, -55))
        e.connect()
        assertTrue("never ready: ${status(e)}", waitFor(3000) { status(e).tone == Tone.READY })
    }

    @Test fun recordsLosslesslyAndHoldsTheRingAgain() {
        val ring = stageG(); val ev = FakeEvents()
        val e = engine(ring, ev)
        assertFalse(e.offer("AA:BB:CC:DD:EE:FF", "YL-TSS-0716", -50))      //not a ring
        assertFalse(e.active)
        assertTrue(e.offer(addr, name, -55))
        assertTrue(e.active)
        assertEquals(Tone.OFF, status(e).tone)
        assertEquals("found", status(e).state)
        assertEquals(-55, status(e).rssi)
        assertTrue(e.notReadyReason()!!.contains("Press Connect"))
        e.connect()
        assertTrue(e.connected)
        assertTrue(waitFor(3000) { status(e).tone == Tone.READY })
        val idle = status(e)
        assertEquals("ready", idle.state)
        assertEquals("fw 1.01.13 · 100 Hz", idle.detail)
        assertEquals(100, idle.battery)
        assertEquals(false, idle.charging)
        assertNull(e.notReadyReason())
        assertNull(e.live())

        ring.foreignNext = true                       //the first tick still has the ring's own chip setup
        val sc = session(ev)
        val t0 = System.currentTimeMillis()
        assertNull(e.start(sc))
        assertTrue("start took ${System.currentTimeMillis() - t0} ms", System.currentTimeMillis() - t0 < 1000)
        assertTrue(waitFor(4000) { e.allRecording })
        assertTrue(waitFor(4000) { e.dataSeconds >= 1.5 })
        val rec = status(e)
        assertEquals(Tone.RECORDING, rec.tone)
        assertEquals("recording", rec.state)
        assertTrue(rec.detail, rec.detail.matches(Regex("""\d+ samples · [\d.]+ Hz · 0 missed""")))
        assertEquals("A recording is running.", e.notReadyReason())
        assertNotNull(e.start(sc))                    //never twice
        val live = e.live()!!
        assertEquals("$name · accel", live.title)
        assertEquals("g", live.unit)
        assertEquals(listOf("x", "y", "z"), live.channels)
        val out = Array(3) { FloatArray(600) }
        assertTrue(live.snapshot(600, out) > 50)
        assertTrue(live.ageMs < 2000)
        assertTrue(e.live() === live)                 //the same source while the same ring records

        e.requestStop()
        val steps = ArrayList<String>()
        val report = e.finish(sc) { steps.add(it) }
        assertTrue(steps.isNotEmpty())
        assertTrue(report.ok)
        assertEquals(Kind.RING, report.kind)
        assertEquals(report.summary + "\n" + report.details, true, report.lossless)
        assertTrue(report.summary, report.summary.matches(Regex("""COLMI Ring 2: \d+ samples · \d+\.\d\d Hz · 0 missed · 23 left out at start""")))
        assertTrue(report.details.contains("verdict: lossless"))
        assertTrue(report.details.contains("requested rate 100 Hz"))

        //files under the session's ring folder, re-timed evenly at the measured rate
        val dir = ringDir(sc)
        val rows = File(dir, "accel.csv").readLines().drop(1)
        assertTrue(rows.size > 100)
        val t = rows.map { it.split(',')[2].toDouble() }
        assertTrue(t.zipWithNext().all { (a, b) -> b > a })
        assertEquals(24L, rows[0].split(',')[14].toLong())          //seq: 20 + 3 left out before it
        //the default is the accelerometer only (optical and packet files are off unless chosen in Settings)
        assertFalse(File(dir, "optical.csv").exists() || File(dir, "packets.csv").exists())
        val info = File(dir, "info.txt").readText()
        assertTrue(info.contains("verdict: lossless (23 samples left out at the start"))
        assertTrue(info.contains("session: ${sc.name}"))
        assertTrue(info.contains("x_g, y_g, z_g = acceleration in g"))
        assertFalse(File(dir, "accel.csv.retime").exists())

        //idle again: no live chart, the same link held, ready for the next Record
        assertNull(e.live())
        assertFalse(e.allRecording)
        assertTrue(waitFor(3000) { status(e).tone == Tone.READY })
        assertEquals(1, ring.connects)
        assertTrue(ring.lastLink!!.connected)
        assertTrue(Protocol.hex(Protocol.RAW_OFF) in ring.written)

        //a second recording on the same held link
        val sc2 = session(ev)
        assertNull(e.start(sc2))
        assertTrue(waitFor(4000) { e.allRecording })
        e.requestStop()
        val r2 = e.finish(sc2) {}
        assertTrue(r2.ok)
        assertEquals(1, ring.connects)
        e.disconnect()
        assertFalse(e.connected)
        assertTrue(waitFor(2000) { !ring.lastLink!!.connected })
    }

    @Test fun heartRateLogIsPausedForTheRecordingAndPutBack() {
        val ring = stageG(); val hr = HrRing(ring); val ev = FakeEvents(); val prefs = FakePrefs()
        val e = engine(hr, ev, prefs, RingSettings().apply { pauseHr = true })
        connectReady(e)
        val sc = session(ev)
        assertNull(e.start(sc))
        assertTrue(waitFor(4000) { e.allRecording })
        assertTrue(hr.writes.any { it.startsWith("6a0100") })              //real-time measurement stopped
        assertTrue(hr.writes.any { it.startsWith("160202" + "1e00") })     //log off, interval 30 min kept
        assertFalse(hr.logOn)
        assertEquals("1e00", prefs.map[addr])                              //on disk while it is paused
        assertTrue(prefs.commits >= 1)
        e.requestStop()
        val report = e.finish(sc) {}
        assertTrue(report.details.contains("heart-rate log: paused"))
        assertTrue(File(ringDir(sc), "info.txt").readText().contains("heart-rate log: paused during this recording"))
        assertTrue(waitFor(3000) { hr.logOn })                             //put back once the ring is held again
        assertTrue(hr.writes.any { it.startsWith("160201" + "1e00") })
        assertTrue(waitFor(2000) { !prefs.map.containsKey(addr) })
        assertTrue(ev.lines.any { "heart-rate log restored" in it })
        e.disconnect()
    }

    @Test fun aLogLeftPausedByAKilledAppIsPutBackAtConnect() {
        val ring = stageG(); val hr = HrRing(ring); val ev = FakeEvents(); val prefs = FakePrefs()
        hr.logOn = false; hr.interval = 0
        prefs.map[addr] = "3c00"                                           //a recording paused a 60 min log, then died
        val e = engine(hr, ev, prefs)
        connectReady(e)
        assertTrue(waitFor(3000) { hr.logOn })
        assertEquals(60, hr.interval)
        assertTrue(waitFor(2000) { !prefs.map.containsKey(addr) })
        e.disconnect()
    }

    @Test fun onTheChargerRecordIsRefusedAndNothingStarts() {
        val ring = stageG().apply { charging = true }; val ev = FakeEvents()
        val e = engine(ring, ev)
        e.offer(addr, name, -55)
        e.connect()
        assertTrue(waitFor(3000) { status(e).tone == Tone.WARN })
        assertEquals("on charger: lift it", status(e).state)
        assertTrue(e.notReadyReason()!!.contains("Lift it off, then press Record"))
        val sc = session(ev)
        assertTrue(e.start(sc)!!.contains("charger"))
        assertFalse(File(sc.dir, "raw/ring").exists())
        assertFalse(e.allRecording)
        assertNull(e.live())
        assertTrue(ring.written.none { it.startsWith("a104") })
        //lifted: ready
        ring.charging = false
        assertTrue(waitFor(3000) { status(e).tone == Tone.READY })
        e.disconnect()
    }

    @Test fun recordRightAfterPuttingItOnTheChargerIsRefused() {
        val ring = stageG(); val ev = FakeEvents()
        val e = engine(ring, ev, timing = Timing(batteryWaitMs = 300, keepAliveMs = 60_000))   //the next poll is far off
        connectReady(e)
        ring.charging = true
        val sc = session(ev)
        assertTrue(e.start(sc)!!.contains("charger"))                      //asked the ring at Record
        assertFalse(File(sc.dir, "raw/ring").exists())
        assertEquals(Tone.WARN, status(e).tone)
        e.disconnect()
    }

    @Test fun pairedRingsAreListedWithoutAScan() {
        val ring = stageG(); val ev = FakeEvents()
        val e = engine(ring, ev, bonded = listOf(RingRef(addr, name)))
        assertTrue(e.offer("11:22:33:44:55:66", "R02_6655", -70))
        e.scanStarted()
        val list = e.statuses()
        assertEquals(listOf("11:22:33:44:55:66", addr), list.map { it.id })   //in the order found
        assertEquals("paired with this phone", list[1].detail)
        assertTrue(list.all { it.chosen })
        e.scanStarted()
        assertTrue(e.offer(addr, name, -48))                                 //seen again: refreshed, not doubled
        assertEquals(2, e.statuses().size)
        assertEquals(-48, status(e).rssi)
        //Connect without a scan picks up the paired ring
        val e2 = engine(ring, ev, bonded = listOf(RingRef(addr, name)))
        e2.connect()
        assertTrue(e2.active)
        assertTrue(waitFor(3000) { status(e2).tone == Tone.READY })
        e2.disconnect()
    }

    @Test fun leavingARingOutLetsItGoAndTakingItBackHoldsIt() {
        val ring = stageG(); val ev = FakeEvents()
        val e = engine(ring, ev)
        connectReady(e)
        e.choose(addr, false)
        assertFalse(e.active)
        assertFalse(status(e).chosen)
        assertTrue(waitFor(2000) { !e.connected && !ring.lastLink!!.connected })
        e.choose(addr, true)
        assertTrue(e.connected)
        assertTrue(waitFor(3000) { status(e).tone == Tone.READY })
        assertEquals(2, ring.connects)
        //a ring first found while connected waits to be tapped in
        assertTrue(e.offer("11:22:33:44:55:66", "R02_6655", -70))
        assertFalse(e.statuses().first { it.id == "11:22:33:44:55:66" }.chosen)
        assertNull(e.notReadyReason())
        e.disconnect()
    }

    @Test fun aLinkDropMakesTheRecordingLossy() {
        val ring = stageG(); val ev = FakeEvents()
        val e = engine(ring, ev)
        connectReady(e)
        val sc = session(ev)
        ring.dropAfterPackets = 8
        assertNull(e.start(sc))
        assertTrue(waitFor(5000) { ring.connects >= 2 })
        assertTrue(waitFor(4000) { status(e).detail.contains("1 drop") && e.dataSeconds > 1.0 })
        e.requestStop()
        val report = e.finish(sc) {}
        assertEquals(false, report.lossless)
        assertTrue(report.summary, report.summary.contains("1 drop(s)"))
        assertTrue(report.details.contains("SAMPLES LOST"))
        assertTrue(waitFor(3000) { status(e).tone == Tone.READY })
        e.disconnect()
    }

    @Test fun putOnTheChargerMidRecordingAlertsToLiftIt() {
        val ring = stageG(); val ev = FakeEvents()
        val e = engine(ring, ev, timing = Timing(connectTimeoutMs = 500, reconnectTimeoutMs = 500, watchdogMs = 300,
            batteryWaitMs = 300, chargerPollMs = 40, rssiEveryMs = 100, tickMs = 10, retryPauseMs = 10, keepAliveMs = 50))
        connectReady(e)
        val sc = session(ev)
        assertNull(e.start(sc))
        assertTrue(waitFor(4000) { e.allRecording })
        ring.charging = true
        assertTrue(waitFor(5000) { ev.alerts.any { "Lift it off the charger now" in it } })
        assertEquals(Tone.WARN, status(e).tone)
        assertEquals("on charger: lift it", status(e).state)
        Thread.sleep(1500)                                                 //a real gap in the data
        val before = e.dataSeconds
        ring.charging = false
        assertTrue(waitFor(5000) { status(e).tone == Tone.RECORDING && e.dataSeconds > before + 0.5 })
        e.requestStop()
        val report = e.finish(sc) {}
        assertEquals(false, report.lossless)                               //the pause split the recording
        e.disconnect()
    }

    @Test fun alertsOffInSettingsOnlyWarn() {
        val ring = stageG(); val ev = FakeEvents()
        val e = engine(ring, ev, settings = RingSettings().apply { pauseHr = false; alerts = false },
            timing = Timing(connectTimeoutMs = 500, reconnectTimeoutMs = 500, watchdogMs = 300, batteryWaitMs = 300,
                chargerPollMs = 40, rssiEveryMs = 100, tickMs = 10, retryPauseMs = 10, keepAliveMs = 50))
        connectReady(e)
        val sc = session(ev)
        assertNull(e.start(sc))
        assertTrue(waitFor(4000) { e.allRecording })
        ring.charging = true
        assertTrue(waitFor(5000) { ev.lines.any { it.startsWith("W") && "Lift it off the charger now" in it } })
        assertTrue(ev.alerts.isEmpty())
        ring.charging = false
        e.requestStop()
        e.finish(sc) {}
        e.disconnect()
    }

    @Test fun stopRightAfterRecordGivesEveryRingBack() {
        val ring = stageG(); val hr = HrRing(ring); val ev = FakeEvents(); val prefs = FakePrefs()
        val e = engine(hr, ev, prefs, RingSettings().apply { pauseHr = true })
        connectReady(e)
        val sc = session(ev)
        assertNull(e.start(sc))
        e.requestStop()                                                    //before the stream could start
        val t0 = System.currentTimeMillis()
        val report = e.finish(sc) {}
        assertTrue("finish took ${System.currentTimeMillis() - t0} ms", System.currentTimeMillis() - t0 < 5000)
        assertTrue(report.ok)
        assertEquals(false, report.lossless)
        assertTrue(waitFor(3000) { status(e).tone == Tone.READY })
        assertTrue(waitFor(3000) { hr.logOn })
        assertTrue(waitFor(2000) { !prefs.map.containsKey(addr) })
        Thread.sleep(300)
        assertFalse(ring.lastLink!!.let { (it.streaming) })                //no stream left running
        e.disconnect()
    }

    @Test fun finishWithoutARecordingSaysSo() {
        val e = engine(stageG(), FakeEvents())
        val r = e.finish(session(FakeEvents())) {}
        assertFalse(r.ok)
        assertNull(r.lossless)
    }

    @Test fun firmwareAndVerdictHelpers() {
        assertEquals("1.01.13", shortFirmware("RT12CR2_1.01.13_260929"))
        assertEquals("1.00.99", shortFirmware("RT12CR2_1.00.99_260929"))
        assertNull(shortFirmware(null))
        assertEquals("odd", shortFirmware(" odd "))
        assertEquals("fw 1.01.13 · 100 Hz", firmwareDetail("RT12CR2_1.01.13_260929", 100.0))
        assertEquals("fw 1.00.99 · 25 Hz", firmwareDetail("RT12CR2_1.00.99_260929", 25.0))
        assertEquals("fw 1.00.97 · 100 Hz", firmwareDetail("RT12CR2_1.00.97_260929", 25.0))
        assertEquals("fw 1.00.93 · 25 Hz", firmwareDetail("RT12CR2_1.00.93_260929", 100.0))
        assertEquals("fw 1.00.02 · stock firmware, about 1 sample/s", firmwareDetail("RT12CR2_1.00.02_260929", 100.0))
        assertEquals("", firmwareDetail(null, 100.0))
        assertEquals("COLMI_Ring_2_5103", RingEngine.folderName(RingRef(addr, name)))

        val ok = verdict(1000, true, 0, 0, 1, 23, 24)
        assertEquals(true, ok.lossless); assertEquals(23L, ok.leftAtStart); assertEquals(0L, ok.leftLater)
        val gap = verdict(1000, true, 0, 0, 2, 46, 24)                       //23 at the start, 23 later: a gap
        assertEquals(false, gap.lossless); assertEquals(23L, gap.leftLater)
        assertEquals(false, verdict(1000, true, 3, 0, 1, 0, 1).lossless)
        assertEquals(false, verdict(1000, true, 0, 1, 1, 0, 1).lossless)
        assertEquals(false, verdict(0, true, 0, 0, 0, 0, null).lossless)
        assertNull(verdict(60, false, 0, 0, 0, 0, 1).lossless)               //stock firmware: not checkable
        assertNull(verdict(1000, true, 0, 0, null, 0, 1).lossless)           //re-timing failed
        assertTrue(verdictText(gap).startsWith("SAMPLES LOST: 2 segments"))
    }
}
