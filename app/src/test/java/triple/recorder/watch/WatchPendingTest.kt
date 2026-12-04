package triple.recorder.watch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import triple.recorder.EngineEvents
import triple.recorder.SessionContext
import triple.recorder.link.FetchHeader
import triple.recorder.link.FetchResult
import triple.recorder.link.FileHeader
import triple.recorder.link.FileStream
import triple.recorder.link.SensorInfo
import triple.recorder.link.Start
import triple.recorder.link.StreamRequest
import triple.recorder.link.WatchFileWriter
import triple.recorder.link.WatchLink
import triple.recorder.yost.ClockFit
import triple.recorder.yost.ClockSync
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File

/** The record that lets the phone turn a watch recording into CSV files later, the clock file, and their texts. */
class WatchPendingTest {
    @get:Rule val tmp = TemporaryFolder()

    private val session = "2026-12-03_10-00-00_deck_run03"
    private val t0 = 9_000_000_000_000L
    /** Watch us minus session us at the start measurement (1 s), and a watch that runs 20 ppm fast. */
    private val o1 = 40_123_456_789L
    private val m1 = 1_000_000L
    private val m2 = 61_000_000L
    private val k = 20e-6
    private val startSync = ClockSync(o1, m1, 4_000, 20)
    private val endSync = ClockSync(o1 + Math.round(k * (m2 - m1)), m2, 6_000, 18)

    /** Watch time (us) of session time [tUs], for this clock. */
    private fun watchUs(tUs: Long): Long = tUs + o1 + Math.round(k * (tUs - m1))

    private fun sensor(type: Int) = SensorInfo(type, true, "S$type", "V", 1, 5000, 0, 78.4f, 0.0024f, 0, 450, false)

    private val streams = listOf(
        FileStream(WatchLink.ACCEL, false, WatchLink.TYPE_ACCELEROMETER, 10_000, 100_000, sensor(WatchLink.TYPE_ACCELEROMETER)),
        FileStream(WatchLink.GYRO, false, WatchLink.TYPE_GYROSCOPE, 10_000, 100_000, sensor(WatchLink.TYPE_GYROSCOPE)))

    private val start = Start(WatchLink.VERSION, session, streams.map { StreamRequest(it.stream, it.extra, it.sensorType, it.periodUs) }, 100_000, 0, 25f)

    private fun pending(clock: WatchClockFile.Inputs = WatchClockFile.Inputs(startSync, endSync, null), stopNs: Long = t0 + 62_000_000_000L) =
        WatchPending(session, "Quadruple_Recorder", "/data/user/0/triple.recorder/files/active/$session", t0, 1_764_756_000_000L,
            stopNs, "Galaxy Watch7 (TG5L)", 100.0, start, clock)

    /** A watch file of [n] samples per stream every 10 ms from session time [fromUs], stamped on the watch clock. */
    private fun watchFile(n: Int, fromUs: Long, end: Boolean = true): ByteArray {
        val b = ByteArrayOutputStream()
        val w = WatchFileWriter(b)
        w.header(FileHeader(WatchLink.VERSION, session, "1.0.0", "SM-L310", "14", watchUs(0) * 1000, streams))
        for (i in 0 until n) {
            val tNs = watchUs(fromUs + i * 10_000L) * 1000
            w.sample(WatchLink.ACCEL, tNs, floatArrayOf(0f, 0f, 9.80665f), 3)
            w.sample(WatchLink.GYRO, tNs, floatArrayOf(0.5f, 0f, 0f), 3)
        }
        if (end) w.end(watchUs(fromUs + n * 10_000L) * 1000, streams)
        w.close()
        return b.toByteArray()
    }

    private val noEvents = object : EngineEvents {
        override fun info(text: String) {}
        override fun warning(text: String) {}
        override fun changed() {}
        override fun alert(text: String) {}
    }

