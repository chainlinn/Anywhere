package dev.anywhere.app.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.anywhere.app.BuildConfig
import dev.anywhere.app.data.UpdateManager
import dev.anywhere.app.data.UpdateUiState
import dev.anywhere.app.ui.hosts.AppleGlassDialog
import dev.anywhere.app.ui.theme.LocalAnywhereColors

/**
 * Non-intrusive Apple Liquid Glass top pill notifying the user when a newer GitHub Release is available.
 */
@Composable
fun UpdateFloatingPill(
    visible: Boolean,
    tagLabel: String,
    onOpen: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = LocalAnywhereColors.current
    val fill = remember(c.isDark) {
        if (c.isDark) {
            Brush.verticalGradient(listOf(Color(0xF2252B36), Color(0xF5161A22)))
        } else {
            Brush.verticalGradient(listOf(Color(0xFAFFFFFF), Color(0xF4F2EFE9)))
        }
    }
    val rim = remember(c.isDark) {
        if (c.isDark) {
            Brush.verticalGradient(listOf(Color.White.copy(alpha = 0.24f), Color.White.copy(alpha = 0.05f)))
        } else {
            Brush.verticalGradient(listOf(Color.White, Color.Black.copy(alpha = 0.10f)))
        }
    }

    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(180)) + slideInVertically(tween(220)) { -it / 2 } + scaleIn(tween(220), initialScale = 0.95f),
        exit = fadeOut(tween(150)) + slideOutVertically(tween(150)) { -it / 2 },
        modifier = modifier,
    ) {
        Row(
            modifier = Modifier
                .shadow(
                    elevation = 14.dp,
                    shape = CircleShape,
                    ambientColor = Color.Black.copy(alpha = if (c.isDark) 0.65f else 0.14f),
                    spotColor = Color.Black.copy(alpha = if (c.isDark) 0.80f else 0.20f),
                )
                .clip(CircleShape)
                .background(fill)
                .border(0.8.dp, rim, CircleShape)
                .clickable { onOpen() }
                .padding(start = 12.dp, end = 6.dp, top = 7.dp, bottom = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(20.dp)
                    .clip(CircleShape)
                    .background(c.accent.copy(alpha = 0.18f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.ArrowUpward,
                    contentDescription = null,
                    tint = c.accent,
                    modifier = Modifier.size(13.dp),
                )
            }
            Text(
                text = "发现新版本 $tagLabel",
                color = c.foreground,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = "查看",
                color = c.accent,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Box(
                modifier = Modifier
                    .size(22.dp)
                    .clip(CircleShape)
                    .clickable { onDismiss() },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = "稍后提醒",
                    tint = c.dim,
                    modifier = Modifier.size(13.dp),
                )
            }
        }
    }
}

/**
 * Apple Liquid Glass modal dialog for viewing release notes, downloading with live progress,
 * verifying SHA-256 integrity, and launching the Android PackageInstaller.
 */
