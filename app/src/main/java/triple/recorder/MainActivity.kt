package triple.recorder

import android.Manifest
import android.animation.ObjectAnimator
import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.Settings
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max

/**
 * Main screen. Everything needed while recording fits on one screen without scrolling: the phase,
 * the four device kinds (their devices as chips and their live charts, stacked), and one Record
 * button. While recording, the bottom bar holds the touch lock, Mark and Stop. The Hub does the
 * work. This screen only shows it and passes the taps on.
 */
class MainActivity : Activity(), HubListener, StartCountdown.Listener {
    companion object {
        /** The touch lock is on (kept when the screen is rebuilt, e.g. after a theme change). */
        @Volatile private var locked = false
        /** The recording the touch lock came on for by itself (once per recording). */
        private var autoLockedFor = ""
        private val NEWLINES = Regex("\\s*\\n\\s*")
    }

    private val ui = Handler(Looper.getMainLooper())
    private lateinit var kit: Kit
    private lateinit var snack: Snack
    /** The look this screen was built with: rebuilt when Settings or the phone changes it. */
    private var appliedDark = true

    private lateinit var phaseChip: LinearLayout
    private lateinit var phaseDot: PulseDot
    private lateinit var phaseText: TextView
    private lateinit var recordingsBtn: IconButton
    private lateinit var testText: TextView
    private lateinit var noteText: TextView
    private lateinit var durationTag: TextView
    private lateinit var notice: LinearLayout
    private val panels = LinkedHashMap<Kind, KindPanel>()
    private val panelAction = HashMap<Kind, Action>()
    private lateinit var logHead: LinearLayout
    private lateinit var logLineView: TextView
    private lateinit var logChevron: Glyph
    private lateinit var logScroll: ScrollView
    private lateinit var logText: TextView
    private lateinit var tileScan: Tile
    private lateinit var tileConnect: Tile
    private lateinit var tileShare: Tile
    private lateinit var tileLock: Tile
    private lateinit var mark: MarkButton
    private lateinit var record: RecordPill
    private lateinit var countOverlay: FrameLayout
    private lateinit var countView: CountdownView
    private lateinit var countInfo: TextView
    private lateinit var countHint: TextView
    private lateinit var lockOverlay: FrameLayout
    private lateinit var lockHint: TextView

    /** What a tap on a kind's message line does. WATCH_TAB: Settings opened on the Watch tab (how to start the watch app). */
    private enum class Action { NONE, SETTINGS, PERMISSION, BLUETOOTH_ON, SCAN, WATCH_TAB }

    private class LogLine(val text: String, val warn: Boolean)
    private val logLines = ArrayList<LogLine>()
    private val incoming = ConcurrentLinkedQueue<LogLine>()
    private var logOpen = false
    private var logDirty = true

    /** On screen and in front (between onResume and onPause). The Hub and the countdown are heard longer (until onDestroy). */
    @Volatile private var resumed = false
    private var frame = 0L
    private val refreshPosted = AtomicBoolean(false)
    /** Record pressed at (uptime ms): a second tap right after it is not taken as Stop. */
    private var recordPressedAt = 0L
    private var noticeKey = ""
    private val savingLines = LinkedHashMap<Kind, TextView>()
    /** The result card of this session was closed by the user. */
    private var dismissedSession = ""
    private val lastSaveOk get() = Hub.lastSaveOk
    /** The show-over-the-lock-screen flags as last set (null: not yet). */
    private var overLockApplied: Boolean? = null
    /** Label of the next marks (kept in ui_state). */
    private var markLabel = MarkLabels.DEFAULT

    //================================================================= layout
    override fun onCreate(savedInstanceState: Bundle?) {
        appliedDark = Themes.apply(this)
        super.onCreate(savedInstanceState)
        Hub.init(this)
        kit = Kit(this)
        markLabel = MarkLabels.clean(uiPrefs.getString("mark_label", MarkLabels.DEFAULT))
        val px = { v: Number -> kit.px(v) }
        val match = kit.match
        val wrap = kit.wrap

        val root = FrameLayout(this).apply { setBackgroundColor(Pal.BG) }
        val col = kit.column().apply { setPadding(px(16), px(10), px(16), px(12)) }
        root.addView(col, FrameLayout.LayoutParams(match, match))

        //header: name, phase, recordings, settings
        val header = kit.row()
        header.addView(kit.title("Quadruple Recorder", 23f).apply {
            maxLines = 1
            //the longer name since 1.4: shrink to fit the row (down to 16 sp) before it is cut short
            setAutoSizeTextTypeUniformWithConfiguration(16, 23, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
            ellipsize = TextUtils.TruncateAt.END
        }, kit.lp(0, wrap, 1f))
        phaseChip = kit.row().apply { setPadding(px(10), px(6), px(12), px(6)) }
        phaseDot = PulseDot(this, kit)
        phaseChip.addView(phaseDot, kit.lp(px(10), px(10)).apply { marginEnd = px(6) })
        phaseText = kit.text(12.5f, Pal.TEXT2, Faces.TITLE).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END; maxWidth = px(160) }
        phaseChip.addView(phaseText)
        header.addView(phaseChip)
        recordingsBtn = IconButton(this, kit, Glyph.Kind.LIST, "Recordings", 40).apply { setOnClickListener { openRecordings() } }
        header.addView(recordingsBtn, kit.lp(px(40), px(40)).apply { marginStart = px(8) })
        val gear = IconButton(this, kit, Glyph.Kind.GEAR, "Settings", 40).apply { setOnClickListener { openSettings(-1) } }
        header.addView(gear, kit.lp(px(40), px(40)).apply { marginStart = px(8) })
        col.addView(header)

        //test line: what the next recording is called, and how long it runs
        val sub = kit.row().apply { setPadding(0, px(2), 0, 0) }
        testText = kit.text(13f, Pal.TEXT2).apply {
            maxLines = 1; ellipsize = TextUtils.TruncateAt.END
            setPadding(px(2), px(5), px(8), px(5))
            background = kit.pressable(kit.rounded(0x00000000, 10), 10)
            isClickable = true
            setOnClickListener { editTest() }
        }
        sub.addView(testText, kit.lp(0, wrap, 1f))
        durationTag = kit.tagChip("") { openSettings(SettingsTabs.GENERAL) }.apply {
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12f); setPadding(px(10), px(5), px(10), px(5))
            contentDescription = "Duration. Tap to open Settings."
        }
        sub.addView(durationTag)
        col.addView(sub)
        //the test note, one line (tap to edit it with the test name)
        noteText = kit.text(11.5f, Pal.MUTED).apply {
            maxLines = 1; ellipsize = TextUtils.TruncateAt.END
            setPadding(px(2), 0, px(8), px(2))
            visibility = View.GONE
            isClickable = true
            setOnClickListener { editTest() }
        }
        col.addView(noteText, kit.lp(match, wrap))
        col.addView(kit.gap(8))

        //saving progress / result of the last recording
        notice = kit.card(10).apply { visibility = View.GONE; (layoutParams as LinearLayout.LayoutParams).bottomMargin = px(10) }
        col.addView(notice)

        //the four kinds, each with its chips and chart, share the height. A kind that is off or lists no
        //device keeps only its header and one line (KindPanel.setChart), so the others get the room.
        val box = kit.column()
        val kinds = Kind.values()
        for (k in kinds) {
            val p = KindPanel(this, kit, k, { d, long -> chipTapped(k, d, long) }, { panelTapped(k) })
            panels[k] = p
            //a gap below every panel but the last: 8 dp, not 10, since four panels share the height
            box.addView(p, LinearLayout.LayoutParams(match, 0, 1f).apply { if (k != kinds.last()) bottomMargin = px(8) })
        }
        col.addView(box, kit.lp(match, 0, 1f))

