package triple.recorder.watch

import android.content.Context
import triple.recorder.link.WatchLink
import java.util.Locale

/**
 * What to record from the Galaxy Watch. Kept between uses (SharedPreferences "watch_settings").
 * The streams, files and columns are those of the phone's own sensors: accel.csv, gyro.csv, orientation.csv.
 */
class WatchSettings {
    var accel = true                     //accelerometer -> accel.csv
    var gyro = true                      //gyroscope -> gyro.csv
    var orientation = true               //rotation vector -> orientation.csv
    /** Requested rate for every stream (Hz). A sensor whose top rate is lower runs at its top rate. */
    var rateHz = 100.0                   //the same 100 Hz as the other devices
    /** Uncalibrated accelerometer / gyroscope: Android does not remove the bias, and the bias is written in extra columns. */
    var accelUncal = false
    var gyroUncal = false
    /** "game" = game rotation vector (accelerometer + gyroscope, no compass). "rotation" = rotation vector (adds the compass). */
    var orientationType = "game"
    /** What the watch chart shows: accel | gyro | orientation. */
    var chart = "accel"

    /** The streams to record, as the watch is asked for them (stream number and extra flag). */
    fun streams(): List<Pair<Int, Boolean>> = listOfNotNull(
        if (accel) WatchLink.ACCEL to accelUncal else null,
        if (gyro) WatchLink.GYRO to gyroUncal else null,
        if (orientation) WatchLink.ORIENTATION to (orientationType == "rotation") else null,
    )

    /** The chart's stream number. */
    fun chartStream(): Int = when (chart) {
        "gyro" -> WatchLink.GYRO
        "orientation", "orient" -> WatchLink.ORIENTATION
        else -> WatchLink.ACCEL
    }

    fun summary(): String {
        val on = listOfNotNull(if (accel) "accel" else null, if (gyro) "gyro" else null, if (orientation) "orientation" else null)
        return "${on.joinToString(", ").ifEmpty { "nothing" }} · ${fmt(rateHz)} Hz" +
            (if (accelUncal || gyroUncal) " · uncalibrated " + listOfNotNull(if (accelUncal) "accel" else null, if (gyroUncal) "gyro" else null).joinToString("+") else "") +
            (if (orientation) " · " + (if (orientationType == "rotation") "with compass" else "no compass") else "")
    }

    companion object {
        private const val PREFS = "watch_settings"
        /** Rates offered in Settings. The Galaxy Watch7 (SM-L300) gives at most 100 Hz on every motion sensor. */
        val RATES = listOf(25.0, 50.0, 100.0)

        fun fmt(v: Double): String = if (v == Math.rint(v)) v.toLong().toString() else String.format(Locale.US, "%s", v)

        fun load(ctx: Context): WatchSettings {
            val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val s = WatchSettings()
            s.accel = p.getBoolean("accel", s.accel)
            s.gyro = p.getBoolean("gyro", s.gyro)
            s.orientation = p.getBoolean("orientation", s.orientation)
            s.rateHz = p.getString("rate", null)?.toDoubleOrNull() ?: s.rateHz
            s.accelUncal = p.getBoolean("accel_uncal", s.accelUncal)
            s.gyroUncal = p.getBoolean("gyro_uncal", s.gyroUncal)
            s.orientationType = p.getString("orient_type", s.orientationType) ?: s.orientationType
            s.chart = p.getString("chart", s.chart) ?: s.chart
            return s
        }

        fun save(ctx: Context, s: WatchSettings) {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean("accel", s.accel)
                .putBoolean("gyro", s.gyro)
                .putBoolean("orientation", s.orientation)
                .putString("rate", s.rateHz.toString())
                .putBoolean("accel_uncal", s.accelUncal)
                .putBoolean("gyro_uncal", s.gyroUncal)
                .putString("orient_type", s.orientationType)
                .putString("chart", s.chart)
                .apply()
        }
    }
}
