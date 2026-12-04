package triple.recorder

import java.util.Locale

/** Labels of the Mark button (hammer taps, the start and end of a walk). Pure, tested on the PC. */
object MarkLabels {
    const val DEFAULT = "mark"
    val PRESETS = listOf("mark", "tap", "walk start", "walk end")

    /** The words in the label list. */
    fun describe(label: String): String = when (label) {
        "mark" -> "mark (plain)"
        "tap" -> "tap (hammer tap)"
        else -> label
    }

    /** A typed label made safe for markers.csv: one line, no commas, semicolons or quotes, at most 32 characters. Empty = "mark". */
    fun clean(s: String?): String =
        (s ?: "").replace(Regex("[\\r\\n\\t,;\"]+"), " ").replace(Regex("\\s+"), " ").trim().take(32).trim().ifEmpty { DEFAULT }
}

/**
 * What a kind's card on the main screen says when it lists no device, and what a tap on that line does. The Yost
 * sensors and the ring are found by the app's own Bluetooth scan, which needs the Nearby devices permission. The
 * watch is found through Google Play services and the watch app: its link needs Bluetooth on, but no app
 * permission and no Scan. Pure.
 */
object EmptyPanel {
    /** WATCH_TAB: open Settings on the Watch tab, which says how to start the watch app. */
    enum class Tap { NONE, PERMISSION, BLUETOOTH_ON, SCAN, WATCH_TAB }

    fun of(kind: Kind, btGranted: Boolean, btOn: Boolean, scanning: Boolean): Pair<String, Tap> = when {
        kind == Kind.PHONE -> "phone sensors not listed yet" to Tap.NONE
        kind != Kind.WATCH && !btGranted -> "Bluetooth permission is off · tap to allow" to Tap.PERMISSION
        !btOn -> "Bluetooth is off · tap to switch it on" to Tap.BLUETOOTH_ON
        kind == Kind.WATCH -> WatchHelp.NONE_FOUND to Tap.WATCH_TAB
        scanning -> "searching" to Tap.NONE
        else -> "none found · Scan" to Tap.SCAN
    }
}

/** The texts that tell how the Galaxy Watch takes part: on the main screen, in the log and in Settings. Pure. */
object WatchHelp {
    /**
     * The watch card's line when no watch is listed. That happens only when Google Play services knows no connected
     * watch (or does not answer): a connected watch gets a chip even with the watch app closed or missing, so opening
     * the watch app cannot help here. The tap opens the Watch tab, which says more.
     */
    const val NONE_FOUND = "no watch connected · check the pairing in Galaxy Wearable"
    /**
     * Record with no device taking part. The watch part points at the watch card: it says what the watch needs (off in
     * Settings, left out, not connected, app not installed). Opening the watch app never helps here, because a
     * connected watch with the app installed takes part even while the app is closed.
     */
    const val NOTHING_TO_RECORD = "No device to record. Press Scan, then Connect, or switch the phone sensors on in " +
        "Settings. The watch card on the main screen shows what the watch requires."
    /** The watch card's tap could not switch Bluetooth on (no Nearby devices permission, which the watch does not need). */
    const val BLUETOOTH_BY_HAND = "Switch Bluetooth on in the quick settings. The phone then finds the watch automatically, without Scan."
    /** A log line when the app starts with the watch switched on. */
    const val START_LINE = "Galaxy Watch: open Quadruple Recorder on the watch before Record. The phone finds the watch without Scan."
    /** Added when Scan has nothing to look for. */
    const val NO_SCAN = "The watch needs no Scan: the phone finds it through the watch app."
    /** Settings > General, the watch's switch. */
    const val TOGGLE = "Accelerometer, gyroscope and orientation of the watch, recorded by the watch app Quadruple Recorder."
    /** Settings > Watch, the first card: what the user does and what the files are. */
    val SETTINGS = listOf(
        "Install Quadruple Recorder on the watch and open it before Record. The phone reaches the watch app through " +
            "Google Play services. This needs Bluetooth on, but no app permission and no Scan.",
        "The watch records into its own memory. After Stop the phone fetches the file and verifies its length and " +
            "its cyclic redundancy check (CRC-32). A weak Bluetooth link therefore loses no samples.",
        "Files: raw/watch/accel.csv, gyro.csv and orientation.csv, with the same columns as the phone's files. The " +
            "watch accelerometer goes into synced/all_accel.csv, and every watch column goes into synced/all_data.csv.",
    )
    /** Settings > Watch, under the rate. */
    const val RATE = "This rate in Hz is requested from Android on the watch for each sensor. A sensor whose maximum rate " +
        "is lower runs at its maximum rate. Every sample keeps its own time, mapped onto the phone's clock."
    /**
     * Settings > Watch, under the chart choice. The watch sends live points only of the stream fixed in its start
     * message, so a change made during a recording shows from the next one (the phone and Yost charts change at once).
     */
    const val CHART = "The chart shows a thinned stream that the watch sends live. The file holds every sample. " +
        "During a recording the watch chart keeps the stream chosen at Record."
    /** The banner of Settings while a recording runs or saves. */
    const val SETTINGS_BANNER = "A recording is running: changes apply to the next one (chart settings apply now, " +
        "except Watch > Chart shows)."
    /** Settings > Watch, the card of the recordings kept on the watch. */
    const val KEPT = "The watch keeps a recording until the phone has fetched it completely and confirmed it. The watch " +
        "keeps at most its 20 newest recordings. A recording remains on the watch when the fetch after Stop failed or " +
        "when the phone app was closed during the recording."
    /** The row that fetches them. */
    const val KEPT_ROW = "Fetch recordings kept on the watch"
    /** A tap on that row while a recording runs or saves, or while the start countdown runs. */
    const val KEPT_NOT_NOW = "Kept recordings cannot be fetched while a recording runs or is being saved. Fetch them between recordings."
    /** Record while that fetch runs. */
    const val KEPT_BUSY = "The recordings kept on the watch are being fetched. Press Record when the fetch has finished."

