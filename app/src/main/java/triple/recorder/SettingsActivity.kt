package triple.recorder

import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import triple.recorder.phone.PhoneSettings
import triple.recorder.ring.Protocol
import triple.recorder.ring.RingSettings
import triple.recorder.watch.WatchSettings
import triple.recorder.yost.Channels
import triple.recorder.yost.Recorder
import triple.recorder.yost.Slot
import triple.recorder.yost.YostOption
import triple.recorder.yost.YostOptions
import triple.recorder.yost.YostSettings
import java.util.Locale
import kotlin.math.abs

/**
 * Settings, one tab per device kind. Every change is saved the moment it is made (and again when
 * the screen closes), so nothing is lost by leaving without a Save button. A number that is not
 * allowed keeps the old value and says so under the field.
 *
 * Each change loads the settings fresh, changes one thing and saves: the Hub (run number after a
 * recording) and the Yost engine (component ids read from the sensors) may write the same settings
 * while this screen is open, and must not be overwritten with stale copies.
 */
class SettingsActivity : Activity() {
    companion object {
        /** The tab to open: a [SettingsTabs] number, or -1 for the tab shown last. */
        const val EXTRA_TAB = "tab"
        /** The tab shown last (while the app runs). */
        @Volatile private var lastTab = 0
        /** Where the shown page was scrolled when a theme change rebuilt the screen (0 = none). */
        private var restoreScroll = 0
        /** The saved state's key of the tab this screen shows. */
        private const val STATE_TAB = "shown_tab"
        /** How often the Watch tab asks the watch again and shows the answer. */
        private const val WATCH_REFRESH_MS = 2000L
    }

    private lateinit var kit: Kit
    /** The look this screen was built with. */
    private var appliedDark = true
    private val ui = Handler(Looper.getMainLooper())
    private lateinit var tabs: Segmented
    private val pages = ArrayList<ScrollView>()
    private lateinit var savedMark: TextView
    /**
     * Re-apply text fields whose text was not taken yet (onPause), so the last typed value is kept.
     * A field whose text was already handled is left alone: re-writing it could undo a change the
     * Hub made meanwhile (it counts the run up after a recording).
     */
    private val flushers = ArrayList<() -> Unit>()
    /** The same for the sensor-setting rows, which are rebuilt (their old fields must not flush). */
    private val sensorFlushers = ArrayList<() -> Unit>()
    private val wrap get() = kit.wrap
    private val match get() = kit.match

    private lateinit var perSensorBox: LinearLayout
    private lateinit var sensorBox: LinearLayout
    private lateinit var writesText: TextView
    private var runField: EditText? = null

    /** The tab this screen shows (kept in the saved state, see [SettingsTabs.first]). */
    private var shownTab = 0
    /** The Watch tab's views that follow the watch while the screen is in front (null until built). */
    private var watchInfo: TextView? = null
    private var keptRow: View? = null
    private var keptCount: TextView? = null
    private var keptLine: TextView? = null
    /** elapsedRealtime of the last question to the watch from this screen (0: ask at the next tick). */
    private var lastWatchAskMs = 0L
    /** Twice a second while the screen is in front: the Watch tab's lines ([refreshWatch]). */
    private val watchTick = object : Runnable {
        override fun run() {
            try { refreshWatch() } catch (_: Exception) {}
            ui.postDelayed(this, 500)
        }
    }

    //================================================================= layout
    override fun onCreate(savedInstanceState: Bundle?) {
        appliedDark = Themes.apply(this)
        super.onCreate(savedInstanceState)
        Hub.init(this)
        kit = Kit(this)
        val px = { v: Number -> kit.px(v) }
        val root = kit.column().apply { setBackgroundColor(Pal.BG); setPadding(px(16), px(10), px(16), 0) }

        //header
        val header = kit.row()
        header.addView(IconButton(this, kit, Glyph.Kind.BACK, "Back", 42).apply { setOnClickListener { finish() } },
            kit.lp(px(42), px(42)))
        header.addView(kit.title("Settings", 22f).apply { setPadding(px(14), 0, 0, 0) }, kit.lp(0, wrap, 1f))
        savedMark = kit.text(12.5f, Pal.MINT, Faces.TITLE).apply { text = "Saved"; alpha = 0f }
        header.addView(savedMark)
        root.addView(header)

        if (Hub.phase != Hub.Phase.IDLE) root.addView(kit.text(13f, Pal.AMBER).apply {
            text = WatchHelp.SETTINGS_BANNER
            setPadding(px(12), px(10), px(12), px(10))
            background = kit.rounded(Pal.alpha(Pal.AMBER, 26), 12)
        }, kit.lp(match, wrap).apply { topMargin = px(12) })

        //a rebuild keeps the tab it showed: the intent still names the tab Settings was opened on
        val saved = savedInstanceState?.takeIf { it.containsKey(STATE_TAB) }?.getInt(STATE_TAB)
        val first = SettingsTabs.first(saved, intent.getIntExtra(EXTRA_TAB, -1), lastTab)
        //accents and pages in the order of SettingsTabs.NAMES
        tabs = Segmented(this, kit, SettingsTabs.NAMES, first, listOf(Pal.NEUTRAL, Pal.YOST, Pal.RING, Pal.PHONE, Pal.WATCH)) { showTab(it) }
        root.addView(tabs, kit.lp(match, wrap).apply { topMargin = px(14); bottomMargin = px(12) })

        val frame = FrameLayout(this)
        for (build in listOf(::buildGeneral, ::buildYost, ::buildRing, ::buildPhone, ::buildWatch)) {
            val col = kit.column().apply { setPadding(0, 0, 0, px(28)) }
            try { build(col) } catch (e: Exception) {
                col.addView(kit.text(13f, Pal.RED).apply { text = "This page could not be built: ${e.message}" })
            }
            val sv = ScrollView(this).apply { isFillViewport = true; addView(col); isVerticalScrollBarEnabled = false }
            pages.add(sv)
            frame.addView(sv, FrameLayout.LayoutParams(match, match))
        }
        root.addView(frame, kit.lp(match, 0, 1f))
        setContentView(root)
        Themes.bars(this)
        showTab(first)
        if (restoreScroll > 0 && first in pages.indices) {
            val y = restoreScroll
            restoreScroll = 0
            pages[first].post { pages[first].scrollTo(0, y) }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(STATE_TAB, shownTab)
    }

    override fun onStart() {
        super.onStart()
        //the phone's dark mode changed while another screen was open
        if (Themes.wantDark(this) != appliedDark) rebuildForTheme()
    }

    /** The theme changed: build this screen again in the new look, at the same place (the tab: onSaveInstanceState). */
    private fun rebuildForTheme() {
        if (Themes.wantDark(this) == appliedDark) return
        restoreScroll = pages.getOrNull(shownTab)?.scrollY ?: 0
        recreate()
    }

    private fun showTab(i: Int) {
        lastTab = i
        shownTab = i
        for ((k, p) in pages.withIndex()) p.visibility = if (k == i) View.VISIBLE else View.GONE
        if (i == SettingsTabs.WATCH) lastWatchAskMs = 0L      //ask the watch at the next tick
    }

    override fun onResume() {
        super.onResume()
        //the Hub counts the run up after a recording: show the number it will use next
        runField?.let { f -> if (!f.hasFocus()) { val n = AppSettings.load(this).runNumber.toString(); if (f.text.toString() != n) f.setText(n) } }
        lastWatchAskMs = 0L
        ui.removeCallbacks(watchTick)
        ui.postDelayed(watchTick, 500)
    }

    override fun onPause() {
        ui.removeCallbacks(watchTick)
        for (f in flushers + sensorFlushers) try { f() } catch (_: Exception) {}
        super.onPause()
    }

    /** Runs [apply] on every change of [input], and again at onPause only if the text changed since. */
    private fun autosave(input: EditText, into: MutableList<() -> Unit>, apply: (String) -> Unit) {
        var handled = input.text.toString()
        input.addTextChangedListener(afterChange { t -> handled = t; apply(t) })
        into.add { val t = input.text.toString(); if (t != handled) { handled = t; apply(t) } }
    }

    //================================================================= saving
    private fun flashSaved(ok: Boolean = true) {
        savedMark.animate().cancel()
        savedMark.text = if (ok) "Saved" else "Not saved"
        savedMark.setTextColor(if (ok) Pal.MINT else Pal.AMBER)
        savedMark.alpha = 1f
        savedMark.animate().alpha(0f).setStartDelay(1100).setDuration(400).start()
    }

    private fun app(change: (AppSettings) -> Unit) {
        val s = AppSettings.load(this); change(s); AppSettings.save(this, s); flashSaved(); Hub.changed()
    }
    private fun yost(change: (YostSettings) -> Unit) {
        val s = YostSettings.load(this); change(s); YostSettings.save(this, s); flashSaved(); Hub.changed()
    }
    private fun ring(change: (RingSettings) -> Unit) {
        val s = RingSettings.load(this); change(s); RingSettings.save(this, s); flashSaved(); Hub.changed()
    }
    private fun phone(change: (PhoneSettings) -> Unit) {
        val s = PhoneSettings.load(this); change(s); PhoneSettings.save(this, s); flashSaved(); Hub.changed()
    }
    private fun watch(change: (WatchSettings) -> Unit) {
        val s = WatchSettings.load(this); change(s); WatchSettings.save(this, s); flashSaved(); Hub.changed()
    }

    //================================================================= small builders
    private fun card(parent: LinearLayout, title: String, accent: Int? = null): LinearLayout {
        val c = kit.card(16)
        val head = kit.row()
        if (accent != null) head.addView(View(this).apply { background = kit.rounded(accent, 4) },
            kit.lp(kit.px(8), kit.px(8)).apply { marginEnd = kit.px(8) })
        head.addView(kit.title(title, 16f))
        c.addView(head)
        parent.addView(c)
        return c
    }

    private fun section(parent: LinearLayout, t: String, color: Int) {
        parent.addView(kit.label(t, color, 12f).apply { setPadding(kit.px(4), kit.px(10), 0, kit.px(10)) })
    }

    private fun afterChange(f: (String) -> Unit) = object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        override fun afterTextChanged(e: Editable?) = f(e?.toString() ?: "")
    }

