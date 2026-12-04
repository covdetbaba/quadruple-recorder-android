package triple.recorder.phone

import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToLong

/** Sensor event timestamps should be on SystemClock.elapsedRealtimeNanos(). This object checks it. */
object ClockCheck {
    const val LIMIT_NS = 1_000_000_000L

    /**
     * Offset to add to a sensor's timestamps, from its first event: 0 when the timestamp is within
     * 1 s of elapsedRealtimeNanos() at delivery (the normal case: same clock, a few ms of latency),
     * otherwise the measured difference (a phone on another clock, and the offset includes the latency).
     */
    fun offset(eventNs: Long, nowNs: Long): Long {
        val d = nowNs - eventNs
        return if (abs(d) <= LIMIT_NS) 0L else d
    }
}

/** Words and numbers for the screen, session.txt and info.txt. */
object PhoneText {
    private val samsungSeries = Regex("^SM-([AMF])(\\d{2})\\d")

    /** "Galaxy A26" for SM-A266M (Samsung A, M and F series), otherwise the model as Android gives it. */
    fun readableModel(manufacturer: String?, model: String?): String {
        val m = model?.trim().orEmpty()
        if (m.isEmpty()) return manufacturer?.trim()?.ifEmpty { null } ?: "Phone"
        samsungSeries.find(m)?.let { return "Galaxy ${it.groupValues[1]}${it.groupValues[2]}" }
        return m
    }

    /** "500" for 499.98, "12.5" for 12.5: rates as people say them. */
    fun hz(v: Double): String {
        if (!v.isFinite() || v <= 0) return "0"
        val r = v.roundToLong()
        return if (abs(v - r) < 0.05 || v >= 100) r.toString() else String.format(Locale.US, "%.1f", v)
    }

    fun f(v: Double, dec: Int): String = String.format(Locale.US, "%.${dec}f", v)

    /** Seconds from time zero, 3 decimals. */
    fun t(ns: Long, t0: Long): String = f((ns - t0) / 1e9, 3)

    /** "accel 499.9 Hz · gyro 500.0 Hz · orientation 100.0 Hz · 0 gaps". */
    fun summary(results: List<StreamResult>, failure: String? = null): String {
        if (results.isEmpty()) return "no phone sensor"
        val gaps = results.filter { !it.derived }.sumOf { it.quality.gaps }
        val skipped = results.filter { it.derived }.sumOf { it.quality.gaps }
        val parts = results.map { "${it.spec.stream.key} ${f(it.quality.rateHz, 1)} Hz" }.toMutableList()
        parts.add(if (gaps == 1L) "1 gap" else "$gaps gaps")
        if (skipped > 0) parts.add("orientation skipped $skipped update(s)")
        val empty = results.filter { it.quality.samples == 0L }
        if (empty.isNotEmpty()) parts.add("no data: " + empty.joinToString(", ") { it.spec.stream.key })
        if (failure != null || results.any { it.error != null }) parts.add("WRITE ERROR")
        else if (results.any { it.unwritten > 0 || it.rows != it.quality.samples }) parts.add("ROWS MISSING")
        return parts.joinToString(" · ")
    }

    /** The timing lines of one stream for info.txt (times in s from time zero). */
    fun qualityLines(r: StreamResult, t0: Long): List<String> {
        val q = r.quality
        val out = ArrayList<String>()
        if (q.samples == 0L) {
            out.add("samples 0: this sensor delivered nothing")
            return out
        }
        out.add("measured ${f(q.rateHz, 2)} Hz over ${f(q.durationS, 3)} s, samples ${q.samples}, rows written ${r.rows}, " +
            "t_s ${t(q.firstNs, t0)} .. ${t(q.lastNs, t0)}")
        out.add("median interval ${f(q.medianUs / 1000.0, 3)} ms, gaps (interval > ${IntervalStats.GAP_FACTOR} x median = " +
            "${f(q.gapThresholdUs / 1000.0, 3)} ms) ${q.gaps}" + (if (q.gaps > 0) ", about ${q.missing} samples missing" else "") +
            ", longest interval ${f(q.longestNs / 1e6, 3)} ms at t = ${t(q.longestAtNs, t0)} s")
        if (q.largestGaps.isNotEmpty()) {
            out.add("largest gaps: " + q.largestGaps.take(8).joinToString(", ") { (dt, at) -> "${f(dt / 1e6, 1)} ms at t = ${t(at, t0)} s" })
        }
        if (q.backwards > 0) out.add("decreasing timestamps: ${q.backwards} (kept in file order)")
        if (r.lateDrops > 0) out.add("events after the stop, not written: ${r.lateDrops}")
        if (r.unwritten > 0) out.add("samples that never reached the file: ${r.unwritten}")
        r.error?.let { out.add("ERROR: $it") }
        if (r.derived && q.gaps > 0) out.add("the gaps above are updates Android's sensor fusion skipped. Orientation is computed, not measured, " +
            "and the accelerometer and gyroscope it is computed from are recorded in full")
        out.add("result: " + if (r.lossless) (if (r.derived) "complete (every update Android delivered is in the file)" else "lossless") else "NOT lossless")
        return out
    }
}
