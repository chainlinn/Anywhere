package dev.anywhere.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import dev.anywhere.app.data.ActiveTerminalUi
import dev.anywhere.app.data.AnywhereRepository
import dev.anywhere.app.data.HostConnectionPhase
import dev.anywhere.app.data.PendingHostKeyPrompt
import dev.anywhere.app.ui.components.LiquidGlassDock
import dev.anywhere.app.ui.components.QuickCreateSheet
import dev.anywhere.app.ui.components.UpdateFloatingPill
import dev.anywhere.app.ui.components.UpdateGlassDialog
import dev.anywhere.app.ui.dispatch.DispatchScreen
import dev.anywhere.app.ui.hosts.AddEditHostDialog
import dev.anywhere.app.ui.hosts.DeviceKeyDialog
import dev.anywhere.app.ui.hosts.HostKeyVerifyDialog
import dev.anywhere.app.ui.spaces.SpacesScreen
import dev.anywhere.app.ui.terminal.TerminalScreen
import dev.anywhere.app.ui.theme.AnywhereTheme
import dev.anywhere.app.ui.theme.LocalAnywhereColors
import dev.anywhere.app.ui.topology.TopologyOverlayScreen
import dev.anywhere.core.ssh.IpHostConfig
import kotlinx.coroutines.delay

private enum class BottomTab {
    DISPATCH,
    SPACES,
}

