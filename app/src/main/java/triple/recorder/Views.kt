package triple.recorder

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.SystemClock
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.View
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/** Small line icons drawn in code (no image files), in one stroke weight. */
class Glyph(ctx: Context, private val kit: Kit, kind: Kind, color: Int = Pal.TEXT) : View(ctx) {
    enum class Kind { GEAR, BACK, SCAN, LINK, UNLINK, SHARE, CLOSE, PLUS, UP, DOWN, CHEVRON_UP, CHEVRON_DOWN, CHECK, EDIT, WARN,
        LOCK, UNLOCK, LIST, FLAG, INFO, CHEVRON_RIGHT, ZIP, FILES, SUN }

    var kind = kind
        set(v) { if (field != v) { field = v; invalidate() } }
    var color = color
        set(v) { if (field != v) { field = v; p.color = v; invalidate() } }

    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
        this.color = color; strokeWidth = kit.pxf(1.9f)
    }
    private val path = Path()
    private val box = RectF()

    override fun onDraw(c: Canvas) {
        //a 24-unit square in the middle, like the usual icon grid
        val s = min(width - paddingLeft - paddingRight, height - paddingTop - paddingBottom).toFloat()
        if (s <= 0f) return
        val ox = paddingLeft + (width - paddingLeft - paddingRight - s) / 2f
        val oy = paddingTop + (height - paddingTop - paddingBottom - s) / 2f
        val u = s / 24f
        fun x(v: Float) = ox + v * u
        fun y(v: Float) = oy + v * u
        p.style = Paint.Style.STROKE
        when (kind) {
            Kind.GEAR -> {
                path.rewind()
                val cx = x(12f); val cy = y(12f)
                for (k in 0 until 8) {
                    val a = k * PI / 4
                    fun pt(r: Float, da: Double, first: Boolean) {
                        val px = cx + (r * u) * cos(a + da).toFloat(); val py = cy + (r * u) * sin(a + da).toFloat()
                        if (first) path.moveTo(px, py) else path.lineTo(px, py)
                    }
                    pt(7.2f, -0.36, k == 0); pt(9.6f, -0.2, false); pt(9.6f, 0.2, false); pt(7.2f, 0.36, false)
                }
                path.close()
                c.drawPath(path, p)
                c.drawCircle(cx, cy, 3.1f * u, p)
            }
            Kind.BACK -> {
                c.drawLine(x(19f), y(12f), x(5f), y(12f), p)
                c.drawLine(x(5f), y(12f), x(11f), y(6f), p)
                c.drawLine(x(5f), y(12f), x(11f), y(18f), p)
            }
            Kind.SCAN -> {
                p.style = Paint.Style.FILL
                c.drawCircle(x(12f), y(15f), 1.7f * u, p)
                p.style = Paint.Style.STROKE
                for (r in floatArrayOf(5f, 9f)) {
                    box.set(x(12f - r), y(15f - r), x(12f + r), y(15f + r))
                    c.drawArc(box, 215f, 110f, false, p)
                }
                c.drawLine(x(12f), y(15f), x(12f), y(20f), p)
            }
            Kind.LINK, Kind.UNLINK -> {
                c.save()
                c.rotate(-45f, x(12f), y(12f))
                val g = if (kind == Kind.UNLINK) 1.6f else 0f
                box.set(x(3.5f - g), y(8.6f), x(13.2f - g), y(15.4f)); c.drawRoundRect(box, 3.4f * u, 3.4f * u, p)
                box.set(x(10.8f + g), y(8.6f), x(20.5f + g), y(15.4f)); c.drawRoundRect(box, 3.4f * u, 3.4f * u, p)
                c.restore()
                if (kind == Kind.UNLINK) c.drawLine(x(4f), y(4f), x(20f), y(20f), p)
            }
            Kind.SHARE -> {
                c.drawLine(x(7f), y(12f), x(16.5f), y(6.5f), p)
                c.drawLine(x(7f), y(12f), x(16.5f), y(17.5f), p)
                p.style = Paint.Style.FILL
                c.drawCircle(x(6.5f), y(12f), 2.6f * u, p)
                c.drawCircle(x(17f), y(6f), 2.6f * u, p)
                c.drawCircle(x(17f), y(18f), 2.6f * u, p)
            }
            Kind.CLOSE -> { c.drawLine(x(7f), y(7f), x(17f), y(17f), p); c.drawLine(x(17f), y(7f), x(7f), y(17f), p) }
            Kind.PLUS -> { c.drawLine(x(12f), y(6f), x(12f), y(18f), p); c.drawLine(x(6f), y(12f), x(18f), y(12f), p) }
            Kind.UP, Kind.CHEVRON_UP -> { c.drawLine(x(7f), y(14.5f), x(12f), y(9.5f), p); c.drawLine(x(12f), y(9.5f), x(17f), y(14.5f), p) }
            Kind.DOWN, Kind.CHEVRON_DOWN -> { c.drawLine(x(7f), y(9.5f), x(12f), y(14.5f), p); c.drawLine(x(12f), y(14.5f), x(17f), y(9.5f), p) }
            Kind.CHECK -> { c.drawLine(x(6f), y(12.5f), x(10f), y(16.5f), p); c.drawLine(x(10f), y(16.5f), x(18f), y(8f), p) }
            Kind.EDIT -> {
                c.drawLine(x(6f), y(18f), x(16.5f), y(7.5f), p)
                c.drawLine(x(6f), y(18f), x(6f), y(15f), p); c.drawLine(x(6f), y(18f), x(9f), y(18f), p)
            }
            Kind.WARN -> {
                path.rewind()
                path.moveTo(x(12f), y(4f)); path.lineTo(x(21f), y(19.5f)); path.lineTo(x(3f), y(19.5f)); path.close()
                c.drawPath(path, p)
                c.drawLine(x(12f), y(9.5f), x(12f), y(14f), p)
                p.style = Paint.Style.FILL
                c.drawCircle(x(12f), y(16.8f), 1.1f * u, p)
            }
            Kind.LOCK, Kind.UNLOCK -> {
                box.set(x(5f), y(10.5f), x(19f), y(20.5f)); c.drawRoundRect(box, 2.2f * u, 2.2f * u, p)
                //the shackle: closed, or swung open to the left
                val sx = if (kind == Kind.UNLOCK) -5f else 0f
                box.set(x(8f + sx), y(3.5f), x(16f + sx), y(11.5f)); c.drawArc(box, 180f, 180f, false, p)
                c.drawLine(x(16f + sx), y(7.5f), x(16f + sx), y(10.5f), p)
                if (kind == Kind.LOCK) c.drawLine(x(8f), y(7.5f), x(8f), y(10.5f), p)
                p.style = Paint.Style.FILL
                c.drawCircle(x(12f), y(15.5f), 1.3f * u, p)
            }
            Kind.LIST -> {
                for (yy in floatArrayOf(7f, 12f, 17f)) c.drawLine(x(9.5f), y(yy), x(19.5f), y(yy), p)
                p.style = Paint.Style.FILL
                for (yy in floatArrayOf(7f, 12f, 17f)) c.drawCircle(x(5.5f), y(yy), 1.25f * u, p)
            }
            Kind.FLAG -> {
                c.drawLine(x(6f), y(3.5f), x(6f), y(20.5f), p)
                path.rewind()
                path.moveTo(x(6f), y(4.5f)); path.lineTo(x(18.5f), y(4.5f)); path.lineTo(x(15f), y(8.75f))
                path.lineTo(x(18.5f), y(13f)); path.lineTo(x(6f), y(13f)); path.close()
                c.drawPath(path, p)
            }
            Kind.INFO -> {
                c.drawCircle(x(12f), y(12f), 9f * u, p)
                c.drawLine(x(12f), y(11f), x(12f), y(16.5f), p)
                p.style = Paint.Style.FILL
                c.drawCircle(x(12f), y(7.8f), 1.15f * u, p)
            }
            Kind.CHEVRON_RIGHT -> { c.drawLine(x(9.5f), y(7f), x(14.5f), y(12f), p); c.drawLine(x(14.5f), y(12f), x(9.5f), y(17f), p) }
            Kind.ZIP -> {
                //a folder with a zipper down its middle
                path.rewind()
                path.moveTo(x(3.5f), y(6.5f)); path.lineTo(x(9.5f), y(6.5f)); path.lineTo(x(11.5f), y(8.5f))
                path.lineTo(x(20.5f), y(8.5f)); path.lineTo(x(20.5f), y(19f)); path.lineTo(x(3.5f), y(19f)); path.close()
                c.drawPath(path, p)
                for (k in 0 until 4) {
                    val yy = 10.5f + k * 2f
                    c.drawLine(x(if (k % 2 == 0) 11f else 12f), y(yy), x(if (k % 2 == 0) 12f else 13f), y(yy), p)
                }
            }
            Kind.FILES -> {
                box.set(x(7f), y(3.5f), x(19f), y(17.5f)); c.drawRoundRect(box, 1.8f * u, 1.8f * u, p)
                path.rewind()
                path.moveTo(x(4.5f), y(7f)); path.lineTo(x(4.5f), y(20.5f)); path.lineTo(x(15.5f), y(20.5f))
                c.drawPath(path, p)
            }
            Kind.SUN -> {
                c.drawCircle(x(12f), y(12f), 4f * u, p)
                for (k in 0 until 8) {
                    val a = k * PI / 4
                    c.drawLine(x(12f + 6.5f * cos(a).toFloat()), y(12f + 6.5f * sin(a).toFloat()),
                        x(12f + 8.8f * cos(a).toFloat()), y(12f + 8.8f * sin(a).toFloat()), p)
                }
            }
        }
    }
}

