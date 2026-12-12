package dev.anywhere.app.ui.dispatch

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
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
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.automirrored.rounded.Reply
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.AlternateEmail
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.DoneAll
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.PushPin
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Terminal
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
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.anywhere.app.data.AnywhereUiState
import dev.anywhere.app.data.DeliveryState
import dev.anywhere.app.data.DispatchMessage
import dev.anywhere.app.data.DispatchRole
import dev.anywhere.app.data.UnifiedTerminal
import dev.anywhere.app.ui.components.AgentAvatar
import dev.anywhere.app.ui.components.AgentAvatarCluster
import dev.anywhere.app.ui.components.AgentBrandGlyph
import dev.anywhere.app.ui.theme.LocalAnywhereColors
import dev.anywhere.app.ui.theme.formatClock
import dev.anywhere.app.ui.theme.formatDividerTime
import dev.anywhere.app.ui.theme.formatElapsed
import dev.anywhere.app.ui.theme.mixColor
import dev.anywhere.app.ui.theme.senderTone
import dev.anywhere.core.protocol.EffectiveAttention
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

private const val GROUP_WINDOW_MS = 3 * 60 * 1000L
private const val DIVIDER_GAP_MS = 5 * 60 * 1000L
private const val MAX_RECENT_NON_PINNED = 5

