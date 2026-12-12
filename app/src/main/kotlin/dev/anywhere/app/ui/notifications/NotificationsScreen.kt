package dev.anywhere.app.ui.notifications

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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.anywhere.app.R
import dev.anywhere.app.data.AnywhereUiState
import dev.anywhere.app.data.UnifiedTerminal
import dev.anywhere.app.data.timeline.InboxItem
import dev.anywhere.app.ui.theme.LocalAnywhereColors
import dev.anywhere.app.ui.theme.formatElapsed
import dev.anywhere.core.protocol.EffectiveAttention

/**
 * Primary Tab 0 (`通知`) — Ultra-Minimal Apple Notification Center + Live Activities:
 * - Zero duplicate 1v1 timeline, zero group chat, zero noise (1v1 Timeline lives exclusively inside Terminal)
 * - Global pending root agents (`blocked` first -> `done`) modeled on Anytime's notification cards
 * - 1-tap any card jumps straight into its live 120Hz terminal (where its sole 1v1 `脉络` lives)
 * - `✓` explicitly dismisses `done` items with an 8-second reversible Undo strip
 * - Quiet `进行中` live activity rows shown below only when agents are actively working
 */
@Composable
fun NotificationsScreen(
    state: AnywhereUiState,
    listState: LazyListState = rememberLazyListState(),
    onOpenTerminal: (String) -> Unit,
    onDismissDone: (String) -> Unit,
    onUndoDismiss: () -> Unit,
    onEnsureSummaries: () -> Unit,
    onRefreshSummaries: () -> Unit,
    onOpenAddHost: () -> Unit,
) {
    val c = LocalAnywhereColors.current
    val inbox = state.inbox

    // Refresh card summaries lazily when pending/working agents appear
    LaunchedEffect(inbox.count, state.workingCount, state.activeSummaryModel?.key) {
        if (state.activeSummaryModel != null && (inbox.count > 0 || state.workingCount > 0)) {
            onEnsureSummaries()
        }
    }

    // Quiet Live Activities: live WORKING root terminals not already surfaced as blocked in Inbox
    val workingLiveActivities = remember(state.terminals, inbox.items) {
        val inboxKeys = inbox.items.mapTo(HashSet()) { it.globalKey }
        state.terminals
            .filter { t ->
                t.record.isLive &&
                    t.attention == EffectiveAttention.WORKING &&
                    t.globalKey !in inboxKeys &&
                    t.record.parent.isNullOrBlank()
            }
            .sortedByDescending { it.record.lastActivityMs }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(c.background),
    ) {
        // 1. Minimal Spacious Apple Top Header
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "通知",
                    color = c.foreground,
                    fontSize = 21.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = (-0.3).sp,
                )
                val subText = when {
                    state.hosts.isEmpty() -> "尚未接入任何节点"
                    inbox.count > 0 -> buildString {
                        if (inbox.blockedCount > 0) append("${inbox.blockedCount} 项阻塞")
                        if (inbox.blockedCount > 0 && inbox.doneCount > 0) append(" · ")
                        if (inbox.doneCount > 0) append("${inbox.doneCount} 项完成")
                    }
                    workingLiveActivities.isNotEmpty() -> "${workingLiveActivities.size} 个 Agent 正在执行"
                    state.onlineHostCount > 0 -> "全部已清空"
                    else -> "节点连接中…"
                }
                Text(
                    text = subText,
                    color = if (inbox.blockedCount > 0) c.blocked else c.dim,
                    fontSize = 12.sp,
                    fontWeight = if (inbox.blockedCount > 0) FontWeight.Medium else FontWeight.Normal,
                )
            }

            if (state.activeSummaryModel != null && (inbox.count > 0 || workingLiveActivities.isNotEmpty())) {
                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(CircleShape)
                        .background(c.surface)
                        .border(0.6.dp, c.border, CircleShape)
                        .clickable(onClick = onRefreshSummaries),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Refresh,
                        contentDescription = "刷新摘要",
                        tint = c.muted,
                        modifier = Modifier.size(16.5.dp),
                    )
                }
            }
        }

        HorizontalDivider(thickness = 0.6.dp, color = c.border)

        // 2. 8-Second Reversible Undo Strip (when a `done` card was just checked off)
        AnimatedVisibility(
            visible = state.pendingUndoDismiss != null,
            enter = fadeIn() + expandVertically(),
            exit = fadeOut() + shrinkVertically(),
        ) {
            state.pendingUndoDismiss?.let { undo ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(c.surface)
                        .border(0.6.dp, c.done.copy(alpha = 0.30f), RoundedCornerShape(12.dp))
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(6.5.dp)
                            .clip(CircleShape)
                            .background(c.done),
                    )
                    Text(
                        text = "已处理「${undo.label}」",
                        color = c.muted,
                        fontSize = 12.5.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = "撤销",
                        color = c.accent,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier
                            .clip(RoundedCornerShape(7.dp))
                            .background(c.accent.copy(alpha = 0.14f))
                            .clickable(onClick = onUndoDismiss)
                            .padding(horizontal = 10.dp, vertical = 4.dp),
                    )
                }
            }
        }

        // 3. Body: Pending Notification Cards + Quiet Live Activities OR Serene Zero-Inbox State
        if (inbox.items.isEmpty() && workingLiveActivities.isEmpty()) {
            NotificationsEmptyState(
                hasHosts = state.hosts.isNotEmpty(),
                onlineHostCount = state.onlineHostCount,
                onAddHost = onOpenAddHost,
            )
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 108.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (inbox.items.isNotEmpty()) {
                    items(items = inbox.items, key = { it.id }) { item ->
                        NotificationCard(
                            item = item,
                            onClick = { onOpenTerminal(item.focusGlobalKey) },
                            onDismissDone = { onDismissDone(item.globalKey) },
                        )
                    }
                }

                if (workingLiveActivities.isNotEmpty()) {
                    item(key = "hdr-working") {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = if (inbox.items.isNotEmpty()) 10.dp else 2.dp, bottom = 2.dp, start = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(6.dp)
                                    .clip(CircleShape)
                                    .background(c.working),
                            )
                            Text(
                                text = "进行中 · ${workingLiveActivities.size}",
                                color = c.dim,
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.Medium,
                            )
                        }
                    }

                    items(items = workingLiveActivities, key = { "work:${it.globalKey}" }) { term ->
                        LiveWorkingCard(
                            term = term,
                            summary = state.cardSummaries[term.globalKey],
                            onClick = { onOpenTerminal(term.globalKey) },
                        )
                    }
                }
            }
        }
    }
}

