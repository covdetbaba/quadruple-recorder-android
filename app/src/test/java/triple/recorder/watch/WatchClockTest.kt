package triple.recorder.watch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import triple.recorder.link.Pong
import triple.recorder.link.WatchLink
import triple.recorder.yost.ClockFit
import triple.recorder.yost.ClockSync
import kotlin.math.abs

class WatchClockTest {
    /** Session time zero on the phone clock, and how far the watch clock is ahead of the phone clock. */
    private val t0 = 1_000_000_000_000L
    private val ahead = 123_456_789_012L

    /** The offset ClockSync should hold: watch us minus session us. */
    private val trueOffsetUs = (ahead + t0) / 1000

    @Test
    fun oneTryFromPingAndPong() {
        val t1 = t0 + 2_000_000_000L
        val out = 3_000_000L; val back = 5_000_000L; val held = 1_000_000L
        val rx = t1 + out + ahead
        val tx = rx + held
        val t2 = tx - ahead + back
        val s = WatchClock.sample(t1, t2, rx, tx, t0)!!
        assertEquals(8_000L, s.rttUs)                               //out + back: the watch's own 1 ms is taken off
        assertEquals((t1 + (t2 - t1) / 2 - t0) / 1000, s.atUs)
        //the error is half the difference of the two one-way delays: (3 - 5) / 2 ms
        assertEquals(trueOffsetUs - 1_000L, s.offsetUs)
        assertTrue(abs(s.offsetUs - trueOffsetUs) <= s.rttUs / 2)
    }

    @Test
    fun timesThatMakeNoSenseAreRefused() {
        assertNull(WatchClock.sample(10, 5, 0, 1, 0))               //received before it was sent
        assertNull(WatchClock.sample(0, 10, 5, 1, 0))               //answered before it arrived
        assertNull(WatchClock.sample(0, 10, 0, 20, 0))              //the watch held it longer than the round trip
    }

    @Test
    fun bestOfNKeepsTheShortestRoundTrip() {
        val tries = listOf(WatchClock.Try(100, 1, 9_000), WatchClock.Try(200, 2, 4_000), WatchClock.Try(300, 3, 7_000))
        val b = WatchClock.best(tries)!!
        assertEquals(200L, b.offsetUs); assertEquals(2L, b.atUs); assertEquals(4_000L, b.rttUs); assertEquals(3, b.samples)
        assertNull(WatchClock.best(emptyList()))
    }

    /** A watch that answers through the pong box: delays per try, every third ping lost. */
    @Test
    fun burstAgainstASimulatedWatch() {
        val box = PongBox()
        var phone = t0 + 5_000_000_000L
        val outMs = longArrayOf(9, 4, 12, 2, 30, 6, 3, 8, 15, 5, 2, 11, 7, 4, 9, 20, 3, 6, 10, 2)
        val backMs = longArrayOf(7, 5, 3, 9, 2, 8, 4, 2, 6, 5, 3, 1, 9, 6, 2, 4, 8, 3, 5, 2)
        var i = 0
        val sent = ArrayList<Int>()
        val tries = ClockBurst(tries = 20, spacingMs = 0, timeoutMs = 30).run(box, t0, now = { phone },
            send = { token ->
                val k = i++
                sent.add(k)
                if (k % 3 != 0) {
                    val rx = token + outMs[k] * 1_000_000L + ahead
                    val tx = rx + 400_000L
                    val t2 = tx - ahead + backMs[k] * 1_000_000L
                    box.offer(Pong(WatchLink.VERSION, token + 1, rx, tx), t2)    //a late answer to another ping: dropped
                    box.offer(Pong(WatchLink.VERSION, token, rx, tx), t2)
                }
                phone += 50_000_000L
                true
            })
        assertEquals(20, sent.size)
        assertEquals(13, tries.size)                                 //every third try (0, 3, 6 and so on to 18) was lost
        val best = WatchClock.best(tries)!!
        //the shortest out + back among the answered tries: try 10 (2 + 3 ms) or try 19 (2 + 2 ms)
        assertEquals(4_000L, best.rttUs)
        assertEquals(trueOffsetUs, best.offsetUs)                    //equal delays: no error at all
        assertEquals(13, best.samples)
    }

    @Test
    fun burstGivesUpWhenTheWatchNeverAnswers() {
        val box = PongBox()
        var n = 0
        val tries = ClockBurst(tries = 20, spacingMs = 0, timeoutMs = 10, giveUpAfter = 5)
            .run(box, t0, now = { t0 }, send = { n++; true })
        assertTrue(tries.isEmpty())
        assertEquals(5, n)
    }

