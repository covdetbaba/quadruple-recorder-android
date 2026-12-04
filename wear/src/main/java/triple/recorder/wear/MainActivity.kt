package triple.recorder.wear

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import triple.recorder.link.WatchLink
import java.util.Locale

/**
 * The only screen of the watch app. Opening it starts [RecorderService], which then serves the phone also
 * with the screen off. The screen shows what the service does and refreshes every 500 ms while visible.
 * The phone controls the recording: the watch only has Close, which ends the service. Close is off while a
 * recording runs or a file is being sent, and it asks for a second tap while the last recording is still
 * kept on the watch ([CloseRule]).
 *
 * Round screens cut the corners: the column is centered and padded by about 12 % of the width.
 */
class MainActivity : Activity() {
    companion object {
        private const val BG = 0xFF0B0E13.toInt()
        private const val FG = 0xFFE9EDF3.toInt()
        private const val DIM = 0xFFA4AEBC.toInt()
        private const val READY = 0xFF3DDBB4.toInt()
        private const val RECORDING = 0xFFFF6B6B.toInt()
        private const val WARN = 0xFFFFB547.toInt()
        private const val BUTTON = 0xFF1C2330.toInt()
        private const val REFRESH_MS = 500L
        /** How the phone app gets the kept recordings ([what]: "it" or "them"). The phone can fetch only while this app is open. */
        private fun fetchHint(what: String) = "Fetch $what in the phone app with Settings > Watch > Fetch recordings kept " +
            "on the watch, while this app is open. The watch keeps the ${Recordings.KEEP} newest recordings."
    }

    private val ui = Handler(Looper.getMainLooper())
    private lateinit var scroll: ScrollView
    private lateinit var state: TextView
    private lateinit var streams: TextView
    private lateinit var battery: TextView
    private lateinit var phone: TextView
    private lateinit var stored: TextView
    private lateinit var note: TextView
    private lateinit var close: Button

    private var batteryAtMs = 0L
    private var batteryText = ""
    /** elapsedRealtime() of the first tap on Close that warned (0 = none). */
    private var warnedAtMs = 0L

    private val refresh = object : Runnable {
        override fun run() {
            show()
            ui.postDelayed(this, REFRESH_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        RecorderService.start(this)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        setContentView(build())
    }

    override fun onResume() {
        super.onResume()
        RecorderService.start(this)
        batteryAtMs = 0L
        ui.removeCallbacks(refresh)
        ui.post(refresh)
        //the crown and the bezel scroll the focused view
        scroll.requestFocus()
    }

    override fun onPause() {
        ui.removeCallbacks(refresh)
        super.onPause()
    }

    //------------------------------------------------------------------ layout
    private fun dp(v: Float): Int = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics).toInt()

    private fun text(sizeSp: Float, color: Int, bold: Boolean = false): TextView = TextView(this).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
        setTextColor(color)
        gravity = Gravity.CENTER_HORIZONTAL
        if (bold) typeface = Typeface.DEFAULT_BOLD
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            .apply { topMargin = dp(4f) }
    }

