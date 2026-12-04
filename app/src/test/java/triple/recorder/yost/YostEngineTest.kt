package triple.recorder.yost

import triple.recorder.EngineEvents
import triple.recorder.SessionContext
import triple.recorder.Tone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** Settings kept in memory: load() hands out the same object, as the phone's store hands out what was saved. */
class MemStore(val s: YostSettings) : YostStore {
    @Volatile var saves = 0
    override fun load(): YostSettings = s
    override fun save(s: YostSettings) { saves++ }
}

class TestEvents : EngineEvents {
    val infos = java.util.Collections.synchronizedList(ArrayList<String>())
    val warnings = java.util.Collections.synchronizedList(ArrayList<String>())
    val alerts = java.util.Collections.synchronizedList(ArrayList<String>())
    /** An info line holding [s] was logged (safe while the engine's threads add lines). */
    fun hasInfo(s: String) = synchronized(infos) { infos.any { s in it } }
    override fun info(text: String) { infos.add(text); println("  [INFO] $text") }
    override fun warning(text: String) { warnings.add(text); println("  [WARN] $text") }
    override fun changed() {}
    override fun alert(text: String) { alerts.add(text); warnings.add(text); println("  [ALERT] $text") }
    fun unexpected(vararg allowed: String) = synchronized(warnings) { warnings.filter { w -> allowed.none { it in w } } }
}

class YostEngineTest {
    private fun engine(sensors: Map<String, FakeSensor>, st: YostSettings, ev: TestEvents): Pair<YostEngine, FakeFactory> {
        val f = FakeFactory(sensors)
        val e = YostEngine(ev, f, MemStore(st)) { World.nowUs() * 1000 }
        e.settleMs = 0; e.keeperTickMs = 20; e.batteryEveryMs = 300; e.statusEveryMs = 60; e.pollTimeoutMs = 300
        e.keeperReconnectMs = 3000; e.stepReconnectMs = 5000; e.stepOpenMs = 1000
        e.keeperOpenMs = 500; e.keeperBackoffMs = 100; e.keeperBackoffMaxMs = 400
        e.rec.replyTimeoutMs = 300; e.rec.retryQuietMs = 20; e.rec.retryPauseMs = 10
        for ((id, s) in sensors) e.offer(id, s.name, -60)
        return e to f
    }

    private fun waitFor(what: String, timeoutMs: Long = 20_000, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (!cond()) {
            if (System.currentTimeMillis() > end) fail("timed out waiting for $what")
            Thread.sleep(10)
        }
    }

    private fun session(ev: EngineEvents): SessionContext {
        val dir = kotlin.io.path.createTempDirectory("triplerecorder").toFile()
        return SessionContext("test", dir, World.nowUs() * 1000, System.currentTimeMillis(), ev)
    }

    private fun connectAndWait(e: YostEngine) {
        e.connect()
        waitFor("connect") { e.notReadyReason() == null }
    }

    private fun open(sensors: Map<String, FakeSensor>) = sensors.filter { it.value.connected }.keys.sorted()

    /** Every row's t_s against the true session time of its sample (the fake knows when its clock read ts). */
    private fun checkSessionTimes(dir: File, s: FakeSensor, sc: SessionContext, tolS: Double = 0.001): List<String> {
        val lines = File(dir, "${s.name}.csv").readLines()
        val t0 = sc.t0Nanos / 1000
        for (line in lines.drop(1)) {
            val c = line.split(',')
            val expected = (s.worldUsAt(c[1].toLong()) - t0) / 1e6
            assertEquals("${s.name}: t_s on the session clock", expected, c[0].toDouble(), tolS)
        }
        return lines
    }

