package dev.anywhere.app.ui.spaces

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DarkMode
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Hub
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.LightMode
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.rounded.PushPin
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.StopCircle
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.anywhere.app.BuildConfig
import dev.anywhere.app.R
import dev.anywhere.app.data.AnywhereUiState
import dev.anywhere.app.data.HostConnectionPhase
import dev.anywhere.app.data.HostRuntimeSnapshot
import dev.anywhere.app.data.MachineProfileDto
import dev.anywhere.app.data.PendingHostKeyPrompt
import dev.anywhere.app.data.RemoteModelOption
import dev.anywhere.app.data.UnifiedTerminal
import dev.anywhere.app.data.UpdateUiState
import dev.anywhere.app.data.topology.PeerSignatureParser
import dev.anywhere.app.data.topology.ScopeCardPresentation
import dev.anywhere.app.ui.components.AgentBrandGlyph
import dev.anywhere.app.ui.theme.LocalAnywhereColors
import dev.anywhere.app.ui.theme.senderTone
import dev.anywhere.core.protocol.EffectiveAttention
import dev.anywhere.core.protocol.MachineInfo
import dev.anywhere.core.ssh.IpHostConfig

/**
 * 1:1 desktop Anytime semantic device kinds & vector glyphs (`local`, `lan`, `vlan`, `vps`, `relay`).
 */
internal enum class DeviceKind(val id: String, val label: String, val iconRes: Int) {
    LOCAL("local", "LOCAL", R.drawable.ic_device_local),
    LAN("lan", "LAN", R.drawable.ic_device_lan),
    VLAN("vlan", "VLAN", R.drawable.ic_device_vlan),
    VPS("vps", "VPS", R.drawable.ic_device_vps),
    RELAY("relay", "RELAY", R.drawable.ic_relay),
    ;

    companion object {
        fun fromId(id: String?): DeviceKind? = entries.find { it.id == id }
    }
}

private sealed interface SpaceScopeFilter {
    data object All : SpaceScopeFilter
    /** Generalized N-hop single-layer focus: shows the chosen hub node itself + its immediate next-hop children. */
    data class Hub(val nodeId: String) : SpaceScopeFilter
}

/**
 * Flat machine row carrying its FULL continuous hop chain (`[]`, `[A]`, `[A, B]`, ...),
 * immediate parent node ID for O(1) N-hop perspective filtering, semantic [DeviceKind],
 * Core RPC RTT, profile customizations, and bubbled status.
 */
private data class MachineNode(
    val id: String,
    val directParentId: String?,
    val hostId: String,
    val hostSnapshot: HostRuntimeSnapshot,
    val machineName: String?, // null = 0-hop direct entry IP hub
    val displayName: String,
    val endpoint: String,
    val hopChain: List<String>,
    val defaultKind: DeviceKind,
    val kind: DeviceKind,
    val isPinned: Boolean,
    val hasCustomProfile: Boolean,
    val hasDirectChildren: Boolean,
    val rttMs: Long?,
    val probeKey: String,
    val isOnline: Boolean,
    val isConnecting: Boolean,
    val isRelayed: Boolean,
    val isInboundReverse: Boolean = false,
    val scopeMeta: ScopeCardPresentation = ScopeCardPresentation(),
    val pendingHostKey: PendingHostKeyPrompt?,
    val errorText: String?,
    val spaces: List<SpaceGroup>,
    val totalTerminals: Int,
    val bubbledAttention: EffectiveAttention,
) {
    val hopDepth: Int get() = hopChain.size
}

private data class SpaceGroup(
    val id: String,
    val name: String,
    val folder: String,
    val topTerminals: List<UnifiedTerminal>,
    val subsByParentAddr: Map<String, List<UnifiedTerminal>>,
    val bubbledAttention: EffectiveAttention,
)

/**
 * Flattened virtualized row model for 120Hz LazyColumn rendering:
 * every machine header, space folder, terminal, sub-agent, and shelf entry is its own
 * independently recycled item (O(viewport) composition, 0px jitter on expand/collapse).
 */
private sealed interface NodeTreeRow {
    val key: String
    val contentType: String

    data class MachineHeader(
        val node: MachineNode,
        val expanded: Boolean,
        val showBottomHairline: Boolean,
    ) : NodeTreeRow {
        override val key: String = "m:${node.id}"
        override val contentType: String = "machine"
    }

    data class MachineNotice(
        val node: MachineNode,
    ) : NodeTreeRow {
        override val key: String = "notice:${node.id}"
        override val contentType: String = "notice"
    }

    data class EmptyMachine(
        val node: MachineNode,
    ) : NodeTreeRow {
        override val key: String = "empty:${node.id}"
        override val contentType: String = "empty"
    }

    data class SpaceFolder(
        val node: MachineNode,
        val space: SpaceGroup,
        val expanded: Boolean,
        val isSingleSpace: Boolean,
    ) : NodeTreeRow {
        override val key: String = "sp:${space.id}"
        override val contentType: String = "space"
    }

