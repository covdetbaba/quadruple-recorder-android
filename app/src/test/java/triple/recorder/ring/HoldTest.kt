package triple.recorder.ring

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList

/** Holding the ring connected between recordings, and Record starting at once on the held link. */
class HoldTest {
    private val fast = Timing(connectTimeoutMs = 500, reconnectTimeoutMs = 500, watchdogMs = 200, batteryWaitMs = 300,
                              chargerPollMs = 40, rssiEveryMs = 100, tickMs = 10, retryPauseMs = 10, keepAliveMs = 50)

    private class Events : SessionEvents, KeeperEvents {
        val lines = CopyOnWriteArrayList<String>()
        @Volatile var lifts = 0
        @Volatile var silents = 0
        override fun info(text: String) { lines.add("I $text") }
        override fun warning(text: String) { lines.add("W $text") }
        override fun ringChanged(s: RingSession) {}
        override fun liftNeeded(s: RingSession) { lifts++ }
        override fun keeperSilent(k: RingKeeper) { silents++ }
    }

    private val ref = RingRef("32:32:46:31:51:03", "COLMI Ring 2")

    private fun waitFor(ms: Long, cond: () -> Boolean): Boolean {
        val until = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < until) { if (cond()) return true; Thread.sleep(10) }
        return cond()
    }

    private fun keeper(ring: FakeRing, ev: Events, t: Timing = fast) = RingKeeper(ref, ring, ev, Any(), t)

    /** A recording on the keeper's link, giving the link back at Stop (as Core does). */
    private fun recording(ring: FakeRing, ev: Events, k: RingKeeper): Pair<RingSession, File> {
        val dir = Files.createTempDirectory("holdtest").toFile()
        val files = RingFiles(File(dir, "ring"), System.nanoTime(), System.currentTimeMillis())
        val s = RingSession(ref, HandoverFactory(ring, k.handOver()), files, ev, Any(), System::nanoTime, fast,
                            keepLink = { t -> k.start(t as? Relay) })
        return s to dir
    }

    @Test fun keeperHoldsTheLinkAndKeepsItBusy() {
        val ring = FakeRing(); val ev = Events()
        val k = keeper(ring, ev)
        k.start()
        assertTrue(waitFor(2000) { k.ready })
        assertEquals(100, k.battery)
        assertEquals(false, k.charging)
        assertEquals("RT12CR2_1.00.02_260929", k.firmware)
        assertTrue(waitFor(2000) { ring.written.count { it == Protocol.hex(Protocol.BATTERY) } >= 5 })
        assertTrue(ring.written.none { it.startsWith("a104") })      //holding never starts the stream
        assertEquals(listOf(false), ring.speeds.toList())             //power-saving interval while held
        assertNull(k.notReadyReason())
        k.release()
        assertEquals(RingKeeper.State.RELEASED, k.state)
        assertFalse(ring.lastLink!!.connected)
        assertEquals(1, ring.connects)
    }

    @Test fun onTheChargerRecordSaysWhyAndNeverStartsByItself() {
        val ring = FakeRing(charging = true); val ev = Events()
        val k = keeper(ring, ev)
        k.start()
        assertTrue(waitFor(2000) { k.state == RingKeeper.State.ON_CHARGER })
        assertTrue(k.notReadyReason()!!.contains("charger"))
        ring.charging = false
        assertTrue(waitFor(2000) { k.ready })
        Thread.sleep(200)
        assertTrue(ring.written.none { it.startsWith("a104") })      //lifting it does not start a recording
        assertTrue(k.confirmReady())
        k.release()
    }

    @Test fun recordRightAfterPuttingItOnTheChargerIsRefused() {
        val ring = FakeRing(); val ev = Events()
        val k = keeper(ring, ev, Timing(batteryWaitMs = 300, keepAliveMs = 60_000))   //the next poll is far off
        k.start()
        assertTrue(waitFor(2000) { k.ready })
        ring.charging = true
        assertFalse(k.confirmReady())                                 //asks the ring now
        assertEquals(RingKeeper.State.ON_CHARGER, k.state)
        assertTrue(k.notReadyReason()!!.contains("charger"))
        k.release()
    }

    @Test fun recordUsesTheHeldLinkAndGivesItBack() {
        val ring = FakeRing(); val ev = Events()
        val k = keeper(ring, ev)
        k.start()
        assertTrue(waitFor(2000) { k.ready })
        val (s, dir) = recording(ring, ev, k)
        assertEquals(RingKeeper.State.RECORDING, k.state)
        s.start()
        assertTrue(waitFor(3000) { s.samples >= 10 })
        assertEquals(1, s.link)
        s.requestStop(); s.join(3000); s.files.close()
        assertTrue(Protocol.hex(Protocol.RAW_OFF) in ring.written)
        assertTrue(waitFor(2000) { k.ready })
        assertEquals(1, ring.connects)                                //no reconnect at Record or at Stop
        assertTrue(ring.lastLink!!.connected)
        assertEquals(listOf(false, true, false), ring.speeds.toList())   //held, streaming, held again
        assertTrue(File(dir, "ring/accel.csv").readLines().size > 10)
        //a second recording on the same link
        val (s2, _) = recording(ring, ev, k)
        s2.start()
        assertTrue(waitFor(3000) { s2.samples >= 5 })
        s2.requestStop(); s2.join(3000); s2.files.close()
        assertTrue(waitFor(2000) { k.ready })
        assertEquals(1, ring.connects)
        k.release()
    }

    @Test fun aDropWhileRecordingStillEndsWithTheRingHeld() {
        val ring = FakeRing(); val ev = Events()
        val k = keeper(ring, ev)
        k.start()
        assertTrue(waitFor(2000) { k.ready })
        ring.dropAfterPackets = 5
        val (s, _) = recording(ring, ev, k)
        s.start()
        assertTrue(waitFor(4000) { s.link == 2 && s.samples >= 10 })
        s.requestStop(); s.join(3000); s.files.close()
        assertTrue(waitFor(2000) { k.ready })
        assertEquals(2, ring.connects)
        assertTrue(ring.lastLink!!.connected)
        k.release()
    }

    @Test fun keeperReconnectsAfterADrop() {
        val ring = FakeRing(); val ev = Events()
        val k = keeper(ring, ev)
        k.start()
        assertTrue(waitFor(2000) { k.ready })
        ring.dropNow()
        assertTrue(waitFor(3000) { ring.connects == 2 && k.ready })
        assertTrue(ev.lines.any { it.startsWith("W") && "link lost" in it })
        k.release()
    }

    @Test fun silentRingAsksForTheChargerOnceThenComesBack() {
        val ring = FakeRing(); val ev = Events()
        val t = Timing(connectTimeoutMs = 300, reconnectTimeoutMs = 300, batteryWaitMs = 300, chargerPollMs = 40,
                       retryPauseMs = 10, silentAlertMs = 500, keepAliveMs = 50)
        val k = keeper(ring, ev, t)
        k.start()
        assertTrue(waitFor(2000) { k.ready })
        ring.atDrop = { ring.awayUntilMs = System.currentTimeMillis() + 1_500 }
        ring.dropNow()
        assertTrue(waitFor(3000) { k.state == RingKeeper.State.UNREACHABLE })
        assertTrue(k.notReadyReason()!!.contains("charger"))
        assertTrue(waitFor(5000) { k.ready })
        assertEquals(1, ev.silents)
        k.release()
    }

    @Test fun handOverWhileStillConnectingGivesNoLinkAndTheRecordingConnects() {
        val ring = FakeRing(); val ev = Events()
        ring.failConnects = 1000
        val k = keeper(ring, ev)
        k.start()
        Thread.sleep(100)
        val held = k.handOver()
        assertNull(held)
        ring.failConnects = 0
        val (s, _) = recording(ring, ev, k)
        s.start()
        assertTrue(waitFor(3000) { s.samples >= 5 })
        s.requestStop(); s.join(3000); s.files.close()
        assertTrue(waitFor(2000) { k.ready })
        assertNotNull(ring.lastLink)
        k.release()
    }
}
