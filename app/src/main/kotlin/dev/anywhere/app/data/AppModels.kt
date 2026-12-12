package dev.anywhere.app.data

import androidx.compose.runtime.Immutable
import dev.anywhere.app.data.timeline.InboxSnapshot
import dev.anywhere.app.data.timeline.TerminalTimelineUi
import dev.anywhere.app.data.topology.NativePeerLink
import dev.anywhere.app.data.topology.PeerHubCapability
import dev.anywhere.app.data.topology.RemoteNeighborSnapshot
import dev.anywhere.core.protocol.EffectiveAttention
import dev.anywhere.core.protocol.HerdrLayoutDoc
import dev.anywhere.core.protocol.MachineInfo
import dev.anywhere.core.protocol.TerminalRecord
import dev.anywhere.core.ssh.IpHostConfig
import dev.anywhere.core.vt.VtEmulator

enum class HostConnectionPhase {
    IDLE,
    CONNECTING,
    CONNECTED,
    RECONNECTING,
    UNTRUSTED_HOST_KEY,
    HOST_KEY_CHANGED,
    ERROR,
}

@Immutable
data class PendingHostKeyPrompt(
    val hostId: String,
    val host: String,
    val port: Int,
    val algorithm: String,
    val actualSha256: String,
    val expectedSha256: String? = null,
) {
    val isMismatch: Boolean get() = expectedSha256 != null
}

@Immutable
data class HostRuntimeSnapshot(
    val config: IpHostConfig,
    val phase: HostConnectionPhase = HostConnectionPhase.IDLE,
    val coreId: String = "",
    val coreName: String = "",
    val coreVersion: String = "",
    val rttMs: Long? = null,
    val machineRtts: Map<String, Long> = emptyMap(),
    val lastError: String? = null,
    val pendingHostKey: PendingHostKeyPrompt? = null,
    val terminals: List<TerminalRecord> = emptyList(),
    val machines: List<MachineInfo> = emptyList(),
    val docsByMachine: Map<String?, HerdrLayoutDoc> = emptyMap(),
    val isStale: Boolean = false,
)

@Immutable
data class UnifiedTerminal(
    val hostId: String,
    val hostLabel: String,
    val hostEndpoint: String,
    val record: TerminalRecord,
    val spaceName: String,
    val spaceFolder: String = "",
    val tabName: String,
    val isStale: Boolean,
) {
    val globalKey: String get() = "$hostId::${record.address}"
    val attention: EffectiveAttention get() = record.effectiveAttention()
    val displayName: String get() = record.displayTitle
    val locationLabel: String
        get() = listOfNotNull(
            record.machinePrefix ?: hostLabel,
            spaceName.takeIf { it.isNotBlank() },
        ).joinToString(" · ")
}

@Immutable
data class ActiveTerminalUi(
    val globalKey: String,
    val hostId: String,
    val address: String,
    val title: String,
    val subtitle: String,
    val statusWord: String?,
    val blockKind: String?,
    val emulator: VtEmulator,
    val isConnected: Boolean,
    val isConnecting: Boolean,
    val fitPhoneMode: Boolean,
    val errorMessage: String? = null,
    val loadedHistoryLines: Int = 1_200,
    val canLoadMoreHistory: Boolean = true,
    val isSyncingReplay: Boolean = false,
)

@Immutable
data class UndoDismissBanner(
    val id: String,
    val label: String,
    val globalKey: String,
    val dismissKey: String,
    val expiresAtMs: Long,
)

