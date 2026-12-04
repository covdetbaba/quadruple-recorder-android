package triple.recorder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Mark labels, the touch lock's rules and the words on the Recordings screen. */
class UiLogicTest {
    @Test fun markLabelsAreOneSafeLine() {
        assertEquals("mark", MarkLabels.clean(null))
        assertEquals("mark", MarkLabels.clean("  \n "))
        assertEquals("tap at L 4", MarkLabels.clean("tap at L,4"))
        assertEquals("walk start pier 2", MarkLabels.clean("walk start\npier 2"))
        assertEquals("a b", MarkLabels.clean("a;\"b\""))
        assertEquals(32, MarkLabels.clean("x".repeat(80)).length)
        assertTrue(MarkLabels.PRESETS.all { MarkLabels.clean(it) == it })
        assertEquals("tap (hammer tap)", MarkLabels.describe("tap"))
        assertEquals("walk end", MarkLabels.describe("walk end"))
    }

    @Test fun touchLockComesOnOncePerRecording() {
        assertTrue(TouchLockRule.autoLock(true, true, "s1", ""))
        //unlocked by hand during s1: not locked again by the next screen update
        assertFalse(TouchLockRule.autoLock(true, true, "s1", "s1"))
        assertTrue(TouchLockRule.autoLock(true, true, "s2", "s1"))
        assertFalse(TouchLockRule.autoLock(false, true, "s2", ""))
        assertFalse(TouchLockRule.autoLock(true, false, "s2", ""))
        assertFalse(TouchLockRule.autoLock(true, true, null, ""))
        assertTrue(TouchLockRule.stays(true, true))
        assertFalse(TouchLockRule.stays(true, false))
        assertFalse(TouchLockRule.stays(false, true))
    }

    @Test fun durations() {
        assertEquals("0:00", Fmt.duration(0.0))
        assertEquals("0:00", Fmt.duration(-3.0))
        assertEquals("0:00", Fmt.duration(Double.NaN))
        assertEquals("0:45", Fmt.duration(45.9))
        assertEquals("12:03", Fmt.duration(723.0))
        assertEquals("1:02:03", Fmt.duration(3723.0))
    }

    @Test fun numbersAndCounts() {
        assertEquals("100", Fmt.num(100.0))
        assertEquals("62.5", Fmt.num(62.5))
        assertEquals("1 mark", Fmt.count(1, "mark"))
        assertEquals("3 marks", Fmt.count(3, "mark"))
        assertEquals("0 files", Fmt.count(0, "file"))
        assertEquals("synced: 6001 rows from t = 0 · 100 Hz", Fmt.syncLine(6001, 100.0))
    }

    @Test fun overTheLockScreenFromTheCountdownUntilSaved() {
        //the countdown already counts: the screen may go off during it, and the recording then starts behind the lock screen
        assertTrue(LockScreenRule.over(enabled = true, idle = true, counting = true))
        //starting, recording and saving
        assertTrue(LockScreenRule.over(enabled = true, idle = false, counting = false))
        //between recordings the lock screen stays
        assertFalse(LockScreenRule.over(enabled = true, idle = true, counting = false))
        //switched off in Settings: never
        assertFalse(LockScreenRule.over(enabled = false, idle = false, counting = false))
        assertFalse(LockScreenRule.over(enabled = false, idle = true, counting = true))
    }

    @Test fun theCardSaysWhatHappenedToTheSynchronizedFiles() {
        assertEquals("synced: 6001 rows from t = 0 · 100 Hz", Fmt.syncCard(6001, 100.0, 0, null))
        assertEquals("synced: 6001 rows from t = 0 · 100 Hz · 1 problem", Fmt.syncCard(6001, 100.0, 1, null))
        assertEquals("synced: 6001 rows from t = 0 · 100 Hz · 3 problems", Fmt.syncCard(6001, 100.0, 3, null))
        assertEquals("synced files: not written: the devices recorded together for too short a time",
            Fmt.syncCard(null, 0.0, 0, "not written: the devices recorded together for too short a time"))
        //written, or switched off: nothing about a note
        assertNull(Fmt.syncCard(null, 0.0, 0, null))
        assertNull(Fmt.syncCard(null, 0.0, 0, "  "))
        assertEquals("synced: 10 rows from t = 0 · 50 Hz", Fmt.syncCard(10, 50.0, 0, "ignored when written"))
    }

