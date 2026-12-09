package dev.anywhere.core.protocol

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

data class HelloInfo(
    val generation: Int,
    val version: String,
    val coreId: String,
    val coreName: String,
    val framed: Boolean,
    val methods: Set<String>,
    val features: Set<String>,
) {
    fun hasMethod(name: String): Boolean = name in methods
}

data class AgentStatus(
    val state: String,
    val kind: String? = null,
    val progress: Int? = null,
    val app: String? = null,
    val title: String? = null,
    val msg: String? = null,
)

data class ForegroundInfo(
    val pid: Int? = null,
    val name: String = "",
    val argv: List<String> = emptyList(),
    val cwd: String = "",
)

enum class EffectiveAttention(val rank: Int) {
    BLOCKED(0),
    ERROR(1),
    DONE(2),
    WORKING(3),
    IDLE(4),
    UNKNOWN(5),
}

data class TerminalRecord(
    val address: String,
    val name: String? = null,
    val labels: Map<String, String> = emptyMap(),
    val argv: List<String> = emptyList(),
    val cwd: String = "",
    val state: String = "live",
    val pid: Int? = null,
    val exitCode: Int? = null,
    val signal: Int? = null,
    val reason: String? = null,
    val createdMs: Long = 0L,
    val finishedMs: Long? = null,
    val screen: String = "exact",
    val cols: Int = 80,
    val rows: Int = 24,
    val identity: String = "",
    val status: AgentStatus? = null,
    val statusMs: Long? = null,
    val records: Map<String, AgentStatus> = emptyMap(),
    val turn: Long = 0L,
    val reported: Boolean = false,
    val title: String = "",
    val parent: String? = null,
    val keep: Boolean = false,
    val template: String? = null,
    val foreground: ForegroundInfo? = null,
    val localStatusChangedMs: Long = 0L,
) {
    val isLive: Boolean get() = state == "live"
    val isWaitingForRestart: Boolean get() = isLive && pid == null && !reason.isNullOrBlank()
    val isPinned: Boolean get() = !labels["herdr.pinned"].isNullOrBlank()

    /** Machine prefix for federated terminals (`company/t7` -> `"company"`), null for local (`t7`). */
    val machinePrefix: String?
        get() = address.indexOf('/').takeIf { it > 0 }?.let { address.substring(0, it) }

    val shortId: String
        get() = address.substringAfterLast('/')

    val effectiveCwd: String
        get() = foreground?.cwd?.takeIf { it.isNotBlank() } ?: cwd

    val programName: String
        get() {
            status?.app?.takeIf { it.isNotBlank() }?.let { return it }
            records.values.firstNotNullOfOrNull { it.app?.takeIf { a -> a.isNotBlank() } }?.let { return it }
            records.keys.firstOrNull { it.isNotBlank() && it != "default" }?.let { return it }
            val fgName = foreground?.name?.trim().orEmpty()
            detectKnownAgent(fgName)?.let { return it }
            detectKnownAgentInArgv(foreground?.argv.orEmpty())?.let { return it }
            if (fgName.isNotBlank() && !isRuntimeWrapper(fgName)) return fgName
            detectKnownAgentInArgv(argv)?.let { return it }
            if (fgName.isNotBlank()) return fgName
            return argv.firstOrNull()?.substringAfterLast('/')?.takeIf { it.isNotBlank() } ?: "shell"
        }

    val isAgent: Boolean
        get() = reported || status != null || records.isNotEmpty() || detectKnownAgent(programName) != null

    /**
     * Exact `herdr.seen=<turn>` attention calculation per `herdr-core` spec §6.4:
     * - `blocked` -> BLOCKED, `error` -> ERROR, `working` -> WORKING
     * - If `reported`: any other word is DONE when `turn > seen`, or when `herdr.seen` is missing and raw word == "done"; else IDLE
     * - Unreported (`status == null && !reported`) -> UNKNOWN (process liveness != status)
     */
    fun effectiveAttention(): EffectiveAttention {
        val raw = status?.state?.lowercase()
        return when (raw) {
            "blocked" -> EffectiveAttention.BLOCKED
            "error" -> EffectiveAttention.ERROR
            "working" -> EffectiveAttention.WORKING
            null -> if (reported) {
                val seen = labels["herdr.seen"]?.toLongOrNull()
                if (seen != null && turn > seen) EffectiveAttention.DONE else EffectiveAttention.IDLE
            } else {
                EffectiveAttention.UNKNOWN
            }
            else -> {
                val seen = labels["herdr.seen"]?.toLongOrNull()
                when {
                    seen != null && turn > seen -> EffectiveAttention.DONE
                    seen == null && raw == "done" -> EffectiveAttention.DONE
                    else -> EffectiveAttention.IDLE
                }
            }
        }
    }

    val lastActivityMs: Long
        get() = maxOf(localStatusChangedMs, statusMs ?: 0L, createdMs)

    val displayTitle: String
        get() {
            if (!name.isNullOrBlank()) return name
            val statusTitle = status?.title?.trim().orEmpty()
            if (statusTitle.isNotBlank()) return statusTitle
            val cleanedOsc = cleanTitle(title)
            if (cleanedOsc.isNotBlank() &&
                cleanedOsc != address &&
                cleanedOsc != shortId &&
                !cleanedOsc.equals(programName, ignoreCase = true) &&
                !cleanedOsc.startsWith("/") &&
                !cleanedOsc.startsWith("~")
            ) {
                return cleanedOsc
            }
            val folder = effectiveCwd.trimEnd('/').substringAfterLast('/')
            return if (folder.isNotBlank() && folder != "~") "$programName · $folder" else programName
        }

    companion object {
        private val KNOWN_AGENT_APPS = setOf(
            "claude", "codex", "pi", "omp", "opencode", "gemini",
            "aider", "amp", "antigravity", "cursor", "agy",
            "copilot", "kimi", "grok", "goose",
        )

        private val RUNTIME_WRAPPERS = setOf(
            "node", "nodejs", "bun", "deno", "python", "python3", "ruby", "env", "npx", "tsx",
        )

        private val SEMVER_COMM_REGEX = Regex("^v?\\d+\\.\\d+(?:\\.\\d+.*)?$")

        private fun isRuntimeWrapper(name: String): Boolean {
            val lower = name.lowercase()
            return lower in RUNTIME_WRAPPERS || SEMVER_COMM_REGEX.matches(lower)
        }

        private fun detectKnownAgent(token: String): String? {
            val norm = token.trim().lowercase().substringAfterLast('/').removeSuffix(".exe")
            if (norm.isEmpty()) return null
            if (norm in KNOWN_AGENT_APPS) return norm
            return when {
                norm == "claude-code" || norm == "claudecode" || norm.startsWith("claude-") -> "claude"
                norm == "openai-codex" || norm.startsWith("codex-") -> "codex"
                norm == "oh-my-pi" || norm.startsWith("omp-") -> "omp"
                norm == "pi-coding-agent" || norm == "pi-agent" -> "pi"
                norm == "gemini-cli" || norm.startsWith("gemini-") -> "gemini"
                norm == "open-code" -> "opencode"
                norm == "cursor-agent" || norm.startsWith("cursor-") -> "cursor"
                norm == "github-copilot" || norm == "gh-copilot" -> "copilot"
                norm == "ampcode" -> "amp"
                norm.startsWith("kimi-") -> "kimi"
                norm.startsWith("grok-") -> "grok"
                norm.startsWith("goose-") -> "goose"
                else -> null
            }
        }

        private fun detectKnownAgentInArgv(args: List<String>): String? {
            if (args.isEmpty()) return null
            for (arg in args.take(4)) {
                val base = arg.substringAfterLast('/').removeSuffix(".js").removeSuffix(".mjs").removeSuffix(".cjs")
                detectKnownAgent(base)?.let { return it }
                val lower = arg.lowercase()
                when {
                    lower.contains("/claude/") || lower.contains("/claude-code") || lower.contains("@anthropic-ai/claude") -> return "claude"
                    lower.contains("/codex") || lower.contains("@openai/codex") -> return "codex"
                    lower.contains("oh-my-pi") -> return "omp"
                    lower.contains("pi-coding-agent") || lower.contains("/@mariozechner/pi") -> return "pi"
                    lower.contains("antigravity") || lower.contains("/agy") -> return "antigravity"
                    lower.contains("gemini-cli") || lower.contains("@google/gemini") -> return "gemini"
                    lower.contains("opencode") -> return "opencode"
                }
            }
            return null
        }

        private fun cleanTitle(raw: String): String =
            raw.trim().replace(Regex("^[\\p{So}\\p{Sk}⠋⠙⠹⠸⠼⠴⠦⠧⠇⠏•·\\s]+"), "").trim()
    }
}

