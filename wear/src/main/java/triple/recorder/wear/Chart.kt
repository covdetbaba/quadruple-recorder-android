package triple.recorder.wear

import triple.recorder.link.Live
import triple.recorder.link.WatchLink
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

/**
 * Keeps every k-th event of a stream for the phone's chart. k comes from the event rate measured on the
 * timestamps (re-measured every 50 events) and the wanted point rate, because the rate Android delivers can
 * differ from the rate asked. Before the first measurement [guessRateHz] stands in.
 *
 * One thread only (the sensor thread).
 */
class Thinner(private val wantHz: Double, guessRateHz: Double) {
    private var k = kFor(guessRateHz)
    private var n = 0L
    private var firstNs = 0L
    private var lastNs = 0L

    /** True when the event at [tNs] becomes a chart point. */
    fun take(tNs: Long): Boolean {
        if (n == 0L) firstNs = tNs
        lastNs = tNs
        n++
        if (n % 50 == 0L && lastNs > firstNs) k = kFor((n - 1) * 1e9 / (lastNs - firstNs))
        return (n - 1) % k == 0L
    }

    private fun kFor(rateHz: Double): Long =
        if (!(wantHz > 0) || !rateHz.isFinite() || rateHz <= 0) 1L else max(1L, (rateHz / wantHz).roundToLong())
}

/**
 * Chart points waiting to go to the phone as one [Live] message. The sensor thread adds, the link thread
 * takes about every 200 ms. When the link is slow, the oldest points go first ([CAP] at most), because the
 * chart only needs the latest ones.
 */
class LiveBuffer {
    companion object {
        const val CAP = 250
        private const val MAX_WIDTH = 6
    }

    private var stream = -1
    private var width = 0
    private val t = LongArray(CAP)
    private val v = FloatArray(CAP * MAX_WIDTH)
    private var n = 0

    /** One point: [width] values of [values], missing ones as NaN. A new stream or width drops what is waiting. */
    @Synchronized
    fun add(stream: Int, width: Int, tNs: Long, values: FloatArray) {
        val w = min(width, MAX_WIDTH)
        if (stream != this.stream || w != this.width) { this.stream = stream; this.width = w; n = 0 }
        if (n == CAP) {
            System.arraycopy(t, 1, t, 0, CAP - 1)
            System.arraycopy(v, w, v, 0, (CAP - 1) * w)
            n--
        }
        t[n] = tNs
        val base = n * w
        val m = min(w, values.size)
        for (j in 0 until m) v[base + j] = values[j]
        for (j in m until w) v[base + j] = Float.NaN
        n++
    }

    /** Everything waiting as one message, or null when nothing waits. */
    @Synchronized
    fun take(): Live? {
        if (n == 0) return null
        val live = Live(WatchLink.VERSION, stream, width, t.copyOf(n), v.copyOf(n * width))
        n = 0
        return live
    }

    @Synchronized
    fun clear() { n = 0 }
}
