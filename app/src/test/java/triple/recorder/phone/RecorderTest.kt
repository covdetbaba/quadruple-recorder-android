package triple.recorder.phone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.concurrent.thread

class RecorderTest {
    private fun tempDir(): File = Files.createTempDirectory("phone").toFile().also { it.deleteOnExit() }

    /** The test thread plays the sensor thread: put, then close, then wait for the writer. */
    private fun finish(rec: PhoneRecorder): List<StreamResult> {
        rec.closeProducers()
        rec.joinWriter(20_000)
        assertFalse("writer still running", rec.writerAlive)
        return rec.results()
    }

    /** "s.fffffffff" for a whole number of nanoseconds, built without the code under test. */
    private fun ts(ns: Long): String {
        val neg = ns < 0
        val a = Math.abs(ns)
        return (if (neg) "-" else "") + (a / 1_000_000_000L) + "." + (a % 1_000_000_000L).toString().padStart(9, '0')
    }

    @Test fun fiveHundredHzAccelAndGyroExactRows() {
        val dir = tempDir()
        val t0 = 5_000_000_000L
        val rec = PhoneRecorder(dir, t0, listOf(StreamSpec(PhoneStream.ACCEL), StreamSpec(PhoneStream.GYRO)), chunkSize = 256)
        rec.open(); rec.startWriter()
        val a = rec.streams[0]; val g = rec.streams[1]
        val n = 3000
        for (k in 0 until n) {
            val t = t0 + 1_000_000L + k * 2_000_000L
            a.put(t, floatArrayOf(0f, 0f, 9.80665f), 3)
            g.put(t + 250_000L, floatArrayOf(0.001f * (k % 7), 0f, -0.5f), 3)
        }
        assertEquals(n.toLong(), a.count)
        assertEquals(500.0, a.rateNow(), 1e-9)
        val res = finish(rec)

        val al = File(dir, "accel.csv").readLines()
        assertEquals(n + 1, al.size)
        assertEquals("t_s,x_g,y_g,z_g", al[0])
        assertEquals("0.001000000,0.0000000,0.0000000,1.0000000", al[1])
        assertEquals("0.003000000,0.0000000,0.0000000,1.0000000", al[2])
        assertEquals("5.999000000,0.0000000,0.0000000,1.0000000", al[n])
        for (k in 0 until n) assertEquals(ts(1_000_000L + k * 2_000_000L), al[k + 1].substringBefore(','))

        val gl = File(dir, "gyro.csv").readLines()
        assertEquals(n + 1, gl.size)
        assertEquals("t_s,x_rad_s,y_rad_s,z_rad_s", gl[0])
        assertEquals("0.001250000,0.0000000,0.0000000,-0.5000000", gl[1])
        assertEquals("0.007250000,0.0030000,0.0000000,-0.5000000", gl[4])

        for (r in res) {
            assertEquals(n.toLong(), r.quality.samples)
            assertEquals(n.toLong(), r.rows)
            assertEquals(500.0, r.quality.rateHz, 1e-9)
            assertEquals(2000L, r.quality.medianUs)
            assertEquals(0L, r.quality.gaps)
            assertEquals(2_000_000L, r.quality.longestNs)
            assertTrue(r.lossless)
        }
        assertEquals("accel 500.0 Hz · gyro 500.0 Hz · 0 gaps", PhoneText.summary(res))
    }

    @Test fun deliberateGapIsFound() {
        val dir = tempDir()
        val t0 = 0L
        val rec = PhoneRecorder(dir, t0, listOf(StreamSpec(PhoneStream.ACCEL), StreamSpec(PhoneStream.GYRO)))
        rec.open(); rec.startWriter()
        val v = floatArrayOf(0f, 0f, 9.80665f)
        for (k in 0 until 2500) {
            val t = k * 2_000_000L
            if (k !in 1000..1002) rec.streams[0].put(t, v, 3)       //three accel samples lost
            rec.streams[1].put(t, v, 3)
        }
        val res = finish(rec)
        val q = res[0].quality
        assertEquals(2497L, q.samples)
        assertEquals(1L, q.gaps)
        assertEquals(3L, q.missing)
        assertEquals(8_000_000L, q.longestNs)
        assertEquals(999 * 2_000_000L, q.longestAtNs)
        assertEquals(listOf(8_000_000L to 999 * 2_000_000L), q.largestGaps)
        assertFalse(res[0].lossless)
        assertTrue(res[1].lossless)
        assertTrue(PhoneText.summary(res).endsWith("1 gap"))
        assertTrue(PhoneText.qualityLines(res[0], t0).any { it.contains("about 3 samples missing") })
        assertEquals(2498, File(dir, "accel.csv").readLines().size)
    }

