package dev.anywhere.core.vt

import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.LinkedHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.Inflater
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

enum class VtImageProtocol {
    KITTY,
    ITERM2,
    SIXEL,
}

enum class VtImageFormat {
    /** Compressed image bytes (PNG / JPEG / GIF / WebP / BMP) decoded lazily by platform codec. */
    ENCODED,
    /** Raw tightly-packed 32-bit RGBA bytes (`widthPx * heightPx * 4`). */
    RGBA_8888,
    /** Raw tightly-packed 24-bit RGB bytes (`widthPx * heightPx * 3`). */
    RGB_888,
}

/**
 * Immutable decoded or compressed image payload owned by a [VtImageStore].
 * Pure JVM (zero Android dependencies) so `core:vt` remains 100% JVM unit-testable.
 */
class VtImageAsset(
    val uid: Long,
    val kittyId: Int,
    val kittyNumber: Int,
    val protocol: VtImageProtocol,
    val format: VtImageFormat,
    val data: ByteArray,
    val widthPx: Int,
    val heightPx: Int,
    val fileName: String? = null,
    val mimeHint: String? = null,
) {
    val byteSize: Int get() = data.size
}

data class VtImagePlacement(
    val placementUid: Long,
    val assetUid: Long,
    val kittyImageId: Int = 0,
    val kittyPlacementId: Int = 0,
    val kittyNumber: Int = 0,
    val anchorAbsRow: Long,
    val startCol: Int,
    val cols: Int,
    val rows: Int,
    val cellOffsetX: Int = 0,
    val cellOffsetY: Int = 0,
    val srcX: Int = 0,
    val srcY: Int = 0,
    val srcW: Int = 0,
    val srcH: Int = 0,
    val preserveAspectRatio: Boolean = true,
    val zIndex: Int = 0,
    val isVirtual: Boolean = false,
)

/**
 * Resolved image placement intersecting a [VtViewportSlice], ready for 120Hz Canvas draw calls.
 * [topVirtualRow] is in the same `[0..totalLines)` virtual coordinate space as [VtViewportSlice.firstVirtualRow]
 * and may be `< firstVirtualRow` when the top edge of the image is scrolled partially above the viewport.
 */
data class VtImageViewportItem(
    val placementUid: Long,
    val asset: VtImageAsset,
    val topVirtualRow: Int,
    val startCol: Int,
    val cols: Int,
    val rows: Int,
    val cellOffsetX: Int = 0,
    val cellOffsetY: Int = 0,
    val srcX: Int = 0,
    val srcY: Int = 0,
    val srcW: Int = 0,
    val srcH: Int = 0,
    val preserveAspectRatio: Boolean = true,
    val zIndex: Int = 0,
)

data class VtImageHeaderMeta(
    val widthPx: Int,
    val heightPx: Int,
    val mime: String,
)

/**
 * Zero-dependency binary image header inspector (PNG, JPEG, GIF, WebP, BMP) so [VtEmulator] can compute
 * accurate cell geometry & cursor advancement on the JVM without waiting for Android Bitmap decoding.
 */
object VtImageHeaderParser {
    fun inspect(bytes: ByteArray): VtImageHeaderMeta? {
        if (bytes.size < 10) return null
        return parsePng(bytes)
            ?: parseJpeg(bytes)
            ?: parseGif(bytes)
            ?: parseWebp(bytes)
            ?: parseBmp(bytes)
    }

    private fun u8(b: ByteArray, idx: Int): Int = b[idx].toInt() and 0xFF
    private fun u16BE(b: ByteArray, idx: Int): Int = (u8(b, idx) shl 8) or u8(b, idx + 1)
    private fun u16LE(b: ByteArray, idx: Int): Int = u8(b, idx) or (u8(b, idx + 1) shl 8)
    private fun u32BE(b: ByteArray, idx: Int): Int =
        (u8(b, idx) shl 24) or (u8(b, idx + 1) shl 16) or (u8(b, idx + 2) shl 8) or u8(b, idx + 3)
    private fun u32LE(b: ByteArray, idx: Int): Int =
        u8(b, idx) or (u8(b, idx + 1) shl 8) or (u8(b, idx + 2) shl 16) or (u8(b, idx + 3) shl 24)

    private fun parsePng(b: ByteArray): VtImageHeaderMeta? {
        if (b.size < 24) return null
        if (u8(b, 0) != 0x89 || u8(b, 1) != 0x50 || u8(b, 2) != 0x4E || u8(b, 3) != 0x47) return null
        val w = u32BE(b, 16)
        val h = u32BE(b, 20)
        if (w <= 0 || h <= 0) return null
        return VtImageHeaderMeta(w, h, "image/png")
    }

