package dev.anywhere.app.data.topology

import android.content.Context
import dev.anywhere.app.R
import dev.anywhere.core.protocol.CoreClient
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.UUID

data class ConnectPeerRequest(
    val consumer: String,
    val provider: String, // "local" for entry IP hub, or federated machine name
    val alias: String,
    val ttlSec: Int = 0, // 0 = manual, 1800 = 30m, 7200 = 2h
    val clientReqId: String = UUID.randomUUID().toString(),
)

data class PeerActionResult(
    val ok: Boolean,
    val link: NativePeerLink? = null,
    val links: List<NativePeerLink> = emptyList(),
    val error: String? = null,
)

/**
 * 100% pure-native Android Kotlin control plane for:
 * 1. Zero-file stdin-bootstrapped reverse & cross-node HC peer links (`anywhere_peer_hub.py`)
 * 2. Read-only 1st-hop neighbor probing across direct and bridged machines (cycles safely allowed)
 * 3. Ownership-guarded removal of external temporary/synced HC entries
 */
class NativePeerEngine(context: Context) {

    private val hubScriptBytes: ByteArray by lazy {
        context.resources.openRawResource(R.raw.anywhere_peer_hub).use { it.readBytes() }
    }

    suspend fun checkHubEligibility(client: CoreClient): PeerHubCapability {
        if (client.isClosed || !client.hello.hasMethod("machine.exec")) {
            return PeerHubCapability(checked = true, available = false, error = "远端不支持 machine.exec")
        }
        val probeLine =
            """PATH="${'$'}PATH:/opt/homebrew/bin:/usr/local/bin:${'$'}HOME/.local/bin"; """ +
                """p3=$(command -v python3 2>/dev/null || true); """ +
                """hc=$(command -v hc 2>/dev/null || true); """ +
                """printf '{"py":%s,"hc":%s}\n' "$([ -n "${'$'}p3" ] && echo true || echo false)" "$([ -n "${'$'}hc" ] && echo true || echo false)" """
        val res = runCatching { client.execOnMachine(line = probeLine, timeoutSec = 6.0) }.getOrNull()
            ?: return PeerHubCapability(checked = true, available = false, error = "中枢探测失败")
        val obj = parseLastJsonObject(res.stdout)
        val hasPy = obj?.bool("py") == true
        val hasHc = obj?.bool("hc") == true
        return PeerHubCapability(
            checked = true,
            available = hasPy && hasHc,
            hasPython3 = hasPy,
            hasHc = hasHc,
            error = when {
                !hasPy -> "入口中枢缺少 python3"
                !hasHc -> "入口中枢缺少 hc"
                else -> null
            },
        )
    }

    suspend fun listPeers(client: CoreClient): List<NativePeerLink> {
        if (client.isClosed || !client.hello.hasMethod("machine.exec")) return emptyList()
        val res = runCatching {
            client.execOnMachine(
                argv = listOf("/bin/sh", "-c", buildPythonStdinShell("list")),
                input = hubScriptBytes,
                timeoutSec = 8.0,
            )
        }.getOrNull() ?: return emptyList()
        val obj = parseLastJsonObject(res.stdout) ?: return emptyList()
        return parseLinksArray(obj["links"] as? JsonArray)
    }

    suspend fun connectPeer(client: CoreClient, request: ConnectPeerRequest): PeerActionResult {
        if (client.isClosed || !client.hello.hasMethod("machine.exec")) {
            return PeerActionResult(ok = false, error = "当前中枢未连接")
        }
        val cleanAlias = request.alias.trim()
        if (cleanAlias.isNotEmpty() && !PeerSignatureParser.isValidHcName(cleanAlias)) {
            return PeerActionResult(ok = false, error = "别名需为 1-32 位字母/数字/.-_")
        }
        if (!PeerSignatureParser.isValidHcName(request.consumer)) {
            return PeerActionResult(ok = false, error = "消费节点名称无效")
        }
        val reqJson = buildJsonObject {
            put("consumer", request.consumer)
            put("provider", request.provider)
            put("alias", cleanAlias)
            put("ttlSec", request.ttlSec.coerceIn(0, 86_400))
            put("clientReqId", request.clientReqId)
        }.toString()
        val reqB64 = Base64.getEncoder().encodeToString(reqJson.toByteArray(StandardCharsets.UTF_8))

        val res = runCatching {
            client.execOnMachine(
                argv = listOf("/bin/sh", "-c", buildPythonStdinShell("connect $reqB64")),
                input = hubScriptBytes,
                timeoutSec = 60.0,
            )
        }.getOrElse { err ->
            return PeerActionResult(ok = false, error = PeerSignatureParser.sanitizeDiagnostic(err.message ?: "建立链路失败"))
        }

        if (res.timedOut) {
            return PeerActionResult(ok = false, error = "挂载超时，请刷新确认远端状态")
        }
        val obj = parseLastJsonObject(res.stdout)
            ?: return PeerActionResult(
                ok = false,
                error = PeerSignatureParser.sanitizeDiagnostic(res.stderr.ifBlank { "中枢未返回有效响应" }),
            )
        val ok = obj.bool("ok") == true
        val link = (obj["link"] as? JsonObject)?.let(::parsePeerLink)
        val err = obj.str("error")?.let { PeerSignatureParser.sanitizeDiagnostic(it) }
        return PeerActionResult(ok = ok, link = link, error = err)
    }

