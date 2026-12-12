package dev.anywhere.app.ui.timeline

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.NorthEast
import androidx.compose.material.icons.rounded.PushPin
import androidx.compose.material.icons.rounded.TrackChanges
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.anywhere.app.R
import dev.anywhere.app.data.timeline.HeartbeatRow
import dev.anywhere.app.data.timeline.HeartbeatSegmentKind
import dev.anywhere.app.data.timeline.TerminalTimelineUi
import dev.anywhere.app.data.timeline.TimelineArtifact
import dev.anywhere.app.data.timeline.TimelineBrief
import dev.anywhere.app.data.timeline.TimelineEngine
import dev.anywhere.app.data.timeline.TimelineSessionCandidate
import dev.anywhere.app.data.timeline.TimelineToolGroup
import dev.anywhere.app.data.timeline.TimelineTurn
import dev.anywhere.app.ui.theme.LocalAnywhereColors
import dev.anywhere.app.ui.theme.formatClock
import dev.anywhere.app.ui.theme.formatElapsed
import kotlinx.coroutines.delay

internal val HEARTBEAT_TIME_COL_W = 42.dp
internal val HEARTBEAT_RAIL_COL_W = 18.dp

/**
 * Collapsible Apple-refined 1v1 Session Brief Card with auto-cached AI digest & verified artifacts.
 */
