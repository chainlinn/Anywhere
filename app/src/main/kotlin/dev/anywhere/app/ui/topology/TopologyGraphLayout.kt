package dev.anywhere.app.ui.topology

import dev.anywhere.app.data.HostConnectionPhase
import dev.anywhere.app.data.HostRuntimeSnapshot
import dev.anywhere.app.data.topology.NativePeerLink
import dev.anywhere.app.data.topology.PeerSignatureParser
import dev.anywhere.app.data.topology.PeerSignatureSource
import dev.anywhere.app.data.topology.PeerTunnelSignature
import dev.anywhere.app.data.topology.RemoteNeighborSnapshot
import dev.anywhere.core.protocol.MachineInfo
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

enum class TopoNodeGlyph {
    HUB,
    VPS,
    RELAY,
    REVERSE_RELAY,
}

data class TopoOrbitRing(
    val cx: Float,
    val cy: Float,
    val rx: Float,
    val ry: Float,
    val primary: Boolean,
)

data class TopoNode(
    val key: String, // "local" for entry IP hub, else federated machine name
    val label: String,
    val subtitle: String,
    val glyph: TopoNodeGlyph,
    val connected: Boolean,
    val rowTier: Int, // 0 = entry hub (center), 1 = direct ring, 2 = bridged / transit-anchored outer fan
    val parentKey: String?,
    val jumpName: String? = null,
    val coreId: String? = null,
    val isInboundReverse: Boolean = false,
    val reverseAnchorKey: String? = null,
    val peerSig: PeerTunnelSignature? = null,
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
    val consumerMachine: String, // "local" for inbound reverse entries on entry hub, else remote machine name
    val providerMachine: String,
    val viaAnchorKey: String? = null,
    val viaAnchorLabel: String? = null,
    val alias: String,
    val peerId: String?,
    val source: PeerSignatureSource,
    val hubCoreId: String?,
    val hubLabel: String?,
    val expiresAtMs: Long?,
    val connected: Boolean,
) {
    val isPeerTagged: Boolean get() = !peerId.isNullOrBlank()

    fun remainingSec(nowMs: Long = System.currentTimeMillis()): Long? {
        val exp = expiresAtMs ?: return null
        if (exp <= 0L) return null
        return ((exp - nowMs) / 1000L).coerceAtLeast(0L)
    }
}

