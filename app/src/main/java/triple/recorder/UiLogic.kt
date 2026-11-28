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

/** When the touch lock comes on and goes off by itself. Pure. */
object TouchLockRule {
    /** Lock once per recording, when the setting is on: unlocking by hand is not undone by the next screen update. */
    fun autoLock(enabled: Boolean, recording: Boolean, session: String?, lastAutoLocked: String): Boolean =
        enabled && recording && !session.isNullOrEmpty() && session != lastAutoLocked

    /** The lock only lasts while a recording runs (saving and idle are never locked). */
    fun stays(locked: Boolean, recording: Boolean): Boolean = locked && recording
}

/**
 * The repository's LICENSE and THIRD_PARTY_NOTICES.md (copied into res/raw) as text for a phone screen: the
 * hard-wrapped lines joined into paragraphs, list items kept on their own lines, the notices table read as rows. Pure.
 */
object Notices {
    /** One row of the notices table: source, license, what it was used for. */
    class Source(val name: String, val license: String, val usedFor: String)

    private val LIST_ITEM = Regex("^\\s*([a-z]\\.|\\d+\\.|[-*•])\\s+.*")
    private val TABLE_RULE = Regex(":?-{2,}:?")

    private fun inline(s: String) = s.replace("**", "").replace("`", "")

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
    /** "0:45", "12:03", "1:02:03" (seconds rounded down; nothing negative). */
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