@Composable
fun TimelineBriefCard(
    brief: TimelineBrief,
    artifacts: List<TimelineArtifact>,
    targetStatus: String,
    isAiRefreshing: Boolean,
    hasAiModel: Boolean,
    collapsed: Boolean,
    onToggleCollapse: () -> Unit,
    onRefreshAi: () -> Unit,
    onShowToast: (String) -> Unit,
) {
    val c = LocalAnywhereColors.current
    val context = LocalContext.current
    val isWorking = targetStatus == "working"
    var copiedKey by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(copiedKey) {
        if (copiedKey != null) {
            delay(1_600L)
            copiedKey = null
        }
    }

    val episodeHint = remember(brief.episodeStartTsMs, brief.episodeStartKnown, brief.focusSliced) {
        val now = System.currentTimeMillis()
        when {
            !brief.episodeStartKnown -> "阶段起点超出窗口"
            brief.focusSliced && brief.episodeStartTsMs > 0L -> "近期焦点 · ${formatElapsed(brief.episodeStartTsMs, now)}"
            brief.episodeStartTsMs > 0L && (now - brief.episodeStartTsMs) >= 60_000L -> "本阶段 · ${formatElapsed(brief.episodeStartTsMs, now)}"
            else -> ""
        }
    }

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = c.surface,
        border = BorderStroke(0.6.dp, if (brief.urgent) c.blocked.copy(alpha = 0.40f) else c.border),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = if (collapsed) 9.dp else 11.dp),
            verticalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            // Goal header row (tappable to collapse/expand)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onToggleCollapse),
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    modifier = Modifier
                        .padding(top = 1.dp)
                        .size(20.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(c.accent.copy(alpha = 0.16f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.TrackChanges,
                        contentDescription = null,
                        tint = c.accent,
                        modifier = Modifier.size(12.dp),
                    )
                }

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = brief.goal.ifBlank { "当前会话" },
                        color = c.foreground,
                        fontSize = 13.5.sp,
                        lineHeight = 18.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = if (collapsed) 1 else 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (collapsed) {
                        Text(
                            text = if (brief.urgent) brief.next else brief.now,
                            color = if (brief.urgent) c.blocked else c.muted,
                            fontSize = 11.5.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    } else if (episodeHint.isNotEmpty() || brief.isAiDigest || isAiRefreshing) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            if (episodeHint.isNotEmpty()) {
                                Text(
                                    text = episodeHint,
                                    color = c.dim,
                                    fontSize = 10.5.sp,
                                )
                            }
                            if (isAiRefreshing) {
                                Text(
                                    text = "✦ 提炼摘要…",
                                    color = c.accent,
                                    fontSize = 10.5.sp,
                                )
                            } else if (brief.isAiDigest) {
                                Text(
                                    text = if (brief.modelLabel.isNotBlank()) "✦ ${brief.modelLabel}" else "✦ 摘要",
                                    color = c.accent.copy(alpha = 0.88f),
                                    fontSize = 10.5.sp,
                                )
                            }
                        }
                    }
                }

                if (hasAiModel) {
                    Box(
                        modifier = Modifier
                            .size(24.dp)
                            .clip(RoundedCornerShape(6.dp))
                            .background(if (isAiRefreshing || brief.isAiDigest) c.accent.copy(alpha = 0.12f) else Color.Transparent)
                            .clickable(enabled = !isAiRefreshing, onClick = onRefreshAi),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (isAiRefreshing) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(12.dp),
                                strokeWidth = 1.6.dp,
                                color = c.accent,
                            )
                        } else {
                            Icon(
                                imageVector = Icons.Rounded.AutoAwesome,
                                contentDescription = "刷新 AI 摘要",
                                tint = if (brief.isAiDigest) c.accent else c.dim,
                                modifier = Modifier.size(13.dp),
                            )
                        }
                    }
                }

                Icon(
                    imageVector = if (collapsed) Icons.AutoMirrored.Rounded.KeyboardArrowRight else Icons.Rounded.KeyboardArrowDown,
                    contentDescription = if (collapsed) "展开简报" else "收起简报",
                    tint = c.dim,
                    modifier = Modifier
                        .padding(top = 3.dp)
                        .size(16.dp),
                )
            }

            // Expanded Now + Next + Verified Artifacts
            AnimatedVisibility(
                visible = !collapsed,
                enter = fadeIn() + expandVertically(),
                exit = fadeOut() + shrinkVertically(),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                    // Now row
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.Top,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .padding(top = 1.dp)
                                .size(20.dp)
                                .clip(RoundedCornerShape(6.dp))
                                .background((if (isWorking) c.working else c.done).copy(alpha = 0.16f)),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (isWorking) {
                                Box(
                                    modifier = Modifier
                                        .size(7.dp)
                                        .clip(CircleShape)
                                        .background(c.working),
                                )
                            } else {
                                Icon(
                                    imageVector = Icons.Rounded.Check,
                                    contentDescription = null,
                                    tint = c.done,
                                    modifier = Modifier.size(12.dp),
                                )
                            }
                        }
                        Text(
                            text = brief.now.ifBlank { "会话进行中" },
                            color = c.muted,
                            fontSize = 12.5.sp,
                            lineHeight = 18.sp,
                            modifier = Modifier.weight(1f),
                        )
                    }

                    // Next / Urgent row
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .then(
                                if (brief.urgent) {
                                    Modifier
                                        .clip(RoundedCornerShape(9.dp))
                                        .background(c.blocked.copy(alpha = 0.09f))
                                        .padding(horizontal = 6.dp, vertical = 5.dp)
                                } else {
                                    Modifier
                                },
                            ),
                        verticalAlignment = Alignment.Top,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .padding(top = 1.dp)
                                .size(20.dp)
                                .clip(RoundedCornerShape(6.dp))
                                .background(
                                    if (brief.urgent) c.blocked.copy(alpha = 0.18f) else c.foreground.copy(alpha = 0.07f),
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.NorthEast,
                                contentDescription = null,
                                tint = if (brief.urgent) c.blocked else c.muted,
                                modifier = Modifier.size(12.dp),
                            )
                        }
                        Text(
                            text = brief.next.ifBlank { "可继续下达指令" },
                            color = if (brief.urgent) c.blocked else c.foreground,
                            fontSize = 12.5.sp,
                            lineHeight = 18.sp,
                            fontWeight = if (brief.urgent) FontWeight.Medium else FontWeight.Normal,
                            modifier = Modifier.weight(1f),
                        )
                    }

                    // Verified Artifacts Strip inside Brief Card
                    if (artifacts.isNotEmpty()) {
                        HorizontalDivider(thickness = 0.5.dp, color = c.border.copy(alpha = 0.7f))
                        LazyRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            contentPadding = PaddingValues(vertical = 1.dp),
                        ) {
                            items(artifacts, key = { "${it.kind}:${it.value}" }) { art ->
                                val ck = "${art.kind}:${art.value}"
                                val isCopied = copiedKey == ck
                                val tint = when {
                                    isCopied -> c.done
                                    art.kind == "commit" -> c.accent
                                    art.kind == "url" -> c.cyan
                                    else -> c.foreground
                                }
                                val bg = when {
                                    isCopied -> c.done.copy(alpha = 0.14f)
                                    art.kind == "commit" -> c.accent.copy(alpha = 0.11f)
                                    else -> c.foreground.copy(alpha = 0.055f)
                                }
                                Row(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(7.dp))
                                        .background(bg)
                                        .clickable {
                                            if (art.kind == "url" &&
                                                (art.value.startsWith("http://") || art.value.startsWith("https://"))
                                            ) {
                                                runCatching {
                                                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(art.value)))
                                                }.onFailure {
                                                    copyTextToClipboard(context, "链接", art.value)
                                                    copiedKey = ck
                                                    onShowToast("已复制链接")
                                                }
                                            } else {
                                                val lbl = if (art.kind == "commit") "提交哈希" else "文件路径"
                                                copyTextToClipboard(context, lbl, art.value)
                                                copiedKey = ck
                                            }
                                        }
                                        .padding(horizontal = 8.dp, vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    when (art.kind) {
                                        "commit" -> Box(
                                            modifier = Modifier
                                                .size(5.dp)
                                                .clip(CircleShape)
                                                .background(tint),
                                        )
                                        "url" -> Icon(
                                            imageVector = Icons.Rounded.Link,
                                            contentDescription = null,
                                            tint = tint,
                                            modifier = Modifier.size(11.dp),
                                        )
                                        else -> Icon(
                                            imageVector = Icons.Rounded.Description,
                                            contentDescription = null,
                                            tint = c.muted,
                                            modifier = Modifier.size(11.dp),
                                        )
                                    }
                                    Text(
                                        text = if (isCopied) "已复制 ✓" else art.label,
                                        color = tint,
                                        fontSize = 11.sp,
                                        fontFamily = FontFamily.Monospace,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.widthIn(max = 175.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * Top live "Now" anchor for reverse-chronological Heartbeat Timeline.
 */
@Composable
fun HeartbeatNowAnchorRow(
    row: HeartbeatRow.NowAnchor,
    targetStatus: String,
) {
    val c = LocalAnywhereColors.current
    val statusColor = when (targetStatus) {
        "blocked", "error" -> c.blocked
        "working" -> c.working
        "done" -> c.done
        else -> c.accent
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 6.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = formatClock(row.nowMs),
            color = c.dim,
            fontSize = 10.5.sp,
            fontFamily = FontFamily.Monospace,
            textAlign = TextAlign.End,
            modifier = Modifier.width(HEARTBEAT_TIME_COL_W),
        )
        Box(
            modifier = Modifier.width(HEARTBEAT_RAIL_COL_W),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                modifier = Modifier
                    .size(15.dp)
                    .clip(CircleShape)
                    .background(statusColor.copy(alpha = 0.20f)),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .size(7.5.dp)
                        .clip(CircleShape)
                        .background(statusColor),
                )
            }
        }
        Row(
            modifier = Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = "Now",
                color = c.foreground,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.SemiBold,
            )
            if (row.spanSec >= 60) {
                Text(
                    text = "· ${TimelineEngine.formatIdleDuration(row.spanSec)}",
                    color = c.dim,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                )
            }
            if (row.turnsCount > 0) {
                Text(
                    text = "· ${row.turnsCount} 轮",
                    color = c.dim,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                )
            }
        }
    }
}