private enum class FocusTab(val label: String) {
    PENDING("待处理"),
    WORKING("执行中"),
    RECENT("近期"),
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DispatchScreen(
    state: AnywhereUiState,
    listState: LazyListState = rememberLazyListState(),
    showFloatingDockClearance: Boolean = true,
    onOpenTerminal: (String) -> Unit,
    onSelectDispatchTarget: (String?) -> Unit,
    onReplyTo: (DispatchMessage?) -> Unit,
    onSendReply: (UnifiedTerminal, String) -> Unit,
    onToggleResolved: (String) -> Unit,
    onResolveTerminalPending: (String) -> Unit,
    onUndoDismiss: () -> Unit = {},
    onTogglePinTerminal: (String) -> Unit,
    onPromoteFyi: (String) -> Unit,
    onToggleScreen: (String) -> Unit,
    onClearMessages: () -> Unit,
    onEnsureSummaries: () -> Unit,
    onRefreshSummaries: () -> Unit,
    onOpenAddHost: () -> Unit,
) {
    val c = LocalAnywhereColors.current
    val scope = rememberCoroutineScope()

    var agentsRailOpen by remember { mutableStateOf(false) }
    var mentionOpen by remember { mutableStateOf(false) }
    var activeFocusSheet by remember { mutableStateOf<FocusTab?>(null) }
    var draftText by remember { mutableStateOf("") }

    val members = state.terminals
    val membersByKey = remember(members) { members.associateBy { it.globalKey } }
    // Roll up blocked/error child sub-agents onto their root parent terminal so parent cards never miss a stalled child
    val blockedSubAgentsByParent = remember(members) {
        val byHostAddr = HashMap<Pair<String, String>, UnifiedTerminal>(members.size)
        for (m in members) {
            byHostAddr[m.hostId to m.record.address] = m
        }
        val counts = HashMap<String, Int>()
        for (child in members) {
            if (!child.record.isLive) continue
            if (child.attention != EffectiveAttention.BLOCKED && child.attention != EffectiveAttention.ERROR) continue
            var cur = child
            var root: UnifiedTerminal? = null
            var hops = 0
            while (hops < 6) {
                val pAddr = cur.record.parent?.trim().orEmpty()
                if (pAddr.isEmpty()) break
                val qualified = if (!pAddr.contains('/') && !cur.record.machinePrefix.isNullOrBlank()) {
                    "${cur.record.machinePrefix}/$pAddr"
                } else {
                    pAddr
                }
                val parent = byHostAddr[cur.hostId to qualified] ?: byHostAddr[cur.hostId to pAddr] ?: break
                if (parent.globalKey == cur.globalKey) break
                root = parent
                cur = parent
                hops++
            }
            if (root != null) {
                counts[root.globalKey] = (counts[root.globalKey] ?: 0) + 1
            }
        }
        counts
    }
    val selectedTarget = remember(state.dispatchTargetKey, state.replyQuote, members) {
        val key = state.dispatchTargetKey ?: state.replyQuote?.globalKey
        members.find { it.globalKey == key }
    }

    // Prioritized live Agent rail: urgent & real Agents first, plain idle shells last
    val railMembers = remember(members, state.optimisticPins) {
        members
            .filter { it.record.isLive }
            .sortedWith(
                compareBy<UnifiedTerminal>(
                    {
                        when {
                            it.attention == EffectiveAttention.BLOCKED || it.attention == EffectiveAttention.ERROR -> 0
                            it.attention == EffectiveAttention.WORKING -> 1
                            it.attention == EffectiveAttention.DONE -> 2
                            it.record.isAgent -> 3
                            else -> 4
                        }
                    },
                    { if (state.isTerminalPinned(it)) 0 else 1 },
                ).thenByDescending { it.record.lastActivityMs },
            )
    }

    // Unified real-time slices feeding both the ultra-slim Focus Strip & the Live Focus Sheet
    val pendingTerminals = remember(state.terminals, state.messages) {
        val byKey = state.terminals.associateBy { it.globalKey }
        val latestHandledTurn = HashMap<String, Long>()
        val activePendingMsgKeys = LinkedHashSet<String>()
        for (m in state.messages) {
            if (m.role == DispatchRole.AGENT) {
                if (m.isActionPending) {
                    activePendingMsgKeys.add(m.globalKey)
                } else if (!m.isActionRequired || m.isResolved) {
                    val prev = latestHandledTurn[m.globalKey] ?: -1L
                    if (m.sourceTurn > prev) latestHandledTurn[m.globalKey] = m.sourceTurn
                }
            }
        }
        val out = LinkedHashMap<String, UnifiedTerminal>()
        for (t in state.terminals) {
            if (!t.record.isLive) continue
            val isLiveAttn = t.attention == EffectiveAttention.BLOCKED ||
                t.attention == EffectiveAttention.ERROR ||
                t.attention == EffectiveAttention.DONE
            val hasPendingBubble = t.globalKey in activePendingMsgKeys
            val handledTurn = latestHandledTurn[t.globalKey]
            val suppressed = !hasPendingBubble && handledTurn != null && handledTurn >= t.record.turn
            if ((isLiveAttn && !suppressed) || hasPendingBubble) {
                out[t.globalKey] = t
            }
        }
        for (k in activePendingMsgKeys) {
            byKey[k]?.let { out.putIfAbsent(k, it) }
        }
        out.values.sortedWith(
            compareBy<UnifiedTerminal> { it.attention.rank }
                .thenByDescending { it.record.lastActivityMs },
        )
    }

    val workingTerminals = remember(state.terminals) {
        state.terminals.filter { it.record.isLive && it.attention == EffectiveAttention.WORKING }
    }

    val pinnedTerminals = remember(state.terminals, state.optimisticPins) {
        state.terminals
            .filter { it.record.isLive && state.isTerminalPinned(it) }
            .sortedByDescending { it.record.lastActivityMs }
    }

    val recentNonPinned = remember(state.terminals, state.recentKeys, state.optimisticPins) {
        val byKey = state.terminals.filter { it.record.isLive }.associateBy { it.globalKey }
        val pinnedKeys = pinnedTerminals.map { it.globalKey }.toSet()
        val fromHistory = state.recentKeys
            .asSequence()
            .filter { it !in pinnedKeys }
            .mapNotNull { byKey[it] }
            .take(MAX_RECENT_NON_PINNED)
            .toList()
        if (fromHistory.isNotEmpty()) {
            fromHistory
        } else {
            state.terminals
                .asSequence()
                .filter { it.record.isLive && it.globalKey !in pinnedKeys }
                .sortedByDescending { it.record.lastActivityMs }
                .take(MAX_RECENT_NON_PINNED)
                .toList()
        }
    }

    val latestBubbleByKey = remember(state.messages) {
        val map = HashMap<String, DispatchMessage>()
        for (m in state.messages) {
            if (m.role == DispatchRole.AGENT) map[m.globalKey] = m
        }
        map
    }

    // Hydrate 1-line AI summaries whenever the Live Focus Sheet opens or switches tabs
    LaunchedEffect(activeFocusSheet, state.activeSummaryModel?.key) {
        if (activeFocusSheet != null) {
            onEnsureSummaries()
        }
    }

    // Close mention popup automatically when a reply or target is chosen externally
    LaunchedEffect(state.replyQuote?.messageId, state.dispatchTargetKey) {
        if (state.replyQuote != null || state.dispatchTargetKey != null) {
            mentionOpen = false
        }
    }

    // Auto-scroll to bottom when new message arrives near bottom
    LaunchedEffect(state.messages.size) {
        if (state.messages.isNotEmpty()) {
            listState.animateScrollToItem(state.messages.lastIndex)
        }
    }

    val isScrolledUp by remember {
        derivedStateOf {
            val total = listState.layoutInfo.totalItemsCount
            val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            total > 0 && lastVisible < total - 2
        }
    }

    val pendingCount = state.unifiedPendingCount
    val recentTotalCount = pinnedTerminals.size + recentNonPinned.size
    val hasBlockedPending = pendingTerminals.any {
        it.attention == EffectiveAttention.BLOCKED || it.attention == EffectiveAttention.ERROR
    }
    val headerDotColor = when {
        hasBlockedPending -> c.blocked
        workingTerminals.isNotEmpty() -> c.working
        else -> c.done
    }
    val headerSubtitle = when {
        members.isEmpty() -> "连接节点以开启此刻"
        hasBlockedPending -> "等待你的拍板"
        workingTerminals.isNotEmpty() -> "静默推进中"
        else -> "一切就绪"
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(c.background)
            .imePadding(),
    ) {
        // 1. Minimalist Obsidian × Telegram Header (clean title + right collapsible Agent Avatar Stack pill)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(c.background)
                .padding(start = 16.dp, end = 12.dp, top = 10.dp, bottom = if (members.isNotEmpty()) 6.dp else 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 2.dp, vertical = 2.dp),
            ) {
                Text(
                    text = "此刻",
                    color = c.foreground,
                    fontSize = 21.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = (-0.3).sp,
                )
                Spacer(Modifier.height(1.dp))
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    if (members.isNotEmpty()) {
                        Box(
                            modifier = Modifier
                                .size(6.dp)
                                .clip(CircleShape)
                                .background(headerDotColor),
                        )
                    }
                    Text(
                        text = headerSubtitle,
                        color = if (workingTerminals.isNotEmpty()) c.muted else c.dim,
                        fontSize = 11.5.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            if (railMembers.isNotEmpty()) {
                AgentStackTogglePill(
                    members = railMembers,
                    expanded = agentsRailOpen,
                    onClick = { agentsRailOpen = !agentsRailOpen },
                )
            }

            if (state.messages.isNotEmpty()) {
                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(CircleShape)
                        .clickable { onClearMessages() },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.DeleteOutline,
                        contentDescription = "清空记录",
                        tint = c.dim,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }

        // 1b. Integrated Live Focus Strip (待处理 · 执行中 · 近期/Pin) — Zero Tab Hopping!
        if (members.isNotEmpty()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(c.background)
                    .padding(start = 16.dp, end = 16.dp, top = 2.dp, bottom = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                FocusStripPill(
                    label = "待处理",
                    count = pendingCount,
                    dotColor = if (hasBlockedPending) c.blocked else c.done,
                    spinning = false,
                    showPin = false,
                    activeTint = pendingCount > 0,
                    modifier = Modifier.weight(1f),
                    onClick = { activeFocusSheet = FocusTab.PENDING },
                )
                FocusStripPill(
                    label = "执行中",
                    count = workingTerminals.size,
                    dotColor = c.working,
                    spinning = workingTerminals.isNotEmpty(),
                    showPin = false,
                    activeTint = workingTerminals.isNotEmpty(),
                    modifier = Modifier.weight(1f),
                    onClick = { activeFocusSheet = FocusTab.WORKING },
                )
                FocusStripPill(
                    label = "近期",
                    count = recentTotalCount,
                    dotColor = c.accent,
                    spinning = false,
                    showPin = pinnedTerminals.isNotEmpty(),
                    activeTint = false,
                    modifier = Modifier.weight(1f),
                    onClick = { activeFocusSheet = FocusTab.RECENT },
                )
            }
        }

        // 1c. Collapsible Live Agent Avatar Rail (default collapsed; 1-tap header avatar stack expands/retracts smoothly)
        AnimatedVisibility(
            visible = agentsRailOpen && railMembers.isNotEmpty() && showFloatingDockClearance,
            enter = expandVertically(
                animationSpec = spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = 500f),
            ) + fadeIn(tween(130)),
            exit = shrinkVertically(
                animationSpec = spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = 520f),
            ) + fadeOut(tween(95)),
        ) {
            AgentPresenceRail(
                members = railMembers,
                selectedKey = selectedTarget?.globalKey,
                onSelectMember = { member ->
                    if (selectedTarget?.globalKey == member.globalKey) {
                        onOpenTerminal(member.globalKey)
                    } else {
                        onSelectDispatchTarget(member.globalKey)
                        mentionOpen = false
                    }
                },
                onOpenTerminal = { member -> onOpenTerminal(member.globalKey) },
            )
        }
        HorizontalDivider(thickness = 0.6.dp, color = c.border)

        // 2. Recessed Obsidian Chat Canvas + Floating Scroll-to-Bottom FAB
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .background(c.canvas),
        ) {
            if (state.messages.isEmpty()) {
                DispatchEmptyCanvas(
                    hasHosts = state.hosts.isNotEmpty(),
                    hasOnlineMembers = railMembers.isNotEmpty(),
                    railExpanded = agentsRailOpen,
                    onOpenAddHost = onOpenAddHost,
                )
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                ) {
                    itemsIndexed(state.messages, key = { _, m -> m.id }) { idx, msg ->
                        val prev = state.messages.getOrNull(idx - 1)
                        val next = state.messages.getOrNull(idx + 1)

                        val needDivider = prev == null || (msg.createdMs - prev.createdMs >= DIVIDER_GAP_MS)
                        val samePrev = !needDivider &&
                            prev.role == msg.role &&
                            (msg.createdMs - prev.createdMs < GROUP_WINDOW_MS) &&
                            (msg.role == DispatchRole.USER || prev.globalKey == msg.globalKey)
                        val nextDivider = next == null || (next.createdMs - msg.createdMs >= DIVIDER_GAP_MS)
                        val sameNext = !nextDivider &&
                            next.role == msg.role &&
                            (next.createdMs - msg.createdMs < GROUP_WINDOW_MS) &&
                            (msg.role == DispatchRole.USER || next.globalKey == msg.globalKey)

                        Column(
                            modifier = Modifier.animateItem(
                                fadeInSpec = tween(durationMillis = 150),
                                fadeOutSpec = tween(durationMillis = 100),
                                placementSpec = null,
                            ),
                        ) {
                            if (needDivider) {
                                TimeDividerPill(
                                    label = formatDividerTime(msg.createdMs),
                                    modifier = Modifier.padding(top = if (prev != null) 14.dp else 2.dp, bottom = 8.dp),
                                )
                            }

                            if (msg.role == DispatchRole.USER) {
                                UserSpeechBubble(
                                    msg = msg,
                                    isFirst = !samePrev,
                                    isLast = !sameNext,
                                )
                            } else {
                                AgentSpeechBubble(
                                    msg = msg,
                                    liveMember = membersByKey[msg.globalKey],
                                    isFirst = !samePrev,
                                    isLast = !sameNext,
                                    isReplying = state.replyQuote?.messageId == msg.id,
                                    onSwipeReply = { onReplyTo(msg) },
                                    onToggleResolved = { onToggleResolved(msg.id) },
                                    onPromoteFyi = { onPromoteFyi(msg.id) },
                                    onToggleScreen = { onToggleScreen(msg.id) },
                                    onOpenTerminal = { onOpenTerminal(msg.globalKey) },
                                )
                            }
                        }
                    }
                }
            }