    @Test fun uncalibratedFilesAndEarlyEvents() {
        val dir = tempDir()
        val t0 = 10_000_000_000L
        val rec = PhoneRecorder(dir, t0, listOf(StreamSpec(PhoneStream.ACCEL, true), StreamSpec(PhoneStream.GYRO, true)))
        rec.open(); rec.startWriter()
        rec.streams[0].put(t0 - 500_000, floatArrayOf(9.80665f, 0f, 0f, 0.0980665f, 0f, 0f), 6)   //just before t = 0: kept
        rec.streams[0].put(t0 + 1_500_000, floatArrayOf(9.80665f, 0f, 0f, 0.0980665f, 0f, 0f, 99f), 7)  //extra values ignored
        rec.streams[1].put(t0, floatArrayOf(0.1f, 0f, 0f, 0.001f, 0.002f, 0.003f), 6)
        val res = finish(rec)
        val al = File(dir, "accel.csv").readLines()
        assertEquals("t_s,x_g,y_g,z_g,bias_x_g,bias_y_g,bias_z_g", al[0])
        assertEquals("-0.000500000,1.0000000,0.0000000,0.0000000,0.0100000,0.0000000,0.0000000", al[1])
        assertEquals("0.001500000,1.0000000,0.0000000,0.0000000,0.0100000,0.0000000,0.0000000", al[2])
        val gl = File(dir, "gyro.csv").readLines()
        assertEquals("t_s,x_rad_s,y_rad_s,z_rad_s,drift_x_rad_s,drift_y_rad_s,drift_z_rad_s", gl[0])
        assertEquals("0.000000000,0.1000000,0.0000000,0.0000000,0.0010000,0.0020000,0.0030000", gl[1])
        assertEquals(2L, res[0].rows)
    }

    @Test fun eventsAfterCloseAreRefusedAndCounted() {
        val dir = tempDir()
        val rec = PhoneRecorder(dir, 0L, listOf(StreamSpec(PhoneStream.MAG)))
        rec.open(); rec.startWriter()
        val s = rec.streams[0]
        for (k in 0 until 10) assertTrue(s.put(k * 10_000_000L, floatArrayOf(1f, 2f, 3f), 3))
        rec.closeProducers()
        assertFalse(s.put(100_000_000L, floatArrayOf(1f, 2f, 3f), 3))
        rec.joinWriter(5000)
        val r = rec.results()[0]
        assertEquals(10L, r.rows)
        assertEquals(1L, r.lateDrops)
        assertFalse(r.lossless)
    }

    @Test fun openFailsWhenAFileCannotBeMade() {
        val dir = tempDir()
        File(dir, "gyro.csv").mkdirs()                    //a folder where the file should go
        val rec = PhoneRecorder(dir, 0L, listOf(StreamSpec(PhoneStream.ACCEL), StreamSpec(PhoneStream.GYRO)))
        try { rec.open(); fail("open should fail") } catch (_: Exception) {}
    }

    @Test fun producerThreadAgainstWriterThread() {
        val dir = tempDir()
        //tiny chunks and a fast writer: chunks are linked, drained and recycled thousands of times
        val rec = PhoneRecorder(dir, 0L, listOf(StreamSpec(PhoneStream.MAG), StreamSpec(PhoneStream.GYRO)),
            chunkSize = 64, idleMs = 1, flushMs = 5)
        rec.open(); rec.startWriter()
        val n = 200_000
        val producer = thread(name = "fake-sensor") {
            val v = FloatArray(3)
            for (k in 0 until n) {
                v[0] = k.toFloat(); v[1] = -k.toFloat(); v[2] = 0.5f
                rec.streams[0].put(k * 2_000_000L, v, 3)
                rec.streams[1].put(k * 2_000_000L + 1000, v, 3)
                if (k % 20_000 == 0) Thread.sleep(2)      //let the writer catch up and fall behind in turns
            }
            rec.closeProducers()                          //on the producer's own thread, as the engine does
        }
        producer.join(60_000)
        rec.joinWriter(60_000)
        assertFalse(rec.writerAlive)
        val lines = File(dir, "mag.csv").readLines()
        assertEquals(n + 1, lines.size)
        for (k in 0 until n) {
            val y = if (k == 0) "0.0000" else "-$k.0000"
            val want = "${ts(k * 2_000_000L)},$k.0000,$y,0.5000"
            if (lines[k + 1] != want) fail("row $k: '${lines[k + 1]}' != '$want'")
        }
        for (r in rec.results()) {
            assertEquals(n.toLong(), r.rows)
            assertEquals(0L, r.unwritten)
            assertTrue(r.lossless)
        }
        assertEquals(0L, rec.pending)
    }
}

class BufferTest {
    @Test fun chunksNanAndRecycling() {
        val b = SampleBuffer(width = 3, chunkSize = 4)
        val got = ArrayList<String>()
        val sink = SampleBuffer.Sink { t, v, off -> got.add("$t:${v[off]},${v[off + 1]},${v[off + 2]}") }
        for (round in 0 until 5) {
            for (k in 0 until 7) {
                val i = round * 7 + k
                b.put(i.toLong(), floatArrayOf(i.toFloat(), 1f), 2)        //third value missing
            }
            assertEquals(7L, b.pending)
            assertEquals(7, b.drain(sink))
            assertEquals(0L, b.pending)
        }
        assertEquals(35, got.size)
        for (i in 0 until 35) assertEquals("$i:${i.toFloat()},1.0,NaN", got[i])
        b.close()
        assertFalse(b.put(99, floatArrayOf(1f, 2f, 3f), 3))
        assertEquals(1L, b.lateDrops)
        assertEquals(0, b.drain(sink))
    }
}
