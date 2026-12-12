package dev.anywhere.app.data.timeline

import androidx.compose.runtime.Immutable

@Immutable
data class TimelineToolGroup(
    val category: String, // "read" | "edit" | "exec" | "other"
    val label: String,
    val count: Int = 1,
    val hasError: Boolean = false,
    val items: List<String> = emptyList(),
)

@Immutable
data class TimelineArtifact(
    val kind: String, // "file" | "commit" | "url"
    val label: String,
    val value: String,
    val detail: String = "",
)

@Immutable
data class TimelineTurn(
    val id: String,
    val role: String, // "user" | "agent"
    val kind: String = "", // "" | "asked" | "error"
    val text: String,
    val fullText: String = "",
    val tsMs: Long = 0L,
    val endTsMs: Long = 0L,
    val durationSec: Int = 0,
    val toolsCount: Int = 0,
    val errorsCount: Int = 0,
    val tools: List<TimelineToolGroup> = emptyList(),
)

@Immutable
data class TimelineSessionCandidate(
    val id: String,
    val path: String,
    val title: String,
    val updatedAtMs: Long = 0L,
    val turnsHint: Int = 0,
)

@Immutable
data class TimelineBrief(
    val goal: String,
    val now: String,
    val next: String,
    val urgent: Boolean = false,
    val isAiDigest: Boolean = false,
    val modelLabel: String = "",
    val episodeStartTsMs: Long = 0L,
    val episodeStartKnown: Boolean = true,
    val focusSliced: Boolean = false,
)

@Immutable
data class TimelineFileIdentity(
    val path: String = "",
    val dev: Long = 0L,
    val ino: Long = 0L,
    val size: Long = 0L,
    val mtimeNs: Long = 0L,
)

@Immutable
data class TerminalTimelineUi(
    val globalKey: String,
    val source: String = "", // "antigravity" | "claude" | "pi" | "shell"
    val binding: String = "loading", // "loading" | "exact" | "pinned" | "inferred" | "unbound" | "unsupported" | "error"
    val bindingReason: String = "",
    val sessionId: String = "",
    val sessionTitle: String = "",
    val model: String = "",
    val pinnedPath: String? = null,
    val isLoading: Boolean = false,
    val isAiRefreshing: Boolean = false,
    val activeToolSummary: String? = null,
    val screenTail: String = "",
    val startedAtMs: Long = 0L,
    val brief: TimelineBrief? = null,
    val turns: List<TimelineTurn> = emptyList(),
    val artifacts: List<TimelineArtifact> = emptyList(),
    val candidates: List<TimelineSessionCandidate> = emptyList(),
    val fileIdentity: TimelineFileIdentity? = null,
    val updatedAtMs: Long = 0L,
    val errorText: String? = null,
) {
    val sourceBadge: String
        get() = when (source.lowercase()) {
            "antigravity" -> "agy"
            "claude" -> "cc"
            "pi" -> "pi"
            "shell" -> "shell"
            else -> ""
        }
}

@Immutable
data class InboxItem(
    val id: String,
    val globalKey: String,
    val focusGlobalKey: String,
    val hostId: String,
    val address: String,
    val focusAddress: String,
    val dismissKey: String,
    val title: String,
    val machineLabel: String,
    val spaceName: String,
    val programName: String,
    val isAgent: Boolean,
    val status: String, // "blocked" | "done"
    val blockKind: String? = null,
    val blockedHelpers: Int = 0,
    val turn: Long = 0L,
    val subtitle: String = "",
    val observedAtMs: Long = 0L,
) {
    val isBlocked: Boolean get() = status == "blocked"
    val isPermission: Boolean get() = isBlocked && blockKind == "permission"
}

@Immutable
data class InboxSnapshot(
    val items: List<InboxItem> = emptyList(),
    val blockedCount: Int = 0,
    val doneCount: Int = 0,
    val latchedDoneByGlobalKey: Map<String, Long> = emptyMap(),
) {
    val count: Int get() = items.size
}
