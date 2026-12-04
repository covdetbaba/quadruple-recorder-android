package triple.recorder.ring

import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The re-timing of [RingFiles.retime] (same segments, same fit, same output), done in two streaming
 * passes, with t_s written to 1 us (6 decimals) instead of 1 ms: the times lie on the fitted timeline
 * a + seq / rate, and the synchronizer resamples from them (1 ms steps would add up to +-0.5 ms of
 * timing noise, -27 dB of the signal at 25 Hz). RingFiles.retime holds every row as split strings, about 1 kB per row: a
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
     * Re-time [f] (accel.csv) in place. Returns the segments, empty when there was nothing to re-time.
     * [maxDelayS], when given, receives in [0] the longest arrival delay of a sample behind the fitted
     * timeline of its segment (in seconds, only for segments long enough to be fitted). The ring's send queue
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

        //---- segments: break wherever seq does not step by one. A pause in the ARRIVALS (Bluetooth busy) is not
        //a break by itself: the ring keeps its samples queued and sends them afterwards (Stage H catches up), and
        //seq tells whether any went missing. A pause over 1.3 s is a break only if the samples after it no longer
        //fit the timeline before it: samples lost at the source with no jump in seq (a chip buffer that
        //overflowed) would put the later samples on a timeline shifted later.
        val runs = ArrayList<Int>()
        var prevSeq = Long.MIN_VALUE
        for (j in 0 until m) {
            if (j == 0 || seqs[j] != prevSeq + 1) runs.add(j)
            prevSeq = seqs[j]
        }
        val starts = ArrayList<Int>()
        for ((k, s) in runs.withIndex()) {
            val e = if (k + 1 < runs.size) runs[k + 1] else m
            starts.add(s)
            var segStart = s
            for (c in (s + 1 until e).filter { rxs[it] - rxs[it - 1] > 1.3 }) {
                //the timeline of the part before the pause (or, if that is too short, of the part after it)
                val g = lowerEdge(segStart, c, seqs, rxs, nominalHz) ?: lowerEdge(c, e, seqs, rxs, nominalHz)
                val judgeEnd = minOf(e, c + JUDGE_SAMPLES)
                if (g == null || judgeEnd - c < MIN_AFTER_SAMPLES) { starts.add(c); segStart = c; continue }   //cannot tell: a gap
                fun r(j: Int) = rxs[j] - (g.first + g.second * seqs[j])
                var before = Double.MAX_VALUE
                for (j in segStart until c) before = minOf(before, r(j))
                var after = Double.MAX_VALUE
                for (j in c until judgeEnd) after = minOf(after, r(j))
                if (after - before > SHIFT_S) { starts.add(c); segStart = c }
            }
        }
        starts.sort()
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
                //the chip's clock is within a few % of nominal. A fit further off comes from late bursts at the start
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
                        row[iT] = String.format(Locale.US, "%.6f", t)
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

    /**
     * Judging a pause: up to [JUDGE_SAMPLES] samples after it (20 s at 100 Hz), up to the next seq jump, are compared
     * with the samples before it, both against one fitted timeline (that of the part before the pause, or that of the
     * part after it when the part before cannot be fitted). The app cannot tell, and counts the pause as a gap, when
     * fewer than [MIN_AFTER_SAMPLES] samples follow it up to the next seq jump or the end (a count, not a time: 5 s at
     * 100 Hz, 10 s at 50 Hz, 20 s at 25 Hz, 40 s at 12.5 Hz), or when no timeline can be fitted before or after it.
     * A shift later by more than 0.25 s means samples were lost at the source (a lost lap of the ring's buffer is
     * 0.82 s).
     */
    private const val JUDGE_SAMPLES = 2000
    private const val MIN_AFTER_SAMPLES = 500
    private const val SHIFT_S = 0.25

    /**
     * The lower edge of a run (seq -> arrival time), as the segment fit below does it: Bluetooth only delays,
     * so the least-delayed 30 % of the bursts lie on the timeline. Null if it cannot be fitted or the rate
     * is not within 3 % of nominal. Returns (intercept, seconds per sample).
     */
    private fun lowerEdge(s: Int, e: Int, seqs: LongArray, rxs: DoubleArray, nominalHz: Double): Pair<Double, Double>? {
        val pts = ArrayList<Pair<Double, Double>>()
        for (j in s until e) if (j == e - 1 || rxs[j + 1] != rxs[j]) pts.add(seqs[j].toDouble() to rxs[j])
        if (pts.size < 10 || pts.last().second - pts.first().second < 4.0) return null
        var use: List<Pair<Double, Double>> = pts
        var fit: Pair<Double, Double>? = null
        repeat(4) {
            val g = lineFit(use) ?: return@repeat
            fit = g
            use = pts.sortedBy { it.second - (g.first + g.second * it.first) }.take(maxOf(6, pts.size * 3 / 10))
        }
        val g = lineFit(use) ?: fit ?: return null
        return if (g.second > 0 && 1 / g.second in (0.97 * nominalHz)..(1.03 * nominalHz)) g else null
    }

    /** Least-squares line y = a + b x through (x, y) points. Returns null if degenerate. */
    private fun lineFit(p: List<Pair<Double, Double>>): Pair<Double, Double>? {
        if (p.size < 2) return null
        val mx = p.sumOf { it.first } / p.size; val my = p.sumOf { it.second } / p.size
        val sxx = p.sumOf { (it.first - mx) * (it.first - mx) }
        if (sxx <= 0) return null
        val b = p.sumOf { (it.first - mx) * (it.second - my) } / sxx
        return (my - b * mx) to b
    }
}
