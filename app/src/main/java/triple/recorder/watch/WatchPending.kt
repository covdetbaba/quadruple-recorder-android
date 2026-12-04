package triple.recorder.watch

import triple.recorder.link.Start
import triple.recorder.yost.ClockFit
import triple.recorder.yost.ClockSync
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Base64

/**
 * clock.txt in raw/watch/: the mapping of watch time to session time of one recording, in a form a program can read
 * (lines "key=value", comment lines start with "#"). It is written for every recording the watch made, so a watch file
 * the phone gets later (watch.trw) can still be placed on the session clock. t0 is not in it: the mapping gives session
 * time directly. Android-free.
 */
object WatchClockFile {
    const val NAME = "clock.txt"
    const val FORMAT = 1

    /** The three inputs of [WatchClock.fit]: the ping measurements after the start and after the stop, and the rough offset. */
    class Inputs(val startSync: ClockSync?, val endSync: ClockSync?, val rough: ClockSync?) {
        fun fit(): ClockFit = WatchClock.fit(startSync, endSync, rough)
        /** The rough offset is used: no ping was answered at all. */
        val roughClock: Boolean get() = startSync == null && endSync == null && rough != null

        /** Which measurements the mapping uses: "start and stop", "start", "stop", "rough" or "none". */
        fun used(): String {
            val f = fit()
            return when {
                f.start == null -> "none"
                roughClock -> "rough"
                f.end != null -> "start and stop"
                startSync != null -> "start"
                else -> "stop"
            }
        }
    }

    /** The whole file for [session]. */
    fun text(session: String, inputs: Inputs): String = buildString {
        appendLine("# Watch clock of the session $session, written by the phone app.")
        appendLine("# It places a watch timestamp w_us (the watch's SystemClock.elapsedRealtimeNanos() / 1000, as in the")
        appendLine("# watch file) on the session clock of the CSV files:")
        appendLine("#   t_us = (w_us - offset_us + k * at_us) / (1 + k), and t_s = t_us / 1e6")
        appendLine("# offset_us, at_us and k are the mapping used (if these lines are absent, the watch clock was not measured).")
        appendLine("# The measurements on which it is based follow: offset = watch time minus session time, at = session time")
        appendLine("# of the measurement, rtt = its round trip, all in us. A missing group means no such measurement.")
        appendLine("# rough = an offset from status messages, used only when no ping was answered (its delay is not measured).")
        appendLine("format=$FORMAT")
        appendLine("session=${oneLine(session)}")
        append(lines(inputs))
    }

    /** The mapping and the measurements as "key=value" lines (also part of a [WatchPending] record). */
    internal fun lines(inputs: Inputs): String = buildString {
        val f = inputs.fit()
        appendLine("used=${inputs.used()}")
        f.start?.let { s ->
            appendLine("offset_us=${s.offsetUs}")
            appendLine("at_us=${s.atUs}")
            appendLine("k=${java.lang.Double.toString(f.k)}")
        }
        sync("start", inputs.startSync)
        sync("stop", inputs.endSync)
        sync("rough", inputs.rough)
    }

    private fun StringBuilder.sync(key: String, s: ClockSync?) {
        if (s == null) return
        appendLine("${key}_offset_us=${s.offsetUs}")
        appendLine("${key}_at_us=${s.atUs}")
        appendLine("${key}_rtt_us=${s.rttUs}")
        appendLine("${key}_samples=${s.samples}")
    }

    /** The measurements read back from the "key=value" lines of [kv]. */
    internal fun inputs(kv: Map<String, String>): Inputs = Inputs(sync(kv, "start"), sync(kv, "stop"), sync(kv, "rough"))

    private fun sync(kv: Map<String, String>, key: String): ClockSync? {
        val o = kv["${key}_offset_us"]?.toLongOrNull() ?: return null
        val at = kv["${key}_at_us"]?.toLongOrNull() ?: return null
        val rtt = kv["${key}_rtt_us"]?.toLongOrNull() ?: return null
        val n = kv["${key}_samples"]?.toIntOrNull() ?: return null
        return ClockSync(o, at, rtt, n)
    }

    /** Read a clock.txt back. */
    fun parse(text: String): Inputs = inputs(KeyValues.parse(text))

    /** A value on one line: line breaks become spaces. */
    internal fun oneLine(s: String): String = s.replace('\r', ' ').replace('\n', ' ').trim()
}

/** "key=value" lines: the first "=" splits, "#" starts a comment line, blank lines are skipped. */
internal object KeyValues {
    fun parse(text: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (raw in text.lines()) {
            val l = raw.trim()
            if (l.isEmpty() || l.startsWith("#")) continue
            val i = l.indexOf('=')
            if (i <= 0) continue
            out[l.substring(0, i).trim()] = l.substring(i + 1).trim()
        }
        return out
    }
}

