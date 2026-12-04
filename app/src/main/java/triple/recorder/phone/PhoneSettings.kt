package triple.recorder.phone

import android.content.Context
import java.util.Locale

/** What to record from the phone's own sensors. Kept between uses (SharedPreferences "phone_settings"). */
class PhoneSettings {
    var accel = true                     //accelerometer -> accel.csv
    var gyro = true                      //gyroscope -> gyro.csv
    var orientation = true               //rotation vector -> orientation.csv
    var magnetometer = false             //magnetometer -> mag.csv (off: steel decks bend it)
    /** Requested rate for accelerometer, gyroscope and magnetometer (Hz). The orientation sensor runs at its own top rate if lower. */
    var rateHz = 100.0                   //the same 100 Hz as the Yost sensors and the ring (user, 2026-11-27)
    /** Uncalibrated accelerometer / gyroscope (no bias removal by Android, and the bias is written in extra columns). */
    var accelUncal = false
    var gyroUncal = false
    /** "game" = game rotation vector (accelerometer + gyroscope, no compass, no heading jumps).
     *  "rotation" = rotation vector (adds the compass: heading relative to north). */
    var orientationType = "game"
    /** What the phone chart shows: accel | gyro | orientation. */
    var chart = "accel"

    fun summary(): String {
        val on = listOfNotNull(if (accel) "accel" else null, if (gyro) "gyro" else null,
            if (orientation) "orientation" else null, if (magnetometer) "mag" else null)
        return "${on.joinToString(", ").ifEmpty { "nothing" }} · ${fmt(rateHz)} Hz" +
            (if (accelUncal || gyroUncal) " · uncalibrated " + listOfNotNull(if (accelUncal) "accel" else null, if (gyroUncal) "gyro" else null).joinToString("+") else "") +
            (if (orientation) " · " + (if (orientationType == "rotation") "with compass" else "no compass") else "")
    }

    companion object {
        private const val PREFS = "phone_settings"
        /** Rates offered in Settings. */
        val RATES = listOf(50.0, 100.0, 200.0, 400.0, 500.0)

        fun fmt(v: Double): String = if (v == Math.rint(v)) v.toLong().toString() else String.format(Locale.US, "%s", v)

        fun load(ctx: Context): PhoneSettings {
            val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val s = PhoneSettings()
            s.accel = p.getBoolean("accel", s.accel)
            s.gyro = p.getBoolean("gyro", s.gyro)
            s.orientation = p.getBoolean("orientation", s.orientation)
            s.magnetometer = p.getBoolean("mag", s.magnetometer)
            s.rateHz = p.getString("rate", null)?.toDoubleOrNull() ?: s.rateHz
            s.accelUncal = p.getBoolean("accel_uncal", s.accelUncal)
            s.gyroUncal = p.getBoolean("gyro_uncal", s.gyroUncal)
            s.orientationType = p.getString("orient_type", s.orientationType) ?: s.orientationType
            s.chart = p.getString("chart", s.chart) ?: s.chart
            return s
        }

        fun save(ctx: Context, s: PhoneSettings) {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean("accel", s.accel)
                .putBoolean("gyro", s.gyro)
                .putBoolean("orientation", s.orientation)
                .putBoolean("mag", s.magnetometer)
                .putString("rate", s.rateHz.toString())
                .putBoolean("accel_uncal", s.accelUncal)
                .putBoolean("gyro_uncal", s.gyroUncal)
                .putString("orient_type", s.orientationType)
                .putString("chart", s.chart)
                .apply()
        }
    }
}