    /** The count line of that row: "3 recordings are kept on the watch." */
    fun keptCount(n: Int): String = when {
        n <= 0 -> "No recording is known to be kept on the watch."
        n == 1 -> "1 recording is kept on the watch."
        else -> "$n recordings are kept on the watch."
    }
}

/** The tabs of Settings, in their order on the screen. The main screen opens one by its number. Pure. */
object SettingsTabs {
    const val GENERAL = 0
    const val YOST = 1
    const val RING = 2
    const val PHONE = 3
    const val WATCH = 4
    val NAMES = listOf("General", "Yost", "Ring", "Phone", "Watch")

    /** The tab of a device kind. */
    fun of(kind: Kind): Int = when (kind) { Kind.YOST -> YOST; Kind.RING -> RING; Kind.PHONE -> PHONE; Kind.WATCH -> WATCH }

    /** The tab to show: [asked] when it is a tab, otherwise the one shown last (-1 asks for that). */
    fun pick(asked: Int, last: Int): Int = if (asked in NAMES.indices) asked else last.coerceIn(NAMES.indices)

    /**
     * The tab to show when Settings is built. A rebuild (a theme change, the phone's dark mode, a restore after Android
     * closed the app) keeps the tab the screen showed ([saved]). The intent still asks for the tab it was opened on, so
     * reading it again would jump back there. A fresh open ([saved] null) shows [asked], or the last tab.
     */
    fun first(saved: Int?, asked: Int, last: Int): Int = if (saved != null && saved in NAMES.indices) saved else pick(asked, last)
}

/** When the touch lock comes on and goes off by itself. Pure. */
object TouchLockRule {
    /** Lock once per recording, when the setting is on: unlocking by hand is not undone by the next screen update. */
    fun autoLock(enabled: Boolean, recording: Boolean, session: String?, lastAutoLocked: String): Boolean =
        enabled && recording && !session.isNullOrEmpty() && session != lastAutoLocked

    /** The lock only lasts while a recording runs (saving and idle are never locked). */
    fun stays(locked: Boolean, recording: Boolean): Boolean = locked && recording
}

/**
 * Settings > Show over the lock screen while recording: from the start countdown until saving ends, the main
 * screen shows (and turns the screen on) without unlocking. Between recordings the lock screen protects it. Pure.
 */
object LockScreenRule {
    fun over(enabled: Boolean, idle: Boolean, counting: Boolean): Boolean = enabled && (!idle || counting)
}

/**
 * What the result card says about the last recording: taken when it was saved, kept until the next recording
 * really starts (a Record that fails to start must not change the card of the one before). Pure.
 */