/**
 * The lock button over a locked screen. A short tap only shows how to unlock ([onShort]). Holding it for
 * [holdMs] fills a ring and then unlocks ([onDone]). A screen reader's double tap unlocks at once.
 */
@SuppressLint("ViewConstructor")
class HoldButton(ctx: Context, private val kit: Kit, private val accent: Int, private val holdMs: Long = 1500,
                 private val onShort: () -> Unit, private val onDone: () -> Unit) : View(ctx) {
    private val glyph = Glyph(ctx, kit, Glyph.Kind.LOCK, accent)
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val box = RectF()
    private var downAt = 0L
    private var fired = false

    init {
        isClickable = true
        isFocusable = true
        contentDescription = "Screen locked. Hold for ${holdMs / 1000.0} seconds to unlock."
    }

    /** 0..1 of the hold so far. */
    private fun progress(): Float = if (downAt == 0L) 0f else ((SystemClock.uptimeMillis() - downAt).toFloat() / holdMs).coerceIn(0f, 1f)

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: android.view.MotionEvent): Boolean {
        when (e.actionMasked) {
            android.view.MotionEvent.ACTION_DOWN -> {
                downAt = SystemClock.uptimeMillis(); fired = false; isPressed = true
                parent?.requestDisallowInterceptTouchEvent(true)
                postInvalidateOnAnimation()
            }
            android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                val wasShort = !fired && downAt != 0L
                downAt = 0L; isPressed = false
                invalidate()
                if (wasShort && e.actionMasked == android.view.MotionEvent.ACTION_UP) onShort()
            }
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        //only a screen reader's double tap arrives here (touches are handled above): unlock
        onDone()
        return true
    }

    override fun onDraw(c: Canvas) {
        val s = min(width, height).toFloat()
        val cx = width / 2f; val cy = height / 2f
        val r = s / 2f - kit.pxf(3)
        p.style = Paint.Style.FILL
        p.color = Pal.SURFACE3
        c.drawCircle(cx, cy, r, p)
        p.style = Paint.Style.STROKE
        p.strokeWidth = kit.pxf(3)
        p.strokeCap = Paint.Cap.ROUND
        p.color = Pal.alpha(accent, 60)
        c.drawCircle(cx, cy, r, p)
        val f = progress()
        if (f > 0f) {
            p.color = accent
            box.set(cx - r, cy - r, cx + r, cy + r)
            c.drawArc(box, -90f, 360f * f, false, p)
        }
        //the glyph is drawn by its own view's code, into this canvas
        val g = (s * 0.42f).toInt()
        glyph.kind = if (f >= 1f) Glyph.Kind.UNLOCK else Glyph.Kind.LOCK
        glyph.layout(0, 0, g, g)
        c.save()
        c.translate(cx - g / 2f, cy - g / 2f)
        glyph.draw(c)
        c.restore()
        if (downAt != 0L && !fired) {
            if (f >= 1f) {
                fired = true
                performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
                post { onDone() }
            } else postInvalidateOnAnimation()
        }
    }
}