@Composable
fun UpdateGlassDialog(
    state: UpdateUiState,
    onDismiss: () -> Unit,
    onDownload: () -> Unit,
    onCancelDownload: () -> Unit,
    onInstall: () -> Unit,
    onSkipVersion: (String) -> Unit,
    onRetryCheck: () -> Unit,
) {
    val c = LocalAnywhereColors.current
    val manifest = state.activeManifest

    AppleGlassDialog(onDismissRequest = onDismiss) {
        when (state) {
            is UpdateUiState.Checking -> {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier.padding(vertical = 8.dp),
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(20.dp),
                        strokeWidth = 2.dp,
                        color = c.accent,
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("正在检查更新", color = c.foreground, fontSize = 15.5.sp, fontWeight = FontWeight.SemiBold)
                        Text(
                            "GitHub Releases · ${BuildConfig.GITHUB_REPO}",
                            color = c.dim,
                            fontSize = 11.5.sp,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                }
            }

            else -> {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(34.dp)
                            .clip(CircleShape)
                            .background(c.accent.copy(alpha = 0.16f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.ArrowUpward,
                            contentDescription = null,
                            tint = c.accent,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                        Text(
                            text = if (manifest != null) "新版本 ${manifest.displayTag}" else "软件更新",
                            color = c.foreground,
                            fontSize = 16.5.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        val sizePart = manifest?.sizeBytes?.let { UpdateManager.formatBytes(it) }.orEmpty()
                        val subtitle = buildString {
                            append("v${BuildConfig.VERSION_NAME}")
                            if (manifest != null) append(" → ${manifest.displayTag}")
                            if (sizePart.isNotEmpty()) append(" · $sizePart")
                        }
                        Text(
                            text = subtitle,
                            color = c.dim,
                            fontSize = 11.5.sp,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                }

                if (manifest != null && manifest.notes.isNotBlank()) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 170.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(c.surface.copy(alpha = if (c.isDark) 0.72f else 0.85f))
                            .border(0.6.dp, c.border, RoundedCornerShape(12.dp))
                            .verticalScroll(rememberScrollState())
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                    ) {
                        Text(
                            text = manifest.notes,
                            color = c.foreground.copy(alpha = 0.86f),
                            fontSize = 12.5.sp,
                            lineHeight = 18.5.sp,
                        )
                    }
                }

                when (state) {
                    is UpdateUiState.Downloading -> {
                        val smoothProgress by animateFloatAsState(
                            targetValue = state.progress.coerceIn(0f, 1f),
                            animationSpec = tween(durationMillis = 120),
                            label = "update-progress",
                        )
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            LinearProgressIndicator(
                                progress = { smoothProgress },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(5.dp)
                                    .clip(CircleShape),
                                color = c.accent,
                                trackColor = c.foreground.copy(alpha = 0.10f),
                                strokeCap = StrokeCap.Round,
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                val dlText = UpdateManager.formatBytes(state.downloadedBytes)
                                val totText = UpdateManager.formatBytes(state.totalBytes)
                                Text(
                                    text = if (totText.isNotEmpty()) "下载中 · $dlText / $totText" else "下载中…",
                                    color = c.muted,
                                    fontSize = 11.5.sp,
                                    fontFamily = FontFamily.Monospace,
                                )
                                Text(
                                    text = "${(smoothProgress * 100).toInt()}%",
                                    color = c.accent,
                                    fontSize = 11.5.sp,
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                        }

                        Spacer(Modifier.height(2.dp))
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(40.dp)
                                .clip(CircleShape)
                                .background(c.surface)
                                .border(0.75.dp, c.border, CircleShape)
                                .clickable { onCancelDownload() },
                            contentAlignment = Alignment.Center,
                        ) {
                            Text("取消下载", color = c.muted, fontSize = 13.5.sp, fontWeight = FontWeight.Medium)
                        }
                    }

                    is UpdateUiState.ReadyToInstall -> {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.VerifiedUser,
                                contentDescription = null,
                                tint = c.done,
                                modifier = Modifier.size(15.dp),
                            )
                            Text(
                                text = if (state.manifest.sha256.isNotBlank()) "SHA-256 完整性校验已通过" else "安装包已就绪",
                                color = c.done,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                            )
                        }
                        Spacer(Modifier.height(2.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .height(40.dp)
                                    .clip(CircleShape)
                                    .background(c.surface)
                                    .border(0.75.dp, c.border, CircleShape)
                                    .clickable { onDismiss() },
                                contentAlignment = Alignment.Center,
                            ) {
                                Text("稍后", color = c.muted, fontSize = 13.5.sp, fontWeight = FontWeight.Medium)
                            }
                            Box(
                                modifier = Modifier
                                    .weight(1.35f)
                                    .height(40.dp)
                                    .clip(CircleShape)
                                    .background(c.done)
                                    .clickable { onInstall() },
                                contentAlignment = Alignment.Center,
                            ) {
                                Text("安装更新", color = Color.White, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }

                    is UpdateUiState.Error -> {
                        Text(
                            text = state.message,
                            color = c.blocked,
                            fontSize = 12.5.sp,
                            lineHeight = 18.sp,
                        )
                        Spacer(Modifier.height(2.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .height(40.dp)
                                    .clip(CircleShape)
                                    .background(c.surface)
                                    .border(0.75.dp, c.border, CircleShape)
                                    .clickable { onDismiss() },
                                contentAlignment = Alignment.Center,
                            ) {
                                Text("关闭", color = c.muted, fontSize = 13.5.sp, fontWeight = FontWeight.Medium)
                            }
                            Box(
                                modifier = Modifier
                                    .weight(1.25f)
                                    .height(40.dp)
                                    .clip(CircleShape)
                                    .background(c.accent)
                                    .clickable {
                                        if (state.manifest != null) onDownload() else onRetryCheck()
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                Text("重试", color = c.accentForeground, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }

                    is UpdateUiState.Available -> {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .height(40.dp)
                                    .clip(CircleShape)
                                    .background(c.surface)
                                    .border(0.75.dp, c.border, CircleShape)
                                    .clickable { onDismiss() },
                                contentAlignment = Alignment.Center,
                            ) {
                                Text("稍后", color = c.muted, fontSize = 13.5.sp, fontWeight = FontWeight.Medium)
                            }
                            Box(
                                modifier = Modifier
                                    .weight(1.4f)
                                    .height(40.dp)
                                    .clip(CircleShape)
                                    .background(c.accent)
                                    .clickable { onDownload() },
                                contentAlignment = Alignment.Center,
                            ) {
                                Text("立即更新", color = c.accentForeground, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold)
                            }
                        }
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .clickable { onSkipVersion(state.manifest.versionName) }
                                .padding(vertical = 4.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text("忽略此版本", color = c.dim, fontSize = 12.sp)
                        }
                    }

                    else -> {
                        Text(
                            text = "当前版本 v${BuildConfig.VERSION_NAME} 已是最新。",
                            color = c.muted,
                            fontSize = 13.sp,
                        )
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(40.dp)
                                .clip(CircleShape)
                                .background(c.surface)
                                .border(0.75.dp, c.border, CircleShape)
                                .clickable { onDismiss() },
                            contentAlignment = Alignment.Center,
                        ) {
                            Text("知道了", color = c.foreground, fontSize = 13.5.sp, fontWeight = FontWeight.Medium)
                        }
                    }
                }
            }
        }
    }
}
