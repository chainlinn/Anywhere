package dev.anywhere.app.ui.terminal

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Environment
import android.provider.MediaStore
import android.util.LruCache
import androidx.core.content.FileProvider
import dev.anywhere.core.vt.VtImageAsset
import dev.anywhere.core.vt.VtImageFormat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Collections

data class DecodedTerminalBitmap(
    val bitmap: Bitmap,
    val origWidthPx: Int,
    val origHeightPx: Int,
) {
    val scaleX: Float get() = if (origWidthPx > 0) bitmap.width.toFloat() / origWidthPx.toFloat() else 1f
    val scaleY: Float get() = if (origHeightPx > 0) bitmap.height.toFloat() / origHeightPx.toFloat() else 1f
}

/**
 * Hardware-friendly async Bitmap decode cache for 120Hz terminal Canvas rendering:
 * - Zero UI-thread decoding (dispatches to [Dispatchers.Default], invalidates DrawScope once ready)
 * - Automatic downsampling above [MAX_BITMAP_DIM] px to respect GPU texture limits & RAM budgets
 * - Bounded [LruCache] sized proportionally to heap (max 32 MiB)
 */
class TerminalImageCache {
    private val cacheKb: Int = run {
        val heapKb = (Runtime.getRuntime().maxMemory() / 1024L).toInt().coerceAtLeast(32 * 1024)
        (heapKb / 10).coerceIn(8 * 1024, 32 * 1024)
    }

    private val lru = object : LruCache<Long, DecodedTerminalBitmap>(cacheKb) {
        override fun sizeOf(key: Long, value: DecodedTerminalBitmap): Int =
            (value.bitmap.allocationByteCount / 1024).coerceAtLeast(1)
    }

    private val inFlight = Collections.synchronizedSet(HashSet<Long>())
    private val failed = Collections.synchronizedSet(HashSet<Long>())

    fun peek(uid: Long): DecodedTerminalBitmap? = lru.get(uid)

    fun isFailed(uid: Long): Boolean = uid in failed

    fun getOrDecodeAsync(
        asset: VtImageAsset,
        scope: CoroutineScope,
        onReady: () -> Unit,
    ): DecodedTerminalBitmap? {
        lru.get(asset.uid)?.let { return it }
        if (asset.uid in failed) return null
        if (!inFlight.add(asset.uid)) return null
        scope.launch(Dispatchers.Default) {
            try {
                val decoded = decodeAsset(asset, maxDim = MAX_BITMAP_DIM)
                if (decoded != null) {
                    lru.put(asset.uid, decoded)
                } else {
                    failed.add(asset.uid)
                }
            } catch (_: Throwable) {
                failed.add(asset.uid)
            } finally {
                inFlight.remove(asset.uid)
                withContext(Dispatchers.Main.immediate) {
                    onReady()
                }
            }
        }
        return null
    }

    suspend fun decodeFullResolution(asset: VtImageAsset): DecodedTerminalBitmap? =
        withContext(Dispatchers.Default) {
            lru.get(asset.uid)?.takeIf {
                it.bitmap.width >= it.origWidthPx && it.bitmap.height >= it.origHeightPx
            } ?: decodeAsset(asset, maxDim = MAX_FULLRES_DIM)
        }

    fun clear() {
        lru.evictAll()
        inFlight.clear()
        failed.clear()
    }