@Composable
fun AnywhereApp(repository: AnywhereRepository) {
    val state by repository.state.collectAsState()
    val frameTickState = repository.terminalFrameTick.collectAsState()

    var currentTab by remember { mutableStateOf(BottomTab.DISPATCH) }
    var hostEditorTarget by remember { mutableStateOf<IpHostConfig?>(null) }
    var showHostEditor by remember { mutableStateOf(false) }
    var showQuickCreate by remember { mutableStateOf(false) }
    var showDeviceKeyDialog by remember { mutableStateOf(false) }
    var activeHostKeyPrompt by remember { mutableStateOf<PendingHostKeyPrompt?>(null) }
    var topologyOverlayTarget by remember { mutableStateOf<Pair<String?, String?>?>(null) }

    val density = LocalDensity.current
    val focusManager = LocalFocusManager.current
    val imeVisible = WindowInsets.ime.getBottom(density) > WindowInsets.navigationBars.getBottom(density)

    // Hoisted scroll states preserve exact scroll position across tab switches with zero jank
    val dispatchListState = rememberLazyListState()
    val spacesListState = rememberLazyListState()
    var spacesVisited by remember { mutableStateOf(false) }
    if (currentTab == BottomTab.SPACES) {
        spacesVisited = true
    }

    // Surface first pending TOFU prompt automatically when connecting a new IP
    val autoHostKeyPrompt = remember(state.hosts) {
        state.hosts.firstNotNullOfOrNull { it.pendingHostKey }
    }
    val displayedHostKeyPrompt = activeHostKeyPrompt ?: autoHostKeyPrompt

    val activeTerminal = state.activeTerminal
    // Clear IME/input focus cleanly whenever changing tabs or entering/leaving a live terminal
    LaunchedEffect(currentTab, activeTerminal != null) {
        focusManager.clearFocus()
    }

    // Freeze last non-null terminal snapshot only for the duration of the exit slide-out animation,
    // then release it so the closed VtEmulator can be GC'd cleanly without ever touching SpacesScreen!
    var cachedTerminal by remember { mutableStateOf<ActiveTerminalUi?>(null) }
    if (activeTerminal != null) {
        cachedTerminal = activeTerminal
    }
    LaunchedEffect(activeTerminal == null) {
        if (activeTerminal == null && cachedTerminal != null) {
            delay(280L)
            if (state.activeTerminal == null) {
                cachedTerminal = null
            }
        }
    }

    AnywhereTheme(darkTheme = state.darkTheme) {
        val c = LocalAnywhereColors.current

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(c.chrome),
        ) {
            // Layer 1 (Persistent Base Shell): ALWAYS stays mounted underneath TerminalScreen!
            // Zero LazyColumn remount, zero LazyListState double-binding, 0ms instant return from terminal.
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(c.background)
                    .statusBarsPadding(),
            ) {
                val dispatchAlpha by animateFloatAsState(
                    targetValue = if (currentTab == BottomTab.DISPATCH) 1f else 0f,
                    animationSpec = tween(durationMillis = 140),
                    label = "tab-dispatch-alpha",
                )
                val spacesAlpha by animateFloatAsState(
                    targetValue = if (currentTab == BottomTab.SPACES) 1f else 0f,
                    animationSpec = tween(durationMillis = 140),
                    label = "tab-spaces-alpha",
                )

                // Tab 0: 此刻 (Central Dispatch) — stays alive with zero teardown on tab switch
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .zIndex(if (currentTab == BottomTab.DISPATCH) 1f else 0f)
                        .graphicsLayer { alpha = dispatchAlpha }
                        .background(c.background)
                        .consumeBackgroundTouches(),
                ) {
                    DispatchScreen(
                        state = state,
                        listState = dispatchListState,
                        showFloatingDockClearance = !imeVisible,
                        onOpenTerminal = { key -> repository.openTerminal(key) },
                        onSelectDispatchTarget = { key -> repository.selectDispatchTarget(key) },
                        onReplyTo = { msg -> repository.setReplyQuote(msg) },
                        onSendReply = { target, body -> repository.sendDispatchReply(target, body) },
                        onToggleResolved = { id -> repository.toggleMessageResolved(id) },
                        onResolveTerminalPending = { key -> repository.resolveTerminalPending(key) },
                        onUndoDismiss = { repository.undoLastDismiss() },
                        onTogglePinTerminal = { key -> repository.togglePinTerminal(key) },
                        onPromoteFyi = { id -> repository.promoteFyiToAction(id) },
                        onToggleScreen = { id -> repository.toggleScreenPreview(id) },
                        onClearMessages = { repository.clearMessages() },
                        onEnsureSummaries = { repository.ensureRadarSummaries(force = false) },
                        onRefreshSummaries = { repository.refreshAllSummaries() },
                        onOpenAddHost = {
                            hostEditorTarget = null
                            showHostEditor = true
                        },
                    )
                }

                // Tab 1: 节点 (Spaces) — lazy-mounted on first visit, then kept alive forever (zero blank flash)
                if (spacesVisited) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .zIndex(if (currentTab == BottomTab.SPACES) 1f else 0f)
                            .graphicsLayer { alpha = spacesAlpha }
                            .background(c.background)
                            .consumeBackgroundTouches(),
                    ) {
                        SpacesScreen(
                            state = state,
                            listState = spacesListState,
                            onAddHost = {
                                hostEditorTarget = null
                                showHostEditor = true
                            },
                            onEditHost = { cfg ->
                                hostEditorTarget = cfg
                                showHostEditor = true
                            },
                            onDeleteHost = { id -> repository.deleteHost(id) },
                            onReconnectHost = { id -> repository.reconnectHost(id) },
                            onOpenHostKeyPrompt = { prompt -> activeHostKeyPrompt = prompt },
                            onOpenTerminal = { key -> repository.openTerminal(key) },
                            onSpawnShell = { hostId, machine, cwd -> repository.spawnShellOnHost(hostId, machine, cwd) },
                            onReplyToTerminal = { term ->
                                repository.setReplyQuote(null)
                                repository.selectDispatchTarget(term.globalKey)
                                currentTab = BottomTab.DISPATCH
                            },
                            onTogglePinTerminal = { key -> repository.togglePinTerminal(key) },
                            onResolveTerminalPending = { key -> repository.resolveTerminalPending(key) },
                            onInterruptTerminal = { key -> repository.interruptTerminal(key) },
                            onKillTerminal = { key -> repository.killTerminal(key) },
                            onSetMachineKind = { nodeId, kind -> repository.setMachineKindOverride(nodeId, kind) },
                            onToggleMachinePinned = { nodeId -> repository.toggleMachinePinned(nodeId) },
                            onResetMachineProfile = { nodeId -> repository.resetMachineProfile(nodeId) },
                            onToggleMachineExpanded = { nodeId -> repository.toggleMachineExpanded(nodeId) },
                            onToggleSpaceExpanded = { spaceId, exp -> repository.toggleSpaceExpanded(spaceId, exp) },
                            onProbeMachineRtt = { hostId, machine -> repository.probeMachineRtt(hostId, machine) },
                            onOpenTopology = { hid, nodeKey -> topologyOverlayTarget = hid to nodeKey },
                            onToggleTheme = { repository.toggleTheme() },
                            onOpenDeviceKey = { showDeviceKeyDialog = true },
                            onSelectSummaryModel = { key -> repository.selectSummaryModel(key) },
                            onRescanSummaryModels = { repository.rescanSummaryModels(showToast = true) },
                            onRefreshAllSummaries = { repository.refreshAllSummaries() },
                            onCheckUpdate = { repository.openUpdateDialog() },
                            onShowToast = { msg -> repository.showToast(msg) },
                        )
                    }
                }

                // Apple iOS 26 Liquid Glass Floating Dock (smoothly yields when IME rises)
                AnimatedVisibility(
                    visible = !imeVisible,
                    enter = fadeIn() + slideInVertically { it / 2 },
                    exit = fadeOut() + slideOutVertically { it / 2 },
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .zIndex(2f),
                ) {
                    LiquidGlassDock(
                        selectedIndex = if (currentTab == BottomTab.DISPATCH) 0 else 1,
                        pendingCount = state.unifiedPendingCount,
                        hasUrgentPending = state.blockedCount > 0,
                        hasOnlineHost = state.onlineHostCount > 0,
                        showBottomScrim = currentTab == BottomTab.SPACES,
                        onSelectIndex = { idx ->
                            currentTab = if (idx == 0) BottomTab.DISPATCH else BottomTab.SPACES
                        },
                        onActionClick = {
                            val hasOnlineHost = state.hosts.any { it.phase == HostConnectionPhase.CONNECTED }
                            if (hasOnlineHost) {
                                showQuickCreate = true
                            } else {
                                hostEditorTarget = null
                                showHostEditor = true
                            }
                        },
                    )
                }
            }

            // Layer 2 (Top Overlay): Interactive 120Hz Terminal Screen slides cleanly over persistent shell
            BackHandler(enabled = activeTerminal != null) {
                repository.detachActiveTerminal()
            }

            AnimatedVisibility(
                visible = activeTerminal != null,
                enter = slideInHorizontally(tween(210)) { it / 3 } + fadeIn(tween(170)),
                exit = slideOutHorizontally(tween(200)) { it / 3 } + fadeOut(tween(160)),
                modifier = Modifier
                    .fillMaxSize()
                    .zIndex(3f),
            ) {
                val termToRender = activeTerminal ?: cachedTerminal
                if (termToRender != null) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(c.background)
                            .consumeBackgroundTouches(),
                    ) {
                        TerminalScreen(
                            terminal = termToRender,
                            frameTickState = frameTickState,
                            darkTheme = state.darkTheme,
                            fontSp = state.terminalFontSp,
                            onBack = { repository.detachActiveTerminal() },
                            onSendText = { txt, ctrl -> repository.sendTerminalText(txt, ctrl) },
                            onSendSpecialKey = { key -> repository.sendTerminalSpecialKey(key) },
                            onSendMouseWheel = { up, col, row -> repository.sendTerminalMouseWheel(up, col, row) },
                            onResize = { cols, rows -> repository.resizeActiveTerminal(cols, rows) },
                            onSetFitMode = { fit, cols, rows -> repository.setFitPhoneMode(fit, cols, rows) },
                            onFontSpChange = { sp -> repository.setTerminalFontSp(sp) },
                            onLoadMoreHistory = { repository.loadMoreTerminalHistory() },
                            onInterrupt = { repository.interruptActiveTerminal() },
                            onKill = { repository.killTerminal(termToRender.globalKey) },
                            onShowToast = { msg -> repository.showToast(msg) },
                            timelineState = state.timelineByTerminal[termToRender.globalKey],
                            hasAiModel = state.activeSummaryModel != null,
                            onOpenTimeline = { repository.refreshTerminalTimeline(termToRender.globalKey, forceAiBrief = false) },
                            onRefreshTimeline = { forceAi -> repository.refreshTerminalTimeline(termToRender.globalKey, forceAiBrief = forceAi) },
                            onPinTimelineSession = { path -> repository.pinTerminalTimelineSession(termToRender.globalKey, path) },
                        )
                    }
                }
            }

            // Layer 2.5 (Spatial Topology Canvas Overlay): 120Hz Smoked-Glass HC Topology & Reverse Discovery
            AnimatedVisibility(
                visible = topologyOverlayTarget != null,
                enter = fadeIn(tween(180)) + scaleIn(tween(200), initialScale = 0.96f),
                exit = fadeOut(tween(150)),
                modifier = Modifier
                    .fillMaxSize()
                    .zIndex(3.5f),
            ) {
                topologyOverlayTarget?.let { (initialHostId, preselectNodeKey) ->
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(c.background)
                            .consumeBackgroundTouches(),
                    ) {
                        TopologyOverlayScreen(
                            state = state,
                            initialHostId = initialHostId,
                            initialSelectedNodeKey = preselectNodeKey,
                            onDismiss = { topologyOverlayTarget = null },
                            onRefreshHost = { hostId, force -> repository.refreshTopologyHost(hostId, force) },
                            onConnectPeer = { hostId, req, cb -> repository.connectPeerLink(hostId, req, cb) },
                            onDisconnectPeer = { hostId, linkId, cb -> repository.disconnectPeerLink(hostId, linkId, cb) },
                            onDisconnectAllPeers = { hostId, cb -> repository.disconnectAllPeerLinks(hostId, cb) },
                            onRemoveExternalPeer = { hostId, ext, cb -> repository.removeExternalPeerLink(hostId, ext, cb) },
                            onShowToast = { msg -> repository.showToast(msg) },
                        )
                    }
                }
            }

            // Apple Liquid Glass Floating Pill Toast
            var lastToast by remember { mutableStateOf("") }
            state.toastMessage?.let { lastToast = it }
            val toastFill = remember(c.isDark) {
                if (c.isDark) {
                    Brush.verticalGradient(listOf(Color(0xF2252A34), Color(0xF5161920)))
                } else {
                    Brush.verticalGradient(listOf(Color(0xFAFFFFFF), Color(0xF4F2EFE9)))
                }
            }
            val toastRim = remember(c.isDark) {
                if (c.isDark) {
                    Brush.verticalGradient(listOf(Color.White.copy(alpha = 0.22f), Color.White.copy(alpha = 0.04f)))
                } else {
                    Brush.verticalGradient(listOf(Color.White, Color.Black.copy(alpha = 0.09f)))
                }
            }
            AnimatedVisibility(
                visible = state.toastMessage != null,
                enter = fadeIn(tween(150)) + slideInVertically(tween(180)) { -it / 2 } + scaleIn(tween(180), initialScale = 0.94f),
                exit = fadeOut(tween(140)) + slideOutVertically(tween(140)) { -it / 2 },
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .zIndex(5f)
                    .statusBarsPadding()
                    .padding(top = 54.dp, start = 20.dp, end = 20.dp),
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
                        .background(toastFill)
                        .border(0.8.dp, toastRim, CircleShape)
                        .clickable { repository.clearToast() }
                        .padding(horizontal = 15.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(modifier = Modifier.size(6.dp).clip(CircleShape).background(c.accent))
                    Text(lastToast, color = c.foreground, fontSize = 12.5.sp, fontWeight = FontWeight.Medium)
                }
            }

            // Non-blocking Apple Liquid Glass Update Pill (shown when a newer GitHub Release is detected)
            UpdateFloatingPill(
                visible = state.showUpdateBanner && state.toastMessage == null && state.activeTerminal == null && topologyOverlayTarget == null,
                tagLabel = state.updateState.activeManifest?.displayTag.orEmpty(),
                onOpen = { repository.openUpdateDialog() },
                onDismiss = { repository.dismissUpdateBanner() },
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .zIndex(4f)
                    .statusBarsPadding()
                    .padding(top = 54.dp, start = 20.dp, end = 20.dp),
            )

            if (state.updateDialogOpen) {
                UpdateGlassDialog(
                    state = state.updateState,
                    onDismiss = { repository.dismissUpdateDialog() },
                    onDownload = { repository.downloadAndInstallUpdate() },
                    onCancelDownload = { repository.cancelUpdateDownload() },
                    onInstall = { repository.installDownloadedUpdate() },
                    onSkipVersion = { ver -> repository.skipUpdateVersion(ver) },
                    onRetryCheck = { repository.checkForUpdates(manual = true) },
                )
            }

            if (showQuickCreate) {
                QuickCreateSheet(
                    hosts = state.hosts,
                    onDismiss = { showQuickCreate = false },
                    onSpawnTerminal = { hostId, machine -> repository.spawnShellOnHost(hostId, machine, null) },
                    onAddHost = {
                        hostEditorTarget = null
                        showHostEditor = true
                    },
                )
            }

            if (showHostEditor) {
                AddEditHostDialog(
                    initial = hostEditorTarget,
                    devicePublicKey = state.devicePublicKey,
                    onDismiss = { showHostEditor = false },
                    onSave = { cfg ->
                        showHostEditor = false
                        repository.saveHost(cfg)
                    },
                )
            }

            if (showDeviceKeyDialog) {
                DeviceKeyDialog(
                    publicKey = state.devicePublicKey,
                    fingerprint = state.deviceKeyFingerprint,
                    onDismiss = { showDeviceKeyDialog = false },
                )
            }

            displayedHostKeyPrompt?.let { prompt ->
                HostKeyVerifyDialog(
                    prompt = prompt,
                    onTrust = {
                        activeHostKeyPrompt = null
                        repository.trustAndReconnectHostKey(prompt.hostId, prompt.actualSha256)
                    },
                    onDismiss = {
                        activeHostKeyPrompt = null
                        repository.dismissHostKeyPrompt(prompt.hostId)
                    },
                )
            }
        }
    }
}

/**
 * Absorbs leftover unconsumed pointer events in the Final pass so touches on background whitespace
 * of an active layer (or overlay TerminalScreen) never leak through to keep-alive layers below.
 */
private fun Modifier.consumeBackgroundTouches(): Modifier = pointerInput(Unit) {
    awaitPointerEventScope {
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Final)
            event.changes.forEach { it.consume() }
        }
    }
}