@Composable
fun HeartbeatSegmentRow(row: HeartbeatRow.Segment) {
    val c = LocalAnywhereColors.current
    val barWidth = if (row.kind == HeartbeatSegmentKind.IDLE) 1.5.dp else 2.5.dp
    val barColor = when (row.kind) {
        HeartbeatSegmentKind.BLOCKED -> c.blocked.copy(alpha = 0.85f)
        HeartbeatSegmentKind.WORKING -> c.accent.copy(alpha = 0.85f)
        HeartbeatSegmentKind.IDLE -> c.border.copy(alpha = 0.72f)
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(row.heightDp.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Spacer(Modifier.width(HEARTBEAT_TIME_COL_W))
        Box(
            modifier = Modifier
                .width(HEARTBEAT_RAIL_COL_W)
                .fillMaxHeight(),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                modifier = Modifier
                    .width(barWidth)
                    .fillMaxHeight()
                    .clip(CircleShape)
                    .background(barColor),
            )
        }
        Spacer(Modifier.weight(1f))
    }
}

@Composable
fun HeartbeatWavyBreakRow(row: HeartbeatRow.WavyBreak) {
    val c = LocalAnywhereColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(26.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = "(${row.label})",
            color = c.dim.copy(alpha = 0.85f),
            fontSize = 10.sp,
            fontFamily = FontFamily.Monospace,
            textAlign = TextAlign.End,
            modifier = Modifier.width(HEARTBEAT_TIME_COL_W),
        )
        Box(
            modifier = Modifier.width(HEARTBEAT_RAIL_COL_W),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_wave_break),
                contentDescription = "静默间隙 ${row.label}",
                tint = c.dim.copy(alpha = 0.70f),
                modifier = Modifier.size(width = 14.dp, height = 20.dp),
            )
        }
        Spacer(Modifier.weight(1f))
    }
}