    suspend fun disconnectPeer(client: CoreClient, linkId: String): PeerActionResult {
        if (client.isClosed || !client.hello.hasMethod("machine.exec")) {
            return PeerActionResult(ok = false, error = "当前中枢未连接")
        }
        if (!PeerSignatureParser.isValidHcName(linkId)) {
            return PeerActionResult(ok = false, error = "无效链路 ID")
        }
        val res = runCatching {
            client.execOnMachine(
                argv = listOf("/bin/sh", "-c", buildPythonStdinShell("disconnect ${PeerSignatureParser.shellSingleQuote(linkId)}")),
                input = hubScriptBytes,
                timeoutSec = 28.0,
            )
        }.getOrElse { err ->
            return PeerActionResult(ok = false, error = PeerSignatureParser.sanitizeDiagnostic(err.message ?: "断开失败"))
        }
        val obj = parseLastJsonObject(res.stdout)
            ?: return PeerActionResult(ok = false, error = "断开响应异常")
        return PeerActionResult(
            ok = obj.bool("ok") == true,
            link = (obj["link"] as? JsonObject)?.let(::parsePeerLink),
            error = obj.str("error")?.let { PeerSignatureParser.sanitizeDiagnostic(it) },
        )
    }

    suspend fun disconnectAllPeers(client: CoreClient): PeerActionResult {
        if (client.isClosed || !client.hello.hasMethod("machine.exec")) {
            return PeerActionResult(ok = false, error = "当前中枢未连接")
        }
        val res = runCatching {
            client.execOnMachine(
                argv = listOf("/bin/sh", "-c", buildPythonStdinShell("disconnect-all")),
                input = hubScriptBytes,
                timeoutSec = 35.0,
            )
        }.getOrElse { err ->
            return PeerActionResult(ok = false, error = PeerSignatureParser.sanitizeDiagnostic(err.message ?: "全部断开失败"))
        }
        val obj = parseLastJsonObject(res.stdout)
            ?: return PeerActionResult(ok = false, error = "断开响应异常")
        return PeerActionResult(
            ok = obj.bool("ok") == true,
            links = parseLinksArray(obj["links"] as? JsonArray),
            error = obj.str("error")?.let { PeerSignatureParser.sanitizeDiagnostic(it) },
        )
    }

    /**
     * Read-only 1st-hop neighbor discovery on ANY online machine (direct or bridged; cycles allowed).
     * Security invariant: parses non-secret signatures on `--via` entries and NEVER stores raw `--via` target!
     */
    suspend fun probeMachineNeighbors(
        client: CoreClient,
        machineName: String,
    ): RemoteNeighborSnapshot {
        val now = System.currentTimeMillis()
        if (client.isClosed || !client.hello.hasMethod("machine.exec")) {
            return RemoteNeighborSnapshot(machineName = machineName, fetchedAtMs = now, error = "offline")
        }
        val probeCmd =
            """PATH="${'$'}PATH:/opt/homebrew/bin:/usr/local/bin:${'$'}HOME/.local/bin"; """ +
                """p=$(command -v hc 2>/dev/null) || p="${'$'}HOME/.local/bin/hc"; """ +
                """[ -x "${'$'}p" ] || exit 127; """ +
                """"${'$'}p" server status --json 2>/dev/null || echo '{}'; """ +
                """printf '\n__AW_SPLIT__\n'; """ +
                """"${'$'}p" machine ls --json 2>/dev/null || echo '{}'"""
        val res = runCatching {
            client.execOnMachine(line = probeCmd, onMachine = machineName, timeoutSec = 9.0)
        }.getOrNull() ?: return RemoteNeighborSnapshot(machineName = machineName, fetchedAtMs = now, error = "probe failed")

        if (!res.isSuccess || !res.stdout.contains("__AW_SPLIT__")) {
            return RemoteNeighborSnapshot(machineName = machineName, fetchedAtMs = now, error = "invalid output")
        }
        return parseNeighborProbeStdout(machineName, res.stdout, now)
    }

