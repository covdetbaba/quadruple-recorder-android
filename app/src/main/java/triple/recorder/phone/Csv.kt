package triple.recorder.phone

/** Standard gravity: Android's accelerometers report m/s^2, the files are in g. */
const val G = 9.80665

/** The phone's streams and their files. [short] is the word on the device card. */
enum class PhoneStream(val key: String, val label: String, val fileName: String, val short: String) {
    ACCEL("accel", "accelerometer", "accel.csv", "accel"),
    GYRO("gyro", "gyroscope", "gyro.csv", "gyro"),
    ORIENTATION("orientation", "orientation", "orientation.csv", "orient"),
    MAG("mag", "magnetometer", "mag.csv", "mag"),
}

/**
 * One file's layout. [extra]: accelerometer / gyroscope = uncalibrated (bias / drift columns follow),
 * orientation = rotation vector with compass (heading accuracy column follows), unused for mag.
 */
class StreamSpec(val stream: PhoneStream, val extra: Boolean = false) {
    /** Floats kept per sample in the buffer (orientation: qx, qy, qz, qw or NaN, accuracy or NaN). */
    val width: Int = when (stream) {
        PhoneStream.ACCEL, PhoneStream.GYRO -> if (extra) 6 else 3
        PhoneStream.ORIENTATION -> 5
        PhoneStream.MAG -> 3
    }

    val header: String = when (stream) {
        PhoneStream.ACCEL -> "t_s,x_g,y_g,z_g" + if (extra) ",bias_x_g,bias_y_g,bias_z_g" else ""
        PhoneStream.GYRO -> "t_s,x_rad_s,y_rad_s,z_rad_s" + if (extra) ",drift_x_rad_s,drift_y_rad_s,drift_z_rad_s" else ""
        PhoneStream.ORIENTATION -> "t_s,qw,qx,qy,qz,yaw_deg,pitch_deg,roll_deg" + if (extra) ",heading_accuracy_deg" else ""
        PhoneStream.MAG -> "t_s,x_uT,y_uT,z_uT"
    }

    override fun toString() = stream.key + if (extra) "+" else ""
}

/**
 * A reusable line of text. Numbers are formatted by hand (fixed decimals, no Locale) because
 * String.format is slow and allocates, and the writer formats up to a few thousand rows a second.
 */
class Line(capacity: Int = 256) {
    var buf = CharArray(capacity); private set
    var len = 0; private set

    companion object {
        private val POW10 = LongArray(19).also { p -> p[0] = 1; for (i in 1 until p.size) p[i] = p[i - 1] * 10 }
    }

    fun clear() { len = 0 }

    private fun ensure(n: Int) {
        if (len + n > buf.size) buf = buf.copyOf(maxOf(buf.size * 2, len + n))
    }

    fun ch(c: Char) { ensure(1); buf[len++] = c }

    fun str(s: String) {
        ensure(s.length)
        s.toCharArray(buf, len, 0, s.length)
        len += s.length
    }

    fun long(v: Long) {
        if (v == Long.MIN_VALUE) { str(v.toString()); return }
        var x = v
        if (x < 0) { ch('-'); x = -x }
        var digits = 1
        var t = x
        while (t >= 10) { t /= 10; digits++ }
        ensure(digits)
        var i = len + digits - 1
        do { buf[i--] = ('0' + (x % 10).toInt()); x /= 10 } while (x > 0)
        len += digits
    }

    /** [v] with exactly [dec] digits after the point, at least one zero padded in front of them. */
    private fun digits(v: Long, dec: Int) {
        ensure(dec)
        var x = v
        for (i in dec - 1 downTo 0) { buf[len + i] = ('0' + (x % 10).toInt()); x /= 10 }
        len += dec
    }

    /** Fixed decimals (0..9), half away from zero, never "-0.000". NaN and infinities are spelled out. */
    fun fixed(v: Double, dec: Int) {
        if (v.isNaN()) { str("NaN"); return }
        if (v.isInfinite()) { str(if (v > 0) "Infinity" else "-Infinity"); return }
        val d = dec.coerceIn(0, 9)
        val p = POW10[d]
        val a = Math.abs(v)
        if (a * p >= 9.0e17) { str(v.toString()); return }   //too big for the Long path (never for sensor data)
        val scaled = Math.round(a * p)
        if (v < 0 && scaled != 0L) ch('-')
        long(scaled / p)
        if (d > 0) { ch('.'); digits(scaled % p, d) }
    }

    /** Nanoseconds as seconds with exactly 9 decimals, exact (no floating point). */
    fun seconds(ns: Long) {
        if (ns == Long.MIN_VALUE) { str("NaN"); return }
        var n = ns
        if (n < 0) { ch('-'); n = -n }
        long(n / 1_000_000_000L)
        ch('.')
        digits(n % 1_000_000_000L, 9)
    }

    override fun toString() = String(buf, 0, len)
}

/**
 * Turns one buffered sample into one CSV row. Writer thread only (it keeps scratch arrays).
 * Decimals: g and rad/s 7 (finer than the float the phone delivers), quaternion 7, angles 4,
 * microtesla 4, heading accuracy 3.
 */
class RowFormatter(val spec: StreamSpec) {
    private val r = DoubleArray(9)
    private val e = DoubleArray(3)

    fun row(line: Line, tRelNs: Long, v: FloatArray, off: Int) {
        line.clear()
        line.seconds(tRelNs)
        when (spec.stream) {
            PhoneStream.ACCEL -> for (k in 0 until spec.width) { line.ch(','); line.fixed(v[off + k] / G, 7) }
            PhoneStream.GYRO -> for (k in 0 until spec.width) { line.ch(','); line.fixed(v[off + k].toDouble(), 7) }
            PhoneStream.MAG -> for (k in 0 until spec.width) { line.ch(','); line.fixed(v[off + k].toDouble(), 4) }
            PhoneStream.ORIENTATION -> {
                val x = v[off].toDouble()
                val y = v[off + 1].toDouble()
                val z = v[off + 2].toDouble()
                val wv = v[off + 3]
                val w = if (wv.isNaN()) Rotation.w(x, y, z) else wv.toDouble()
                line.ch(','); line.fixed(w, 7)
                line.ch(','); line.fixed(x, 7)
                line.ch(','); line.fixed(y, 7)
                line.ch(','); line.fixed(z, 7)
                Rotation.eulerDeg(x, y, z, w, r, e)
                for (k in 0..2) { line.ch(','); line.fixed(e[k], 4) }
                if (spec.extra) {
                    //values[4] = estimated heading accuracy in radians, -1 when Android has none
                    val acc = v[off + 4]
                    line.ch(',')
                    line.fixed(if (acc.isNaN() || acc < 0f) Double.NaN else Math.toDegrees(acc.toDouble()), 3)
                }
            }
        }
        line.ch('\n')
    }
}
