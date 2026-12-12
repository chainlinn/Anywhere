package dev.anywhere.app.ui.terminal

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.PushPin
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Tag
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.anywhere.app.R
import dev.anywhere.app.data.timeline.TerminalTimelineUi
import dev.anywhere.app.data.timeline.TimelineArtifact
import dev.anywhere.app.data.timeline.TimelineBrief
import dev.anywhere.app.data.timeline.TimelineDisplayRow
import dev.anywhere.app.data.timeline.TimelineEngine
import dev.anywhere.app.data.timeline.TimelineSessionCandidate
import dev.anywhere.app.data.timeline.TimelineToolGroup
import dev.anywhere.app.data.timeline.TimelineTurn
import dev.anywhere.app.ui.theme.LocalAnywhereColors
import dev.anywhere.app.ui.theme.formatClock
import dev.anywhere.app.ui.theme.formatElapsed

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TerminalTimelineOverlay(
    terminalTitle: String,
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
    var expandedTurnIds by remember(timeline?.globalKey, timeline?.sessionId) {
        mutableStateOf(emptySet<String>())
    }

    BackHandler(onBack = onClose)

    val ui = timeline ?: TerminalTimelineUi(globalKey = "", isLoading = true)
    val rows = remember(ui.turns) {
        TimelineEngine.buildCompressedTimelineRows(ui.turns)
    }
    val canPickCandidate = ui.candidates.isNotEmpty() || !ui.pinnedPath.isNullOrBlank()

    fun copyToClipboard(label: String, text: String) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText(label, text))
        onShowToast("已复制 $label")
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
            // Top Chrome Bar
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
                            text = "会话脉络",
                            color = c.foreground,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                        )
                        if (ui.sourceBadge.isNotEmpty()) {
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(5.dp))
                                    .background(c.surface)
                                    .border(0.5.dp, c.border, RoundedCornerShape(5.dp))
                                    .padding(horizontal = 5.dp, vertical = 1.dp),
                            ) {
                                Text(
                                    text = ui.sourceBadge,
                                    color = c.muted,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Medium,
                                    fontFamily = FontFamily.Monospace,
                                )
                            }
                        }
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = ui.sessionTitle.ifBlank { terminalTitle },
                            color = c.dim,
                            fontSize = 11.5.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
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
                                .padding(horizontal = 6.dp, vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                text = TimelineEngine.formatBindingLabel(ui.binding, ui.bindingReason),
                                color = bindingColor,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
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

                // Refresh button
                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(CircleShape)
                        .background(c.surface)
                        .border(0.5.dp, c.border, CircleShape)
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

                // Close button
                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(CircleShape)
                        .background(c.surface)
                        .border(0.5.dp, c.border, CircleShape)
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

            HorizontalDivider(thickness = 0.5.dp, color = c.border)

            // Main scrollable body
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                // Error notice banner (non-fatal if cached turns exist)
                if (!ui.errorText.isNullOrBlank()) {
                    item(key = "error-banner") {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = c.blocked.copy(alpha = 0.11f),
                            border = BorderStroke(0.5.dp, c.blocked.copy(alpha = 0.35f)),
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 9.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    text = ui.errorText,
                                    color = c.blocked,
                                    fontSize = 12.sp,
                                    modifier = Modifier.weight(1f),
                                )
                                Text(
                                    text = "重试",
                                    color = c.blocked,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(6.dp))
                                        .clickable { onRefresh(false) }
                                        .padding(horizontal = 8.dp, vertical = 4.dp),
                                )
                            }
                        }
                    }
                }

                // AI / Local Session Brief Card
                if (ui.brief != null) {
                    item(key = "brief-card") {
                        SessionBriefCard(
                            brief = ui.brief,
                            isAiRefreshing = ui.isAiRefreshing,
                            hasAiModel = hasAiModel,
                            onRefreshAi = { onRefresh(true) },
                        )
                    }
                }

                // Active In-flight Tool Strip
                if (!ui.activeToolSummary.isNullOrBlank()) {
                    item(key = "active-tool") {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(c.accent.copy(alpha = 0.10f))
                                .border(0.5.dp, c.accent.copy(alpha = 0.25f), RoundedCornerShape(10.dp))
                                .padding(horizontal = 11.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(7.dp)
                                    .clip(CircleShape)
                                    .background(c.accent),
                            )
                            Text(
                                text = "正在执行 · ${ui.activeToolSummary}",
                                color = c.foreground,
                                fontSize = 12.sp,
                                fontFamily = FontFamily.Monospace,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }

                // Verified Artifacts Capsule Strip
                if (ui.artifacts.isNotEmpty()) {
                    item(key = "artifacts-strip") {
                        ArtifactsStrip(
                            artifacts = ui.artifacts,
                            onArtifactClick = { art ->
                                if (art.kind == "url" && (art.value.startsWith("http://") || art.value.startsWith("https://"))) {
                                    runCatching {
                                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(art.value)))
                                    }.onFailure {
                                        copyToClipboard("链接", art.value)
                                    }
                                } else {
                                    copyToClipboard(
                                        label = if (art.kind == "commit") "提交哈希" else "文件路径",
                                        text = art.value,
                                    )
                                }
                            },
                        )
                    }
                }

                // Unbound / Unsupported / Loading empty states
                if (rows.isEmpty()) {
                    item(key = "empty-state") {
                        TimelineEmptyStateCard(
                            ui = ui,
                            onSelectCandidate = { cand -> onPinSession(cand.path) },
                            onRetry = { onRefresh(false) },
                        )
                    }
                } else {
                    items(items = rows, key = { it.key }) { row ->
                        when (row) {
                            is TimelineDisplayRow.DayHeader -> DayHeaderRow(label = row.label)
                            is TimelineDisplayRow.IdleBreak -> IdleBreakRow(label = row.label)
                            is TimelineDisplayRow.TurnItem -> {
                                val turn = row.turn
                                val isExpanded = turn.id in expandedTurnIds
                                TimelineTurnCard(
                                    turn = turn,
                                    expanded = isExpanded,
                                    onToggleExpand = {
                                        expandedTurnIds = if (isExpanded) {
                                            expandedTurnIds - turn.id
                                        } else {
                                            expandedTurnIds + turn.id
                                        }
                                    },
                                    onCopyText = { copyToClipboard("对话内容", turn.fullText.ifBlank { turn.text }) },
                                )
                            }
                        }
                    }
                }

                item(key = "bottom-spacer") {
                    Spacer(Modifier.height(16.dp))
                }
            }
        }
    }

    // Local Candidate Pin Picker Sheet
    if (showCandidateSheet) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { showCandidateSheet = false },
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
                    Column {
                        Text(
                            text = "本地关联会话",
                            color = c.foreground,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = "仅在手机端本地固定映射，不修改远端任何配置",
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
                                    showCandidateSheet = false
                                    onPinSession(null)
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
                        val isCurrent = cand.path == ui.pinnedPath || cand.id == ui.sessionId
                        CandidateRow(
                            candidate = cand,
                            isSelected = isCurrent,
                            onClick = {
                                showCandidateSheet = false
                                onPinSession(cand.path)
                            },
                        )
                    }
                }

                Spacer(Modifier.height(10.dp))
            }
        }
    }
}

