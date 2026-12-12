package dev.anywhere.app.data.timeline

import android.content.Context
import dev.anywhere.app.R
import dev.anywhere.app.data.UnifiedTerminal
import dev.anywhere.core.protocol.CoreClient
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Base64

sealed interface TimelineDisplayRow {
    val key: String

    data class DayHeader(
        override val key: String,
        val label: String,
    ) : TimelineDisplayRow

    data class IdleBreak(
        override val key: String,
        val gapSec: Int,
        val label: String,
    ) : TimelineDisplayRow

    data class TurnItem(
        val turn: TimelineTurn,
    ) : TimelineDisplayRow {
        override val key: String get() = "turn:${turn.id}"
    }
}

enum class HeartbeatSegmentKind {
    IDLE,
    WORKING,
    BLOCKED,
}

/**
 * Reverse-chronological (newest-at-top) Heartbeat Timeline rows matching Anytime's 1v1 panel:
 * - Top `NowAnchor` with live status dot, session span, and turn count
 * - Proportional semantic rail (`Segment`) OR wavy break (`WavyBreak`) when gap >= 5m
 * - Inline `DayDivider` ("今天" / "昨天" / "MM-dd")
 * - 3-column `TurnNode` (mono HH:mm | rail + hollow/solid/coral dot | content + expandable tools)
 */
sealed interface HeartbeatRow {
    val key: String

    data class NowAnchor(
        override val key: String = "hb:now",
        val nowMs: Long,
        val spanSec: Int,
        val turnsCount: Int,
    ) : HeartbeatRow

    data class Segment(
        override val key: String,
        val gapSec: Int,
        val kind: HeartbeatSegmentKind,
        val heightDp: Int,
    ) : HeartbeatRow

    data class WavyBreak(
        override val key: String,
        val gapSec: Int,
        val label: String,
    ) : HeartbeatRow

    data class DayDivider(
        override val key: String,
        val label: String,
    ) : HeartbeatRow

    data class TurnNode(
        val turn: TimelineTurn,
        val isLast: Boolean,
    ) : HeartbeatRow {
        override val key: String get() = "hb:turn:${turn.id}"
    }
}

/**
 * Zero-intrusion multi-agent transcript extractor & timeline builder.
 *
 * Streams `res/raw/anywhere_transcript.py` ephemerally via `stdin` over `hc machine.exec`
 * (zero remote files written, zero remote config modified).
 */