    companion object {
        private const val MAX_BITMAP_DIM = 2048
        private const val MAX_FULLRES_DIM = 4096

        fun decodeAsset(asset: VtImageAsset, maxDim: Int = MAX_BITMAP_DIM): DecodedTerminalBitmap? {
            return when (asset.format) {
                VtImageFormat.ENCODED -> decodeEncoded(asset, maxDim)
                VtImageFormat.RGBA_8888 -> decodeRawRgba(asset, maxDim)
                VtImageFormat.RGB_888 -> decodeRawRgb(asset, maxDim)
            }
        }

        private fun decodeEncoded(asset: VtImageAsset, maxDim: Int): DecodedTerminalBitmap? {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(asset.data, 0, asset.data.size, bounds)
            val srcW = bounds.outWidth.takeIf { it > 0 } ?: asset.widthPx
            val srcH = bounds.outHeight.takeIf { it > 0 } ?: asset.heightPx
            if (srcW <= 0 || srcH <= 0) return null

            var sample = 1
            while ((srcW / sample) > maxDim || (srcH / sample) > maxDim) {
                sample *= 2
            }
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val bmp = BitmapFactory.decodeByteArray(asset.data, 0, asset.data.size, opts) ?: return null
            return DecodedTerminalBitmap(bitmap = bmp, origWidthPx = srcW, origHeightPx = srcH)
        }

        private fun decodeRawRgba(asset: VtImageAsset, maxDim: Int): DecodedTerminalBitmap? {
            val w = asset.widthPx
            val h = asset.heightPx
            if (w <= 0 || h <= 0 || w.toLong() * h.toLong() * 4L > asset.data.size) return null
            val step = computeDownsampleStep(w, h, maxDim)
            val outW = ((w + step - 1) / step).coerceAtLeast(1)
            val outH = ((h + step - 1) / step).coerceAtLeast(1)
            val pixels = IntArray(outW * outH)
            val src = asset.data
            var dstIdx = 0
            var sy = 0
            while (sy < h && dstIdx < pixels.size) {
                val rowOff = sy * w
                var sx = 0
                while (sx < w && dstIdx < pixels.size) {
                    val off = (rowOff + sx) shl 2
                    val r = src[off].toInt() and 0xFF
                    val g = src[off + 1].toInt() and 0xFF
                    val b = src[off + 2].toInt() and 0xFF
                    val a = src[off + 3].toInt() and 0xFF
                    pixels[dstIdx++] = (a shl 24) or (r shl 16) or (g shl 8) or b
                    sx += step
                }
                sy += step
            }
            val bmp = Bitmap.createBitmap(pixels, outW, outH, Bitmap.Config.ARGB_8888)
            return DecodedTerminalBitmap(bitmap = bmp, origWidthPx = w, origHeightPx = h)
        }

        private fun decodeRawRgb(asset: VtImageAsset, maxDim: Int): DecodedTerminalBitmap? {
            val w = asset.widthPx
            val h = asset.heightPx
            if (w <= 0 || h <= 0 || w.toLong() * h.toLong() * 3L > asset.data.size) return null
            val step = computeDownsampleStep(w, h, maxDim)
            val outW = ((w + step - 1) / step).coerceAtLeast(1)
            val outH = ((h + step - 1) / step).coerceAtLeast(1)
            val pixels = IntArray(outW * outH)
            val src = asset.data
            var dstIdx = 0
            var sy = 0
            while (sy < h && dstIdx < pixels.size) {
                val rowOff = sy * w
                var sx = 0
                while (sx < w && dstIdx < pixels.size) {
                    val off = (rowOff + sx) * 3
                    val r = src[off].toInt() and 0xFF
                    val g = src[off + 1].toInt() and 0xFF
                    val b = src[off + 2].toInt() and 0xFF
                    pixels[dstIdx++] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                    sx += step
                }
                sy += step
            }
            val bmp = Bitmap.createBitmap(pixels, outW, outH, Bitmap.Config.ARGB_8888)
            return DecodedTerminalBitmap(bitmap = bmp, origWidthPx = w, origHeightPx = h)
        }

        private fun computeDownsampleStep(w: Int, h: Int, maxDim: Int): Int {
            var step = 1
            while ((w / step) > maxDim || (h / step) > maxDim) step *= 2
            return step
        }

        private fun exportToBytesAndMime(asset: VtImageAsset): Pair<ByteArray, Pair<String, String>>? {
            if (asset.format == VtImageFormat.ENCODED) {
                val mime = asset.mimeHint ?: "image/png"
                val ext = when (mime) {
                    "image/jpeg" -> "jpg"
                    "image/gif" -> "gif"
                    "image/webp" -> "webp"
                    "image/bmp" -> "bmp"
                    else -> "png"
                }
                return asset.data to (mime to ext)
            }
            val decoded = decodeAsset(asset, maxDim = MAX_FULLRES_DIM) ?: return null
            val baos = ByteArrayOutputStream(asset.widthPx * asset.heightPx)
            val ok = decoded.bitmap.compress(Bitmap.CompressFormat.PNG, 100, baos)
            decoded.bitmap.recycle()
            if (!ok) return null
            return baos.toByteArray() to ("image/png" to "png")
        }

        suspend fun saveToGallery(context: Context, asset: VtImageAsset): Result<String> =
            withContext(Dispatchers.IO) {
                runCatching {
                    val (bytes, meta) = exportToBytesAndMime(asset)
                        ?: error("图片编码失败")
                    val (mime, ext) = meta
                    val baseName = asset.fileName
                        ?.substringAfterLast('/')
                        ?.replace(Regex("[^A-Za-z0-9._-]"), "_")
                        ?.substringBeforeLast('.')
                        ?.takeIf { it.isNotBlank() }
                        ?: "anywhere_${System.currentTimeMillis()}"
                    val displayName = "$baseName.$ext"
                    val values = ContentValues().apply {
                        put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
                        put(MediaStore.Images.Media.MIME_TYPE, mime)
                        put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/Anywhere")
                        put(MediaStore.Images.Media.IS_PENDING, 1)
                    }
                    val resolver = context.contentResolver
                    val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                        ?: error("无法创建相册条目")
                    try {
                        resolver.openOutputStream(uri)?.use { out ->
                            out.write(bytes)
                            out.flush()
                        } ?: error("无法写入图片数据")
                        values.clear()
                        values.put(MediaStore.Images.Media.IS_PENDING, 0)
                        resolver.update(uri, values, null, null)
                        displayName
                    } catch (t: Throwable) {
                        resolver.delete(uri, null, null)
                        throw t
                    }
                }
            }

        suspend fun shareImage(context: Context, asset: VtImageAsset): Result<Unit> =
            withContext(Dispatchers.IO) {
                runCatching {
                    val (bytes, meta) = exportToBytesAndMime(asset)
                        ?: error("图片编码失败")
                    val (mime, ext) = meta
                    val dir = File(context.cacheDir, "shared_images").apply { mkdirs() }
                    // Prune old shared temp files cleanly
                    dir.listFiles()?.sortedByDescending { it.lastModified() }?.drop(8)?.forEach {
                        runCatching { it.delete() }
                    }
                    val baseName = asset.fileName
                        ?.substringAfterLast('/')
                        ?.replace(Regex("[^A-Za-z0-9._-]"), "_")
                        ?.substringBeforeLast('.')
                        ?.takeIf { it.isNotBlank() }
                        ?: "anywhere_terminal_${asset.uid}"
                    val outFile = File(dir, "$baseName.$ext")
                    outFile.writeBytes(bytes)
                    val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", outFile)
                    val intent = Intent(Intent.ACTION_SEND).apply {
                        type = mime
                        putExtra(Intent.EXTRA_STREAM, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    val chooser = Intent.createChooser(intent, "分享终端图片").apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    withContext(Dispatchers.Main) {
                        context.startActivity(chooser)
                    }
                }
            }
    }
}