class CardFacts(
    val session: String,
    val marks: Int,
    /** Rows of the synchronized files, null when none were written. */
    val syncRows: Int?,
    val syncHz: Double,
    val syncProblems: List<String>,
    /** Why the synchronized files were not written (null: written, or switched off). */
    val syncNote: String?,
) {
    /** The "Files" line of the card, or null when there is nothing to say. */
    fun filesLine(): String? {
        val words = listOfNotNull(Fmt.syncCard(syncRows, syncHz, syncProblems.size, syncNote), if (marks > 0) Fmt.count(marks, "mark") else null)
        return if (words.isEmpty()) null else words.joinToString(" · ")
    }

    /** Something about the synchronized files needs a look (shown amber). */
    val syncWarn: Boolean get() = syncProblems.isNotEmpty() || (syncRows == null && !syncNote.isNullOrBlank())

    companion object {
        /** The facts to show for [session]: the [kept] ones when they belong to it, else the [live] ones (taken now). */
        fun pick(session: String, kept: CardFacts?, live: () -> CardFacts): CardFacts =
            if (kept != null && kept.session == session) kept else live()

        /** Whether the facts must be taken now: the card's recording is saved and they were not taken for it yet. */
        fun needCapture(idle: Boolean, session: String, kept: CardFacts?): Boolean =
            idle && session.isNotEmpty() && kept?.session != session
    }
}

/**
 * The repository's LICENSE and THIRD_PARTY_NOTICES.md (copied into res/raw) as text for a phone screen: the
 * hard-wrapped lines joined into paragraphs, list items kept on their own lines, the notices table read as rows. Pure.
 */
object Notices {
    /** One row of the notices table: source, license, what it was used for. */
    class Source(val name: String, val license: String, val usedFor: String) {
        /** The name without its links, for a heading: see [Notices.title]. */
        val title: String get() = Notices.title(name)
    }

    private val LIST_ITEM = Regex("^\\s*([a-z]\\.|\\d+\\.|[-*•])\\s+.*")
    private val TABLE_RULE = Regex(":?-{2,}:?")
    /** A link in brackets, with the space before it, such as " (https://github.com/tahnok/colmi_r02_client)". */
    private val LINK = Regex("\\s*\\(https?://[^()\\s]*\\)")

    private fun inline(s: String) = s.replace("**", "").replace("`", "")

    /**
     * A source name with every link in brackets ([LINK]) taken out and the rest kept:
     * "colmi_r02_client (https://github.com/tahnok/colmi_r02_client), by Wesley Ellis, Copyright (c) 2024 Wesley Ellis"
     * becomes "colmi_r02_client, by Wesley Ellis, Copyright (c) 2024 Wesley Ellis".
     */
    fun title(name: String): String = name.replace(LINK, "").trim()

    /** Plain text: paragraphs joined, list items on their own lines (indented), blank lines kept between blocks. */
    fun unwrap(text: String): String {
        val out = ArrayList<String>()
        for (block in text.replace("\r\n", "\n").split(Regex("\n\\s*\n"))) {
            val lines = ArrayList<String>()
            for (raw in block.split('\n')) {
                if (raw.isBlank()) continue
                val t = raw.trim()
                val indentedItem = raw.startsWith(" ") && LIST_ITEM.matches(raw)
                if (lines.isEmpty() || indentedItem) lines.add(if (indentedItem) "  $t" else t)
                else lines[lines.size - 1] = lines.last() + " " + t
            }
            if (lines.isNotEmpty()) out.add(lines.joinToString("\n"))
        }
        return out.joinToString("\n\n")
    }

    /** The rows of the first table in a Markdown notices file (header and rule skipped). */
    fun sources(md: String): List<Source> {
        val rows = ArrayList<Source>()
        var inTable = false
        var header = true
        for (raw in md.replace("\r\n", "\n").split('\n')) {
            val t = raw.trim()
            if (!t.startsWith("|")) { if (inTable) break else continue }
            inTable = true
            val cells = t.trim('|').split('|').map { inline(it.trim()) }
            if (cells.all { TABLE_RULE.matches(it) }) continue
            if (header) { header = false; continue }
            rows.add(Source(cells.getOrElse(0) { "" }, cells.getOrElse(1) { "" }, cells.getOrElse(2) { "" }))
        }
        return rows
    }

