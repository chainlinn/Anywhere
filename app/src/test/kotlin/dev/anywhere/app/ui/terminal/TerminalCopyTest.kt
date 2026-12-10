package dev.anywhere.app.ui.terminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TerminalCopyTest {

    @Test
    fun extractsUrlsWithoutTrailingPunctuation() {
        val line = "请查看文档：https://github.com/chainlinn/Anywhere/releases/tag/v0.1.3，以及 (https://example.com/a_(b))."
        val urls = TerminalCopyExtractor.extractUrls(line)
        assertEquals(
            listOf(
                "https://github.com/chainlinn/Anywhere/releases/tag/v0.1.3",
                "https://example.com/a_(b)",
            ),
            urls,
        )
    }

    @Test
    fun cleansUnicodeBoxBordersWithoutTouchingShellPipes() {
        assertEquals("npm run build", TerminalCopyExtractor.cleanLogicalLine("│  npm run build  │"))
        assertEquals("cat a.log | grep error", TerminalCopyExtractor.cleanLogicalLine("  cat a.log | grep error  "))
    }

    @Test
    fun extractsUnixPathIgnoringUrls() {
        assertEquals(
            "/Users/santu/Projects/Dev/Anywhere",
            TerminalCopyExtractor.extractFirstPath("Opened /Users/santu/Projects/Dev/Anywhere cleanly."),
        )
        assertEquals(
            "~/.ssh/authorized_keys",
            TerminalCopyExtractor.extractFirstPath("Append key to ~/.ssh/authorized_keys"),
        )
        assertNull(TerminalCopyExtractor.extractFirstPath("Visit https://github.com/chainlinn/Anywhere now"))
    }
}