    private fun build(): View {
        val dm = resources.displayMetrics
        val padH = (dm.widthPixels * 0.12f).toInt()
        val padV = (dm.heightPixels * 0.12f).toInt()
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(padH, padV, padH, padV)
        }
        col.addView(text(15f, FG, bold = true).apply { text = getString(R.string.app_name) })
        state = text(14f, READY, bold = true)
        streams = text(12f, FG)
        battery = text(12f, DIM)
        phone = text(12f, DIM)
        stored = text(12f, DIM)
        //why Close is off or asks for a second tap, right above it
        note = text(12f, WARN).apply { visibility = View.GONE }
        for (v in listOf(state, streams, battery, phone, stored, note)) col.addView(v)
        close = Button(this).apply {
            text = "Close"
            isAllCaps = false
            setTextColor(FG)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            background = GradientDrawable().apply { cornerRadius = dp(20f).toFloat(); setColor(BUTTON) }
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(40f)).apply { topMargin = dp(10f) }
            minWidth = dp(96f)
            setOnClickListener { onClose() }
        }
        col.addView(close)
        scroll = ScrollView(this).apply {
            setBackgroundColor(BG)
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            isFocusable = true
            isFocusableInTouchMode = true
            addView(col)
        }
        return scroll
    }

    //------------------------------------------------------------------ contents
    private fun show() {
        val nowMs = SystemClock.elapsedRealtime()
        if (batteryAtMs == 0L || nowMs - batteryAtMs > 5000) {
            batteryAtMs = nowMs
            val (pct, charging) = WatchInfo.battery(this)
            batteryText = (if (pct >= 0) "Battery $pct %" else "Battery unknown") + if (charging) ", charging" else ""
        }
        battery.text = batteryText
        val svc = RecorderService.instance
        if (svc == null) {
            val why = RecorderService.startProblem
            state.text = if (why != null) "Failed: the recorder did not start ($why)." else "Starting"
            state.setTextColor(if (why != null) WARN else DIM)
            streams.text = ""
            phone.text = ""
            stored.text = storedText(Recordings.names(Recordings.stored(this, null)))
            setNote("")
            setClose(true)
            return
        }
        val r = svc.recorder
        val st = r.state
        //without the foreground the system may stop the app with the screen off: say so instead of "ready"
        val fg = RecorderService.foregroundProblem
        state.text = when {
            st == WatchLink.RECORDING -> "Recording " + clock(nowMs - r.startedMs)
            st == WatchLink.STOPPING -> "Stopping"
            st == WatchLink.FAILED -> "Failed: " + r.message.ifEmpty { "no reason given." }
            fg != null -> "Failed: the recorder could not run in the foreground ($fg)."
            else -> "Ready for the phone"
        }
        state.setTextColor(when {
            st == WatchLink.RECORDING -> RECORDING
            st == WatchLink.STOPPING -> DIM
            st == WatchLink.FAILED || fg != null -> WARN
            else -> READY
        })
        streams.text = streamsText(r, st)
        val last = svc.lastPhoneMs
        phone.text = if (last == 0L) "Phone: no message yet" else "Phone: last message ${(nowMs - last) / 1000} s ago"
        stored.text = storedText(Recordings.names(Recordings.stored(this, r.openFile)))
        val sending = svc.sending
        val enabled = CloseRule.enabled(st, sending)
        //a warning from before a recording or a transfer does not answer what the screen shows now
        if (!enabled) warnedAtMs = 0L
        setNote(when {
            sending -> "Sending a recording to the phone."
            CloseRule.warned(warnedAtMs, nowMs) -> "The phone has not confirmed that it has ${r.session}. Tap Close again to close."
            else -> ""
        })
        setClose(enabled)
    }

    private fun setNote(text: String) {
        note.text = text
        note.visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun setClose(enabled: Boolean) {
        close.isEnabled = enabled
        close.alpha = if (enabled) 1f else 0.4f
    }

    /**
     * Close: end the service and the screen. While the file of the last recording is still on the watch, the
     * phone may not have fetched it yet: the first tap only warns ([CloseRule]).
     */
    private fun onClose() {
        val svc = RecorderService.instance
        //the button shows the last refresh, up to 500 ms old: a recording or a transfer may have begun since
        if (svc != null && !CloseRule.enabled(svc.recorder.state, svc.sending)) { show(); return }
        val r = svc?.recorder
        val name = r?.session.orEmpty()
        val kept = r != null && !r.busy && name.isNotEmpty() && Recordings.file(this, name).isFile
        val now = SystemClock.elapsedRealtime()
        if (!CloseRule.closes(kept, warnedAtMs, now)) {
            warnedAtMs = now
            show()
            return
        }
        RecorderService.stop(this)
        finish()
    }

    private fun streamsText(r: SensorRecorder, st: Int): String {
        val rows = r.rows()
        if (rows.isEmpty()) {
            val problem = r.message
            return if (st == WatchLink.IDLE && problem.isNotEmpty()) problem else "No recording yet."
        }
        val head = if (st == WatchLink.RECORDING || st == WatchLink.STOPPING) "" else "Last recording ${r.session}\n"
        val lines = rows.joinToString("\n") { row ->
            val c = row.count
            val rate = if (c.rateHz > 0) WatchInfo.hz(c.rateHz) + " Hz, " else ""
            "${WatchInfo.label(row.stream, row.extra)}: $rate${String.format(Locale.US, "%,d", c.count)} samples"
        }
        val note = if (st == WatchLink.IDLE && r.message.isNotEmpty()) "\n" + r.message else ""
        return head + lines + note
    }

    /**
     * The recordings the phone has not confirmed. The phone fetches a recording right after its Stop, and later
     * only when the user asks for it in the phone app. So the text says how.
     */
    private fun storedText(names: List<String>): String = when (names.size) {
        0 -> "No recording is kept on the watch."
        1 -> "Not confirmed by the phone: 1 recording\n" + names[0] + "\n" + fetchHint("it")
        else -> "Not confirmed by the phone: ${names.size} recordings\n" + names.take(3).joinToString("\n") +
            (if (names.size > 3) "\nand ${names.size - 3} more" else "") + "\n" + fetchHint("them")
    }

    private fun clock(ms: Long): String {
        val s = maxOf(ms, 0L) / 1000
        val h = s / 3600
        val m = (s / 60) % 60
        val sec = s % 60
        return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, sec) else String.format(Locale.US, "%d:%02d", m, sec)
    }
}