            // Floating Telegram Circular Scroll-to-Bottom FAB
            androidx.compose.animation.AnimatedVisibility(
                visible = isScrolledUp,
                enter = fadeIn() + slideInVertically { it / 2 },
                exit = fadeOut() + slideOutVertically { it / 2 },
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(14.dp),
            ) {
                Surface(
                    shape = CircleShape,
                    color = c.popover,
                    border = BorderStroke(1.dp, c.border),
                    shadowElevation = 4.dp,
                    modifier = Modifier
                        .size(38.dp)
                        .clickable {
                            scope.launch {
                                if (state.messages.isNotEmpty()) {
                                    listState.animateScrollToItem(state.messages.lastIndex)
                                }
                            }
                        },
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Rounded.ArrowDownward,
                            contentDescription = "回到底部",
                            tint = c.foreground,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }
        }

        // 3. Quiet Summary-First Drafting Indicator & Floating-Dock-Aware Telegram Composer
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(if (showFloatingDockClearance) c.canvas else c.background)
                .then(
                    if (showFloatingDockClearance) {
                        Modifier
                            .navigationBarsPadding()
                            .padding(bottom = 74.dp)
                    } else {
                        Modifier
                    },
                ),
        ) {
            AnimatedVisibility(
                visible = state.pendingUndoDismiss != null,
                enter = fadeIn(tween(150)) + expandVertically(),
                exit = fadeOut(tween(130)) + shrinkVertically(),
            ) {
                state.pendingUndoDismiss?.let { undo ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 6.dp)
                            .clip(RoundedCornerShape(13.dp))
                            .background(c.popover)
                            .border(0.8.dp, c.done.copy(alpha = 0.32f), RoundedCornerShape(13.dp))
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(7.dp)
                                .clip(CircleShape)
                                .background(c.done),
                        )
                        Text(
                            text = "已标为处理 · ${undo.label}",
                            color = c.foreground,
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
                                .clip(RoundedCornerShape(8.dp))
                                .background(c.accent.copy(alpha = 0.14f))
                                .clickable { onUndoDismiss() }
                                .padding(horizontal = 10.dp, vertical = 4.dp),
                        )
                    }
                }
            }

            AnimatedVisibility(visible = state.draftingAgents.isNotEmpty()) {
                val draftingLabel = remember(state.draftingAgents) {
                    when (state.draftingAgents.size) {
                        0 -> ""
                        1 -> "${state.draftingAgents[0]} 正在整理汇报…"
                        2 -> "${state.draftingAgents[0]}、${state.draftingAgents[1]} 正在整理汇报…"
                        else -> "${state.draftingAgents[0]} 等 ${state.draftingAgents.size} 位 Agent 正在整理汇报…"
                    }
                }
                val draftingAvatars = remember(state.draftingAgents, members) {
                    state.draftingAgents.map { name ->
                        val matched = members.find { it.displayName == name }
                        (matched?.record?.programName ?: "agent") to (matched?.globalKey ?: name)
                    }
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(c.canvas)
                        .padding(horizontal = 16.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    AgentAvatarCluster(
                        items = draftingAvatars,
                        avatarSize = 18.dp,
                        cutoutColor = c.canvas,
                    )
                    CircularProgressIndicator(
                        modifier = Modifier.size(11.dp),
                        strokeWidth = 1.4.dp,
                        color = c.dim,
                    )
                    Text(
                        text = draftingLabel,
                        color = c.muted,
                        fontSize = 11.5.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            HorizontalDivider(thickness = 0.8.dp, color = c.border)

            // Floating @Agent Mention Picker
            AnimatedVisibility(visible = mentionOpen && members.isNotEmpty()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 210.dp)
                        .padding(horizontal = 10.dp, vertical = 6.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(c.popover)
                        .border(1.dp, c.border, RoundedCornerShape(12.dp))
                        .padding(4.dp),
                ) {
                    LazyColumn {
                        itemsIndexed(members, key = { _, m -> m.globalKey }) { _, m ->
                            MemberRosterRow(
                                member = m,
                                cutoutColor = c.popover,
                                onMention = {
                                    onSelectDispatchTarget(m.globalKey)
                                    mentionOpen = false
                                },
                                onOpenTerminal = {
                                    mentionOpen = false
                                    onOpenTerminal(m.globalKey)
                                },
                            )
                        }
                    }
                }
            }

            // Slide-up Telegram 2-line Reply Quote Banner
            AnimatedVisibility(visible = state.replyQuote != null) {
                state.replyQuote?.let { q ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.Reply,
                            contentDescription = null,
                            tint = c.accent,
                            modifier = Modifier.size(16.dp),
                        )
                        Box(
                            modifier = Modifier
                                .width(2.5.dp)
                                .height(26.dp)
                                .clip(CircleShape)
                                .background(c.accent),
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "回复 ${q.senderName}",
                                color = c.accent,
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = q.previewText,
                                color = c.muted,
                                fontSize = 11.5.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Box(
                            modifier = Modifier
                                .size(24.dp)
                                .clip(CircleShape)
                                .clickable { onReplyTo(null) },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(Icons.Rounded.Close, contentDescription = "取消回复", tint = c.dim, modifier = Modifier.size(14.dp))
                        }
                    }
                    HorizontalDivider(thickness = 0.6.dp, color = c.border)
                }
            }

            // Single-row Telegram Pill Composer + @ trigger + Circular Paper-Plane Send
            val canSend = selectedTarget != null && draftText.isNotBlank()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                // Circular @ Picker Trigger
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .clip(CircleShape)
                        .background(if (mentionOpen) c.accent.copy(alpha = 0.16f) else c.surface)
                        .clickable { mentionOpen = !mentionOpen },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.AlternateEmail,
                        contentDescription = "点名 Agent",
                        tint = if (mentionOpen || selectedTarget != null) c.accent else c.muted,
                        modifier = Modifier.size(19.dp),
                    )
                }

                // Rounded Pill Input Capsule with Selected @Target chip
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 36.dp)
                        .clip(RoundedCornerShape(18.dp))
                        .background(if (c.isDark) c.surface else c.chrome)
                        .border(1.dp, if (draftText.isNotEmpty()) c.accent.copy(alpha = 0.55f) else c.border, RoundedCornerShape(18.dp))
                        .padding(horizontal = 12.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (selectedTarget != null) {
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(c.accent.copy(alpha = 0.16f))
                                .padding(start = 6.dp, end = 3.dp, top = 2.5.dp, bottom = 2.5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Row(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(5.dp))
                                    .clickable { mentionOpen = !mentionOpen },
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                AgentBrandGlyph(
                                    programName = selectedTarget.record.programName,
                                    isAgent = selectedTarget.record.isAgent,
                                    size = 13.dp,
                                    monochromeTint = c.accent,
                                )
                                Text(
                                    text = "@${selectedTarget.displayName}",
                                    color = c.accent,
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.widthIn(max = 88.dp),
                                )
                            }
                            Box(
                                modifier = Modifier
                                    .size(18.dp)
                                    .clip(CircleShape)
                                    .background(c.accent.copy(alpha = 0.14f))
                                    .clickable { onSelectDispatchTarget(null) },
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Close,
                                    contentDescription = "清除 @Agent",
                                    tint = c.accent,
                                    modifier = Modifier.size(11.dp),
                                )
                            }
                        }
                    }

                    Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                        if (draftText.isEmpty()) {
                            Text(
                                text = if (selectedTarget != null) "输入回复或指令…" else "点左下角 @ 选 Agent…",
                                color = c.dim,
                                fontSize = 13.5.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        BasicTextField(
                            value = draftText,
                            onValueChange = { next ->
                                if (next == "@" && selectedTarget == null) {
                                    mentionOpen = true
                                } else {
                                    draftText = next
                                }
                            },
                            textStyle = TextStyle(color = c.foreground, fontSize = 13.5.sp, lineHeight = 19.sp),
                            cursorBrush = SolidColor(c.accent),
                            maxLines = 4,
                            modifier = Modifier
                                .fillMaxWidth()
                                .onPreviewKeyEvent { ev ->
                                    if (ev.type == KeyEventType.KeyDown &&
                                        ev.key == Key.Backspace &&
                                        draftText.isEmpty() &&
                                        selectedTarget != null
                                    ) {
                                        onSelectDispatchTarget(null)
                                        true
                                    } else {
                                        false
                                    }
                                },
                        )
                    }
                }

                // Iconic Telegram Circular Paper-Plane Send Button
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .clip(CircleShape)
                        .background(if (canSend) c.accent else c.foreground.copy(alpha = 0.08f))
                        .clickable(enabled = canSend) {
                            val target = selectedTarget ?: return@clickable
                            val body = draftText.trim()
                            if (body.isNotEmpty()) {
                                draftText = ""
                                onSendReply(target, body)
                            }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.Send,
                        contentDescription = "发送",
                        tint = if (canSend) c.accentForeground else c.dim,
                        modifier = Modifier.size(17.dp),
                    )
                }
            }
        }
    }

    // 4. Velvety Integrated Live Focus Sheet (待处理 · 执行中 · 近期 & 跨端置顶)
    activeFocusSheet?.let { selectedTab ->
        ModalBottomSheet(
            onDismissRequest = { activeFocusSheet = null },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = c.popover,
            contentColor = c.foreground,
        ) {
            LiveFocusSheetContent(
                selectedTab = selectedTab,
                pendingTerminals = pendingTerminals,
                workingTerminals = workingTerminals,
                pinnedTerminals = pinnedTerminals,
                recentNonPinned = recentNonPinned,
                cardSummaries = state.cardSummaries,
                latestBubbleByKey = latestBubbleByKey,
                blockedSubAgentsByParent = blockedSubAgentsByParent,
                isPinned = { term -> state.isTerminalPinned(term) },
                hasBlockedPending = hasBlockedPending,
                hasSummaryModel = state.activeSummaryModel != null,
                onSelectTab = { activeFocusSheet = it },
                onRefreshSummaries = onRefreshSummaries,
                onOpenTerminal = { key ->
                    activeFocusSheet = null
                    onOpenTerminal(key)
                },
                onReplyToTerminal = { term ->
                    activeFocusSheet = null
                    mentionOpen = false
                    val existingBubble = latestBubbleByKey[term.globalKey]?.takeIf { !it.isResolved }
                    if (existingBubble != null) {
                        onReplyTo(existingBubble)
                    } else {
                        onSelectDispatchTarget(term.globalKey)
                    }
                },
                onResolvePending = { key -> onResolveTerminalPending(key) },
                onTogglePin = { key -> onTogglePinTerminal(key) },
            )
        }
    }
}