    @Test fun heldLinksEndToEnd() {
        val sensors = (1..3).associate { "id$it" to FakeSensor("YL-TSS-H%02d".format(it), 600L + it) }
        sensors["id2"]!!.apply { driftPpm = 200.0; setErrorUs = 3000 }
        sensors["id3"]!!.apply { driftPpm = -150.0; setErrorUs = -2000 }
        val st = YostSettings().apply {
            options["range_accel7"] = "4"
            extra = "filter_mode=0;pm_mode=2;log_hz=500"      //log_hz is the app's: never written for the user
            livePollHz = 50.0
        }
        val ev = TestEvents()
        val (eng, _) = engine(sensors, st, ev)
        assertTrue(eng.active)
        assertTrue(eng.notReadyReason()!!.startsWith("press Connect"))
        assertFalse(eng.offer("AA", "COLMI R02_1234", -50))

        connectAndWait(eng)
        val ready = eng.statuses()
        assertEquals(listOf("YL-TSS-H01", "YL-TSS-H02", "YL-TSS-H03"), ready.map { it.name })
        for (d in ready) {
            assertEquals("ready", d.state); assertEquals(Tone.READY, d.tone); assertEquals(77, d.battery)
            assertEquals("fw 1.2.3 · 100 Hz · 3 channels", d.detail)
        }
        //Set up at Connect: recording settings and the user's settings are on the sensors already
        for (s in sensors.values) {
            assertTrue(s.connected)
            assertEquals("45", s.settings["header"]); assertEquals("94,0,39,38", s.settings["log_slots"]); assertEquals("100.0", s.settings["log_hz"])
            assertEquals("4", s.settings["range_accel7"]); assertEquals("0", s.settings["filter_mode"]); assertEquals("2", s.settings["pm_mode"])
        }
        assertTrue(ev.warnings.any { "log_hz" in it && "not written" in it })
        //What the sensors reported is saved for the Settings screen: their OWN values
        assertEquals("7,9", st.validIds["accel"]); assertEquals("5", st.validIds["gyro"])
        assertEquals("16", st.known["range_accel7"]); assertEquals("2,4,8,16", st.known["valid_ranges_accel7"]); assertEquals("1", st.known["filter_mode"])

        //Preview: the first sensor is read for the chart
        eng.setPreview(true)
        waitFor("preview reads") { sensors["id1"]!!.polls >= 3 }
        val live = eng.live()!!
        assertEquals("YL-TSS-H01 · accel", live.title); assertEquals("g", live.unit); assertEquals(listOf("x", "y", "z"), live.channels)
        val buf = Array(3) { FloatArray(64) }
        assertTrue(live.snapshot(64, buf) >= 3)
        assertEquals(1.0f, buf[2][0], 1e-6f)
        assertTrue(live.ageMs < 5_000)

        //Record: nothing is set up again, only clocks and starts
        val setUps = sensors.values.map { s -> s.writes.count { it.startsWith("log_slots") } }
        val sc = session(ev)
        assertNull(eng.start(sc))
        waitFor("every sensor recording") { eng.allRecording }
        assertTrue(sensors.values.all { it.isRecording && it.recordingsStarted == 1 && it.startCommands == 1 })
        assertEquals(setUps, sensors.values.map { s -> s.writes.count { it.startsWith("log_slots") } })
        //While recording only the chart's sensor keeps its link
        waitFor("radio quiet") { eng.radioQuiet }
        assertEquals(listOf("id1"), open(sensors))
        //The live chart goes on during the recording, and the keeper confirms that the chart's sensor logs
        val p0 = sensors["id1"]!!.pollsWhileRecording
        waitFor("live reads while recording") { sensors["id1"]!!.pollsWhileRecording >= p0 + 5 }
        waitFor("logging confirmed") {
            val s = eng.statuses()
            s[0].state == "recording ✓" && s.drop(1).all { it.state == "recording (onboard)" } && s.all { it.tone == Tone.RECORDING }
        }
        assertEquals(0, sensors["id2"]!!.pollsWhileRecording + sensors["id3"]!!.pollsWhileRecording)
        assertTrue(eng.dataSeconds >= 0.0)
        //A link that drops while recording is not reconnected then (a connection costs the ring samples):
        //the sensor keeps recording onboard and is reconnected at Stop
        sensors["id1"]!!.dropLink()
        waitFor("link loss noticed") { eng.statuses()[0].state.contains("link lost") }
        Thread.sleep(200)
        assertFalse(sensors["id1"]!!.connected)
        assertTrue(sensors["id1"]!!.isRecording)

        World.offsetUs += 30_000_000
        eng.requestStop()
        assertFalse(eng.radioQuiet)
        val rep = eng.finish(sc) {}
        assertTrue(rep.summary, rep.ok)
        assertEquals(rep.details, true, rep.lossless)
        assertTrue(rep.summary, rep.summary.startsWith("3 sensors") && "no gaps" in rep.summary)
        val dir = File(sc.dir, "raw/yost")
        assertEquals(listOf("YL-TSS-H01.csv", "YL-TSS-H02.csv", "YL-TSS-H03.csv", "info.txt"), dir.listFiles()!!.map { it.name }.sorted())
        val rows = HashSet<Int>()
        for (s in sensors.values) {
            val lines = checkSessionTimes(dir, s, sc)
            assertEquals("t_s,time64,qx,qy,qz,qw,cAx,cAy,cAz,cGx,cGy,cGz", lines[0])
            assertEquals(12, lines[1].split(',').size)
            rows.add(lines.size - 1)
        }
        assertEquals("equal row counts $rows", 1, rows.size)
        //30 s simulated plus the real time the test spent waiting
        assertTrue("30 s at 100 Hz: $rows", rows.first() in 2950..3500)
        val info = File(dir, "info.txt").readText()
        assertTrue(info.contains("SENSOR YL-TSS-H02") && info.contains("ppm, corrected linearly") && info.contains("range_accel7=4 (its own 16)"))
        assertTrue(info, Regex("drift: \\+(19[5-9]|20[0-5])\\.\\d\\d ppm").containsMatchIn(info))
        assertTrue(info, Regex("drift: -(14[5-9]|15[0-5])\\.\\d\\d ppm").containsMatchIn(info))
        for (s in sensors.values) assertEquals("${s.name}: requests interleaved", 0, s.pendingAtWrite)
        //Every link is held again, ready for the next recording
        assertTrue(sensors.values.all { it.connected && !it.isRecording })
        assertTrue(eng.statuses().all { it.state == "saved" })

        //A second recording on the same links: no set-up again, and the new folder is the one downloaded
        val sc2 = session(ev)
        assertNull(eng.start(sc2))
        waitFor("every sensor recording again") { eng.allRecording }
        World.offsetUs += 10_000_000
        eng.requestStop()
        val rep2 = eng.finish(sc2) {}
        assertEquals(rep2.details, true, rep2.lossless)
        for (s in sensors.values) assertTrue(checkSessionTimes(File(sc2.dir, "raw/yost"), s, sc2).size - 1 in 950..1500)
        assertEquals(setUps, sensors.values.map { s -> s.writes.count { it.startsWith("log_slots") } })

        //Disconnect puts back everything the app changed and lets go
        eng.disconnect()
        waitFor("let go") { !eng.connected }
        for (s in sensors.values) {
            assertFalse(s.connected)
            assertEquals("46", s.settings["header"]); assertEquals("94,0", s.settings["log_slots"]); assertEquals("50.000000", s.settings["log_hz"])
            assertEquals("16", s.settings["range_accel7"]); assertEquals("1", s.settings["filter_mode"])
        }
        assertTrue(eng.statuses().all { it.state == "found" })
        assertNull(eng.live())
        assertEquals("unexpected warnings", listOf<String>(), ev.unexpected("not written", "link lost"))
    }

