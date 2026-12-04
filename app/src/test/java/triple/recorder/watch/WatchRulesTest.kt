package triple.recorder.watch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import triple.recorder.link.Status
import triple.recorder.link.StreamCount
import triple.recorder.link.WatchLink

/** The engine's decisions at the start, during the recording and at the end of saving, without Android. */
class WatchRulesTest {
    private fun status(state: Int, session: String, message: String = "", counts: List<StreamCount> = emptyList()) =
        Status(WatchLink.VERSION, "1.0.0", "SM-L310", "14", 80, false, state, session, message, 0L, emptyList(), counts, emptyList(), 0L)

    private val counts = listOf(StreamCount(WatchLink.ACCEL, 120, 1_000_000_000L, 2_190_000_000L))

    @Test
    fun aRefusedStartIsToldFromAFailedRecording() {
        //the closed app's listener, or a running app that refused: FAILED for this session, no counts, no RECORDING before
        assertTrue(WatchVerdict.refusedStart(0L, status(WatchLink.FAILED, "s1", WatchText.OPEN_APP)))
        assertTrue(WatchVerdict.refusedStart(0L, status(WatchLink.FAILED, "s1", "The watch has no gyroscope.")))
        //the file was opened and then failed: it has counts, its file is fetched
        assertFalse(WatchVerdict.refusedStart(0L, status(WatchLink.FAILED, "s1", "Could not write the watch file", counts)))
        //it recorded first
        assertFalse(WatchVerdict.refusedStart(5L, status(WatchLink.FAILED, "s1")))
        //no answer at all, or a normal end
        assertFalse(WatchVerdict.refusedStart(0L, null))
        assertFalse(WatchVerdict.refusedStart(0L, status(WatchLink.IDLE, "s1")))
    }

    @Test
    fun theHubStopsWaitingForAWatchThatRecordsOrWhoseStartFailed() {
        val accel = listOf(WatchLink.ACCEL)
        val both = listOf(WatchLink.ACCEL, WatchLink.GYRO)
        //no answer yet, or recording without a sample in every stream asked for: the Hub waits
        assertFalse(WatchVerdict.startSettled(null, accel, failed = false, sendFailed = false, lateAlerted = false))
        assertFalse(WatchVerdict.startSettled(status(WatchLink.RECORDING, "s1"), accel, failed = false, sendFailed = false, lateAlerted = false))
        assertFalse(WatchVerdict.startSettled(status(WatchLink.RECORDING, "s1", counts = counts), both, failed = false, sendFailed = false, lateAlerted = false))
        assertTrue(WatchVerdict.startSettled(status(WatchLink.RECORDING, "s1", counts = counts), accel, failed = false, sendFailed = false, lateAlerted = false))
        //a refused start (the closed app's answer), a start command that did not arrive, or no answer for 10 s: settled,
        //so the other devices get their GO and their stop by duration
        assertTrue(WatchVerdict.startSettled(status(WatchLink.FAILED, "s1", WatchText.OPEN_APP), accel, failed = true, sendFailed = false, lateAlerted = false))
        assertTrue(WatchVerdict.startSettled(null, accel, failed = false, sendFailed = true, lateAlerted = false))
        assertTrue(WatchVerdict.startSettled(null, accel, failed = false, sendFailed = false, lateAlerted = true))
        //a stop on the watch before every stream had a sample
        assertTrue(WatchVerdict.startSettled(status(WatchLink.IDLE, "s1"), both, failed = true, sendFailed = false, lateAlerted = false))
    }

    @Test
    fun theWatchKeepsItsCopyUnlessThePhoneHoldsItOrThereIsNone() {
        //delivered: kept only when DONE did not go out
        assertFalse(WatchVerdict.keptOnWatch(delivered = true, confirmed = true, watchRecorded = true, noSuch = false, stopConfirmed = true))
        assertTrue(WatchVerdict.keptOnWatch(delivered = true, confirmed = false, watchRecorded = true, noSuch = false, stopConfirmed = true))
        //the watch made no file
        assertFalse(WatchVerdict.keptOnWatch(delivered = false, confirmed = false, watchRecorded = false, noSuch = false, stopConfirmed = false))
        //no such file: there is none when the watch had closed the session, it was still open when it had not
        assertFalse(WatchVerdict.keptOnWatch(delivered = false, confirmed = false, watchRecorded = true, noSuch = true, stopConfirmed = true))
        assertTrue(WatchVerdict.keptOnWatch(delivered = false, confirmed = false, watchRecorded = true, noSuch = true, stopConfirmed = false))
        //the fetch failed or was not tried
        assertTrue(WatchVerdict.keptOnWatch(delivered = false, confirmed = false, watchRecorded = true, noSuch = false, stopConfirmed = true))
    }

    @Test
    fun aStatusWithNoSessionMeansTheRecordingAppIsGone() {
        val closed = status(WatchLink.IDLE, "", WatchText.OPEN_APP)
        val restarted = status(WatchLink.IDLE, "")
        assertEquals("the watch app was closed during the recording", WatchText.appGone(closed, recording = true, stopRequested = false, failedAlready = false))
        assertEquals("the watch app stopped during the recording and started again",
            WatchText.appGone(restarted, recording = true, stopRequested = false, failedAlready = false))
        //before the watch recorded (an answer to an earlier status request), after Stop, or with a failure known already
        assertNull(WatchText.appGone(restarted, recording = false, stopRequested = false, failedAlready = false))
        assertNull(WatchText.appGone(restarted, recording = true, stopRequested = true, failedAlready = false))
        assertNull(WatchText.appGone(restarted, recording = true, stopRequested = false, failedAlready = true))
        //a status that names a session (this one or another) is not about a lost app
        assertNull(WatchText.appGone(status(WatchLink.RECORDING, "s1"), recording = true, stopRequested = false, failedAlready = false))
    }

    @Test
    fun whyTheWatchKeepsItsCopy() {
        assertEquals("it was still open there when the phone requested it", WatchText.keptWhy(true, 1, null, false, false))
        assertEquals("the watch app was closed", WatchText.keptWhy(false, 0, "the watch app was closed", false, false))
        assertEquals("the phone has the whole file but could not place it on the session clock", WatchText.keptWhy(false, 1, null, true, false))
        assertEquals("not every sample of it became a row in the CSV files", WatchText.keptWhy(false, 1, null, true, true))
        //the watch app stopped while it recorded: every sample is a row, but the file has no end record
        assertEquals("the file it sent is incomplete, as reported under RESULT above", WatchText.keptWhy(false, 1, null, true, true, fileComplete = false))
        assertEquals("the phone did not receive the complete file", WatchText.keptWhy(false, 3, "timeout", false, false))
        assertTrue(WatchText.KEPT_HINT.contains(WatchText.FETCH_KEPT))
    }
}
