package dev.anywhere.app.ui.terminal

import org.junit.Assert.assertEquals
import org.junit.Test

class TerminalImageSenderTest {

    @Test
    fun sanitizeUploadFileNameStripsUnsafeCharsAndPreservesExt() {
        assertEquals(
            "Screenshot_2026-01.png",
            TerminalImageSender.sanitizeUploadFileName("Screenshot 2026-01.HEIC", "png", fallbackSeed = 1L),
        )
        assertEquals(
            "photo_42.jpg",
            TerminalImageSender.sanitizeUploadFileName("中文截图.png", "jpg", fallbackSeed = 42L),
        )
        assertEquals(
            "bug_report.webp",
            TerminalImageSender.sanitizeUploadFileName("dir/bug report!!.webp", ".WEBP", fallbackSeed = 9L),
        )
    }

    @Test
    fun formatInjectedPathQuotesOnlyWhenNeeded() {
        assertEquals(
            "/var/folders/ab/t7/shot_1.png",
            TerminalImageSender.formatInjectedPath("/var/folders/ab/t7/shot_1.png"),
        )
        assertEquals(
            "'/tmp/my folder/a'\\''b.png'",
            TerminalImageSender.formatInjectedPath("/tmp/my folder/a'b.png"),
        )
    }

    @Test
    fun formatCompactBytesFormatsHumanReadableUnits() {
        assertEquals("512 B", TerminalImageSender.formatCompactBytes(512L))
        assertEquals("420 KB", TerminalImageSender.formatCompactBytes(420L * 1024L))
        assertEquals("1.5 MB", TerminalImageSender.formatCompactBytes((1.5 * 1024 * 1024).toLong()))
    }
}
