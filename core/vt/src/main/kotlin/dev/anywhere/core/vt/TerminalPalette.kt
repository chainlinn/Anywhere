package dev.anywhere.core.vt

/**
 * Packed 32-bit ARGB terminal palettes synced 1:1 with Anytime Obsidian Dark & Coastal Linen Light.
 */
data class TerminalPalette(
    val background: Int,
    val foreground: Int,
    val cursor: Int,
    val ansi16: IntArray,
) {
    fun resolveColor(colorCode: Int, isForeground: Boolean): Int {
        if (colorCode == COLOR_DEFAULT) return if (isForeground) foreground else background
        if ((colorCode and TRUECOLOR_BIT) != 0) {
            return (0xFF shl 24) or (colorCode and 0x00FFFFFF)
        }
        val idx = colorCode and 0xFF
        return when {
            idx < 16 -> ansi16[idx]
            idx < 232 -> CUBE_256[idx - 16]
            else -> GRAY_24[idx - 232]
        }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is TerminalPalette) return false
        return background == other.background &&
            foreground == other.foreground &&
            cursor == other.cursor &&
            ansi16.contentEquals(other.ansi16)
    }

    override fun hashCode(): Int {
        var r = background
        r = 31 * r + foreground
        r = 31 * r + cursor
        r = 31 * r + ansi16.contentHashCode()
        return r
    }

    companion object {
        const val COLOR_DEFAULT: Int = -1
        const val TRUECOLOR_BIT: Int = 0x01000000

        fun packRgb(r: Int, g: Int, b: Int): Int =
            TRUECOLOR_BIT or ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)

        val Obsidian = TerminalPalette(
            background = 0xFF111317.toInt(),
            foreground = 0xFFDCE0E6.toInt(),
            cursor = 0xFFD8DFEC.toInt(),
            ansi16 = intArrayOf(
                0xFF1C1F26.toInt(), 0xFFE06C70.toInt(), 0xFF7AC29C.toInt(), 0xFFD8B370.toInt(),
                0xFF7EA5D6.toInt(), 0xFFB497D6.toInt(), 0xFF72BAC2.toInt(), 0xFFC6CBD4.toInt(),
                0xFF686D7B.toInt(), 0xFFED8C90.toInt(), 0xFF99D6B6.toInt(), 0xFFE8C990.toInt(),
                0xFF9EBFE6.toInt(), 0xFFCAB3E6.toInt(), 0xFF93D0D7.toInt(), 0xFFEEF1F6.toInt(),
            ),
        )

        val CoastalLinen = TerminalPalette(
            background = 0xFFFBF8F2.toInt(),
            foreground = 0xFF3D4652.toInt(),
            cursor = 0xFF2F8FA6.toInt(),
            ansi16 = intArrayOf(
                0xFF3D4652.toInt(), 0xFFC25547.toInt(), 0xFF57904D.toInt(), 0xFFAC8125.toInt(),
                0xFF3A74AD.toInt(), 0xFF91589A.toInt(), 0xFF2F8FA6.toInt(), 0xFFE3DCCB.toInt(),
                0xFF7A828C.toInt(), 0xFFD96A5A.toInt(), 0xFF68A95D.toInt(), 0xFFC39631.toInt(),
                0xFF4C89C4.toInt(), 0xFFA86DB1.toInt(), 0xFF3BA6BF.toInt(), 0xFFFEFCF7.toInt(),
            ),
        )

        private val CUBE_LEVELS = intArrayOf(0, 95, 135, 175, 215, 255)
        private val CUBE_256 = IntArray(216) { i ->
            val r = CUBE_LEVELS[i / 36]
            val g = CUBE_LEVELS[(i / 6) % 6]
            val b = CUBE_LEVELS[i % 6]
            (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        private val GRAY_24 = IntArray(24) { i ->
            val v = 8 + i * 10
            (0xFF shl 24) or (v shl 16) or (v shl 8) or v
        }
    }
}