    suspend fun removeExternalPeer(
        client: CoreClient,
        consumerMachine: String,
        alias: String,
        peerId: String?,
        source: PeerSignatureSource,
    ): Result<Unit> {
        if (client.isClosed || !client.hello.hasMethod("machine.exec")) {
            return Result.failure(IllegalStateException("当前中枢未连接"))
        }
        if (!PeerSignatureParser.isValidHcName(consumerMachine) || !PeerSignatureParser.isValidHcName(alias)) {
            return Result.failure(IllegalArgumentException("设备名或别名不合法"))
        }
        val tagPrefix = when (source) {
            PeerSignatureSource.ANYWHERE -> "ANYWHERE_PEER_ID="
            PeerSignatureSource.ANYTIME -> "ANYTIME_PEER_ID="
            PeerSignatureSource.GENERIC -> ""
        }
        val py = listOf(
            "import json, os, shutil, subprocess, sys",
            "alias, peer_id, prefix = sys.argv[1], sys.argv[2], sys.argv[3]",
            "hc = shutil.which('hc') or os.path.expanduser('~/.local/bin/hc')",
            "ls = subprocess.run([hc, 'machine', 'ls', '--json'], capture_output=True, text=True, timeout=8)",
            "if ls.returncode != 0: sys.exit(2)",
            "items = json.loads(ls.stdout or '{}').get('machines') or []",
            "ent = next((m for m in items if isinstance(m, dict) and m.get('name') == alias), None)",
            "if ent is None: sys.exit(0)",
            "tgt = str(ent.get('target') or '')",
            "if peer_id and prefix and (f'{prefix}{peer_id}' not in tgt): sys.exit(3)",
            "if (not peer_id or not prefix) and not ent.get('temporary'): sys.exit(3)",
            "rm = subprocess.run([hc, 'machine', 'rm', alias, '--json'], capture_output=True, text=True, timeout=8)",
            "sys.exit(rm.returncode)",
        ).joinToString("\n")
        val sh =
            """PATH="${'$'}PATH:/opt/homebrew/bin:/usr/local/bin:${'$'}HOME/.local/bin" """ +
                "python3 -c ${PeerSignatureParser.shellSingleQuote(py)} " +
                "${PeerSignatureParser.shellSingleQuote(alias)} " +
                "${PeerSignatureParser.shellSingleQuote(peerId.orEmpty())} " +
                PeerSignatureParser.shellSingleQuote(tagPrefix)
        val targetMachine = consumerMachine.takeUnless { it == "local" }
        val displayConsumer = if (targetMachine == null) "入口中枢" else consumerMachine
        val res = runCatching {
            client.execOnMachine(argv = listOf("/bin/sh", "-c", sh), onMachine = targetMachine, timeoutSec = 14.0)
        }.getOrElse { return Result.failure(it) }
        return when (res.code) {
            0 -> Result.success(Unit)
            3 -> Result.failure(IllegalStateException("远端设备「$alias」归属已变更，已中止移除"))
            else -> Result.failure(IllegalStateException("未能从 $displayConsumer 移除设备「$alias」"))
        }
    }

    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        /**
         * Wraps `python3 -B -u - <args>` with automatic `SSH_AUTH_SOCK` discovery (macOS launchd & Linux)
         * so even headless `hc` daemons seamlessly authenticate downstream SSH hops without user intervention.
         */
        fun buildPythonStdinShell(pyArgs: String): String =
            """PATH="${'$'}PATH:/opt/homebrew/bin:/usr/local/bin:${'$'}HOME/.local/bin"; """ +
                """if [ -z "${'$'}{SSH_AUTH_SOCK:-}" ] || [ ! -S "${'$'}{SSH_AUTH_SOCK:-}" ]; then """ +
                """for s in /private/tmp/com.apple.launchd.*/Listeners /var/run/com.apple.launchd.*/Listeners "${'$'}{XDG_RUNTIME_DIR:-/run/user/$(id -u)}/ssh-agent.socket" "${'$'}{XDG_RUNTIME_DIR:-/run/user/$(id -u)}/keyring/ssh"; do """ +
                """if [ -S "${'$'}s" ]; then export SSH_AUTH_SOCK="${'$'}s"; break; fi; done; fi; """ +
                """exec python3 -B -u - $pyArgs"""

