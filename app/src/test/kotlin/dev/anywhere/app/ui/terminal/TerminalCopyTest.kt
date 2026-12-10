package dev.anywhere.app.ui.terminal

import dev.anywhere.core.vt.CellAttr
import dev.anywhere.core.vt.TerminalPalette
import dev.anywhere.core.vt.VtEmulator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets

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

    @Test
    fun editorialFormatterReflowsHangingIndentChineseBulletAndPreservesOsc8Link() {
        val vt = VtEmulator(initialCols = 80, initialRows = 12)
        val uri = "http://localhost:5173/review/parts"
        val stream = buildString {
            append("● 已加好。刷新\u001B[38;2;138;180;248m\u001B]8;;$uri\u001B\\展开对照审查页\u001B]8;;\u001B\\\u001B[0m，点\r\n")
            append("  「标记已审查」，保存成功后会自动跳到当前筛选列表里的下一件未审查零\r\n")
            append("  件。后面没有未审查的件就停在当前件；撤销或保存失败都不会跳转。\r\n")
        }
        vt.feed(stream.toByteArray(StandardCharsets.UTF_8))

        val snap = vt.extractLogicalSnapshot(centerVirtualRow = 0, centerCol = 14)
        val doc = TerminalEditorialFormatter.format(snap)

        assertEquals(1, doc.blocks.size)
        val prose = doc.blocks[0] as EditorialBlock.Prose
        assertTrue(prose.isBullet)
        assertEquals(
            "● 已加好。刷新展开对照审查页，点「标记已审查」，保存成功后会自动跳到当前筛选列表里的下一件未审查零件。后面没有未审查的件就停在当前件；撤销或保存失败都不会跳转。",
            prose.text,
        )
        val linkRun = prose.runs.firstOrNull { it.hyperlinkUri == uri }
        assertTrue("Expected preserved OSC 8 run after reflow", linkRun != null)
        assertEquals("展开对照审查页", prose.text.substring(linkRun!!.startChar, linkRun.endChar))

        assertEquals(1, doc.detectedLinks.size)
        assertEquals(uri, doc.detectedLinks[0].url)
        assertEquals("展开对照审查页", doc.detectedLinks[0].label)
        assertTrue(doc.detectedLinks[0].isOsc8)
    }

    @Test
    fun editorialFormatterGroupsCodeCardsDividersPromptsAndDiffs() {
        val vt = VtEmulator(initialCols = 80, initialRows = 20)
        val stream = buildString {
            append("❯ ./gradlew test\r\n")
            append("──────────────────────────\r\n")
            append("\u001B[1m测试摘要\u001B[0m\r\n")
            append("```kotlin\r\n")
            append("    val ok = true\r\n")
            append("    println(ok)\r\n")
            append("```\r\n")
            append("@@ -1,2 +1,2 @@\r\n")
            append("-val old = 1\r\n")
            append("+val fresh = 2\r\n")
        }
        vt.feed(stream.toByteArray(StandardCharsets.UTF_8))

        val snap = vt.extractLogicalSnapshot(centerVirtualRow = 4)
        val doc = TerminalEditorialFormatter.format(snap)

        assertTrue(doc.blocks[0] is EditorialBlock.Prompt)
        assertTrue(doc.blocks[1] is EditorialBlock.Divider)
        val heading = doc.blocks[2] as EditorialBlock.Prose
        assertTrue(heading.isHeading)
        assertEquals("测试摘要", heading.text)
        assertTrue(heading.runs.any { (it.attrs and CellAttr.BOLD) != 0 })

        val code = doc.blocks[3] as EditorialBlock.CodeBlock
        assertEquals(CodeCardKind.CODE, code.kind)
        assertEquals("kotlin", code.languageHint)
        assertEquals("val ok = true\nprintln(ok)", code.text)

        val diff = doc.blocks[4] as EditorialBlock.CodeBlock
        assertEquals(CodeCardKind.DIFF, diff.kind)
        assertEquals(3, doc.focusedBlockIndex)
        assertEquals(code.text, doc.focusedParagraphText)
        assertTrue(TerminalPalette.Obsidian.resolveColor(TerminalPalette.COLOR_DEFAULT, true) != 0)
    }

    @Test
    fun editorialFormatterSplitsOversizedCodeBlocksIntoSafeChunks() {
        val vt = VtEmulator(initialCols = 100, initialRows = 24)
        val stream = buildString {
            append("```kotlin\r\n")
            for (i in 1..150) {
                append("\u001B[38;2;122;194;156mval line$i = \"payload_$i\"\u001B[0m\r\n")
            }
            append("```\r\n")
        }
        vt.feed(stream.toByteArray(StandardCharsets.UTF_8))

        val (_, rows, sb) = vt.metrics()
        val snap = vt.extractLogicalSnapshot(centerVirtualRow = sb + rows - 5, radiusRows = 160)
        val doc = TerminalEditorialFormatter.format(snap)

        val codeBlocks = doc.blocks.filterIsInstance<EditorialBlock.CodeBlock>()
        assertTrue("Expected oversized code block to split into >= 2 safe chunks, got ${codeBlocks.size}", codeBlocks.size >= 2)
        assertEquals("kotlin", codeBlocks.first().languageHint)
        for (blk in codeBlocks) {
            assertTrue("Chunk text exceeded 3600 chars: ${blk.text.length}", blk.text.length <= 3_600)
            assertTrue("Chunk lines exceeded 50", blk.text.count { it == '\n' } < 50)
            assertTrue("Chunk preserved styled runs", blk.runs.isNotEmpty())
            assertTrue("All runs stay in bounds", blk.runs.all { it.startChar in 0..blk.text.length && it.endChar in it.startChar..blk.text.length })
        }
    }
}
