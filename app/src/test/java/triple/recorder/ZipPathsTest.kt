package triple.recorder

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean

/** Where each file of a session lands in its ZIP, and which names a share link may carry. */
class ZipPathsTest {
    private val s = "2026-11-27_16-05-12_bridge1_run03"
    private val f = "Quadruple_Recorder"

    @Test fun keepsTheSessionFolders() {
        assertEquals("$s/session.txt", ZipPaths.entryName("Documents/$f/$s/", "session.txt", f, s))
        assertEquals("$s/raw/yost/YL-TSS-0716.csv", ZipPaths.entryName("Documents/$f/$s/raw/yost/", "YL-TSS-0716.csv", f, s))
        assertEquals("$s/raw/markers.csv", ZipPaths.entryName("Documents/$f/$s/raw", "markers.csv", f, s))
        assertEquals("$s/synced/phone_accel.csv", ZipPaths.entryName("Documents/$f/$s/synced/", "phone_accel.csv", f, s))
    }

    @Test fun toleratesSlashesCaseAndNestedFolders() {
        assertEquals("$s/raw/ring/accel.csv", ZipPaths.entryName("/documents/$f/$s/raw/ring", "accel.csv", f, s))
        assertEquals("$s/raw/ring/accel.csv", ZipPaths.entryName("Documents\\$f\\$s\\raw\\ring\\", "accel.csv", f, s))
        assertEquals("$s/raw/phone/gyro.csv", ZipPaths.entryName("Documents/field/2026/$s/raw/phone/", "gyro.csv", "field/2026", s))
        assertEquals("$s/raw/phone/gyro.csv", ZipPaths.entryName("Documents/$f/$s/raw/phone/", "gyro.csv", "/$f/", s))
    }

    @Test fun aFileOutsideTheFolderKeepsWhatIsUnderTheSession() {
        //the folder setting was changed after the recording: still found by the session name
        assertEquals("$s/raw/yost/a.csv", ZipPaths.entryName("Documents/Old_Name/$s/raw/yost/", "a.csv", f, s))
        //nothing to go by: the top of the ZIP
        assertEquals("$s/a.csv", ZipPaths.entryName("Download/", "a.csv", f, s))
        assertEquals("$s/a.csv", ZipPaths.entryName(null, "a.csv", f, s))
    }

    @Test fun nothingLeavesTheSessionFolder() {
        assertEquals("$s/raw/x.csv", ZipPaths.entryName("Documents/$f/$s/raw/../", "x.csv", f, s))
        assertEquals("$s/raw/._evil.csv", ZipPaths.entryName("Documents/$f/$s/raw/./", "../evil.csv".replace("../", "._"), f, s))
        assertEquals("$s/.._.._x", ZipPaths.entryName("Documents/$f/$s", "../../x", f, s))
        assertEquals("$s/file", ZipPaths.entryName("Documents/$f/$s", "", f, s))
        assertEquals("$s/file", ZipPaths.entryName("Documents/$f/$s", null, f, s))
        assertEquals("$s/a_b.csv", ZipPaths.entryName("Documents/$f/$s", "a:b.csv", f, s))
    }

    /** Where MediaStore lists every file of a real session (relative path, name), under [base]. */
    private fun session(base: String): List<Pair<String, String>> {
        val files = ArrayList<Pair<String, String>>()
        files.add("$base/" to "session.txt")
        files.add("$base/" to "log.txt")
        files.add("$base/raw/" to "markers.csv")
        for (n in listOf("0711", "0712", "0716")) files.add("$base/raw/yost/" to "YL-TSS-$n.csv")
        files.add("$base/raw/yost/" to "info.txt")
        files.add("$base/raw/ring/COLMI_Ring_2_5103/" to "accel.csv")
        files.add("$base/raw/ring/COLMI_Ring_2_5103/" to "info.txt")
        for (n in listOf("accel.csv", "gyro.csv", "orientation.csv", "info.txt")) files.add("$base/raw/phone/" to n)
        for (n in listOf("yost_YL-TSS-0711.csv", "ring.csv", "phone_accel.csv", "all_accel.csv", "all_data.csv", "markers.csv", "info.txt"))
            files.add("$base/synced/" to n)
        return files
    }

