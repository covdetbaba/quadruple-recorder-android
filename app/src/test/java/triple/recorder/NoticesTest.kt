package triple.recorder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The license and notices the About screen shows: the same text as the repository's files, readable on a phone. */
class NoticesTest {
    /** The repository root (tests run in app/, or in the root). */
    private fun root(): File {
        var d: File? = File("").absoluteFile
        while (d != null && !File(d, "LICENSE").isFile) d = d.parentFile
        return d ?: throw AssertionError("LICENSE not found above ${File("").absolutePath}")
    }

    private fun app(r: File) = if (File(r, "app/src").isDirectory) File(r, "app") else r

    /** A file's text with its line endings made LF (a Windows checkout may turn either copy into CRLF). */
    private fun text(f: File): String = f.readText().replace("\r\n", "\n")

    @Test fun theAppShowsTheRepositoryTexts() {
        val r = root()
        //res/raw holds copies: change LICENSE or THIRD_PARTY_NOTICES.md, copy it again
        assertEquals("res/raw/license.txt differs from LICENSE",
            text(File(r, "LICENSE")), text(File(app(r), "src/main/res/raw/license.txt")))
        assertEquals("res/raw/third_party_notices.md differs from THIRD_PARTY_NOTICES.md",
            text(File(r, "THIRD_PARTY_NOTICES.md")), text(File(app(r), "src/main/res/raw/third_party_notices.md")))
    }

    @Test fun lineEndingsDoNotCount() {
        val dir = File(System.getProperty("java.io.tmpdir"), "notices_test_" + System.nanoTime()).apply { mkdirs() }
        try {
            val lf = File(dir, "lf.txt").apply { writeText("a\nb\n\nc\n") }
            val crlf = File(dir, "crlf.txt").apply { writeText("a\r\nb\r\n\r\nc\r\n") }
            assertEquals(text(lf), text(crlf))
        } finally { dir.deleteRecursively() }
    }

    @Test fun theRealFilesRead() {
        val r = root()
        val license = Notices.unwrap(File(r, "LICENSE").readText())
        assertTrue(license.startsWith("Copyright (c) 2026 Jovdat Babazade. All rights reserved."))
        //list items stay on their own lines; wrapped lines are joined
        assertTrue(license.contains("\n  a. use, install or run the Software or any build of it;\n  b. "))
        assertTrue(license.contains("except as a person the Owner has invited"))
        val sources = Notices.sources(File(r, "THIRD_PARTY_NOTICES.md").readText())
        assertTrue(sources.size >= 4)
        assertTrue(sources.any { it.name.startsWith("Yost Labs") && it.license == "MIT" })
        assertTrue(sources.none { it.name == "Source" || it.name.startsWith("---") })
        val plain = Notices.plain(File(r, "THIRD_PARTY_NOTICES.md").readText())
        assertTrue(plain.contains("• Yost Labs"))
        assertTrue(plain.contains("Copyright (c) 2025 Yost Labs Inc."))
        assertFalse(plain.contains("|"))
    }

    @Test fun unwrapJoinsParagraphsAndKeepsItems() {
        val t = "1. Title\n\nOne line\nwraps here.\n\nNo person may:\n\n  a. first;\n  b. second,\n     goes on;\n"
        assertEquals("1. Title\n\nOne line wraps here.\n\nNo person may:\n\n  a. first;\n  b. second, goes on;", Notices.unwrap(t))
        assertEquals("", Notices.unwrap(""))
        assertEquals("a b", Notices.unwrap("a\r\nb"))
    }

    @Test fun tablesBecomeRows() {
        val md = "# Notices\n\nIntro\ntext.\n\n| Source | License | Used for |\n|---|---|---|\n| A `x` | MIT | **cmds** |\n| B | BSD | ring |\n\n## Tail\nEnd."
        val s = Notices.sources(md)
        assertEquals(2, s.size)
        assertEquals("A x", s[0].name)
        assertEquals("cmds", s[0].usedFor)
        assertEquals("BSD", s[1].license)
        assertEquals("Notices\n\nIntro text.\n\n• A x\n   License: MIT\n   Used for: cmds\n\n• B\n   License: BSD\n   Used for: ring\n\nTail\n\nEnd.",
            Notices.plain(md))
    }
}