    @Test
    fun thePendingRecordComesBackWhole() {
        val p = pending()
        val q = WatchPending.decode(p.encode())
        assertEquals(p.session, q.session)
        assertEquals(p.folder, q.folder)
        assertEquals(p.localDir, q.localDir)
        assertEquals(p.t0Nanos, q.t0Nanos)
        assertEquals(p.wallMsAtT0, q.wallMsAtT0)
        assertEquals(p.stopNs, q.stopNs)
        assertEquals(p.watchName, q.watchName)
        assertEquals(p.settingHz, q.settingHz, 0.0)
        assertEquals(session, q.start.session)
        assertEquals(listOf(WatchLink.ACCEL to 10_000, WatchLink.GYRO to 10_000), q.start.streams.map { it.stream to it.periodUs })
        assertEquals(100_000, q.start.maxLatencyUs)
        //the same clock measurements, so exactly the same mapping
        val a = p.fit()
        val b = q.fit()
        assertNotNull(b.end)
        assertEquals(a.k, b.k, 0.0)
        for (w in listOf(o1, o1 + 30_000_000L, o1 + 3_600_000_000L)) assertEquals(a.sessionUs(w), b.sessionUs(w), 0.0)
        assertFalse(q.clock.roughClock)
        //nothing measured yet (written at Record): it still comes back, with no mapping
        val bare = WatchPending.decode(pending(WatchClockFile.Inputs(null, null, null), 0L).encode())
        assertNull(bare.fit().start)
        assertEquals(0L, bare.stopNs)
    }

    @Test
    fun theStoreFindsARecordByTheWatchsName() {
        val dir = tmp.newFolder("watch_pending")
        assertNull(WatchPending.load(dir, session))
        WatchPending.save(dir, pending())
        //the watch lists its files by the safe name, which leaves the phone's session names as they are
        assertEquals(session, WatchPending.safeName(session))
        assertEquals(listOf(session), WatchPending.names(dir))
        assertEquals(session, WatchPending.load(dir, session)!!.session)
        //written again (the end of saving after the start measurement): replaced, not added
        WatchPending.save(dir, pending(WatchClockFile.Inputs(startSync, null, null)))
        assertEquals(1, WatchPending.names(dir).size)
        assertNull(WatchPending.load(dir, session)!!.clock.endSync)
        assertFalse(dir.listFiles()!!.any { it.name.endsWith(".tmp") })
        WatchPending.delete(dir, session)
        assertTrue(WatchPending.names(dir).isEmpty())
        //a record that cannot be read is no record
        File(dir, WatchPending.safeName("broken") + ".txt").writeText("session=broken\n")
        assertNull(WatchPending.load(dir, "broken"))
        //the watch's rule: other characters become "_"
        assertEquals("a_b_c.d-e", WatchPending.safeName("a b/c.d-e"))
        assertEquals("session", WatchPending.safeName(""))
    }

    @Test
    fun onlyTheNewestRecordsAreKept() {
        val dir = tmp.newFolder("many")
        for (i in 0 until WatchPending.MAX + 5) {
            val p = WatchPending("s$i", "F", "", t0, 0L, 0L, "W", 100.0, start, WatchClockFile.Inputs(null, null, null))
            WatchPending.save(dir, p)
            WatchPending.file(dir, "s$i").setLastModified(1_000_000L + i * 1000L)
        }
        val names = WatchPending.names(dir)
        assertEquals(WatchPending.MAX, names.size)
        assertFalse("s0" in names)
        assertTrue("s${WatchPending.MAX + 4}" in names)
    }

    @Test
    fun theClockFileIsReadByAProgramAndGivesTheSameMapping() {
        val text = WatchClockFile.text(session, WatchClockFile.Inputs(startSync, endSync, null))
        val kv = text.lines().filter { it.isNotBlank() && !it.startsWith("#") }.associate { it.substringBefore('=') to it.substringAfter('=') }
        assertEquals("1", kv["format"])
        assertEquals(session, kv["session"])
        assertEquals("start and stop", kv["used"])
        assertEquals(o1.toString(), kv["offset_us"])
        assertEquals(m1.toString(), kv["at_us"])
        //the formula in its first lines, done by hand from its numbers, gives the session time
        val kk = kv["k"]!!.toDouble()
        assertEquals(k, kk, 1e-9)
        val w = watchUs(31_000_000L)
        val byHand = (w - kv["offset_us"]!!.toLong() + kk * kv["at_us"]!!.toLong()) / (1 + kk)
        assertEquals(31_000_000.0, byHand, 1.0)
        val back = WatchClockFile.parse(text)
        assertEquals(endSync.offsetUs, back.endSync!!.offsetUs)
        assertEquals(endSync.rttUs, back.endSync!!.rttUs)
        assertEquals(18, back.endSync!!.samples)
        assertNull(back.rough)
        assertEquals(ClockFit(startSync, endSync).sessionUs(w), back.fit().sessionUs(w), 0.0)
        assertFalse(text.contains(";")); assertFalse(text.contains("—")); assertFalse(text.contains("..."))

        //what each case says it uses
        assertEquals("stop", WatchClockFile.Inputs(null, endSync, null).used())
        assertEquals("start", WatchClockFile.Inputs(startSync, null, null).used())
        assertEquals("rough", WatchClockFile.Inputs(null, null, ClockSync(o1, m1, 0, 7)).used())
        assertEquals("none", WatchClockFile.Inputs(null, null, null).used())
        val none = WatchClockFile.text(session, WatchClockFile.Inputs(null, null, null))
        assertFalse(none.contains("offset_us="))
        assertNull(WatchClockFile.parse(none).fit().start)
    }