    private fun entries(files: List<Pair<String, String>>): List<String> {
        val root = ZipPaths.sessionRoot(files.map { it.first }, f, s)
        return ZipPaths.unique(files.map { ZipPaths.entryUnder(it.first, it.second, root, s) })
    }

    private fun expected(): List<String> = entries(session("Documents/$f/$s"))

    @Test fun aSessionKeepsItsFoldersAndNeedsNoNumbers() {
        val e = expected()
        assertTrue(e.contains("$s/session.txt"))
        assertTrue(e.contains("$s/raw/markers.csv"))
        assertTrue(e.contains("$s/synced/markers.csv"))
        assertTrue(e.contains("$s/raw/ring/COLMI_Ring_2_5103/accel.csv"))
        assertTrue(e.contains("$s/raw/phone/accel.csv"))
        assertTrue(e.contains("$s/synced/info.txt"))
        assertTrue(e.none { it.contains(" (2)") })
        assertEquals("Documents/$f/$s", ZipPaths.sessionRoot(session("Documents/$f/$s").map { it.first }, f, s))
    }

    @Test fun aRenamedSessionFolderKeepsItsStructure() {
        //renamed in My Files: MediaStore now lists every file under the new name
        assertEquals("Documents/$f/${s}_bridgeA", ZipPaths.sessionRoot(session("Documents/$f/${s}_bridgeA").map { it.first }, f, s))
        assertEquals(expected(), entries(session("Documents/$f/${s}_bridgeA")))
        //moved somewhere else entirely
        assertEquals(expected(), entries(session("Download/old tests/bridge A")))
        //the folder setting changed since the recording, and the session renamed too
        assertEquals(expected(), entries(session("Documents/Old_Name/x")))
    }

    @Test fun aSessionWithoutItsTopFilesStillFindsItsFolder() {
        //only files below raw/ and synced/ left: the folder above them is the session
        val part = session("Documents/$f/renamed").filter { it.first.contains("/raw/") || it.first.contains("/synced/") }
        assertEquals("Documents/$f/renamed", ZipPaths.sessionRoot(part.map { it.first }, f, s))
        assertTrue(entries(part).contains("$s/raw/yost/YL-TSS-0711.csv"))
        assertTrue(entries(part).contains("$s/synced/ring.csv"))
        //only the Yost folder
        assertEquals("$s/raw/yost/a.csv", ZipPaths.entryUnder("Documents/$f/renamed/raw/yost", "a.csv",
            ZipPaths.sessionRoot(listOf("Documents/$f/renamed/raw/yost/"), f, s), s))
    }

    @Test fun aFileMovedAwayOnItsOwnDoesNotMoveTheRoot() {
        val files = session("Documents/$f/renamed") + ("Download/" to "stray.csv") + ("Documents/elsewhere/raw/" to "x.csv")
        assertEquals("Documents/$f/renamed", ZipPaths.sessionRoot(files.map { it.first }, f, s))
        val e = entries(files)
        assertTrue(e.contains("$s/raw/phone/gyro.csv"))
        //the strays: at the top, or from their raw/ folder on
        assertTrue(e.contains("$s/stray.csv"))
        assertTrue(e.contains("$s/raw/x.csv"))
    }

    @Test fun nothingKnownGivesTheTop() {
        assertEquals("", ZipPaths.sessionRoot(listOf(null, "", "/"), f, s))
        assertEquals("$s/a.csv", ZipPaths.entryUnder(null, "a.csv", "", s))
        assertEquals("$s/raw/a.csv", ZipPaths.entryUnder("x/raw", "a.csv", "", s))
        //the session's own name in the path wins over its raw/ folder
        assertEquals("$s/raw/yost/a.csv", ZipPaths.entryUnder("y/$s/raw/yost", "a.csv", "elsewhere", s))
    }

