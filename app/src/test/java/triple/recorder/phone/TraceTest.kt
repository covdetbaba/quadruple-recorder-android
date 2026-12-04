package triple.recorder.phone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TraceTest {
    private var now = 0L
    private fun trace(capacity: Int = 1000) = Trace("Phone · accel", "g", listOf("x", "y", "z"), capacity, nowNs = { now })

    /** Feeds [seconds] of [hz] events. Each kept point carries its event index in x. Returns the number of events fed. */
    private fun feed(tr: Trace, hz: Double, seconds: Double, startNs: Long = 0L): Int {
        val n = (hz * seconds).toInt()
        val step = (1e9 / hz).toLong()
        for (k in 0 until n) {
            val t = startNs + k * step
            if (tr.tick(t)) tr.push(k.toFloat(), -k.toFloat(), 1f)
            now = t
        }
        return n
    }

    @Test fun thinsFiveHundredHzToAboutOneHundredPoints() {
        val tr = trace()
        tr.expect(500.0)
        feed(tr, 500.0, 4.0)
        assertEquals(500.0, tr.eventHz, 1.0)
        assertEquals(100.0, tr.rateHz, 1.5)
        val out = Array(3) { FloatArray(1000) }
        val n = tr.snapshot(1000, out)
        assertTrue("held $n", n in 395..401)                             //4 s at 100 points/s
        for (i in 1 until n) assertEquals(5f, out[0][i] - out[0][i - 1], 0f)   //every 5th event, oldest first
        assertEquals(1995f, out[0][n - 1], 0f)
        assertEquals(-out[0][n - 1], out[1][n - 1], 0f)
    }

    @Test fun adaptsWithoutExpect() {
        val tr = trace()
        feed(tr, 500.0, 3.0)                                             //first second unthinned, then every 5th
        assertEquals(100.0, tr.rateHz, 1.5)
        val tr2 = trace()
        feed(tr2, 50.0, 3.0)                                             //slow streams are not thinned
        assertEquals(50.0, tr2.rateHz, 1.0)
    }

    @Test fun snapshotLimitsAndWrap() {
        val tr = trace(capacity = 8)
        for (k in 0 until 20) { tr.tick(k * 10_000_000L); tr.push(k.toFloat(), 0f, 0f) }
        val out = Array(3) { FloatArray(16) }
        assertEquals(8, tr.snapshot(16, out))
        for (i in 0 until 8) assertEquals((12 + i).toFloat(), out[0][i], 0f)
        assertEquals(3, tr.snapshot(3, out))
        assertEquals(listOf(17f, 18f, 19f), out[0].take(3))
        assertEquals(0, tr.snapshot(0, out))
        val small = Array(3) { FloatArray(2) }                           //never writes past the caller's arrays
        assertEquals(2, tr.snapshot(8, small))
    }

    @Test fun ageAndRate() {
        val tr = trace()
        assertEquals(Long.MAX_VALUE, tr.ageMs)
        assertEquals(0.0, tr.rateHz, 0.0)
        feed(tr, 100.0, 2.0)
        now += 50_000_000L
        assertEquals(50L, tr.ageMs)
        assertTrue(tr.rateHz > 90)
        now += 3_000_000_000L                                            //nothing for 3 s: no rate
        assertEquals(0.0, tr.rateHz, 0.0)
        assertEquals("g", tr.unit)
        assertEquals(listOf("x", "y", "z"), tr.channels)
    }
}

class TextTest {
    @Test fun readableModels() {
        assertEquals("Galaxy A26", PhoneText.readableModel("samsung", "SM-A266M"))
        assertEquals("Galaxy A54", PhoneText.readableModel("samsung", "SM-A546B"))
        assertEquals("Galaxy M34", PhoneText.readableModel("samsung", "SM-M346B"))
        assertEquals("SM-S921B", PhoneText.readableModel("samsung", "SM-S921B"))
        assertEquals("Pixel 8", PhoneText.readableModel("Google", "Pixel 8"))
        assertEquals("Phone", PhoneText.readableModel(null, ""))
    }

    @Test fun clockCheck() {
        assertEquals(0L, ClockCheck.offset(1_000_000_000L, 1_005_000_000L))           //5 ms latency: same clock
        assertEquals(0L, ClockCheck.offset(2_000_000_000L, 1_999_000_000L))
        assertEquals(5_000_000_000L, ClockCheck.offset(1_000_000_000L, 6_000_000_000L)) //another clock: offset
        assertEquals(-3_000_000_000L, ClockCheck.offset(4_000_000_000L, 1_000_000_000L))
    }

    @Test fun rates() {
        assertEquals("500", PhoneText.hz(499.93))
        assertEquals("12.5", PhoneText.hz(12.5))
        assertEquals("25", PhoneText.hz(25.0))
        assertEquals("0", PhoneText.hz(Double.NaN))
    }
}
