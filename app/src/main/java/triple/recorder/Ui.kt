package triple.recorder

import android.app.AlertDialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView

/**
 * The app's colours. Dark "field night" look: one accent per device kind (Yost blue, ring mint,
 * phone violet) so a glance tells which card, chart or setting belongs to which device, and one
 * colour per state (ready mint, busy blue, warn amber, error and recording red).
 */
object Pal {
    const val BG = 0xFF0B0E13.toInt()
    const val SURFACE = 0xFF131822.toInt()
    const val SURFACE2 = 0xFF1A202B.toInt()
    const val SURFACE3 = 0xFF222937.toInt()
    const val OUTLINE = 0xFF262E3B.toInt()
    const val GRID = 0xFF1F2632.toInt()
    const val TEXT = 0xFFE9EDF3.toInt()
    const val TEXT2 = 0xFFA4AEBC.toInt()
    const val MUTED = 0xFF6B7586.toInt()

    const val YOST = 0xFF5AA9FF.toInt()
    const val RING = 0xFF3DDBB4.toInt()
    const val PHONE = 0xFFB79CFF.toInt()

    const val MINT = 0xFF3DDBB4.toInt()       //ready
    const val BLUE = 0xFF5AA9FF.toInt()       //busy: connecting, starting, saving
    const val AMBER = 0xFFF5B544.toInt()      //needs a look
    const val RED = 0xFFFF4D5E.toInt()        //error, recording

    /** Trace colours x, y, z, 4th: the usual x red, y green, z blue, softened for a dark screen. */
    val TRACES = intArrayOf(0xFFFF6F80.toInt(), 0xFF7FE0A0.toInt(), 0xFF6AB8FF.toInt(), 0xFFF2C86B.toInt())

    fun alpha(c: Int, a: Int) = (c and 0x00FFFFFF) or (a.coerceIn(0, 255) shl 24)

    fun accent(k: Kind) = when (k) { Kind.YOST -> YOST; Kind.RING -> RING; Kind.PHONE -> PHONE }

    fun tone(t: Tone) = when (t) {
        Tone.OFF -> MUTED
        Tone.BUSY -> BLUE
        Tone.READY -> MINT
        Tone.WARN -> AMBER
        Tone.ERROR, Tone.RECORDING -> RED
    }
}

object Faces {
    val TITLE: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    val BODY: Typeface = Typeface.create("sans-serif", Typeface.NORMAL)
    val LIGHT: Typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
    val MONO: Typeface = Typeface.MONOSPACE
}

/** Small factory for the app's widgets, so both screens share one look. */
class Kit(val ctx: Context) {
    val density = ctx.resources.displayMetrics.density
    fun px(v: Number) = (v.toFloat() * density + 0.5f).toInt()
    fun pxf(v: Number) = v.toFloat() * density

    val wrap = ViewGroup.LayoutParams.WRAP_CONTENT
    val match = ViewGroup.LayoutParams.MATCH_PARENT