    @Test fun theDetailsSayWhyNothingWasWritten() {
        assertEquals("Not written: the devices recorded together for too short a time.",
            Fmt.syncNotWritten("not written: the devices recorded together for too short a time"))
        assertEquals("Not written: out of memory.", Fmt.syncNotWritten("out of memory."))
        assertEquals("Not written: no source.", Fmt.syncNotWritten("synced files: not written: no source"))
        assertEquals("Not written.", Fmt.syncNotWritten(null))
        assertEquals("Not written.", Fmt.syncNotWritten("not written"))
    }

    @Test fun theRecordingsScreenShowsTheSyncNote() {
        assertEquals("", Fmt.syncNote(null))
        assertEquals("", Fmt.syncNote("  "))
        assertEquals("synced files: not written: too short", Fmt.syncNote("not written: too short"))
        assertEquals("synced: yost_YL-TSS-0715 ended 240.1 s early; ring: NaN after sample 6012",
            Fmt.syncNote(" synced: yost_YL-TSS-0715 ended 240.1 s early; ring: NaN after sample 6012 "))
    }

    @Test fun theCardLineHoldsSyncAndMarks() {
        val written = CardFacts("s1", 3, 6001, 100.0, emptyList(), null)
        assertEquals("synced: 6001 rows from t = 0 · 100 Hz · 3 marks", written.filesLine())
        assertFalse(written.syncWarn)
        val problems = CardFacts("s1", 0, 6001, 100.0, listOf("yost_YL-TSS-0715 ended 240.1 s early: NaN after sample 6012"), null)
        assertEquals("synced: 6001 rows from t = 0 · 100 Hz · 1 problem", problems.filesLine())
        assertTrue(problems.syncWarn)
        val failed = CardFacts("s1", 1, null, 0.0, emptyList(), "not written: too short")
        assertEquals("synced files: not written: too short · 1 mark", failed.filesLine())
        assertTrue(failed.syncWarn)
        val off = CardFacts("s1", 0, null, 0.0, emptyList(), null)
        assertNull(off.filesLine())
        assertFalse(off.syncWarn)
        assertEquals("2 marks", CardFacts("s1", 2, null, 0.0, emptyList(), null).filesLine())
    }

    @Test fun aFailedStartKeepsTheCardOfTheRecordingBefore() {
        //saved: s1 with 3 marks and synced files; the facts are taken then (or at the latest before the next Record)
        assertTrue(CardFacts.needCapture(idle = true, session = "s1", kept = null))
        val kept = CardFacts("s1", 3, 6001, 100.0, emptyList(), null)
        //Record pressed, the Hub clears its marks, a sensor does not answer: back to idle, still s1
        assertFalse(CardFacts.needCapture(idle = true, session = "s1", kept = kept))
        val live = CardFacts("s1", 0, null, 0.0, emptyList(), null)
        val shown = CardFacts.pick("s1", kept) { live }
        assertEquals(3, shown.marks)
        assertEquals(6001, shown.syncRows)
        //the next recording s2 is saved: its own facts
        assertTrue(CardFacts.needCapture(idle = true, session = "s2", kept = kept))
        val s2 = CardFacts("s2", 0, 100, 100.0, emptyList(), null)
        assertEquals(100, CardFacts.pick("s2", kept) { s2 }.syncRows)
        //never while recording or saving, never without a recording
        assertFalse(CardFacts.needCapture(idle = false, session = "s2", kept = kept))
        assertFalse(CardFacts.needCapture(idle = true, session = "", kept = null))
    }

    @Test fun sessionTitles() {
        assertEquals("bridge1_walk_run03" to "2026-11-27 16:05:12", Fmt.sessionTitle("2026-11-27_16-05-12_bridge1_walk_run03"))
        assertEquals("2026-11-27 16:05:12" to "2026-11-27 16:05:12", Fmt.sessionTitle("2026-11-27_16-05-12"))
        assertEquals("recovered" to "2026-11-27 16:05:12", Fmt.sessionTitle("2026-11-27_16-05-12_recovered"))
        val other = Fmt.sessionTitle("my_folder")
        assertEquals("my_folder", other.first)
        assertNull(other.second)
    }

