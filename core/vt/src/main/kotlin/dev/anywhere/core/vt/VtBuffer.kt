package dev.anywhere.core.vt

/**
 * Primitive flat-array terminal row: zero boxed Cell objects per character for 120Hz GC-free streaming.
 */
object CellAttr {
    const val BOLD: Int = 1 shl 0
    const val DIM: Int = 1 shl 1
    const val ITALIC: Int = 1 shl 2
    const val UNDERLINE: Int = 1 shl 3
    const val INVERSE: Int = 1 shl 4
    const val STRIKE: Int = 1 shl 5
    const val WIDE: Int = 1 shl 6
    const val WIDE_CONT: Int = 1 shl 7
}

class VtRow(cols: Int) {
    var cols: Int = cols
        private set
    var codepoints = IntArray(cols) { ' '.code }
        private set
    var fg = IntArray(cols) { TerminalPalette.COLOR_DEFAULT }
        private set
    var bg = IntArray(cols) { TerminalPalette.COLOR_DEFAULT }
        private set
    var attrs = IntArray(cols)
        private set
    /** Lazily allocated per-cell OSC 8 hyperlink ID (`0` = none). Remains null on rows with no links (0 bytes overhead). */
    var linkIds: IntArray? = null
        private set
    /** Lazily allocated per-cell Kitty `U+10EEEE` Unicode placeholder coordinates (0 bytes overhead on normal rows). */
    var kittyPlaceholders: LongArray? = null
        private set
    /** Lazily allocated per-cell underline color for Kitty `U=1` placement IDs (`COLOR_DEFAULT` when null). */
    var underlineColors: IntArray? = null
        private set
    var wrapped: Boolean = false

    fun linkIdAt(col: Int): Int = if (col in 0 until cols) (linkIds?.get(col) ?: 0) else 0
    fun kittyPlaceholderAt(col: Int): Long = if (col in 0 until cols) (kittyPlaceholders?.get(col) ?: 0L) else 0L
    fun underlineColorAt(col: Int): Int =
        if (col in 0 until cols) (underlineColors?.get(col) ?: TerminalPalette.COLOR_DEFAULT) else TerminalPalette.COLOR_DEFAULT

    fun setKittyPlaceholder(col: Int, packed: Long, underlineColor: Int = TerminalPalette.COLOR_DEFAULT) {
        if (col !in 0 until cols) return
        val kp = kittyPlaceholders ?: LongArray(cols).also { kittyPlaceholders = it }
        kp[col] = packed
        if (underlineColor != TerminalPalette.COLOR_DEFAULT) {
            val uc = underlineColors ?: IntArray(cols) { TerminalPalette.COLOR_DEFAULT }.also { underlineColors = it }
            uc[col] = underlineColor
        } else {
            underlineColors?.set(col, TerminalPalette.COLOR_DEFAULT)
        }
    }

    fun clear(fromCol: Int = 0, toColExclusive: Int = cols, fillBg: Int = TerminalPalette.COLOR_DEFAULT) {
        val s = fromCol.coerceIn(0, cols)
        val e = toColExclusive.coerceIn(s, cols)
        for (i in s until e) {
            codepoints[i] = ' '.code
            fg[i] = TerminalPalette.COLOR_DEFAULT
            bg[i] = fillBg
            attrs[i] = 0
        }
        if (s == 0 && e == cols) {
            wrapped = false
            linkIds = null
            kittyPlaceholders = null
            underlineColors = null
        } else {
            linkIds?.let { links ->
                for (i in s until e) links[i] = 0
            }
            kittyPlaceholders?.let { kp ->
                for (i in s until e) kp[i] = 0L
            }
            underlineColors?.let { uc ->
                for (i in s until e) uc[i] = TerminalPalette.COLOR_DEFAULT
            }
        }
    }

