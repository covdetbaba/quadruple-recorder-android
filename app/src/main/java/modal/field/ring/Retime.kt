package modal.field.ring

import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The re-timing of [RingFiles.retime] (same segments, same fit, same output, byte for byte), done in
 * two streaming passes. RingFiles.retime holds every row as split strings, about 1 kB per row: a
 * 30 min recording at 100 Hz (180 000 rows) would need more than the app's heap, and an
 * OutOfMemoryError while saving would end the whole app (and every other device's download).
 *
 * Pass 1 keeps two numbers per buffered sample (seq, rx_t_s) and fits each segment. Pass 2 rewrites
 * accel.csv line by line into a temporary file, which then replaces the original in one move, so a
 * failure part way leaves the original untouched.
 *
 * One small difference: burst ends are found by comparing rx_t_s as numbers, the original compares
 * the text. Both give the same answer for the "%.3f" text RingFiles writes.
 */
internal object Retime {
    private class Fit(val start: Int, val end: Int, val a: Double, val rate: Double)

    /**
     * Re-time [f] (accel.csv) in place; returns the segments, empty when there was nothing to re-time.
     * [maxDelayS], when given, receives in [0] the longest arrival delay of a sample behind the fitted
     * timeline of its segment (seconds; only segments long enough to be fitted). The ring's send queue
     * holds about 2.5 s of samples: a delay beyond that means the queue overflowed while the Bluetooth
     * link was starved, and samples were lost even if the sample numbers show no jump.
     */
    fun run(f: File, wallAtT0Ms: Long, nominalHz: Double = Protocol.ODR_HZ, maxDelayS: DoubleArray? = null): List<RingFiles.Segment> {
        if (!f.exists()) return emptyList()
        //---- pass 1: seq and rx of every buffered sample (slot >= 0)
        var header = ""
        var lineCount = 0
        var iT = -1; var iU = -1; var iIso = -1; var iSeq = -1; var iSlot = -1; var iRx = -1
        var seqs = LongArray(4096)
        var rxs = DoubleArray(4096)
        var m = 0
        f.bufferedReader().use { r ->
            while (true) {
                val line = r.readLine() ?: break
                lineCount++
                if (lineCount == 1) {
                    header = line
                    val head = line.split(',')
                    iT = head.indexOf("t_s"); iU = head.indexOf("unix_ms"); iIso = head.indexOf("time_iso")
                    iSeq = head.indexOf("seq"); iSlot = head.indexOf("slot"); iRx = head.indexOf("rx_t_s")
                    if (listOf(iT, iU, iIso, iSeq, iSlot, iRx).any { it < 0 }) return emptyList()
                    continue
                }
                if (line.isBlank()) continue
                val c = line.split(',')
                if (c[iSlot].toInt() < 0) continue
                if (m == seqs.size) { seqs = seqs.copyOf(m * 2); rxs = rxs.copyOf(m * 2) }
                seqs[m] = c[iSeq].toLong()
                rxs[m] = c[iRx].toDouble()
                m++
            }
        }
        if (lineCount < 3 || m == 0) return emptyList()

        //---- segments: break at pauses over 1.3 s between bursts and wherever seq does not step by one
        val starts = ArrayList<Int>()
        var prevRx = Double.NaN
        var prevSeq = Long.MIN_VALUE
        for (j in 0 until m) {
            val rx = rxs[j]; val sq = seqs[j]
            if (j == 0 || (rx != prevRx && rx - prevRx > 1.3) || sq != prevSeq + 1) starts.add(j)
            prevRx = rx; prevSeq = sq
        }
        val fits = ArrayList<Fit>()
        val out = ArrayList<RingFiles.Segment>()
        for ((k, s) in starts.withIndex()) {
            val e = if (k + 1 < starts.size) starts[k + 1] else m
            //newest sample of each burst: last row of each run of equal rx
            val pts = ArrayList<Pair<Double, Double>>()                  //(seq, rx)
            for (j in s until e) {
                val last = j == e - 1 || rxs[j + 1] != rxs[j]
                if (last) pts.add(seqs[j].toDouble() to rxs[j])
            }
            val span = pts.last().second - pts.first().second
            var rate = nominalHz; var fitted = false
            var a = pts.sumOf { it.second - it.first / rate } / pts.size
            if (span >= 4.0 && pts.size >= 10) {
                //lower edge: Bluetooth only ever delays a burst, so fit the least-delayed 30 % (refit 4 times)
                var use: List<Pair<Double, Double>> = pts
                var fit: Pair<Double, Double>? = null                   //(intercept, seconds per sample)
                repeat(4) {
                    val g = lineFit(use) ?: return@repeat
                    fit = g
                    use = pts.sortedBy { it.second - (g.first + g.second * it.first) }.take(maxOf(6, pts.size * 3 / 10))
                }
                fit = lineFit(use) ?: fit
                val g = fit
                //the chip's clock is within a few % of nominal; a fit further off comes from late bursts at the start
                if (g != null && g.second > 0 && 1 / g.second in (0.97 * nominalHz)..(1.03 * nominalHz)) { rate = 1 / g.second; a = g.first; fitted = true }
                else a = pts.minOf { it.second - it.first / rate }      //nominal rate on the least-delayed burst
            }
            fits.add(Fit(s, e, a, rate))
            if (fitted && maxDelayS != null && maxDelayS.isNotEmpty()) {
                for (j in s until e) {
                    val d = rxs[j] - (a + seqs[j].toDouble() / rate)
                    if (d > maxDelayS[0]) maxDelayS[0] = d
                }
            }
            out.add(RingFiles.Segment(a + seqs[s].toDouble() / rate, a + seqs[e - 1].toDouble() / rate, e - s, rate, fitted))
        }

        //---- pass 2: rewrite into a temporary file, then move it over the original
        val iso = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS", Locale.US)
        val tmp = File(f.parentFile, f.name + ".retime")
        try {
            var j = 0
            var seg = 0
            f.bufferedReader().use { r ->
                tmp.bufferedWriter().use { w ->
                    r.readLine()
                    w.write(header); w.write("\n")
                    while (true) {
                        val line = r.readLine() ?: break
                        if (line.isBlank()) continue
                        val c = line.split(',')
                        if (c[iSlot].toInt() < 0 || j >= m) { w.write(line); w.write("\n"); continue }
                        while (j >= fits[seg].end) seg++
                        val g = fits[seg]
                        val t = g.a + seqs[j].toDouble() / g.rate
                        val unix = wallAtT0Ms + Math.round(t * 1000)
                        val row = c.toMutableList()
                        row[iT] = String.format(Locale.US, "%.3f", t)
                        row[iU] = unix.toString()
                        row[iIso] = iso.format(Date(unix))
                        w.write(row.joinToString(","))
                        w.write("\n")
                        j++
                    }
                }
            }
            try {
                Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (e: AtomicMoveNotSupportedException) {
                Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } catch (e: Throwable) {
            tmp.delete()
            throw e
        }
        return out
    }

    /** Least-squares line y = a + b x through (x, y) points; null if degenerate. */
    private fun lineFit(p: List<Pair<Double, Double>>): Pair<Double, Double>? {
        if (p.size < 2) return null
        val mx = p.sumOf { it.first } / p.size; val my = p.sumOf { it.second } / p.size
        val sxx = p.sumOf { (it.first - mx) * (it.first - mx) }
        if (sxx <= 0) return null
        val b = p.sumOf { (it.first - mx) * (it.second - my) } / sxx
        return (my - b * mx) to b
    }
}
