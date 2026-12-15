package dev.anywhere.app.ui.terminal

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.anywhere.core.vt.VtImageAsset
import dev.anywhere.core.vt.VtImageProtocol
import kotlinx.coroutines.launch

/**
 * Apple-style full-screen smoked-glass terminal image inspector:
 * - Pinch-to-zoom (1x–5x), smooth 2D pan, and double-tap spring zoom toggle (1x ↔ 2.5x)
 * - Displays image format, natural pixel resolution, protocol badge & optional filename
 * - One-tap Save to Gallery (MediaStore, zero runtime permissions on Android 10+) & System Share
 */
@Composable
fun TerminalImageLightbox(
    asset: VtImageAsset,
    imageCache: TerminalImageCache,
    onDismiss: () -> Unit,
    onShowToast: (String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var decoded by remember(asset.uid) { mutableStateOf(imageCache.peek(asset.uid)) }
    var saving by remember(asset.uid) { mutableStateOf(false) }

    val scale = remember(asset.uid) { Animatable(1f) }
    var offsetX by remember(asset.uid) { mutableFloatStateOf(0f) }
    var offsetY by remember(asset.uid) { mutableFloatStateOf(0f) }

    BackHandler { onDismiss() }

    LaunchedEffect(asset.uid) {
        val full = imageCache.decodeFullResolution(asset)
        if (full != null) decoded = full
    }

    val protoLabel = when (asset.protocol) {
        VtImageProtocol.KITTY -> "Kitty"
        VtImageProtocol.ITERM2 -> "iTerm2"
        VtImageProtocol.SIXEL -> "Sixel"
    }
    val fmtLabel = when (asset.mimeHint) {
        "image/png" -> "PNG"
        "image/jpeg" -> "JPEG"
        "image/gif" -> "GIF"
        "image/webp" -> "WebP"
        "image/bmp" -> "BMP"
        else -> protoLabel
    }
    val metaLine = buildString {
        if (!asset.fileName.isNullOrBlank()) {
            append(asset.fileName)
            append(" · ")
        }
        append(fmtLabel)
        append(" · ")
        append("${asset.widthPx}×${asset.heightPx}")
        if (fmtLabel != protoLabel) {
            append(" · ")
            append(protoLabel)
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.94f)),
    ) {
        // Zoomable / Pannable Image Surface
        Box(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(asset.uid) {
                    detectTapGestures(
                        onDoubleTap = {
                            scope.launch {
                                if (scale.value > 1.15f) {
                                    offsetX = 0f
                                    offsetY = 0f
                                    scale.animateTo(1f, spring(stiffness = 400f))
                                } else {
                                    scale.animateTo(2.5f, spring(stiffness = 400f))
                                }
                            }
                        },
                    )
                }
                .pointerInput(asset.uid) {
                    detectTransformGestures { _, pan, zoom, _ ->
                        val nextScale = (scale.value * zoom).coerceIn(1f, 5f)
                        scope.launch { scale.snapTo(nextScale) }
                        if (nextScale > 1.02f) {
                            val maxPanX = (size.width * (nextScale - 1f)) * 0.55f
                            val maxPanY = (size.height * (nextScale - 1f)) * 0.55f
                            offsetX = (offsetX + pan.x).coerceIn(-maxPanX, maxPanX)
                            offsetY = (offsetY + pan.y).coerceIn(-maxPanY, maxPanY)
                        } else {
                            offsetX = 0f
                            offsetY = 0f
                        }
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            val bmp = decoded?.bitmap
            if (bmp != null) {
                Image(
                    bitmap = bmp.asImageBitmap(),
                    contentDescription = metaLine,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(vertical = 72.dp, horizontal = 12.dp)
                        .graphicsLayer {
                            scaleX = scale.value
                            scaleY = scale.value
                            translationX = offsetX
                            translationY = offsetY
                        },
                )
            } else {
                CircularProgressIndicator(
                    modifier = Modifier.size(28.dp),
                    strokeWidth = 2.4.dp,
                    color = Color.White.copy(alpha = 0.8f),
                )
            }
        }

        // Top Bar: Metadata Pill + Close Button
        Row(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier
                    .weight(1f, fill = false)
                    .clip(CircleShape)
                    .background(Color(0xFF1A1D24).copy(alpha = 0.86f))
                    .border(0.7.dp, Color.White.copy(alpha = 0.14f), CircleShape)
                    .padding(horizontal = 12.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = metaLine,
                    color = Color.White.copy(alpha = 0.90f),
                    fontSize = 11.5.sp,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            Spacer(Modifier.weight(1f))

            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .background(Color(0xFF1A1D24).copy(alpha = 0.88f))
                    .border(0.7.dp, Color.White.copy(alpha = 0.16f), CircleShape)
                    .clickable { onDismiss() },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = "关闭预览",
                    tint = Color.White,
                    modifier = Modifier.size(18.dp),
                )
            }
        }

        // Bottom Liquid-Glass Action Pill: Save to Gallery & Share
        Row(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(bottom = 18.dp)
                .clip(CircleShape)
                .background(Color(0xFF1A1D24).copy(alpha = 0.90f))
                .border(0.8.dp, Color.White.copy(alpha = 0.15f), CircleShape)
                .padding(horizontal = 8.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                modifier = Modifier
                    .clip(CircleShape)
                    .clickable(enabled = !saving) {
                        saving = true
                        scope.launch {
                            val res = TerminalImageCache.saveToGallery(context, asset)
                            saving = false
                            res.onSuccess { name ->
                                onShowToast("已保存到相册：$name")
                            }.onFailure { err ->
                                onShowToast("保存失败：${err.message ?: "未知错误"}")
                            }
                        }
                    }
                    .padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (saving) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(14.dp),
                        strokeWidth = 1.6.dp,
                        color = Color.White,
                    )
                } else {
                    Icon(
                        imageVector = Icons.Rounded.Download,
                        contentDescription = "保存到相册",
                        tint = Color.White,
                        modifier = Modifier.size(16.dp),
                    )
                }
                Text(
                    text = if (saving) "保存中…" else "保存相册",
                    color = Color.White,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                )
            }

            Box(
                modifier = Modifier
                    .size(width = 0.8.dp, height = 18.dp)
                    .background(Color.White.copy(alpha = 0.16f)),
            )

            Row(
                modifier = Modifier
                    .clip(CircleShape)
                    .clickable {
                        scope.launch {
                            val res = TerminalImageCache.shareImage(context, asset)
                            res.onFailure { err ->
                                onShowToast("分享失败：${err.message ?: "未知错误"}")
                            }
                        }
                    }
                    .padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Share,
                    contentDescription = "分享图片",
                    tint = Color.White,
                    modifier = Modifier.size(16.dp),
                )
                Text(
                    text = "分享",
                    color = Color.White,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                )
            }
        }
    }
}