    /** A Markdown notices file as plain text: headings as lines, each table row as "• source" with its license and use. */
    fun plain(md: String): String {
        val text = md.replace("\r\n", "\n")
        val out = StringBuilder()
        var header: List<String>? = null
        val para = StringBuilder()
        fun flush() { if (para.isNotEmpty()) { out.append(para).append("\n\n"); para.setLength(0) } }
        for (raw in text.split('\n')) {
            val t = raw.trim()
            when {
                t.startsWith("|") -> {
                    flush()
                    val cells = t.trim('|').split('|').map { inline(it.trim()) }
                    if (cells.all { TABLE_RULE.matches(it) }) continue
                    val h = header
                    if (h == null) { header = cells; continue }
                    out.append("• ").append(cells.getOrElse(0) { "" }).append('\n')
                    for (i in 1 until cells.size) out.append("   ").append(h.getOrElse(i) { "" }).append(": ").append(cells[i]).append('\n')
                    out.append('\n')
                }
                t.isEmpty() -> { header = null; flush() }
                t.startsWith("#") -> { header = null; flush(); out.append(inline(t.trimStart('#').trim())).append("\n\n") }
                else -> { header = null; if (para.isNotEmpty()) para.append(' '); para.append(inline(t)) }
            }
        }
        flush()
        return out.toString().replace(Regex("\n{3,}"), "\n\n").trim()
    }
}

/** Words and numbers on the screens. Pure. */
object Fmt {
    /** "0:45", "12:03", "1:02:03" (seconds rounded down, never negative). */
    fun duration(seconds: Double): String {
        val t = if (seconds.isFinite() && seconds > 0) seconds.toLong() else 0L
        return if (t >= 3600) String.format(Locale.US, "%d:%02d:%02d", t / 3600, t / 60 % 60, t % 60)
               else String.format(Locale.US, "%d:%02d", t / 60, t % 60)
    }

    /** 100.0 -> "100", 62.5 -> "62.5". */
    fun num(v: Double): String = if (v.isFinite() && v == Math.rint(v)) v.toLong().toString() else String.format(Locale.US, "%s", v)

    fun count(n: Int, one: String, many: String = one + "s"): String = "$n " + if (n == 1) one else many

    /** The line on the result card when the synchronized files were written. */
    fun syncLine(rows: Int, hz: Double): String = "synced: $rows rows from t = 0 · ${num(hz)} Hz"

    /**
     * The synchronized files on the result card: the rows when they were written (with how many problems were
     * found), or why they were not ("synced files: " + the note), or null (switched off).
     */
    fun syncCard(rows: Int?, hz: Double, problems: Int, note: String?): String? = when {
        rows != null -> syncLine(rows, hz) + (if (problems > 0) " · " + count(problems, "problem") else "")
        !note.isNullOrBlank() -> "synced files: " + note.trim()
        else -> null
    }

    /** The details' sentence for synchronized files that were not written: "Not written: <why>." */
    fun syncNotWritten(note: String?): String {
        val why = (note ?: "").trim().removePrefix("synced files:").trim().removePrefix("not written").trim()
            .removePrefix(":").trim().trimEnd('.', ' ')
        return if (why.isEmpty()) "Not written." else "Not written: $why."
    }

    /** A recording's note about its synchronized files for the Recordings screen ("" = nothing to say). */
    fun syncNote(note: String?): String {
        val t = note?.trim() ?: ""
        return if (t.isEmpty() || t.startsWith("synced", ignoreCase = true)) t else "synced files: $t"
    }

    private val STAMP = Regex("^(\\d{4}-\\d{2}-\\d{2})_(\\d{2})-(\\d{2})-(\\d{2})(?:_(.+))?$")

    /**
     * A session folder name split for a list: its test part as the title ("bridge1_walk_run03"), or the date
     * and time when it has none, and the date and time of the name ("2026-11-27 16:05:12", null if the name
     * does not start with one).
     */
    fun sessionTitle(name: String): Pair<String, String?> {
        val m = STAMP.matchEntire(name) ?: return name to null
        val (day, h, mi, s) = m.destructured
        val stamp = "$day $h:$mi:$s"
        val rest = m.groupValues[5]
        return (if (rest.isEmpty()) stamp else rest) to stamp
    }
}
