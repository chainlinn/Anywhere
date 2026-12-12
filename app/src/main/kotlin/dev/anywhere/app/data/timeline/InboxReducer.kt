package dev.anywhere.app.data.timeline

import dev.anywhere.app.data.UnifiedTerminal
import dev.anywhere.core.protocol.EffectiveAttention
import dev.anywhere.core.protocol.TerminalRecord

/**
 * Pure-Kotlin authoritative Global Attention & Notification Inbox Reducer.
 *
 * Mirrors Anytime's `inbox.js` minimal mental model:
 * - Canonical unit: 1 live root terminal per pending item (rolling up `blocked` / `error` descendants)
 * - Explicit `✓` dismissal (persisted by terminal incarnation + turn, with 8s Undo) separate from peeking
 * - Latches eligible `done` completions across same-turn peeking (`done -> idle` via native `herdr.seen`),
 *   auto-clearing immediately on forward progress (`working` / `blocked` / newer `turn`) or exit
 * - Zero fake chat bubbles; reuses live card summaries when available
 */
class InboxTracker {

    private data class LatchedDone(
        val turn: Long,
        val atMs: Long,
    )

    private val lock = Any()
    private val latchedDone = HashMap<String, LatchedDone>() // dismissKey -> LatchedDone
    private val observedAt = HashMap<String, Long>() // obsKey -> epoch ms

    fun reconcile(
        terminals: List<UnifiedTerminal>,
        cardSummaries: Map<String, String>,
        dismissedTurns: Map<String, Long>,
        nowMs: Long = System.currentTimeMillis(),
    ): InboxSnapshot = synchronized(lock) {
        val liveTerminals = terminals.filter { it.record.isLive }
        if (liveTerminals.isEmpty()) {
            latchedDone.clear()
            return InboxSnapshot()
        }

        val byHostAddr = HashMap<Pair<String, String>, UnifiedTerminal>(liveTerminals.size)
        for (t in liveTerminals) {
            byHostAddr[t.hostId to t.record.address] = t
        }

        // Build parent -> direct live children map & identify child terminals whose ancestor is also live
        val childrenByParent = HashMap<String, MutableList<UnifiedTerminal>>()
        val childGlobalKeys = HashSet<String>()
        for (t in liveTerminals) {
            val parent = resolveParent(t, byHostAddr)
            if (parent != null && parent.globalKey != t.globalKey) {
                childrenByParent.getOrPut(parent.globalKey) { ArrayList() }.add(t)
                childGlobalKeys.add(t.globalKey)
            }
        }

        fun descendantsOf(rootKey: String): List<UnifiedTerminal> {
            val out = ArrayList<UnifiedTerminal>()
            val queue = ArrayDeque<UnifiedTerminal>()
            childrenByParent[rootKey]?.forEach { queue.addLast(it) }
            val seen = HashSet<String>().apply { add(rootKey) }
            while (queue.isNotEmpty()) {
                val cur = queue.removeFirst()
                if (!seen.add(cur.globalKey)) continue
                out.add(cur)
                childrenByParent[cur.globalKey]?.forEach { queue.addLast(it) }
            }
            return out
        }

        val liveDismissKeys = HashSet<String>()
        val items = ArrayList<InboxItem>()

        for (root in liveTerminals) {
            if (root.globalKey in childGlobalKeys) continue
            val rec = root.record
            val dKey = dismissalKey(root.globalKey, rec)
            liveDismissKeys.add(dKey)
            val turn = rec.turn

            val rootAtt = root.attention
            val rootBlocked = rootAtt == EffectiveAttention.BLOCKED || rootAtt == EffectiveAttention.ERROR
            val rootWorking = rootAtt == EffectiveAttention.WORKING
            val rootDone = rootAtt == EffectiveAttention.DONE
            val rootIdle = rootAtt == EffectiveAttention.IDLE

            val kids = descendantsOf(root.globalKey)
            val urgentKids = kids.filter { k ->
                k.attention == EffectiveAttention.BLOCKED || k.attention == EffectiveAttention.ERROR
            }

            val dismissedTurn = dismissedTurns[dKey]
            val isDismissedForTurn = dismissedTurn != null && dismissedTurn >= turn

            // Maintain latched `done` across same-turn peeking (`done -> idle`)
            val prevLatch = latchedDone[dKey]
            when {
                rootWorking || rootBlocked -> latchedDone.remove(dKey)
                prevLatch != null && turn > prevLatch.turn -> latchedDone.remove(dKey)
                rootDone && !isDismissedForTurn -> {
                    if (prevLatch == null || prevLatch.turn != turn) {
                        latchedDone[dKey] = LatchedDone(turn = turn, atMs = nowMs)
                    }
                }
            }
            if (isDismissedForTurn) {
                latchedDone.remove(dKey)
            }

            val hasBlocked = rootBlocked || urgentKids.isNotEmpty()
            val activeLatch = latchedDone[dKey]
            val hasPendingDone = !hasBlocked && !isDismissedForTurn && (
                rootDone || (activeLatch != null && activeLatch.turn == turn && rootIdle)
            )

            if (!hasBlocked && !hasPendingDone) continue

            val effStatus = if (hasBlocked) "blocked" else "done"
            val focusKid = if (!rootBlocked && urgentKids.isNotEmpty()) urgentKids.first() else null
            val focusTerm = focusKid ?: root
            val focusRec = focusTerm.record

            val blockKind = when {
                !hasBlocked -> null
                focusTerm.attention == EffectiveAttention.ERROR -> "error"
                else -> focusRec.status?.kind?.takeIf { it.isNotBlank() }
            }
            val reportMsg = focusRec.status?.msg?.trim().orEmpty()

            val obsKey = "${focusTerm.globalKey}::$effStatus::${focusRec.turn}::${blockKind.orEmpty()}"
            val obsMs = observedAt.getOrPut(obsKey) {
                focusRec.lastActivityMs.takeIf { it > 0L } ?: nowMs
            }

            val cachedSum = cardSummaries[focusTerm.globalKey]?.takeIf { it.isNotBlank() }
                ?: cardSummaries[root.globalKey]?.takeIf { it.isNotBlank() }

            val rawSubtitle = if (hasBlocked) {
                when {
                    cachedSum != null -> cachedSum
                    blockKind == "permission" -> if (reportMsg.isNotBlank()) "待批准 · $reportMsg" else "等待权限批准"
                    blockKind == "error" -> reportMsg.ifBlank { "执行出错，需要处理" }
                    else -> reportMsg.ifBlank { "等待你的确认或输入" }
                }
            } else {
                cachedSum ?: reportMsg.ifBlank { "本轮任务已完成" }
            }
            val subtitle = if (rawSubtitle.length > 64) "${rawSubtitle.take(63)}…" else rawSubtitle

            items.add(
                InboxItem(
                    id = "${root.globalKey}::$effStatus",
                    globalKey = root.globalKey,
                    focusGlobalKey = focusTerm.globalKey,
                    hostId = root.hostId,
                    address = rec.address,
                    focusAddress = focusRec.address,
                    dismissKey = dKey,
                    title = root.displayName,
                    machineLabel = rec.machinePrefix ?: root.hostLabel,
                    spaceName = root.spaceName,
                    programName = rec.programName,
                    isAgent = rec.isAgent,
                    status = effStatus,
                    blockKind = blockKind,
                    blockedHelpers = urgentKids.size,
                    turn = turn,
                    subtitle = subtitle,
                    observedAtMs = obsMs,
                ),
            )
        }

        // Prune dead latched entries and publish latched map by globalKey
        val latchedByKey = HashMap<String, Long>()
        val iter = latchedDone.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            if (entry.key !in liveDismissKeys) {
                iter.remove()
            } else {
                val gKey = entry.key.substringBeforeLast("::")
                if (gKey.isNotBlank()) latchedByKey[gKey] = entry.value.turn
            }
        }

