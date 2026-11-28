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