    private fun parseJpeg(b: ByteArray): VtImageHeaderMeta? {
        if (b.size < 4 || u8(b, 0) != 0xFF || u8(b, 1) != 0xD8) return null
        var off = 2
        while (off + 4 < b.size) {
            if (u8(b, off) != 0xFF) {
                off++
                continue
            }
            while (off < b.size && u8(b, off) == 0xFF) off++
            if (off >= b.size) return null
            val marker = u8(b, off)
            off++
            if (marker == 0xD9 || marker == 0xDA) break
            if (marker == 0x01 || (marker in 0xD0..0xD8)) continue
            if (off + 2 > b.size) return null
            val segLen = u16BE(b, off)
            if (segLen < 2 || off + segLen > b.size) return null
            val isSof = (marker in 0xC0..0xC3) || (marker in 0xC5..0xC7) ||
                (marker in 0xC9..0xCB) || (marker in 0xCD..0xCF)
            if (isSof && segLen >= 7 && off + 7 <= b.size) {
                val h = u16BE(b, off + 3)
                val w = u16BE(b, off + 5)
                if (w > 0 && h > 0) return VtImageHeaderMeta(w, h, "image/jpeg")
            }
            off += segLen
        }
        return null
    }

    private fun parseGif(b: ByteArray): VtImageHeaderMeta? {
        if (b.size < 10) return null
        val hdr = String(b, 0, 6, Charsets.US_ASCII)
        if (hdr != "GIF87a" && hdr != "GIF89a") return null
        val w = u16LE(b, 6)
        val h = u16LE(b, 8)
        if (w <= 0 || h <= 0) return null
        return VtImageHeaderMeta(w, h, "image/gif")
    }

    private fun parseWebp(b: ByteArray): VtImageHeaderMeta? {
        if (b.size < 30) return null
        if (String(b, 0, 4, Charsets.US_ASCII) != "RIFF" || String(b, 8, 4, Charsets.US_ASCII) != "WEBP") return null
        return when (String(b, 12, 4, Charsets.US_ASCII)) {
            "VP8 " -> {
                val w = u16LE(b, 26) and 0x3FFF
                val h = u16LE(b, 28) and 0x3FFF
                if (w > 0 && h > 0) VtImageHeaderMeta(w, h, "image/webp") else null
            }
            "VP8L" -> {
                val bits = u32LE(b, 21)
                val w = (bits and 0x3FFF) + 1
                val h = ((bits ushr 14) and 0x3FFF) + 1
                if (w > 0 && h > 0) VtImageHeaderMeta(w, h, "image/webp") else null
            }
            "VP8X" -> {
                val w = (u8(b, 24) or (u8(b, 25) shl 8) or (u8(b, 26) shl 16)) + 1
                val h = (u8(b, 27) or (u8(b, 28) shl 8) or (u8(b, 29) shl 16)) + 1
                if (w > 0 && h > 0) VtImageHeaderMeta(w, h, "image/webp") else null
            }
            else -> null
        }
    }

    private fun parseBmp(b: ByteArray): VtImageHeaderMeta? {
        if (b.size < 26 || b[0] != 'B'.code.toByte() || b[1] != 'M'.code.toByte()) return null
        val w = u32LE(b, 18)
        val h = abs(u32LE(b, 22))
        if (w <= 0 || h <= 0) return null
        return VtImageHeaderMeta(w, h, "image/bmp")
    }
}

/**
 * Kitty Graphics Protocol Unicode Placeholder (`U+10EEEE`) diacritic-to-index lookup table.
 * Exact codepoint list from Kitty Graphics Protocol specification (row / col / ID-MSB encoding).
 */
object VtKittyDiacritics {
    const val PLACEHOLDER_CP: Int = 0x10EEEE
    const val UNSPECIFIED_COORD: Int = 0xFFFF