    fun rounded(color: Int, radiusDp: Number, strokeColor: Int = 0, strokeDp: Number = 0): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = pxf(radiusDp)
            if (strokeDp.toFloat() > 0f) setStroke(px(strokeDp), strokeColor)
        }

    /** A card face that fades from a hint of [tint] at the top into the surface colour. */
    fun tinted(tint: Int, radiusDp: Number): GradientDrawable =
        GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(Pal.alpha(tint, 22), Pal.SURFACE, Pal.SURFACE)).apply {
            cornerRadius = pxf(radiusDp)
            setStroke(px(1), Pal.OUTLINE)
        }

    /** A background that shows a ripple when pressed. */
    fun pressable(content: Drawable, radiusDp: Number, rippleColor: Int = Pal.TEXT): Drawable =
        RippleDrawable(ColorStateList.valueOf(Pal.alpha(rippleColor, 45)), content, rounded(0xFFFFFFFF.toInt(), radiusDp))

    fun text(sizeSp: Float, color: Int = Pal.TEXT, face: Typeface = Faces.BODY): TextView = TextView(ctx).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
        setTextColor(color)
        typeface = face
        includeFontPadding = false
        fontFeatureSettings = "tnum"            //digits keep their width, so live numbers do not jitter
    }

    fun title(t: String, sizeSp: Float = 16.5f, color: Int = Pal.TEXT) = text(sizeSp, color, Faces.TITLE).apply { text = t }

    /** Small upper-case label in a colour, e.g. a kind's name over its card. */
    fun label(t: String, color: Int, sizeSp: Float = 11.5f) = text(sizeSp, color, Faces.TITLE).apply {
        text = t.uppercase()
        letterSpacing = 0.09f
    }

    fun help(t: String) = text(12.5f, Pal.MUTED).apply {
        text = t
        setPadding(0, px(6), 0, 0)
        setLineSpacing(pxf(2), 1f)
    }

    fun card(padDp: Int = 16, tint: Int? = null): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        background = if (tint != null) tinted(tint, 20) else rounded(Pal.SURFACE, 20, Pal.OUTLINE, 1)
        setPadding(px(padDp), px(padDp), px(padDp), px(padDp))
        layoutParams = LinearLayout.LayoutParams(match, wrap).apply { bottomMargin = px(12) }
    }

    /** A rounded text button. Filled = solid colour with dark text; otherwise outlined. */
    fun pill(label: String, color: Int = Pal.TEXT, filled: Boolean = false, onClick: () -> Unit): TextView =
        text(14.5f, if (filled) Pal.BG else color, Faces.TITLE).apply {
            text = label
            gravity = Gravity.CENTER
            minHeight = px(44)
            setPadding(px(16), px(10), px(16), px(10))
            background = pressable(if (filled) rounded(color, 22) else rounded(Pal.SURFACE2, 22, Pal.OUTLINE, 1), 22)
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }

    /** A small coloured label, e.g. READY. */
    fun chip(label: String, color: Int): TextView = text(11.5f, color, Faces.TITLE).apply {
        text = label
        letterSpacing = 0.05f
        maxLines = 1
        setPadding(px(10), px(5), px(10), px(5))
        background = rounded(Pal.alpha(color, 38), 12)
    }

    fun setChip(v: TextView, label: String, color: Int) {
        if (v.text.toString() != label) v.text = label
        v.setTextColor(color)
        v.background = rounded(Pal.alpha(color, 38), 12)
    }

    /** A grey tappable chip (presets, a choice that opens a list). */
    fun tagChip(label: String, onClick: () -> Unit): TextView = text(13f, Pal.TEXT2).apply {
        text = label
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        setPadding(px(12), px(8), px(12), px(8))
        background = pressable(rounded(Pal.SURFACE2, 16, Pal.OUTLINE, 1), 16)
        isClickable = true
        setOnClickListener { onClick() }
    }

    /** Shows a tag chip as the chosen one (accent outline) or not. */
    fun markTag(v: TextView, on: Boolean, accent: Int) {
        v.setTextColor(if (on) accent else Pal.TEXT2)
        v.background = pressable(if (on) rounded(Pal.alpha(accent, 30), 16, accent, 1) else rounded(Pal.SURFACE2, 16, Pal.OUTLINE, 1), 16)
    }

    enum class Input { DECIMAL, INT, TEXT }

    fun input(value: String, kind: Input, hintText: String = ""): EditText = EditText(ctx).apply {
        setText(value)
        setSingleLine()
        setSelectAllOnFocus(true)
        setTextColor(Pal.TEXT)
        setHintTextColor(Pal.MUTED)
        hint = hintText
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        inputType = when (kind) {
            Input.DECIMAL -> InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            Input.INT -> InputType.TYPE_CLASS_NUMBER
            Input.TEXT -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        background = rounded(Pal.SURFACE2, 12, Pal.OUTLINE, 1)
        setPadding(px(12), px(10), px(12), px(10))
    }

    /** A switch in an accent colour. */
    fun switch(on: Boolean, accent: Int): Switch = Switch(ctx).apply {
        isChecked = on
        val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
        thumbTintList = ColorStateList(states, intArrayOf(accent, 0xFFB8C0CC.toInt()))
        trackTintList = ColorStateList(states, intArrayOf(Pal.alpha(accent, 120), Pal.OUTLINE))
    }

    fun gap(dp: Int, vertical: Boolean = true): View = View(ctx).apply {
        layoutParams = if (vertical) LinearLayout.LayoutParams(1, px(dp)) else LinearLayout.LayoutParams(px(dp), 1)
    }

    fun row(): LinearLayout = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }

    fun column(): LinearLayout = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }

    /** Weight-1 width inside a row, with a gap after it. */
    fun <T : View> weighted(v: T, marginDp: Int = 0, weight: Float = 1f): T = v.apply {
        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, weight).apply { marginEnd = px(marginDp) }
    }

    fun lp(w: Int, h: Int, weight: Float = 0f) = LinearLayout.LayoutParams(w, h, weight)

    /** A dialog in the app's look, with [content] scrolled when it is tall. */
    fun dialog(title: String, content: View): AlertDialog.Builder {
        val box = FrameLayout(ctx).apply { setPadding(px(20), px(6), px(20), 0) }
        box.addView(content)
        return AlertDialog.Builder(ctx, R.style.FieldDialog)
            .setTitle(title)
            .setView(ScrollView(ctx).apply { addView(box) })
    }
}