    /** The user's setup: 13 sensors held, all links but the chart's closed while recording, held again after. */
    @Test fun thirteenSensorsAreLetGoWhileRecordingAndHeldAgainAfter() {
        val sensors = (1..13).associate { "id%02d".format(it) to FakeSensor("YL-TSS-M%02d".format(it), 2000L + it) }
        val st = YostSettings()
        assertEquals(16, st.maxLinks); assertEquals(5.0, st.livePollHz, 0.0); assertFalse(st.idleLowPower)
        val ev = TestEvents()
        val (eng, f) = engine(sensors, st, ev)
        connectAndWait(eng)
        assertEquals("all 13 held", 13, open(sensors).size)
        assertTrue(eng.statuses().all { it.state == "ready" })
        assertTrue("between recordings it never holds another engine back", eng.radioQuiet)
        val setUps = sensors.values.sumOf { s -> s.writes.count { it.startsWith("log_slots") } }
        eng.setPreview(true)

        val sc = session(ev)
        val t0 = System.currentTimeMillis()
        assertNull(eng.start(sc))
        assertTrue("start() returns at once", System.currentTimeMillis() - t0 < 500)
        assertFalse("not quiet while starting", eng.radioQuiet)
        waitFor("radio quiet") { eng.radioQuiet }
        //Quiet only once every sensor started and every link but the chart's is closed
        assertEquals("only the chart's link is open", listOf("id01"), open(sensors))
        assertTrue(eng.allRecording)
        assertTrue(sensors.values.all { it.isRecording && it.startCommands == 1 })
        assertEquals(12, eng.statuses().count { it.state == "recording (onboard)" })
        //The chart reads the chart's sensor only
        val p0 = sensors["id01"]!!.pollsWhileRecording
        waitFor("live reads") { sensors["id01"]!!.pollsWhileRecording >= p0 + 2 }
        assertTrue(sensors.values.drop(1).all { it.pollsWhileRecording == 0 })
        //Another sensor cannot be charted while it records (its link is closed)
        eng.showLive("id05")
        assertTrue(ev.infos.any { "YL-TSS-M05 cannot be charted while it records" in it })
        assertEquals("YL-TSS-M01 · accel", eng.live()!!.title)

        World.offsetUs += 10_000_000
        f.openDelayMs = 40                         //slow enough to see the reconnection progress
        eng.requestStop()
        val texts = java.util.Collections.synchronizedList(ArrayList<String>())
        val rep = eng.finish(sc) { texts.add(it) }
        assertEquals(rep.details, true, rep.lossless)
        assertTrue(texts.toString(), texts.any { Regex("reconnecting \\d+ / 12").matches(it) })
        assertTrue(texts.toString(), texts.any { Regex("downloading \\d+ %").matches(it) })
        assertEquals("one connection opened at a time", 1, f.maxOpening.get())
        assertEquals("held again after the recording", 13, open(sensors).size)
        assertTrue(eng.statuses().all { it.state == "saved" })
        assertEquals(13, File(sc.dir, "raw/yost").listFiles()!!.count { it.name.endsWith(".csv") })
        assertTrue(File(sc.dir, "raw/yost/info.txt").readText().contains("only YL-TSS-M01's link stayed open"))

        //The next recording starts at once: nothing is set up again
        f.openDelayMs = 15
        val sc2 = session(ev)
        val t1 = System.currentTimeMillis()
        assertNull(eng.start(sc2))
        waitFor("every sensor recording again") { eng.allRecording && eng.radioQuiet }
        val startMs = System.currentTimeMillis() - t1
        assertEquals("no set-up again", setUps, sensors.values.sumOf { s -> s.writes.count { it.startsWith("log_slots") } })
        assertTrue("second start took $startMs ms", startMs < 5_000)
        assertEquals(listOf("id01"), open(sensors))
        World.offsetUs += 5_000_000
        eng.requestStop()
        assertEquals(true, eng.finish(sc2) {}.lossless)
        assertEquals(13, open(sensors).size)
        eng.disconnect(); waitFor("let go") { !eng.connected }
        assertEquals(listOf<String>(), ev.unexpected())
    }

    @Test fun moreSensorsThanLinksStartInBatchesAndTheChartSensorStaysHeld() {
        val sensors = (1..5).associate { "id$it" to FakeSensor("YL-TSS-B%02d".format(it), 700L + it) }
        sensors["id4"]!!.apply { driftPpm = 120.0; setErrorUs = 1500 }
        val st = YostSettings().apply { maxLinks = 2; options["range_accel7"] = "8"; livePollHz = 50.0 }
        val ev = TestEvents()
        val (eng, f) = engine(sensors, st, ev)
        connectAndWait(eng)
        val sts = eng.statuses()
        assertEquals("the chart's sensor is held and set up", "ready", sts[0].state)
        assertTrue(sts.drop(1).all { it.state == "checked (batch)" && it.tone == Tone.READY })
        val chart = sensors["id1"]!!
        assertTrue(chart.connected); assertEquals("45", chart.settings["header"]); assertEquals("8", chart.settings["range_accel7"])
        //The others: checked and released again with their own header
        for (s in sensors.values.drop(1)) { assertFalse(s.connected); assertEquals("46", s.settings["header"]); assertEquals("16", s.settings["range_accel7"]) }
        assertTrue("2 links + the chart's: ${f.maxOpen.get()}", f.maxOpen.get() <= 3)
        eng.setPreview(true)
        waitFor("chart reads") { chart.polls >= 3 }
        assertEquals("YL-TSS-B01 · accel", eng.live()!!.title)
        //Another sensor is not held: the chart stays where it is until the next Connect
        eng.showLive("id3")
        assertTrue(ev.infos.any { "YL-TSS-B03 is charted from the next Connect" in it })
        assertEquals("YL-TSS-B01 · accel", eng.live()!!.title)
        eng.showLive("id1")

        val sc = session(ev)
        assertNull(eng.start(sc))
        assertFalse(eng.radioQuiet)
        waitFor("every sensor recording") { eng.allRecording }
        waitFor("radio quiet") { eng.radioQuiet }
        assertEquals("only the chart's link is open", listOf("id1"), open(sensors))
        assertTrue(sensors.values.all { it.isRecording })
        assertTrue(f.maxOpen.get() <= 3)
        val p0 = chart.pollsWhileRecording
        waitFor("chart while recording") { chart.pollsWhileRecording >= p0 + 3 }
        World.offsetUs += 20_000_000
        eng.requestStop()
        val rep = eng.finish(sc) {}
        assertTrue(rep.ok)
        assertEquals(rep.details, true, rep.lossless)
        assertTrue("never more than 2 links + the chart's at once: ${f.maxOpen.get()}", f.maxOpen.get() <= 3)
        assertEquals("connections are opened one at a time", 1, f.maxOpening.get())
        val lastStop = sensors.values.maxOf { it.stoppedAtNs }
        val firstRead = sensors.values.filter { it.firstReadAtNs > 0 }.minOf { it.firstReadAtNs }
        assertTrue("every sensor is stopped before any download starts", lastStop < firstRead)
        val dir = File(sc.dir, "raw/yost")
        val rows = sensors.values.map { checkSessionTimes(dir, it, sc).size - 1 }.toSet()
        assertEquals("equal row counts $rows", 1, rows.size)
        assertTrue("20 s at 100 Hz: $rows", rows.first() in 1950..2500)
        //Batch sensors: everything put back after the download and links closed, while the chart's stays held
        for (s in sensors.values.drop(1)) {
            assertFalse(s.connected)
            assertEquals("46", s.settings["header"]); assertEquals("94,0", s.settings["log_slots"]); assertEquals("16", s.settings["range_accel7"])
        }
        assertTrue(chart.connected)
        eng.disconnect(); waitFor("let go") { !eng.connected }
        assertEquals("46", chart.settings["header"]); assertEquals("16", chart.settings["range_accel7"])
        assertEquals(listOf<String>(), ev.unexpected())
    }

