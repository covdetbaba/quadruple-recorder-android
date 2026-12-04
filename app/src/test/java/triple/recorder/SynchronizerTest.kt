package triple.recorder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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

    private fun session(): SessionContext = SessionContext("S", tmp.newFolder(), 0L, 0L, quiet)

    /** A CSV with t_s and the given columns, sampled at [times]. */
    private fun csv(f: File, header: String, times: DoubleArray, row: (Double) -> List<Double>) {
        f.parentFile.mkdirs()
        f.bufferedWriter().use { w ->
            w.write("t_s,$header\n")
            for (t in times) w.write(String.format(Locale.US, "%.6f", t) + "," + row(t).joinToString(",") { String.format(Locale.US, "%.9f", it) } + "\n")
        }
    }

    private fun grid(start: Double, hz: Double, n: Int) = DoubleArray(n) { start + it / hz }

    /** Times from [from] to [to] s at [hz]. */
    private fun span(from: Double, to: Double, hz: Double) = grid(from, hz, ((to - from) * hz).toInt() + 1)

    private fun table(f: File): List<List<String>> = f.readLines().map { it.split(',') }

    private fun accel(names: String) = names.split(',').map { ColSpec(it, ColMode.SIGNAL, accel = true) }

    /** One accelerometer source: x = a 5 Hz sine (plus [f2] Hz if given), y = 0, z = 1. */
    private fun source(sc: SessionContext, kind: Kind, label: String, times: DoubleArray, f2: Double = 0.0): EngineReport {
        val f = File(sc.dir, "raw/${kind.folder}/$label/data.csv")
        csv(f, "x,y,z", times) { listOf(signal(it, f2), 0.0, 1.0) }
        return EngineReport(kind, true, true, "", "", listOf(SyncSource(kind, label, f, "t_s", accel("x,y,z"))))
    }

    private fun signal(t: Double, f2: Double = 0.0) = sin(2 * PI * 5 * t) + if (f2 > 0) 0.5 * sin(2 * PI * f2 * t) else 0.0

    private class Said { val log = ArrayList<String>(); val warn = ArrayList<String>() }

    private fun sync(sc: SessionContext, reports: List<EngineReport>, marks: List<Pair<Double, String>> = emptyList(), hz: Double = 100.0,
                     said: Said = Said(), stopS: Double? = null): Synchronizer.Result? =
        Synchronizer.run(sc, reports, marks, hz, { said.log.add(it) }, { said.warn.add(it) }, stopS)

    private fun column(f: File, name: String): List<Double> {
        val rows = table(f)
        val i = rows[0].indexOf(name)
        return rows.drop(1).map { it[i].toDouble() }
    }

    @Test fun everyFileStartsAtZeroOnTheSameGridWithEqualRows() {
        val sc = session()
        val a = File(sc.dir, "raw/yost/a.csv"); val b = File(sc.dir, "raw/ring/r/accel.csv"); val c = File(sc.dir, "raw/phone/accel.csv")
        csv(a, "cAx,cAy,cAz", grid(0.80, 99.97, 3000)) { listOf(sin(2 * PI * 5 * it), 0.0, 1.0) }
        csv(b, "x_g,y_g,z_g", grid(3.95, 100.03, 2700)) { listOf(sin(2 * PI * 5 * it), 0.0, 1.0) }
        csv(c, "x_g,y_g,z_g", grid(0.31, 124.9, 3700)) { listOf(sin(2 * PI * 5 * it), 0.0, 1.0) }
        val reports = listOf(
            EngineReport(Kind.YOST, true, true, "", "", listOf(SyncSource(Kind.YOST, "yost_A", a, "t_s", accel("cAx,cAy,cAz")))),
            EngineReport(Kind.RING, true, true, "", "", listOf(SyncSource(Kind.RING, "ring", b, "t_s", accel("x_g,y_g,z_g")))),
            EngineReport(Kind.PHONE, true, true, "", "", listOf(SyncSource(Kind.PHONE, "phone_accel", c, "t_s", accel("x_g,y_g,z_g")))),
        )
        val said = Said()
        val r = sync(sc, reports, listOf(10.0 to "tap"), said = said)!!
        assertTrue(said.warn.toString(), said.warn.isEmpty())
        assertTrue(r.problems.isEmpty())
        //the grid starts once every device has data (ring at 3.95 s) plus its kernel: 0.16 s + one interval
        assertEquals(3.95 + 0.16 + 1 / 100.03, r.startS, 1e-6)
        val files = listOf("yost_A.csv", "ring.csv", "phone_accel.csv", "all_accel.csv", "all_data.csv").map { File(sc.dir, "synced/$it") }
        val rows = files.map { table(it) }
        for (t in rows) {
            assertEquals(r.rows + 1, t.size)
            assertEquals("sample", t[0][0]); assertEquals("t_s", t[0][1])
            //sample k at k / 100 s: 0 -> 0.00, 100 -> 1.00, 200 -> 2.00
            assertEquals("0", t[1][0]); assertEquals("0.00", t[1][1])
            assertEquals("100", t[101][0]); assertEquals("1.00", t[101][1])
            assertEquals("200", t[201][0]); assertEquals("2.00", t[201][1])
            for (k in 1 until t.size) assertEquals((k - 1).toString(), t[k][0])
            for (k in 1 until t.size) for (v in t[k].drop(2)) assertFalse("NaN in row $k", v == "NaN")
        }
        assertEquals(listOf("sample", "t_s", "yost_A_x", "yost_A_y", "yost_A_z", "ring_x", "ring_y", "ring_z", "phone_accel_x", "phone_accel_y", "phone_accel_z"), rows[3][0])
        //all_data.csv: every column of every device file, named <file>_<column>, the same text on the same row
        assertEquals(listOf("sample", "t_s", "yost_A_cAx", "yost_A_cAy", "yost_A_cAz", "ring_x_g", "ring_y_g", "ring_z_g",
                            "phone_accel_x_g", "phone_accel_y_g", "phone_accel_z_g"), rows[4][0])
        for (k in 1 until rows[4].size) assertEquals(rows[0][k].take(2) + rows.take(3).flatMap { it[k].drop(2) }, rows[4][k])
        assertEquals(listOf("yost_A.csv", "ring.csv", "phone_accel.csv", "all_accel.csv", "all_data.csv", "markers.csv"), r.files)
        //the same 5 Hz signal, recorded at three rates and starts, lands on the same values at the same sample
        for (k in 1..r.rows) {
            val want = sin(2 * PI * 5 * (r.startS + (k - 1) / 100.0))
            for (t in rows.take(3)) assertEquals(want, t[k][2].toDouble(), 1e-3)
        }
        //the mark: session 10.0 s -> synced 10.0 - start, inside the files
        val m = table(File(sc.dir, "synced/markers.csv"))
        assertEquals(listOf("mark", "label", "t_s_session", "t_s", "sample", "in_synced"), m[0])
        assertEquals("tap", m[1][1])
        assertEquals(10.0 - r.startS, m[1][3].toDouble(), 1e-6)
        assertEquals(Math.round((10.0 - r.startS) * 100).toString(), m[1][4])
        assertEquals("1", m[1][5])
        //info.txt: every device with its own measured rate, no fixed device rates
        val info = File(sc.dir, "synced/info.txt").readText()
        //(times written to 1 us: the measured rates are within 0.01 Hz)
        for (s in listOf("yost_A: 99.97 Hz", "ring: 100.03 Hz", "phone_accel: 124.9", "set by ring")) assertTrue(s, info.contains(s))
        assertFalse(info.contains("125 Hz when 100"))
        assertTrue(r.lines, r.lines.contains(String.format(Locale.US, "data 0.310-%.3f s, cutoff 45.0 Hz, 0 NaN", 0.31 + 3699 / 124.9)))
        assertFalse(File(sc.dir, Synchronizer.WORK_DIR).exists())
    }

    /** Amplitude of [f] Hz after resampling a unit sine from a source at [inHz] onto a 100 Hz grid. */
    private fun response(f: Double, inHz: Double): Double {
        val t = grid(0.0, inHz, (inHz * 40).toInt())
        val table = Synchronizer.Table.of(t, listOf(DoubleArray(t.size) { sin(2 * PI * f * t[it]) }))
        val n = 3000
        val out = Synchronizer.resample(table, listOf(ColSpec("x", ColMode.SIGNAL)), 2.0, 100.0, n, inHz)[0]
        var s = 0.0; var c = 0.0
        for (k in 0 until n) { val tt = 2.0 + k / 100.0; s += out[k] * sin(2 * PI * f * tt); c += out[k] * cos(2 * PI * f * tt) }
        return 2 * sqrt(s * s + c * c) / n
    }

    @Test fun theResponseIsTheSameForEverySourceRate() {
        //100, 125 and 500 Hz sources on a 100 Hz grid: one kernel length in time, so one response
        val freqs = listOf(1.0, 10.0, 30.0, 35.0, 40.0, 45.0, 60.0)
        val table = listOf(99.97, 124.9, 500.0).associateWith { r -> freqs.map { response(it, r) } }
        for ((r, amp) in table) {
            println(String.format(Locale.US, "response, %.2f Hz source: %s", r, freqs.indices.joinToString { String.format(Locale.US, "%.0f Hz %.3f", freqs[it], amp[it]) }))
            for (i in 0..3) assertEquals("$r Hz source at ${freqs[i]} Hz", 1.0, amp[i], 0.003)
            assertEquals("$r Hz source at 40 Hz", 0.96, amp[4], 0.02)
            assertEquals("$r Hz source at 45 Hz", 0.5, amp[5], 0.03)
            //60 Hz is above the grid's Nyquist rate: removed from a source that can carry it (one at 100 Hz cannot)
            if (r > 120) assertTrue("$r Hz source at 60 Hz: ${amp[6]}", amp[6] < 0.01)
        }
        for (i in 0..5) assertEquals("at ${freqs[i]} Hz", table.getValue(99.97)[i], table.getValue(500.0)[i], 0.02)
    }

    @Test fun aGapIsLeftEmptyNeverFilledIn() {
        //a ring-like 100.27 Hz source with 1, 4 and 100 samples missing. It is a sine, so a made-up value cannot pass
        val rate = 100.27
        val all = grid(0.0, rate, 3000)
        val missing = (500 until 501) + (1200 until 1204) + (2000 until 2100)
        val t = all.indices.filter { it !in missing }.map { all[it] }.toDoubleArray()
        fun truth(x: Double) = 0.3 * sin(2 * PI * 5 * x) + 0.3 * sin(2 * PI * 20 * x + 1)
        val table = Synchronizer.Table.of(t, listOf(DoubleArray(t.size) { truth(t[it]) }))
        val n = 2500
        val out = Synchronizer.resample(table, listOf(ColSpec("x", ColMode.SIGNAL)), 1.0, 100.0, n, rate)[0]
        val half = 0.16
        val holes = listOf(500 to 1, 1200 to 4, 2000 to 100)
        for ((first, count) in holes) {
            var nan = 0
            for (k in 0 until n) {
                val tau = 1.0 + k / 100.0
                //a missing sample well inside the window: NaN
                if ((first until first + count).any { abs(all[it] - tau) < half - 0.006 }) { assertTrue("row $k near the $count-sample gap", out[k].isNaN()); nan++ }
            }
            assertTrue(nan >= 2 * 15 + count - 1)
        }
        //a window that ends before a hole or starts after it, for every hole: a value
        for (k in 0 until n) {
            val tau = 1.0 + k / 100.0
            if (holes.all { (first, count) -> tau + half <= all[first - 1] || tau - half >= all[first + count] }) assertFalse("row $k", out[k].isNaN())
        }
        //every value written is the signal: error under 1e-3 of the 0.6 amplitude
        var values = 0
        for (k in 0 until n) if (!out[k].isNaN()) { values++; assertEquals("row $k", truth(1.0 + k / 100.0), out[k], 0.6e-3) }
        assertTrue(values > 2000)
    }

    @Test fun nearestTakesASampleWithinTheKernelOnly() {
        val t = grid(0.0, 100.0, 1000).filter { it < 4.0 || it > 5.0 }.toDoubleArray()
        val v = DoubleArray(t.size) { if (t[it] < 2.0) 3.0 else 7.0 }
        val out = Synchronizer.resample(Synchronizer.Table.of(t, listOf(v)), listOf(ColSpec("s", ColMode.NEAREST)), 1.0, 100.0, 800, 100.0)[0]
        assertEquals(3.0, out[50], 0.0); assertEquals(7.0, out[150], 0.0)
        assertEquals(7.0, out[305], 0.0)                 //4.05 s: the sample at 3.99 s is 0.06 s away
        assertTrue(out[350].isNaN())                     //4.5 s: nothing within 0.16 s
        assertEquals(7.0, out[395], 0.0)
        assertTrue(out.all { it.isNaN() || it == 3.0 || it == 7.0 })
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
        val out = Synchronizer.resample(Synchronizer.Table.of(t, listOf(yaw, qw, zero, zero.copyOf(), qz)), specs, 1.0, 100.0, 700, 100.0)
        for (k in 0 until 700) {
            val tt = 1.0 + k / 100.0
            val want = (((170.0 + 20.0 * tt) + 180.0) % 360.0) - 180.0
            var d = abs(out[0][k] - want); if (d > 180) d = 360 - d
            assertTrue("yaw at $tt: ${out[0][k]} vs $want", d < 0.01)
            assertTrue(out[0][k] >= -180.0 && out[0][k] < 180.0)
            //the same rotation up to sign, unit length, and no sign flip from one row to the next
            val dot = abs(out[1][k] * cos(0.5 * tt) + out[4][k] * sin(0.5 * tt))
            assertEquals(1.0, dot, 1e-4)
            assertEquals(1.0, sqrt(out[1][k] * out[1][k] + out[2][k] * out[2][k] + out[3][k] * out[3][k] + out[4][k] * out[4][k]), 1e-9)
            if (k > 0) assertTrue((1..4).sumOf { out[it][k] * out[it][k - 1] } > 0)
        }
    }

    @Test fun theNormalStaggerIsNotPartial() {
        //Yost from 0.8 s, the ring from 3.95 s, the phone stopping 2 s before the Yost sensors: sample 0 = the ring's start
        val sc = session()
        val reports = listOf(
            source(sc, Kind.YOST, "yost_A", span(0.80, 62.0, 100.0)),
            source(sc, Kind.YOST, "yost_B", span(0.85, 62.0, 100.0)),
            source(sc, Kind.RING, "ring", span(3.95, 60.0, 100.27)),
            source(sc, Kind.PHONE, "phone_accel", span(0.31, 60.0, 124.9)))
        val said = Said()
        val r = sync(sc, reports, said = said)!!
        assertTrue(said.warn.toString(), said.warn.isEmpty() && r.problems.isEmpty())
        assertEquals(3.95 + 0.16 + 1 / 100.27, r.startS, 1e-6)
        for (name in listOf("yost_A", "yost_B", "ring", "phone_accel")) {
            val x = column(File(sc.dir, "synced/$name.csv"), "x")
            assertEquals(r.rows, x.size)
            assertTrue(name, x.none { it.isNaN() })
        }
        assertTrue(said.log.last(), said.log.last().contains("sample 0 set by ring"))
    }

    @Test fun aDeviceEndingAtTheStopIsANoteNotAProblem() {
        //Stop at 60.0 s: the phone and the watch end there, the Yost sensors are stopped 6 s later (after the watch's
        //file is fetched). The phone sets the last row, and that is a log note, because it ended at the Stop itself.
        val sc = session()
        val reports = listOf(
            source(sc, Kind.YOST, "yost_A", span(0.80, 66.0, 100.0)),
            source(sc, Kind.YOST, "yost_B", span(0.85, 66.0, 100.0)),
            source(sc, Kind.YOST, "yost_C", span(0.82, 66.0, 100.0)),
            source(sc, Kind.PHONE, "phone_accel", span(0.31, 59.98, 124.9)),
            source(sc, Kind.WATCH, "watch_accel", span(0.40, 60.05, 100.0)))
        val said = Said()
        val r = sync(sc, reports, said = said, stopS = 60.0)!!
        assertTrue(r.problems.toString(), r.problems.isEmpty())
        assertTrue(said.warn.toString(), said.warn.isEmpty())
        assertTrue(said.log.any { it.contains("phone_accel set the last row") && it.contains("at the Stop (60.00 s)") })
        //the same files with a Stop 5 s later: the phone ended early by itself, so it is a problem again
        val sc2 = session()
        val r2 = sync(sc2, listOf(
            source(sc2, Kind.YOST, "yost_A", span(0.80, 66.0, 100.0)),
            source(sc2, Kind.YOST, "yost_B", span(0.85, 66.0, 100.0)),
            source(sc2, Kind.YOST, "yost_C", span(0.82, 66.0, 100.0)),
            source(sc2, Kind.PHONE, "phone_accel", span(0.31, 59.98, 124.9)),
            source(sc2, Kind.WATCH, "watch_accel", span(0.40, 60.05, 100.0))), stopS = 65.0)!!
        assertEquals(1, r2.problems.size)
        assertTrue(r2.problems[0], r2.problems[0].startsWith("phone_accel set the last row"))
    }

    @Test fun aDeviceEndingAFewSecondsEarlySetsTheEndAndIsNamed() {
        //the ring stops 7 s before most devices: not partial (under 10 s), so it sets the last row, and that is a problem line
        val sc = session()
        val reports = listOf(
            source(sc, Kind.YOST, "yost_A", span(0.80, 62.0, 100.0)),
            source(sc, Kind.YOST, "yost_B", span(0.85, 62.0, 100.0)),
            source(sc, Kind.RING, "ring", span(3.95, 54.0, 100.27)),
            source(sc, Kind.PHONE, "phone_accel", span(0.31, 60.0, 124.9)))
        val said = Said()
        val r = sync(sc, reports, said = said)!!
        assertEquals(1, r.problems.size)
        assertTrue(r.problems[0], r.problems[0].startsWith("ring set the last row") && r.problems[0].contains("7.0 s before most devices"))
        assertTrue(said.warn.any { it.contains("ring set the last row") })
        //session.txt prints Result.problems itself: the lines do not hold them a second time
        assertFalse(r.lines.contains("set the last row: its data end"))
        assertTrue(File(sc.dir, "synced/info.txt").readText().contains("problems:\n  ring set the last row"))
    }

    @Test fun aDeviceThatEndsEarlyDoesNotCutTheOthersShort() {
        val sc = session()
        val ring = span(3.95, 58.0, 100.27)
        val deadT = span(0.80, 20.0, 100.0)                                 //battery gone at 20 s
        val reports = listOf(
            source(sc, Kind.YOST, "yost_A", span(0.80, 60.0, 100.0)),
            source(sc, Kind.YOST, "yost_dead", deadT),
            source(sc, Kind.RING, "ring", ring),
            source(sc, Kind.PHONE, "phone_accel", span(0.31, 58.5, 124.9)))
        val said = Said()
        val r = sync(sc, reports, said = said)!!
        //the span is the others': to the ring's end, not 20 s
        val end = r.startS + (r.rows - 1) / 100.0
        assertTrue(end <= ring.last() - 0.16 - 1 / 100.27 + 1e-6 && end > ring.last() - 0.16 - 1 / 100.27 - 0.01)
        val dead = column(File(sc.dir, "synced/yost_dead.csv"), "x")
        assertEquals(r.rows, dead.size)
        val lastGood = dead.indexOfLast { !it.isNaN() }
        //the last row whose window reaches no further than 1.5 intervals past its last sample
        assertEquals(Math.floor((deadT.last() - 0.16 + 0.015 - r.startS) * 100 + 1e-6), lastGood.toDouble(), 1.0)
        assertTrue(dead.take(lastGood + 1).none { it.isNaN() })
        assertTrue(dead.drop(lastGood + 1).all { it.isNaN() })
        for (k in 0..lastGood) assertEquals(signal(r.startS + k / 100.0), dead[k], 1e-3)
        assertTrue(column(File(sc.dir, "synced/yost_A.csv"), "x").none { it.isNaN() })
        //named, with its span and where its NaN starts
        assertEquals(1, r.problems.size)
        val p = r.problems[0]
        assertTrue(p, p.startsWith("yost_dead ended ") && p.contains("s early: NaN after sample $lastGood") &&
            p.contains(String.format(Locale.US, "(its data: 0.80-%.2f s session time)", deadT.last())))
        assertTrue(said.warn.any { it.contains(p) })
        assertTrue(r.lines.contains("(partial: not used for the span)"))
    }

    @Test fun aDeviceThatStartsLateIsNaNBeforeItsData() {
        val sc = session()
        val reports = listOf(
            source(sc, Kind.YOST, "yost_A", span(0.80, 60.0, 100.0)),
            source(sc, Kind.YOST, "yost_B", span(0.80, 60.0, 100.0)),
            source(sc, Kind.RING, "ring", span(30.0, 60.5, 100.27)))           //taken off the charger at 30 s
        val r = sync(sc, reports)!!
        assertEquals(0.8 + 0.17, r.startS, 1e-6)
        val ring = column(File(sc.dir, "synced/ring.csv"), "x")
        val first = ring.indexOfFirst { !it.isNaN() }
        assertEquals(Math.ceil((30.0 + 0.16 - 1.5 / 100.27 - r.startS) * 100 - 1e-6), first.toDouble(), 1.0)
        assertTrue(ring.drop(first).none { it.isNaN() })
        assertTrue(r.problems.single(), r.problems.single().startsWith("ring started 29.0 s late: NaN before sample $first (its data: 30.00-"))
    }

    @Test fun aStockFirmwareRingIsLeftOutAndDoesNotWidenTheMargin() {
        val sc = session()
        val reports = listOf(
            source(sc, Kind.YOST, "yost_A", span(0.80, 30.0, 100.0)),
            source(sc, Kind.RING, "ring", span(2.0, 29.0, 1.0)))              //about 1 sample a second
        val said = Said()
        val r = sync(sc, reports, said = said)!!
        assertEquals(0.8 + 0.17, r.startS, 1e-6)                              //not 17 s
        assertFalse(File(sc.dir, "synced/ring.csv").exists())
        assertTrue(r.problems.single().startsWith("ring left out: it recorded at 1.00 Hz"))
        assertTrue(said.warn.single().contains("ring left out"))
        assertEquals(listOf("yost_A.csv", "all_accel.csv", "all_data.csv"), r.files)
    }

    @Test fun twoSourcesWithOneNameGetTwoFiles() {
        val sc = session()
        //two rings of one model, both labelled by their advertised name (the engine now adds the address digits)
        val second = File(sc.dir, "raw/ring/second.csv")
        csv(second, "x,y,z", span(1.0, 20.0, 100.0)) { listOf(signal(it, 11.0), 0.0, 1.0) }
        val reports = listOf(
            source(sc, Kind.RING, "ring_COLMI_Ring_2", span(1.0, 20.0, 100.0), f2 = 7.0),
            EngineReport(Kind.RING, true, true, "", "", listOf(SyncSource(Kind.RING, "ring_COLMI_Ring_2", second, "t_s", accel("x,y,z")))))
        val r = sync(sc, reports)!!
        assertEquals(listOf("ring_COLMI_Ring_2.csv", "ring_COLMI_Ring_2_2.csv", "all_accel.csv", "all_data.csv"), r.files)
        val all = File(sc.dir, "synced/all_accel.csv")
        assertEquals(listOf("sample", "t_s", "ring_COLMI_Ring_2_x", "ring_COLMI_Ring_2_y", "ring_COLMI_Ring_2_z",
                            "ring_COLMI_Ring_2_2_x", "ring_COLMI_Ring_2_2_y", "ring_COLMI_Ring_2_2_z"), table(all)[0])
        val a = column(all, "ring_COLMI_Ring_2_x"); val b = column(all, "ring_COLMI_Ring_2_2_x")
        for (k in a.indices step 37) {
            val tt = r.startS + k / 100.0
            assertEquals(signal(tt, 7.0), a[k], 1e-3)
            assertEquals(signal(tt, 11.0), b[k], 1e-3)
        }
        assertTrue(r.lines.contains("this one is written as ring_COLMI_Ring_2_2.csv"))
        //the guard: case does not tell names apart on the phone's storage, and the folder's own files are taken
        assertEquals(listOf("ring", "Ring_2", "all_accel_2", "All_Data_2", "x", "x_2", "x_3"),
            Synchronizer.uniqueFileNames(listOf("ring", "Ring", "all_accel", "All_Data", "x", "x", "x")))
    }

    @Test fun marksOutsideTheFilesAreFlagged() {
        val sc = session()
        val reports = listOf(source(sc, Kind.YOST, "yost_A", span(0.8, 20.0, 100.0)), source(sc, Kind.RING, "ring", span(3.95, 19.0, 100.0)))
        val r = sync(sc, reports, listOf(2.0 to "early tap", 10.0 to "tap", 25.0 to "late, tap"))!!
        val m = table(File(sc.dir, "synced/markers.csv"))
        assertEquals(listOf("0", "1", "0"), m.drop(1).map { it[5] })
        assertTrue(m[1][4].toLong() < 0 && m[3][4].toLong() >= r.rows)
        assertEquals("late  tap", m[3][1])
        val p = r.problems.single()
        assertTrue(p, p.startsWith("2 mark(s) outside the synced files") && p.contains("1 early tap at 2.000 s (before sample 0)") &&
            p.contains("3 late  tap at 25.000 s (after the last row)"))
    }

    @Test fun tooShortOrNothingWritesNothingAndWarns() {
        val sc = session()
        val said = Said()
        assertNull(sync(sc, listOf(source(sc, Kind.YOST, "a", span(0.0, 10.0, 100.0)), source(sc, Kind.RING, "b", span(9.9, 20.0, 100.0))), said = said))
        assertTrue(said.warn.single().startsWith("Synchronized files not written: the devices recorded together for too short a time"))
        assertFalse(File(sc.dir, "synced").exists() || File(sc.dir, Synchronizer.WORK_DIR).exists())
        val said2 = Said()
        assertNull(sync(sc, emptyList(), said = said2))
        assertTrue(said2.warn.single().startsWith("Synchronized files not written"))
    }

    @Test fun aFailurePartWayLeavesNoSyncedFolderAndNeverThrows() {
        val sc = session()
        val reports = listOf(source(sc, Kind.YOST, "a", span(0.0, 10.0, 100.0)), source(sc, Kind.RING, "b", span(1.0, 10.0, 100.0)))
        //a broken mark (null label) fails after the device files were written
        @Suppress("UNCHECKED_CAST")
        val marks = listOf(Pair<Double, String?>(5.0, null)) as List<Pair<Double, String>>
        val said = Said()
        assertNull(sync(sc, reports, marks, said = said))
        assertTrue(said.warn.single(), said.warn.single().startsWith("Synchronized files not written: NullPointerException"))
        assertFalse(File(sc.dir, "synced").exists())
        assertFalse(File(sc.dir, Synchronizer.WORK_DIR).exists())
        //a file that cannot be read at all: left out, the others written
        val bad = File(sc.dir, "raw/dir.csv").also { it.mkdirs() }
        val r = sync(sc, reports + EngineReport(Kind.PHONE, true, true, "", "", listOf(SyncSource(Kind.PHONE, "phone_x", bad, "t_s", accel("x,y,z")))))!!
        assertTrue(r.problems.single(), r.problems.single().startsWith("phone_x left out: its file could not be read"))
        assertEquals(listOf("a.csv", "b.csv", "all_accel.csv", "all_data.csv"), r.files)
        assertTrue(File(sc.dir, "synced/a.csv").exists())
    }

    @Test fun columnsByPositionUnsortedRowsAndExactSizeStorage() {
        val sc = session()
        val f = File(sc.dir, "raw/yost/s.csv")
        f.parentFile.mkdirs()
        //two columns with the same name: the position decides. Rows out of order are sorted
        val rows = (0 until 600).map { it / 100.0 }.shuffled(java.util.Random(1))
        f.writeText("t_s,time64,v,v,big,state\n" + rows.joinToString("") {
            String.format(Locale.US, "%.6f,%d,%.6f,%.6f,%s,%d\n", it, 123, 2.0 + it, 5.0, "30.41234567890123", 20261127) })
        val src = SyncSource(Kind.YOST, "y", f, "t_s", listOf(ColSpec("v", ColMode.SIGNAL, index = 2), ColSpec("v", ColMode.SIGNAL, index = 3),
            ColSpec("big", ColMode.SIGNAL), ColSpec("state", ColMode.NEAREST)))
        val table = Synchronizer.read(src)!!
        assertEquals(600, table.t.size)                                      //exact size
        assertTrue((1 until table.t.size).all { table.t[it] > table.t[it - 1] })
        for (i in 0 until 600) assertEquals(2.0 + table.t[i], table.cols[0][i], 1e-6)
        assertEquals(5.0, table.cols[1][10], 0.0)
        assertFalse(table.cols[0].wide)                                      //floats
        assertTrue(table.cols[2].wide)                                       //17 digits: a double
        assertEquals(30.41234567890123, table.cols[2][0], 0.0)
        assertTrue(table.cols[3].wide)                                       //a state: copied exactly
        assertEquals(20261127.0, table.cols[3][0], 0.0)
        val r = sync(sc, listOf(EngineReport(Kind.YOST, true, true, "", "", listOf(src))))!!
        val out = table(File(sc.dir, "synced/y.csv"))
        assertEquals(listOf("sample", "t_s", "v", "v_2", "big", "state"), out[0])
        assertEquals("20261127.0000000", out[100][5])
        assertTrue(r.rows > 500)
        //the probe: rows, span, own rate
        val p = Synchronizer.probe(src)!!
        assertEquals(600, p.rows); assertEquals(0.0, p.first, 0.0); assertEquals(5.99, p.last, 1e-9); assertEquals(100.0, p.rate, 1e-6)
        assertEquals(listOf(2, 0, 1, 3), Synchronizer.sortOrder(doubleArrayOf(1.0, 1.0, 0.5, 2.0)).toList())
    }

    @Test fun numbersParseLikeParseDouble() {
        val p = Synchronizer.NumParser()
        val rnd = java.util.Random(3)
        val texts = ArrayList(listOf("0", "-0", "-0.000", "12", "1e-5", "NaN", "", " 3.5 ", "abc", "+2.5", ".5", "5.", "-.5", "-", ".",
            "123456789012345", "1234567890123456", "0.00000000000000000000001", "30.41234567890123", "1.0E10", "Infinity"))
        repeat(20000) {
            val v = (rnd.nextDouble() - 0.5) * Math.pow(10.0, rnd.nextInt(12) - 5.0)
            texts.add(String.format(Locale.US, "%.${rnd.nextInt(10)}f", v))
            texts.add(v.toFloat().toString()); texts.add(v.toString())
        }
        for (s in texts) {
            val got = p.parse("x,$s,y", 2, 2 + s.length)
            val want = try { java.lang.Double.parseDouble(s) } catch (_: NumberFormatException) { Double.NaN }
            assertEquals("'$s'", want, got, 0.0)
            if (!want.isNaN()) assertEquals("'$s' sign", 1.0 / want > 0, 1.0 / got > 0)
        }
        p.parse("0.12345678", 0, 10); assertEquals(8, p.digits)
        p.parse("30.41234567890123", 0, 17); assertEquals(16, p.digits)
        p.parse("-0.0001250", 0, 10); assertEquals(4, p.digits)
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

    //------------------------------------------------------------------ all_data.csv
    /** all_data.csv = sample,t_s and then every value column of [files], in that order, with the same text on every row. */
    private fun allDataRowsMatch(sc: SessionContext, files: List<String>) {
        val all = table(File(sc.dir, "synced/all_data.csv"))
        val parts = files.map { table(File(sc.dir, "synced/$it")) }
        assertEquals(listOf("sample", "t_s") + files.zip(parts).flatMap { (f, t) -> t[0].drop(2).map { "${f.removeSuffix(".csv")}_$it" } }, all[0])
        for (p in parts) assertEquals(p.size, all.size)
        for (k in 1 until all.size) assertEquals("row $k", parts[0][k].take(2) + parts.flatMap { it[k].drop(2) }, all[k])
    }

    @Test fun allDataHoldsEveryRecordedColumnOfEveryDevice() {
        val sc = session()
        //a Yost sensor with q, cA, cG and a count, the phone's gyroscope and orientation, and a ring that started 20 s late
        val y = File(sc.dir, "raw/yost/S1.csv")
        csv(y, "qx,qy,qz,qw,cAx,cAy,cAz,cGx,cGy,cGz,battery", span(0.8, 40.0, 100.0)) {
            val a = 0.3 * sin(2 * PI * 0.5 * it)
            listOf(sin(a), 0.0, 0.0, cos(a), sin(2 * PI * 5 * it), 0.0, 1.0, 0.1 * cos(2 * PI * 3 * it), 0.2, -0.3, 87.0)
        }
        val ySpecs = listOf("qx", "qy", "qz", "qw").map { ColSpec(it, ColMode.QUAT, group = 1) } +
            listOf("cAx", "cAy", "cAz").map { ColSpec(it, ColMode.SIGNAL, accel = true) } +
            listOf("cGx", "cGy", "cGz").map { ColSpec(it, ColMode.SIGNAL) } + ColSpec("battery", ColMode.NEAREST)
        val g = File(sc.dir, "raw/phone/gyro.csv")
        csv(g, "x_rad_s,y_rad_s,z_rad_s", span(0.3, 40.0, 124.9)) { listOf(0.01, sin(2 * PI * 2 * it), -0.02) }
        val o = File(sc.dir, "raw/phone/orientation.csv")
        csv(o, "qw,qx,qy,qz,yaw_deg", span(0.3, 40.0, 124.9)) { val a = 0.2 * it; listOf(cos(a), 0.0, 0.0, sin(a), (40.0 * it) % 360 - 180) }
        val reports = listOf(
            EngineReport(Kind.YOST, true, true, "", "", listOf(SyncSource(Kind.YOST, "yost_S1", y, "t_s", ySpecs))),
            source(sc, Kind.RING, "ring", span(20.0, 40.0, 100.0)),
            EngineReport(Kind.PHONE, true, true, "", "", listOf(
                SyncSource(Kind.PHONE, "phone_gyro", g, "t_s", listOf("x_rad_s", "y_rad_s", "z_rad_s").map { ColSpec(it, ColMode.SIGNAL) }),
                SyncSource(Kind.PHONE, "phone_orientation", o, "t_s",
                    listOf("qw", "qx", "qy", "qz").map { ColSpec(it, ColMode.QUAT) } + ColSpec("yaw_deg", ColMode.ANGLE_DEG)))))
        val r = sync(sc, reports)!!
        val devices = listOf("yost_S1.csv", "ring.csv", "phone_gyro.csv", "phone_orientation.csv")
        assertEquals(devices + listOf("all_accel.csv", "all_data.csv"), r.files)
        allDataRowsMatch(sc, devices)
        val all = table(File(sc.dir, "synced/all_data.csv"))
        assertEquals(listOf("sample", "t_s", "yost_S1_qx", "yost_S1_qy", "yost_S1_qz", "yost_S1_qw", "yost_S1_cAx", "yost_S1_cAy", "yost_S1_cAz",
            "yost_S1_cGx", "yost_S1_cGy", "yost_S1_cGz", "yost_S1_battery", "ring_x", "ring_y", "ring_z",
            "phone_gyro_x_rad_s", "phone_gyro_y_rad_s", "phone_gyro_z_rad_s",
            "phone_orientation_qw", "phone_orientation_qx", "phone_orientation_qy", "phone_orientation_qz", "phone_orientation_yaw_deg"), all[0])
        //the late ring: NaN in its columns before its data, numbers in everyone else's
        val ringX = all[0].indexOf("ring_x")
        assertEquals("NaN", all[1][ringX])
        assertTrue(all[1].filterIndexed { i, _ -> i < ringX || i > ringX + 2 }.none { it == "NaN" })
        assertFalse(all.last()[ringX] == "NaN")
        //the values themselves: the gyro's 2 Hz sine, the count copied as recorded
        val gy = all[0].indexOf("phone_gyro_y_rad_s")
        for (k in 1 until all.size step 53) assertEquals(sin(2 * PI * 2 * (r.startS + (k - 1) / 100.0)), all[k][gy].toDouble(), 1e-3)
        val bat = all[0].indexOf("yost_S1_battery")
        assertTrue(all.drop(1).all { it[bat] == "87.0000000" })
        assertTrue(File(sc.dir, "synced/info.txt").readText().contains("all_data.csv puts every column of every device file side by side"))
    }

    @Test fun theWatchAccelerometerGoesIntoAllAccelAndEveryWatchColumnIntoAllData() {
        val sc = session()
        //the phone's accelerometer, and the watch's three files with the same columns as the phone's
        val pa = File(sc.dir, "raw/phone/accel.csv")
        csv(pa, "x_g,y_g,z_g", span(0.3, 30.0, 124.9)) { listOf(signal(it), 0.0, 1.0) }
        val wa = File(sc.dir, "raw/watch/accel.csv")
        csv(wa, "x_g,y_g,z_g", span(0.9, 30.0, 99.8)) { listOf(0.0, signal(it), 1.0) }
        val wg = File(sc.dir, "raw/watch/gyro.csv")
        csv(wg, "x_rad_s,y_rad_s,z_rad_s", span(0.9, 30.0, 99.8)) { listOf(0.01, sin(2 * PI * 2 * it), -0.02) }
        val wo = File(sc.dir, "raw/watch/orientation.csv")
        csv(wo, "qw,qx,qy,qz,yaw_deg,pitch_deg,roll_deg", span(0.9, 30.0, 99.8)) { val a = 0.2 * it; listOf(cos(a), 0.0, 0.0, sin(a), 10.0, 0.0, 0.0) }
        fun accelSpecs() = listOf("x_g", "y_g", "z_g").map { ColSpec(it, ColMode.SIGNAL, accel = true) }
        val orient = listOf("qw", "qx", "qy", "qz").map { ColSpec(it, ColMode.QUAT) } +
            listOf("yaw_deg", "pitch_deg", "roll_deg").map { ColSpec(it, ColMode.ANGLE_DEG) }
        val reports = listOf(
            EngineReport(Kind.PHONE, true, true, "", "", listOf(SyncSource(Kind.PHONE, "phone_accel", pa, "t_s", accelSpecs()))),
            EngineReport(Kind.WATCH, true, true, "", "", listOf(
                SyncSource(Kind.WATCH, "watch_accel", wa, "t_s", accelSpecs()),
                SyncSource(Kind.WATCH, "watch_gyro", wg, "t_s", listOf("x_rad_s", "y_rad_s", "z_rad_s").map { ColSpec(it, ColMode.SIGNAL) }),
                SyncSource(Kind.WATCH, "watch_orientation", wo, "t_s", orient))))
        val r = sync(sc, reports)!!
        val devices = listOf("phone_accel.csv", "watch_accel.csv", "watch_gyro.csv", "watch_orientation.csv")
        assertEquals(devices + listOf("all_accel.csv", "all_data.csv"), r.files)
        val accel = table(File(sc.dir, "synced/all_accel.csv"))
        assertEquals(listOf("sample", "t_s", "phone_accel_x", "phone_accel_y", "phone_accel_z", "watch_accel_x", "watch_accel_y", "watch_accel_z"), accel[0])
        //the watch's y axis carries the 5 Hz sine
        val wy = accel[0].indexOf("watch_accel_y")
        for (k in 1 until accel.size step 97) assertEquals(signal(r.startS + (k - 1) / 100.0), accel[k][wy].toDouble(), 1e-3)
        allDataRowsMatch(sc, devices)
        val all = table(File(sc.dir, "synced/all_data.csv"))[0]
        assertEquals(listOf("watch_accel_x_g", "watch_accel_y_g", "watch_accel_z_g", "watch_gyro_x_rad_s", "watch_gyro_y_rad_s",
            "watch_gyro_z_rad_s", "watch_orientation_qw", "watch_orientation_qx", "watch_orientation_qy", "watch_orientation_qz",
            "watch_orientation_yaw_deg", "watch_orientation_pitch_deg", "watch_orientation_roll_deg"), all.filter { it.startsWith("watch_") })
        //the README of synced/ names the watch files and where their columns go
        val info = File(sc.dir, "synced/info.txt").readLines().joinToString(" ")
        assertTrue(info.contains("The Galaxy Watch files here are watch_accel.csv, watch_gyro.csv and watch_orientation.csv, made from " +
            "raw/watch/accel.csv, gyro.csv and orientation.csv."))
        assertTrue(info.contains("The watch accelerometer is there as watch_accel_x, watch_accel_y and watch_accel_z."))
        assertTrue(info.contains("Every watch column is there too, named watch_accel_<column>, watch_gyro_<column> and watch_orientation_<column>."))
    }

    @Test fun allDataIsWrittenWithoutAnyAccelerometer() {
        val sc = session()
        val g = File(sc.dir, "raw/phone/gyro.csv")
        csv(g, "x_rad_s,y_rad_s,z_rad_s", span(0.3, 10.0, 124.9)) { listOf(0.01, sin(2 * PI * 2 * it), -0.02) }
        val r = sync(sc, listOf(EngineReport(Kind.PHONE, true, true, "", "", listOf(
            SyncSource(Kind.PHONE, "phone_gyro", g, "t_s", listOf("x_rad_s", "y_rad_s", "z_rad_s").map { ColSpec(it, ColMode.SIGNAL) })))))!!
        assertEquals(listOf("phone_gyro.csv", "all_data.csv"), r.files)
        assertFalse(File(sc.dir, "synced/all_accel.csv").exists())
        allDataRowsMatch(sc, listOf("phone_gyro.csv"))
    }

    @Test fun allDataNamesStayUnique() {
        val sc = session()
        //file "a" with column "b_c" and file "a_b" with column "c" would both give a_b_c
        val a = File(sc.dir, "raw/yost/a.csv"); val b = File(sc.dir, "raw/yost/ab.csv")
        csv(a, "b_c", span(0.0, 10.0, 100.0)) { listOf(1.0) }
        csv(b, "c", span(0.0, 10.0, 100.0)) { listOf(2.0) }
        val r = sync(sc, listOf(EngineReport(Kind.YOST, true, true, "", "", listOf(
            SyncSource(Kind.YOST, "a", a, "t_s", listOf(ColSpec("b_c", ColMode.SIGNAL))),
            SyncSource(Kind.YOST, "a_b", b, "t_s", listOf(ColSpec("c", ColMode.SIGNAL)))))))!!
        assertEquals(listOf("a.csv", "a_b.csv", "all_data.csv"), r.files)
        val all = table(File(sc.dir, "synced/all_data.csv"))
        assertEquals(listOf("sample", "t_s", "a_b_c", "a_b_c_2"), all[0])
        assertEquals(listOf("1.0000000", "2.0000000"), all[1].drop(2))
    }

    @Test fun mergeRefusesFilesThatAreNotOnTheSameRows() {
        val d = tmp.newFolder()
        fun file(name: String, text: String) = File(d, name).also { it.writeText(text) }
        val a = file("a.csv", "sample,t_s,x\n0,0.00,1\n1,0.01,2\n")
        val b = file("b.csv", "sample,t_s,y\n0,0.00,3\n2,0.02,4\n")
        val c = file("c.csv", "sample,t_s,z\n0,0.00,5\n")
        val e = file("e.csv", "sample,t_s\n0,0.00\n1,0.01\n")
        for ((pair, why) in listOf(listOf(a, b) to "differ in sample or time at row 1", listOf(a, c) to "end at different rows")) {
            try {
                Synchronizer.merge(pair, File(d, "all.csv"), listOf("a", "b"), null, emptyList(), emptyList())
                throw AssertionError("no error for $pair")
            } catch (x: java.io.IOException) { assertTrue(x.message, x.message!!.contains(why)) }
        }
        //a file with no value columns adds nothing. all_accel picks its columns, and a missing one is NaN
        Synchronizer.merge(listOf(a, e), File(d, "all.csv"), listOf("a_x"), File(d, "acc.csv"), listOf(0 to 2, 0 to 5, 1 to 2), listOf("p", "q", "r"))
        assertEquals("sample,t_s,a_x\n0,0.00,1\n1,0.01,2\n", File(d, "all.csv").readText())
        assertEquals("sample,t_s,p,q,r\n0,0.00,1,NaN,NaN\n1,0.01,2,NaN,NaN\n", File(d, "acc.csv").readText())
    }

    @Test fun aFailedAllDataKeepsEveryOtherFile() {
        val d = tmp.newFolder()
        val a = File(d, "a.csv").also { it.writeText("sample,t_s,x,y,z\n0,0.00,1,2,3\n1,0.01,4,5,6\n") }
        val problems = ArrayList<String>()
        //all_data.csv cannot be created (as on a full phone): left out with a problem line, all_accel.csv still written
        val names = Synchronizer.mergeAll(listOf(a), listOf("a_x", "a_y", "a_z"), listOf(0 to 2, 0 to 3, 0 to 4), listOf("a_x", "a_y", "a_z"),
            File(d, "missing/all_data.csv"), File(d, "all_accel.csv")) { problems.add(it) }
        assertEquals(listOf("all_accel.csv"), names)
        assertEquals("sample,t_s,a_x,a_y,a_z\n0,0.00,1,2,3\n1,0.01,4,5,6\n", File(d, "all_accel.csv").readText())
        val p = problems.single()
        assertTrue(p, p.startsWith("all_data.csv not written (") && p.contains("tools/make_all_data.py"))
        //no accelerometer at all: nothing written, nothing thrown
        assertEquals(emptyList<String>(), Synchronizer.mergeAll(listOf(a), listOf("a_x"), emptyList(), emptyList(),
            File(d, "missing/all_data.csv"), File(d, "unused.csv")) {})
        assertFalse(File(d, "unused.csv").exists())
        //nothing fails: both, all_accel.csv first
        assertEquals(listOf("acc2.csv", "all_data.csv"), Synchronizer.mergeAll(listOf(a), listOf("a_x", "a_y", "a_z"), listOf(0 to 2),
            listOf("a_x"), File(d, "all_data.csv"), File(d, "acc2.csv")) {})
        //device files that do not line up are not a full phone: it throws, with or without accelerometer columns
        val b = File(d, "b.csv").also { it.writeText("sample,t_s,y\n0,0.00,3\n2,0.02,4\n") }
        for (acc in listOf(listOf(0 to 2), emptyList())) {
            try {
                Synchronizer.mergeAll(listOf(a, b), listOf("p", "q"), acc, acc.map { "p" }, File(d, "x.csv"), File(d, "y.csv")) {}
                throw AssertionError("no error")
            } catch (x: java.io.IOException) { assertTrue(x.message, x.message!!.contains("differ in sample or time")) }
        }
    }
}
