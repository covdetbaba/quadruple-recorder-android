package triple.recorder.ring

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import triple.recorder.SessionContext
import triple.recorder.Tone
import java.nio.file.Files

/** Two rings of one model: each gets its own synchronized file, named after its folder (name + address digits). */
class RingSyncLabelTest {
    private val fast = Timing(connectTimeoutMs = 500, reconnectTimeoutMs = 500, watchdogMs = 1000, batteryWaitMs = 300,
                              chargerPollMs = 40, rssiEveryMs = 100, tickMs = 10, retryPauseMs = 10, keepAliveMs = 50)
    private val addrA = "32:32:46:31:51:03"
    private val addrB = "32:32:46:31:62:A4"
    private val name = "COLMI Ring 2"

    private fun waitFor(ms: Long, cond: () -> Boolean): Boolean {
        val until = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < until) { if (cond()) return true; Thread.sleep(10) }
        return cond()
    }

    /** Patched firmware Stage G (1.01.13): every sample once at 100 Hz, 20 per 200 ms tick. */
    private fun stageG(): FakeRing = FakeRing(periodMs = 200).apply { a2 = true; a2Subtype = 0x16; perTick = 20; fw = "RT12CR2_1.01.13_260929" }

    @Test fun twoRingsOfOneModelGetTwoSyncLabels() {
        val a = stageG(); val b = stageG()
        val both = object : TransportFactory {
            override fun connect(ref: RingRef, timeoutMs: Long, waitForAdvert: Boolean, onPacket: (ByteArray, Long) -> Unit,
                                 onDown: () -> Unit, cancel: () -> Boolean): RingTransport =
                (if (ref.address == addrA) a else b).connect(ref, timeoutMs, waitForAdvert, onPacket, onDown, cancel)
        }
        val ev = FakeEvents()
        val settings = RingSettings().apply { pauseHr = false }
        val e = RingEngine(ev, RingEngine.Deps({ both }, System::nanoTime, { FakePrefs() }, { settings }, { emptyList() }, { fast }))
        assertTrue(e.offer(addrA, name, -55))
        assertTrue(e.offer(addrB, name, -60))
        e.connect()
        assertTrue("never ready: ${e.statuses()}", waitFor(5000) { e.statuses().size == 2 && e.statuses().all { it.tone == Tone.READY } })
        val sc = SessionContext("2026-11-27_16-05-12_two", Files.createTempDirectory("tworings").toFile(), System.nanoTime(), System.currentTimeMillis(), ev)
        assertNull(e.start(sc))
        assertTrue(waitFor(5000) { e.allRecording })
        assertTrue(waitFor(5000) { e.dataSeconds >= 1.0 })
        e.requestStop()
        val report = e.finish(sc) {}
        assertEquals(listOf("ring_COLMI_Ring_2_5103", "ring_COLMI_Ring_2_62A4"), report.sources.map { it.label }.sorted())
        assertEquals(2, report.sources.map { it.file.canonicalPath }.distinct().size)
        e.disconnect()
    }
}