    @Test fun withTheWatchTakingPartOnlyTheChartSensorIsHeldUntilTheNextConnect() {
        val sensors = (1..4).associate { "id$it" to FakeSensor("YL-TSS-W%02d".format(it), 900L + it) }
        val st = YostSettings()                      //16 links: without the watch every sensor would be held
        val ev = TestEvents()
        val (eng, f) = engine(sensors, st, ev)
        var watch = true
        eng.watchTakesPart = { watch }
        eng.watchLinks = 2                           //no more than 2 sensors connected at once (12 on the phone)
        connectAndWait(eng)
        val sts = eng.statuses()
        assertEquals("the chart's sensor is held and set up", "ready", sts[0].state)
        assertTrue(sts.drop(1).all { it.state == "checked (batch)" })
        assertEquals("only the chart's link stays open", listOf("id1"), open(sensors))
        assertTrue(ev.hasInfo("The Galaxy Watch takes part, so their links are released"))
        //Another sensor is not held: it is charted from the next Connect, and the screen is told so
        eng.showLive("id3")
        assertFalse(eng.charts("id3"))
        assertTrue(ev.hasInfo("YL-TSS-W03 is charted from the next Connect: while the Galaxy Watch takes part, only the chart's sensor is held."))
        eng.showLive("id1")
        assertTrue(eng.charts("id1"))

        //Switched off after Connect: Connect's choice stands until the next Connect (Record is not blocked)
        watch = false
        assertNull(eng.notReadyReason())
        val sc = session(ev)
        assertNull(eng.start(sc))
        assertTrue(ev.hasInfo("the Galaxy Watch no longer takes part"))
        assertTrue(ev.hasInfo("recording onboard, 2 at a time"))
        waitFor("every sensor recording") { eng.allRecording }
        waitFor("radio quiet") { eng.radioQuiet }
        assertEquals("only the chart's link is open while recording", listOf("id1"), open(sensors))
        World.offsetUs += 10_000_000
        eng.requestStop()
        val rep = eng.finish(sc) {}
        assertTrue(rep.ok)
        assertEquals(rep.details, true, rep.lossless)
        assertTrue(rep.details, "Only the chart's link was held between recordings (the Galaxy Watch took part)" in rep.details)
        assertEquals("only the chart's link is held after the download", listOf("id1"), open(sensors))
        assertEquals("connections are opened one at a time", 1, f.maxOpening.get())
        assertTrue("never more than 2 links + the chart's at once: ${f.maxOpen.get()}", f.maxOpen.get() <= 3)

        //Disconnect ends Connect's choice: Record asks for Connect again
        eng.disconnect(); waitFor("let go") { !eng.connected }
        assertNotNull(eng.notReadyReason())

        //The next Connect without the watch holds every sensor again
        waitFor("second connect") { eng.connect(); ev.hasInfo("Checking 4 Yost sensor(s). Their links are held.") }
        waitFor("every sensor held") { eng.notReadyReason() == null && open(sensors).size == 4 }
        assertTrue(eng.statuses().all { it.state == "ready" })

        //Switched on after that Connect: this recording holds every link as Connect left it, and the user is told
        watch = true
        val sc2 = session(ev)
        assertNull(eng.start(sc2))
        assertTrue(ev.hasInfo("the Galaxy Watch takes part but every Yost link is held"))
        waitFor("every sensor recording again") { eng.allRecording }
        World.offsetUs += 5_000_000
        eng.requestStop()
        val rep2 = eng.finish(sc2) {}
        assertEquals(rep2.details, true, rep2.lossless)
        assertTrue(rep2.details, "The links were held between recordings" in rep2.details)
        eng.disconnect(); waitFor("let go") { !eng.connected }
        assertEquals(listOf<String>(), ev.unexpected())
    }

    @Test fun withTheWatchAndMoreSensorsThanLinksTheWatchCapAppliesButTheLinkLimitIsTheReason() {
        val sensors = (1..5).associate { "id$it" to FakeSensor("YL-TSS-M%02d".format(it), 950L + it) }
        val st = YostSettings().apply { maxLinks = 3 }
        val ev = TestEvents()
        val (eng, f) = engine(sensors, st, ev)
        var watch = true
        eng.watchTakesPart = { watch }
        eng.watchLinks = 2
        connectAndWait(eng)
        assertTrue(ev.hasInfo("Checking 5 Yost sensor(s). There are more than 3, so their links are released"))
        assertFalse(ev.hasInfo("The Galaxy Watch takes part, so their links are released"))
        assertEquals(listOf("id1"), open(sensors))
        watch = false
        val sc = session(ev)
        assertNull(eng.start(sc))
        assertTrue("the watch's cap of 2, not the link limit of 3", ev.hasInfo("recording onboard, 2 at a time"))
        assertFalse("Disconnect and Connect would not hold every link here", ev.hasInfo("the Galaxy Watch no longer takes part"))
        waitFor("every sensor recording") { eng.allRecording }
        World.offsetUs += 5_000_000
        eng.requestStop()
        val rep = eng.finish(sc) {}
        assertEquals(rep.details, true, rep.lossless)
        assertTrue(rep.details, "There were more sensors than links (3), so the sensors were started in batches" in rep.details)
        assertTrue("never more than 2 links + the chart's at once: ${f.maxOpen.get()}", f.maxOpen.get() <= 3)
        eng.disconnect(); waitFor("let go") { !eng.connected }
        assertEquals(listOf<String>(), ev.unexpected())
    }