        //log: the newest line, and a tap shows more
        val logCard = kit.column().apply {
            background = kit.rounded(Pal.SURFACE, 16, Pal.OUTLINE, 1)
            setPadding(px(12), px(2), px(6), px(2))
        }
        logHead = kit.row().apply {
            isClickable = true
            contentDescription = "Log. Tap to open or close."
            setOnClickListener { logOpen = !logOpen; logDirty = true; renderLog() }
        }
        logLineView = kit.text(11.5f, Pal.TEXT2, Faces.MONO).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
        logHead.addView(logLineView, kit.lp(0, wrap, 1f))
        logChevron = Glyph(this, kit, Glyph.Kind.CHEVRON_UP, Pal.MUTED)
        logHead.addView(logChevron, kit.lp(px(30), px(30)))
        logCard.addView(logHead)
        logText = kit.text(11f, Pal.TEXT2, Faces.MONO).apply { setTextIsSelectable(true); setLineSpacing(kit.pxf(3), 1f) }
        logScroll = ScrollView(this).apply { addView(logText); visibility = View.GONE; isVerticalScrollBarEnabled = true }
        logCard.addView(logScroll, kit.lp(match, (resources.displayMetrics.heightPixels * 0.27f).toInt()).apply { bottomMargin = px(8) })
        col.addView(logCard, kit.lp(match, wrap).apply { topMargin = px(10) })

        //bottom bar. Idle: Scan, Connect, Share and the big Record button. Recording: Lock, Mark and Stop.
        val dock = kit.row().apply { setPadding(0, px(10), 0, 0) }
        tileScan = Tile(Glyph.Kind.SCAN, "Scan") { scan() }
        tileConnect = Tile(Glyph.Kind.LINK, "Connect") { connectPressed() }
        tileShare = Tile(Glyph.Kind.SHARE, "Share") { share() }
        tileLock = Tile(Glyph.Kind.LOCK, "Lock") { lockNow() }
        for (t in listOf(tileScan, tileConnect, tileShare, tileLock))
            dock.addView(t.view, kit.lp(px(if (t === tileConnect) 72 else 62), px(58)).apply { marginEnd = px(8) })
        mark = MarkButton()
        dock.addView(mark.view, kit.lp(0, px(58), 1f).apply { marginEnd = px(8) })
        record = RecordPill(this, kit).apply { setOnClickListener { recordPressed() } }
        dock.addView(record, kit.lp(0, px(58), 1f))
        tileLock.view.visibility = View.GONE
        mark.view.visibility = View.GONE
        col.addView(dock, kit.lp(match, wrap))

        snack = Snack(kit, root, 86)
        buildLockOverlay(root)
        buildCountdownOverlay(root)
        setContentView(root)
        Themes.bars(this)