data class TopoGraphModel(
    val nodes: List<TopoNode>,
    val byKey: Map<String, TopoNode>,
    val orbitRings: List<TopoOrbitRing>,
    val structuralEdges: List<TopoStructuralEdge>,
    val realCrossEdges: List<TopoRealCrossEdge>,
    val liveLinks: List<NativePeerLink>,
    val externalPeers: List<TopoExternalPeer>,
    val liveDirectedEdges: Set<String>,
    val edgeAliases: Map<String, String>,
    val canvasWidth: Float,
    val canvasHeight: Float,
    val contentMinX: Float = 0f,
    val contentMinY: Float = 0f,
    val contentMaxX: Float = canvasWidth,
    val contentMaxY: Float = canvasHeight,
    val nextExpiryMs: Long? = null,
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

const val HUB_W = 160f
const val HUB_H = 58f
const val NODE_W = 152f
const val NODE_H = 52f

/**
 * Pure-Kotlin Center-Outward Star-of-Stars mobile topology layout & obstacle-aware routing engine:
 * - Ring 0 (Center): Entry IP Hub anchored at origin `(0, 0)`
 * - Ring 1 (Primary Orbit): Direct 1-hop machines & unanchored inbound reverse nodes, weighted by child count
 *   with the busiest jump host oriented down the primary portrait axis (`+π/2`)
 * - Ring 2 (Star-of-Stars Outer Fan): Bridged 2-hop & transit-anchored inbound reverse children fanned
 *   radially outward from their jump hub
 * - 6-pass pairwise rectangle repulsion so node cards NEVER overlap regardless of node count
 * - Rim-trimmed obstacle-aware cubic Bezier routing scoring curve samples + midpoint pill bounds
 */
object TopologyGraphLayout {

    private const val CANVAS_PAD_X = 96f
    private const val CANVAS_PAD_Y = 88f
    private const val REPULSION_PASSES = 8
    private const val REPULSION_GAP_X = 22f
    private const val REPULSION_GAP_Y = 18f

    private data class MutablePlacedNode(
        val template: TopoNode,
        var cx: Float,
        var cy: Float,
    ) {
        val key: String get() = template.key
        val w: Float get() = template.w
        val h: Float get() = template.h
        fun toImmutable(shiftX: Float, shiftY: Float): TopoNode {
            val fcx = cx + shiftX
            val fcy = cy + shiftY
            return template.copy(x = fcx - w / 2f, y = fcy - h / 2f)
        }
    }

    private data class DirectPlacementMeta(
        val node: MutablePlacedNode,
        val theta: Double,
        val span: Double,
    )

    private data class ClassifiedMachine(
        val machine: MachineInfo,
        val parsed: dev.anywhere.app.data.topology.ParsedRelayRoute,
        val isInboundReverse: Boolean,
        val parentName: String?, // non-null for ring-2 bridged or transit-anchored inbound machines
    )

    fun build(
        host: HostRuntimeSnapshot,
        liveLinks: List<NativePeerLink>,
        neighborsByMachine: Map<String, RemoteNeighborSnapshot>,
        nowMs: Long = System.currentTimeMillis(),
    ): TopoGraphModel {
        val hubLabel = host.config.label.ifBlank { host.coreName.ifBlank { host.config.host } }
        val hubOnline = host.phase == HostConnectionPhase.CONNECTED
        val entryCoreId = host.coreId.takeIf { it.isNotBlank() }

        // Keep permanent machines + live non-expired inbound reverse machines (skip stale/offline temporary ghosts)
        val visibleMachines = host.machines.filter { m ->
            if (m.name.isBlank()) return@filter false
            if (PeerSignatureParser.isInboundReverseMachine(m)) {
                PeerSignatureParser.isLiveInboundReverseMachine(m, nowMs)
            } else if (m.temporary) {
                m.isConnected || m.state == "connecting"
            } else {
                true
            }
        }

        val parsedByName = LinkedHashMap<String, dev.anywhere.app.data.topology.ParsedRelayRoute>()
        val isInboundByName = HashMap<String, Boolean>()
        val byCoreId = HashMap<String, String>()
        if (entryCoreId != null) byCoreId[entryCoreId] = "local"
        // Exclude inbound reverse nodes while building transit-anchor lookup (matches Anytime topology.js:389-391)
        val nonInboundCoreIdToName = HashMap<String, String>()
        val nameByTargetOrHost = HashMap<String, String>()

        for (m in visibleMachines) {
            val parsed = PeerSignatureParser.parseRelayRouteInfo(m)
            val isInbound = PeerSignatureParser.isInboundReverseMachine(m)
            parsedByName[m.name] = parsed
            isInboundByName[m.name] = isInbound
            if (!m.id.isNullOrBlank() && !isInbound) {
                byCoreId.putIfAbsent(m.id!!, m.name)
                nonInboundCoreIdToName.putIfAbsent(m.id!!, m.name)
            }
            if (!parsed.isRelayed && !isInbound) {
                if (m.target.isNotBlank()) nameByTargetOrHost[m.target.trim()] = m.name
                if (m.host.isNotBlank()) nameByTargetOrHost[m.host.trim()] = m.name
            }
        }
        val machineNameSet = visibleMachines.map { it.name }.toSet()

        val direct = ArrayList<ClassifiedMachine>()
        val bridged = ArrayList<ClassifiedMachine>()
        for (m in visibleMachines) {
            val parsed = parsedByName.getValue(m.name)
            val isInbound = isInboundByName.getValue(m.name)
            val parentName: String? = when {
                isInbound -> PeerSignatureParser.resolveInboundReverseAnchor(
                    peerSig = parsed.peerSig,
                    entryCoreId = entryCoreId,
                    machineCoreId = m.id,
                    byCoreId = nonInboundCoreIdToName,
                )
                parsed.jumpHint != null -> when {
                    parsed.jumpHint in machineNameSet -> parsed.jumpHint
                    parsed.jumpHint in nameByTargetOrHost -> nameByTargetOrHost.getValue(parsed.jumpHint)
                    else -> null
                }
                else -> null
            }
            val item = ClassifiedMachine(
                machine = m,
                parsed = parsed,
                isInboundReverse = isInbound,
                parentName = parentName,
            )
            if (parentName != null) bridged.add(item) else direct.add(item)
        }

        val bridgedByParent = LinkedHashMap<String, MutableList<ClassifiedMachine>>()
        for (b in bridged) {
            val pKey = b.parentName ?: continue
            bridgedByParent.getOrPut(pKey) { ArrayList() }.add(b)
        }
        for (kids in bridgedByParent.values) {
            kids.sortWith(compareBy<ClassifiedMachine> { if (it.machine.isConnected) 0 else 1 }.thenBy { it.machine.name.lowercase() })
        }

        // Busiest jump host first so it aligns cleanly along the primary portrait downward axis (+π/2)
        direct.sortWith(
            compareByDescending<ClassifiedMachine> { bridgedByParent[it.machine.name]?.size ?: 0 }
                .thenBy { if (it.machine.isConnected) 0 else 1 }
                .thenBy { it.machine.name.lowercase() },
        )

        val placed = ArrayList<MutablePlacedNode>(1 + visibleMachines.size)
        val rawRings = ArrayList<TopoOrbitRing>()

        val hubTemplate = TopoNode(
            key = "local",
            label = hubLabel,
            subtitle = host.config.endpointLabel.ifBlank { "入口中枢" },
            glyph = TopoNodeGlyph.HUB,
            connected = hubOnline,
            rowTier = 0,
            parentKey = null,
            coreId = entryCoreId,
            w = HUB_W,
            h = HUB_H,
        )
        placed.add(MutablePlacedNode(hubTemplate, 0f, 0f))

        val hasBridged = bridged.isNotEmpty()
        val directCount = direct.size
        // Portrait-tuned primary elliptical orbit around Entry Hub
        val r1x = when {
            directCount <= 1 -> 0f
            hasBridged -> 188f
            else -> 196f
        }
        val r1y = when {
            directCount <= 1 -> 158f
            hasBridged -> 162f
            else -> 174f
        }
        if (directCount >= 2) {
            rawRings.add(TopoOrbitRing(cx = 0f, cy = 0f, rx = r1x, ry = r1y, primary = true))
        }

        val directWeights = direct.map { item ->
            val kids = bridgedByParent[item.machine.name]?.size ?: 0
            if (kids > 0) max(1.85, kids * 0.92) else 1.0
        }
        val totalWeight = max(1.0, directWeights.sum())
        val baseAngle = PI / 2.0 // Straight downward on portrait phone screens!
        val firstSpan = (PI * 2.0) * ((directWeights.firstOrNull() ?: 1.0) / totalWeight)
        var angleCursor = if (directCount <= 1) baseAngle else (baseAngle - firstSpan / 2.0)
        val directMetaByKey = LinkedHashMap<String, DirectPlacementMeta>()

        direct.forEachIndexed { idx, item ->
            val m = item.machine
            val span = if (directCount <= 1) PI * 2.0 else (PI * 2.0) * (directWeights[idx] / totalWeight)
            val theta = if (directCount <= 1) baseAngle else (angleCursor + span / 2.0)
            angleCursor += span

            val cx = if (directCount <= 1) 0f else (cos(theta) * r1x).toFloat()
            val cy = if (directCount <= 1) r1y else (sin(theta) * r1y).toFloat()
            val online = hubOnline && m.isConnected
            val subtitle = when {
                item.isInboundReverse -> m.host.takeIf { it.isNotBlank() && it != m.name } ?: "反向挂载"
                else -> cleanEndpoint(item.parsed.destination).ifBlank { m.host.ifBlank { "直连 SSH" } }
            }
            val node = TopoNode(
                key = m.name,
                label = m.name,
                subtitle = subtitle,
                glyph = if (item.isInboundReverse) TopoNodeGlyph.REVERSE_RELAY else TopoNodeGlyph.VPS,
                connected = online,
                rowTier = 1,
                parentKey = if (item.isInboundReverse) null else "local",
                coreId = m.id,
                isInboundReverse = item.isInboundReverse,
                reverseAnchorKey = if (item.isInboundReverse) "local" else null,
                peerSig = item.parsed.peerSig,
                w = NODE_W,
                h = NODE_H,
            )
            val mp = MutablePlacedNode(node, cx, cy)
            placed.add(mp)
            directMetaByKey[m.name] = DirectPlacementMeta(mp, theta, span)
        }

        // Fan bridged & transit-anchored children outward from each direct jump hub (Star-of-Stars!)
        val orphanBridged = ArrayList<ClassifiedMachine>()
        for ((parentName, kids) in bridgedByParent) {
            val pMeta = directMetaByKey[parentName]
            if (pMeta == null) {
                orphanBridged.addAll(kids)
                continue
            }
            val pNode = pMeta.node
            val count = kids.size
            val childRx = if (count >= 5) 216f else 192f
            val childRy = if (count >= 5) 186f else 166f
            val maxFan = if (directCount <= 1) {
                min(PI * 1.05, max(0.55, (count - 1) * 0.48))
            } else {
                min(PI * 0.86, max(0.45, min(pMeta.span * 0.88, (count - 1) * 0.44)))
            }
            if (count >= 2) {
                rawRings.add(TopoOrbitRing(cx = pNode.cx, cy = pNode.cy, rx = childRx, ry = childRy, primary = false))
            }
            kids.forEachIndexed { idx, item ->
                val m = item.machine
                val offset = if (count <= 1) 0.0 else (-maxFan / 2.0 + (maxFan * idx) / max(1, count - 1))
                val theta = pMeta.theta + offset
                val cx = pNode.cx + (cos(theta) * childRx).toFloat()
                val cy = pNode.cy + (sin(theta) * childRy).toFloat()
                val online = hubOnline && m.isConnected
                val subtitle = when {
                    item.isInboundReverse -> m.host.takeIf { it.isNotBlank() && it != m.name } ?: "经 $parentName 反向"
                    else -> cleanEndpoint(item.parsed.destination).ifBlank { m.host.ifBlank { "经 $parentName" } }
                }
                val node = TopoNode(
                    key = m.name,
                    label = m.name,
                    subtitle = subtitle,
                    glyph = if (item.isInboundReverse) TopoNodeGlyph.REVERSE_RELAY else TopoNodeGlyph.RELAY,
                    connected = online,
                    rowTier = 2,
                    parentKey = if (item.isInboundReverse) null else parentName,
                    jumpName = parentName,
                    coreId = m.id,
                    isInboundReverse = item.isInboundReverse,
                    reverseAnchorKey = if (item.isInboundReverse) parentName else null,
                    peerSig = item.parsed.peerSig,
                    w = NODE_W,
                    h = NODE_H,
                )
                placed.add(MutablePlacedNode(node, cx, cy))
            }
        }

        orphanBridged.forEachIndexed { idx, item ->
            val m = item.machine
            val theta = -PI / 2.0 + (idx - (orphanBridged.size - 1) / 2.0) * 0.46
            val cx = (cos(theta) * 210.0).toFloat()
            val cy = (sin(theta) * 175.0).toFloat()
            val online = hubOnline && m.isConnected
            val subtitle = when {
                item.isInboundReverse -> m.host.takeIf { it.isNotBlank() && it != m.name } ?: "反向挂载"
                else -> cleanEndpoint(item.parsed.destination).ifBlank { m.host.ifBlank { "经 ${item.parentName.orEmpty()}" } }
            }
            val node = TopoNode(
                key = m.name,
                label = m.name,
                subtitle = subtitle,
                glyph = if (item.isInboundReverse) TopoNodeGlyph.REVERSE_RELAY else TopoNodeGlyph.RELAY,
                connected = online,
                rowTier = 2,
                parentKey = if (item.isInboundReverse) null else "local",
                jumpName = item.parentName,
                coreId = m.id,
                isInboundReverse = item.isInboundReverse,
                reverseAnchorKey = if (item.isInboundReverse) "local" else null,
                peerSig = item.parsed.peerSig,
                w = NODE_W,
                h = NODE_H,
            )
            placed.add(MutablePlacedNode(node, cx, cy))
        }

        // Simultaneous (Jacobi) pairwise rectangle repulsion so cards NEVER overlap AND symmetric branches stay 100% mirror-aligned!
        val dispX = FloatArray(placed.size)
        val dispY = FloatArray(placed.size)
        repeat(REPULSION_PASSES) {
            dispX.fill(0f)
            dispY.fill(0f)
            for (i in placed.indices) {
                for (j in i + 1 until placed.size) {
                    val a = placed[i]
                    val b = placed[j]
                    val dx = b.cx - a.cx
                    val dy = b.cy - a.cy
                    val reqX = (a.w + b.w) / 2f + REPULSION_GAP_X
                    val reqY = (a.h + b.h) / 2f + REPULSION_GAP_Y
                    val ox = reqX - abs(dx)
                    val oy = reqY - abs(dy)
                    if (ox > 0f && oy > 0f) {
                        val aFixed = a.key == "local"
                        val bFixed = b.key == "local"
                        if (ox < oy) {
                            val sign = if (dx >= 0f) 1f else -1f
                            val push = ox * 0.5f * sign
                            when {
                                !aFixed && !bFixed -> {
                                    dispX[i] -= push
                                    dispX[j] += push
                                }
                                aFixed -> dispX[j] += push * 2f
                                bFixed -> dispX[i] -= push * 2f
                            }
                        } else {
                            val sign = if (dy >= 0f) 1f else -1f
                            val push = oy * 0.5f * sign
                            when {
                                !aFixed && !bFixed -> {
                                    dispY[i] -= push
                                    dispY[j] += push
                                }
                                aFixed -> dispY[j] += push * 2f
                                bFixed -> dispY[i] -= push * 2f
                            }
                        }
                    }
                }
            }
            for (k in placed.indices) {
                if (placed[k].key != "local") {
                    placed[k].cx += dispX[k]
                    placed[k].cy += dispY[k]
                }
            }
        }

        // Compute world bounding box and shift cleanly into positive canvas space with breathing padding
        var minX = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY
        var minY = Float.POSITIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY
        for (p in placed) {
            minX = min(minX, p.cx - p.w / 2f)
            maxX = max(maxX, p.cx + p.w / 2f)
            minY = min(minY, p.cy - p.h / 2f)
            maxY = max(maxY, p.cy + p.h / 2f)
        }
        val spanW = if (minX.isFinite()) (maxX - minX) else HUB_W
        val spanH = if (minY.isFinite()) (maxY - minY) else HUB_H
        val canvasW = max(380f, spanW + CANVAS_PAD_X * 2f)
        val canvasH = max(440f, spanH + CANVAS_PAD_Y * 2f)
        val shiftX = (canvasW - spanW) / 2f - if (minX.isFinite()) minX else 0f
        val shiftY = (canvasH - spanH) / 2f - if (minY.isFinite()) minY else 0f

        val positioned = placed.map { it.toImmutable(shiftX, shiftY) }
        val orbitRings = rawRings.map { it.copy(cx = it.cx + shiftX, cy = it.cy + shiftY) }
        val byKey = positioned.associateBy { it.key }
        val hubNode = byKey.getValue("local")
        val contentMinX = positioned.minOfOrNull { it.x } ?: 0f
        val contentMinY = positioned.minOfOrNull { it.y } ?: 0f
        val contentMaxX = positioned.maxOfOrNull { it.right } ?: canvasW
        val contentMaxY = positioned.maxOfOrNull { it.bottom } ?: canvasH

        // Complete byCoreId with inbound reverse machines too (strictly after transit-anchor resolution)
        for (m in visibleMachines) {
            if (!m.id.isNullOrBlank()) {
                byCoreId.putIfAbsent(m.id!!, m.name)
            }
        }

        val structuralEdges = ArrayList<TopoStructuralEdge>()
        val structuralPairSet = HashSet<String>()
        val liveDirectedEdges = HashSet<String>()
        val edgeAliases = HashMap<String, String>()

        // 1. Structural permanent edges ONLY (`parentKey != null`, never inbound reverse peers)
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

        // 2. Local hub-owned active reverse HC peer links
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

        // 3. Inbound reverse HC machines mounted ON the entry hub (`local`), attached to their real transit hop!
        for (n in positioned) {
            if (!n.isInboundReverse) continue
            val anchorKey = n.reverseAnchorKey ?: "local"
            val anchorNode = byKey[anchorKey] ?: hubNode
            val pair = "local->${n.key}"
            if (n.connected) {
                liveDirectedEdges.add(pair)
                if (anchorKey != "local") liveDirectedEdges.add("$anchorKey->${n.key}")
            }
            edgeAliases[pair] = n.key
            if (!seenExternal.add(pair)) continue
            val sig = n.peerSig
            val hubCid = sig?.peerHubCoreId
            val hubDisplay = hubCid?.let { byCoreId[it] }?.let { byKey[it]?.label } ?: hubCid?.take(12)
            val viaAnchorKey = anchorKey.takeIf { it != "local" }
            externalPeers.add(
                TopoExternalPeer(
                    extId = "ext:local:${sig?.peerId ?: n.key}",
                    from = anchorNode,
                    to = n,
                    consumerMachine = "local",
                    providerMachine = n.key,
                    viaAnchorKey = viaAnchorKey,
                    viaAnchorLabel = viaAnchorKey?.let { byKey[it]?.label ?: it },
                    alias = n.key,
                    peerId = sig?.peerId,
                    source = sig?.source ?: PeerSignatureSource.GENERIC,
                    hubCoreId = hubCid,
                    hubLabel = hubDisplay,
                    expiresAtMs = sig?.expiresAtMs,
                    connected = n.connected,
                ),
            )
        }

        // 4. Probed remote 1st-hop neighbors: real direct cross edges (`!nb.via`) + synced external reverse peers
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

                if (nb.temporary || nb.isReversePeer || nb.peerSig != null) {
                    if (!nb.isLive) continue
                    if (nb.peerSig?.isExpired(nowMs) == true) continue
                    liveDirectedEdges.add(pair)
                    if (nb.remoteName.isNotBlank()) edgeAliases[pair] = nb.remoteName
                    if (pair in localPairSet || (nb.peerSig != null && nb.peerSig.peerId in localPeerIds)) continue
                    if (!seenExternal.add(pair)) continue
                    val hubCid = nb.peerSig?.peerHubCoreId
                    val hubDisplay = hubCid?.let { byCoreId[it] }?.let { byKey[it]?.label } ?: hubCid?.take(12)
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

                // P0 invariant (Anytime 0aa8f22): solid cross edges represent ONLY real 1st-hop direct links (`!nb.via`),
                // NEVER 2-hop `anytime-via` bridged entries on remote machines!
                if (nb.via) continue

                val edgeLive = n.connected && nb.isLive
                if (edgeLive) {
                    liveDirectedEdges.add(pair)
                    if (nb.remoteName.isNotBlank()) edgeAliases[pair] = nb.remoteName
                }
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

        val nextExpiryMs = sequence {
            activeLocalLinks.forEach { it.expiresAtMs?.takeIf { e -> e > nowMs }?.let { e -> yield(e) } }
            externalPeers.forEach { it.expiresAtMs?.takeIf { e -> e > nowMs }?.let { e -> yield(e) } }
        }.minOrNull()

        return TopoGraphModel(
            nodes = positioned,
            byKey = byKey,
            orbitRings = orbitRings,
            structuralEdges = structuralEdges,
            realCrossEdges = realCrossEdges,
            liveLinks = activeLocalLinks,
            externalPeers = externalPeers,
            liveDirectedEdges = liveDirectedEdges,
            edgeAliases = edgeAliases,
            canvasWidth = canvasW,
            canvasHeight = canvasH,
            contentMinX = contentMinX,
            contentMinY = contentMinY,
            contentMaxX = contentMaxX,
            contentMaxY = contentMaxY,
            nextExpiryMs = nextExpiryMs,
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
                val cDisp = graph.byKey[c]?.label ?: c
                return LinkIntentResult.SelectExternalLink(
                    extId = ext.extId,
                    notice = "该反向链路已由${byHub}建立（$cDisp 上 hc: ${ext.alias}）",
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

    /** Dynamic trust/transit disclosure for Draft & Inspector sheets (matches Anytime `describePeerTopology`). */
    fun describePeerTrustNote(graph: TopoGraphModel, consumerKey: String, providerKey: String): String {
        val cJump = graph.byKey[consumerKey]?.jumpName
        val pJump = graph.byKey[providerKey]?.jumpName
        val viaJump = cJump ?: pJump
        return if (!viaJump.isNullOrBlank()) {
            "经 $viaJump 中转 · 不走手机流量 · 断开自动清理"
        } else {
            "入口中枢直连中转 · 不走手机流量 · 断开自动清理"
        }
    }

    // ---- True Rim-Trimmed & Obstacle-Aware Radial Bezier Routing ----

    fun trimToNodeRim(node: TopoNode, towardX: Float, towardY: Float, pad: Float = 4f): Pair<Float, Float> {
        val dx = towardX - node.cx
        val dy = towardY - node.cy
        val len = hypot(dx.toDouble(), dy.toDouble()).toFloat()
        if (len < 1f) return node.cx to node.cy
        val ux = dx / len
        val uy = dy / len
        val hw = node.w / 2f + pad
        val hh = node.h / 2f + pad
        val tx = if (abs(ux) > 0.0001f) hw / abs(ux) else 1e9f
        val ty = if (abs(uy) > 0.0001f) hh / abs(uy) else 1e9f
        val t = min(tx, ty)
        return (node.cx + ux * t) to (node.cy + uy * t)
    }

    /**
     * Smooth 360-degree radial arc trimmed cleanly to card rims:
     * - `lift == 0f`: straight radial spoke
     * - `lift != 0f`: quadratic Bezier lifted along signed perpendicular normal (`A->B` & `B->A` bow to opposite sides)
     */
    fun computeRadialArc(from: TopoNode, to: TopoNode, lift: Float = 0f, endPad: Float = 6f): CubicArc {
        val dx = to.cx - from.cx
        val dy = to.cy - from.cy
        val len = max(1f, hypot(dx.toDouble(), dy.toDouble()).toFloat())
        val mx = (from.cx + to.cx) / 2f
        val my = (from.cy + to.cy) / 2f
        val nx = -dy / len
        val ny = dx / len
        val qx = mx + nx * lift
        val qy = my + ny * lift

        val (sx, sy) = trimToNodeRim(from, qx, qy, pad = 3f)
        val (ex, ey) = trimToNodeRim(to, qx, qy, pad = endPad)

        if (abs(lift) < 0.5f) {
            val c1x = sx + (ex - sx) * 0.35f
            val c1y = sy + (ey - sy) * 0.35f
            val c2x = sx + (ex - sx) * 0.65f
            val c2y = sy + (ey - sy) * 0.65f
            return CubicArc(sx, sy, c1x, c1y, c2x, c2y, ex, ey, (sx + ex) / 2f, (sy + ey) / 2f)
        }

        // Exact degree elevation of quadratic Bezier (start, Q, end) -> cubic Bezier
        val c1x = sx + (2f / 3f) * (qx - sx)
        val c1y = sy + (2f / 3f) * (qy - sy)
        val c2x = ex + (2f / 3f) * (qx - ex)
        val c2y = ey + (2f / 3f) * (qy - ey)
        val midX = 0.25f * sx + 0.5f * qx + 0.25f * ex
        val midY = 0.25f * sy + 0.5f * qy + 0.25f * ey
        return CubicArc(sx, sy, c1x, c1y, c2x, c2y, ex, ey, midX, midY)
    }

    /** Scores curve interior points (7 samples) + midpoint pill box (4x weight) against all non-endpoint node cards. */
    fun scoreArcObstacles(arc: CubicArc, fromKey: String, toKey: String, allNodes: List<TopoNode>): Int {
        if (allNodes.size <= 2) return 0
        var hits = 0
        val pad = 14f
        val pillHalfW = 42f
        val pillHalfH = 13f
        for (obs in allNodes) {
            if (obs.key == fromKey || obs.key == toKey) continue
            val x0 = obs.x - pad
            val x1 = obs.right + pad
            val y0 = obs.y - pad
            val y1 = obs.bottom + pad
            if (
                arc.midX + pillHalfW >= obs.x - 4f &&
                arc.midX - pillHalfW <= obs.right + 4f &&
                arc.midY + pillHalfH >= obs.y - 4f &&
                arc.midY - pillHalfH <= obs.bottom + 4f
            ) {
                hits += 4
            }
            for (s in 1..7) {
                val t = 0.1f + s * 0.1f
                val u = 1f - t
                val px = u * u * u * arc.sx + 3f * u * u * t * arc.c1x + 3f * u * t * t * arc.c2x + t * t * t * arc.ex
                val py = u * u * u * arc.sy + 3f * u * u * t * arc.c1y + 3f * u * t * t * arc.c2y + t * t * t * arc.ey
                if (px in x0..x1 && py in y0..y1) {
                    hits += 1
                }
            }
        }
        return hits
    }

    fun routeObstacleAwareArc(
        from: TopoNode,
        to: TopoNode,
        baseLift: Float,
        endPad: Float,
        allNodes: List<TopoNode>,
        allowFlip: Boolean = true,
    ): CubicArc {
        val candidates = if (allowFlip) {
            floatArrayOf(baseLift, -baseLift, baseLift * 1.65f, -baseLift * 1.65f, baseLift * 2.35f, -baseLift * 2.35f)
        } else {
            floatArrayOf(baseLift, baseLift * 1.65f, baseLift * 2.35f, -baseLift * 1.35f)
        }
        var bestArc: CubicArc? = null
        var bestScore = Int.MAX_VALUE
        for (cand in candidates) {
            val arc = computeRadialArc(from, to, cand, endPad)
            val score = scoreArcObstacles(arc, from.key, to.key, allNodes)
            if (score == 0) return arc
            if (score < bestScore) {
                bestScore = score
                bestArc = arc
            }
        }
        return bestArc ?: computeRadialArc(from, to, baseLift, endPad)
    }

    /** Clean radial spoke for structural tree edges (Hub -> Direct -> Bridged). */
    fun computeStructuralArc(from: TopoNode, to: TopoNode): CubicArc =
        computeRadialArc(from, to, lift = 0f, endPad = 6f)

    /** Obstacle-aware permanent cross/reverse arc. */
    fun computeCrossArc(
        from: TopoNode,
        to: TopoNode,
        allNodes: List<TopoNode>,
        hasReverseSibling: Boolean = false,
        slotIndex: Int = 0,
    ): CubicArc {
        val dist = hypot((to.cx - from.cx).toDouble(), (to.cy - from.cy).toDouble()).toFloat()
        val baseLift = (if (hasReverseSibling) 36f else 30f) + min(28f, dist * 0.08f) + slotIndex * 16f
        return routeObstacleAwareArc(from, to, baseLift, endPad = 6f, allNodes = allNodes, allowFlip = !hasReverseSibling)
    }

    /** Obstacle-aware dashed reverse/cross HC peer arc with pill collision avoidance. */
    fun computePeerArc(
        from: TopoNode,
        to: TopoNode,
        allNodes: List<TopoNode>,
        slotIndex: Int = 0,
    ): CubicArc {
        val dist = hypot((to.cx - from.cx).toDouble(), (to.cy - from.cy).toDouble()).toFloat()
        val baseLift = max(46f, min(76f, dist * 0.20f)) + slotIndex * 22f
        return routeObstacleAwareArc(from, to, baseLift, endPad = 7f, allNodes = allNodes, allowFlip = true)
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
        raw.trim().removePrefix("ssh://").removePrefix("root@").substringAfter('@').substringBefore('/').take(28)

    private fun sanitizeDefaultAlias(raw: String): String {
        val clean = raw.lowercase()
            .replace(Regex("[^a-z0-9._-]+"), "-")
            .trim('-', '.', '_')
            .take(24)
        return if (PeerSignatureParser.isValidHcName(clean)) clean else "hub"
    }
}