    private val DIACRITICS: IntArray = intArrayOf(
        0x0305, 0x030D, 0x030E, 0x0310, 0x0312, 0x033D, 0x033E, 0x033F,
        0x0346, 0x034A, 0x034B, 0x034C, 0x0350, 0x0351, 0x0352, 0x0357,
        0x035B, 0x0363, 0x0364, 0x0365, 0x0366, 0x0367, 0x0368, 0x0369,
        0x036A, 0x036B, 0x036C, 0x036D, 0x036E, 0x036F, 0x0483, 0x0484,
        0x0485, 0x0486, 0x0487, 0x0592, 0x0593, 0x0594, 0x0595, 0x0597,
        0x0598, 0x0599, 0x059C, 0x059D, 0x059E, 0x059F, 0x05A0, 0x05A1,
        0x05A8, 0x05A9, 0x05AB, 0x05AC, 0x05AF, 0x05C4, 0x0610, 0x0611,
        0x0612, 0x0613, 0x0614, 0x0615, 0x0616, 0x0617, 0x0657, 0x0658,
        0x0659, 0x065A, 0x065B, 0x065D, 0x065E, 0x06D6, 0x06D7, 0x06D8,
        0x06D9, 0x06DA, 0x06DB, 0x06DC, 0x06DF, 0x06E0, 0x06E1, 0x06E2,
        0x06E4, 0x06E7, 0x06E8, 0x06EB, 0x06EC, 0x0730, 0x0732, 0x0733,
        0x0735, 0x0736, 0x073A, 0x073D, 0x073F, 0x0740, 0x0741, 0x0743,
        0x0745, 0x0747, 0x0749, 0x074A, 0x07EB, 0x07EC, 0x07ED, 0x07EE,
        0x07EF, 0x07F0, 0x07F1, 0x07F3, 0x0816, 0x0817, 0x0818, 0x0819,
        0x081B, 0x081C, 0x081D, 0x081E, 0x081F, 0x0820, 0x0821, 0x0822,
        0x0823, 0x0825, 0x0826, 0x0827, 0x0829, 0x082A, 0x082B, 0x082C,
        0x082D, 0x0951, 0x0953, 0x0954, 0x0F82, 0x0F83, 0x0F86, 0x0F87,
        0x135D, 0x135E, 0x135F, 0x17DD, 0x193A, 0x1A17, 0x1A75, 0x1A76,
        0x1A77, 0x1A78, 0x1A79, 0x1A7A, 0x1A7B, 0x1A7C, 0x1B6B, 0x1B6D,
        0x1B6E, 0x1B6F, 0x1B70, 0x1B71, 0x1B72, 0x1B73, 0x1CD0, 0x1CD1,
        0x1CD2, 0x1CDA, 0x1CDB, 0x1CE0, 0x1DC0, 0x1DC1, 0x1DC3, 0x1DC4,
        0x1DC5, 0x1DC6, 0x1DC7, 0x1DC8, 0x1DC9, 0x1DCB, 0x1DCC, 0x1DD1,
        0x1DD2, 0x1DD3, 0x1DD4, 0x1DD5, 0x1DD6, 0x1DD7, 0x1DD8, 0x1DD9,
        0x1DDA, 0x1DDB, 0x1DDC, 0x1DDD, 0x1DDE, 0x1DDF, 0x1DE0, 0x1DE1,
        0x1DE2, 0x1DE3, 0x1DE4, 0x1DE5, 0x1DE6, 0x1DFE, 0x20D0, 0x20D1,
        0x20D4, 0x20D5, 0x20D6, 0x20D7, 0x20DB, 0x20DC, 0x20E1, 0x20E7,
        0x20E9, 0x20F0, 0x2CEF, 0x2CF0, 0x2CF1, 0x2DE0, 0x2DE1, 0x2DE2,
        0x2DE3, 0x2DE4, 0x2DE5, 0x2DE6, 0x2DE7, 0x2DE8, 0x2DE9, 0x2DEA,
        0x2DEB, 0x2DEC, 0x2DED, 0x2DEE, 0x2DEF, 0x2DF0, 0x2DF1, 0x2DF2,
        0x2DF3, 0x2DF4, 0x2DF5, 0x2DF6, 0x2DF7, 0x2DF8, 0x2DF9, 0x2DFA,
        0x2DFB, 0x2DFC, 0x2DFD, 0x2DFE, 0x2DFF, 0xA66F, 0xA67C, 0xA67D,
        0xA6F0, 0xA6F1, 0xA8E0, 0xA8E1, 0xA8E2, 0xA8E3, 0xA8E4, 0xA8E5,
        0xA8E6, 0xA8E7, 0xA8E8, 0xA8E9, 0xA8EA, 0xA8EB, 0xA8EC, 0xA8ED,
        0xA8EE, 0xA8EF, 0xA8F0, 0xA8F1, 0xAAB0, 0xAAB2, 0xAAB3, 0xAAB7,
        0xAAB8, 0xAABE, 0xAABF, 0xAAC1, 0xFE20, 0xFE21, 0xFE22, 0xFE23,
        0xFE24, 0xFE25, 0xFE26, 0x10A0F, 0x10A38, 0x1D185, 0x1D186, 0x1D187,
        0x1D188, 0x1D189, 0x1D1AA, 0x1D1AB, 0x1D1AC, 0x1D1AD, 0x1D242, 0x1D243,
        0x1D244,
    )

    private val INDEX_MAP: HashMap<Int, Int> = HashMap<Int, Int>(DIACRITICS.size * 2).apply {
        DIACRITICS.forEachIndexed { idx, cp -> put(cp, idx) }
    }

    fun indexOf(cp: Int): Int = INDEX_MAP[cp] ?: -1

