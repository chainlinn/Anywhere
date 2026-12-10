package dev.anywhere.core.vt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets

class VtEmulatorTest {

    @Test
    fun streamingUtf8AndCjkWideCellsAcrossArbitraryFrameSplits() {
        val vt = VtEmulator(initialCols = 20, initialRows = 5)
        val bytes = "你好世界 OK\r\n第二行".toByteArray(StandardCharsets.UTF_8)
        // Feed 1 byte at a time to stress-test multi-byte UTF-8 boundary reassembly
        for (b in bytes) {
            vt.feed(byteArrayOf(b))
        }
        val snap = vt.snapshot()
        assertEquals("你好世界 OK", snap.lines[0].toPlainString())
        assertEquals("第二行", snap.lines[1].toPlainString())
        // First CJK character occupies 2 cells: col 0 WIDE, col 1 WIDE_CONT
        assertTrue((snap.lines[0].attrs[0] and CellAttr.WIDE) != 0)
        assertTrue((snap.lines[0].attrs[1] and CellAttr.WIDE_CONT) != 0)
        assertEquals(6, snap.cursorCol)
        assertEquals(1, snap.cursorRow)
    }

    @Test
    fun trueColorSgrAndCanDecstrRepaintAndOsc7501Absorbed() {
        val vt = VtEmulator(initialCols = 40, initialRows = 6)
        // Leave a broken ESC sequence mid-way, then simulate hc 0.1.16+ first-paint (CAN + DECSTR + clear + truecolor + OSC 7501)
        vt.feed("\u001B[38;2".toByteArray(StandardCharsets.UTF_8))
        val paint = "\u0018\u001B[!p\u001B[H\u001B[2J\u001B]2;Agent Shell\u0007\u001B]7501;state=working:app=claude\u001B\\\u001B[1;38;2;122;194;156mREADY\u001B[0m"
        vt.feed(paint.toByteArray(StandardCharsets.UTF_8))

        val snap = vt.snapshot()
        assertEquals("Agent Shell", snap.title)
        assertEquals("READY", snap.lines[0].toPlainString())
        assertEquals(TerminalPalette.packRgb(122, 194, 156), snap.lines[0].fg[0])
        assertTrue((snap.lines[0].attrs[0] and CellAttr.BOLD) != 0)
        assertEquals(TerminalPalette.COLOR_DEFAULT, snap.lines[0].fg[5])
    }

    @Test
    fun alternateScreenAndScrollbackPreserveMainBuffer() {
        val vt = VtEmulator(initialCols = 20, initialRows = 3, maxScrollback = 100)
        vt.feed("L1\r\nL2\r\nL3\r\nL4\r\nL5".toByteArray(StandardCharsets.UTF_8))
        val beforeAlt = vt.snapshot()
        assertEquals(2, beforeAlt.scrollbackSize)
        assertEquals("L3", beforeAlt.lines[0].toPlainString())
        assertEquals("L5", beforeAlt.lines[2].toPlainString())

        // Enter alternate screen (?1049h)
        vt.feed("\u001B[?1049h\u001B[HALT_TUI".toByteArray(StandardCharsets.UTF_8))
        val inAlt = vt.snapshot()
        assertTrue(inAlt.isAlternateScreen)
        assertEquals("ALT_TUI", inAlt.lines[0].toPlainString())

        // Exit alternate screen (?1049l) -> main buffer restored intact
        vt.feed("\u001B[?1049l".toByteArray(StandardCharsets.UTF_8))
        val afterAlt = vt.snapshot()
        assertFalse(afterAlt.isAlternateScreen)
        assertEquals("L5", afterAlt.lines[2].toPlainString())
        // Scrollback offset=2 reveals L1 at top
        val scrolled = vt.snapshot(requestedScrollOffset = 2)
        assertEquals("L1", scrolled.lines[0].toPlainString())
    }

    @Test
    fun keyEncoderRespectsAppCursorAndCtrlAndBracketedPaste() {
        assertEquals("\u001B[A", String(VtKeyEncoder.encodeSpecial(SpecialKey.UP, appCursor = false)))
        assertEquals("\u001BOA", String(VtKeyEncoder.encodeSpecial(SpecialKey.UP, appCursor = true)))
        assertEquals(3, VtKeyEncoder.encodeText("c", ctrlHeld = true)[0].toInt())
        assertEquals(
            "\u001B[200~hello\rworld\u001B[201~",
            String(VtKeyEncoder.encodeText("hello\nworld", bracketedPaste = true)),
        )
    }

    @Test
    fun o1RingBufferViewportSliceReadsArbitraryScrollbackWindow() {
        val vt = VtEmulator(initialCols = 16, initialRows = 3, maxScrollback = 5)
        for (i in 1..12) {
            vt.feed("ROW-$i\r\n".toByteArray(StandardCharsets.UTF_8))
        }
        // Screen has 3 rows + 5 ring-capped scrollback = 8 total virtual lines
        val (_, screenRows, sb) = vt.metrics()
        assertEquals(3, screenRows)
        assertEquals(5, sb)

        val topSlice = vt.readViewport(0, 2)
        assertEquals(8, topSlice.totalLines)
        assertEquals(2, topSlice.lines.size)
        assertEquals("ROW-6", topSlice.lines[0].toPlainString())
        assertEquals("ROW-7", topSlice.lines[1].toPlainString())
    }

