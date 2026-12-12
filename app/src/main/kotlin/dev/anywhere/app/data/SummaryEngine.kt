package dev.anywhere.app.data

import androidx.compose.runtime.Immutable
import dev.anywhere.core.protocol.CoreClient
import dev.anywhere.core.protocol.MachineInfo
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.nio.charset.StandardCharsets

/**
 * Metadata-only handle for a model discovered from a remote device's `~/.pi/agent/models.json`.
 * API keys and private endpoints are NEVER copied to or persisted on the Android device.
 */
@Immutable
data class RemoteModelOption(
    val key: String,
    val modelId: String,
    val providerKey: String,
    val displayName: String,
    val providerTag: String,
    val api: String,
    val reasoning: Boolean,
    val sourceHostId: String,
    val sourceMachine: String?, // null = direct entry IP host, non-null = federated machine name
    val sourceLabel: String,
) {
    val isDirectHost: Boolean get() = sourceMachine == null
    val compactLabel: String get() = "$displayName · $sourceLabel"
}

enum class SummaryMode(val wireValue: String) {
    CARD("card"),
    CHAT("chat"),
    BRIEF("brief"),
}

enum class ChatSummaryKind {
    ACTION,
    FYI,
}

data class SummaryResult(
    val summary: String,
    val kind: ChatSummaryKind = ChatSummaryKind.ACTION,
    val usedModelId: String = "",
    val error: String? = null,
) {
    val isSuccess: Boolean get() = summary.isNotBlank() && error == null
}

data class SessionBriefResult(
    val goal: String,
    val now: String,
    val next: String,
    val usedModelId: String = "",
    val error: String? = null,
) {
    val isSuccess: Boolean
        get() = error == null && (goal.isNotBlank() || now.isNotBlank() || next.isNotBlank())
}

/**
 * Zero-intrusion remote model scanner & one-shot status summarizer.
 *
 * - Discovers `~/.pi/agent/models.json` across every connected IP host and its online federated
 *   machines using stock `herdr-core` `machine.exec` (read-only, zero remote files written).
 * - Runs summarization directly on the model-owning device via ephemeral `python3 -c` with stdin
 *   payload, so `127.0.0.1` / LAN proxies work over 5G and API keys never leave the host.
 */
object SummaryEngine {

    private val json = Json { ignoreUnknownKeys = true }

    private val LOCAL_PROVIDER_PREFIXES = setOf("llama-cpp", "ollama", "vllm", "local", "lmstudio")

    private val PREFERRED_MODEL_HINTS = listOf(
        "cpa/deepseek-flash",
        "deepseek-flash",
        "cpa/gpt-6.2-sol",
        "gpt-6.2-sol",
        "gpt-6-sol",
    )

    /**
     * Kotlin-side conservative safety floor mirroring Anytime's `summarize.py`:
     * any question, confirmation prompt, or non-negated failure phrasing is ALWAYS `ACTION`.
     */
    private val ACTION_SAFETY_RE = Regex(
        """[?？]|请确认|等待确认|待确认|待审批|请审批|是否需要|要不要|需要你|请选择|(?<!没有)(?<![无零未0])(?:报错|失败|异常|冲突|阻塞)""",
    )

    suspend fun scanHostModels(
        hostId: String,
        hostLabel: String,
        coreName: String,
        client: CoreClient,
        connectedMachines: List<MachineInfo>,
    ): List<RemoteModelOption> {
        if (!client.hello.hasMethod("machine.exec") || client.isClosed) return emptyList()
        val directLabel = coreName.ifBlank { hostLabel }
        val targets: List<Pair<String?, String>> = buildList {
            add(null to directLabel)
            val seen = HashSet<String>()
            for (m in connectedMachines) {
                if (m.isConnected && m.name.isNotBlank() && seen.add(m.name)) {
                    add(m.name to m.name)
                }
            }
        }

        val gate = Semaphore(4)
        return coroutineScope {
            targets.map { (machineName, label) ->
                async {
                    gate.withPermit {
                        val execRes = runCatching {
                            client.execOnMachine(
                                line = """cat "${'$'}HOME/.pi/agent/models.json" 2>/dev/null""",
                                onMachine = machineName,
                                timeoutSec = 6.0,
                            )
                        }.getOrNull() ?: return@withPermit emptyList()
                        if (!execRes.isSuccess || execRes.stdout.isBlank()) return@withPermit emptyList()
                        parseModelsJson(
                            rawJson = execRes.stdout,
                            sourceHostId = hostId,
                            sourceMachine = machineName,
                            sourceLabel = label,
                        )
                    }
                }
            }.awaitAll().flatten()
        }
    }