    fun pack(row: Int, col: Int, msb: Int, count: Int): Long =
        (row.toLong() and 0xFFFFL) or
            ((col.toLong() and 0xFFFFL) shl 16) or
            ((msb.toLong() and 0xFFL) shl 32) or
            ((count.toLong() and 0x7L) shl 40)

    fun unpackRow(packed: Long): Int = (packed and 0xFFFFL).toInt()
    fun unpackCol(packed: Long): Int = ((packed ushr 16) and 0xFFFFL).toInt()
    fun unpackMsb(packed: Long): Int = ((packed ushr 32) and 0xFFL).toInt()
    fun unpackCount(packed: Long): Int = ((packed ushr 40) and 0x7L).toInt()
}

/**
 * Pure-Kotlin Sixel DCS decoder (`ESC P P1;P2;P3 q <data> ESC \`).
 * Supports RGB% (`#n;2;r;g;b`), HLS (`#n;1;h;l;s`), RLE repeats (`!<n><c>`), raster attributes (`"`),
 * graphics CR (`$`), graphics LF (`-`), and transparent/opaque backgrounds (`P2`).
 */
object VtSixelDecoder {
    private const val MAX_DIM = 2048
    private const val MAX_PIXELS = 2048 * 2048

    data class DecodedSixel(
        val widthPx: Int,
        val heightPx: Int,
        val rgbaBytes: ByteArray,
    )

    private val DEFAULT_PALETTE = intArrayOf(
        0x000000, 0x3333CC, 0xCC2121, 0x33CC33,
        0xCC33CC, 0x33CCCC, 0xCCCC33, 0x878787,
        0x424242, 0x545499, 0x994242, 0x549954,
        0x995499, 0x549999, 0x999954, 0xCCCCCC,
    )

