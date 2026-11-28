package triple.recorder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** What README.md says about the app that the code can check. */
class ReadmeTest {
    /** The repository root (tests run in app/, or in the root). */
    private fun root(): File {
        var d: File? = File("").absoluteFile
        while (d != null && !File(d, "README.md").isFile) d = d.parentFile
        return d ?: throw AssertionError("README.md not found above ${File("").absolutePath}")
    }

    @Test fun theUnitTestCountIsTheRealOne() {
        val r = root()
        val readme = File(r, "README.md").readText()
        val said = Regex("runs the\\s+(\\d+)\\s+unit tests").find(readme)?.groupValues?.get(1)?.toInt()
            ?: throw AssertionError("README.md no longer says how many unit tests CI runs")
        val tests = File(r, "app/src/test").walkTopDown().filter { it.isFile && it.name.endsWith(".kt") }
        val annotation = Regex("(?m)^\\s*@" + "Test\\b")
        val count = tests.sumOf { f -> annotation.findAll(f.readText()).count() }
        assertEquals("README.md says CI runs $said unit tests; there are $count (change the number in README.md)", count, said)
    }

    @Test fun timeZeroIsTheStartOfTheRecording() {
        val readme = File(root(), "README.md").readText().replace(Regex("\\s+"), " ")
        assertFalse(readme.contains("Every file's `t_s` column counts seconds from the moment Record was pressed"))
        assertTrue(readme.contains("counting seconds from the start of the recording"))
        assertTrue(readme.contains("after the countdown when one is set"))
    }
}
