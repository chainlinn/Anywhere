package dev.anywhere.app.ui.terminal

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.anywhere.app.R
import dev.anywhere.app.data.timeline.HeartbeatRow
import dev.anywhere.app.data.timeline.TerminalTimelineUi
import dev.anywhere.app.data.timeline.TimelineEngine
import dev.anywhere.app.ui.theme.LocalAnywhereColors
import dev.anywhere.app.ui.timeline.HeartbeatDayDividerRow
import dev.anywhere.app.ui.timeline.HeartbeatNowAnchorRow
import dev.anywhere.app.ui.timeline.HeartbeatSegmentRow
import dev.anywhere.app.ui.timeline.HeartbeatTurnNodeRow
import dev.anywhere.app.ui.timeline.HeartbeatWavyBreakRow
import dev.anywhere.app.ui.timeline.TimelineBriefCard
import dev.anywhere.app.ui.timeline.TimelineCandidateSheet
import dev.anywhere.app.ui.timeline.TimelineUnboundOrShellCard
import dev.anywhere.app.ui.timeline.copyTextToClipboard
import kotlinx.coroutines.delay

/**
 * In-terminal 1v1 Timeline peek overlay sharing the exact same Heartbeat & Brief components as Tab 0.
 */
@Composable
fun TerminalTimelineOverlay(
    terminalTitle: String,
    targetStatus: String,
    timeline: TerminalTimelineUi?,
    hasAiModel: Boolean,
    onClose: () -> Unit,
    onRefresh: (forceAi: Boolean) -> Unit,
    onPinSession: (path: String?) -> Unit,
    onShowToast: (String) -> Unit,
) {
    val c = LocalAnywhereColors.current
    val context = LocalContext.current
    var showCandidateSheet by remember { mutableStateOf(false) }
    var briefCollapsed by remember(timeline?.globalKey) { mutableStateOf(false) }
    var expandedToolIds by remember(timeline?.globalKey, timeline?.sessionId) { mutableStateOf(emptySet<String>()) }
    var expandedTextIds by remember(timeline?.globalKey, timeline?.sessionId) { mutableStateOf(emptySet<String>()) }
    var clockTickMs by remember { mutableLongStateOf(System.currentTimeMillis()) }

    BackHandler(onBack = onClose)

    // Gentle live heartbeat refresh while the in-terminal 1v1 Timeline overlay is open
    LaunchedEffect(timeline?.globalKey, targetStatus) {
        val intervalMs = if (targetStatus == "working" || targetStatus == "blocked" || targetStatus == "error") {
            4_500L
        } else {
            12_000L
        }
        while (true) {
            delay(intervalMs)
            clockTickMs = System.currentTimeMillis()
            onRefresh(false)
        }
    }

    val ui = timeline ?: TerminalTimelineUi(globalKey = "", isLoading = true)
    val isUnboundOrShell = ui.binding == "unbound" || ui.binding == "unsupported"
    val canPickCandidate = ui.candidates.isNotEmpty() || !ui.pinnedPath.isNullOrBlank()
    val rows = remember(ui.turns, targetStatus, ui.startedAtMs, clockTickMs) {
        if (isUnboundOrShell) emptyList()
        else TimelineEngine.buildReverseHeartbeatRows(
            turns = ui.turns,
            targetStatus = targetStatus,
            startedAtMs = ui.startedAtMs,
            nowMs = clockTickMs,
        )
    }

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = c.background,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding(),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(32.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(c.accent.copy(alpha = 0.14f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_timeline),
                        contentDescription = "会话脉络",
                        tint = c.accent,
                        modifier = Modifier.size(18.dp),
                    )
                }

                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = ui.sessionTitle.ifBlank { terminalTitle },
                            color = c.foreground,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        if (ui.sourceBadge.isNotEmpty()) {
                            Text(
                                text = ui.sourceBadge,
                                color = c.dim,
                                fontSize = 10.5.sp,
                                fontFamily = FontFamily.Monospace,
                            )
                        }
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        val bindingColor = when (ui.binding) {
                            "exact" -> c.done
                            "pinned" -> c.cyan
                            "inferred" -> c.accent
                            "unbound" -> c.working
                            "error" -> c.blocked
                            else -> c.dim
                        }
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .background(bindingColor.copy(alpha = 0.12f))
                                .clickable(enabled = canPickCandidate) { showCandidateSheet = true }
                                .padding(horizontal = 6.dp, vertical = 1.5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                text = TimelineEngine.formatBindingLabel(ui.binding, ui.bindingReason),
                                color = bindingColor,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Medium,
                            )
                            if (canPickCandidate) {
                                Icon(
                                    imageVector = Icons.Rounded.KeyboardArrowDown,
                                    contentDescription = "切换会话",
                                    tint = bindingColor,
                                    modifier = Modifier.size(12.dp),
                                )
                            }
                        }
                    }
                }

                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(CircleShape)
                        .background(c.surface)
                        .border(0.6.dp, c.border, CircleShape)
                        .clickable(enabled = !ui.isLoading) { onRefresh(false) },
                    contentAlignment = Alignment.Center,
                ) {
                    if (ui.isLoading) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(15.dp),
                            strokeWidth = 1.8.dp,
                            color = c.accent,
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Rounded.Refresh,
                            contentDescription = "刷新脉络",
                            tint = c.muted,
                            modifier = Modifier.size(17.dp),
                        )
                    }
                }

                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(CircleShape)
                        .background(c.surface)
                        .border(0.6.dp, c.border, CircleShape)
                        .clickable(onClick = onClose),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = "关闭脉络",
                        tint = c.foreground,
                        modifier = Modifier.size(17.dp),
                    )
                }
            }

            HorizontalDivider(thickness = 0.6.dp, color = c.border)

            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
            ) {
                if (!ui.errorText.isNullOrBlank()) {
                    item(key = "ov-error") {
                        Surface(
                            modifier = Modifier.padding(bottom = 8.dp),
                            shape = RoundedCornerShape(12.dp),
                            color = c.blocked.copy(alpha = 0.11f),
                            border = BorderStroke(0.5.dp, c.blocked.copy(alpha = 0.35f)),
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(ui.errorText, color = c.blocked, fontSize = 12.sp, modifier = Modifier.weight(1f))
                                Text(
                                    text = "重试",
                                    color = c.blocked,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(6.dp))
                                        .clickable { onRefresh(false) }
                                        .padding(horizontal = 8.dp, vertical = 3.dp),
                                )
                            }
                        }
                    }
                }

                if (isUnboundOrShell || (ui.brief == null && ui.turns.isEmpty())) {
                    item(key = "ov-fallback") {
                        TimelineUnboundOrShellCard(
                            ui = ui,
                            onSelectCandidate = { cand -> onPinSession(cand.path) },
                            onRetry = { onRefresh(false) },
                        )
                    }
                } else {
                    ui.brief?.let { brief ->
                        item(key = "ov-brief") {
                            Box(modifier = Modifier.padding(bottom = 8.dp)) {
                                TimelineBriefCard(
                                    brief = brief,
                                    artifacts = ui.artifacts,
                                    targetStatus = targetStatus,
                                    isAiRefreshing = ui.isAiRefreshing,
                                    hasAiModel = hasAiModel,
                                    collapsed = briefCollapsed,
                                    onToggleCollapse = { briefCollapsed = !briefCollapsed },
                                    onRefreshAi = { onRefresh(true) },
                                    onShowToast = onShowToast,
                                )
                            }
                        }
                    }

                    if (!ui.activeToolSummary.isNullOrBlank()) {
                        item(key = "ov-active-tool") {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(bottom = 8.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(c.working.copy(alpha = 0.11f))
                                    .border(0.5.dp, c.working.copy(alpha = 0.28f), RoundedCornerShape(10.dp))
                                    .padding(horizontal = 10.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(7.dp),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(6.5.dp)
                                        .clip(CircleShape)
                                        .background(c.working),
                                )
                                Text(
                                    text = "执行中 · ${ui.activeToolSummary}",
                                    color = c.foreground,
                                    fontSize = 11.5.sp,
                                    fontFamily = FontFamily.Monospace,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }

                    items(items = rows, key = { it.key }) { row ->
                        when (row) {
                            is HeartbeatRow.NowAnchor -> HeartbeatNowAnchorRow(row = row, targetStatus = targetStatus)
                            is HeartbeatRow.Segment -> HeartbeatSegmentRow(row = row)
                            is HeartbeatRow.WavyBreak -> HeartbeatWavyBreakRow(row = row)
                            is HeartbeatRow.DayDivider -> HeartbeatDayDividerRow(row = row)
                            is HeartbeatRow.TurnNode -> {
                                val t = row.turn
                                val tExp = t.id in expandedTextIds
                                val toolExp = t.id in expandedToolIds
                                HeartbeatTurnNodeRow(
                                    turn = t,
                                    isLast = row.isLast,
                                    textExpanded = tExp,
                                    toolsExpanded = toolExp,
                                    onToggleText = {
                                        expandedTextIds = if (tExp) expandedTextIds - t.id else expandedTextIds + t.id
                                    },
                                    onToggleTools = {
                                        expandedToolIds = if (toolExp) expandedToolIds - t.id else expandedToolIds + t.id
                                    },
                                    onCopyText = {
                                        copyTextToClipboard(context, "对话内容", t.fullText.ifBlank { t.text })
                                        onShowToast("已复制对话内容")
                                    },
                                )
                            }
                        }
                    }
                }

                item(key = "ov-spacer") { Spacer(Modifier.height(16.dp)) }
            }
        }
    }

    if (showCandidateSheet) {
        TimelineCandidateSheet(
            ui = ui,
            onDismiss = { showCandidateSheet = false },
            onSelectPath = onPinSession,
        )
    }
}