    @Test fun aCancelStopsTheCopyMidFile() {
        val cancelled = AtomicBoolean(false)
        val data = ByteArray(1 shl 20) { it.toByte() }
        //the user taps Cancel while the second piece is read
        val input = object : ByteArrayInputStream(data) {
            var reads = 0
            override fun read(b: ByteArray, off: Int, len: Int): Int { if (++reads == 2) cancelled.set(true); return super.read(b, off, len) }
        }
        val out = ByteArrayOutputStream()
        try {
            SessionZip.copy(input, out, cancelled, 4096)
            fail("the copy went on after Cancel")
        } catch (_: SessionZip.Cancelled) {}
        assertTrue(out.size() < data.size)
        //not cancelled: everything, byte for byte
        val all = ByteArrayOutputStream()
        assertEquals(data.size.toLong(), SessionZip.copy(ByteArrayInputStream(data), all, AtomicBoolean(false), 4096))
        assertArrayEquals(data, all.toByteArray())
    }

    @Test fun aCancelAlwaysWinsOverAFinishedZip() {
        //Cancel tapped while the last file was packed or the ZIP was closed: the share sheet must not open
        assertEquals(ZipHandOver.Action.CANCELLED, ZipHandOver.decide(finished = true, cancelled = true, hasFile = true, ageMs = 0))
        assertEquals(ZipHandOver.Action.CANCELLED, ZipHandOver.decide(true, true, false, 0))
        assertEquals(ZipHandOver.Action.SEND, ZipHandOver.decide(true, false, true, 0))
        assertEquals(ZipHandOver.Action.FAILED, ZipHandOver.decide(true, false, false, 0))
        assertEquals(ZipHandOver.Action.WAIT, ZipHandOver.decide(false, false, false, 0))
        //finished while the screen was being rebuilt: still handed over to the new screen
        assertEquals(ZipHandOver.Action.SEND, ZipHandOver.decide(true, false, true, 30_000))
        //but not pushed at the user long after
        assertEquals(ZipHandOver.Action.STALE, ZipHandOver.decide(true, false, true, ZipHandOver.STALE_MS + 1))
    }

    @Test fun duplicateNamesGetANumber() {
        //a name that differs only in case would overwrite the other when unzipped on Windows: numbered too
        assertEquals(listOf("a/x.csv", "a/x (2).csv", "a/X (3).csv", "a/y"),
            ZipPaths.unique(listOf("a/x.csv", "a/x.csv", "a/X.csv", "a/y")))
        assertEquals(listOf("a/y", "a/y (2)"), ZipPaths.unique(listOf("a/y", "a/y")))
        assertEquals(listOf("a.b/c", "a.b/c (2)"), ZipPaths.unique(listOf("a.b/c", "a.b/c")))
        assertEquals(listOf("a/x.csv", "a/x (2).csv", "a/x (2) (2).csv"), ZipPaths.unique(listOf("a/x.csv", "a/x.csv", "a/x (2).csv")))
    }

    @Test fun zipName() {
        assertEquals("$s.zip", ZipPaths.zipName(s))
        assertEquals("session.zip", ZipPaths.zipName(".."))
        assertEquals("a_b.zip", ZipPaths.zipName("a/b"))
    }

    @Test fun shareLinksNameOnePlainFile() {
        assertEquals("$s.zip", ShareNames.safe("$s.zip"))
        assertNull(ShareNames.safe(null))
        assertNull(ShareNames.safe(""))
        assertNull(ShareNames.safe("../x.zip"))
        assertNull(ShareNames.safe("a/b.zip"))
        assertNull(ShareNames.safe("a\\b.zip"))
        assertNull(ShareNames.safe(".hidden"))
        assertNull(ShareNames.safe("a..zip"))
        assertNull(ShareNames.safe("a\u0000.zip"))
        assertNull(ShareNames.safe("x".repeat(201)))
    }
}
