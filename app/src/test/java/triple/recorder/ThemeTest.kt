package triple.recorder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The theme choice and both palettes: every colour the screens use must stay readable on its background. */
class ThemeTest {
    @Test fun choiceFollowsThePhoneOnlyWhenAsked() {
        assertTrue(ThemeChoice.isDark("system", systemNight = true))
        assertFalse(ThemeChoice.isDark("system", systemNight = false))
        assertTrue(ThemeChoice.isDark("dark", systemNight = false))
        assertFalse(ThemeChoice.isDark("light", systemNight = true))
        assertEquals(ThemeChoice.VALUES.size, ThemeChoice.LABELS.size)
    }

    @Test fun theDefaultIsDark() {
        //nothing chosen yet, or a value this version does not know: the dark look, whatever the phone uses
        assertEquals("dark", ThemeChoice.DEFAULT)
        assertEquals("dark", ThemeChoice.normalize(""))
        assertEquals("dark", ThemeChoice.normalize(null))
        assertEquals("dark", ThemeChoice.normalize("purple"))
        assertTrue(ThemeChoice.isDark(null, systemNight = false))
        assertTrue(ThemeChoice.isDark("purple", systemNight = false))
        assertEquals("system", ThemeChoice.normalize("system"))
        assertEquals("light", ThemeChoice.normalize("light"))
    }

    @Test fun paletteMatchesTheChoice() {
        assertTrue(ThemeChoice.palette(true).dark)
        assertFalse(ThemeChoice.palette(false).dark)
        assertTrue(Contrast.luminance(Palettes.DARK.bg) < 0.05)
        assertTrue(Contrast.luminance(Palettes.LIGHT.bg) > 0.8)
    }

    @Test fun contrastOfKnownColours() {
        assertEquals(21.0, Contrast.ratio(0xFF000000.toInt(), 0xFFFFFFFF.toInt()), 0.01)
        assertEquals(1.0, Contrast.ratio(0xFF777777.toInt(), 0xFF777777.toInt()), 1e-9)
        //half-transparent black over white is mid grey
        val grey = Contrast.over(0x80000000.toInt(), 0xFFFFFFFF.toInt())
        assertEquals(0x7F, (grey shr 16) and 0xFF)
    }

    private fun check(p: Palette) {
        val name = if (p.dark) "dark" else "light"
        fun atLeast(min: Double, fg: Int, bg: Int, what: String) {
            val r = Contrast.ratio(fg, bg)
            assertTrue("$name: $what contrast %.2f < $min".format(r), r >= min)
        }
        for (bg in listOf(p.bg, p.surface, p.surface2)) {
            atLeast(7.0, p.text, bg, "text")
            atLeast(4.5, p.text2, bg, "secondary text")
            atLeast(3.0, p.muted, bg, "muted text")
            //accents are used as text (kind names, states) and as chart and chip colours
            for ((c, what) in listOf(p.yost to "Yost", p.ring to "ring", p.phone to "phone", p.mint to "ready",
                    p.blue to "busy", p.amber to "warning", p.red to "recording")) atLeast(3.0, c, bg, what)
            for ((i, c) in p.traces.withIndex()) atLeast(3.0, c, bg, "trace $i")
        }
        //text on filled accents: pills, the chosen segment
        for (c in listOf(p.yost, p.ring, p.phone, p.mint, p.neutral, p.red)) atLeast(3.0, p.onAccent, c, "text on an accent")
        //the chart's plot area is the background laid over the card
        val plot = Contrast.over(Pal.alpha(p.bg, 110), p.surface)
        for ((i, c) in p.traces.withIndex()) atLeast(3.0, c, plot, "trace $i on the plot")
    }

    @Test fun darkPaletteIsReadable() = check(Palettes.DARK)

    @Test fun lightPaletteIsReadable() = check(Palettes.LIGHT)

    @Test fun palUsesTheChosenPalette() {
        try {
            Pal.use(Palettes.LIGHT)
            assertFalse(Pal.dark)
            assertEquals(Palettes.LIGHT.yost, Pal.accent(Kind.YOST))
            assertEquals(Palettes.LIGHT.red, Pal.tone(Tone.RECORDING))
            Pal.use(Palettes.DARK)
            assertTrue(Pal.dark)
            assertEquals(Palettes.DARK.ring, Pal.accent(Kind.RING))
        } finally { Pal.use(Palettes.DARK) }
    }
}