    fun setCell(col: Int, cp: Int, fgColor: Int, bgColor: Int, attr: Int, linkId: Int = 0) {
        if (col !in 0 until cols) return
        codepoints[col] = cp
        fg[col] = fgColor
        bg[col] = bgColor
        attrs[col] = attr
        if (linkId != 0) {
            val links = linkIds ?: IntArray(cols).also { linkIds = it }
            links[col] = linkId
        } else {
            linkIds?.set(col, 0)
        }
        if (cp != VtKittyDiacritics.PLACEHOLDER_CP) {
            kittyPlaceholders?.set(col, 0L)
            underlineColors?.set(col, TerminalPalette.COLOR_DEFAULT)
        }
    }

    fun insertChars(at: Int, count: Int, fillBg: Int) {
        if (at !in 0 until cols || count <= 0) return
        val n = count.coerceAtMost(cols - at)
        val links = linkIds
        val kp = kittyPlaceholders
        val uc = underlineColors
        for (i in cols - 1 downTo at + n) {
            codepoints[i] = codepoints[i - n]
            fg[i] = fg[i - n]
            bg[i] = bg[i - n]
            attrs[i] = attrs[i - n]
            if (links != null) links[i] = links[i - n]
            if (kp != null) kp[i] = kp[i - n]
            if (uc != null) uc[i] = uc[i - n]
        }
        clear(at, at + n, fillBg)
    }

    fun deleteChars(at: Int, count: Int, fillBg: Int) {
        if (at !in 0 until cols || count <= 0) return
        val n = count.coerceAtMost(cols - at)
        val links = linkIds
        val kp = kittyPlaceholders
        val uc = underlineColors
        for (i in at until cols - n) {
            codepoints[i] = codepoints[i + n]
            fg[i] = fg[i + n]
            bg[i] = bg[i + n]
            attrs[i] = attrs[i + n]
            if (links != null) links[i] = links[i + n]
            if (kp != null) kp[i] = kp[i + n]
            if (uc != null) uc[i] = uc[i + n]
        }
        clear(cols - n, cols, fillBg)
    }

    fun resize(newCols: Int) {
        if (newCols == cols) return
        val copyLen = minOf(cols, newCols)
        codepoints = IntArray(newCols) { if (it < copyLen) codepoints[it] else ' '.code }
        fg = IntArray(newCols) { if (it < copyLen) fg[it] else TerminalPalette.COLOR_DEFAULT }
        bg = IntArray(newCols) { if (it < copyLen) bg[it] else TerminalPalette.COLOR_DEFAULT }
        attrs = IntArray(newCols) { if (it < copyLen) attrs[it] else 0 }
        linkIds?.let { oldLinks ->
            linkIds = IntArray(newCols) { if (it < copyLen) oldLinks[it] else 0 }
        }
        kittyPlaceholders?.let { oldKp ->
            kittyPlaceholders = LongArray(newCols) { if (it < copyLen) oldKp[it] else 0L }
        }
        underlineColors?.let { oldUc ->
            underlineColors = IntArray(newCols) { if (it < copyLen) oldUc[it] else TerminalPalette.COLOR_DEFAULT }
        }
        cols = newCols
    }

    fun copyOf(): VtRow = VtRow(cols).also { dst ->
        System.arraycopy(codepoints, 0, dst.codepoints, 0, cols)
        System.arraycopy(fg, 0, dst.fg, 0, cols)
        System.arraycopy(bg, 0, dst.bg, 0, cols)
        System.arraycopy(attrs, 0, dst.attrs, 0, cols)
        linkIds?.let { srcLinks -> dst.linkIds = srcLinks.copyOf() }
        kittyPlaceholders?.let { srcKp -> dst.kittyPlaceholders = srcKp.copyOf() }
        underlineColors?.let { srcUc -> dst.underlineColors = srcUc.copyOf() }
        dst.wrapped = wrapped
    }