    fun decode(params: String, data: ByteArray, defaultBgRgb: Int = 0x111317): DecodedSixel? {
        if (data.isEmpty()) return null
        val pList = if (params.isEmpty()) emptyList() else params.split(';').map { it.toIntOrNull() ?: 0 }
        val p2 = pList.getOrNull(1) ?: 0
        val transparentBg = (p2 == 1)

        val palette = IntArray(1024) { idx ->
            if (idx < DEFAULT_PALETTE.size) DEFAULT_PALETTE[idx] else 0xCCCCCC
        }

        // First pass: measure raster bounds & parse color definitions cleanly
        var rasterW = 0
        var rasterH = 0
        var maxX = 0
        var maxY = 0
        var cx = 0
        var cy = 0
        var i = 0
        val n = data.size

        fun readInt(): Int {
            var v = 0
            while (i < n) {
                val c = data[i].toInt() and 0xFF
                if (c in '0'.code..'9'.code) {
                    v = (v * 10 + (c - '0'.code)).coerceAtMost(100_000)
                    i++
                } else {
                    break
                }
            }
            return v
        }

        fun skipNumericParams() {
            while (i < n) {
                val c = data[i].toInt() and 0xFF
                if ((c in '0'.code..'9'.code) || c == ';'.code) i++ else break
            }
        }

        // Pass 1: find dimensions
        while (i < n) {
            val ch = data[i++].toInt() and 0xFF
            when (ch) {
                '"'.code -> {
                    val nums = ArrayList<Int>(4)
                    while (true) {
                        nums.add(readInt())
                        if (i < n && (data[i].toInt() and 0xFF) == ';'.code) i++ else break
                    }
                    if (nums.size >= 4 && nums[2] > 0 && nums[3] > 0) {
                        rasterW = nums[2].coerceAtMost(MAX_DIM)
                        rasterH = nums[3].coerceAtMost(MAX_DIM)
                    }
                }
                '#'.code -> skipNumericParams()
                '!'.code -> {
                    val count = readInt().coerceAtLeast(1)
                    if (i < n) {
                        val sc = data[i++].toInt() and 0xFF
                        if (sc in 0x3F..0x7E) {
                            cx = (cx + count).coerceAtMost(MAX_DIM)
                            if (cx > maxX) maxX = cx
                            if (cy + 6 > maxY) maxY = cy + 6
                        }
                    }
                }
                '$'.code -> cx = 0
                '-'.code -> {
                    cx = 0
                    cy = (cy + 6).coerceAtMost(MAX_DIM)
                }
                in 0x3F..0x7E -> {
                    cx = (cx + 1).coerceAtMost(MAX_DIM)
                    if (cx > maxX) maxX = cx
                    if (cy + 6 > maxY) maxY = cy + 6
                }
            }
        }

        val width = max(rasterW, maxX).coerceIn(0, MAX_DIM)
        val height = max(rasterH, maxY).coerceIn(0, MAX_DIM)
        if (width <= 0 || height <= 0 || width.toLong() * height.toLong() > MAX_PIXELS) return null

        val rgba = ByteArray(width * height * 4)
        if (!transparentBg) {
            val br = ((defaultBgRgb ushr 16) and 0xFF).toByte()
            val bg = ((defaultBgRgb ushr 8) and 0xFF).toByte()
            val bb = (defaultBgRgb and 0xFF).toByte()
            var p = 0
            while (p < rgba.size) {
                rgba[p] = br
                rgba[p + 1] = bg
                rgba[p + 2] = bb
                rgba[p + 3] = 0xFF.toByte()
                p += 4
            }
        }

        // Pass 2: rasterize sixel strips
        i = 0
        cx = 0
        cy = 0
        var activeColor = palette[0]

        fun paintStrip(bits: Int, count: Int) {
            if (bits == 0) {
                cx = (cx + count).coerceAtMost(MAX_DIM)
                return
            }
            val r = ((activeColor ushr 16) and 0xFF).toByte()
            val g = ((activeColor ushr 8) and 0xFF).toByte()
            val b = (activeColor and 0xFF).toByte()
            val xEnd = min(cx + count, width)
            for (bit in 0 until 6) {
                if ((bits and (1 shl bit)) == 0) continue
                val py = cy + bit
                if (py >= height) break
                val rowBase = py * width
                for (px in cx until xEnd) {
                    val off = (rowBase + px) shl 2
                    rgba[off] = r
                    rgba[off + 1] = g
                    rgba[off + 2] = b
                    rgba[off + 3] = 0xFF.toByte()
                }
            }
            cx = (cx + count).coerceAtMost(MAX_DIM)
        }

        while (i < n) {
            val ch = data[i++].toInt() and 0xFF
            when (ch) {
                '"'.code -> skipNumericParams()
                '#'.code -> {
                    val idx = readInt().coerceIn(0, palette.lastIndex)
                    if (i < n && (data[i].toInt() and 0xFF) == ';'.code) {
                        i++
                        val mode = readInt()
                        if (i < n && (data[i].toInt() and 0xFF) == ';'.code) i++
                        val c1 = readInt()
                        if (i < n && (data[i].toInt() and 0xFF) == ';'.code) i++
                        val c2 = readInt()
                        if (i < n && (data[i].toInt() and 0xFF) == ';'.code) i++
                        val c3 = readInt()
                        palette[idx] = when (mode) {
                            2 -> {
                                val r = (c1.coerceIn(0, 100) * 255 / 100)
                                val g = (c2.coerceIn(0, 100) * 255 / 100)
                                val b = (c3.coerceIn(0, 100) * 255 / 100)
                                (r shl 16) or (g shl 8) or b
                            }
                            1 -> hlsToRgb(c1, c2, c3)
                            else -> palette[idx]
                        }
                    }
                    activeColor = palette[idx]
                }
                '!'.code -> {
                    val count = readInt().coerceAtLeast(1)
                    if (i < n) {
                        val sc = data[i++].toInt() and 0xFF
                        if (sc in 0x3F..0x7E) paintStrip(sc - 0x3F, count)
                    }
                }
                '$'.code -> cx = 0
                '-'.code -> {
                    cx = 0
                    cy = (cy + 6).coerceAtMost(MAX_DIM)
                }
                in 0x3F..0x7E -> paintStrip(ch - 0x3F, 1)
            }
        }

        return DecodedSixel(widthPx = width, heightPx = height, rgbaBytes = rgba)
    }

    private fun hlsToRgb(hDeg: Int, lPct: Int, sPct: Int): Int {
        // VT340 Sixel HLS places Blue at 0°, Red at 120°, Green at 240°
        val h = (((hDeg + 240) % 360) + 360) % 360 / 360.0
        val l = lPct.coerceIn(0, 100) / 100.0
        val s = sPct.coerceIn(0, 100) / 100.0
        if (s == 0.0) {
            val g = (l * 255.0).roundToInt().coerceIn(0, 255)
            return (g shl 16) or (g shl 8) or g
        }
        val q = if (l < 0.5) l * (1.0 + s) else l + s - l * s
        val p = 2.0 * l - q
        fun hue2rgb(tRaw: Double): Int {
            var t = tRaw
            if (t < 0.0) t += 1.0
            if (t > 1.0) t -= 1.0
            val v = when {
                t < 1.0 / 6.0 -> p + (q - p) * 6.0 * t
                t < 0.5 -> q
                t < 2.0 / 3.0 -> p + (q - p) * (2.0 / 3.0 - t) * 6.0
                else -> p
            }
            return (v * 255.0).roundToInt().coerceIn(0, 255)
        }
        return (hue2rgb(h + 1.0 / 3.0) shl 16) or (hue2rgb(h) shl 8) or hue2rgb(h - 1.0 / 3.0)
    }
}

