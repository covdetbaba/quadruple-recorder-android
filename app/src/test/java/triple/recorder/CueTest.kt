package triple.recorder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sqrt

/** The start and stop cues can be told apart by ear: length, number of beeps and pitch. */
class CueTest {
    @Test fun aTickIsOneShortBeep() {
        val s = Cue.TICK.steps
        assertEquals(1, s.size)
        assertTrue(s[0].sounding)
        assertTrue("tick ${Cue.TICK.lengthMs} ms", Cue.TICK.lengthMs in 60..150)
    }

    @Test fun goIsOneLongBeep() {
        val s = Cue.GO.steps
        assertEquals(1, s.size)
        assertTrue(s[0].sounding)
        assertTrue("go ${Cue.GO.lengthMs} ms", Cue.GO.lengthMs >= 500)
        assertTrue(Cue.GO.lengthMs >= 4 * Cue.TICK.lengthMs)
        assertTrue(Cue.GO.lengthMs >= 2 * Cue.COUNT_END.lengthMs)
    }

    @Test fun theEndOfTheCountFallsFromHighToLowWithoutAGap() {
        val s = Cue.COUNT_END.steps
        assertTrue(s.size >= 2)
        assertTrue(s.all { it.sounding })
        assertTrue(s.first().f2 > s.last().f2)
        assertNotEquals(Cue.TICK.steps[0].f2, s.first().f2, 0.0)
    }

    @Test fun stopIsTwoBeepsWithAGap() {
        val s = Cue.STOP.steps
        assertEquals(listOf(true, false, true), s.map { it.sounding })
        assertTrue(s[1].ms >= 100)
        assertEquals(s[0], s[2])
    }

    @Test fun aCueWaitsForTheOneBeforeItInsteadOfRunningIntoIt() {
        assertEquals(1_000L, CuePlayer.startAt(1_000, 0))
        //phone alone: every device records ~0.25 s into the end-of-count cue. The go beep follows it after the gap
        val end = 10_000L + Cue.COUNT_END.lengthMs
        assertEquals(end + CuePlayer.GAP_MS, CuePlayer.startAt(10_260, end))
        assertEquals(end + CuePlayer.GAP_MS, CuePlayer.startAt(end + 100, end))
        assertEquals(end + 400, CuePlayer.startAt(end + 400, end))
    }

    @Test fun noTwoCuesAreAlike() {
        val patterns = Cue.values().map { c -> c.steps.map { Triple(it.f1, it.f2, it.ms) } }
        assertEquals(patterns.size, patterns.toSet().size)
    }

    @Test fun theStopClipIsTwoBeepsWithTrueSilenceBetween() {
        val rate = 8000
        val pcm = CueSound.render(Cue.STOP, rate)
        assertEquals(CueSound.samples(Cue.STOP.lengthMs, rate), pcm.size)
        val n = CueSound.samples(180, rate)
        assertTrue((n until 2 * n).all { pcm[it] == 0.toShort() })
        for (beep in listOf(0 until n, 2 * n until 3 * n)) {
            val r = rms(pcm, beep)
            //two equal sines of peak PEAK/2 each: rms PEAK/2 (less a little for the fades)
            assertTrue("beep rms $r", r > 0.4 * CueSound.PEAK && r < 0.5 * CueSound.PEAK)
        }
        assertTrue(pcm.all { abs(it.toInt()) <= (CueSound.PEAK * Short.MAX_VALUE).toInt() + 1 })
        //faded in and out: no click at either end of a beep
        assertTrue(abs(pcm[0].toInt()) < 400 && abs(pcm[n - 1].toInt()) < 400 && abs(pcm[pcm.size - 1].toInt()) < 400)
    }

    @Test fun theEndOfCountClipFallsInPitch() {
        val rate = 16_000
        val pcm = CueSound.render(Cue.COUNT_END, rate)
        val first = 0 until CueSound.samples(100, rate)
        val last = CueSound.samples(100, rate) until pcm.size
        assertTrue(power(pcm, first, 1633.0) > 100 * power(pcm, first, 1209.0))
        assertTrue(power(pcm, last, 1209.0) > 100 * power(pcm, last, 1633.0))
    }

    private fun rms(pcm: ShortArray, r: IntRange): Double =
        sqrt(r.sumOf { (pcm[it] / 32767.0).let { v -> v * v } } / r.count())

    /** Goertzel: the power of [f] Hz in samples [r]. */
    private fun power(pcm: ShortArray, r: IntRange, f: Double): Double {
        val rate = 16_000.0
        val c = 2 * cos(2 * PI * f / rate)
        var s1 = 0.0; var s2 = 0.0
        for (i in r) { val s0 = pcm[i] / 32767.0 + c * s1 - s2; s2 = s1; s1 = s0 }
        return s1 * s1 + s2 * s2 - c * s1 * s2
    }
}