    //------------------------------------------------------------------ the Galaxy Watch on the screens
    @Test fun anEmptyWatchCardNeverAsksForTheScanOrItsPermission() {
        //the watch is found through Google Play services and the watch app, not by the app's own scan
        for (granted in listOf(true, false)) for (scanning in listOf(true, false)) {
            val (text, tap) = EmptyPanel.of(Kind.WATCH, btGranted = granted, btOn = true, scanning = scanning)
            assertEquals(WatchHelp.NONE_FOUND, text)
            assertEquals(EmptyPanel.Tap.WATCH_TAB, tap)
            assertFalse(text.contains("Scan") || text.contains("searching") || text.contains("permission"))
            //no watch is listed only when none is connected: a connected watch gets a chip, with the app open or not
            assertTrue(text.contains("no watch connected") && text.contains("Galaxy Wearable"))
            assertFalse(text.contains("Quadruple Recorder"))
        }
        //its link still needs Bluetooth on
        assertEquals(EmptyPanel.Tap.BLUETOOTH_ON, EmptyPanel.of(Kind.WATCH, btGranted = false, btOn = false, scanning = false).second)
    }

    @Test fun theOtherEmptyCardsAreAsBefore() {
        for (k in listOf(Kind.YOST, Kind.RING)) {
            assertEquals("Bluetooth permission is off · tap to allow" to EmptyPanel.Tap.PERMISSION, EmptyPanel.of(k, false, true, false))
            assertEquals("Bluetooth is off · tap to switch it on" to EmptyPanel.Tap.BLUETOOTH_ON, EmptyPanel.of(k, true, false, false))
            assertEquals("searching…" to EmptyPanel.Tap.NONE, EmptyPanel.of(k, true, true, true))
            assertEquals("none found · Scan" to EmptyPanel.Tap.SCAN, EmptyPanel.of(k, true, true, false))
        }
        //the phone needs neither Bluetooth nor its permission
        assertEquals("phone sensors not listed yet" to EmptyPanel.Tap.NONE, EmptyPanel.of(Kind.PHONE, false, false, true))
    }

    @Test fun everyKindHasItsSettingsTab() {
        assertEquals(5, SettingsTabs.NAMES.size)
        assertEquals("General", SettingsTabs.NAMES[SettingsTabs.GENERAL])
        assertEquals("Watch", SettingsTabs.NAMES[SettingsTabs.WATCH])
        //the tab of each kind carries the first word of the kind's name, and no two kinds share a tab
        for (k in Kind.values()) assertEquals(k.label.substringBefore(' '), SettingsTabs.NAMES[SettingsTabs.of(k)])
        assertEquals(Kind.values().size, Kind.values().map { SettingsTabs.of(it) }.toSet().size)
        //-1 (the gear) and a number from an older version open the tab shown last
        assertEquals(2, SettingsTabs.pick(-1, 2))
        assertEquals(SettingsTabs.WATCH, SettingsTabs.pick(SettingsTabs.WATCH, 0))
        assertEquals(1, SettingsTabs.pick(9, 1))
        assertEquals(SettingsTabs.WATCH, SettingsTabs.pick(-1, 9))
    }

    @Test fun aRebuiltSettingsScreenKeepsTheTabItShowed() {
        //opened from the watch card on the Watch tab, the user went to General and changed the theme: the rebuild
        //reads the same intent (Watch) but must stay on General
        assertEquals(SettingsTabs.GENERAL, SettingsTabs.first(SettingsTabs.GENERAL, SettingsTabs.WATCH, SettingsTabs.GENERAL))
        assertEquals(SettingsTabs.PHONE, SettingsTabs.first(SettingsTabs.PHONE, SettingsTabs.WATCH, 0))
        //a fresh open (no saved state) follows the intent, then the tab shown last
        assertEquals(SettingsTabs.WATCH, SettingsTabs.first(null, SettingsTabs.WATCH, SettingsTabs.GENERAL))
        assertEquals(SettingsTabs.RING, SettingsTabs.first(null, -1, SettingsTabs.RING))
        //a saved number that is no tab is not used
        assertEquals(SettingsTabs.WATCH, SettingsTabs.first(7, SettingsTabs.WATCH, 0))
        assertEquals(SettingsTabs.YOST, SettingsTabs.first(-1, -1, SettingsTabs.YOST))
    }