@Composable
private fun SessionBriefCard(
    brief: TimelineBrief,
    isAiRefreshing: Boolean,
    hasAiModel: Boolean,
    onRefreshAi: () -> Unit,
) {
    val c = LocalAnywhereColors.current
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = c.surface,
        border = BorderStroke(0.5.dp, if (brief.urgent) c.working.copy(alpha = 0.42f) else c.border),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.AutoAwesome,
                        contentDescription = null,
                        tint = if (brief.isAiDigest) c.accent else c.dim,
                        modifier = Modifier.size(13.dp),
                    )
                    Text(
                        text = if (brief.isAiDigest) {
                            if (brief.modelLabel.isNotBlank()) "AI 简报 · ${brief.modelLabel}" else "AI 简报"
                        } else {
                            "会话简报"
                        },
                        color = if (brief.isAiDigest) c.accent else c.dim,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                    )
                }

                if (hasAiModel) {
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(c.popover)
                            .border(0.5.dp, c.border, RoundedCornerShape(8.dp))
                            .clickable(enabled = !isAiRefreshing, onClick = onRefreshAi)
                            .padding(horizontal = 8.dp, vertical = 3.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        if (isAiRefreshing) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(11.dp),
                                strokeWidth = 1.5.dp,
                                color = c.accent,
                            )
                            Text("提炼中", color = c.dim, fontSize = 10.5.sp)
                        } else {
                            Icon(
                                imageVector = Icons.Rounded.Refresh,
                                contentDescription = "刷新 AI 简报",
                                tint = c.muted,
                                modifier = Modifier.size(12.dp),
                            )
                            Text("AI 提炼", color = c.muted, fontSize = 10.5.sp)
                        }
                    }
                }
            }

            if (brief.goal.isNotBlank()) {
                BriefLineRow(label = "目标", text = brief.goal, urgent = false)
            }
            if (brief.now.isNotBlank()) {
                BriefLineRow(label = "进展", text = brief.now, urgent = false)
            }
            if (brief.next.isNotBlank()) {
                BriefLineRow(label = "下一步", text = brief.next, urgent = brief.urgent)
            }
        }
    }
}

