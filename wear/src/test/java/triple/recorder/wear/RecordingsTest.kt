package triple.recorder.wear

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import triple.recorder.link.FetchHeader
import triple.recorder.link.readFetch
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files

class RecordingsTest {

    private fun tempDir(): File = Files.createTempDirectory("recordings").toFile()

    /** What the phone's readFetch makes of the watch's answer. */
    private fun fetch(file: File, open: Boolean, dest: File) = ByteArrayOutputStream().let { out ->
        Recordings.answerFetch(out, file, open)
        readFetch(ByteArrayInputStream(out.toByteArray()), dest)
    }

    @Test
    fun aFileStillBeingWrittenIsAnErrorSoThePhoneTriesAgain() {
        val dir = tempDir()
        try {
            val f = Recordings.file(dir, "2026-12-03_10-00-00_run01")
            f.writeBytes(ByteArray(1000) { it.toByte() })
            val dest = File(dir, "dest.trw")
            val r = fetch(f, open = true, dest = dest)
            //not NO_SUCH: the phone takes that as final and reports that the watch has no recording
            assertEquals(FetchHeader.ERROR, r.result)
            assertFalse(r.ok)
            assertFalse(dest.exists())
            assertTrue(f.isFile)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun aClosedFileGoesOutWholeAndAMissingOneIsNoSuch() {
        val dir = tempDir()
        try {
            val f = Recordings.file(dir, "s1")
            val bytes = ByteArray(70_000) { (it * 7).toByte() }
            f.writeBytes(bytes)
            val dest = File(dir, "dest.trw")
            val r = fetch(f, open = false, dest = dest)
            assertTrue(r.ok)
            assertArrayEquals(bytes, dest.readBytes())

            val missing = fetch(Recordings.file(dir, "never"), open = false, dest = File(dir, "dest2.trw"))
            assertEquals(FetchHeader.NO_SUCH, missing.result)
            assertFalse(missing.ok)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun doneDeletesAClosedRecordingButNeverTheOpenOne() {
        val dir = tempDir()
        try {
            val a = Recordings.file(dir, "a").apply { writeText("a") }
            val b = Recordings.file(dir, "b").apply { writeText("b") }
            //the closed-app listener: no file is open
            assertTrue(Recordings.delete(dir, "a", null))
            assertFalse(a.exists())
            //the running service: the file being written stays
            assertFalse(Recordings.delete(dir, "b", b))
            assertTrue(b.exists())
            //a DONE for a recording that is gone already changes nothing
            assertFalse(Recordings.delete(dir, "a", null))
        } finally {
            dir.deleteRecursively()
        }
    }
}
