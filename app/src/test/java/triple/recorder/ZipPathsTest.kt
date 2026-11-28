package triple.recorder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Where each file of a session lands in its ZIP, and which names a share link may carry. */
class ZipPathsTest {
    private val s = "2026-11-27_16-05-12_bridge1_run03"
    private val f = "Triple_Recorder"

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