    @Test
    fun burstEndsWhenCancelled() {
        val box = PongBox()
        var n = 0
        ClockBurst(tries = 20, spacingMs = 0, timeoutMs = 10).run(box, t0, now = { t0 }, send = { n++; true }, cancel = { n >= 2 })
        assertEquals(2, n)
    }

    @Test
    fun phoneTimeOfAWatchTimestampWithDrift() {
        //the watch runs 50 ppm fast: offset o(t) = o1 + k (t - m1)
        val k = 50e-6
        val o1 = 987_654_321L
        val m1 = 2_000_000L
        val m2 = 602_000_000L                                         //10 min later
        val o2 = o1 + Math.round(k * (m2 - m1))
        val fit = ClockFit(ClockSync(o1, m1, 3_000, 20), ClockSync(o2, m2, 3_000, 20))
        assertEquals(50.0, fit.driftPpm!!, 1e-6)
        for (tUs in longArrayOf(0L, 1_234_567L, 300_000_000L, 601_999_999L)) {
            val watchUs = tUs + o1 + Math.round(k * (tUs - m1))
            val watchNs = watchUs * 1000 + 789                         //a part below 1 us is kept
            val p = WatchClock.phoneNs(fit, t0, watchNs)
            assertEquals("t = $tUs us", (t0 + tUs * 1000 + 789).toDouble(), p.toDouble(), 1000.0)
        }
        //no drift: exact to the nanosecond
        val flat = ClockFit(ClockSync(o1, m1, 3_000, 20), null)
        assertEquals(t0 + 5_000_000_123L, WatchClock.phoneNs(flat, t0, (5_000_000L + o1) * 1000 + 123))
    }

    @Test
    fun fitUsesWhatWasMeasured() {
        val a = ClockSync(1000, 1_000_000, 2000, 20)
        val b = ClockSync(1100, 61_000_000, 2000, 20)
        val r = ClockSync(1500, 30_000_000, 0, 30)
        assertTrue(WatchClock.fit(a, b, r).start === a)
        assertNotNull(WatchClock.fit(a, b, r).end)
        assertTrue(WatchClock.fit(null, b, r).start === b)             //the stop measurement alone: constant offset
        assertNull(WatchClock.fit(null, b, r).end)
        assertTrue(WatchClock.fit(null, null, r).start === r)
        assertNull(WatchClock.fit(null, null, null).start)
        //rough: from a status message made at watch time w that arrived at phone time rx
        val rough = WatchClock.rough(t0 + 3_000_000_000L, ahead + t0 + 3_000_000_000L - 7_000_000L, t0, 4)
        assertEquals(trueOffsetUs - 7_000L, rough.offsetUs)          //too small by the one-way delay (7 ms)
        assertEquals(3_000_000L, rough.atUs)
        assertEquals(4, rough.samples)
    }

    @Test
    fun liveOffsetIsTheSmallestRecentDelay() {
        val lo = LiveOffset(window = 4, staleNs = 1_000_000_000L)
        assertNull(lo.offsetNs())
        val d = 50_000L
        lo.add(1_000_000L + d + 9_000, 1_000_000L)
        lo.add(1_100_000L + d + 2_000, 1_100_000L)
        lo.add(1_200_000L + d + 40_000, 1_200_000L)
        assertEquals(d + 2_000, lo.offsetNs())
        //the window moves on: after four more messages the old smallest value is gone
        for (i in 0 until 4) lo.add(2_000_000L + i * 100_000L + d + 5_000, 2_000_000L + i * 100_000L)
        assertEquals(d + 5_000, lo.offsetNs())
        //a long silence (the watch may have restarted): the old values are dropped
        lo.add(5_000_000_000L, 10L)
        assertEquals(5_000_000_000L - 10L, lo.offsetNs())
    }

    @Test
    fun pongBoxWaitsOnlyForItsToken() {
        val box = PongBox()
        box.expect(42)
        box.offer(Pong(1, 41, 0, 0), 5)
        assertNull(box.await(5))
        val t = Thread { Thread.sleep(20); box.offer(Pong(1, 42, 7, 8), 99) }
        t.start()
        val got = box.await(2000)!!
        assertEquals(42L, got.first.token); assertEquals(99L, got.second)
        t.join()
    }
}
