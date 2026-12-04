package triple.recorder

import android.app.Activity
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/** What the sound demo plays: when, which sound, and the big caption. Pure, so it is tested on the PC. */
object SoundDemo {
    enum class Mood { IDLE, PLAIN, WAIT, GO, STOP }

    /** At [atMs] from the tap: show [caption], play [cue] (or the alert when [alert]). */
    data class Step(val atMs: Long, val caption: String, val mood: Mood, val cue: Cue? = null, val alert: Boolean = false)

    /** One sound on its own: a big plain label and one short line of meaning. */
    data class Item(val title: String, val meaning: String, val cue: Cue?, val alert: Boolean = false)

    const val IDLE = "Tap a sound to hear it"

    /** A start as in a record with a 10 s countdown and the full setup (the devices take about 4 s to start). */
    val START: List<Step> = (0 until 10).map { Step(it * 1000L, "countdown ${10 - it}", Mood.PLAIN, Cue.TICK) } + listOf(
        Step(10_000, "devices starting: NOT GO", Mood.WAIT, Cue.COUNT_END),
        Step(11_000, "wait", Mood.WAIT),
        Step(14_000, "GO", Mood.GO, Cue.GO),
        Step(17_000, IDLE, Mood.IDLE))

    val END: List<Step> = listOf(Step(0, "stopped", Mood.STOP, Cue.STOP), Step(2_500, IDLE, Mood.IDLE))

    val ITEMS: List<Item> = listOf(
        Item("Countdown second", "A short beep and a light tick, once each second.", Cue.TICK),
        Item("End of countdown: NOT GO yet", "Dee-doo and a strong click. The devices are starting.", Cue.COUNT_END),
        Item("GO: every device records", "One long beep. Start the trial now.", Cue.GO),
        Item("Stop: the recording ended", "Two beeps.", Cue.STOP),
        Item("Alert: a device needs attention", "Two chirps and two buzzes.", null, alert = true))

    /** One sound as a sequence: its own caption while it plays. */
    fun single(item: Item): List<Step> = listOf(
        Step(0, item.title, when (item.cue) { Cue.GO -> Mood.GO; Cue.COUNT_END -> Mood.WAIT; Cue.STOP -> Mood.STOP; else -> Mood.PLAIN },
            item.cue, item.alert),
        Step(2_500, IDLE, Mood.IDLE))

    /** Every text this screen shows, for the plain-text test. */
    fun texts(): List<String> = (START + END).map { it.caption } + ITEMS.flatMap { listOf(it.title, it.meaning) }
}

/**
 * Settings > Start > Hear the sounds: the start and stop sounds and the alert, each with its own vibration,
 * exactly as in a record (same calls, same stream, same volume), and a whole start or end played in time.
 * Nothing records and no device is touched. The volume keys set the notification volume here.
 */
class SoundsActivity : Activity() {
    private lateinit var kit: Kit
    private lateinit var snack: Snack
    private lateinit var caption: TextView
    private lateinit var status: LinearLayout
    private var appliedDark = true
    private val ui = Handler(Looper.getMainLooper())
    /** Marks the planned steps of the sequence playing. */
    private val steps = Any()
    private var wake: PowerManager.WakeLock? = null
    private var resumed = false
    /** The demo has played something: only then may leaving the screen silence the cue player. */
    private var played = false
    /** What the status card shows now. */
    private var shownStatus = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        appliedDark = Themes.apply(this)
        super.onCreate(savedInstanceState)
        volumeControlStream = AudioManager.STREAM_NOTIFICATION
        kit = Kit(this)
        val px = { v: Number -> kit.px(v) }
        val root = FrameLayout(this).apply { setBackgroundColor(Pal.BG) }
        val col = kit.column().apply { setPadding(px(16), px(10), px(16), 0) }
        root.addView(col, FrameLayout.LayoutParams(kit.match, kit.match))

        val header = kit.row()
        header.addView(IconButton(this, kit, Glyph.Kind.BACK, "Back", 42).apply { setOnClickListener { finish() } }, kit.lp(px(42), px(42)))
        header.addView(kit.title("Hear the sounds", 22f).apply { setPadding(px(14), 0, 0, 0) }, kit.lp(0, kit.wrap, 1f))
        col.addView(header)