/**
 * Pure Apple Notification Card modeled directly on Anytime Timeline's top notification deck:
 * - Row 1: halo status dot + title + machine mono pill + relative age
 * - Row 2: concise summary/blocker + optional `+N 助手` + `✓` (done only)
 * - Tap anywhere -> jumps straight into the live terminal (where its sole 1v1 `脉络` lives)
 */
@Composable
private fun NotificationCard(
    item: InboxItem,
    onClick: () -> Unit,
    onDismissDone: () -> Unit,
) {
    val c = LocalAnywhereColors.current
    val isBlocked = item.isBlocked
    val dotColor = if (isBlocked) c.blocked else c.done
    val cardBorder = if (isBlocked) c.blocked.copy(alpha = 0.36f) else c.border
    val cardBg = if (isBlocked) c.blocked.copy(alpha = 0.06f) else c.surface

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(14.dp),
        color = cardBg,
        border = BorderStroke(0.6.dp, cardBorder),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 13.dp, vertical = 11.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            // Row 1: Halo Dot + Title + Machine Pill + Age
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(14.dp)
                        .clip(CircleShape)
                        .background(dotColor.copy(alpha = 0.20f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        modifier = Modifier
                            .size(6.5.dp)
                            .clip(CircleShape)
                            .background(dotColor),
                    )
                }

                Text(
                    text = item.title,
                    color = c.foreground,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )

                if (item.machineLabel.isNotBlank()) {
                    Text(
                        text = item.machineLabel,
                        color = c.muted,
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1,
                        modifier = Modifier
                            .clip(RoundedCornerShape(5.dp))
                            .background(c.foreground.copy(alpha = 0.06f))
                            .padding(horizontal = 5.5.dp, vertical = 2.dp),
                    )
                }

                if (item.observedAtMs > 0L) {
                    Text(
                        text = formatElapsed(item.observedAtMs),
                        color = c.dim,
                        fontSize = 10.5.sp,
                        fontFamily = FontFamily.Monospace,
                    )
                }
            }

            // Row 2: Summary / Blocker + optional `+N 助手` + `✓` (done only)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 21.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = item.subtitle.ifBlank { if (isBlocked) "等待你的处理" else "本轮任务已完成" },
                    color = if (isBlocked) c.blocked else c.muted,
                    fontSize = 12.5.sp,
                    lineHeight = 18.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )

                if (item.blockedHelpers > 0) {
                    Text(
                        text = "+${item.blockedHelpers} 助手",
                        color = c.blocked,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier
                            .clip(RoundedCornerShape(5.dp))
                            .background(c.blocked.copy(alpha = 0.14f))
                            .padding(horizontal = 5.5.dp, vertical = 2.dp),
                    )
                }

                if (!isBlocked) {
                    Box(
                        modifier = Modifier
                            .size(28.dp)
                            .clip(CircleShape)
                            .background(c.done.copy(alpha = 0.13f))
                            .clickable(onClick = onDismissDone),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Check,
                            contentDescription = "标记已处理",
                            tint = c.done,
                            modifier = Modifier.size(15.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun LiveWorkingCard(
    term: UnifiedTerminal,
    summary: String?,
    onClick: () -> Unit,
) {
    val c = LocalAnywhereColors.current
    val machineLabel = term.record.machinePrefix ?: term.hostLabel
    val body = summary?.takeIf { it.isNotBlank() }
        ?: term.record.status?.msg?.takeIf { it.isNotBlank() }
        ?: "正在持续执行中…"

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(13.dp))
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(13.dp),
        color = c.surface.copy(alpha = 0.78f),
        border = BorderStroke(0.5.dp, c.border),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 13.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(12.dp)
                        .clip(CircleShape)
                        .background(c.working.copy(alpha = 0.22f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        modifier = Modifier
                            .size(5.5.dp)
                            .clip(CircleShape)
                            .background(c.working),
                    )
                }
                Text(
                    text = term.displayName,
                    color = c.foreground.copy(alpha = 0.90f),
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (machineLabel.isNotBlank()) {
                    Text(
                        text = machineLabel,
                        color = c.dim,
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1,
                    )
                }
                if (term.record.lastActivityMs > 0L) {
                    Text(
                        text = formatElapsed(term.record.lastActivityMs),
                        color = c.dim,
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace,
                    )
                }
            }

            Text(
                text = body,
                color = c.dim,
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(start = 19.dp),
            )
        }
    }
}