internal class PendingKittyTransfer(
    val params: Map<String, String>,
    val payload: ByteArrayOutputStream = ByteArrayOutputStream(8192),
)

/**
 * Bounded per-terminal image asset & placement store with LRU memory protection.
 * Tracks main-screen placements in invariant `absRow` coordinates, separate alt-screen placements,
 * Kitty `U=1` virtual placements, and in-flight multi-chunk Kitty transmissions (`m=1..0`).
 */
internal class VtImageStore {
    val assetsByUid = LinkedHashMap<Long, VtImageAsset>(16, 0.75f, true)
    val kittyIdToUid = HashMap<Int, Long>(16)
    val kittyNumberToUids = HashMap<Int, MutableList<Long>>(8)
    val mainPlacements = ArrayList<VtImagePlacement>(16)
    val altPlacements = ArrayList<VtImagePlacement>(8)
    val virtualPlacements = HashMap<Long, VtImagePlacement>(8)
    var pendingKitty: PendingKittyTransfer? = null
    private var totalImageBytes: Long = 0L

    fun putAsset(asset: VtImageAsset) {
        if (asset.byteSize > MAX_SINGLE_IMAGE_BYTES) return
        if (asset.kittyId > 0) {
            kittyIdToUid.remove(asset.kittyId)?.let { oldUid ->
                removeAssetOnly(oldUid)
            }
            kittyIdToUid[asset.kittyId] = asset.uid
        }
        if (asset.kittyNumber > 0) {
            kittyNumberToUids.getOrPut(asset.kittyNumber) { ArrayList(2) }.add(asset.uid)
        }
        assetsByUid[asset.uid] = asset
        totalImageBytes += asset.byteSize
        enforceBudget()
    }

    fun resolveKittyAsset(imageId: Int, imageNumber: Int): VtImageAsset? {
        if (imageId > 0) {
            val uid = kittyIdToUid[imageId] ?: return null
            return assetsByUid[uid]
        }
        if (imageNumber > 0) {
            val uid = kittyNumberToUids[imageNumber]?.lastOrNull() ?: return null
            return assetsByUid[uid]
        }
        return null
    }

    fun addPlacement(placement: VtImagePlacement, usingAlt: Boolean) {
        if (placement.isVirtual && placement.kittyImageId > 0) {
            virtualPlacements[virtualKey(placement.kittyImageId, placement.kittyPlacementId)] = placement
            return
        }
        val list = if (usingAlt) altPlacements else mainPlacements
        if (placement.kittyImageId > 0 && placement.kittyPlacementId > 0) {
            list.removeAll {
                it.kittyImageId == placement.kittyImageId && it.kittyPlacementId == placement.kittyPlacementId
            }
        }
        list.add(placement)
        while (list.size > MAX_PLACEMENTS_PER_SCREEN) {
            list.removeAt(0)
        }
    }

    fun pruneMainBefore(oldestKeptAbsRow: Long) {
        if (mainPlacements.isEmpty()) return
        val removed = mainPlacements.removeAll { (it.anchorAbsRow + it.rows) <= oldestKeptAbsRow }
        if (removed) gcUnreferencedNonKittyAssets()
    }

    fun clearVisiblePlacements(usingAlt: Boolean, screenTopAbsRow: Long) {
        if (usingAlt) {
            altPlacements.clear()
        } else {
            mainPlacements.removeAll { (it.anchorAbsRow + it.rows) > screenTopAbsRow }
        }
    }

    fun clearAll() {
        assetsByUid.clear()
        kittyIdToUid.clear()
        kittyNumberToUids.clear()
        mainPlacements.clear()
        altPlacements.clear()
        virtualPlacements.clear()
        pendingKitty = null
        totalImageBytes = 0L
    }