/**
 * The big number before a recording starts: the seconds left in a ring that empties once a second.
 * Draws itself from [clock] while it is shown.
 */
class CountdownView(ctx: Context, private val kit: Kit) : View(ctx) {
    var clock: CountdownClock? = null
        set(v) { field = v; invalidate() }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val num = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER; typeface = Faces.LIGHT }
    private val box = RectF()
    private val chars = CharArray(4)

    override fun onDraw(c: Canvas) {
        val ck = clock ?: return
        val now = SystemClock.uptimeMillis()
        val left = ck.remaining(now)
        val s = min(width, height).toFloat()
        val cx = width / 2f; val cy = height / 2f
        val r = s / 2f - kit.pxf(8)
        ring.strokeWidth = kit.pxf(6)
        ring.color = Pal.alpha(Pal.RED, 45)
        c.drawCircle(cx, cy, r, ring)
        ring.color = Pal.RED
        box.set(cx - r, cy - r, cx + r, cy + r)
        c.drawArc(box, -90f, 360f * ck.fractionOfSecond(now), false, ring)
        num.color = Pal.TEXT
        num.textSize = s * 0.46f
        val len = Num.format(chars, left.toFloat(), 0, sign = false)
        c.drawText(chars, 0, len, cx, cy + num.textSize * 0.35f, num)
        if (isShown && !ck.done(now)) postInvalidateOnAnimation()
    }
}

/** A round icon button (settings gear, back arrow, list actions). */
@SuppressLint("ViewConstructor")
class IconButton(ctx: Context, kit: Kit, kind: Glyph.Kind, label: String, sizeDp: Int = 44, color: Int = Pal.TEXT,
                 filled: Boolean = true) : LinearLayout(ctx) {
    val glyph = Glyph(ctx, kit, kind, color)

    init {
        gravity = Gravity.CENTER
        isClickable = true
        isFocusable = true
        contentDescription = label
        val face = if (filled) kit.rounded(Pal.SURFACE2, sizeDp / 2, Pal.OUTLINE, 1) else kit.rounded(0x00000000, sizeDp / 2)
        background = kit.pressable(face, sizeDp / 2)
        val inner = (sizeDp * 0.56f).toInt()
        addView(glyph, LayoutParams(kit.px(inner), kit.px(inner)))
    }

    override fun setEnabled(enabled: Boolean) {
        super.setEnabled(enabled)
        alpha = if (enabled) 1f else 0.3f
    }
}

