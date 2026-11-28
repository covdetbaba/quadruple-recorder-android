package triple.recorder

import java.io.File
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Puts every device of a session on ONE grid: sample k at t = k / hz seconds, sample 0 at the same instant for every
 * device (just after the moment every device was recording), from the files as recorded (raw/). Writes synced/.
 *
 * Each device keeps its own clock while it records (the Yost sensors and the ring run near, not exactly at, 100 Hz;
 * this phone's sensors run 125 Hz when 100 is asked), but every raw file is timed on the session clock (t_s). So each
 * column is resampled onto the common grid with a band-limited (windowed-sinc) kernel over the real sample times:
 * flat in the band the devices measure, no aliasing from a faster source, and no sample left out of the grid's span.
 * The raw files stay as they were recorded.
 */
object Synchronizer {
    /** What was written: grid start on the session clock, rows, rate, files, and lines for session.txt. */
    class Result(val startS: Double, val rows: Int, val hz: Double, val files: List<String>, val lines: String)

    /** Half-width of the kernel in input samples, and the cutoff as a share of the lower of the two Nyquist rates. */
    const val HALF_TAPS = 16
    const val CUTOFF_SHARE = 0.9

    /** One source read into memory: times (s, session clock) and the carried columns. */
    internal class Table(val t: DoubleArray, val cols: List<DoubleArray>)

    fun run(sc: SessionContext, reports: List<EngineReport>, marks: List<Pair<Double, String>>, hz: Double, log: (String) -> Unit): Result? {
        val sources = reports.flatMap { it.sources }.filter { it.file.exists() }
        if (sources.isEmpty() || hz <= 0) return null
        //---- pass 1: the span of every source
        val spans = sources.map { it to span(it) }.filter { it.second != null }.map { it.first to it.second!! }
        if (spans.size < sources.size) log("Synchronized files: ${sources.size - spans.size} file(s) had no readable rows and were left out.")
        if (spans.isEmpty()) return null
        //the grid starts when every file has data and its kernel is full (the slowest source sets the margin)
        val slowest = spans.minOf { it.second.rateHz }
        val margin = (HALF_TAPS + 1) / slowest
        val start = spans.maxOf { it.second.first } + margin
        val end = spans.minOf { it.second.last } - margin
        if (end <= start) { log("Synchronized files: the devices recorded together for too short a time."); return null }
        val n = floor((end - start) * hz + 1e-9).toInt() + 1
        val dir = File(sc.dir, "synced").also { it.mkdirs() }
        val written = ArrayList<String>()
        //accelerometer columns for all_accel.csv: (synced file, column in it, name)
        val accelCols = ArrayList<Triple<File, Int, String>>()
        var nanTotal = 0L
        //---- pass 2: each source onto the grid, one at a time (memory: one source in, one out)
        for ((src, _) in spans) {
            val table = read(src) ?: continue
            val out = resample(table, src.columns, start, hz, n, rateOf(table.t))
            nanTotal += out.sumOf { c -> c.count { it.isNaN() }.toLong() }
            val names = uniqueNames(src.columns.map { it.outName })
            val name = safe(src.label) + ".csv"
            val f = File(dir, name)
            writeTable(f, names, out, hz)
            written.add(name)
            val acc = src.columns.indices.filter { src.columns[it].accel }
            for ((j, i) in acc.withIndex())
                accelCols.add(Triple(f, 2 + i, "${safe(src.label)}_${if (acc.size == 3) "xyz"[j].toString() else names[i]}"))
        }
        if (accelCols.isNotEmpty()) {
            mergeColumns(File(dir, "all_accel.csv"), accelCols)
            written.add("all_accel.csv")
        }
        if (marks.isNotEmpty()) {
            File(dir, "markers.csv").writeText("mark,label,t_s_session,t_s,sample\n" + marks.withIndex().joinToString("") { (i, m) ->
                String.format(Locale.US, "%d,%s,%.6f,%.6f,%d\n", i + 1, m.second.replace(',', ' '), m.first, m.first - start,
                    ((m.first - start) * hz).roundToLong())
            })
            written.add("markers.csv")
        }
        val lines = buildString {
            appendLine(String.format(Locale.US, "one grid for every device: sample k at t = k / %s s; %d rows (%.2f s)", fmt(hz), n, (n - 1) / hz))
            appendLine(String.format(Locale.US, "sample 0 = session time %.4f s (every file has data there, %.2f s after the last device's first sample)", start, margin))
            appendLine(String.format(Locale.US, "band-limited resampling over each device's real sample times (windowed sinc, %d taps each side, cutoff %.0f %% of the lower Nyquist rate)", HALF_TAPS, CUTOFF_SHARE * 100))
            appendLine("quaternions kept unit and sign-continuous, angles unwrapped; the files as recorded are unchanged in raw/")
            if (nanTotal > 0) appendLine("$nanTotal value(s) left empty (NaN): no recorded sample near them (a gap in that device's file)")
            appendLine("files: " + written.joinToString(", "))
        }
        try { File(dir, "info.txt").writeText(INFO + "\n" + lines) } catch (_: Exception) {}
        log(String.format(Locale.US, "Synchronized files: %d file(s), %d rows at %s Hz from t = 0 (session time %.3f s).", written.size, n, fmt(hz), start))
        return Result(start, n, hz, written, lines)
    }

    //------------------------------------------------------------------ reading
    internal class Span(val first: Double, val last: Double, val rateHz: Double)

    private fun header(f: File): List<String>? = f.bufferedReader().use { it.readLine() }?.split(',')?.map { it.trim() }

    internal fun span(src: SyncSource): Span? {
        val h = header(src.file) ?: return null
        val ti = h.indexOf(src.timeColumn).takeIf { it >= 0 } ?: return null
        var first = Double.NaN; var last = Double.NaN; var rows = 0L
        src.file.bufferedReader().use { r ->
            r.readLine()
            while (true) {
                val line = r.readLine() ?: break
                val t = field(line, ti)?.toDoubleOrNull() ?: continue
                if (t.isNaN()) continue
                //min and max (a file out of time order still gives its true span)
                if (first.isNaN() || t < first) first = t
                if (last.isNaN() || t > last) last = t
                rows++
            }
        }
        if (rows < 2 || !(last > first)) return null
        return Span(first, last, (rows - 1) / (last - first))
    }

    internal fun read(src: SyncSource): Table? {
        val h = header(src.file) ?: return null
        val ti = h.indexOf(src.timeColumn).takeIf { it >= 0 } ?: return null
        val idx = src.columns.map { c -> if (c.index >= 0 && c.index < h.size) c.index else h.indexOf(c.name) }
        val t = DoubleList()
        val cols = src.columns.map { DoubleList() }
        src.file.bufferedReader().use { r ->
            r.readLine()
            while (true) {
                val line = r.readLine() ?: break
                if (line.isBlank()) continue
                val parts = line.split(',')
                val tv = parts.getOrNull(ti)?.trim()?.toDoubleOrNull() ?: continue
                t.add(tv)
                for ((k, i) in idx.withIndex()) cols[k].add(if (i < 0) Double.NaN else parts.getOrNull(i)?.trim()?.toDoubleOrNull() ?: Double.NaN)
            }
        }
        val ta = t.toArray()
        val ca = cols.map { it.toArray() }
        //the files are written in time order; if one is not, sort it (the kernel walks forward in time)
        if ((1 until ta.size).any { ta[it] < ta[it - 1] }) {
            val order = ta.indices.sortedBy { ta[it] }
            return Table(DoubleArray(ta.size) { ta[order[it]] }, ca.map { c -> DoubleArray(c.size) { c[order[it]] } })
        }
        return Table(ta, ca)
    }

    /** The source's own rate: 1 / median sample interval (a pause or gap does not pull it down). */
    internal fun rateOf(t: DoubleArray): Double {
        if (t.size < 2) return 1.0
        val d = DoubleArray(t.size - 1) { t[it + 1] - t[it] }.filter { it > 0 }.sorted()
        if (d.isEmpty()) return 1.0
        return 1.0 / d[d.size / 2]
    }

    private fun field(line: String, i: Int): String? {
        var start = 0
        repeat(i) { start = line.indexOf(',', start).let { p -> if (p < 0) return null else p + 1 } }
        val end = line.indexOf(',', start).let { if (it < 0) line.length else it }
        return line.substring(start, end).trim()
    }

    //------------------------------------------------------------------ resampling
    /** Every column of [table] on the grid start + k / hz, k = 0 until n. */
    internal fun resample(table: Table, specs: List<ColSpec>, start: Double, hz: Double, n: Int, inHz: Double): List<DoubleArray> {
        val t = table.t
        val out = specs.map { DoubleArray(n) }
        val cutoff = CUTOFF_SHARE * 0.5 * min(inHz, hz)               //Hz
        val halfS = HALF_TAPS / inHz                                   //kernel half-width in s
        //prepared inputs: unwrapped angles, sign-continuous quaternions
        val prepared = specs.mapIndexed { i, c ->
            val x = table.cols[i]
            when (c.mode) {
                ColMode.ANGLE_DEG -> unwrap(x, 360.0)
                ColMode.ANGLE_RAD -> unwrap(x, 2 * PI)
                else -> x
            }
        }.toMutableList()
        for (g in specs.filter { it.mode == ColMode.QUAT }.map { it.group }.distinct()) {
            val members = specs.indices.filter { specs[it].mode == ColMode.QUAT && specs[it].group == g }
            if (members.size == 4) {
                val q = members.map { prepared[it].copyOf() }
                for (j in 1 until t.size) {
                    var dot = 0.0
                    for (c in 0 until 4) dot += q[c][j] * q[c][j - 1]
                    if (dot < 0) for (c in 0 until 4) q[c][j] = -q[c][j]
                }
                for ((k, m) in members.withIndex()) prepared[m] = q[k]
            }
        }
        var lo = 0
        var w = DoubleArray(4 * HALF_TAPS + 8)
        for (k in 0 until n) {
            val tau = start + k / hz
            while (lo < t.size && t[lo] < tau - halfS) lo++
            var hi = lo
            var nw = 0
            var sumW = 0.0
            while (hi < t.size && t[hi] <= tau + halfS) {
                val d = t[hi] - tau
                val v = kernel(d, cutoff, halfS)
                if (nw == w.size) w = w.copyOf(w.size * 2)
                w[nw] = v
                nw++; sumW += v; hi++
            }
            //nearest sample (counts, states)
            var nearest = -1
            run {
                var best = Double.MAX_VALUE
                val from = maxOf(0, lo - 1); val to = minOf(t.size - 1, hi)
                for (j in from..to) { val d = abs(t[j] - tau); if (d < best) { best = d; nearest = j } }
            }
            for ((ci, c) in specs.withIndex()) {
                val x = prepared[ci]
                out[ci][k] = when {
                    c.mode == ColMode.NEAREST -> if (nearest >= 0) x[nearest] else Double.NaN
                    nw == 0 || abs(sumW) < 1e-9 -> Double.NaN
                    else -> {
                        var s = 0.0; var ok = true
                        for (j in 0 until nw) { val v = x[lo + j]; if (v.isNaN()) { ok = false; break }; s += w[j] * v }
                        if (ok) s / sumW else Double.NaN
                    }
                }
            }
        }
        //wrap angles back, normalize quaternions
        for ((ci, c) in specs.withIndex()) when (c.mode) {
            ColMode.ANGLE_DEG -> wrap(out[ci], 360.0)
            ColMode.ANGLE_RAD -> wrap(out[ci], 2 * PI)
            else -> {}
        }
        for (g in specs.filter { it.mode == ColMode.QUAT }.map { it.group }.distinct()) {
            val members = specs.indices.filter { specs[it].mode == ColMode.QUAT && specs[it].group == g }
            if (members.size != 4) continue
            for (k in 0 until n) {
                var s = 0.0
                for (m in members) s += out[m][k] * out[m][k]
                val norm = sqrt(s)
                if (norm > 1e-12) for (m in members) out[m][k] /= norm
            }
        }
        return out
    }

    /** Windowed sinc (Blackman), cutoff in Hz, support |d| <= half (s). The constant factor cancels in the normalization. */
    internal fun kernel(d: Double, cutoff: Double, half: Double): Double {
        val x = d / half
        if (abs(x) > 1) return 0.0
        val a = 2 * cutoff * d
        val sinc = if (abs(a) < 1e-12) 1.0 else sin(PI * a) / (PI * a)
        val win = 0.42 + 0.5 * cos(PI * x) + 0.08 * cos(2 * PI * x)
        return sinc * win
    }

    internal fun unwrap(x: DoubleArray, period: Double): DoubleArray {
        val y = x.copyOf()
        var offset = 0.0
        for (i in 1 until y.size) {
            if (x[i].isNaN() || x[i - 1].isNaN()) { y[i] = x[i] + offset; continue }
            val d = x[i] - x[i - 1]
            if (d > period / 2) offset -= period else if (d < -period / 2) offset += period
            y[i] = x[i] + offset
        }
        return y
    }

    internal fun wrap(x: DoubleArray, period: Double) {
        for (i in x.indices) if (!x[i].isNaN()) {
            var v = (x[i] + period / 2) % period
            if (v < 0) v += period
            x[i] = v - period / 2
        }
    }

    //------------------------------------------------------------------ writing
    /** Decimals that write k / hz exactly (100 Hz: 2, 200 Hz: 3), at most 6. */
    internal fun timeDecimals(hz: Double): Int {
        var p = 1.0
        for (d in 0..6) { val x = p / hz; if (abs(x - Math.rint(x)) < 1e-9) return d; p *= 10 }
        return 6
    }

    private fun writeTable(f: File, names: List<String>, cols: List<DoubleArray>, hz: Double) {
        val n = cols.firstOrNull()?.size ?: 0
        val td = timeDecimals(hz)
        val tScale = POW10[td]
        f.bufferedWriter(Charsets.US_ASCII, 1 shl 16).use { w ->
            w.write("sample,t_s"); for (nm in names) { w.write(","); w.write(nm) }; w.write("\n")
            val sb = StringBuilder(32 + 14 * names.size)
            for (k in 0 until n) {
                sb.setLength(0)
                sb.append(k).append(',')
                //k / hz with td decimals, from integers (no rounding drift: 100 Hz sample 100 is exactly 1.00)
                appendScaled(sb, Math.round(k * tScale / hz), td)
                for (c in cols) { sb.append(','); appendFixed(sb, c[k], 7) }
                sb.append('\n')
                w.append(sb)
            }
        }
    }

    /** all_accel.csv: the accelerometer columns of every synced file side by side, read back row by row. */
    private fun mergeColumns(f: File, cols: List<Triple<File, Int, String>>) {
        val files = cols.map { it.first }.distinct()
        val readers = files.map { it.bufferedReader(Charsets.US_ASCII, 1 shl 16) }
        try {
            readers.forEach { it.readLine() }
            f.bufferedWriter(Charsets.US_ASCII, 1 shl 16).use { w ->
                w.write("sample,t_s"); for (c in cols) { w.write(","); w.write(c.third) }; w.write("\n")
                val sb = StringBuilder(256)
                val parts = arrayOfNulls<List<String>>(files.size)
                while (true) {
                    var done = false
                    for ((i, r) in readers.withIndex()) { val line = r.readLine(); if (line == null) { done = true; break }; parts[i] = line.split(',') }
                    if (done) break
                    sb.setLength(0)
                    val first = parts[0]!!
                    sb.append(first[0]).append(',').append(first[1])
                    for (c in cols) { sb.append(','); sb.append(parts[files.indexOf(c.first)]!!.getOrElse(c.second) { "NaN" }) }
                    sb.append('\n')
                    w.append(sb)
                }
            }
        } finally { readers.forEach { try { it.close() } catch (_: Exception) {} } }
    }

    private val POW10 = DoubleArray(10).also { p -> p[0] = 1.0; for (i in 1 until p.size) p[i] = p[i - 1] * 10 }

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
        val seen = HashMap<String, Int>()
        return names.map { nm -> val c = (seen[nm] ?: 0) + 1; seen[nm] = c; if (c == 1) nm else "${nm}_$c" }
    }

    private fun safe(s: String) = s.replace(Regex("[^A-Za-z0-9_-]"), "_")

    private fun fmt(v: Double): String = if (v == Math.rint(v)) v.toLong().toString() else v.toString()

    private class DoubleList {
        private var a = DoubleArray(1024)
        var size = 0; private set
        fun add(v: Double) { if (size == a.size) a = a.copyOf(size * 2); a[size++] = v }
        fun toArray() = a.copyOf(size)
    }

    private val INFO = """
        |Synchronized files (Triple Recorder)
        |
        |Every device of the session on ONE time grid: column "sample" counts 0, 1, 2 ... and t_s = sample / rate
        |(at 100 Hz: sample 100 = 1.00 s, sample 200 = 2.00 s). Sample 0 is the same instant in every file: the first
        |moment at which every device had recorded data, so every file starts at 0 and all have the same number of rows.
        |
        |How: each device records on its own clock (Yost sensors and the ring near 100 Hz, this phone's sensors at
        |125 Hz when 100 is asked), and every raw file is timed on the session clock (t_s from the Record press). Each
        |column is resampled from its real sample times onto the grid with a band-limited (windowed-sinc) kernel; this
        |keeps the band the devices measure flat and stops a faster source from aliasing. Quaternions stay unit and
        |sign-continuous, angles are unwrapped and wrapped back, counts and states take the nearest sample.
        |
        |The raw files (raw/) are exactly as recorded and remain the reference; these are derived from them.
        |all_accel.csv puts the acceleration of every device side by side (g), one column per axis.
        |markers.csv (if any marks were made) gives each mark's session time, synced time and sample.
        |""".trimMargin()
}