    data class TerminalLeaf(
        val node: MachineNode,
        val space: SpaceGroup,
        val term: UnifiedTerminal,
        val effectiveAttention: EffectiveAttention,
        val isSub: Boolean,
        val isFirstInSpace: Boolean,
        val isLastInSpace: Boolean,
        val subCount: Int,
        val subsExpanded: Boolean,
    ) : NodeTreeRow {
        override val key: String = "t:${term.globalKey}"
        override val contentType: String = "terminal"
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SpacesScreen(
    state: AnywhereUiState,
    listState: LazyListState = rememberLazyListState(),
    onAddHost: () -> Unit,
    onEditHost: (IpHostConfig) -> Unit,
    onDeleteHost: (String) -> Unit,
    onReconnectHost: (String) -> Unit,
    onOpenHostKeyPrompt: (PendingHostKeyPrompt) -> Unit,
    onOpenTerminal: (String) -> Unit,
    onSpawnShell: (hostId: String, onMachine: String?, cwd: String?) -> Unit,
    onInspectTimeline: (UnifiedTerminal) -> Unit,
    onTogglePinTerminal: (String) -> Unit,
    onDismissDone: (String) -> Unit,
    onInterruptTerminal: (String) -> Unit,
    onKillTerminal: (String) -> Unit,
    onSetMachineKind: (nodeId: String, kind: String?) -> Unit,
    onToggleMachinePinned: (nodeId: String) -> Unit,
    onResetMachineProfile: (nodeId: String) -> Unit,
    onToggleMachineExpanded: (nodeId: String) -> Unit,
    onToggleSpaceExpanded: (spaceId: String, currentlyExpanded: Boolean) -> Unit,
    onProbeMachineRtt: (hostId: String, machineName: String?) -> Unit,
    onRediscoverDownstream: (hostId: String?) -> Unit = {},
    onOpenTopology: (hostId: String?, preselectNodeKey: String?) -> Unit = { _, _ -> },
    onToggleTheme: () -> Unit,
    onOpenDeviceKey: () -> Unit,
    onSelectSummaryModel: (String) -> Unit,
    onRescanSummaryModels: () -> Unit,
    onRefreshAllSummaries: () -> Unit,
    onCheckUpdate: () -> Unit,
    onShowToast: (String) -> Unit,
) {
    val c = LocalAnywhereColors.current
    val context = LocalContext.current

    var searchOpen by remember { mutableStateOf(false) }
    var searchQuery by remember { mutableStateOf("") }
    var activeScope by remember { mutableStateOf<SpaceScopeFilter>(SpaceScopeFilter.All) }
    var scopePickerOpen by remember { mutableStateOf(false) }
    var settingsSheetOpen by remember { mutableStateOf(false) }
    var modelPickerOpen by remember { mutableStateOf(false) }
    var actionTargetNode by remember { mutableStateOf<MachineNode?>(null) }
    var actionTargetTerminal by remember { mutableStateOf<UnifiedTerminal?>(null) }
    var confirmKillKey by remember { mutableStateOf<String?>(null) }

    val expandedSubs = remember { mutableStateMapOf<String, Boolean>() }

    val query = searchQuery.trim().lowercase()
    val allNodes = remember(state.hosts, state.terminals, state.machineProfiles, query) {
        buildFlatMachineNodes(state.hosts, state.terminals, state.machineProfiles, query)
    }

    // Build pre-order perspective picker covering ALL nodes (entry hubs + direct + bridged)
    val perspectiveHubs = remember(allNodes) {
        buildPerspectiveHubTree(allNodes)
    }
    val activeHubNode = remember(allNodes, activeScope) {
        (activeScope as? SpaceScopeFilter.Hub)?.let { h -> allNodes.find { it.id == h.nodeId } }
    }

    // Apply truthful 1st-hop neighbor perspective:
    // - Entry hub focus -> hub + its direct 1-hop machines
    // - Federated machine S focus -> S + S's real 1st-hop HC address-book peers (managed + permanent cross + reverse!)
    val primaryNodes = remember(allNodes, activeHubNode, state.neighborsByHost, state.peerLinksByHost, query) {
        if (query.isNotEmpty() || activeHubNode == null) {
            allNodes
        } else if (activeHubNode.machineName == null) {
            val filtered = allNodes.filter { it.id == activeHubNode.id || it.directParentId == activeHubNode.id }
            val head = filtered.filter { it.id == activeHubNode.id }
            val kids = filtered.filter { it.id != activeHubNode.id }
            head + kids
        } else {
            val hostSnap = activeHubNode.hostSnapshot
            val hostNodes = allNodes.filter { it.hostId == activeHubNode.hostId }
            val directParentByMachine = HashMap<String, String?>()
            val coreIdToLabel = HashMap<String, String>()
            val entryHubLabel = hostSnap.config.label.ifBlank { hostSnap.coreName.ifBlank { hostSnap.config.host } }
            val entryCoreId = hostSnap.coreId.takeIf { it.isNotBlank() }
            if (entryCoreId != null) coreIdToLabel[entryCoreId] = entryHubLabel
            for (m in hostSnap.machines) {
                if (!m.id.isNullOrBlank() && m.name.isNotBlank()) coreIdToLabel.putIfAbsent(m.id!!, m.name)
            }
            for (hn in hostNodes) {
                val mn = hn.machineName ?: continue
                val parentM = hostNodes.find { it.id == hn.directParentId }?.machineName
                directParentByMachine[mn] = parentM
            }
            val scopeName = activeHubNode.machineName
            val scopeParentName = directParentByMachine[scopeName]
            val scopeMap = PeerSignatureParser.resolveScopeNeighborMap(
                scopeMachineName = scopeName,
                allMachines = hostSnap.machines,
                entryCoreId = entryCoreId,
                directParentByMachine = directParentByMachine,
                neighborsByMachine = state.neighborsByHost[activeHubNode.hostId].orEmpty(),
                livePeerLinks = state.peerLinksByHost[activeHubNode.hostId].orEmpty(),
            )
            val peers = hostNodes.mapNotNull { n ->
                if (n.id == activeHubNode.id) return@mapNotNull null
                val peerMeta = scopeMap[n.machineName] ?: return@mapNotNull null
                val cardMeta = PeerSignatureParser.resolveScopeCardMeta(
                    machineName = n.machineName,
                    label = n.displayName,
                    entryHubLabel = entryHubLabel,
                    entryCoreId = entryCoreId,
                    coreIdToLabel = coreIdToLabel,
                    scopeParentName = scopeParentName,
                    endpoint = n.endpoint,
                    peerMeta = peerMeta,
                )
                n.copy(scopeMeta = cardMeta)
            }
            listOf(activeHubNode) + peers
        }
    }

    val onlineMachineCount = remember(allNodes) { allNodes.count { it.isOnline } }

    fun copyToClipboard(label: String, text: String) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
        onShowToast("已复制 $label")
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(c.background),
    ) {
        // 1. Minimalist Apple Header (`空间` + Integrated N-Hop Perspective Dropdown Trigger + 🔍 ⫶)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 18.dp, end = 10.dp, top = 12.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = "节点",
                    color = c.foreground,
                    fontSize = 21.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = (-0.3).sp,
                )
                if (state.hosts.isEmpty()) {
                    Text(
                        text = "直连任意 IP · 零服务端侵入",
                        color = c.dim,
                        fontSize = 11.5.sp,
                    )
                } else {
                    val canPickPerspective = perspectiveHubs.isNotEmpty()
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .then(
                                    if (activeHubNode != null) {
                                        Modifier.background(c.accent.copy(alpha = 0.13f))
                                    } else {
                                        Modifier
                                    },
                                )
                                .clickable(enabled = canPickPerspective) { scopePickerOpen = true }
                                .padding(
                                    horizontal = if (activeHubNode != null) 6.dp else 0.dp,
                                    vertical = if (activeHubNode != null) 2.dp else 1.dp,
                                ),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(3.dp),
                        ) {
                            if (activeHubNode != null && activeHubNode.hopDepth > 0) {
                                HopArrows(
                                    hopDepth = activeHubNode.hopDepth,
                                    accentColor = c.accent,
                                    sizeDp = 11f,
                                )
                            }
                            Text(
                                text = activeHubNode?.displayName ?: "全部节点",
                                color = if (activeHubNode != null) c.accent else c.muted,
                                fontSize = 12.sp,
                                fontWeight = if (activeHubNode != null) FontWeight.Medium else FontWeight.Normal,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (canPickPerspective) {
                                Icon(
                                    imageVector = Icons.Rounded.ExpandMore,
                                    contentDescription = "切换视角",
                                    tint = if (activeHubNode != null) c.accent else c.dim,
                                    modifier = Modifier.size(14.dp),
                                )
                            }
                        }
                        if (activeHubNode != null) {
                            Box(
                                modifier = Modifier
                                    .size(18.dp)
                                    .clip(CircleShape)
                                    .background(c.foreground.copy(alpha = 0.07f))
                                    .clickable { activeScope = SpaceScopeFilter.All },
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Close,
                                    contentDescription = "切回全部",
                                    tint = c.dim,
                                    modifier = Modifier.size(11.dp),
                                )
                            }
                        }
                        Text(
                            text = when {
                                activeHubNode != null -> "· ${primaryNodes.size} 台"
                                onlineMachineCount > 0 -> "· $onlineMachineCount 台就绪"
                                else -> "· 等待连接"
                            },
                            color = c.dim,
                            fontSize = 11.5.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            if (state.hosts.isNotEmpty()) {
                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(CircleShape)
                        .clickable { onOpenTopology(activeHubNode?.hostId, null) },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_topology),
                        contentDescription = "HC 网络拓扑",
                        tint = if (state.activePeerLinkCount > 0) {
                            if (state.hasExpiringPeerLink) c.working else c.done
                        } else {
                            c.muted
                        },
                        modifier = Modifier.size(18.dp),
                    )
                    if (state.activePeerLinkCount > 0) {
                        Box(
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .padding(top = 5.dp, end = 5.dp)
                                .size(6.dp)
                                .clip(CircleShape)
                                .background(if (state.hasExpiringPeerLink) c.working else c.done),
                        )
                    }
                }
                HeaderGlyphButton(
                    icon = if (searchOpen) Icons.Rounded.Close else Icons.Rounded.Search,
                    description = "搜索设备或终端",
                    active = searchOpen,
                    onClick = {
                        searchOpen = !searchOpen
                        if (!searchOpen) searchQuery = ""
                    },
                )
            }
            Box {
                HeaderGlyphButton(
                    icon = Icons.Rounded.Tune,
                    description = "摘要模型与偏好设置",
                    active = settingsSheetOpen,
                    onClick = { settingsSheetOpen = true },
                )
                if (state.hasUnseenUpdate) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(top = 6.dp, end = 6.dp)
                            .size(6.5.dp)
                            .clip(CircleShape)
                            .background(c.accent),
                    )
                }
            }
        }

        // Collapsible Live Search Bar
        AnimatedVisibility(
            visible = searchOpen,
            enter = expandVertically() + fadeIn(),
            exit = shrinkVertically() + fadeOut(),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 16.dp, bottom = 10.dp)
                    .height(38.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(c.surface)
                    .border(0.8.dp, c.border, RoundedCornerShape(10.dp))
                    .padding(horizontal = 11.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(Icons.Rounded.Search, contentDescription = null, tint = c.dim, modifier = Modifier.size(16.dp))
                Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                    if (searchQuery.isEmpty()) {
                        Text("搜索设备、跳板路径、Space 或 Agent…", color = c.dim, fontSize = 13.sp)
                    }
                    BasicTextField(
                        value = searchQuery,
                        onValueChange = { searchQuery = it },
                        singleLine = true,
                        textStyle = TextStyle(color = c.foreground, fontSize = 13.sp),
                        cursorBrush = SolidColor(c.accent),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (searchQuery.isNotEmpty()) {
                    Icon(
                        Icons.Rounded.Close,
                        contentDescription = "清除",
                        tint = c.dim,
                        modifier = Modifier
                            .size(16.dp)
                            .clickable { searchQuery = "" },
                    )
                }
            }
        }

        HorizontalDivider(thickness = 0.6.dp, color = c.border)

        // 2. True Flat Virtualized 120Hz Tree (Zero Jitter, Zero Off-Screen Frame Spikes!)
        if (state.hosts.isEmpty()) {
            EmptySpacesWelcome(onAddHost = onAddHost)
        } else if (primaryNodes.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("没有匹配的节点或终端", color = c.dim, fontSize = 13.5.sp)
            }
        } else {
            val collapsedSingleSpaces = remember { mutableStateMapOf<String, Boolean>() }
            val expandedSubSnapshot = expandedSubs.toMap()
            val collapsedSingleSnapshot = collapsedSingleSpaces.toMap()
            val flatRows = remember(
                primaryNodes,
                state.expandedMachineIds,
                state.expandedSpaceIds,
                expandedSubSnapshot,
                collapsedSingleSnapshot,
                query,
            ) {
                buildList<NodeTreeRow>(primaryNodes.size * 3) {
                    primaryNodes.forEachIndexed { idx, node ->
                        val isExpanded = query.isNotEmpty() || node.id in state.expandedMachineIds
                        val nextNode = primaryNodes.getOrNull(idx + 1)
                        val nextExpanded = nextNode?.let { query.isNotEmpty() || it.id in state.expandedMachineIds } ?: false
                        val showHairline = idx < primaryNodes.lastIndex && !isExpanded && !nextExpanded

                        add(NodeTreeRow.MachineHeader(node = node, expanded = isExpanded, showBottomHairline = showHairline))

                        if (node.pendingHostKey != null || !node.errorText.isNullOrBlank()) {
                            add(NodeTreeRow.MachineNotice(node = node))
                        }

                        if (isExpanded) {
                            if (node.spaces.isEmpty()) {
                                add(NodeTreeRow.EmptyMachine(node = node))
                            } else {
                                // Smart Space Folding: single-space nodes auto-open (and stay toggleable);
                                // multi-space nodes show compact Space overview first so expanding a busy
                                // machine never dumps dozens of terminals in one frame!
                                val isSingleSpace = node.spaces.size == 1
                                node.spaces.forEach { sp ->
                                    val spExpanded = when {
                                        query.isNotEmpty() -> true
                                        isSingleSpace -> collapsedSingleSnapshot[sp.id] != true
                                        else -> sp.id in state.expandedSpaceIds
                                    }
                                    add(
                                        NodeTreeRow.SpaceFolder(
                                            node = node,
                                            space = sp,
                                            expanded = spExpanded,
                                            isSingleSpace = isSingleSpace,
                                        ),
                                    )
                                    if (spExpanded) {
                                        val expandedLeaves = buildList<Pair<UnifiedTerminal, Boolean>> {
                                            sp.topTerminals.forEach { term ->
                                                add(term to false)
                                                if (expandedSubSnapshot[term.globalKey] == true) {
                                                    sp.subsByParentAddr[term.record.address].orEmpty().forEach { sub ->
                                                        add(sub to true)
                                                    }
                                                }
                                            }
                                        }
                                        expandedLeaves.forEachIndexed { leafIdx, (leafTerm, isSub) ->
                                            val subs = if (isSub) emptyList() else sp.subsByParentAddr[leafTerm.record.address].orEmpty()
                                            val subsOpen = !isSub && expandedSubSnapshot[leafTerm.globalKey] == true
                                            val effAttn = if (!subsOpen && subs.isNotEmpty()) {
                                                maxAttention(
                                                    leafTerm.attention,
                                                    subs.fold(EffectiveAttention.UNKNOWN) { acc, sub -> maxAttention(acc, sub.attention) },
                                                )
                                            } else {
                                                leafTerm.attention
                                            }
                                            add(
                                                NodeTreeRow.TerminalLeaf(
                                                    node = node,
                                                    space = sp,
                                                    term = leafTerm,
                                                    effectiveAttention = effAttn,
                                                    isSub = isSub,
                                                    isFirstInSpace = leafIdx == 0,
                                                    isLastInSpace = leafIdx == expandedLeaves.lastIndex,
                                                    subCount = subs.size,
                                                    subsExpanded = subsOpen,
                                                ),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            val navBarBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
            val itemFadeIn = remember { tween<Float>(durationMillis = 120) }
            val itemFadeOut = remember { tween<Float>(durationMillis = 85) }
            val itemPlacement = remember {
                spring(
                    dampingRatio = Spring.DampingRatioNoBouncy,
                    stiffness = 560f,
                    visibilityThreshold = IntOffset.VisibilityThreshold,
                )
            }

            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(top = 6.dp, bottom = navBarBottom + 96.dp),
            ) {
                items(
                    items = flatRows,
                    key = { it.key },
                    contentType = { it.contentType },
                ) { row ->
                    val rowAnimModifier = Modifier.animateItem(
                        fadeInSpec = itemFadeIn,
                        fadeOutSpec = itemFadeOut,
                        placementSpec = itemPlacement,
                    )
                    when (row) {
                        is NodeTreeRow.MachineHeader -> {
                            MachineHeaderItem(
                                node = row.node,
                                expanded = row.expanded,
                                showBottomHairline = row.showBottomHairline,
                                isProbingRtt = row.node.probeKey in state.probingRttKeys,
                                onToggleExpand = { onToggleMachineExpanded(row.node.id) },
                                onOpenActions = { actionTargetNode = row.node },
                                onProbeRtt = { onProbeMachineRtt(row.node.hostId, row.node.machineName) },
                                onOpenHostKeyPrompt = onOpenHostKeyPrompt,
                                modifier = rowAnimModifier,
                            )
                        }
                        is NodeTreeRow.MachineNotice -> {
                            MachineNoticeItem(
                                node = row.node,
                                onOpenHostKeyPrompt = onOpenHostKeyPrompt,
                                modifier = rowAnimModifier,
                            )
                        }
                        is NodeTreeRow.EmptyMachine -> {
                            EmptyMachineItem(
                                node = row.node,
                                onSpawnShell = { onSpawnShell(row.node.hostId, row.node.machineName, null) },
                                modifier = rowAnimModifier,
                            )
                        }
                        is NodeTreeRow.SpaceFolder -> {
                            SpaceFolderItem(
                                node = row.node,
                                space = row.space,
                                expanded = row.expanded,
                                onToggleExpand = {
                                    if (row.isSingleSpace) {
                                        collapsedSingleSpaces[row.space.id] = row.expanded
                                    } else {
                                        onToggleSpaceExpanded(row.space.id, row.expanded)
                                    }
                                },
                                onSpawnShell = { onSpawnShell(row.node.hostId, row.node.machineName, row.space.folder.takeIf { it.isNotBlank() }) },
                                modifier = rowAnimModifier,
                            )
                        }
                        is NodeTreeRow.TerminalLeaf -> {
                            SpaceTerminalRow(
                                item = row.term,
                                effectiveAttention = row.effectiveAttention,
                                isPinned = state.isTerminalPinned(row.term),
                                isSub = row.isSub,
                                isFirstInSpace = row.isFirstInSpace,
                                isLastInSpace = row.isLastInSpace,
                                subCount = row.subCount,
                                subsExpanded = row.subsExpanded,
                                onToggleSubs = { expandedSubs[row.term.globalKey] = !row.subsExpanded },
                                onClick = { onOpenTerminal(row.term.globalKey) },
                                onLongClick = {
                                    confirmKillKey = null
                                    actionTargetTerminal = row.term
                                },
                                modifier = rowAnimModifier,
                            )
                        }
                    }
                }
            }
        }
    }

    // ---- Machine Action Bottom Sheet (1:1 desktop `renderMachineMenu` parity) ----
    actionTargetNode?.let { initialNode ->
        val node = allNodes.find { it.id == initialNode.id } ?: initialNode
        ModalBottomSheet(
            onDismissRequest = { actionTargetNode = null },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = c.popover,
            contentColor = c.foreground,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 18.dp, end = 18.dp, bottom = 28.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                // Header: Title + Online Dot + Hop Badge + Route/Endpoint + RTT
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(node.displayName, color = c.foreground, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(if (node.isOnline) c.done else c.dim),
                    )
                    Text(
                        text = when (node.hopChain.size) {
                            0 -> "直连入口"
                            1 -> "1 跳联邦"
                            else -> "${node.hopChain.size} 跳借道"
                        },
                        color = c.dim,
                        fontSize = 11.sp,
                        modifier = Modifier
                            .clip(RoundedCornerShape(5.dp))
                            .background(c.surface)
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                    Spacer(Modifier.weight(1f))
                    node.rttMs?.let { ms ->
                        Text(
                            text = "${ms}ms",
                            color = if (ms >= 200L) c.blocked else c.dim,
                            fontSize = 11.5.sp,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                }
                Text(
                    text = if (node.hopChain.isNotEmpty()) {
                        "↳ ${node.hopChain.joinToString(" › ")} · ${node.endpoint}"
                    } else {
                        node.endpoint
                    },
                    color = c.dim,
                    fontSize = 11.5.sp,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )

                Spacer(Modifier.height(8.dp))
                HorizontalDivider(thickness = 0.6.dp, color = c.border)
                Spacer(Modifier.height(6.dp))

                // 5-Choice Desktop Device Icon Picker (LOCAL / LAN / VLAN / VPS / RELAY)
                Text("设备图标", color = c.dim, fontSize = 11.sp, fontWeight = FontWeight.Medium)
                Spacer(Modifier.height(4.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    DeviceKind.entries.forEach { k ->
                        val selected = node.kind == k
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(10.dp))
                                .background(if (selected) c.accent.copy(alpha = 0.14f) else c.surface)
                                .border(
                                    width = if (selected) 1.dp else 0.6.dp,
                                    color = if (selected) c.accent.copy(alpha = 0.55f) else c.border,
                                    shape = RoundedCornerShape(10.dp),
                                )
                                .clickable {
                                    onSetMachineKind(node.id, if (k == node.defaultKind) null else k.id)
                                }
                                .padding(vertical = 8.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Icon(
                                painter = painterResource(k.iconRes),
                                contentDescription = k.label,
                                tint = if (selected) c.accent else c.muted,
                                modifier = Modifier.size(17.dp),
                            )
                            Text(
                                text = k.label,
                                color = if (selected) c.accent else c.dim,
                                fontSize = 9.5.sp,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                            )
                        }
                    }
                }

                Spacer(Modifier.height(8.dp))
                HorizontalDivider(thickness = 0.6.dp, color = c.border)
                Spacer(Modifier.height(4.dp))

                if (node.isOnline) {
                    SheetActionRow(Icons.Rounded.Terminal, "在此节点新建终端", c.foreground) {
                        actionTargetNode = null
                        onSpawnShell(node.hostId, node.machineName, null)
                    }
                    SheetActionRow(Icons.Rounded.Hub, "HC 拓扑 / 反向发现…", c.accent) {
                        actionTargetNode = null
                        onOpenTopology(node.hostId, node.machineName ?: "local")
                    }
                    SheetActionRow(Icons.Rounded.Speed, "立即测速 (Core RPC)", c.foreground) {
                        actionTargetNode = null
                        onProbeMachineRtt(node.hostId, node.machineName)
                    }
                }
                val hubScope = SpaceScopeFilter.Hub(node.id)
                val inHubScope = activeScope == hubScope
                if (allNodes.size >= 2) {
                    SheetActionRow(
                        Icons.Rounded.Hub,
                        if (inHubScope) "切回全部节点视角" else "聚焦 ${node.displayName} 一级视角",
                        c.foreground,
                    ) {
                        activeScope = if (inHubScope) SpaceScopeFilter.All else hubScope
                        actionTargetNode = null
                    }
                }
                SheetActionRow(
                    Icons.Rounded.PushPin,
                    if (node.isPinned) "取消置顶设备" else "置顶到列表顶部",
                    if (node.isPinned) c.accent else c.foreground,
                ) {
                    onToggleMachinePinned(node.id)
                    actionTargetNode = null
                }
                if (node.endpoint.isNotBlank()) {
                    SheetActionRow(Icons.Rounded.ContentCopy, "复制连接地址", c.foreground) {
                        copyToClipboard("地址", node.endpoint)
                        actionTargetNode = null
                    }
                }
                if (node.hasCustomProfile) {
                    SheetActionRow(Icons.Rounded.RestartAlt, "恢复默认图标与排序", c.muted) {
                        onResetMachineProfile(node.id)
                        actionTargetNode = null
                    }
                }
                if (node.machineName == null) {
                    HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp), thickness = 0.6.dp, color = c.border)
                    if (node.isOnline) {
                        val isRediscovering = node.hostId in state.rediscoveringHostIds
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .clickable(enabled = !isRediscovering) {
                                    actionTargetNode = null
                                    onRediscoverDownstream(node.hostId)
                                }
                                .padding(horizontal = 8.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_relay),
                                contentDescription = null,
                                tint = c.accent,
                                modifier = Modifier.size(18.dp),
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = if (isRediscovering) "正在重发现下游服务器…" else "重新发现下游服务器",
                                    color = c.foreground,
                                    fontSize = 14.sp,
                                )
                                Text(
                                    text = "清空此 0 级机旧借道并重新扫描一级节点",
                                    color = c.dim,
                                    fontSize = 11.sp,
                                )
                            }
                            if (isRediscovering) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(14.dp),
                                    strokeWidth = 1.6.dp,
                                    color = c.accent,
                                )
                            }
                        }
                    }
                    SheetActionRow(Icons.Rounded.Refresh, "重新建立 SSH 连接", c.foreground) {
                        actionTargetNode = null
                        onReconnectHost(node.hostId)
                    }
                    SheetActionRow(Icons.Rounded.Edit, "编辑 IP 与认证配置", c.foreground) {
                        actionTargetNode = null
                        onEditHost(node.hostSnapshot.config)
                    }
                    SheetActionRow(
                        Icons.Rounded.DeleteOutline,
                        "移除此节点",
                        c.blocked,
                    ) {
                        actionTargetNode = null
                        onDeleteHost(node.hostId)
                    }
                }
            }
        }
    }

    // ---- Terminal / Sub-Agent Long-Press Action Sheet (aligned with desktop `paneMenu` / `renderSubMenu`) ----
    actionTargetTerminal?.let { initialTerm ->
        val term = state.terminals.find { it.globalKey == initialTerm.globalKey } ?: initialTerm
        val isPinned = state.isTerminalPinned(term)
        val isDone = term.attention == EffectiveAttention.DONE
        val isArmedKill = confirmKillKey == term.globalKey
        ModalBottomSheet(
            onDismissRequest = {
                actionTargetTerminal = null
                confirmKillKey = null
            },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = c.popover,
            contentColor = c.foreground,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 18.dp, end = 18.dp, bottom = 28.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = term.displayName,
                        color = c.foreground,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = term.record.programName,
                        color = c.dim,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier
                            .clip(RoundedCornerShape(5.dp))
                            .background(c.surface)
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                }
                Text(
                    text = listOfNotNull(
                        term.locationLabel.takeIf { it.isNotBlank() },
                        term.record.address,
                        term.record.effectiveCwd.takeIf { it.isNotBlank() },
                    ).joinToString(" · "),
                    color = c.dim,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )

                Spacer(Modifier.height(8.dp))
                HorizontalDivider(thickness = 0.6.dp, color = c.border)
                Spacer(Modifier.height(4.dp))

                SheetActionRow(Icons.Rounded.Terminal, "打开实时终端", c.foreground) {
                    actionTargetTerminal = null
                    confirmKillKey = null
                    onOpenTerminal(term.globalKey)
                }
                SheetDrawableActionRow(R.drawable.ic_timeline, "查看会话脉络", c.accent) {
                    actionTargetTerminal = null
                    confirmKillKey = null
                    onInspectTimeline(term)
                }
                SheetActionRow(
                    Icons.Rounded.PushPin,
                    if (isPinned) "取消置顶（同步电脑）" else "置顶到近期顶部（同步电脑）",
                    if (isPinned) c.accent else c.foreground,
                ) {
                    onTogglePinTerminal(term.globalKey)
                    actionTargetTerminal = null
                    confirmKillKey = null
                }
                if (isDone) {
                    SheetActionRow(Icons.Rounded.Check, "标记已处理（同步电脑）", c.done) {
                        onDismissDone(term.globalKey)
                        actionTargetTerminal = null
                        confirmKillKey = null
                    }
                }
                if (term.record.effectiveCwd.isNotBlank()) {
                    SheetActionRow(Icons.Rounded.ContentCopy, "复制工作目录", c.foreground) {
                        copyToClipboard("路径", term.record.effectiveCwd)
                        actionTargetTerminal = null
                        confirmKillKey = null
                    }
                }
                HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp), thickness = 0.6.dp, color = c.border)
                SheetActionRow(Icons.Rounded.StopCircle, "发送中断 (Ctrl+C)", c.working) {
                    onInterruptTerminal(term.globalKey)
                    actionTargetTerminal = null
                    confirmKillKey = null
                }
                SheetActionRow(
                    Icons.Rounded.DeleteOutline,
                    if (isArmedKill) "再次点击确认结束 ${term.displayName}" else "结束终端",
                    c.blocked,
                ) {
                    if (isArmedKill) {
                        onKillTerminal(term.globalKey)
                        actionTargetTerminal = null
                        confirmKillKey = null
                    } else {
                        confirmKillKey = term.globalKey
                    }
                }
            }
        }
    }

    // ---- Apple N-Hop Perspective Tree Dropdown Sheet (`选择视角`) ----
    if (scopePickerOpen) {
        val totalVisibleCount = remember(allNodes) {
            allNodes.count { it.isOnline || it.isConnecting || it.pendingHostKey != null || it.machineName == null }
        }
        ModalBottomSheet(
            onDismissRequest = { scopePickerOpen = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = c.popover,
            contentColor = c.foreground,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 18.dp, end = 18.dp, bottom = 26.dp),
            ) {
                Text("选择视角", color = c.foreground, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(2.dp))
                Text("选定任意枢纽节点后，仅展示该节点与它的直接下一跳设备", color = c.dim, fontSize = 11.5.sp)
                Spacer(Modifier.height(10.dp))
                HorizontalDivider(thickness = 0.6.dp, color = c.border)
                Spacer(Modifier.height(6.dp))

                // Option 0: All Devices
                val allSelected = activeHubNode == null
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(if (allSelected) c.selected else Color.Transparent)
                        .clickable {
                            activeScope = SpaceScopeFilter.All
                            scopePickerOpen = false
                        }
                        .padding(horizontal = 10.dp, vertical = 11.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Box(modifier = Modifier.width(18.dp), contentAlignment = Alignment.Center) {
                        if (allSelected) {
                            Icon(Icons.Rounded.Check, contentDescription = null, tint = c.accent, modifier = Modifier.size(16.dp))
                        }
                    }
                    Text(
                        text = "全部节点",
                        color = if (allSelected) c.foreground else c.muted,
                        fontSize = 14.sp,
                        fontWeight = if (allSelected) FontWeight.Medium else FontWeight.Normal,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = totalVisibleCount.toString(),
                        color = c.dim,
                        fontSize = 12.sp,
                        fontFamily = FontFamily.Monospace,
                    )
                }

                if (perspectiveHubs.isNotEmpty()) {
                    HorizontalDivider(modifier = Modifier.padding(vertical = 6.dp), thickness = 0.6.dp, color = c.border)
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 360.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        itemsIndexed(perspectiveHubs, key = { _, h -> h.node.id }) { _, entry ->
                            val node = entry.node
                            val selected = activeHubNode?.id == node.id
                            val indentDp = (entry.depth.coerceAtMost(4) * 16).dp
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(if (selected) c.selected else Color.Transparent)
                                    .clickable {
                                        activeScope = SpaceScopeFilter.Hub(node.id)
                                        scopePickerOpen = false
                                    }
                                    .padding(horizontal = 10.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Box(modifier = Modifier.width(18.dp), contentAlignment = Alignment.Center) {
                                    if (selected) {
                                        Icon(Icons.Rounded.Check, contentDescription = null, tint = c.accent, modifier = Modifier.size(16.dp))
                                    }
                                }
                                if (indentDp > 0.dp) {
                                    Spacer(Modifier.width(indentDp))
                                }
                                if (entry.depth > 0) {
                                    HopArrows(
                                        hopDepth = entry.depth,
                                        accentColor = if (selected) c.accent else c.dim,
                                        sizeDp = 11.5f,
                                    )
                                }
                                Icon(
                                    painter = painterResource(node.kind.iconRes),
                                    contentDescription = null,
                                    tint = if (selected) c.foreground else c.muted,
                                    modifier = Modifier.size(16.dp),
                                )
                                Text(
                                    text = node.displayName,
                                    color = if (selected) c.foreground else c.muted,
                                    fontSize = 14.sp,
                                    fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                Text(
                                    text = if (node.hopDepth == 0) "入口" else "${node.hopDepth} 跳",
                                    color = c.dim,
                                    fontSize = 10.5.sp,
                                    fontFamily = FontFamily.Monospace,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(5.dp))
                                        .background(c.surface)
                                        .padding(horizontal = 5.dp, vertical = 1.5.dp),
                                )
                                Text(
                                    text = entry.layerCount.toString(),
                                    color = c.dim,
                                    fontSize = 12.sp,
                                    fontFamily = FontFamily.Monospace,
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    // ---- Minimalist Obsidian Settings & Summary Model Sheet (⚙) ----
    if (settingsSheetOpen) {
        val activeModel = state.activeSummaryModel
        ModalBottomSheet(
            onDismissRequest = { settingsSheetOpen = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = c.popover,
            contentColor = c.foreground,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 18.dp, end = 18.dp, bottom = 28.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text("偏好设置", color = c.foreground, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(6.dp))

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .clickable {
                            settingsSheetOpen = false
                            modelPickerOpen = true
                            if (state.discoveredModels.isEmpty() && !state.scanningModels) {
                                onRescanSummaryModels()
                            }
                        }
                        .padding(horizontal = 8.dp, vertical = 11.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Icon(Icons.Rounded.AutoAwesome, contentDescription = null, tint = c.muted, modifier = Modifier.size(19.dp))
                    Text("摘要模型", color = c.foreground, fontSize = 14.sp)
                    Spacer(Modifier.weight(1f))
                    if (state.scanningModels && activeModel == null) {
                        CircularProgressIndicator(modifier = Modifier.size(12.dp), strokeWidth = 1.5.dp, color = c.dim)
                        Text("扫描中…", color = c.dim, fontSize = 12.sp)
                    } else {
                        Text(
                            text = activeModel?.compactLabel ?: "未发现模型",
                            color = c.dim,
                            fontSize = 12.sp,
                            fontFamily = FontFamily.Monospace,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                    }
                    Icon(Icons.Rounded.ChevronRight, contentDescription = null, tint = c.dim, modifier = Modifier.size(16.dp))
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .clickable {
                            settingsSheetOpen = false
                            onRefreshAllSummaries()
                        }
                        .padding(horizontal = 8.dp, vertical = 11.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Icon(Icons.Rounded.Refresh, contentDescription = null, tint = c.muted, modifier = Modifier.size(19.dp))
                    Text("刷新全部摘要", color = c.foreground, fontSize = 14.sp, modifier = Modifier.weight(1f))
                    Text(
                        text = if (state.cardSummaries.isNotEmpty()) "${state.cardSummaries.size} 条" else "待生成",
                        color = c.dim,
                        fontSize = 12.sp,
                        fontFamily = FontFamily.Monospace,
                    )
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .clickable { onRescanSummaryModels() }
                        .padding(horizontal = 8.dp, vertical = 11.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Icon(Icons.Rounded.Hub, contentDescription = null, tint = c.muted, modifier = Modifier.size(19.dp))
                    Text("扫描设备模型", color = c.foreground, fontSize = 14.sp, modifier = Modifier.weight(1f))
                    if (state.scanningModels) {
                        CircularProgressIndicator(modifier = Modifier.size(12.dp), strokeWidth = 1.5.dp, color = c.dim)
                    } else {
                        Text(
                            text = "${state.discoveredModels.size} 个",
                            color = c.dim,
                            fontSize = 12.sp,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                }

                val targetRediscoverHostId = activeHubNode?.hostId
                val isRediscoveringAny = if (targetRediscoverHostId != null) {
                    targetRediscoverHostId in state.rediscoveringHostIds
                } else {
                    state.rediscoveringHostIds.isNotEmpty()
                }
                val rediscoverScopeLabel = if (targetRediscoverHostId != null) {
                    state.hosts.find { it.config.id == targetRediscoverHostId }?.config?.displayTitle ?: "当前入口"
                } else {
                    "${state.onlineHostCount} 台入口"
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .clickable(enabled = !isRediscoveringAny) {
                            settingsSheetOpen = false
                            onRediscoverDownstream(targetRediscoverHostId)
                        }
                        .padding(horizontal = 8.dp, vertical = 11.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_relay),
                        contentDescription = null,
                        tint = c.muted,
                        modifier = Modifier.size(19.dp),
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text("重新发现下游服务器", color = c.foreground, fontSize = 14.sp)
                        Text("清空 0 级机旧借道并重扫下游", color = c.dim, fontSize = 11.sp)
                    }
                    if (isRediscoveringAny) {
                        CircularProgressIndicator(modifier = Modifier.size(12.dp), strokeWidth = 1.5.dp, color = c.accent)
                    } else {
                        Text(
                            text = rediscoverScopeLabel,
                            color = c.dim,
                            fontSize = 12.sp,
                            fontFamily = FontFamily.Monospace,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                HorizontalDivider(modifier = Modifier.padding(vertical = 6.dp), thickness = 0.6.dp, color = c.border)

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .clickable { onToggleTheme() }
                        .padding(horizontal = 8.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Icon(
                        if (state.darkTheme) Icons.Rounded.DarkMode else Icons.Rounded.LightMode,
                        contentDescription = null,
                        tint = c.muted,
                        modifier = Modifier.size(19.dp),
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text("深色黑曜石主题", color = c.foreground, fontSize = 14.sp)
                        Text(if (state.darkTheme) "Obsidian Dark" else "Coastal Linen Light", color = c.dim, fontSize = 11.5.sp)
                    }
                    Switch(
                        checked = state.darkTheme,
                        onCheckedChange = { onToggleTheme() },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = Color.White,
                            checkedTrackColor = c.accent,
                        ),
                    )
                }

                SheetActionRow(Icons.Rounded.Key, "查看 / 复制本机 Ed25519 公钥", c.foreground) {
                    settingsSheetOpen = false
                    onOpenDeviceKey()
                }

                HorizontalDivider(modifier = Modifier.padding(vertical = 6.dp), thickness = 0.6.dp, color = c.border)

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .clickable {
                            settingsSheetOpen = false
                            onCheckUpdate()
                        }
                        .padding(horizontal = 8.dp, vertical = 11.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Icon(
                        Icons.Rounded.SystemUpdate,
                        contentDescription = null,
                        tint = if (state.hasUnseenUpdate) c.accent else c.muted,
                        modifier = Modifier.size(19.dp),
                    )
                    Text("检查更新", color = c.foreground, fontSize = 14.sp, modifier = Modifier.weight(1f))
                    when (val upd = state.updateState) {
                        is UpdateUiState.Checking -> {
                            CircularProgressIndicator(modifier = Modifier.size(12.dp), strokeWidth = 1.5.dp, color = c.dim)
                            Text("检查中…", color = c.dim, fontSize = 12.sp)
                        }
                        is UpdateUiState.Available,
                        is UpdateUiState.Downloading,
                        is UpdateUiState.ReadyToInstall,
                        -> {
                            val tag = upd.activeManifest?.displayTag.orEmpty()
                            Text(
                                text = "发现 $tag",
                                color = c.accent,
                                fontSize = 12.sp,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Medium,
                            )
                        }
                        else -> {
                            Text(
                                text = "v${BuildConfig.VERSION_NAME}",
                                color = c.dim,
                                fontSize = 12.sp,
                                fontFamily = FontFamily.Monospace,
                            )
                        }
                    }
                    Icon(Icons.Rounded.ChevronRight, contentDescription = null, tint = c.dim, modifier = Modifier.size(16.dp))
                }
            }
        }
    }

    // ---- Flat Anytime-Style Remote Summary Model Picker Sheet ----
    if (modelPickerOpen) {
        val activeModel = state.activeSummaryModel
        val groupedByDevice = remember(state.discoveredModels) {
            state.discoveredModels.groupBy { "${it.sourceHostId}::${it.sourceMachine ?: "_local"}" }
                .values
                .toList()
        }
        ModalBottomSheet(
            onDismissRequest = { modelPickerOpen = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = c.popover,
            contentColor = c.foreground,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 18.dp, end = 18.dp, bottom = 26.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("摘要模型", color = c.foreground, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                            Text("models.json", color = c.dim, fontSize = 11.5.sp, fontFamily = FontFamily.Monospace)
                        }
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = "摘要在模型所属设备侧执行 · 密钥不落手机",
                            color = c.dim,
                            fontSize = 11.5.sp,
                        )
                    }
                    Box(
                        modifier = Modifier
                            .size(34.dp)
                            .clip(CircleShape)
                            .clickable(enabled = !state.scanningModels) { onRescanSummaryModels() },
                        contentAlignment = Alignment.Center,
                    ) {
                        if (state.scanningModels) {
                            CircularProgressIndicator(modifier = Modifier.size(15.dp), strokeWidth = 1.6.dp, color = c.accent)
                        } else {
                            Icon(Icons.Rounded.Refresh, contentDescription = "重新扫描", tint = c.muted, modifier = Modifier.size(18.dp))
                        }
                    }
                }

                Spacer(Modifier.height(10.dp))
                HorizontalDivider(thickness = 0.6.dp, color = c.border)

                if (groupedByDevice.isEmpty()) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 32.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = if (state.scanningModels) "正在扫描已连设备的 models.json…" else "未在已连设备发现可用模型",
                            color = c.muted,
                            fontSize = 13.5.sp,
                        )
                        Text(
                            text = "检查设备是否存在 ~/.pi/agent/models.json",
                            color = c.dim,
                            fontSize = 11.5.sp,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 420.dp),
                        contentPadding = PaddingValues(vertical = 8.dp),
                    ) {
                        groupedByDevice.forEachIndexed { groupIdx, models ->
                            val sample = models.first()
                            item(key = "hdr-${sample.sourceHostId}-${sample.sourceMachine ?: "local"}") {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(
                                            start = 8.dp,
                                            end = 8.dp,
                                            top = if (groupIdx == 0) 4.dp else 14.dp,
                                            bottom = 4.dp,
                                        ),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Text(
                                        text = sample.sourceLabel,
                                        color = c.dim,
                                        fontSize = 11.5.sp,
                                        fontWeight = FontWeight.Medium,
                                        fontFamily = FontFamily.Monospace,
                                    )
                                    Text(
                                        text = if (sample.isDirectHost) "直连" else "联邦",
                                        color = c.dim.copy(alpha = 0.72f),
                                        fontSize = 10.5.sp,
                                    )
                                    Spacer(Modifier.weight(1f))
                                    Text(
                                        text = "${models.size}",
                                        color = c.dim.copy(alpha = 0.75f),
                                        fontSize = 11.sp,
                                        fontFamily = FontFamily.Monospace,
                                    )
                                }
                            }
                            itemsIndexed(models, key = { _, m -> m.key }) { _, model ->
                                val selected = activeModel?.key == model.key
                                SummaryModelRow(
                                    model = model,
                                    selected = selected,
                                    onClick = {
                                        onSelectSummaryModel(model.key)
                                        modelPickerOpen = false
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MachineHeaderItem(
    node: MachineNode,
    expanded: Boolean,
    showBottomHairline: Boolean,
    isProbingRtt: Boolean,
    onToggleExpand: () -> Unit,
    onOpenActions: () -> Unit,
    onProbeRtt: () -> Unit,
    onOpenHostKeyPrompt: (PendingHostKeyPrompt) -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = LocalAnywhereColors.current
    val dotColor = when {
        node.pendingHostKey != null || node.errorText != null -> c.blocked
        node.isConnecting -> c.working
        node.isOnline -> c.done
        else -> c.dim
    }
    // Constant-height divider fading smoothly via graphicsLayer -> 0.00px vertical shift on tap!
    val dividerAlpha by animateFloatAsState(
        targetValue = if (showBottomHairline) 1f else 0f,
        animationSpec = tween(durationMillis = 130),
        label = "machine-divider-alpha",
    )

    val calmOfflineAlpha = if (!node.isOnline && !node.isConnecting && node.pendingHostKey == null && !expanded) 0.68f else 1f
    val isReverseVisual = node.scopeMeta.isReverse || node.isInboundReverse
    val avatarIconRes = if (isReverseVisual) R.drawable.ic_reverse_relay else node.kind.iconRes
    val reverseAccent = if (node.scopeMeta.isLocalOwned) c.done else c.cyan
    val dedupForwardEndpoint = node.endpoint.takeUnless { it.equals(node.displayName, ignoreCase = true) }.orEmpty()

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp)
            .graphicsLayer { alpha = calmOfflineAlpha },
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .combinedClickable(
                    onClick = {
                        if (node.pendingHostKey != null) {
                            onOpenHostKeyPrompt(node.pendingHostKey)
                        } else if (node.spaces.isEmpty() && node.machineName == null && !node.isOnline) {
                            onOpenActions()
                        } else {
                            onToggleExpand()
                        }
                    },
                    onLongClick = onOpenActions,
                )
                .padding(horizontal = 10.dp, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(13.dp),
        ) {
            DeviceAvatar(
                iconRes = avatarIconRes,
                contentDescription = if (isReverseVisual) "REVERSE" else node.kind.label,
                expanded = expanded,
                isConnecting = node.isConnecting,
                dotColor = dotColor,
            )

            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.5.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = node.displayName,
                        color = if (expanded) c.foreground else c.foreground.copy(alpha = 0.94f),
                        fontSize = 15.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        letterSpacing = (-0.2).sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (node.isPinned) {
                        Icon(
                            imageVector = Icons.Rounded.PushPin,
                            contentDescription = "已置顶",
                            tint = c.accent.copy(alpha = 0.8f),
                            modifier = Modifier.size(11.dp),
                        )
                    }
                }

                when {
                    node.scopeMeta.isReverse -> {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_reverse_hop),
                                contentDescription = null,
                                tint = reverseAccent.copy(alpha = 0.92f),
                                modifier = Modifier.size(11.5.dp),
                            )
                            Text(
                                text = buildAnnotatedString {
                                    withStyle(SpanStyle(color = c.muted)) {
                                        append(node.scopeMeta.viaAnchor)
                                    }
                                    if (node.scopeMeta.detailText.isNotBlank()) {
                                        withStyle(SpanStyle(color = c.dim.copy(alpha = 0.55f))) {
                                            append(" · ")
                                        }
                                        withStyle(SpanStyle(color = c.dim)) {
                                            append(node.scopeMeta.detailText)
                                        }
                                    }
                                },
                                fontSize = 11.5.sp,
                                fontFamily = FontFamily.Monospace,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                            if (node.isOnline) {
                                ClickableRttReadout(
                                    rttMs = node.rttMs,
                                    probing = isProbingRtt,
                                    onClick = onProbeRtt,
                                )
                            }
                        }
                    }
                    node.hopChain.isEmpty() -> {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = buildAnnotatedString {
                                    if (node.scopeMeta.diffAlias) {
                                        withStyle(SpanStyle(color = c.muted)) {
                                            append(node.scopeMeta.remoteAlias)
                                        }
                                        withStyle(SpanStyle(color = c.dim.copy(alpha = 0.55f))) {
                                            append(" · ")
                                        }
                                    }
                                    withStyle(SpanStyle(color = c.dim)) {
                                        append(node.endpoint)
                                    }
                                },
                                fontSize = 11.5.sp,
                                fontFamily = FontFamily.Monospace,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                            if (node.isOnline) {
                                ClickableRttReadout(
                                    rttMs = node.rttMs,
                                    probing = isProbingRtt,
                                    onClick = onProbeRtt,
                                )
                            }
                        }
                    }
                    node.hopChain.size == 1 -> {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            HopArrows(hopDepth = 1, accentColor = c.dim.copy(alpha = 0.88f))
                            Text(
                                text = buildAnnotatedString {
                                    if (node.scopeMeta.diffAlias) {
                                        withStyle(SpanStyle(color = c.muted)) {
                                            append(node.scopeMeta.remoteAlias)
                                        }
                                        withStyle(SpanStyle(color = c.dim.copy(alpha = 0.55f))) {
                                            append(" · ")
                                        }
                                    }
                                    withStyle(SpanStyle(color = c.muted.copy(alpha = 0.85f))) {
                                        append(node.hopChain[0])
                                    }
                                    if (dedupForwardEndpoint.isNotBlank()) {
                                        withStyle(SpanStyle(color = c.dim.copy(alpha = 0.55f))) {
                                            append(" · ")
                                        }
                                        withStyle(SpanStyle(color = c.dim)) {
                                            append(dedupForwardEndpoint)
                                        }
                                    }
                                },
                                fontSize = 11.5.sp,
                                fontFamily = FontFamily.Monospace,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                            if (node.isOnline) {
                                ClickableRttReadout(
                                    rttMs = node.rttMs,
                                    probing = isProbingRtt,
                                    onClick = onProbeRtt,
                                )
                            }
                        }
                    }
                    else -> {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            HopArrows(hopDepth = node.hopChain.size, accentColor = c.accent.copy(alpha = 0.86f))
                            Text(
                                text = buildAnnotatedString {
                                    node.hopChain.forEachIndexed { i, hop ->
                                        val isLastHop = i == node.hopChain.lastIndex
                                        withStyle(
                                            SpanStyle(
                                                color = if (isLastHop) c.muted else c.dim,
                                                fontWeight = if (isLastHop) FontWeight.Medium else FontWeight.Normal,
                                            ),
                                        ) {
                                            append(hop)
                                        }
                                        if (!isLastHop) {
                                            withStyle(SpanStyle(color = c.accent.copy(alpha = 0.72f))) {
                                                append(" › ")
                                            }
                                        }
                                    }
                                },
                                fontSize = 11.5.sp,
                                fontFamily = FontFamily.Monospace,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (node.endpoint.isNotBlank() || node.isOnline) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.padding(start = 2.dp),
                            ) {
                                if (node.endpoint.isNotBlank()) {
                                    Text(
                                        text = node.endpoint,
                                        color = c.dim.copy(alpha = 0.80f),
                                        fontSize = 10.5.sp,
                                        fontFamily = FontFamily.Monospace,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f, fill = false),
                                    )
                                }
                                if (node.isOnline) {
                                    ClickableRttReadout(
                                        rttMs = node.rttMs,
                                        probing = isProbingRtt,
                                        onClick = onProbeRtt,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            if (!expanded) {
                AttentionStatusCue(attention = node.bubbledAttention)
            } else {
                Box(
                    modifier = Modifier
                        .size(28.dp)
                        .clip(CircleShape)
                        .clickable { onOpenActions() },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Rounded.MoreHoriz, contentDescription = "节点操作", tint = c.dim, modifier = Modifier.size(17.dp))
                }
            }

            if (node.totalTerminals > 0) {
                Text(
                    text = node.totalTerminals.toString(),
                    color = c.dim,
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace,
                )
            }

            Icon(
                imageVector = if (expanded) Icons.Rounded.ExpandMore else Icons.Rounded.ChevronRight,
                contentDescription = null,
                tint = c.dim.copy(alpha = 0.75f),
                modifier = Modifier.size(17.dp),
            )
        }

        // Always-present 0.6dp hairline so toggling expansion NEVER shifts row coordinates!
        HorizontalDivider(
            modifier = Modifier
                .padding(horizontal = 6.dp)
                .graphicsLayer { alpha = dividerAlpha },
            thickness = 0.6.dp,
            color = c.border,
        )
    }
}

@Composable
private fun MachineNoticeItem(
    node: MachineNode,
    onOpenHostKeyPrompt: (PendingHostKeyPrompt) -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = LocalAnywhereColors.current
    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp),
    ) {
        node.pendingHostKey?.let { prompt ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 4.dp)
                    .clip(RoundedCornerShape(9.dp))
                    .background(c.blocked.copy(alpha = 0.12f))
                    .border(0.8.dp, c.blocked.copy(alpha = 0.32f), RoundedCornerShape(9.dp))
                    .clickable { onOpenHostKeyPrompt(prompt) }
                    .padding(horizontal = 11.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(Icons.Rounded.Security, contentDescription = null, tint = c.blocked, modifier = Modifier.size(15.dp))
                Text(
                    text = if (prompt.isMismatch) "SSH 节点指纹已变化 · 点击核对" else "首次连接：点击信任节点指纹",
                    color = c.blocked,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                )
            }
        } ?: node.errorText?.takeIf { it.isNotBlank() }?.let { err ->
            Text(
                text = err,
                color = c.blocked.copy(alpha = 0.9f),
                fontSize = 11.5.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp),
            )
        }
    }
}

@Composable
private fun EmptyMachineItem(
    node: MachineNode,
    onSpawnShell: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = LocalAnywhereColors.current
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(start = 42.dp, end = 22.dp, top = 4.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = if (node.isOnline) "暂无运行中的终端" else "等待连接恢复…",
            color = c.dim,
            fontSize = 12.sp,
        )
        if (node.isOnline) {
            Text(
                text = "+ 新建终端",
                color = c.accent,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .clickable { onSpawnShell() }
                    .padding(horizontal = 6.dp, vertical = 3.dp),
            )
        }
    }
}

@Composable
private fun SpaceFolderItem(
    node: MachineNode,
    space: SpaceGroup,
    expanded: Boolean,
    onToggleExpand: () -> Unit,
    onSpawnShell: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = LocalAnywhereColors.current
    val spDotColor = remember(space.id, c.isDark) { senderTone(space.id, c.isDark) }
    val spCount = space.topTerminals.size + space.subsByParentAddr.values.sumOf { it.size }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(start = 26.dp, end = 14.dp)
            .clip(RoundedCornerShape(8.dp))
            .clickable { onToggleExpand() }
            .padding(start = 8.dp, end = 4.dp, top = 7.dp, bottom = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            modifier = Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(spDotColor.copy(alpha = 0.85f)),
        )
        Text(
            text = space.name,
            color = if (expanded) c.foreground.copy(alpha = 0.88f) else c.muted,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (!expanded) {
            AttentionStatusCue(attention = space.bubbledAttention)
        }
        if (node.isOnline) {
            Box(
                modifier = Modifier
                    .size(24.dp)
                    .clip(CircleShape)
                    .clickable { onSpawnShell() },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.Add,
                    contentDescription = "在 ${space.name} 新建终端",
                    tint = c.dim,
                    modifier = Modifier.size(15.dp),
                )
            }
        }
        Text(
            text = spCount.toString(),
            color = c.dim,
            fontSize = 11.5.sp,
            fontFamily = FontFamily.Monospace,
        )
        Icon(
            imageVector = if (expanded) Icons.Rounded.ExpandMore else Icons.Rounded.ChevronRight,
            contentDescription = null,
            tint = c.dim.copy(alpha = 0.65f),
            modifier = Modifier.size(15.dp),
        )
    }
}

/**
 * Apple Contacts-inspired 42dp squircle device avatar with specular smoked-glass finish,
 * prominent 22dp monochrome semantic glyph, and clean lower-right cutout status pip.
 */
@Composable
private fun DeviceAvatar(
    iconRes: Int,
    contentDescription: String,
    expanded: Boolean,
    isConnecting: Boolean,
    dotColor: Color,
) {
    val c = LocalAnywhereColors.current
    val squircle = RoundedCornerShape(13.dp)
    val fill = remember(c.isDark, expanded) {
        if (c.isDark) {
            if (expanded) {
                Brush.verticalGradient(listOf(Color(0xFF282D38), Color(0xFF1D212A)))
            } else {
                Brush.verticalGradient(listOf(Color(0xFF1E222B), Color(0xFF15181F)))
            }
        } else {
            if (expanded) {
                Brush.verticalGradient(listOf(Color(0xFFFFFFFF), Color(0xFFEBE7DF)))
            } else {
                Brush.verticalGradient(listOf(Color(0xFFFCF9F4), Color(0xFFF1EDE6)))
            }
        }
    }
    val rim = remember(c.isDark, expanded) {
        if (c.isDark) {
            Brush.verticalGradient(
                0.0f to Color.White.copy(alpha = if (expanded) 0.22f else 0.14f),
                0.5f to Color.White.copy(alpha = 0.05f),
                1.0f to Color.White.copy(alpha = 0.02f),
            )
        } else {
            Brush.verticalGradient(
                0.0f to Color.White,
                1.0f to Color.Black.copy(alpha = if (expanded) 0.11f else 0.08f),
            )
        }
    }

    Box(modifier = Modifier.size(42.dp)) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .clip(squircle)
                .background(fill)
                .border(0.75.dp, rim, squircle),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painter = painterResource(iconRes),
                contentDescription = contentDescription,
                tint = if (expanded) c.foreground else c.foreground.copy(alpha = 0.80f),
                modifier = Modifier.size(22.dp),
            )
        }

        // Bottom-right Apple-style cutout status indicator
        if (isConnecting) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .size(13.dp)
                    .clip(CircleShape)
                    .background(c.background),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(9.dp),
                    strokeWidth = 1.4.dp,
                    color = c.working,
                )
            }
        } else {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .size(10.dp)
                    .clip(CircleShape)
                    .background(dotColor)
                    .border(2.dp, c.background, CircleShape),
            )
        }
    }
}

