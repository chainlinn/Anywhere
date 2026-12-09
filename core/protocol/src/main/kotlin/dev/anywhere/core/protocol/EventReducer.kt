package dev.anywhere.core.protocol

import dev.anywhere.core.protocol.WireParsers.bool
import dev.anywhere.core.protocol.WireParsers.int
import dev.anywhere.core.protocol.WireParsers.long
import dev.anywhere.core.protocol.WireParsers.parseForeground
import dev.anywhere.core.protocol.WireParsers.parseLabels
import dev.anywhere.core.protocol.WireParsers.parseRecordsMap
import dev.anywhere.core.protocol.WireParsers.parseStatus
import dev.anywhere.core.protocol.WireParsers.parseTerminal
import dev.anywhere.core.protocol.WireParsers.str
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

data class ReducerStep(
    val terminalsChanged: Boolean = false,
    val resynced: Boolean = false,
    val machinesDirty: Boolean = false,
    val dirtyDocMachines: Set<String?> = emptySet(),
    val statusTransitions: List<StatusTransition> = emptyList(),
    val heartbeatSeq: Long? = null,
)

data class StatusTransition(
    val address: String,
    val previous: TerminalRecord?,
    val current: TerminalRecord,
)

/**
 * Reassembles `\n`-delimited JSON-RPC notification lines split arbitrarily across
 * 16 KiB `DATA` frames and reduces them into a deterministic ordered terminal map.
 */