/** A battery outline filled to the level: mint/grey when fine, amber low, red very low, a bolt when charging. */
class BatteryView(ctx: Context, private val kit: Kit) : View(ctx) {
    private var level: Int? = null
    private var charging = false
    private val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = kit.pxf(1.1f) }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bolt = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Pal.BG }
    private val box = RectF()
    private val path = Path()

    fun set(level: Int?, charging: Boolean?) {
        val c = charging == true
        if (this.level == level && this.charging == c) return
        this.level = level
        this.charging = c
        invalidate()
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        val nub = w * 0.09f
        val lv = level
        val col = when {
            lv == null -> Pal.MUTED
            charging -> Pal.MINT
            lv <= 10 -> Pal.RED
            lv <= 25 -> Pal.AMBER
            else -> Pal.TEXT2
        }
        outline.color = col
        fill.color = col
        val inset = outline.strokeWidth / 2f
        box.set(inset, inset, w - nub - inset, h - inset)
        c.drawRoundRect(box, h * 0.22f, h * 0.22f, outline)
        box.set(w - nub, h * 0.32f, w, h * 0.68f)
        c.drawRoundRect(box, nub * 0.4f, nub * 0.4f, fill)
        if (lv != null) {
            val g = outline.strokeWidth * 1.6f
            val full = (w - nub - 2 * g)
            box.set(g, g, g + full * (lv.coerceIn(0, 100) / 100f).coerceAtLeast(0.06f), h - g)
            c.drawRoundRect(box, h * 0.12f, h * 0.12f, fill)
        }
        if (charging) {
            val cx = (w - nub) / 2f; val cy = h / 2f
            path.rewind()
            path.moveTo(cx + h * 0.08f, cy - h * 0.42f); path.lineTo(cx - h * 0.22f, cy + h * 0.06f)
            path.lineTo(cx, cy + h * 0.06f); path.lineTo(cx - h * 0.08f, cy + h * 0.42f)
            path.lineTo(cx + h * 0.22f, cy - h * 0.06f); path.lineTo(cx, cy - h * 0.06f); path.close()
            c.drawPath(path, bolt)
        }
    }
}

/** A state dot. While recording it pulses gently, and while busy it blinks softly. */
class PulseDot(ctx: Context, private val kit: Kit) : View(ctx) {
    var color = Pal.MUTED
        set(v) { if (field != v) { field = v; invalidate() } }
    var pulse = false
        set(v) { if (field != v) { field = v; invalidate() } }
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun onDraw(c: Canvas) {
        val r = min(width, height) / 2f
        val cx = width / 2f; val cy = height / 2f
        if (pulse) {
            val b = 0.5f + 0.5f * sin(SystemClock.uptimeMillis() * 2 * PI / 1500.0).toFloat()
            p.color = Pal.alpha(color, (40 + 70 * b).toInt())
            c.drawCircle(cx, cy, r * (0.75f + 0.25f * b), p)
            p.color = color
            c.drawCircle(cx, cy, r * 0.5f, p)
            //only animate while it can be seen
            if (isShown) postInvalidateDelayed(50)
        } else {
            p.color = Pal.alpha(color, 50)
            c.drawCircle(cx, cy, r * 0.85f, p)
            p.color = color
            c.drawCircle(cx, cy, r * 0.5f, p)
        }
    }
}

/**
 * One device on a kind's card: state dot, short name, battery, and a tiny line of state and detail.
 * It is dimmed when the user left the device out, and outlined in the kind's colour when it is the
 * device the chart shows.
 */
@SuppressLint("ViewConstructor")
class DeviceChip(ctx: Context, private val kit: Kit, private val accent: Int) : LinearLayout(ctx) {
    var id = ""
        private set
    private val dot = PulseDot(ctx, kit)
    private val name = kit.text(13.5f, Pal.TEXT, Faces.TITLE).apply { maxLines = 1 }
    private val battery = BatteryView(ctx, kit)
    private val pct = kit.text(11f, Pal.TEXT2, Faces.MONO).apply { maxLines = 1 }
    private val line = kit.text(10f, Pal.MUTED).apply {
        maxLines = 1; ellipsize = TextUtils.TruncateAt.END; maxWidth = kit.px(170)
    }
    private var lastLine = ""
    private var face = -1

    init {
        orientation = VERTICAL
        isClickable = true
        isFocusable = true
        setPadding(kit.px(10), kit.px(5), kit.px(12), kit.px(5))
        minimumWidth = kit.px(88)
        val top = kit.row()
        top.addView(dot, LayoutParams(kit.px(10), kit.px(10)).apply { marginEnd = kit.px(7) })
        top.addView(name)
        top.addView(battery, LayoutParams(kit.px(17), kit.px(9)).apply { marginStart = kit.px(8); marginEnd = kit.px(4) })
        top.addView(pct)
        addView(top)
        addView(line, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { topMargin = kit.px(3); marginStart = kit.px(17) })
        setFace(0)
    }

    /** 0 = normal, 1 = shown in the chart, 2 = left out. */
    private fun setFace(f: Int) {
        if (f == face) return
        face = f
        background = kit.pressable(when (f) {
            1 -> kit.rounded(Pal.alpha(accent, 26), 14, accent, 1.3f)
            2 -> kit.rounded(Pal.SURFACE, 14, Pal.OUTLINE, 1)
            else -> kit.rounded(Pal.SURFACE2, 14, Pal.OUTLINE, 1)
        }, 14, accent)
        alpha = if (f == 2) 0.5f else 1f
    }

