package triple.recorder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale

/** The Recordings list and the recovery of a session left in the app's storage. */
class HistoryTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun entry(name: String, wall: Long, saved: Boolean = true, uris: List<String> = listOf("content://x/$name"),
                      note: String = "") =
        History.Entry(name, "Quadruple_Recorder", wall, 60.0, listOf("Yost IMUs" to true, "Phone" to true),
            listOf("Yost IMUs" to "13 sensors", "Phone" to "no gaps"), uris, saved, 6001, 2, note)

    //------------------------------------------------------------------ the list
    @Test fun aRecoveredCopyTakesThePlaceOfItsFailedEntry() {
        val list = listOf(entry("c", 3000), entry("b", 2000, saved = false, uris = emptyList()), entry("a", 1000))
        val fixed = entry("b", 2000).copiedAs("b_recovered", "Quadruple_Recorder", listOf("content://x/1", "content://x/2"))
        val out = History.placed(list, fixed, replaces = "b")
        assertEquals(listOf("c", "b_recovered", "a"), out.map { it.name })
        assertTrue(out[1].savedToDocuments)
        assertEquals(2, out[1].uris.size)
        //done twice (a retry): still one entry
        assertEquals(listOf("c", "b_recovered", "a"), History.placed(out, fixed, replaces = "b").map { it.name })
    }

    @Test fun aRecordingNobodyListedGoesInByItsTime() {
        val list = listOf(entry("c", 3000), entry("a", 1000))
        assertEquals(listOf("c", "b", "a"), History.placed(list, entry("b", 2000)).map { it.name })
        assertEquals(listOf("d", "c", "a"), History.placed(list, entry("d", 4000)).map { it.name })
        assertEquals(listOf("c", "a", "z"), History.placed(list, entry("z", 500)).map { it.name })
        //time not known: first
        assertEquals(listOf("u", "c", "a"), History.placed(list, entry("u", 0)).map { it.name })
        val full = (1..History.MAX).map { entry("e$it", 10_000L - it) }
        assertEquals(History.MAX, History.placed(full, entry("new", 20_000)).size)
        assertEquals("new", History.placed(full, entry("new", 20_000)).first().name)
    }

    @Test fun theSyncNoteIsTheLastFieldAndDefaultsEmpty() {
        val e = History.Entry("n", "f", 1, 1.0, emptyList(), emptyList(), emptyList(), true, 0, 0)
        assertEquals("", e.syncNote)
        assertEquals("not written: too short", entry("n", 1, note = "not written: too short").syncNote)
        val moved = entry("n", 1, note = "synced: a").copiedAs("n_recovered", "g", listOf("u"))
        assertEquals("synced: a", moved.syncNote)
        assertEquals("g", moved.folder)
        assertEquals(6001, moved.syncRows)
        assertEquals(2, moved.marks)
        assertEquals(true, moved.lossless)
    }

    //------------------------------------------------------------------ recovery
    private val stamp = "2026-11-27_16-05-12"
    private val wall: Long = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).parse(stamp)!!.time + 345

    private fun facts(syncOn: Boolean = true, stopS: Double? = null) = SessionText.Facts(
        "${stamp}_deck", SimpleDateFormat(SessionText.STARTED_FORMAT, Locale.US).format(wall), listOf("Yost IMUs", "Ring", "Phone"),
        3.9, stopS, false, 0.0, syncOn, 100.0, "test", "")

    private val reports = listOf(EngineReport(Kind.YOST, true, true, "13 sensors", "d"),
        EngineReport(Kind.RING, true, true, "0 missed", "d"), EngineReport(Kind.PHONE, true, false, "2 gaps", "d"))

    /** A session folder as the app leaves it, with every file dated [fileAgeMs] after the start. */
    private fun leftover(sessionTxt: String?, kinds: List<Kind>, marks: Int, synced: Boolean = false, fileAgeMs: Long = 30_000): File {
        val d = File(tmp.root, "active/${stamp}_deck").also { it.mkdirs() }
        sessionTxt?.let { File(d, "session.txt").writeText(it) }
        for (k in kinds) File(d, "raw/${k.folder}" + (if (k == Kind.RING) "/COLMI_1A2B" else "")).also { it.mkdirs() }.let { File(it, "accel.csv").writeText("t_s,x\n0,1\n") }
        for (i in 1..marks) MarkFile.append(File(d, MarkFile.PATH), i, "tap", i.toDouble())
        File(d, "log.txt").writeText("log\n")
        if (synced) File(d, "synced").also { it.mkdirs() }.let { File(it, "phone_accel.csv").writeText("sample,t_s\n0,0.00\n") }
        d.walkTopDown().filter { it.isFile }.forEach { it.setLastModified(wall + 10_000) }
        File(d, "log.txt").setLastModified(wall + fileAgeMs)
        return d
    }

    @Test fun anUnfinishedRecordingIsListedWithUnknownVerdicts() {
        //killed while recording: session.txt from Record, the ring and phone files, two marks, no Yost download
        val d = leftover(SessionText.build(facts(), SessionText.STATUS_RECORDING, null, null, false, emptyList(), null, emptyList()),
            listOf(Kind.RING, Kind.PHONE), marks = 2)
        val left = History.Leftover.read(d)
        assertFalse(left.devicesFinished)
        assertFalse(left.syncInterrupted)
        assertTrue(left.yostOnSensors)
        val e = History.recovered(null, left, d.name + "_recovered", "Quadruple_Recorder", listOf("u1", "u2"))
        assertEquals("${stamp}_deck_recovered", e.name)
        assertEquals(listOf("Yost IMUs" to null, "Ring" to null, "Phone" to null), e.verdicts)
        assertNull(e.lossless)
        assertTrue(e.summaries.toMap()["Yost IMUs"]!!.contains("/DATA"))
        assertFalse(e.summaries.toMap()["Phone"]!!.contains("/DATA"))
        assertTrue(e.savedToDocuments)
        assertEquals(listOf("u1", "u2"), e.uris)
        assertEquals(wall, e.wallMs)
        assertEquals(30.0, e.durationS, 1e-9)
        assertEquals(2, e.marks)
        assertEquals(0, e.syncRows)
        assertEquals(SessionText.NOTE_UNFINISHED, e.syncNote)
    }

    @Test fun killedWhileTheDevicesFinishedKeepsTheStopTime() {
        //Stop was pressed, then the app died during the Yost download: session.txt from the start of saving
        val d = leftover(SessionText.build(facts(stopS = 61.5), SessionText.STATUS_STOPPING, null, null, false, emptyList(), null, emptyList()),
            listOf(Kind.RING, Kind.PHONE), marks = 1, fileAgeMs = 90_000)
        val left = History.Leftover.read(d)
        assertFalse(left.devicesFinished)
        val e = History.recovered(null, left, "r", "f", emptyList())
        assertEquals(61.5, e.durationS, 1e-9)
        assertEquals(listOf("Yost IMUs" to null, "Ring" to null, "Phone" to null), e.verdicts)
        assertTrue(e.summaries.toMap()["Yost IMUs"]!!.endsWith("the recordings are on the sensors (/DATA)"))
        assertEquals(SessionText.NOTE_UNFINISHED, e.syncNote)
        assertEquals(1, e.marks)
    }

    @Test fun killedWhileSynchronizingKeepsTheVerdictsButNotTheHalfFiles() {
        val d = leftover(SessionText.build(facts(stopS = 61.5), SessionText.STATUS_SYNCING, null, null, true, emptyList(), reports, emptyList()),
            listOf(Kind.YOST, Kind.RING, Kind.PHONE), marks = 0, synced = true)
        val left = History.Leftover.read(d)
        assertTrue(left.syncInterrupted)
        assertTrue(left.devicesFinished)
        assertFalse(left.yostOnSensors)
        val e = History.recovered(null, left, "r", "f", emptyList())
        assertEquals(listOf("Yost IMUs" to true, "Ring" to true, "Phone" to false), e.verdicts)
        assertEquals(false, e.lossless)
        assertEquals("2 gaps", e.summaries.toMap()["Phone"])
        assertEquals(61.5, e.durationS, 1e-9)
        assertEquals(0, e.syncRows)
        assertEquals(SessionText.NOTE_INTERRUPTED, e.syncNote)
    }

    @Test fun killedWhileCopyingToDocumentsKeepsEverything() {
        val sync = SessionText.Sync(4.4, 5700, 100.0, listOf("phone_accel.csv"), "", listOf("ring: 2 values left empty"))
        val d = leftover(SessionText.build(facts(stopS = 61.5), null, sync, null, false, emptyList(), reports, emptyList()),
            listOf(Kind.YOST, Kind.RING, Kind.PHONE), marks = 3, synced = true)
        val e = History.recovered(null, History.Leftover.read(d), "r", "f", emptyList())
        assertEquals(5700, e.syncRows)
        assertEquals("synced: ring: 2 values left empty", e.syncNote)
        assertEquals(3, e.marks)
        assertEquals(3, e.verdicts.size)
    }

    @Test fun anOldEntryKeepsWhatItKnew() {
        val d = leftover(null, listOf(Kind.PHONE), marks = 0)
        val old = entry(d.name, 1234, saved = false, uris = emptyList(), note = "not written: too short")
        val e = History.recovered(old, History.Leftover.read(d), d.name + "_recovered", "Old_Folder", listOf("u"))
        assertEquals(d.name + "_recovered", e.name)
        assertEquals("Old_Folder", e.folder)
        assertEquals(1234, e.wallMs)
        assertEquals(old.verdicts, e.verdicts)
        assertEquals(old.summaries, e.summaries)
        assertEquals("not written: too short", e.syncNote)
        assertTrue(e.savedToDocuments)
        assertEquals(listOf("u"), e.uris)
    }

    @Test fun aWatchFileThatNeverArrivedMayBeOnTheWatch() {
        //the app stopped while the phone fetched the watch's file: the phone's files are there, raw/watch/ is not
        val f = SessionText.Facts("${stamp}_deck", SimpleDateFormat(SessionText.STARTED_FORMAT, Locale.US).format(wall),
            listOf("Phone", "Watch"), 3.9, 61.5, false, 0.0, true, 100.0, "test", "")
        val d = leftover(SessionText.build(f, SessionText.STATUS_STOPPING, null, null, false, emptyList(), null, emptyList()),
            listOf(Kind.PHONE), marks = 0)
        val left = History.Leftover.read(d)
        assertTrue(left.watchOnWatch)
        assertFalse(left.yostOnSensors)
        val e = History.recovered(null, left, "r", "f", emptyList())
        assertEquals(listOf("Phone" to null, "Watch" to null), e.verdicts)
        assertTrue(e.summaries.toMap()["Watch"]!!.endsWith("and the recording may still be on the watch"))
        assertFalse(e.summaries.toMap()["Phone"]!!.contains("watch"))
        assertTrue(History.WATCH_KEPT.contains("20 newest"))
        //the text names the way to get it: the Settings action that fetches recordings kept on the watch
        assertTrue(History.WATCH_KEPT.endsWith(triple.recorder.watch.WatchText.KEPT_HINT))
        assertTrue(History.WATCH_KEPT.contains(triple.recorder.watch.WatchText.FETCH_KEPT))
        //the app stopped while it fetched or converted the watch file: only that file is in raw/watch/, the watch keeps its copy
        File(d, "raw/watch").also { it.mkdirs() }.let { File(it, "watch.trw").writeBytes(ByteArray(16)) }
        val fetching = History.Leftover.read(d)
        assertTrue(fetching.watchOnWatch)
        assertEquals(listOf("Phone", "Watch"), fetching.rawKinds)
        //once the watch's files are in raw/watch/, nothing more is said
        val fetched = History.Leftover.read(leftover(null, listOf(Kind.PHONE, Kind.WATCH), marks = 0))
        assertFalse(fetched.watchOnWatch)
        assertEquals(listOf("Phone", "Watch"), fetched.rawKinds)
    }

    @Test fun aFolderWithoutSessionTxtStillTellsItsDevicesAndTime() {
        val d = leftover(null, listOf(Kind.RING, Kind.PHONE), marks = 1, fileAgeMs = 45_000)
        val e = History.recovered(null, History.Leftover.read(d), "r", "f", emptyList())
        assertEquals(listOf("Ring" to null, "Phone" to null), e.verdicts)
        assertEquals(wall - 345, e.wallMs)                 //from the folder's name (to the second)
        assertEquals(45.345, e.durationS, 1e-6)
        assertEquals(1, e.marks)
        assertEquals(SessionText.NOTE_UNFINISHED, e.syncNote)
    }

    @Test fun sessionNamesGiveTheirStart() {
        assertEquals(wall - 345, History.stampMs("${stamp}_bridge1_run03"))
        assertEquals(wall - 345, History.stampMs(stamp))
        assertNull(History.stampMs("not a stamp at all"))
        assertNull(History.stampMs("2026-13-45_99-99-99"))
        assertEquals(0, History.Leftover.countMarks(File(tmp.root, "none.csv")))
    }
}
