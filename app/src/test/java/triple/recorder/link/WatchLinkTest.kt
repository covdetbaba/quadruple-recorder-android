package triple.recorder.link

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException

class WatchLinkTest {

    private fun sensor(type: Int) = SensorInfo(type, true, "LSM6DSO Accelerometer", "STMicro", 1, 5000, 1_000_000, 78.4f, 0.0024f, 0, 450, false)

    @Test
    fun pingPongStartPreviewRoundTrip() {
        val p = Ping.decode(Ping(WatchLink.VERSION, 123_456_789_012L).encode())
        assertEquals(WatchLink.VERSION, p.version); assertEquals(123_456_789_012L, p.token)

        val q = Pong.decode(Pong(1, 5L, 6L, 7L).encode())
        assertEquals(5L, q.token); assertEquals(6L, q.rxNs); assertEquals(7L, q.txNs)

        val s = Start(1, "2026-12-03_17-00-00_bridge1_run01",
            listOf(StreamRequest(WatchLink.ACCEL, false, WatchLink.TYPE_ACCELEROMETER, 10_000),
                StreamRequest(WatchLink.ORIENTATION, true, WatchLink.TYPE_ROTATION_VECTOR, 10_000)), 100_000, -1, 25f)
        val s2 = Start.decode(s.encode())
        assertEquals(s.session, s2.session)
        assertEquals(2, s2.streams.size)
        assertEquals(WatchLink.ORIENTATION, s2.streams[1].stream)
        assertTrue(s2.streams[1].extra)
        assertEquals(5, s2.streams[1].width)
        assertEquals(WatchLink.TYPE_ROTATION_VECTOR, s2.streams[1].sensorType)
        assertEquals(100_000, s2.maxLatencyUs)
        assertEquals(-1, s2.chartStream)
        assertEquals(25f, s2.chartHz, 0f)

        val pv = Preview.decode(Preview(1, -1, false, 20f, 30).encode())
        assertEquals(-1, pv.stream); assertEquals(30, pv.seconds)
        val pv2 = Preview.decode(Preview(1, WatchLink.GYRO, true, 20f, 30).encode())
        assertEquals(WatchLink.GYRO, pv2.stream); assertTrue(pv2.extra)
    }

    @Test
    fun statusRoundTrip() {
        val st = Status(WatchLink.VERSION, "1.4.0", "SM-L310", "14", 87, true, WatchLink.RECORDING, "s1", "", 99L,
            listOf(sensor(WatchLink.TYPE_ACCELEROMETER), SensorInfo.absent(WatchLink.TYPE_ROTATION_VECTOR)),
            listOf(StreamCount(WatchLink.ACCEL, 1001, 1_000_000_000L, 11_000_000_000L)), listOf("old1", "old2"), 12_345_678L)
        val b = Status.decode(st.encode())
        assertEquals("SM-L310", b.model); assertEquals(87, b.battery); assertTrue(b.charging)
        assertEquals(WatchLink.RECORDING, b.state)
        assertTrue(b.sensor(WatchLink.TYPE_ACCELEROMETER)!!.present)
        assertEquals(200.0, b.sensor(WatchLink.TYPE_ACCELEROMETER)!!.topHz, 1e-9)
        assertFalse(b.sensor(WatchLink.TYPE_ROTATION_VECTOR)!!.present)
        assertEquals(100.0, b.count(WatchLink.ACCEL)!!.rateHz, 1e-9)
        assertEquals(listOf("old1", "old2"), b.stored)
        assertEquals(12_345_678L, b.freeBytes)
    }

    @Test(expected = IOException::class)
    fun statusOfAnotherVersionIsRefused() {
        val st = Status(WatchLink.VERSION + 1, "9", "m", "a", -1, false, 0, "", "", 0, emptyList(), emptyList(), emptyList(), 0)
        Status.decode(st.encode())
    }

    @Test
    fun liveRoundTrip() {
        val l = Live(1, WatchLink.ACCEL, 3, longArrayOf(10, 20), floatArrayOf(1f, 2f, 3f, 4f, 5f, 6f))
        val m = Live.decode(l.encode())
        assertEquals(2, m.size); assertArrayEquals(longArrayOf(10, 20), m.t); assertArrayEquals(l.v, m.v, 0f)
    }

    private fun header(): FileHeader = FileHeader(WatchLink.VERSION, "s1", "1.4.0", "SM-L310", "14", 1000L, listOf(
        FileStream(WatchLink.ACCEL, false, WatchLink.TYPE_ACCELEROMETER, 10_000, 100_000, sensor(WatchLink.TYPE_ACCELEROMETER)),
        FileStream(WatchLink.ORIENTATION, false, WatchLink.TYPE_GAME_ROTATION_VECTOR, 10_000, 0, sensor(WatchLink.TYPE_GAME_ROTATION_VECTOR))))

