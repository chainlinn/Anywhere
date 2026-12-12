package dev.anywhere.app.ui.topology

import dev.anywhere.app.data.HostConnectionPhase
import dev.anywhere.app.data.HostRuntimeSnapshot
import dev.anywhere.app.data.topology.NativePeerLink
import dev.anywhere.app.data.topology.PeerSignatureParser
import dev.anywhere.app.data.topology.PeerSignatureSource
import dev.anywhere.app.data.topology.RemoteNeighborSnapshot
import dev.anywhere.core.protocol.MachineInfo
import kotlin.math.abs

enum class TopoNodeGlyph {
    HUB,
    VPS,
    RELAY,
    REVERSE_RELAY,
}

data class TopoNode(
    val key: String, // "local" for entry IP hub, else federated machine name
    val label: String,
    val subtitle: String,
    val glyph: TopoNodeGlyph,
    val connected: Boolean,
    val rowTier: Int, // 0 = entry hub, 1 = direct 1-hop, 2 = bridged / transit-anchored
    val parentKey: String?,
    val jumpName: String? = null,
    val coreId: String? = null,
    val isInboundReverse: Boolean = false,
    val x: Float = 0f,
    val y: Float = 0f,
    val w: Float = NODE_W,
    val h: Float = NODE_H,
) {
    val cx: Float get() = x + w / 2f
    val cy: Float get() = y + h / 2f
    val right: Float get() = x + w
    val bottom: Float get() = y + h
}

data class CubicArc(
    val sx: Float,
    val sy: Float,
    val c1x: Float,
    val c1y: Float,
    val c2x: Float,
    val c2y: Float,
    val ex: Float,
    val ey: Float,
    val midX: Float,
    val midY: Float,
)

data class TopoStructuralEdge(
    val from: TopoNode,
    val to: TopoNode,
    val alias: String,
    val connected: Boolean,
    val isInboundReverse: Boolean = false,
)

data class TopoRealCrossEdge(
    val from: TopoNode,
    val to: TopoNode,
    val alias: String,
    val connected: Boolean,
)

data class TopoExternalPeer(
    val extId: String,
    val from: TopoNode,
    val to: TopoNode,
    val consumerMachine: String,
    val providerMachine: String,
    val alias: String,
    val peerId: String?,
    val source: PeerSignatureSource,
    val hubCoreId: String?,
    val hubLabel: String?,
    val expiresAtMs: Long?,
    val connected: Boolean,
) {
    fun remainingSec(nowMs: Long = System.currentTimeMillis()): Long? {
        val exp = expiresAtMs ?: return null
        if (exp <= 0L) return null
        return ((exp - nowMs) / 1000L).coerceAtLeast(0L)
    }
}

data class TopoGraphModel(
    val nodes: List<TopoNode>,
    val byKey: Map<String, TopoNode>,
    val structuralEdges: List<TopoStructuralEdge>,
    val realCrossEdges: List<TopoRealCrossEdge>,
    val liveLinks: List<NativePeerLink>,
    val externalPeers: List<TopoExternalPeer>,
    val liveDirectedEdges: Set<String>,
    val edgeAliases: Map<String, String>,
    val canvasWidth: Float,
    val canvasHeight: Float,
)

sealed interface LinkIntentResult {
    data class SelectLocalLink(val linkId: String) : LinkIntentResult
    data class SelectExternalLink(val extId: String, val notice: String) : LinkIntentResult
    data class AlreadyBidirectional(val notice: String) : LinkIntentResult
    data class OpenDraft(
        val consumerKey: String,
        val providerKey: String,
        val defaultAlias: String,
        val autoFlipped: Boolean,
    ) : LinkIntentResult
}

const val NODE_W = 152f
const val NODE_H = 58f

/**
 * Pure-Kotlin vertical tiered mobile topology layout & routing engine (100% JVM unit-testable):
 * - Row 0: Entry IP Hub
 * - Row 1: Direct 1-hop nodes
 * - Row 2: Bridged 2-hop & transit-anchored inbound reverse nodes
 * - Side-arching obstacle-aware Bezier arcs for cross & reverse edges so curves never cross node cards
 */