        //the big caption stays in view while the page scrolls to each sound
        caption = kit.text(18f, Pal.MUTED, Faces.TITLE).apply {
            text = SoundDemo.IDLE; gravity = Gravity.CENTER; minHeight = px(84)
            background = kit.rounded(Pal.SURFACE, 20, Pal.OUTLINE, 1)
            setPadding(px(12), px(8), px(12), px(8))
        }
        col.addView(caption, kit.lp(kit.match, kit.wrap).apply { topMargin = px(12) })

        val page = kit.column().apply { setPadding(0, px(12), 0, px(28)) }
        col.addView(ScrollView(this).apply { addView(page); isVerticalScrollBarEnabled = false }, kit.lp(kit.match, 0, 1f))

        page.addView(kit.text(14f, Pal.TEXT2).apply {
            text = "This screen plays the same sounds and vibrations as in a record. Nothing is recorded and no device is accessed. " +
                "The volume keys set the notification volume here. Put the phone in a pocket to check that they are audible."
            setLineSpacing(kit.pxf(2), 1f); setPadding(0, 0, 0, px(12))
        })

        status = kit.card(14)
        page.addView(status)

        //the two whole sequences
        val stage = kit.card(16)
        stage.addView(kit.pill("Play a start, as in a record", Pal.MINT, filled = true) { run(SoundDemo.START) },
            kit.lp(kit.match, kit.wrap))
        stage.addView(kit.text(12.5f, Pal.MUTED).apply {
            text = "It plays 10 countdown beeps, the dee-doo, about 4 s of silence and then the long GO beep."
            gravity = Gravity.CENTER; setPadding(0, px(6), 0, 0)
        })
        stage.addView(kit.pill("Play the end", Pal.TEXT) { run(SoundDemo.END) },
            kit.lp(kit.match, kit.wrap).apply { topMargin = px(12) })
        page.addView(stage)

        page.addView(kit.label("Each sound", Pal.TEXT2, 12f).apply { setPadding(px(4), px(8), 0, px(10)) })
        for (item in SoundDemo.ITEMS) page.addView(itemCard(item))