    @Test fun aStartWhoseReplyIsLostIsNotSentTwice() {
        val sensors = (1..2).associate { "id$it" to FakeSensor("YL-TSS-N%02d".format(it), 800L + it) }
        val ev = TestEvents()
        val (eng, _) = engine(sensors, YostSettings(), ev)
        connectAndWait(eng)
        sensors["id1"]!!.loseStartReply = true
        val sc = session(ev)
        assertNull(eng.start(sc))
        waitFor("every sensor recording") { eng.allRecording }
        val s1 = sensors["id1"]!!
        assertEquals("one start command only", 1, s1.startCommands)
        assertEquals(1, s1.recordingsStarted)
        World.offsetUs += 5_000_000
        eng.requestStop()
        val rep = eng.finish(sc) {}
        assertEquals(rep.details, true, rep.lossless)
        assertEquals(2, File(sc.dir, "raw/yost").listFiles()!!.count { it.name.endsWith(".csv") })
        assertEquals(listOf<String>(), ev.unexpected())
        eng.disconnect(); waitFor("let go") { !eng.connected }
    }

    @Test fun aSensorThatFailsAtStartIsLeftOutAndTheOthersRecord() {
        val sensors = (1..3).associate { "id$it" to FakeSensor("YL-TSS-F%02d".format(it), 900L + it) }
        val ev = TestEvents()
        val (eng, _) = engine(sensors, YostSettings(), ev)
        connectAndWait(eng)
        sensors["id2"]!!.refuseStart = true
        val sc = session(ev)
        assertNull(eng.start(sc))
        waitFor("start resolved") { eng.allRecording }
        assertEquals(1, ev.warnings.count { "YL-TSS-F02" in it && "left out" in it })
        val f2 = eng.statuses().first { it.name == "YL-TSS-F02" }
        assertEquals(Tone.ERROR, f2.tone)
        assertTrue(f2.state.startsWith("failed: "))
        assertTrue(sensors["id1"]!!.isRecording && sensors["id3"]!!.isRecording && !sensors["id2"]!!.isRecording)
        waitFor("radio quiet") { eng.radioQuiet }
        assertEquals("a failed sensor's link is closed too", listOf("id1"), open(sensors))
        World.offsetUs += 5_000_000
        eng.requestStop()
        val rep = eng.finish(sc) {}
        assertTrue(rep.ok)
        assertEquals(false, rep.lossless)
        assertTrue(rep.summary, "2 of 3 sensors" in rep.summary && "left out: YL-TSS-F02" in rep.summary)
        assertEquals(listOf("YL-TSS-F01.csv", "YL-TSS-F03.csv", "info.txt"), File(sc.dir, "raw/yost").listFiles()!!.map { it.name }.sorted())
        assertTrue(File(sc.dir, "raw/yost/info.txt").readText().contains("LEFT OUT"))
        assertEquals("held again after the recording", listOf("id1", "id2", "id3"), open(sensors))
        eng.disconnect(); waitFor("let go") { !eng.connected }
        assertEquals("46", sensors["id2"]!!.settings["header"])
    }

    @Test fun whenEverySensorFailsTheRecordingStillGoesOn() {
        val sensors = (1..2).associate { "id$it" to FakeSensor("YL-TSS-A%02d".format(it), 950L + it) }
        val ev = TestEvents()
        val (eng, _) = engine(sensors, YostSettings(), ev)
        connectAndWait(eng)
        for (s in sensors.values) s.refuseStart = true
        val sc = session(ev)
        assertNull(eng.start(sc))
        waitFor("start resolved") { eng.allRecording }          //the Hub must not wait forever
        assertTrue(ev.warnings.any { "No Yost sensor could be started" in it })
        waitFor("radio quiet") { eng.radioQuiet }
        eng.requestStop()
        val rep = eng.finish(sc) {}
        assertFalse(rep.ok)
        assertEquals(false, rep.lossless)
        eng.disconnect(); waitFor("let go") { !eng.connected }
    }

    @Test fun changedSettingsAreAppliedAtRecordAndOldOnesPutBack() {
        val sensors = mapOf("id1" to FakeSensor("YL-TSS-C01", 1001L))
        val st = YostSettings().apply { options["range_accel7"] = "4" }
        val ev = TestEvents()
        val (eng, _) = engine(sensors, st, ev)
        connectAndWait(eng)
        val s = sensors["id1"]!!
        assertEquals("4", s.settings["range_accel7"])
        //The user changes the settings, and Record sets the sensor up again
        st.options.clear()
        st.options["filter_mode"] = "2"
        st.extra = "version_firmware=9"           //refused by the sensor: reported, recording goes on
        st.hz = 50.0
        st.general = listOf(Slot(39))
        val sc = session(ev)
        assertNull(eng.start(sc))
        waitFor("recording") { eng.allRecording }
        assertEquals("range_accel7 is no longer wanted: back to its own value", "16", s.settings["range_accel7"])
        assertEquals("2", s.settings["filter_mode"])
        assertEquals("50.0", s.settings["log_hz"]); assertEquals("94,39", s.settings["log_slots"])
        assertTrue(ev.warnings.any { "refused version_firmware=9" in it })
        World.offsetUs += 5_000_000
        eng.requestStop()
        val rep = eng.finish(sc) {}
        assertEquals(rep.details, true, rep.lossless)
        val lines = checkSessionTimes(File(sc.dir, "raw/yost"), s, sc)
        assertEquals("t_s,time64,cAx,cAy,cAz", lines[0])
        assertTrue("5 s at 50 Hz: ${lines.size - 1}", lines.size - 1 in 240..400)
        eng.disconnect(); waitFor("let go") { !eng.connected }
        assertEquals("1", s.settings["filter_mode"]); assertEquals("16", s.settings["range_accel7"]); assertEquals("46", s.settings["header"])
    }