data class MachineInfo(
    val name: String,
    val target: String = "",
    val via: Boolean = false,
    val temporary: Boolean = false,
    val session: String? = null,
    val id: String = "",
    val host: String = "",
    val version: String = "",
    val state: String = "unknown",
    val sinceMs: Long? = null,
    val why: String? = null,
) {
    val isConnected: Boolean get() = state == "connected"
}

data class LayoutSpace(
    val id: String,
    val name: String,
    val folder: String,
    val machine: String?,
    val tabs: List<LayoutTab>,
) {
    val displayName: String
        get() = name.takeIf { it.isNotBlank() }
            ?: folder.trimEnd('/').substringAfterLast('/').takeIf { it.isNotBlank() }
            ?: "~"
}

data class LayoutTab(
    val id: String,
    val name: String,
    val terminalAddresses: List<String>,
)

data class HerdrLayoutDoc(
    val version: Long = 0L,
    val spaces: List<LayoutSpace> = emptyList(),
)

data class DisplayFacts(
    val fg: String,
    val bg: String,
    val cursor: String,
    val cellWidthPx: Int? = null,
    val cellHeightPx: Int? = null,
)

class RpcException(
    val code: Int,
    val kind: String?,
    override val message: String,
    val hint: String? = null,
) : Exception(if (hint.isNullOrBlank()) message else "$message ($hint)")

