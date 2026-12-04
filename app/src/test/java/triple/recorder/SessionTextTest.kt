package triple.recorder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.text.SimpleDateFormat
import java.util.Locale

/** session.txt: what it says about time zero, folders and the synchronized files, and what the recovery reads back. */
class SessionTextTest {
    private val wall = 1_795_000_000_123L

    private fun facts(syncOn: Boolean = true, stopS: Double? = 64.321) = SessionText.Facts(
        name = "2026-11-27_16-05-12_bridge1_run03",
        started = SimpleDateFormat(SessionText.STARTED_FORMAT, Locale.US).format(wall),
        devices = listOf("Yost IMUs", "Ring", "Phone"),
        allRecordingS = 4.123, stopS = stopS, byDuration = false, durationSetting = 0.0,
        syncOn = syncOn, syncHz = 100.0, appLine = "Quadruple Recorder test", note = "deck A")

    private val reports = listOf(
        EngineReport(Kind.YOST, true, true, "13 sensors · 6003 rows each · no gaps", "Yost details"),
        EngineReport(Kind.RING, true, false, "6000 samples · 3 missed", "Ring details"),
        EngineReport(Kind.PHONE, true, null, "phone summary - with a dash", "Phone details"))

    private val sync = SessionText.Sync(4.5, 6001, 100.0, listOf("yost_A.csv", "markers.csv"),
        "one grid for every device: sample k at t = k / 100 s; 6001 rows (60.00 s)\n", emptyList())

    @Test fun timeZeroIsTheStartOfTheRecordingAndSyncedCountsFromSampleZero() {
        val t = SessionText.build(facts(), null, sync, null, false, emptyList(), reports, listOf("COLMI_R02_1A2B"))
        assertFalse(t.contains("Record was pressed"))
        assertFalse(t.contains("every t_s column in every file"))
        assertTrue(t.contains("t = 0 is the start of the recording, the moment Record started the devices (after the\n" +
            "           countdown, when one was set)"))
        assertTrue(t.contains("Every t_s column in raw/\n           counts from it"))
        assertTrue(t.contains("In synced/, t_s counts from sample 0 instead: synced t_s = t - 4.5000 s."))
        assertTrue(t.contains("  rows: 6001 at 100 Hz; sample 0 = session time t = 4.5000 s\n"))
        assertTrue(t.contains("synchronized files: on, 100 Hz (as set at Record)"))
        //without synchronized files it still says where synced t_s starts
        val none = SessionText.build(facts(), null, null, "not written: x", false, emptyList(), reports, emptyList())
        assertTrue(none.contains("In synced/ (when written), t_s counts from sample 0 instead"))
    }

    @Test fun eachDeviceSectionNamesItsRawFolder() {
        val t = SessionText.build(facts(), null, sync, null, false, emptyList(), reports, listOf("COLMI_R02_1A2B"))
        assertTrue(t.contains("== Yost IMUs (folder raw/yost/) ==\nYost details"))
        assertTrue(t.contains("== Ring (folder raw/ring/COLMI_R02_1A2B/) ==\nRing details"))
        assertTrue(t.contains("== Phone (folder raw/phone/) ==\nPhone details"))
        assertFalse(t.contains("(folder yost/)"))
        assertEquals("raw/ring/<ring>/", SessionText.folderOf(Kind.RING, emptyList()))
        assertEquals("raw/ring/<ring>/: a/, b/", SessionText.folderOf(Kind.RING, listOf("a", "b")))
        assertEquals("raw/phone/", SessionText.folderOf(Kind.PHONE, listOf("a")))
    }

    @Test fun theWatchHasItsOwnRawFolder() {
        assertEquals("raw/watch/", SessionText.folderOf(Kind.WATCH, listOf("a")))
        val withWatch = reports + EngineReport(Kind.WATCH, true, true, "3 streams, every sample", "Watch details")
        val t = SessionText.build(facts(), null, sync, null, false, emptyList(), withWatch, listOf("COLMI_R02_1A2B"))
        assertTrue(t.contains("== Watch (folder raw/watch/) ==\nWatch details"))
        assertTrue(t.contains("raw/yost/, raw/ring/<ring>/, raw/phone/, raw/watch/;"))
        //a recovery reads the watch's verdict back like the others
        val p = SessionText.parse(t)
        assertEquals("Watch" to true, p.verdicts.last())
        assertEquals("Watch" to "3 streams, every sample", p.summaries.last())
    }

    @Test fun theSynchronizedSectionListsProblemsOrTheNote() {
        val withProblems = SessionText.Sync(4.5, 6001, 100.0, listOf("yost_A.csv"), "lines\n",
            listOf("yost_YL-TSS-0715 ended 240.1 s early: NaN after sample 6012", "ring: 3 gaps left empty"))
        val t = SessionText.build(facts(), null, withProblems, null, false, emptyList(), reports, emptyList())
        assertTrue(t.contains("  problem: yost_YL-TSS-0715 ended 240.1 s early: NaN after sample 6012\n  problem: ring: 3 gaps left empty\n"))
        val clean = SessionText.build(facts(), null, sync, null, false, emptyList(), reports, emptyList())
        assertTrue(clean.contains("  problems: none\n"))
        val failed = SessionText.build(facts(), null, null, "not written: the devices recorded together for too short a time",
            false, emptyList(), reports, emptyList())
        assertTrue(failed.contains("SYNCHRONIZED FILES (synced/)\n  not written: the devices recorded together for too short a time\n"))
        val off = SessionText.build(facts(syncOn = false), null, null, null, false, emptyList(), reports, emptyList())
        assertTrue(off.contains("  ${SessionText.NOTE_SWITCHED_OFF}\n"))
        assertTrue(off.contains("synchronized files: off (as set at Record)"))
        val pending = SessionText.build(facts(), SessionText.STATUS_SYNCING, null, null, true, emptyList(), reports, emptyList())
        assertTrue(pending.contains("  ${SessionText.BEING_WRITTEN};"))
        assertTrue(pending.contains("${SessionText.STATUS}: ${SessionText.STATUS_SYNCING}"))
    }

