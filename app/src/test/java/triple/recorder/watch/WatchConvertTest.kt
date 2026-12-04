package triple.recorder.watch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import triple.recorder.ColMode
import triple.recorder.EngineEvents
import triple.recorder.Kind
import triple.recorder.SessionContext
import triple.recorder.Tone
import triple.recorder.link.FetchHeader
import triple.recorder.link.FetchResult
import triple.recorder.link.FileHeader
import triple.recorder.link.FileStream
import triple.recorder.link.SensorInfo
import triple.recorder.link.Start
import triple.recorder.link.Status
import triple.recorder.link.StreamRequest
import triple.recorder.link.WatchFileWriter
import triple.recorder.link.WatchLink
import triple.recorder.phone.PhoneStream
import triple.recorder.phone.StreamSpec
import triple.recorder.yost.ClockFit
import triple.recorder.yost.ClockSync
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files

class WatchConvertTest {
    private fun tempDir(): File = Files.createTempDirectory("watch").toFile().also { it.deleteOnExit() }

    private fun sensor(type: Int, name: String) = SensorInfo(type, true, name, "STMicro", 1, 5000, 1_000_000, 78.4f, 0.0024f, 0, 450, false)

    private val t0 = 7_000_000_000_000L
    /** Watch us minus session us: a watch clock far ahead of the phone's. */
    private val offsetUs = 40_123_456_789L
    private val fit = ClockFit(ClockSync(offsetUs, 1_000_000, 4_000, 20), null)

    /** Watch time (ns) of session time [sessionNs]. */
    private fun watchNs(sessionNs: Long) = offsetUs * 1000 + sessionNs

    private val streams = listOf(
        FileStream(WatchLink.ACCEL, false, WatchLink.TYPE_ACCELEROMETER, 10_000, 100_000, sensor(WatchLink.TYPE_ACCELEROMETER, "LSM6DSO Accelerometer")),
        FileStream(WatchLink.GYRO, true, WatchLink.TYPE_GYROSCOPE_UNCALIBRATED, 10_000, 100_000, sensor(WatchLink.TYPE_GYROSCOPE_UNCALIBRATED, "LSM6DSO Gyroscope Uncalibrated")),
        FileStream(WatchLink.ORIENTATION, true, WatchLink.TYPE_ROTATION_VECTOR, 10_000, 0, sensor(WatchLink.TYPE_ROTATION_VECTOR, "Rotation Vector")))

    private val s45 = 0.70710677f

    /**
     * [n] samples a stream at 100 Hz from session time 0.5 s (+123 ns), accelerometer 1 g on z, gyroscope 0.25 rad/s
     * on x with a drift of 0.01, orientation turned 90 deg about z with a heading accuracy of 0.1 rad.
     * [skipAccel] = an accelerometer sample left out (a gap), [end] = with the end record, [cut] = bytes cut off the end.
     */
    private fun file(n: Int, skipAccel: Int = -1, end: Boolean = true, cut: Int = 0, only: List<FileStream> = streams): ByteArray {
        val b = ByteArrayOutputStream()
        val w = WatchFileWriter(b)
        w.header(FileHeader(WatchLink.VERSION, "s1", "1.0.0", "SM-L310", "14", watchNs(0), only))
        for (fs in only) w.clockCheck(fs.stream, watchNs(500_000_123L), watchNs(503_000_000L), 0)
        w.accuracy(WatchLink.ORIENTATION, watchNs(400_000_000L), 3)
        for (k in 0 until n) {
            val t = watchNs(500_000_123L + k * 10_000_000L)
            for (fs in only) when (fs.stream) {
                WatchLink.ACCEL -> if (k != skipAccel) w.sample(WatchLink.ACCEL, t, floatArrayOf(0f, 0f, 9.80665f), 3)
                WatchLink.GYRO -> w.sample(WatchLink.GYRO, t + 1_000L, floatArrayOf(0.25f, 0f, 0f, 0.01f, 0f, 0f), 6)
                WatchLink.ORIENTATION -> w.sample(WatchLink.ORIENTATION, t + 2_000L, floatArrayOf(0f, 0f, s45, s45, 0.1f), 5)
            }
        }
        if (end) w.end(watchNs(500_000_000L + n * 10_000_000L), only)
        w.close()
        val bytes = b.toByteArray()
        return bytes.copyOf(bytes.size - cut)
    }