    fun parseModelsJson(
        rawJson: String,
        sourceHostId: String,
        sourceMachine: String?,
        sourceLabel: String,
    ): List<RemoteModelOption> {
        val root = runCatching { json.parseToJsonElement(rawJson) as? JsonObject }.getOrNull() ?: return emptyList()
        val providers = root["providers"] as? JsonObject ?: return emptyList()
        val out = ArrayList<RemoteModelOption>()
        val dedup = HashSet<String>()
        val machineSegment = sourceMachine ?: "_local"

        for ((provKey, provEl) in providers) {
            val prov = provEl as? JsonObject ?: continue
            val provApi = prov.str("api") ?: "openai-completions"
            val models = prov["models"] as? JsonArray ?: continue
            for (mEl in models) {
                val m = mEl as? JsonObject ?: continue
                val id = m.str("id")?.trim().orEmpty()
                if (id.isEmpty()) continue
                val unique = "$provKey::$id"
                if (!dedup.add(unique)) continue
                val api = m.str("api")?.takeIf { it.isNotBlank() } ?: provApi
                val reasoning = m.bool("reasoning") ?: false
                val (displayName, providerTag) = formatModelLabels(id, provKey)
                out.add(
                    RemoteModelOption(
                        key = "$sourceHostId::$machineSegment::$provKey::$id",
                        modelId = id,
                        providerKey = provKey,
                        displayName = displayName,
                        providerTag = providerTag,
                        api = api,
                        reasoning = reasoning,
                        sourceHostId = sourceHostId,
                        sourceMachine = sourceMachine,
                        sourceLabel = sourceLabel,
                    ),
                )
            }
        }
        return out
    }

    fun formatModelLabels(modelId: String, providerKey: String): Pair<String, String> {
        val slash = modelId.lastIndexOf('/')
        if (slash <= 0 || slash >= modelId.lastIndex) {
            return modelId to providerKey
        }
        val name = modelId.substring(slash + 1)
        val prefix = modelId.substring(0, slash)
        val tag = when {
            prefix.lowercase() in LOCAL_PROVIDER_PREFIXES -> "local"
            prefix.contains('/') -> prefix.substringAfterLast('/')
            else -> prefix
        }
        return name to tag
    }

    fun pickDefaultModel(
        models: List<RemoteModelOption>,
        savedKey: String?,
    ): RemoteModelOption? {
        if (models.isEmpty()) return null
        if (!savedKey.isNullOrBlank()) {
            models.find { it.key == savedKey }?.let { return it }
        }
        val direct = models.filter { it.isDirectHost }
        val pool = if (direct.isNotEmpty()) direct else models
        for (hint in PREFERRED_MODEL_HINTS) {
            pool.find { it.modelId.equals(hint, ignoreCase = true) || it.displayName.equals(hint, ignoreCase = true) }
                ?.let { return it }
        }
        for (hint in PREFERRED_MODEL_HINTS) {
            models.find { it.modelId.equals(hint, ignoreCase = true) || it.displayName.equals(hint, ignoreCase = true) }
                ?.let { return it }
        }
        return pool.first()
    }

    suspend fun summarize(
        client: CoreClient,
        model: RemoteModelOption,
        status: String,
        title: String,
        screen: String,
        mode: SummaryMode,
    ): SummaryResult {
        val trimmedScreen = screen.trim()
        if (trimmedScreen.isEmpty()) {
            return SummaryResult(summary = "", kind = ChatSummaryKind.ACTION, error = "empty screen")
        }
        if (!client.hello.hasMethod("machine.exec") || client.isClosed) {
            return SummaryResult(summary = "", kind = ChatSummaryKind.ACTION, error = "machine.exec unavailable")
        }

        val payload = buildJsonObject {
            put("modelId", model.modelId)
            put("providerKey", model.providerKey)
            put("status", status)
            put("title", title)
            put("screen", trimmedScreen.takeLast(6_000))
            put("mode", mode.wireValue)
        }.toString().toByteArray(StandardCharsets.UTF_8)

        val execRes = runCatching {
            client.execOnMachine(
                argv = listOf("python3", "-c", INLINE_SUMMARIZER_PY),
                input = payload,
                onMachine = model.sourceMachine,
                timeoutSec = 16.0,
            )
        }.getOrElse { err ->
            return SummaryResult(summary = "", kind = ChatSummaryKind.ACTION, error = err.message ?: "exec failed")
        }

        if (execRes.timedOut) {
            return SummaryResult(summary = "", kind = ChatSummaryKind.ACTION, error = "summary timed out")
        }
        return parseSummaryStdout(execRes.stdout, status, mode, execRes.stderr)
    }

