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
        assertEquals("res/raw/contributors.md differs from CONTRIBUTORS.md",
            text(File(r, "CONTRIBUTORS.md")), text(File(app(r), "src/main/res/raw/contributors.md")))
    }

    @Test fun theContributorsAreListedAndNamedInTheLicense() {
        val r = root()
        val contributors = text(File(r, "CONTRIBUTORS.md"))
        assertTrue(contributors.contains("developed by Jovdat Babazade (https://github.com/covdetbaba) and Furkan Luleci\n(https://github.com/furkan-luleci), its owners."))
        val license = text(File(r, "LICENSE"))
        assertTrue(license.contains("Contributions are copyright their contributors, listed in CONTRIBUTORS.md."))
        assertTrue(license.contains("7. Contributions"))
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
        assertTrue(license.startsWith("Copyright (c) 2026 Jovdat Babazade and Furkan Luleci. All rights reserved."))
        assertTrue(license.contains("Jovdat Babazade and Furkan Luleci (together, the \"Owners\")"))
        //list items stay on their own lines; wrapped lines are joined
        assertTrue(license.contains("\n  a. use, install or run the Software or any build of it;\n  b. "))
        assertTrue(license.contains("Public repository: reading only"))
        assertTrue(license.contains("except as Section 2 allows"))
        assertTrue(license.contains("Wesley Ellis") && license.contains("Devan Metz") && license.contains("Edge Impulse Inc."))
        assertTrue(license.contains("by Yost Labs Inc.") && license.contains("by atc1441"))
        assertTrue(license.contains("JetBrains Java Annotations 13.0"))
        assertTrue(license.contains("Section 3e does not limit this."))
        val sources = Notices.sources(File(r, "THIRD_PARTY_NOTICES.md").readText())
        assertTrue(sources.size >= 5)
        assertTrue(sources.any { it.name.contains("by Yost Labs Inc.") && it.license == "MIT" })
        assertTrue(sources.any { it.name.contains("by atc1441") })
        assertTrue(sources.none { it.name == "Source" || it.name.startsWith("---") })
        val plain = Notices.plain(File(r, "THIRD_PARTY_NOTICES.md").readText())
        assertTrue(plain.contains("• 3-Space Suite"))
        assertTrue(plain.contains("• JetBrains Java Annotations 13.0"))
        assertTrue(plain.contains("Copyright (c) 2025 Yost Labs Inc."))
        assertFalse(plain.contains("|"))
        //each license text reads as its own paragraphs, the Apache header lines not run together
        assertTrue(plain.contains("\n\nApache License\n\nVersion 2.0, January 2004\n\nhttp://www.apache.org/licenses/\n\n"))
        assertTrue(plain.contains("\n\nCopyright (c) 2025 EdgeImpulse Inc. All rights reserved.\n\n"))
        assertTrue(plain.contains("\n\n* Redistributions of source code must retain the above copyright notice, this list of conditions and the following disclaimer.\n\n"))
    }

    @Test fun sourceTitlesDropOnlyTheLinks() {
        assertEquals("colmi_r02_client, by Wesley Ellis, Copyright (c) 2024 Wesley Ellis",
            Notices.title("colmi_r02_client (https://github.com/tahnok/colmi_r02_client), by Wesley Ellis, Copyright (c) 2024 Wesley Ellis"))
        assertEquals("A and B, by C (2024)", Notices.title("A (https://x.org/a) and B (http://y.org/b-c), by C (2024)"))
        assertEquals("Kotlin (JetBrains)", Notices.title("Kotlin (JetBrains)"))
        //the real table: every heading names its author and shows no link
        val sources = Notices.sources(File(root(), "THIRD_PARTY_NOTICES.md").readText())
        assertTrue(sources.isNotEmpty())
        for (s in sources) {
            assertTrue("no author in \"${s.title}\"", s.title.contains("by "))
            assertFalse("a link left in \"${s.title}\"", s.title.contains("http"))
        }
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