    fun toPlainString(): String {
        var lastNonSpace = cols - 1
        while (lastNonSpace >= 0 && codepoints[lastNonSpace] == ' '.code && (attrs[lastNonSpace] and CellAttr.WIDE_CONT) == 0) {
            lastNonSpace--
        }
        if (lastNonSpace < 0) return ""
        val sb = StringBuilder(lastNonSpace + 1)
        for (i in 0..lastNonSpace) {
            if ((attrs[i] and CellAttr.WIDE_CONT) != 0) continue
            val cp = codepoints[i]
            if (cp == VtKittyDiacritics.PLACEHOLDER_CP) continue
            if (cp in 0..0x10FFFF) sb.appendCodePoint(cp)
        }
        return sb.toString()
    }

    /** Preserves trailing spaces across intermediate auto-wrapped rows so words do not fuse on unwrap. */
    fun toRawWidthString(): String {
        val sb = StringBuilder(cols)
        for (i in 0 until cols) {
            if ((attrs[i] and CellAttr.WIDE_CONT) != 0) continue
            val cp = codepoints[i]
            if (cp == VtKittyDiacritics.PLACEHOLDER_CP) continue
            if (cp in 0..0x10FFFF) sb.appendCodePoint(cp)
        }
        return sb.toString()
    }
}

/** Contiguous ANSI-styled span within a logical line's [VtLogicalLine.text] (`[startChar..endChar)` UTF-16). */
data class VtStyledRun(
    val startChar: Int,
    val endChar: Int,
    val fg: Int,
    val bg: Int,
    val attrs: Int,
    val hyperlinkUri: String? = null,
)

/** A single unwrapped logical line spanning `[startVirtualRow..endVirtualRow]` in the terminal buffer. */
data class VtLogicalLine(
    val text: String,
    val startVirtualRow: Int,
    val endVirtualRow: Int,
    val runs: List<VtStyledRun> = emptyList(),
)

/** Frozen logical-line snapshot centered on a user's long-press row for native OS text selection & copy. */
data class VtLogicalTextSnapshot(
    val lines: List<VtLogicalLine>,
    val focusedLineIndex: Int,
    val visibleScreenText: String,
    val focusedHyperlinkUri: String? = null,
    val wasTruncated: Boolean = false,
)

/**
 * Immutable frame snapshot read by the 120Hz Compose Canvas renderer without holding the emulator lock.
 */
class VtSnapshot(
    val generation: Long,
    val cols: Int,
    val rows: Int,
    val lines: Array<VtRow>,
    val cursorRow: Int,
    val cursorCol: Int,
    val cursorVisible: Boolean,
    val isAlternateScreen: Boolean,
    val scrollbackSize: Int,
    val scrollOffset: Int,
    val title: String,
    val appCursorMode: Boolean,
    val bracketedPasteMode: Boolean,
    val mouseTrackingEnabled: Boolean = false,
    val mouseSgrMode: Boolean = false,
    val altScrollMode: Boolean = false,
)

object CharWidth {
    /** Fast East-Asian wide-character & emoji cell-width lookup (returns 0, 1, or 2). */
    fun wcwidth(cp: Int): Int {
        if (cp == 0) return 0
        if (cp < 32 || (cp in 0x7F..0x9F)) return 0
        // Combining marks
        if (cp in 0x0300..0x036F || cp in 0x1AB0..0x1AFF || cp in 0x1DC0..0x1DFF ||
            cp in 0x20D0..0x20FF || cp in 0xFE00..0xFE0F || cp in 0xFE20..0xFE2F ||
            cp == 0x200D
        ) return 0
        // Fast ASCII path
        if (cp < 0x1100) return 1
        // CJK, Hangul, Kana, Fullwidth, Emoji
        if (cp in 0x1100..0x115F ||
            cp == 0x2329 || cp == 0x232A ||
            cp in 0x2E80..0x303E ||
            cp in 0x3040..0xA4CF ||
            cp in 0xAC00..0xD7A3 ||
            cp in 0xF900..0xFAFF ||
            cp in 0xFE10..0xFE19 ||
            cp in 0xFE30..0xFE6F ||
            cp in 0xFF00..0xFF60 ||
            cp in 0xFFE0..0xFFE6 ||
            cp in 0x1F300..0x1FAFF ||
            cp in 0x20000..0x3FFFD
        ) return 2
        return 1
    }
}
