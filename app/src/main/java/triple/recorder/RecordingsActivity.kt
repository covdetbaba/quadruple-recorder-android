package triple.recorder

import android.app.Activity
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * The recordings made with this app (History), newest first: name, date, duration, each device's verdict,
 * marks and synchronized rows. Each can be shared again as one ZIP or as its files, or forgotten (the entry
 * leaves the list, and the files stay in Documents).
 */
class RecordingsActivity : Activity(), HubListener {
    companion object {
        /**
         * A recording whose copy to Documents failed at saving. Hub.init copies such a leftover out between recordings:
         * at app start, and when MainActivity or RecordingsActivity is created or resumed or SettingsActivity is created
         * (retryLeftovers, at most every 20 s). AboutActivity and SoundsActivity do not call Hub.init.
         */
        const val NOT_IN_DOCUMENTS = "Not in Documents: the copy failed at saving (see the log). The files are kept inside the app " +
            "and are copied to Documents under the recording's name plus _recovered between recordings, when the main " +
            "screen or Recordings returns to the foreground or Settings is opened (at most one attempt every 20 s), or when the app " +
            "next starts."
    }

    private lateinit var kit: Kit
    private lateinit var snack: Snack
    private lateinit var list: LinearLayout
    private lateinit var countText: TextView
    private var appliedDark = true
    private val day = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
    private val ui = Handler(Looper.getMainLooper())
    @Volatile private var resumed = false
    private val reloadPosted = AtomicBoolean(false)
    /** What the list shows now (see [signature]). */
    private var shownSignature = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        appliedDark = Themes.apply(this)
        super.onCreate(savedInstanceState)
        Hub.init(this)
        kit = Kit(this)
        val px = { v: Number -> kit.px(v) }
        val root = FrameLayout(this).apply { setBackgroundColor(Pal.BG) }
        val col = kit.column().apply { setPadding(px(16), px(10), px(16), 0) }
        root.addView(col, FrameLayout.LayoutParams(kit.match, kit.match))

        val header = kit.row()
        header.addView(IconButton(this, kit, Glyph.Kind.BACK, "Back", 42).apply { setOnClickListener { finish() } }, kit.lp(px(42), px(42)))
        header.addView(kit.title("Recordings", 22f).apply { setPadding(px(14), 0, 0, 0) }, kit.lp(0, kit.wrap, 1f))
        countText = kit.text(12.5f, Pal.MUTED, Faces.TITLE)
        header.addView(countText)
        col.addView(header)
        col.addView(kit.help("Recordings are listed newest first. Share a recording again as one ZIP (with its folders) or as its files. " +
            "Forget removes it from this list only: the files stay in Documents.").apply { setPadding(px(2), px(10), px(2), 0) })