class TimelineEngine(
    private val context: Context,
) {
    private val scriptBytes: ByteArray by lazy {
        context.resources.openRawResource(R.raw.anywhere_transcript).use { it.readBytes() }
    }

    suspend fun extractTimeline(
        client: CoreClient,
        term: UnifiedTerminal,
        pinnedPath: String?,
        previous: TerminalTimelineUi?,
        maxTurns: Int = 24,
    ): TerminalTimelineUi {
        if (!client.hello.hasMethod("machine.exec") || client.isClosed) {
            return (previous ?: TerminalTimelineUi(globalKey = term.globalKey)).copy(
                binding = if (previous != null && previous.turns.isNotEmpty()) previous.binding else "error",
                isLoading = false,
                errorText = "设备暂不支持远程脉络读取",
            )
        }

        val rec = term.record
        val fg = rec.foreground
        val prevId = previous?.fileIdentity

        val fpJson = buildJsonObject {
            put("app", rec.status?.app.orEmpty())
            put("program", rec.programName)
            put("fgName", fg?.name.orEmpty())
            put("pid", fg?.pid ?: rec.pid ?: 0)
            put("rootPid", rec.pid ?: 0)
            put("cwd", rec.effectiveCwd)
            put("title", rec.displayTitle)
            put("tabName", term.tabName)
            put("status", term.attention.name.lowercase())
            put("statusMsg", rec.status?.msg.orEmpty())
            put("blockKind", rec.status?.kind.orEmpty())
            put("statusMs", rec.statusMs ?: 0L)
            put("createdMs", rec.createdMs)
            if (!pinnedPath.isNullOrBlank()) {
                put("pinnedPath", pinnedPath)
            }
            if (prevId != null && prevId.path.isNotBlank()) {
                put("prevPath", prevId.path)
                put("prevDev", prevId.dev)
                put("prevIno", prevId.ino)
                put("prevSize", prevId.size)
                put("prevMtimeNs", prevId.mtimeNs)
            }
            put(
                "argv",
                buildJsonArray {
                    val argvList = if (!fg?.argv.isNullOrEmpty()) fg!!.argv else rec.argv
                    argvList.take(16).forEach { add(JsonPrimitive(it)) }
                },
            )
            put(
                "labels",
                buildJsonObject {
                    rec.labels.entries.take(24).forEach { (k, v) -> put(k, v) }
                },
            )
        }.toString()

        val fpB64 = Base64.getEncoder().encodeToString(fpJson.toByteArray(StandardCharsets.UTF_8))
        val safeMaxTurns = maxTurns.coerceIn(4, 48)
        val cmd = "ANYWHERE_FP_B64='$fpB64' ANYWHERE_MAX_TURNS='$safeMaxTurns' exec python3 -B -u -"

        val execRes = runCatching {
            client.execOnMachine(
                argv = listOf("/bin/sh", "-c", cmd),
                input = scriptBytes,
                onMachine = rec.machinePrefix,
                timeoutSec = 10.0,
            )
        }.getOrElse { err ->
            return (previous ?: TerminalTimelineUi(globalKey = term.globalKey)).copy(
                binding = if (previous != null && previous.turns.isNotEmpty()) previous.binding else "error",
                isLoading = false,
                errorText = err.message ?: "读取会话脉络失败",
            )
        }

        if (execRes.timedOut) {
            return (previous ?: TerminalTimelineUi(globalKey = term.globalKey)).copy(
                binding = if (previous != null && previous.turns.isNotEmpty()) previous.binding else "error",
                isLoading = false,
                errorText = "读取超时，请稍后重试",
            )
        }

        var parsed = parseTranscriptStdout(
            globalKey = term.globalKey,
            stdout = execRes.stdout,
            stderr = execRes.stderr,
            previous = previous,
            pinnedPath = pinnedPath,
        )

        // Plain shell fallback: read a tiny 30-line live tail ONLY for plain shells (never forge agent turns)
        if (parsed.binding == "unsupported" && parsed.screenTail.isBlank()) {
            val rawScreen = runCatching { client.readTerminal(rec.address, lines = 30).text }.getOrNull()
            val tail = extractPlainScreenTail(rawScreen, rec.status?.msg.orEmpty())
            if (tail.isNotBlank()) {
                parsed = parsed.copy(screenTail = tail)
            }
        }
        return parsed
    }

    companion object {
        private val json = Json { ignoreUnknownKeys = true }
        private val DAY_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("MM/dd")

        fun parseTranscriptStdout(
            globalKey: String,
            stdout: String,
            stderr: String = "",
            previous: TerminalTimelineUi? = null,
            pinnedPath: String? = null,
        ): TerminalTimelineUi {
            val base = previous ?: TerminalTimelineUi(globalKey = globalKey)
            val jsonLine = stdout.lineSequence()
                .map { it.trim() }
                .filter { it.startsWith("{") && it.endsWith("}") }
                .lastOrNull()
                ?: return base.copy(
                    binding = if (base.turns.isNotEmpty()) base.binding else "error",
                    isLoading = false,
                    errorText = stderr.trim().ifBlank { "未返回会话脉络数据" }.take(180),
                )

            val root = runCatching { json.parseToJsonElement(jsonLine) as? JsonObject }.getOrNull()
                ?: return base.copy(
                    binding = if (base.turns.isNotEmpty()) base.binding else "error",
                    isLoading = false,
                    errorText = "脉络数据解析失败",
                )

            if (root.bool("ok") == false) {
                val errMsg = root.str("error").orEmpty().ifBlank { "提取会话失败" }
                return base.copy(
                    binding = if (base.turns.isNotEmpty()) base.binding else "error",
                    isLoading = false,
                    errorText = errMsg.take(180),
                )
            }

            val source = root.str("source").orEmpty().ifBlank { base.source }
            val reason = root.str("bindingReason").orEmpty()
            val normalizedBinding = normalizeBinding(root.str("binding").orEmpty(), reason)
            val sessionId = root.str("sessionId").orEmpty()
            val fileIdObj = root["fileIdentity"] as? JsonObject
            val fileIdentity = fileIdObj?.let {
                TimelineFileIdentity(
                    path = it.str("path").orEmpty(),
                    dev = it.lng("dev") ?: 0L,
                    ino = it.lng("ino") ?: 0L,
                    size = it.lng("size") ?: 0L,
                    mtimeNs = it.lng("mtimeNs") ?: 0L,
                )
            } ?: base.fileIdentity

            val candidates = parseCandidates(root["candidates"] as? JsonArray)

            if (root.bool("unchanged") == true && previous != null) {
                return previous.copy(
                    source = source,
                    binding = normalizedBinding,
                    bindingReason = reason,
                    sessionId = sessionId.ifBlank { previous.sessionId },
                    pinnedPath = pinnedPath,
                    fileIdentity = fileIdentity,
                    candidates = if (candidates.isNotEmpty()) candidates else previous.candidates,
                    isLoading = false,
                    errorText = null,
                )
            }

            val sessionTitle = root.str("sessionTitle").orEmpty()
            val model = root.str("model").orEmpty()
            val startedAtMs = root.lng("startedAt") ?: 0L
            val updatedAtMs = root.lng("updatedAt") ?: System.currentTimeMillis()
            val activeToolObj = root["activeTool"] as? JsonObject
            val activeToolSummary = activeToolObj?.let { at ->
                val name = at.str("name").orEmpty().trim()
                val sum = at.str("summary").orEmpty().trim()
                when {
                    name.isNotBlank() && sum.isNotBlank() -> "$name · $sum"
                    name.isNotBlank() -> name
                    else -> null
                }
            }

            val briefObj = root["brief"] as? JsonObject
            val parsedBrief = briefObj?.let { b ->
                val g = b.str("goal").orEmpty().trim()
                val n = b.str("now").orEmpty().trim()
                val nx = b.str("next").orEmpty().trim()
                if (g.isNotBlank() || n.isNotBlank() || nx.isNotBlank()) {
                    TimelineBrief(
                        goal = g,
                        now = n,
                        next = nx,
                        urgent = b.bool("urgent") ?: false,
                        isAiDigest = false,
                        modelLabel = "",
                        episodeStartTsMs = b.lng("episodeStartTs") ?: 0L,
                        episodeStartKnown = b.bool("episodeStartKnown") ?: true,
                        focusSliced = b.bool("focusSliced") ?: false,
                    )
                } else {
                    null
                }
            }

            val turns = parseTurns(root["turns"] as? JsonArray)
            val artifacts = parseArtifacts(root["artifacts"] as? JsonArray)

            // Preserve an existing AI brief if the file identity & turn count are identical
            val keepExistingAiBrief = previous?.brief?.isAiDigest == true &&
                previous.sessionId == sessionId &&
                previous.turns.size == turns.size &&
                previous.fileIdentity == fileIdentity
            val finalBrief = if (keepExistingAiBrief) {
                previous?.brief?.copy(
                    urgent = parsedBrief?.urgent ?: previous.brief.urgent,
                    episodeStartKnown = parsedBrief?.episodeStartKnown ?: previous.brief.episodeStartKnown,
                    focusSliced = parsedBrief?.focusSliced ?: previous.brief.focusSliced,
                )
            } else {
                parsedBrief
            }

            return TerminalTimelineUi(
                globalKey = globalKey,
                source = source,
                binding = normalizedBinding,
                bindingReason = reason,
                sessionId = sessionId,
                sessionTitle = sessionTitle,
                model = model,
                pinnedPath = pinnedPath,
                isLoading = false,
                isAiRefreshing = previous?.isAiRefreshing ?: false,
                activeToolSummary = activeToolSummary,
                screenTail = previous?.screenTail.orEmpty().takeIf { normalizedBinding == "unsupported" }.orEmpty(),
                startedAtMs = startedAtMs,
                brief = finalBrief,
                turns = turns,
                artifacts = artifacts,
                candidates = candidates,
                fileIdentity = fileIdentity,
                updatedAtMs = updatedAtMs,
                errorText = null,
            )
        }

        private fun normalizeBinding(raw: String, reason: String): String {
            if (reason == "local_pin") return "pinned"
            return when (raw.trim().lowercase()) {
                "verified", "exact" -> "exact"
                "pinned" -> "pinned"
                "tentative", "inferred" -> "inferred"
                "unbound" -> "unbound"
                "unsupported" -> "unsupported"
                "error" -> "error"
                else -> "unbound"
            }
        }

        private fun parseTurns(arr: JsonArray?): List<TimelineTurn> {
            if (arr == null) return emptyList()
            val out = ArrayList<TimelineTurn>(arr.size)
            for ((idx, el) in arr.withIndex()) {
                val obj = el as? JsonObject ?: continue
                val text = obj.str("text").orEmpty().trim()
                if (text.isEmpty()) continue
                val id = obj.str("id").orEmpty().ifBlank { "t-$idx-${obj.lng("ts") ?: 0L}" }
                val role = obj.str("role").orEmpty().ifBlank { "agent" }
                val kind = obj.str("kind").orEmpty()
                val fullText = obj.str("fullText").orEmpty().ifBlank { text }
                val tsMs = obj.lng("ts") ?: 0L
                val endTsMs = obj.lng("endTs") ?: tsMs
                val durationSec = obj.integer("durationSec") ?: 0
                val toolsCount = obj.integer("toolsCount") ?: 0
                val errorsCount = obj.integer("errorsCount") ?: 0
                val tools = parseToolGroups(obj["tools"] as? JsonArray)
                out.add(
                    TimelineTurn(
                        id = id,
                        role = role,
                        kind = if (kind == "asked" || kind == "error") kind else "",
                        text = text,
                        fullText = fullText,
                        tsMs = tsMs,
                        endTsMs = endTsMs,
                        durationSec = durationSec,
                        toolsCount = toolsCount,
                        errorsCount = errorsCount,
                        tools = tools,
                    ),
                )
            }
            return out
        }

        private fun parseToolGroups(arr: JsonArray?): List<TimelineToolGroup> {
            if (arr == null) return emptyList()
            val out = ArrayList<TimelineToolGroup>(arr.size)
            for (el in arr) {
                val obj = el as? JsonObject ?: continue
                val kind = obj.str("kind").orEmpty()
                val category = obj.str("category").orEmpty().ifBlank {
                    when (kind) {
                        "read_group", "read" -> "read"
                        "edit" -> "edit"
                        "exec" -> "exec"
                        else -> "other"
                    }
                }
                val name = obj.str("name").orEmpty().ifBlank { "tool" }
                val summary = obj.str("summary").orEmpty()
                val errText = obj.str("errorText").orEmpty()
                val count = (obj.integer("count") ?: 1).coerceAtLeast(1)
                val hasError = obj.str("status") == "error" || errText.isNotBlank()
                val parsedItems = (obj["items"] as? JsonArray)
                    ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf { s -> s.isNotBlank() } }
                    .orEmpty()
                val items = if (parsedItems.isNotEmpty()) {
                    parsedItems
                } else {
                    listOfNotNull(summary.takeIf { it.isNotBlank() }, errText.takeIf { it.isNotBlank() })
                }
                val label = when {
                    category == "read" && count > 1 -> "读取检索 ×$count"
                    summary.isNotBlank() -> "$name · $summary"
                    else -> name
                }
                out.add(
                    TimelineToolGroup(
                        category = category,
                        label = label,
                        count = count,
                        hasError = hasError,
                        items = items,
                    ),
                )
            }
            return out
        }

        private fun parseArtifacts(arr: JsonArray?): List<TimelineArtifact> {
            if (arr == null) return emptyList()
            val out = ArrayList<TimelineArtifact>(arr.size)
            for (el in arr) {
                val obj = el as? JsonObject ?: continue
                val kind = obj.str("kind").orEmpty()
                if (kind.isBlank()) continue
                val value = obj.str("value").orEmpty()
                if (value.isBlank()) continue
                val label = obj.str("label").orEmpty().ifBlank { value }
                val detail = obj.str("detail").orEmpty()
                out.add(TimelineArtifact(kind = kind, label = label, value = value, detail = detail))
            }
            return out
        }

        private fun parseCandidates(arr: JsonArray?): List<TimelineSessionCandidate> {
            if (arr == null) return emptyList()
            val out = ArrayList<TimelineSessionCandidate>(arr.size)
            for (el in arr) {
                val obj = el as? JsonObject ?: continue
                val path = obj.str("path").orEmpty()
                if (path.isBlank()) continue
                val id = obj.str("sessionId").orEmpty().ifBlank { path.substringAfterLast('/') }
                val title = obj.str("label").orEmpty().ifBlank { id.take(12) }
                val updatedAtMs = obj.lng("updatedAt") ?: 0L
                out.add(TimelineSessionCandidate(id = id, path = path, title = title, updatedAtMs = updatedAtMs))
            }
            return out
        }

        /**
         * Builds a compact, bounded digest string for `SummaryEngine.summarizeBrief(...)`.
         */
        fun buildBriefDigestContext(ui: TerminalTimelineUi): String {
            val sb = StringBuilder(2048)
            if (!ui.activeToolSummary.isNullOrBlank()) {
                sb.append("当前执行中：").append(ui.activeToolSummary).append('\n')
            }
            if (ui.artifacts.isNotEmpty()) {
                val artLine = ui.artifacts.take(6).joinToString("、") {
                    when (it.kind) {
                        "commit" -> "commit:${it.label}"
                        "url" -> it.label
                        else -> it.detail.ifBlank { it.label }
                    }
                }
                sb.append("近期产物：").append(artLine).append('\n')
            }
            val recentTurns = ui.turns.takeLast(10)
            for (t in recentTurns) {
                val who = if (t.role == "user") "用户" else "Agent"
                val body = (t.fullText.ifBlank { t.text }).replace(Regex("\\s+"), " ").trim().take(240)
                sb.append(who).append("：").append(body)
                if (t.toolsCount > 0) {
                    sb.append(" [工具×").append(t.toolsCount)
                    if (t.errorsCount > 0) sb.append(", 错×").append(t.errorsCount)
                    sb.append(']')
                }
                sb.append('\n')
                if (sb.length >= 3_600) break
            }
            return sb.toString().trim()
        }

        /**
         * Builds a compressed heartbeat timeline:
         * - Inserts DayHeader ("今天" / "昨天" / "MM/dd") on calendar day change
         * - Inserts IdleBreak with wavy break cue whenever consecutive turns gap >= [idleThresholdSec] (default 5 min)
         */
        fun buildCompressedTimelineRows(
            turns: List<TimelineTurn>,
            idleThresholdSec: Int = 300,
            nowMs: Long = System.currentTimeMillis(),
            zoneId: ZoneId = ZoneId.systemDefault(),
        ): List<TimelineDisplayRow> {
            if (turns.isEmpty()) return emptyList()
            val today = Instant.ofEpochMilli(nowMs).atZone(zoneId).toLocalDate()
            val yesterday = today.minusDays(1)
            val rows = ArrayList<TimelineDisplayRow>(turns.size + 6)
            var lastDate: LocalDate? = null
            var prevEndMs = 0L

            for ((idx, turn) in turns.withIndex()) {
                val ts = turn.tsMs
                if (ts > 0L) {
                    val date = Instant.ofEpochMilli(ts).atZone(zoneId).toLocalDate()
                    if (date != lastDate) {
                        val dayLabel = when (date) {
                            today -> "今天"
                            yesterday -> "昨天"
                            else -> date.format(DAY_FMT)
                        }
                        rows.add(TimelineDisplayRow.DayHeader(key = "day:$date", label = dayLabel))
                        lastDate = date
                    } else if (prevEndMs > 0L) {
                        val gapSec = ((ts - prevEndMs) / 1000L).toInt()
                        if (gapSec >= idleThresholdSec) {
                            rows.add(
                                TimelineDisplayRow.IdleBreak(
                                    key = "gap:$idx:$gapSec",
                                    gapSec = gapSec,
                                    label = formatIdleDuration(gapSec),
                                ),
                            )
                        }
                    }
                    prevEndMs = maxOf(turn.endTsMs, ts)
                }
                rows.add(TimelineDisplayRow.TurnItem(turn))
            }
            return rows
        }

        fun formatIdleDuration(gapSec: Int): String {
            val s = gapSec.coerceAtLeast(0)
            return when {
                s < 60 -> "${s}s"
                s < 3600 -> "${s / 60}m"
                s < 86400 -> {
                    val h = s / 3600
                    val m = (s % 3600) / 60
                    if (m > 0) "${h}h${m}m" else "${h}h"
                }
                else -> {
                    val d = s / 86400
                    val h = (s % 86400) / 3600
                    if (h > 0) "${d}d${h}h" else "${d}d"
                }
            }
        }

        /**
         * Builds the reverse-chronological (newest-at-top) Heartbeat Timeline rows:
         * `NowAnchor` -> proportional semantic `Segment` / `WavyBreak` (>= 5m) -> `DayDivider` -> `TurnNode`.
         */
        fun buildReverseHeartbeatRows(
            turns: List<TimelineTurn>,
            targetStatus: String,
            startedAtMs: Long = 0L,
            idleThresholdSec: Int = 300,
            nowMs: Long = System.currentTimeMillis(),
            zoneId: ZoneId = ZoneId.systemDefault(),
        ): List<HeartbeatRow> {
            val rows = ArrayList<HeartbeatRow>(turns.size * 2 + 4)
            val spanSec = if (startedAtMs > 0L && nowMs >= startedAtMs) ((nowMs - startedAtMs) / 1000L).toInt() else 0
            rows.add(HeartbeatRow.NowAnchor(nowMs = nowMs, spanSec = spanSec, turnsCount = turns.size))
            if (turns.isEmpty()) return rows

            val today = Instant.ofEpochMilli(nowMs).atZone(zoneId).toLocalDate()
            val yesterday = today.minusDays(1)
            val desc = turns.asReversed()
            var prevTs = nowMs
            var lastDayLabel = ""

            for ((idx, turn) in desc.withIndex()) {
                val anchorTs = if (turn.endTsMs > 0L) turn.endTsMs else if (turn.tsMs > 0L) turn.tsMs else prevTs
                val gapSec = if (prevTs > 0L && anchorTs > 0L) ((prevTs - anchorTs) / 1000L).toInt().coerceAtLeast(0) else 0

                val segKind = if (idx == 0) {
                    when {
                        targetStatus == "blocked" || targetStatus == "error" || turn.kind == "asked" -> HeartbeatSegmentKind.BLOCKED
                        targetStatus == "working" -> HeartbeatSegmentKind.WORKING
                        else -> HeartbeatSegmentKind.IDLE
                    }
                } else {
                    val newer = desc[idx - 1]
                    when {
                        turn.kind == "asked" || newer.errorsCount > 0 -> HeartbeatSegmentKind.BLOCKED
                        newer.role == "agent" && (newer.durationSec >= 5 || newer.toolsCount > 0) -> HeartbeatSegmentKind.WORKING
                        else -> HeartbeatSegmentKind.IDLE
                    }
                }

                if (gapSec >= idleThresholdSec) {
                    rows.add(
                        HeartbeatRow.WavyBreak(
                            key = "hb:wave:$idx:$gapSec",
                            gapSec = gapSec,
                            label = formatIdleDuration(gapSec),
                        ),
                    )
                } else {
                    val barH = (10f + (gapSec / 180f) * 14f).toInt().coerceIn(10, 24)
                    rows.add(
                        HeartbeatRow.Segment(
                            key = "hb:seg:$idx:$gapSec",
                            gapSec = gapSec,
                            kind = segKind,
                            heightDp = barH,
                        ),
                    )
                }

                val tsForDay = if (turn.tsMs > 0L) turn.tsMs else anchorTs
                if (tsForDay > 0L) {
                    val date = Instant.ofEpochMilli(tsForDay).atZone(zoneId).toLocalDate()
                    val dayLabel = when (date) {
                        today -> "今天"
                        yesterday -> "昨天"
                        else -> date.format(DAY_FMT)
                    }
                    if (dayLabel != lastDayLabel) {
                        lastDayLabel = dayLabel
                        rows.add(HeartbeatRow.DayDivider(key = "hb:day:$date", label = dayLabel))
                    }
                }

                rows.add(HeartbeatRow.TurnNode(turn = turn, isLast = idx == desc.lastIndex))
                prevTs = if (turn.tsMs > 0L) turn.tsMs else anchorTs
            }
            return rows
        }

        fun extractPlainScreenTail(rawScreen: String?, fallback: String = ""): String {
            if (!rawScreen.isNullOrBlank()) {
                val cleaned = rawScreen
                    .replace(Regex("\u001B\\][^\u0007\u001B]*(?:\u0007|\u001B\\\\)"), "")
                    .replace(Regex("\u001B\\[[0-?]*[ -/]*[@-~]"), "")
                    .replace("\r", "")
                    .lineSequence()
                    .map { it.trim() }
                    .filter { it.length >= 2 && !it.startsWith("[hc] incomplete:") && !Regex("^[─━═\\-_=·•\\s]{4,}$").matches(it) }
                    .lastOrNull()
                if (!cleaned.isNullOrBlank()) {
                    return if (cleaned.length > 130) "${cleaned.take(129)}…" else cleaned
                }
            }
            val fb = fallback.trim()
            return if (fb.length > 130) "${fb.take(129)}…" else fb
        }

        fun formatBindingLabel(binding: String, reason: String = ""): String = when (binding) {
            "exact" -> when (reason) {
                "agy_presence_lock", "agy_conv_db_fd" -> "进程锁精确绑定"
                "claude_pid_registry" -> "PID 精确绑定"
                "pi_fork_parent" -> "分支精确绑定"
                else -> "精确绑定"
            }
            "pinned" -> "已手动固定"
            "inferred" -> "工作区自动匹配"
            "unbound" -> "待选择会话"
            "unsupported" -> "普通终端"
            "loading" -> "正在读取…"
            else -> "读取异常"
        }

        private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
        private fun JsonObject.bool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull
        private fun JsonObject.integer(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull
        private fun JsonObject.lng(key: String): Long? = (this[key] as? JsonPrimitive)?.longOrNull
    }
}