    fun deleteKitty(
        modeChar: Char,
        imageId: Int,
        imageNumber: Int,
        placementId: Int,
        xParam: Int,
        yParam: Int,
        zParam: Int,
        usingAlt: Boolean,
        screenTopAbsRow: Long,
        screenRows: Int,
        curRow: Int,
        curCol: Int,
    ) {
        val freeData = modeChar.isUpperCase()
        val mode = modeChar.lowercaseChar()
        val list = if (usingAlt) altPlacements else mainPlacements
        val screenBottomAbsRow = screenTopAbsRow + screenRows
        val cursorAbsRow = if (usingAlt) curRow.toLong() else screenTopAbsRow + curRow

        fun isVisible(p: VtImagePlacement): Boolean =
            usingAlt || (p.anchorAbsRow + p.rows > screenTopAbsRow && p.anchorAbsRow < screenBottomAbsRow)

        val touchedAssetUids = HashSet<Long>()
        val iter = list.iterator()
        while (iter.hasNext()) {
            val p = iter.next()
            val match = when (mode) {
                'a' -> isVisible(p)
                'i' -> imageId > 0 && p.kittyImageId == imageId && (placementId <= 0 || p.kittyPlacementId == placementId)
                'n' -> imageNumber > 0 && p.kittyNumber == imageNumber && (placementId <= 0 || p.kittyPlacementId == placementId)
                'p' -> {
                    val idOk = (imageId <= 0 || p.kittyImageId == imageId)
                    val pidOk = (placementId <= 0 || p.kittyPlacementId == placementId)
                    idOk && pidOk
                }
                'c' -> cursorAbsRow in p.anchorAbsRow until (p.anchorAbsRow + p.rows) &&
                    curCol in p.startCol until (p.startCol + p.cols)
                'r' -> {
                    val targetAbs = if (usingAlt) (yParam - 1).toLong() else screenTopAbsRow + (yParam - 1)
                    yParam > 0 && targetAbs in p.anchorAbsRow until (p.anchorAbsRow + p.rows)
                }
                'x' -> {
                    val targetCol = xParam - 1
                    xParam > 0 && targetCol in p.startCol until (p.startCol + p.cols)
                }
                'q' -> {
                    val targetAbs = if (usingAlt) (yParam - 1).toLong() else screenTopAbsRow + (yParam - 1)
                    val targetCol = xParam - 1
                    xParam > 0 && yParam > 0 &&
                        targetAbs in p.anchorAbsRow until (p.anchorAbsRow + p.rows) &&
                        targetCol in p.startCol until (p.startCol + p.cols)
                }
                'z' -> isVisible(p) && p.zIndex == zParam
                else -> false
            }
            if (match) {
                touchedAssetUids.add(p.assetUid)
                iter.remove()
            }
        }

        if (mode == 'a') {
            virtualPlacements.values.forEach { touchedAssetUids.add(it.assetUid) }
            if (freeData) virtualPlacements.clear()
        } else if (mode == 'i' && imageId > 0) {
            kittyIdToUid[imageId]?.let { touchedAssetUids.add(it) }
            virtualPlacements.entries.removeAll { (_, vp) ->
                vp.kittyImageId == imageId && (placementId <= 0 || vp.kittyPlacementId == placementId)
            }
        } else if (mode == 'n' && imageNumber > 0) {
            kittyNumberToUids[imageNumber]?.let { touchedAssetUids.addAll(it) }
        }

        if (freeData) {
            for (uid in touchedAssetUids) {
                if (!hasAnyPlacementFor(uid)) {
                    removeAssetOnly(uid)
                }
            }
        }
    }

    fun shiftPlacementsInRegion(usingAlt: Boolean, regionTopAbs: Long, regionBottomAbs: Long, deltaRows: Int) {
        val list = if (usingAlt) altPlacements else mainPlacements
        if (list.isEmpty()) return
        val iter = list.listIterator()
        while (iter.hasNext()) {
            val p = iter.next()
            if (p.anchorAbsRow in regionTopAbs..regionBottomAbs) {
                val moved = p.anchorAbsRow + deltaRows
                if (moved + p.rows <= regionTopAbs || moved > regionBottomAbs) {
                    iter.remove()
                } else {
                    iter.set(p.copy(anchorAbsRow = moved))
                }
            }
        }
    }

    fun hasAnyPlacementFor(assetUid: Long): Boolean {
        if (mainPlacements.any { it.assetUid == assetUid }) return true
        if (altPlacements.any { it.assetUid == assetUid }) return true
        if (virtualPlacements.values.any { it.assetUid == assetUid }) return true
        return false
    }

    fun snapshotCopy(): VtImageStore = VtImageStore().also { dst ->
        dst.assetsByUid.putAll(assetsByUid)
        dst.kittyIdToUid.putAll(kittyIdToUid)
        kittyNumberToUids.forEach { (k, v) -> dst.kittyNumberToUids[k] = ArrayList(v) }
        dst.mainPlacements.addAll(mainPlacements)
        dst.altPlacements.addAll(altPlacements)
        dst.virtualPlacements.putAll(virtualPlacements)
        dst.totalImageBytes = totalImageBytes
        pendingKitty?.let { pk ->
            val copy = PendingKittyTransfer(LinkedHashMap(pk.params))
            val b = pk.payload.toByteArray()
            copy.payload.write(b, 0, b.size)
            dst.pendingKitty = copy
        }
    }

    private fun removeAssetOnly(uid: Long) {
        val removed = assetsByUid.remove(uid) ?: return
        totalImageBytes = (totalImageBytes - removed.byteSize).coerceAtLeast(0L)
        if (removed.kittyId > 0 && kittyIdToUid[removed.kittyId] == uid) {
            kittyIdToUid.remove(removed.kittyId)
        }
        if (removed.kittyNumber > 0) {
            kittyNumberToUids[removed.kittyNumber]?.let { list ->
                list.remove(uid)
                if (list.isEmpty()) kittyNumberToUids.remove(removed.kittyNumber)
            }
        }
    }