@Composable
private fun TimeDividerPill(label: String, modifier: Modifier = Modifier) {
    val c = LocalAnywhereColors.current
    Box(modifier = modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Box(
            modifier = Modifier
                .clip(CircleShape)
                .background(if (c.isDark) mixColor(c.surface, c.selected, 0.55f).copy(alpha = 0.85f) else c.foreground.copy(alpha = 0.08f))
                .border(0.6.dp, c.foreground.copy(alpha = 0.07f), CircleShape)
                .padding(horizontal = 10.dp, vertical = 3.dp),
        ) {
            Text(
                text = label,
                color = c.muted,
                fontSize = 10.5.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Medium,
            )
        }
    }
}

@Composable
private fun UserSpeechBubble(
    msg: DispatchMessage,
    isFirst: Boolean,
    isLast: Boolean,
) {
    val c = LocalAnywhereColors.current
    val shape = RoundedCornerShape(
        topStart = 16.dp,
        topEnd = if (isFirst) 16.dp else 5.dp,
        bottomStart = 16.dp,
        bottomEnd = if (isLast) 4.dp else 5.dp,
    )

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = if (isFirst) 10.dp else 3.dp, start = 48.dp),
        horizontalAlignment = Alignment.End,
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 310.dp)
                .clip(shape)
                .background(c.outgoingBubble)
                .border(0.8.dp, c.accent.copy(alpha = if (c.isDark) 0.22f else 0.18f), shape)
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            // Telegram 2-line accent-bar quote block
            if (!msg.quoteName.isNullOrBlank()) {
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(7.dp))
                        .background(c.accent.copy(alpha = if (c.isDark) 0.16f else 0.12f))
                        .padding(horizontal = 8.dp, vertical = 5.dp),
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(modifier = Modifier.width(2.5.dp).height(26.dp).clip(CircleShape).background(c.accent))
                    Column {
                        Text(msg.quoteName, color = c.accent, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(msg.quoteText.orEmpty(), color = c.foreground.copy(alpha = 0.78f), fontSize = 11.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }

            if (msg.targetNames.isNotEmpty()) {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    msg.targetNames.forEach { target ->
                        Text(
                            text = "@$target",
                            color = c.accent,
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier
                                .clip(RoundedCornerShape(5.dp))
                                .background(c.accent.copy(alpha = 0.16f))
                                .padding(horizontal = 6.dp, vertical = 1.dp),
                        )
                    }
                }
            }

            Text(
                text = msg.text,
                color = c.foreground,
                fontSize = 13.5.sp,
                lineHeight = 19.5.sp,
            )

            // In-bubble bottom-right clock + Telegram double-checkmarks
            Row(
                modifier = Modifier.align(Alignment.End),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = formatClock(msg.createdMs),
                    color = c.muted.copy(alpha = 0.8f),
                    fontSize = 10.sp,
                    fontFamily = FontFamily.Monospace,
                )
                when (msg.deliveryState) {
                    DeliveryState.SENDING -> CircularProgressIndicator(modifier = Modifier.size(10.dp), strokeWidth = 1.5.dp, color = c.muted)
                    DeliveryState.SENT -> Icon(Icons.Rounded.DoneAll, contentDescription = null, tint = c.accent, modifier = Modifier.size(14.dp))
                    DeliveryState.FAILED -> Text("失败", color = c.blocked, fontSize = 10.sp, fontWeight = FontWeight.Medium)
                }
            }
        }

        if (!msg.errorText.isNullOrBlank()) {
            Text(
                text = msg.errorText,
                color = c.blocked,
                fontSize = 11.sp,
                modifier = Modifier.padding(top = 3.dp, end = 4.dp),
            )
        }
    }
}

