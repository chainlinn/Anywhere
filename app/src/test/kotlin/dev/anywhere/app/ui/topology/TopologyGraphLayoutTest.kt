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
}