        fun parseNeighborProbeStdout(
            machineName: String,
            stdout: String,
            fetchedAtMs: Long = System.currentTimeMillis(),
        ): RemoteNeighborSnapshot {
            val parts = stdout.split("__AW_SPLIT__", limit = 2)
            if (parts.size < 2) {
                return RemoteNeighborSnapshot(machineName = machineName, fetchedAtMs = fetchedAtMs, error = "split missing")
            }
            val statusObj = parseLastJsonObject(parts[0])
            val lsObj = parseLastJsonObject(parts[1])
                ?: return RemoteNeighborSnapshot(machineName = machineName, fetchedAtMs = fetchedAtMs, error = "ls parse error")
            val observedCoreId = (statusObj?.get("core") as? JsonObject)?.str("id")
            val arr = lsObj["machines"] as? JsonArray
            val out = ArrayList<RemoteNeighborEntry>()
            val seen = HashSet<String>()
            if (arr != null) {
                for (el in arr) {
                    val m = el as? JsonObject ?: continue
                    val rName = m.str("name")?.trim().orEmpty()
                    val rId = m.str("id")?.takeIf { it.isNotBlank() }
                    if (observedCoreId != null && rId == observedCoreId) continue
                    val key = if (rId != null) "id:$rId" else "name:$rName"
                    if (!seen.add(key)) continue
                    val via = m.bool("via") == true
                    val temporary = m.bool("temporary") == true
                    val rawTarget = m.str("target").orEmpty()
                    val sig = if (via || rawTarget.contains("_PEER_ID=")) {
                        PeerSignatureParser.parsePeerSignature(rawTarget)
                    } else {
                        null
                    }
                    out.add(
                        RemoteNeighborEntry(
                            remoteName = rName.ifBlank { m.str("host").orEmpty().ifBlank { "node" } },
                            coreId = rId,
                            host = m.str("host").orEmpty(),
                            // Security invariant: NEVER persist raw `--via` target commands!
                            sanitizedTarget = if (via) "" else rawTarget,
                            via = via,
                            temporary = temporary,
                            remoteState = m.str("state") ?: "unknown",
                            peerSig = sig,
                        ),
                    )
                }
            }
            return RemoteNeighborSnapshot(
                machineName = machineName,
                coreId = observedCoreId,
                neighbors = out,
                fetchedAtMs = fetchedAtMs,
            )
        }

        fun parseLinksArray(arr: JsonArray?): List<NativePeerLink> {
            if (arr == null) return emptyList()
            return arr.mapNotNull { (it as? JsonObject)?.let(::parsePeerLink) }
        }

        fun parsePeerLink(obj: JsonObject): NativePeerLink? {
            val linkId = obj.str("linkId")?.takeIf { it.isNotBlank() } ?: return null
            val consumer = (obj["consumer"] as? JsonObject)?.let(::parseEndpoint) ?: return null
            val provider = (obj["provider"] as? JsonObject)?.let(::parseEndpoint) ?: return null
            return NativePeerLink(
                linkId = linkId,
                alias = obj.str("alias").orEmpty().ifBlank { provider.machine },
                consumer = consumer,
                provider = provider,
                state = obj.str("state") ?: "active",
                cleanupState = obj.str("cleanupState"),
                remotePort = obj.int("remotePort") ?: 0,
                createdAtMs = obj.long("createdAtMs") ?: 0L,
                expiresAtMs = obj.long("expiresAtMs")?.takeIf { it > 0L },
                activeSessions = obj.int("activeSessions") ?: 0,
                bytesRelayed = obj.long("bytesRelayed") ?: 0L,
            )
        }

        private fun parseEndpoint(obj: JsonObject): NativePeerEndpoint? {
            val machine = obj.str("machine")?.takeIf { it.isNotBlank() } ?: return null
            return NativePeerEndpoint(
                machine = machine,
                coreId = obj.str("coreId")?.takeIf { it.isNotBlank() },
                jumpName = obj.str("jumpName")?.takeIf { it.isNotBlank() },
                jumpCoreId = obj.str("jumpCoreId")?.takeIf { it.isNotBlank() },
            )
        }

        private fun parseLastJsonObject(raw: String): JsonObject? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return null
            runCatching { json.parseToJsonElement(trimmed) as? JsonObject }.getOrNull()?.let { return it }
            return trimmed.lineSequence()
                .map { it.trim() }
                .filter { it.startsWith("{") && it.endsWith("}") }
                .lastOrNull()
                ?.let { line -> runCatching { json.parseToJsonElement(line) as? JsonObject }.getOrNull() }
        }

        private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
        private fun JsonObject.bool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull
        private fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull
        private fun JsonObject.long(key: String): Long? = (this[key] as? JsonPrimitive)?.longOrNull
    }
}