    @Test fun marksGetTheirSyncedSample() {
        val marks = listOf(12.34 to "tap", 20.0 to "walk start")
        val t = SessionText.build(facts(), null, sync, null, false, marks, reports, emptyList())
        assertTrue(t.contains("MARKS (raw/markers.csv, synced/markers.csv)"))
        assertTrue(t.contains("  1 tap: t = 12.340 s -> synced sample 784 (7.84 s)"))
        assertTrue(t.contains("  2 walk start: t = 20.000 s -> synced sample 1550 (15.50 s)"))
        val raw = SessionText.build(facts(), null, null, "not written: x", false, marks, reports, emptyList())
        assertTrue(raw.contains("MARKS (raw/markers.csv)\n  1 tap: t = 12.340 s\n"))
    }

    @Test fun reasonsBecomeShortNotes() {
        assertEquals("the devices recorded together for too short a time",
            SessionText.reason("Synchronized files: the devices recorded together for too short a time."))
        assertEquals("OutOfMemoryError", SessionText.reason("Could not write the synchronized files: OutOfMemoryError"))
        assertEquals("no source", SessionText.reason("Synchronized files not written: no source."))
        assertEquals("not written: the devices recorded together for too short a time", SessionText.notWritten(listOf(
            "Synchronized files: 1 file(s) had no readable rows and were left out.",
            "Synchronized files: the devices recorded together for too short a time.")))
        assertEquals("not written: no reason was given (see log.txt)", SessionText.notWritten(emptyList()))
        assertEquals("not written: x", SessionText.historyNote("not written: x", listOf("p")))
        assertEquals("synced: a; b", SessionText.historyNote(null, listOf("a.", "Synchronized files: b")))
        assertEquals("", SessionText.historyNote(null, emptyList()))
    }

    @Test fun theFinalFileReadsBack() {
        val withProblems = SessionText.Sync(4.5, 6001, 100.0, listOf("yost_A.csv"), "lines\n", listOf("ring: 3 gaps left empty"))
        val p = SessionText.parse(SessionText.build(facts(), null, withProblems, null, false, emptyList(), reports, emptyList()))
        assertEquals(listOf("Yost IMUs", "Ring", "Phone"), p.devices)
        assertEquals(wall, p.wallMs)
        assertEquals(64.321, p.stopS!!, 1e-9)
        assertTrue(p.finished)
        assertEquals(true, p.syncOn)
        assertFalse(p.syncPending)
        assertEquals(6001, p.syncRows)
        assertEquals("synced: ring: 3 gaps left empty", p.syncNote)
        assertEquals(listOf("Yost IMUs" to true, "Ring" to false, "Phone" to null), p.verdicts)
        assertEquals("phone summary - with a dash", p.summaries.toMap()["Phone"])
        //the device sections' own lines are not taken for results
        assertEquals(3, p.verdicts.size)
    }

    @Test fun unfinishedFilesSayWhereTheyStopped() {
        val recordText = SessionText.build(facts(stopS = null), SessionText.STATUS_RECORDING, null, null, false, emptyList(), null, emptyList())
        assertTrue(recordText.contains("${SessionText.STATUS}: ${SessionText.STATUS_RECORDING}\n"))
        assertTrue(recordText.contains("raw/yost/, raw/ring/<ring>/, raw/phone/"))
        assertTrue(recordText.contains("t = 0 is the start of the recording"))
        assertTrue(recordText.contains("In synced/ (written at the end of saving), t_s counts from sample 0 instead."))
        assertFalse(recordText.contains("SYNCHRONIZED FILES"))
        assertFalse(recordText.contains("RESULT"))
        val atRecord = SessionText.parse(recordText)
        assertFalse(atRecord.finished)
        assertTrue(atRecord.verdicts.isEmpty())
        assertNull(atRecord.stopS)
        assertEquals(listOf("Yost IMUs", "Ring", "Phone"), atRecord.devices)

        val syncing = SessionText.parse(SessionText.build(facts(), SessionText.STATUS_SYNCING, null, null, true,
            emptyList(), reports, emptyList()))
        assertFalse(syncing.finished)
        assertTrue(syncing.syncPending)
        assertEquals(0, syncing.syncRows)
        assertEquals(SessionText.NOTE_INTERRUPTED, syncing.syncNote)
        assertEquals(3, syncing.verdicts.size)

        val failed = SessionText.parse(SessionText.build(facts(), null, null, "not written: too short", false,
            emptyList(), reports, emptyList()))
        assertEquals("not written: too short", failed.syncNote)
        val off = SessionText.parse(SessionText.build(facts(syncOn = false), null, null, null, false, emptyList(), reports, emptyList()))
        assertEquals("", off.syncNote)
        assertEquals(false, off.syncOn)
    }

    @Test fun windowsLineEndingsReadTheSame() {
        val t = SessionText.build(facts(), null, sync, null, false, emptyList(), reports, emptyList())
        val p = SessionText.parse(t.replace("\n", "\r\n"))
        assertEquals(6001, p.syncRows)
        assertEquals(3, p.verdicts.size)
    }

    @Test fun darkIsTheDefaultTheme() {
        assertEquals("dark", AppSettings().theme)
    }
}
