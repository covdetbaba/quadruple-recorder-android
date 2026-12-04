package triple.recorder

import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.view.View
import android.view.WindowInsetsController

/**
 * One set of the app's colours. [Pal] reads the one in use, and [Palettes] holds the dark "field night" look
 * and a light one for bright daylight. Both keep one accent per device kind (Yost blue, ring mint, phone
 * violet, watch pink). The light set uses deeper shades of them so they stay readable on a white card.
 */
class Palette(
    val dark: Boolean,
    val bg: Int, val surface: Int, val surface2: Int, val surface3: Int, val outline: Int, val grid: Int,
    val text: Int, val text2: Int, val muted: Int,
    val yost: Int, val ring: Int, val phone: Int,
    /** The Galaxy Watch: a pink, apart in hue from the other kinds and from the state colours (see ThemeTest). */
    val watch: Int,
    val mint: Int, val blue: Int, val amber: Int, val red: Int,
    /** Accent of choices that belong to no device (the General tab). */
    val neutral: Int,
    /** Text on a filled accent (pills, the chosen segment). */
    val onAccent: Int,
    val thumbOff: Int, val trackOff: Int,
    /** Trace colours x, y, z, 4th: the usual x red, y green, z blue. */
    val traces: IntArray,
)

object Palettes {
    private fun c(v: Long) = v.toInt()

    val DARK = Palette(
        dark = true,
        bg = c(0xFF0B0E13), surface = c(0xFF131822), surface2 = c(0xFF1A202B), surface3 = c(0xFF222937),
        outline = c(0xFF262E3B), grid = c(0xFF1F2632),
        text = c(0xFFE9EDF3), text2 = c(0xFFA4AEBC), muted = c(0xFF6B7586),
        yost = c(0xFF5AA9FF), ring = c(0xFF3DDBB4), phone = c(0xFFB79CFF), watch = c(0xFFFF5CC8),
        mint = c(0xFF3DDBB4), blue = c(0xFF5AA9FF), amber = c(0xFFF5B544), red = c(0xFFFF4D5E),
        neutral = c(0xFFDDE3EA), onAccent = c(0xFF0B0E13),
        thumbOff = c(0xFFB8C0CC), trackOff = c(0xFF262E3B),
        traces = intArrayOf(c(0xFFFF6F80), c(0xFF7FE0A0), c(0xFF6AB8FF), c(0xFFF2C86B)),
    )

    val LIGHT = Palette(
        dark = false,
        bg = c(0xFFF3F5F9), surface = c(0xFFFFFFFF), surface2 = c(0xFFF0F3F7), surface3 = c(0xFFE6EAF0),
        outline = c(0xFFD6DCE5), grid = c(0xFFE8ECF2),
        text = c(0xFF121821), text2 = c(0xFF4A5466), muted = c(0xFF687386),
        yost = c(0xFF1D6FD8), ring = c(0xFF0A8466), phone = c(0xFF7250D8), watch = c(0xFFC8128C),
        mint = c(0xFF0A8466), blue = c(0xFF1D6FD8), amber = c(0xFF9E6300), red = c(0xFFD42A3C),
        neutral = c(0xFF3B4556), onAccent = c(0xFFFFFFFF),
        thumbOff = c(0xFFFFFFFF), trackOff = c(0xFFBFC6D1),
        traces = intArrayOf(c(0xFFD63A4E), c(0xFF23974F), c(0xFF2D74D0), c(0xFFB07A00)),
    )
}

/** Settings > General > Theme: "system" (follow the phone), "dark" (the default) or "light". Pure, tested on the PC. */
object ThemeChoice {
    const val SYSTEM = "system"
    const val DARK = "dark"
    const val LIGHT = "light"
    /** The look before anything is chosen (AppSettings' default too): the dark "field night" look. */
    const val DEFAULT = DARK
    val VALUES = listOf(SYSTEM, DARK, LIGHT)
    /** Short enough for three segments side by side on a narrow phone. */
    val LABELS = listOf("Follow phone", "Dark", "Light")

    /** An unknown or empty value takes the default (dark). */
    fun normalize(s: String?): String = if (s != null && s in VALUES) s else DEFAULT

    fun isDark(setting: String?, systemNight: Boolean): Boolean = when (normalize(setting)) {
        DARK -> true
        LIGHT -> false
        else -> systemNight
    }

    fun palette(dark: Boolean): Palette = if (dark) Palettes.DARK else Palettes.LIGHT
}

/** WCAG contrast of two opaque colours (1 to 21), to keep both palettes readable. Pure. */
object Contrast {
    private fun channel(v: Int): Double {
        val c = v / 255.0
        return if (c <= 0.03928) c / 12.92 else Math.pow((c + 0.055) / 1.055, 2.4)
    }

    fun luminance(color: Int): Double =
        0.2126 * channel((color shr 16) and 0xFF) + 0.7152 * channel((color shr 8) and 0xFF) + 0.0722 * channel(color and 0xFF)

    fun ratio(a: Int, b: Int): Double {
        val la = luminance(a)
        val lb = luminance(b)
        return (maxOf(la, lb) + 0.05) / (minOf(la, lb) + 0.05)
    }

    /** [fg] with its alpha laid over the opaque [bg]. */
    fun over(fg: Int, bg: Int): Int {
        val a = ((fg ushr 24) and 0xFF) / 255.0
        fun mix(s: Int) = Math.round(((fg shr s) and 0xFF) * a + ((bg shr s) and 0xFF) * (1 - a)).toInt().coerceIn(0, 255)
        return (0xFF shl 24) or (mix(16) shl 16) or (mix(8) shl 8) or mix(0)
    }
}

/**
 * Applies the theme chosen in Settings to an activity: the palette for the views built in code, the window
 * theme (dialogs, switches, window background) and the status and navigation bars.
 */
object Themes {
    fun systemNight(ctx: Context): Boolean =
        (ctx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    fun wantDark(ctx: Context): Boolean {
        val setting = try { AppSettings.load(ctx).theme } catch (_: Exception) { ThemeChoice.DEFAULT }
        return ThemeChoice.isDark(setting, systemNight(ctx))
    }

    /**
     * Call before super.onCreate and before any view is built. Returns whether the dark look is used. (The launch
     * window, drawn before any code runs, is dark: FieldTheme.Auto, the default look.)
     */
    fun apply(a: Activity): Boolean {
        val dark = wantDark(a)
        Pal.use(ThemeChoice.palette(dark))
        a.setTheme(if (dark) R.style.FieldTheme else R.style.FieldTheme_Light)
        return dark
    }

    /** After setContentView: bar colours, and dark bar icons on the light look. */
    fun bars(a: Activity) {
        try {
            val w = a.window
            w.statusBarColor = Pal.BG
            w.navigationBarColor = Pal.BG
            val light = !Pal.dark
            if (Build.VERSION.SDK_INT >= 30) {
                val mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
                w.insetsController?.setSystemBarsAppearance(if (light) mask else 0, mask)
            } else {
                @Suppress("DEPRECATION")
                val mask = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
                @Suppress("DEPRECATION")
                val now = w.decorView.systemUiVisibility
                @Suppress("DEPRECATION")
                w.decorView.systemUiVisibility = if (light) now or mask else now and mask.inv()
            }
        } catch (_: Exception) {}
    }

    fun dialogStyle(): Int = if (Pal.dark) R.style.FieldDialog else R.style.FieldDialog_Light
}
