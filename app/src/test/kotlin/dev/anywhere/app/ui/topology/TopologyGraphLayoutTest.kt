package dev.anywhere.app.ui.topology

import dev.anywhere.app.data.HostConnectionPhase
import dev.anywhere.app.data.HostRuntimeSnapshot
import dev.anywhere.app.data.topology.NativePeerEndpoint
import dev.anywhere.app.data.topology.NativePeerLink
import dev.anywhere.app.data.topology.PeerSignatureSource
import dev.anywhere.app.data.topology.PeerTunnelSignature
import dev.anywhere.app.data.topology.RemoteNeighborEntry
import dev.anywhere.app.data.topology.RemoteNeighborSnapshot
import dev.anywhere.core.protocol.MachineInfo
import dev.anywhere.core.ssh.IpHostConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TopologyGraphLayoutTest {

    private fun sampleHost(): HostRuntimeSnapshot {
        val cfg = IpHostConfig(id = "h1", label = "mac-mini", host = "10.0.0.1", username = "santu")
        return HostRuntimeSnapshot(
            config = cfg,
            phase = HostConnectionPhase.CONNECTED,
            coreId = "core-local",
            coreName = "mac-mini",
            machines = listOf(
                MachineInfo(name = "company", target = "100.124.65.70", id = "core-company", state = "connected"),
                MachineInfo(
                    name = "cloud-dev",
                    target = "anytime-via 100.124.65.70 rf-dev.company.lan",
                    via = true,
                    id = "core-cloud",
                    state = "connected",
                ),
            ),
        )
    }

    @Test
    fun buildsVerticalTieredGraphAndFiltersExpiredExternalPeers() {
        val now = 1_800_000_000_000L
        val host = sampleHost()
        val neighbors = mapOf(
            "company" to RemoteNeighborSnapshot(
                machineName = "company",
                coreId = "core-company",
                fetchedAtMs = now,
                neighbors = listOf(
                    // Valid synced external peer from Anytime desktop -> should appear
                    RemoteNeighborEntry(
                        remoteName = "santu-mac",
                        coreId = "core-local",
                        host = "mac-mini",
                        sanitizedTarget = "",
                        via = true,
                        temporary = false,
                        remoteState = "connected",
                        peerSig = PeerTunnelSignature(
                            source = PeerSignatureSource.ANYTIME,
                            peerId = "at-live",
                            peerHubCoreId = "core-other-mac",
                            expiresAtMs = now + 600_000L,
                        ),
                    ),
                    // Expired external peer -> must be filtered out
                    RemoteNeighborEntry(
                        remoteName = "stale-mac",
                        coreId = "core-local",
                        host = "mac-mini",
                        sanitizedTarget = "",
                        via = true,
                        temporary = true,
                        remoteState = "disconnected",
                        peerSig = PeerTunnelSignature(
                            source = PeerSignatureSource.ANYTIME,
                            peerId = "at-expired",
                            peerHubCoreId = "core-other-mac",
                            expiresAtMs = now - 60_000L,
                        ),
                    ),
                ),
            ),
        )

        val graph = TopologyGraphLayout.build(
            host = host,
            liveLinks = emptyList(),
            neighborsByMachine = neighbors,
            nowMs = now,
        )

        assertEquals(3, graph.nodes.size)
        assertEquals(0, graph.byKey["local"]!!.rowTier)
        assertEquals(1, graph.byKey["company"]!!.rowTier)
        assertEquals(2, graph.byKey["cloud-dev"]!!.rowTier)

        assertEquals(2, graph.structuralEdges.size)
        assertEquals(1, graph.externalPeers.size)
        assertEquals("santu-mac", graph.externalPeers[0].alias)
        assertEquals("company", graph.externalPeers[0].consumerMachine)
        assertEquals("local", graph.externalPeers[0].providerMachine)
    }

    @Test
    fun resolveLinkIntentAutoFlipsForwardStructuralEdgeAndDetectsExistingLink() {
        val now = 1_800_000_000_000L
        val host = sampleHost()
        val graph = TopologyGraphLayout.build(
            host = host,
            liveLinks = emptyList(),
            neighborsByMachine = emptyMap(),
            nowMs = now,
        )

        // Clicking local -> company (already structurally connected forward) smartly flips to reverse draft: company -> local
        val flipped = TopologyGraphLayout.resolveLinkIntent(graph, "local", "company")
        assertTrue(flipped is LinkIntentResult.OpenDraft)
        val draft = flipped as LinkIntentResult.OpenDraft
        assertEquals("company", draft.consumerKey)
        assertEquals("local", draft.providerKey)
        assertTrue(draft.autoFlipped)

        // When a live local link already exists on company -> local, clicking either direction selects it
        val existingLink = NativePeerLink(
            linkId = "lnk-1",
            alias = "mac-mini",
            consumer = NativePeerEndpoint(machine = "company", coreId = "core-company"),
            provider = NativePeerEndpoint(machine = "local", coreId = "core-local"),
            state = "active",
        )
        val graphWithLink = TopologyGraphLayout.build(
            host = host,
            liveLinks = listOf(existingLink),
            neighborsByMachine = emptyMap(),
            nowMs = now,
        )
        val sel = TopologyGraphLayout.resolveLinkIntent(graphWithLink, "company", "local")
        assertTrue(sel is LinkIntentResult.SelectLocalLink)
        assertEquals("lnk-1", (sel as LinkIntentResult.SelectLocalLink).linkId)
    }

    @Test
    fun remoteViaBridgedNeighborsNeverCreateFakeDirectCrossEdges() {
        val now = 1_800_000_000_000L
        val cfg = IpHostConfig(id = "h1", label = "mac-mini", host = "10.0.0.1", username = "santu")
        val host = HostRuntimeSnapshot(
            config = cfg,
            phase = HostConnectionPhase.CONNECTED,
            coreId = "core-local",
            coreName = "mac-mini",
            machines = listOf(
                MachineInfo(name = "company", target = "100.124.65.70", id = "core-company", state = "connected"),
                MachineInfo(name = "home", target = "100.64.0.10", id = "core-home", state = "connected"),
                MachineInfo(
                    name = "home-nas",
                    target = "anytime-via home 192.168.1.9",
                    via = true,
                    id = "core-nas",
                    state = "connected",
                ),
            ),
        )
        // `company` has a 2-hop `anytime-via` entry to `home-nas` (via = true, NOT a reverse peer)
        val neighbors = mapOf(
            "company" to RemoteNeighborSnapshot(
                machineName = "company",
                coreId = "core-company",
                fetchedAtMs = now,
                neighbors = listOf(
                    RemoteNeighborEntry(
                        remoteName = "home-nas",
                        coreId = "core-nas",
                        host = "192.168.1.9",
                        sanitizedTarget = "",
                        via = true,
                        temporary = false,
                        remoteState = "connected",
                        peerSig = null,
                    ),
                ),
            ),
        )

        val graph = TopologyGraphLayout.build(host, emptyList(), neighbors, now)
        // Must NOT emit a fake 1-hop solid cross edge or pollute `liveDirectedEdges`
        assertTrue(graph.realCrossEdges.isEmpty())
        assertTrue("company->home-nas" !in graph.liveDirectedEdges)
        // Clicking company -> home-nas should open a real reverse draft!
        val intent = TopologyGraphLayout.resolveLinkIntent(graph, "company", "home-nas")
        assertTrue(intent is LinkIntentResult.OpenDraft)
    }

    @Test
    fun entryHubInboundReverseMachineBecomesAnchoredExternalPeerNotStructuralEdge() {
        val now = 1_800_000_000_000L
        val cfg = IpHostConfig(id = "h1", label = "home-mac", host = "10.0.0.1", username = "santu")
        val host = HostRuntimeSnapshot(
            config = cfg,
            phase = HostConnectionPhase.CONNECTED,
            coreId = "core-home",
            coreName = "home-mac",
            machines = listOf(
                MachineInfo(name = "company", target = "100.124.65.70", id = "core-company", state = "connected"),
                MachineInfo(
                    name = "mmm",
                    target = "ANYTIME_PEER_ID=p777 ANYTIME_PEER_HUB=core-mmm ANYTIME_PEER_VIA=core-company ANYTIME_PEER_EXP=0 python3 ...",
                    via = true,
                    temporary = false,
                    id = "core-mmm",
                    host = "mmm.local",
                    state = "connected",
                ),
            ),
        )

        val graph = TopologyGraphLayout.build(host, emptyList(), emptyMap(), now)
        // Only `local -> company` is a permanent structural edge
        assertEquals(1, graph.structuralEdges.size)
        assertEquals("company", graph.structuralEdges[0].to.key)

        // Inbound `mmm` appears as an inspectable & removable externalPeer anchored behind `company`
        assertEquals(1, graph.externalPeers.size)
        val ext = graph.externalPeers[0]
        assertEquals("local", ext.consumerMachine)
        assertEquals("mmm", ext.providerMachine)
        assertEquals("company", ext.viaAnchorKey)
        assertEquals("company", ext.from.key)
        assertEquals("mmm", ext.to.key)
        assertEquals("p777", ext.peerId)
        assertEquals(PeerSignatureSource.ANYTIME, ext.source)
    }

    @Test
    fun starOfStarsRepulsionPreventsNodeOverlapsAndRoutesAroundObstacles() {
        val now = 1_800_000_000_000L
        val cfg = IpHostConfig(id = "h1", label = "mac-mini", host = "10.0.0.1", username = "santu")
        val machines = listOf(
            MachineInfo(name = "company", target = "100.124.65.70", id = "c-1", state = "connected"),
            MachineInfo(name = "home", target = "100.64.0.2", id = "c-2", state = "connected"),
            MachineInfo(name = "vps-us", target = "1.2.3.4", id = "c-3", state = "connected"),
            MachineInfo(name = "vps-jp", target = "5.6.7.8", id = "c-4", state = "connected"),
            MachineInfo(name = "cloud-dev", target = "anytime-via company 10.1.0.1", via = true, id = "c-5", state = "connected"),
            MachineInfo(name = "aliyun", target = "anytime-via company 10.1.0.2", via = true, id = "c-6", state = "connected"),
            MachineInfo(name = "pve", target = "anytime-via company 10.1.0.3", via = true, id = "c-7", state = "connected"),
            MachineInfo(name = "cpa", target = "anytime-via company 10.1.0.4", via = true, id = "c-8", state = "connected"),
            MachineInfo(name = "gpu-01", target = "anytime-via home 192.168.1.50", via = true, id = "c-9", state = "connected"),
            MachineInfo(name = "nas-01", target = "anytime-via home 192.168.1.51", via = true, id = "c-10", state = "connected"),
        )
        val host = HostRuntimeSnapshot(
            config = cfg,
            phase = HostConnectionPhase.CONNECTED,
            coreId = "core-local",
            coreName = "mac-mini",
            machines = machines,
        )

        val graph = TopologyGraphLayout.build(host, emptyList(), emptyMap(), now)
        assertEquals(11, graph.nodes.size)
        assertTrue(graph.orbitRings.size >= 2)

        // Verify ZERO card-to-card overlaps after 6-pass pairwise repulsion
        for (i in graph.nodes.indices) {
            for (j in i + 1 until graph.nodes.size) {
                val a = graph.nodes[i]
                val b = graph.nodes[j]
                val overlapX = a.x < b.right && b.x < a.right
                val overlapY = a.y < b.bottom && b.y < a.bottom
                assertTrue("Nodes ${a.key} and ${b.key} must not overlap", !(overlapX && overlapY))
            }
        }

        // Verify obstacle-aware peer arc avoids a directly intervening card
        val left = TopoNode(key = "a", label = "a", subtitle = "", glyph = TopoNodeGlyph.VPS, connected = true, rowTier = 1, parentKey = "local", x = 40f, y = 200f)
        val mid = TopoNode(key = "mid", label = "mid", subtitle = "", glyph = TopoNodeGlyph.HUB, connected = true, rowTier = 0, parentKey = null, x = 260f, y = 200f)
        val right = TopoNode(key = "b", label = "b", subtitle = "", glyph = TopoNodeGlyph.VPS, connected = true, rowTier = 1, parentKey = "local", x = 480f, y = 200f)
        val arc = TopologyGraphLayout.computePeerArc(left, right, listOf(left, mid, right), slotIndex = 0)
        assertEquals(0, TopologyGraphLayout.scoreArcObstacles(arc, left.key, right.key, listOf(left, mid, right)))

        // Verify dynamic transit trust note
        assertTrue(TopologyGraphLayout.describePeerTrustNote(graph, "cloud-dev", "local").contains("经 company 中转"))
        assertTrue(TopologyGraphLayout.describePeerTrustNote(graph, "company", "local").contains("入口中枢直连中转"))
    }

    @Test
    fun jacobiRepulsionKeepsSymmetricTenNodeStarMirrorAlignedAndTightBounds() {
        val now = 1_800_000_000_000L
        val cfg = IpHostConfig(id = "h1", label = "dev", host = "100.123.104.8", username = "santu")
        val host = HostRuntimeSnapshot(
            config = cfg,
            phase = HostConnectionPhase.CONNECTED,
            coreId = "core-dev",
            coreName = "dev",
            machines = listOf(
                MachineInfo(name = "bohrium", target = "70.20.99.5", id = "c-1", state = "connected"),
                MachineInfo(name = "pve", target = "100.115.174.120", id = "c-2", state = "connected"),
                MachineInfo(name = "stt", target = "100.64.0.9", id = "c-3", state = "connected"),
                MachineInfo(name = "company", target = "100.124.65.70", id = "c-4", state = "connected"),
                MachineInfo(name = "cloud-dev", target = "anytime-via company rf-dev.company.lan", via = true, id = "c-5", state = "connected"),
                MachineInfo(name = "company-aliyun", target = "anytime-via company 8.148.254.43", via = true, id = "c-6", state = "connected"),
                MachineInfo(name = "company-cpa", target = "anytime-via company 38.207.186.191", via = true, id = "c-7", state = "connected"),
                MachineInfo(name = "company-pve", target = "anytime-via company 100.64.195.58", via = true, id = "c-8", state = "connected"),
                MachineInfo(name = "fnos", target = "anytime-via company 192.168.1.9", via = true, id = "c-9", state = "connected"),
            ),
        )

        val graph = TopologyGraphLayout.build(host, emptyList(), emptyMap(), now)
        assertEquals(10, graph.nodes.size)

        // Exact left-right mirror symmetry after Jacobi simultaneous repulsion
        val bohrium = graph.byKey.getValue("bohrium")
        val stt = graph.byKey.getValue("stt")
        val fnos = graph.byKey.getValue("fnos")
        val cloudDev = graph.byKey.getValue("cloud-dev")
        val companyPve = graph.byKey.getValue("company-pve")
        val companyAliyun = graph.byKey.getValue("company-aliyun")
        assertTrue("bohrium and stt should be vertically aligned", kotlin.math.abs(bohrium.cy - stt.cy) < 0.05f)
        assertTrue("fnos and cloud-dev should be vertically aligned", kotlin.math.abs(fnos.cy - cloudDev.cy) < 0.05f)
        assertTrue("company-pve and company-aliyun should be vertically aligned", kotlin.math.abs(companyPve.cy - companyAliyun.cy) < 0.05f)

        // Tight contentBounds strictly narrower than padded canvas so fitCamera frames closely
        assertTrue(graph.contentMinX > 0f)
        assertTrue(graph.contentMaxX < graph.canvasWidth)
        assertTrue((graph.contentMaxX - graph.contentMinX) < graph.canvasWidth - 100f)
    }
}