    @Test
    fun aFileFetchedLaterIsPlacedOnTheSessionClockByTheSavedFit() {
        val dir = tmp.newFolder("pending")
        WatchPending.save(dir, pending())
        val p = WatchPending.load(dir, session)!!
        val bytes = watchFile(n = 300, fromUs = 30_000_000L)
        val out = tmp.newFolder("raw_watch")
        val c = WatchConverter(out, p.t0Nanos, p.fit(), chunkSize = 64).convert(ByteArrayInputStream(bytes), bytes.size.toLong())
        assertNull(c.failure)
        val rows = File(out, "accel.csv").readLines()
        assertEquals(301, rows.size)
        //the drift of 20 ppm is taken out: the watch's 30 s + 580 us is session time 30 s
        assertEquals("30.000000000,0.0000000,0.0000000,1.0000000", rows[1])
        //sample 295 (2.95 s later): its watch time is a whole number of us too, so its t_s comes out exact
        assertEquals("32.950000000", rows[296].substringBefore(','))
        assertTrue(WatchVerdict.delivered(true, c))
        assertTrue(WatchVerdict.allRead(true, c))
        //with the start measurement alone the offset is constant, and every row would be about 0.6 ms late
        val out2 = tmp.newFolder("raw_watch_start_only")
        WatchConverter(out2, p.t0Nanos, WatchClockFile.Inputs(startSync, null, null).fit()).convert(ByteArrayInputStream(bytes), bytes.size.toLong())
        assertEquals("30.000580000", File(out2, "accel.csv").readLines()[1].substringBefore(','))
    }

    @Test
    fun aFileWithoutItsEndIsAllReadWhenEverySampleIsARow() {
        //the watch app stopped while it recorded: no end record, but the watch's copy is the same file and holds no more
        val bytes = watchFile(n = 100, fromUs = 5_000_000L, end = false)
        val c = WatchConverter(tmp.newFolder("noend"), t0, pending().fit()).convert(ByteArrayInputStream(bytes), bytes.size.toLong())
        assertFalse(c.summary!!.complete)
        assertFalse(WatchVerdict.delivered(true, c))
        assertTrue(WatchVerdict.allRead(true, c))
        assertFalse(WatchVerdict.allRead(false, c))
        assertFalse(WatchVerdict.allRead(true, null))
    }

    @Test
    fun oneMeasurementGivesABoundThatGrowsWithTheDistance() {
        val fit = WatchClock.fit(null, endSync, null)
        //samples from 0 s to 61 s, the stop measurement at 61 s: 61 s away at the far end
        assertEquals(61_000_000L, WatchClock.farthestUs(fit, 0L, 61_000_000L))
        assertEquals(3_000L + 3_050L, WatchClock.oneMeasurementBoundUs(fit, 0L, 61_000_000L))
        //at the measurement itself, half its round trip
        assertEquals(3_000L, WatchClock.oneMeasurementBoundUs(fit, m2, m2))
        assertNull(WatchClock.oneMeasurementBoundUs(ClockFit(null, null), 0L, 1L))
    }