@Composable
private fun AgentSpeechBubble(
    msg: DispatchMessage,
    liveMember: UnifiedTerminal?,
    isFirst: Boolean,
    isLast: Boolean,
    isReplying: Boolean,
    onSwipeReply: () -> Unit,
    onToggleResolved: () -> Unit,
    onPromoteFyi: () -> Unit,
    onToggleScreen: () -> Unit,
    onOpenTerminal: () -> Unit,
) {
    val c = LocalAnywhereColors.current
    val scope = rememberCoroutineScope()
    val dragX = remember { Animatable(0f) }

    val nameColor = senderTone(msg.globalKey, c.isDark)
    val bubbleBg = when {
        msg.isBlockedPending -> mixColor(c.incomingBubble, c.blocked, if (c.isDark) 0.11f else 0.08f)
        msg.isActionPending -> mixColor(c.incomingBubble, c.done, if (c.isDark) 0.09f else 0.065f)
        msg.isResolved -> c.settledBubble
        else -> c.incomingBubble
    }
    val bubbleBorder = when {
        isReplying -> c.accent
        msg.isBlockedPending -> c.blocked.copy(alpha = 0.36f)
        msg.isActionPending -> c.done.copy(alpha = 0.28f)
        else -> c.foreground.copy(alpha = if (c.isDark) 0.05f else 0.08f)
    }
    val shape = RoundedCornerShape(
        topStart = if (isFirst) 16.dp else 5.dp,
        topEnd = 16.dp,
        bottomEnd = 16.dp,
        bottomStart = if (isLast) 4.dp else 5.dp,
    )

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = if (isFirst) 10.dp else 3.dp, end = 24.dp)
            .pointerInput(msg.id) {
                detectHorizontalDragGestures(
                    onHorizontalDrag = { _, delta ->
                        val next = (dragX.value + delta).coerceIn(0f, 72f)
                        scope.launch { dragX.snapTo(next) }
                    },
                    onDragEnd = {
                        val triggered = dragX.value >= 44f
                        scope.launch { dragX.animateTo(0f, spring(dampingRatio = 0.72f, stiffness = 480f)) }
                        if (triggered) onSwipeReply()
                    },
                    onDragCancel = {
                        scope.launch { dragX.animateTo(0f, spring()) }
                    },
                )
            },
    ) {
        // Subtle swipe-to-reply indicator revealed behind bubble on drag
        if (dragX.value > 12f) {
            Box(
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .size(28.dp)
                    .clip(CircleShape)
                    .background(c.accent.copy(alpha = (dragX.value / 72f) * 0.25f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.AutoMirrored.Rounded.Reply, contentDescription = null, tint = c.accent, modifier = Modifier.size(16.dp))
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .offset { IntOffset(dragX.value.roundToInt(), 0) },
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // Telegram Bottom-Aligned Circular Smoked-Glass Agent Avatar (on LAST bubble of each consecutive group)
            if (isLast) {
                val liveAttention = liveMember?.attention ?: when (msg.statusWord) {
                    "blocked" -> EffectiveAttention.BLOCKED
                    "error" -> EffectiveAttention.ERROR
                    "working" -> EffectiveAttention.WORKING
                    "done" -> EffectiveAttention.DONE
                    else -> EffectiveAttention.IDLE
                }
                AgentAvatar(
                    programName = liveMember?.record?.programName ?: msg.programName,
                    identityKey = msg.globalKey,
                    isAgent = liveMember?.record?.isAgent ?: true,
                    attention = liveAttention,
                    size = 34.dp,
                    cutoutColor = c.canvas,
                    showStatusPip = true,
                    showWorkingRing = false,
                    modifier = Modifier.clickable { onOpenTerminal() },
                )
            } else {
                Spacer(Modifier.width(34.dp))
            }

            // Content-Hugging Telegram Incoming Speech Bubble
            Column(
                modifier = Modifier
                    .widthIn(max = 310.dp)
                    .then(if (msg.screenExpanded) Modifier.fillMaxWidth() else Modifier)
                    .clip(shape)
                    .background(bubbleBg)
                    .border(0.9.dp, bubbleBorder, shape)
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                // Colored Sender Name INSIDE top of first bubble in group
                if (isFirst) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = msg.senderName,
                            color = nameColor.copy(alpha = if (msg.isResolved) 0.82f else 1f),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.clickable { onOpenTerminal() },
                        )
                        if (msg.locationLabel.isNotBlank()) {
                            Text(
                                text = msg.locationLabel,
                                color = c.dim.copy(alpha = 0.8f),
                                fontSize = 10.5.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }

                // Report Body
                Text(
                    text = msg.text,
                    color = c.foreground.copy(alpha = if (msg.isResolved) 0.76f else 1f),
                    fontSize = 13.5.sp,
                    lineHeight = 19.5.sp,
                )

                // Collapsible 16-line Terminal Raw Screen Preview (pure browsing)
                AnimatedVisibility(visible = msg.screenExpanded) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 3.dp)
                            .clip(RoundedCornerShape(9.dp))
                            .background(if (c.isDark) c.chrome else c.surface)
                            .border(0.8.dp, c.border, RoundedCornerShape(9.dp)),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(c.foreground.copy(alpha = 0.04f))
                                .padding(horizontal = 9.dp, vertical = 5.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("终端原屏 · 16 行", color = c.dim, fontSize = 10.sp, fontFamily = FontFamily.Monospace)
                            Text(
                                text = "收起",
                                color = c.muted,
                                fontSize = 10.5.sp,
                                modifier = Modifier.clickable { onToggleScreen() },
                            )
                        }
                        HorizontalDivider(thickness = 0.6.dp, color = c.border)
                        Text(
                            text = if (msg.screenLoading) "读取屏幕中…" else (msg.screenPreview ?: "(无屏幕输出)"),
                            color = c.muted,
                            fontSize = 10.5.sp,
                            lineHeight = 15.sp,
                            fontFamily = FontFamily.Monospace,
                            modifier = Modifier.padding(8.dp),
                        )
                    }
                }

                // Bottom-row actions + Telegram clock & reversible status cluster
                Row(
                    modifier = Modifier.padding(top = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (msg.isPermissionPending) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(7.dp))
                                .background(c.blocked)
                                .clickable { onOpenTerminal() }
                                .padding(horizontal = 9.dp, vertical = 4.dp),
                        ) {
                            Text("前往审批 ↗", color = androidx.compose.ui.graphics.Color.White, fontSize = 11.sp, fontWeight = FontWeight.Medium)
                        }
                    } else {
                        // Subtle compact quick links (zero visual clutter)
                        Text(
                            text = "回复",
                            color = c.dim,
                            fontSize = 10.5.sp,
                            modifier = Modifier
                                .clip(RoundedCornerShape(4.dp))
                                .clickable { onSwipeReply() }
                                .padding(horizontal = 4.dp, vertical = 2.dp),
                        )
                        Text(
                            text = if (msg.screenExpanded) "收起" else "原屏",
                            color = c.dim,
                            fontSize = 10.5.sp,
                            modifier = Modifier
                                .clip(RoundedCornerShape(4.dp))
                                .clickable { onToggleScreen() }
                                .padding(horizontal = 4.dp, vertical = 2.dp),
                        )
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
                            contentDescription = "进入终端",
                            tint = c.dim,
                            modifier = Modifier
                                .size(14.dp)
                                .clickable { onOpenTerminal() },
                        )
                    }

                    Spacer(Modifier.weight(1f, fill = false).widthIn(min = 10.dp))

                    // Right Status + Clock cluster
                    when {
                        msg.isActionPending -> {
                            val tone = if (msg.isBlockedPending) c.blocked else c.done
                            val lbl = if (msg.isPermissionPending) "待审批" else if (msg.isBlockedPending) "待确认" else "待处理"
                            Row(
                                modifier = Modifier
                                    .clip(CircleShape)
                                    .background(tone.copy(alpha = 0.14f))
                                    .border(0.8.dp, tone.copy(alpha = 0.32f), CircleShape)
                                    .clickable { onToggleResolved() }
                                    .padding(horizontal = 7.dp, vertical = 2.5.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Box(modifier = Modifier.size(8.dp).border(1.3.dp, tone, CircleShape))
                                Text(lbl, color = tone, fontSize = 10.sp, fontWeight = FontWeight.Medium)
                            }
                            Text(formatClock(msg.createdMs), color = c.dim, fontSize = 10.sp, fontFamily = FontFamily.Monospace)
                        }
                        msg.isFyiPending -> {
                            Text(
                                text = "通知",
                                color = c.dim,
                                fontSize = 10.sp,
                                modifier = Modifier
                                    .clip(CircleShape)
                                    .background(c.foreground.copy(alpha = 0.06f))
                                    .clickable { onPromoteFyi() }
                                    .padding(horizontal = 6.dp, vertical = 2.dp),
                            )
                            Box(
                                modifier = Modifier
                                    .size(18.dp)
                                    .clip(CircleShape)
                                    .background(c.foreground.copy(alpha = 0.07f))
                                    .border(0.8.dp, c.foreground.copy(alpha = 0.16f), CircleShape)
                                    .clickable { onToggleResolved() },
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(Icons.Rounded.Check, contentDescription = "归档", tint = c.muted, modifier = Modifier.size(11.dp))
                            }
                            Text(formatClock(msg.createdMs), color = c.dim, fontSize = 10.sp, fontFamily = FontFamily.Monospace)
                        }
                        else -> {
                            Row(
                                modifier = Modifier
                                    .clip(CircleShape)
                                    .clickable { onToggleResolved() }
                                    .padding(horizontal = 4.dp, vertical = 1.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(3.dp),
                            ) {
                                Text(formatClock(msg.createdMs), color = c.dim, fontSize = 10.sp, fontFamily = FontFamily.Monospace)
                                Icon(
                                    imageVector = if (msg.resolvedByReply) Icons.Rounded.DoneAll else Icons.Rounded.Check,
                                    contentDescription = "点击可恢复待处理",
                                    tint = if (msg.resolvedByReply) c.accent.copy(alpha = 0.85f) else c.dim,
                                    modifier = Modifier.size(if (msg.resolvedByReply) 13.dp else 11.5.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * Compact Apple-style header capsule showing up to 3 overlapping live Agent avatars + count + rotating chevron.
 * Acts as the single unified trigger to unfold or tuck away the horizontal [AgentPresenceRail].
 */
@Composable
private fun AgentStackTogglePill(
    members: List<UnifiedTerminal>,
    expanded: Boolean,
    onClick: () -> Unit,
) {
    val c = LocalAnywhereColors.current
    val previewPairs = remember(members) {
        members.take(3).map { it.record.programName to it.globalKey }
    }
    val chevronRotation by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        animationSpec = spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = 500f),
        label = "agent-rail-chevron",
    )
    val pillBg = if (expanded) c.accent.copy(alpha = if (c.isDark) 0.14f else 0.10f) else c.surface
    val pillBorder = if (expanded) c.accent.copy(alpha = 0.34f) else c.border

    Row(
        modifier = Modifier
            .height(34.dp)
            .clip(CircleShape)
            .background(pillBg)
            .border(0.75.dp, pillBorder, CircleShape)
            .clickable { onClick() }
            .padding(start = 6.dp, end = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        AgentAvatarCluster(
            items = previewPairs,
            avatarSize = 22.dp,
            cutoutColor = if (expanded) mixColor(c.background, c.accent, if (c.isDark) 0.14f else 0.10f) else c.surface,
        )
        Text(
            text = members.size.toString(),
            color = if (expanded) c.accent else c.muted,
            fontSize = 11.5.sp,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Medium,
        )
        Icon(
            imageVector = Icons.Rounded.ExpandMore,
            contentDescription = if (expanded) "收起 Agent 头像栏" else "展开 Agent 头像栏",
            tint = if (expanded) c.accent else c.dim,
            modifier = Modifier
                .size(15.dp)
                .graphicsLayer { rotationZ = chevronRotation },
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun AgentPresenceRail(
    members: List<UnifiedTerminal>,
    selectedKey: String?,
    onSelectMember: (UnifiedTerminal) -> Unit,
    onOpenTerminal: (UnifiedTerminal) -> Unit,
) {
    val c = LocalAnywhereColors.current
    LazyRow(
        modifier = Modifier
            .fillMaxWidth()
            .background(c.background),
        contentPadding = PaddingValues(start = 14.dp, end = 14.dp, top = 2.dp, bottom = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(items = members, key = { it.globalKey }) { member ->
            val selected = member.globalKey == selectedKey
            val isActive = member.attention == EffectiveAttention.BLOCKED ||
                member.attention == EffectiveAttention.ERROR ||
                member.attention == EffectiveAttention.WORKING ||
                member.attention == EffectiveAttention.DONE
            Column(
                modifier = Modifier
                    .width(56.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .combinedClickable(
                        onClick = { onSelectMember(member) },
                        onLongClick = { onOpenTerminal(member) },
                    )
                    .padding(vertical = 2.dp, horizontal = 2.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                AgentAvatar(
                    programName = member.record.programName,
                    identityKey = member.globalKey,
                    isAgent = member.record.isAgent,
                    attention = member.attention,
                    size = 42.dp,
                    selected = selected,
                    cutoutColor = c.background,
                    showStatusPip = true,
                    showWorkingRing = true,
                )
                Text(
                    text = member.displayName,
                    color = when {
                        selected -> c.accent
                        isActive -> c.foreground.copy(alpha = 0.92f)
                        else -> c.muted
                    },
                    fontSize = 10.5.sp,
                    fontWeight = when {
                        selected -> FontWeight.SemiBold
                        isActive -> FontWeight.Medium
                        else -> FontWeight.Normal
                    },
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

@Composable
private fun MemberRosterRow(
    member: UnifiedTerminal,
    cutoutColor: Color,
    onMention: () -> Unit,
    onOpenTerminal: () -> Unit,
) {
    val c = LocalAnywhereColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .clickable { onMention() }
            .padding(horizontal = 8.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        AgentAvatar(
            programName = member.record.programName,
            identityKey = member.globalKey,
            isAgent = member.record.isAgent,
            attention = member.attention,
            size = 32.dp,
            cutoutColor = cutoutColor,
            showStatusPip = true,
            showWorkingRing = true,
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(member.displayName, color = c.foreground, fontSize = 13.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(member.locationLabel, color = c.dim, fontSize = 10.5.sp, fontFamily = FontFamily.Monospace, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Box(
            modifier = Modifier
                .size(28.dp)
                .clip(CircleShape)
                .clickable { onOpenTerminal() },
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Rounded.Terminal, contentDescription = "打开终端", tint = c.muted, modifier = Modifier.size(16.dp))
        }
    }
}

@Composable
private fun DispatchEmptyCanvas(
    hasHosts: Boolean,
    hasOnlineMembers: Boolean,
    railExpanded: Boolean,
    onOpenAddHost: () -> Unit,
) {
    val c = LocalAnywhereColors.current
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(28.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        CalmRippleEmblem(
            tone = c.accent,
            ringTone = c.foreground,
        )
        Spacer(Modifier.height(14.dp))
        Text(
            text = if (hasHosts) "此刻无事" else "Anywhere · 此刻",
            color = c.foreground,
            fontSize = 16.5.sp,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = (-0.2).sp,
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = when {
                !hasHosts -> "直连任意 SSH 节点，零服务端侵入"
                hasOnlineMembers && railExpanded -> "轻点上方头像即可 @ 唤起，进展与求助会自然浮现"
                hasOnlineMembers -> "轻点右上头像组或左下角 @ 唤起，进展与求助会自然浮现"
                else -> "进展与求助会自然浮现，随时 @ 唤起"
            },
            color = c.dim,
            fontSize = 12.5.sp,
            textAlign = TextAlign.Center,
        )
        if (!hasHosts) {
            Spacer(Modifier.height(18.dp))
            Box(
                modifier = Modifier
                    .clip(CircleShape)
                    .background(c.accent)
                    .clickable { onOpenAddHost() }
                    .padding(horizontal = 20.dp, vertical = 10.dp),
            ) {
                Text("+ 添加节点", color = c.accentForeground, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
private fun CalmRippleEmblem(
    tone: Color,
    ringTone: Color,
) {
    Canvas(modifier = Modifier.size(62.dp)) {
        val center = this.center
        val outerR = size.minDimension * 0.47f
        val midR = size.minDimension * 0.30f
        val haloR = size.minDimension * 0.16f
        val coreR = size.minDimension * 0.068f

        drawCircle(
            color = ringTone.copy(alpha = 0.11f),
            radius = outerR,
            center = center,
            style = Stroke(width = 1.dp.toPx()),
        )
        drawCircle(
            color = ringTone.copy(alpha = 0.22f),
            radius = midR,
            center = center,
            style = Stroke(width = 1.15.dp.toPx()),
        )
        drawCircle(
            color = tone.copy(alpha = 0.15f),
            radius = haloR,
            center = center,
        )
        drawCircle(
            color = tone.copy(alpha = 0.92f),
            radius = coreR,
            center = center,
        )
    }
}

@Composable
private fun FocusStripPill(
    label: String,
    count: Int,
    dotColor: Color,
    spinning: Boolean,
    showPin: Boolean,
    activeTint: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val c = LocalAnywhereColors.current
    val bg = when {
        activeTint -> dotColor.copy(alpha = if (c.isDark) 0.12f else 0.09f)
        else -> c.surface
    }
    val stroke = when {
        activeTint -> dotColor.copy(alpha = if (c.isDark) 0.26f else 0.22f)
        else -> c.border
    }
    Row(
        modifier = modifier
            .height(32.dp)
            .clip(RoundedCornerShape(9.dp))
            .background(bg)
            .border(0.7.dp, stroke, RoundedCornerShape(9.dp))
            .clickable { onClick() }
            .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        when {
            spinning -> {
                CircularProgressIndicator(
                    modifier = Modifier.size(10.dp),
                    strokeWidth = 1.4.dp,
                    color = dotColor,
                )
                Spacer(Modifier.width(5.dp))
            }
            showPin -> {
                Icon(
                    imageVector = Icons.Rounded.PushPin,
                    contentDescription = null,
                    tint = c.accent.copy(alpha = 0.85f),
                    modifier = Modifier.size(11.dp),
                )
                Spacer(Modifier.width(4.dp))
            }
            count > 0 && activeTint -> {
                Box(
                    modifier = Modifier
                        .size(5.5.dp)
                        .clip(CircleShape)
                        .background(dotColor),
                )
                Spacer(Modifier.width(5.dp))
            }
        }
        Text(
            text = label,
            color = if (activeTint) c.foreground else c.muted,
            fontSize = 12.sp,
            fontWeight = if (activeTint) FontWeight.Medium else FontWeight.Normal,
            maxLines = 1,
        )
        if (count > 0) {
            Spacer(Modifier.width(4.dp))
            Text(
                text = count.toString(),
                color = if (activeTint) dotColor else c.dim,
                fontSize = 11.5.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = if (activeTint) FontWeight.SemiBold else FontWeight.Normal,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun LiveFocusSheetContent(
    selectedTab: FocusTab,
    pendingTerminals: List<UnifiedTerminal>,
    workingTerminals: List<UnifiedTerminal>,
    pinnedTerminals: List<UnifiedTerminal>,
    recentNonPinned: List<UnifiedTerminal>,
    cardSummaries: Map<String, String>,
    latestBubbleByKey: Map<String, DispatchMessage>,
    blockedSubAgentsByParent: Map<String, Int>,
    isPinned: (UnifiedTerminal) -> Boolean,
    hasBlockedPending: Boolean,
    hasSummaryModel: Boolean,
    onSelectTab: (FocusTab) -> Unit,
    onRefreshSummaries: () -> Unit,
    onOpenTerminal: (String) -> Unit,
    onReplyToTerminal: (UnifiedTerminal) -> Unit,
    onResolvePending: (String) -> Unit,
    onTogglePin: (String) -> Unit,
) {
    val c = LocalAnywhereColors.current

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 22.dp),
    ) {
        // Segment Header Row inside Sheet (Linear-grade crisp switcher)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 12.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            FocusSheetSegment(
                label = "待处理",
                count = pendingTerminals.size,
                dotColor = if (hasBlockedPending) c.blocked else c.done,
                selected = selectedTab == FocusTab.PENDING,
                onClick = { onSelectTab(FocusTab.PENDING) },
            )
            FocusSheetSegment(
                label = "执行中",
                count = workingTerminals.size,
                dotColor = c.working,
                selected = selectedTab == FocusTab.WORKING,
                onClick = { onSelectTab(FocusTab.WORKING) },
            )
            FocusSheetSegment(
                label = "近期",
                count = pinnedTerminals.size + recentNonPinned.size,
                dotColor = null,
                selected = selectedTab == FocusTab.RECENT,
                onClick = { onSelectTab(FocusTab.RECENT) },
            )
            Spacer(Modifier.weight(1f))
            if (hasSummaryModel) {
                Box(
                    modifier = Modifier
                        .size(32.dp)
                        .clip(CircleShape)
                        .clickable { onRefreshSummaries() },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Refresh,
                        contentDescription = "刷新摘要",
                        tint = c.dim,
                        modifier = Modifier.size(17.dp),
                    )
                }
            }
        }
        HorizontalDivider(thickness = 0.6.dp, color = c.border)

        val isEmpty = when (selectedTab) {
            FocusTab.PENDING -> pendingTerminals.isEmpty()
            FocusTab.WORKING -> workingTerminals.isEmpty()
            FocusTab.RECENT -> pinnedTerminals.isEmpty() && recentNonPinned.isEmpty()
        }

        if (isEmpty) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 44.dp, horizontal = 24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = when (selectedTab) {
                        FocusTab.PENDING -> "全部已清空"
                        FocusTab.WORKING -> "当前没有执行中的 Agent"
                        FocusTab.RECENT -> "暂无置顶或近期记录"
                    },
                    color = c.muted,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                )
                Text(
                    text = when (selectedTab) {
                        FocusTab.PENDING -> "Agent 完成任务或等待确认时会自动汇总到这里"
                        FocusTab.WORKING -> "新任务启动后会实时展示 10–17 字进展摘要"
                        FocusTab.RECENT -> "点击右侧图钉可跨端同步置顶，同时保留最近 5 个访问"
                    },
                    color = c.dim,
                    fontSize = 12.sp,
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 200.dp, max = 480.dp),
                contentPadding = PaddingValues(vertical = 4.dp),
            ) {
                when (selectedTab) {
                    FocusTab.PENDING -> {
                        itemsIndexed(pendingTerminals, key = { _, t -> "pend-${t.globalKey}" }) { idx, item ->
                            FocusTerminalRow(
                                item = item,
                                aiSummary = cardSummaries[item.globalKey]
                                    ?: latestBubbleByKey[item.globalKey]?.text,
                                pinned = isPinned(item),
                                showResolve = item.attention != EffectiveAttention.BLOCKED &&
                                    item.attention != EffectiveAttention.ERROR,
                                blockedSubAgentCount = blockedSubAgentsByParent[item.globalKey] ?: 0,
                                onOpenTerminal = { onOpenTerminal(item.globalKey) },
                                onReply = { onReplyToTerminal(item) },
                                onResolve = { onResolvePending(item.globalKey) },
                                onTogglePin = { onTogglePin(item.globalKey) },
                            )
                            if (idx < pendingTerminals.lastIndex) {
                                HorizontalDivider(
                                    modifier = Modifier.padding(horizontal = 16.dp),
                                    thickness = 0.6.dp,
                                    color = c.border,
                                )
                            }
                        }
                    }
                    FocusTab.WORKING -> {
                        itemsIndexed(workingTerminals, key = { _, t -> "work-${t.globalKey}" }) { idx, item ->
                            FocusTerminalRow(
                                item = item,
                                aiSummary = cardSummaries[item.globalKey],
                                pinned = isPinned(item),
                                showResolve = false,
                                blockedSubAgentCount = blockedSubAgentsByParent[item.globalKey] ?: 0,
                                onOpenTerminal = { onOpenTerminal(item.globalKey) },
                                onReply = { onReplyToTerminal(item) },
                                onResolve = {},
                                onTogglePin = { onTogglePin(item.globalKey) },
                            )
                            if (idx < workingTerminals.lastIndex) {
                                HorizontalDivider(
                                    modifier = Modifier.padding(horizontal = 16.dp),
                                    thickness = 0.6.dp,
                                    color = c.border,
                                )
                            }
                        }
                    }
                    FocusTab.RECENT -> {
                        if (pinnedTerminals.isNotEmpty()) {
                            item(key = "hdr-pinned") {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 2.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.PushPin,
                                        contentDescription = null,
                                        tint = c.accent.copy(alpha = 0.85f),
                                        modifier = Modifier.size(11.dp),
                                    )
                                    Text(
                                        text = "已置顶 · ${pinnedTerminals.size}",
                                        color = c.dim,
                                        fontSize = 11.5.sp,
                                        fontWeight = FontWeight.Medium,
                                    )
                                }
                            }
                            itemsIndexed(pinnedTerminals, key = { _, t -> "pin-${t.globalKey}" }) { idx, item ->
                                FocusTerminalRow(
                                    item = item,
                                    aiSummary = cardSummaries[item.globalKey]
                                        ?: latestBubbleByKey[item.globalKey]?.text,
                                    pinned = true,
                                    showResolve = false,
                                    blockedSubAgentCount = blockedSubAgentsByParent[item.globalKey] ?: 0,
                                    onOpenTerminal = { onOpenTerminal(item.globalKey) },
                                    onReply = { onReplyToTerminal(item) },
                                    onResolve = {},
                                    onTogglePin = { onTogglePin(item.globalKey) },
                                )
                                if (idx < pinnedTerminals.lastIndex) {
                                    HorizontalDivider(
                                        modifier = Modifier.padding(horizontal = 16.dp),
                                        thickness = 0.6.dp,
                                        color = c.border,
                                    )
                                }
                            }
                        }
                        if (recentNonPinned.isNotEmpty()) {
                            item(key = "hdr-recent") {
                                Text(
                                    text = "近期访问 · ${recentNonPinned.size}",
                                    color = c.dim,
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.Medium,
                                    modifier = Modifier.padding(
                                        start = 16.dp,
                                        end = 16.dp,
                                        top = if (pinnedTerminals.isNotEmpty()) 14.dp else 8.dp,
                                        bottom = 2.dp,
                                    ),
                                )
                            }
                            itemsIndexed(recentNonPinned, key = { _, t -> "rec-${t.globalKey}" }) { idx, item ->
                                FocusTerminalRow(
                                    item = item,
                                    aiSummary = cardSummaries[item.globalKey]
                                        ?: latestBubbleByKey[item.globalKey]?.text,
                                    pinned = false,
                                    showResolve = false,
                                    blockedSubAgentCount = blockedSubAgentsByParent[item.globalKey] ?: 0,
                                    onOpenTerminal = { onOpenTerminal(item.globalKey) },
                                    onReply = { onReplyToTerminal(item) },
                                    onResolve = {},
                                    onTogglePin = { onTogglePin(item.globalKey) },
                                )
                                if (idx < recentNonPinned.lastIndex) {
                                    HorizontalDivider(
                                        modifier = Modifier.padding(horizontal = 16.dp),
                                        thickness = 0.6.dp,
                                        color = c.border,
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

@Composable
private fun FocusSheetSegment(
    label: String,
    count: Int,
    dotColor: Color?,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val c = LocalAnywhereColors.current
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(9.dp))
            .background(if (selected) c.selected else Color.Transparent)
            .border(
                width = if (selected) 0.7.dp else 0.dp,
                color = if (selected) c.foreground.copy(alpha = 0.09f) else Color.Transparent,
                shape = RoundedCornerShape(9.dp),
            )
            .clickable { onClick() }
            .padding(horizontal = 11.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        if (dotColor != null && count > 0) {
            Box(modifier = Modifier.size(6.dp).clip(CircleShape).background(dotColor))
        }
        Text(
            text = if (count > 0) "$label $count" else label,
            color = if (selected) c.foreground else c.muted,
            fontSize = 13.sp,
            fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
        )
    }
}

@Composable
private fun FocusTerminalRow(
    item: UnifiedTerminal,
    aiSummary: String?,
    pinned: Boolean,
    showResolve: Boolean,
    blockedSubAgentCount: Int = 0,
    onOpenTerminal: () -> Unit,
    onReply: () -> Unit,
    onResolve: () -> Unit,
    onTogglePin: () -> Unit,
) {
    val c = LocalAnywhereColors.current
    val isBlocked = item.attention == EffectiveAttention.BLOCKED || item.attention == EffectiveAttention.ERROR
    val hasAiSummary = !aiSummary.isNullOrBlank()
    val summary = aiSummary?.takeIf { it.isNotBlank() }
        ?: item.record.status?.msg?.takeIf { it.isNotBlank() }
        ?: item.record.title.takeIf { it.isNotBlank() && it != item.displayName }
        ?: when (item.attention) {
            EffectiveAttention.BLOCKED -> if (item.record.status?.kind == "permission") "等待权限审批" else "等待你的确认或输入"
            EffectiveAttention.WORKING -> "正在执行任务…"
            EffectiveAttention.DONE -> "本轮已完成"
            else -> item.record.effectiveCwd
        }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onOpenTerminal() }
            .padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.Top,
    ) {
        AgentAvatar(
            programName = item.record.programName,
            identityKey = item.globalKey,
            isAgent = item.record.isAgent,
            attention = item.attention,
            size = 38.dp,
            cutoutColor = c.popover,
            showStatusPip = true,
            showWorkingRing = true,
            modifier = Modifier.padding(top = 1.dp),
        )

        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = item.displayName,
                    color = c.foreground,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (blockedSubAgentCount > 0) {
                    Text(
                        text = if (blockedSubAgentCount > 1) "子任务阻塞 ×$blockedSubAgentCount" else "子任务阻塞",
                        color = c.blocked,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier
                            .clip(RoundedCornerShape(5.dp))
                            .background(c.blocked.copy(alpha = 0.13f))
                            .padding(horizontal = 5.dp, vertical = 1.dp),
                    )
                }
                Text(
                    text = formatElapsed(item.record.lastActivityMs),
                    color = c.dim,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                )
            }

            Text(
                text = summary,
                color = if (hasAiSummary) c.foreground.copy(alpha = 0.80f) else c.muted,
                fontSize = 12.5.sp,
                lineHeight = 17.5.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )

            Row(
                modifier = Modifier.padding(top = 3.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = item.locationLabel,
                    color = c.dim,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                // Cross-device Pin button (syncs `herdr.pinned` with Anytime desktop!)
                Box(
                    modifier = Modifier
                        .size(24.dp)
                        .clip(CircleShape)
                        .clickable { onTogglePin() },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.PushPin,
                        contentDescription = if (pinned) "取消置顶" else "置顶",
                        tint = if (pinned) c.accent else c.dim.copy(alpha = 0.6f),
                        modifier = Modifier.size(13.5.dp),
                    )
                }
                if (showResolve) {
                    Box(
                        modifier = Modifier
                            .size(24.dp)
                            .clip(CircleShape)
                            .background(c.done.copy(alpha = 0.12f))
                            .clickable { onResolve() },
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
                Text(
                    text = if (isBlocked && item.record.status?.kind == "permission") "去审批 ↗" else "@回复",
                    color = if (isBlocked && item.record.status?.kind == "permission") c.blocked else c.accent,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier
                        .clip(RoundedCornerShape(5.dp))
                        .clickable {
                            if (isBlocked && item.record.status?.kind == "permission") {
                                onOpenTerminal()
                            } else {
                                onReply()
                            }
                        }
                        .padding(horizontal = 4.dp, vertical = 1.dp),
                )
            }
        }
    }
}
