package dev.anywhere.app.data.topology

import androidx.compose.runtime.Immutable
import dev.anywhere.core.protocol.MachineInfo

enum class PeerSignatureSource {
    ANYWHERE,
    ANYTIME,
    GENERIC,
}

@Immutable
data class PeerTunnelSignature(
    val source: PeerSignatureSource,
    val peerId: String,
    val peerHubCoreId: String? = null,
    val peerViaCoreId: String? = null,
    val expiresAtMs: Long? = null,
) {
    fun isExpired(nowMs: Long = System.currentTimeMillis()): Boolean =
        expiresAtMs != null && expiresAtMs > 0L && expiresAtMs <= nowMs
}

data class ParsedRelayRoute(
    val jumpHint: String?,
    val destination: String,
    val isRelayed: Boolean,
    val peerSig: PeerTunnelSignature? = null,
)

/**
 * Strictly sanitized 1st-hop neighbor observed on a remote machine's `hc machine ls --json`.
 * Raw `--via` commands are NEVER stored here (prevents accidental credential leakage).
 */
@Immutable
data class RemoteNeighborEntry(
    val remoteName: String,
    val coreId: String?,
    val host: String,
    val sanitizedTarget: String,
    val session: String? = null,
    val via: Boolean,
    val temporary: Boolean,
    val remoteState: String,
    val peerSig: PeerTunnelSignature? = null,
) {
    val isLive: Boolean get() = remoteState == "connected" || remoteState == "connecting"
    val isReversePeer: Boolean get() = peerSig != null || (temporary && via)
}

@Immutable
data class RemoteNeighborSnapshot(
    val machineName: String,
    val coreId: String? = null,
    val neighbors: List<RemoteNeighborEntry> = emptyList(),
    val fetchedAtMs: Long = 0L,
    val error: String? = null,
)

@Immutable
data class PeerHubCapability(
    val checked: Boolean = false,
    val available: Boolean = false,
    val hasPython3: Boolean = false,
    val hasHc: Boolean = false,
    val error: String? = null,
)

@Immutable
data class NativePeerEndpoint(
    val machine: String, // "local" for the entry IP hub itself, or federated machine name
    val coreId: String? = null,
    val jumpName: String? = null,
    val jumpCoreId: String? = null,
)

@Immutable
data class NativePeerLink(
    val linkId: String,
    val alias: String,
    val consumer: NativePeerEndpoint,
    val provider: NativePeerEndpoint,
    val state: String, // "connecting" | "active" | "disconnecting" | "disconnected"
    val cleanupState: String? = null, // "removed" | "cleaning" | "unconfirmed"
    val remotePort: Int = 0,
    val createdAtMs: Long = 0L,
    val expiresAtMs: Long? = null,
    val activeSessions: Int = 0,
    val bytesRelayed: Long = 0L,
) {
    val isLive: Boolean get() = state == "active" || state == "connecting"
    fun remainingSec(nowMs: Long = System.currentTimeMillis()): Long? {
        val exp = expiresAtMs ?: return null
        if (exp <= 0L) return null
        return ((exp - nowMs) / 1000L).coerceAtLeast(0L)
    }
}

@Immutable
data class ScopePeerMeta(
    val remoteName: String,
    val temporary: Boolean,
    val via: Boolean,
    val remoteState: String,
    val isManagedChild: Boolean,
    val isReversePeer: Boolean,
    val isLocalOwned: Boolean = false,
    val peerSig: PeerTunnelSignature? = null,
    val localLink: NativePeerLink? = null,
)

@Immutable
data class ScopeCardPresentation(
    val isReverse: Boolean = false,
    val isLocalOwned: Boolean = false,
    val remoteAlias: String = "",
    val diffAlias: Boolean = false,
    val viaAnchor: String = "",
    val detailText: String = "",
)

