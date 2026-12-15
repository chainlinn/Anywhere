package dev.anywhere.app.ui.terminal

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.media.ExifInterface
import android.net.Uri
import android.provider.OpenableColumns
import dev.anywhere.core.vt.VtImageHeaderParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.roundToInt

data class PreparedTerminalImage(
    val fileName: String,
    val bytes: ByteArray,
    val widthPx: Int,
    val heightPx: Int,
    val mimeType: String,
)

/**
 * Prepares Android gallery / camera / clipboard image [Uri]s for zero-intrusion upload via `herdr-core` `terminal.put`:
 * - Fast lossless pass-through for already-compact PNG/JPEG/WebP/GIF with normal EXIF orientation
 * - Native Android API 29+ [ImageDecoder] hardware downsampling (max 1920px), automatic EXIF rotation
 *   correction, and HEIC/HEIF/AVIF transcoding into Agent-universal PNG/JPEG
 * - Strict size budgeting (<= 2.2 MiB local, <= 1.4 MiB federated 1/2-hop) so weak mobile links never timeout
 */
object TerminalImageSender {
    private const val MAX_DIMENSION_PX = 1920
    private const val PASSTHROUGH_MAX_LOCAL_BYTES = 1_200_000
    private const val PASSTHROUGH_MAX_REMOTE_BYTES = 900_000
    private const val TARGET_MAX_LOCAL_BYTES = 2_400_000
    private const val TARGET_MAX_REMOTE_BYTES = 1_500_000
    private const val PNG_LOSSLESS_CAP_BYTES = 1_600_000
    private const val HARD_READ_CAP_BYTES = 24 * 1024 * 1024

