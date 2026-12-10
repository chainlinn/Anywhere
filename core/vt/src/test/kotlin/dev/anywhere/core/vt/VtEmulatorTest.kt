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
}
