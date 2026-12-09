package dev.anywhere.app.data

import dev.anywhere.app.ui.spaces.DeviceKind
import dev.anywhere.app.ui.spaces.inferDeviceKind
import dev.anywhere.core.protocol.AgentStatus
import dev.anywhere.core.protocol.TerminalRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UnifiedStateTest {

    private fun term(
        keyAddr: String,
        status: String,
        turn: Long = 1L,
        seen: Long? = null,
        pinned: Boolean = false,
    ): UnifiedTerminal {
        val labels = buildMap {
            if (seen != null) put("herdr.seen", seen.toString())
            if (pinned) put("herdr.pinned", "1")
        }
        return UnifiedTerminal(
            hostId = "h1",
            hostLabel = "mac",
            hostEndpoint = "192.168.1.7:22",
            record = TerminalRecord(
                address = keyAddr,
                state = "live",
                status = AgentStatus(state = status),
                turn = turn,
                reported = true,
                labels = labels,
            ),
            spaceName = "Anywhere",
            tabName = "",
            isStale = false,
        )
    }

    @Test
    fun unifiedPendingCountDeduplicatesBubblesAndLiveAttentionTerminals() {
        val tBlocked = term("t1", status = "blocked", turn = 3L)
        val tDoneFyi = term("t2", status = "done", turn = 4L)
        val tDoneOffline = term("t3", status = "done", turn = 2L)

        val mBlocked = DispatchMessage(
            id = "m1",
            role = DispatchRole.AGENT,
            hostId = "h1",
            address = "t1",
            globalKey = "h1::t1",
            senderName = "t1",
            locationLabel = "mac",
            programName = "claude",
            text = "等待确认",
            statusWord = "blocked",
            isActionRequired = true,
            isResolved = false,
            sourceTurn = 3L,
        )
        val mFyi = DispatchMessage(
            id = "m2",
            role = DispatchRole.AGENT,
            hostId = "h1",
            address = "t2",
            globalKey = "h1::t2",
            senderName = "t2",
            locationLabel = "mac",
            programName = "claude",
            text = "构建已干净完成",
            statusWord = "done",
            isActionRequired = false,
            isResolved = false,
            sourceTurn = 4L,
        )

        val state = AnywhereUiState(
            terminals = listOf(tBlocked, tDoneFyi, tDoneOffline),
            messages = listOf(mBlocked, mFyi),
        )

        // t1 counted ONCE (not twice for bubble + terminal), t2 suppressed by FYI on turn 4, t3 counted because not yet handled!
        assertEquals(2, state.unifiedPendingCount)

        // Once t1 is checked off for turn 3, unifiedPendingCount drops by 1 immediately
        val resolvedState = state.copy(messages = listOf(mBlocked.copy(isResolved = true), mFyi))
        assertEquals(1, resolvedState.unifiedPendingCount)
    }

    @Test
    fun optimisticPinsOverrideCoreLabelImmediately() {
        val t1 = term("t1", status = "working", pinned = false)
        val t2 = term("t2", status = "done", pinned = true)
        val state = AnywhereUiState(
            terminals = listOf(t1, t2),
            optimisticPins = mapOf("h1::t1" to true, "h1::t2" to false),
        )
        assertTrue(state.isTerminalPinned(t1))
        assertFalse(state.isTerminalPinned(t2))
        assertEquals(1, state.pinnedCount)
    }

    @Test
    fun inferDeviceKindMatchesDesktopAnytimeSemanticsAcrossAllHops() {
        // 0-hop entry on LAN -> LOCAL laptop; on Tailscale -> VLAN; on public IP -> VPS
        assertEquals(DeviceKind.LOCAL, inferDeviceKind(true, "santudemac-mini", "192.168.1.7:22", "santudemac-mini", false, 0))
        assertEquals(DeviceKind.VLAN, inferDeviceKind(true, "home", "100.123.104.8:22", "home", false, 0))
        assertEquals(DeviceKind.VPS, inferDeviceKind(true, "prod", "8.148.254.43:22", "prod", false, 0))

        // 1-hop federated -> VLAN / LAN / VPS matching desktop spaces.js inferKind()
        assertEquals(DeviceKind.VLAN, inferDeviceKind(false, "company", "100.124.65.70", "company", false, 1))
        assertEquals(DeviceKind.LAN, inferDeviceKind(false, "pve", "192.168.1.20", "pve", false, 1))
        assertEquals(DeviceKind.LAN, inferDeviceKind(false, "dev", "rf-dev.company.lan", "dev", false, 1))
        assertEquals(DeviceKind.VPS, inferDeviceKind(false, "aliyun", "8.148.254.43", "aliyun", false, 1))

        // 2+-hop relayed -> RELAY (`o ⌒ ●`)
        assertEquals(DeviceKind.RELAY, inferDeviceKind(false, "cloud-dev", "rf-dev.company.lan", "cloud-dev", true, 2))
    }
}