    fun show(d: DeviceStatus, inChart: Boolean) {
        id = d.id
        val n = shortName(d.kind, d.name)
        if (name.text.toString() != n) name.text = n
        contentDescription = "${d.name}, ${d.state}"
        dot.color = Pal.tone(d.tone)
        dot.pulse = d.tone == Tone.RECORDING
        battery.visibility = if (d.battery == null && d.charging == null) GONE else VISIBLE
        battery.set(d.battery, d.charging)
        val p = d.battery?.let { "$it%" } ?: ""
        if (pct.text.toString() != p) pct.text = p
        val detail = listOfNotNull(d.detail.takeIf { it.isNotBlank() }, d.rssi?.let { "$it dBm" }).joinToString(" · ")
        val full = if (detail.isEmpty()) d.state else "${d.state} · $detail"
        if (full != lastLine) {
            lastLine = full
            line.text = SpannableStringBuilder(full).apply {
                //an empty span would throw: only colour a state that has words
                if (d.state.isNotEmpty()) setSpan(ForegroundColorSpan(if (d.tone == Tone.OFF) Pal.TEXT2 else Pal.tone(d.tone)),
                    0, d.state.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            line.visibility = if (full.isEmpty()) GONE else VISIBLE
        }
        setFace(if (!d.chosen) 2 else if (inChart) 1 else 0)
    }
}

/**
 * The newest seconds of up to four traces, newest at the right, auto-scaled (widens at once,
 * narrows slowly so it does not jump). The screen calls invalidate() about 20 times a second while
 * it is visible. Nothing is allocated while drawing: the samples go into arrays made once, the
 * numbers into a reused char array.
 *
 * Tap: switch between the raw signal and the signal with each trace's mean removed (shows small
 * vibrations riding on gravity).
 */
class LiveChart(ctx: Context, private val kit: Kit, private val accent: Int) : View(ctx) {
    companion object { const val CAP = 16384 }

    var source: LiveSource? = null
    /** What the chart says when there is nothing to draw. */
    var idleText = "waiting for data"
        set(v) { if (field != v) { field = v; invalidate() } }
    var meanRemoved = false
        private set

    private val bufs = Array(4) { FloatArray(CAP) }
    private val means = FloatArray(4)
    private val paths = Array(4) { Path() }
    private val chars = CharArray(32)
    private var want = 500
    private var seconds = 5.0
    private var right = ""
    private var lo = Float.NaN
    private var hi = Float.NaN

    private val trace = Array(4) { Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeJoin = Paint.Join.ROUND; strokeCap = Paint.Cap.ROUND
        strokeWidth = kit.pxf(1.5f); color = Pal.TRACES[it]
    } }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val plotBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Pal.alpha(Pal.BG, 110) }
    private val plotBox = RectF()
    private val grid = Paint().apply { color = Pal.GRID; strokeWidth = kit.pxf(1) }
    private val midGrid = Paint().apply { color = Pal.OUTLINE; strokeWidth = kit.pxf(1) }
    private val axis = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Pal.MUTED; textSize = kit.pxf(9.5f); typeface = Faces.MONO
    }
    private val rightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Pal.MUTED; textSize = kit.pxf(10.5f); typeface = Faces.MONO; textAlign = Paint.Align.RIGHT
    }
    private val legendName = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Pal.MUTED; textSize = kit.pxf(10f); typeface = Faces.BODY
    }
    private val legendValue = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Pal.TEXT; textSize = kit.pxf(10.5f); typeface = Faces.MONO
    }
    private val note = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Pal.MUTED; textSize = kit.pxf(12.5f); textAlign = Paint.Align.CENTER; typeface = Faces.BODY
    }
    private val modePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = accent; textSize = kit.pxf(9.5f); typeface = Faces.TITLE; textAlign = Paint.Align.RIGHT
    }

    init {
        isClickable = true
        setOnClickListener { meanRemoved = !meanRemoved; lo = Float.NaN; invalidate() }
        contentDescription = "Live chart. Tap to remove the mean."
    }

    /**
     * Unit and measured rate (a few times a second, not every frame). The window follows the
     * measured rate only when it moved by more than 3 %, so the time axis does not breathe.
     */
    fun setInfo(src: LiveSource?, windowSeconds: Double) {
        if (src == null) { right = ""; return }
        val rate = try { src.rateHz } catch (_: Exception) { 0.0 }
        val shown = try { src.sampleHz } catch (_: Exception) { rate }
        val unit = try { src.unit } catch (_: Exception) { "" }
        val r = unit + (if (shown > 0) String.format(java.util.Locale.US, " · %.1f Hz", shown) else "")
        if (r != right) right = r
        val w = windowSeconds.coerceIn(0.5, 600.0)
        val target = if (rate > 0) ceil(w * rate).toInt() else (w * 50).toInt()
        val clamped = target.coerceIn(8, CAP)
        if (w != seconds || abs(clamped - want) > want * 0.03) { want = clamped; seconds = w }
    }

    override fun onDraw(c: Canvas) {
        val left = kit.pxf(44)
        val top = kit.pxf(19)
        val rightX = width - kit.pxf(4)
        val bottom = height - kit.pxf(3)
        val w = rightX - left
        val h = bottom - top
        if (w < 10 || h < 10) return
        //header strip: the legend on the left (drawn below, once there are data), unit and rate on the right
        val src = source
        val headY = kit.pxf(11)
        val rightW = if (right.isNotEmpty()) rightPaint.measureText(right, 0, right.length) else 0f
        if (right.isNotEmpty()) c.drawText(right, 0, right.length, rightX, headY, rightPaint)
        plotBox.set(left, top, rightX, bottom)
        c.drawRoundRect(plotBox, kit.pxf(6), kit.pxf(6), plotBg)
        //time grid: one line a second (or every 2, 5, 10 s when they would crowd)
        val pxPerS = w / seconds.toFloat()
        val stepS = when { pxPerS > kit.pxf(22) -> 1; pxPerS * 2 > kit.pxf(22) -> 2; pxPerS * 5 > kit.pxf(22) -> 5; else -> 10 }
        var k = 0
        while (k * stepS <= seconds) {
            val x = rightX - k * stepS * pxPerS
            if (x >= left) c.drawLine(x, top, x, bottom, grid)
            k++
        }
        for (i in 0..4) {
            val y = top + h * i / 4f
            c.drawLine(left, y, rightX, y, if (i == 2) midGrid else grid)
        }
        val age = try { src?.ageMs ?: Long.MAX_VALUE } catch (_: Exception) { Long.MAX_VALUE }
        if (src == null || age > 2000) { drawNote(c, left, top, w, h); return }
        val nch = try { min(src.channels.size, 4) } catch (_: Exception) { 0 }
        var n = try { src.snapshot(want, bufs) } catch (_: Exception) { 0 }
        n = min(n, min(want, CAP))
        if (n < 2 || nch == 0) { drawNote(c, left, top, w, h); return }
        //means, then the range of what is drawn
        var mn = Float.MAX_VALUE
        var mx = -Float.MAX_VALUE
        for (ch in 0 until nch) {
            val b = bufs[ch]
            var m = 0.0
            if (meanRemoved) { for (i in 0 until n) m += b[i]; m /= n }
            means[ch] = m.toFloat()
            val off = means[ch]
            for (i in 0 until n) {
                val v = b[i] - off
                if (v < mn) mn = v
                if (v > mx) mx = v
            }
        }
        if (!mn.isFinite() || !mx.isFinite()) { drawNote(c, left, top, w, h); return }
        val mid = (mn + mx) / 2f
        val half = max((mx - mn) / 2f * 1.12f, max(1e-4f, abs(mid) * 1e-3f))
        val wantLo = mid - half
        val wantHi = mid + half
        if (lo.isNaN() || hi.isNaN()) { lo = wantLo; hi = wantHi }
        lo = if (wantLo < lo) wantLo else lo + (wantLo - lo) * 0.08f
        hi = if (wantHi > hi) wantHi else hi + (wantHi - hi) * 0.08f
        val span = hi - lo
        //value labels
        val dec = Num.decimalsFor(span)
        for (i in 0..2) {
            val v = hi - span * i / 2f
            val y = top + h * i / 2f
            val len = Num.format(chars, v, dec)
            c.drawText(chars, 0, len, 0f, y + axis.textSize * (if (i == 0) 0.9f else if (i == 2) -0.2f else 0.35f), axis)
        }
        //traces: one point per sample when they fit, else the min and max of each pixel column
        val step = w / (want - 1).coerceAtLeast(1)
        val offset = want - n
        //samples that fall on one pixel column
        val perCol = max(1, (1f / step).toInt())
        for (ch in 0 until nch) {
            val b = bufs[ch]
            val off = means[ch]
            val path = paths[ch]
            path.rewind()
            if (perCol <= 2) {
                for (i in 0 until n) {
                    val px = left + (offset + i) * step
                    val py = top + (hi - (b[i] - off)) / span * h
                    if (i == 0) path.moveTo(px, py) else path.lineTo(px, py)
                }
            } else {
                var i = 0
                var first = true
                while (i < n) {
                    val end = min(n, i + perCol)
                    var a = Float.MAX_VALUE; var z = -Float.MAX_VALUE
                    for (j in i until end) { val v = b[j] - off; if (v < a) a = v; if (v > z) z = v }
                    val px = left + (offset + i) * step
                    val ya = top + (hi - a) / span * h
                    val yz = top + (hi - z) / span * h
                    if (first) { path.moveTo(px, ya); first = false } else path.lineTo(px, ya)
                    path.lineTo(px, yz)
                    i = end
                }
            }
            c.drawPath(path, trace[ch])
        }
        //legend: newest value of each trace, as far as it fits left of the rate
        var lx = kit.pxf(2)
        val limit = rightX - rightW - kit.pxf(10)
        for (ch in 0 until nch) {
            val nm = try { src.channels[ch] } catch (_: Exception) { "" }
            val len = Num.format(chars, b(ch, n), Num.decimalsFor(span) + 1)
            val need = kit.pxf(9) + legendName.measureText(nm, 0, nm.length) + kit.pxf(4) + legendValue.measureText(chars, 0, len)
            if (lx + need > limit) break
            dotPaint.color = Pal.TRACES[ch]
            c.drawCircle(lx + kit.pxf(3), headY - kit.pxf(3.5f), kit.pxf(3), dotPaint)
            lx += kit.pxf(9)
            c.drawText(nm, 0, nm.length, lx, headY, legendName)
            lx += legendName.measureText(nm, 0, nm.length) + kit.pxf(4)
            c.drawText(chars, 0, len, lx, headY, legendValue)
            lx += legendValue.measureText(chars, 0, len) + kit.pxf(12)
        }
        if (meanRemoved) c.drawText("mean removed", 0, 12, rightX - kit.pxf(2), top + modePaint.textSize + kit.pxf(2), modePaint)
    }

    private fun b(ch: Int, n: Int) = bufs[ch][n - 1]

    private fun drawNote(c: Canvas, left: Float, top: Float, w: Float, h: Float) {
        lo = Float.NaN; hi = Float.NaN
        val t = idleText
        c.drawText(t, 0, t.length, left + w / 2f, top + h / 2f + note.textSize * 0.35f, note)
    }
}