    @Test fun withRestoreOffOnlyTheReplyHeaderIsPutBack() {
        val sensors = mapOf("id1" to FakeSensor("YL-TSS-R01", 1101L))
        val st = YostSettings().apply { options["range_accel7"] = "4"; restoreAfter = false }
        val ev = TestEvents()
        val (eng, _) = engine(sensors, st, ev)
        connectAndWait(eng)
        eng.disconnect()
        waitFor("let go") { !eng.connected }
        val s = sensors["id1"]!!
        assertEquals("46", s.settings["header"])
        assertEquals("4", s.settings["range_accel7"]); assertEquals("94,0,39,38", s.settings["log_slots"])
    }

    @Test fun aSensorSwitchedOffAndOnWhileIdleIsSetUpAgainAtRecord() {
        val sensors = mapOf("id1" to FakeSensor("YL-TSS-P01", 1401L))
        val st = YostSettings().apply { options["range_accel7"] = "4" }
        val ev = TestEvents()
        val (eng, _) = engine(sensors, st, ev)
        connectAndWait(eng)
        val s = sensors["id1"]!!
        val setUps = s.writes.count { it.startsWith("log_slots") }
        s.powerCycle()
        waitFor("noticed") { ev.warnings.any { "switched off and on. It is set up again" in it } }
        assertEquals("the app set its reply header again on reconnect", "45", s.settings["header"])
        assertEquals("its own settings came back with the restart", "16", s.settings["range_accel7"])
        val sc = session(ev)
        assertNull(eng.start(sc))
        waitFor("recording") { eng.allRecording }
        assertEquals("set up again at Record", setUps + 1, s.writes.count { it.startsWith("log_slots") })
        assertEquals("4", s.settings["range_accel7"]); assertEquals("94,0,39,38", s.settings["log_slots"])
        World.offsetUs += 5_000_000
        eng.requestStop()
        val rep = eng.finish(sc) {}
        assertEquals(rep.details, true, rep.lossless)
        checkSessionTimes(File(sc.dir, "raw/yost"), s, sc)
        eng.disconnect(); waitFor("let go") { !eng.connected }
        assertEquals("46", s.settings["header"]); assertEquals("16", s.settings["range_accel7"]); assertEquals("94,0", s.settings["log_slots"])
    }

    /** Restart epoch: a sensor switched off and on between its clock setting and its start is set up again first. */
    @Test fun aSensorSwitchedOffAndOnDuringItsStartIsSetUpAgainBeforeItStarts() {
        val sensors = (1..2).associate { "id$it" to FakeSensor("YL-TSS-X%02d".format(it), 1700L + it) }
        val ev = TestEvents()
        val (eng, _) = engine(sensors, YostSettings(), ev)
        connectAndWait(eng)
        val s = sensors["id2"]!!
        val setUps = s.writes.count { it.startsWith("log_slots") }
        val cycled = java.util.concurrent.atomic.AtomicBoolean(false)
        s.onClockSet = { if (cycled.compareAndSet(false, true)) s.powerCycle() }
        val sc = session(ev)
        assertNull(eng.start(sc))
        waitFor("recording") { eng.allRecording }
        assertTrue(cycled.get())
        assertTrue(s.isRecording)
        assertEquals("started once, after it was set up again", 1, s.recordingsStarted)
        assertEquals("set up again", setUps + 1, s.writes.count { it.startsWith("log_slots") })
        assertTrue(ev.infos.any { "YL-TSS-X02 was switched off and on while it was being started" in it })
        World.offsetUs += 5_000_000
        eng.requestStop()
        val rep = eng.finish(sc) {}
        assertEquals("it recorded with the app's settings, not its own", "94,0,39,38", s.lastLoggedSlots)
        assertEquals(rep.details, true, rep.lossless)
        checkSessionTimes(File(sc.dir, "raw/yost"), s, sc)
        eng.disconnect(); waitFor("let go") { !eng.connected }
    }

    @Test fun aSensorSwitchedOffAndOnWhileRecordingKeepsItsPartAndIsFlagged() {
        val sensors = (1..2).associate { "id$it" to FakeSensor("YL-TSS-Q%02d".format(it), 1500L + it) }
        val ev = TestEvents()
        val (eng, _) = engine(sensors, YostSettings(), ev)
        connectAndWait(eng)
        val sc = session(ev)
        assertNull(eng.start(sc))
        waitFor("recording") { eng.allRecording && eng.radioQuiet }
        World.offsetUs += 10_000_000
        //Its link is closed while it records: the restart is found when it is reconnected at Stop
        sensors["id2"]!!.powerCycle()
        Thread.sleep(300)
        assertEquals(0, ev.alerts.size)
        World.offsetUs += 10_000_000
        eng.requestStop()
        val rep = eng.finish(sc) {}
        assertEquals(1, ev.alerts.count { "YL-TSS-Q02" in it && "switched off and on" in it })
        assertEquals(1, ev.alerts.size)
        assertTrue(rep.ok)
        assertEquals(false, rep.lossless)
        assertTrue(rep.summary, "ended early: YL-TSS-Q02" in rep.summary)
        val dir = File(sc.dir, "raw/yost")
        val q1 = checkSessionTimes(dir, sensors["id1"]!!, sc).size - 1
        val q2 = File(dir, "YL-TSS-Q02.csv").readLines().size - 1
        assertTrue("Q01 recorded 20 s: $q1", q1 in 1950..2600)
        assertTrue("Q02 kept its 10 s: $q2", q2 in 950..1400)
        val info = File(dir, "info.txt").readText()
        assertTrue(info, info.contains("ended before it was stopped") && info.contains("not corrected"))
        eng.disconnect(); waitFor("let go") { !eng.connected }
    }

