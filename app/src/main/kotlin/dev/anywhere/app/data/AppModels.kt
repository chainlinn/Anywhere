package dev.anywhere.app.data

import androidx.compose.runtime.Immutable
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

enum class DispatchRole { AGENT, USER }
enum class DeliveryState { SENDING, SENT, FAILED }

@Immutable
data class DispatchMessage(
    val id: String,
    val role: DispatchRole,
    val hostId: String,
    val address: String,
    val globalKey: String,
    val senderName: String,
    val locationLabel: String,
    val programName: String,
    val text: String,
    val statusWord: String = "done",
    val blockKind: String? = null,
    val isActionRequired: Boolean = true,
    val isResolved: Boolean = false,
    val resolvedByReply: Boolean = false,
    val sourceTurn: Long = 0L,
    val manuallyReopened: Boolean = false,
    val createdMs: Long = System.currentTimeMillis(),
    val screenPreview: String? = null,
    val screenExpanded: Boolean = false,
    val screenLoading: Boolean = false,
    val quoteName: String? = null,
    val quoteText: String? = null,
    val deliveryState: DeliveryState = DeliveryState.SENT,
    val targetNames: List<String> = emptyList(),
    val errorText: String? = null,
) {
    val isActionPending: Boolean get() = role == DispatchRole.AGENT && isActionRequired && !isResolved
    val isBlockedPending: Boolean get() = isActionPending && (statusWord == "blocked" || statusWord == "error")
    val isPermissionPending: Boolean get() = isBlockedPending && blockKind == "permission"
    val isFyiPending: Boolean get() = role == DispatchRole.AGENT && !isActionRequired && !isResolved
}

@Immutable
data class ReplyQuote(
    val messageId: String,
    val globalKey: String,
    val hostId: String,
    val address: String,
    val senderName: String,
    val previewText: String,
)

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
    val messageId: String? = null,
    val expiresAtMs: Long,
)

@Immutable
data class AnywhereUiState(
    val hosts: List<HostRuntimeSnapshot> = emptyList(),
    val terminals: List<UnifiedTerminal> = emptyList(),
    val messages: List<DispatchMessage> = emptyList(),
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
    val dispatchTargetKey: String? = null,
    val replyQuote: ReplyQuote? = null,
    val activeTerminal: ActiveTerminalUi? = null,
    val darkTheme: Boolean = true,
    val terminalFontSp: Float = 13f,
    val fitPhoneOnOpen: Boolean = false,
    val discoveredModels: List<RemoteModelOption> = emptyList(),
    val selectedSummaryModelKey: String? = null,
    val scanningModels: Boolean = false,
    val lastModelScanMs: Long? = null,
    val draftingAgents: List<String> = emptyList(),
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

    val pendingDispatchCount: Int
        get() = messages.count { it.isActionPending }

    /**
     * Single source of truth for the ONE pending badge across the entire app:
     * counts unresolved action bubbles plus any live blocked/error/done terminals not currently
     * represented by an active (or already-handled-for-this-turn) bubble, avoiding double-counting.
     */
    val unifiedPendingCount: Int
        get() {
            val pendingMsgKeys = HashSet<String>()
            var count = 0
            for (m in messages) {
                if (m.isActionPending) {
                    count++
                    pendingMsgKeys.add(m.globalKey)
                }
            }
            val latestHandledTurnByKey = HashMap<String, Long>()
            for (m in messages) {
                if (m.role == DispatchRole.AGENT && (!m.isActionRequired || m.isResolved)) {
                    val prev = latestHandledTurnByKey[m.globalKey] ?: -1L
                    if (m.sourceTurn > prev) latestHandledTurnByKey[m.globalKey] = m.sourceTurn
                }
            }
            for (t in terminals) {
                if (!t.record.isLive) continue
                val att = t.attention
                if (att != EffectiveAttention.BLOCKED && att != EffectiveAttention.ERROR && att != EffectiveAttention.DONE) continue
                if (t.globalKey in pendingMsgKeys) continue
                val handledTurn = latestHandledTurnByKey[t.globalKey]
                if (handledTurn != null && handledTurn >= t.record.turn) continue
                count++
            }
            return count
        }

    val blockedCount: Int
        get() = terminals.count { it.record.isLive && (it.attention == EffectiveAttention.BLOCKED || it.attention == EffectiveAttention.ERROR) }

    val workingCount: Int
        get() = terminals.count { it.record.isLive && it.attention == EffectiveAttention.WORKING }

    val doneCount: Int
        get() = terminals.count { it.record.isLive && it.attention == EffectiveAttention.DONE }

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
}
