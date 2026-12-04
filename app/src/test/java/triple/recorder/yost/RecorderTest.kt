package triple.recorder.yost

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtocolTest {
    @Test fun frameAndChecksum() {
        //stopStreaming with header: F9 56 56. setCursor(300): checksum = 179 + 44 + 1
        assertArrayEquals(byteArrayOf(0xF9.toByte(), 86, 86), Tss3.frame(86))
        val f = Tss3.frame(179, Tss3.u64(300))
        assertEquals(0xF9.toByte(), f[0]); assertEquals(179.toByte(), f[1])
        assertEquals(((179 + 44 + 1) and 0xFF).toByte(), f.last())
    }

    @Test fun headerLayouts() {
        assertEquals(4, HeaderFormat(44).size)          //echo, checksum, length
        assertEquals(5, HeaderFormat(45).size)          //+ status
        assertEquals(8, HeaderFormat(46).size)          //+ timestamp instead of status
        assertTrue(HeaderFormat(Tss3.APP_HEADER).usable)
    }

    @Test fun sensorBasics() {
        val s = FakeSensor("YL-TSS-T1").apply { connected = true }
        val t = Tss3Sensor(s).apply { replyTimeoutMs = 300; retryQuietMs = 20 }
        assertEquals(46, t.init())                       //its own header is reported so it can be restored
        assertEquals(Tss3.APP_HEADER.toString(), s.settings["header"])
        assertEquals(77, t.batteryPercent())
        assertEquals("qx,qy,qz,qw", t.streamingLabel(0))
        assertEquals(listOf("2026-11-19_00-16-19"), t.listDirectory("/DATA").map { it.name })
        assertEquals("50.000000", t.readSettings("log_hz")["log_hz"])
        assertEquals(0 to 1, t.writeSettings(listOf("log_hz" to "100.0")))
    }
}

class DownloadTest {
    private fun recorded(s: FakeSensor, seconds: Long): String {
        s.settings["log_slots"] = "94,0,39,38"; s.settings["log_hz"] = "100"
        val t = Tss3Sensor(s).apply { replyTimeoutMs = 300; retryQuietMs = 20 }
        t.init(); t.startLogging(); World.offsetUs += seconds * 1_000_000; t.stopLogging()
        return s.files.keys.last()
    }

    @Test fun lossyLinkGivesTheExactFile() {
        for (seed in 1L..6L) {
            val s = FakeSensor("YL-TSS-D$seed", seed).apply { connected = true }
            val path = recorded(s, 20)
            s.damageRate = 0.25; s.shortRate = 0.1
            val t = Tss3Sensor(s).apply { replyTimeoutMs = 300; retryQuietMs = 20 }; t.init()
            val got = Download.file(t, path, 48, 10_000)
            assertArrayEquals("seed $seed", s.files[path], got)
        }
    }

    @Test fun droppedLinksAreRecovered() {
        val s = FakeSensor("YL-TSS-D9", 9).apply { connected = true }
        val path = recorded(s, 20)
        val t = Tss3Sensor(s).apply { replyTimeoutMs = 300; retryQuietMs = 20 }; t.init()
        s.dropAtRequest = mutableSetOf(s.requests + 3, s.requests + 30, s.requests + 31, s.requests + 60)
        var recovers = 0
        val got = Download.file(t, path, 48, 10_000, recover = { e ->
            if (e is LinkLostException || !s.connected) {
                while (true) { try { s.reconnect(1000); t.resync(); break } catch (_: LinkLostException) {} }
                recovers++; true
            } else false })
        assertArrayEquals(s.files[path], got)
        assertTrue("recovered $recovers times", recovers >= 3)
    }
}

class SessionTest {
    private fun session(n: Int, cap: Int, tweak: (Map<String, FakeSensor>) -> Unit = {}): Triple<Recorder, CollectEvents, DirWriter> {
        val sensors = (1..n).associate { "id$it" to FakeSensor("YL-TSS-0%03d".format(it), it.toLong()) }
        tweak(sensors)
        val ev = CollectEvents()
        val rec = Recorder(FakeFactory(sensors), ev).apply { replyTimeoutMs = 300; retryQuietMs = 20; retryPauseMs = 10; nowUs = { World.nowUs() } }
        val refs = sensors.map { (id, s) -> SensorRef(id, s.name) }
        assertTrue(rec.start(refs, 100.0, Recorder.DEFAULT_SLOTS, cap))
        World.offsetUs += 30_000_000                  //"record" 30 s
        val dir = DirWriter(kotlin.io.path.createTempDirectory("tss3").toFile())
        assertTrue(rec.stop(dir))
        return Triple(rec, ev, dir)
    }