/**
 * Renders N curved elbow arrows (`↳`, `↳↳`, `↳↳↳`, or `↳×N` when N >= 5) with progressive
 * intensity so hop depth is recognized pre-attentively at a glance.
 */
@Composable
private fun HopArrows(
    hopDepth: Int,
    accentColor: Color,
    sizeDp: Float = 12f,
) {
    val c = LocalAnywhereColors.current
    if (hopDepth <= 0) return
    if (hopDepth <= 4) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy((-2).dp),
        ) {
            repeat(hopDepth) { idx ->
                val isFinal = idx == hopDepth - 1
                val tint = when {
                    isFinal -> accentColor
                    hopDepth == 2 -> c.dim.copy(alpha = 0.58f)
                    else -> c.dim.copy(alpha = 0.42f + (idx * 0.16f).coerceAtMost(0.35f))
                }
                Icon(
                    painter = painterResource(R.drawable.ic_corner_down_right),
                    contentDescription = null,
                    tint = tint,
                    modifier = Modifier.size(sizeDp.dp),
                )
            }
        }
    } else {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_corner_down_right),
                contentDescription = null,
                tint = accentColor,
                modifier = Modifier.size(sizeDp.dp),
            )
            Text(
                text = "×$hopDepth",
                color = accentColor,
                fontSize = 10.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.SemiBold,
            )
        }
    }
}

