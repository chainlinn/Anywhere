package dev.anywhere.app.ui.topology

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CenterFocusStrong
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.LinkOff
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.anywhere.app.R
import dev.anywhere.app.data.AnywhereUiState
import dev.anywhere.app.data.HostConnectionPhase
import dev.anywhere.app.data.topology.ConnectPeerRequest
import dev.anywhere.app.data.topology.NativePeerLink
import dev.anywhere.app.data.topology.PeerSignatureParser
import dev.anywhere.app.ui.theme.LocalAnywhereColors
import dev.anywhere.app.ui.theme.mixColor
import kotlinx.coroutines.delay
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

private data class PeerDraftUi(
    val consumerKey: String,
    val providerKey: String,
    val alias: String,
    val ttlSec: Int = 0, // 0 = manual, 1800 = 30m, 7200 = 2h
)

/**
 * Mobile-First 120Hz Apple Smoked-Glass Spatial HC Topology Overlay:
 * - Vertical tiered pannable/pinch-zoomable canvas (Entry Hub -> Direct -> Bridged/Anchored)
 * - 4 semantic edge layers: structural solid S-curves, real permanent cross/reverse edges,
 *   local-owned green/amber dashed reverse arcs, and cross-client synced cyan dashed arcs
 * - 1-hand Tap-to-Link (tap source -> tap target, smart auto-flip on forward edges)
 * - Mutually exclusive Apple Liquid-Glass bottom sheets (Draft / Local Inspector / External Synced Inspector)
 */