    suspend fun prepareImage(
        context: Context,
        uri: Uri,
        isFederatedRemote: Boolean,
    ): Result<PreparedTerminalImage> = withContext(Dispatchers.IO) {
        runCatching {
            val resolver = context.contentResolver
            val rawMime = resolver.getType(uri)?.lowercase()?.trim().orEmpty()
            val rawDisplayName = queryDisplayName(context, uri)
            val passthroughLimit = if (isFederatedRemote) PASSTHROUGH_MAX_REMOTE_BYTES else PASSTHROUGH_MAX_LOCAL_BYTES
            val targetMaxBytes = if (isFederatedRemote) TARGET_MAX_REMOTE_BYTES else TARGET_MAX_LOCAL_BYTES

            // 1. Check if we can do a zero-loss fast pass-through (compact PNG/JPEG/WebP/GIF, normal EXIF, <= 1920px)
            val agentFriendlyMime = rawMime in setOf("image/png", "image/jpeg", "image/webp", "image/gif")
            if (agentFriendlyMime) {
                val rawBytes = readBytesBounded(context, uri, passthroughLimit)
                if (rawBytes != null && rawBytes.isNotEmpty()) {
                    val header = VtImageHeaderParser.inspect(rawBytes)
                    val exifOk = if (rawMime == "image/jpeg" || rawMime == "image/webp") {
                        readExifNormal(context, uri)
                    } else {
                        true
                    }
                    if (header != null &&
                        exifOk &&
                        max(header.widthPx, header.heightPx) <= MAX_DIMENSION_PX
                    ) {
                        val ext = mimeToExtension(header.mime)
                        return@runCatching PreparedTerminalImage(
                            fileName = sanitizeUploadFileName(rawDisplayName, ext),
                            bytes = rawBytes,
                            widthPx = header.widthPx,
                            heightPx = header.heightPx,
                            mimeType = header.mime,
                        )
                    }
                }
            }

            // 2. Decode with Android API 29+ ImageDecoder (handles HEIC/HEIF/AVIF + auto EXIF rotation + hardware downscale)
            val source = ImageDecoder.createSource(resolver, uri)
            var outW = 0
            var outH = 0
            val bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val srcW = info.size.width.coerceAtLeast(1)
                val srcH = info.size.height.coerceAtLeast(1)
                val maxSide = max(srcW, srcH)
                if (maxSide > MAX_DIMENSION_PX) {
                    val scale = MAX_DIMENSION_PX.toFloat() / maxSide.toFloat()
                    outW = (srcW * scale).roundToInt().coerceAtLeast(1)
                    outH = (srcH * scale).roundToInt().coerceAtLeast(1)
                    decoder.setTargetSize(outW, outH)
                } else {
                    outW = srcW
                    outH = srcH
                }
            }

            try {
                val finalW = bitmap.width
                val finalH = bitmap.height
                val preferPng = rawMime == "image/png" || rawMime == "image/gif" || bitmap.hasAlpha()

                if (preferPng) {
                    val pngBuf = ByteArrayOutputStream(256 * 1024)
                    if (bitmap.compress(Bitmap.CompressFormat.PNG, 100, pngBuf) &&
                        pngBuf.size() <= minOf(PNG_LOSSLESS_CAP_BYTES, targetMaxBytes)
                    ) {
                        return@runCatching PreparedTerminalImage(
                            fileName = sanitizeUploadFileName(rawDisplayName, "png"),
                            bytes = pngBuf.toByteArray(),
                            widthPx = finalW,
                            heightPx = finalH,
                            mimeType = "image/png",
                        )
                    }
                }

                // High-legibility JPEG compression stepping down cleanly under targetMaxBytes
                val qualities = intArrayOf(88, 80, 72, 62)
                var bestBytes: ByteArray? = null
                for (q in qualities) {
                    val buf = ByteArrayOutputStream(192 * 1024)
                    if (bitmap.compress(Bitmap.CompressFormat.JPEG, q, buf)) {
                        val arr = buf.toByteArray()
                        bestBytes = arr
                        if (arr.size <= targetMaxBytes) break
                    }
                }
                val encoded = bestBytes ?: error("图片压缩失败")
                if (encoded.size > 7 * 1024 * 1024) {
                    error("压缩后图片仍超过 7 MB，请换一张较小的图片")
                }
                PreparedTerminalImage(
                    fileName = sanitizeUploadFileName(rawDisplayName, "jpg"),
                    bytes = encoded,
                    widthPx = finalW,
                    heightPx = finalH,
                    mimeType = "image/jpeg",
                )
            } finally {
                if (!bitmap.isRecycled) bitmap.recycle()
            }
        }
    }

    private fun queryDisplayName(context: Context, uri: Uri): String? =
        runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull()

    private fun readBytesBounded(context: Context, uri: Uri, maxBytes: Int): ByteArray? =
        runCatching {
            val limit = maxBytes.coerceAtMost(HARD_READ_CAP_BYTES)
            context.contentResolver.openInputStream(uri)?.use { input ->
                val out = ByteArrayOutputStream(minOf(limit, 128 * 1024))
                val buf = ByteArray(16 * 1024)
                var total = 0
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > limit) return null
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            }
        }.getOrNull()

    private fun readExifNormal(context: Context, uri: Uri): Boolean =
        runCatching {
            context.contentResolver.openInputStream(uri)?.use { input ->
                val exif = ExifInterface(input)
                val orientation = exif.getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL,
                )
                orientation == ExifInterface.ORIENTATION_NORMAL ||
                    orientation == ExifInterface.ORIENTATION_UNDEFINED
            } ?: true
        }.getOrDefault(true)

    private fun mimeToExtension(mime: String): String = when (mime) {
        "image/png" -> "png"
        "image/jpeg" -> "jpg"
        "image/webp" -> "webp"
        "image/gif" -> "gif"
        else -> "png"
    }

    internal fun sanitizeUploadFileName(
        rawName: String?,
        targetExt: String,
        fallbackSeed: Long = System.currentTimeMillis(),
    ): String {
        val ext = targetExt.trim().lowercase().removePrefix(".").ifBlank { "png" }
        val baseRaw = rawName
            ?.substringAfterLast('/')
            ?.substringAfterLast('\\')
            ?.substringBeforeLast('.')
            .orEmpty()
        val cleanBase = baseRaw
            .replace(Regex("[^A-Za-z0-9._-]+"), "_")
            .trim('_', '.', '-')
            .take(48)
        val stem = cleanBase.ifBlank { "photo_$fallbackSeed" }
        return "$stem.$ext"
    }

    internal fun formatInjectedPath(remotePath: String): String {
        val trimmed = remotePath.trim()
        if (trimmed.isEmpty()) return ""
        val safeUnquoted = Regex("^[A-Za-z0-9_./:@%+=,-]+$").matches(trimmed)
        return if (safeUnquoted) trimmed else "'" + trimmed.replace("'", "'\\''") + "'"
    }

    internal fun formatCompactBytes(bytes: Long): String {
        if (bytes < 1024L) return "${bytes} B"
        val kb = bytes / 1024.0
        if (kb < 1024.0) return "${kb.roundToInt()} KB"
        val mb = kb / 1024.0
        return String.format(java.util.Locale.US, "%.1f MB", mb)
    }
}