@Composable
private fun BriefLineRow(
    label: String,
    text: String,
    urgent: Boolean,
) {
    val c = LocalAnywhereColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(
                if (urgent) {
                    Modifier
                        .clip(RoundedCornerShape(9.dp))
                        .background(c.working.copy(alpha = 0.13f))
                        .padding(horizontal = 8.dp, vertical = 5.dp)
                } else {
                    Modifier
                },
            ),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = label,
            color = if (urgent) c.working else c.dim,
            fontSize = 11.5.sp,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.width(40.dp),
        )
        Text(
            text = text,
            color = if (urgent) c.foreground else c.muted,
            fontSize = 13.sp,
            lineHeight = 18.sp,
            fontWeight = if (urgent) FontWeight.Medium else FontWeight.Normal,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun ArtifactsStrip(
    artifacts: List<TimelineArtifact>,
    onArtifactClick: (TimelineArtifact) -> Unit,
) {
    val c = LocalAnywhereColors.current
    LazyRow(
        horizontalArrangement = Arrangement.spacedBy(7.dp),
        contentPadding = PaddingValues(vertical = 2.dp),
    ) {
        items(artifacts, key = { "${it.kind}:${it.value}" }) { art ->
            val tint = when (art.kind) {
                "commit" -> c.done
                "url" -> c.cyan
                else -> c.muted
            }
            val icon = when (art.kind) {
                "commit" -> Icons.Rounded.Tag
                "url" -> Icons.Rounded.Link
                else -> Icons.Rounded.Description
            }
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .background(c.surface)
                    .border(0.5.dp, c.border, RoundedCornerShape(10.dp))
                    .clickable { onArtifactClick(art) }
                    .padding(horizontal = 9.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = tint,
                    modifier = Modifier.size(13.dp),
                )
                Text(
                    text = art.label,
                    color = c.foreground,
                    fontSize = 11.5.sp,
                    fontFamily = if (art.kind == "commit") FontFamily.Monospace else FontFamily.Default,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun DayHeaderRow(label: String) {
    val c = LocalAnywhereColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        HorizontalDivider(modifier = Modifier.weight(1f), thickness = 0.5.dp, color = c.border)
        Text(
            text = label,
            color = c.dim,
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
        )
        HorizontalDivider(modifier = Modifier.weight(1f), thickness = 0.5.dp, color = c.border)
    }
}

@Composable
private fun IdleBreakRow(label: String) {
    val c = LocalAnywhereColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(99.dp))
                .background(c.surface.copy(alpha = 0.85f))
                .padding(horizontal = 10.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_wave_break),
                contentDescription = null,
                tint = c.dim,
                modifier = Modifier.size(width = 18.dp, height = 10.dp),
            )
            Text(
                text = "静默 $label",
                color = c.dim,
                fontSize = 10.5.sp,
                fontFamily = FontFamily.Monospace,
            )
        }
    }
}