    fun parseSummaryStdout(
        stdout: String,
        status: String,
        mode: SummaryMode,
        stderr: String = "",
    ): SummaryResult {
        val jsonLine = stdout.lineSequence()
            .map { it.trim() }
            .filter { it.startsWith("{") && it.endsWith("}") }
            .lastOrNull()
            ?: return SummaryResult(
                summary = "",
                kind = ChatSummaryKind.ACTION,
                error = stderr.trim().ifBlank { "no summary json output" },
            )

        val obj = runCatching { json.parseToJsonElement(jsonLine) as? JsonObject }.getOrNull()
            ?: return SummaryResult(summary = "", kind = ChatSummaryKind.ACTION, error = "invalid summary json")

        val summary = obj.str("summary")?.trim().orEmpty()
        val err = obj.str("error")?.takeIf { it.isNotBlank() }
        val usedModel = obj.str("model").orEmpty()
        if (summary.isEmpty()) {
            return SummaryResult(summary = "", kind = ChatSummaryKind.ACTION, usedModelId = usedModel, error = err ?: "empty summary")
        }

        val kind = if (mode == SummaryMode.CHAT) {
            val rawKind = obj.str("kind")?.trim()?.lowercase()
            val statusNorm = status.trim().lowercase()
            if (statusNorm == "done" && rawKind == "fyi" && !ACTION_SAFETY_RE.containsMatchIn(summary)) {
                ChatSummaryKind.FYI
            } else {
                ChatSummaryKind.ACTION
            }
        } else {
            ChatSummaryKind.ACTION
        }

        return SummaryResult(
            summary = summary,
            kind = kind,
            usedModelId = usedModel,
            error = null,
        )
    }

    suspend fun summarizeBrief(
        client: CoreClient,
        model: RemoteModelOption,
        status: String,
        title: String,
        digestContext: String,
    ): SessionBriefResult {
        val trimmed = digestContext.trim()
        if (trimmed.isEmpty()) {
            return SessionBriefResult(goal = "", now = "", next = "", error = "empty digest context")
        }
        if (!client.hello.hasMethod("machine.exec") || client.isClosed) {
            return SessionBriefResult(goal = "", now = "", next = "", error = "machine.exec unavailable")
        }

        val payload = buildJsonObject {
            put("modelId", model.modelId)
            put("providerKey", model.providerKey)
            put("status", status)
            put("title", title)
            put("screen", trimmed.takeLast(5_500))
            put("mode", SummaryMode.BRIEF.wireValue)
        }.toString().toByteArray(StandardCharsets.UTF_8)

        val execRes = runCatching {
            client.execOnMachine(
                argv = listOf("python3", "-c", INLINE_SUMMARIZER_PY),
                input = payload,
                onMachine = model.sourceMachine,
                timeoutSec = 18.0,
            )
        }.getOrElse { err ->
            return SessionBriefResult(goal = "", now = "", next = "", error = err.message ?: "exec failed")
        }

        if (execRes.timedOut) {
            return SessionBriefResult(goal = "", now = "", next = "", error = "brief timed out")
        }
        return parseBriefStdout(execRes.stdout, execRes.stderr)
    }

    fun parseBriefStdout(
        stdout: String,
        stderr: String = "",
    ): SessionBriefResult {
        val jsonLine = stdout.lineSequence()
            .map { it.trim() }
            .filter { it.startsWith("{") && it.endsWith("}") }
            .lastOrNull()
            ?: return SessionBriefResult(
                goal = "",
                now = "",
                next = "",
                error = stderr.trim().ifBlank { "no brief json output" },
            )

        val obj = runCatching { json.parseToJsonElement(jsonLine) as? JsonObject }.getOrNull()
            ?: return SessionBriefResult(goal = "", now = "", next = "", error = "invalid brief json")

        val goal = obj.str("goal")?.trim().orEmpty()
        val now = obj.str("now")?.trim().orEmpty()
        val next = obj.str("next")?.trim().orEmpty()
        val usedModel = obj.str("model").orEmpty()
        val err = obj.str("error")?.takeIf { it.isNotBlank() }

        if (goal.isEmpty() && now.isEmpty() && next.isEmpty()) {
            return SessionBriefResult(
                goal = "",
                now = "",
                next = "",
                usedModelId = usedModel,
                error = err ?: "empty brief",
            )
        }
        return SessionBriefResult(
            goal = goal,
            now = now,
            next = next,
            usedModelId = usedModel,
            error = null,
        )
    }

