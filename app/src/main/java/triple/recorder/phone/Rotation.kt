package triple.recorder.phone

import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.sqrt

/**
 * Quaternion and Euler math of Android's rotation vector sensors, on the JVM so it can be tested.
 * The formulas are those of SensorManager.getRotationMatrixFromVector and SensorManager.getOrientation
 * (AOSP), computed in double precision. PhoneEngine checks them against Android's own on the phone.
 *
 * Rotation vector values: x = qx, y = qy, z = qz (the vector part, sin(theta/2) * axis), values[3] = qw
 * (cos(theta/2), missing on some old phones). The quaternion turns the device frame into the world frame.
 */
object Rotation {
    /** qw recovered from the vector part, as Android does when values[3] is missing. */
    fun w(x: Double, y: Double, z: Double): Double {
        val s = 1.0 - x * x - y * y - z * z
        return if (s > 0) sqrt(s) else 0.0
    }

    /** Row-major 3x3 matrix R (device to world) of the quaternion (getRotationMatrixFromVector). */
    fun matrix(x: Double, y: Double, z: Double, w: Double, r: DoubleArray) {
        val sqX = 2 * x * x
        val sqY = 2 * y * y
        val sqZ = 2 * z * z
        val xy = 2 * x * y
        val zw = 2 * z * w
        val xz = 2 * x * z
        val yw = 2 * y * w
        val yz = 2 * y * z
        val xw = 2 * x * w
        r[0] = 1 - sqY - sqZ; r[1] = xy - zw;        r[2] = xz + yw
        r[3] = xy + zw;        r[4] = 1 - sqX - sqZ; r[5] = yz - xw
        r[6] = xz - yw;        r[7] = yz + xw;        r[8] = 1 - sqX - sqY
    }

    /**
     * Azimuth, pitch, roll in radians from R (getOrientation): azimuth = rotation about -z,
     * pitch = rotation about -x, roll = rotation about y. asin's argument is clamped to [-1, 1]
     * (Android's float math can give NaN at exactly +-90 deg pitch, whereas this gives +-90).
     */
    fun orientation(r: DoubleArray, out: DoubleArray) {
        out[0] = atan2(r[1], r[4])
        out[1] = asin((-r[7]).coerceIn(-1.0, 1.0))
        out[2] = atan2(-r[6], r[8])
    }

    /** yaw (= azimuth), pitch, roll in degrees. [r] is a 9-element scratch array. */
    fun eulerDeg(x: Double, y: Double, z: Double, w: Double, r: DoubleArray, out: DoubleArray) {
        matrix(x, y, z, w, r)
        orientation(r, out)
        out[0] = Math.toDegrees(out[0])
        out[1] = Math.toDegrees(out[1])
        out[2] = Math.toDegrees(out[2])
    }
}