    @Test
    fun infoTextOfALaterFetch() {
        val dir = tmp.newFolder("info")
        val bytes = watchFile(n = 300, fromUs = 500_000L)
        val c = WatchConverter(dir, t0, pending().fit()).convert(ByteArrayInputStream(bytes), bytes.size.toLong())
        val sc = SessionContext(session, dir, t0, 1_764_756_000_000L, noEvents)
        val old = "Quadruple Recorder: Galaxy Watch\nsummary: no watch data: the channel could not be opened\n  the watch's copy: kept"
        fun info(fit: ClockFit, end: ClockSync?, earlier: String?, later: Long) = WatchText.info(WatchText.Info(sc, "Galaxy Watch7 (TG5L)",
            "SM-L310", "14", "1.0.0", t0 + 62_000_000_000L, start, 100.0, c, FetchResult(FetchHeader.OK, 10, 10, 1, 1), null, 1, 10, 0.1,
            fit.start, end, fit, false, WatchVerdict.lossless(true, c), "deleted on the watch once the phone has written and checked these files.",
            null, emptyList(), listOf("other"), clockFile = WatchClockFile.NAME, fetchedLaterMs = 1_764_760_000_000L, earlierInfo = earlier))
        val t = info(pending().fit(), endSync, old, 1)
        assertTrue(t.contains("fetched later: "))
        assertTrue(t.contains("are not rebuilt."))
        assertTrue(t.contains("clock.txt: the mapping of watch time to t_s above"))
        assertTrue(t.contains(WatchText.FETCH_KEPT + " in Settings fetches them."))
        assertTrue(t.contains(WatchText.EARLIER + "\n  Quadruple Recorder: Galaxy Watch\n  summary: no watch data"))
        assertTrue(t.contains("uncertainty: within +-3.0 ms of the phone clock (half the larger round trip)."))
        //a second fetch keeps only what was said at Stop, never the whole earlier text inside the new one
        assertEquals(old, WatchText.earlierPart(t))
        assertEquals(old, WatchText.earlierPart(old))
        val again = info(pending().fit(), endSync, WatchText.earlierPart(t), 1)
        assertEquals(1, Regex(Regex.escape(WatchText.EARLIER)).findAll(again).count())

        //the stop measurement alone: the half round trip holds at its moment, the drift is added towards the far end
        val stopOnly = WatchClock.fit(null, endSync, null)
        val ts = info(stopOnly, endSync, null, 0)
        assertTrue(ts, ts.contains("uncertainty: within +-3.0 ms of the phone clock at t = 61.000 s, the moment of the"))
        assertTrue(ts, ts.contains("At up to 50 ppm it adds up to"))
        assertFalse(ts.contains("(half the larger round trip)"))
        for (s in listOf(t, ts)) { assertFalse(s.contains("—")); assertFalse(s.contains("...")); assertFalse(s.contains("!")) }
    }

    @Test
    fun conversionWarningsNameAMissingEndAndAMissingStream() {
        val bytes = watchFile(n = 50, fromUs = 0L, end = false)
        val c = WatchConverter(tmp.newFolder("w"), t0, pending().fit()).convert(ByteArrayInputStream(bytes), bytes.size.toLong())
        val w = WatchText.conversionWarnings(c, listOf(WatchLink.ACCEL, WatchLink.GYRO, WatchLink.ORIENTATION), t0)
        assertTrue(w.toString(), w.contains("the watch file has no end record (the watch app stopped before it closed the file)."))
        assertTrue(w.toString(), w.contains("asked for but not in the watch file: orientation."))
    }

    @Test
    fun theShortInfoOfAFileWithoutClock() {
        val t = WatchText.keptInfo(session, "Galaxy Watch7 (TG5L)", 1_764_760_000_000L, FetchResult(FetchHeader.OK, 10, 10, 0xab, 0xab),
            "the phone has no clock record of this recording.", "Quadruple_Recorder")
        assertTrue(t.contains("recording on the watch: $session"))
        assertTrue(t.contains("transfer: 10 bytes, CRC-32 000000ab checked."))
        assertTrue(t.contains("No CSV files: the phone has no clock record"))
        assertTrue(t.contains("Documents/Quadruple_Recorder/$session"))
        assertTrue(t.contains("not rebuilt"))
        assertFalse(t.contains(";")); assertFalse(t.contains("—")); assertFalse(t.contains("..."))
        assertTrue(WatchText.KEPT_HINT.contains(WatchText.APP))
    }
}
