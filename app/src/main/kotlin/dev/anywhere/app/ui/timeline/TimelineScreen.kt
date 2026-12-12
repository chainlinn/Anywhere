package dev.anywhere.app.ui.timeline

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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.PushPin
import androidx.compose.material.icons.rounded.Refresh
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
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.anywhere.app.R
import dev.anywhere.app.data.AnywhereUiState
import dev.anywhere.app.data.UndoDismissBanner
import dev.anywhere.app.data.UnifiedTerminal
import dev.anywhere.app.data.timeline.HeartbeatRow
import dev.anywhere.app.data.timeline.InboxItem
import dev.anywhere.app.data.timeline.InboxSnapshot
import dev.anywhere.app.data.timeline.TerminalTimelineUi
import dev.anywhere.app.data.timeline.TimelineEngine
import dev.anywhere.app.ui.components.AgentAvatar
import dev.anywhere.app.ui.components.AgentBrandGlyph
import dev.anywhere.app.ui.theme.LocalAnywhereColors
import dev.anywhere.app.ui.theme.formatElapsed
import dev.anywhere.core.protocol.EffectiveAttention
import kotlinx.coroutines.delay

/**
 * Primary Tab 0 (`脉络`) — Unified iOS Stacked Notification Deck + 1v1 Single-Window Timeline:
 * - Top: Minimal Window Switcher bar (1-tap jump into live 120Hz terminal or switch focused window)
 * - Stacked Deck: iOS lock-screen stacked cards for global pending (`blocked`/`done`) root agents,
 *   collapsing to 0dp when clear; `✓` dismisses `done` with 8s Undo strip
 * - Body: Collapsible AI Session Brief Card + reverse-chronological (`Now` at top) Heartbeat Timeline
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TimelineScreen(
    state: AnywhereUiState,
    isActiveTab: Boolean,
    listState: LazyListState = rememberLazyListState(),
    onFocusTerminal: (String) -> Unit,
    onOpenTerminal: (String) -> Unit,
    onDismissDone: (String) -> Unit,
    onUndoDismiss: () -> Unit,
    onTogglePinTerminal: (String) -> Unit,
    onRefreshTimeline: (globalKey: String, forceAi: Boolean) -> Unit,
    onPinTimelineSession: (globalKey: String, path: String?) -> Unit,
    onOpenAddHost: () -> Unit,
    onShowToast: (String) -> Unit,
) {
    val c = LocalAnywhereColors.current
    val context = LocalContext.current

    val focusedTerm = remember(state.terminals, state.focusedTimelineKey, state.inbox, state.recentKeys) {
        state.resolveFocusedTimelineTerminal()
    }
    val focusedKey = focusedTerm?.globalKey
    val timelineUi = focusedKey?.let { state.timelineByTerminal[it] }

    var deckExpanded by remember { mutableStateOf(false) }
    var windowSwitcherOpen by remember { mutableStateOf(false) }
    var candidateSheetOpen by remember { mutableStateOf(false) }
    var clockTickMs by remember { mutableLongStateOf(System.currentTimeMillis()) }

    val collapsedBriefs = remember { mutableStateMapOf<String, Boolean>() }
    var expandedToolIds by remember(focusedKey, timelineUi?.sessionId) { mutableStateOf(emptySet<String>()) }
    var expandedTextIds by remember(focusedKey, timelineUi?.sessionId) { mutableStateOf(emptySet<String>()) }

    // Collapse deck automatically if <= 1 item remains
    if (state.inbox.items.size <= 1 && deckExpanded) {
        deckExpanded = false
    }

    // Immediate fetch whenever focused terminal changes or user returns to Tab 0
    LaunchedEffect(focusedKey, isActiveTab) {
        if (isActiveTab && focusedKey != null) {
            onRefreshTimeline(focusedKey, false)
        }
    }

    // Gentle live heartbeat refresh while Tab 0 is visible & no live terminal overlay is covering it
    val targetStatus = remember(focusedTerm?.attention, focusedTerm?.record?.status?.state) {
        when (focusedTerm?.attention) {
            EffectiveAttention.BLOCKED -> "blocked"
            EffectiveAttention.ERROR -> "error"
            EffectiveAttention.WORKING -> "working"
            EffectiveAttention.DONE -> "done"
            else -> focusedTerm?.record?.status?.state?.lowercase() ?: "idle"
        }
    }
    LaunchedEffect(focusedKey, targetStatus, isActiveTab, state.activeTerminal == null) {
        if (!isActiveTab || focusedKey == null || state.activeTerminal != null) return@LaunchedEffect
        val intervalMs = if (targetStatus == "working" || targetStatus == "blocked" || targetStatus == "error") {
            4_500L
        } else {
            12_000L
        }
        while (true) {
            delay(intervalMs)
            clockTickMs = System.currentTimeMillis()
            onRefreshTimeline(focusedKey, false)
        }
    }

    val heartbeatRows = remember(timelineUi?.turns, targetStatus, timelineUi?.startedAtMs, clockTickMs) {
        val ui = timelineUi ?: return@remember emptyList()
        if (ui.binding == "unbound" || ui.binding == "unsupported") return@remember emptyList()
        TimelineEngine.buildReverseHeartbeatRows(
            turns = ui.turns,
            targetStatus = targetStatus,
            startedAtMs = ui.startedAtMs,
            nowMs = clockTickMs,
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(c.background),
    ) {
        // 1. Minimal Focused Window Top Header
        TimelineTopHeader(
            focusedTerm = focusedTerm,
            timelineUi = timelineUi,
            liveTerminalCount = state.terminals.size,
            onOpenSwitcher = { windowSwitcherOpen = true },
            onBindingClick = {
                val ui = timelineUi ?: return@TimelineTopHeader
                if (!ui.pinnedPath.isNullOrBlank() && ui.candidates.isEmpty()) {
                    onPinTimelineSession(ui.globalKey, null)
                } else {
                    candidateSheetOpen = true
                }
            },
            onOpenTerminal = { if (focusedKey != null) onOpenTerminal(focusedKey) },
            onRefresh = { if (focusedKey != null) onRefreshTimeline(focusedKey, false) },
        )

        HorizontalDivider(thickness = 0.6.dp, color = c.border)

        // 2. Top iOS Lock-Screen Stacked Notification Deck (0dp when clear!)
        StackedNotificationDeck(
            inbox = state.inbox,
            undoBanner = state.pendingUndoDismiss,
            focusedKey = focusedKey,
            expanded = deckExpanded,
            onToggleExpanded = { deckExpanded = it },
            onCardClick = { item ->
                deckExpanded = false
                if (focusedKey == item.focusGlobalKey || focusedKey == item.globalKey) {
                    onOpenTerminal(item.focusGlobalKey)
                } else {
                    onFocusTerminal(item.focusGlobalKey)
                }
            },
            onOpenItemTerminal = { item ->
                deckExpanded = false
                onOpenTerminal(item.focusGlobalKey)
            },
            onDismissDone = { item -> onDismissDone(item.globalKey) },
            onUndoDismiss = onUndoDismiss,
        )

        // 3. Main 1v1 Focused Body (Brief + Reverse-Chronological Heartbeat Timeline)
        if (focusedTerm == null) {
            TimelineNoDevicesEmptyState(
                hasHosts = state.hosts.isNotEmpty(),
                onAddHost = onOpenAddHost,
            )
        } else {
            val ui = timelineUi ?: TerminalTimelineUi(globalKey = focusedTerm.globalKey, isLoading = true)
            val isUnboundOrShell = ui.binding == "unbound" || ui.binding == "unsupported"
            val briefCollapsed = collapsedBriefs[focusedTerm.globalKey] == true

            LazyColumn(
                state = listState,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentPadding = PaddingValues(start = 14.dp, end = 14.dp, top = 10.dp, bottom = 108.dp),
            ) {
                // Non-fatal error banner
                if (!ui.errorText.isNullOrBlank()) {
                    item(key = "tl-error") {
                        Surface(
                            modifier = Modifier.padding(bottom = 8.dp),
                            shape = RoundedCornerShape(12.dp),
                            color = c.blocked.copy(alpha = 0.11f),
                            border = BorderStroke(0.5.dp, c.blocked.copy(alpha = 0.32f)),
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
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
                                        .clickable { onRefreshTimeline(focusedTerm.globalKey, false) }
                                        .padding(horizontal = 8.dp, vertical = 3.dp),
                                )
                            }
                        }
                    }
                }

                // Unbound / Plain Shell / Initial Loading
                if (isUnboundOrShell || (ui.brief == null && ui.turns.isEmpty())) {
                    item(key = "tl-fallback") {
                        TimelineUnboundOrShellCard(
                            ui = ui,
                            onSelectCandidate = { cand -> onPinTimelineSession(focusedTerm.globalKey, cand.path) },
                            onRetry = { onRefreshTimeline(focusedTerm.globalKey, false) },
                            onOpenTerminal = { onOpenTerminal(focusedTerm.globalKey) },
                        )
                    }
                } else {
                    // Collapsible AI Session Brief Card + Verified Artifacts
                    ui.brief?.let { brief ->
                        item(key = "tl-brief") {
                            Box(modifier = Modifier.padding(bottom = 8.dp)) {
                                TimelineBriefCard(
                                    brief = brief,
                                    artifacts = ui.artifacts,
                                    targetStatus = targetStatus,
                                    isAiRefreshing = ui.isAiRefreshing,
                                    hasAiModel = state.activeSummaryModel != null,
                                    collapsed = briefCollapsed,
                                    onToggleCollapse = {
                                        collapsedBriefs[focusedTerm.globalKey] = !briefCollapsed
                                    },
                                    onRefreshAi = { onRefreshTimeline(focusedTerm.globalKey, true) },
                                    onShowToast = onShowToast,
                                )
                            }
                        }
                    }

                    // Active in-flight tool pill
                    if (!ui.activeToolSummary.isNullOrBlank()) {
                        item(key = "tl-active-tool") {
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

                    // Reverse-chronological Heartbeat Timeline rows (`Now` at top!)
                    items(items = heartbeatRows, key = { it.key }) { row ->
                        when (row) {
                            is HeartbeatRow.NowAnchor -> HeartbeatNowAnchorRow(row = row, targetStatus = targetStatus)
                            is HeartbeatRow.Segment -> HeartbeatSegmentRow(row = row)
                            is HeartbeatRow.WavyBreak -> HeartbeatWavyBreakRow(row = row)
                            is HeartbeatRow.DayDivider -> HeartbeatDayDividerRow(row = row)
                            is HeartbeatRow.TurnNode -> {
                                val t = row.turn
                                val tExpanded = t.id in expandedTextIds
                                val toolsOpen = t.id in expandedToolIds
                                HeartbeatTurnNodeRow(
                                    turn = t,
                                    isLast = row.isLast,
                                    textExpanded = tExpanded,
                                    toolsExpanded = toolsOpen,
                                    onToggleText = {
                                        expandedTextIds = if (tExpanded) expandedTextIds - t.id else expandedTextIds + t.id
                                    },
                                    onToggleTools = {
                                        expandedToolIds = if (toolsOpen) expandedToolIds - t.id else expandedToolIds + t.id
                                    },
                                    onCopyText = {
                                        copyTextToClipboard(context, "对话内容", t.fullText.ifBlank { t.text })
                                        onShowToast("已复制对话内容")
                                    },
                                )
                            }
                        }
                    }

                    if (ui.turns.isEmpty()) {
                        item(key = "tl-waiting-first-turn") {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 8.dp),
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
                                            .height(22.dp)
                                            .background(c.border.copy(alpha = 0.65f)),
                                    )
                                }
                                Text(
                                    text = "已绑定会话，等待第一轮对话写入",
                                    color = c.dim,
                                    fontSize = 12.sp,
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    // Apple Window Switcher Sheet (`切换聚焦窗口`)
    if (windowSwitcherOpen) {
        TimelineWindowSwitcherSheet(
            state = state,
            focusedKey = focusedKey,
            onDismiss = { windowSwitcherOpen = false },
            onSelectFocus = { key ->
                windowSwitcherOpen = false
                onFocusTerminal(key)
            },
            onOpenTerminal = { key ->
                windowSwitcherOpen = false
                onOpenTerminal(key)
            },
            onTogglePin = onTogglePinTerminal,
        )
    }

    // Local Candidate Pin Picker Sheet
    if (candidateSheetOpen && timelineUi != null) {
        TimelineCandidateSheet(
            ui = timelineUi,
            onDismiss = { candidateSheetOpen = false },
            onSelectPath = { path -> onPinTimelineSession(timelineUi.globalKey, path) },
        )
    }
}

@Composable
private fun TimelineTopHeader(
    focusedTerm: UnifiedTerminal?,
    timelineUi: TerminalTimelineUi?,
    liveTerminalCount: Int,
    onOpenSwitcher: () -> Unit,
    onBindingClick: () -> Unit,
    onOpenTerminal: () -> Unit,
    onRefresh: () -> Unit,
) {
    val c = LocalAnywhereColors.current
    val isLoading = timelineUi?.isLoading == true
    val machineTag = focusedTerm?.record?.machinePrefix
    val srcBadge = timelineUi?.sourceBadge.orEmpty()
    val binding = timelineUi?.binding.orEmpty()
    val canClickBinding = !timelineUi?.pinnedPath.isNullOrBlank() || (timelineUi?.candidates?.isNotEmpty() == true)

    val bindingLabel: String? = when {
        timelineUi?.bindingReason == "local_pin" -> "已指认 ×"
        binding == "inferred" -> "推测"
        binding == "unbound" -> "未绑定"
        else -> null
    }
    val bindingColor = when {
        timelineUi?.bindingReason == "local_pin" -> c.accent
        binding == "unbound" -> c.working
        else -> c.dim
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        // Left tappable Window Switcher Pill
        Row(
            modifier = Modifier
                .weight(1f)
                .clip(RoundedCornerShape(11.dp))
                .clickable(enabled = liveTerminalCount > 0, onClick = onOpenSwitcher)
                .padding(horizontal = 4.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            if (focusedTerm != null) {
                AgentBrandGlyph(
                    programName = focusedTerm.record.programName,
                    isAgent = focusedTerm.record.isAgent,
                    size = 18.dp,
                )
            } else {
                Icon(
                    painter = painterResource(R.drawable.ic_timeline),
                    contentDescription = null,
                    tint = c.muted,
                    modifier = Modifier.size(17.dp),
                )
            }

            Column(modifier = Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Text(
                        text = focusedTerm?.displayName ?: "脉络",
                        color = c.foreground,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (liveTerminalCount > 1) {
                        Icon(
                            imageVector = Icons.Rounded.KeyboardArrowDown,
                            contentDescription = "切换窗口",
                            tint = c.dim,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
                if (focusedTerm != null) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        val loc = machineTag ?: focusedTerm.hostLabel
                        if (loc.isNotBlank()) {
                            Text(
                                text = loc,
                                color = c.dim,
                                fontSize = 10.5.sp,
                                fontFamily = FontFamily.Monospace,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (srcBadge.isNotEmpty()) {
                            Text(
                                text = "· $srcBadge",
                                color = c.dim,
                                fontSize = 10.5.sp,
                                fontFamily = FontFamily.Monospace,
                            )
                        }
                        if (bindingLabel != null) {
                            Text(
                                text = bindingLabel,
                                color = bindingColor,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Medium,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(5.dp))
                                    .background(c.foreground.copy(alpha = 0.06f))
                                    .clickable(enabled = canClickBinding, onClick = onBindingClick)
                                    .padding(horizontal = 5.dp, vertical = 1.dp),
                            )
                        }
                    }
                }
            }
        }

        if (focusedTerm != null) {
            // 1-tap Jump into Live 120Hz Terminal
            Box(
                modifier = Modifier
                    .size(32.dp)
                    .clip(CircleShape)
                    .background(c.surface)
                    .border(0.6.dp, c.border, CircleShape)
                    .clickable(onClick = onOpenTerminal),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
                    contentDescription = "进入终端",
                    tint = c.foreground.copy(alpha = 0.88f),
                    modifier = Modifier.size(15.dp),
                )
            }

            // Refresh Timeline
            Box(
                modifier = Modifier
                    .size(32.dp)
                    .clip(CircleShape)
                    .background(c.surface)
                    .border(0.6.dp, c.border, CircleShape)
                    .clickable(enabled = !isLoading, onClick = onRefresh),
                contentAlignment = Alignment.Center,
            ) {
                if (isLoading) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(14.dp),
                        strokeWidth = 1.7.dp,
                        color = c.accent,
                    )
                } else {
                    Icon(
                        imageVector = Icons.Rounded.Refresh,
                        contentDescription = "刷新脉络",
                        tint = c.muted,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
        }
    }
}

/**
 * iOS Lock-Screen Stacked Notification Deck for global pending root agents (`blocked` / `done`).
 * Collapses cleanly to 0dp when clear (zero visual clutter).
 */
