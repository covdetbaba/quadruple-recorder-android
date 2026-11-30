package triple.recorder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Settings > Hear the sounds: what it plays and says, and when it warns that the cues cannot be heard. */
class SoundDemoTest {
    @Test fun aStartIsTenTicksThenNotGoThenQuietThenGo() {
        val s = SoundDemo.START
        val ticks = s.filter { it.cue == Cue.TICK }
        assertEquals((0 until 10).map { it * 1000L }, ticks.map { it.atMs })
        assertEquals((10 downTo 1).map { "countdown $it" }, ticks.map { it.caption })
        val end = s.single { it.cue == Cue.COUNT_END }
        assertTrue(end.caption.contains("NOT GO"))
        assertEquals(10_000L, end.atMs)
        val go = s.single { it.cue == Cue.GO }
        assertEquals("GO", go.caption)
        //as with the full setup: GO 3.4 to 4.2 s after the end of the countdown, nothing sounding between
        assertTrue(go.atMs - end.atMs in 3400L..4200L)
        assertTrue(s.filter { it.atMs > end.atMs && it.atMs < go.atMs }.all { it.cue == null && !it.alert })
        assertTrue(s.any { it.caption == "wait" && it.atMs > end.atMs && it.atMs < go.atMs })
        assertEquals(SoundDemo.IDLE, s.last().caption)
        assertTrue(s.last().atMs > go.atMs + Cue.GO.lengthMs)
    }

    @Test fun theEndIsTheTwoStopBeeps() {
        val s = SoundDemo.END
        assertEquals(Cue.STOP, s.first().cue)
        assertEquals("stopped", s.first().caption)
        assertEquals(SoundDemo.IDLE, s.last().caption)
    }

    @Test fun eachSoundIsTheOneARecordPlays() {
        val items = SoundDemo.ITEMS
        assertEquals(listOf(Cue.TICK, Cue.COUNT_END, Cue.GO, Cue.STOP, null), items.map { it.cue })
        assertTrue(items.last().alert && items.dropLast(1).none { it.alert })
        assertTrue(items[1].title.contains("NOT GO"))
        assertTrue(items[2].title.startsWith("GO"))
        for (i in items) {
            val s = SoundDemo.single(i)
            assertEquals(i.cue, s.first().cue)
            assertEquals(i.alert, s.first().alert)
            assertEquals(SoundDemo.IDLE, s.last().caption)
        }
    }

    @Test fun theVibrationsAreThoseOfARecord() {
        assertEquals(Buzz.TICK, Cue.TICK.buzz)
        assertEquals(Buzz.HEAVY_CLICK, Cue.COUNT_END.buzz)
        assertEquals(Buzz.NONE, Cue.GO.buzz)
        assertEquals(Buzz.NONE, Cue.STOP.buzz)
    }

    @Test fun silentVibrateDoNotDisturbAndNoVolumeAreNamed() {
        val normal = 2
        assertTrue(SoundCheck.problems(normal, false, 11, false).isEmpty())
        assertTrue(SoundCheck.problems(SoundCheck.SILENT, false, 0, false).single().contains("silent"))
        assertTrue(SoundCheck.problems(SoundCheck.VIBRATE, false, 0, false).single().contains("vibrate"))
        assertTrue(SoundCheck.problems(normal, true, 11, false).single().contains("Do Not Disturb"))
        assertTrue(SoundCheck.problems(normal, false, 0, false).single().contains("volume is 0"))
        assertTrue(SoundCheck.problems(normal, false, 5, true).single().contains("volume is 0"))
        assertEquals(2, SoundCheck.problems(SoundCheck.VIBRATE, true, 0, false).size)
        for (m in SoundCheck.problems(SoundCheck.SILENT, true, 0, true) + SoundCheck.problems(normal, false, 0, false))
            assertTrue(m, m.contains("will not be heard"))
    }

    @Test fun theTextsArePlain() {
        val all = SoundDemo.texts() + SoundCheck.problems(SoundCheck.SILENT, true, 0, true) +
            SoundCheck.problems(SoundCheck.VIBRATE, false, 0, false) + SoundCheck.problems(2, false, 0, false)
        for (t in all) {
            assertFalse("semicolon in: $t", t.contains(';'))
            assertFalse("dash in: $t", t.contains('—') || t.contains('–'))
        }
    }
}