    private fun csvRows(dir: DirWriter) = dir.dir.listFiles()!!.filter { it.name.endsWith(".csv") }
        .associate { it.name to it.readLines() }

    @Test fun fiveSensorsAllConnected() {
        val (_, ev, dir) = session(5, 7)
        val files = csvRows(dir)
        assertEquals(5, files.size)
        val counts = files.values.map { it.size - 1 }.toSet()
        assertEquals("equal row counts $counts", 1, counts.size)
        assertTrue(counts.first() in 2900..3001)
        assertEquals("Time (s),time64,qx,qy,qz,qw,cAx,cAy,cAz,cGx,cGy,cGz", files.values.first()[0])
        assertTrue("no warnings: ${ev.warnings}", ev.warnings.isEmpty())
    }

    @Test fun moreSensorsThanLinksUsesBatches() {
        var factory: FakeFactory? = null
        val sensors = (1..9).associate { "id$it" to FakeSensor("YL-TSS-B%02d".format(it), 100L + it) }
        val ev = CollectEvents()
        factory = FakeFactory(sensors)
        val rec = Recorder(factory, ev).apply { replyTimeoutMs = 300; retryQuietMs = 20; retryPauseMs = 10; nowUs = { World.nowUs() } }
        assertTrue(rec.start(sensors.map { (id, s) -> SensorRef(id, s.name) }, 100.0, Recorder.DEFAULT_SLOTS, 3))
        assertTrue("never more than 3 links at once: ${factory.maxOpen.get()}", factory.maxOpen.get() <= 3)
        World.offsetUs += 20_000_000
        val dir = DirWriter(kotlin.io.path.createTempDirectory("tss3").toFile())
        assertTrue(rec.stop(dir))
        assertTrue(factory.maxOpen.get() <= 3)
        assertEquals("connections are set up one at a time", 1, factory.maxOpening.get())
        val lastStop = sensors.values.maxOf { it.stoppedAtNs }
        val firstRead = sensors.values.filter { it.firstReadAtNs > 0 }.minOf { it.firstReadAtNs }
        assertTrue("every sensor is stopped before any download starts", lastStop < firstRead)
        val counts = csvRows(dir).values.map { it.size - 1 }.toSet()
        assertEquals(9, csvRows(dir).size)
        assertEquals("equal row counts $counts", 1, counts.size)
        assertTrue("no warnings: ${ev.warnings}", ev.warnings.isEmpty())
        //settings and header put back as they were
        for (s in sensors.values) {
            assertEquals("46", s.settings["header"]); assertEquals("94,0", s.settings["log_slots"])
            assertEquals("50.000000", s.settings["log_hz"])
        }
    }

    @Test fun dropsAndLateRepliesDuringDownload() {
        val (rec, ev, dir) = session(4, 7) { m ->
            m["id2"]!!.lateEvery = 23
            m["id3"]!!.damageRate = 0.2
        }
        val counts = csvRows(dir).values.map { it.size - 1 }.toSet()
        assertEquals(4, csvRows(dir).size)
        assertEquals(1, counts.size)
        assertTrue("no warnings: ${ev.warnings}", ev.warnings.isEmpty())
        assertTrue(rec.units.all { it.state == "saved" })
    }

    @Test fun stopsSecondsApartStillGiveEqualFiles() {
        //12 sensors through 7 links: released while recording, stopped one by one a second apart.
        //One stop reply is lost (the repeat is refused because it already stopped).
        val sensors = (1..12).associate { "id$it" to FakeSensor("YL-TSS-S%02d".format(it), 300L + it) }
        for (s in sensors.values) s.onStop = { World.offsetUs += 1_000_000 }
        sensors["id4"]!!.loseStopReply = true
        val ev = CollectEvents()
        val rec = Recorder(FakeFactory(sensors), ev).apply { replyTimeoutMs = 300; retryQuietMs = 20; retryPauseMs = 10; nowUs = { World.nowUs() } }
        assertTrue(rec.start(sensors.map { (id, s) -> SensorRef(id, s.name) }, 100.0, Recorder.DEFAULT_SLOTS, 7))
        World.offsetUs += 30_000_000
        val dir = DirWriter(kotlin.io.path.createTempDirectory("tss3").toFile())
        assertTrue(rec.stop(dir))
        val counts = csvRows(dir).values.map { it.size - 1 }.toSet()
        assertEquals(12, csvRows(dir).size)
        assertEquals("equal row counts $counts", 1, counts.size)
        assertTrue("no warnings: ${ev.warnings}", ev.warnings.isEmpty())
    }