/**
 * The one big button: red "Record" when every device is ready, dim when not (a tap says why),
 * a stop square with the time while recording, a spinner while saving.
 */
class RecordPill(ctx: Context, private val kit: Kit) : View(ctx) {
    enum class Mode { NOT_READY, READY, COUNTDOWN, STARTING, RECORDING, SAVING }

    private var mode = Mode.NOT_READY
    private var label = "Record"
    /** The start countdown shown in [Mode.COUNTDOWN] (its arc follows the real second). */
    var clock: CountdownClock? = null
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val txt = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Faces.TITLE; textSize = kit.pxf(17) }
    private val box = RectF()
    private val dash = DashPathEffect(floatArrayOf(kit.pxf(4), kit.pxf(4)), 0f)

    init { isClickable = true; isFocusable = true; contentDescription = "Record" }

    fun set(m: Mode, text: String) {
        if (m == mode && text == label) return
        mode = m
        label = text
        contentDescription = text
        invalidate()
    }

    override fun drawableStateChanged() { super.drawableStateChanged(); invalidate() }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        c.save()
        if (isPressed) c.scale(0.97f, 0.97f, w / 2f, h / 2f)
        val r = h / 2f
        val t = SystemClock.uptimeMillis()
        box.set(kit.pxf(1), kit.pxf(1), w - kit.pxf(1), h - kit.pxf(1))
        p.pathEffect = null
        when (mode) {
            Mode.READY -> {
                p.style = Paint.Style.FILL; p.color = Pal.RED
                c.drawRoundRect(box, r, r, p)
            }
            Mode.NOT_READY -> {
                p.style = Paint.Style.FILL; p.color = Pal.SURFACE2
                c.drawRoundRect(box, r, r, p)
                p.style = Paint.Style.STROKE; p.strokeWidth = kit.pxf(1); p.color = Pal.OUTLINE
                c.drawRoundRect(box, r, r, p)
            }
            Mode.STARTING, Mode.SAVING, Mode.COUNTDOWN -> {
                val col = if (mode == Mode.COUNTDOWN) Pal.RED else Pal.BLUE
                p.style = Paint.Style.FILL; p.color = Pal.alpha(col, 30)
                c.drawRoundRect(box, r, r, p)
                p.style = Paint.Style.STROKE; p.strokeWidth = kit.pxf(1.2f); p.color = Pal.alpha(col, 150)
                p.pathEffect = dash
                c.drawRoundRect(box, r, r, p)
                p.pathEffect = null
            }
            Mode.RECORDING -> {
                val b = 0.5f + 0.5f * sin(t * 2 * PI / 1500.0).toFloat()
                p.style = Paint.Style.FILL; p.color = Pal.alpha(Pal.RED, (34 + 26 * b).toInt())
                c.drawRoundRect(box, r, r, p)
                p.style = Paint.Style.STROKE; p.strokeWidth = kit.pxf(1.5f); p.color = Pal.RED
                c.drawRoundRect(box, r, r, p)
            }
        }
        //mark and text, centred together. The text shrinks when it would not fit (narrow phone, large font)
        val markW = h * 0.36f
        txt.color = when (mode) {
            Mode.READY -> 0xFFFFFFFF.toInt(); Mode.NOT_READY -> Pal.TEXT2; Mode.RECORDING -> Pal.TEXT; Mode.COUNTDOWN -> Pal.RED; else -> Pal.BLUE
        }
        txt.textSize = kit.pxf(17) * resources.configuration.fontScale.coerceIn(0.85f, 1.3f)
        var tw = txt.measureText(label)
        val room = w - h * 0.6f - markW - kit.pxf(10)
        if (tw > room && tw > 0f) {
            txt.textSize = max(kit.pxf(10), txt.textSize * room / tw)
            tw = txt.measureText(label)
        }
        val total = markW + kit.pxf(10) + tw
        val x0 = (w - total) / 2f
        val cy = h / 2f
        p.style = Paint.Style.FILL
        when (mode) {
            Mode.READY -> { p.color = 0xFFFFFFFF.toInt(); c.drawCircle(x0 + markW / 2f, cy, markW * 0.42f, p) }
            Mode.NOT_READY -> { p.color = Pal.alpha(Pal.RED, 150); c.drawCircle(x0 + markW / 2f, cy, markW * 0.4f, p) }
            Mode.RECORDING -> {
                p.color = Pal.RED
                val s = markW * 0.36f
                box.set(x0 + markW / 2f - s, cy - s, x0 + markW / 2f + s, cy + s)
                c.drawRoundRect(box, s * 0.35f, s * 0.35f, p)
            }
            Mode.STARTING, Mode.SAVING -> {
                p.style = Paint.Style.STROKE; p.strokeWidth = kit.pxf(2.2f); p.strokeCap = Paint.Cap.ROUND; p.color = Pal.BLUE
                val s = markW * 0.4f
                box.set(x0 + markW / 2f - s, cy - s, x0 + markW / 2f + s, cy + s)
                c.drawArc(box, (t % 1000) * 0.36f, 260f, false, p)
            }
            Mode.COUNTDOWN -> {
                //the second running out, as a shrinking arc
                p.style = Paint.Style.STROKE; p.strokeWidth = kit.pxf(2.2f); p.strokeCap = Paint.Cap.ROUND; p.color = Pal.RED
                val s = markW * 0.4f
                box.set(x0 + markW / 2f - s, cy - s, x0 + markW / 2f + s, cy + s)
                c.drawArc(box, -90f, 360f * (clock?.fractionOfSecond(t) ?: (1f - (t % 1000) / 1000f)), false, p)
            }
        }
        c.drawText(label, x0 + markW + kit.pxf(10), cy + txt.textSize * 0.35f, txt)
        c.restore()
        if (mode != Mode.READY && mode != Mode.NOT_READY && isShown) postInvalidateDelayed(40)
    }
}