@Composable
private fun TimelineTurnCard(
    turn: TimelineTurn,
    expanded: Boolean,
    onToggleExpand: () -> Unit,
    onCopyText: () -> Unit,
) {
    val c = LocalAnywhereColors.current
    val isUser = turn.role == "user"
    val dotColor = when {
        isUser -> c.accent
        turn.errorsCount > 0 -> c.blocked
        turn.kind == "asked" -> c.working
        else -> c.done
    }
    val hasMoreDetail = turn.tools.isNotEmpty() || turn.fullText.length > turn.text.length + 6

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // Minimal spine dot
        Column(
            modifier = Modifier
                .padding(top = 12.dp)
                .width(10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(dotColor),
            )
        }

        Surface(
            modifier = Modifier
                .weight(1f)
                .clip(RoundedCornerShape(14.dp))
                .clickable(onClick = onToggleExpand),
            shape = RoundedCornerShape(14.dp),
            color = if (isUser) c.accent.copy(alpha = 0.08f) else c.surface,
            border = BorderStroke(
                width = 0.5.dp,
                color = when {
                    turn.errorsCount > 0 -> c.blocked.copy(alpha = 0.35f)
                    turn.kind == "asked" -> c.working.copy(alpha = 0.35f)
                    isUser -> c.accent.copy(alpha = 0.22f)
                    else -> c.border
                },
            ),
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = if (isUser) "指令" else "Agent",
                            color = dotColor,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        if (turn.kind == "asked") {
                            Text(
                                text = "待确认",
                                color = c.working,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Medium,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(5.dp))
                                    .background(c.working.copy(alpha = 0.14f))
                                    .padding(horizontal = 5.dp, vertical = 1.dp),
                            )
                        }
                        if (turn.toolsCount > 0) {
                            Text(
                                text = "${turn.toolsCount} 工具",
                                color = c.dim,
                                fontSize = 10.5.sp,
                                fontFamily = FontFamily.Monospace,
                            )
                        }
                        if (turn.errorsCount > 0) {
                            Text(
                                text = "${turn.errorsCount} 异常",
                                color = c.blocked,
                                fontSize = 10.5.sp,
                                fontWeight = FontWeight.Medium,
                            )
                        }
                    }

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if (turn.durationSec >= 2) {
                            Text(
                                text = TimelineEngine.formatIdleDuration(turn.durationSec),
                                color = c.dim,
                                fontSize = 10.5.sp,
                                fontFamily = FontFamily.Monospace,
                            )
                        }
                        if (turn.tsMs > 0L) {
                            Text(
                                text = formatClock(turn.tsMs),
                                color = c.dim,
                                fontSize = 10.5.sp,
                                fontFamily = FontFamily.Monospace,
                            )
                        }
                    }
                }

                Text(
                    text = if (expanded) turn.fullText.ifBlank { turn.text } else turn.text,
                    color = c.foreground,
                    fontSize = 13.sp,
                    lineHeight = 19.sp,
                    maxLines = if (expanded) Int.MAX_VALUE else 3,
                    overflow = TextOverflow.Ellipsis,
                )

                AnimatedVisibility(
                    visible = expanded,
                    enter = fadeIn() + expandVertically(),
                    exit = fadeOut() + shrinkVertically(),
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (turn.tools.isNotEmpty()) {
                            HorizontalDivider(thickness = 0.5.dp, color = c.border)
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                for (tg in turn.tools) {
                                    ToolGroupChipRow(tg = tg)
                                }
                            }
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End,
                        ) {
                            Row(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(7.dp))
                                    .background(c.popover)
                                    .border(0.5.dp, c.border, RoundedCornerShape(7.dp))
                                    .clickable(onClick = onCopyText)
                                    .padding(horizontal = 8.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.ContentCopy,
                                    contentDescription = "复制",
                                    tint = c.muted,
                                    modifier = Modifier.size(12.dp),
                                )
                                Text("复制文本", color = c.muted, fontSize = 11.sp)
                            }
                        }
                    }
                }

                if (!expanded && hasMoreDetail) {
                    Text(
                        text = if (turn.tools.isNotEmpty()) "展开工具与完整内容" else "展开全文",
                        color = c.dim,
                        fontSize = 10.5.sp,
                    )
                }
            }
        }
    }
}