@Composable
private fun ClickableRttReadout(
    rttMs: Long?,
    probing: Boolean,
    onClick: () -> Unit,
) {
    val c = LocalAnywhereColors.current
    val isHigh = rttMs != null && rttMs >= 200L
    val color = when {
        probing -> c.accent
        isHigh -> c.blocked
        else -> c.dim
    }
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(4.dp))
            .clickable { onClick() }
            .padding(horizontal = 3.dp, vertical = 1.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = " · ",
            color = c.dim.copy(alpha = 0.55f),
            fontSize = 10.5.sp,
            fontFamily = FontFamily.Monospace,
        )
        Text(
            text = when {
                probing -> "···"
                rttMs != null -> if (rttMs >= 1000L) String.format("%.1fs", rttMs / 1000f) else "${rttMs}ms"
                else -> "ping"
            },
            color = color,
            fontSize = 10.5.sp,
            fontFamily = FontFamily.Monospace,
            fontWeight = if (isHigh) FontWeight.Medium else FontWeight.Normal,
            maxLines = 1,
        )
    }
}

@Composable
private fun AttentionStatusCue(attention: EffectiveAttention) {
    val c = LocalAnywhereColors.current
    when (attention) {
        EffectiveAttention.BLOCKED, EffectiveAttention.ERROR -> Box(
            modifier = Modifier
                .size(6.5.dp)
                .clip(CircleShape)
                .background(c.blocked),
        )
        EffectiveAttention.WORKING -> CircularProgressIndicator(
            modifier = Modifier.size(11.dp),
            strokeWidth = 1.4.dp,
            color = c.working,
        )
        EffectiveAttention.DONE -> Box(
            modifier = Modifier
                .size(6.5.dp)
                .clip(CircleShape)
                .background(c.done),
        )
        else -> Unit
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SpaceTerminalRow(
    item: UnifiedTerminal,
    effectiveAttention: EffectiveAttention,
    isPinned: Boolean,
    isSub: Boolean,
    isFirstInSpace: Boolean,
    isLastInSpace: Boolean,
    subCount: Int,
    subsExpanded: Boolean,
    onToggleSubs: () -> Unit,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = LocalAnywhereColors.current
    val isWorking = effectiveAttention == EffectiveAttention.WORKING
    val isBlocked = effectiveAttention == EffectiveAttention.BLOCKED || effectiveAttention == EffectiveAttention.ERROR
    val isDone = effectiveAttention == EffectiveAttention.DONE
    val threadColor = c.border

    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(start = 36.dp, end = 14.dp)
            .drawBehind {
                val startY = if (isFirstInSpace) 4.dp.toPx() else 0f
                val endY = if (isLastInSpace) (size.height - 4.dp.toPx()).coerceAtLeast(startY) else size.height
                drawLine(
                    color = threadColor,
                    start = Offset(0f, startY),
                    end = Offset(0f, endY),
                    strokeWidth = 1.dp.toPx(),
                )
            }
            .padding(start = if (isSub) 24.dp else 10.dp)
            .clip(RoundedCornerShape(8.dp))
            .combinedClickable(
                onClick = onClick,
                onLongClick = onLongClick,
            )
            .padding(horizontal = 8.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        AgentBrandGlyph(
            programName = item.record.programName,
            isAgent = item.record.isAgent,
            size = 15.dp,
            monochromeTint = if (isBlocked) c.blocked else if (isWorking) c.working else c.muted,
        )

        Text(
            text = item.displayName,
            color = if (isSub) c.muted else c.foreground,
            fontSize = if (isSub) 13.sp else 14.sp,
            fontWeight = if (isSub) FontWeight.Normal else FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )

        if (isPinned) {
            Icon(
                imageVector = Icons.Rounded.PushPin,
                contentDescription = "已置顶",
                tint = c.accent.copy(alpha = 0.8f),
                modifier = Modifier.size(11.dp),
            )
        }

        if (subCount > 0) {
            Row(
                modifier = Modifier
                    .clip(CircleShape)
                    .background(c.foreground.copy(alpha = 0.06f))
                    .clickable { onToggleSubs() }
                    .padding(horizontal = 7.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(subCount.toString(), color = c.muted, fontSize = 10.5.sp, fontFamily = FontFamily.Monospace)
                Icon(
                    imageVector = if (subsExpanded) Icons.Rounded.ExpandMore else Icons.Rounded.ChevronRight,
                    contentDescription = "展开子 Agent",
                    tint = c.dim,
                    modifier = Modifier.size(13.dp),
                )
            }
        }

        when {
            isWorking -> CircularProgressIndicator(
                modifier = Modifier.size(12.dp),
                strokeWidth = 1.5.dp,
                color = c.working,
            )
            isBlocked -> Box(modifier = Modifier.size(7.dp).clip(CircleShape).background(c.blocked))
            isDone -> Box(modifier = Modifier.size(7.dp).clip(CircleShape).background(c.done))
            else -> Box(
                modifier = Modifier
                    .size(6.dp)
                    .border(1.2.dp, c.dim.copy(alpha = 0.55f), CircleShape),
            )
        }
    }
}

@Composable
private fun HeaderGlyphButton(
    icon: ImageVector,
    description: String,
    active: Boolean,
    onClick: () -> Unit,
) {
    val c = LocalAnywhereColors.current
    Box(
        modifier = Modifier
            .size(36.dp)
            .clip(CircleShape)
            .background(if (active) c.selected else Color.Transparent)
            .clickable { onClick() },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = description,
            tint = if (active) c.foreground else c.muted,
            modifier = Modifier.size(19.dp),
        )
    }
}

@Composable
private fun SheetActionRow(
    icon: ImageVector,
    label: String,
    tint: Color,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .clickable { onClick() }
            .padding(horizontal = 8.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(icon, contentDescription = null, tint = tint.copy(alpha = 0.85f), modifier = Modifier.size(18.5.dp))
        Text(label, color = tint, fontSize = 14.sp, fontWeight = FontWeight.Medium)
    }
}

@Composable
private fun SheetDrawableActionRow(
    iconRes: Int,
    label: String,
    tint: Color,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .clickable { onClick() }
            .padding(horizontal = 8.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(
            painter = painterResource(iconRes),
            contentDescription = null,
            tint = tint.copy(alpha = 0.85f),
            modifier = Modifier.size(18.5.dp),
        )
        Text(label, color = tint, fontSize = 14.sp, fontWeight = FontWeight.Medium)
    }
}

@Composable
private fun EmptySpacesWelcome(
    onAddHost: () -> Unit,
) {
    val c = LocalAnywhereColors.current
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(28.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_nav_nodes),
                contentDescription = null,
                tint = c.accent.copy(alpha = 0.85f),
                modifier = Modifier.size(38.dp),
            )
            Text("尚未接入节点", color = c.foreground, fontSize = 16.5.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.2).sp)
            Text(
                text = "添加任意可 SSH 访问的 IP 即可同步工作区、联邦节点与实时终端",
                color = c.dim,
                fontSize = 12.5.sp,
                lineHeight = 19.sp,
            )
            Spacer(Modifier.height(6.dp))
            Box(
                modifier = Modifier
                    .clip(CircleShape)
                    .background(c.accent)
                    .clickable { onAddHost() }
                    .padding(horizontal = 20.dp, vertical = 10.dp),
            ) {
                Text("+ 添加节点", color = c.accentForeground, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
private fun SummaryModelRow(
    model: RemoteModelOption,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val c = LocalAnywhereColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(if (selected) c.selected else Color.Transparent)
            .clickable { onClick() }
            .padding(horizontal = 10.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(modifier = Modifier.width(18.dp), contentAlignment = Alignment.Center) {
            if (selected) {
                Icon(
                    imageVector = Icons.Rounded.Check,
                    contentDescription = "已选中",
                    tint = c.accent,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
        Text(
            text = model.displayName,
            color = if (selected) c.foreground else c.muted,
            fontSize = 14.sp,
            fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = model.providerTag,
            color = if (selected) c.muted else c.dim,
            fontSize = 11.5.sp,
            fontFamily = FontFamily.Monospace,
            maxLines = 1,
        )
    }
}

// ---- Desktop-Aligned Semantic Device Kind Inference (`inferKind` from `spaces.js`) ----

internal fun cleanHostAddr(endpoint: String, fallbackHost: String = ""): String {
    val stripped = endpoint.trim()
        .replace(Regex("^ssh://", RegexOption.IGNORE_CASE), "")
        .replace(Regex("^[^@]+@"), "")
        .substringBefore(':')
        .trim('[', ']')
        .lowercase()
    return stripped.ifBlank { fallbackHost.trim().lowercase() }
}

internal fun isPrivateLanHost(addr: String): Boolean {
    if (addr.isBlank()) return false
    if (addr == "localhost" || addr.startsWith("192.168.") || addr.startsWith("10.") ||
        addr.startsWith("169.254.") || addr.startsWith("127.")
    ) {
        return true
    }
    val m172 = Regex("^172\\.(\\d+)\\.").find(addr)
    if (m172 != null) {
        val second = m172.groupValues[1].toIntOrNull() ?: -1
        if (second in 16..31) return true
    }
    return Regex("\\.(local|lan|home|internal)$").containsMatchIn(addr)
}

internal fun isVlanHost(addr: String, displayName: String, host: String): Boolean {
    if (addr.isNotBlank()) {
        val m100 = Regex("^100\\.(\\d+)\\.").find(addr)
        if (m100 != null) {
            val second = m100.groupValues[1].toIntOrNull() ?: -1
            if (second in 64..127) return true
        }
        if (addr.endsWith(".ts.net") || addr.endsWith(".zt")) return true
    }
    val joined = listOf(displayName, host, addr).filter { it.isNotBlank() }.joinToString(" ").lowercase()
    return Regex("\\b(tailscale|zerotier|wireguard|headscale|vlan|vpn|mesh)\\b").containsMatchIn(joined)
}

internal fun inferDeviceKind(
    isDirectEntry: Boolean,
    displayName: String,
    endpoint: String,
    host: String,
    isRelayed: Boolean,
    hopDepth: Int,
): DeviceKind {
    if (hopDepth >= 2 || isRelayed) return DeviceKind.RELAY
    val addr = cleanHostAddr(endpoint, host)
    val hostLower = host.trim().lowercase()
    if (isDirectEntry) {
        if (isVlanHost(addr, displayName, hostLower)) return DeviceKind.VLAN
        if (addr.isBlank() || isPrivateLanHost(addr) || isPrivateLanHost(hostLower)) return DeviceKind.LOCAL
        return DeviceKind.VPS
    }
    if (isPrivateLanHost(addr) || isPrivateLanHost(hostLower)) return DeviceKind.LAN
    if (isVlanHost(addr, displayName, hostLower)) return DeviceKind.VLAN
    return DeviceKind.VPS
}

private fun attentionPriority(a: EffectiveAttention): Int = when (a) {
    EffectiveAttention.BLOCKED -> 4
    EffectiveAttention.ERROR -> 3
    EffectiveAttention.WORKING -> 2
    EffectiveAttention.DONE -> 1
    else -> 0
}

private fun maxAttention(a: EffectiveAttention, b: EffectiveAttention): EffectiveAttention =
    if (attentionPriority(b) > attentionPriority(a)) b else a

private data class PerspectiveHubEntry(
    val node: MachineNode,
    val depth: Int,
    val layerCount: Int,
)

private fun buildPerspectiveHubTree(allNodes: List<MachineNode>): List<PerspectiveHubEntry> {
    if (allNodes.size < 2) return emptyList()
    val childrenByParent = allNodes.groupBy { it.directParentId }
    val out = mutableListOf<PerspectiveHubEntry>()
    val visited = HashSet<String>()
    fun dfs(node: MachineNode, depth: Int) {
        if (!visited.add(node.id)) return
        val directKids = childrenByParent[node.id].orEmpty()
        out.add(PerspectiveHubEntry(node = node, depth = depth, layerCount = 1 + directKids.size))
        for (kid in directKids) {
            dfs(kid, depth + 1)
        }
    }
    val roots = allNodes.filter { it.directParentId == null }
    roots.forEach { dfs(it, 0) }
    allNodes.forEach { if (it.id !in visited) dfs(it, it.hopDepth) }
    return out
}

// ---- Flat List Builder with Continuous Hop-Chains, Semantic Kinds & Pinned-First Ordering ----

private fun buildFlatMachineNodes(
    hosts: List<HostRuntimeSnapshot>,
    allTerminals: List<UnifiedTerminal>,
    profiles: Map<String, MachineProfileDto>,
    query: String,
): List<MachineNode> {
    val rawNodes = mutableListOf<MachineNode>()

    for (host in hosts) {
        val hostTerms = allTerminals.filter { it.hostId == host.config.id }
        val rootTitle = host.config.label.ifBlank { host.coreName.ifBlank { host.config.host } }
        val rootOnline = host.phase == HostConnectionPhase.CONNECTED

        // Pre-collect federated machines so entry node knows whether it has direct children
        val machineByName = LinkedHashMap<String, MachineInfo>()
        host.machines.forEach { m ->
            if (m.name.isBlank()) return@forEach
            val parsed = PeerSignatureParser.parseRelayRouteInfo(m)
            // Keep permanent machines + live inbound reverse peers; hide dead temporary ghosts
            if (parsed.peerSig != null && (parsed.peerSig.isExpired() || (!m.isConnected && m.state != "connecting"))) {
                return@forEach
            }
            if (m.temporary && !m.isConnected && m.state != "connecting") return@forEach
            machineByName[m.name] = m
        }
        hostTerms.mapNotNull { it.record.machinePrefix }.forEach { name ->
            machineByName.putIfAbsent(name, MachineInfo(name = name, state = "connected"))
        }

        val parsedByName = LinkedHashMap<String, Triple<String?, String, Boolean>>()
        val inboundRevByName = HashSet<String>()
        val nameByTargetOrHost = HashMap<String, String>()
        val coreIdToMachineName = HashMap<String, String>()
        for ((mName, mInfo) in machineByName) {
            if (!mInfo.id.isNullOrBlank()) coreIdToMachineName.putIfAbsent(mInfo.id!!, mName)
        }
        for ((mName, mInfo) in machineByName) {
            val info = PeerSignatureParser.parseRelayRouteInfo(mInfo)
            val isInboundRev = info.peerSig != null || (mInfo.temporary && mInfo.via)
            if (isInboundRev) inboundRevByName.add(mName)
            val jump = if (isInboundRev) {
                PeerSignatureParser.resolveInboundReverseAnchor(
                    peerSig = info.peerSig,
                    entryCoreId = host.coreId.takeIf { it.isNotBlank() },
                    machineCoreId = mInfo.id,
                    byCoreId = coreIdToMachineName,
                )
            } else {
                info.jumpHint
            }
            parsedByName[mName] = Triple(jump, info.destination, info.isRelayed)
            if (!info.isRelayed) {
                if (mInfo.target.isNotBlank()) nameByTargetOrHost[mInfo.target.trim()] = mName
                if (mInfo.host.isNotBlank()) nameByTargetOrHost[mInfo.host.trim()] = mName
            }
        }

        val directNames = machineByName.keys.filter { parsedByName[it]?.third != true }
        val relayedByJump = LinkedHashMap<String, MutableList<String>>()
        for (mName in machineByName.keys) {
            val (rawJump, _, isRelayed) = parsedByName[mName] ?: continue
            if (isRelayed && rawJump != null) {
                val resolvedJump = when {
                    rawJump in machineByName -> rawJump
                    rawJump in nameByTargetOrHost -> nameByTargetOrHost.getValue(rawJump)
                    else -> rawJump
                }
                relayedByJump.getOrPut(resolvedJump) { mutableListOf() }.add(mName)
            }
        }

        // 1. Entry IP hub itself (0-hop)
        val localTerms = hostTerms.filter { it.record.machinePrefix == null }
        val rootSpaces = groupIntoSpaces(host.config.id, null, localTerms, query)
        val rootId = "root::${host.config.id}"
        val rootProf = profiles[rootId]
        val rootDefaultKind = inferDeviceKind(
            isDirectEntry = true,
            displayName = rootTitle,
            endpoint = host.config.host,
            host = host.coreName,
            isRelayed = false,
            hopDepth = 0,
        )
        val rootKind = DeviceKind.fromId(rootProf?.kind) ?: rootDefaultKind
        val rootMatches = query.isEmpty() ||
            rootTitle.lowercase().contains(query) ||
            host.config.host.lowercase().contains(query) ||
            rootSpaces.isNotEmpty()
        if (rootMatches) {
            rawNodes.add(
                MachineNode(
                    id = rootId,
                    directParentId = null,
                    hostId = host.config.id,
                    hostSnapshot = host,
                    machineName = null,
                    displayName = rootTitle,
                    endpoint = host.config.endpointLabel,
                    hopChain = emptyList(),
                    defaultKind = rootDefaultKind,
                    kind = rootKind,
                    isPinned = rootProf?.pinned == true,
                    hasCustomProfile = rootProf != null && !rootProf.isDefault,
                    hasDirectChildren = directNames.isNotEmpty(),
                    rttMs = host.rttMs,
                    probeKey = "${host.config.id}::_local",
                    isOnline = rootOnline,
                    isConnecting = host.phase == HostConnectionPhase.CONNECTING || host.phase == HostConnectionPhase.RECONNECTING,
                    isRelayed = false,
                    pendingHostKey = host.pendingHostKey,
                    errorText = host.lastError,
                    spaces = rootSpaces,
                    totalTerminals = localTerms.size,
                    bubbledAttention = localTerms.fold(EffectiveAttention.UNKNOWN) { acc, t -> maxAttention(acc, t.attention) },
                ),
            )
        }

        // 2. Resolve continuous hop chains & emit federated machines in topological adjacency order
        fun resolveHopChain(mName: String): List<String> {
            val visited = HashSet<String>().apply { add(mName) }
            val upstream = mutableListOf<String>()
            var cur = mName
            while (true) {
                val rawJump = parsedByName[cur]?.first ?: break
                val resolvedJump = when {
                    rawJump in machineByName -> rawJump
                    rawJump in nameByTargetOrHost -> nameByTargetOrHost.getValue(rawJump)
                    else -> rawJump
                }
                if (!visited.add(resolvedJump)) break
                upstream.add(resolvedJump)
                if (resolvedJump !in machineByName) break
                cur = resolvedJump
            }
            upstream.reverse()
            return listOf(rootTitle) + upstream
        }

        val emitted = HashSet<String>()
        fun emitMachine(mName: String) {
            if (!emitted.add(mName)) return
            val mInfo = machineByName[mName] ?: return
            val (_, cleanDest, isRelayedFlag) = parsedByName[mName] ?: Triple(null, mInfo.host, mInfo.via)
            val hopChain = resolveHopChain(mName)
            val isRelayed = isRelayedFlag || hopChain.size >= 2
            val mTerms = hostTerms.filter { it.record.machinePrefix == mName }
            val mSpaces = groupIntoSpaces(host.config.id, mName, mTerms, query)
            val endpoint = cleanDest.ifBlank { mInfo.host.ifBlank { mInfo.state } }
            val hopSearchText = hopChain.joinToString(" ").lowercase()

            val nodeId = "fed::${host.config.id}::$mName"
            val directParentId = if (hopChain.size >= 2) {
                val immediateJump = hopChain.last()
                if (immediateJump in machineByName) "fed::${host.config.id}::$immediateJump" else rootId
            } else {
                rootId
            }
            val prof = profiles[nodeId]
            val defaultKind = inferDeviceKind(
                isDirectEntry = false,
                displayName = mName,
                endpoint = endpoint,
                host = mInfo.host,
                isRelayed = isRelayed,
                hopDepth = hopChain.size,
            )
            val effectiveKind = DeviceKind.fromId(prof?.kind) ?: defaultKind

            val matches = query.isEmpty() ||
                mName.lowercase().contains(query) ||
                endpoint.lowercase().contains(query) ||
                hopSearchText.contains(query) ||
                mSpaces.isNotEmpty()
            if (matches) {
                val online = rootOnline && mInfo.isConnected
                val connecting = rootOnline && mInfo.state == "connecting"
                rawNodes.add(
                    MachineNode(
                        id = nodeId,
                        directParentId = directParentId,
                        hostId = host.config.id,
                        hostSnapshot = host,
                        machineName = mName,
                        displayName = mName,
                        endpoint = endpoint,
                        hopChain = hopChain,
                        defaultKind = defaultKind,
                        kind = effectiveKind,
                        isPinned = prof?.pinned == true,
                        hasCustomProfile = prof != null && !prof.isDefault,
                        hasDirectChildren = !relayedByJump[mName].isNullOrEmpty(),
                        rttMs = host.machineRtts[mName],
                        probeKey = "${host.config.id}::$mName",
                        isOnline = online,
                        isConnecting = connecting,
                        isRelayed = isRelayed,
                        isInboundReverse = mName in inboundRevByName,
                        pendingHostKey = null,
                        errorText = if (!online && !connecting) mInfo.why else null,
                        spaces = mSpaces,
                        totalTerminals = mTerms.size,
                        bubbledAttention = mTerms.fold(EffectiveAttention.UNKNOWN) { acc, t -> maxAttention(acc, t.attention) },
                    ),
                )
            }
            relayedByJump[mName]?.forEach { child -> emitMachine(child) }
        }

        directNames.forEach { emitMachine(it) }
        machineByName.keys.forEach { emitMachine(it) }
    }

    // Surface pinned machines cleanly at the top while preserving topological adjacency among the rest
    val pinned = rawNodes.filter { it.isPinned }
    val rest = rawNodes.filterNot { it.isPinned }
    return pinned + rest
}

private fun groupIntoSpaces(
    hostId: String,
    machineName: String?,
    terms: List<UnifiedTerminal>,
    query: String,
): List<SpaceGroup> {
    if (terms.isEmpty()) return emptyList()
    val filtered = if (query.isEmpty()) {
        terms
    } else {
        terms.filter {
            it.displayName.lowercase().contains(query) ||
                it.spaceName.lowercase().contains(query) ||
                it.record.address.lowercase().contains(query)
        }
    }
    if (filtered.isEmpty()) return emptyList()

    val addrSet = filtered.map { it.record.address }.toSet()
    val subsByParent = filtered
        .filter { it.record.parent != null && it.record.parent in addrSet }
        .groupBy { it.record.parent!! }
    val roots = filtered.filter { it.record.parent == null || it.record.parent !in addrSet }

    return roots
        .groupBy { it.spaceName.ifBlank { "默认工作区" } }
        .map { (spName, list) ->
            val spSubs = list.mapNotNull { t ->
                subsByParent[t.record.address]?.let { t.record.address to it }
            }.toMap()
            val folder = list.firstNotNullOfOrNull { it.spaceFolder.takeIf { f -> f.isNotBlank() } }.orEmpty()
            val allInSpace = list + spSubs.values.flatten()
            val bubbled = allInSpace.fold(EffectiveAttention.UNKNOWN) { acc, t -> maxAttention(acc, t.attention) }
            SpaceGroup(
                id = "$hostId::${machineName ?: "local"}::$spName",
                name = spName,
                folder = folder,
                topTerminals = list,
                subsByParentAddr = spSubs,
                bubbledAttention = bubbled,
            )
        }
}

private fun parseRelayRoute(m: MachineInfo): Triple<String?, String, Boolean> {
    val parsed = PeerSignatureParser.parseRelayRouteInfo(m)
    return Triple(parsed.jumpHint, parsed.destination, parsed.isRelayed)
}