class EventReducer(
    initialSeq: Long = 0L,
    initialTerminals: List<TerminalRecord> = emptyList(),
    private val clockMs: () -> Long = System::currentTimeMillis,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val pendingLine = ByteArrayOutputStream(4096)
    private val terminalsByAddress = LinkedHashMap<String, TerminalRecord>(initialTerminals.size * 2 + 8)

    var lastSeq: Long = initialSeq
        private set

    init {
        for (t in initialTerminals) {
            if (t.address.isNotBlank()) terminalsByAddress[t.address] = t
        }
    }

    fun snapshot(): List<TerminalRecord> = terminalsByAddress.values.toList()

    fun get(address: String): TerminalRecord? = terminalsByAddress[address]

    /** Feed an arbitrary slice of bytes from the event stream channel. */
    fun pushBytes(bytes: ByteArray): ReducerStep {
        var terminalsChanged = false
        var resynced = false
        var machinesDirty = false
        val dirtyDocs = mutableSetOf<String?>()
        val transitions = mutableListOf<StatusTransition>()
        var heartbeatSeq: Long? = null

        var start = 0
        for (i in bytes.indices) {
            if (bytes[i] == '\n'.code.toByte()) {
                val lineBytes = if (pendingLine.size() == 0) {
                    bytes.copyOfRange(start, i)
                } else {
                    pendingLine.write(bytes, start, i - start)
                    val all = pendingLine.toByteArray()
                    pendingLine.reset()
                    all
                }
                start = i + 1
                if (lineBytes.isNotEmpty()) {
                    val lineStr = String(lineBytes, StandardCharsets.UTF_8).trim()
                    if (lineStr.isNotEmpty()) {
                        val step = applyLine(lineStr)
                        terminalsChanged = terminalsChanged || step.terminalsChanged
                        resynced = resynced || step.resynced
                        machinesDirty = machinesDirty || step.machinesDirty
                        dirtyDocs.addAll(step.dirtyDocMachines)
                        transitions.addAll(step.statusTransitions)
                        if (step.heartbeatSeq != null) heartbeatSeq = step.heartbeatSeq
                    }
                }
            }
        }
        if (start < bytes.size) {
            pendingLine.write(bytes, start, bytes.size - start)
        }

        return ReducerStep(
            terminalsChanged = terminalsChanged,
            resynced = resynced,
            machinesDirty = machinesDirty,
            dirtyDocMachines = dirtyDocs,
            statusTransitions = transitions,
            heartbeatSeq = heartbeatSeq,
        )
    }

    internal fun applyLine(line: String): ReducerStep {
        val root = runCatching { json.parseToJsonElement(line) as? JsonObject }.getOrNull() ?: return ReducerStep()
        val method = root.str("method") ?: return ReducerStep()
        val params = root["params"] as? JsonObject ?: return ReducerStep()

        return when (method) {
            "heartbeat" -> {
                val seq = params.long("seq")
                ReducerStep(heartbeatSeq = seq)
            }
            "missed" -> {
                val seq = params.long("seq") ?: lastSeq
                lastSeq = seq
                val arr = params["terminals"] as? JsonArray
                terminalsByAddress.clear()
                arr?.forEach { el ->
                    val obj = el as? JsonObject ?: return@forEach
                    val rec = parseTerminal(obj)
                    if (rec.address.isNotBlank()) terminalsByAddress[rec.address] = rec
                }
                ReducerStep(
                    terminalsChanged = true,
                    resynced = true,
                    machinesDirty = true,
                    dirtyDocMachines = setOf(null),
                )
            }
            "event" -> {
                val seq = params.long("seq")
                if (seq != null && seq <= lastSeq) return ReducerStep()
                if (seq != null) lastSeq = seq
                applyEvent(params)
            }
            else -> ReducerStep()
        }
    }

    private fun applyEvent(params: JsonObject): ReducerStep {
        val type = params.str("type") ?: return ReducerStep()
        val data = params["data"] as? JsonObject

        if (type == "doc") {
            val machine = params.str("machine")
            return ReducerStep(dirtyDocMachines = setOf(machine))
        }

        val addr = params.str("terminal") ?: return ReducerStep()
        val prev = terminalsByAddress[addr]

        return when (type) {
            "created", "restarted" -> {
                if (data == null) return ReducerStep()
                val rec = parseTerminal(data)
                val key = rec.address.ifBlank { addr }
                val merged = if (prev != null && prev.status?.state == rec.status?.state && prev.localStatusChangedMs > 0L) {
                    rec.copy(address = key, localStatusChangedMs = prev.localStatusChangedMs)
                } else {
                    rec.copy(address = key, localStatusChangedMs = rec.statusMs ?: clockMs())
                }
                terminalsByAddress[key] = merged
                val transitions = if (prev == null || prev.status?.state != merged.status?.state) {
                    listOf(StatusTransition(key, prev, merged))
                } else {
                    emptyList()
                }
                ReducerStep(
                    terminalsChanged = true,
                    machinesDirty = merged.machinePrefix != null && prev == null,
                    statusTransitions = transitions,
                )
            }
            "removed" -> {
                val removed = terminalsByAddress.remove(addr) != null
                ReducerStep(
                    terminalsChanged = removed,
                    machinesDirty = removed && addr.contains('/'),
                )
            }
            "lost" -> {
                val cur = prev ?: return ReducerStep()
                val updated = cur.copy(
                    state = "live",
                    pid = null,
                    reason = data?.str("reason") ?: cur.reason,
                    exitCode = data?.int("exit_code"),
                    signal = data?.int("signal"),
                    finishedMs = null,
                    foreground = null,
                )
                terminalsByAddress[addr] = updated
                ReducerStep(terminalsChanged = true)
            }
            "finished" -> {
                val cur = prev ?: return ReducerStep()
                val updated = cur.copy(
                    state = "finished",
                    reason = data?.str("reason") ?: cur.reason,
                    exitCode = data?.int("exit_code") ?: cur.exitCode,
                    signal = data?.int("signal") ?: cur.signal,
                    finishedMs = data?.long("finished_ms") ?: clockMs(),
                    foreground = null,
                )
                terminalsByAddress[addr] = updated
                ReducerStep(terminalsChanged = true)
            }
            "keep" -> {
                val cur = prev ?: return ReducerStep()
                val updated = cur.copy(keep = data?.bool("keep") ?: cur.keep)
                terminalsByAddress[addr] = updated
                ReducerStep(terminalsChanged = true)
            }
            "status" -> {
                val cur = prev ?: return ReducerStep()
                val newStatus = parseStatus(data?.get("status"))
                val changed = cur.status?.state != newStatus?.state
                val now = clockMs()
                val statusMs = data?.long("status_ms")?.takeIf { it > 0L }
                val updated = cur.copy(
                    status = newStatus,
                    records = if (data?.containsKey("records") == true) parseRecordsMap(data["records"]) else cur.records,
                    reported = data?.bool("reported") ?: cur.reported,
                    statusMs = statusMs ?: cur.statusMs,
                    localStatusChangedMs = statusMs ?: if (changed) now else cur.localStatusChangedMs,
                )
                terminalsByAddress[addr] = updated
                ReducerStep(
                    terminalsChanged = true,
                    statusTransitions = if (changed) listOf(StatusTransition(addr, cur, updated)) else emptyList(),
                )
            }
            "turn" -> {
                val cur = prev ?: return ReducerStep()
                val updated = cur.copy(
                    turn = data?.long("turn") ?: cur.turn,
                    localStatusChangedMs = clockMs(),
                )
                terminalsByAddress[addr] = updated
                ReducerStep(
                    terminalsChanged = true,
                    statusTransitions = listOf(StatusTransition(addr, cur, updated)),
                )
            }
            "title" -> {
                val cur = prev ?: return ReducerStep()
                val updated = cur.copy(title = data?.str("title") ?: cur.title)
                terminalsByAddress[addr] = updated
                ReducerStep(terminalsChanged = true)
            }
            "labels" -> {
                val recObj = data?.get("record") as? JsonObject
                if (recObj != null) {
                    val rec = parseTerminal(recObj)
                    val merged = if (prev != null && prev.status?.state == rec.status?.state) {
                        rec.copy(localStatusChangedMs = prev.localStatusChangedMs)
                    } else {
                        rec
                    }
                    terminalsByAddress[addr] = merged
                    return ReducerStep(terminalsChanged = true)
                }
                val cur = prev ?: return ReducerStep()
                val updated = cur.copy(labels = parseLabels(data?.get("labels")))
                terminalsByAddress[addr] = updated
                ReducerStep(terminalsChanged = true)
            }
            "size" -> {
                val cur = prev ?: return ReducerStep()
                val updated = cur.copy(
                    cols = data?.int("cols") ?: cur.cols,
                    rows = data?.int("rows") ?: cur.rows,
                )
                terminalsByAddress[addr] = updated
                ReducerStep(terminalsChanged = true)
            }
            "foreground" -> {
                val cur = prev ?: return ReducerStep()
                val updated = cur.copy(foreground = parseForeground(data))
                terminalsByAddress[addr] = updated
                ReducerStep(terminalsChanged = true)
            }
            else -> ReducerStep()
        }
    }
}