    @Test fun aSensorWhoseFileHoldsNoDataIsNotLossless() {
        val sensors = (1..2).associate { "id$it" to FakeSensor("YL-TSS-Z%02d".format(it), 1800L + it) }
        sensors["id2"]!!.emptyRecording = true
        val ev = TestEvents()
        val (eng, _) = engine(sensors, YostSettings(), ev)
        connectAndWait(eng)
        val sc = session(ev)
        assertNull(eng.start(sc))
        waitFor("recording") { eng.allRecording }
        World.offsetUs += 5_000_000
        eng.requestStop()
        val rep = eng.finish(sc) {}
        assertTrue(rep.ok)
        assertEquals(rep.details, false, rep.lossless)
        assertTrue(rep.summary, "1 of 2 sensors" in rep.summary && "no data: YL-TSS-Z02" in rep.summary)
        assertEquals(listOf("YL-TSS-Z01.csv", "info.txt"), File(sc.dir, "raw/yost").listFiles()!!.map { it.name }.sorted())
        val info = File(sc.dir, "raw/yost/info.txt").readText()
        assertTrue(info, info.contains("Yost: NOT lossless") && info.contains("NOT WRITTEN: no data in its file"))
        eng.disconnect(); waitFor("let go") { !eng.connected }
    }

    @Test fun aSensorThatCannotBeReachedAtStopDoesNotHoldTheStopForLong() {
        val sensors = (1..3).associate { "id$it" to FakeSensor("YL-TSS-D%02d".format(it), 1900L + it) }
        val ev = TestEvents()
        val (eng, _) = engine(sensors, YostSettings(), ev)
        eng.stepReconnectMs = 1500; eng.stepOpenMs = 300
        connectAndWait(eng)
        val sc = session(ev)
        assertNull(eng.start(sc))
        waitFor("recording") { eng.allRecording && eng.radioQuiet }
        val d3 = sensors["id3"]!!
        d3.reachable = false                       //switched off, or carried out of range
        World.offsetUs += 10_000_000
        val t0 = System.currentTimeMillis()
        eng.requestStop()
        val rep = eng.finish(sc) {}
        val took = System.currentTimeMillis() - t0
        assertTrue("Stop took $took ms", took < 8_000)
        assertTrue(rep.ok)
        assertEquals(false, rep.lossless)
        assertTrue(rep.summary, "2 of 3 sensors" in rep.summary && "not downloaded: YL-TSS-D03" in rep.summary)
        assertTrue(ev.warnings.any { "YL-TSS-D03 could not be reached at Stop" in it })
        assertTrue("its recording stays on it", d3.isRecording)
        assertTrue(File(sc.dir, "raw/yost/info.txt").readText().contains("not reachable at Stop"))
        //Back in range: its keeper brings it back between recordings, and the next set-up stops its leftover recording
        d3.reachable = true
        waitFor("back") { d3.connected && eng.statuses().first { it.name == "YL-TSS-D03" }.state == "checked" }
        val sc2 = session(ev)
        assertNull(eng.start(sc2))
        waitFor("recording again") { eng.allRecording }
        assertTrue(ev.warnings.any { "YL-TSS-D03 was still recording from an earlier run" in it })
        assertTrue(d3.isRecording)
        World.offsetUs += 5_000_000
        eng.requestStop()
        assertEquals(true, eng.finish(sc2) {}.lossless)
        eng.disconnect(); waitFor("let go") { !eng.connected }
    }

    @Test fun aHeldSensorThatIsGoneAtRecordGetsOneShortTry() {
        val sensors = (1..3).associate { "id$it" to FakeSensor("YL-TSS-G%02d".format(it), 2200L + it) }
        val ev = TestEvents()
        val (eng, _) = engine(sensors, YostSettings(), ev)
        eng.stepOpenMs = 300
        connectAndWait(eng)
        val g3 = sensors["id3"]!!
        g3.reachable = false
        g3.dropLink()
        waitFor("loss noticed") { eng.statuses()[2].state.contains("link lost") }
        val sc = session(ev)
        val t0 = System.currentTimeMillis()
        assertNull(eng.start(sc))
        waitFor("every start resolved and the radio quiet", 5_000) { eng.allRecording && eng.radioQuiet }
        val took = System.currentTimeMillis() - t0
        assertTrue("the ring would have waited $took ms", took < 3_000)
        assertTrue(ev.warnings.any { "YL-TSS-G03 could not be started" in it })
        assertTrue(sensors["id1"]!!.isRecording && sensors["id2"]!!.isRecording && !g3.isRecording)
        World.offsetUs += 5_000_000
        eng.requestStop()
        val rep = eng.finish(sc) {}
        assertEquals(false, rep.lossless)
        assertTrue(rep.summary, "2 of 3 sensors" in rep.summary && "left out: YL-TSS-G03" in rep.summary)
        eng.disconnect(); waitFor("let go") { !eng.connected }
    }

    @Test fun liveReadsAndTheRecorderNeverShareALinkAtOnce() {
        val s = FakeSensor("YL-TSS-I01", 1201L).apply { connected = true }
        val t = Tss3Sensor(s).apply { replyTimeoutMs = 300; retryQuietMs = 20 }
        t.init()
        val errors = AtomicInteger()
        val a = thread { repeat(300) { try { if (t.vector3(39)[2] != 1.0f) errors.incrementAndGet() } catch (e: Exception) { errors.incrementAndGet() } } }
        val b = thread {
            repeat(300) {
                try {
                    if (t.batteryPercent() != 77) errors.incrementAndGet()
                    if (t.readSettings("log_hz")["log_hz"] != "50.000000") errors.incrementAndGet()
                    t.listDirectory("/DATA")
                } catch (e: Exception) { errors.incrementAndGet() }
            }
        }
        a.join(); b.join()
        assertEquals(0, errors.get())
        assertEquals("a request was written while another reply was unread", 0, s.pendingAtWrite)
        assertEquals(300, s.polls)
    }

    @Test fun eulerLiveChannelIsInDegrees() {
        val sensors = mapOf("id1" to FakeSensor("YL-TSS-E01", 1301L))
        val st = YostSettings().apply { liveChannel = 7; livePollHz = 50.0 }
        val ev = TestEvents()
        val (eng, _) = engine(sensors, st, ev)
        connectAndWait(eng)
        eng.setPreview(true)
        waitFor("euler reads") { sensors["id1"]!!.polls >= 3 }
        val live = eng.live()!!
        assertEquals("YL-TSS-E01 · orientation", live.title); assertEquals("deg", live.unit); assertEquals(3, live.channels.size)
        val buf = Array(3) { FloatArray(8) }
        waitFor("a reading") { live.snapshot(8, buf) > 0 }
        assertEquals(Math.toDegrees(0.07).toFloat(), buf[0][0], 1e-4f)
        eng.setPreview(false)
        eng.disconnect(); waitFor("let go") { !eng.connected }
    }
}

