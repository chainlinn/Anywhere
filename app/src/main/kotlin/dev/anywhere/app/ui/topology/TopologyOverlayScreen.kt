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
import androidx.compose.foundation.interaction.MutableInteractionSource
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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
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
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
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
 * Mobile-First 120Hz Apple Spatial HC Topology Overlay:
 * - Portrait-tuned Center-Outward Star-of-Stars layout with concentric orbital guide rings & 6-pass repulsion
 * - 4 semantic rim-trimmed obstacle-aware edge layers: structural spokes, permanent 1st-hop cross edges,
 *   local-owned green/amber dashed reverse arcs, and cross-client/inbound cyan dashed arcs
 * - 1-hand Tap-to-Link (tap source -> tap target, smart auto-flip on forward edges, enlarged pill touch zones)
 * - Mutually exclusive Apple Liquid-Glass bottom sheets (Draft / Local Inspector / External & Inbound Inspector)
 */
@Composable
fun TopologyOverlayScreen(
    state: AnywhereUiState,
    initialHostId: String?,
    initialSelectedNodeKey: String? = null,
    onDismiss: () -> Unit,
    onRefreshHost: (hostId: String, forceNeighbors: Boolean) -> Unit,
    onRediscoverDownstream: (hostId: String, onDone: (String) -> Unit) -> Unit = { _, _ -> },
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
    var expiryEpoch by remember(selectedHostId) { mutableIntStateOf(0) }

    // 2D camera state for smooth pan & pinch-zoom (auto-reframes on async discovery until user pans/zooms)
    var zoom by remember(selectedHostId) { mutableFloatStateOf(1f) }
    var panX by remember(selectedHostId) { mutableFloatStateOf(0f) }
    var panY by remember(selectedHostId) { mutableFloatStateOf(0f) }
    var userInteractedCamera by remember(selectedHostId) { mutableStateOf(false) }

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

    // Periodic 1s countdown tick + 4s peer refresh + 12s neighbor/machines refresh while topology is open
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

        val graph = remember(activeHost, liveLinks, neighbors, expiryEpoch) {
            TopologyGraphLayout.build(activeHost, liveLinks, neighbors, nowMs)
        }
        // Trigger exact graph rebuild only when a timed peer link actually reaches expiry (0 wasted periodic rebuilds!)
        val nextExp = graph.nextExpiryMs
        LaunchedEffect(nextExp, nowMs) {
            if (nextExp != null && nowMs >= nextExp) {
                expiryEpoch++
            }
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
                            capability != null && capability.checked && !capability.available -> capability.error ?: "当前中枢暂不支持建链"
                            else -> "依次点选两台在线节点，建立双向 / 跨节点 HC 发现"
                        },
                        color = if (linkSourceKey != null) c.accent else c.dim,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                // Emergency Disconnect All / Abort In-Flight Mount (never blocked by `busy`!)
                if (graph.liveLinks.isNotEmpty() || busy) {
                    Text(
                        text = if (graph.liveLinks.isNotEmpty()) "全断" else "中止挂载",
                        color = c.blocked,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(c.blocked.copy(alpha = 0.12f))
                            .border(0.6.dp, c.blocked.copy(alpha = 0.35f), CircleShape)
                            .clickable {
                                onDisconnectAllPeers(activeHost.config.id) { msg ->
                                    busy = false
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
                                    userInteractedCamera = false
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

            // 2. 120Hz Interactive Spatial Star-of-Stars Canvas (Pan + Pinch-Zoom + Auto-Fit + 1-Tap Center)
            BoxWithConstraints(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .background(mixColor(c.chrome, c.background, 0.35f)),
            ) {
                val viewW = constraints.maxWidth.toFloat().coerceAtLeast(1f)
                val viewH = constraints.maxHeight.toFloat().coerceAtLeast(1f)
                val dpScale = density.density
                val contentWPx = (graph.contentMaxX - graph.contentMinX).coerceAtLeast(HUB_W) * dpScale
                val contentHPx = (graph.contentMaxY - graph.contentMinY).coerceAtLeast(HUB_H) * dpScale
                val contentCenterXPx = ((graph.contentMinX + graph.contentMaxX) / 2f) * dpScale
                val contentCenterYPx = ((graph.contentMinY + graph.contentMaxY) / 2f) * dpScale

                fun fitCamera() {
                    val marginPx = with(density) { 18.dp.toPx() }
                    val availW = (viewW - marginPx * 2f).coerceAtLeast(1f)
                    val availH = (viewH - marginPx * 2f).coerceAtLeast(1f)
                    val s = minOf(availW / contentWPx, availH / contentHPx, 1.08f).coerceIn(0.45f, 1.35f)
                    zoom = s
                    panX = viewW / 2f - contentCenterXPx * s
                    panY = viewH / 2f - contentCenterYPx * s
                }

                // Automatically refit whenever viewport or tight content bounds change until user manually pans/zooms
                LaunchedEffect(selectedHostId, viewW, viewH, contentWPx, contentHPx, userInteractedCamera) {
                    if (!userInteractedCamera && viewW > 1f && viewH > 1f) {
                        fitCamera()
                    }
                }

                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .pointerInput(selectedHostId) {
                            detectTapGestures {
                                if (linkSourceKey != null || selectedLinkId != null || selectedExtId != null || statusNotice != null) {
                                    linkSourceKey = null
                                    selectedLinkId = null
                                    selectedExtId = null
                                    statusNotice = null
                                    confirmExternalRemove = false
                                }
                            }
                        }
                        .pointerInput(selectedHostId) {
                            detectTransformGestures { centroid, pan, gestureZoom, _ ->
                                userInteractedCamera = true
                                val oldZoom = zoom
                                val nextZoom = (oldZoom * gestureZoom).coerceIn(0.42f, 2.3f)
                                val ratio = nextZoom / oldZoom
                                panX = centroid.x - (centroid.x - panX) * ratio + pan.x
                                panY = centroid.y - (centroid.y - panY) * ratio + pan.y
                                zoom = nextZoom
                            }
                        },
                ) {
                    val hubTitleStyle = remember(density) {
                        with(density) {
                            TextStyle(
                                fontSize = 12.5.dp.toSp(),
                                lineHeight = 16.dp.toSp(),
                                fontWeight = FontWeight.SemiBold,
                                platformStyle = PlatformTextStyle(includeFontPadding = false),
                            )
                        }
                    }
                    val nodeTitleStyle = remember(density) {
                        with(density) {
                            TextStyle(
                                fontSize = 12.dp.toSp(),
                                lineHeight = 15.5.dp.toSp(),
                                fontWeight = FontWeight.SemiBold,
                                platformStyle = PlatformTextStyle(includeFontPadding = false),
                            )
                        }
                    }
                    val nodeSubStyle = remember(density) {
                        with(density) {
                            TextStyle(
                                fontSize = 10.dp.toSp(),
                                lineHeight = 13.5.dp.toSp(),
                                fontFamily = FontFamily.Monospace,
                                platformStyle = PlatformTextStyle(includeFontPadding = false),
                            )
                        }
                    }
                    val nodeBadgeStyle = remember(density) {
                        with(density) {
                            TextStyle(
                                fontSize = 9.dp.toSp(),
                                lineHeight = 11.dp.toSp(),
                                fontWeight = FontWeight.SemiBold,
                                platformStyle = PlatformTextStyle(includeFontPadding = false),
                            )
                        }
                    }
                    val focalAliasStyle = remember(density) {
                        with(density) {
                            TextStyle(
                                fontSize = 9.5.dp.toSp(),
                                lineHeight = 12.dp.toSp(),
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Medium,
                                platformStyle = PlatformTextStyle(includeFontPadding = false),
                            )
                        }
                    }
                    val focalKey = linkSourceKey ?: draft?.consumerKey
                    val focalNodeObj = focalKey?.let { graph.byKey[it] }
                    val focalReverseAnchor = when {
                        selectedExt?.viaAnchorKey != null -> selectedExt.viaAnchorKey
                        focalNodeObj?.isInboundReverse == true &&
                            focalNodeObj.reverseAnchorKey != null &&
                            focalNodeObj.reverseAnchorKey != "local" -> focalNodeObj.reverseAnchorKey
                        else -> null
                    }

                    // Precompute obstacle-aware arcs once per render pass so Canvas & Pills stay 100% synced
                    val crossArcs = remember(graph) {
                        graph.realCrossEdges.mapIndexed { idx, e ->
                            val hasRev = "${e.to.key}->${e.from.key}" in graph.liveDirectedEdges
                            TopologyGraphLayout.computeCrossArc(e.from, e.to, graph.nodes, hasRev, idx)
                        }
                    }
                    val peerArcs = remember(graph) {
                        graph.liveLinks.mapIndexed { idx, link ->
                            val from = graph.byKey[link.consumer.machine]
                            val to = graph.byKey[link.provider.machine]
                            if (from != null && to != null) {
                                TopologyGraphLayout.computePeerArc(from, to, graph.nodes, idx)
                            } else {
                                null
                            }
                        }
                    }
                    val externalArcs = remember(graph) {
                        graph.externalPeers.mapIndexed { idx, ext ->
                            if (ext.viaAnchorKey != null) {
                                TopologyGraphLayout.computeRadialArc(ext.from, ext.to, lift = 0f, endPad = 7f)
                            } else {
                                TopologyGraphLayout.computePeerArc(ext.from, ext.to, graph.nodes, graph.liveLinks.size + idx)
                            }
                        }
                    }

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
                        val ringPrimaryCol = c.foreground.copy(alpha = if (c.isDark) 0.07f else 0.09f)
                        val ringSecondaryCol = c.foreground.copy(alpha = if (c.isDark) 0.045f else 0.06f)
                        val structBase = c.foreground.copy(alpha = if (c.isDark) 0.22f else 0.26f)
                        val structDim = c.foreground.copy(alpha = if (c.isDark) 0.08f else 0.11f)
                        val structOffline = c.foreground.copy(alpha = 0.09f)

                        // Layer A: Orbital Guide Rings + All 4 Edge Layers in a single GPU Canvas
                        Canvas(modifier = Modifier.fillMaxSize()) {
                            // 0. Subtle concentric dashed orbital guide rings
                            val ringDash = PathEffect.dashPathEffect(floatArrayOf(4f * dpScale, 6f * dpScale))
                            for (ring in graph.orbitRings) {
                                drawOval(
                                    color = if (ring.primary) ringPrimaryCol else ringSecondaryCol,
                                    topLeft = Offset((ring.cx - ring.rx) * dpScale, (ring.cy - ring.ry) * dpScale),
                                    size = Size(ring.rx * 2f * dpScale, ring.ry * 2f * dpScale),
                                    style = Stroke(width = 1f * dpScale, pathEffect = ringDash),
                                )
                            }

                            // 1. Structural permanent radial spokes (with 2-hop inbound first-hop illumination!)
                            for (e in graph.structuralEdges) {
                                val arc = TopologyGraphLayout.computeStructuralArc(e.from, e.to)
                                val isFocalOut = focalKey != null && e.from.key == focalKey && e.connected
                                val isReverseFirstHop = focalReverseAnchor != null &&
                                    e.from.key == "local" &&
                                    e.to.key == focalReverseAnchor &&
                                    e.connected
                                val isLit = isFocalOut || isReverseFirstHop
                                val col = when {
                                    !e.connected -> structOffline
                                    isReverseFirstHop -> c.cyan
                                    isFocalOut -> c.accent
                                    focalKey != null -> structDim
                                    else -> structBase
                                }
                                drawTopoArc(
                                    arc = arc,
                                    scale = dpScale,
                                    color = col,
                                    strokePx = (if (isLit) 1.9f else 1.35f) * dpScale,
                                    dashed = false,
                                )
                            }

                            // 2. Real permanent 1st-hop cross/reverse edges
                            graph.realCrossEdges.forEachIndexed { idx, e ->
                                val arc = crossArcs[idx]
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
                                    strokePx = (if (isFocalOut) 1.9f else 1.25f) * dpScale,
                                    dashed = false,
                                )
                            }

                            // 3. Active local-owned reverse HC peer arcs
                            graph.liveLinks.forEachIndexed { idx, link ->
                                val arc = peerArcs[idx] ?: return@forEachIndexed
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
                                    strokePx = (if (isSel) 2.4f else 1.9f) * dpScale,
                                    dashed = true,
                                )
                            }

                            // 4. Cross-client synced & inbound reverse HC peer arcs
                            graph.externalPeers.forEachIndexed { idx, ext ->
                                val arc = externalArcs[idx]
                                val isSel = selectedExtId == ext.extId
                                val isFocal = focalKey != null &&
                                    (focalKey == ext.providerMachine || (ext.viaAnchorKey != null && focalKey == ext.viaAnchorKey))
                                val baseTone = if (ext.isPeerTagged) c.cyan else c.dim
                                val col = if (isSel) c.accent else baseTone
                                drawTopoArc(
                                    arc = arc,
                                    scale = dpScale,
                                    color = col,
                                    strokePx = (if (isSel || isFocal) 2.25f else 1.75f) * dpScale,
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
                                        graph.nodes,
                                        graph.liveLinks.size + graph.externalPeers.size,
                                    )
                                    drawTopoArc(
                                        arc = arc,
                                        scale = dpScale,
                                        color = c.accent,
                                        strokePx = 2.25f * dpScale,
                                        dashed = true,
                                    )
                                }
                            }
                        }

                        // Layer B: Frosted Node Cards (Hub accent prominence + Inbound cyan accent)
                        for (node in graph.nodes) {
                            val isHub = node.rowTier == 0
                            val isInbound = node.isInboundReverse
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
                                isCandidate -> c.accent.copy(alpha = 0.45f)
                                isHub -> c.accent.copy(alpha = if (c.isDark) 0.42f else 0.36f)
                                isInbound -> c.cyan.copy(alpha = if (c.isDark) 0.42f else 0.36f)
                                else -> c.border
                            }
                            val cardBg = when {
                                isSource || isDraftConsumer || isDraftProvider ->
                                    mixColor(c.popover, roleColor, if (c.isDark) 0.16f else 0.10f)
                                isHub -> mixColor(c.popover, c.accent, if (c.isDark) 0.11f else 0.06f)
                                else -> c.popover
                            }
                            val cardCorner = if (isHub) 14.dp else 11.dp

                            Column(
                                modifier = Modifier
                                    .offset(x = node.x.dp, y = node.y.dp)
                                    .size(width = node.w.dp, height = node.h.dp)
                                    .shadow(if (isHub || !c.isDark) 5.dp else 3.dp, RoundedCornerShape(cardCorner))
                                    .clip(RoundedCornerShape(cardCorner))
                                    .background(cardBg)
                                    .border(
                                        if (roleLabel != null || isHub) 1.15.dp else 0.8.dp,
                                        borderColor,
                                        RoundedCornerShape(cardCorner),
                                    )
                                    .graphicsLayer { alpha = if (node.connected) 1f else 0.42f }
                                    .clickable(enabled = node.connected) {
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        statusNotice = null
                                        errorNotice = null
                                        if (linkSourceKey == null) {
                                            linkSourceKey = node.key
                                            draft = null
                                            selectedLinkId = null
                                            selectedExtId = null
                                            confirmExternalRemove = false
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
                                                    confirmExternalRemove = false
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
                                                    confirmExternalRemove = false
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
                                        tint = when {
                                            roleLabel != null -> roleColor
                                            isHub -> c.accent
                                            isInbound -> c.cyan
                                            else -> c.muted
                                        },
                                        modifier = Modifier.size(if (isHub) 14.5.dp else 13.dp),
                                    )
                                    Text(
                                        text = node.label,
                                        color = c.foreground,
                                        style = if (isHub) hubTitleStyle else nodeTitleStyle,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                    if (roleLabel != null) {
                                        Text(
                                            text = roleLabel,
                                            color = roleColor,
                                            style = nodeBadgeStyle,
                                            modifier = Modifier
                                                .clip(CircleShape)
                                                .background(roleColor.copy(alpha = 0.18f))
                                                .padding(horizontal = 5.dp, vertical = 1.5.dp),
                                        )
                                    } else {
                                        Box(
                                            modifier = Modifier
                                                .size(5.5.dp)
                                                .clip(CircleShape)
                                                .background(
                                                    when {
                                                        !node.connected -> c.dim
                                                        isInbound -> c.cyan
                                                        else -> c.done
                                                    },
                                                ),
                                        )
                                    }
                                }
                                Spacer(Modifier.height(3.dp))
                                Text(
                                    text = node.subtitle,
                                    color = c.dim,
                                    style = nodeSubStyle,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }

                        // Layer C: Focal Outgoing Permanent Cross Edge Alias Pills (pixel-perfect centered!)
                        if (focalKey != null) {
                            graph.realCrossEdges.forEachIndexed { idx, e ->
                                if (e.from.key == focalKey && e.connected && e.alias.isNotBlank()) {
                                    val arc = crossArcs[idx]
                                    Box(
                                        modifier = Modifier
                                            .centerAt(arc.midX * dpScale, arc.midY * dpScale)
                                            .clip(CircleShape)
                                            .background(c.popover)
                                            .border(0.7.dp, c.accent.copy(alpha = 0.55f), CircleShape)
                                            .padding(horizontal = 6.dp, vertical = 2.dp),
                                    ) {
                                        Text(
                                            text = e.alias,
                                            color = c.accent,
                                            style = focalAliasStyle,
                                            maxLines = 1,
                                        )
                                    }
                                }
                            }
                        }

                        // Layer D: Pixel-Centered Interactive Midpoint Pills with Enlarged Mobile Touch Zones
                        graph.liveLinks.forEachIndexed { idx, link ->
                            val arc = peerArcs[idx] ?: return@forEachIndexed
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
                                    confirmExternalRemove = false
                                    selectedLinkId = if (selectedLinkId == link.linkId) null else link.linkId
                                },
                            )
                        }

                        graph.externalPeers.forEachIndexed { idx, ext ->
                            val arc = externalArcs[idx]
                            val rem = ext.remainingSec(nowMs)
                            val isSel = selectedExtId == ext.extId
                            val tone = if (isSel) c.accent else (if (ext.isPeerTagged) c.cyan else c.dim)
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

                    // Floating Smoked-Glass Status Notice Pill (full untruncated message, matching Anytime)
                    androidx.compose.animation.AnimatedVisibility(
                        visible = statusNotice != null,
                        enter = fadeIn() + slideInVertically { -it / 2 },
                        exit = fadeOut() + slideOutVertically { -it / 2 },
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                    ) {
                        statusNotice?.let { noticeText ->
                            Row(
                                modifier = Modifier
                                    .shadow(6.dp, RoundedCornerShape(14.dp))
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(c.popover.copy(alpha = 0.94f))
                                    .border(0.7.dp, c.done.copy(alpha = 0.42f), RoundedCornerShape(14.dp))
                                    .clickable { statusNotice = null }
                                    .padding(horizontal = 12.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(6.dp)
                                        .clip(CircleShape)
                                        .background(c.done),
                                )
                                Text(
                                    text = noticeText,
                                    color = c.foreground,
                                    fontSize = 11.5.sp,
                                    lineHeight = 16.sp,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false),
                                )
                                Icon(
                                    Icons.Rounded.Close,
                                    contentDescription = "关闭提示",
                                    tint = c.dim,
                                    modifier = Modifier.size(14.dp),
                                )
                            }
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
                            LegendDot("固有链路", c.muted, dashed = false)
                            LegendDot("反向 HC", c.done, dashed = true)
                            if (graph.externalPeers.isNotEmpty()) {
                                LegendDot("他端同步 / 入站", c.cyan, dashed = true)
                            }
                        }
                    }

                    Row(
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(end = 14.dp, bottom = 14.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (draft == null && selectedLink == null && selectedExt == null &&
                            activeHost.phase == HostConnectionPhase.CONNECTED
                        ) {
                            val rediscovering = activeHost.config.id in state.rediscoveringHostIds
                            Row(
                                modifier = Modifier
                                    .height(36.dp)
                                    .clip(CircleShape)
                                    .background(c.popover.copy(alpha = 0.92f))
                                    .border(0.7.dp, if (rediscovering) c.accent.copy(alpha = 0.55f) else c.border, CircleShape)
                                    .clickable(enabled = !rediscovering) {
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        onRediscoverDownstream(activeHost.config.id) { msg ->
                                            statusNotice = msg
                                        }
                                    }
                                    .padding(horizontal = 11.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                if (rediscovering) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(12.dp),
                                        strokeWidth = 1.6.dp,
                                        color = c.accent,
                                    )
                                } else {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_relay),
                                        contentDescription = null,
                                        tint = c.muted,
                                        modifier = Modifier.size(13.5.dp),
                                    )
                                }
                                Text(
                                    text = if (rediscovering) "重发现中" else "重发现",
                                    color = if (rediscovering) c.accent else c.muted,
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.Medium,
                                )
                            }
                        }

                        Box(
                            modifier = Modifier
                                .size(36.dp)
                                .clip(CircleShape)
                                .background(c.popover.copy(alpha = 0.92f))
                                .border(0.7.dp, c.border, CircleShape)
                                .clickable {
                                    userInteractedCamera = false
                                    fitCamera()
                                },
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
                    val trustNote = TopologyGraphLayout.describePeerTrustNote(graph, d.consumerKey, d.providerKey)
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
                                text = trustNote,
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

/** Places a measured composable centered mathematically at `(centerXPx, centerYPx)` inside its parent Box. */
private fun Modifier.centerAt(centerXPx: Float, centerYPx: Float): Modifier = layout { measurable, constraints ->
    val placeable = measurable.measure(constraints.copy(minWidth = 0, minHeight = 0))
    layout(placeable.width, placeable.height) {
        placeable.placeRelative(
            x = (centerXPx - placeable.width / 2f).roundToInt(),
            y = (centerYPx - placeable.height / 2f).roundToInt(),
        )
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
    val density = LocalDensity.current
    val pillStyle = remember(density) {
        with(density) {
            TextStyle(
                fontSize = 10.dp.toSp(),
                lineHeight = 13.dp.toSp(),
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Medium,
                platformStyle = PlatformTextStyle(includeFontPadding = false),
            )
        }
    }
    val text = if (remSec != null) "hc: $alias · ${formatCountdown(remSec)}" else "hc: $alias"
    // Outer transparent 40dp-tall touch pad centered pixel-accurately on (midX, midY) for effortless 1-hand mobile taps!
    Box(
        modifier = Modifier
            .centerAt(midX * dpScale, midY * dpScale)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick,
            )
            .padding(horizontal = 6.dp, vertical = 9.dp),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            modifier = Modifier
                .height(22.dp)
                .widthIn(max = 152.dp)
                .shadow(3.dp, CircleShape)
                .clip(CircleShape)
                .background(c.popover)
                .border(if (selected) 1.2.dp else 0.8.dp, tone.copy(alpha = if (selected) 0.88f else 0.48f), CircleShape)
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
                style = pillStyle,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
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
    val viaJump = link.consumer.jumpName ?: link.provider.jumpName
    val pathTitle = if (!viaJump.isNullOrBlank()) {
        "$consumerLabel ┄┄▶ $viaJump ┄┄▶ $providerLabel"
    } else {
        "$consumerLabel ──▶ $providerLabel"
    }
    val trustTag = if (!viaJump.isNullOrBlank()) "经 $viaJump 中转 · 下线自动移除" else "中枢直连中转 · 下线自动移除"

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
                text = pathTitle,
                color = c.foreground,
                fontSize = 13.5.sp,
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
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("活跃 ${link.activeSessions}", color = c.muted, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
            Text("流量 ${formatBytes(link.bytesRelayed)}", color = c.muted, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
            if (link.remotePort > 0) {
                Text("127.0.0.1:${link.remotePort}", color = c.dim, fontSize = 10.5.sp, fontFamily = FontFamily.Monospace)
            }
            Spacer(Modifier.weight(1f))
            Text(
                text = if (remSec != null) "剩余 ${formatCountdown(remSec)}" else trustTag,
                color = if (remSec != null) tone else c.dim,
                fontSize = 10.5.sp,
                fontFamily = if (remSec != null) FontFamily.Monospace else FontFamily.Default,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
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
    val tone = if (ext.isPeerTagged) c.cyan else c.dim
    val pathTitle = if (!ext.viaAnchorLabel.isNullOrBlank()) {
        "$consumerLabel ──▶ ${ext.viaAnchorLabel} ┄┄▶ $providerLabel"
    } else {
        "$consumerLabel ──▶ $providerLabel"
    }
    val hubText = when {
        !ext.viaAnchorLabel.isNullOrBlank() -> "经 ${ext.viaAnchorLabel} 反向接入 · 只读同步"
        !ext.hubLabel.isNullOrBlank() -> "由 ${ext.hubLabel} 中枢建立 · 只读同步"
        ext.isPeerTagged -> "由他端建立 · 只读同步"
        else -> "外部临时 HC 设备 · 只读同步"
    }
    val removeLabel = when {
        confirmRemove -> "再次点击确认移除"
        ext.consumerMachine == "local" -> "移除本机条目"
        else -> "移除远端条目"
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(c.popover)
            .border(0.6.dp, c.border)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(modifier = Modifier.size(7.dp).border(1.5.dp, tone, CircleShape))
            Text(
                text = pathTitle,
                color = c.foreground,
                fontSize = 13.5.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = "hc: ${ext.alias}",
                color = tone,
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
                modifier = Modifier
                    .clip(CircleShape)
                    .background(tone.copy(alpha = 0.14f))
                    .padding(horizontal = 8.dp, vertical = 2.dp),
            )
            Icon(Icons.Rounded.Close, contentDescription = "关闭", tint = c.dim, modifier = Modifier.size(20.dp).clickable(onClick = onClose))
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = hubText,
                color = c.dim,
                fontSize = 11.5.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (remSec != null) {
                Text("剩余 ${formatCountdown(remSec)}", color = tone, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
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
                    text = removeLabel,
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