@Composable
private fun StackedNotificationDeck(
    inbox: InboxSnapshot,
    undoBanner: UndoDismissBanner?,
    focusedKey: String?,
    expanded: Boolean,
    onToggleExpanded: (Boolean) -> Unit,
    onCardClick: (InboxItem) -> Unit,
    onOpenItemTerminal: (InboxItem) -> Unit,
    onDismissDone: (InboxItem) -> Unit,
    onUndoDismiss: () -> Unit,
) {
    val c = LocalAnywhereColors.current
    val items = inbox.items
    if (items.isEmpty() && undoBanner == null) return

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(c.background)
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        // 8-second Undo strip (when a `done` card was just dismissed)
        AnimatedVisibility(
            visible = undoBanner != null,
            enter = fadeIn() + expandVertically(),
            exit = fadeOut() + shrinkVertically(),
        ) {
            undoBanner?.let { undo ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(c.surface)
                        .border(0.6.dp, c.border, RoundedCornerShape(10.dp))
                        .padding(horizontal = 11.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "已处理「${undo.label}」",
                        color = c.muted,
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = "撤销",
                        color = c.accent,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier
                            .clip(RoundedCornerShape(7.dp))
                            .background(c.accent.copy(alpha = 0.14f))
                            .clickable(onClick = onUndoDismiss)
                            .padding(horizontal = 9.dp, vertical = 3.dp),
                    )
                }
            }
        }

        if (items.isEmpty()) return@Column

        if (!expanded) {
            val top = items.first()
            val extra = items.size - 1
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                InboxDeckCard(
                    item = top,
                    isFocused = focusedKey == top.focusGlobalKey || focusedKey == top.globalKey,
                    extraCount = extra,
                    onClick = { onCardClick(top) },
                    onExpandStack = { onToggleExpanded(true) },
                    onOpenTerminal = { onOpenItemTerminal(top) },
                    onDismissDone = { onDismissDone(top) },
                )
                // iOS Lock-Screen Stacked Peek Layer #2
                if (items.size >= 2) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 10.dp)
                            .height(6.5.dp)
                            .alpha(0.84f)
                            .clip(RoundedCornerShape(bottomStart = 10.dp, bottomEnd = 10.dp))
                            .background(c.surface)
                            .border(
                                0.6.dp,
                                c.border,
                                RoundedCornerShape(bottomStart = 10.dp, bottomEnd = 10.dp),
                            )
                            .clickable { onToggleExpanded(true) },
                    )
                }
                // iOS Lock-Screen Stacked Peek Layer #3
                if (items.size >= 3) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 20.dp)
                            .height(5.5.dp)
                            .alpha(0.52f)
                            .clip(RoundedCornerShape(bottomStart = 9.dp, bottomEnd = 9.dp))
                            .background(c.surface)
                            .border(
                                0.6.dp,
                                c.border,
                                RoundedCornerShape(bottomStart = 9.dp, bottomEnd = 9.dp),
                            )
                            .clickable { onToggleExpanded(true) },
                    )
                }
            }
        } else {
            // Expanded Scrollable Notification Stack
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    Text(
                        text = "待处理通知 · ${items.size}",
                        color = c.muted,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    if (inbox.blockedCount > 0) {
                        Text("${inbox.blockedCount} 阻塞", color = c.blocked, fontSize = 11.sp)
                    }
                    if (inbox.doneCount > 0) {
                        Text("${inbox.doneCount} 完成", color = c.done, fontSize = 11.sp)
                    }
                }
                Text(
                    text = "收起",
                    color = c.dim,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier
                        .clip(RoundedCornerShape(7.dp))
                        .background(c.surface)
                        .clickable { onToggleExpanded(false) }
                        .padding(horizontal = 8.dp, vertical = 3.dp),
                )
            }

            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 264.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                items(items = items, key = { it.id }) { item ->
                    InboxDeckCard(
                        item = item,
                        isFocused = focusedKey == item.focusGlobalKey || focusedKey == item.globalKey,
                        extraCount = 0,
                        onClick = { onCardClick(item) },
                        onExpandStack = {},
                        onOpenTerminal = { onOpenItemTerminal(item) },
                        onDismissDone = { onDismissDone(item) },
                    )
                }
            }
        }
    }
    HorizontalDivider(thickness = 0.5.dp, color = c.border.copy(alpha = 0.7f))
}

