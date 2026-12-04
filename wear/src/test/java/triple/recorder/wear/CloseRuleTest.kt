package triple.recorder.wear

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import triple.recorder.link.WatchLink

class CloseRuleTest {

    @Test
    fun closeIsOffWhileRecordingStoppingOrSending() {
        assertFalse(CloseRule.enabled(WatchLink.RECORDING, sending = false))
        assertFalse(CloseRule.enabled(WatchLink.STOPPING, sending = false))
        //the phone is fetching the file: closing would cut the transfer
        assertFalse(CloseRule.enabled(WatchLink.IDLE, sending = true))
        assertFalse(CloseRule.enabled(WatchLink.FAILED, sending = true))
        assertTrue(CloseRule.enabled(WatchLink.IDLE, sending = false))
        assertTrue(CloseRule.enabled(WatchLink.FAILED, sending = false))
    }

    @Test
    fun nothingKeptClosesAtTheFirstTap() {
        assertTrue(CloseRule.closes(lastKept = false, warnedAtMs = 0L, nowMs = 10_000L))
    }

    @Test
    fun aKeptRecordingAsksForASecondTap() {
        val first = 100_000L
        //the first tap only warns
        assertFalse(CloseRule.closes(lastKept = true, warnedAtMs = 0L, nowMs = first))
        assertTrue(CloseRule.warned(first, first + 1000))
        //a second tap soon after closes
        assertTrue(CloseRule.closes(lastKept = true, warnedAtMs = first, nowMs = first + 1500))
        assertTrue(CloseRule.closes(lastKept = true, warnedAtMs = first, nowMs = first + CloseRule.CONFIRM_MS))
        //a tap long after warns again
        assertFalse(CloseRule.warned(first, first + CloseRule.CONFIRM_MS + 1))
        assertFalse(CloseRule.closes(lastKept = true, warnedAtMs = first, nowMs = first + CloseRule.CONFIRM_MS + 1))
        //a time before the warning (a clock that went back) is no confirmation
        assertFalse(CloseRule.closes(lastKept = true, warnedAtMs = first, nowMs = first - 1))
    }
}