@Composable
fun TopologyOverlayScreen(
    state: AnywhereUiState,
    initialHostId: String?,
    initialSelectedNodeKey: String? = null,
    onDismiss: () -> Unit,
    onRefreshHost: (hostId: String, forceNeighbors: Boolean) -> Unit,
    onConnectPeer: (hostId: String, request: ConnectPeerRequest, onResult: (ok: Boolean, linkId: String?, msg: String) -> Unit) -> Unit,
    onDisconnectPeer: (hostId: String, linkId: String, onDone: (String) -> Unit) -> Unit,
    onDisconnectAllPeers: (hostId: String, onDone: (String) -> Unit) -> Unit,
    onRemoveExternalPeer: (hostId: String, ext: TopoExternalPeer, onDone: (ok: Boolean, msg: String) -> Unit) -> Unit,
    onShowToast: (String) -> Unit,
) {
    val c = LocalAnywhereColors.current
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val density = LocalDensity.current

    val hosts = state.hosts
    var selectedHostId by remember(initialHostId, hosts.size) {
        mutableStateOf(
            initialHostId?.takeIf { id -> hosts.any { it.config.id == id } }
                ?: hosts.firstOrNull { it.phase == HostConnectionPhase.CONNECTED }?.config?.id
                ?: hosts.firstOrNull()?.config?.id,
        )
    }
    val activeHost = hosts.find { it.config.id == selectedHostId } ?: hosts.firstOrNull()

    var linkSourceKey by remember(selectedHostId) { mutableStateOf(initialSelectedNodeKey) }
    var draft by remember(selectedHostId) { mutableStateOf<PeerDraftUi?>(null) }
    var selectedLinkId by remember(selectedHostId) { mutableStateOf<String?>(null) }
    var selectedExtId by remember(selectedHostId) { mutableStateOf<String?>(null) }
    var confirmExternalRemove by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var statusNotice by remember { mutableStateOf<String?>(null) }
    var errorNotice by remember { mutableStateOf<String?>(null) }
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }

    // 2D camera state for smooth pan & pinch-zoom
    var zoom by remember(selectedHostId) { mutableFloatStateOf(1f) }
    var panX by remember(selectedHostId) { mutableFloatStateOf(0f) }
    var panY by remember(selectedHostId) { mutableFloatStateOf(0f) }
    var initializedCamera by remember(selectedHostId) { mutableStateOf(false) }

    BackHandler {
        when {
            draft != null -> {
                draft = null
                errorNotice = null
            }
            selectedLinkId != null || selectedExtId != null -> {
                selectedLinkId = null
                selectedExtId = null
                confirmExternalRemove = false
            }
            linkSourceKey != null -> linkSourceKey = null
            else -> onDismiss()
        }
    }

    // Periodic 1s countdown tick + 4s peer refresh + 12s neighbor refresh while topology is open
    LaunchedEffect(selectedHostId) {
        val hid = selectedHostId ?: return@LaunchedEffect
        onRefreshHost(hid, false)
        var tick = 0
        while (true) {
            delay(1_000L)
            nowMs = System.currentTimeMillis()
            tick++
            if (tick % 12 == 0) {
                onRefreshHost(hid, true)
            } else if (tick % 4 == 0) {
                onRefreshHost(hid, false)
            }
        }
    }

    fun copyCmd(cmd: String) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText("HC Command", cmd))
        onShowToast("已复制 hc 验证命令")
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(c.background)
            .statusBarsPadding()
            .navigationBarsPadding()
            .imePadding(),
    ) {
        if (activeHost == null) {
            Column(
                modifier = Modifier.fillMaxSize(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Text("尚未连接任何入口节点", color = c.muted, fontSize = 14.sp)
                Spacer(Modifier.height(12.dp))
                Text(
                    text = "返回",
                    color = c.accent,
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier
                        .clip(CircleShape)
                        .clickable { onDismiss() }
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
            return@Box
        }

        val liveLinks = state.peerLinksByHost[activeHost.config.id].orEmpty()
        val neighbors = state.neighborsByHost[activeHost.config.id].orEmpty()
        val capability = state.peerCapabilityByHost[activeHost.config.id]

        val graph = remember(activeHost, liveLinks, neighbors, nowMs / 10_000L) {
            TopologyGraphLayout.build(activeHost, liveLinks, neighbors, nowMs)
        }
        val selectedLink = selectedLinkId?.let { id -> graph.liveLinks.find { it.linkId == id } }
        val selectedExt = selectedExtId?.let { id -> graph.externalPeers.find { it.extId == id } }
        val onlineCount = remember(graph.nodes) { graph.nodes.count { it.connected } }
        val totalReverse = graph.liveLinks.size + graph.externalPeers.size

        Column(modifier = Modifier.fillMaxSize()) {
            // 1. Minimalist Apple Top Header
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 12.dp, top = 10.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_topology),
                    contentDescription = null,
                    tint = c.accent,
                    modifier = Modifier.size(18.dp),
                )
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(7.dp),
                    ) {
                        Text(
                            text = "HC 网络拓扑",
                            color = c.foreground,
                            fontSize = 16.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            letterSpacing = (-0.3).sp,
                        )
                        Row(
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(c.surface)
                                .border(0.6.dp, c.border, CircleShape)
                                .padding(horizontal = 7.dp, vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(5.dp)
                                    .clip(CircleShape)
                                    .background(
                                        when {
                                            graph.liveLinks.isNotEmpty() -> c.done
                                            graph.externalPeers.isNotEmpty() -> c.cyan
                                            else -> c.dim
                                        },
                                    ),
                            )
                            Text(
                                text = if (totalReverse > 0) "$onlineCount 在线 · $totalReverse 反向" else "$onlineCount 在线",
                                color = c.muted,
                                fontSize = 10.5.sp,
                            )
                        }
                    }
                    Text(
                        text = when {
                            linkSourceKey != null -> "已选起点 ${graph.byKey[linkSourceKey]?.label ?: linkSourceKey} · 点选目标节点连线"
                            statusNotice != null -> statusNotice!!
                            capability != null && capability.checked && !capability.available -> capability.error ?: "当前中枢暂不支持建链"
                            else -> "依次点选两台在线节点，建立双向 / 跨节点 HC 发现"
                        },
                        color = if (linkSourceKey != null) c.accent else c.dim,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                if (graph.liveLinks.isNotEmpty()) {
                    Text(
                        text = "全断",
                        color = c.blocked,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(c.blocked.copy(alpha = 0.12f))
                            .border(0.6.dp, c.blocked.copy(alpha = 0.35f), CircleShape)
                            .clickable {
                                onDisconnectAllPeers(activeHost.config.id) { msg ->
                                    selectedLinkId = null
                                    statusNotice = msg
                                }
                            }
                            .padding(horizontal = 9.dp, vertical = 5.dp),
                    )
                }

                Box(
                    modifier = Modifier
                        .size(32.dp)
                        .clip(CircleShape)
                        .background(c.surface)
                        .border(0.7.dp, c.border, CircleShape)
                        .clickable { onRefreshHost(activeHost.config.id, true) },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Rounded.Refresh, contentDescription = "刷新拓扑", tint = c.muted, modifier = Modifier.size(16.dp))
                }

                Box(
                    modifier = Modifier
                        .size(32.dp)
                        .clip(CircleShape)
                        .background(c.surface)
                        .border(0.7.dp, c.border, CircleShape)
                        .clickable { onDismiss() },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Rounded.Close, contentDescription = "关闭", tint = c.muted, modifier = Modifier.size(16.dp))
                }
            }

            // Multi-Entry Hub Switcher Pill Strip (only shown when >1 direct entry IP is configured)
            if (hosts.size > 1) {
                LazyRow(
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    items(hosts, key = { it.config.id }) { h ->
                        val active = h.config.id == activeHost.config.id
                        val hOnline = h.phase == HostConnectionPhase.CONNECTED
                        val hPeers = state.peerLinksByHost[h.config.id].orEmpty().count { it.isLive }
                        Row(
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(if (active) c.accent.copy(alpha = 0.16f) else c.surface)
                                .border(
                                    0.7.dp,
                                    if (active) c.accent.copy(alpha = 0.55f) else c.border,
                                    CircleShape,
                                )
                                .clickable {
                                    selectedHostId = h.config.id
                                    initializedCamera = false
                                }
                                .padding(horizontal = 10.dp, vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(5.5.dp)
                                    .clip(CircleShape)
                                    .background(if (hOnline) c.done else c.dim.copy(alpha = 0.5f)),
                            )
                            Text(
                                text = h.config.displayTitle,
                                color = if (active) c.accent else c.muted,
                                fontSize = 11.5.sp,
                                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                            )
                            if (hPeers > 0) {
                                Text(
                                    text = "$hPeers",
                                    color = c.done,
                                    fontSize = 10.sp,
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                        }
                    }
                }
            }

            HorizontalDivider(thickness = 0.6.dp, color = c.border)

            // 2. 120Hz Interactive Vertical Spatial Canvas (Pan + Pinch-Zoom + 1-Tap Center)
            BoxWithConstraints(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .background(mixColor(c.chrome, c.background, 0.35f)),
            ) {
                val viewW = constraints.maxWidth.toFloat().coerceAtLeast(1f)
                val viewH = constraints.maxHeight.toFloat().coerceAtLeast(1f)
                val canvasWPx = with(density) { graph.canvasWidth.dp.toPx() }
                val canvasHPx = with(density) { graph.canvasHeight.dp.toPx() }

                fun fitCamera() {
                    val s = minOf(viewW / canvasWPx, viewH / canvasHPx, 1.05f).coerceIn(0.55f, 1.35f)
                    zoom = s
                    panX = (viewW - canvasWPx * s) / 2f
                    panY = ((viewH - canvasHPx * s) / 2f).coerceAtLeast(16f)
                }

                LaunchedEffect(selectedHostId, viewW, viewH, canvasWPx, canvasHPx) {
                    if (!initializedCamera && viewW > 1f && viewH > 1f) {
                        fitCamera()
                        initializedCamera = true
                    }
                }

                // World container transformed cleanly via graphicsLayer (0 recompositions during pan/zoom!)
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .pointerInput(selectedHostId) {
                            detectTapGestures {
                                if (linkSourceKey != null || selectedLinkId != null || selectedExtId != null) {
                                    linkSourceKey = null
                                    selectedLinkId = null
                                    selectedExtId = null
                                    confirmExternalRemove = false
                                }
                            }
                        }
                        .pointerInput(selectedHostId) {
                            detectTransformGestures { centroid, pan, gestureZoom, _ ->
                                val oldZoom = zoom
                                val nextZoom = (oldZoom * gestureZoom).coerceIn(0.50f, 2.2f)
                                val ratio = nextZoom / oldZoom
                                panX = centroid.x - (centroid.x - panX) * ratio + pan.x
                                panY = centroid.y - (centroid.y - panY) * ratio + pan.y
                                zoom = nextZoom
                            }
                        },
                ) {
                    val dpScale = density.density
                    val focalKey = linkSourceKey ?: draft?.consumerKey

                    Box(
                        modifier = Modifier
                            .size(graph.canvasWidth.dp, graph.canvasHeight.dp)
                            .graphicsLayer {
                                transformOrigin = androidx.compose.ui.graphics.TransformOrigin(0f, 0f)
                                translationX = panX
                                translationY = panY
                                scaleX = zoom
                                scaleY = zoom
                            },
                    ) {
                        // Layer A: All 4 Edge Layers rendered in a single GPU Canvas
                        val structBase = c.foreground.copy(alpha = if (c.isDark) 0.22f else 0.26f)
                        val structDim = c.foreground.copy(alpha = if (c.isDark) 0.08f else 0.11f)
                        val structOffline = c.foreground.copy(alpha = 0.09f)

                        Canvas(modifier = Modifier.fillMaxSize()) {
                            // 1. Structural tree edges
                            for (e in graph.structuralEdges) {
                                val arc = TopologyGraphLayout.computeStructuralArc(e.from, e.to)
                                val isFocalOut = focalKey != null && e.from.key == focalKey && e.connected
                                val col = when {
                                    !e.connected -> structOffline
                                    e.isInboundReverse -> c.cyan.copy(alpha = if (isFocalOut) 0.95f else 0.65f)
                                    isFocalOut -> c.accent
                                    focalKey != null -> structDim
                                    else -> structBase
                                }
                                drawTopoArc(
                                    arc = arc,
                                    scale = dpScale,
                                    color = col,
                                    strokePx = (if (isFocalOut) 2.0f else 1.35f) * dpScale,
                                    dashed = e.isInboundReverse,
                                )
                            }

                            // 2. Real permanent cross/reverse edges
                            graph.realCrossEdges.forEachIndexed { idx, e ->
                                val arc = TopologyGraphLayout.computeCrossArc(e.from, e.to, graph.canvasWidth, idx)
                                val isFocalOut = focalKey != null && e.from.key == focalKey && e.connected
                                val col = when {
                                    !e.connected -> structOffline
                                    isFocalOut -> c.accent
                                    focalKey != null -> structDim
                                    else -> structBase
                                }
                                drawTopoArc(
                                    arc = arc,
                                    scale = dpScale,
                                    color = col,
                                    strokePx = (if (isFocalOut) 2.0f else 1.25f) * dpScale,
                                    dashed = false,
                                )
                            }

                            // 3. Active local-owned reverse HC peer arcs
                            graph.liveLinks.forEachIndexed { idx, link ->
                                val from = graph.byKey[link.consumer.machine] ?: return@forEachIndexed
                                val to = graph.byKey[link.provider.machine] ?: return@forEachIndexed
                                val arc = TopologyGraphLayout.computePeerArc(from, to, graph.canvasWidth, idx)
                                val rem = link.remainingSec(nowMs)
                                val isSel = selectedLinkId == link.linkId
                                val col = when {
                                    isSel -> c.accent
                                    rem != null && rem <= 120L -> c.working
                                    else -> c.done
                                }
                                drawTopoArc(
                                    arc = arc,
                                    scale = dpScale,
                                    color = col,
                                    strokePx = (if (isSel) 2.5f else 1.9f) * dpScale,
                                    dashed = true,
                                )
                            }

                            // 4. Cross-client synced external reverse peer arcs (e.g. desktop Anytime)
                            graph.externalPeers.forEachIndexed { idx, ext ->
                                val arc = TopologyGraphLayout.computePeerArc(
                                    ext.from,
                                    ext.to,
                                    graph.canvasWidth,
                                    graph.liveLinks.size + idx,
                                )
                                val isSel = selectedExtId == ext.extId
                                val col = if (isSel) c.accent else c.cyan
                                drawTopoArc(
                                    arc = arc,
                                    scale = dpScale,
                                    color = col,
                                    strokePx = (if (isSel) 2.4f else 1.75f) * dpScale,
                                    dashed = true,
                                )
                            }

                            // 5. Draft preview arc
                            draft?.let { d ->
                                val from = graph.byKey[d.consumerKey]
                                val to = graph.byKey[d.providerKey]
                                if (from != null && to != null) {
                                    val arc = TopologyGraphLayout.computePeerArc(
                                        from,
                                        to,
                                        graph.canvasWidth,
                                        graph.liveLinks.size + graph.externalPeers.size,
                                    )
                                    drawTopoArc(
                                        arc = arc,
                                        scale = dpScale,
                                        color = c.accent,
                                        strokePx = 2.3f * dpScale,
                                        dashed = true,
                                    )
                                }
                            }
                        }

                        // Layer B: Frosted Node Cards
                        for (node in graph.nodes) {
                            val isSource = linkSourceKey == node.key
                            val isDraftConsumer = draft?.consumerKey == node.key
                            val isDraftProvider = draft?.providerKey == node.key
                            val isCandidate = linkSourceKey != null && linkSourceKey != node.key && node.connected
                            val roleLabel = when {
                                isSource -> "起点"
                                isDraftConsumer -> "挂载到"
                                isDraftProvider -> "被发现"
                                else -> null
                            }
                            val roleColor = if (isDraftProvider) c.done else c.accent
                            val borderColor = when {
                                isSource || isDraftConsumer -> c.accent
                                isDraftProvider -> c.done
                                isCandidate -> c.accent.copy(alpha = 0.40f)
                                else -> c.border
                            }
                            val cardBg = when {
                                isSource || isDraftConsumer || isDraftProvider ->
                                    mixColor(c.popover, roleColor, if (c.isDark) 0.16f else 0.10f)
                                else -> c.popover
                            }

                            Column(
                                modifier = Modifier
                                    .offset(x = node.x.dp, y = node.y.dp)
                                    .size(width = node.w.dp, height = node.h.dp)
                                    .shadow(if (c.isDark) 6.dp else 3.dp, RoundedCornerShape(12.dp))
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(cardBg)
                                    .border(if (roleLabel != null) 1.2.dp else 0.8.dp, borderColor, RoundedCornerShape(12.dp))
                                    .graphicsLayer { alpha = if (node.connected) 1f else 0.45f }
                                    .clickable(enabled = node.connected) {
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        statusNotice = null
                                        errorNotice = null
                                        if (linkSourceKey == null) {
                                            linkSourceKey = node.key
                                            draft = null
                                            selectedLinkId = null
                                            selectedExtId = null
                                        } else if (linkSourceKey == node.key) {
                                            linkSourceKey = null
                                        } else {
                                            val fromK = linkSourceKey!!
                                            linkSourceKey = null
                                            when (val intent = TopologyGraphLayout.resolveLinkIntent(graph, fromK, node.key)) {
                                                is LinkIntentResult.SelectLocalLink -> {
                                                    draft = null
                                                    selectedExtId = null
                                                    selectedLinkId = intent.linkId
                                                }
                                                is LinkIntentResult.SelectExternalLink -> {
                                                    draft = null
                                                    selectedLinkId = null
                                                    selectedExtId = intent.extId
                                                    statusNotice = intent.notice
                                                }
                                                is LinkIntentResult.AlreadyBidirectional -> {
                                                    draft = null
                                                    statusNotice = intent.notice
                                                }
                                                is LinkIntentResult.OpenDraft -> {
                                                    selectedLinkId = null
                                                    selectedExtId = null
                                                    draft = PeerDraftUi(
                                                        consumerKey = intent.consumerKey,
                                                        providerKey = intent.providerKey,
                                                        alias = intent.defaultAlias,
                                                    )
                                                }
                                                null -> Unit
                                            }
                                        }
                                    }
                                    .padding(horizontal = 10.dp, vertical = 7.dp),
                                verticalArrangement = Arrangement.Center,
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                                ) {
                                    val glyphRes = when (node.glyph) {
                                        TopoNodeGlyph.HUB -> R.drawable.ic_device_local
                                        TopoNodeGlyph.VPS -> R.drawable.ic_device_vps
                                        TopoNodeGlyph.RELAY -> R.drawable.ic_relay
                                        TopoNodeGlyph.REVERSE_RELAY -> R.drawable.ic_reverse_relay
                                    }
                                    Icon(
                                        painter = painterResource(glyphRes),
                                        contentDescription = null,
                                        tint = if (roleLabel != null) roleColor else c.muted,
                                        modifier = Modifier.size(13.5.dp),
                                    )
                                    Text(
                                        text = node.label,
                                        color = c.foreground,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                    if (roleLabel != null) {
                                        Text(
                                            text = roleLabel,
                                            color = roleColor,
                                            fontSize = 9.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            modifier = Modifier
                                                .clip(CircleShape)
                                                .background(roleColor.copy(alpha = 0.18f))
                                                .padding(horizontal = 5.dp, vertical = 1.dp),
                                        )
                                    } else {
                                        Box(
                                            modifier = Modifier
                                                .size(5.5.dp)
                                                .clip(CircleShape)
                                                .background(if (node.connected) c.done else c.dim),
                                        )
                                    }
                                }
                                Spacer(Modifier.height(2.dp))
                                Text(
                                    text = node.subtitle,
                                    color = c.dim,
                                    fontSize = 10.sp,
                                    fontFamily = FontFamily.Monospace,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }

                        // Layer C: Focal Outgoing Permanent Edge Alias Pills
                        if (focalKey != null) {
                            graph.realCrossEdges.forEachIndexed { idx, e ->
                                if (e.from.key == focalKey && e.connected && e.alias.isNotBlank()) {
                                    val arc = TopologyGraphLayout.computeCrossArc(e.from, e.to, graph.canvasWidth, idx)
                                    Box(
                                        modifier = Modifier
                                            .offset {
                                                IntOffset(
                                                    ((arc.midX - 30f) * dpScale).roundToInt(),
                                                    ((arc.midY - 9f) * dpScale).roundToInt(),
                                                )
                                            }
                                            .clip(CircleShape)
                                            .background(c.popover)
                                            .border(0.7.dp, c.accent.copy(alpha = 0.55f), CircleShape)
                                            .padding(horizontal = 6.dp, vertical = 1.dp),
                                    ) {
                                        Text(
                                            text = e.alias,
                                            color = c.accent,
                                            fontSize = 9.5.sp,
                                            fontFamily = FontFamily.Monospace,
                                            fontWeight = FontWeight.Medium,
                                            maxLines = 1,
                                        )
                                    }
                                }
                            }
                        }

                        // Layer D: Interactive Midpoint Pills on Local & External Reverse Peer Arcs
                        graph.liveLinks.forEachIndexed { idx, link ->
                            val from = graph.byKey[link.consumer.machine] ?: return@forEachIndexed
                            val to = graph.byKey[link.provider.machine] ?: return@forEachIndexed
                            val arc = TopologyGraphLayout.computePeerArc(from, to, graph.canvasWidth, idx)
                            val rem = link.remainingSec(nowMs)
                            val isSel = selectedLinkId == link.linkId
                            val tone = when {
                                isSel -> c.accent
                                rem != null && rem <= 120L -> c.working
                                else -> c.done
                            }
                            TopoArcPill(
                                midX = arc.midX,
                                midY = arc.midY,
                                dpScale = dpScale,
                                alias = link.alias,
                                remSec = rem,
                                tone = tone,
                                hollowDot = false,
                                selected = isSel,
                                onClick = {
                                    draft = null
                                    linkSourceKey = null
                                    selectedExtId = null
                                    selectedLinkId = if (selectedLinkId == link.linkId) null else link.linkId
                                },
                            )
                        }

                        graph.externalPeers.forEachIndexed { idx, ext ->
                            val arc = TopologyGraphLayout.computePeerArc(
                                ext.from,
                                ext.to,
                                graph.canvasWidth,
                                graph.liveLinks.size + idx,
                            )
                            val rem = ext.remainingSec(nowMs)
                            val isSel = selectedExtId == ext.extId
                            val tone = if (isSel) c.accent else c.cyan
                            TopoArcPill(
                                midX = arc.midX,
                                midY = arc.midY,
                                dpScale = dpScale,
                                alias = ext.alias,
                                remSec = rem,
                                tone = tone,
                                hollowDot = true,
                                selected = isSel,
                                onClick = {
                                    draft = null
                                    linkSourceKey = null
                                    selectedLinkId = null
                                    confirmExternalRemove = false
                                    selectedExtId = if (selectedExtId == ext.extId) null else ext.extId
                                },
                            )
                        }
                    }

                    // Legend + 1-Tap Re-Center Floating Controls
                    if (draft == null && selectedLink == null && selectedExt == null) {
                        Row(
                            modifier = Modifier
                                .align(Alignment.BottomStart)
                                .padding(start = 14.dp, bottom = 14.dp)
                                .clip(CircleShape)
                                .background(c.popover.copy(alpha = 0.88f))
                                .border(0.6.dp, c.border, CircleShape)
                                .padding(horizontal = 10.dp, vertical = 5.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            LegendDot("原生边", c.muted, dashed = false)
                            LegendDot("反向 HC", c.done, dashed = true)
                            if (graph.externalPeers.isNotEmpty()) {
                                LegendDot("他端同步", c.cyan, dashed = true)
                            }
                        }
                    }

                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(end = 14.dp, bottom = 14.dp)
                            .size(36.dp)
                            .clip(CircleShape)
                            .background(c.popover.copy(alpha = 0.92f))
                            .border(0.7.dp, c.border, CircleShape)
                            .clickable { fitCamera() },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            Icons.Rounded.CenterFocusStrong,
                            contentDescription = "居中适配",
                            tint = c.muted,
                            modifier = Modifier.size(17.dp),
                        )
                    }
                }
            }

            // 3. Mutually Exclusive Apple Liquid-Glass Bottom Sheets
            AnimatedVisibility(
                visible = draft != null,
                enter = slideInVertically { it / 2 } + fadeIn(),
                exit = slideOutVertically { it / 2 } + fadeOut(),
            ) {
                draft?.let { d ->
                    val consumerLabel = graph.byKey[d.consumerKey]?.label ?: d.consumerKey
                    val providerLabel = graph.byKey[d.providerKey]?.label ?: d.providerKey
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(c.popover)
                            .border(0.6.dp, c.border)
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = "在 $consumerLabel 上挂载 $providerLabel",
                                color = c.foreground,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(7.dp))
                                    .background(c.surface)
                                    .border(0.6.dp, c.border, RoundedCornerShape(7.dp))
                                    .clickable {
                                        val nextC = d.providerKey
                                        val nextP = d.consumerKey
                                        if (nextC == "local" || "$nextC->$nextP" in graph.liveDirectedEdges) {
                                            errorNotice = "反向已原生直达，无需翻转"
                                        } else {
                                            errorNotice = null
                                            draft = d.copy(
                                                consumerKey = nextC,
                                                providerKey = nextP,
                                                alias = if (nextP == "local") "hub" else nextP,
                                            )
                                        }
                                    }
                                    .padding(horizontal = 7.dp, vertical = 4.dp),
                            ) {
                                Icon(Icons.Rounded.SwapHoriz, contentDescription = "反转方向", tint = c.muted, modifier = Modifier.size(15.dp))
                            }
                            Icon(
                                Icons.Rounded.Close,
                                contentDescription = "关闭",
                                tint = c.dim,
                                modifier = Modifier
                                    .size(20.dp)
                                    .clickable {
                                        draft = null
                                        errorNotice = null
                                    },
                            )
                        }

                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text("HC 别名", color = c.dim, fontSize = 11.5.sp)
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .height(34.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(c.surface)
                                    .border(0.7.dp, c.border, RoundedCornerShape(8.dp))
                                    .padding(horizontal = 10.dp),
                                contentAlignment = Alignment.CenterStart,
                            ) {
                                BasicTextField(
                                    value = d.alias,
                                    onValueChange = { draft = d.copy(alias = it.take(32)) },
                                    singleLine = true,
                                    textStyle = TextStyle(
                                        color = c.foreground,
                                        fontSize = 13.sp,
                                        fontFamily = FontFamily.Monospace,
                                    ),
                                    cursorBrush = SolidColor(c.accent),
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                            TtlChip("手动", d.ttlSec == 0) { draft = d.copy(ttlSec = 0) }
                            TtlChip("30m", d.ttlSec == 1800) { draft = d.copy(ttlSec = 1800) }
                            TtlChip("2h", d.ttlSec == 7200) { draft = d.copy(ttlSec = 7200) }
                        }

                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Text(
                                text = "中枢直连中转 · 不走手机流量 · 断开自动清理",
                                color = c.dim,
                                fontSize = 11.sp,
                                modifier = Modifier.weight(1f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Row(
                                modifier = Modifier
                                    .height(36.dp)
                                    .clip(RoundedCornerShape(9.dp))
                                    .background(if (busy) c.surface else c.accent)
                                    .clickable(enabled = !busy) {
                                        busy = true
                                        errorNotice = null
                                        val req = ConnectPeerRequest(
                                            consumer = d.consumerKey,
                                            provider = d.providerKey,
                                            alias = d.alias.trim(),
                                            ttlSec = d.ttlSec,
                                        )
                                        onConnectPeer(activeHost.config.id, req) { ok, linkId, msg ->
                                            busy = false
                                            if (ok) {
                                                draft = null
                                                selectedLinkId = linkId
                                                statusNotice = msg
                                            } else {
                                                errorNotice = msg
                                            }
                                        }
                                    }
                                    .padding(horizontal = 14.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                if (busy) {
                                    CircularProgressIndicator(modifier = Modifier.size(13.dp), strokeWidth = 1.7.dp, color = c.accent)
                                }
                                Text(
                                    text = if (busy) "挂载中…" else "建立 HC 链路",
                                    color = if (busy) c.muted else c.accentForeground,
                                    fontSize = 12.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                        }

                        errorNotice?.let { err ->
                            Text(err, color = c.blocked, fontSize = 11.5.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }

            AnimatedVisibility(
                visible = draft == null && selectedLink != null,
                enter = slideInVertically { it / 2 } + fadeIn(),
                exit = slideOutVertically { it / 2 } + fadeOut(),
            ) {
                selectedLink?.let { link ->
                    LocalPeerInspectorSheet(
                        link = link,
                        consumerLabel = graph.byKey[link.consumer.machine]?.label ?: link.consumer.machine,
                        providerLabel = graph.byKey[link.provider.machine]?.label ?: link.provider.machine,
                        nowMs = nowMs,
                        onCopy = { copyCmd(PeerSignatureParser.buildSafeVerifyCommand(link.alias)) },
                        onDisconnect = {
                            onDisconnectPeer(activeHost.config.id, link.linkId) { msg ->
                                selectedLinkId = null
                                statusNotice = msg
                            }
                        },
                        onClose = { selectedLinkId = null },
                    )
                }
            }

            AnimatedVisibility(
                visible = draft == null && selectedLink == null && selectedExt != null,
                enter = slideInVertically { it / 2 } + fadeIn(),
                exit = slideOutVertically { it / 2 } + fadeOut(),
            ) {
                selectedExt?.let { ext ->
                    ExternalPeerInspectorSheet(
                        ext = ext,
                        consumerLabel = graph.byKey[ext.consumerMachine]?.label ?: ext.consumerMachine,
                        providerLabel = graph.byKey[ext.providerMachine]?.label ?: ext.providerMachine,
                        nowMs = nowMs,
                        confirmRemove = confirmExternalRemove,
                        onCopy = { copyCmd(PeerSignatureParser.buildSafeVerifyCommand(ext.alias)) },
                        onRequestRemove = {
                            if (!confirmExternalRemove) {
                                confirmExternalRemove = true
                            } else {
                                confirmExternalRemove = false
                                onRemoveExternalPeer(activeHost.config.id, ext) { ok, msg ->
                                    if (ok) selectedExtId = null
                                    statusNotice = msg
                                }
                            }
                        },
                        onClose = {
                            confirmExternalRemove = false
                            selectedExtId = null
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun TopoArcPill(
    midX: Float,
    midY: Float,
    dpScale: Float,
    alias: String,
    remSec: Long?,
    tone: Color,
    hollowDot: Boolean,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val c = LocalAnywhereColors.current
    val text = if (remSec != null) "hc: $alias · ${formatCountdown(remSec)}" else "hc: $alias"
    val estHalfW = ((text.length * 6.2f + 22f).coerceIn(58f, 136f)) / 2f
    Row(
        modifier = Modifier
            .offset {
                IntOffset(
                    ((midX - estHalfW) * dpScale).roundToInt(),
                    ((midY - 11f) * dpScale).roundToInt(),
                )
            }
            .height(22.dp)
            .widthIn(max = 148.dp)
            .shadow(3.dp, CircleShape)
            .clip(CircleShape)
            .background(c.popover)
            .border(if (selected) 1.2.dp else 0.8.dp, tone.copy(alpha = if (selected) 0.85f else 0.45f), CircleShape)
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (hollowDot) {
            Box(
                modifier = Modifier
                    .size(5.5.dp)
                    .border(1.3.dp, tone, CircleShape),
            )
        } else {
            Box(
                modifier = Modifier
                    .size(5.5.dp)
                    .clip(CircleShape)
                    .background(tone),
            )
        }
        Text(
            text = text,
            color = c.foreground,
            fontSize = 10.sp,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun LocalPeerInspectorSheet(
    link: NativePeerLink,
    consumerLabel: String,
    providerLabel: String,
    nowMs: Long,
    onCopy: () -> Unit,
    onDisconnect: () -> Unit,
    onClose: () -> Unit,
) {
    val c = LocalAnywhereColors.current
    val remSec = link.remainingSec(nowMs)
    val tone = if (remSec != null && remSec <= 120L) c.working else c.done
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(c.popover)
            .border(0.6.dp, c.border)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(modifier = Modifier.size(7.dp).clip(CircleShape).background(tone))
            Text(
                text = "$consumerLabel ──▶ $providerLabel",
                color = c.foreground,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = "hc: ${link.alias}",
                color = tone,
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Medium,
                modifier = Modifier
                    .clip(CircleShape)
                    .background(tone.copy(alpha = 0.14f))
                    .padding(horizontal = 8.dp, vertical = 2.dp),
            )
            Icon(Icons.Rounded.Close, contentDescription = "关闭", tint = c.dim, modifier = Modifier.size(20.dp).clickable(onClick = onClose))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("活跃 ${link.activeSessions}", color = c.muted, fontSize = 11.5.sp, fontFamily = FontFamily.Monospace)
            Text("流量 ${formatBytes(link.bytesRelayed)}", color = c.muted, fontSize = 11.5.sp, fontFamily = FontFamily.Monospace)
            if (link.remotePort > 0) {
                Text("127.0.0.1:${link.remotePort}", color = c.dim, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
            }
            if (remSec != null) {
                Spacer(Modifier.weight(1f))
                Text("剩余 ${formatCountdown(remSec)}", color = tone, fontSize = 11.5.sp, fontFamily = FontFamily.Monospace)
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .height(36.dp)
                    .clip(RoundedCornerShape(9.dp))
                    .background(c.accent.copy(alpha = 0.14f))
                    .border(0.7.dp, c.accent.copy(alpha = 0.35f), RoundedCornerShape(9.dp))
                    .clickable(onClick = onCopy),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Rounded.ContentCopy, contentDescription = null, tint = c.accent, modifier = Modifier.size(14.dp))
                Spacer(Modifier.width(5.dp))
                Text("复制 hc 命令", color = c.accent, fontSize = 12.5.sp, fontWeight = FontWeight.Medium)
            }
            Row(
                modifier = Modifier
                    .weight(1f)
                    .height(36.dp)
                    .clip(RoundedCornerShape(9.dp))
                    .background(c.blocked.copy(alpha = 0.14f))
                    .border(0.7.dp, c.blocked.copy(alpha = 0.40f), RoundedCornerShape(9.dp))
                    .clickable(onClick = onDisconnect),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Rounded.LinkOff, contentDescription = null, tint = c.blocked, modifier = Modifier.size(14.dp))
                Spacer(Modifier.width(5.dp))
                Text("断开并移除", color = c.blocked, fontSize = 12.5.sp, fontWeight = FontWeight.Medium)
            }
        }
    }
}

@Composable
private fun ExternalPeerInspectorSheet(
    ext: TopoExternalPeer,
    consumerLabel: String,
    providerLabel: String,
    nowMs: Long,
    confirmRemove: Boolean,
    onCopy: () -> Unit,
    onRequestRemove: () -> Unit,
    onClose: () -> Unit,
) {
    val c = LocalAnywhereColors.current
    val remSec = ext.remainingSec(nowMs)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(c.popover)
            .border(0.6.dp, c.border)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(modifier = Modifier.size(7.dp).border(1.5.dp, c.cyan, CircleShape))
            Text(
                text = "$consumerLabel ──▶ $providerLabel",
                color = c.foreground,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = "hc: ${ext.alias}",
                color = c.cyan,
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
                modifier = Modifier
                    .clip(CircleShape)
                    .background(c.cyan.copy(alpha = 0.14f))
                    .padding(horizontal = 8.dp, vertical = 2.dp),
            )
            Icon(Icons.Rounded.Close, contentDescription = "关闭", tint = c.dim, modifier = Modifier.size(20.dp).clickable(onClick = onClose))
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = ext.hubLabel?.let { "由 $it 中枢建立 · 只读同步" } ?: "由他端建立 · 只读同步",
                color = c.dim,
                fontSize = 11.5.sp,
                modifier = Modifier.weight(1f),
            )
            if (remSec != null) {
                Text("剩余 ${formatCountdown(remSec)}", color = c.cyan, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .height(36.dp)
                    .clip(RoundedCornerShape(9.dp))
                    .background(c.accent.copy(alpha = 0.14f))
                    .border(0.7.dp, c.accent.copy(alpha = 0.35f), RoundedCornerShape(9.dp))
                    .clickable(onClick = onCopy),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Rounded.ContentCopy, contentDescription = null, tint = c.accent, modifier = Modifier.size(14.dp))
                Spacer(Modifier.width(5.dp))
                Text("复制 hc 命令", color = c.accent, fontSize = 12.5.sp, fontWeight = FontWeight.Medium)
            }
            Row(
                modifier = Modifier
                    .weight(1f)
                    .height(36.dp)
                    .clip(RoundedCornerShape(9.dp))
                    .background(if (confirmRemove) c.blocked.copy(alpha = 0.18f) else c.surface)
                    .border(0.7.dp, if (confirmRemove) c.blocked else c.border, RoundedCornerShape(9.dp))
                    .clickable(onClick = onRequestRemove),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = if (confirmRemove) "再次点击确认移除" else "移除远端条目",
                    color = if (confirmRemove) c.blocked else c.muted,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                )
            }
        }
    }
}

@Composable
private fun TtlChip(label: String, selected: Boolean, onClick: () -> Unit) {
    val c = LocalAnywhereColors.current
    Box(
        modifier = Modifier
            .height(30.dp)
            .clip(CircleShape)
            .background(if (selected) c.accent.copy(alpha = 0.18f) else c.surface)
            .border(0.7.dp, if (selected) c.accent.copy(alpha = 0.55f) else c.border, CircleShape)
            .clickable(onClick = onClick)
            .padding(horizontal = 9.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = if (selected) c.accent else c.muted,
            fontSize = 11.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
        )
    }
}

@Composable
private fun LegendDot(label: String, color: Color, dashed: Boolean) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        if (dashed) {
            Row(horizontalArrangement = Arrangement.spacedBy(1.5.dp)) {
                Box(Modifier.size(width = 4.dp, height = 1.6.dp).background(color))
                Box(Modifier.size(width = 4.dp, height = 1.6.dp).background(color))
            }
        } else {
            Box(Modifier.size(width = 10.dp, height = 1.6.dp).background(color))
        }
        Text(label, color = LocalAnywhereColors.current.dim, fontSize = 10.sp)
    }
}

private fun DrawScope.drawTopoArc(
    arc: CubicArc,
    scale: Float,
    color: Color,
    strokePx: Float,
    dashed: Boolean,
) {
    val path = Path().apply {
        moveTo(arc.sx * scale, arc.sy * scale)
        cubicTo(
            arc.c1x * scale,
            arc.c1y * scale,
            arc.c2x * scale,
            arc.c2y * scale,
            arc.ex * scale,
            arc.ey * scale,
        )
    }
    drawPath(
        path = path,
        color = color,
        style = Stroke(
            width = strokePx,
            cap = StrokeCap.Round,
            pathEffect = if (dashed) PathEffect.dashPathEffect(floatArrayOf(6f * scale, 4f * scale)) else null,
        ),
    )
    // Crisp directional arrowhead aligned with Bezier end tangent
    val dx = (arc.ex - arc.c2x) * scale
    val dy = (arc.ey - arc.c2y) * scale
    val angle = atan2(dy.toDouble(), dx.toDouble())
    val len = 7.5f * scale
    val spread = 0.48
    val tipX = arc.ex * scale
    val tipY = arc.ey * scale
    val arrow = Path().apply {
        moveTo(tipX, tipY)
        lineTo(tipX - (len * cos(angle - spread)).toFloat(), tipY - (len * sin(angle - spread)).toFloat())
        lineTo(tipX - (len * cos(angle + spread)).toFloat(), tipY - (len * sin(angle + spread)).toFloat())
        close()
    }
    drawPath(arrow, color = color)
}

private fun formatCountdown(sec: Long): String {
    val s = sec.coerceAtLeast(0L)
    val h = s / 3600L
    val m = (s % 3600L) / 60L
    val r = s % 60L
    return if (h > 0L) "%d:%02d:%02d".format(h, m, r) else "%d:%02d".format(m, r)
}

private fun formatBytes(bytes: Long): String = when {
    bytes >= 1_048_576L -> "%.1f MB".format(bytes / 1_048_576.0)
    bytes >= 1_024L -> "%.1f KB".format(bytes / 1_024.0)
    else -> "${bytes} B"
}