object WireParsers {
    fun parseHello(obj: JsonObject): HelloInfo {
        val core = obj["core"]?.jsonObject
        return HelloInfo(
            generation = obj.int("generation") ?: 0,
            version = obj.str("version").orEmpty(),
            coreId = core?.str("id").orEmpty(),
            coreName = core?.str("name").orEmpty(),
            framed = obj.bool("framed") ?: false,
            methods = obj["methods"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }?.toSet().orEmpty(),
            features = obj["features"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }?.toSet().orEmpty(),
        )
    }

    fun parseStatus(el: JsonElement?): AgentStatus? {
        if (el == null) return null
        if (el is JsonPrimitive) {
            val s = el.contentOrNull?.takeIf { it.isNotBlank() } ?: return null
            return AgentStatus(state = s)
        }
        val obj = el as? JsonObject ?: return null
        val state = obj.str("state")?.takeIf { it.isNotBlank() } ?: return null
        return AgentStatus(
            state = state,
            kind = obj.str("kind"),
            progress = obj.int("progress"),
            app = obj.str("app"),
            title = obj.str("title"),
            msg = obj.str("msg"),
        )
    }

    fun parseRecordsMap(el: JsonElement?): Map<String, AgentStatus> {
        val obj = el as? JsonObject ?: return emptyMap()
        val out = LinkedHashMap<String, AgentStatus>(obj.size)
        for ((k, v) in obj) {
            parseStatus(v)?.let { out[k] = it }
        }
        return out
    }

    fun parseForeground(el: JsonElement?): ForegroundInfo? {
        val obj = el as? JsonObject ?: return null
        return ForegroundInfo(
            pid = obj.int("pid"),
            name = obj.str("name").orEmpty(),
            argv = obj.strList("argv"),
            cwd = obj.str("cwd").orEmpty(),
        )
    }

    fun parseLabels(el: JsonElement?): Map<String, String> {
        val obj = el as? JsonObject ?: return emptyMap()
        val out = LinkedHashMap<String, String>(obj.size)
        for ((k, v) in obj) {
            v.jsonPrimitive.contentOrNull?.let { out[k] = it }
        }
        return out
    }

