package triple.recorder.phone

import org.junit.Assert.assertEquals
import org.junit.Test

class LineTest {
    private fun fixed(v: Double, dec: Int) = Line().apply { fixed(v, dec) }.toString()
    private fun secs(ns: Long) = Line().apply { seconds(ns) }.toString()

    @Test fun fixedDecimals() {
        assertEquals("1.0000000", fixed(1.0, 7))
        assertEquals("-1.2346", fixed(-1.23456789, 4))
        assertEquals("0.0000000", fixed(-0.00000004, 7))       //never "-0.0000000"
        assertEquals("124", fixed(123.5, 0))
        assertEquals("0.0100000", fixed(0.01, 7))
        assertEquals("12345.678900", fixed(12345.6789, 6))
        assertEquals("NaN", fixed(Double.NaN, 3))
        assertEquals("-Infinity", fixed(Double.NEGATIVE_INFINITY, 3))
        assertEquals("1.0E20", fixed(1e20, 7))                  //too big for the fast path: still written
    }

    @Test fun secondsAreExact() {
        assertEquals("0.000000000", secs(0))
        assertEquals("0.002000000", secs(2_000_000))
        assertEquals("-0.000500000", secs(-500_000))
        assertEquals("61.123456789", secs(61_123_456_789))
        assertEquals("3600.000000001", secs(3_600_000_000_001))
    }

    @Test fun longsAndGrowth() {
        val l = Line(4)
        l.long(-9_876_543_210L); l.ch(','); l.long(0); l.ch(','); l.str("abcdefghij")
        assertEquals("-9876543210,0,abcdefghij", l.toString())
    }
}

class RowFormatterTest {
    private fun row(spec: StreamSpec, tNs: Long, vararg v: Float): String {
        val buf = FloatArray(spec.width) { Float.NaN }
        for (i in v.indices) if (i < buf.size) buf[i] = v[i]
        val line = Line()
        RowFormatter(spec).row(line, tNs, buf, 0)
        return line.toString()
    }

    @Test fun headers() {
        assertEquals("t_s,x_g,y_g,z_g", StreamSpec(PhoneStream.ACCEL).header)
        assertEquals("t_s,x_g,y_g,z_g,bias_x_g,bias_y_g,bias_z_g", StreamSpec(PhoneStream.ACCEL, true).header)
        assertEquals("t_s,x_rad_s,y_rad_s,z_rad_s", StreamSpec(PhoneStream.GYRO).header)
        assertEquals("t_s,x_rad_s,y_rad_s,z_rad_s,drift_x_rad_s,drift_y_rad_s,drift_z_rad_s", StreamSpec(PhoneStream.GYRO, true).header)
        assertEquals("t_s,qw,qx,qy,qz,yaw_deg,pitch_deg,roll_deg", StreamSpec(PhoneStream.ORIENTATION).header)
        assertEquals("t_s,qw,qx,qy,qz,yaw_deg,pitch_deg,roll_deg,heading_accuracy_deg", StreamSpec(PhoneStream.ORIENTATION, true).header)
        assertEquals("t_s,x_uT,y_uT,z_uT", StreamSpec(PhoneStream.MAG).header)
        assertEquals(3, StreamSpec(PhoneStream.ACCEL).width)
        assertEquals(6, StreamSpec(PhoneStream.GYRO, true).width)
        assertEquals(5, StreamSpec(PhoneStream.ORIENTATION).width)
    }

    @Test fun accelInG() {
        assertEquals("0.002000000,1.0000000,0.0000000,-0.5000000\n",
            row(StreamSpec(PhoneStream.ACCEL), 2_000_000, 9.80665f, 0f, -4.903325f))
    }

    @Test fun uncalibratedColumns() {
        assertEquals("1.000000000,1.0000000,0.0000000,0.0000000,0.0100000,0.0000000,-0.0200000\n",
            row(StreamSpec(PhoneStream.ACCEL, true), 1_000_000_000, 9.80665f, 0f, 0f, 0.0980665f, 0f, -0.196133f))
        assertEquals("0.000000000,0.1000000,-0.2000000,0.3000000,0.0010000,0.0000000,0.0000000\n",
            row(StreamSpec(PhoneStream.GYRO, true), 0, 0.1f, -0.2f, 0.3f, 0.001f, 0f, 0f))
        //a phone that gives only 3 values for an uncalibrated sensor: the bias columns say NaN, nothing is invented
        assertEquals("0.000000000,1.0000000,0.0000000,0.0000000,NaN,NaN,NaN\n",
            row(StreamSpec(PhoneStream.ACCEL, true), 0, 9.80665f, 0f, 0f))
    }

    @Test fun orientationRows() {
        val s45 = Math.sin(Math.PI / 4).toFloat()
        //90 deg about +z: Android's azimuth is about -z, so yaw = -90
        assertEquals("0.010000000,0.7071068,0.0000000,0.0000000,0.7071068,-90.0000,0.0000,0.0000\n",
            row(StreamSpec(PhoneStream.ORIENTATION), 10_000_000, 0f, 0f, s45, s45))
        //qw missing (NaN in the buffer): recovered from the vector part
        assertEquals("0.010000000,0.7071068,0.0000000,0.0000000,0.7071068,-90.0000,0.0000,0.0000\n",
            row(StreamSpec(PhoneStream.ORIENTATION), 10_000_000, 0f, 0f, s45))
        //rotation vector: heading accuracy in degrees, NaN when Android says -1
        assertEquals("0.000000000,1.0000000,0.0000000,0.0000000,0.0000000,0.0000,0.0000,0.0000,5.730\n",
            row(StreamSpec(PhoneStream.ORIENTATION, true), 0, 0f, 0f, 0f, 1f, 0.1f))
        assertEquals("0.000000000,1.0000000,0.0000000,0.0000000,0.0000000,0.0000,0.0000,0.0000,NaN\n",
            row(StreamSpec(PhoneStream.ORIENTATION, true), 0, 0f, 0f, 0f, 1f, -1f))
    }

    @Test fun magnetometer() {
        assertEquals("0.008000000,22.5000,-5.1250,-40.0000\n", row(StreamSpec(PhoneStream.MAG), 8_000_000, 22.5f, -5.125f, -40f))
    }
}