object TopologyGraphLayout {

    private const val HORIZ_GAP = 22f
    private const val TIER_GAP = 92f
    private const val SIDE_GUTTER = 74f
    private const val TOP_PAD = 36f
    private const val BOTTOM_PAD = 56f

    fun build(
        host: HostRuntimeSnapshot,
        liveLinks: List<NativePeerLink>,
        neighborsByMachine: Map<String, RemoteNeighborSnapshot>,
        nowMs: Long = System.currentTimeMillis(),
    ): TopoGraphModel {
        val hubLabel = host.config.label.ifBlank { host.coreName.ifBlank { host.config.host } }
        val hubOnline = host.phase == HostConnectionPhase.CONNECTED
        val entryCoreId = host.coreId.takeIf { it.isNotBlank() }

        // Keep permanent machines + live inbound reverse machines (skip offline temporary ghosts)
        val visibleMachines = host.machines.filter { m ->
            if (m.name.isBlank()) return@filter false
            val parsed = PeerSignatureParser.parseRelayRouteInfo(m)
            if (parsed.peerSig != null) {
                !parsed.peerSig.isExpired(nowMs) && (m.isConnected || m.state == "connecting")
            } else if (m.temporary) {
                m.isConnected || m.state == "connecting"
            } else {
                true
            }
        }

        val byCoreId = HashMap<String, String>()
        if (entryCoreId != null) byCoreId[entryCoreId] = "local"
        val nonLocalCoreIdToName = HashMap<String, String>()
        val nameByTargetOrHost = HashMap<String, String>()
        val parsedByName = LinkedHashMap<String, dev.anywhere.app.data.topology.ParsedRelayRoute>()
        for (m in visibleMachines) {
            val parsed = PeerSignatureParser.parseRelayRouteInfo(m)
            parsedByName[m.name] = parsed
            if (!m.id.isNullOrBlank()) {
                byCoreId.putIfAbsent(m.id!!, m.name)
                nonLocalCoreIdToName.putIfAbsent(m.id!!, m.name)
            }
            if (!parsed.isRelayed) {
                if (m.target.isNotBlank()) nameByTargetOrHost[m.target.trim()] = m.name
                if (m.host.isNotBlank()) nameByTargetOrHost[m.host.trim()] = m.name
            }
        }
        val machineNameSet = visibleMachines.map { it.name }.toSet()

        val tier1 = ArrayList<TopoNode>()
        val tier2 = ArrayList<TopoNode>()
        for (m in visibleMachines) {
            val parsed = parsedByName.getValue(m.name)
            val isInboundRev = parsed.peerSig != null || (m.temporary && m.via)
            val resolvedParent: String? = when {
                isInboundRev -> PeerSignatureParser.resolveInboundReverseAnchor(
                    peerSig = parsed.peerSig,
                    entryCoreId = entryCoreId,
                    machineCoreId = m.id,
                    byCoreId = nonLocalCoreIdToName,
                )
                parsed.jumpHint != null -> when {
                    parsed.jumpHint in machineNameSet -> parsed.jumpHint
                    parsed.jumpHint in nameByTargetOrHost -> nameByTargetOrHost.getValue(parsed.jumpHint)
                    else -> null
                }
                else -> null
            }
            val online = hubOnline && m.isConnected
            val subtitle = when {
                isInboundRev && resolvedParent != null -> "经 $resolvedParent"
                isInboundRev -> m.host.ifBlank { "反向挂载" }
                resolvedParent != null -> parsed.destination.ifBlank { "经 $resolvedParent" }
                else -> cleanEndpoint(parsed.destination).ifBlank { m.host.ifBlank { "直连 SSH" } }
            }
            val glyph = when {
                isInboundRev -> TopoNodeGlyph.REVERSE_RELAY
                resolvedParent != null || m.via -> TopoNodeGlyph.RELAY
                else -> TopoNodeGlyph.VPS
            }
            val node = TopoNode(
                key = m.name,
                label = m.name,
                subtitle = subtitle,
                glyph = glyph,
                connected = online,
                rowTier = if (resolvedParent != null) 2 else 1,
                parentKey = resolvedParent ?: "local",
                jumpName = resolvedParent,
                coreId = m.id,
                isInboundReverse = isInboundRev,
            )
            if (resolvedParent != null) tier2.add(node) else tier1.add(node)
        }

        tier1.sortWith(compareBy<TopoNode> { if (it.connected) 0 else 1 }.thenBy { it.label.lowercase() })
        val tier1Rank = tier1.mapIndexed { idx, n -> n.key to idx }.toMap()
        tier2.sortWith(
            compareBy<TopoNode> { tier1Rank[it.parentKey] ?: 99 }
                .thenBy { if (it.connected) 0 else 1 }
                .thenBy { it.label.lowercase() },
        )

        // Compute responsive vertical tiered coordinates centered cleanly on canvas
        val maxColsPerRow = maxOf(1, tier1.size.coerceAtMost(3), tier2.size.coerceAtMost(3))
        val innerW = maxColsPerRow * NODE_W + (maxColsPerRow - 1) * HORIZ_GAP
        val canvasW = maxOf(380f, innerW + SIDE_GUTTER * 2f)

        val positioned = ArrayList<TopoNode>(1 + tier1.size + tier2.size)
        var curY = TOP_PAD

        // Row 0: Entry Hub
        val hubNode = TopoNode(
            key = "local",
            label = hubLabel,
            subtitle = host.config.endpointLabel.ifBlank { "直连中枢" },
            glyph = TopoNodeGlyph.HUB,
            connected = hubOnline,
            rowTier = 0,
            parentKey = null,
            coreId = entryCoreId,
            x = (canvasW - NODE_W) / 2f,
            y = curY,
        )
        positioned.add(hubNode)

        fun layoutTier(items: List<TopoNode>, maxPerSubRow: Int = 3) {
            if (items.isEmpty()) return
            curY += NODE_H + TIER_GAP
            val chunks = items.chunked(maxPerSubRow)
            chunks.forEachIndexed { rowIdx, chunk ->
                if (rowIdx > 0) curY += NODE_H + 28f
                val rowW = chunk.size * NODE_W + (chunk.size - 1) * HORIZ_GAP
                val startX = (canvasW - rowW) / 2f
                chunk.forEachIndexed { colIdx, item ->
                    positioned.add(
                        item.copy(
                            x = startX + colIdx * (NODE_W + HORIZ_GAP),
                            y = curY,
                        ),
                    )
                }
            }
        }

        layoutTier(tier1, maxPerSubRow = if (tier1.size <= 2) 2 else 3)
        layoutTier(tier2, maxPerSubRow = if (tier2.size <= 2) 2 else 3)
        val canvasH = maxOf(420f, curY + NODE_H + BOTTOM_PAD)

        val byKey = positioned.associateBy { it.key }
        val structuralEdges = ArrayList<TopoStructuralEdge>()
        val structuralPairSet = HashSet<String>()
        val liveDirectedEdges = HashSet<String>()
        val edgeAliases = HashMap<String, String>()

        for (n in positioned) {
            val pk = n.parentKey ?: continue
            val parent = byKey[pk] ?: continue
            var alias = n.key
            if (pk != "local") {
                val matchNb = neighborsByMachine[pk]?.neighbors?.find { nb ->
                    (!nb.coreId.isNullOrBlank() && nb.coreId == n.coreId) || nb.remoteName == n.key
                }
                if (matchNb != null && matchNb.remoteName.isNotBlank()) alias = matchNb.remoteName
            }
            val edgeConnected = parent.connected && n.connected
            structuralEdges.add(
                TopoStructuralEdge(
                    from = parent,
                    to = n,
                    alias = alias,
                    connected = edgeConnected,
                    isInboundReverse = n.isInboundReverse,
                ),
            )
            val pair = "${parent.key}->${n.key}"
            structuralPairSet.add(pair)
            if (edgeConnected) {
                liveDirectedEdges.add(pair)
                liveDirectedEdges.add("local->${n.key}")
            }
            edgeAliases[pair] = alias
            edgeAliases.putIfAbsent("local->${n.key}", n.key)
        }

        // Real 1st-hop cross/reverse permanent edges & synced external reverse tunnels
        val activeLocalLinks = liveLinks.filter { link ->
            link.isLive &&
                (link.expiresAtMs == null || link.expiresAtMs <= 0L || link.expiresAtMs > nowMs) &&
                link.consumer.machine in byKey &&
                link.provider.machine in byKey
        }
        val localPairSet = activeLocalLinks.map { "${it.consumer.machine}->${it.provider.machine}" }.toSet()
        val localPeerIds = activeLocalLinks.map { it.linkId }.toSet()

        val realCrossEdges = ArrayList<TopoRealCrossEdge>()
        val externalPeers = ArrayList<TopoExternalPeer>()
        val seenCross = HashSet<String>()
        val seenExternal = HashSet<String>()

        for (n in positioned) {
            if (n.key == "local") continue
            val nbs = neighborsByMachine[n.key]?.neighbors.orEmpty()
            for (nb in nbs) {
                val targetKey = when {
                    entryCoreId != null && nb.coreId == entryCoreId -> "local"
                    !nb.coreId.isNullOrBlank() && nb.coreId in byCoreId -> byCoreId.getValue(nb.coreId)
                    nb.remoteName in byKey -> nb.remoteName
                    else -> null
                } ?: continue
                if (targetKey == n.key) continue
                val toNode = byKey[targetKey] ?: continue
                val pair = "${n.key}->$targetKey"

                if (nb.isReversePeer) {
                    if (!nb.isLive) continue
                    if (nb.peerSig?.isExpired(nowMs) == true) continue
                    liveDirectedEdges.add(pair)
                    if (nb.remoteName.isNotBlank()) edgeAliases[pair] = nb.remoteName
                    if (pair in localPairSet || (nb.peerSig != null && nb.peerSig.peerId in localPeerIds)) continue
                    if (!seenExternal.add(pair)) continue
                    val hubCid = nb.peerSig?.peerHubCoreId
                    val hubNode = hubCid?.let { byCoreId[it] }?.let { byKey[it] }
                    val hubDisplay = hubNode?.label ?: hubCid?.take(12)
                    externalPeers.add(
                        TopoExternalPeer(
                            extId = "ext:${n.key}:${nb.peerSig?.peerId ?: nb.remoteName}",
                            from = n,
                            to = toNode,
                            consumerMachine = n.key,
                            providerMachine = targetKey,
                            alias = nb.remoteName.ifBlank { targetKey },
                            peerId = nb.peerSig?.peerId,
                            source = nb.peerSig?.source ?: PeerSignatureSource.GENERIC,
                            hubCoreId = hubCid,
                            hubLabel = hubDisplay,
                            expiresAtMs = nb.peerSig?.expiresAtMs,
                            connected = n.connected && nb.isLive,
                        ),
                    )
                    continue
                }

                // Permanent 1st-hop cross/reverse edge
                val edgeLive = n.connected && nb.isLive
                if (edgeLive) liveDirectedEdges.add(pair)
                if (nb.remoteName.isNotBlank()) edgeAliases[pair] = nb.remoteName
                if (pair in structuralPairSet || !seenCross.add(pair)) continue
                realCrossEdges.add(
                    TopoRealCrossEdge(
                        from = n,
                        to = toNode,
                        alias = nb.remoteName.ifBlank { targetKey },
                        connected = edgeLive,
                    ),
                )
            }
        }

        return TopoGraphModel(
            nodes = positioned,
            byKey = byKey,
            structuralEdges = structuralEdges,
            realCrossEdges = realCrossEdges,
            liveLinks = activeLocalLinks,
            externalPeers = externalPeers,
            liveDirectedEdges = liveDirectedEdges,
            edgeAliases = edgeAliases,
            canvasWidth = canvasW,
            canvasHeight = canvasH,
        )
    }

