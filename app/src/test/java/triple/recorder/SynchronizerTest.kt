package triple.recorder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

class SynchronizerTest {
    @get:Rule val tmp = TemporaryFolder()

    private val quiet = object : EngineEvents {
        override fun info(text: String) {}
        override fun warning(text: String) {}
        override fun changed() {}
        override fun alert(text: String) {}
    }

    private fun session(): SessionContext = SessionContext("S", tmp.newFolder("S"), 0L, 0L, quiet)

    /** A CSV with t_s and the given columns, sampled at [times]. */
    private fun csv(f: File, header: String, times: DoubleArray, row: (Double) -> List<Double>) {
        f.parentFile.mkdirs()
        f.bufferedWriter().use { w ->
            w.write("t_s,$header\n")
            for (t in times) w.write(String.format(Locale.US, "%.6f", t) + "," + row(t).joinToString(",") { String.format(Locale.US, "%.9f", it) } + "\n")
        }
    }

    private fun grid(start: Double, hz: Double, n: Int) = DoubleArray(n) { start + it / hz }

    private fun table(f: File): List<List<String>> = f.readLines().map { it.split(',') }

    @Test fun everyFileStartsAtZeroOnTheSameGridWithEqualRows() {
        val sc = session()
        val a = File(sc.dir, "raw/yost/a.csv"); val b = File(sc.dir, "raw/ring/r/accel.csv"); val c = File(sc.dir, "raw/phone/accel.csv")
        csv(a, "cAx,cAy,cAz", grid(0.80, 99.97, 3000)) { listOf(sin(2 * PI * 5 * it), 0.0, 1.0) }
        csv(b, "x_g,y_g,z_g", grid(3.95, 100.03, 2700)) { listOf(sin(2 * PI * 5 * it), 0.0, 1.0) }
        csv(c, "x_g,y_g,z_g", grid(0.31, 124.9, 3700)) { listOf(sin(2 * PI * 5 * it), 0.0, 1.0) }
        val acc = listOf("x", "y", "z").map { ColSpec(it, ColMode.SIGNAL, accel = true) }
        val reports = listOf(
            EngineReport(Kind.YOST, true, true, "", "", listOf(SyncSource(Kind.YOST, "yost_A", a, "t_s",
                listOf("cAx", "cAy", "cAz").map { ColSpec(it, ColMode.SIGNAL, accel = true) }))),
            EngineReport(Kind.RING, true, true, "", "", listOf(SyncSource(Kind.RING, "ring", b, "t_s",
                listOf("x_g", "y_g", "z_g").map { ColSpec(it, ColMode.SIGNAL, accel = true) }))),
            EngineReport(Kind.PHONE, true, true, "", "", listOf(SyncSource(Kind.PHONE, "phone_accel", c, "t_s",
                listOf("x_g", "y_g", "z_g").map { ColSpec(it, ColMode.SIGNAL, accel = true) }))),
        )
        assertTrue(acc.size == 3)
        val r = Synchronizer.run(sc, reports, listOf(10.0 to "tap"), 100.0) {}!!
        //the grid starts once every device has data (ring at 3.95 s) plus the kernel margin
        assertTrue(r.startS > 3.95 && r.startS < 4.3)
        val files = listOf("yost_A.csv", "ring.csv", "phone_accel.csv", "all_accel.csv").map { File(sc.dir, "synced/$it") }
        val rows = files.map { table(it) }
        for (t in rows) {
            assertEquals(r.rows + 1, t.size)
            assertEquals("sample", t[0][0]); assertEquals("t_s", t[0][1])
            //sample k at k / 100 s: 0 -> 0.00, 100 -> 1.00, 200 -> 2.00
            assertEquals("0", t[1][0]); assertEquals("0.00", t[1][1])
            assertEquals("100", t[101][0]); assertEquals("1.00", t[101][1])
            assertEquals("200", t[201][0]); assertEquals("2.00", t[201][1])
            for (k in 1 until t.size) assertEquals((k - 1).toString(), t[k][0])
        }
        assertEquals(listOf("sample", "t_s", "yost_A_x", "yost_A_y", "yost_A_z", "ring_x", "ring_y", "ring_z", "phone_accel_x", "phone_accel_y", "phone_accel_z"), rows[3][0])
        //the same 5 Hz signal, recorded at three rates and starts, lands on the same values at the same sample
        for (k in listOf(1, 50, 333, 1000, r.rows)) {
            val tt = r.startS + (k - 1) / 100.0
            val want = sin(2 * PI * 5 * tt)
            for (t in rows.take(3)) assertEquals(want, t[k][2].toDouble(), 2e-3)
        }
        //the mark: session 10.0 s -> synced 10.0 - start
        val m = table(File(sc.dir, "synced/markers.csv"))
        assertEquals("tap", m[1][1])
        assertEquals(10.0 - r.startS, m[1][3].toDouble(), 1e-6)
        assertEquals(Math.round((10.0 - r.startS) * 100).toString(), m[1][4])
    }

    @Test fun passbandIsFlatAndFasterSourceDoesNotAlias() {
        val t = grid(0.0, 124.9, 125 * 40)
        //30 Hz (in the band) keeps its amplitude; 60 Hz (above the 50 Hz Nyquist of the grid) is removed
        for ((f, want) in listOf(1.0 to 1.0, 10.0 to 1.0, 30.0 to 1.0, 60.0 to 0.0)) {
            val table = Synchronizer.Table(t, listOf(DoubleArray(t.size) { sin(2 * PI * f * t[it]) }))
            val n = 3000
            val out = Synchronizer.resample(table, listOf(ColSpec("x", ColMode.SIGNAL)), 2.0, 100.0, n, 124.9)[0]
            var s = 0.0; var c = 0.0
            for (k in 0 until n) { val tt = 2.0 + k / 100.0; s += out[k] * sin(2 * PI * f * tt); c += out[k] * cos(2 * PI * f * tt) }
            val amp = 2 * sqrt(s * s + c * c) / n
            assertEquals("amplitude at $f Hz", want, amp, if (want > 0) 0.005 else 0.01)
        }
    }

