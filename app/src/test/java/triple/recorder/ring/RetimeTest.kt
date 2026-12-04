package triple.recorder.ring

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.Locale
import java.util.Random

/**
 * The streaming re-timing must give what RingFiles.retime (the proven one) gives: the same segments and the same
 * rows, except t_s, which it writes to 1 us instead of 1 ms (the same time, rounded less).
 */
class RetimeTest {
    private val header = "time_iso,unix_ms,t_s,x_g,y_g,z_g,mag_g,roll_deg,pitch_deg,still,x_counts,y_counts,z_counts,link,seq,slot,rx_t_s"

    /** A recording like the ring's: bursts every 0.2 s with Bluetooth jitter, gaps, lost samples, stock rows. */
    private fun synthetic(seed: Long, chipHz: Double, nominalHz: Double): String {
        val rnd = Random(seed)
        val sb = StringBuilder(header).append('\n')
        var seq = 0L
        fun row(ts: Double, slot: Long, rx: Double) {
            sb.append(String.format(Locale.US, "x,%d,%.3f,0.1,0.2,1.0,1.02,0.0,0.0,1,1,2,8192,1,%d,%d,%.3f\n",
                (ts * 1000).toLong(), ts, seq, slot, rx))
        }
        fun segment(start: Double, seconds: Double) {
            var tick = start
            var sent = (start * chipHz).toLong()
            while (tick < start + seconds) {
                tick += 0.2
                val due = (tick * chipHz).toLong()
                val rx = tick + 0.03 + (rnd.nextDouble() - 0.5) * 0.12
                while (sent < due) { sent++; seq++; row(rx - (due - sent) / nominalHz, seq % 82, rx) }
            }
        }
        segment(1.0, 12.0)
        seq += 7                                                     //missed samples: a new segment
        segment(13.5, 6.0)
        sb.append("\n")                                              //a blank line is dropped
        sb.append(String.format(Locale.US, "x,0,%.3f,0,0,1,1,0,0,1,0,0,8192,1,%d,-1,%.3f\n", 20.0, seq + 1, 20.0))   //stock row: kept as is
        seq += 1
        segment(22.0, 2.0)                                           //after a pause: short, nominal rate
        segment(30.0, 9.0)
        return sb.toString()
    }

    private fun bothWays(text: String, nominalHz: Double, wall: Long = 1_700_000_000_000L) {
        val a = Files.createTempDirectory("retimeA").toFile()
        val b = Files.createTempDirectory("retimeB").toFile()
        val old = RingFiles(a, 0L, wall)
        old.close()
        File(a, "accel.csv").writeText(text)
        File(b, "accel.csv").writeText(text)
        val segsOld = old.retime(nominalHz)
        val segsNew = Retime.run(File(b, "accel.csv"), wall, nominalHz)
        assertEquals(segsOld, segsNew)
        sameExceptTime(File(a, "accel.csv").readLines(), File(b, "accel.csv").readLines())
        assertFalse(File(b, "accel.csv.retime").exists())
    }

    /** Every column equal, except t_s (column 2) of a buffered row: 6 decimals, within 0.5 ms of the 3-decimal one. */
    private fun sameExceptTime(old: List<String>, new: List<String>) {
        assertEquals(old.size, new.size)
        assertEquals(old[0], new[0])
        for (i in 1 until old.size) {
            val o = old[i].split(','); val n = new[i].split(',')
            assertEquals(o.size, n.size)
            for (k in o.indices) if (k != 2) assertEquals("row $i column $k", o[k], n[k])
            if (o[15].toInt() < 0) { assertEquals(o[2], n[2]); continue }       //stock row: kept as is
            assertEquals("row $i: ${n[2]}", 6, n[2].substringAfter('.').length)
            assertEquals("row $i", o[2].toDouble(), n[2].toDouble(), 0.0005 + 1e-9)
        }
    }

    @Test fun ringTimesKeepMicroseconds() {
        //99.7 Hz: with 1 ms rounding the steps would be 10 and 11 ms, whereas with 1 us they are all 1 / rate
        val f = File(Files.createTempDirectory("retimeE").toFile(), "accel.csv")
        f.writeText(synthetic(3L, 99.7, 100.0))
        val segs = Retime.run(f, 0L, 100.0)
        val first = segs[0]
        assertTrue(first.fitted)
        val rows = f.readLines().drop(1).map { it.split(',') }.filter { it[15].toInt() >= 0 }.take(first.samples)
        val t = rows.map { it[2].toDouble() }
        for (i in 1 until t.size) assertEquals(1.0 / first.rateHz, t[i] - t[i - 1], 2e-6)
        assertEquals(first.startS, t[0], 1e-6)
    }

    @Test fun sameAsRingFilesAt100Hz() {
        for (seed in 1L..4L) bothWays(synthetic(seed, 99.7, 100.0), 100.0)
    }

    @Test fun sameAsRingFilesAt25Hz() {
        for (seed in 5L..7L) bothWays(synthetic(seed, 25.6, 25.0), 25.0)
    }

    @Test fun sameAsRingFilesWhenTheFitIsOffNominal() {
        bothWays(synthetic(11L, 90.0, 100.0), 100.0)               //10 % off: falls back to the nominal rate
    }

    @Test fun nothingToRetime() {
        val d = Files.createTempDirectory("retimeC").toFile()
        val f = File(d, "accel.csv")
        assertTrue(Retime.run(f, 0L).isEmpty())                     //no file
        f.writeText("$header\n")
        assertTrue(Retime.run(f, 0L).isEmpty())                     //header only
        val stock = "$header\nx,0,0.500,0,0,1,1,0,0,1,0,0,8192,1,1,-1,0.500\nx,0,1.500,0,0,1,1,0,0,1,0,0,8192,1,2,-1,1.500\n"
        f.writeText(stock)
        assertTrue(Retime.run(f, 0L).isEmpty())                     //stock firmware rows only: left alone
        assertEquals(stock, f.readText())
        f.writeText("a,b,c\n1,2,3\n4,5,6\n")
        assertTrue(Retime.run(f, 0L).isEmpty())                     //not an accel.csv
    }

    @Test fun aLongRecordingIsRetimedInPlace() {
        //an hour at 100 Hz, in the streaming version only (the old one would need about 400 MB here)
        val d = Files.createTempDirectory("retimeD").toFile()
        val f = File(d, "accel.csv")
        val n = 360_000
        f.bufferedWriter().use { w ->
            w.write(header); w.write("\n")
            for (i in 1..n) {
                val rx = 1.0 + (i / 20) * 0.2 + 0.03
                w.write(String.format(Locale.US, "x,0,0.000,0,0,1,1,0,0,1,0,0,8192,1,%d,%d,%.3f\n", i, i % 82, rx))
            }
        }
        val segs = Retime.run(f, 0L, 100.0)
        assertEquals(1, segs.size)
        assertEquals(n, segs[0].samples)
        assertEquals(100.0, segs[0].rateHz, 0.01)
        var rows = 0
        var prev = Double.NEGATIVE_INFINITY
        f.forEachLine { line ->
            if (line != header) {
                val c = line.split(',')
                assertTrue(c[0].startsWith("19"))                    //time_iso written (wall clock 0 = 1970)
                val t = c[2].toDouble()
                assertTrue(t >= prev)
                prev = t; rows++
            }
        }
        assertEquals(n, rows)
        assertEquals(0.84 + n / 100.0, prev, 0.002)                   //newest of the first burst: seq 19 at 1.03 s
    }
}
