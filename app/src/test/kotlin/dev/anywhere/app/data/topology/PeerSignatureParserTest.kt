package dev.anywhere.app.data.topology

import dev.anywhere.core.protocol.MachineInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PeerSignatureParserTest {

    @Test
    fun parsePeerSignatureRecognizesAnywhereAndAnytimeTags() {
        val awTarget =
            "sh -c 'ANYWHERE_PEER_ID=p123 ANYWHERE_PEER_HUB=core-hub-full-id ANYWHERE_PEER_VIA=core-jump-full-id ANYWHERE_PEER_EXP=1890000000 exec python3 -c ...'"
        val aw = PeerSignatureParser.parsePeerSignature(awTarget)
        assertNotNull(aw)
        assertEquals(PeerSignatureSource.ANYWHERE, aw!!.source)
        assertEquals("p123", aw.peerId)
        assertEquals("core-hub-full-id", aw.peerHubCoreId)
        assertEquals("core-jump-full-id", aw.peerViaCoreId)
        assertEquals(1890000000_000L, aw.expiresAtMs)

        val atTarget =
            "sh -c 'ANYTIME_PEER_ID=at99 ANYTIME_PEER_HUB=mac-core-id ANYTIME_PEER_VIA=local ANYTIME_PEER_EXP=0 exec python3 -c ...'"
        val at = PeerSignatureParser.parsePeerSignature(atTarget)
        assertNotNull(at)
        assertEquals(PeerSignatureSource.ANYTIME, at!!.source)
        assertEquals("at99", at.peerId)
        assertEquals("mac-core-id", at.peerHubCoreId)
        assertNull(at.peerViaCoreId) // "local" is normalized to null
        assertNull(at.expiresAtMs)
    }

    @Test
    fun parseRelayRouteInfoHandlesNativeSshJumpAndAnytimeVia() {
        val sshJ = MachineInfo(
            name = "gpu-box",
            target = "ssh -J ops@10.0.0.5 gpu-internal.lan",
            via = true,
            host = "gpu-internal",
        )
        val r1 = PeerSignatureParser.parseRelayRouteInfo(sshJ)
        assertTrue(r1.isRelayed)
        assertEquals("10.0.0.5", r1.jumpHint)
        assertEquals("gpu-internal.lan", r1.destination)

        val proxyJump = MachineInfo(
            name = "db-node",
            target = "ssh -o ProxyJump=bastion.lan:2222 192.168.50.9",
            via = true,
            host = "db-node",
        )
        val r2 = PeerSignatureParser.parseRelayRouteInfo(proxyJump)
        assertTrue(r2.isRelayed)
        assertEquals("bastion.lan", r2.jumpHint)
        assertEquals("192.168.50.9", r2.destination)

        val anytimeVia = MachineInfo(
            name = "company-dev",
            target = "anytime-via 100.124.65.70 rf-dev.company.lan",
            via = true,
        )
        val r3 = PeerSignatureParser.parseRelayRouteInfo(anytimeVia)
        assertTrue(r3.isRelayed)
        assertEquals("100.124.65.70", r3.jumpHint)
        assertEquals("rf-dev.company.lan", r3.destination)
    }

    @Test
    fun resolveInboundReverseAnchorPrefersPeerViaOverPeerHub() {
        val byCore = mapOf(
            "core-jump" to "company-jump",
            "core-hub" to "mac-mini",
            "core-self" to "cloud-box",
        )
        val sigWithVia = PeerTunnelSignature(
            source = PeerSignatureSource.ANYWHERE,
            peerId = "lnk1",
            peerHubCoreId = "core-hub",
            peerViaCoreId = "core-jump",
        )
        assertEquals(
            "company-jump",
            PeerSignatureParser.resolveInboundReverseAnchor(
                peerSig = sigWithVia,
                entryCoreId = "core-entry",
                machineCoreId = "core-self",
                byCoreId = byCore,
            ),
        )

        // When peerVia is absent, falls back to peerHub unless it equals entryCoreId
        val sigDirect = PeerTunnelSignature(
            source = PeerSignatureSource.ANYTIME,
            peerId = "lnk2",
            peerHubCoreId = "core-entry",
            peerViaCoreId = null,
        )
        assertNull(
            PeerSignatureParser.resolveInboundReverseAnchor(
                peerSig = sigDirect,
                entryCoreId = "core-entry",
                machineCoreId = "core-self",
                byCoreId = byCore,
            ),
        )
    }

    @Test
    fun sanitizeDiagnosticRedactsAuthTokensAndPreservesUuids() {
        val raw = "auth failed: ANYWHERE_HC_AUTH AbCdEfGhIjKlMnOpQrStUvWxYz01234567890123456789012 for 123e4567-e89b-12d3-a456-426614174000"
        val clean = PeerSignatureParser.sanitizeDiagnostic(raw)
        assertFalse(clean.contains("AbCdEfGhIjKlMnOp"))
        assertTrue(clean.contains("[REDACTED]"))
        assertTrue(clean.contains("123e4567-e89b-12d3-a456-426614174000"))
    }

    @Test
    fun validHcNameAndVerifyCommandRejectUnsafeNames() {
        assertTrue(PeerSignatureParser.isValidHcName("company-dev_1.lan"))
        assertFalse(PeerSignatureParser.isValidHcName(""))
        assertFalse(PeerSignatureParser.isValidHcName("-bad"))
        assertFalse(PeerSignatureParser.isValidHcName("a;rm -rf /"))

        val cmd = PeerSignatureParser.buildSafeVerifyCommand("mac-mini")
        assertTrue(cmd.contains("hc exec --on mac-mini -- hostname"))
        val quotedCmd = PeerSignatureParser.buildSafeVerifyCommand("bad;cmd")
        assertTrue(quotedCmd.contains("'bad;cmd'"))
    }
}
