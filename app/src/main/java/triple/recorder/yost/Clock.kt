package triple.recorder.yost

import java.util.Locale

/**
 * One measurement of a sensor's clock against the session clock, NTP style: the phone reads its
 * own time t1, asks the sensor for its timestamp ts, and reads t2. The sensor answered somewhere in
 * between, so ts belongs to the session time (t1 + t2) / 2 within +-(t2 - t1) / 2. Of several
 * tries the one with the shortest round trip is kept.
 *
 * @param offsetUs sensor clock minus session time, microseconds
 * @param atUs     session time of the measurement, microseconds (0 = start of the recording)
 * @param rttUs    round trip of the kept try, microseconds
 * @param samples  tries that got an answer
 */
class ClockSync(val offsetUs: Long, val atUs: Long, val rttUs: Long, val samples: Int) {
    fun text(): String = String.format(Locale.US, "%+d us at t = %.3f s (round trip %.1f ms, shortest of %d)",
        offsetUs, atUs / 1e6, rttUs / 1e3, samples)
}

/**
 * Maps a sensor timestamp to session time. With a measurement at the start (o1 at m1) and one
 * at the stop (o2 at m2) the offset is taken to change linearly (a clock that runs fast or slow
 * by k = (o2 - o1) / (m2 - m1)): ts = t + o1 + k (t - m1), so t = (ts - o1 + k m1) / (1 + k).
 * With only the start measurement the offset is constant. With no measurement the sensor's clock is
 * taken as set (it was set to the session time at Record).
 *
 * The interpolated offset is a weighted mean of the two measured ones, so its error stays within
 * theirs (half a round trip each) at every moment: over a short recording the slope can look
 * large from measurement noise alone, and that is harmless. Only a change of offset that drift
 * plus measurement error cannot explain (a clock that restarted) makes the stop measurement unusable.
 */
class ClockFit(val start: ClockSync?, end: ClockSync?) {
    /** The stop measurement, if it is usable for a drift estimate. */
    val end: ClockSync?
    /** Drift as a fraction (1e-6 = 1 ppm), or 0 when not measured. */
    val k: Double
    /** Why the stop measurement was not used, or null. */
    val endIgnored: String?

    init {
        var why: String? = null
        var e = end
        if (start == null || e == null) { if (start != null && end == null) why = "no measurement at the stop"; e = null }
        else if (e.atUs - start.atUs < MIN_SPAN_US) { why = "the start and stop measurements are too close together"; e = null }
        else {
            val change = (e.offsetUs - start.offsetUs).toDouble()
            val span = (e.atUs - start.atUs).toDouble()
            val noise = (start.rttUs + e.rttUs) / 2.0
            if (Math.abs(change) > MAX_DRIFT * span + noise) {
                why = String.format(Locale.US, "its offset changed by %.1f ms, more than clock drift and measurement error explain (the clock may have restarted)", change / 1e3)
                e = null
            }
        }
        this.end = e
        this.endIgnored = why
        k = if (start != null && e != null) (e.offsetUs - start.offsetUs).toDouble() / (e.atUs - start.atUs) else 0.0
    }

    val driftPpm: Double? get() = if (end != null) k * 1e6 else null

    /** Worst-case error of t_s against the session clock, microseconds (half the larger round trip), or null if not measured. */
    val uncertaintyUs: Long? get() = start?.let { s -> maxOf(s.rttUs, end?.rttUs ?: 0L) / 2 }

    fun sessionUs(ts: Long): Double {
        val a = start ?: return ts.toDouble()
        return (ts - a.offsetUs + k * a.atUs) / (1 + k)
    }

    companion object {
        /** Under a second apart the drift cannot be told from the measurement noise. */
        const val MIN_SPAN_US = 1_000_000L
        /** Quartz clocks are within ~100 ppm. A change well beyond that (and the measurement error) is a restarted clock. */
        const val MAX_DRIFT = 1e-3
    }
}