        list = kit.column().apply { setPadding(0, px(12), 0, px(28)) }
        col.addView(ScrollView(this).apply { addView(list); isVerticalScrollBarEnabled = false }, kit.lp(kit.match, 0, 1f))
        snack = Snack(kit, root, 20)
        setContentView(root)
        Themes.bars(this)
    }

    override fun onResume() {
        super.onResume()
        if (Themes.wantDark(this) != appliedDark) { recreate(); return }
        resumed = true
        Hub.listener = this
        Hub.init(this)          //between recordings: try again to copy a recording whose copy to Documents failed
        load()
        //a ZIP still being packed, or finished while this screen was away (rebuilt, screen off)
        Share.attach(this, kit) { t, c -> say(t, c) }
    }

    override fun onPause() {
        resumed = false
        Share.detach(this)
        if (Hub.listener === this) Hub.listener = null
        super.onPause()
    }

    override fun onDestroy() {
        ui.removeCallbacksAndMessages(null)
        if (Hub.listener === this) Hub.listener = null
        super.onDestroy()
    }

    //a recording saved, or a leftover one copied to Documents (recovered), while this screen is open shows at once
    override fun changed() {
        //the Hub says this often (device states): the list is looked at once a second at most, rebuilt only when it changed
        if (Hub.phase != Hub.Phase.IDLE || !reloadPosted.compareAndSet(false, true)) return
        ui.postDelayed({ reloadPosted.set(false); if (resumed) load() }, 1000)
    }
    override fun logLine(line: String, warn: Boolean) {}
    override fun saved(session: String, reports: List<EngineReport>, files: List<Uri>, ok: Boolean) { runOnUiThread { load() } }

    private fun say(text: String, color: Int) = snack.show(text, color)

    /** The list is read off the main thread. */
    private fun load() {
        val app = applicationContext
        thread(name = "history") {
            val all = try { History.list(app) } catch (_: Exception) { emptyList() }
            runOnUiThread { if (!isDestroyed) show(all) }
        }
    }

    /** What the list shows of each entry: the list is built again only when this changes. */
    private fun signature(entries: List<History.Entry>): String = entries.joinToString("\n") { e ->
        listOf(e.name, e.folder, e.wallMs, e.durationS, e.uris.size, e.uris.firstOrNull() ?: "", e.savedToDocuments, e.syncRows, e.marks,
            e.syncNote, e.verdicts.joinToString(), e.summaries.size).joinToString("|")
    }

    private fun show(entries: List<History.Entry>) {
        val sig = signature(entries)
        if (sig == shownSignature && list.childCount > 0) return
        shownSignature = sig
        list.removeAllViews()
        countText.text = if (entries.isEmpty()) "" else Fmt.count(entries.size, "recording")
        if (entries.isEmpty()) { list.addView(emptyState(), kit.lp(kit.match, kit.wrap)); return }
        for (e in entries) list.addView(entryCard(e))
        if (entries.size >= History.MAX) list.addView(kit.help("The newest ${History.MAX} recordings are listed. Older ones have been removed from the list, but their files remain."))
    }

    private fun emptyState(): View = kit.column().apply {
        gravity = Gravity.CENTER_HORIZONTAL
        setPadding(kit.px(24), kit.px(64), kit.px(24), kit.px(24))
        addView(Glyph(this@RecordingsActivity, kit, Glyph.Kind.LIST, Pal.MUTED), kit.lp(kit.px(52), kit.px(52)))
        addView(kit.title("No recordings yet", 17f).apply { gravity = Gravity.CENTER; setPadding(0, kit.px(16), 0, 0) })
        addView(kit.text(13.5f, Pal.MUTED).apply {
            text = "Each recording is shown here once it is saved. From here it can be shared again as one ZIP or as its files."
            gravity = Gravity.CENTER; setPadding(0, kit.px(8), 0, 0); setLineSpacing(kit.pxf(2), 1f)
        })
    }

    private fun verdict(ok: Boolean?): Pair<String, Int> = when (ok) {
        true -> "✓ lossless" to Pal.MINT
        false -> "⚠ samples lost" to Pal.AMBER
        null -> "not checked" to Pal.MUTED
    }

    private fun accentOf(label: String): Int = Kind.values().firstOrNull { it.label == label }?.let { Pal.accent(it) } ?: Pal.TEXT2

    private fun dateOf(e: History.Entry): String =
        if (e.wallMs > 0) day.format(Date(e.wallMs)) else Fmt.sessionTitle(e.name).second ?: ""

    private fun entryCard(e: History.Entry): View {
        val (title, _) = Fmt.sessionTitle(e.name)
        val card = kit.card(14)
        card.background = kit.pressable(card.background, 20)
        card.isClickable = true
        card.isFocusable = true
        card.contentDescription = "$title, ${dateOf(e)}. Tap for details."
        card.setOnClickListener { details(e) }

        val head = kit.row()
        head.addView(kit.title(title, 15.5f).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.MIDDLE }, kit.lp(0, kit.wrap, 1f))
        val (overall, oc) = verdict(e.lossless)
        head.addView(kit.chip(overall, oc).apply { setPadding(kit.px(8), kit.px(4), kit.px(8), kit.px(4)) },
            kit.lp(kit.wrap, kit.wrap).apply { marginStart = kit.px(8) })
        card.addView(head)

        val meta = listOf(dateOf(e), Fmt.duration(e.durationS), Fmt.count(e.uris.size, "file")).filter { it.isNotEmpty() }
        card.addView(kit.text(12.5f, Pal.TEXT2).apply { text = meta.joinToString("  ·  "); setPadding(0, kit.px(6), 0, 0) })
        card.addView(kit.text(11f, Pal.MUTED, Faces.MONO).apply {
            text = "Documents/${e.folder}/${e.name}"; maxLines = 1; ellipsize = TextUtils.TruncateAt.START; setPadding(0, kit.px(4), 0, 0)
        })

        //each device's verdict, in its colour
        if (e.verdicts.isNotEmpty()) {
            val row = kit.row()
            for ((i, v) in e.verdicts.withIndex()) {
                val (label, ok) = v
                val sign = when (ok) { true -> " ✓"; false -> " ⚠ lost"; null -> "" }
                val c = if (ok == false) Pal.AMBER else accentOf(label)
                row.addView(kit.chip(label + sign, c).apply {
                    setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 11f)
                    contentDescription = "$label: " + verdict(ok).first.removePrefix("✓ ").removePrefix("⚠ ")
                }, kit.lp(kit.wrap, kit.wrap).apply { if (i > 0) marginStart = kit.px(6) })
            }
            card.addView(HorizontalScrollView(this).apply {
                isHorizontalScrollBarEnabled = false; addView(row); setPadding(0, kit.px(10), 0, 0)
            })
        }

        val extra = listOfNotNull(
            if (e.syncRows > 0) "synced: ${e.syncRows} rows from t = 0" else null,
            if (e.marks > 0) Fmt.count(e.marks, "mark") else null)
        if (extra.isNotEmpty()) card.addView(kit.text(12f, Pal.TEXT2).apply { text = extra.joinToString("  ·  "); setPadding(0, kit.px(8), 0, 0) })
        //why the synchronized files were not written, or the problems found while they were
        val syncNote = Fmt.syncNote(e.syncNote)
        if (syncNote.isNotEmpty()) card.addView(kit.text(12f, Pal.AMBER).apply {
            text = syncNote; maxLines = 3; ellipsize = TextUtils.TruncateAt.END; setPadding(0, kit.px(6), 0, 0); setLineSpacing(kit.pxf(1.5f), 1f)
        })

        val canShare = e.uris.isNotEmpty()
        if (!canShare) card.addView(kit.text(12f, Pal.AMBER).apply {
            text = if (!e.savedToDocuments) NOT_IN_DOCUMENTS else "No files were listed for this recording."
            setPadding(0, kit.px(8), 0, 0); setLineSpacing(kit.pxf(1.5f), 1f)
        })

        val actions = kit.row().apply { setPadding(0, kit.px(12), 0, 0) }
        val uris = e.uris.mapNotNull { try { Uri.parse(it) } catch (_: Exception) { null } }
        val why = "This recording has no files in Documents to share."
        val zip = kit.pill("Share ZIP", Pal.MINT, filled = true) {
            if (canShare) Share.zip(this, kit, e.name, e.folder, uris) { t, c -> say(t, c) } else say(why, Pal.AMBER)
        }.apply { contentDescription = "Share $title as one ZIP" }
        val files = kit.pill("Files", Pal.TEXT) {
            if (canShare) Share.files(this, e.name, uris) { t, c -> say(t, c) } else say(why, Pal.AMBER)
        }.apply { contentDescription = "Share the files of $title" }
        val forget = kit.pill("Forget", Pal.TEXT2) { forget(e) }.apply { contentDescription = "Forget $title (the files stay)" }
        kit.dim(zip, canShare); kit.dim(files, canShare)
        actions.addView(kit.weighted(zip, 8, 1.3f))
        actions.addView(kit.weighted(files, 8))
        actions.addView(kit.weighted(forget, 0))
        card.addView(actions)
        return card
    }

    private fun details(e: History.Entry) {
        val box = kit.column()
        box.addView(kit.text(12f, Pal.MUTED, Faces.MONO).apply { text = "Documents/${e.folder}/${e.name}"; setTextIsSelectable(true) })
        box.addView(kit.text(13f, Pal.TEXT2).apply {
            text = listOf(dateOf(e), Fmt.duration(e.durationS), Fmt.count(e.uris.size, "file")).filter { it.isNotEmpty() }.joinToString("  ·  ")
            setPadding(0, kit.px(8), 0, 0)
        })
        val summaries = e.summaries.toMap()
        val labels = (e.verdicts.map { it.first } + e.summaries.map { it.first }).distinct()
        for (label in labels) {
            val ok = e.verdicts.firstOrNull { it.first == label }?.second
            val (b, c) = verdict(ok)
            val row = kit.row().apply { setPadding(0, kit.px(14), 0, 0) }
            row.addView(kit.text(14f, accentOf(label), Faces.TITLE).apply { text = label }, kit.lp(0, kit.wrap, 1f))
            row.addView(kit.chip(b, c))
            box.addView(row)
            summaries[label]?.takeIf { it.isNotBlank() }?.let { s ->
                box.addView(kit.text(13f, Pal.TEXT2).apply { text = s; setPadding(0, kit.px(6), 0, 0); setLineSpacing(kit.pxf(2), 1f) })
            }
        }
        val syncNote = Fmt.syncNote(e.syncNote)
        box.addView(kit.text(13f, Pal.TEXT2).apply {
            text = (if (e.syncRows > 0) "Synchronized files: ${e.syncRows} rows from t = 0 (synced/)."
                    else if (syncNote.isNotEmpty()) "No synchronized files." else "No synchronized files (switched off in Settings).") +
                (if (e.marks > 0) "\n${Fmt.count(e.marks, "mark")} (raw/markers.csv)." else "")
            setPadding(0, kit.px(14), 0, 0); setLineSpacing(kit.pxf(2), 1f)
        })
        if (syncNote.isNotEmpty()) box.addView(kit.text(13f, Pal.AMBER).apply {
            text = syncNote; setPadding(0, kit.px(6), 0, 0); setLineSpacing(kit.pxf(2), 1f)
        })
        if (e.uris.isEmpty() && !e.savedToDocuments) box.addView(kit.text(13f, Pal.AMBER).apply {
            text = NOT_IN_DOCUMENTS; setPadding(0, kit.px(10), 0, 0); setLineSpacing(kit.pxf(2), 1f)
        })
        box.addView(kit.text(12f, Pal.MUTED).apply {
            text = "session.txt in the folder has the details of every device and the clock."
            setPadding(0, kit.px(14), 0, 0)
        })
        kit.dialog(Fmt.sessionTitle(e.name).first, box).setPositiveButton("OK", null).show()
    }

    private fun forget(e: History.Entry) {
        val app = applicationContext
        kit.builder().setTitle("Forget this recording?")
            .setMessage("${e.name} is removed from this list. Its files stay in Documents/${e.folder}/${e.name}.")
            .setPositiveButton("Forget") { _, _ ->
                thread(name = "history") {
                    try { History.remove(app, e.name) } catch (_: Exception) {}
                    runOnUiThread {
                        if (isDestroyed) return@runOnUiThread
                        load()
                        say("Removed from the list. The files stay in Documents.", Pal.TEXT2)
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
}
