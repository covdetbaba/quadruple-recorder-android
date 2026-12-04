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
            for ((c, what) in listOf(p.yost to "Yost", p.ring to "ring", p.phone to "phone", p.watch to "watch", p.mint to "ready",
                    p.blue to "busy", p.amber to "warning", p.red to "recording")) atLeast(3.0, c, bg, what)
            for ((i, c) in p.traces.withIndex()) atLeast(3.0, c, bg, "trace $i")
        }
        //text on filled accents: pills, the chosen segment
        for (c in listOf(p.yost, p.ring, p.phone, p.watch, p.mint, p.neutral, p.red)) atLeast(3.0, p.onAccent, c, "text on an accent")
        //the chart's plot area is the background laid over the card
        val plot = Contrast.over(Pal.alpha(p.bg, 110), p.surface)
        for ((i, c) in p.traces.withIndex()) atLeast(3.0, c, plot, "trace $i on the plot")
    }

    @Test fun darkPaletteIsReadable() = check(Palettes.DARK)

    /** Hue of an opaque colour in degrees (0 to 360), as in HSV. */
    private fun hue(color: Int): Double {
        val r = ((color shr 16) and 0xFF) / 255.0
        val g = ((color shr 8) and 0xFF) / 255.0
        val b = (color and 0xFF) / 255.0
        val max = maxOf(r, g, b)
        val d = max - minOf(r, g, b)
        if (d == 0.0) return 0.0
        val h = when (max) { r -> ((g - b) / d) % 6; g -> (b - r) / d + 2; else -> (r - g) / d + 4 }
        return (h * 60 + 360) % 360
    }

    private fun hueGap(a: Int, b: Int): Double { val d = Math.abs(hue(a) - hue(b)); return minOf(d, 360 - d) }

    @Test fun theWatchAccentStandsApart() {
        //a glance must tell the watch's card from the other kinds and from every state colour, in both looks
        for (p in listOf(Palettes.DARK, Palettes.LIGHT)) {
            val name = if (p.dark) "dark" else "light"
            for ((c, what) in listOf(p.yost to "Yost", p.ring to "ring", p.phone to "phone", p.mint to "ready",
                    p.blue to "busy", p.amber to "warning", p.red to "recording")) {
                val gap = hueGap(p.watch, c)
                assertTrue("$name: watch and $what hues are %.0f degrees apart".format(gap), gap >= 30.0)
            }
        }
    }

    @Test fun lightPaletteIsReadable() = check(Palettes.LIGHT)

    @Test fun palUsesTheChosenPalette() {
        try {
            Pal.use(Palettes.LIGHT)
            assertFalse(Pal.dark)
            assertEquals(Palettes.LIGHT.yost, Pal.accent(Kind.YOST))
            assertEquals(Palettes.LIGHT.watch, Pal.accent(Kind.WATCH))
            assertEquals(Palettes.LIGHT.red, Pal.tone(Tone.RECORDING))
            Pal.use(Palettes.DARK)
            assertTrue(Pal.dark)
            assertEquals(Palettes.DARK.ring, Pal.accent(Kind.RING))
            assertEquals(Palettes.DARK.watch, Pal.accent(Kind.WATCH))
            //every kind has its own accent
            assertEquals(Kind.values().size, Kind.values().map { Pal.accent(it) }.toSet().size)
        } finally { Pal.use(Palettes.DARK) }
    }
}
