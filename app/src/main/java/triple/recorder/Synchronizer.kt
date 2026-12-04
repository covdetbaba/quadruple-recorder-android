package triple.recorder

import java.io.File
import java.io.IOException
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Puts every device of a session on ONE grid: sample k at t = k / hz seconds, sample 0 at the same instant for every
 * device, from the files in raw/. Writes synced/. Sample 0 is the latest, over the sources that set the span (those
 * that are not partial, see [LATE_START_S]), of a source's first sample plus its margin ([Probe.margin]: its kernel
 * half-width plus one of its sample intervals, 0.17 s for a 100 Hz source on a 100 Hz grid). Partial sources do not
 * set it.
 *
 * Each device keeps its own clock and rate while it records, but every raw file is timed on the session clock (t_s).
 * So each column is resampled onto the common grid with a band-limited (windowed-sinc) kernel over the real sample
 * times. The kernel has the same length in time for every device that is at least as fast as the grid, so every
 * device gets the same response. A grid point is only computed where the device's samples cover the kernel's whole
 * window. Anywhere else (a gap, or before or after that device's data), the value is NaN and is never made up.
 * The raw files are only read, never changed.
 *
 * Memory: one source at a time, read into arrays of its exact size (values as floats, the devices record floats),
 * and the output streamed row by row to its file. Nothing else is held.
 */
object Synchronizer {
    /**
     * What was written: grid start on the session clock, rows, rate, files, lines for session.txt, and the problems
     * found while writing (plain sentences, each of which was also passed to warn).
     */
    class Result(val startS: Double, val rows: Int, val hz: Double, val files: List<String>, val lines: String,
                 val problems: List<String>)

    /** Half-width of the kernel in samples of the lower of the source's and the grid's rate (16: 0.16 s at 100 Hz). */
    const val HALF_TAPS = 16
    /** The cutoff as a share of the lower of the two Nyquist rates. */
    const val CUTOFF_SHARE = 0.9
    /** A step between neighbouring samples longer than this many median intervals is a gap. */
    const val GAP_FACTOR = 1.5
    /** Sources slower than this are left out (stock ring firmware streams about 1 sample a second). */
    const val MIN_SOURCE_HZ = 5.0
    /** A source that starts this much after the median first sample (or ends this much before the median last
     *  sample) is partial: it does not set the grid's span, and its file is NaN outside its data. */
    const val LATE_START_S = 15.0
    const val EARLY_END_S = 10.0
    /** A device that sets the last row this much before the median last sample is named as a problem (the usual stop stagger is ~2 s). */
    const val CUT_WARN_S = 5.0
    /**
     * A device whose data end no earlier than this before the Stop request ended at the Stop itself: the devices that
     * end later were stopped later by design (the Yost sensors are stopped after the watch's file is fetched), so a
     * note in the log replaces the problem.
     */
    const val AT_STOP_S = 1.0
    /** The same for sample 0 after the median first sample (the ring usually starts 3-4 s after the Yost sensors). */
    const val LATE_WARN_S = 8.0

    /** The folder the files are written into. It is renamed to synced/ only when everything was written. */
    internal const val WORK_DIR = "synced.incomplete"
    /** The acceleration of every device side by side. */
    internal const val ALL_ACCEL = "all_accel.csv"
    /**
     * Every column of every synced device file side by side, in one file. It holds only the columns the engines hand
     * over in their [SyncSource]s, not everything in raw/ (for example not the Yost timestamp, and of a ring only
     * x_g, y_g, z_g and mag_g).
     */
    internal const val ALL_DATA = "all_data.csv"
    private const val NOT_WRITTEN = "Synchronized files not written: "
    /** A float holds 9 significant decimal digits. A value written with more came from a double. */
    private const val FLOAT_DIGITS = 9

    /**
     * Writes synced/ for [reports]' sources. Never throws: on any failure (also out of memory) it removes what it
     * wrote, calls [warn] with the reason and returns null. When it cannot write (no sources, too short), it calls
     * [warn] and returns null. Problems found while writing go to [warn] and to [Result.problems].
     */
    fun run(sc: SessionContext, reports: List<EngineReport>, marks: List<Pair<Double, String>>, hz: Double,
            log: (String) -> Unit, warn: (String) -> Unit,
            /** Session time (s) of the Stop request, or null when not known. */
            stopS: Double? = null): Result? {
        val work = File(sc.dir, WORK_DIR)
        val dir = File(sc.dir, "synced")
        return try {
            write(sc, reports, marks, hz, log, warn, work, dir, stopS)
        } catch (e: Throwable) {
            clean(work); clean(dir)
            val why = if (e is OutOfMemoryError) "the app ran out of memory" else e.message?.let { "${e.javaClass.simpleName}: $it" } ?: e.javaClass.simpleName
            say(warn, "$NOT_WRITTEN$why. The raw files are complete, and synced/ was removed.")
            null
        }
    }

    //------------------------------------------------------------------ the run
    /** One source after its first look: rows with a time, its data span on the session clock, its own rate. */
    internal class Probe(val src: SyncSource, val rows: Int, val first: Double, val last: Double, val rate: Double) {
        var late = false
        var early = false
        val partial get() = late || early
        fun kernelHz(hz: Double) = min(rate, hz)
        fun halfS(hz: Double) = HALF_TAPS / kernelHz(hz)
        /** From the first (last) sample to the first (last) grid point whose kernel window this source fills. */
        fun margin(hz: Double) = halfS(hz) + 1 / rate
    }

    /** How one source's file came out. */
    private class Stats {
        var nanValues = 0L
        var nanRows = 0
        var firstCovered = -1
        var lastCovered = -1
        var nanRowsBeforeFirst = 0
        var nanRowsToLast = 0
    }

    private fun write(sc: SessionContext, reports: List<EngineReport>, marks: List<Pair<Double, String>>, hz: Double,
                      log: (String) -> Unit, warn: (String) -> Unit, work: File, dir: File, stopS: Double? = null): Result? {
        if (!(hz > 0) || hz.isInfinite()) { say(warn, "${NOT_WRITTEN}the grid rate ($hz Hz) is not valid."); return null }
        val problems = ArrayList<String>()
        fun problem(text: String) { problems.add(text); say(warn, "Synchronized files: $text") }
        val sources = reports.flatMap { it.sources }
        if (sources.isEmpty()) { say(warn, "${NOT_WRITTEN}no device provided a recorded file."); return null }

        //---- pass 1: each file's rows, data span and own rate (its times only)
        val probes = ArrayList<Probe>()
        for (src in sources) {
            val p = try { if (src.file.exists()) probe(src) else null }
                    catch (e: Exception) { problem("${src.label} left out: its file could not be read (${e.message ?: e.javaClass.simpleName})."); continue }
            when {
                !src.file.exists() -> problem("${src.label} left out: its file ${src.file.name} is missing.")
                p == null -> problem("${src.label} left out: its file has fewer than 2 rows with a time (${src.timeColumn}).")
                p.rate < MIN_SOURCE_HZ -> problem(String.format(Locale.US,
                    "%s left out: it recorded at %.2f Hz, below the %s Hz the grid requires (stock ring firmware streams at about 1 Hz).",
                    src.label, p.rate, fmt(MIN_SOURCE_HZ)))
                else -> probes.add(p)
            }
        }
        if (probes.isEmpty()) { say(warn, "${NOT_WRITTEN}no recorded file could be used."); return null }

        //---- the grid: from the latest (first sample + margin) to the earliest (last sample - margin) of the sources
        //that set the span. A source that starts much later than the median first sample, or ends much earlier than
        //the median last sample, is partial and does not cut the others short.
        val medFirst = median(DoubleArray(probes.size) { probes[it].first })
        val medLast = median(DoubleArray(probes.size) { probes[it].last })
        for (p in probes) { p.late = p.first > medFirst + LATE_START_S; p.early = p.last < medLast - EARLY_END_S }
        if (probes.all { it.partial }) for (p in probes) { p.late = false; p.early = false }
        val setters = probes.filter { !it.partial }
        val startBy = setters.maxByOrNull { it.first + it.margin(hz) }!!
        val endBy = setters.minByOrNull { it.last - it.margin(hz) }!!
        val start = startBy.first + startBy.margin(hz)
        val end = endBy.last - endBy.margin(hz)
        if (!(end > start)) {
            say(warn, String.format(Locale.US, "%sthe devices recorded together for too short a time (%s's data ends at %.2f s, %s's starts at %.2f s, and each needs %.2f s more at both ends for the resampling).",
                NOT_WRITTEN, endBy.src.label, endBy.last, startBy.src.label, startBy.first, max(startBy.margin(hz), endBy.margin(hz))))
            return null
        }
        val nL = floor((end - start) * hz + 1e-9).toLong() + 1
        if (nL > Int.MAX_VALUE / 2) throw IOException("the grid would have $nL rows")
        val n = nL.toInt()
        val lastS = start + (n - 1) / hz

        //---- every source onto the grid, one at a time, each into its own file
        clean(work); clean(dir)
        if (!work.mkdirs()) throw IOException("could not create the folder $WORK_DIR")
        val names = uniqueFileNames(probes.map { safe(it.src.label) })
        val startName = names[probes.indexOf(startBy)]
        val endName = names[probes.indexOf(endBy)]
        //a device that ends (or starts) a few seconds off, but not enough to be left partial, still sets the span: say so
        if (medLast - endBy.last > CUT_WARN_S) {
            if (stopS != null && endBy.last >= stopS - AT_STOP_S) say(log, String.format(Locale.US,
                "Synchronized files: %s set the last row: its data end at %.2f s session time, at the Stop (%.2f s). " +
                "The devices stopped after it keep their later %.1f s only in raw/.",
                endName, endBy.last, stopS, medLast - endBy.last))
            else problem(String.format(Locale.US,
                "%s set the last row: its data end at %.2f s session time, %.1f s before most devices. Every synced file stops there (the later data are only in raw/).",
                endName, endBy.last, medLast - endBy.last))
        }
        if (startBy.first - medFirst > LATE_WARN_S) problem(String.format(Locale.US,
            "%s set sample 0: its data start at %.2f s session time, %.1f s after most devices. The earlier data are only in raw/.",
            startName, startBy.first, startBy.first - medFirst))
        val notes = ArrayList<String>()
        for ((i, p) in probes.withIndex()) if (names[i] != safe(p.src.label)) {
            notes.add("two sources are both called ${safe(p.src.label)}: this one is written as ${names[i]}.csv")
            say(log, "Synchronized files: ${notes.last()}.")
        }
        val written = ArrayList<String>()
        val sourceLines = ArrayList<String>()
        //accelerometer columns for all_accel.csv: (synced file, column in it, name)
        val accelCols = ArrayList<Triple<File, Int, String>>()
        //every synced file with its column names and file name, for all_data.csv
        val dataFiles = ArrayList<Triple<File, List<String>, String>>()
        for ((i, p) in probes.withIndex()) {
            val table = read(p.src, p.rows) ?: throw IOException("${p.src.file.name} could not be read again")
            val f = File(work, names[i] + ".csv")
            val colNames = uniqueNames(p.src.columns.map { it.outName })
            val st = writeSource(f, table, p.src.columns, colNames, start, hz, n, p.rate)
            val head = String.format(Locale.US, "%s: %.2f Hz, data %.3f-%.3f s, cutoff %.1f Hz", names[i], p.rate, p.first, p.last,
                CUTOFF_SHARE * 0.5 * p.kernelHz(hz))
            if (st.firstCovered < 0) {
                if (!f.delete()) throw IOException("could not remove ${f.name}")
                problem(String.format(Locale.US, "%s left out: none of its data (%.2f-%.2f s session time) lies inside the synced span (%.2f-%.2f s).",
                    names[i], p.first, p.last, start, lastS))
                sourceLines.add("$head: left out, no data inside the synced span")
                continue
            }
            written.add(f.name)
            dataFiles.add(Triple(f, colNames, names[i]))
            val nanText = if (st.nanRows == 0) "0 NaN" else "${st.nanValues} NaN values in ${st.nanRows} rows"
            sourceLines.add("$head, $nanText" + if (p.partial) " (partial: not used for the span)" else "")
            if (p.partial) {
                val what = listOfNotNull(
                    if (p.late) String.format(Locale.US, "started %.1f s late", p.first - start) else null,
                    if (p.early) String.format(Locale.US, "ended %.1f s early", lastS - p.last) else null).joinToString(" and ")
                val nan = listOfNotNull(
                    if (st.firstCovered > 0) "NaN before sample ${st.firstCovered}" else null,
                    if (st.lastCovered < n - 1) "NaN after sample ${st.lastCovered}" else null).joinToString(" and ")
                problem(String.format(Locale.US, "%s %s: %s (its data: %.2f-%.2f s session time).", names[i], what,
                    nan.ifEmpty { "no NaN at the ends" }, p.first, p.last))
                val inside = st.nanRowsToLast - st.nanRowsBeforeFirst
                if (inside > 0) problem("${names[i]}: $inside rows left empty (NaN) inside its data: gaps in its recorded file.")
            } else if (st.nanRows > 0) {
                problem("${names[i]}: ${st.nanRows} rows left empty (NaN): gaps in its recorded file.")
            }
            val acc = p.src.columns.indices.filter { p.src.columns[it].accel }
            for ((j, c) in acc.withIndex())
                accelCols.add(Triple(f, 2 + c, "${names[i]}_${if (acc.size == 3) "xyz"[j].toString() else colNames[c]}"))
        }
        if (written.isEmpty()) throw IOException("no source had data inside the synced span")
        //all_accel.csv and all_data.csv from one read of the synced files
        val files = dataFiles.map { it.first }
        written.addAll(mergeAll(files, uniqueNames(dataFiles.flatMap { (_, cols, nm) -> cols.map { "${nm}_$it" } }),
            accelCols.map { files.indexOf(it.first) to it.second }, uniqueNames(accelCols.map { it.third }),
            File(work, ALL_DATA), File(work, ALL_ACCEL), ::problem))

        //---- marks: their sample on the grid, and whether that sample is in the files
        if (marks.isNotEmpty()) {
            val outside = ArrayList<String>()
            val sb = StringBuilder("mark,label,t_s_session,t_s,sample,in_synced\n")
            for ((i, m) in marks.withIndex()) {
                val sample = Math.round((m.first - start) * hz)
                val inside = sample in 0 until n
                val label = m.second.replace(Regex("[,\r\n]"), " ")
                sb.append(String.format(Locale.US, "%d,%s,%.6f,%.6f,%d,%d\n", i + 1, label, m.first, m.first - start, sample, if (inside) 1 else 0))
                if (!inside) outside.add(String.format(Locale.US, "%d %s at %.3f s (%s)", i + 1, label, m.first,
                    if (sample < 0) "before sample 0" else "after the last row"))
            }
            File(work, "markers.csv").writeText(sb.toString())
            written.add("markers.csv")
            if (outside.isNotEmpty()) problem("${outside.size} mark(s) outside the synced files, in_synced = 0 in markers.csv " +
                "(their time is in raw/markers.csv): " + outside.joinToString(", ") + ".")
        }

        //---- info.txt, then the folder becomes synced/ in one step
        val lines = buildString {
            appendLine(String.format(Locale.US, "one grid for every device: sample k at t = k / %s s, %d rows (%.2f s)", fmt(hz), n, (n - 1) / hz))
            appendLine(String.format(Locale.US, "sample 0 = session time %.4f s: the latest first sample plus kernel margin of the devices that set the span (set by %s: data from %.3f s, plus %.3f s for its kernel)",
                start, startName, startBy.first, startBy.margin(hz)))
            appendLine(String.format(Locale.US, "last row = session time %.4f s (set by %s: data to %.3f s, minus %.3f s for its kernel)",
                lastS, endName, endBy.last, endBy.margin(hz)))
            appendLine(String.format(Locale.US, "band-limited resampling over each device's real sample times: windowed sinc over +-%d samples of the lower of " +
                "the device's and the grid's rate (+-%.3f s for a device at least as fast as the grid), cutoff %.0f %% of the lower Nyquist rate",
                HALF_TAPS, HALF_TAPS / hz, CUTOFF_SHARE * 100))
            appendLine(String.format(Locale.US, "a value is NaN where a device's samples do not cover that window (a step over %.1f x its interval, " +
                "or before / after its data): never filled in", GAP_FACTOR))
            appendLine("quaternions kept unit and sign-continuous, angles unwrapped, counts and states taken from the nearest sample. The files as recorded are unchanged in raw/")
            appendLine("devices (own measured rate, data on the session clock, cutoff, values left empty):")
            for (s in sourceLines) appendLine("  $s")
            for (s in notes) appendLine("note: $s")
            appendLine("files: " + written.joinToString(", "))
        }
        //the problems go into info.txt here, while session.txt lists Result.problems itself (once, as "problem:" lines)
        File(work, "info.txt").writeText(INFO + "\n" + lines +
            (if (problems.isEmpty()) "problems: none\n" else "problems:\n" + problems.joinToString("") { "  $it\n" }))
        if (!work.renameTo(dir)) throw IOException("could not rename $WORK_DIR to synced")
        say(log, String.format(Locale.US, "Synchronized files: %d file(s), %d rows at %s Hz from t = 0 (session time %.3f s, sample 0 set by %s, the last row by %s)%s.",
            written.size, n, fmt(hz), start, startName, endName,
            if (problems.isEmpty()) "" else ", ${problems.size} problem(s)"))
        return Result(start, n, hz, written.toList(), lines, problems.toList())
    }

    private fun say(f: (String) -> Unit, text: String) { try { f(text) } catch (_: Throwable) {} }

    private fun clean(d: File) { try { if (d.exists()) d.deleteRecursively() } catch (_: Throwable) {} }

    internal fun median(v: DoubleArray): Double {
        val s = v.copyOf().also { java.util.Arrays.sort(it) }
        return if (s.size % 2 == 1) s[s.size / 2] else 0.5 * (s[s.size / 2 - 1] + s[s.size / 2])
    }

    //------------------------------------------------------------------ reading
    /** One column of a source in memory: floats (what the devices record), or doubles for a column that needs them
     *  (counts and states, copied exactly, and values written with more digits than a float holds). */
    internal class Column private constructor(private var f: FloatArray?, private var d: DoubleArray?) {
        constructor(n: Int, wide: Boolean) : this(if (wide) null else FloatArray(n), if (wide) DoubleArray(n) else null)

        val wide: Boolean get() = d != null

        operator fun get(i: Int): Double { val dd = d; return if (dd != null) dd[i] else f!![i].toDouble() }

        fun set(i: Int, v: Double, digits: Int) {
            var dd = d
            if (dd == null && digits > FLOAT_DIGITS) { val ff = f!!; dd = DoubleArray(ff.size) { ff[it].toDouble() }; d = dd; f = null }
            if (dd != null) dd[i] = v else f!![i] = v.toFloat()
        }

        /** Sum of w[j] * this[lo + j] for j < m. NaN if any of these values is NaN. */
        fun weighted(w: DoubleArray, m: Int, lo: Int): Double {
            var s = 0.0
            val dd = d
            if (dd != null) for (j in 0 until m) { val v = dd[lo + j]; if (v.isNaN()) return Double.NaN; s += w[j] * v }
            else { val ff = f!!; for (j in 0 until m) { val v = ff[lo + j]; if (v.isNaN()) return Double.NaN; s += w[j] * v } }
            return s
        }

        fun reorder(order: IntArray) {
            d?.let { a -> d = DoubleArray(order.size) { a[order[it]] } }
            f?.let { a -> f = FloatArray(order.size) { a[order[it]] } }
        }

        fun trim(n: Int) {
            d?.let { if (it.size != n) d = it.copyOf(n) }
            f?.let { if (it.size != n) f = it.copyOf(n) }
        }

        companion object {
            /** A column over an existing array (tests). */
            fun of(x: DoubleArray) = Column(null, x)
        }
    }

    /** One source in memory: times (s, session clock, ascending) and the carried columns. */
    internal class Table(val t: DoubleArray, val cols: List<Column>) {
        companion object {
            fun of(t: DoubleArray, cols: List<DoubleArray>) = Table(t, cols.map { Column.of(it) })
        }
    }

    private fun header(f: File): List<String>? = f.bufferedReader().use { it.readLine() }?.split(',')?.map { it.trim() }

    /** Calls [each] with the time of every row that has one (the same rows [read] keeps). */
    private inline fun forEachTime(f: File, ti: Int, each: (Double) -> Unit) {
        val num = NumParser()
        f.bufferedReader(Charsets.UTF_8, 1 shl 16).use { r ->
            r.readLine()
            while (true) {
                val line = r.readLine() ?: break
                var a = 0
                for (i in 0 until ti) { val p = line.indexOf(',', a); if (p < 0) { a = -1; break }; a = p + 1 }
                if (a < 0) continue
                val b = line.indexOf(',', a).let { if (it < 0) line.length else it }
                val t = num.parse(line, a, b)
                if (!t.isNaN() && !t.isInfinite()) each(t)
            }
        }
    }

    /** The first look at a source: rows, data span and its own rate (1 / median interval). null if unusable. */
    internal fun probe(src: SyncSource): Probe? {
        val h = header(src.file) ?: return null
        val ti = h.indexOf(src.timeColumn).takeIf { it >= 0 } ?: return null
        var rows = 0
        forEachTime(src.file, ti) { rows++ }
        if (rows < 2) return null
        val t = DoubleArray(rows)
        var m = 0
        forEachTime(src.file, ti) { if (m < rows) t[m++] = it }
        if (m < 2) return null
        val ts = if (m < rows) t.copyOf(m) else t
        for (i in 1 until ts.size) if (ts[i] < ts[i - 1]) { java.util.Arrays.sort(ts); break }
        val rate = medianRate(ts)
        if (!(ts.last() > ts.first()) || rate.isNaN()) return null
        return Probe(src, m, ts.first(), ts.last(), rate)
    }

    /** 1 / the median of the positive intervals of ascending [t] (a pause or gap does not pull it down). NaN if none. */
    internal fun medianRate(t: DoubleArray): Double {
        var c = 0
        for (i in 1 until t.size) if (t[i] > t[i - 1]) c++
        if (c == 0) return Double.NaN
        val d = DoubleArray(c)
        c = 0
        for (i in 1 until t.size) if (t[i] > t[i - 1]) d[c++] = t[i] - t[i - 1]
        java.util.Arrays.sort(d)
        return 1.0 / d[d.size / 2]
    }

    /**
     * The source in memory, in arrays of its exact size ([rows] = rows with a time, from [probe], or counted here when
     * not given). Rows out of time order are sorted (the kernel walks forward in time).
     */
    internal fun read(src: SyncSource, rows: Int = -1): Table? {
        val h = header(src.file) ?: return null
        val ti = h.indexOf(src.timeColumn).takeIf { it >= 0 } ?: return null
        val idx = IntArray(src.columns.size) { k -> val c = src.columns[k]; if (c.index >= 0 && c.index < h.size) c.index else h.indexOf(c.name) }
        val n = if (rows >= 0) rows else { var c = 0; forEachTime(src.file, ti) { c++ }; c }
        val t = DoubleArray(n)
        val cols = src.columns.map { Column(n, wide = it.mode == ColMode.NEAREST) }
        val num = NumParser()
        var cuts = IntArray(h.size + 2)
        var m = 0
        src.file.bufferedReader(Charsets.UTF_8, 1 shl 16).use { r ->
            r.readLine()
            while (m < n) {
                val line = r.readLine() ?: break
                //field i is line[cuts[i] + 1, cuts[i + 1])
                var nf = 0
                cuts[0] = -1
                for (p in line.indices) if (line[p] == ',') {
                    if (nf + 2 >= cuts.size) cuts = cuts.copyOf(cuts.size * 2)
                    cuts[++nf] = p
                }
                cuts[++nf] = line.length
                if (ti >= nf) continue
                val tv = num.parse(line, cuts[ti] + 1, cuts[ti + 1])
                if (tv.isNaN() || tv.isInfinite()) continue
                t[m] = tv
                for (k in idx.indices) {
                    val i = idx[k]
                    if (i < 0 || i >= nf) cols[k].set(m, Double.NaN, 0)
                    else { val v = num.parse(line, cuts[i] + 1, cuts[i + 1]); cols[k].set(m, v, num.digits) }
                }
                m++
            }
        }
        val tt = if (m < n) { cols.forEach { it.trim(m) }; t.copyOf(m) } else t
        for (i in 1 until tt.size) if (tt[i] < tt[i - 1]) {
            val order = sortOrder(tt)
            cols.forEach { it.reorder(order) }
            return Table(DoubleArray(tt.size) { tt[order[it]] }, cols)
        }
        return Table(tt, cols)
    }

    /** Indices of [t] in ascending order of t, equal times kept in file order (merge sort, no boxing). */
    internal fun sortOrder(t: DoubleArray): IntArray {
        val n = t.size
        var a = IntArray(n) { it }
        var b = IntArray(n)
        var width = 1
        while (width < n) {
            var i = 0
            while (i < n) {
                val mid = min(i + width, n); val hi = min(i + 2 * width, n)
                var p = i; var q = mid; var k = i
                while (p < mid && q < hi) b[k++] = if (t[a[q]] < t[a[p]]) a[q++] else a[p++]
                while (p < mid) b[k++] = a[p++]
                while (q < hi) b[k++] = a[q++]
                i += 2 * width
            }
            val x = a; a = b; b = x
            width *= 2
        }
        return a
    }

    /**
     * Numbers as written by the engines, without a String per field: sign, digits, a point. Exactly what
     * java.lang.Double.parseDouble gives (up to 15 significant digits the value is mantissa / 10^decimals, both
     * exact, so the one rounding is the same). Anything else (exponents, NaN, longer numbers) goes to parseDouble.
     * [digits] = significant digits of the last number (more than a float holds: the column keeps doubles).
     */
    internal class NumParser {
        var digits = 0

        fun parse(s: String, from: Int, to: Int): Double {
            var a = from; var b = to
            while (a < b && s[a] == ' ') a++
            while (b > a && (s[b - 1] == ' ' || s[b - 1] == '\r')) b--
            digits = 0
            if (a >= b) return Double.NaN
            var i = a
            var neg = false
            if (s[i] == '-' || s[i] == '+') { neg = s[i] == '-'; i++ }
            var mant = 0L; var sig = 0; var dec = 0; var dot = false; var any = false
            while (i < b) {
                val c = s[i]
                if (c in '0'..'9') {
                    any = true
                    if (sig > 0 || c != '0') sig++
                    if (sig > 15) return slow(s, a, b)
                    mant = mant * 10 + (c - '0')
                    if (dot) dec++
                } else if (c == '.' && !dot) dot = true
                else return slow(s, a, b)
                i++
            }
            if (!any || dec >= POW10.size) return slow(s, a, b)
            digits = sig
            val v = if (dec == 0) mant.toDouble() else mant / POW10[dec]
            return if (neg) -v else v
        }

        private fun slow(s: String, a: Int, b: Int): Double {
            val text = s.substring(a, b)
            var sig = 0
            for (c in text) {
                if (c == 'e' || c == 'E') break
                if (c in '1'..'9' || (c == '0' && sig > 0)) sig++
            }
            digits = sig
            return try { java.lang.Double.parseDouble(text) } catch (_: NumberFormatException) { Double.NaN }
        }
    }

    //------------------------------------------------------------------ resampling
    /** Receives one grid row: [covered] = the source's samples fill the kernel's window there. */
    internal fun interface RowSink { fun row(k: Int, covered: Boolean, values: DoubleArray) }

    private const val K_SIGNAL = 0
    private const val K_ANGLE = 1
    private const val K_QUAT = 2
    private const val K_NEAREST = 3

    /**
     * Every column of [table] on the grid start + k / hz, k = 0 until n, handed to [sink] row by row (the values
     * array is reused). [inHz] = the source's own rate (1 / median interval).
     *
     * Kernel: Blackman-windowed sinc over +-halfS = HALF_TAPS / min(inHz, hz) seconds, cutoff CUTOFF_SHARE x half of
     * min(inHz, hz), each sample weighted by its share of the time axis (half the intervals to its neighbours): a
     * first-order correction for uneven spacing, not an exact one. The timestamps are taken as the true sample times.
     * A sample off its regular time by d seconds leaves a local error of the order of 2*pi*f*d on a component at f
     * (measured jitter: Yost 0.03-0.04 ms rms with rare single steps up to 0.9 ms, phone 0.1 ms, ring none: under
     * 0.5 % of a 20 Hz component on average). Such rows are not NaN. A row is computed only where the window is covered: samples within
     * GAP_FACTOR intervals of both window edges and no step longer than that inside it. Otherwise, SIGNAL, ANGLE and
     * QUAT values are NaN. NEAREST takes the nearest sample if it lies within halfS, else NaN.
     */
    internal fun resampleRows(table: Table, specs: List<ColSpec>, start: Double, hz: Double, n: Int, inHz: Double, sink: RowSink) {
        val t = table.t
        val size = t.size
        val kHz = min(inHz, hz)
        val halfS = HALF_TAPS / kHz
        val cutoff = CUTOFF_SHARE * 0.5 * kHz
        val gapS = GAP_FACTOR / inHz
        val eps = 1e-9
        //steps longer than a gap: index j means between t[j - 1] and t[j]
        var nGaps = 0
        for (j in 1 until size) if (t[j] - t[j - 1] > gapS) nGaps++
        val gaps = IntArray(nGaps)
        nGaps = 0
        for (j in 1 until size) if (t[j] - t[j - 1] > gapS) gaps[nGaps++] = j
        //column kinds. Four QUAT columns of one group are one quaternion (fewer: plain signals)
        val kind = IntArray(specs.size) { c ->
            when (specs[c].mode) {
                ColMode.ANGLE_DEG, ColMode.ANGLE_RAD -> K_ANGLE
                ColMode.NEAREST -> K_NEAREST
                else -> K_SIGNAL
            }
        }
        val period = DoubleArray(specs.size) { c -> if (specs[c].mode == ColMode.ANGLE_DEG) 360.0 else 2 * PI }
        val quads = ArrayList<IntArray>()
        for (g in specs.filter { it.mode == ColMode.QUAT }.map { it.group }.distinct()) {
            val members = specs.indices.filter { specs[it].mode == ColMode.QUAT && specs[it].group == g }
            if (members.size == 4) { quads.add(members.toIntArray()); for (m in members) kind[m] = K_QUAT }
        }
        val lastQ = Array(quads.size) { DoubleArray(4) { Double.NaN } }
        val q = DoubleArray(4); val pq = DoubleArray(4); val sq = DoubleArray(4)
        val row = DoubleArray(specs.size)
        var w = DoubleArray(ceil(2 * halfS * inHz * 1.5).toInt() + 8)
        var lo = 0; var hi = 0; var gp = 0
        for (k in 0 until n) {
            val tau = start + k / hz
            val left = tau - halfS; val right = tau + halfS
            while (lo < size && t[lo] < left) lo++
            if (hi < lo) hi = lo
            while (hi < size && t[hi] <= right) hi++
            while (gp < gaps.size && gaps[gp] <= lo) gp++
            val m = hi - lo
            var covered = size >= 2 && m > 0 && t[lo] - left <= gapS + eps && right - t[hi - 1] <= gapS + eps &&
                !(gp < gaps.size && gaps[gp] < hi)
            var sumW = 0.0
            if (covered) {
                if (w.size < m) w = DoubleArray(m * 2)
                for (j in lo until hi) {
                    //the sample's share of the time axis (a neighbour beyond a gap counts as a full interval at most)
                    val before = if (j > 0) min(t[j] - t[j - 1], gapS) else -1.0
                    val after = if (j + 1 < size) min(t[j + 1] - t[j], gapS) else -1.0
                    val share = if (before < 0) after else if (after < 0) before else 0.5 * (before + after)
                    val v = kernel(t[j] - tau, cutoff, halfS) * share
                    w[j - lo] = v
                    sumW += v
                }
                if (!(sumW > 0)) covered = false
            }
            for (c in specs.indices) {
                val col = table.cols[c]
                when (kind[c]) {
                    K_SIGNAL -> row[c] = if (covered) col.weighted(w, m, lo) / sumW else Double.NaN
                    K_ANGLE -> row[c] = if (covered) angle(col, w, m, lo, period[c]) / sumW else Double.NaN
                    K_NEAREST -> {
                        var best = -1; var bd = Double.MAX_VALUE
                        for (j in lo until hi) { val d = abs(t[j] - tau); if (d < bd) { bd = d; best = j } }
                        row[c] = if (best >= 0 && bd <= halfS + eps) col[best] else Double.NaN
                    }
                    else -> {}
                }
            }
            //quaternions: sign-continuous inside the window, normalized, and sign-continuous with the row before
            for ((g, mem) in quads.withIndex()) {
                var ok = covered
                if (ok) {
                    sq.fill(0.0)
                    var sign = 1.0
                    for (j in 0 until m) {
                        for (i in 0 until 4) q[i] = table.cols[mem[i]][lo + j]
                        if (q.any { it.isNaN() }) { ok = false; break }
                        if (j > 0) { var dot = 0.0; for (i in 0 until 4) dot += q[i] * pq[i]; if (dot < 0) sign = -sign }
                        for (i in 0 until 4) { pq[i] = q[i]; sq[i] += w[j] * sign * q[i] }
                    }
                }
                val norm = if (ok) sqrt(sq[0] * sq[0] + sq[1] * sq[1] + sq[2] * sq[2] + sq[3] * sq[3]) else 0.0
                if (!(norm > 1e-12)) { for (i in 0 until 4) row[mem[i]] = Double.NaN; lastQ[g].fill(Double.NaN); continue }
                val prev = lastQ[g]
                var dot = 0.0
                for (i in 0 until 4) dot += sq[i] * prev[i]
                val flip = if (dot < 0) -1.0 else 1.0                      //NaN (no row before): dot is NaN, no flip
                for (i in 0 until 4) { val v = flip * sq[i] / norm; row[mem[i]] = v; prev[i] = v }
            }
            sink.row(k, covered, row)
        }
    }

    /** The window's weighted sum of an angle, unwrapped from the window's first sample on, wrapped back after / sumW. */
    private fun angle(col: Column, w: DoubleArray, m: Int, lo: Int, period: Double): Double {
        var prev = col[lo]
        if (prev.isNaN()) return Double.NaN
        var u = prev
        var s = w[0] * u
        for (j in 1 until m) {
            val x = col[lo + j]
            if (x.isNaN()) return Double.NaN
            var d = x - prev
            d -= period * Math.rint(d / period)
            u += d; prev = x
            s += w[j] * u
        }
        return s
    }

    /** Every column of [table] on the grid, as arrays (for the tests, since the files are written row by row). */
    internal fun resample(table: Table, specs: List<ColSpec>, start: Double, hz: Double, n: Int, inHz: Double): List<DoubleArray> {
        val out = specs.map { DoubleArray(n) }
        resampleRows(table, specs, start, hz, n, inHz) { k, _, row -> for (c in row.indices) out[c][k] = wrapped(specs[c], row[c]) }
        return out
    }

    /** Angles back into their range (the resampler sums unwrapped values). */
    private fun wrapped(spec: ColSpec, v: Double): Double = when {
        v.isNaN() -> v
        spec.mode == ColMode.ANGLE_DEG -> wrap(v, 360.0)
        spec.mode == ColMode.ANGLE_RAD -> wrap(v, 2 * PI)
        else -> v
    }

    /** Windowed sinc (Blackman), cutoff in Hz, support |d| <= half (s). The constant factor cancels in the normalization. */
    internal fun kernel(d: Double, cutoff: Double, half: Double): Double {
        val x = d / half
        if (abs(x) > 1) return 0.0
        val a = 2 * cutoff * d
        val sinc = if (abs(a) < 1e-12) 1.0 else sin(PI * a) / (PI * a)
        val c = cos(PI * x)
        //0.42 + 0.5 cos(pi x) + 0.08 cos(2 pi x), with cos(2 pi x) = 2 c^2 - 1
        return sinc * (0.34 + 0.5 * c + 0.16 * c * c)
    }

    /** [v] into [-period / 2, period / 2). */
    internal fun wrap(v: Double, period: Double): Double {
        var r = (v + period / 2) % period
        if (r < 0) r += period
        return r - period / 2
    }

    //------------------------------------------------------------------ writing
    /** Decimals that write k / hz exactly (100 Hz: 2, 200 Hz: 3), at most 6. */
    internal fun timeDecimals(hz: Double): Int {
        var p = 1.0
        for (d in 0..6) { val x = p / hz; if (abs(x - Math.rint(x)) < 1e-9) return d; p *= 10 }
        return 6
    }

    /** One source's synced file, streamed row by row. */
    private fun writeSource(f: File, table: Table, specs: List<ColSpec>, names: List<String>, start: Double, hz: Double,
                            n: Int, inHz: Double): Stats {
        val st = Stats()
        val td = timeDecimals(hz)
        val tScale = POW10[td]
        f.bufferedWriter(Charsets.US_ASCII, 1 shl 16).use { w ->
            w.write("sample,t_s"); for (nm in names) { w.write(","); w.write(nm) }; w.write("\n")
            val sb = StringBuilder(32 + 14 * names.size)
            resampleRows(table, specs, start, hz, n, inHz) { k, covered, row ->
                sb.setLength(0)
                sb.append(k).append(',')
                //k / hz with td decimals, from integers (no rounding drift: 100 Hz sample 100 is exactly 1.00)
                appendScaled(sb, Math.round(k * tScale / hz), td)
                var nan = 0
                for (c in row.indices) {
                    val v = wrapped(specs[c], row[c])
                    if (v.isNaN()) nan++
                    sb.append(','); appendFixed(sb, v, 7)
                }
                sb.append('\n')
                w.append(sb)
                if (nan > 0) { st.nanValues += nan; st.nanRows++ }
                if (covered) {
                    if (st.firstCovered < 0) { st.firstCovered = k; st.nanRowsBeforeFirst = st.nanRows - (if (nan > 0) 1 else 0) }
                    st.lastCovered = k
                    st.nanRowsToLast = st.nanRows
                }
            }
        }
        return st
    }

    /**
     * all_data.csv ([data], if not null): every column of every synced file ([files], in this order) side by side,
     * named [dataNames]. all_accel.csv ([accel], if not null): the accelerometer columns [accelCols] (file index, column in that
     * file), named [accelNames]. The synced files are read back once, row by row, and their values copied as written
     * (no number is parsed or rewritten). Every file must hold the same sample on the same row: anything else throws.
     */
    internal fun merge(files: List<File>, data: File?, dataNames: List<String>, accel: File?, accelCols: List<Pair<Int, Int>>,
                      accelNames: List<String>) {
        val readers = ArrayList<java.io.BufferedReader>()
        try {
            for (f in files) readers.add(f.bufferedReader(Charsets.US_ASCII, 1 shl 16))
            for ((i, r) in readers.withIndex()) r.readLine() ?: throw IOException("${files[i].name} is empty")
            val writers = ArrayList<java.io.Writer>()
            var done = false
            try {
                val dw = data?.bufferedWriter(Charsets.US_ASCII, 1 shl 16)?.also { writers.add(it) }
                val aw = accel?.bufferedWriter(Charsets.US_ASCII, 1 shl 16)?.also { writers.add(it) }
                if (dw != null) { dw.write("sample,t_s"); for (nm in dataNames) { dw.write(","); dw.write(nm) }; dw.write("\n") }
                if (aw != null) { aw.write("sample,t_s"); for (nm in accelNames) { aw.write(","); aw.write(nm) }; aw.write("\n") }
                val lines = arrayOfNulls<String>(files.size)
                //field c of the line of file i is line[cuts[i][c] + 1, cuts[i][c + 1]) (only for files with accelerometer columns)
                val needCuts = BooleanArray(files.size).also { b -> for (c in accelCols) b[c.first] = true }
                val cuts = Array(files.size) { IntArray(16) }
                val nCuts = IntArray(files.size)
                val ds = StringBuilder(1024)
                val asb = StringBuilder(256)
                var row = 0
                while (true) {
                    var ended = 0
                    for (i in readers.indices) { val l = readers[i].readLine(); lines[i] = l; if (l == null) ended++ }
                    if (ended == files.size) break
                    if (ended > 0) throw IOException("the synced files end at different rows (${files[lines.indexOfFirst { it == null }].name} after row $row)")
                    val first = lines[0]!!
                    val key = keyEnd(first)
                    ds.setLength(0)
                    ds.append(first, 0, key)
                    for (i in files.indices) {
                        val line = lines[i]!!
                        if (keyEnd(line) != key || !line.regionMatches(0, first, 0, key))
                            throw IOException("${files[i].name} and ${files[0].name} differ in sample or time at row $row")
                        if (dw != null) ds.append(line, key, line.length)
                        if (needCuts[i]) {
                            var cs = cuts[i]
                            var nc = 0
                            cs[nc++] = -1
                            for (p in line.indices) if (line[p] == ',') { if (nc + 1 >= cs.size) { cs = cs.copyOf(cs.size * 2); cuts[i] = cs }; cs[nc++] = p }
                            cs[nc++] = line.length
                            nCuts[i] = nc
                        }
                    }
                    if (dw != null) { ds.append('\n'); dw.append(ds) }
                    if (aw != null) {
                        asb.setLength(0)
                        asb.append(first, 0, key)
                        for ((fi, c) in accelCols) {
                            asb.append(',')
                            val cs = cuts[fi]
                            if (c + 1 < nCuts[fi]) asb.append(lines[fi]!!, cs[c] + 1, cs[c + 1]) else asb.append("NaN")
                        }
                        asb.append('\n')
                        aw.append(asb)
                    }
                    row++
                }
                done = true
            } finally {
                //closing writes the last buffered rows: its failure counts only when nothing failed before it
                var err: Throwable? = null
                for (w in writers) try { w.close() } catch (e: Throwable) { if (err == null) err = e }
                if (done && err != null) throw err
            }
        } finally { readers.forEach { try { it.close() } catch (_: Exception) {} } }
    }

    /**
     * Writes all_accel.csv ([accel], when there are accelerometer columns) and all_data.csv ([data]) in one read of
     * [files] and returns the names written. all_data.csv only repeats the device files, so it must never cost them:
     * if writing it fails (a full phone), it is removed, [problem] says so, and all_accel.csv is written on its own.
     * A failure of that, or device files that do not line up, throws (all or nothing, as for every other synced file).
     */
    internal fun mergeAll(files: List<File>, dataNames: List<String>, accelCols: List<Pair<Int, Int>>, accelNames: List<String>,
                          data: File, accel: File, problem: (String) -> Unit): List<String> {
        val acc = if (accelCols.isEmpty()) null else accel
        try {
            merge(files, data, dataNames, acc, accelCols, accelNames)
            return listOfNotNull(acc?.name, data.name)
        } catch (e: IOException) {
            if (data.exists() && !data.delete()) throw IOException("could not remove ${data.name} (${e.message})")
            if (acc != null && acc.exists() && !acc.delete()) throw IOException("could not remove ${acc.name} (${e.message})")
            problem("${data.name} not written (${e.message ?: e.javaClass.simpleName}). Every other synced file is complete, " +
                "and tools/make_all_data.py builds it from them on a PC.")
            //again without all_data.csv: writes all_accel.csv, and in any case checks that the device files line up
            //(a mismatch between them is not a full phone: it throws, as before)
            merge(files, null, emptyList(), acc, accelCols, accelNames)
            return listOfNotNull(acc?.name)
        }
    }

    /** The end of a synced line's "sample,t_s" part: its second comma, or the line's end. */
    private fun keyEnd(line: String): Int {
        val a = line.indexOf(',')
        if (a < 0) return line.length
        val b = line.indexOf(',', a + 1)
        return if (b < 0) line.length else b
    }

    /** 10^0 .. 10^22, all exact as doubles. */
    private val POW10 = DoubleArray(23).also { p -> p[0] = 1.0; for (i in 1 until p.size) p[i] = p[i - 1] * 10 }

    /** v with [d] decimals, without String.format (millions of values per recording). */
    internal fun appendFixed(sb: StringBuilder, v: Double, d: Int) {
        if (v.isNaN()) { sb.append("NaN"); return }
        if (v.isInfinite() || abs(v) >= 1e11) { sb.append(String.format(Locale.US, "%.${d}f", v)); return }
        val scaled = Math.round(abs(v) * POW10[d])
        if (v < 0 && scaled != 0L) sb.append('-')
        appendScaled(sb, scaled, d)
    }

    /** A non-negative integer [x] as x / 10^d with exactly d decimals. */
    private fun appendScaled(sb: StringBuilder, x: Long, d: Int) {
        val p = POW10[d].toLong()
        sb.append(x / p)
        if (d == 0) return
        sb.append('.')
        val frac = (x % p).toString()
        for (i in frac.length until d) sb.append('0')
        sb.append(frac)
    }

    private fun uniqueNames(names: List<String>): List<String> {
        val seen = HashSet<String>()
        return names.map { nm -> var out = nm; var c = 1; while (!seen.add(out)) { c++; out = "${nm}_$c" }; out }
    }

    /**
     * One file name per source: the label, or label_2, label_3 and so on when it is taken. Compared without case (the
     * phone's shared storage does not tell Ring.csv from ring.csv) and never one of the folder's own files.
     */
    internal fun uniqueFileNames(labels: List<String>): List<String> {
        val taken = hashSetOf(ALL_ACCEL.removeSuffix(".csv"), ALL_DATA.removeSuffix(".csv"), "markers", "info")
        return labels.map { l ->
            val base = l.ifEmpty { "source" }
            var out = base; var c = 1
            while (!taken.add(out.lowercase(Locale.US))) { c++; out = "${base}_$c" }
            out
        }
    }

    private fun safe(s: String) = s.replace(Regex("[^A-Za-z0-9_-]"), "_")

    private fun fmt(v: Double): String = if (v == Math.rint(v)) v.toLong().toString() else v.toString()

    private val INFO = """
        |Synchronized files (Quadruple Recorder)
        |
        |Every device of the session is on a single time grid: column "sample" counts 0, 1, 2 and so on, and t_s = sample / rate
        |(at 100 Hz: sample 100 = 1.00 s, sample 200 = 2.00 s). Sample 0 is the same instant in every file. It is the
        |latest, over the devices that set the span (all except those named below as having started late or ended
        |early), of a device's first sample plus its kernel margin. The margin is the device's kernel half-width plus
        |one of its sample intervals (0.17 s for a 100 Hz device on a 100 Hz grid). The line "sample 0" below names
        |the device that set it. Every device file, all_accel.csv and all_data.csv starts at sample 0, and all of them
        |have the same number of rows.
        |
        |Method: each device records on its own clock at its own rate (each one's measured rate is listed below), and
        |every raw file is timed on the session clock (t_s from the start of the recording). Each column is resampled from its
        |real sample times onto the grid with a band-limited (windowed-sinc) kernel of the same length in time for
        |every device at least as fast as the grid, so all of them have the same response (flat to about 35 % of the
        |grid rate) and a faster device cannot alias. A value is computed only where the device's samples cover the
        |whole kernel. Where they do not (a gap in its file, or before or after its data), it is NaN and is never filled in.
        |Quaternions remain unit and sign-continuous, angles are unwrapped and wrapped back, counts and states take the
        |value of the nearest sample.
        |
        |A device whose data start more than ${fmt(LATE_START_S)} s after the median first sample of the device files that could
        |be read and were recorded at 5 Hz or more, or end more than ${fmt(EARLY_END_S)} s before their median last sample, does
        |not set the span and does not truncate the others.
        |Its file is NaN outside its data, and the problems below name it.
        |
        |These files are derived from the files in raw/, which remain the reference and are not changed here. The Yost
        |files in raw/yost/ were already trimmed when they were written: to the interval from the latest first sample of
        |all Yost sensors to the earliest last sample of the sensors that recorded until they were stopped (a sensor
        |that stopped early keeps its own end). The files of the sensors that recorded until they were stopped were
        |then given the same number of rows when their row counts differed by 5 or fewer. The whole recording remains
        |on each Yost sensor in /DATA.
        |The Galaxy Watch files here are watch_accel.csv, watch_gyro.csv and watch_orientation.csv, made from
        |raw/watch/accel.csv, gyro.csv and orientation.csv. They have the same columns as the phone files.
        |all_accel.csv puts the acceleration of every device side by side (g), one column per axis. The watch
        |accelerometer is there as watch_accel_x, watch_accel_y and watch_accel_z.
        |all_data.csv puts every column of every device file side by side in one file (the device files in this
        |folder, not those in raw/). Each column is named <file>_<column> (for example yost_YL-TSS-0711_qw,
        |yost_YL-TSS-0711_cGx, phone_gyro_x_rad_s, phone_orientation_yaw_deg, ring_x_g and watch_accel_x_g) and holds
        |the same values as that column in the device's file here. Every watch column is there too, named
        |watch_accel_<column>, watch_gyro_<column> and watch_orientation_<column>.
        |The device files here hold every Yost channel recorded except the sensor's timestamp, every value column of
        |the phone and watch files, and only x_g, y_g, z_g and mag_g of a ring. Only raw/ has each device's own sample times
        |(t_s), the Yost timestamp, the other columns of the ring's accel.csv (time_iso, unix_ms, roll_deg,
        |pitch_deg, still, x_counts, y_counts, z_counts, link, seq, slot, rx_t_s), the ring's optical.csv and
        |packets.csv (when they are recorded), and each device's info.txt.
        |markers.csv (if any marks were made) gives each mark's session time, synced time, sample, and in_synced
        |(1 = that sample is in the files, 0 = the mark was before sample 0 or after the last row).
        |""".trimMargin()
}