        snack = Snack(kit, root, 20)
        setContentView(root)
        Themes.bars(this)
    }

    private fun itemCard(item: SoundDemo.Item): View {
        val px = { v: Number -> kit.px(v) }
        val card = kit.row().apply {
            setPadding(px(16), px(14), px(12), px(14))
            background = kit.pressable(kit.rounded(Pal.SURFACE, 20, Pal.OUTLINE, 1), 20)
            isClickable = true; isFocusable = true
            contentDescription = item.title
            setOnClickListener { run(SoundDemo.single(item)) }
        }
        val text = kit.column()
        text.addView(kit.text(17f, colorOf(item), Faces.TITLE).apply { this.text = item.title })
        text.addView(kit.text(14f, Pal.TEXT2).apply {
            this.text = item.meaning; setPadding(0, px(5), px(8), 0); setLineSpacing(kit.pxf(1.5f), 1f)
        })
        card.addView(text, kit.lp(0, kit.wrap, 1f))
        card.addView(kit.pill("Play", colorOf(item)) { run(SoundDemo.single(item)) })
        return card.also { it.layoutParams = kit.lp(kit.match, kit.wrap).apply { bottomMargin = px(12) } }
    }

    private fun colorOf(item: SoundDemo.Item): Int = when {
        item.alert -> Pal.AMBER
        item.cue == Cue.GO -> Pal.MINT
        item.cue == Cue.COUNT_END -> Pal.AMBER
        item.cue == Cue.STOP -> Pal.RED
        else -> Pal.TEXT
    }

    private fun colorOf(m: SoundDemo.Mood): Int = when (m) {
        SoundDemo.Mood.IDLE -> Pal.MUTED
        SoundDemo.Mood.PLAIN -> Pal.TEXT
        SoundDemo.Mood.WAIT -> Pal.AMBER
        SoundDemo.Mood.GO -> Pal.MINT
        SoundDemo.Mood.STOP -> Pal.RED
    }

    /** Play [list] in time from now, after silencing whatever the demo still plays. */
    private fun run(list: List<SoundDemo.Step>) {
        if (recording()) {
            snack.show("A recording is running. The demo can play after it ends.", Pal.AMBER)
            return
        }
        cancel()
        played = true
        val t0 = SystemClock.uptimeMillis()
        val endMs = list.maxOf { it.atMs }
        holdAwake(endMs + 3000)
        for (s in list) ui.postAtTime({ step(s, s.atMs == endMs) }, steps, t0 + s.atMs)
    }

    private fun step(s: SoundDemo.Step, last: Boolean) {
        //a recording started meanwhile: its own cues only
        if (recording()) { ui.removeCallbacksAndMessages(steps); letSleep(); show(SoundDemo.IDLE, SoundDemo.Mood.IDLE); return }
        show(s.caption, s.mood)
        if (s.alert) AlertCue.play(this)
        s.cue?.let { CuePlayer.play(it); it.buzz.play(this) }
        if (last) letSleep()
    }

    private fun recording(): Boolean = Hub.phase != Hub.Phase.IDLE || StartCountdown.running

    private fun show(text: String, mood: SoundDemo.Mood) {
        caption.text = text
        caption.setTextColor(colorOf(mood))
        caption.textSize = if (mood == SoundDemo.Mood.IDLE) 18f else if (text.length > 12) 28f else 44f
    }

    private fun cancel() {
        ui.removeCallbacksAndMessages(steps)
        CuePlayer.stop()
        letSleep()
        show(SoundDemo.IDLE, SoundDemo.Mood.IDLE)
    }

    /** The screen stays on, and the processor awake, while a sequence plays (also when the phone goes in a pocket). */
    private fun holdAwake(ms: Long) {
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        try {
            val w = wake ?: getSystemService(PowerManager::class.java)
                ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "QuadrupleRecorder:sounds")?.apply { setReferenceCounted(false) }
            wake = w
            w?.acquire(ms)
        } catch (_: Exception) {}
    }

    private fun letSleep() {
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        try { wake?.let { if (it.isHeld) it.release() } } catch (_: Exception) {}
    }

    //------------------------------------------------------------------ can the cues be heard
    private val checkRun = object : Runnable {
        override fun run() {
            showStatus()
            if (resumed) ui.postDelayed(this, 1000)
        }
    }

    private fun showStatus() {
        val px = { v: Number -> kit.px(v) }
        val problems = SoundCheck.problemsNow(this)
        val s = try { AppSettings.load(this) } catch (_: Exception) { null }
        //drawn again only when something changed (the volume keys, a mode, a setting)
        val key = "${SoundCheck.volumeText(this)}|$problems|${s?.cues}|${s?.alerts}"
        if (key == shownStatus) return
        shownStatus = key
        status.removeAllViews()
        val head = kit.row()
        head.addView(Glyph(this, kit, if (problems.isEmpty()) Glyph.Kind.CHECK else Glyph.Kind.WARN,
            if (problems.isEmpty()) Pal.MINT else Pal.RED), kit.lp(px(22), px(22)).apply { marginEnd = px(10) })
        head.addView(kit.text(15f, Pal.TEXT, Faces.TITLE).apply { text = SoundCheck.volumeText(this@SoundsActivity) }, kit.lp(0, kit.wrap, 1f))
        status.addView(head)
        val lines = ArrayList<Pair<String, Int>>()
        if (problems.isEmpty()) lines.add("The phone settings allow the cues to be heard. Increase the volume for use in a pocket." to Pal.TEXT2)
        else problems.forEach { lines.add(it to Pal.RED) }
        if (s != null && !s.cues) lines.add("Start and stop beeps is off in Settings. In a record the countdown only vibrates, and GO and Stop are silent." to Pal.AMBER)
        if (s != null && !s.alerts) lines.add("Beep and vibrate is off in Settings. A real alert is only shown on the screen." to Pal.AMBER)
        for ((t, c) in lines) status.addView(kit.text(14f, c).apply {
            text = t; setPadding(0, px(8), 0, 0); setLineSpacing(kit.pxf(1.5f), 1f)
        })
    }

    override fun onResume() {
        super.onResume()
        if (Themes.wantDark(this) != appliedDark) { recreate(); return }
        resumed = true
        ui.removeCallbacks(checkRun)
        checkRun.run()
    }

    override fun onPause() {
        //a sequence continues (the phone may be going into a pocket). Only the status checks stop
        resumed = false
        ui.removeCallbacks(checkRun)
        super.onPause()
    }

    override fun onDestroy() {
        ui.removeCallbacksAndMessages(null)
        //never cut a real cue: only the demo's own sounds, and only between recordings
        if (played && !recording()) CuePlayer.stop()
        letSleep()
        super.onDestroy()
    }
}