        if (savedInstanceState == null) {
            Hub.info("Quadruple Recorder ${BuildConfig.VERSION_NAME}. Scan finds the Yost sensors and rings. Connect keeps them connected. Record starts every device at once.")
            Hub.info("Tap a chip to exclude its device. Hold a Yost chip to chart that sensor. Tap a chart to remove its mean.")
            if (Hub.settings().watchOn) Hub.info(WatchHelp.START_LINE)
            askPermissions(firstStart = true)
        }
        //not when the activity is rebuilt after process death: the old launch intent would run its command again
        if (BuildConfig.DEBUG && savedInstanceState == null) Debug.handle(this, intent)
    }

    /** The touch lock: the charts stay visible and keep running, and every tap is caught. Holding the lock undoes it. */
    private fun buildLockOverlay(root: FrameLayout) {
        lockOverlay = FrameLayout(this).apply {
            setBackgroundColor(Pal.alpha(Pal.BG, 70))
            isClickable = true
            visibility = View.GONE
            elevation = kit.pxf(14)
            contentDescription = "Screen locked while recording. Hold the lock button to unlock."
            setOnClickListener { lockHintNow() }
        }
        val card = kit.column().apply {
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(kit.px(22), kit.px(14), kit.px(22), kit.px(12))
            background = kit.rounded(Pal.SURFACE, 26, Pal.OUTLINE, 1)
            elevation = kit.pxf(4)
            isClickable = true
            setOnClickListener { lockHintNow() }
        }
        val hold = HoldButton(this, kit, Pal.MINT, 1500, onShort = { lockHintNow() }, onDone = {
            setLocked(false)
            say("Unlocked. The lock button locks again.", Pal.MINT)
        })
        card.addView(hold, kit.lp(kit.px(72), kit.px(72)))
        lockHint = kit.text(12.5f, Pal.TEXT2, Faces.TITLE).apply { gravity = Gravity.CENTER; setPadding(0, kit.px(8), 0, 0) }
        card.addView(lockHint, kit.lp(kit.wrap, kit.wrap))
        lockOverlay.addView(card, FrameLayout.LayoutParams(kit.wrap, kit.wrap, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
            .apply { bottomMargin = kit.px(14) })
        root.addView(lockOverlay, FrameLayout.LayoutParams(kit.match, kit.match))
        resetLockHint()
    }

    /**
     * The big number between pressing Record and the start. Only Cancel or the number cancel it (not in the first
     * half second): a touch anywhere else is caught and does nothing, so a pocket cannot cancel the start.
     */
    private fun buildCountdownOverlay(root: FrameLayout) {
        countOverlay = FrameLayout(this).apply {
            setBackgroundColor(Pal.alpha(Pal.BG, 240))
            isClickable = true
            isFocusable = true
            visibility = View.GONE
            elevation = kit.pxf(16)
            setOnClickListener { countHintNow() }
        }
        val c = kit.column().apply { gravity = Gravity.CENTER_HORIZONTAL }
        c.addView(kit.label("Recording starts in", Pal.TEXT2, 13f))
        countView = CountdownView(this, kit).apply {
            isClickable = true
            isFocusable = true
            setOnClickListener { cancelCountdown() }
        }
        c.addView(countView, kit.lp(kit.px(210), kit.px(210)).apply { topMargin = kit.px(22) })
        countInfo = kit.text(13f, Pal.TEXT2).apply {
            gravity = Gravity.CENTER; maxLines = 3; setPadding(kit.px(24), kit.px(22), kit.px(24), 0); setLineSpacing(kit.pxf(2), 1f)
        }
        c.addView(countInfo, kit.lp(kit.match, kit.wrap))
        c.addView(kit.pill("Cancel", Pal.TEXT) { cancelCountdown() }, kit.lp(kit.px(170), kit.wrap).apply { topMargin = kit.px(26) })
        countHint = kit.text(12f, Pal.MUTED).apply { gravity = Gravity.CENTER; setPadding(0, kit.px(10), 0, 0) }
        c.addView(countHint, kit.lp(kit.wrap, kit.wrap))
        resetCountHint()
        countOverlay.addView(c, FrameLayout.LayoutParams(kit.match, kit.wrap, Gravity.CENTER))
        root.addView(countOverlay, FrameLayout.LayoutParams(kit.match, kit.match))
    }

    private val resetCountHintRun = Runnable { resetCountHint() }

    private fun resetCountHint() {
        countHint.text = "or tap the number"
        countHint.setTextColor(Pal.MUTED)
    }

    /** A touch beside Cancel and the number: say how to cancel, change nothing. */
    private fun countHintNow() {
        countHint.text = "To cancel: tap Cancel or the number"
        countHint.setTextColor(Pal.AMBER)
        ui.removeCallbacks(resetCountHintRun)
        ui.postDelayed(resetCountHintRun, 2600)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (BuildConfig.DEBUG) Debug.handle(this, intent)
    }

    override fun onResume() {
        super.onResume()
        //Settings (or the phone) changed the look: build the screen again in it
        if (Themes.wantDark(this) != appliedDark) { recreate(); return }
        resumed = true
        Hub.listener = this
        Hub.init(this)          //between recordings: try again to copy a recording whose copy to Documents failed
        StartCountdown.listener = this
        Hub.setPreview(true)
        val s = Hub.settings()
        if (s.keepScreenOn) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        seedLog()
        showCountdown()
        refresh()
        ui.removeCallbacks(tick)
        ui.post(tick)
        //a ZIP still being packed, or finished while this screen was away (rebuilt, screen off)
        Share.attach(this, kit) { t, c -> say(t, c) }
    }

    override fun onPause() {
        resumed = false
        ui.removeCallbacks(tick)
        Hub.setPreview(false)
        Share.detach(this)
        //the Hub and the countdown stay heard: a recording that starts or ends with the screen off still sets
        //the show-over-the-lock-screen flags (applyOverLock). Everything else waits for onResume
        super.onPause()
    }

    override fun onDestroy() {
        ui.removeCallbacksAndMessages(null)
        if (Hub.listener === this) Hub.listener = null
        if (StartCountdown.listener === this) StartCountdown.listener = null
        super.onDestroy()
    }

    @Deprecated("Android 13 and older")
    override fun onBackPressed() {
        if (StartCountdown.running) { cancelCountdown(); return }
        if (Hub.phase != Hub.Phase.IDLE || Hub.anyConnected) {
            //leaving must never end a recording or drop held links: just go to the background
            moveTaskToBack(true)
            return
        }
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    /** A dock button: an icon over a word. */
    private inner class Tile(kind: Glyph.Kind, label: String, onClick: () -> Unit) {
        val glyph = Glyph(this@MainActivity, kit, kind, Pal.TEXT)
        val text = kit.text(11.5f, Pal.TEXT2, Faces.TITLE).apply {
            this.text = label; maxLines = 1; gravity = Gravity.CENTER
            //"Disconnect" and "Scanning" must fit the tile with any font size
            setAutoSizeTextTypeUniformWithConfiguration(7, 12, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
        }
        val view = kit.column().apply {
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            contentDescription = label
            background = kit.pressable(kit.rounded(Pal.SURFACE2, 16, Pal.OUTLINE, 1), 16)
            setPadding(kit.px(3), 0, kit.px(3), 0)
            addView(glyph, kit.lp(kit.px(22), kit.px(22)))
            addView(text, kit.lp(kit.match, kit.px(15)).apply { topMargin = kit.px(4) })
            setOnClickListener { onClick() }
        }

        fun set(label: String, kind: Glyph.Kind, enabled: Boolean, color: Int = Pal.TEXT) {
            if (text.text.toString() != label) text.text = label
            view.contentDescription = label
            glyph.kind = kind
            glyph.color = color
            view.isEnabled = enabled
            view.alpha = if (enabled) 1f else 0.35f
        }

        fun show(on: Boolean) { val v = if (on) View.VISIBLE else View.GONE; if (view.visibility != v) view.visibility = v }
    }

    /**
     * Mark: the moment the finger touches the button is written to markers.csv (hammer taps, the start of a
     * walk). The narrow part on the right chooses the label of the next marks.
     */
    @SuppressLint("ClickableViewAccessibility")
    private inner class MarkButton {
        private val flag = Glyph(this@MainActivity, kit, Glyph.Kind.FLAG, Pal.AMBER)
        /** "Mark" gives way first (smaller, then cut short) when the button is narrow, but the count beside it never does. */
        private val title = kit.text(15.5f, Pal.TEXT, Faces.TITLE).apply {
            //maxLines, not singleLine: a single line that scrolls sideways is never made smaller by auto-size
            text = "Mark"; maxLines = 1; ellipsize = TextUtils.TruncateAt.END
            setAutoSizeTextTypeUniformWithConfiguration(9, 15, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
        }
        private val count = kit.text(15.5f, Pal.AMBER, Faces.TITLE).apply {
            isSingleLine = true; visibility = View.GONE; setPadding(kit.px(5), 0, 0, 0)
        }
        private val sub = kit.text(11f, Pal.TEXT2).apply { isSingleLine = true; ellipsize = TextUtils.TruncateAt.END }
        private val main = kit.row().apply {
            setPadding(kit.px(10), 0, kit.px(4), 0)
            isClickable = true
            isFocusable = true
            background = kit.pressable(kit.rounded(0x00000000, 22), 22, Pal.AMBER)
            addView(flag, kit.lp(kit.px(18), kit.px(18)).apply { marginEnd = kit.px(6) })
            val c = kit.column()
            val top = kit.row()
            //the title's width is what is left after the count: measured first, it is never squeezed
            top.addView(title, kit.lp(0, kit.px(20), 1f))
            top.addView(count, kit.lp(kit.wrap, kit.wrap))
            c.addView(top, kit.lp(kit.match, kit.wrap))
            c.addView(sub, kit.lp(kit.match, kit.wrap).apply { topMargin = kit.px(2) })
            addView(c, kit.lp(0, kit.wrap, 1f))
            //on touch-down, not on release: the mark is as close to the moment as the finger allows
            setOnTouchListener { v, e ->
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> { v.drawableHotspotChanged(e.x, e.y); v.isPressed = true; markNow() }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.isPressed = false
                }
                true
            }
            //screen readers and keyboards click instead
            setOnClickListener { markNow() }
        }
        private val chooser = FrameLayout(this@MainActivity).apply {
            isClickable = true
            isFocusable = true
            contentDescription = "Choose the label of the next marks"
            background = kit.pressable(kit.rounded(0x00000000, 22), 22, Pal.AMBER)
            addView(Glyph(this@MainActivity, kit, Glyph.Kind.CHEVRON_DOWN, Pal.TEXT2),
                FrameLayout.LayoutParams(kit.px(20), kit.px(20), Gravity.CENTER))
            setOnClickListener { chooseMarkLabel() }
        }
        val view = kit.row().apply {
            background = kit.rounded(Pal.alpha(Pal.AMBER, 28), 22, Pal.alpha(Pal.AMBER, 150), 1)
            addView(main, kit.lp(0, kit.match, 1f))
            addView(View(this@MainActivity).apply { setBackgroundColor(Pal.alpha(Pal.AMBER, 90)) }, kit.lp(kit.px(1), kit.px(30)))
            addView(chooser, kit.lp(kit.px(38), kit.match))
        }

        fun update(count: Int, label: String) {
            val n = if (count > 0) count.toString() else ""
            if (this.count.text.toString() != n) this.count.text = n
            val v = if (count > 0) View.VISIBLE else View.GONE
            if (this.count.visibility != v) this.count.visibility = v
            if (sub.text.toString() != label) sub.text = label
            main.contentDescription = "Mark this moment. ${Fmt.count(count, "mark")} so far, label $label."
        }

        fun show(on: Boolean) { val v = if (on) View.VISIBLE else View.GONE; if (view.visibility != v) view.visibility = v }
    }

    //================================================================= refresh
    /** About 20 frames a second for the charts while the screen is visible. Everything else is refreshed 4 times a second. */
    private val tick = object : Runnable {
        override fun run() {
            if (!resumed) return
            frame++
            for (p in panels.values) if (!p.off && p.chart.isShown) p.chart.invalidate()
            if (frame % 5 == 0L) refresh()
            ui.postDelayed(this, 50)
        }
    }

    /**
     * From any thread: redraw soon, once, on the main thread. Not in front (screen off, behind the lock screen):
     * only the show-over-the-lock-screen flags follow the Hub, the rest waits for onResume.
     */
    private fun requestRefresh() {
        if (refreshPosted.compareAndSet(false, true)) ui.post {
            refreshPosted.set(false)
            if (isDestroyed) return@post
            if (resumed) refresh() else applyOverLock()
        }
    }

    private fun engine(k: Kind): DeviceEngine = when (k) { Kind.YOST -> Hub.yost; Kind.RING -> Hub.ring; Kind.PHONE -> Hub.phone; Kind.WATCH -> Hub.watch }

    private fun refresh() {
        if (!Hub.ready) return
        try {
            val s = Hub.settings()
            val phase = Hub.phase
            val ready = phase == Hub.Phase.IDLE && Hub.notReadyReason() == null
            if (phase == Hub.Phase.IDLE) LastResult.capture()
            showPhase(phase, ready)
            showTest(s)
            for ((k, p) in panels) showPanel(k, p, s, phase)
            showNotice(phase)
            showDock(phase, ready)
            showRecordingWindow(phase, s)
            drainLog()
        } catch (e: Exception) {
            //a screen problem must never take the recording down with it
            android.util.Log.w(TAG, "refresh: ${e.message}", e)
        }
    }

    private fun clock(seconds: Long): String {
        val t = seconds.coerceAtLeast(0)
        return if (t >= 3600) String.format(Locale.US, "%d:%02d:%02d", t / 3600, t / 60 % 60, t % 60)
               else String.format(Locale.US, "%02d:%02d", t / 60, t % 60)
    }

    private fun elapsedS(): Long {
        val sc = Hub.session ?: return 0
        return (SystemClock.elapsedRealtimeNanos() - sc.t0Nanos) / 1_000_000_000L
    }

    private fun showPhase(phase: Hub.Phase, ready: Boolean) {
        val (label, color) = when (phase) {
            Hub.Phase.IDLE -> when {
                StartCountdown.running -> "Starting in ${StartCountdown.clock?.remaining(SystemClock.uptimeMillis()) ?: 0}" to Pal.RED
                ready -> "Ready" to Pal.MINT
                else -> "Idle" to Pal.MUTED
            }
            Hub.Phase.STARTING -> "Starting" to Pal.BLUE
            Hub.Phase.RECORDING -> "Recording ${clock(elapsedS())}" to Pal.RED
            Hub.Phase.SAVING -> ("Saving" + ((Hub.saveStep ?: Hub.progress.values.firstOrNull { it != "done" })?.let { " · $it" } ?: "")) to Pal.BLUE
        }
        if (phaseText.text.toString() != label) { phaseText.text = label; phaseChip.contentDescription = label }
        phaseText.setTextColor(if (color == Pal.MUTED) Pal.TEXT2 else color)
        phaseDot.color = color
        phaseDot.pulse = phase != Hub.Phase.IDLE || StartCountdown.running
        if (color != phaseColor) { phaseColor = color; phaseChip.background = kit.rounded(Pal.alpha(color, 34), 14) }
    }

    private var phaseColor = 0

    private fun showTest(s: AppSettings) {
        val name = AppSettings.cleanName(s.testName)
        val t = if (name.isEmpty()) "Test: date only · tap to name it"
                else "Test: $name · " + String.format(Locale.US, "run %02d", s.runNumber)
        if (testText.text.toString() != t) testText.text = t
        testText.setTextColor(if (name.isEmpty()) Pal.MUTED else Pal.TEXT2)
        val d = if (s.durationS > 0) "${AppSettings.fmt(s.durationS)} s" else "until Stop"
        if (durationTag.text.toString() != d) durationTag.text = d
        val note = s.note.trim().replace(NEWLINES, " · ")
        if (note.isEmpty()) { if (noteText.visibility != View.GONE) noteText.visibility = View.GONE }
        else {
            val n = "Note: $note"
            if (noteText.text.toString() != n) noteText.text = n
            if (noteText.visibility != View.VISIBLE) noteText.visibility = View.VISIBLE
        }
    }

    private fun showPanel(k: Kind, p: KindPanel, s: AppSettings, phase: Hub.Phase) {
        val on = when (k) { Kind.YOST -> s.yostOn; Kind.RING -> s.ringOn; Kind.PHONE -> s.phoneOn; Kind.WATCH -> s.watchOn }
        p.setOff(!on)
        if (!on) {
            panelAction[k] = Action.SETTINGS
            p.setLive(null, s.chartSeconds)
            p.setSummary("")
            p.show(emptyList(), "off · enable in Settings") { false }
            return
        }
        val e = engine(k)
        val list = try { e.statuses() } catch (_: Exception) { emptyList() }
        val live = try { e.live() } catch (_: Exception) { null }
        p.setLive(live, s.chartSeconds)
        //no device: one line that says why (the watch is not found by the app's Bluetooth scan), and no chart
        p.setChart(list.isNotEmpty())
        var action = Action.NONE
        val msg = if (list.isNotEmpty()) null else EmptyPanel.of(k, btGranted(), btOn(), Hub.scanning).let { (text, tap) ->
            action = when (tap) {
                EmptyPanel.Tap.NONE -> Action.NONE
                EmptyPanel.Tap.PERMISSION -> Action.PERMISSION
                EmptyPanel.Tap.BLUETOOTH_ON -> Action.BLUETOOTH_ON
                EmptyPanel.Tap.SCAN -> Action.SCAN
                EmptyPanel.Tap.WATCH_TAB -> Action.WATCH_TAB
            }
            text
        }
        panelAction[k] = action
        val liveTitle = live?.let { try { it.title } catch (_: Exception) { "" } } ?: ""
        p.show(list, msg) { d -> k == Kind.YOST && liveTitle.isNotEmpty() && liveTitle.startsWith(d.name) }
        p.chart.idleText = when {
            phase == Hub.Phase.SAVING -> "saving"
            list.isEmpty() -> "no device"
            else -> "waiting for data"
        }
        val taking = Hub.parts.contains(e)
        p.setSummary(when (phase) {
            Hub.Phase.IDLE -> if (list.isEmpty()) "" else "${list.count { it.chosen }} of ${list.size} chosen"
            Hub.Phase.STARTING, Hub.Phase.RECORDING ->
                if (!taking) "not in this recording"
                else String.format(Locale.US, "%.0f s of data", try { e.dataSeconds } catch (_: Exception) { 0.0 })
            Hub.Phase.SAVING -> if (!taking) "" else Hub.progress[k] ?: "waiting"
        })
    }

    private fun showDock(phase: Hub.Phase, ready: Boolean) {
        val idle = phase == Hub.Phase.IDLE
        val running = phase == Hub.Phase.STARTING || phase == Hub.Phase.RECORDING
        val counting = StartCountdown.running
        //recording: the touch lock, Mark and Stop take the bar
        tileScan.show(!running); tileConnect.show(!running); tileShare.show(!running)
        tileLock.show(running); mark.show(running)
        recordingsBtn.visibility = if (idle) View.VISIBLE else View.GONE
        tileScan.set(if (Hub.scanning) "Scanning" else "Scan", Glyph.Kind.SCAN, idle && !counting, if (Hub.scanning) Pal.BLUE else Pal.TEXT)
        val held = Hub.anyConnected
        tileConnect.set(if (held) "Disconnect" else "Connect", if (held) Glyph.Kind.UNLINK else Glyph.Kind.LINK, idle && !counting,
            if (held) Pal.MINT else Pal.TEXT)
        tileShare.set("Share", Glyph.Kind.SHARE, Hub.lastFiles.isNotEmpty() && !counting)
        if (running) {
            tileLock.set(if (locked) "Locked" else "Lock", Glyph.Kind.LOCK, true, if (locked) Pal.MINT else Pal.TEXT)
            mark.update(Hub.markCount, markLabel)
        }
        when (phase) {
            Hub.Phase.IDLE -> {
                val c = StartCountdown.clock
                if (c != null) {
                    record.clock = c
                    record.set(RecordPill.Mode.COUNTDOWN, "Cancel · ${c.remaining(SystemClock.uptimeMillis())}")
                } else record.set(if (ready) RecordPill.Mode.READY else RecordPill.Mode.NOT_READY, "Record")
            }
            Hub.Phase.STARTING -> record.set(RecordPill.Mode.STARTING, "Starting")
            Hub.Phase.RECORDING -> {
                val d = Hub.durationS
                val at = Hub.allRecordingNanos
                val left = if (d > 0 && at > 0) d - (SystemClock.elapsedRealtimeNanos() - at) / 1e9 else -1.0
                record.set(RecordPill.Mode.RECORDING, if (left >= 0) "Stop · ${clock(Math.ceil(left).toLong())} left" else "Stop")
            }
            Hub.Phase.SAVING -> record.set(RecordPill.Mode.SAVING, "Saving")
        }
    }

    /**
     * Settings > Show over the lock screen while recording: on from the start countdown until saving ends, off
     * between recordings. Follows the Hub in the listener (also with this screen paused behind the lock screen),
     * so a recording that starts or ends with the screen off gets the right flags. Main thread.
     */
    private fun applyOverLock() {
        val enabled = try { Hub.settings().showOnLock } catch (_: Exception) { return }
        val over = LockScreenRule.over(enabled, Hub.phase == Hub.Phase.IDLE, StartCountdown.running || StartCountdown.firing)
        if (over != overLockApplied) {
            overLockApplied = over
            try { setShowWhenLocked(over); setTurnScreenOn(over) } catch (_: Exception) {}
        }
    }

    /** Over the lock screen while a recording runs (Settings), and the touch lock. */
    private fun showRecordingWindow(phase: Hub.Phase, s: AppSettings) {
        applyOverLock()
        val running = phase == Hub.Phase.STARTING || phase == Hub.Phase.RECORDING
        val name = Hub.session?.name
        when {
            TouchLockRule.autoLock(s.touchLock, running, name, autoLockedFor) -> { autoLockedFor = name ?: ""; setLocked(true, auto = true) }
            locked && !TouchLockRule.stays(locked, running) -> setLocked(false)
            else -> { val v = if (locked) View.VISIBLE else View.GONE; if (lockOverlay.visibility != v) lockOverlay.visibility = v }
        }
    }

    //================================================================= touch lock
    private fun setLocked(on: Boolean, auto: Boolean = false) {
        locked = on
        lockOverlay.visibility = if (on) View.VISIBLE else View.GONE
        if (on) {
            snack.hide()
            resetLockHint()
            lockOverlay.announceForAccessibility(if (auto) "Screen locked for the recording. Hold the lock button to unlock." else "Screen locked.")
        }
        requestRefresh()
    }

    private fun lockNow() {
        val p = Hub.phase
        if (p != Hub.Phase.STARTING && p != Hub.Phase.RECORDING) { say("The touch lock is available only during recordings. It is released at Stop.", Pal.TEXT2); return }
        setLocked(true)
    }

    private val resetHint = Runnable { resetLockHint() }

    private fun resetLockHint() {
        lockHint.text = "Locked · hold to unlock"
        lockHint.setTextColor(Pal.TEXT2)
    }

    private fun lockHintNow() {
        lockHint.text = "Hold the lock for 1.5 s to unlock"
        lockHint.setTextColor(Pal.AMBER)
        ObjectAnimator.ofFloat(lockHint, "translationX", 0f, kit.pxf(7), -kit.pxf(7), kit.pxf(4), -kit.pxf(4), 0f).setDuration(320).start()
        ui.removeCallbacks(resetHint)
        ui.postDelayed(resetHint, 2600)
    }

    //================================================================= the notice card: saving, then the result
    private fun showNotice(phase: Hub.Phase) {
        if (phase == Hub.Phase.SAVING) {
            val parts = Hub.parts
            val prog = Hub.progress
            //built once per session. Afterwards only the progress words change
            val key = "saving|" + (Hub.session?.name ?: "") + "|" + parts.joinToString { it.kind.name }
            if (key != noticeKey) {
                noticeKey = key
                notice.removeAllViews()
                notice.setOnClickListener(null)
                notice.isClickable = false
                savingLines.clear()
                val head = kit.row()
                head.addView(PulseDot(this, kit).apply { color = Pal.BLUE; pulse = true }, kit.lp(kit.px(10), kit.px(10)).apply { marginEnd = kit.px(8) })
                head.addView(kit.title("Saving", 14.5f, Pal.BLUE))
                head.addView(kit.text(11f, Pal.MUTED, Faces.MONO).apply {
                    text = Hub.session?.name ?: ""; maxLines = 1; ellipsize = TextUtils.TruncateAt.START; setPadding(kit.px(8), 0, 0, 0)
                }, kit.lp(0, kit.wrap, 1f))
                notice.addView(head)
                for (e in parts) {
                    val row = kit.row().apply { setPadding(0, kit.px(6), 0, 0) }
                    row.addView(kit.text(12.5f, Pal.accent(e.kind), Faces.TITLE).apply { text = e.kind.label }, kit.lp(kit.px(80), kit.wrap))
                    val t = kit.text(12.5f, Pal.TEXT2).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
                    row.addView(t, kit.lp(0, kit.wrap, 1f))
                    savingLines[e.kind] = t
                    notice.addView(row)
                }
            }
            for ((k, t) in savingLines) {
                val p = prog[k] ?: "stopping"
                if (t.text.toString() != p) t.text = p
                t.setTextColor(if (p == "done") Pal.MINT else Pal.TEXT2)
            }
            notice.visibility = View.VISIBLE
            return
        }
        val session = Hub.lastSession
        val reports = Hub.lastReports
        val show = phase == Hub.Phase.IDLE && reports.isNotEmpty() && session.isNotEmpty() && session != dismissedSession
        if (!show) {
            if (noticeKey != "") { noticeKey = ""; notice.removeAllViews() }
            notice.visibility = View.GONE
            return
        }
        val facts = LastResult.of(session)
        val filesLine = facts.filesLine()
        val key = "result|$session|$lastSaveOk|$filesLine"
        if (key == noticeKey) { notice.visibility = View.VISIBLE; return }
        noticeKey = key
        notice.removeAllViews()
        val anyLost = reports.any { it.lossless == false || !it.ok }
        val headColor = when { !lastSaveOk || anyLost -> Pal.AMBER; reports.all { it.lossless == true } -> Pal.MINT; else -> Pal.TEXT2 }
        //compact, so the charts keep their room: one line per kind, and a tap shows everything
        val head = kit.row()
        head.addView(Glyph(this, kit, if (anyLost || !lastSaveOk) Glyph.Kind.WARN else Glyph.Kind.CHECK, headColor),
            kit.lp(kit.px(18), kit.px(18)).apply { marginEnd = kit.px(6) })
        head.addView(kit.title(if (!lastSaveOk) "Saved in the app only" else if (anyLost) "Saved · samples lost" else "Saved", 14.5f, headColor))
        head.addView(kit.text(11f, Pal.MUTED, Faces.MONO).apply {
            text = session; maxLines = 1; ellipsize = TextUtils.TruncateAt.START; setPadding(kit.px(8), 0, 0, 0)
        }, kit.lp(0, kit.wrap, 1f))
        head.addView(IconButton(this, kit, Glyph.Kind.CLOSE, "Close", 28, Pal.MUTED, filled = false).apply {
            setOnClickListener { dismissedSession = session; requestRefresh() }
        }, kit.lp(kit.px(28), kit.px(28)))
        notice.addView(head)
        for (r in reports) {
            val row = kit.row().apply { setPadding(0, kit.px(3), 0, 0) }
            val (badge, color) = badge(r)
            row.addView(kit.text(12f, Pal.accent(r.kind), Faces.TITLE).apply { text = r.kind.label; maxLines = 1 }, kit.lp(kit.px(70), kit.wrap))
            row.addView(kit.chip(badge, color).apply { setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 10.5f); setPadding(kit.px(7), kit.px(3), kit.px(7), kit.px(3)) })
            row.addView(kit.text(12f, Pal.TEXT2).apply {
                text = r.summary; maxLines = 1; ellipsize = TextUtils.TruncateAt.END; setPadding(kit.px(8), 0, 0, 0)
            }, kit.lp(0, kit.wrap, 1f))
            notice.addView(row)
        }
        if (filesLine != null) {
            //synced rows (and how many problems were found) or why the synchronized files were not written, plus the marks
            val row = kit.row().apply { setPadding(0, kit.px(3), 0, 0) }
            row.addView(kit.text(12f, Pal.TEXT, Faces.TITLE).apply { text = "Files"; maxLines = 1 }, kit.lp(kit.px(70), kit.wrap))
            row.addView(kit.text(12f, if (facts.syncWarn) Pal.AMBER else Pal.TEXT2).apply {
                text = filesLine; maxLines = 2; ellipsize = TextUtils.TruncateAt.END
            }, kit.lp(0, kit.wrap, 1f))
            notice.addView(row)
        }
        notice.contentDescription = "Result of $session. Tap for details."
        notice.setOnClickListener { resultDetails(session, reports) }
        notice.visibility = View.VISIBLE
    }

    private fun badge(r: EngineReport): Pair<String, Int> = when {
        !r.ok -> "✕ failed" to Pal.RED
        r.lossless == true -> "✓ lossless" to Pal.MINT
        r.lossless == false -> "⚠ samples lost" to Pal.AMBER
        else -> "not checked" to Pal.MUTED
    }

    /** The whole result: where it went, and every kind's summary in full. */
    private fun resultDetails(session: String, reports: List<EngineReport>) {
        val box = kit.column()
        box.addView(kit.text(12f, Pal.MUTED, Faces.MONO).apply {
            text = if (lastSaveOk) "Documents/${Hub.lastFolder}/$session" else "$session (still in the app)"
            setTextIsSelectable(true)
        })
        for (r in reports) {
            val (b, c) = badge(r)
            val row = kit.row().apply { setPadding(0, kit.px(14), 0, 0) }
            row.addView(kit.text(14f, Pal.accent(r.kind), Faces.TITLE).apply { text = r.kind.label }, kit.lp(0, kit.wrap, 1f))
            row.addView(kit.chip(b, c))
            box.addView(row)
            box.addView(kit.text(13f, Pal.TEXT2).apply { text = r.summary; setPadding(0, kit.px(6), 0, 0); setLineSpacing(kit.pxf(2), 1f) })
        }
        val facts = LastResult.of(session)
        val rows = facts.syncRows
        box.addView(kit.text(14f, Pal.TEXT, Faces.TITLE).apply { text = "Synchronized files"; setPadding(0, kit.px(14), 0, 0) })
        box.addView(kit.text(13f, if (rows == null && !facts.syncNote.isNullOrBlank()) Pal.AMBER else Pal.TEXT2).apply {
            val hz = Fmt.num(facts.syncHz)
            text = when {
                rows != null -> "The folder synced/ holds $rows rows from t = 0 at $hz Hz. Sample k lies k / $hz s after sample 0 " +
                    "and refers to the same instant in every file. The files as recorded are in raw/."
                !facts.syncNote.isNullOrBlank() -> Fmt.syncNotWritten(facts.syncNote) +
                    " The files as recorded are in raw/, and log.txt has the details."
                else -> "Not written for this recording, because Settings > General > Synchronized files is switched off."
            }
            setPadding(0, kit.px(6), 0, 0); setLineSpacing(kit.pxf(2), 1f)
        })
        if (facts.syncProblems.isNotEmpty()) box.addView(kit.text(13f, Pal.AMBER).apply {
            text = facts.syncProblems.joinToString("\n") { "⚠ $it" }
            setPadding(0, kit.px(6), 0, 0); setLineSpacing(kit.pxf(2), 1f)
        })
        val marks = facts.marks
        if (marks > 0) box.addView(kit.text(13f, Pal.TEXT2).apply {
            text = "${Fmt.count(marks, "mark")} in raw/markers.csv" + (if (rows != null) " and synced/markers.csv." else ".")
            setPadding(0, kit.px(8), 0, 0)
        })
        if (!lastSaveOk) box.addView(kit.text(12.5f, Pal.AMBER).apply {
            text = RecordingsActivity.NOT_IN_DOCUMENTS
            setPadding(0, kit.px(14), 0, 0)
        })
        box.addView(kit.text(12f, Pal.MUTED).apply {
            text = "session.txt in the folder has the details of every device and the clock."
            setPadding(0, kit.px(14), 0, 0)
        })
        val b = kit.dialog("Last recording", box).setPositiveButton("OK", null)
        if (Hub.lastFiles.isNotEmpty()) b.setNeutralButton("Share") { _, _ -> share() }
        b.show()
    }

    //================================================================= log
    private fun seedLog() {
        incoming.clear()
        logLines.clear()
        for (l in Hub.logSnapshot().takeLast(600)) logLines.add(LogLine(l, l.contains("[WARN]")))
        logDirty = true
        renderLog()
    }

    private fun drainLog() {
        var any = false
        while (true) {
            val l = incoming.poll() ?: break
            logLines.add(l)
            any = true
        }
        if (logLines.size > 700) logLines.subList(0, logLines.size - 600).clear()
        if (any) { logDirty = true; renderLog() }
    }

    private fun shown(line: String) = line.replaceFirst(" [INFO] ", "  ").replaceFirst(" [WARN] ", "  ")

    /** Collapsed: the newest line. Open: everything, newest first, warnings amber. */
    private fun renderLog() {
        if (!logDirty) return
        logDirty = false
        val newest = logLines.lastOrNull()
        logLineView.text = when {
            logOpen -> "Log · newest first"
            newest == null -> "Log"
            else -> shown(newest.text)
        }
        logLineView.setTextColor(if (!logOpen && newest?.warn == true) Pal.AMBER else Pal.TEXT2)
        logChevron.kind = if (logOpen) Glyph.Kind.CHEVRON_DOWN else Glyph.Kind.CHEVRON_UP
        logScroll.visibility = if (logOpen) View.VISIBLE else View.GONE
        if (!logOpen) return
        val sb = SpannableStringBuilder()
        var count = 0
        for (i in logLines.indices.reversed()) {
            if (count++ >= 400) break
            val l = logLines[i]
            val start = sb.length
            sb.append(shown(l.text)).append('\n')
            if (l.warn) sb.setSpan(ForegroundColorSpan(Pal.AMBER), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        logText.text = sb
        //newest is on top: follow it, unless the user scrolled down to read older lines
        if (logScroll.scrollY < kit.px(40)) logScroll.scrollTo(0, 0)
    }

    //================================================================= HubListener (any thread)
    override fun changed() = requestRefresh()

    override fun logLine(line: String, warn: Boolean) {
        //not in front: onResume reads the whole log again (seedLog)
        if (!resumed) return
        incoming.add(LogLine(line, warn))
        requestRefresh()
    }

    override fun saved(session: String, reports: List<EngineReport>, files: List<Uri>, ok: Boolean) {
        //the card's facts of this recording, before anything else can change them
        LastResult.capture()
        ui.post {
            if (isDestroyed) return@post
            dismissedSession = ""
            noticeKey = ""
            if (resumed) {
                val lost = reports.any { it.lossless == false || !it.ok }
                val facts = LastResult.of(session)
                when {
                    !ok -> snack.show("Saved in the app only: copying to Documents failed. See the log.", Pal.AMBER)
                    lost -> snack.show("Saved, but some samples were lost. See the result card.", Pal.AMBER)
                    facts.syncWarn -> snack.show("Saved to Documents/${Hub.lastFolder}. " + (facts.filesLine() ?: ""), Pal.AMBER)
                    else -> snack.show("Saved to Documents/${Hub.lastFolder}.", Pal.MINT)
                }
                refresh()
            } else applyOverLock()
        }
    }

    //================================================================= StartCountdown.Listener (main thread)
    override fun countdownChanged() {
        if (isDestroyed) return
        if (!resumed) { applyOverLock(); return }
        showCountdown()
        refresh()
    }

    override fun countdownFinished(problem: String?) {
        if (isDestroyed) return
        if (problem == null) dismissedSession = Hub.lastSession
        if (!resumed) { applyOverLock(); return }
        if (problem != null) say("Not recording: $problem", Pal.RED) else snack.hide()
        refresh()
    }

    private fun showCountdown() {
        val c = StartCountdown.clock
        if (c == null) {
            if (countOverlay.visibility != View.GONE) countOverlay.animate().alpha(0f).setDuration(150)
                .withEndAction { if (!StartCountdown.running) countOverlay.visibility = View.GONE }.start()
            countView.clock = null
            return
        }
        if (countOverlay.visibility != View.VISIBLE) {
            countOverlay.animate().cancel()
            countOverlay.alpha = 0f
            countOverlay.visibility = View.VISIBLE
            countOverlay.animate().alpha(1f).setDuration(150).start()
            countInfo.text = try { val s = Hub.settings(); val n = AppSettings.cleanName(s.testName)
                (if (n.isEmpty()) "" else "$n · " + String.format(Locale.US, "run %02d", s.runNumber) + "\n") + s.summary() } catch (_: Exception) { "" }
        }
        countView.clock = c
        val left = c.remaining(SystemClock.uptimeMillis())
        countOverlay.contentDescription = "Recording starts in $left seconds."
        countView.contentDescription = "$left. Tap to cancel the start."
        countOverlay.announceForAccessibility(left.toString())
    }

    /**
     * A deliberate cancel (Cancel, the number, Record or Back). Not in the first half second after Record: the
     * second tap of a double tap, or a bouncing finger, must not undo the press. The countdown itself logs
     * "Start cancelled" and vibrates.
     */
    private fun cancelCountdown() {
        if (!StartCountdown.cancelAllowed()) return
        if (StartCountdown.cancel()) say("Start cancelled: nothing recorded.", Pal.TEXT2)
        showCountdown()
        refresh()
    }

    //================================================================= actions
    private fun say(text: String, color: Int = Pal.AMBER) = snack.show(text, color)

    private fun openSettings(tab: Int) {
        startActivity(Intent(this, SettingsActivity::class.java).putExtra(SettingsActivity.EXTRA_TAB, tab))
    }

    private fun openRecordings() {
        startActivity(Intent(this, RecordingsActivity::class.java))
    }

    private fun panelTapped(k: Kind) {
        when (panelAction[k]) {
            Action.SETTINGS -> openSettings(SettingsTabs.GENERAL)
            Action.PERMISSION -> askPermissions(firstStart = false)
            Action.BLUETOOTH_ON -> askBluetoothOn(forWatch = k == Kind.WATCH)
            Action.SCAN -> scan()
            Action.WATCH_TAB -> openSettings(SettingsTabs.WATCH)
            else -> {}
        }
    }

    private fun chipTapped(k: Kind, d: DeviceStatus, long: Boolean) {
        val idle = Hub.phase == Hub.Phase.IDLE
        val short = shortName(k, d.name)
        if (k == Kind.YOST && (long || !idle)) {
            try { Hub.yost.showLive(d.id) } catch (_: Exception) {}
            val now = try { Hub.yost.charts(d.id) } catch (_: Exception) { true }
            val recording = try { Hub.yost.recordingOpen } catch (_: Exception) { !idle }
            say(when {
                now -> "The Yost chart shows $short."
                recording -> "$short cannot be charted while it records: only the charted sensor keeps its link."
                !d.chosen -> "$short is left out. Tap its chip to include it, then press Connect to chart it."
                else -> "$short is charted from the next Connect."
            }, Pal.YOST)
            requestRefresh()
            return
        }
        if (!idle) { say("Devices can be included or excluded only between recordings."); return }
        try { engine(k).choose(d.id, !d.chosen) } catch (e: Exception) { say("${k.label}: ${e.message}"); return }
        say(if (d.chosen) "$short is left out of the next recording." else "$short takes part again.",
            if (d.chosen) Pal.TEXT2 else Pal.accent(k))
        requestRefresh()
    }

    private fun scan() {
        val s = Hub.settings()
        if (!s.yostOn && !s.ringOn) {
            say("Yost and ring are both off in Settings, so Scan has nothing to look for." + if (s.watchOn) " " + WatchHelp.NO_SCAN else "")
            return
        }
        if (!btGranted()) { askPermissions(firstStart = false); return }
        val why = Hub.scan(this)
        if (why != null) {
            say(why)
            if (!btOn()) askBluetoothOn()
        } else say("Looking for Yost sensors and rings for 8 s.", Pal.BLUE)
        refresh()
    }

    private fun connectPressed() {
        if (Hub.phase != Hub.Phase.IDLE) { say("Devices cannot be connected or disconnected while recording."); return }
        if (StartCountdown.running) { say("Devices cannot be connected or disconnected during the start countdown."); return }
        if (Hub.anyConnected) {
            Hub.disconnect(this)
            say("Disconnecting every device.", Pal.TEXT2)
        } else {
            val s = Hub.settings()
            if ((s.yostOn || s.ringOn) && !btGranted()) { askPermissions(firstStart = false); return }
            if ((s.yostOn || s.ringOn) && !btOn()) { askBluetoothOn(); return }
            Hub.connect(this)
            say("Connecting the chosen devices.", Pal.BLUE)
        }
        refresh()
    }

    private fun recordPressed() {
        //the latest press, or the end of a countdown: a second tap right after it is not taken as Stop
        val since = SystemClock.uptimeMillis() - max(recordPressedAt, StartCountdown.firedAt)
        when (Hub.phase) {
            Hub.Phase.STARTING, Hub.Phase.RECORDING -> {
                //a double tap on Record must not stop the recording it just started
                if (since < 1500) { say("Recording. Tap again to stop.", Pal.TEXT2); return }
                //off the main thread: Stop waits for a start that is still talking to the devices
                val app = applicationContext
                kotlin.concurrent.thread(name = "stop") { Hub.stop(app) }
            }
            Hub.Phase.SAVING -> say("The last recording is still being saved.", Pal.BLUE)
            Hub.Phase.IDLE -> {
                if (StartCountdown.running) { cancelCountdown(); return }
                //a second tap while the first one's start is still on its way
                if (since < 1500) return
                val why = Hub.notReadyReason()
                if (why != null) { say(why); return }
                recordPressedAt = SystemClock.uptimeMillis()
                val n = CountdownClock.clean(Hub.settings().countdownS)
                if (n > 0 && StartCountdown.start(this, n)) {
                    Hub.info("Record pressed: every device starts after a $n s countdown.")
                    showCountdown()
                    //refresh sets the show-over-the-lock-screen flags now, before the screen can go off
                    refresh()
                    return
                }
                startNow()
            }
        }
        refresh()
    }

    /** Record at once (no countdown), off the main thread: the ring's readiness check is one Bluetooth round trip per ring. */
    private fun startNow() {
        val app = applicationContext
        //what the result card shows of the last recording, before Hub.record clears its marks
        LastResult.capture()
        kotlin.concurrent.thread(name = "record") {
            val problem = try { Hub.record(app) } catch (e: Exception) { e.message ?: e.javaClass.simpleName }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                if (problem != null) say("Not recording: $problem", Pal.RED)
                else { dismissedSession = Hub.lastSession; snack.hide() }
                refresh()
            }
        }
    }

    //---------------------------------------------------------------- marks
    private fun markNow() {
        val label = markLabel
        val t = Hub.mark(label)
        if (t == null) { say("Marks can be made only while recording.", Pal.TEXT2); return }
        hapticTick()
        val n = Hub.markCount
        mark.update(n, label)
        snack.show(String.format(Locale.US, "Mark %d · %s · t = %.2f s", n, label, t), Pal.AMBER, 700)
    }

    private fun hapticTick() {
        try { getSystemService(Vibrator::class.java)?.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK)) } catch (_: Exception) {}
    }

    private fun setMarkLabel(l: String) {
        markLabel = MarkLabels.clean(l)
        uiPrefs.edit().putString("mark_label", markLabel).apply()
        mark.update(Hub.markCount, markLabel)
        say("The next marks are labelled \"$markLabel\".", Pal.AMBER)
    }

    private fun chooseMarkLabel() {
        val presets = MarkLabels.PRESETS
        val items = (presets.map { MarkLabels.describe(it) } + "Custom text").toTypedArray()
        val checked = presets.indexOf(markLabel).let { if (it < 0) presets.size else it }
        kit.builder().setTitle("Label of the next marks")
            .setSingleChoiceItems(items, checked) { d, i ->
                d.dismiss()
                if (i < presets.size) setMarkLabel(presets[i]) else customMarkLabel()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun customMarkLabel() {
        val input = kit.input(if (markLabel in MarkLabels.PRESETS) "" else markLabel, Kit.Input.TEXT, "e.g. tap at L/4")
        val box = kit.column()
        box.addView(input, kit.lp(kit.match, kit.wrap))
        box.addView(kit.help("The label is written into markers.csv with each mark. At most 32 characters are kept, and commas become spaces."))
        kit.dialog("Mark label", box)
            .setPositiveButton("Use") { _, _ -> setMarkLabel(input.text.toString()) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    //---------------------------------------------------------------- share
    private fun share() {
        val files = ArrayList<Uri>(Hub.lastFiles)
        if (files.isEmpty()) { say("Nothing has been recorded yet."); return }
        val session = Hub.lastSession
        val folder = Hub.lastFolder
        val items = arrayOf("One ZIP file · keeps the folders raw/ and synced/", "The ${files.size} files, each on its own")
        kit.builder().setTitle("Share $session")
            .setItems(items) { _, i ->
                if (i == 0) Share.zip(this, kit, session, folder, files) { t, c -> say(t, c) }
                else Share.files(this, session, files) { t, c -> say(t, c) }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** Test name, run number and note for the next session. */
    private fun editTest() {
        val s = Hub.settings()
        val name = kit.input(s.testName, Kit.Input.TEXT, "e.g. bridge1_walk")
        val run0 = s.runNumber.toString()
        val run = kit.input(run0, Kit.Input.INT)
        val auto = kit.switch(s.autoRun, Pal.MINT)
        val note = kit.multiline(s.note, "site, set-up, weather, walking person")
        val preview = kit.text(12f, Pal.MUTED, Faces.MONO).apply { setPadding(0, kit.px(10), 0, 0); setLineSpacing(kit.pxf(2), 1f) }
        fun update() {
            val t = AppSettings().apply { testName = name.text.toString(); runNumber = run.text.toString().toIntOrNull() ?: s.runNumber }
            val stamp = java.text.SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(java.util.Date())
            preview.text = "Next folder:\n" + t.sessionName(stamp) +
                (if (AppSettings.cleanName(t.testName).isEmpty()) "\n(no test name: date and time only)" else "")
        }
        val watcher = object : android.text.TextWatcher {
            override fun beforeTextChanged(a: CharSequence?, b: Int, c: Int, d: Int) {}
            override fun onTextChanged(a: CharSequence?, b: Int, c: Int, d: Int) {}
            override fun afterTextChanged(e: android.text.Editable?) = update()
        }
        name.addTextChangedListener(watcher)
        run.addTextChangedListener(watcher)
        update()
        val box = kit.column()
        box.addView(kit.text(13f, Pal.TEXT2).apply { text = "Test name" })
        box.addView(name, kit.lp(kit.match, kit.wrap).apply { topMargin = kit.px(6) })
        val r = kit.row().apply { setPadding(0, kit.px(14), 0, 0) }
        r.addView(kit.text(13f, Pal.TEXT2).apply { text = "Run" }, kit.lp(0, kit.wrap, 1f))
        r.addView(run, kit.lp(kit.px(96), kit.wrap))
        box.addView(r)
        val a = kit.row().apply { setPadding(0, kit.px(10), 0, 0) }
        a.addView(kit.text(13f, Pal.TEXT2).apply { text = "Count the run up after each recording" }, kit.lp(0, kit.wrap, 1f))
        a.addView(auto)
        box.addView(a)
        box.addView(preview)
        box.addView(kit.text(13f, Pal.TEXT2).apply { text = "Note"; setPadding(0, kit.px(16), 0, 0) })
        box.addView(note, kit.lp(kit.match, kit.wrap).apply { topMargin = kit.px(6) })
        box.addView(kit.help("The note is written into session.txt of every recording until it is changed."))
        kit.dialog("Test", box)
            .setPositiveButton("Save") { _, _ ->
                val fresh = Hub.settings()
                fresh.testName = name.text.toString().trim()
                fresh.autoRun = auto.isChecked
                fresh.note = note.text.toString().trim()
                //the run field counts only if it was changed (the Hub may have counted the run up meanwhile)
                if (run.text.toString().trim() != run0) {
                    val n = run.text.toString().toIntOrNull()
                    if (n == null || n < 1 || n > 9999) say("The run number must be 1 to 9999. Run ${fresh.runNumber} was kept.")
                    else fresh.runNumber = n
                }
                AppSettings.save(this, fresh)
                refresh()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    //================================================================= permissions and Bluetooth
    private fun btPermissions(): List<String> =
        if (Build.VERSION.SDK_INT >= 31) listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        else listOf(Manifest.permission.ACCESS_FINE_LOCATION)

    private fun btGranted() = btPermissions().all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    private fun btOn(): Boolean = try { getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled == true } catch (_: Exception) { false }

    private val uiPrefs get() = getSharedPreferences("ui_state", Context.MODE_PRIVATE)

    private fun askPermissions(firstStart: Boolean) {
        val wanted = btPermissions() + (if (Build.VERSION.SDK_INT >= 33) listOf(Manifest.permission.POST_NOTIFICATIONS) else emptyList())
        val missing = wanted.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) return
        //asked before and refused for good: Android will not ask again, only the app's settings page can
        val btMissing = btPermissions().filter { it in missing }
        val askedBefore = uiPrefs.getBoolean("asked_bt", false)
        if (!firstStart && askedBefore && btMissing.isNotEmpty() && btMissing.none { shouldShowRequestPermissionRationale(it) }) {
            say("Allow \"Nearby devices\" for Quadruple Recorder under Permissions in the app's settings.")
            try { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))) } catch (_: Exception) {}
            return
        }
        uiPrefs.edit().putBoolean("asked_bt", true).apply()
        requestPermissions(missing.toTypedArray(), 1)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, results)
        if (!btGranted()) {
            //the watch link runs through Google Play services and the watch app: it needs no app permission
            Hub.warning("Bluetooth (\"Nearby devices\") permission refused: the app cannot find or connect the Yost sensors and the ring. " +
                "The phone's own sensors and the watch still work. Tap the Yost or ring card to request the permission again.")
            say("Without the Nearby devices permission the app cannot reach the Yost sensors or the ring. The phone sensors and the watch still work.")
        } else Hub.info("Bluetooth permission granted.")
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            Hub.info("Notifications are off: recordings still run with the screen off, but no notification shows them.")
        refresh()
    }

    /**
     * Ask Android to switch Bluetooth on. Without the Nearby devices permission (Android 12 and later) the request
     * throws, and the user is told to do it by hand. [forWatch]: the watch card asked. The watch needs neither Scan
     * nor that permission, so its hint names neither.
     */
    private fun askBluetoothOn(forWatch: Boolean = false) {
        try {
            @Suppress("MissingPermission")
            startActivity(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
        } catch (_: Exception) {
            say(if (forWatch) WatchHelp.BLUETOOTH_BY_HAND else "Switch Bluetooth on in the quick settings, then Scan.")
        }
    }
}

/**
 * The result card's facts of the last saved recording (marks, synchronized files), taken from the Hub when it was
 * saved and before any Record: Hub.record clears the marks before the devices start, so a Record that fails to
 * start would otherwise wipe them from the card of the recording before. Any thread.
 */
object LastResult {
    @Volatile private var kept: CardFacts? = null

    private fun live(): CardFacts {
        val sync = Hub.lastSync
        return CardFacts(Hub.lastSession, Hub.markCount, sync?.rows, sync?.hz ?: 0.0,
            sync?.problems ?: emptyList(), if (sync == null) Hub.lastSyncNote else null)
    }

    /** Take the facts of Hub.lastSession now, unless they are taken already (only between recordings). */
    fun capture() {
        try {
            if (CardFacts.needCapture(Hub.phase == Hub.Phase.IDLE, Hub.lastSession, kept)) kept = live()
        } catch (_: Exception) {}
    }

    /** The facts to show for [session]. */
    fun of(session: String): CardFacts = CardFacts.pick(session, kept) { live() }
}