    /**
     * Resolves 1-hand Tap-to-Link intent (`fromKey` -> `toKey`):
     * - Selects existing local or external reverse arc if present
     * - Smoothly auto-flips if `fromKey -> toKey` is already a live native forward edge
     * - Prevents duplicate creation only when BOTH directions are live native permanent edges
     */
    fun resolveLinkIntent(
        graph: TopoGraphModel,
        fromKey: String,
        toKey: String,
    ): LinkIntentResult? {
        if (fromKey == toKey) return null
        val fromLabel = graph.byKey[fromKey]?.label ?: fromKey
        val toLabel = graph.byKey[toKey]?.label ?: toKey

        fun matchExistingReverse(c: String, p: String): LinkIntentResult? {
            graph.liveLinks.find { it.consumer.machine == c && it.provider.machine == p }?.let {
                return LinkIntentResult.SelectLocalLink(it.linkId)
            }
            graph.externalPeers.find { it.consumerMachine == c && it.providerMachine == p }?.let { ext ->
                val byHub = ext.hubLabel?.let { " $it " } ?: "其他端"
                return LinkIntentResult.SelectExternalLink(
                    extId = ext.extId,
                    notice = "该反向链路已由${byHub}建立（$c 上 hc: ${ext.alias}）",
                )
            }
            return null
        }

        matchExistingReverse(fromKey, toKey)?.let { return it }

        var consumer = fromKey
        var provider = toKey
        var autoFlipped = false
        if ("$consumer->$provider" in graph.liveDirectedEdges) {
            if ("$provider->$consumer" !in graph.liveDirectedEdges && provider != "local") {
                consumer = toKey
                provider = fromKey
                autoFlipped = true
            } else {
                matchExistingReverse(provider, consumer)?.let { return it }
                val alias = graph.edgeAliases["$fromKey->$toKey"] ?: graph.edgeAliases["$toKey->$fromKey"]
                val note = alias?.let { "（hc 别名: $it）" }.orEmpty()
                return LinkIntentResult.AlreadyBidirectional("$fromLabel 与 $toLabel 已双向原生直达$note")
            }
        }

        matchExistingReverse(consumer, provider)?.let { return it }
        if (consumer == "local") {
            return LinkIntentResult.AlreadyBidirectional("$fromLabel 已原生可达 $toLabel")
        }

        val defaultAlias = if (provider == "local") {
            sanitizeDefaultAlias(graph.byKey["local"]?.label ?: "hub")
        } else {
            sanitizeDefaultAlias(provider)
        }
        return LinkIntentResult.OpenDraft(
            consumerKey = consumer,
            providerKey = provider,
            defaultAlias = defaultAlias,
            autoFlipped = autoFlipped,
        )
    }