/**
 * What the phone needs to turn a watch recording into CSV files later, when the file stays on the watch after Stop
 * (the fetch failed, the watch app was closed, or the phone app was stopped during the recording). Android-free.
 *
 * The engine writes one at Record (the app may not live to finish), again after the start clock measurement, and at
 * the end of saving while the watch keeps its copy. It deletes it once the phone holds the recording, or once the watch
 * no longer has it. It lives outside the session folder (filesDir/watch_pending/), because that folder is deleted after
 * the copy to Documents.
 */
class WatchPending(
    /** The session's name: its folder in the app's storage and in Documents/[folder]. */
    val session: String,
    /** The Documents folder set at Record: the session went to Documents/<folder>/<session>. */
    val folder: String,
    /** The session's folder in the app's storage (it exists until the session is in Documents). */
    val localDir: String,
    val t0Nanos: Long,
    val wallMsAtT0: Long,
    /** Phone elapsedRealtimeNanos when the stop was asked (0 = not known). */
    val stopNs: Long,
    val watchName: String,
    /** The rate set in Settings at Record. */
    val settingHz: Double,
    /** What the phone asked of the watch (its streams, rates and chart). */
    val start: Start,
    val clock: WatchClockFile.Inputs,
) {
    fun fit(): ClockFit = clock.fit()

    /** This record with the clock and the stop time known at the end of saving. */
    fun with(clock: WatchClockFile.Inputs, stopNs: Long): WatchPending =
        WatchPending(session, folder, localDir, t0Nanos, wallMsAtT0, stopNs, watchName, settingHz, start, clock)

    fun encode(): String = buildString {
        appendLine("# A watch recording the phone has not fetched yet, and what is needed to place it on its session clock.")
        appendLine("format=${WatchClockFile.FORMAT}")
        appendLine("session=${WatchClockFile.oneLine(session)}")
        appendLine("folder=${WatchClockFile.oneLine(folder)}")
        appendLine("local_dir=${WatchClockFile.oneLine(localDir)}")
        appendLine("t0_ns=$t0Nanos")
        appendLine("wall_ms=$wallMsAtT0")
        appendLine("stop_ns=$stopNs")
        appendLine("watch=${WatchClockFile.oneLine(watchName)}")
        appendLine("setting_hz=${java.lang.Double.toString(settingHz)}")
        appendLine("start=" + Base64.getEncoder().encodeToString(start.encode()))
        append(WatchClockFile.lines(clock))
    }

    companion object {
        /** Records kept at most (the watch keeps 20 recordings the phone has not fetched). */
        const val MAX = 60
        private const val EXT = ".txt"
        private const val MAX_NAME = 120

        /** Throws when a value the record needs is missing or cannot be read. */
        fun decode(text: String): WatchPending {
            val kv = KeyValues.parse(text)
            fun need(k: String) = kv[k] ?: throw IllegalArgumentException("no $k")
            val start = Start.decode(Base64.getDecoder().decode(need("start")))
            return WatchPending(need("session"), need("folder"), kv["local_dir"].orEmpty(), need("t0_ns").toLong(), need("wall_ms").toLong(),
                need("stop_ns").toLong(), kv["watch"].orEmpty(), need("setting_hz").toDouble(), start, WatchClockFile.inputs(kv))
        }

        /**
         * A session name as the watch names its file: letters, digits, ".", "_" and "-" stay, every other character
         * becomes "_", at most 120 characters. The same rule as the watch app's Recordings.safeName, so a name from
         * Status.stored finds its record. The phone's session names pass unchanged.
         */
        fun safeName(session: String): String {
            val b = StringBuilder(minOf(session.length, MAX_NAME))
            for (c in session) {
                if (b.length >= MAX_NAME) break
                val ok = c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '.' || c == '_' || c == '-'
                b.append(if (ok) c else '_')
            }
            return if (b.isEmpty()) "session" else b.toString()
        }

        fun file(dir: File, session: String): File = File(dir, safeName(session) + EXT)

        /** Write [p] whole (a temporary file moved into place), then keep only the [MAX] newest records. */
        fun save(dir: File, p: WatchPending) {
            dir.mkdirs()
            val f = file(dir, p.session)
            val tmp = File(dir, f.name + ".tmp")
            tmp.writeText(p.encode())
            Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING)
            val all = dir.listFiles()?.filter { it.isFile && it.name.endsWith(EXT) } ?: return
            if (all.size > MAX) all.sortedByDescending { it.lastModified() }.drop(MAX).forEach { if (it != f) it.delete() }
        }

        /** The record of [name] (a session name, or a name from Status.stored), or null when there is none or it cannot be read. */
        fun load(dir: File, name: String): WatchPending? = try {
            file(dir, name).takeIf { it.isFile }?.readText()?.let { decode(it) }
        } catch (_: Exception) { null }

        fun delete(dir: File, name: String) { try { file(dir, name).delete() } catch (_: Exception) {} }

        /** The watch names of every record kept. */
        fun names(dir: File): List<String> =
            dir.listFiles()?.filter { it.isFile && it.name.endsWith(EXT) }?.map { it.name.removeSuffix(EXT) }?.sorted() ?: emptyList()
    }
}
