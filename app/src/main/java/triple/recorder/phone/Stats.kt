package triple.recorder.phone

import kotlin.math.max
import kotlin.math.roundToLong

/**
 * Timing quality of one stream after a recording.
 * Intervals are counted in whole microseconds (rounded): a gap is an interval longer than
 * [IntervalStats.GAP_FACTOR] x the median interval.
 */
class StreamQuality(
    val samples: Long,
    /** Timestamps of the first and last sample (ns, elapsedRealtimeNanos base). */
    val firstNs: Long,
    val lastNs: Long,
    /** (samples - 1) / (last - first): the mean rate over the whole recording. */
    val rateHz: Double,
    val medianUs: Long,
    val gapThresholdUs: Double,
    val gaps: Long,
    /** Samples missing inside the gaps, estimated as round(interval / median) - 1 per gap. */
    val missing: Long,
    val longestNs: Long,
    /** Timestamp of the sample before the longest interval. */
    val longestAtNs: Long,
    /** Intervals with a timestamp earlier than the one before it (should be 0). */
    val backwards: Long,
    /** The largest gaps, largest first: (interval ns, timestamp of the sample before it). */
    val largestGaps: List<Pair<Long, Long>>,
) {
    val durationS: Double get() = if (samples > 1) (lastNs - firstNs) / 1e9 else 0.0
}

/**
 * Builds [StreamQuality] one timestamp at a time on the writer thread, in constant memory:
 * a histogram of 1 us bins up to 100 ms gives the exact median and gap count, longer intervals
 * (rare: real gaps, or a sensor slower than 10 Hz) are kept one by one.
 */
class IntervalStats {
    companion object {
        const val HIST_US = 100_000
        const val GAP_FACTOR = 1.8
        private const val TOP = 12
    }

    var count = 0L; private set
    var firstNs = 0L; private set
    var lastNs = 0L; private set
    private var hist: IntArray? = null
    private var over = LongArray(16)
    private var overN = 0
    private var backwards = 0L
    private var longestNs = 0L
    private var longestAtNs = 0L
    private val topNs = LongArray(TOP)
    private val topAt = LongArray(TOP)
    private var topN = 0
    private var topMin = 0

    fun add(tNs: Long) {
        if (count == 0L) { firstNs = tNs; lastNs = tNs; count = 1; return }
        val at = lastNs
        val dt = tNs - at
        lastNs = tNs
        count++
        if (dt < 0) { backwards++; return }
        val us = (dt + 500) / 1000
        if (us < HIST_US) {
            val h = hist ?: IntArray(HIST_US).also { hist = it }
            h[us.toInt()]++
        } else {
            if (overN == over.size) over = over.copyOf(overN * 2)
            over[overN++] = us
        }
        if (dt > longestNs) { longestNs = dt; longestAtNs = at }
        keepTop(dt, at)
    }

    private fun keepTop(dt: Long, at: Long) {
        if (topN < TOP) {
            topNs[topN] = dt; topAt[topN] = at; topN++
            if (topN == TOP) findMin()
            return
        }
        if (dt <= topNs[topMin]) return
        topNs[topMin] = dt; topAt[topMin] = at
        findMin()
    }

    private fun findMin() {
        var m = 0
        for (i in 1 until topN) if (topNs[i] < topNs[m]) m = i
        topMin = m
    }

    fun quality(): StreamQuality {
        val intervals = count - 1 - backwards
        val rate = if (count > 1 && lastNs > firstNs) (count - 1) * 1e9 / (lastNs - firstNs) else 0.0
        if (intervals <= 0) {
            return StreamQuality(count, firstNs, lastNs, rate, 0, 0.0, 0, 0, longestNs, longestAtNs, backwards, emptyList())
        }
        //lower median of the intervals
        val k = (intervals - 1) / 2
        var acc = 0L
        var median = -1L
        hist?.let { h ->
            for (b in h.indices) {
                acc += h[b]
                if (acc > k) { median = b.toLong(); break }
            }
        }
        val sortedOver = over.copyOf(overN).also { it.sort() }
        if (median < 0) median = sortedOver[(k - acc).toInt()]
        val unit = max(median, 1L)
        val thr = GAP_FACTOR * unit
        var gaps = 0L
        var missing = 0L
        fun gap(us: Long, n: Long) {
            if (us <= thr) return
            gaps += n
            missing += n * max(1L, (us.toDouble() / unit).roundToLong() - 1)
        }
        hist?.let { h -> for (b in h.indices) if (h[b] > 0) gap(b.toLong(), h[b].toLong()) }
        for (us in sortedOver) gap(us, 1)
        val largest = (0 until topN)
            .filter { (topNs[it] + 500) / 1000 > thr }
            .sortedByDescending { topNs[it] }
            .map { topNs[it] to topAt[it] }
        return StreamQuality(count, firstNs, lastNs, rate, median, thr, gaps, missing, longestNs, longestAtNs, backwards, largest)
    }
}
