package triple.recorder.phone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

class RotationTest {
    private val eps = 1e-9

    /** Hamilton quaternion (w, x, y, z) of a rotation by [deg] about a unit axis. */
    private fun q(deg: Double, ax: Double, ay: Double, az: Double): DoubleArray {
        val h = Math.toRadians(deg) / 2
        return doubleArrayOf(cos(h), sin(h) * ax, sin(h) * ay, sin(h) * az)
    }

    private fun mul(a: DoubleArray, b: DoubleArray) = doubleArrayOf(
        a[0] * b[0] - a[1] * b[1] - a[2] * b[2] - a[3] * b[3],
        a[0] * b[1] + a[1] * b[0] + a[2] * b[3] - a[3] * b[2],
        a[0] * b[2] - a[1] * b[3] + a[2] * b[0] + a[3] * b[1],
        a[0] * b[3] + a[1] * b[2] - a[2] * b[1] + a[3] * b[0],
    )

    private fun euler(q: DoubleArray): DoubleArray {
        val out = DoubleArray(3)
        Rotation.eulerDeg(q[1], q[2], q[3], q[0], DoubleArray(9), out)
        return out
    }

    @Test fun wRecovered() {
        assertEquals(sqrt(1 - 0.14), Rotation.w(0.1, 0.2, 0.3), eps)
        assertEquals(1.0, Rotation.w(0.0, 0.0, 0.0), eps)
        assertEquals(0.0, Rotation.w(0.8, 0.8, 0.0), eps)              //rounding past 1: 0, as Android does
        val r = q(73.0, 0.6, 0.0, 0.8)
        assertEquals(r[0], Rotation.w(r[1], r[2], r[3]), eps)
    }

    @Test fun eulerOfKnownRotations() {
        val id = euler(doubleArrayOf(1.0, 0.0, 0.0, 0.0))
        for (k in 0..2) assertEquals(0.0, id[k], eps)
        //Android: azimuth is about -z, pitch about -x, roll about +y
        val z = euler(q(90.0, 0.0, 0.0, 1.0))
        assertEquals(-90.0, z[0], 1e-9); assertEquals(0.0, z[1], eps); assertEquals(0.0, z[2], eps)
        val x = euler(q(30.0, 1.0, 0.0, 0.0))
        assertEquals(0.0, x[0], eps); assertEquals(-30.0, x[1], 1e-9); assertEquals(0.0, x[2], eps)
        val y = euler(q(30.0, 0.0, 1.0, 0.0))
        assertEquals(0.0, y[0], eps); assertEquals(0.0, y[1], eps); assertEquals(30.0, y[2], 1e-9)
        //R = Rz(a) Rx(b) Ry(c) gives yaw = -a, pitch = -b, roll = c
        val c = euler(mul(mul(q(40.0, 0.0, 0.0, 1.0), q(20.0, 1.0, 0.0, 0.0)), q(-15.0, 0.0, 1.0, 0.0)))
        assertEquals(-40.0, c[0], 1e-9); assertEquals(-20.0, c[1], 1e-9); assertEquals(-15.0, c[2], 1e-9)
        //straight up: pitch exactly -90, no NaN
        val up = euler(q(90.0, 1.0, 0.0, 0.0))
        assertEquals(-90.0, up[1], 1e-6)
    }

    @Test fun matrixMatchesRodrigues() {
        val axis = doubleArrayOf(0.267261, 0.534522, 0.801784)          //(1, 2, 3) normalised
        val n = sqrt(axis.sumOf { it * it }); for (i in 0..2) axis[i] /= n
        val th = Math.toRadians(127.0)
        val qq = q(127.0, axis[0], axis[1], axis[2])
        val r = DoubleArray(9)
        Rotation.matrix(qq[1], qq[2], qq[3], qq[0], r)
        val k = axis; val c = cos(th); val s = sin(th)
        val kx = arrayOf(doubleArrayOf(0.0, -k[2], k[1]), doubleArrayOf(k[2], 0.0, -k[0]), doubleArrayOf(-k[1], k[0], 0.0))
        for (i in 0..2) for (j in 0..2) {
            val want = (if (i == j) c else 0.0) + s * kx[i][j] + (1 - c) * k[i] * k[j]
            assertEquals("R[$i][$j]", want, r[3 * i + j], 1e-12)
        }
    }
}

class StatsTest {
    @Test fun jitteredStreamHasNoGaps() {
        val s = IntervalStats()
        var t = 0L
        for (k in 0 until 5000) { s.add(t); t += if (k % 2 == 0) 1_990_000 else 2_010_000 }
        val q = s.quality()
        assertEquals(5000L, q.samples)
        assertTrue(q.medianUs in 1990L..2010L)
        assertEquals(0L, q.gaps)
        assertEquals(0L, q.missing)
        assertEquals(2_010_000L, q.longestNs)
        assertTrue(q.largestGaps.isEmpty())
    }

    @Test fun slowStreamUsesTheLongIntervalList() {
        //5 Hz: every interval is past the 100 ms histogram, and one 1 s hole = 4 missing samples
        val s = IntervalStats()
        var t = 0L
        for (k in 0 until 100) { s.add(t); t += if (k == 50) 1_000_000_000L else 200_000_000L }
        val q = s.quality()
        assertEquals(200_000L, q.medianUs)
        assertEquals(1L, q.gaps)
        assertEquals(4L, q.missing)
        assertEquals(99 / 20.6, q.rateHz, 1e-9)                         //98 x 0.2 s + 1 s
    }

    @Test fun backwardsAndTinyCases() {
        val s = IntervalStats()
        s.add(0); s.add(2_000_000); s.add(1_000_000); s.add(3_000_000)
        val q = s.quality()
        assertEquals(1L, q.backwards)
        assertEquals(4L, q.samples)
        assertEquals(0, IntervalStats().quality().samples.toInt())
        val one = IntervalStats().apply { add(5) }.quality()
        assertEquals(1L, one.samples); assertEquals(0L, one.gaps); assertEquals(0.0, one.rateHz, 0.0)
    }

    @Test fun manyGapsAreAllCounted() {
        //every 100th sample lost: 50 gaps of 4 ms, 1 missing each
        val s = IntervalStats()
        for (k in 0 until 5000) if (k % 100 != 50) s.add(k * 2_000_000L)
        val q = s.quality()
        assertEquals(50L, q.gaps)
        assertEquals(50L, q.missing)
        assertEquals(12, q.largestGaps.size)                              //the list keeps the largest few
        assertTrue(q.largestGaps.all { it.first == 4_000_000L })
    }
}