    @Test fun aSensorThatSwitchedOffMidRecordingIsFlagged() {
        val sensors = (1..4).associate { "id$it" to FakeSensor("YL-TSS-E%02d".format(it), 400L + it) }
        sensors["id3"]!!.diesAfterUs = 10_000_000
        val ev = CollectEvents()
        val rec = Recorder(FakeFactory(sensors), ev).apply { replyTimeoutMs = 300; retryQuietMs = 20; retryPauseMs = 10; nowUs = { World.nowUs() } }
        assertTrue(rec.start(sensors.map { (id, s) -> SensorRef(id, s.name) }, 100.0, Recorder.DEFAULT_SLOTS, 7))
        World.offsetUs += 30_000_000
        val dir = DirWriter(kotlin.io.path.createTempDirectory("tss3").toFile())
        assertTrue(rec.stop(dir))
        val rows = csvRows(dir).mapValues { it.value.size - 1 }
        assertEquals(1, ev.warnings.count { "YL-TSS-E03" in it && "before it was stopped" in it })
        assertEquals(3, rows.filterKeys { "E03" !in it }.values.toSet().size + 2)   //the other three are equal
        assertTrue(rows.getValue("YL-TSS-E03.csv") < rows.getValue("YL-TSS-E01.csv") - 1500)
    }

    @Test fun channelsWithIdsAndPerSensorLists() {
        //The sensors use the general list, and YL-TSS-P02 uses its own list with a "by id" channel (accel 9)
        val sensors = (1..3).associate { "id$it" to FakeSensor("YL-TSS-P%02d".format(it), 500L + it) }
        val own = listOf(Slot(55, 9), Slot(202))
        val ev = CollectEvents()
        val rec = Recorder(FakeFactory(sensors), ev).apply { replyTimeoutMs = 300; retryQuietMs = 20; retryPauseMs = 10; nowUs = { World.nowUs() } }
        assertTrue(rec.start(sensors.map { (id, s) -> SensorRef(id, s.name) }, 50.0,
            { r -> if (r.name == "YL-TSS-P02") own else listOf(Slot(0), Slot(39)) }, 7))
        World.offsetUs += 10_000_000
        val dir = DirWriter(kotlin.io.path.createTempDirectory("tss3").toFile())
        assertTrue(rec.stop(dir))
        assertEquals("94,55:9,202", sensors["id2"]!!.lastLoggedSlots)
        assertEquals("94,0,39", sensors["id1"]!!.lastLoggedSlots)
        val files = csvRows(dir)
        assertEquals("Time (s),time64,v55_1,v55_2,v55_3,v202_1", files.getValue("YL-TSS-P02.csv")[0])
        assertEquals("Time (s),time64,qx,qy,qz,qw,cAx,cAy,cAz", files.getValue("YL-TSS-P01.csv")[0])
        assertEquals(6, files.getValue("YL-TSS-P02.csv")[1].split(',').size)
        assertEquals("equal rows", 1, files.values.map { it.size }.toSet().size)
        assertTrue("50 Hz: about 500 rows", files.values.first().size in 480..502)
        assertTrue("no warnings: ${ev.warnings}", ev.warnings.isEmpty())
        assertEquals(listOf<String>(), Channels.problems(own))
        assertEquals(1, Channels.problems(listOf(Slot(55))).size)          //an id is required
        assertEquals("94,55:9", Slot.listText(Slot.parseList(" 94, 55:9 ")))
    }

    @Test fun aSensorThatCannotBeSetUpIsLeftOutCleanly() {
        val sensors = (1..3).associate { "id$it" to FakeSensor("YL-TSS-C%02d".format(it), 200L + it) }
        sensors["id2"]!!.rejectLogSettings = true
        val ev = CollectEvents()
        val rec = Recorder(FakeFactory(sensors), ev).apply { replyTimeoutMs = 300; retryQuietMs = 20; retryPauseMs = 10; nowUs = { World.nowUs() } }
        assertTrue(rec.start(sensors.map { (id, s) -> SensorRef(id, s.name) }, 100.0, Recorder.DEFAULT_SLOTS, 7))
        assertEquals(2, rec.units.size)
        assertEquals(1, ev.warnings.count { "left out" in it })
        World.offsetUs += 10_000_000
        val dir = DirWriter(kotlin.io.path.createTempDirectory("tss3").toFile())
        assertTrue(rec.stop(dir))
        assertEquals(2, csvRows(dir).size)
        assertEquals(1, ev.warnings.size)
        assertEquals("46", sensors["id2"]!!.settings["header"])   //the left-out sensor was put back too
    }
}
