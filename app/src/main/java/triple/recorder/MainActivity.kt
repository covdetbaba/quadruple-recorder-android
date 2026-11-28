package triple.recorder

import android.Manifest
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
import android.provider.Settings
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Main screen. Everything needed while recording fits on one screen without scrolling: the phase,
 * the three device kinds (their devices as chips and their live charts, stacked), and one Record
 * button. The Hub does the work; this screen only shows it and passes the taps on.
 */
class MainActivity : Activity(), HubListener {

    private val ui = Handler(Looper.getMainLooper())
    private lateinit var kit: Kit
    private lateinit var snack: Snack

    private lateinit var phaseChip: LinearLayout
    private lateinit var phaseDot: PulseDot
    private lateinit var phaseText: TextView
    private lateinit var testText: TextView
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
    private lateinit var record: RecordPill

    /** What a tap on a kind's message line does. */
    private enum class Action { NONE, SETTINGS, PERMISSION, BLUETOOTH_ON, SCAN }

    private class LogLine(val text: String, val warn: Boolean)
    private val logLines = ArrayList<LogLine>()
    private val incoming = ConcurrentLinkedQueue<LogLine>()
    private var logOpen = false
    private var logDirty = true

    private var resumed = false
    private var frame = 0L
    private val refreshPosted = AtomicBoolean(false)
    /** Record pressed at (uptime ms): a second tap right after it is not taken as Stop. */
    private var recordPressedAt = 0L
    private var noticeKey = ""
    private val savingLines = LinkedHashMap<Kind, TextView>()
    /** The result card of this session was closed by the user. */
    private var dismissedSession = ""
    private val lastSaveOk get() = Hub.lastSaveOk

    //================================================================= layout
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Hub.init(this)
        kit = Kit(this)
        val px = { v: Number -> kit.px(v) }
        val match = kit.match
        val wrap = kit.wrap

        val root = FrameLayout(this).apply { setBackgroundColor(Pal.BG) }
        val col = kit.column().apply { setPadding(px(16), px(10), px(16), px(12)) }
        root.addView(col, FrameLayout.LayoutParams(match, match))