@Composable
fun HeartbeatDayDividerRow(row: HeartbeatRow.DayDivider) {
    val c = LocalAnywhereColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Spacer(Modifier.width(HEARTBEAT_TIME_COL_W))
        Box(
            modifier = Modifier.width(HEARTBEAT_RAIL_COL_W),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                modifier = Modifier
                    .width(1.5.dp)
                    .height(14.dp)
                    .background(c.border.copy(alpha = 0.65f)),
            )
        }
        Text(
            text = row.label,
            color = c.dim,
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
        )
    }
}

/**
 * 3-column reverse-chronological turn node with inline expandable tool steps & copyable full text.
 */
@Composable
fun HeartbeatTurnNodeRow(
    turn: TimelineTurn,
    isLast: Boolean,
    textExpanded: Boolean,
    toolsExpanded: Boolean,
    onToggleText: () -> Unit,
    onToggleTools: () -> Unit,
    onCopyText: () -> Unit,
) {
    val c = LocalAnywhereColors.current
    val isUser = turn.role == "user"
    val isAsked = turn.kind == "asked"
    val hasError = turn.errorsCount > 0
    val hasTools = turn.toolsCount > 0
    val canExpandText = turn.fullText.length > turn.text.length + 10

    val roleLabel = when {
        isUser -> "我"
        isAsked -> "待确认"
        else -> "Agent"
    }
    val roleColor = when {
        isUser -> c.foreground
        isAsked || hasError -> c.blocked
        else -> c.muted
    }
    val toolsPillLabel = if (hasError) {
        if (toolsExpanded) "−${turn.toolsCount} · ${turn.errorsCount}错" else "+${turn.toolsCount} · ${turn.errorsCount}错"
    } else {
        if (toolsExpanded) "−${turn.toolsCount}" else "+${turn.toolsCount}"
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(IntrinsicSize.Min),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // Col 1: Monospace HH:mm
        Text(
            text = if (turn.tsMs > 0L) formatClock(turn.tsMs) else "",
            color = c.dim,
            fontSize = 10.5.sp,
            fontFamily = FontFamily.Monospace,
            textAlign = TextAlign.End,
            modifier = Modifier
                .width(HEARTBEAT_TIME_COL_W)
                .padding(top = 2.dp),
        )

        // Col 2: Continuous spine + semantic dot
        Column(
            modifier = Modifier
                .width(HEARTBEAT_RAIL_COL_W)
                .fillMaxHeight(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(
                modifier = Modifier
                    .width(1.5.dp)
                    .height(6.dp)
                    .background(c.border.copy(alpha = 0.65f)),
            )
            if (isUser) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(c.background)
                        .border(1.8.dp, c.foreground, CircleShape),
                )
            } else {
                Box(
                    modifier = Modifier
                        .size(if (isAsked || hasError) 8.dp else 7.5.dp)
                        .clip(CircleShape)
                        .background(if (isAsked || hasError) c.blocked else c.accent),
                )
            }
            if (!isLast) {
                Box(
                    modifier = Modifier
                        .width(1.5.dp)
                        .weight(1f)
                        .background(c.border.copy(alpha = 0.65f)),
                )
            }
        }

        // Col 3: Content column
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(bottom = 10.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = roleLabel,
                    color = roleColor,
                    fontSize = 12.sp,
                    fontWeight = if (isUser || isAsked) FontWeight.SemiBold else FontWeight.Medium,
                )
                if (turn.durationSec >= 8) {
                    Text(
                        text = TimelineEngine.formatIdleDuration(turn.durationSec),
                        color = c.dim,
                        fontSize = 10.5.sp,
                        fontFamily = FontFamily.Monospace,
                    )
                }
                Spacer(Modifier.weight(1f))
                if (hasTools) {
                    Box(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(
                                when {
                                    hasError -> c.blocked.copy(alpha = 0.15f)
                                    toolsExpanded -> c.selected
                                    else -> c.foreground.copy(alpha = 0.06f)
                                },
                            )
                            .clickable(onClick = onToggleTools)
                            .padding(horizontal = 7.dp, vertical = 2.dp),
                    ) {
                        Text(
                            text = toolsPillLabel,
                            color = when {
                                hasError -> c.blocked
                                toolsExpanded -> c.foreground
                                else -> c.muted
                            },
                            fontSize = 10.5.sp,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .clickable {
                        if (canExpandText) onToggleText() else onCopyText()
                    }
                    .padding(vertical = 1.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = if (textExpanded) turn.fullText.ifBlank { turn.text } else turn.text,
                    color = if (isUser) c.foreground else c.muted,
                    fontSize = 13.sp,
                    lineHeight = 19.sp,
                    maxLines = if (textExpanded) Int.MAX_VALUE else 4,
                    overflow = TextOverflow.Ellipsis,
                )
                if (textExpanded) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .background(c.surface)
                                .border(0.5.dp, c.border, RoundedCornerShape(6.dp))
                                .clickable(onClick = onCopyText)
                                .padding(horizontal = 7.dp, vertical = 3.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.ContentCopy,
                                contentDescription = "复制",
                                tint = c.muted,
                                modifier = Modifier.size(11.dp),
                            )
                            Text("复制", color = c.muted, fontSize = 10.5.sp)
                        }
                    }
                }
            }

            // Indented expandable tool step list
            AnimatedVisibility(
                visible = toolsExpanded && turn.tools.isNotEmpty(),
                enter = fadeIn() + expandVertically(),
                exit = fadeOut() + shrinkVertically(),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp)
                        .border(0.dp, Color.Transparent)
                        .background(c.surface.copy(alpha = 0.72f), RoundedCornerShape(9.dp))
                        .border(0.5.dp, c.border, RoundedCornerShape(9.dp))
                        .padding(horizontal = 9.dp, vertical = 7.dp),
                    verticalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    for (tg in turn.tools) {
                        ToolStepRow(tg = tg)
                    }
                }
            }
        }
    }
}

