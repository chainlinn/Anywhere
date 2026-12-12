package dev.anywhere.app.data

import dev.anywhere.app.data.timeline.InboxTracker
import dev.anywhere.app.ui.spaces.DeviceKind
import dev.anywhere.app.ui.spaces.inferDeviceKind
import dev.anywhere.core.protocol.AgentStatus
import dev.anywhere.core.protocol.TerminalRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UnifiedStateTest {

    private fun term(
        keyAddr: String,
        status: String,
        turn: Long = 1L,
        seen: Long? = null,
        pinned: Boolean = false,
        parent: String? = null,
        createdMs: Long = 1_700_000_000_000L,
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
                parent = parent,
                createdMs = createdMs,
            ),
            spaceName = "Anywhere",
            tabName = "",
            isStale = false,
        )
    }

    @Test
    fun inboxTrackerRollsUpBlockedSubAgentsLatchesDoneAndRespectsDismissal() {
        val tracker = InboxTracker()
        val rootWorking = term("t1", status = "working", turn = 2L)
        val childBlocked = term("t1-sub", status = "blocked", turn = 1L, parent = "t1")
        val doneTerm = term("t2", status = "done", turn = 4L)

        // 1. Child blocked rolls up onto root `t1` with blockedHelpers = 1 and focus pointing to child
        val snap1 = tracker.reconcile(
            terminals = listOf(rootWorking, childBlocked, doneTerm),
            cardSummaries = mapOf("h1::t2" to "构建全部通过"),
            dismissedTurns = emptyMap(),
            nowMs = 1_700_000_100_000L,
        )
        assertEquals(2, snap1.count)
        assertEquals(1, snap1.blockedCount)
        assertEquals(1, snap1.doneCount)
        assertEquals("h1::t1", snap1.items[0].globalKey)
        assertEquals("h1::t1-sub", snap1.items[0].focusGlobalKey)
        assertEquals(1, snap1.items[0].blockedHelpers)
        assertEquals("构建全部通过", snap1.items[1].subtitle)

        // 2. Peeking `t2` sets herdr.seen = 4 (status becomes IDLE) -> latched done stays pending!
        val doneSeenSameTurn = term("t2", status = "done", turn = 4L, seen = 4L)
        val snap2 = tracker.reconcile(
            terminals = listOf(rootWorking, childBlocked, doneSeenSameTurn),
            cardSummaries = emptyMap(),
            dismissedTurns = emptyMap(),
            nowMs = 1_700_000_110_000L,
        )
        assertEquals(2, snap2.count)
        assertEquals(1, snap2.doneCount)

        // 3. Explicit `✓` dismissal clears `t2` for turn 4, but reappears if turn advances to 5!
        val dKey = InboxTracker.dismissalKey("h1::t2", doneSeenSameTurn.record)
        val snap3 = tracker.reconcile(
            terminals = listOf(rootWorking, childBlocked, doneSeenSameTurn),
            cardSummaries = emptyMap(),
            dismissedTurns = mapOf(dKey to 4L),
            nowMs = 1_700_000_120_000L,
        )
        assertEquals(1, snap3.count)
        assertEquals(0, snap3.doneCount)

        val doneNewTurn = term("t2", status = "done", turn = 5L)
        val snap4 = tracker.reconcile(
            terminals = listOf(rootWorking, childBlocked, doneNewTurn),
            cardSummaries = emptyMap(),
            dismissedTurns = mapOf(dKey to 4L),
            nowMs = 1_700_000_130_000L,
        )
        assertEquals(2, snap4.count)
        assertEquals(1, snap4.doneCount)
    }

    @Test
    fun resolveFocusedTimelineTerminalPrioritizesExplicitThenTopInboxThenWorking() {
        val tracker = InboxTracker()
        val tWork = term("t1", status = "working", turn = 1L)
        val tBlocked = term("t2", status = "blocked", turn = 2L)
        val inbox = tracker.reconcile(listOf(tWork, tBlocked), emptyMap(), emptyMap())

        val autoState = AnywhereUiState(terminals = listOf(tWork, tBlocked), inbox = inbox)
        val autoTarget = autoState.resolveFocusedTimelineTerminal()
        assertNotNull(autoTarget)
        assertEquals("h1::t2", autoTarget!!.globalKey)

        val explicitState = autoState.copy(focusedTimelineKey = "h1::t1")
        assertEquals("h1::t1", explicitState.resolveFocusedTimelineTerminal()!!.globalKey)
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
        assertEquals(DeviceKind.LOCAL, inferDeviceKind(true, "santudemac-mini", "192.168.1.7:22", "santudemac-mini", false, 0))
        assertEquals(DeviceKind.VLAN, inferDeviceKind(true, "home", "100.123.104.8:22", "home", false, 0))
        assertEquals(DeviceKind.VPS, inferDeviceKind(true, "prod", "8.148.254.43:22", "prod", false, 0))

        assertEquals(DeviceKind.VLAN, inferDeviceKind(false, "company", "100.124.65.70", "company", false, 1))
        assertEquals(DeviceKind.LAN, inferDeviceKind(false, "pve", "192.168.1.20", "pve", false, 1))
        assertEquals(DeviceKind.LAN, inferDeviceKind(false, "dev", "rf-dev.company.lan", "dev", false, 1))
        assertEquals(DeviceKind.VPS, inferDeviceKind(false, "aliyun", "8.148.254.43", "aliyun", false, 1))

        assertEquals(DeviceKind.RELAY, inferDeviceKind(false, "cloud-dev", "rf-dev.company.lan", "cloud-dev", true, 2))
    }
}