/** A row of choices, one selected (sampling rate, packing, settings tab). */
class Segmented(ctx: Context, private val kit: Kit, labels: List<String>, selected: Int,
                private val accents: List<Int>, private val onChange: (Int) -> Unit = {}) : LinearLayout(ctx) {
    constructor(ctx: Context, kit: Kit, labels: List<String>, selected: Int, accent: Int, onChange: (Int) -> Unit = {}) :
        this(ctx, kit, labels, selected, List(labels.size) { accent }, onChange)

    private val items = ArrayList<TextView>()
    var selected = selected
        private set

    init {
        orientation = HORIZONTAL
        background = kit.rounded(Pal.SURFACE2, 14, Pal.OUTLINE, 1)
        setPadding(kit.px(3), kit.px(3), kit.px(3), kit.px(3))
        for ((i, l) in labels.withIndex()) {
            val t = kit.text(13.5f, Pal.TEXT2, Faces.TITLE).apply {
                text = l
                gravity = Gravity.CENTER
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(kit.px(4), kit.px(10), kit.px(4), kit.px(10))
                isClickable = true
                setOnClickListener { if (selected != i) { select(i); onChange(i) } }
                layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
            }
            items.add(t)
            addView(t)
        }
        select(selected)
    }

    fun select(i: Int) {
        selected = i
        for ((k, t) in items.withIndex()) {
            val on = k == i
            t.setTextColor(if (on) Pal.BG else Pal.TEXT2)
            t.background = if (on) kit.rounded(accents[k], 11) else kit.pressable(kit.rounded(0x00000000, 11), 11)
        }
    }
}

/**
 * A short message floating above the bottom bar for a few seconds (the screen's "snackbar"):
 * why Record did not start, what a tap changed.
 */
class Snack(private val kit: Kit, private val host: FrameLayout, bottomDp: Int) {
    private val ui = Handler(Looper.getMainLooper())
    private val view = kit.text(14f, Pal.TEXT).apply {
        setPadding(kit.px(16), kit.px(12), kit.px(16), kit.px(12))
        setLineSpacing(kit.pxf(2), 1f)
        visibility = View.GONE
        elevation = kit.pxf(8)
        setOnClickListener { hide() }
    }
    private val hideRun = Runnable { hide() }

    init {
        host.addView(view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM).apply { setMargins(kit.px(16), 0, kit.px(16), kit.px(bottomDp)) })
    }

    fun show(text: String, color: Int = Pal.TEXT, ms: Long = 4000) {
        view.text = text
        view.setTextColor(Pal.TEXT)
        view.background = kit.rounded(Pal.SURFACE3, 14, Pal.alpha(color, 160), 1)
        //a fade-out still running must not hide this new message when it ends
        view.animate().cancel()
        view.alpha = 0f
        view.visibility = View.VISIBLE
        view.animate().alpha(1f).setDuration(160).start()
        ui.removeCallbacks(hideRun)
        ui.postDelayed(hideRun, ms + text.length * 25L)
    }

    fun hide() {
        ui.removeCallbacks(hideRun)
        if (view.visibility != View.VISIBLE) return
        view.animate().alpha(0f).setDuration(200).withEndAction { view.visibility = View.GONE }.start()
    }
}

/** Number formatting that writes into a reused char array: the live charts draw 20 times a second without allocating. */
object Num {
    private val pow10 = LongArray(10).also { var p = 1L; for (i in it.indices) { it[i] = p; p *= 10 } }

    /** Writes [v] with [dec] decimals (and a + sign if [sign]) into [out]; returns the length. */
    fun format(out: CharArray, v: Float, dec: Int, sign: Boolean = true): Int {
        var i = 0
        if (v.isNaN()) { out[0] = 'N'; out[1] = 'a'; out[2] = 'N'; return 3 }
        val d = dec.coerceIn(0, 6)
        var x = v.toDouble()
        val neg = x < 0
        if (neg) x = -x
        if (x > 1e12) x = 1e12
        val scale = pow10[d]
        val q = Math.round(x * scale)
        if (neg && q != 0L) out[i++] = '-' else if (sign) out[i++] = '+'
        val whole = q / scale
        val frac = q % scale
        i = writeLong(out, i, whole)
        if (d > 0) {
            out[i++] = '.'
            var div = scale / 10
            var f = frac
            while (div > 0) { out[i++] = ('0' + (f / div).toInt()); f %= div; div /= 10 }
        }
        return i
    }

    private fun writeLong(out: CharArray, start: Int, value: Long): Int {
        if (value == 0L) { out[start] = '0'; return start + 1 }
        var n = value
        var len = 0
        var t = n
        while (t > 0) { len++; t /= 10 }
        var i = start + len - 1
        while (n > 0) { out[i--] = ('0' + (n % 10).toInt()); n /= 10 }
        return start + len
    }

    /** Decimals that show a change across [span] without noise digits. */
    fun decimalsFor(span: Float): Int = when {
        span < 0.002f -> 5
        span < 0.02f -> 4
        span < 0.2f -> 3
        span < 2f -> 2
        span < 20f -> 1
        else -> 0
    }
}

/** Short names for the device chips: "0716" for YL-TSS-0716. */
fun shortName(k: Kind, name: String): String = when (k) {
    Kind.YOST -> name.substringAfterLast('-').ifEmpty { name }.take(10)
    else -> if (name.length > 16) name.take(15) + "…" else name
}