@Composable
private fun ToolStepRow(tg: TimelineToolGroup) {
    val c = LocalAnywhereColors.current
    val dotColor = when {
        tg.hasError -> c.blocked
        tg.category == "edit" -> c.accent
        tg.category == "exec" -> c.done
        else -> c.dim
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            modifier = Modifier
                .size(5.dp)
                .clip(CircleShape)
                .background(dotColor),
        )
        Text(
            text = tg.label,
            color = if (tg.hasError) c.blocked else if (tg.category == "read") c.dim else c.muted,
            fontSize = 11.sp,
            fontFamily = FontFamily.Monospace,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
    }
}

/**
 * Honest fallback card for plain shells (showing live 30-line screen tail) and unbound agents
 * (showing local-only candidate pin picker without ever guessing another window's session).
 */
@Composable
fun TimelineUnboundOrShellCard(
    ui: TerminalTimelineUi,
    onSelectCandidate: (TimelineSessionCandidate) -> Unit,
    onRetry: () -> Unit,
    onOpenTerminal: (() -> Unit)? = null,
) {
    val c = LocalAnywhereColors.current
    val isShell = ui.binding == "unsupported"
    val cands = if (!isShell) ui.candidates else emptyList()

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = c.surface,
        border = BorderStroke(0.6.dp, c.border),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 15.dp),
            verticalArrangement = Arrangement.spacedBy(9.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_timeline),
                    contentDescription = null,
                    tint = if (isShell) c.dim else c.working,
                    modifier = Modifier.size(16.dp),
                )
                Text(
                    text = when {
                        ui.isLoading -> "正在定位会话脉络…"
                        isShell -> "普通终端窗口"
                        ui.binding == "error" -> "读取会话脉络失败"
                        else -> "暂未绑定到 ${ui.sourceBadge.ifBlank { "Agent" }} 会话记录"
                    },
                    color = c.foreground,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }

            if (ui.isLoading) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(14.dp),
                        strokeWidth = 1.8.dp,
                        color = c.accent,
                    )
                    Text(
                        text = "正在以零侵入方式解析进程会话…",
                        color = c.dim,
                        fontSize = 12.sp,
                    )
                }
            } else if (isShell) {
                if (ui.screenTail.isNotBlank()) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(9.dp))
                            .background(c.background)
                            .border(0.5.dp, c.border, RoundedCornerShape(9.dp))
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                    ) {
                        Text(
                            text = ui.screenTail,
                            color = c.muted,
                            fontSize = 11.5.sp,
                            fontFamily = FontFamily.Monospace,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Text(
                    text = "结构化脉络自动支持 Antigravity、Claude Code 与 Pi 会话。",
                    color = c.dim,
                    fontSize = 12.sp,
                    lineHeight = 17.sp,
                )
                if (onOpenTerminal != null) {
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(9.dp))
                            .background(c.accent.copy(alpha = 0.13f))
                            .clickable(onClick = onOpenTerminal)
                            .padding(horizontal = 12.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
                            contentDescription = null,
                            tint = c.accent,
                            modifier = Modifier.size(13.dp),
                        )
                        Text("进入终端", color = c.accent, fontSize = 12.5.sp, fontWeight = FontWeight.Medium)
                    }
                }
            } else {
                Text(
                    text = if (cands.isNotEmpty()) {
                        "同目录存在多个并发会话，点选下方任一条即可本机固定关联（零侵入远端）。"
                    } else {
                        "未能唯一确认此窗口对应的会话记录（为避免串台，不会猜测其他窗口）。"
                    },
                    color = c.muted,
                    fontSize = 12.sp,
                    lineHeight = 17.5.sp,
                )

                if (cands.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        for (cand in cands) {
                            TimelineCandidateRow(
                                candidate = cand,
                                isSelected = cand.path == ui.pinnedPath,
                                onClick = { onSelectCandidate(cand) },
                            )
                        }
                    }
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(c.popover)
                            .border(0.6.dp, c.border, RoundedCornerShape(8.dp))
                            .clickable(onClick = onRetry)
                            .padding(horizontal = 11.dp, vertical = 6.dp),
                    ) {
                        Text("重新探测绑定", color = c.foreground, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                    }
                    if (ui.bindingReason.isNotBlank()) {
                        Text(
                            text = ui.bindingReason,
                            color = c.dim,
                            fontSize = 10.5.sp,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TimelineCandidateSheet(
    ui: TerminalTimelineUi,
    onDismiss: () -> Unit,
    onSelectPath: (String?) -> Unit,
) {
    val c = LocalAnywhereColors.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = c.popover,
        contentColor = c.foreground,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp, vertical = 6.dp)
                .navigationBarsPadding(),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "本机关联会话",
                        color = c.foreground,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = "仅在本机固定此窗口映射，不改动远端任何配置",
                        color = c.dim,
                        fontSize = 11.5.sp,
                    )
                }
                if (!ui.pinnedPath.isNullOrBlank()) {
                    Text(
                        text = "恢复自动",
                        color = c.accent,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(c.accent.copy(alpha = 0.12f))
                            .clickable {
                                onDismiss()
                                onSelectPath(null)
                            }
                            .padding(horizontal = 10.dp, vertical = 5.dp),
                    )
                }
            }

            if (ui.candidates.isEmpty()) {
                Text(
                    text = "当前工作区未发现其他候选会话记录。",
                    color = c.dim,
                    fontSize = 13.sp,
                    modifier = Modifier.padding(vertical = 12.dp),
                )
            } else {
                for (cand in ui.candidates) {
                    val isCurrent = cand.path == ui.pinnedPath || (ui.sessionId.isNotBlank() && cand.id == ui.sessionId)
                    TimelineCandidateRow(
                        candidate = cand,
                        isSelected = isCurrent,
                        onClick = {
                            onDismiss()
                            onSelectPath(cand.path)
                        },
                    )
                }
            }
            Spacer(Modifier.height(10.dp))
        }
    }
}