    @Test
    fun decstrPreservesAlternateScreenAndTracksSgrMouseModes() {
        val vt = VtEmulator(initialCols = 80, initialRows = 24)
        // Exact attach prefix emitted by herdr-core for Claude Code & Pi
        val attachPrefix = "\u0018\u001B[!p\u001B[?1049h\u001B[!p\u001B[?1000h\u001B[?1002h\u001B[?1003h\u001B[?1006hHello Pi"
        vt.feed(attachPrefix.toByteArray(StandardCharsets.UTF_8))

        val (usingAlt, mouseTracking, mouseSgr) = vt.scrollModes()
        assertTrue(usingAlt)
        assertTrue(mouseTracking)
        assertTrue(mouseSgr)
        assertEquals(0, vt.metrics().third)

        val upWheel = String(VtKeyEncoder.encodeMouseWheel(up = true, col = 12, row = 8, sgrMode = true), StandardCharsets.UTF_8)
        val downWheel = String(VtKeyEncoder.encodeMouseWheel(up = false, col = 12, row = 8, sgrMode = true), StandardCharsets.UTF_8)
        assertEquals("\u001B[<64;12;8M", upWheel)
        assertEquals("\u001B[<65;12;8M", downWheel)
    }

    @Test
    fun deepDefaultScrollbackRetainsBeyondFiveThousandLines() {
        val vt = VtEmulator(initialCols = 20, initialRows = 10)
        val sb = StringBuilder()
        for (i in 1..6500) sb.append("LINE-").append(i).append("\r\n")
        vt.feed(sb.toString().toByteArray(StandardCharsets.UTF_8))

        val (_, _, sbCount) = vt.metrics()
        assertTrue("Expected > 6000 scrollback lines, got $sbCount", sbCount > 6000)
        val firstRow = vt.readViewport(0, 1).lines[0].toPlainString()
        assertEquals("LINE-1", firstRow)
    }

    @Test
    fun extractLogicalSnapshotUnwrapsSoftWrappedLongUrlAndLocatesFocusLine() {
        val vt = VtEmulator(initialCols = 16, initialRows = 6)
        val longUrl = "https://github.com/chainlinn/Anywhere/releases/tag/v0.1.3"
        vt.feed("Header line\r\n$longUrl\r\nFooter line".toByteArray(StandardCharsets.UTF_8))

        // Long URL spans virtual rows 1..4 on a 16-col screen; long-pressing row 2 should anchor to the joined URL line!
        val snap = vt.extractLogicalSnapshot(centerVirtualRow = 2, radiusRows = 20)
        assertEquals(3, snap.lines.size)
        assertEquals("Header line", snap.lines[0].text)
        assertEquals(longUrl, snap.lines[1].text)
        assertEquals("Footer line", snap.lines[2].text)
        assertEquals(1, snap.focusedLineIndex)
        assertTrue(snap.visibleScreenText.contains(longUrl))
    }

    @Test
    fun parsesOsc8HyperlinksOnChineseWideCharsAndPreservesStyledRuns() {
        val vt = VtEmulator(initialCols = 50, initialRows = 6)
        val uri = "http://localhost:8080/review?tab=diff"
        val stream = "● 已加好。刷新\u001B[38;2;138;180;248m\u001B]8;;$uri\u001B\\展开对照审查页\u001B]8;;\u001B\\\u001B[0m，点「标记已审查」。\r\n普通行"
        vt.feed(stream.toByteArray(StandardCharsets.UTF_8))

        // Row 0 has lazy linkIds allocated on the wide CJK link cells; row 1 remains null (0 overhead)
        val rawSnap = vt.snapshot()
        assertTrue(rawSnap.lines[0].linkIds != null)
        assertTrue(rawSnap.lines[1].linkIds == null)

        // Long-press right on "展" (col 14: "● "(3 cols? wait ●=1/2 + space + 5 CJK chars = ~12 cols))
        // Find first cell with non-zero linkId dynamically to test exact cell targeting
        val linkCol = (0 until rawSnap.cols).first { rawSnap.lines[0].linkIdAt(it) != 0 }
        val logical = vt.extractLogicalSnapshot(centerVirtualRow = 0, centerCol = linkCol)

        assertEquals(uri, logical.focusedHyperlinkUri)
        val line = logical.lines[0]
        assertEquals("● 已加好。刷新展开对照审查页，点「标记已审查」。", line.text)
        val linkRun = line.runs.firstOrNull { it.hyperlinkUri == uri }
        assertTrue("Expected OSC 8 styled run in ${line.runs}", linkRun != null)
        assertEquals("展开对照审查页", line.text.substring(linkRun!!.startChar, linkRun.endChar))
        assertEquals(TerminalPalette.packRgb(138, 180, 248), linkRun.fg)
    }