    private fun gcUnreferencedNonKittyAssets() {
        val toRemove = ArrayList<Long>()
        for ((uid, asset) in assetsByUid) {
            if (asset.kittyId == 0 && !hasAnyPlacementFor(uid)) {
                toRemove.add(uid)
            }
        }
        for (uid in toRemove) removeAssetOnly(uid)
    }

    private fun enforceBudget() {
        while ((totalImageBytes > MAX_TOTAL_IMAGE_BYTES || assetsByUid.size > MAX_STORED_ASSETS) && assetsByUid.size > 1) {
            val oldestUid = assetsByUid.keys.firstOrNull() ?: break
            removeAssetOnly(oldestUid)
            mainPlacements.removeAll { it.assetUid == oldestUid }
            altPlacements.removeAll { it.assetUid == oldestUid }
            virtualPlacements.entries.removeAll { it.value.assetUid == oldestUid }
        }
    }

    companion object {
        const val MAX_SINGLE_IMAGE_BYTES = 12 * 1024 * 1024
        const val MAX_TOTAL_IMAGE_BYTES = 36L * 1024L * 1024L
        const val MAX_STORED_ASSETS = 64
        const val MAX_PLACEMENTS_PER_SCREEN = 128
        const val MAX_STREAM_GRAPHIC_BYTES = 16 * 1024 * 1024
        const val MAX_ZLIB_OUTPUT_BYTES = 24 * 1024 * 1024

        private val uidGen = AtomicLong(1L)
        fun nextUid(): Long = uidGen.getAndIncrement()

        fun virtualKey(kittyImageId: Int, kittyPlacementId: Int): Long =
            (kittyImageId.toLong() shl 32) or (kittyPlacementId.toLong() and 0xFFFF_FFFFL)

        fun decodeBase64Safe(raw: String): ByteArray? {
            if (raw.isEmpty()) return ByteArray(0)
            return runCatching {
                Base64.getMimeDecoder().decode(raw)
            }.getOrNull()
        }

        fun inflateZlibSafe(input: ByteArray): ByteArray? {
            if (input.isEmpty()) return ByteArray(0)
            val inflater = Inflater()
            return try {
                inflater.setInput(input)
                val out = ByteArrayOutputStream(min(input.size * 3, 256 * 1024))
                val buf = ByteArray(16 * 1024)
                var total = 0
                while (!inflater.finished()) {
                    val count = inflater.inflate(buf)
                    if (count == 0) {
                        if (inflater.needsInput() || inflater.needsDictionary()) break
                    } else {
                        total += count
                        if (total > MAX_ZLIB_OUTPUT_BYTES) return null
                        out.write(buf, 0, count)
                    }
                }
                out.toByteArray()
            } catch (_: Throwable) {
                null
            } finally {
                inflater.end()
            }
        }

        fun computeCells(
            srcW: Int,
            srcH: Int,
            reqCols: Int,
            reqRows: Int,
            cellW: Int,
            cellH: Int,
            termCols: Int,
            termRows: Int,
        ): Pair<Int, Int> {
            val cw = cellW.coerceAtLeast(4)
            val ch = cellH.coerceAtLeast(8)
            val sw = srcW.coerceAtLeast(1)
            val sh = srcH.coerceAtLeast(1)
            val maxC = termCols.coerceAtLeast(1)
            val maxR = (termRows * 4).coerceAtLeast(24)
            return when {
                reqCols > 0 && reqRows > 0 -> reqCols.coerceIn(1, maxC) to reqRows.coerceIn(1, maxR)
                reqCols > 0 -> {
                    val c = reqCols.coerceIn(1, maxC)
                    val r = ceil((c.toDouble() * cw * sh) / (sw.toDouble() * ch)).toInt().coerceIn(1, maxR)
                    c to r
                }
                reqRows > 0 -> {
                    val r = reqRows.coerceIn(1, maxR)
                    val c = ceil((r.toDouble() * ch * sw) / (sh.toDouble() * cw)).toInt().coerceIn(1, maxC)
                    c to r
                }
                else -> {
                    val rawC = ceil(sw.toDouble() / cw).toInt().coerceAtLeast(1)
                    val rawR = ceil(sh.toDouble() / ch).toInt().coerceAtLeast(1)
                    if (rawC <= maxC) {
                        rawC to rawR.coerceIn(1, maxR)
                    } else {
                        val c = maxC
                        val r = ceil((c.toDouble() * cw * sh) / (sw.toDouble() * ch)).toInt().coerceIn(1, maxR)
                        c to r
                    }
                }
            }
        }
    }
}