/**
 * One device kind on the main screen: its name in its colour, its devices as chips, and its
 * live chart. Off in Settings, or no device listed: one line, no chart, so the others get the room.
 */
@SuppressLint("ViewConstructor")
class KindPanel(ctx: Context, private val kit: Kit, val kind: Kind,
                private val onChip: (DeviceStatus, Boolean) -> Unit,
                private val onMessage: () -> Unit) : LinearLayout(ctx) {
    val accent = Pal.accent(kind)
    val chart = LiveChart(ctx, kit, accent)
    private val summary = kit.text(11f, Pal.MUTED, Faces.MONO).apply {
        maxLines = 1; gravity = Gravity.END; ellipsize = TextUtils.TruncateAt.END; maxWidth = kit.px(180)
    }
    private val liveTitle = kit.text(11.5f, Pal.TEXT2).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
    private val chipRow = kit.row()
    private val chipScroll = HorizontalScrollView(ctx).apply {
        isHorizontalScrollBarEnabled = false
        overScrollMode = OVER_SCROLL_NEVER
        addView(chipRow)
    }
    private val message = kit.text(13f, Pal.TEXT2).apply {
        setPadding(kit.px(12), kit.px(9), kit.px(12), kit.px(9))
        background = kit.pressable(kit.rounded(Pal.SURFACE2, 14, Pal.OUTLINE, 1), 14, accent)
        isClickable = true
        setOnClickListener { onMessage() }
    }
    private val chips = ArrayList<DeviceChip>()
    private var statuses: List<DeviceStatus> = emptyList()
    var off = false
        private set

    init {
        orientation = VERTICAL
        background = kit.tinted(accent, 20)
        setPadding(kit.px(12), kit.px(9), kit.px(12), kit.px(5))
        val head = kit.row()
        head.addView(View(ctx).apply { background = kit.rounded(accent, 4) }, LayoutParams(kit.px(8), kit.px(8)).apply { marginEnd = kit.px(8) })
        head.addView(kit.text(13.5f, accent, Faces.TITLE).apply { text = kind.label; letterSpacing = 0.02f; maxLines = 1 })
        head.addView(liveTitle, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = kit.px(10) })
        head.addView(summary, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginStart = kit.px(8) })
        addView(head)
        addView(chipScroll, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = kit.px(7) })
        addView(message, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { topMargin = kit.px(7) })
        addView(chart, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = kit.px(4) })
        message.visibility = GONE
    }

    /** The chart's source (a few times a second): its title goes in the header, unit and rate on the chart. */
    fun setLive(src: LiveSource?, windowSeconds: Double) {
        chart.source = src
        chart.setInfo(src, windowSeconds)
        val t = src?.let { try { it.title } catch (_: Exception) { "" } } ?: ""
        if (liveTitle.text.toString() != t) liveTitle.text = t
    }

    /** Off in Settings: only the header and a line, no chart ([setChart]). Back on: the screen decides the chart. */
    fun setOff(isOff: Boolean) {
        off = isOff
        if (isOff) setChart(false)
    }

    /**
     * The chart, or none. Without it the panel keeps only its header and its line and stops taking a share of the
     * height. Four kinds share the screen, so a kind that is off or lists no device leaves the room to the others.
     */
    fun setChart(shown: Boolean) {
        val v = if (shown) VISIBLE else GONE
        if (chart.visibility == v) return
        chart.visibility = v
        val lp = layoutParams as? LayoutParams ?: return
        lp.height = if (shown) 0 else LayoutParams.WRAP_CONTENT
        lp.weight = if (shown) 1f else 0f
        layoutParams = lp
    }

    fun setSummary(t: String) { if (summary.text.toString() != t) summary.text = t }

    /** The devices as chips (made once per device, updated in place), or [msg] when there are none. */
    fun show(list: List<DeviceStatus>, msg: String?, inChart: (DeviceStatus) -> Boolean) {
        statuses = list
        if (msg != null) {
            if (message.text.toString() != msg) message.text = msg
            message.visibility = VISIBLE
        } else message.visibility = GONE
        chipScroll.visibility = if (list.isEmpty()) GONE else VISIBLE
        //the same devices in the same order are updated. Otherwise the row is rebuilt
        val same = chips.size == list.size && chips.indices.all { chips[it].id == list[it].id }
        if (!same) {
            chipRow.removeAllViews()
            chips.clear()
            for (i in list.indices) {
                val chip = DeviceChip(context, kit, accent)
                chip.setOnClickListener { statuses.getOrNull(chips.indexOf(chip))?.let { s -> onChip(s, false) } }
                chip.setOnLongClickListener { statuses.getOrNull(chips.indexOf(chip))?.let { s -> onChip(s, true) }; true }
                chipRow.addView(chip, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
                    .apply { if (i > 0) marginStart = kit.px(8) })
                chips.add(chip)
            }
        }
        for ((i, d) in list.withIndex()) chips[i].show(d, inChart(d))
    }
}