object PeerSignatureParser {
    private val HC_NAME_RE = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,31}$")
    private val LOWER_HC_NAME_RE = Regex("^[a-z0-9][a-z0-9._-]{0,31}$")
    private val SSH_TARGET_RE = Regex("""^(ssh://)?([A-Za-z0-9._-]+@)?(\[[0-9A-Fa-f:]+\]|[A-Za-z0-9._-]+)(:[0-9]{1,5})?$""")
    private val PORT_SUFFIX_RE = Regex("""(?:\]|:)([0-9]{1,5})$""")
    private val BARE_IPV6_RE = Regex("""^[0-9A-Fa-f:]+$""")

    private val ANYWHERE_ID_RE = Regex("""\bANYWHERE_PEER_ID=([A-Za-z0-9._-]{2,64})\b""")
    private val ANYWHERE_HUB_RE = Regex("""\bANYWHERE_PEER_HUB=([A-Za-z0-9._-]{1,64})\b""")
    private val ANYWHERE_VIA_RE = Regex("""\bANYWHERE_PEER_VIA=([A-Za-z0-9._-]{1,64})\b""")
    private val ANYWHERE_EXP_RE = Regex("""\bANYWHERE_PEER_EXP=([0-9]{1,12})\b""")

    private val ANYTIME_ID_RE = Regex("""\bANYTIME_PEER_ID=([A-Za-z0-9._-]{2,64})\b""")
    private val ANYTIME_HUB_RE = Regex("""\bANYTIME_PEER_HUB=([A-Za-z0-9._-]{1,64})\b""")
    private val ANYTIME_VIA_RE = Regex("""\bANYTIME_PEER_VIA=([A-Za-z0-9._-]{1,64})\b""")
    private val ANYTIME_EXP_RE = Regex("""\bANYTIME_PEER_EXP=([0-9]{1,12})\b""")

    private val ANYWHERE_RELAY_JUMP_RE = Regex("""\bANYWHERE_RELAY_JUMP=([A-Za-z0-9._-]{1,64})\b""")
    private val ANYWHERE_RELAY_DEST_RE = Regex("""\bANYWHERE_RELAY_DEST=([A-Za-z0-9._:@/\[\]-]{1,180})\b""")
    private val ANYTIME_VIA_CMD_RE = Regex("""^(?:(?:~/\.local/bin/|/[^\s]+/)?anytime-via)\s+([A-Za-z0-9._-]+)\s+([A-Za-z0-9._:@/\[\]-]+)$""")
    private val RELAY_SSH_QUOTED_RE = Regex("""^'([^']*relay-ssh\.sh)'\s+'([^']+)'\s+'([^']+)'$""")

    private val QUOTED_ARG_RE = Regex("""'([^']+)'""")
    private val SSH_JUMP_FLAG_RE = Regex("""(?:^|\s)-J\s+([^\s'"]+)""")
    private val SSH_PROXY_JUMP_RE = Regex("""ProxyJump=([^\s'"]+)""", RegexOption.IGNORE_CASE)
    private val SECRET_ENV_RE = Regex("""(ANY(?:WHERE|TIME)_HC_AUTH\s+)[A-Za-z0-9._~+/-]{8,}""")
    private val B64_TOKEN_RE = Regex("""\b([A-Za-z0-9_-]{36,})\b""")

    fun isValidHcName(name: String?): Boolean = !name.isNullOrBlank() && HC_NAME_RE.matches(name.trim())

    fun isValidSession(session: String?): Boolean = session.isNullOrBlank() || isValidHcName(session)

    fun isValidSshTarget(raw: String?): Boolean {
        val s = raw?.trim().orEmpty()
        if (s.isEmpty() || s.length > 180 || s.startsWith("-")) return false
        if (!SSH_TARGET_RE.matches(s)) return false
        if (s.startsWith("ssh://")) {
            val rest = s.removePrefix("ssh://")
            if (rest.isEmpty() || rest.startsWith("-") || rest.contains('/')) return false
        } else if (s.contains('/')) {
            return false
        }
        val portMatch = PORT_SUFFIX_RE.find(s)
        if (portMatch != null && !BARE_IPV6_RE.matches(s.replace(Regex("^[^@]+@"), ""))) {
            val port = portMatch.groupValues[1].toIntOrNull() ?: return false
            if (port !in 1..65535) return false
        }
        return true
    }

    fun normalizeAliasSegment(raw: String?): String =
        raw.orEmpty()
            .lowercase()
            .replace(Regex("[^a-z0-9_.-]+"), "-")
            .replace(Regex("^[^a-z0-9]+"), "")
            .replace(Regex("-+"), "-")
            .replace(Regex("[-_.]+$"), "")

    fun pickLocalRelayAlias(remoteName: String, parentName: String, usedNames: Set<String>): String? {
        val direct = normalizeAliasSegment(remoteName).take(32)
        if (direct.isNotEmpty() && LOWER_HC_NAME_RE.matches(direct) && direct !in usedNames) return direct

        val pSeg = normalizeAliasSegment(parentName).take(12).ifEmpty { "via" }
        val rSeg = direct.ifEmpty { "node" }
        val combined = normalizeAliasSegment("$pSeg-$rSeg").take(32)
        if (combined.isNotEmpty() && LOWER_HC_NAME_RE.matches(combined) && combined !in usedNames) return combined

        for (i in 2..99) {
            val suffix = "-$i"
            val candidate = combined.take(32 - suffix.length) + suffix
            if (LOWER_HC_NAME_RE.matches(candidate) && candidate !in usedNames) return candidate
        }
        return null
    }

    fun shellSingleQuote(value: String): String = "'" + value.replace("'", "'\"'\"'") + "'"

    fun sanitizeDiagnostic(raw: String, extraSecrets: Collection<String> = emptyList()): String {
        var out = raw
        for (secret in extraSecrets) {
            if (secret.length >= 8) out = out.replace(secret, "[REDACTED]")
        }
        out = SECRET_ENV_RE.replace(out, "$1[REDACTED]")
        out = B64_TOKEN_RE.replace(out) { m ->
            val v = m.groupValues[1]
            // Preserve UUIDs/sha256 labels/paths, redact high-entropy bare tokens
            if (v.contains('-') && v.length == 36) v else "[REDACTED]"
        }
        return out.trim().take(280)
    }

    /**
     * Extracts strictly non-secret tunnel metadata from a remote `--via` target string.
     * Supports both pure-native `ANYWHERE_PEER_*` tags and zero-coupling `ANYTIME_PEER_*` tags.
     */
    fun parsePeerSignature(target: String?): PeerTunnelSignature? {
        if (target.isNullOrBlank()) return null
        if (target.contains("ANYWHERE_PEER_ID=")) {
            val id = ANYWHERE_ID_RE.find(target)?.groupValues?.get(1) ?: return null
            val hub = ANYWHERE_HUB_RE.find(target)?.groupValues?.get(1)?.takeUnless { it == "local" }
            val via = ANYWHERE_VIA_RE.find(target)?.groupValues?.get(1)?.takeUnless { it == "local" }
            val expSec = ANYWHERE_EXP_RE.find(target)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
            return PeerTunnelSignature(
                source = PeerSignatureSource.ANYWHERE,
                peerId = id,
                peerHubCoreId = hub,
                peerViaCoreId = via,
                expiresAtMs = if (expSec > 0L) expSec * 1000L else null,
            )
        }
        if (target.contains("ANYTIME_PEER_ID=")) {
            val id = ANYTIME_ID_RE.find(target)?.groupValues?.get(1) ?: return null
            val hub = ANYTIME_HUB_RE.find(target)?.groupValues?.get(1)?.takeUnless { it == "local" }
            val via = ANYTIME_VIA_RE.find(target)?.groupValues?.get(1)?.takeUnless { it == "local" }
            val expSec = ANYTIME_EXP_RE.find(target)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
            return PeerTunnelSignature(
                source = PeerSignatureSource.ANYTIME,
                peerId = id,
                peerHubCoreId = hub,
                peerViaCoreId = via,
                expiresAtMs = if (expSec > 0L) expSec * 1000L else null,
            )
        }
        return null
    }

    /**
     * Parses forwarding/jump lineage for ANY `MachineInfo`:
     * - Pure-native `ANYWHERE_PEER_*` and cross-client `ANYTIME_PEER_*` reverse tunnels
     * - `anytime-via <jump> <dest>` and legacy `relay-ssh.sh`
     * - Standard OpenSSH `ssh -J <jump> <dest>` / `-o ProxyJump=<jump>`
     */
    fun parseRelayRouteInfo(m: MachineInfo): ParsedRelayRoute {
        val raw = m.target.trim()
        val sig = if (m.via || raw.contains("_PEER_ID=")) parsePeerSignature(raw) else null
        if (sig != null) {
            return ParsedRelayRoute(
                jumpHint = null,
                destination = m.host.ifBlank { m.name },
                isRelayed = true,
                peerSig = sig,
            )
        }
        if (raw.contains("ANYWHERE_RELAY_JUMP=")) {
            val jump = ANYWHERE_RELAY_JUMP_RE.find(raw)?.groupValues?.get(1)
            val dest = ANYWHERE_RELAY_DEST_RE.find(raw)?.groupValues?.get(1)
            if (!jump.isNullOrBlank() && !dest.isNullOrBlank()) {
                return ParsedRelayRoute(jumpHint = jump, destination = dest, isRelayed = true)
            }
        }
        ANYTIME_VIA_CMD_RE.matchEntire(raw)?.let { mVia ->
            return ParsedRelayRoute(
                jumpHint = mVia.groupValues[1],
                destination = mVia.groupValues[2],
                isRelayed = true,
            )
        }
        if (raw.contains("relay-ssh.sh")) {
            val quoted = QUOTED_ARG_RE.findAll(raw).map { it.groupValues[1] }.toList()
            if (quoted.size >= 3) {
                return ParsedRelayRoute(jumpHint = quoted[1], destination = quoted[2], isRelayed = true)
            }
        }
        if (m.via && raw.contains("ssh")) {
            val jump = SSH_JUMP_FLAG_RE.find(raw)?.groupValues?.get(1)
                ?: SSH_PROXY_JUMP_RE.find(raw)?.groupValues?.get(1)
            if (!jump.isNullOrBlank()) {
                val cleanJump = jump.substringBefore(',').substringAfter('@').substringBefore(':')
                val tokens = raw.split(Regex("\\s+")).filter { it.isNotBlank() }
                val dest = tokens.lastOrNull { !it.startsWith("-") && it != jump && it != "ssh" }
                    ?: m.host.ifBlank { m.name }
                return ParsedRelayRoute(jumpHint = cleanJump.ifBlank { jump }, destination = dest, isRelayed = true)
            }
        }
        val dest = if (m.via) m.host.ifBlank { m.name } else raw.ifBlank { m.host }
        return ParsedRelayRoute(jumpHint = null, destination = dest, isRelayed = m.via)
    }

    /** True when a local `hc` machine entry is an inbound reverse HC peer (Anywhere, Anytime, or legacy `--temp --via`). */
    fun isInboundReverseMachine(m: MachineInfo): Boolean {
        if (!m.via) return false
        return m.temporary || parsePeerSignature(m.target) != null
    }

    /**
     * True ONLY when [target] is a managed bridged/relayed downstream command (`anytime-via`,
     * `relay-ssh.sh`, or zero-file `ANYWHERE_RELAY_JUMP=...`). Never matches direct SSH targets,
     * inbound reverse peers, or arbitrary user-defined `--via` scripts.
     */
    fun isManagedBridgedTarget(target: String?): Boolean {
        val raw = target?.trim().orEmpty()
        if (raw.isEmpty() || parsePeerSignature(raw) != null) return false
        if (ANYTIME_VIA_CMD_RE.matches(raw)) return true
        if (RELAY_SSH_QUOTED_RE.matches(raw)) return true
        if (raw.contains("relay-ssh.sh")) {
            val quoted = QUOTED_ARG_RE.findAll(raw).map { it.groupValues[1] }.toList()
            if (quoted.size >= 3 && quoted[0].endsWith("relay-ssh.sh")) return true
        }
        if (ANYWHERE_RELAY_JUMP_RE.containsMatchIn(raw) && ANYWHERE_RELAY_DEST_RE.containsMatchIn(raw)) {
            return true
        }
        return false
    }

    /**
     * True ONLY for managed 2-hop bridged/relayed downstream machines on the 0-level entry host
     * that are safe to clear and rediscover. Strictly excludes 1-hop direct machines (`!via`),
     * temporary entries, inbound reverse HC mounts, and custom manual `--via` tunnels.
     */
    fun isManagedBridgedMachine(m: MachineInfo): Boolean {
        if (m.name.isBlank() || !m.via || m.temporary || isInboundReverseMachine(m)) return false
        return isManagedBridgedTarget(m.target)
    }

    /** True when an inbound reverse machine on the entry hub is live and not TTL-expired. */
    fun isLiveInboundReverseMachine(m: MachineInfo, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (!isInboundReverseMachine(m)) return false
        if (!m.isConnected && m.state != "connecting") return false
        val sig = parsePeerSignature(m.target)
        if (sig?.isExpired(nowMs) == true) return false
        return true
    }

    /**
     * Resolves which local transit hop an inbound reverse HC machine physically traversed:
     * 1. Explicit `*_PEER_VIA` jump host Core ID
     * 2. Otherwise `*_PEER_HUB` if the orchestrating hub is another known machine in this tree
     * 3. Otherwise `null` (1-hop direct reverse -> anchored directly to entry hub)
     */
    fun resolveInboundReverseAnchor(
        peerSig: PeerTunnelSignature?,
        entryCoreId: String?,
        machineCoreId: String?,
        byCoreId: Map<String, String>, // coreId -> machineName (excluding entry hub)
    ): String? {
        if (peerSig == null) return null
        fun pick(cid: String?): String? {
            if (cid.isNullOrBlank() || cid == "local") return null
            if (!entryCoreId.isNullOrBlank() && cid == entryCoreId) return null
            if (!machineCoreId.isNullOrBlank() && cid == machineCoreId) return null
            return byCoreId[cid]
        }
        return pick(peerSig.peerViaCoreId) ?: pick(peerSig.peerHubCoreId)
    }

    /**
     * Resolves ALL truthful 1st-hop peers visible from [scopeMachineName]'s own HC address book:
     * - Managed bridged children parented by [scopeMachineName]
     * - Read-only probed 1st-hop neighbors (cycles allowed, expired reverse signatures ignored!)
     * - Active reverse links orchestrated by this Anywhere hub (instant 0ms sync)
     *
     * Map key: `null` represents the entry IP hub itself; non-null `String` is a federated machine name.
     */
    fun resolveScopeNeighborMap(
        scopeMachineName: String,
        allMachines: List<MachineInfo>,
        entryCoreId: String?,
        directParentByMachine: Map<String, String?>, // machineName -> parentMachineName (null = entry hub)
        neighborsByMachine: Map<String, RemoteNeighborSnapshot>,
        livePeerLinks: List<NativePeerLink>,
        nowMs: Long = System.currentTimeMillis(),
    ): Map<String?, ScopePeerMeta> {
        val out = LinkedHashMap<String?, ScopePeerMeta>()
        val byCoreId = HashMap<String, String>()
        val byName = HashMap<String, MachineInfo>()
        for (m in allMachines) {
            if (m.name.isBlank()) continue
            val isInbound = isInboundReverseMachine(m)
            if (m.temporary || isInbound) continue
            byName[m.name] = m
            if (!m.id.isNullOrBlank()) {
                byCoreId.putIfAbsent(m.id!!, m.name)
            }
        }

        // 1. Managed forward bridged children parented by scopeMachineName
        for (m in allMachines) {
            if (m.name.isBlank() || m.name == scopeMachineName || m.temporary || isInboundReverseMachine(m)) continue
            if (directParentByMachine[m.name] == scopeMachineName) {
                val parsed = parseRelayRouteInfo(m)
                out[m.name] = ScopePeerMeta(
                    remoteName = m.name,
                    temporary = m.temporary,
                    via = m.via,
                    remoteState = m.state,
                    isManagedChild = parsed.peerSig == null,
                    isReversePeer = parsed.peerSig != null,
                    peerSig = parsed.peerSig,
                )
            }
        }

        // 2. Read-only probed 1st-hop neighbors from scopeMachineName's own `hc machine ls`
        val probed = neighborsByMachine[scopeMachineName]?.neighbors.orEmpty()
        for (nb in probed) {
            // Scope view shows ONLY real 1st-hop direct machines (+ live reverse HC peers), never 2-hop `via` relays!
            if (nb.via && !nb.isReversePeer) continue
            val targetKey: String? = when {
                !entryCoreId.isNullOrBlank() && nb.coreId == entryCoreId -> null
                !nb.coreId.isNullOrBlank() && nb.coreId in byCoreId -> byCoreId.getValue(nb.coreId)
                nb.remoteName in byName -> nb.remoteName
                else -> continue
            }
            if (targetKey == scopeMachineName) continue
            if (nb.peerSig?.isExpired(nowMs) == true) continue
            val existing = out[targetKey]
            if (existing?.isManagedChild == true) {
                if (nb.remoteName.isNotBlank()) {
                    out[targetKey] = existing.copy(remoteName = nb.remoteName)
                }
                continue
            }
            if (!nb.isLive) continue
            out[targetKey] = ScopePeerMeta(
                remoteName = nb.remoteName.ifBlank { targetKey ?: "hub" },
                temporary = nb.temporary,
                via = nb.via,
                remoteState = nb.remoteState,
                isManagedChild = false,
                isReversePeer = nb.isReversePeer,
                isLocalOwned = !entryCoreId.isNullOrBlank() && nb.peerSig?.peerHubCoreId == entryCoreId,
                peerSig = nb.peerSig,
            )
        }

        // 3. Active reverse-mounted HC peer links owned by this hub (instant 0ms sync)
        for (link in livePeerLinks) {
            if (!link.isLive || link.consumer.machine != scopeMachineName) continue
            if (link.expiresAtMs != null && link.expiresAtMs > 0L && link.expiresAtMs <= nowMs) continue
            val prov = link.provider.machine
            val targetKey: String? = when {
                prov == "local" -> null
                prov in byName -> prov
                else -> continue
            }
            if (targetKey == scopeMachineName) continue
            if (out[targetKey]?.isManagedChild == true) continue
            out[targetKey] = ScopePeerMeta(
                remoteName = link.alias.ifBlank { targetKey ?: "hub" },
                temporary = true,
                via = true,
                remoteState = if (link.state == "active") "connected" else "connecting",
                isManagedChild = false,
                isReversePeer = true,
                isLocalOwned = true,
                peerSig = PeerTunnelSignature(
                    source = PeerSignatureSource.ANYWHERE,
                    peerId = link.linkId,
                    peerHubCoreId = entryCoreId,
                    peerViaCoreId = link.consumer.jumpCoreId,
                    expiresAtMs = link.expiresAtMs,
                ),
                localLink = link,
            )
        }

        return out
    }

    /**
     * Computes restrained Line-2 presentation metadata (deduplicated `viaAnchor` + `detailText` + `diffAlias`)
     * matching Anytime `64b47c3` with zero text badges on Line 1.
     */
    fun resolveScopeCardMeta(
        machineName: String?, // null = entry hub itself
        label: String,
        entryHubLabel: String,
        entryCoreId: String?,
        coreIdToLabel: Map<String, String>,
        scopeParentName: String?,
        endpoint: String,
        peerMeta: ScopePeerMeta?,
    ): ScopeCardPresentation {
        if (peerMeta == null) return ScopeCardPresentation()
        val remoteAlias = peerMeta.remoteName.trim()
        val isReverse = !peerMeta.isManagedChild && (peerMeta.isReversePeer || peerMeta.temporary)
        val diffAlias = !peerMeta.isManagedChild &&
            remoteAlias.isNotEmpty() &&
            !remoteAlias.equals(label, ignoreCase = true)

        if (!isReverse) {
            return ScopeCardPresentation(
                isReverse = false,
                remoteAlias = remoteAlias,
                diffAlias = diffAlias,
            )
        }

        val hubId = peerMeta.peerSig?.peerHubCoreId
        // Strict ownership check: NEVER treat an ambiguous missing/local hub string as locally owned!
        val isLocalOwned = peerMeta.isLocalOwned ||
            peerMeta.localLink != null ||
            (!entryCoreId.isNullOrBlank() && !hubId.isNullOrBlank() && hubId == entryCoreId)

        val resolvedHubName = hubId?.let { coreIdToLabel[it] }
        val viaHost = when {
            machineName == null -> when {
                isLocalOwned -> scopeParentName?.takeUnless { it.equals(label, ignoreCase = true) }
                resolvedHubName != null && !resolvedHubName.equals(label, ignoreCase = true) -> resolvedHubName
                !hubId.isNullOrBlank() -> "他端中枢"
                else -> scopeParentName?.takeUnless { it.equals(label, ignoreCase = true) }
            }
            isLocalOwned -> entryHubLabel
            resolvedHubName != null && !resolvedHubName.equals(label, ignoreCase = true) -> resolvedHubName
            !hubId.isNullOrBlank() -> "他端中枢"
            else -> scopeParentName?.takeUnless { it.equals(label, ignoreCase = true) }
        }

        val viaAnchor = viaHost?.takeIf { it.isNotBlank() }
            ?: remoteAlias.takeIf { it.isNotBlank() }
            ?: endpoint

        val detailText = when {
            machineName == null -> if (!viaHost.isNullOrBlank() && diffAlias) remoteAlias else endpoint
            else -> {
                val redundant = endpoint.isBlank() ||
                    endpoint.equals(label, ignoreCase = true) ||
                    endpoint.equals(viaAnchor, ignoreCase = true)
                if (redundant) {
                    if (diffAlias && !remoteAlias.equals(viaAnchor, ignoreCase = true)) remoteAlias else ""
                } else {
                    endpoint
                }
            }
        }

        return ScopeCardPresentation(
            isReverse = true,
            isLocalOwned = isLocalOwned,
            remoteAlias = remoteAlias,
            diffAlias = diffAlias,
            viaAnchor = viaAnchor,
            detailText = detailText,
        )
    }

    fun buildSafeVerifyCommand(alias: String): String {
        val clean = alias.trim()
        return if (isValidHcName(clean)) {
            "hc machine ls && hc exec --on $clean -- hostname"
        } else {
            "hc machine ls && hc exec --on ${shellSingleQuote(clean)} -- hostname"
        }
    }
}