    private fun convert(bytes: ByteArray, dir: File = tempDir(), maxPending: Long = 200_000): Pair<WatchConversion, File> {
        val c = WatchConverter(dir, t0, fit, maxPending = maxPending, chunkSize = 64).convert(ByteArrayInputStream(bytes), bytes.size.toLong())
        return c to dir
    }

    private val okFetch = FetchResult(FetchHeader.OK, 10, 10, 1, 1)

    @Test
    fun aWatchFileBecomesThePhonesCsvFiles() {
        val n = 500
        val (c, dir) = convert(file(n))
        assertNull(c.failure)
        val sm = c.summary!!
        assertTrue(sm.complete); assertTrue(sm.countsMatch)
        assertEquals(listOf(WatchLink.ACCEL, WatchLink.GYRO, WatchLink.ORIENTATION), c.streams.map { it.stream })
        assertEquals(3, c.results.size)

        val a = File(dir, "accel.csv").readLines()
        assertEquals(n + 1, a.size)
        assertEquals("t_s,x_g,y_g,z_g", a[0])
        assertEquals("0.500000123,0.0000000,0.0000000,1.0000000", a[1])           //m/s^2 in the file, g in the CSV
        assertEquals("0.510000123,0.0000000,0.0000000,1.0000000", a[2])
        assertEquals("5.490000123,0.0000000,0.0000000,1.0000000", a[n])

        val g = File(dir, "gyro.csv").readLines()
        assertEquals(n + 1, g.size)
        assertEquals("t_s,x_rad_s,y_rad_s,z_rad_s,drift_x_rad_s,drift_y_rad_s,drift_z_rad_s", g[0])
        assertEquals("0.500001123,0.2500000,0.0000000,0.0000000,0.0100000,0.0000000,0.0000000", g[1])

        val o = File(dir, "orientation.csv").readLines()
        assertEquals(n + 1, o.size)
        assertEquals("t_s,qw,qx,qy,qz,yaw_deg,pitch_deg,roll_deg,heading_accuracy_deg", o[0])
        val f = o[1].split(',')
        assertEquals("0.500002123", f[0])
        assertEquals("0.7071068", f[1]); assertEquals("0.0000000", f[2]); assertEquals("0.0000000", f[3]); assertEquals("0.7071068", f[4])
        assertEquals("-90.0000", f[5])                                             //90 deg about z: azimuth -90 (Android's getOrientation)
        assertEquals("0.0000", f[6]); assertEquals("0.0000", f[7])
        assertEquals("5.730", f[8])                                                //0.1 rad

        for (r in c.results) {
            assertEquals(n.toLong(), r.rows)
            assertEquals(0L, r.quality.gaps)
            assertEquals(100.0, r.quality.rateHz, 1e-6)
            assertTrue(r.lossless)
        }
        assertTrue(WatchVerdict.lossless(true, c))
        assertTrue(WatchVerdict.delivered(true, c))
        //the clock check and accuracy records are kept for info.txt
        assertEquals(3_000_000L - 123L, c.clockChecks[WatchLink.ACCEL]!!.let { it.nowNs - it.eventNs })
        assertEquals(listOf("t = 0.400 s high"), c.accuracy[WatchLink.ORIENTATION])
    }

