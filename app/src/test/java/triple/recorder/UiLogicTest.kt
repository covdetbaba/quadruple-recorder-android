package triple.recorder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Mark labels, the touch lock's rules and the words on the Recordings screen. */
class UiLogicTest {
    @Test fun markLabelsAreOneSafeLine() {
        assertEquals("mark", MarkLabels.clean(null))
        assertEquals("mark", MarkLabels.clean("  \n "))
        assertEquals("tap at L 4", MarkLabels.clean("tap at L,4"))
        assertEquals("walk start pier 2", MarkLabels.clean("walk start\npier 2"))
        assertEquals("a b", MarkLabels.clean("a;\"b\""))
        assertEquals(32, MarkLabels.clean("x".repeat(80)).length)
        assertTrue(MarkLabels.PRESETS.all { MarkLabels.clean(it) == it })
        assertEquals("tap (hammer tap)", MarkLabels.describe("tap"))
        assertEquals("walk end", MarkLabels.describe("walk end"))
    }

    @Test fun touchLockComesOnOncePerRecording() {
        assertTrue(TouchLockRule.autoLock(true, true, "s1", ""))
        //unlocked by hand during s1: not locked again by the next screen update
        assertFalse(TouchLockRule.autoLock(true, true, "s1", "s1"))
        assertTrue(TouchLockRule.autoLock(true, true, "s2", "s1"))
        assertFalse(TouchLockRule.autoLock(false, true, "s2", ""))
        assertFalse(TouchLockRule.autoLock(true, false, "s2", ""))
        assertFalse(TouchLockRule.autoLock(true, true, null, ""))
        assertTrue(TouchLockRule.stays(true, true))
        assertFalse(TouchLockRule.stays(true, false))
        assertFalse(TouchLockRule.stays(false, true))
    }

    @Test fun durations() {
        assertEquals("0:00", Fmt.duration(0.0))
        assertEquals("0:00", Fmt.duration(-3.0))
        assertEquals("0:00", Fmt.duration(Double.NaN))
        assertEquals("0:45", Fmt.duration(45.9))
        assertEquals("12:03", Fmt.duration(723.0))
        assertEquals("1:02:03", Fmt.duration(3723.0))
    }

    @Test fun numbersAndCounts() {
        assertEquals("100", Fmt.num(100.0))
        assertEquals("62.5", Fmt.num(62.5))
        assertEquals("1 mark", Fmt.count(1, "mark"))
        assertEquals("3 marks", Fmt.count(3, "mark"))
        assertEquals("0 files", Fmt.count(0, "file"))
        assertEquals("synced: 6001 rows from t = 0 · 100 Hz", Fmt.syncLine(6001, 100.0))
    }

    @Test fun sessionTitles() {
        assertEquals("bridge1_walk_run03" to "2026-11-27 16:05:12", Fmt.sessionTitle("2026-11-27_16-05-12_bridge1_walk_run03"))
        assertEquals("2026-11-27 16:05:12" to "2026-11-27 16:05:12", Fmt.sessionTitle("2026-11-27_16-05-12"))
        assertEquals("recovered" to "2026-11-27 16:05:12", Fmt.sessionTitle("2026-11-27_16-05-12_recovered"))
        val other = Fmt.sessionTitle("my_folder")
        assertEquals("my_folder", other.first)
        assertNull(other.second)
    }
}