    fun parseTerminal(obj: JsonObject): TerminalRecord {
        return TerminalRecord(
            address = obj.str("address").orEmpty(),
            name = obj.str("name"),
            labels = parseLabels(obj["labels"]),
            argv = obj.strList("argv"),
            cwd = obj.str("cwd").orEmpty(),
            state = obj.str("state") ?: "live",
            pid = obj.int("pid"),
            exitCode = obj.int("exit_code"),
            signal = obj.int("signal"),
            reason = obj.str("reason"),
            createdMs = obj.long("created_ms") ?: 0L,
            finishedMs = obj.long("finished_ms"),
            screen = obj.str("screen") ?: "exact",
            cols = obj.int("cols") ?: 80,
            rows = obj.int("rows") ?: 24,
            identity = obj.str("identity").orEmpty(),
            status = parseStatus(obj["status"]),
            statusMs = obj.long("status_ms"),
            records = parseRecordsMap(obj["records"]),
            turn = obj.long("turn") ?: 0L,
            reported = obj.bool("reported") ?: false,
            title = obj.str("title").orEmpty(),
            parent = obj.str("parent"),
            keep = obj.bool("keep") ?: false,
            template = obj.str("template"),
            foreground = parseForeground(obj["foreground"]),
            localStatusChangedMs = obj.long("status_ms") ?: obj.long("created_ms") ?: 0L,
        )
    }

    fun parseMachine(obj: JsonObject): MachineInfo = MachineInfo(
        name = obj.str("name").orEmpty(),
        target = obj.str("target").orEmpty(),
        via = obj.bool("via") ?: false,
        temporary = obj.bool("temporary") ?: false,
        session = obj.str("session"),
        id = obj.str("id").orEmpty(),
        host = obj.str("host").orEmpty(),
        version = obj.str("version").orEmpty(),
        state = obj.str("state") ?: "unknown",
        sinceMs = obj.long("since_ms"),
        why = obj.str("why"),
    )

    fun parseHerdrDoc(resultObj: JsonObject, machine: String?): HerdrLayoutDoc {
        val version = resultObj.long("version") ?: 0L
        val valueObj = resultObj["value"] as? JsonObject ?: return HerdrLayoutDoc(version, emptyList())
        val spacesArr = valueObj["spaces"] as? JsonArray ?: return HerdrLayoutDoc(version, emptyList())
        val spaces = spacesArr.mapNotNull { spEl ->
            val sp = spEl as? JsonObject ?: return@mapNotNull null
            val rawId = sp.str("id").orEmpty()
            val id = if (machine != null) "$machine/$rawId" else rawId
            val tabsArr = sp["tabs"] as? JsonArray
            val tabs = tabsArr?.mapNotNull { tbEl ->
                val tb = tbEl as? JsonObject ?: return@mapNotNull null
                val rawTabId = tb.str("id").orEmpty()
                val tabId = if (machine != null) "$machine/$rawTabId" else rawTabId
                val addrs = mutableListOf<String>()
                tb["root"]?.let { collectTerminals(it, machine, addrs) }
                LayoutTab(id = tabId, name = tb.str("name").orEmpty(), terminalAddresses = addrs)
            }.orEmpty()
            LayoutSpace(
                id = id,
                name = sp.str("name").orEmpty(),
                folder = sp.str("folder").orEmpty(),
                machine = machine,
                tabs = tabs,
            )
        }
        return HerdrLayoutDoc(version = version, spaces = spaces)
    }

    private fun collectTerminals(nodeEl: JsonElement, machine: String?, out: MutableList<String>) {
        val node = nodeEl as? JsonObject ?: return
        val content = node["content"] as? JsonObject
        val term = content?.str("terminal")
        if (!term.isNullOrBlank()) {
            out.add(if (machine != null && !term.contains('/')) "$machine/$term" else term)
        }
        (node["floating"] as? JsonArray)?.forEach { flEl ->
            val fl = flEl as? JsonObject
            val flTerm = (fl?.get("content") as? JsonObject)?.str("terminal")
            if (!flTerm.isNullOrBlank()) {
                out.add(if (machine != null && !flTerm.contains('/')) "$machine/$flTerm" else flTerm)
            }
        }
        (node["children"] as? JsonArray)?.forEach { child ->
            collectTerminals(child, machine, out)
        }
    }

    fun parseRpcError(errObj: JsonObject): RpcException {
        val data = errObj["data"] as? JsonObject
        return RpcException(
            code = errObj.int("code") ?: -32000,
            kind = data?.str("kind"),
            message = errObj.str("message") ?: "core call failed",
            hint = data?.str("hint"),
        )
    }

    fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
    fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull
    fun JsonObject.long(key: String): Long? = (this[key] as? JsonPrimitive)?.longOrNull
    fun JsonObject.bool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull
    fun JsonObject.strList(key: String): List<String> =
        (this[key] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
}