    @Test fun aGapIsLeftEmptyNotBridged() {
        val t = grid(0.0, 100.0, 2000).filter { it < 8.0 || it > 9.0 }.toDoubleArray()
        val table = Synchronizer.Table(t, listOf(DoubleArray(t.size) { 1.0 }))
        val out = Synchronizer.resample(table, listOf(ColSpec("x", ColMode.SIGNAL)), 1.0, 100.0, 1800, 100.0)[0]
        assertEquals(1.0, out[100], 1e-9)               //t = 2 s
        assertTrue(out[750].isNaN())                    //t = 8.5 s, in the gap
        assertEquals(1.0, out[1500], 1e-9)              //t = 16 s
    }

    @Test fun anglesAcrossTheWrapAndQuaternionSignsStayRight() {
        val t = grid(0.0, 100.0, 1000)
        //yaw turning steadily through +-180 deg
        val yaw = DoubleArray(t.size) { (((170.0 + 20.0 * t[it]) + 180.0) % 360.0) - 180.0 }
        //a quaternion turning about z, with its sign flipped on every other sample (the same rotation)
        val qw = DoubleArray(t.size) { cos(0.5 * t[it]) * if (it % 2 == 0) 1 else -1 }
        val qz = DoubleArray(t.size) { sin(0.5 * t[it]) * if (it % 2 == 0) 1 else -1 }
        val zero = DoubleArray(t.size)
        val specs = listOf(ColSpec("yaw", ColMode.ANGLE_DEG), ColSpec("qw", ColMode.QUAT), ColSpec("qx", ColMode.QUAT),
                           ColSpec("qy", ColMode.QUAT), ColSpec("qz", ColMode.QUAT))
        val out = Synchronizer.resample(Synchronizer.Table(t, listOf(yaw, qw, zero, zero.copyOf(), qz)), specs, 1.0, 100.0, 700, 100.0)
        for (k in 0 until 700 step 7) {
            val tt = 1.0 + k / 100.0
            val want = (((170.0 + 20.0 * tt) + 180.0) % 360.0) - 180.0
            var d = abs(out[0][k] - want); if (d > 180) d = 360 - d
            assertTrue("yaw at $tt: ${out[0][k]} vs $want", d < 0.05)
            //the same rotation up to sign, unit length
            val dot = abs(out[1][k] * cos(0.5 * tt) + out[4][k] * sin(0.5 * tt))
            assertEquals(1.0, dot, 1e-4)
            assertEquals(1.0, sqrt(out[1][k] * out[1][k] + out[2][k] * out[2][k] + out[3][k] * out[3][k] + out[4][k] * out[4][k]), 1e-9)
        }
    }

    @Test fun nearestKeepsWholeNumbers() {
        val t = grid(0.0, 100.0, 500)
        val v = DoubleArray(t.size) { if (t[it] < 2.0) 3.0 else 7.0 }
        val out = Synchronizer.resample(Synchronizer.Table(t, listOf(v)), listOf(ColSpec("s", ColMode.NEAREST)), 1.0, 100.0, 300, 100.0)[0]
        assertTrue(out.all { it == 3.0 || it == 7.0 })
        assertEquals(3.0, out[50], 0.0); assertEquals(7.0, out[150], 0.0)
    }

    @Test fun columnsByPositionAndUnsortedRows() {
        val sc = session()
        val f = File(sc.dir, "raw/yost/s.csv")
        f.parentFile.mkdirs()
        //two columns with the same name: the position decides; rows out of order are sorted
        val rows = (0 until 600).map { it / 100.0 }.shuffled(java.util.Random(1))
        f.writeText("t_s,time64,v,v\n" + rows.joinToString("") { String.format(Locale.US, "%.6f,%d,%.6f,%.6f\n", it, 123, 2.0, 5.0) })
        val src = SyncSource(Kind.YOST, "y", f, "t_s", listOf(ColSpec("v", ColMode.SIGNAL, index = 2), ColSpec("v", ColMode.SIGNAL, index = 3)))
        val table = Synchronizer.read(src)!!
        assertTrue((1 until table.t.size).all { table.t[it] >= table.t[it - 1] })
        assertEquals(2.0, table.cols[0][10], 0.0); assertEquals(5.0, table.cols[1][10], 0.0)
        val r = Synchronizer.run(sc, listOf(EngineReport(Kind.YOST, true, true, "", "", listOf(src))), emptyList(), 100.0) {}!!
        val head = File(sc.dir, "synced/y.csv").readLines()[0]
        assertEquals("sample,t_s,v,v_2", head)
        assertTrue(r.rows > 500)
    }

    @Test fun fastNumberFormatMatchesStringFormat() {
        val rnd = java.util.Random(7)
        repeat(20000) {
            val v = (rnd.nextDouble() - 0.5) * Math.pow(10.0, rnd.nextInt(9) - 4.0)
            val sb = StringBuilder()
            Synchronizer.appendFixed(sb, v, 7)
            val want = String.format(Locale.US, "%.7f", v).let { if (it == "-0.0000000") "0.0000000" else it }
            assertEquals(want, sb.toString())
        }
        assertEquals(2, Synchronizer.timeDecimals(100.0)); assertEquals(2, Synchronizer.timeDecimals(50.0))
        assertEquals(3, Synchronizer.timeDecimals(200.0)); assertEquals(6, Synchronizer.timeDecimals(30.0))
    }
}