        // Trim observedAt map if very large
        if (observedAt.size > 400) {
            val cutoff = nowMs - 24L * 3600L * 1000L
            observedAt.entries.removeAll { it.value < cutoff }
        }

        items.sortWith(
            compareByDescending<InboxItem> { if (it.isBlocked) 2 else 1 }
                .thenByDescending { it.observedAtMs }
                .thenBy { it.globalKey },
        )

        val blockedCount = items.count { it.isBlocked }
        val doneCount = items.size - blockedCount

        return InboxSnapshot(
            items = items,
            blockedCount = blockedCount,
            doneCount = doneCount,
            latchedDoneByGlobalKey = latchedByKey,
        )
    }

    fun clearLatch(dismissKey: String) {
        synchronized(lock) {
            latchedDone.remove(dismissKey)
        }
    }

    companion object {
        fun terminalIncarnation(rec: TerminalRecord?): String {
            if (rec == null) return "0"
            if (rec.createdMs > 0L) return rec.createdMs.toString()
            if (rec.pid != null && rec.pid!! > 0) return "p${rec.pid}"
            return "0"
        }

        fun dismissalKey(globalKey: String, rec: TerminalRecord?): String =
            "$globalKey::${terminalIncarnation(rec)}"

        private fun resolveParent(
            term: UnifiedTerminal,
            byHostAddr: Map<Pair<String, String>, UnifiedTerminal>,
        ): UnifiedTerminal? {
            val pAddr = term.record.parent?.trim().orEmpty()
            if (pAddr.isEmpty()) return null
            val qualified = if (!pAddr.contains('/') && !term.record.machinePrefix.isNullOrBlank()) {
                "${term.record.machinePrefix}/$pAddr"
            } else {
                pAddr
            }
            return byHostAddr[term.hostId to qualified] ?: byHostAddr[term.hostId to pAddr]
        }
    }
}
