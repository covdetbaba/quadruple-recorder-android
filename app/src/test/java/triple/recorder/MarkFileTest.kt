package triple.recorder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** raw/markers.csv: each mark on disk the moment it is made, and exactly once after the end of saving. */
class MarkFileTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun file() = File(tmp.root, "session/" + MarkFile.PATH)

    @Test fun eachMarkIsOnDiskAtOnceWithOneHeader() {
        val f = file()
        assertFalse(f.exists())
        MarkFile.append(f, 1, "tap", 1.5)
        //what a recording the app does not live to save keeps
        assertEquals("mark,label,t_s\n1,tap,1.500000\n", f.readText())
        MarkFile.append(f, 2, "walk start", 12.25)
        MarkFile.append(f, 3, "tap", 13.000001)
        assertEquals("mark,label,t_s\n1,tap,1.500000\n2,walk start,12.250000\n3,tap,13.000001\n", f.readText())
        assertEquals(3, History.Leftover.countMarks(f))
    }

    @Test fun theEndOfSavingNeverDuplicatesThem() {
        val f = file()
        val marks = listOf(1.5 to "tap", 12.25 to "walk start")
        for ((i, m) in marks.withIndex()) MarkFile.append(f, i + 1, m.second, m.first)
        val before = f.readText()
        MarkFile.settle(f, marks)
        MarkFile.settle(f, marks)
        assertEquals(before, f.readText())
        assertEquals(MarkFile.text(marks), f.readText())
        assertEquals(2, f.readLines().count { it.isNotEmpty() } - 1)
        assertFalse(File(f.parentFile, "markers.csv.tmp").exists())
    }

    @Test fun aMarkThatMissedTheFileIsWrittenAtTheEnd() {
        val f = file()
        MarkFile.append(f, 1, "tap", 1.5)
        //mark 2 could not be appended (storage busy): saving writes the file whole, once each
        val marks = listOf(1.5 to "tap", 2.5 to "tap")
        MarkFile.settle(f, marks)
        assertEquals("mark,label,t_s\n1,tap,1.500000\n2,tap,2.500000\n", f.readText())
        //no file at all (every append failed)
        val g = File(tmp.root, "other/" + MarkFile.PATH)
        MarkFile.settle(g, marks)
        assertEquals(f.readText(), g.readText())
    }

    @Test fun labelsStayOneCsvField() {
        assertEquals("a b", MarkFile.clean("a,b"))
        assertEquals("x y", MarkFile.clean("x\r\ny"))
        assertEquals("q", MarkFile.clean("\"q\""))
        assertEquals("mark", MarkFile.clean(" , "))
        assertEquals("1,tap at L4,0.010000\n", MarkFile.line(1, "tap at L4", 0.01))
        val line = MarkFile.line(7, "hit,\"pier\"\n2", -0.5)
        assertEquals(3, line.trimEnd().split(',').size)
        assertTrue(line.endsWith(",-0.500000\n"))
    }
}