    /** Vertical smooth S-curve for structural tree edges (`parent` above `child`). */
    fun computeStructuralArc(from: TopoNode, to: TopoNode): CubicArc {
        val sx = from.cx
        val sy = from.bottom
        val ex = to.cx
        val ey = to.y
        val dy = (ey - sy).coerceAtLeast(24f)
        val c1x = sx
        val c1y = sy + dy * 0.48f
        val c2x = ex
        val c2y = ey - dy * 0.48f
        val (mx, my) = cubicMidpoint(sx, sy, c1x, c1y, c2x, c2y, ex, ey)
        return CubicArc(sx, sy, c1x, c1y, c2x, c2y, ex, ey, mx, my)
    }

    /** Obstacle-aware arc for real permanent cross/reverse edges. */
    fun computeCrossArc(from: TopoNode, to: TopoNode, canvasWidth: Float, slotIndex: Int = 0): CubicArc {
        if (from.rowTier == to.rowTier) {
            // Same horizontal tier: arch cleanly underneath
            val goRight = from.cx < to.cx
            val sx = from.cx + if (goRight) 10f else -10f
            val sy = from.bottom
            val ex = to.cx + if (goRight) -10f else 10f
            val ey = to.bottom
            val drop = 34f + slotIndex * 18f
            val c1x = sx + (ex - sx) * 0.28f
            val c2x = sx + (ex - sx) * 0.72f
            val c1y = maxOf(sy, ey) + drop
            val c2y = c1y
            val (mx, my) = cubicMidpoint(sx, sy, c1x, c1y, c2x, c2y, ex, ey)
            return CubicArc(sx, sy, c1x, c1y, c2x, c2y, ex, ey, mx, my)
        }
        // Cross-tier permanent reverse/shortcut edge: route gracefully around left/right outer lane
        val useLeft = from.cx <= canvasWidth / 2f
        val sx = if (useLeft) from.x else from.right
        val sy = from.cy - 6f
        val ex = if (useLeft) to.x else to.right
        val ey = to.cy + 6f
        val span = abs(from.rowTier - to.rowTier)
        val laneOffset = (36f + span * 20f + slotIndex * 16f) * if (useLeft) -1f else 1f
        val edgeX = if (useLeft) minOf(sx, ex) + laneOffset else maxOf(sx, ex) + laneOffset
        val c1x = edgeX
        val c1y = sy
        val c2x = edgeX
        val c2y = ey
        val (mx, my) = cubicMidpoint(sx, sy, c1x, c1y, c2x, c2y, ex, ey)
        return CubicArc(sx, sy, c1x, c1y, c2x, c2y, ex, ey, mx, my)
    }