    @Test fun theWatchChipDropsItsModelCode() {
        assertEquals("Galaxy Watch7", shortName(Kind.WATCH, "Galaxy Watch7 (TG5L)"))
        assertEquals("Galaxy Watch7", shortName(Kind.WATCH, "Galaxy Watch7"))
        assertEquals("(TG5L)", shortName(Kind.WATCH, "(TG5L)"))
        assertEquals("A very long wat…", shortName(Kind.WATCH, "A very long watch name (X1)"))
        //the other kinds are as before
        assertEquals("0716", shortName(Kind.YOST, "YL-TSS-0716"))
        assertEquals("Galaxy A26", shortName(Kind.PHONE, "Galaxy A26"))
        assertEquals("COLMI Ring 2 (R…", shortName(Kind.RING, "COLMI Ring 2 (RT12)"))
    }

    @Test fun theWatchTextsKeepThePlainStyle() {
        val texts = listOf(WatchHelp.NONE_FOUND, WatchHelp.START_LINE, WatchHelp.NO_SCAN, WatchHelp.TOGGLE, WatchHelp.RATE,
            WatchHelp.CHART, WatchHelp.NOTHING_TO_RECORD, WatchHelp.BLUETOOTH_BY_HAND, WatchHelp.SETTINGS_BANNER,
            WatchHelp.KEPT, WatchHelp.KEPT_ROW, WatchHelp.KEPT_NOT_NOW, WatchHelp.KEPT_BUSY,
            WatchHelp.keptCount(0), WatchHelp.keptCount(1), WatchHelp.keptCount(3)) + WatchHelp.SETTINGS
        val contraction = Regex("(?i)\\b(\\w+n't|it's|you're|you'll|let's|we're|that's|there's)\\b")
        for (t in texts) {
            for (bad in listOf(";", "—", "–", "!", "...")) assertFalse("\"$bad\" in: $t", t.contains(bad))
            assertFalse("contraction in: $t", contraction.containsMatchIn(t))
        }
        //what the Watch tab tells about the files
        val settings = WatchHelp.SETTINGS.joinToString(" ")
        for (w in listOf("raw/watch/accel.csv", "gyro.csv", "orientation.csv", "synced/all_accel.csv", "synced/all_data.csv",
                "Quadruple Recorder", "After Stop", "Bluetooth"))
            assertTrue("the Watch tab does not say $w", settings.contains(w))
    }

    @Test fun theWatchHintsPointWhereTheyHelp() {
        //Record with nothing taking part: opening the watch app cannot help (a closed app still takes part)
        assertFalse(WatchHelp.NOTHING_TO_RECORD.contains("open", ignoreCase = true))
        assertTrue(WatchHelp.NOTHING_TO_RECORD.startsWith("No device to record."))
        assertTrue(WatchHelp.NOTHING_TO_RECORD.contains("watch card"))
        //the watch card's Bluetooth hint: the watch needs no Scan and no permission
        assertFalse(WatchHelp.BLUETOOTH_BY_HAND.contains("then Scan"))
        assertFalse(WatchHelp.BLUETOOTH_BY_HAND.contains("permission"))
        assertTrue(WatchHelp.BLUETOOTH_BY_HAND.contains("quick settings"))
        //the watch chart keeps its stream during a recording, and Settings says so
        assertTrue(WatchHelp.CHART.contains("During a recording the watch chart keeps the stream chosen at Record."))
        assertTrue(WatchHelp.SETTINGS_BANNER.contains("except Watch > Chart shows"))
    }

    @Test fun theKeptRecordingsCount() {
        assertEquals("No recording is known to be kept on the watch.", WatchHelp.keptCount(0))
        assertEquals("No recording is known to be kept on the watch.", WatchHelp.keptCount(-1))
        assertEquals("1 recording is kept on the watch.", WatchHelp.keptCount(1))
        assertEquals("20 recordings are kept on the watch.", WatchHelp.keptCount(20))
        assertEquals("Fetch recordings kept on the watch", WatchHelp.KEPT_ROW)
    }
}