@Composable
private fun ToolGroupChipRow(tg: TimelineToolGroup) {
    val c = LocalAnywhereColors.current
    val catColor = when {
        tg.hasError -> c.blocked
        tg.category == "edit" -> c.done
        tg.category == "exec" -> c.cyan
        tg.category == "read" -> c.dim
        else -> c.accent
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(if (tg.hasError) c.blocked.copy(alpha = 0.08f) else c.popover)
            .padding(horizontal = 8.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            modifier = Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(catColor),
        )
        Text(
            text = tg.label,
            color = if (tg.hasError) c.blocked else c.muted,
            fontSize = 11.5.sp,
            fontFamily = FontFamily.Monospace,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun TimelineEmptyStateCard(
    ui: TerminalTimelineUi,
    onSelectCandidate: (TimelineSessionCandidate) -> Unit,
    onRetry: () -> Unit,
) {
    val c = LocalAnywhereColors.current
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = c.surface,
        border = BorderStroke(0.5.dp, c.border),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 20.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (ui.isLoading) {
                CircularProgressIndicator(
                    modifier = Modifier.size(22.dp),
                    strokeWidth = 2.dp,
                    color = c.accent,
                )
                Text(
                    text = "正在以零侵入方式定位会话脉络…",
                    color = c.dim,
                    fontSize = 13.sp,
                )
            } else if (ui.binding == "unbound" && ui.candidates.isNotEmpty()) {
                Text(
                    text = "发现同工作区多个会话",
                    color = c.foreground,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "点选一项本地固定映射，不改动远端 Agent 任何文件",
                    color = c.dim,
                    fontSize = 12.sp,
                )
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    for (cand in ui.candidates) {
                        CandidateRow(
                            candidate = cand,
                            isSelected = false,
                            onClick = { onSelectCandidate(cand) },
                        )
                    }
                }
            } else if (ui.binding == "unsupported") {
                Text(
                    text = "当前窗口为普通终端",
                    color = c.foreground,
                    fontSize = 14.5.sp,
                    fontWeight = FontWeight.Medium,
                )
                Text(
                    text = "暂未检测到 Antigravity、Claude Code 或 Pi 进程会话。",
                    color = c.dim,
                    fontSize = 12.5.sp,
                )
            } else {
                Text(
                    text = if (ui.binding == "error") "读取会话脉络失败" else "暂无可展示的会话记录",
                    color = c.foreground,
                    fontSize = 14.5.sp,
                    fontWeight = FontWeight.Medium,
                )
                Text(
                    text = "可等待 Agent 产生第一轮对话后点击刷新。",
                    color = c.dim,
                    fontSize = 12.5.sp,
                )
                Text(
                    text = "重新探测",
                    color = c.accent,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(c.accent.copy(alpha = 0.12f))
                        .clickable(onClick = onRetry)
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                )
            }
        }
    }
}

@Composable
private fun CandidateRow(
    candidate: TimelineSessionCandidate,
    isSelected: Boolean,
    onClick: () -> Unit,
) {
    val c = LocalAnywhereColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(if (isSelected) c.accent.copy(alpha = 0.12f) else c.surface)
            .border(
                width = 0.5.dp,
                color = if (isSelected) c.accent.copy(alpha = 0.45f) else c.border,
                shape = RoundedCornerShape(12.dp),
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(
            imageVector = if (isSelected) Icons.Rounded.Check else Icons.Rounded.PushPin,
            contentDescription = null,
            tint = if (isSelected) c.accent else c.dim,
            modifier = Modifier.size(16.dp),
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
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
            )
        }
    }
}
