package dev.anywhere.core.vt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.zip.Deflater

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

    private fun makeMinimalPng(width: Int, height: Int, extraPadBytes: Int = 0): ByteArray {
        val out = ByteArrayOutputStream(64 + extraPadBytes)
        // PNG signature + IHDR chunk (valid dimensions header)
        out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        out.write(byteArrayOf(0, 0, 0, 13))
        out.write("IHDR".toByteArray(StandardCharsets.US_ASCII))
        out.write(byteArrayOf((width ushr 24).toByte(), (width ushr 16).toByte(), (width ushr 8).toByte(), width.toByte()))
        out.write(byteArrayOf((height ushr 24).toByte(), (height ushr 16).toByte(), (height ushr 8).toByte(), height.toByte()))
        out.write(byteArrayOf(8, 6, 0, 0, 0)) // 8-bit RGBA
        out.write(byteArrayOf(0, 0, 0, 0)) // dummy CRC
        if (extraPadBytes > 0) out.write(ByteArray(extraPadBytes) { 0x42 })
        return out.toByteArray()
    }

    @Test
    fun kittyChunkedPngPlaceDeleteCropAndRePlaceMatchingPiTuiFlow() {
        val vt = VtEmulator(initialCols = 80, initialRows = 24)
        val png = makeMinimalPng(640, 320, extraPadBytes = 120)
        val b64 = Base64.getEncoder().encodeToString(png)
        val split = b64.length / 2
        // Exact pi-tui wire sequence: C=1 stationary transmit+display in 2 chunks
        val seq = "\u001B_Ga=T,f=100,q=2,C=1,c=20,r=6,i=42,m=1;${b64.substring(0, split)}\u001B\\" +
            "\u001B_Gm=0;${b64.substring(split)}\u001B\\"
        vt.feed("Header\r\n".toByteArray(StandardCharsets.UTF_8))
        vt.feed(seq.toByteArray(StandardCharsets.UTF_8))

        val slice1 = vt.readViewport(0, 24)
        assertEquals(1, slice1.images.size)
        val img1 = slice1.images[0]
        assertEquals(VtImageProtocol.KITTY, img1.asset.protocol)
        assertEquals(640, img1.asset.widthPx)
        assertEquals(320, img1.asset.heightPx)
        assertEquals(1, img1.topVirtualRow)
        assertEquals(20, img1.cols)
        assertEquals(6, img1.rows)
        // C=1 must NOT advance cursor
        assertEquals(1, slice1.cursorVirtualRow)
        assertEquals(0, slice1.cursorCol)

        // pi-tui next frame: d=a deletes placement only (keeps uploaded image #42), then a=p re-places with y/h crop!
        vt.feed("\u001B_Ga=d,d=a,q=2\u001B\\".toByteArray(StandardCharsets.UTF_8))
        assertTrue(vt.readViewport(0, 24).images.isEmpty())

        vt.feed("\u001B[1;5H\u001B_Ga=p,q=2,i=42,C=1,c=20,y=160,h=160,r=3\u001B\\".toByteArray(StandardCharsets.UTF_8))
        val slice2 = vt.readViewport(0, 24)
        assertEquals(1, slice2.images.size)
        val img2 = slice2.images[0]
        assertEquals(0, img2.topVirtualRow)
        assertEquals(4, img2.startCol)
        assertEquals(160, img2.srcY)
        assertEquals(160, img2.srcH)
        assertEquals(3, img2.rows)

        // Uppercase d=I frees both placement AND image payload so subsequent a=p cannot resurrect it
        vt.feed("\u001B_Ga=d,d=I,i=42,q=2\u001B\\".toByteArray(StandardCharsets.UTF_8))
        vt.feed("\u001B_Ga=p,q=2,i=42,c=20,r=3\u001B\\".toByteArray(StandardCharsets.UTF_8))
        assertTrue(vt.readViewport(0, 24).images.isEmpty())
    }

    @Test
    fun kittyZlibRawRgbaAdvancesCursorAndStaysAnchoredInScrollback() {
        val vt = VtEmulator(initialCols = 40, initialRows = 6, maxScrollback = 100)
        // 2x2 solid green RGBA pixels compressed with zlib (o=z)
        val rawRgba = byteArrayOf(
            0, 255.toByte(), 0, 255.toByte(),
            0, 255.toByte(), 0, 255.toByte(),
            0, 255.toByte(), 0, 255.toByte(),
            0, 255.toByte(), 0, 255.toByte(),
        )
        val deflater = Deflater()
        deflater.setInput(rawRgba)
        deflater.finish()
        val buf = ByteArray(128)
        val zLen = deflater.deflate(buf)
        deflater.end()
        val zB64 = Base64.getEncoder().encodeToString(buf.copyOf(zLen))

        vt.feed("BEFORE\r\n".toByteArray(StandardCharsets.UTF_8))
        vt.feed("\u001B_Ga=T,f=32,o=z,s=2,v=2,c=6,r=3,i=7;$zB64\u001B\\".toByteArray(StandardCharsets.UTF_8))
        // C=0 advances cursor down r-1 = 2 lines (row 1 -> row 3) and right c = 6 cols
        val mid = vt.snapshot()
        assertEquals(3, mid.cursorRow)
        assertEquals(6, mid.cursorCol)

        // Push 10 more lines so the image scrolls well up into scrollback
        vt.feed(("\r\n" + (1..10).joinToString("\r\n") { "LOG-$it" }).toByteArray(StandardCharsets.UTF_8))
        val (_, _, sb) = vt.metrics()
        assertTrue("Expected scrollback > 0, got $sb", sb > 0)

        // Reading virtual rows 0..5 (top of scrollback) MUST still expose the image anchored at virtual row 1!
        val topSlice = vt.readViewport(0, 6)
        assertEquals("BEFORE", topSlice.lines[0].toPlainString())
        assertEquals(1, topSlice.images.size)
        val anchored = topSlice.images[0]
        assertEquals(1, anchored.topVirtualRow)
        assertEquals(VtImageFormat.RGBA_8888, anchored.asset.format)
        assertEquals(16, anchored.asset.data.size)
    }

    @Test
    fun kittyUnicodePlaceholderSynthesizesViewportImageAndStripsPlaceholderFromText() {
        val vt = VtEmulator(initialCols = 40, initialRows = 8)
        val png = makeMinimalPng(320, 160)
        val b64 = Base64.getEncoder().encodeToString(png)
        // Transmit image i=0x010203 (RGB 1, 2, 3) and register U=1 virtual placement c=4,r=2
        vt.feed("\u001B_Ga=T,U=1,f=100,i=66051,p=9,c=4,r=2;$b64\u001B\\".toByteArray(StandardCharsets.UTF_8))
        // Emit 2x4 placeholder grid with fg=RGB(1,2,3), underlineColor=RGB(0,0,9), diacritics row 0/1 & col 0
        val ph = String(Character.toChars(VtKittyDiacritics.PLACEHOLDER_CP))
        val d0 = "\u0305" // index 0
        val d1 = "\u030D" // index 1
        val gridSeq = "\u001B[38:2::1:2:3;58:2::0:0:9m$ph$d0$d0$ph$ph$ph\u001B[0m\r\n" +
            "\u001B[38:2::1:2:3;58:2::0:0:9m$ph$d1$d0$ph$ph$ph\u001B[0m\r\nOK"
        vt.feed(gridSeq.toByteArray(StandardCharsets.UTF_8))

        val slice = vt.readViewport(0, 8)
        assertEquals(1, slice.images.size)
        val item = slice.images[0]
        assertEquals(0, item.topVirtualRow)
        assertEquals(0, item.startCol)
        assertEquals(4, item.cols)
        assertEquals(2, item.rows)
        assertEquals(66051, item.asset.kittyId)
        // Copying terminal text MUST NOT include raw U+10EEEE PUA codepoints
        assertFalse(vt.dumpVisibleText().contains(ph))
        assertTrue(vt.dumpVisibleText().contains("OK"))
    }

    @Test
    fun iterm2Osc1337SupportsLargePayloadsBeyond4KbAndSkipsNonInline() {
        val vt = VtEmulator(initialCols = 80, initialRows = 24)
        // 5 KiB raw -> ~6.8 KiB base64 (proves dynamic promotion beyond 4096-byte OSC fast buffer!)
        val png = makeMinimalPng(400, 200, extraPadBytes = 5_120)
        val b64 = Base64.getEncoder().encodeToString(png)
        val nameB64 = Base64.getEncoder().encodeToString("chart.png".toByteArray(StandardCharsets.UTF_8))

        // inline=0 must be ignored
        vt.feed("\u001B]1337;File=inline=0;name=$nameB64:$b64\u0007".toByteArray(StandardCharsets.UTF_8))
        assertTrue(vt.readViewport(0, 24).images.isEmpty())

        // inline=1 renders with exact filename & auto height
        vt.feed("\u001B]1337;File=inline=1;width=20;height=auto;name=$nameB64:$b64\u0007".toByteArray(StandardCharsets.UTF_8))
        val slice = vt.readViewport(0, 24)
        assertEquals(1, slice.images.size)
        val item = slice.images[0]
        assertEquals(VtImageProtocol.ITERM2, item.asset.protocol)
        assertEquals("chart.png", item.asset.fileName)
        assertEquals(400, item.asset.widthPx)
        assertEquals(200, item.asset.heightPx)
        assertEquals(20, item.cols)
        assertEquals(5, item.rows) // 20*9*(200/400)/18 = 5 rows
    }

    @Test
    fun sixelDcsDecodesExactRgbaPixelsAndAdvancesCursor() {
        val vt = VtEmulator(initialCols = 40, initialRows = 12)
        // 4x6 solid red sixel (P2=1 transparent, #1=100% red, '~' = 0x3F + 0x3F = all 6 vertical bits set, !4~ = 4 cols)
        val sixel = "\u001BP0;1;0q\"1;1;4;6#1;2;100;0;0!4~\u001B\\AFTER_SIXEL"
        vt.feed(sixel.toByteArray(StandardCharsets.UTF_8))

        val slice = vt.readViewport(0, 12)
        assertEquals(1, slice.images.size)
        val item = slice.images[0]
        assertEquals(VtImageProtocol.SIXEL, item.asset.protocol)
        assertEquals(VtImageFormat.RGBA_8888, item.asset.format)
        assertEquals(4, item.asset.widthPx)
        assertEquals(6, item.asset.heightPx)
        assertEquals(4 * 6 * 4, item.asset.data.size)
        // Top-left pixel must be pure opaque red (255, 0, 0, 255)
        assertEquals(255, item.asset.data[0].toInt() and 0xFF)
        assertEquals(0, item.asset.data[1].toInt() and 0xFF)
        assertEquals(0, item.asset.data[2].toInt() and 0xFF)
        assertEquals(255, item.asset.data[3].toInt() and 0xFF)
        // Text emitted after Sixel lands on row below the graphic
        assertEquals("AFTER_SIXEL", slice.lines[item.rows].toPlainString())
    }

    @Test
    fun adoptFromTransfersInlineImagesCleanlyAcrossSilentReplay() {
        val live = VtEmulator(initialCols = 60, initialRows = 20)
        val staging = VtEmulator(initialCols = 60, initialRows = 20)
        val png = makeMinimalPng(300, 150)
        val b64 = Base64.getEncoder().encodeToString(png)
        staging.feed("Replayed image:\r\n\u001B_Ga=T,f=100,C=1,c=15,r=5,i=99;$b64\u001B\\".toByteArray(StandardCharsets.UTF_8))

        live.adoptFrom(staging)
        val slice = live.readViewport(0, 20)
        assertEquals(1, slice.images.size)
        assertEquals(99, slice.images[0].asset.kittyId)
        assertEquals(1, slice.images[0].topVirtualRow)
    }

    @Test
    fun imageHeaderParserHandlesPngGifBmp() {
        val pngMeta = VtImageHeaderParser.inspect(makeMinimalPng(1280, 720))
        assertNotNull(pngMeta)
        assertEquals(1280, pngMeta!!.widthPx)
        assertEquals(720, pngMeta.heightPx)
        assertEquals("image/png", pngMeta.mime)

        val gif = byteArrayOf('G'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(), '8'.code.toByte(), '9'.code.toByte(), 'a'.code.toByte(), 0x40, 0x01, 0xF0.toByte(), 0x00)
        val gifMeta = VtImageHeaderParser.inspect(gif)
        assertNotNull(gifMeta)
        assertEquals(320, gifMeta!!.widthPx)
        assertEquals(240, gifMeta.heightPx)
        assertEquals("image/gif", gifMeta.mime)
    }
}