    private fun recording(n: Int, end: Boolean): ByteArray {
        val b = ByteArrayOutputStream()
        val h = header()
        val w = WatchFileWriter(b)
        w.header(h)
        w.clockCheck(WatchLink.ACCEL, 2000L, 2003L, 0L)
        for (k in 0 until n) {
            w.sample(WatchLink.ACCEL, 2000L + k * 10_000_000L, floatArrayOf(0.1f * k, 0f, 9.8f), 3)
            //orientation: only 4 values given, the 5th (heading accuracy) becomes NaN
            w.sample(WatchLink.ORIENTATION, 2001L + k * 10_000_000L, floatArrayOf(0f, 0f, 0f, 1f), 4)
        }
        w.accuracy(WatchLink.ACCEL, 5000L, 3)
        if (end) w.end(99_000L, h.streams)
        w.close()
        return b.toByteArray()
    }

    private class Collect : WatchFileReader.Visitor {
        val samples = ArrayList<Triple<Int, Long, FloatArray>>()
        var clock: LongArray? = null
        var acc = -1
        override fun sample(stream: Int, tNs: Long, v: FloatArray) { samples.add(Triple(stream, tNs, v.copyOf())) }
        override fun clockCheck(stream: Int, eventNs: Long, nowNs: Long, offsetNs: Long) { clock = longArrayOf(eventNs, nowNs, offsetNs) }
        override fun accuracy(stream: Int, nowNs: Long, accuracy: Int) { acc = accuracy }
    }

    @Test
    fun fileRoundTripComplete() {
        val c = Collect()
        val sum = WatchFileReader.read(ByteArrayInputStream(recording(50, true)), c)
        assertTrue(sum.complete); assertFalse(sum.truncated); assertNull(sum.badTag)
        assertTrue(sum.countsMatch)
        assertEquals(50L, sum.counts[WatchLink.ACCEL]); assertEquals(50L, sum.counts[WatchLink.ORIENTATION])
        assertEquals(99_000L, sum.stopNs)
        assertEquals(100, c.samples.size)
        val a = c.samples[2]
        assertEquals(WatchLink.ACCEL, a.first); assertEquals(2000L + 10_000_000L, a.second)
        assertEquals(0.1f, a.third[0], 0f); assertEquals(3, a.third.size)
        val o = c.samples[1]
        assertEquals(5, o.third.size); assertEquals(1f, o.third[3], 0f); assertTrue(o.third[4].isNaN())
        assertArrayEquals(longArrayOf(2000L, 2003L, 0L), c.clock)
        assertEquals(3, c.acc)
        assertEquals("SM-L310", sum.header.model)
    }

    @Test
    fun fileCutShortIsReadUpToItsLastWholeRecord() {
        val full = recording(50, false)
        val cut = full.copyOf(full.size - 7)       //inside the last record
        val c = Collect()
        val sum = WatchFileReader.read(ByteArrayInputStream(cut), c)
        assertFalse(sum.complete)
        assertTrue(sum.truncated)
        assertFalse(sum.countsMatch)
        //the accuracy record (13 bytes) at the end was cut: every sample is still there
        assertEquals(100, c.samples.size)
    }

    @Test
    fun fetchRoundTripChecksLengthAndCrc() {
        val dir = createTempDir("watchlink")
        try {
            val src = File(dir, "src.bin").apply { writeBytes(recording(2000, true)) }
            val pipe = ByteArrayOutputStream()
            writeFetch(pipe, src)
            val dest = File(dir, "dest.bin")
            val r = readFetch(ByteArrayInputStream(pipe.toByteArray()), dest)
            assertTrue(r.text(), r.ok)
            assertArrayEquals(src.readBytes(), dest.readBytes())

            //the channel closed early: the length check catches it
            val bytes = pipe.toByteArray()
            val r2 = readFetch(ByteArrayInputStream(bytes.copyOf(bytes.size / 2)), File(dir, "dest2.bin"))
            assertFalse(r2.ok)

            //no such recording on the watch
            val p3 = ByteArrayOutputStream()
            writeFetch(p3, File(dir, "missing.bin"))
            val r3 = readFetch(ByteArrayInputStream(p3.toByteArray()), File(dir, "dest3.bin"))
            assertEquals(FetchHeader.NO_SUCH, r3.result); assertFalse(r3.ok)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun streamTypesAndWidths() {
        assertEquals(WatchLink.TYPE_ACCELEROMETER_UNCALIBRATED, WatchLink.sensorType(WatchLink.ACCEL, true))
        assertEquals(WatchLink.TYPE_GAME_ROTATION_VECTOR, WatchLink.sensorType(WatchLink.ORIENTATION, false))
        assertEquals(6, WatchLink.width(WatchLink.GYRO, true))
        assertEquals(3, WatchLink.width(WatchLink.GYRO, false))
        assertEquals(5, WatchLink.width(WatchLink.ORIENTATION, false))
    }
}