class ClockReadingTest {
    @Test fun aLateClockReplyIsNotTakenForTheNextOne() {
        val s = FakeSensor("YL-TSS-K01", 2101L)
        val ev = CollectEvents()
        val rec = Recorder(FakeFactory(mapOf("id1" to s)), ev).apply { replyTimeoutMs = 300; retryQuietMs = 20; retryPauseMs = 10; nowUs = { World.nowUs() } }
        val u = SensorUnit(SensorRef("id1", s.name))
        rec.ensureLinked(u)
        rec.syncRef = World.nowUs()
        rec.setClock(u)
        //The first reading's reply comes late, together with the second's: the second try takes it
        s.holdClockReplies = 1
        val c = rec.measureClock(u)!!
        assertEquals("the late reply is not used", 3, c.samples)
        assertTrue("offset ${c.offsetUs} us (the clock was just set)", Math.abs(c.offsetUs) < 5_000)
        assertTrue(ev.infos.any { "did not fit" in it })
        //Nothing late: all five count
        assertEquals(5, rec.measureClock(u)!!.samples)
    }

    @Test fun lateTriesComeOutLowAndAreDropped() {
        fun t(offset: Long, rtt: Long) = longArrayOf(offset, 0, rtt)
        val got = listOf(t(1_000, 400), t(-420_000, 300), t(1_150, 500), t(900, 300))
        assertEquals(listOf(1_000L, 1_150L, 900L), Recorder.plausibleClockTries(got).map { it[0] })
        //True tries that differ by their round trips are all kept
        assertEquals(2, Recorder.plausibleClockTries(listOf(t(0, 4_000), t(3_500, 4_000))).size)
        //A lone late reply right after the clock was set is further from 0 than half the reply timeout
        assertEquals(0, Recorder.plausibleClockTries(listOf(t(-420_000, 300)), 0L, 150_000).size)
        assertEquals(1, Recorder.plausibleClockTries(listOf(t(-2_000, 300)), 0L, 150_000).size)
        //Several answers decide among themselves, whatever the expected offset
        assertEquals(2, Recorder.plausibleClockTries(listOf(t(3_000_000, 300), t(3_000_100, 300)), 0L, 150_000).size)
    }
}

class ClockFitTest {
    @Test fun offsetAndDriftAreUndone() {
        //The sensor's clock: 3 ms ahead at t = 1 s and running 100 ppm fast
        val k = 100e-6
        fun ts(t: Double) = Math.round(t + 3000 + k * (t - 1_000_000))
        val a = ClockSync(3000, 1_000_000, 50, 5)
        val b = ClockSync(Math.round(3000 + k * 59_000_000), 60_000_000, 50, 5)
        val fit = ClockFit(a, b)
        assertEquals(100.0, fit.driftPpm!!, 0.05)
        for (t in listOf(0.0, 1e6, 30e6, 60e6, 120e6)) assertEquals(t, fit.sessionUs(ts(t)), 1.5)
        //Only a start measurement: a constant offset
        assertEquals(5_000_000.0, ClockFit(a, null).sessionUs(5_003_000), 1e-9)
        assertNull(ClockFit(a, null).driftPpm)
        //A clock that restarted is not drift
        val restarted = ClockFit(a, ClockSync(-50_000_000, 60_000_000, 50, 5))
        assertNull(restarted.driftPpm)
        assertNotNull(restarted.endIgnored)
        //A short recording with slow round trips: a steep slope from measurement noise is kept, and the
        //error stays within the measurements' own (half the larger round trip) at every moment
        val s1 = ClockSync(3000, 1_000_000, 60_000, 5)
        val s2 = ClockSync(23_000, 3_000_000, 60_000, 5)
        val noisy = ClockFit(s1, s2)
        assertNotNull(noisy.driftPpm)
        assertEquals(30_000L, noisy.uncertaintyUs)
        assertNull(ClockFit(null, null).uncertaintyUs)
        //Nothing measured: the clock as it was set
        assertEquals(1234.0, ClockFit(null, null).sessionUs(1234), 0.0)
    }

    @Test fun secondsAreWrittenToTheMicrosecond() {
        fun text(us: Double) = StringBuilder().also { YostEngine.appendSeconds(it, us) }.toString()
        assertEquals("1.234567", text(1_234_567.4))
        assertEquals("0.000001", text(0.6))
        assertEquals("-0.000123", text(-123.0))
        assertEquals("30.000000", text(30e6))
    }

    @Test fun blockedKeysAreNeverWritten() {
        val st = YostSettings().apply { options["range_accel7"] = "4"; options["header"] = "0"; extra = "log_hz=1;timestamp=0;commit=1;filter_mode=0" }
        val (ok, blocked) = st.checkedWrites()
        assertEquals(listOf("range_accel7" to "4", "filter_mode" to "0"), ok)
        assertEquals(listOf("header", "log_hz", "timestamp", "commit"), blocked)
        assertTrue(st.fingerprint("x") != YostSettings().fingerprint("x"))
    }

    @Test fun firmwareDateIsShortOnTheCard() {
        assertEquals("2026-11-06", YostEngine.shortFirmware("Nov 06 2026 20:50:51"))
        assertEquals("2026-01-09", YostEngine.shortFirmware("Jan  9 2026 08:00:00"))
        assertEquals("2026-11-06", YostEngine.shortFirmware("Nov 06 2026"))
        assertEquals("1.2.3", YostEngine.shortFirmware("1.2.3"))
    }

    @Test fun oldSavedDefaultsAreUpgraded() {
        val old = YostSettings().apply { maxLinks = 5; livePollHz = 10.0; idleLowPower = true }
        YostSettings.upgrade(old)
        assertEquals(16, old.maxLinks); assertEquals(5.0, old.livePollHz, 0.0); assertFalse(old.idleLowPower)
        val own = YostSettings().apply { maxLinks = 13; livePollHz = 20.0 }
        YostSettings.upgrade(own)
        assertEquals(13, own.maxLinks); assertEquals(20.0, own.livePollHz, 0.0)
    }
}