    @Test
    fun theSynchronizerTakesTheWatchAccelerometerIntoAllAccel() {
        val dir = tempDir()
        val a = watchSyncSource(dir, StreamSpec(PhoneStream.ACCEL))
        assertEquals(Kind.WATCH, a.kind)
        assertEquals("watch_accel", a.label)
        assertEquals("t_s", a.timeColumn)
        assertEquals(File(dir, "accel.csv"), a.file)
        assertEquals(listOf("x_g", "y_g", "z_g"), a.columns.filter { it.accel }.map { it.name })
        val g = watchSyncSource(dir, StreamSpec(PhoneStream.GYRO, true))
        assertEquals("watch_gyro", g.label)
        assertTrue(g.columns.none { it.accel })
        assertEquals(6, g.columns.size)
        val o = watchSyncSource(dir, StreamSpec(PhoneStream.ORIENTATION, true))
        assertEquals("watch_orientation", o.label)
        val modes = o.columns.associate { it.name to it.mode }
        assertEquals(ColMode.QUAT, modes["qw"]); assertEquals(ColMode.QUAT, modes["qz"])
        assertEquals(ColMode.ANGLE_DEG, modes["yaw_deg"]); assertEquals(ColMode.ANGLE_DEG, modes["roll_deg"])
        assertEquals(ColMode.NEAREST, modes["heading_accuracy_deg"])
        assertTrue(o.columns.none { it.accel })
    }

    @Test
    fun aGapIsNotLosslessButTheFileIsDelivered() {
        val (c, dir) = convert(file(300, skipAccel = 150))
        assertEquals(300, File(dir, "accel.csv").readLines().size)                  //299 rows and the header
        assertEquals(1L, c.results[0].quality.gaps)
        assertFalse(WatchVerdict.lossless(true, c))
        //every sample of the watch's file is in the CSV files: the watch's copy holds nothing more
        assertTrue(WatchVerdict.delivered(true, c))
    }

    @Test
    fun aCutFileIsReadUpToItsLastWholeRecord() {
        //no end record, and the last orientation sample cut in half (the app on the watch was killed while writing)
        val (c, dir) = convert(file(200, end = false, cut = 7))
        val sm = c.summary!!
        assertFalse(sm.complete)
        assertTrue(sm.truncated)
        assertEquals(201, File(dir, "accel.csv").readLines().size)
        assertEquals(201, File(dir, "gyro.csv").readLines().size)
        assertEquals(200, File(dir, "orientation.csv").readLines().size)            //its last record was cut
        assertFalse(WatchVerdict.lossless(true, c))
        assertFalse(WatchVerdict.delivered(true, c))
    }

    @Test
    fun noEndRecordIsNotLossless() {
        val (c, _) = convert(file(100, end = false))
        assertFalse(c.summary!!.complete)
        assertFalse(c.summary!!.truncated)
        assertTrue(c.results.all { it.lossless })
        assertFalse(WatchVerdict.lossless(true, c))
        assertFalse(WatchVerdict.delivered(true, c))
    }

    @Test
    fun aFetchThatFailedOrAMissingStreamIsNotLossless() {
        val (c, _) = convert(file(100))
        assertFalse(WatchVerdict.lossless(false, c))
        assertFalse(WatchVerdict.delivered(false, c))
        assertFalse(WatchVerdict.lossless(true, c, missingStreams = 1))
        assertFalse(WatchVerdict.lossless(true, null))
        assertTrue(okFetch.ok)
    }

    @Test
    fun aSlowWriterHoldsTheReaderBack() {
        //far more samples than may wait for the writer: the reader waits, nothing is lost
        val n = 6000
        val (c, dir) = convert(file(n), maxPending = 500)
        assertEquals(n + 1, File(dir, "orientation.csv").readLines().size)
        assertTrue(WatchVerdict.lossless(true, c))
    }

