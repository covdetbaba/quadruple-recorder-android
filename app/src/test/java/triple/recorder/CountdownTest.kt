package triple.recorder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The start countdown's numbers: what shows when, and when Record is sent. */
class CountdownTest {
    @Test fun countsDownWholeSeconds() {
        val c = CountdownClock(3, 10_000)
        assertEquals(3, c.remaining(10_000))
        assertEquals(3, c.remaining(10_999))
        assertEquals(2, c.remaining(11_000))
        assertEquals(1, c.remaining(12_000))
        assertEquals(1, c.remaining(12_999))
        assertEquals(0, c.remaining(13_000))
        assertFalse(c.done(12_999))
        assertTrue(c.done(13_000))
        assertEquals(13_000, c.endMs)
    }

    @Test fun aClockBeforeTheStartShowsTheFullCount() {
        val c = CountdownClock(5, 1_000)
        assertEquals(5, c.remaining(0))
        assertEquals(1000, c.nextChangeIn(0))
    }

    @Test fun nextChangeAndFraction() {
        val c = CountdownClock(3, 0)
        assertEquals(1000, c.nextChangeIn(0))
        assertEquals(1f, c.fractionOfSecond(0), 1e-6f)
        assertEquals(750, c.nextChangeIn(250))
        assertEquals(0.75f, c.fractionOfSecond(250), 1e-6f)
        assertEquals(1, c.nextChangeIn(2_999))
        assertEquals(0, c.nextChangeIn(3_000))
        assertEquals(0f, c.fractionOfSecond(3_500), 1e-6f)
    }

    @Test fun everySecondIsShownOnce() {
        //stepping the way the runner does: each number appears once, in order, then the end
        val c = CountdownClock(10, 0)
        var now = 0L
        val shown = ArrayList<Int>()
        while (!c.done(now)) {
            val n = c.remaining(now)
            if (shown.lastOrNull() != n) shown.add(n)
            now += c.nextChangeIn(now)
        }
        assertEquals((10 downTo 1).toList(), shown)
        assertEquals(10_000, now)
    }

    @Test fun choicesAndStoredValues() {
        assertEquals(listOf(0, 3, 5, 10), CountdownClock.CHOICES)
        assertEquals(CountdownClock.CHOICES.size, CountdownClock.LABELS.size)
        assertEquals(0, CountdownClock.clean(-4))
        assertEquals(60, CountdownClock.clean(500))
        assertEquals(5, CountdownClock.clean(5))
        assertEquals(2, CountdownClock.choiceIndex(5))
        assertEquals(3, CountdownClock.choiceIndex(30))
        assertEquals(0, CountdownClock.choiceIndex(-1))
    }

    @Test(expected = IllegalArgumentException::class)
    fun aZeroCountIsRefused() { CountdownClock(0, 0) }

    @Test fun aTapRightAfterRecordDoesNotCancel() {
        //the second tap of a double tap on Record (or a bouncing finger) lands within half a second: ignored
        val c = CountdownClock(10, 5_000)
        assertFalse(c.cancelAllowed(5_000))
        assertFalse(c.cancelAllowed(5_120))
        assertFalse(c.cancelAllowed(5_499))
        assertTrue(c.cancelAllowed(5_500))
        assertTrue(c.cancelAllowed(14_000))
        assertEquals(500L, CountdownClock.CANCEL_GUARD_MS)
        //the guard is the same for a 3 s count
        assertFalse(CountdownClock(3, 0).cancelAllowed(499))
        assertTrue(CountdownClock(3, 0).cancelAllowed(500))
    }

    @Test fun theWakeLockCoversTheCountAndTheStartButNotForever() {
        assertEquals(10_000L + CountdownClock.WAKE_EXTRA_MS, CountdownClock.wakeMs(10))
        assertEquals(3_000L + CountdownClock.WAKE_EXTRA_MS, CountdownClock.wakeMs(3))
        //a stored value out of range is held for at most the longest count
        assertEquals(60_000L + CountdownClock.WAKE_EXTRA_MS, CountdownClock.wakeMs(500))
        assertTrue(CountdownClock.wakeMs(0) > 0)
        for (s in CountdownClock.CHOICES.filter { it > 0 }) assertTrue(CountdownClock.wakeMs(s) > s * 1000L)
    }
}