@Immutable
data class AnywhereUiState(
    val hosts: List<HostRuntimeSnapshot> = emptyList(),
    val terminals: List<UnifiedTerminal> = emptyList(),
    val inbox: InboxSnapshot = InboxSnapshot(),
    val focusedTimelineKey: String? = null,
    val recentKeys: List<String> = emptyList(),
    val optimisticPins: Map<String, Boolean> = emptyMap(),
    val machineProfiles: Map<String, MachineProfileDto> = emptyMap(),
    val expandedMachineIds: Set<String> = emptySet(),
    val expandedSpaceIds: Set<String> = emptySet(),
    val probingRttKeys: Set<String> = emptySet(),
    val peerCapabilityByHost: Map<String, PeerHubCapability> = emptyMap(),
    val peerLinksByHost: Map<String, List<NativePeerLink>> = emptyMap(),
    val neighborsByHost: Map<String, Map<String, RemoteNeighborSnapshot>> = emptyMap(),
    val timelineByTerminal: Map<String, TerminalTimelineUi> = emptyMap(),
    val pendingUndoDismiss: UndoDismissBanner? = null,
    val activeTerminal: ActiveTerminalUi? = null,
    val darkTheme: Boolean = true,
    val terminalFontSp: Float = 13f,
    val fitPhoneOnOpen: Boolean = false,
    val discoveredModels: List<RemoteModelOption> = emptyList(),
    val selectedSummaryModelKey: String? = null,
    val scanningModels: Boolean = false,
    val lastModelScanMs: Long? = null,
    val cardSummaries: Map<String, String> = emptyMap(),
    val devicePublicKey: String = "",
    val deviceKeyFingerprint: String = "",
    val toastMessage: String? = null,
    val updateState: UpdateUiState = UpdateUiState.Idle,
    val updateDialogOpen: Boolean = false,
    val updateBannerDismissed: Boolean = false,
    val skippedUpdateVersion: String = "",
) {
    val hasUnseenUpdate: Boolean
        get() {
            val manifest = updateState.activeManifest ?: return false
            return manifest.versionName != skippedUpdateVersion
        }

    val showUpdateBanner: Boolean
        get() = hasUnseenUpdate && !updateBannerDismissed && !updateDialogOpen

    val activeSummaryModel: RemoteModelOption?
        get() = SummaryEngine.pickDefaultModel(discoveredModels, selectedSummaryModelKey)

    fun isTerminalPinned(term: UnifiedTerminal): Boolean =
        optimisticPins[term.globalKey] ?: term.record.isPinned

    /** Single authoritative global pending count from [InboxSnapshot]. */
    val pendingCount: Int get() = inbox.count

    val blockedCount: Int get() = inbox.blockedCount

    val doneCount: Int get() = inbox.doneCount

    val workingCount: Int
        get() = terminals.count { it.record.isLive && it.attention == EffectiveAttention.WORKING }

    val pinnedCount: Int
        get() = terminals.count { it.record.isLive && isTerminalPinned(it) }

    val onlineHostCount: Int
        get() = hosts.count { it.phase == HostConnectionPhase.CONNECTED }

    val activePeerLinkCount: Int
        get() = peerLinksByHost.values.sumOf { list -> list.count { it.isLive } }

    val hasExpiringPeerLink: Boolean
        get() {
            val now = System.currentTimeMillis()
            return peerLinksByHost.values.any { list ->
                list.any { link ->
                    val rem = link.remainingSec(now)
                    link.isLive && rem != null && rem <= 120L
                }
            }
        }

    /**
     * Resolves the active 1v1 Timeline target:
     * 1. Explicit [focusedTimelineKey] if still live
     * 2. Top pending item from [inbox] (blocked -> done)
     * 3. Most recent live terminal in [recentKeys]
     * 4. Most active WORKING terminal -> known Agent terminal -> first live terminal
     */
    fun resolveFocusedTimelineTerminal(): UnifiedTerminal? {
        val live = terminals.filter { it.record.isLive }
        if (live.isEmpty()) return null
        val byKey = live.associateBy { it.globalKey }
        focusedTimelineKey?.let { key -> byKey[key]?.let { return it } }
        inbox.items.firstOrNull()?.let { top ->
            byKey[top.focusGlobalKey]?.let { return it }
            byKey[top.globalKey]?.let { return it }
        }
        for (rk in recentKeys) {
            byKey[rk]?.let { return it }
        }
        return live.firstOrNull { it.attention == EffectiveAttention.WORKING }
            ?: live.firstOrNull { it.record.isAgent }
            ?: live.first()
    }
}
