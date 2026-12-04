package triple.recorder.wear

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WakeRenewalTest {

    @Test
    fun renewalComesWellBeforeTheTimeout() {
        assertTrue(SensorRecorder.WAKE_RENEW_MS * 5 <= SensorRecorder.WAKE_TIMEOUT_MS)
        assertFalse(SensorRecorder.wakeRenewDue(1000L, 1000L + SensorRecorder.WAKE_RENEW_MS - 1))
        assertTrue(SensorRecorder.wakeRenewDue(1000L, 1000L + SensorRecorder.WAKE_RENEW_MS))
    }

    @Test
    fun aRecordingLongerThanSixHoursKeepsTheLock() {
        //the lock is taken at the start, and the tick runs about once a second
        var expiresAtMs = SensorRecorder.WAKE_TIMEOUT_MS
        var lastMs = 0L
        var t = 1000L
        while (t <= 8 * 3600 * 1000L) {
            assertTrue("the wake lock ran out at $t ms", t < expiresAtMs)
            if (SensorRecorder.wakeRenewDue(lastMs, t)) {
                lastMs = t
                expiresAtMs = t + SensorRecorder.WAKE_TIMEOUT_MS
            }
            t += 1000L
        }
    }
}