        //header: name, phase, settings
        val header = kit.row()
        header.addView(kit.title("Triple Recorder", 23f).apply { maxLines = 1 }, kit.lp(0, wrap, 1f))
        phaseChip = kit.row().apply { setPadding(px(10), px(6), px(12), px(6)) }
        phaseDot = PulseDot(this, kit)
        phaseChip.addView(phaseDot, kit.lp(px(10), px(10)).apply { marginEnd = px(6) })
        phaseText = kit.text(12.5f, Pal.TEXT2, Faces.TITLE).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END; maxWidth = px(170) }
        phaseChip.addView(phaseText)
        header.addView(phaseChip)
        val gear = IconButton(this, kit, Glyph.Kind.GEAR, "Settings", 42).apply { setOnClickListener { openSettings(-1) } }
        header.addView(gear, kit.lp(px(42), px(42)).apply { marginStart = px(10) })
        col.addView(header)

        //test line: what the next recording is called, and how long it runs
        val sub = kit.row().apply { setPadding(0, px(2), 0, px(8)) }
        testText = kit.text(13f, Pal.TEXT2).apply {
            maxLines = 1; ellipsize = TextUtils.TruncateAt.END
            setPadding(px(2), px(5), px(8), px(5))
            background = kit.pressable(kit.rounded(0x00000000, 10), 10)
            isClickable = true
            setOnClickListener { editTest() }
        }
        sub.addView(testText, kit.lp(0, wrap, 1f))
        durationTag = kit.tagChip("") { openSettings(0) }.apply {
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12f); setPadding(px(10), px(5), px(10), px(5))
        }
        sub.addView(durationTag)
        col.addView(sub)

        //saving progress / result of the last recording
        notice = kit.card(10).apply { visibility = View.GONE; (layoutParams as LinearLayout.LayoutParams).bottomMargin = px(10) }
        col.addView(notice)

        //the three kinds, each its chips and chart; they share the height
        val box = kit.column()
        for (k in Kind.values()) {
            val p = KindPanel(this, kit, k, { d, long -> chipTapped(k, d, long) }, { panelTapped(k) })
            panels[k] = p
            box.addView(p, LinearLayout.LayoutParams(match, 0, 1f).apply { if (k != Kind.PHONE) bottomMargin = px(10) })
        }
        col.addView(box, kit.lp(match, 0, 1f))

        //log: the newest line; tap for more
        val logCard = kit.column().apply {
            background = kit.rounded(Pal.SURFACE, 16, Pal.OUTLINE, 1)
            setPadding(px(12), px(2), px(6), px(2))
        }
        logHead = kit.row().apply { isClickable = true; setOnClickListener { logOpen = !logOpen; logDirty = true; renderLog() } }
        logLineView = kit.text(11.5f, Pal.TEXT2, Faces.MONO).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
        logHead.addView(logLineView, kit.lp(0, wrap, 1f))
        logChevron = Glyph(this, kit, Glyph.Kind.CHEVRON_UP, Pal.MUTED)
        logHead.addView(logChevron, kit.lp(px(30), px(30)))
        logCard.addView(logHead)
        logText = kit.text(11f, Pal.TEXT2, Faces.MONO).apply { setTextIsSelectable(true); setLineSpacing(kit.pxf(3), 1f) }
        logScroll = ScrollView(this).apply { addView(logText); visibility = View.GONE; isVerticalScrollBarEnabled = true }
        logCard.addView(logScroll, kit.lp(match, (resources.displayMetrics.heightPixels * 0.27f).toInt()).apply { bottomMargin = px(8) })
        col.addView(logCard, kit.lp(match, wrap).apply { topMargin = px(10) })

        //bottom bar: Scan, Connect, Share, and the big Record button
        val dock = kit.row().apply { setPadding(0, px(10), 0, 0) }
        tileScan = Tile(Glyph.Kind.SCAN, "Scan") { scan() }
        tileConnect = Tile(Glyph.Kind.LINK, "Connect") { connectPressed() }
        tileShare = Tile(Glyph.Kind.SHARE, "Share") { share() }
        for (t in listOf(tileScan, tileConnect, tileShare))
            dock.addView(t.view, kit.lp(px(if (t === tileConnect) 72 else 62), px(58)).apply { marginEnd = px(8) })
        record = RecordPill(this, kit).apply { setOnClickListener { recordPressed() } }
        dock.addView(record, kit.lp(0, px(58), 1f))
        col.addView(dock, kit.lp(match, wrap))

        snack = Snack(kit, root, 86)
        setContentView(root)

        if (savedInstanceState == null) {
            Hub.info("Triple Recorder ${BuildConfig.VERSION_NAME}. Scan finds the Yost sensors and rings; Connect holds them; Record starts every device at once.")
            Hub.info("Tap a chip to leave a device out; hold a Yost chip to chart that sensor; tap a chart to remove its mean.")
            askPermissions(firstStart = true)
        }
        //not when the activity is rebuilt after process death: the old launch intent would run its command again
        if (BuildConfig.DEBUG && savedInstanceState == null) Debug.handle(this, intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (BuildConfig.DEBUG) Debug.handle(this, intent)
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        Hub.listener = this
        Hub.setPreview(true)
        val s = Hub.settings()
        if (s.keepScreenOn) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        seedLog()
        refresh()
        ui.removeCallbacks(tick)
        ui.post(tick)
    }

    override fun onPause() {
        resumed = false
        ui.removeCallbacks(tick)
        Hub.setPreview(false)
        if (Hub.listener === this) Hub.listener = null
        super.onPause()
    }

    override fun onDestroy() {
        ui.removeCallbacksAndMessages(null)
        if (Hub.listener === this) Hub.listener = null
        super.onDestroy()
    }

    @Deprecated("Android 13 and older")
    override fun onBackPressed() {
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
            //"Disconnect" and "Scanning…" must fit the tile with any font size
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
    }

    //================================================================= refresh
    /** About 20 frames a second for the charts while the screen is visible; everything else 4 times a second. */
    private val tick = object : Runnable {
        override fun run() {
            if (!resumed) return
            frame++
            for (p in panels.values) if (!p.off && p.chart.isShown) p.chart.invalidate()
            if (frame % 5 == 0L) refresh()
            ui.postDelayed(this, 50)
        }
    }

    /** From any thread: redraw soon, once, on the main thread. */
    private fun requestRefresh() {
        if (refreshPosted.compareAndSet(false, true)) ui.post {
            refreshPosted.set(false)
            if (resumed) refresh()
        }
    }

    private fun engine(k: Kind): DeviceEngine = when (k) { Kind.YOST -> Hub.yost; Kind.RING -> Hub.ring; Kind.PHONE -> Hub.phone }

    private fun refresh() {
        if (!Hub.ready) return
        try {
            val s = Hub.settings()
            val phase = Hub.phase
            val ready = phase == Hub.Phase.IDLE && Hub.notReadyReason() == null
            showPhase(phase, ready)
            showTest(s)
            for ((k, p) in panels) showPanel(k, p, s, phase)
            showNotice(phase)
            showDock(phase, ready)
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
            Hub.Phase.IDLE -> if (ready) "Ready" to Pal.MINT else "Idle" to Pal.MUTED
            Hub.Phase.STARTING -> "Starting" to Pal.BLUE
            Hub.Phase.RECORDING -> "Recording ${clock(elapsedS())}" to Pal.RED
            Hub.Phase.SAVING -> ("Saving" + (Hub.progress.values.firstOrNull { it != "done" }?.let { " · $it" } ?: "")) to Pal.BLUE
        }
        if (phaseText.text.toString() != label) phaseText.text = label
        phaseText.setTextColor(if (color == Pal.MUTED) Pal.TEXT2 else color)
        phaseDot.color = color
        phaseDot.pulse = phase != Hub.Phase.IDLE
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
    }

    private fun showPanel(k: Kind, p: KindPanel, s: AppSettings, phase: Hub.Phase) {
        val on = when (k) { Kind.YOST -> s.yostOn; Kind.RING -> s.ringOn; Kind.PHONE -> s.phoneOn }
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
        val bluetooth = k != Kind.PHONE
        var action = Action.NONE
        val msg = if (list.isNotEmpty()) null else when {
            bluetooth && !btGranted() -> { action = Action.PERMISSION; "Bluetooth permission is off · tap to allow" }
            bluetooth && !btOn() -> { action = Action.BLUETOOTH_ON; "Bluetooth is off · tap to switch it on" }
            bluetooth && Hub.scanning -> "searching…"
            bluetooth -> { action = Action.SCAN; "none found · Scan" }
            else -> "phone sensors not listed yet"
        }
        panelAction[k] = action
        val liveTitle = live?.let { try { it.title } catch (_: Exception) { "" } } ?: ""
        p.show(list, msg) { d -> k == Kind.YOST && liveTitle.isNotEmpty() && liveTitle.startsWith(d.name) }
        p.chart.idleText = when {
            phase == Hub.Phase.SAVING -> "saving…"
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
        tileScan.set(if (Hub.scanning) "Scanning…" else "Scan", Glyph.Kind.SCAN, idle, if (Hub.scanning) Pal.BLUE else Pal.TEXT)
        val held = Hub.anyConnected
        tileConnect.set(if (held) "Disconnect" else "Connect", if (held) Glyph.Kind.UNLINK else Glyph.Kind.LINK, idle,
            if (held) Pal.MINT else Pal.TEXT)
        tileShare.set("Share", Glyph.Kind.SHARE, Hub.lastFiles.isNotEmpty())
        when (phase) {
            Hub.Phase.IDLE -> record.set(if (ready) RecordPill.Mode.READY else RecordPill.Mode.NOT_READY, "Record")
            Hub.Phase.STARTING -> record.set(RecordPill.Mode.STARTING, "Starting…")
            Hub.Phase.RECORDING -> {
                val d = Hub.durationS
                val at = Hub.allRecordingNanos
                val left = if (d > 0 && at > 0) d - (SystemClock.elapsedRealtimeNanos() - at) / 1e9 else -1.0
                record.set(RecordPill.Mode.RECORDING, if (left >= 0) "Stop · ${clock(Math.ceil(left).toLong())} left" else "Stop")
            }
            Hub.Phase.SAVING -> record.set(RecordPill.Mode.SAVING, "Saving…")
        }
    }

    //================================================================= the notice card: saving, then the result
    private fun showNotice(phase: Hub.Phase) {
        if (phase == Hub.Phase.SAVING) {
            val parts = Hub.parts
            val prog = Hub.progress
            //built once per session; afterwards only the progress words change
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
                val p = prog[k] ?: "stopping…"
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
        val key = "result|$session|$lastSaveOk"
        if (key == noticeKey) { notice.visibility = View.VISIBLE; return }
        noticeKey = key
        notice.removeAllViews()
        val anyLost = reports.any { it.lossless == false || !it.ok }
        val headColor = when { !lastSaveOk || anyLost -> Pal.AMBER; reports.all { it.lossless == true } -> Pal.MINT; else -> Pal.TEXT2 }
        //compact, so the charts keep their room: one line per kind; a tap shows everything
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
        if (!lastSaveOk) box.addView(kit.text(12.5f, Pal.AMBER).apply {
            text = "Could not copy to Documents. The files stay in the app and are copied when it opens next; see the log."
            setPadding(0, kit.px(14), 0, 0)
        })
        box.addView(kit.text(12f, Pal.MUTED).apply {
            text = "session.txt in the folder has the details of every device and the clock."
            setPadding(0, kit.px(14), 0, 0)
        })
        kit.dialog("Last recording", box).setPositiveButton("OK", null).show()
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
        incoming.add(LogLine(line, warn))
        requestRefresh()
    }

    override fun saved(session: String, reports: List<EngineReport>, files: List<Uri>, ok: Boolean) {
        ui.post {
            dismissedSession = ""
            noticeKey = ""
            if (resumed) {
                val lost = reports.any { it.lossless == false || !it.ok }
                when {
                    !ok -> snack.show("Saved in the app only: copying to Documents failed. See the log.", Pal.AMBER)
                    lost -> snack.show("Saved, but some samples were lost. See the result card.", Pal.AMBER)
                    else -> snack.show("Saved to Documents/${Hub.lastFolder}.", Pal.MINT)
                }
                refresh()
            }
        }
    }

    //================================================================= actions
    private fun say(text: String, color: Int = Pal.AMBER) = snack.show(text, color)

    private fun openSettings(tab: Int) {
        startActivity(Intent(this, SettingsActivity::class.java).putExtra(SettingsActivity.EXTRA_TAB, tab))
    }

    private fun panelTapped(k: Kind) {
        when (panelAction[k]) {
            Action.SETTINGS -> openSettings(0)
            Action.PERMISSION -> askPermissions(firstStart = false)
            Action.BLUETOOTH_ON -> askBluetoothOn()
            Action.SCAN -> scan()
            else -> {}
        }
    }

    private fun chipTapped(k: Kind, d: DeviceStatus, long: Boolean) {
        val idle = Hub.phase == Hub.Phase.IDLE
        val short = shortName(k, d.name)
        if (k == Kind.YOST && (long || !idle)) {
            try { Hub.yost.showLive(d.id) } catch (_: Exception) {}
            say("The Yost chart shows $short.", Pal.YOST)
            requestRefresh()
            return
        }
        if (!idle) { say("Devices are taken in or left out between recordings."); return }
        try { engine(k).choose(d.id, !d.chosen) } catch (e: Exception) { say("${k.label}: ${e.message}"); return }
        say(if (d.chosen) "$short is left out of the next recording." else "$short takes part again.",
            if (d.chosen) Pal.TEXT2 else Pal.accent(k))
        requestRefresh()
    }

    private fun scan() {
        val s = Hub.settings()
        if (!s.yostOn && !s.ringOn) { say("Yost and ring are both off in Settings: nothing to scan for."); return }
        if (!btGranted()) { askPermissions(firstStart = false); return }
        val why = Hub.scan(this)
        if (why != null) {
            say(why)
            if (!btOn()) askBluetoothOn()
        } else say("Looking for Yost sensors and rings for 8 s…", Pal.BLUE)
        refresh()
    }

    private fun connectPressed() {
        if (Hub.phase != Hub.Phase.IDLE) { say("Not while recording."); return }
        if (Hub.anyConnected) {
            Hub.disconnect(this)
            say("Letting every device go.", Pal.TEXT2)
        } else {
            val s = Hub.settings()
            if ((s.yostOn || s.ringOn) && !btGranted()) { askPermissions(firstStart = false); return }
            if ((s.yostOn || s.ringOn) && !btOn()) { askBluetoothOn(); return }
            Hub.connect(this)
            say("Connecting the chosen devices…", Pal.BLUE)
        }
        refresh()
    }

    private fun recordPressed() {
        when (Hub.phase) {
            Hub.Phase.STARTING, Hub.Phase.RECORDING -> {
                //a double tap on Record must not stop the recording it just started
                if (SystemClock.uptimeMillis() - recordPressedAt < 1500) { say("Recording. Tap again to stop.", Pal.TEXT2); return }
                //off the main thread: Stop waits for a start that is still talking to the devices
                val app = applicationContext
                kotlin.concurrent.thread(name = "stop") { Hub.stop(app) }
            }
            Hub.Phase.SAVING -> say("Still saving the last recording.", Pal.BLUE)
            Hub.Phase.IDLE -> {
                //a second tap while the first one's start is still on its way
                if (SystemClock.uptimeMillis() - recordPressedAt < 1500) return
                val why = Hub.notReadyReason()
                if (why != null) { say(why); return }
                recordPressedAt = SystemClock.uptimeMillis()
                //off the main thread: the ring's readiness check is one Bluetooth round trip per ring
                val app = applicationContext
                kotlin.concurrent.thread(name = "record") {
                    val problem = try { Hub.record(app) } catch (e: Exception) { e.message ?: e.javaClass.simpleName }
                    runOnUiThread {
                        if (problem != null) say("Not recording: $problem", Pal.RED)
                        else { dismissedSession = Hub.lastSession; snack.hide() }
                        refresh()
                    }
                }
            }
        }
        refresh()
    }

    private fun share() {
        val files = ArrayList<Uri>(Hub.lastFiles)
        if (files.isEmpty()) { say("Nothing recorded yet."); return }
        val send = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            type = "text/*"
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, files)
            putExtra(Intent.EXTRA_SUBJECT, "Triple Recorder recording ${Hub.lastSession}")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try { startActivity(Intent.createChooser(send, "Share ${Hub.lastSession}")) } catch (e: Exception) { say("Cannot share: ${e.message}") }
    }

    /** Test name and run number for the next session folder. */
    private fun editTest() {
        val s = Hub.settings()
        val name = kit.input(s.testName, Kit.Input.TEXT, "e.g. bridge1_walk")
        val run0 = s.runNumber.toString()
        val run = kit.input(run0, Kit.Input.INT)
        val auto = kit.switch(s.autoRun, Pal.MINT)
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
        kit.dialog("Test", box)
            .setPositiveButton("Save") { _, _ ->
                val fresh = Hub.settings()
                fresh.testName = name.text.toString().trim()
                fresh.autoRun = auto.isChecked
                //the run field counts only if it was changed (the Hub may have counted the run up meanwhile)
                if (run.text.toString().trim() != run0) {
                    val n = run.text.toString().toIntOrNull()
                    if (n == null || n < 1 || n > 9999) say("Run must be 1 to 9999: kept run ${fresh.runNumber}.")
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
            say("Allow \"Nearby devices\" for Triple Recorder in the app's settings: Permissions.")
            try { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))) } catch (_: Exception) {}
            return
        }
        uiPrefs.edit().putBoolean("asked_bt", true).apply()
        requestPermissions(missing.toTypedArray(), 1)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, results)
        if (!btGranted()) {
            Hub.warning("Bluetooth (\"Nearby devices\") permission refused: the app cannot find or connect the Yost sensors and the ring. " +
                "The phone's own sensors still work. Tap the Yost or ring card to ask again.")
            say("Without the Nearby devices permission the app cannot reach the Yost sensors or the ring. The phone sensors still work.")
        } else Hub.info("Bluetooth permission granted.")
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            Hub.info("Notifications are off: recordings still run with the screen off, but no notification shows them.")
        refresh()
    }

    private fun askBluetoothOn() {
        try {
            @Suppress("MissingPermission")
            startActivity(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
        } catch (_: Exception) {
            say("Switch Bluetooth on in the quick settings, then Scan.")
        }
    }
}