    /**
     * Obstacle-aware dashed reverse/cross peer arc:
     * alternates outer right/left lanes by `slotIndex` so multiple live arcs & pills never collide!
     */
    fun computePeerArc(from: TopoNode, to: TopoNode, canvasWidth: Float, slotIndex: Int = 0): CubicArc {
        if (from.rowTier == to.rowTier) {
            val archUp = slotIndex % 2 == 0
            val sx = from.cx
            val sy = if (archUp) from.y else from.bottom
            val ex = to.cx
            val ey = if (archUp) to.y else to.bottom
            val lift = (42f + (slotIndex / 2) * 26f) * if (archUp) -1f else 1f
            val c1x = sx + (ex - sx) * 0.25f
            val c2x = sx + (ex - sx) * 0.75f
            val cy = (if (archUp) minOf(sy, ey) else maxOf(sy, ey)) + lift
            val (mx, my) = cubicMidpoint(sx, sy, c1x, cy, c2x, cy, ex, ey)
            return CubicArc(sx, sy, c1x, cy, c2x, cy, ex, ey, mx, my)
        }
        val useRight = slotIndex % 2 == 0
        val sx = if (useRight) from.right else from.x
        val sy = from.cy
        val ex = if (useRight) to.right else to.x
        val ey = to.cy
        val depth = 52f + (slotIndex / 2) * 32f
        val laneX = if (useRight) {
            (maxOf(sx, ex) + depth).coerceAtMost(canvasWidth - 18f)
        } else {
            (minOf(sx, ex) - depth).coerceAtLeast(18f)
        }
        val (mx, my) = cubicMidpoint(sx, sy, laneX, sy, laneX, ey, ex, ey)
        return CubicArc(sx, sy, laneX, sy, laneX, ey, ex, ey, mx, my)
    }

    fun cubicMidpoint(
        x0: Float, y0: Float,
        x1: Float, y1: Float,
        x2: Float, y2: Float,
        x3: Float, y3: Float,
    ): Pair<Float, Float> {
        val mx = 0.125f * x0 + 0.375f * x1 + 0.375f * x2 + 0.125f * x3
        val my = 0.125f * y0 + 0.375f * y1 + 0.375f * y2 + 0.125f * y3
        return mx to my
    }

    private fun cleanEndpoint(raw: String): String =
        raw.trim().removePrefix("ssh://").substringBefore('/').take(28)

    private fun sanitizeDefaultAlias(raw: String): String {
        val clean = raw.lowercase()
            .replace(Regex("[^a-z0-9._-]+"), "-")
            .trim('-', '.', '_')
            .take(24)
        return if (PeerSignatureParser.isValidHcName(clean)) clean else "hub"
    }
}