    @Test
    fun oscWindowTitleDecodesUtf8ChineseCleanly() {
        val vt = VtEmulator(initialCols = 40, initialRows = 4)
        vt.feed("\u001B]2;终端·对照审查\u0007hello".toByteArray(StandardCharsets.UTF_8))
        assertEquals("终端·对照审查", vt.snapshot().title)
    }

    @Test
    fun extractLogicalSnapshotBoundsRunawayWrappedBlobAndPreservesFocus() {
        val vt = VtEmulator(initialCols = 80, initialRows = 24)
        // Feed a massive 600-row continuous wrapped blob with ZERO newlines (48,000 chars!)
        val hugeBlob = "A".repeat(48_000) + "\r\nTARGET_FOCUS_LINE_OK\r\n" + "B".repeat(32_000)
        vt.feed(hugeBlob.toByteArray(StandardCharsets.UTF_8))

        val (_, rows, sb) = vt.metrics()
        val total = sb + rows
        val snap = vt.extractLogicalSnapshot(centerVirtualRow = total / 2)

        assertTrue("Expected truncation flag on huge wrapped dump", snap.wasTruncated)
        assertTrue("Expected non-empty snapshot", snap.lines.isNotEmpty())
        assertTrue("Expected valid focus index", snap.focusedLineIndex in snap.lines.indices)
        val totalChars = snap.lines.sumOf { it.text.length }
        assertTrue("Total chars $totalChars exceeded budget", totalChars <= VtEmulator.MAX_SNAPSHOT_CHARS)
        assertTrue(
            "Single line exceeded max cap",
            snap.lines.all { it.text.length <= VtEmulator.MAX_SINGLE_LINE_CHARS },
        )
    }

    @Test
    fun extractLogicalSnapshotAppliesRunBudgetForPerCharAnsiNoise() {
        val vt = VtEmulator(initialCols = 80, initialRows = 24)
        val sb = StringBuilder()
        for (row in 0 until 120) {
            if (row == 60) {
                sb.append("\u001B]8;;https://example.com/focus\u0007重点链接\u001B]8;;\u0007 ")
            }
            for (c in 0 until 40) {
                val r = (c * 5) % 255
                sb.append("\u001B[38;2;$r;180;220mX")
            }
            sb.append("\u001B[0m\r\n")
        }
        vt.feed(sb.toString().toByteArray(StandardCharsets.UTF_8))

        val (_, rows, sbCount) = vt.metrics()
        val snap = vt.extractLogicalSnapshot(centerVirtualRow = (sbCount + rows) / 2)
        val totalRuns = snap.lines.sumOf { it.runs.size }
        assertTrue("Expected total runs $totalRuns <= ${VtEmulator.MAX_SNAPSHOT_RUNS}", totalRuns <= VtEmulator.MAX_SNAPSHOT_RUNS)
        val focusedRuns = snap.lines[snap.focusedLineIndex].runs
        assertTrue("Focused line should retain its ANSI runs", focusedRuns.isNotEmpty())
        assertTrue(
            "OSC 8 hyperlink must be preserved under run budget",
            snap.lines.any { l -> l.runs.any { it.hyperlinkUri == "https://example.com/focus" } },
        )
    }

    @Test
    fun adoptFromAtomicallyReplacesScreenScrollbackHyperlinksAndUtf8State() {
        val live = VtEmulator(initialCols = 40, initialRows = 6)
        live.feed("OLD_STALE_CONTENT_1\r\nOLD_STALE_CONTENT_2\r\n".toByteArray(StandardCharsets.UTF_8))

        val staging = VtEmulator(initialCols = 40, initialRows = 6)
        val prefix = (1..20).joinToString("\r\n") { "fresh-$it" } +
            "\r\n\u001B]8;;https://anywhere.dev\u0007link\u001B]8;;\u0007 "
        staging.feed(prefix.toByteArray(StandardCharsets.UTF_8))
        // Split a 3-byte UTF-8 Chinese character ("中" = E4 B8 AD) right across the staging -> live handoff!
        val zhong = "中".toByteArray(StandardCharsets.UTF_8)
        staging.feed(byteArrayOf(zhong[0], zhong[1]))

        live.adoptFrom(staging)
        live.feed(byteArrayOf(zhong[2]))

        val visible = live.dumpVisibleText()
        assertTrue("Old stale screen should be completely replaced", !visible.contains("OLD_STALE_CONTENT"))
        assertTrue("Expected scrollback transferred cleanly", live.metrics().third >= 14)
        assertTrue("Expected split UTF-8 char preserved across handoff, got:\n$visible", visible.contains("link 中"))
        val snap = live.extractLogicalSnapshot(centerVirtualRow = live.metrics().third + 5)
        assertTrue(
            "Expected OSC 8 hyperlink table transferred cleanly",
            snap.lines.any { l -> l.runs.any { it.hyperlinkUri == "https://anywhere.dev" } },
        )
    }
}
