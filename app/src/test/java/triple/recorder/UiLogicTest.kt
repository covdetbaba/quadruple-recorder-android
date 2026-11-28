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

    @Test fun overTheLockScreenFromTheCountdownUntilSaved() {
        //the countdown already counts: the screen may go off during it, and the recording then starts behind the lock screen
        assertTrue(LockScreenRule.over(enabled = true, idle = true, counting = true))
        //starting, recording and saving
        assertTrue(LockScreenRule.over(enabled = true, idle = false, counting = false))
        //between recordings the lock screen stays
        assertFalse(LockScreenRule.over(enabled = true, idle = true, counting = false))
        //switched off in Settings: never
        assertFalse(LockScreenRule.over(enabled = false, idle = false, counting = false))
        assertFalse(LockScreenRule.over(enabled = false, idle = true, counting = true))
    }

    @Test fun theCardSaysWhatHappenedToTheSynchronizedFiles() {
        assertEquals("synced: 6001 rows from t = 0 · 100 Hz", Fmt.syncCard(6001, 100.0, 0, null))
        assertEquals("synced: 6001 rows from t = 0 · 100 Hz · 1 problem", Fmt.syncCard(6001, 100.0, 1, null))
        assertEquals("synced: 6001 rows from t = 0 · 100 Hz · 3 problems", Fmt.syncCard(6001, 100.0, 3, null))
        assertEquals("synced files: not written: the devices recorded together for too short a time",
            Fmt.syncCard(null, 0.0, 0, "not written: the devices recorded together for too short a time"))
        //written, or switched off: nothing about a note
        assertNull(Fmt.syncCard(null, 0.0, 0, null))
        assertNull(Fmt.syncCard(null, 0.0, 0, "  "))
        assertEquals("synced: 10 rows from t = 0 · 50 Hz", Fmt.syncCard(10, 50.0, 0, "ignored when written"))
    }

    @Test fun theDetailsSayWhyNothingWasWritten() {
        assertEquals("Not written: the devices recorded together for too short a time.",
            Fmt.syncNotWritten("not written: the devices recorded together for too short a time"))
        assertEquals("Not written: out of memory.", Fmt.syncNotWritten("out of memory."))
        assertEquals("Not written: no source.", Fmt.syncNotWritten("synced files: not written: no source"))
        assertEquals("Not written.", Fmt.syncNotWritten(null))
        assertEquals("Not written.", Fmt.syncNotWritten("not written"))
    }

    @Test fun theRecordingsScreenShowsTheSyncNote() {
        assertEquals("", Fmt.syncNote(null))
        assertEquals("", Fmt.syncNote("  "))
        assertEquals("synced files: not written: too short", Fmt.syncNote("not written: too short"))
        assertEquals("synced: yost_YL-TSS-0715 ended 240.1 s early; ring: NaN after sample 6012",
            Fmt.syncNote(" synced: yost_YL-TSS-0715 ended 240.1 s early; ring: NaN after sample 6012 "))
    }

    @Test fun theCardLineHoldsSyncAndMarks() {
        val written = CardFacts("s1", 3, 6001, 100.0, emptyList(), null)
        assertEquals("synced: 6001 rows from t = 0 · 100 Hz · 3 marks", written.filesLine())
        assertFalse(written.syncWarn)
        val problems = CardFacts("s1", 0, 6001, 100.0, listOf("yost_YL-TSS-0715 ended 240.1 s early: NaN after sample 6012"), null)
        assertEquals("synced: 6001 rows from t = 0 · 100 Hz · 1 problem", problems.filesLine())
        assertTrue(problems.syncWarn)
        val failed = CardFacts("s1", 1, null, 0.0, emptyList(), "not written: too short")
        assertEquals("synced files: not written: too short · 1 mark", failed.filesLine())
        assertTrue(failed.syncWarn)
        val off = CardFacts("s1", 0, null, 0.0, emptyList(), null)
        assertNull(off.filesLine())
        assertFalse(off.syncWarn)
        assertEquals("2 marks", CardFacts("s1", 2, null, 0.0, emptyList(), null).filesLine())
    }

    @Test fun aFailedStartKeepsTheCardOfTheRecordingBefore() {
        //saved: s1 with 3 marks and synced files; the facts are taken then (or at the latest before the next Record)
        assertTrue(CardFacts.needCapture(idle = true, session = "s1", kept = null))
        val kept = CardFacts("s1", 3, 6001, 100.0, emptyList(), null)
        //Record pressed, the Hub clears its marks, a sensor does not answer: back to idle, still s1
        assertFalse(CardFacts.needCapture(idle = true, session = "s1", kept = kept))
        val live = CardFacts("s1", 0, null, 0.0, emptyList(), null)
        val shown = CardFacts.pick("s1", kept) { live }
        assertEquals(3, shown.marks)
        assertEquals(6001, shown.syncRows)
        //the next recording s2 is saved: its own facts
        assertTrue(CardFacts.needCapture(idle = true, session = "s2", kept = kept))
        val s2 = CardFacts("s2", 0, 100, 100.0, emptyList(), null)
        assertEquals(100, CardFacts.pick("s2", kept) { s2 }.syncRows)
        //never while recording or saving, never without a recording
        assertFalse(CardFacts.needCapture(idle = false, session = "s2", kept = kept))
        assertFalse(CardFacts.needCapture(idle = true, session = "", kept = null))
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