    @Test
    fun notAWatchFile() {
        val (c, _) = convert(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8))
        assertNotNull(c.failure)
        assertTrue(c.results.isEmpty())
        assertFalse(WatchVerdict.lossless(true, c))
        assertFalse(WatchVerdict.delivered(true, c))
    }

    //------------------------------------------------------------------ texts

    private val noEvents = object : EngineEvents {
        override fun info(text: String) {}
        override fun warning(text: String) {}
        override fun changed() {}
        override fun alert(text: String) {}
    }

    private fun status(present: Boolean = true, state: Int = WatchLink.IDLE, message: String = "") = Status(WatchLink.VERSION, "1.0.0",
        "SM-L310", "14", 80, false, state, "s0", message, 0L,
        WatchLink.TYPES_OF_INTEREST.map { if (present || it != WatchLink.TYPE_GYROSCOPE) SensorInfo(it, true, "S$it", "V", 1, 2500, 0, 1f, 1f, 0, 0, false) else SensorInfo.absent(it) },
        emptyList(), emptyList(), 0L)

    @Test
    fun ratesAndCardWords() {
        val ws = WatchSettings().apply { rateHz = 200.0 }
        val cs = WatchText.choices(ws, status())
        assertEquals(listOf(WatchLink.ACCEL, WatchLink.GYRO, WatchLink.ORIENTATION), cs.map { it.stream })
        assertEquals(WatchLink.TYPE_GAME_ROTATION_VECTOR, cs[2].type)
        assertEquals(5000, cs[0].periodUs)                                          //200 Hz asked, the sensor's top is 400 Hz
        assertEquals("accel 200 Hz · gyro 200 Hz · orient 200 Hz", WatchText.idleDetail(cs))
        ws.rateHz = 1000.0
        assertEquals(2500, WatchText.choices(ws, status())[0].periodUs)            //capped at the sensor's top rate
        assertEquals(1000, WatchText.choices(ws, null)[0].periodUs)                 //no status yet: the setting

        fun card(st: Status?, age: Long = 1000, found: Long = 60_000, chosen: Boolean = true, app: Boolean = true, proto: String? = null,
                 busy: Boolean = false, settings: WatchSettings = WatchSettings()) =
            WatchText.idleState(chosen, app, proto, st, age, found, WatchText.choices(settings, st), busy)
        assertEquals(Tone.READY to "ready", card(status()))
        assertEquals(Tone.OFF to "left out", card(status(), chosen = false))
        assertEquals(Tone.ERROR to "watch app not installed", card(null, app = false))
        assertEquals(Tone.ERROR to "update the watch app", card(null, proto = "watch protocol 2, phone protocol 1"))
        assertEquals(Tone.BUSY to "checking", card(null, age = Long.MAX_VALUE, found = 1000))
        assertEquals(Tone.WARN to "open the app on the watch", card(null, age = Long.MAX_VALUE))
        assertEquals(Tone.WARN to "open the app on the watch", card(status(message = WatchText.OPEN_APP)))
        assertEquals(Tone.ERROR to "no gyroscope", card(status(present = false)))
        assertEquals(Tone.BUSY to "busy", card(status(state = WatchLink.RECORDING), busy = true))

        assertNull(WatchText.notReady(true, null, status(), 1000, WatchText.choices(WatchSettings(), status()), null))
        assertEquals(WatchText.OPEN_APP, WatchText.notReady(true, null, null, Long.MAX_VALUE, WatchText.choices(WatchSettings(), null), null))
        assertEquals("The watch has no gyroscope.", WatchText.notReady(true, null, status(false), 1000, WatchText.choices(WatchSettings(), status(false)), null))
        val none = WatchSettings().apply { accel = false; gyro = false; orientation = false }
        assertEquals("No watch sensor is switched on in Settings.", WatchText.notReady(true, null, status(), 1000, WatchText.choices(none, status()), null))
        assertEquals("no watch sensor switched on in Settings", WatchText.idleDetail(WatchText.choices(none, status())))

        //while recording: the rates measured from the counts of the watch's last status
        val rec = Status(WatchLink.VERSION, "1.0.0", "SM-L310", "14", 80, false, WatchLink.RECORDING, "s1", "", 0L, emptyList(),
            listOf(triple.recorder.link.StreamCount(WatchLink.ACCEL, 1001, 1_000_000_000L, 11_000_000_000L),
                triple.recorder.link.StreamCount(WatchLink.GYRO, 1, 1_000_000_000L, 1_000_000_000L)), emptyList(), 0L)
        assertEquals("accel 100 Hz · gyro waiting · orient waiting",
            WatchText.recordingDetail(listOf(WatchLink.ACCEL, WatchLink.GYRO, WatchLink.ORIENTATION), rec))
    }

    @Test
    fun infoTextNamesTheAxesClockAndFiles() {
        val (c, dir) = convert(file(300))
        val sc = SessionContext("2026-12-03_17-00-00_test", dir, t0, 1_764_777_600_000L, noEvents)
        val start = Start(WatchLink.VERSION, sc.name, streams.map { StreamRequest(it.stream, it.extra, it.sensorType, it.periodUs) }, 100_000, 0, 25f)
        val end = ClockSync(offsetUs + 3, 60_000_000, 5_000, 20)
        val info = WatchText.Info(sc, "Galaxy Watch7 (TG5L)", "SM-L310", "14", "1.0.0", t0 + 6_000_000_000L, start, 100.0, c,
            FetchResult(FetchHeader.OK, 1000, 1000, 0x1234, 0x1234), null, 1, 800, 0.4, fit.start, end, ClockFit(fit.start, end), false,
            WatchVerdict.lossless(true, c), "deleted on the watch (the phone confirmed that it has every sample).", null, emptyList(), listOf("old_session"))
        val t = WatchText.info(info)
        assertTrue(t.startsWith("Quadruple Recorder: Galaxy Watch\n"))
        assertTrue(t.contains("RESULT: lossless."))
        assertTrue(t.contains("x along the face towards 3 o'clock, y towards 12 o'clock, z out of the face"))
        assertTrue(t.contains("accelerometer z = +1 g"))
        assertTrue(t.contains("start measurement: +40123456789 us at t = 1.000 s"))
        assertTrue(t.contains("drift k: 0.05 ppm"))
        assertTrue(t.contains("accel.csv: t_s,x_g,y_g,z_g"))
        assertTrue(t.contains("result: 1000 bytes, CRC-32 00001234 checked"))
        assertTrue(t.contains("max report latency 100 ms"))
        assertTrue(t.contains("old_session"))
        assertFalse(t.contains("—")); assertFalse(t.contains("..."))
        assertEquals("accel 100.0 Hz · gyro 100.0 Hz · orientation 100.0 Hz · 0 gaps", WatchText.summary(info))

        //nothing arrived: the summary says why, the text still has every section
        val empty = WatchText.Info(sc, "Galaxy Watch7 (TG5L)", "", "", "", 0L, start, 100.0, null, null, "the channel could not be opened",
            3, 0, 0.0, null, null, ClockFit(null, null), false, false, "kept on the watch as ${sc.name} (the phone did not confirm it).",
            null, listOf("the watch file did not arrive complete: the channel could not be opened."), emptyList())
        assertEquals("no watch data: the channel could not be opened", WatchText.summary(empty))
        val te = WatchText.info(empty)
        assertTrue(te.contains("RESULT: NOT LOSSLESS (see below)."))
        assertTrue(te.contains("no sensor data reached the phone."))
        assertTrue(te.contains("result: no answer (the channel could not be opened)"))
        assertTrue(te.contains("the watch's copy: kept on the watch as ${sc.name}"))

        //only the stop measurement: the text names the missing start, not a missing stop
        val stopOnly = WatchText.Info(sc, "Galaxy Watch7 (TG5L)", "SM-L310", "14", "1.0.0", 0L, start, 100.0, c,
            FetchResult(FetchHeader.OK, 1000, 1000, 0x1234, 0x1234), null, 1, 800, 0.4, null, end, WatchClock.fit(null, end, null), false,
            false, "kept", null, emptyList(), emptyList())
        val ts = WatchText.info(stopOnly)
        assertTrue(ts.contains("drift: not measured (no measurement at the start). The offset is taken as constant. The stop measurement is used for the whole recording."))
        assertFalse(ts.contains("no measurement at the stop"))
    }

    @Test
    fun csvFilesThatCannotBeMadeAreNamedAsSuch() {
        //a file where the folder should be: the CSV files cannot be created, the watch file itself is fine
        val notADir = File(tempDir(), "raw_watch").also { it.writeText("x") }
        val (c, _) = convert(file(10), notADir)
        assertTrue(c.failure!!, c.failure!!.startsWith("could not create the CSV files"))
        assertTrue(c.results.isEmpty())
        assertFalse(WatchVerdict.delivered(true, c))
    }
}