@Composable
fun TimelineCandidateRow(
    candidate: TimelineSessionCandidate,
    isSelected: Boolean,
    onClick: () -> Unit,
) {
    val c = LocalAnywhereColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(11.dp))
            .background(if (isSelected) c.accent.copy(alpha = 0.12f) else c.background)
            .border(
                width = 0.6.dp,
                color = if (isSelected) c.accent.copy(alpha = 0.45f) else c.border,
                shape = RoundedCornerShape(11.dp),
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 11.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        Icon(
            imageVector = if (isSelected) Icons.Rounded.Check else Icons.Rounded.PushPin,
            contentDescription = null,
            tint = if (isSelected) c.accent else c.dim,
            modifier = Modifier.size(15.dp),
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = candidate.title,
                color = c.foreground,
                fontSize = 13.sp,
                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = buildString {
                    append(candidate.id.take(12))
                    if (candidate.updatedAtMs > 0L) {
                        append(" · ")
                        append(formatElapsed(candidate.updatedAtMs))
                    }
                },
                color = c.dim,
                fontSize = 10.5.sp,
                fontFamily = FontFamily.Monospace,
            )
        }
    }
}

internal fun copyTextToClipboard(context: Context, label: String, text: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    cm?.setPrimaryClip(ClipData.newPlainText(label, text))
}
