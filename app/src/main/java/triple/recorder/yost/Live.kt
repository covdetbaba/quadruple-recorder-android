package triple.recorder.yost

/**
 * The newest live-chart readings (three values each) of one sensor and channel, identified by
 * [key]. Written by the poller thread and read by the screen. A reading for another key starts it
 * afresh, so the chart never mixes two sensors or two channels.
 */
class LiveBuffer(private val cap: Int = 2048) {
    private val t = LongArray(cap)
    private val v = Array(3) { FloatArray(cap) }
    private var head = 0          //next slot to write
    private var n = 0
    @Volatile var key = ""
        private set

    @Synchronized fun add(key: String, tMs: Long, x: FloatArray) {
        if (key != this.key) { this.key = key; n = 0; head = 0 }
        t[head] = tMs
        for (c in 0 until 3) v[c][head] = x[c]
        head = (head + 1) % cap
        if (n < cap) n++
    }

    @Synchronized fun clear() { n = 0; head = 0; key = "" }

    /** Copy up to max newest readings, oldest first, one array per channel. Returns how many were copied. */
    @Synchronized fun snapshot(key: String, max: Int, out: Array<FloatArray>): Int {
        if (key != this.key || out.isEmpty()) return 0
        var k = minOf(max, n)
        for (o in out) k = minOf(k, o.size)
        if (k <= 0) return 0
        val start = (head - k + cap) % cap
        for (c in 0 until minOf(3, out.size)) for (i in 0 until k) out[c][i] = v[c][(start + i) % cap]
        return k
    }

    /** Readings per second over the last 3 s (0 when stale or unknown). */
    @Synchronized fun rateHz(key: String, nowMs: Long): Double {
        if (key != this.key || n < 2) return 0.0
        val newest = t[(head - 1 + cap) % cap]
        if (nowMs - newest > 3000) return 0.0
        var count = 0
        var oldest = newest
        for (i in 1..n) {
            val tt = t[(head - i + cap) % cap]
            if (newest - tt > 3000) break
            count++
            oldest = tt
        }
        return if (count < 2 || newest == oldest) 0.0 else (count - 1) * 1000.0 / (newest - oldest)
    }

    @Synchronized fun ageMs(key: String, nowMs: Long): Long =
        if (key != this.key || n == 0) Long.MAX_VALUE else maxOf(0L, nowMs - t[(head - 1 + cap) % cap])
}