    /**
     * A labelled input that saves itself on every change. [take] receives the text and returns null when
     * the value was accepted (and saved), or else the reason why the old value is kept. That reason is shown
     * under the field.
     */
    private fun field(parent: LinearLayout, label: String, value: String, kind: Kit.Input, unit: String? = null,
                      hint: String = "", widthDp: Int = 112, prefix: String? = null, take: (String) -> String?): EditText {
        val row = kit.row().apply { setPadding(0, kit.px(14), 0, 0) }
        row.addView(kit.text(14.5f, Pal.TEXT2).apply { text = label }, kit.lp(0, wrap, 1f))
        if (prefix != null) row.addView(kit.text(14f, Pal.MUTED).apply { text = prefix; setPadding(kit.px(8), 0, kit.px(6), 0) })
        val input = kit.input(value, kind, hint)
        row.addView(input, kit.lp(kit.px(widthDp), wrap))
        if (unit != null) row.addView(kit.text(14f, Pal.MUTED).apply { text = unit; setPadding(kit.px(8), 0, 0, 0) },
            kit.lp(kit.px(30), wrap))
        parent.addView(row)
        val msg = kit.text(12.5f, Pal.AMBER).apply { visibility = View.GONE; setPadding(0, kit.px(6), 0, 0) }
        parent.addView(msg)
        autosave(input, flushers) { t ->
            val why = try { take(t) } catch (e: Exception) { e.message ?: "not a valid value" }
            if (why == null) msg.visibility = View.GONE
            else { msg.text = "Not saved. The old value is kept: $why"; msg.visibility = View.VISIBLE; flashSaved(false) }
        }
        return input
    }

    /** A switch with a title and a line of explanation. Tapping the row toggles the switch. */
    private fun toggle(parent: LinearLayout, title: String, detail: String, on: Boolean, accent: Int, change: (Boolean) -> Unit): Switch {
        val row = kit.row().apply { setPadding(0, kit.px(14), 0, 0) }
        val col = kit.column()
        col.addView(kit.text(15f, Pal.TEXT).apply { text = title })
        if (detail.isNotEmpty()) col.addView(kit.text(12.5f, Pal.MUTED).apply {
            text = detail; setPadding(0, kit.px(4), kit.px(8), 0); setLineSpacing(kit.pxf(1.5f), 1f)
        })
        row.addView(col, kit.lp(0, wrap, 1f))
        val sw = kit.switch(on, accent)
        sw.setOnCheckedChangeListener { _, c -> change(c) }
        row.addView(sw)
        row.setOnClickListener { sw.toggle() }
        parent.addView(row)
        return sw
    }