@Composable
private fun InboxDeckCard(
    item: InboxItem,
    isFocused: Boolean,
    extraCount: Int,
    onClick: () -> Unit,
    onExpandStack: () -> Unit,
    onOpenTerminal: () -> Unit,
    onDismissDone: () -> Unit,
) {
    val c = LocalAnywhereColors.current
    val isBlocked = item.isBlocked
    val dotColor = if (isBlocked) c.blocked else c.done
    val cardBorder = when {
        isBlocked -> c.blocked.copy(alpha = 0.36f)
        isFocused -> c.accent.copy(alpha = 0.35f)
        else -> c.border
    }
    val cardBg = if (isBlocked) c.blocked.copy(alpha = 0.06f) else c.surface

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(12.dp),
        color = cardBg,
        border = BorderStroke(0.6.dp, cardBorder),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 11.dp, vertical = 9.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            // Row 1: halo status dot + title + machine pill + age + optional stack `+N ∨`
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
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
                    fontSize = 13.sp,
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
                            .padding(horizontal = 5.dp, vertical = 1.5.dp),
                    )
                }

                if (item.observedAtMs > 0L) {
                    Text(
                        text = formatElapsed(item.observedAtMs),
                        color = c.dim,
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace,
                    )
                }

                if (extraCount > 0) {
                    Row(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(c.foreground.copy(alpha = 0.09f))
                            .clickable(onClick = onExpandStack)
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = "+$extraCount",
                            color = c.foreground,
                            fontSize = 10.5.sp,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Icon(
                            imageVector = Icons.Rounded.KeyboardArrowDown,
                            contentDescription = "展开通知栈",
                            tint = c.muted,
                            modifier = Modifier.size(12.dp),
                        )
                    }
                }
            }

            // Row 2: summary/reason subtitle + optional `+N 助手` + `✓` (done only) + `↗` enter terminal
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 20.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = item.subtitle.ifBlank { if (isBlocked) "等待处理" else "已完成" },
                    color = if (isBlocked) c.blocked else c.muted,
                    fontSize = 12.sp,
                    maxLines = 1,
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
                            .padding(horizontal = 5.dp, vertical = 1.5.dp),
                    )
                }

                if (!isBlocked) {
                    Box(
                        modifier = Modifier
                            .size(24.dp)
                            .clip(CircleShape)
                            .background(c.done.copy(alpha = 0.13f))
                            .clickable(onClick = onDismissDone),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Check,
                            contentDescription = "标记已处理",
                            tint = c.done,
                            modifier = Modifier.size(13.5.dp),
                        )
                    }
                }

                Box(
                    modifier = Modifier
                        .size(24.dp)
                        .clip(CircleShape)
                        .background(if (isBlocked) c.blocked.copy(alpha = 0.14f) else c.foreground.copy(alpha = 0.06f))
                        .clickable(onClick = onOpenTerminal),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
                        contentDescription = "进入终端",
                        tint = if (isBlocked) c.blocked else c.muted,
                        modifier = Modifier.size(13.dp),
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TimelineWindowSwitcherSheet(
    state: AnywhereUiState,
    focusedKey: String?,
    onDismiss: () -> Unit,
    onSelectFocus: (String) -> Unit,
    onOpenTerminal: (String) -> Unit,
    onTogglePin: (String) -> Unit,
) {
    val c = LocalAnywhereColors.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    val sortedTerminals = remember(state.terminals, state.optimisticPins, state.recentKeys) {
        val recentRank = state.recentKeys.withIndex().associate { it.value to it.index }
        state.terminals
            .filter { it.record.isLive }
            .sortedWith(
                compareBy<UnifiedTerminal>(
                    {
                        when (it.attention) {
                            EffectiveAttention.BLOCKED, EffectiveAttention.ERROR -> 0
                            EffectiveAttention.WORKING -> 1
                            EffectiveAttention.DONE -> 2
                            else -> if (state.isTerminalPinned(it)) 3 else if (it.record.isAgent) 4 else 5
                        }
                    },
                    { recentRank[it.globalKey] ?: Int.MAX_VALUE },
                ).thenByDescending { it.record.lastActivityMs },
            )
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = c.popover,
        contentColor = c.foreground,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .navigationBarsPadding()
                .padding(bottom = 18.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column {
                    Text(
                        text = "切换脉络窗口",
                        color = c.foreground,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = "点选任意窗口查看其 1v1 简报与时间轴，点右侧进入终端",
                        color = c.dim,
                        fontSize = 11.5.sp,
                    )
                }
            }

            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 420.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                items(items = sortedTerminals, key = { it.globalKey }) { term ->
                    val isSelected = term.globalKey == focusedKey
                    val isPinned = state.isTerminalPinned(term)
                    val summary = state.cardSummaries[term.globalKey]
                        ?: term.record.status?.msg?.takeIf { it.isNotBlank() }
                        ?: term.locationLabel

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(if (isSelected) c.accent.copy(alpha = 0.11f) else c.surface)
                            .border(
                                0.6.dp,
                                if (isSelected) c.accent.copy(alpha = 0.42f) else c.border,
                                RoundedCornerShape(12.dp),
                            )
                            .clickable { onSelectFocus(term.globalKey) }
                            .padding(horizontal = 11.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        AgentAvatar(
                            programName = term.record.programName,
                            identityKey = term.globalKey,
                            isAgent = term.record.isAgent,
                            attention = term.attention,
                            size = 34.dp,
                            cutoutColor = if (isSelected) c.popover else c.surface,
                            showStatusPip = true,
                            showWorkingRing = true,
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = term.displayName,
                                    color = c.foreground,
                                    fontSize = 13.5.sp,
                                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false),
                                )
                                Text(
                                    text = term.record.machinePrefix ?: term.hostLabel,
                                    color = c.dim,
                                    fontSize = 10.sp,
                                    fontFamily = FontFamily.Monospace,
                                    maxLines = 1,
                                )
                            }
                            Text(
                                text = summary,
                                color = c.muted,
                                fontSize = 11.5.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }

                        Box(
                            modifier = Modifier
                                .size(28.dp)
                                .clip(CircleShape)
                                .clickable { onTogglePin(term.globalKey) },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.PushPin,
                                contentDescription = if (isPinned) "取消置顶" else "置顶",
                                tint = if (isPinned) c.accent else c.dim.copy(alpha = 0.55f),
                                modifier = Modifier.size(14.dp),
                            )
                        }

                        Box(
                            modifier = Modifier
                                .size(28.dp)
                                .clip(CircleShape)
                                .background(c.popover)
                                .border(0.5.dp, c.border, CircleShape)
                                .clickable { onOpenTerminal(term.globalKey) },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
                                contentDescription = "进入终端",
                                tint = c.foreground.copy(alpha = 0.85f),
                                modifier = Modifier.size(13.5.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TimelineNoDevicesEmptyState(
    hasHosts: Boolean,
    onAddHost: () -> Unit,
) {
    val c = LocalAnywhereColors.current
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 28.dp)
            .padding(bottom = 96.dp),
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
                Icon(
                    painter = painterResource(R.drawable.ic_timeline),
                    contentDescription = null,
                    tint = c.accent,
                    modifier = Modifier.size(26.dp),
                )
            }
            Text(
                text = if (hasHosts) "脉络已就绪" else "接入节点，开启会话脉络",
                color = c.foreground,
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = if (hasHosts) {
                    "当前暂无活跃终端；在节点页打开任意窗口或等待 Agent 启动后，这里会自动聚合通知栈与 1v1 时间轴。"
                } else {
                    "直连任意 IP 上的原生 hc，即可实时查看全局待处理通知栈与 Pi / Claude Code / Antigravity 脉络。"
                },
                color = c.dim,
                fontSize = 12.5.sp,
                lineHeight = 19.sp,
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