@Composable
private fun NotificationsEmptyState(
    hasHosts: Boolean,
    onlineHostCount: Int,
    onAddHost: () -> Unit,
) {
    val c = LocalAnywhereColors.current
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 32.dp)
            .padding(bottom = 100.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(54.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(c.surface)
                    .border(0.7.dp, c.border, RoundedCornerShape(16.dp)),
                contentAlignment = Alignment.Center,
            ) {
                if (hasHosts && onlineHostCount > 0) {
                    Icon(
                        imageVector = Icons.Rounded.Check,
                        contentDescription = null,
                        tint = c.done,
                        modifier = Modifier.size(25.dp),
                    )
                } else {
                    Icon(
                        painter = painterResource(R.drawable.ic_nav_notifications),
                        contentDescription = null,
                        tint = c.accent,
                        modifier = Modifier.size(24.dp),
                    )
                }
            }
            Text(
                text = when {
                    !hasHosts -> "接入节点，开启通知中心"
                    onlineHostCount > 0 -> "暂无待处理通知"
                    else -> "正在连接节点…"
                },
                color = c.foreground,
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = when {
                    !hasHosts -> "直连任意 IP 上的原生 hc，Agent 阻塞审批或完成任务时将实时汇总到这里。"
                    onlineHostCount > 0 -> "所有 Agent 均无阻塞或待验收项；点任意通知可直达终端，在终端顶栏查看 1v1 脉络。"
                    else -> "恢复连接后会自动同步各节点 Agent 动态。"
                },
                color = c.dim,
                fontSize = 12.5.sp,
                lineHeight = 19.sp,
                textAlign = TextAlign.Center,
            )
            if (!hasHosts) {
                Spacer(Modifier.height(4.dp))
                Row(
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(c.accent)
                        .clickable(onClick = onAddHost)
                        .padding(horizontal = 18.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Dns,
                        contentDescription = null,
                        tint = c.accentForeground,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(
                        text = "添加 SSH 节点",
                        color = c.accentForeground,
                        fontSize = 13.5.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }
    }
}