    /** Preset chips that write their value into [input] (which then saves itself). */
    private fun presets(parent: LinearLayout, input: EditText, accent: Int, values: List<Pair<Double, String>>): (Double?) -> Unit {
        val row = kit.row()
        val chips = values.mapIndexed { i, (v, l) ->
            kit.tagChip(l) { input.setText(fmt(v)); input.clearFocus() }.also {
                row.addView(it, kit.lp(wrap, wrap).apply { if (i > 0) marginStart = kit.px(8) })
            }
        }
        parent.addView(android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false; addView(row); setPadding(0, kit.px(10), 0, 0)
        })
        return { cur -> for ((i, c) in chips.withIndex()) kit.markTag(c, cur != null && abs(values[i].first - cur) < 1e-9, accent) }
    }

    private fun seg(parent: LinearLayout, labels: List<String>, selected: Int, accent: Int, change: (Int) -> Unit): Segmented {
        val s = Segmented(this, kit, labels, selected, accent, change)
        parent.addView(s, kit.lp(match, wrap).apply { topMargin = kit.px(12) })
        return s
    }

    private fun help(parent: LinearLayout, t: String) = kit.help(t).also { parent.addView(it) }

    private fun fmt(v: Double) = AppSettings.fmt(v)

    private fun number(t: String, lo: Double, hi: Double, what: String): Pair<Double?, String?> {
        val v = t.trim().toDoubleOrNull()
        return if (v == null || !v.isFinite() || v < lo || v > hi) null to "$what must be a number from ${fmt(lo)} to ${fmt(hi)}." else v to null
    }

    private fun whole(t: String, lo: Int, hi: Int, what: String): Pair<Int?, String?> {
        val v = t.trim().toIntOrNull()
        return if (v == null || v < lo || v > hi) null to "$what must be a whole number from $lo to $hi." else v to null
    }

    //================================================================= General
    private fun buildGeneral(page: LinearLayout) {
        val s = AppSettings.load(this)

        val part = card(page, "Take part in Record")
        toggle(part, "Yost IMUs", "TSS-3 sensors record to their own memory. The files are downloaded over Bluetooth at Stop.", s.yostOn, Pal.YOST) { v -> app { it.yostOn = v } }
        toggle(part, "Ring", "COLMI Ring 2 accelerometer, streamed live without loss.", s.ringOn, Pal.RING) { v -> app { it.ringOn = v } }
        toggle(part, "Phone sensors", "This phone's accelerometer, gyroscope and orientation.", s.phoneOn, Pal.PHONE) { v -> app { it.phoneOn = v } }
        toggle(part, "Galaxy Watch", WatchHelp.TOGGLE, s.watchOn, Pal.WATCH) { v -> app { it.watchOn = v } }

        val dur = card(page, "Duration")
        lateinit var mark: (Double?) -> Unit
        val durField = field(dur, "Duration", fmt(s.durationS), Kit.Input.DECIMAL, "s") { t ->
            val (v, why) = number(t, 0.0, 604800.0, "Duration")
            mark(v)
            if (v != null) app { it.durationS = v }
            why
        }
        mark = presets(dur, durField, Pal.MINT, listOf(0.0 to "until Stop", 30.0 to "30 s", 60.0 to "60 s", 120.0 to "120 s", 300.0 to "300 s"))
        mark(s.durationS)
        help(dur, "The duration is counted from the moment every device records. A value of 0 records until Stop is pressed.")

        val start = card(page, "Start")
        start.addView(kit.text(14.5f, Pal.TEXT2).apply { text = "Countdown after Record"; setPadding(0, kit.px(14), 0, 0) })
        seg(start, CountdownClock.LABELS, CountdownClock.choiceIndex(s.countdownS), Pal.MINT) { i ->
            app { it.countdownS = CountdownClock.CHOICES[i] }
        }
        help(start, "Record counts down with a tick each second and then starts every device. This leaves time to put the " +
            "phone down or step away. The countdown continues with the screen off. Cancel it with the Cancel button or by " +
            "tapping the large number. Other touches have no effect, so a pocket cannot cancel it. A cancellation produces two vibrations.")
        toggle(start, "Start and stop beeps", "The phone plays a short beep each countdown second, a falling dee-doo at the end of the count " +
            "(not yet GO), one long beep when every device records (GO) and two beeps at Stop. When this is off, the countdown only vibrates, " +
            "and GO and Stop are silent.",
            s.cues, Pal.MINT) { v -> app { it.cues = v } }
        start.addView(kit.pill("Hear the sounds", Pal.MINT) {
            startActivity(android.content.Intent(this, SoundsActivity::class.java))
        }, kit.lp(wrap, wrap).apply { topMargin = kit.px(14) })

        val test = card(page, "Test and folder")
        val preview = kit.text(12f, Pal.MUTED, Faces.MONO).apply { setPadding(0, kit.px(10), 0, 0) }
        fun showPreview() {
            val a = AppSettings.load(this)
            val stamp = java.text.SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(java.util.Date())
            preview.text = "Next: Documents/${AppSettings.cleanFolder(a.folder)}/${a.sessionName(stamp)}"
        }
        field(test, "Test name", s.testName, Kit.Input.TEXT, hint = "date only", widthDp = 170) { t ->
            app { it.testName = t.trim() }; showPreview(); null
        }
        runField = field(test, "Run", s.runNumber.toString(), Kit.Input.INT) { t ->
            val (v, why) = whole(t, 1, 9999, "Run")
            if (v != null) { app { it.runNumber = v }; showPreview() }
            why
        }
        toggle(test, "Count the run up", "After each recording that has a test name.", s.autoRun, Pal.MINT) { v -> app { it.autoRun = v } }
        field(test, "Folder", s.folder, Kit.Input.TEXT, widthDp = 150, prefix = "Documents/") { t ->
            app { it.folder = AppSettings.cleanFolder(t) }; showPreview(); null
        }
        test.addView(preview)
        showPreview()
        help(test, "An empty test name names the folder by date and time only. Letters, digits, - and _ are kept.")
        test.addView(kit.text(14.5f, Pal.TEXT2).apply { text = "Note"; setPadding(0, kit.px(16), 0, 0) })
        val note = kit.multiline(s.note, "site, set-up, weather, walking person")
        test.addView(note, kit.lp(match, wrap).apply { topMargin = kit.px(8) })
        autosave(note, flushers) { t -> app { it.note = t } }
        help(test, "The note is written into session.txt of every recording until it is changed.")

        val sync = card(page, "Synchronized files")
        lateinit var rateSeg: Segmented
        toggle(sync, "Write synchronized files", "The files are written after each recording into synced/, next to raw/.", s.syncOn, Pal.MINT) { v ->
            app { it.syncOn = v }
            rateSeg.alpha = if (v) 1f else 0.4f
        }
        val rates = listOf(50.0, 100.0, 200.0)
        val nearestRate = rates.indices.minByOrNull { abs(rates[it] - s.syncHz) } ?: 1
        rateSeg = seg(sync, rates.map { "${fmt(it)} Hz" }, nearestRate, Pal.MINT) { i -> app { it.syncHz = rates[i] } }
        rateSeg.alpha = if (s.syncOn) 1f else 0.4f
        help(sync, "Every device is placed on one time grid, and sample k lies at k/rate seconds. Sample 0 is set by the device " +
            "whose first sample plus its filter margin comes last (the margin is 0.17 s for a 100 Hz device on a 100 Hz " +
            "grid). A device that starts more than 15 s after the median start, or stops more than 10 s before the median stop, " +
            "does not set it. " +
            "The device files stay in raw/ and are only read for this step." +
            (if (rates.none { abs(it - s.syncHz) < 1e-9 }) " The saved rate is ${fmt(s.syncHz)} Hz." else ""))

        val locked = card(page, "Recording with the screen locked")
        val info = kit.row().apply { setPadding(0, kit.px(14), 0, 0); gravity = Gravity.TOP }
        info.addView(Glyph(this, kit, Glyph.Kind.LOCK, Pal.MINT), kit.lp(kit.px(22), kit.px(22)).apply { marginEnd = kit.px(10) })
        val infoCol = kit.column()
        infoCol.addView(kit.text(15f, Pal.TEXT).apply { text = "Recording continues with the screen off or locked" })
        infoCol.addView(kit.text(12.5f, Pal.MUTED).apply {
            text = "The app continues to run in the background (as its notification indicates) and keeps the processor awake " +
                "until saving ends. No setting is needed for this."
            setPadding(0, kit.px(4), 0, 0); setLineSpacing(kit.pxf(1.5f), 1f)
        })
        info.addView(infoCol, kit.lp(0, wrap, 1f))
        locked.addView(info)
        toggle(locked, "Show over the lock screen while recording",
            "The charts, Mark and Stop are shown without unlocking, from the start countdown until saving ends (also when " +
            "the recording started with the screen off). Between recordings the lock screen remains in place.", s.showOnLock, Pal.MINT) { v ->
            app { it.showOnLock = v }
        }
        toggle(locked, "Lock the touch screen while recording",
            "Taps are blocked, so nothing is stopped by mistake in a pocket. The charts keep running. Hold the lock " +
            "for 1.5 s to unlock. The lock button on the bar locks the screen manually.", s.touchLock, Pal.MINT) { v -> app { it.touchLock = v } }

        val screen = card(page, "Screen and alerts")
        toggle(screen, "Beep and vibrate", "The phone beeps and vibrates when an action is needed: a ring on its charger, a ring out of reach for longer " +
            "than 'Charger alert after' in the Ring tab (at least 90 s on firmware that advertises again), a ring that " +
            "could not start after waiting for the Yost sensors, a Record that could not start after its countdown, a Yost " +
            "sensor that stopped recording or was switched off and on while it recorded, or Android preventing the app " +
            "from running in the background. A lost Yost link only produces a warning.", s.alerts, Pal.MINT) { v -> app { it.alerts = v } }
        toggle(screen, "Keep the screen on", "While the main screen is open.", s.keepScreenOn, Pal.MINT) { v -> app { it.keepScreenOn = v } }
        lateinit var markChart: (Double?) -> Unit
        val chartField = field(screen, "Chart width", fmt(s.chartSeconds), Kit.Input.DECIMAL, "s") { t ->
            val (v, why) = number(t, 1.0, 60.0, "Chart width")
            markChart(v)
            if (v != null) app { it.chartSeconds = v }
            why
        }
        markChart = presets(screen, chartField, Pal.MINT, listOf(2.0 to "2 s", 5.0 to "5 s", 10.0 to "10 s", 20.0 to "20 s", 30.0 to "30 s"))
        markChart(s.chartSeconds)

        val look = card(page, "Theme")
        seg(look, ThemeChoice.LABELS, ThemeChoice.VALUES.indexOf(ThemeChoice.normalize(s.theme)).coerceAtLeast(0), Pal.NEUTRAL) { i ->
            app { it.theme = ThemeChoice.VALUES[i] }
            //let the segment show the choice, then build the screen again in the new look
            ui.postDelayed({ if (!isFinishing && !isDestroyed) rebuildForTheme() }, 150)
        }
        help(look, "Dark (the default) suits night work and reduces glare. Light is easier to read in sunshine. \"Follow phone\" " +
            "uses the phone's dark mode.")

        page.addView(kit.linkRow(Glyph.Kind.INFO, "About and license", "Version, copyright, license terms, third-party notices") {
            startActivity(android.content.Intent(this, AboutActivity::class.java))
        }, kit.lp(match, wrap).apply { bottomMargin = kit.px(12) })

        page.addView(kit.text(12f, Pal.MUTED).apply {
            text = "Quadruple Recorder ${BuildConfig.VERSION_NAME} · changes are saved immediately."
            gravity = Gravity.CENTER; setPadding(0, kit.px(6), 0, 0)
        }, kit.lp(match, wrap))
    }

    //================================================================= Yost
    private fun buildYost(page: LinearLayout) {
        val s = YostSettings.load(this)
        val a = Pal.YOST

        val log = card(page, "Logging", a)
        lateinit var mark: (Double?) -> Unit
        val rate = field(log, "Rate", fmt(s.hz), Kit.Input.DECIMAL, "Hz") { t ->
            val (v, why) = number(t, 0.001, 2000.0, "Rate")
            mark(v)
            if (v != null) yost { it.hz = v }
            why
        }
        mark = presets(log, rate, a, YostSettings.RATES.map { it to "${fmt(it)} Hz" })
        mark(s.hz)
        help(log, "Each sensor logs to its own memory at this rate (\"Record on sensor\"). The sensor clocks are set to one " +
            "shared time at Record, and the files are downloaded at Stop. The power mode limits the highest rate " +
            "(Power and LED, below).")
        field(log, "Links held at once", s.maxLinks.toString(), Kit.Input.INT) { t ->
            val (v, why) = whole(t, 1, 20, "Links")
            if (v != null) yost { it.maxLinks = v }
            why
        }
        help(log, "Between recordings the sensors stay connected, so Record starts them within a few seconds. While they " +
            "record, only the charted sensor stays connected (the ring's 100 Hz stream needs the radio). The others " +
            "are reconnected at Stop, one at a time, and downloaded. More sensors than this number are started in batches. " +
            "While the Galaxy Watch takes part, only the charted sensor is held, regardless of this number, and Record connects " +
            "the others again to start them (26 to 34 s for 13 sensors). More held links would leave the watch's Bluetooth " +
            "link too little radio time.")

        val ch = card(page, "Channels", a)
        help(ch, "These channels are recorded by every sensor without its own list. The sensor's microsecond timestamp is always first: " +
            "it aligns the sensors in time and is used to check every record.")
        val general = ChannelEditor(s.general, a) { list -> yost { it.general = list } }
        ch.addView(general.view)
        val chButtons = kit.row().apply { setPadding(0, kit.px(12), 0, 0) }
        chButtons.addView(kit.pill("Defaults") { general.set(Recorder.DEFAULT_SLOTS.drop(1)) })
        ch.addView(chButtons)

        val own = card(page, "Own channel lists", a)
        help(own, "A sensor with its own list records that list instead of the one above.")
        perSensorBox = kit.column()
        own.addView(perSensorBox)
        buildPerSensor()

        val live = card(page, "Live chart", a)
        toggle(live, "Chart while recording", "Reads the shown sensor over Bluetooth while it records. The data on the sensor are not affected.",
            s.liveDuringRecording, a) { v -> yost { it.liveDuringRecording = v } }
        val liveCmds = listOf(39, 38, 7)
        seg(live, listOf("Accel", "Gyro", "Euler"), liveCmds.indexOf(s.liveChannel).coerceAtLeast(0), a) { i -> yost { it.liveChannel = liveCmds[i] } }
        help(live, "Accel shows the corrected accelerometer (g), Gyro the corrected gyroscope (rad/s) and Euler the untared Euler angles.")
        field(live, "Reads per second", fmt(s.livePollHz), Kit.Input.DECIMAL) { t ->
            val (v, why) = number(t, 1.0, 50.0, "Reads per second")
            if (v != null) yost { it.livePollHz = v }
            why
        }
        help(live, "Each read is one Bluetooth round trip. Hold a sensor's chip on the main screen to chart it.")

        section(page, "Sensor settings", a)
        sensorBox = kit.column()
        page.addView(sensorBox)
        buildSensorSettings()
    }

    private fun buildPerSensor() {
        perSensorBox.removeAllViews()
        val s = YostSettings.load(this)
        if (s.perSensor.isEmpty()) perSensorBox.addView(kit.text(13f, Pal.MUTED).apply { text = "No sensor has its own list."; setPadding(0, kit.px(12), 0, 0) })
        for ((name, list) in s.perSensor) {
            val row = kit.row().apply { setPadding(0, kit.px(12), 0, 0) }
            val col = kit.column()
            col.addView(kit.text(14.5f, Pal.TEXT, Faces.TITLE).apply { text = name })
            col.addView(kit.text(12f, Pal.MUTED).apply {
                text = "timestamp, " + list.joinToString(", ") { Channels.name(it).lowercase(Locale.US) }
                maxLines = 2; ellipsize = TextUtils.TruncateAt.END; setPadding(0, kit.px(3), kit.px(8), 0)
            })
            row.addView(col, kit.lp(0, wrap, 1f))
            row.addView(IconButton(this, kit, Glyph.Kind.EDIT, "Edit $name", 36).apply { setOnClickListener { editOwn(name, list) } },
                kit.lp(kit.px(36), kit.px(36)).apply { marginEnd = kit.px(6) })
            row.addView(IconButton(this, kit, Glyph.Kind.CLOSE, "Remove $name", 36).apply {
                setOnClickListener { yost { it.perSensor.remove(name) }; buildPerSensor() }
            }, kit.lp(kit.px(36), kit.px(36)))
            perSensorBox.addView(row)
        }
        perSensorBox.addView(kit.pill("+ Own list for a sensor", Pal.YOST) { pickSensor() }, kit.lp(wrap, wrap).apply { topMargin = kit.px(12) })
    }

    private fun pickSensor() {
        val have = YostSettings.load(this).perSensor.keys
        val names = (try { Hub.yost.statuses().map { it.name } } catch (_: Exception) { emptyList() }).filter { it !in have }.distinct()
        val items = (names + "Type a name").toTypedArray()
        kit.builder().setTitle("Which sensor?")
            .setItems(items) { _, i ->
                if (i < names.size) editOwn(names[i], YostSettings.load(this).general)
                else typeText("Sensor name", "YL-TSS-0716") { n ->
                    when {
                        n.isEmpty() -> "Type the sensor's name."
                        n.any { it in ";=,\n" } -> "A name cannot contain ; = or commas."
                        else -> { editOwn(n, YostSettings.load(this).general); null }
                    }
                }
            }
            .setNegativeButton("Cancel", null).show()
    }

    private fun editOwn(name: String, initial: List<Slot>) {
        var good: List<Slot>? = initial.filter { it.cmd != 94 }
        val editor = ChannelEditor(initial, Pal.YOST) { list -> good = list }
        val d = kit.dialog("$name channels", editor.view)
            .setPositiveButton("Use this list", null)
            .setNegativeButton("Cancel", null)
            .show()
        //stays open while the list has problems (shown in the editor)
        d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val list = good
            if (!editor.valid() || list == null) return@setOnClickListener
            yost { it.perSensor[name] = list }
            buildPerSensor()
            d.dismiss()
        }
    }

    /** A one-line text dialog. [take] returns null when it accepted the text, or else the problem (the dialog then stays open). */
    private fun typeText(title: String, hintText: String, numeric: Boolean = false, take: (String) -> String?) {
        val input = kit.input("", if (numeric) Kit.Input.INT else Kit.Input.TEXT, hintText)
        val msg = kit.text(12.5f, Pal.AMBER).apply { visibility = View.GONE; setPadding(0, kit.px(8), 0, 0) }
        val box = kit.column().apply { addView(input, kit.lp(match, wrap)); addView(msg) }
        val d = kit.dialog(title, box).setPositiveButton("OK", null).setNegativeButton("Cancel", null).show()
        d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val why = take(input.text.toString().trim())
            if (why == null) d.dismiss() else { msg.text = why; msg.visibility = View.VISIBLE }
        }
    }

    /** The YostOptions catalog, one card per group. Each "%d" option appears once per component id that the sensors reported. */
    private fun buildSensorSettings() {
        sensorBox.removeAllViews()
        sensorFlushers.clear()
        val s = YostSettings.load(this)
        val a = Pal.YOST
        val intro = card(sensorBox, "Written before each recording", a)
        help(intro, "Every sensor receives these settings before Record. \"keep\" leaves the sensor's own value. Nothing is " +
            "saved to the sensor's flash. \"Restore after\" writes the old values back.")
        if (s.validIds.isEmpty()) intro.addView(kit.text(13f, Pal.AMBER).apply {
            text = "Connect the sensors once to list their components (accelerometers, gyroscopes, magnetometers)."
            setPadding(0, kit.px(10), 0, 0)
        }) else intro.addView(kit.text(12f, Pal.TEXT2, Faces.MONO).apply {
            text = "components: " + s.validIds.entries.joinToString("  ") { "${it.key} ${it.value}" }
            setPadding(0, kit.px(10), 0, 0)
        })
        toggle(intro, "Tare at Record", "Sets the current orientation as zero when recording starts.", s.tareAtStart, a) { v -> yost { it.tareAtStart = v } }
        toggle(intro, "Restore after", "Restores the sensor's own settings after the recording.", s.restoreAfter, a) { v -> yost { it.restoreAfter = v } }
        writesText = kit.text(12.5f, Pal.TEXT2).apply { setPadding(0, kit.px(12), 0, 0) }
        intro.addView(writesText)
        showWrites()

        for ((group, options) in YostOptions.ALL.groupBy { it.group }) {
            val c = card(sensorBox, group, a)
            var rows = 0
            for (o in options) {
                if ("%d" in o.key) {
                    for (id in YostOptions.ids(s.validIds, o.component)) {
                        optionRow(c, s, o, o.expand(id), "${o.label} · ${o.component} $id", o.validKey?.replace("%d", id))
                        rows++
                    }
                } else { optionRow(c, s, o, o.key, o.label, null); rows++ }
            }
            if (rows == 0) c.addView(kit.text(12.5f, Pal.MUTED).apply { text = "The options are listed after the sensors have been connected once."; setPadding(0, kit.px(8), 0, 0) })
        }

        val other = card(sensorBox, "Other settings", a)
        help(other, "Any other setting can be entered here, in the form that the sensor accepts: key=value;key=value (for example led_mode=1;mag_enabled=0).")
        val ex = kit.input(s.extra, Kit.Input.TEXT, "key=value;key=value")
        other.addView(ex, kit.lp(match, wrap).apply { topMargin = kit.px(10) })
        val exMsg = kit.text(12.5f, Pal.AMBER).apply { visibility = View.GONE; setPadding(0, kit.px(6), 0, 0) }
        other.addView(exMsg)
        autosave(ex, sensorFlushers) { raw ->
            val t = raw.trim()
            val bad = t.split(';').map { it.trim() }.filter { it.isNotEmpty() }.firstOrNull { p ->
                val eq = p.indexOf('='); eq <= 0 || p.substring(0, eq).isBlank() || p.any { it == '\n' || it == '!' }
            }
            if (bad != null) { exMsg.text = "Not saved. The old value is kept: \"$bad\" is not key=value."; exMsg.visibility = View.VISIBLE; flashSaved(false) }
            else { exMsg.visibility = View.GONE; yost { it.extra = t }; showWrites() }
        }

        sensorBox.addView(kit.pill("Keep every sensor setting (clear all)") {
            kit.builder().setTitle("Clear all sensor settings?")
                .setMessage("Every option is reset to \"keep\" and the other settings are emptied. The sensors keep their own values.")
                .setPositiveButton("Clear") { _, _ -> yost { it.options.clear(); it.extra = "" }; buildSensorSettings() }
                .setNegativeButton("Cancel", null).show()
        }, kit.lp(match, wrap).apply { topMargin = kit.px(4) })
    }

    private fun showWrites() {
        val n = try { YostSettings.load(this).writes().size } catch (_: Exception) { 0 }
        writesText.text = if (n == 0) "Nothing is written: every sensor keeps its own settings." else "$n setting(s) written before each recording."
    }

    /** One sensor setting: a list to choose from (first entry "keep"), or a typed value. */
    private fun optionRow(parent: LinearLayout, s: YostSettings, o: YostOption, key: String, label: String, validKey: String?) {
        val choices: List<Pair<String, String>>? = when {
            o.choices != null -> o.choices
            validKey != null -> s.known[validKey]?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() && it != "<KEY_ERROR>" }
                ?.map { it to it }?.takeIf { it.isNotEmpty() }
            o.key.startsWith("primary_") -> YostOptions.ids(s.validIds, o.component).map { it to "${o.component} $it" }.takeIf { it.isNotEmpty() }
            else -> null
        }
        val now = s.known[key]?.takeIf { it.isNotBlank() && it != "<KEY_ERROR>" }
        //sensors that disagree are stored as "a / b": name each part
        fun labelOf(v: String?) = v?.split(" / ")?.joinToString(" / ") { x -> choices?.firstOrNull { it.first == x }?.second ?: x }
        val row = kit.row().apply { setPadding(0, kit.px(14), 0, 0); gravity = Gravity.CENTER_VERTICAL }
        val col = kit.column()
        col.addView(kit.text(14.5f, Pal.TEXT).apply { text = label })
        col.addView(kit.text(12f, Pal.MUTED).apply {
            text = o.help + (if (now != null) "  now: ${labelOf(now)}" else "")
            setPadding(0, kit.px(3), kit.px(10), 0); setLineSpacing(kit.pxf(1.5f), 1f)
        })
        row.addView(col, kit.lp(0, wrap, 1f))
        parent.addView(row)
        val current = s.options[key]?.takeIf { it.isNotBlank() }
        if (choices != null) {
            lateinit var chip: TextView
            fun mark(v: String?) {
                chip.text = (labelOf(v) ?: "keep") + "  ▾"
                kit.markTag(chip, v != null, Pal.YOST)
            }
            chip = kit.tagChip("") {
                val cur = YostSettings.load(this).options[key]?.takeIf { it.isNotBlank() }
                val items = (listOf("keep (the sensor's own value)") + choices.map { it.second }).toTypedArray()
                val checked = if (cur == null) 0 else choices.indexOfFirst { it.first == cur } + 1
                kit.builder().setTitle(label)
                    .setSingleChoiceItems(items, checked.coerceAtLeast(0)) { d, i ->
                        val v = if (i == 0) null else choices[i - 1].first
                        yost { if (v == null) it.options.remove(key) else it.options[key] = v }
                        mark(v); showWrites(); d.dismiss()
                    }
                    .setNegativeButton("Cancel", null).show()
            }
            chip.maxWidth = kit.px(150)
            row.addView(chip)
            mark(current)
        } else {
            val input = kit.input(current ?: "", if (o.type == "int") Kit.Input.INT else if (o.type == "float") Kit.Input.DECIMAL else Kit.Input.TEXT, "keep")
            if (o.type == "int") input.inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_SIGNED
            row.addView(input, kit.lp(kit.px(104), wrap))
            val msg = kit.text(12.5f, Pal.AMBER).apply { visibility = View.GONE; setPadding(0, kit.px(6), 0, 0) }
            parent.addView(msg)
            autosave(input, sensorFlushers) { raw ->
                val t = raw.trim()
                val why = when {
                    t.isEmpty() -> null
                    o.type == "int" && t.toLongOrNull() == null -> "\"$t\" is not a whole number."
                    o.type == "float" && t.toDoubleOrNull()?.isFinite() != true -> "\"$t\" is not a number."
                    t.any { it in ";=!\n\r" } -> "a value cannot contain ; = ! or line breaks."
                    else -> null
                }
                if (why != null) { msg.text = "Not saved. The old value is kept: $why"; msg.visibility = View.VISIBLE; flashSaved(false) }
                else {
                    msg.visibility = View.GONE
                    yost { if (t.isEmpty()) it.options.remove(key) else it.options[key] = t }
                    showWrites()
                }
            }
        }
    }

    //---------------------------------------------------------------- channel list editor
    /**
     * Timestamp first (fixed), then up to 15 channels: add from the catalog, remove, move. Channels
     * read "by id" need the id of the component (for example accel 7). [onValid] receives the list each
     * time it is one that the sensor would accept. While the list has problems, they are shown here and
     * nothing is saved.
     */
    private inner class ChannelEditor(initial: List<Slot>, private val accent: Int, private val onValid: (List<Slot>) -> Unit) {
        val slots = initial.filter { it.cmd != 94 }.toMutableList()
        val view = kit.column()

        init { rebuild(false) }

        fun set(list: List<Slot>) { slots.clear(); slots.addAll(list.filter { it.cmd != 94 }); rebuild(true) }

        fun problems() = Channels.problems(listOf(Channels.TIMESTAMP) + slots)
        fun valid() = problems().isEmpty()

        private fun changed() = rebuild(true)

        private fun rebuild(save: Boolean) {
            view.removeAllViews()
            val first = kit.row().apply { setPadding(0, kit.px(12), 0, 0) }
            first.addView(kit.text(12f, Pal.MUTED, Faces.MONO).apply { text = " 1" }, kit.lp(kit.px(26), wrap))
            first.addView(kit.text(14.5f, Pal.TEXT2).apply { text = "Timestamp" }, kit.lp(0, wrap, 1f))
            first.addView(kit.chip("always first", Pal.MUTED))
            view.addView(first)
            for ((i, slot) in slots.withIndex()) view.addView(row(i, slot))
            val foot = kit.row().apply { setPadding(0, kit.px(12), 0, 0) }
            if (slots.size < Channels.MAX_SLOTS - 1) foot.addView(kit.pill("+ Add channel", accent) { add() })
            foot.addView(View(this@SettingsActivity), kit.lp(0, 1, 1f))
            foot.addView(kit.text(12f, Pal.MUTED, Faces.MONO).apply { text = "${slots.size} of ${Channels.MAX_SLOTS - 1}" })
            view.addView(foot)
            val p = problems()
            if (p.isNotEmpty()) view.addView(kit.text(12.5f, Pal.AMBER).apply {
                text = (if (save) "Not saved until fixed: " else "") + p.joinToString(" ")
                setPadding(0, kit.px(8), 0, 0)
            })
            if (save) { if (p.isEmpty()) onValid(slots.toList()) else flashSaved(false) }
        }

        private fun row(i: Int, slot: Slot): View {
            val r = kit.row().apply { setPadding(0, kit.px(8), 0, 0) }
            r.addView(kit.text(12f, Pal.MUTED, Faces.MONO).apply { text = String.format(Locale.US, "%2d", i + 2) }, kit.lp(kit.px(26), wrap))
            val c = Channels.byCmd(slot.cmd)
            val col = kit.column()
            col.addView(kit.text(14f, Pal.TEXT).apply {
                text = c?.name ?: Channels.name(slot); maxLines = 2; ellipsize = TextUtils.TruncateAt.END
            })
            if (c?.idKind != null) {
                val idChip = kit.tagChip((c.idKind + " " + (slot.param?.toString() ?: "?")) + "  ▾") { chooseId(i, c.idKind) }
                kit.markTag(idChip, slot.param != null, if (slot.param != null) accent else Pal.AMBER)
                col.addView(idChip, kit.lp(wrap, wrap).apply { topMargin = kit.px(6) })
            }
            r.addView(col, kit.lp(0, wrap, 1f))
            fun small(kind: Glyph.Kind, label: String, enabled: Boolean, f: () -> Unit) =
                IconButton(this@SettingsActivity, kit, kind, label, 34, Pal.TEXT2, filled = false).apply {
                    isEnabled = enabled; setOnClickListener { f() }
                }.also { r.addView(it, kit.lp(kit.px(34), kit.px(34))) }
            small(Glyph.Kind.UP, "Move up", i > 0) { val t = slots[i]; slots[i] = slots[i - 1]; slots[i - 1] = t; changed() }
            small(Glyph.Kind.DOWN, "Move down", i < slots.size - 1) { val t = slots[i]; slots[i] = slots[i + 1]; slots[i + 1] = t; changed() }
            small(Glyph.Kind.CLOSE, "Remove", true) { slots.removeAt(i); changed() }
            return r
        }

        private fun add() {
            val all = Channels.ALL
            val items = all.map { ch -> if (ch.idKind == null && slots.any { it.cmd == ch.cmd }) "${ch.name}  ✓" else ch.name + (ch.idKind?.let { "  (by $it id)" } ?: "") }.toTypedArray()
            kit.builder().setTitle("Add a channel")
                .setItems(items) { _, k ->
                    val ch = all[k]
                    if (ch.idKind == null && slots.any { it.cmd == ch.cmd }) { flashSaved(false); return@setItems }
                    if (slots.size >= Channels.MAX_SLOTS - 1) return@setItems
                    val ids = YostOptions.ids(YostSettings.load(this@SettingsActivity).validIds, ch.idKind)
                    slots.add(Slot(ch.cmd, if (ch.idKind != null) ids.firstOrNull()?.toIntOrNull() else null))
                    changed()
                    if (ch.idKind != null && ids.isEmpty()) chooseId(slots.size - 1, ch.idKind)
                }
                .setNegativeButton("Cancel", null).show()
        }

        private fun chooseId(i: Int, kind: String) {
            val ids = YostOptions.ids(YostSettings.load(this@SettingsActivity).validIds, kind)
            fun setId(v: Int) { if (i < slots.size) { slots[i] = Slot(slots[i].cmd, v); changed() } }
            fun typed() = typeText("$kind id", "0 to 255", numeric = true) { t ->
                val v = t.toIntOrNull()
                if (v == null || v < 0 || v > 255) "An id is a whole number from 0 to 255." else { setId(v); null }
            }
            if (ids.isEmpty()) { typed(); return }
            val items = (ids.map { "$kind $it" } + "Type an id").toTypedArray()
            kit.builder().setTitle("Which $kind?")
                .setItems(items) { _, k -> if (k < ids.size) ids[k].toIntOrNull()?.let { setId(it) } else typed() }
                .setNegativeButton("Cancel", null).show()
        }
    }

    //================================================================= Ring
    private fun buildRing(page: LinearLayout) {
        val s = RingSettings.load(this)
        val a = Pal.RING

        val rate = card(page, "Sampling rate", a)
        val rates = Protocol.RATE_CODES.keys.toList()
        seg(rate, rates.map { fmt(it) + " Hz" }, rates.indexOf(s.rateHz).coerceAtLeast(0), a) { i -> ring { it.rateHz = rates[i] } }
        help(rate, "The rate is sent to the ring at Record (patched ring firmware 1.00.99 or 1.01.NN, e.g. Stage H 1.01.15). The chip passes motion up to a quarter " +
            "of the rate, so a rate of 100 Hz keeps motion up to 25 Hz. The measured rate is in the ring's info.txt.")

        val rec = card(page, "Recording", a)
        toggle(rec, "Pause the heart-rate log", "The ring's own heart-rate readings cause sample loss at 100 Hz. The heart-rate log is restored at Stop.", s.pauseHr, a) { v -> ring { it.pauseHr = v } }
        toggle(rec, "optical.csv", "Raw photoplethysmography (PPG) and blood oxygen saturation (SpO2) values (stock firmware only).", s.saveOptical, a) { v -> ring { it.saveOptical = v } }
        toggle(rec, "packets.csv", "Every packet in hexadecimal form, for verification.", s.savePackets, a) { v -> ring { it.savePackets = v } }
        help(rec, "accel.csv (acceleration, tilt, timing) is always written.")

        val hand = card(page, "Ring handling", a)
        field(hand, "Restart stream after", fmt(s.watchdogS), Kit.Input.DECIMAL, "s") { t ->
            val (v, why) = number(t, 2.0, 60.0, "Restart stream after")
            if (v != null) ring { it.watchdogS = v }
            why
        }
        help(hand, "If no data arrive for this long, the start command is sent again.")
        field(hand, "Charger alert after", fmt(s.silentAlertS), Kit.Input.DECIMAL, "s") { t ->
            val (v, why) = number(t, 5.0, 600.0, "Charger alert after")
            if (v != null) ring { it.silentAlertS = v }
            why
        }
        help(hand, "If the ring is unreachable for this long, the app asks for the ring to be touched to its charger for a moment.")

        val dec = card(page, "Decoding", a)
        val layouts = listOf("auto", "int16", "r02")
        seg(dec, listOf("Auto", "int16", "12-bit"), layouts.indexOf(s.layout).coerceAtLeast(0), a) { i -> ring { it.layout = layouts[i] } }
        help(dec, "Auto reads the packing from the ring's firmware: int16 for the COLMI Ring 2 (RT12), 12-bit for the R02.")
        field(dec, "Counts per g", if (s.countsPerG > 0) fmt(s.countsPerG) else "", Kit.Input.DECIMAL, hint = "auto") { t ->
            if (t.isBlank()) { ring { it.countsPerG = 0.0 }; null }
            else {
                val (v, why) = number(t, 0.0, 100000.0, "Counts per g")
                if (v != null) ring { it.countsPerG = v }
                why
            }
        }
        help(dec, "An empty field or 0 takes the value from the packing (8192 for int16, 512 for 12-bit). Change it only after a calibration.")
    }

    //================================================================= Phone
    private fun buildPhone(page: LinearLayout) {
        val s = PhoneSettings.load(this)
        val a = Pal.PHONE

        val sensors = card(page, "Sensors", a)
        toggle(sensors, "Accelerometer", "accel.csv", s.accel, a) { v -> phone { it.accel = v } }
        toggle(sensors, "Gyroscope", "gyro.csv", s.gyro, a) { v -> phone { it.gyro = v } }
        toggle(sensors, "Orientation", "orientation.csv, from the rotation-vector sensor", s.orientation, a) { v -> phone { it.orientation = v } }
        toggle(sensors, "Magnetometer", "mag.csv. Off by default, because steel decks distort the magnetic field.", s.magnetometer, a) { v -> phone { it.magnetometer = v } }

        val rate = card(page, "Rate", a)
        val rates = PhoneSettings.RATES
        val nearest = rates.indices.minByOrNull { abs(rates[it] - s.rateHz) } ?: 0
        seg(rate, rates.map { fmt(it) }, nearest, a) { i -> phone { it.rateHz = rates[i] } }
        help(rate, "This rate in Hz is requested from Android for the accelerometer, gyroscope and magnetometer. The orientation " +
            "sensor runs at its own highest rate if that is lower. Android delivers the sensor's nearest rate at or above the requested one: " +
            "the Galaxy A26 has no 100 Hz setting and delivers 125 Hz for it (measured: 50 Hz yields 50 Hz, 60 Hz yields 62.5 Hz, " +
            "and 80-100 Hz yield 125 Hz). " +
            "Every sample keeps its own time stamp on the shared clock. The measured rate is in the phone's info.txt." +
            (if (rates.none { abs(it - s.rateHz) < 1e-9 }) " The saved rate is ${fmt(s.rateHz)} Hz." else ""))

        val cal = card(page, "Calibration", a)
        toggle(cal, "Uncalibrated accelerometer", "Android does not remove the bias. The bias estimate is written to extra columns.", s.accelUncal, a) { v -> phone { it.accelUncal = v } }
        toggle(cal, "Uncalibrated gyroscope", "Android does not remove the drift. The bias estimate is written to extra columns.", s.gyroUncal, a) { v -> phone { it.gyroUncal = v } }

        val ori = card(page, "Orientation type", a)
        val types = listOf("game", "rotation")
        seg(ori, listOf("Game · no compass", "Rotation · compass"), types.indexOf(s.orientationType).coerceAtLeast(0), a) { i -> phone { it.orientationType = types[i] } }
        help(ori, "Game uses the accelerometer and gyroscope only, so the heading does not jump near steel. Rotation adds the compass and gives the heading from north.")

        val chart = card(page, "Chart shows", a)
        val charts = listOf("accel", "gyro", "orientation")
        seg(chart, listOf("Accel", "Gyro", "Orientation"), charts.indexOf(s.chart).coerceAtLeast(0), a) { i -> phone { it.chart = charts[i] } }

        val info = card(page, "This phone's sensors", a)
        val text = try { Hub.phone.sensorInfo() } catch (e: Exception) { "The sensors could not be listed: ${e.message}" }
        info.addView(kit.text(11.5f, Pal.TEXT2, Faces.MONO).apply {
            this.text = text.ifBlank { "The sensors are listed here once the phone engine has read them." }
            setPadding(0, kit.px(10), 0, 0); setLineSpacing(kit.pxf(3), 1f); setTextIsSelectable(true)
        })
    }

    //================================================================= Watch
    /** The Galaxy Watch: the same streams, files and choices as the phone's own sensors (WatchSettings). */
    private fun buildWatch(page: LinearLayout) {
        val s = WatchSettings.load(this)
        val a = Pal.WATCH

        val howTo = card(page, "Watch app", a)
        for (t in WatchHelp.SETTINGS) help(howTo, t)

        val kept = card(page, "Recordings kept on the watch", a)
        help(kept, WatchHelp.KEPT)
        val row = kit.row().apply {
            setPadding(kit.px(12), kit.px(12), kit.px(8), kit.px(12))
            background = kit.pressable(kit.rounded(Pal.SURFACE2, 14, Pal.OUTLINE, 1), 14)
            isClickable = true; isFocusable = true
            contentDescription = WatchHelp.KEPT_ROW
            setOnClickListener { Hub.fetchKept(); showKept() }
        }
        row.addView(Glyph(this, kit, Glyph.Kind.FILES, a), kit.lp(kit.px(22), kit.px(22)).apply { marginEnd = kit.px(12) })
        val rowText = kit.column()
        rowText.addView(kit.text(15f, Pal.TEXT, Faces.TITLE).apply { text = WatchHelp.KEPT_ROW })
        keptCount = kit.text(12.5f, Pal.MUTED).apply { setPadding(0, kit.px(4), 0, 0) }
        rowText.addView(keptCount)
        row.addView(rowText, kit.lp(0, wrap, 1f))
        row.addView(Glyph(this, kit, Glyph.Kind.CHEVRON_RIGHT, Pal.MUTED), kit.lp(kit.px(22), kit.px(22)))
        kept.addView(row, kit.lp(match, wrap).apply { topMargin = kit.px(12) })
        keptRow = row
        keptLine = kit.text(12.5f, Pal.TEXT2).apply {
            visibility = View.GONE; setPadding(0, kit.px(10), 0, 0); setLineSpacing(kit.pxf(2), 1f); setTextIsSelectable(true)
        }
        kept.addView(keptLine)
        showKept()

        val sensors = card(page, "Sensors", a)
        toggle(sensors, "Accelerometer", "accel.csv", s.accel, a) { v -> watch { it.accel = v } }
        toggle(sensors, "Gyroscope", "gyro.csv", s.gyro, a) { v -> watch { it.gyro = v } }
        toggle(sensors, "Orientation", "orientation.csv, from the watch's rotation-vector sensor", s.orientation, a) { v -> watch { it.orientation = v } }

        val rate = card(page, "Rate", a)
        val rates = WatchSettings.RATES
        val nearest = rates.indices.minByOrNull { abs(rates[it] - s.rateHz) } ?: 0
        seg(rate, rates.map { fmt(it) }, nearest, a) { i -> watch { it.rateHz = rates[i] } }
        help(rate, WatchHelp.RATE + (if (rates.none { abs(it - s.rateHz) < 1e-9 }) " The saved rate is ${fmt(s.rateHz)} Hz." else ""))

        val cal = card(page, "Calibration", a)
        toggle(cal, "Uncalibrated accelerometer", "Android does not remove the bias. The bias estimate is written to extra columns.", s.accelUncal, a) { v -> watch { it.accelUncal = v } }
        toggle(cal, "Uncalibrated gyroscope", "Android does not remove the drift. The drift estimate is written to extra columns.", s.gyroUncal, a) { v -> watch { it.gyroUncal = v } }

        val ori = card(page, "Orientation type", a)
        val types = listOf("game", "rotation")
        seg(ori, listOf("Game · no compass", "Rotation · compass"), types.indexOf(s.orientationType).coerceAtLeast(0), a) { i -> watch { it.orientationType = types[i] } }
        help(ori, "Game uses the accelerometer and gyroscope only, so the heading does not jump near steel. Rotation adds the compass and gives the heading from north.")

        val chart = card(page, "Chart shows", a)
        val charts = listOf("accel", "gyro", "orientation")
        seg(chart, listOf("Accel", "Gyro", "Orientation"), charts.indexOf(s.chart).coerceAtLeast(0), a) { i -> watch { it.chart = charts[i] } }
        help(chart, WatchHelp.CHART)

        val info = card(page, "This watch's sensors", a)
        watchInfo = kit.text(11.5f, Pal.TEXT2, Faces.MONO).apply {
            this.text = watchInfoText()
            setPadding(0, kit.px(10), 0, 0); setLineSpacing(kit.pxf(3), 1f); setTextIsSelectable(true)
        }
        info.addView(watchInfo)
    }

    /** What the watch's sensor card says now. Each call also asks the watch for its status ([triple.recorder.watch.WatchEngine.sensorInfo]). */
    private fun watchInfoText(): String =
        (try { Hub.watch.sensorInfo() } catch (e: Exception) { "The sensors could not be listed: ${e.message}" })
            .ifBlank { "The sensors are listed here once the watch app has responded." }

    /**
     * While the Watch tab shows. The sensor card asks the watch again every 2 s and shows what is known then. Without
     * this it kept the text from when Settings was built, often "the app does not answer" from before the first answer
     * came, and nothing polls the watch while the main screen is paused. The kept-recordings row follows its count and
     * its fetch twice a second.
     */
    private fun refreshWatch() {
        if (shownTab != SettingsTabs.WATCH) return
        val now = SystemClock.elapsedRealtime()
        if (lastWatchAskMs == 0L || now - lastWatchAskMs >= WATCH_REFRESH_MS) {
            lastWatchAskMs = now
            watchInfo?.let { setIfChanged(it, watchInfoText()) }
        }
        showKept()
    }

    /** The kept-recordings row: the count, and the fetch's progress or its summary (kept by the Hub). */
    private fun showKept() {
        val n = try { Hub.watch.keptOnWatch().size } catch (_: Exception) { 0 }
        keptCount?.let { setIfChanged(it, WatchHelp.keptCount(n)) }
        val busy = Hub.fetchingKept
        keptRow?.let { kit.dim(it, !busy && Hub.phase == Hub.Phase.IDLE && !StartCountdown.running) }
        keptLine?.let { v ->
            val t = Hub.keptText?.let { if (busy) "Fetching: $it" else it }
            if (t == null) v.visibility = View.GONE
            else { setIfChanged(v, t); v.visibility = View.VISIBLE }
        }
    }

    /** Sets a text only when it changed: a selectable text loses the user's selection on every set. */
    private fun setIfChanged(v: TextView, t: String) { if (v.text.toString() != t) v.text = t }
}