    private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.bool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull

    /**
     * Stateless, zero-dependency Python 3 stdlib summarizer executed ephemerally via `python3 -c`
     * on the model-owning host. Reads JSON input from stdin and credentials locally from
     * `~/.pi/agent/models.json` — mirrors Anytime desktop `summarize.py` verbatim.
     */
    internal val INLINE_SUMMARIZER_PY: String = """
import json, os, re, sys, urllib.error, urllib.parse, urllib.request

FALLBACK_IDS = ["cpa/deepseek-flash", "cpa/gpt-6.2-sol", "deepseek-flash", "gpt-6-sol"]
MODELS_PATH = os.path.expanduser("~/.pi/agent/models.json")

PROMPT_CARD = (
    "你是终端状态摘要器。根据最近一段终端屏幕内容，输出一行极简中文状态短语（严格控制在10-17字左右，极度精炼）。"
    "要求：直接陈述正在做什么、最新进展/进度百分比、刚刚完成了什么、或卡在什么确认/报错；"
    "突出关键对象与数字；不要任何前缀、不要引号、不要句号、不要换行、不要寒暄。"
)

PROMPT_CHAT = (
    "你是工作群里的开发 Agent 汇报助手。根据最近一段终端屏幕内容，严格按单行格式输出：[ACTION] 汇报正文 或 [FYI] 汇报正文\n"
    "1. 分类规则（宁可保守，绝不误判）：\n"
    "- 仅当状态为 done，且任务已干净彻底收尾、无任何报错/警告、无待确认选项、无提问、无待审方案、无后续待拍板事项（如纯查询已完整答完、构建/测试/安装/推送全部成功收尾）时，才输出 [FYI]。\n"
    "- 其他一切情况（状态为 blocked、有任何问号/确认/选项/报错/失败/跳过/待审方案/后续建议/输出截断看不清收尾，或只要有一丝不确定），一律保守输出 [ACTION]。\n"
    "2. 汇报正文：1到2句简短自然的中文（20-55字），像同事在群里汇报一样直接说明结果或卡点，保留关键文件名、命令、错误或数字；不要引号、不要换行、不要客套寒暄。"
)

PROMPT_BRIEF = (
    "你是极简开发会话简报器。根据当前窗口最近的对话摘录、产物与状态，输出严格的单行 JSON："
    '{"goal":"...","now":"...","next":"..."}。\n'
    "严格要求（去掉一切废话、客套、表格符号和代码片段）：\n"
    "- goal：10-22字，一句话点明这一段正在推进的核心目标；\n"
    "- now：12-30字，直接说刚完成了什么或正在执行什么，保留关键文件名/数字；\n"
    "- next：10-24字，直接说下一步或当前卡点（无卡点可写如「可验收或继续下达指令」）；\n"
    "- 纯中文极简风格，不要 Markdown、不要引号包裹、不要换行。"
)

ACTION_SAFETY_RE = re.compile(
    r"[?？]|请确认|等待确认|待确认|待审批|请审批|是否需要|要不要|需要你|请选择|(?<!没有)(?<![无零未0])(?:报错|失败|异常|冲突|阻塞)"
)
DIRECT_OPENER = urllib.request.build_opener(urllib.request.ProxyHandler({}))

def is_local_url(url):
    try:
        host = (urllib.parse.urlparse(url).hostname or "").lower()
        return host in ("127.0.0.1", "localhost", "::1")
    except Exception:
        return False

def urlopen_smart(req, url, timeout=12):
    if is_local_url(url):
        return DIRECT_OPENER.open(req, timeout=timeout)
    return urllib.request.urlopen(req, timeout=timeout)

def load_all_configs():
    with open(MODELS_PATH, "r", encoding="utf-8") as f:
        data = json.load(f)
    providers = data.get("providers") or {}
    items = []
    for pkey, prov in providers.items():
        if not isinstance(prov, dict):
            continue
        p_base = (prov.get("baseUrl") or "").rstrip("/")
        p_key = prov.get("apiKey") or ""
        p_api = prov.get("api") or "openai-completions"
        for m in prov.get("models") or []:
            if not isinstance(m, dict) or not m.get("id"):
                continue
            items.append({
                "providerKey": pkey,
                "id": m["id"],
                "api": m.get("api") or p_api,
                "baseUrl": (m.get("baseUrl") or p_base).rstrip("/"),
                "apiKey": p_key,
                "reasoning": bool(m.get("reasoning", False)),
            })
    return items

def select_candidates(items, model_id, provider_key):
    out = []
    seen = set()
    def add_cfg(c):
        k = (c["providerKey"], c["id"])
        if k not in seen:
            seen.add(k)
            out.append(c)
    for c in items:
        if c["id"] == model_id and (not provider_key or c["providerKey"] == provider_key):
            add_cfg(c)
    for c in items:
        if c["id"] == model_id:
            add_cfg(c)
    for fid in FALLBACK_IDS:
        for c in items:
            if c["id"] == fid:
                add_cfg(c)
                break
    return out

def clean_summary(raw, max_len=48):
    if not raw:
        return ""
    lines = [ln.strip() for ln in raw.splitlines() if ln.strip()]
    text = lines[0] if lines else ""
    text = re.sub(r"^[\-\*•>\s\"'「『《]+", "", text)
    text = re.sub(r"[\"'」』》。.!！\s]+$", "", text)
    text = re.sub(r"^(?:摘要|状态|总结|当前|汇报)[:：]\s*", "", text)
    text = re.sub(r"\s+", " ", text).strip()
    if len(text) > max_len:
        text = text[: max_len - 1].rstrip() + "…"
    return text

def parse_chat_output(raw, status, max_len=110):
    if not raw:
        return "", "action"
    status_norm = (status or "").strip().lower()
    cleaned_raw = re.sub(r"^```[a-zA-Z]*\s*|\s*```$", "", raw.strip()).strip()
    if cleaned_raw.startswith("{") and cleaned_raw.endswith("}"):
        try:
            obj = json.loads(cleaned_raw)
            if isinstance(obj, dict) and isinstance(obj.get("summary"), str):
                tag = str(obj.get("kind") or "action").strip().lower()
                text = clean_summary(obj["summary"], max_len)
                kind = "fyi" if (status_norm == "done" and tag == "fyi" and not ACTION_SAFETY_RE.search(text)) else "action"
                return text, kind
        except Exception:
            pass
    lines = [ln.strip() for ln in cleaned_raw.splitlines() if ln.strip()]
    first = lines[0] if lines else ""
    m = re.match(r"^\[(FYI|ACTION)\]\s*(.+)$", first, flags=re.IGNORECASE)
    if m:
        tag = m.group(1).lower()
        body = m.group(2)
    else:
        tag = "action"
        body = first
    text = clean_summary(body, max_len)
    kind = "fyi" if (status_norm == "done" and tag == "fyi" and text and not ACTION_SAFETY_RE.search(text)) else "action"
    return text, kind

def parse_brief_output(raw):
    if not raw:
        return None
    cleaned_raw = re.sub(r"^```[a-zA-Z]*\s*|\s*```$", "", raw.strip()).strip()
    m = re.search(r"\{[\s\S]*\}", cleaned_raw)
    candidate = m.group(0) if m else cleaned_raw
    try:
        obj = json.loads(candidate)
    except Exception:
        return None
    if not isinstance(obj, dict):
        return None
    g = clean_summary(str(obj.get("goal") or ""), 38)
    n = clean_summary(str(obj.get("now") or ""), 54)
    nx = clean_summary(str(obj.get("next") or ""), 44)
    if not (g or n or nx):
        return None
    return {"goal": g, "now": n, "next": nx}

def call_anthropic(cfg, system_prompt, user_prompt):
    url = cfg["baseUrl"]
    if not url.endswith("/v1/messages"):
        url = url + ("/messages" if url.endswith("/v1") else "/v1/messages")
    is_deepseek = "deepseek" in cfg["id"].lower()
    body = {
        "model": cfg["id"],
        "max_tokens": 512 if is_deepseek else 320,
        "system": system_prompt,
        "messages": [{"role": "user", "content": user_prompt}],
    }
    if cfg.get("reasoning"):
        body["thinking"] = {"type": "enabled", "budget_tokens": 128} if is_deepseek else {"type": "disabled"}
    req = urllib.request.Request(
        url,
        data=json.dumps(body).encode("utf-8"),
        headers={
            "content-type": "application/json",
            "x-api-key": cfg["apiKey"],
            "anthropic-version": "2023-06-01",
        },
        method="POST",
    )
    with urlopen_smart(req, url, timeout=12) as resp:
        payload = json.loads(resp.read().decode("utf-8"))
    for block in payload.get("content") or []:
        if block.get("type") == "text" and block.get("text"):
            return block["text"]
    return ""

def call_openai(cfg, system_prompt, user_prompt):
    url = cfg["baseUrl"]
    if not url.endswith("/chat/completions"):
        url = url + ("/chat/completions" if url.endswith("/v1") else "/v1/chat/completions")
    body = {
        "model": cfg["id"],
        "max_tokens": 256,
        "messages": [
            {"role": "system", "content": system_prompt},
            {"role": "user", "content": user_prompt},
        ],
    }
    req = urllib.request.Request(
        url,
        data=json.dumps(body).encode("utf-8"),
        headers={
            "content-type": "application/json",
            "authorization": "Bearer " + cfg["apiKey"],
        },
        method="POST",
    )
    with urlopen_smart(req, url, timeout=12) as resp:
        payload = json.loads(resp.read().decode("utf-8"))
    choices = payload.get("choices") or []
    if choices:
        msg = choices[0].get("message") or {}
        return msg.get("content") or ""
    return ""

def main():
    req = json.loads(sys.stdin.read() or "{}")
    model_id = req.get("modelId") or ""
    provider_key = req.get("providerKey") or ""
    status = req.get("status") or ""
    title = req.get("title") or ""
    screen = req.get("screen") or ""
    mode = req.get("mode") or "card"
    is_chat = mode == "chat"
    is_brief = mode == "brief"
    if not screen.strip():
        out = {"goal": "", "now": "", "next": ""} if is_brief else {"summary": "", "kind": "action"}
        print(json.dumps(out, ensure_ascii=False))
        return
    items = load_all_configs()
    cands = select_candidates(items, model_id, provider_key)
    if not cands:
        out = {"goal": "", "now": "", "next": "", "error": "model not found"} if is_brief else {"summary": "", "kind": "action", "error": "model not found"}
        print(json.dumps(out, ensure_ascii=False))
        sys.exit(1)
    system_prompt = PROMPT_BRIEF if is_brief else (PROMPT_CHAT if is_chat else PROMPT_CARD)
    max_len = 110 if is_chat else 48
    user_prompt = ("会话：" + title + "\n状态：" + status + "\n对话摘录：\n" + screen) if is_brief else ("窗口：" + title + "\n状态：" + status + "\n最近屏幕：\n" + screen)
    last_err = ""
    for cfg in cands:
        try:
            raw = call_anthropic(cfg, system_prompt, user_prompt) if "anthropic" in cfg["api"].lower() else call_openai(cfg, system_prompt, user_prompt)
            if is_brief:
                parsed = parse_brief_output(raw)
                if parsed:
                    parsed["model"] = cfg["id"]
                    print(json.dumps(parsed, ensure_ascii=False))
                    return
            elif is_chat:
                summary, kind = parse_chat_output(raw, status, max_len)
                if summary:
                    print(json.dumps({"summary": summary, "kind": kind, "model": cfg["id"]}, ensure_ascii=False))
                    return
            else:
                summary = clean_summary(raw, max_len)
                if summary:
                    print(json.dumps({"summary": summary, "model": cfg["id"]}, ensure_ascii=False))
                    return
        except urllib.error.HTTPError as e:
            last_err = cfg["id"] + ": HTTP " + str(e.code)
            if e.code in (402, 429, 500, 502, 503, 504):
                continue
            break
        except Exception as e:
            last_err = cfg["id"] + ": " + str(e)
            continue
    out = {"goal": "", "now": "", "next": "", "error": last_err} if is_brief else {"summary": "", "kind": "action", "error": last_err}
    print(json.dumps(out, ensure_ascii=False))
    sys.exit(1)

try:
    main()
except Exception as exc:
    print(json.dumps({"summary": "", "kind": "action", "error": str(exc)}, ensure_ascii=False))
    sys.exit(1)
""".trimIndent()
}
