package dev.anywhere.core.protocol

import dev.anywhere.core.protocol.WireParsers.bool
import dev.anywhere.core.protocol.WireParsers.int
import dev.anywhere.core.protocol.WireParsers.long
import dev.anywhere.core.protocol.WireParsers.parseHello
import dev.anywhere.core.protocol.WireParsers.parseHerdrDoc
import dev.anywhere.core.protocol.WireParsers.parseMachine
import dev.anywhere.core.protocol.WireParsers.parseRpcError
import dev.anywhere.core.protocol.WireParsers.parseTerminal
import dev.anywhere.core.protocol.WireParsers.str
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.Closeable
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

sealed interface StreamEvent {
    data class Data(val bytes: ByteArray) : StreamEvent
    data class Closed(val reason: JsonObject?) : StreamEvent
    data object Lost : StreamEvent
}

data class EventSubscription(
    val channel: Int,
    val seq: Long,
    val terminals: List<TerminalRecord>,
    val stream: Channel<StreamEvent>,
)

data class AttachedStream(
    val channel: Int,
    val terminal: TerminalRecord,
    val stream: Channel<StreamEvent>,
)

data class TerminalReadResult(
    val text: String,
    val complete: Boolean,
    val how: String,
    val why: String? = null,
)

data class ExecResult(
    val code: Int?,
    val signal: Int?,
    val ms: Long,
    val stdout: String,
    val stderr: String,
    val timedOut: Boolean,
    val truncated: Boolean,
) {
    val isSuccess: Boolean get() = code == 0 && !timedOut
}

data class PutFileResult(
    val path: String,
    val bytes: Long,
)

/**
 * Full-duplex multiplexed `herdr-core` Generation 1 framed client.
 *
 * Guarantees per wire spec:
 * - Handshakes `hello {generation: 1, framed: true}` preserving trailing framed bytes in the same buffer
 * - Matches concurrent Channel 0 JSON-RPC replies strictly by `id`
 * - Buffers early stream DATA/CLOSE frames for channels whose RPC reply arrives later (remote federation)
 * - Sends CLOSE on orphan channels if an attach/subscribe call times out or is cancelled
 * - Never auto-retries mutating calls (`send`, `keys`, `kill`, `interrupt`, `run`)
 */
class CoreClient private constructor(
    private val transport: ByteTransport,
    val hello: HelloInfo,
    private val reader: FrameReader,
) : Closeable {

    private val json = Json { ignoreUnknownKeys = true }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val nextId = AtomicLong(1L)
    private val closed = AtomicBoolean(false)
    private val lostSignal = CompletableDeferred<Unit>()

    private val writeQueue = Channel<ByteArray>(capacity = 512)
    private val pendingReplies = ConcurrentHashMap<Long, CompletableDeferred<Result<JsonElement>>>()

    private val routeLock = Any()
    private val streams = HashMap<Int, Channel<StreamEvent>>()
    private val earlyFrames = HashMap<Int, MutableList<StreamEvent>>()
    private val closingChannels = HashSet<Int>()

    val isClosed: Boolean get() = closed.get()

    /** Epoch millis of the most recent binary frame received on ANY channel (0 or stream). */
    @Volatile
    var lastInboundActivityMs: Long = System.currentTimeMillis()
        private set

    suspend fun awaitLost() {
        lostSignal.await()
    }

    private fun startLoops() {
        scope.launch {
            try {
                for (frame in writeQueue) {
                    transport.output.write(frame)
                    transport.output.flush()
                }
            } catch (_: Throwable) {
                failAll("Write loop failed")
            }
        }

        scope.launch {
            try {
                while (!closed.get()) {
                    val frame = reader.readFrame() ?: break
                    lastInboundActivityMs = System.currentTimeMillis()
                    dispatchFrame(frame)
                }
            } catch (e: Throwable) {
                failAll(e.message ?: "Connection lost")
            } finally {
                failAll("Connection closed")
            }
        }
    }

    private fun dispatchFrame(frame: WireFrame) {
        if (frame.channel == 0) {
            if (frame.kind != FrameKind.DATA || frame.payload.isEmpty()) return
            val obj = runCatching {
                json.parseToJsonElement(String(frame.payload, StandardCharsets.UTF_8)) as? JsonObject
            }.getOrNull() ?: return
            val id = obj.long("id") ?: return
            val deferred = pendingReplies.remove(id) ?: return
            val err = obj["error"] as? JsonObject
            if (err != null) {
                deferred.complete(Result.failure(parseRpcError(err)))
            } else {
                deferred.complete(Result.success(obj["result"] ?: JsonObject(emptyMap())))
            }
            return
        }

        val event = when (frame.kind) {
            FrameKind.DATA -> StreamEvent.Data(frame.payload)
            FrameKind.CLOSE -> {
                val reason = frame.payload.takeIf { it.isNotEmpty() }?.let {
                    runCatching { json.parseToJsonElement(String(it, StandardCharsets.UTF_8)) as? JsonObject }.getOrNull()
                }
                StreamEvent.Closed(reason)
            }
            else -> return
        }

        synchronized(routeLock) {
            if (frame.channel in closingChannels) {
                if (event is StreamEvent.Closed) {
                    closingChannels.remove(frame.channel)
                    earlyFrames.remove(frame.channel)
                }
                return
            }
            val ch = streams[frame.channel]
            if (ch != null) {
                ch.trySend(event)
                if (event is StreamEvent.Closed) {
                    streams.remove(frame.channel)
                    ch.close()
                }
            } else {
                val buf = earlyFrames.getOrPut(frame.channel) { mutableListOf() }
                if (buf.size < 256) buf.add(event)
            }
        }
    }

    private fun registerStream(channel: Int): Channel<StreamEvent> {
        val ch = Channel<StreamEvent>(capacity = 256)
        synchronized(routeLock) {
            if (closed.get()) {
                ch.trySend(StreamEvent.Lost)
                ch.close()
                return ch
            }
            val buffered = earlyFrames.remove(channel)
            var ended = false
            if (buffered != null) {
                for (ev in buffered) {
                    ch.trySend(ev)
                    if (ev is StreamEvent.Closed) ended = true
                }
            }
            if (ended) {
                ch.close()
            } else {
                streams[channel] = ch
            }
        }
        return ch
    }

    private fun failAll(reason: String) {
        if (!closed.compareAndSet(false, true)) return
        val err = IOException(reason)
        for ((_, d) in pendingReplies) {
            d.complete(Result.failure(err))
        }
        pendingReplies.clear()
        synchronized(routeLock) {
            for ((_, ch) in streams) {
                ch.trySend(StreamEvent.Lost)
                ch.close()
            }
            streams.clear()
            earlyFrames.clear()
            closingChannels.clear()
        }
        writeQueue.close()
        runCatching { transport.close() }
        lostSignal.complete(Unit)
    }

    fun sendCredit(channel: Int, consumedBytes: Int) {
        if (consumedBytes <= 0 || closed.get()) return
        writeQueue.trySend(FrameEncoder.encodeCredit(channel, consumedBytes))
    }

    fun sendStreamInput(channel: Int, bytes: ByteArray): Boolean {
        if (closed.get() || bytes.isEmpty()) return false
        var offset = 0
        while (offset < bytes.size) {
            val end = minOf(offset + WireLimits.MAX_INPUT_FRAME_BYTES, bytes.size)
            val slice = if (offset == 0 && end == bytes.size) bytes else bytes.copyOfRange(offset, end)
            if (!writeQueue.trySend(FrameEncoder.encodeData(channel, slice)).isSuccess) return false
            offset = end
        }
        return true
    }

    fun sendResize(channel: Int, cols: Int, rows: Int) {
        if (closed.get() || cols <= 0 || rows <= 0) return
        writeQueue.trySend(FrameEncoder.encodeResize(channel, cols, rows))
    }

    fun sendFocus(channel: Int, focused: Boolean) {
        if (closed.get()) return
        writeQueue.trySend(FrameEncoder.encodeFocus(channel, focused))
    }

    fun sendFacts(channel: Int, facts: DisplayFacts) {
        if (closed.get()) return
        val obj = buildJsonObject {
            put("fg", facts.fg)
            put("bg", facts.bg)
            put("cursor", facts.cursor)
            if (facts.cellWidthPx != null && facts.cellHeightPx != null) {
                put("cell", buildJsonArray { add(JsonPrimitive(facts.cellWidthPx)); add(JsonPrimitive(facts.cellHeightPx)) })
            }
        }
        writeQueue.trySend(FrameEncoder.encodeFacts(channel, obj.toString().toByteArray(StandardCharsets.UTF_8)))
    }

    fun detachStream(channel: Int) {
        synchronized(routeLock) {
            streams.remove(channel)?.close()
            earlyFrames.remove(channel)
            closingChannels.add(channel)
        }
        if (!closed.get()) {
            writeQueue.trySend(FrameEncoder.encodeClose(channel))
        }
    }

    suspend fun call(
        method: String,
        params: JsonObject = JsonObject(emptyMap()),
        timeoutMs: Long = 15_000L,
    ): JsonElement {
        if (closed.get()) throw IOException("Core connection is closed")
        val id = nextId.getAndIncrement()
        val req = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("method", method)
            put("params", params)
        }
        val deferred = CompletableDeferred<Result<JsonElement>>()
        pendingReplies[id] = deferred

        val encoded = FrameEncoder.encodeData(0, req.toString().toByteArray(StandardCharsets.UTF_8))
        val sent = writeQueue.trySend(encoded)
        if (!sent.isSuccess) {
            pendingReplies.remove(id)
            throw IOException("Outgoing control queue full or closed")
        }

        val result = try {
            withTimeout(timeoutMs) { deferred.await() }
        } catch (t: Throwable) {
            pendingReplies.remove(id)
            throw t
        }
        return result.getOrThrow()
    }

    // ---- Typed herdr-core RPC helpers ----

    suspend fun serverStatus(timeoutMs: Long = 8_000L): JsonObject =
        call("server.status", timeoutMs = timeoutMs).jsonObject

    /**
     * Measures pure Core RPC round-trip latency to the connected host (`onMachine == null`) or any
     * federated machine (`onMachine != null`) using zero-spawn `file.read` probing on a nonexistent
     * sentinel path (matching desktop Anytime's `measureCoreRpc`).
     */
    suspend fun probeMachineRttMs(onMachine: String? = null, timeoutMs: Long = 5_000L): Long? {
        if (closed.get()) return null
        val t0 = System.nanoTime()
        return if (onMachine.isNullOrBlank()) {
            val ok = runCatching { serverStatus(timeoutMs = timeoutMs) }.isSuccess
            if (ok) ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L) else null
        } else if (hello.hasMethod("file.read")) {
            val ok = try {
                call(
                    "file.read",
                    buildJsonObject {
                        put("path", ".herdr-rtt-probe-nonexistent")
                        put("on", onMachine)
                    },
                    timeoutMs = timeoutMs,
                )
                true
            } catch (e: RpcException) {
                e.kind == "not_found"
            } catch (_: Throwable) {
                false
            }
            if (ok) ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L) else null
        } else {
            val ok = runCatching { getHerdrLayoutDoc(onMachine) }.isSuccess
            if (ok) ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L) else null
        }
    }

    suspend fun listTerminals(all: Boolean = false): Pair<List<TerminalRecord>, List<MachineInfo>> {
        val res = call("terminal.list", buildJsonObject { if (all) put("all", true) }).jsonObject
        val terms = (res["terminals"] as? JsonArray)?.mapNotNull {
            (it as? JsonObject)?.let(::parseTerminal)
        }.orEmpty()
        val machines = (res["machines"] as? JsonArray)?.mapNotNull {
            (it as? JsonObject)?.let(::parseMachine)
        }.orEmpty()
        return terms to machines
    }

    suspend fun listMachines(): List<MachineInfo> {
        if (!hello.hasMethod("machine.list")) return emptyList()
        val res = call("machine.list").jsonObject
        return (res["machines"] as? JsonArray)?.mapNotNull {
            (it as? JsonObject)?.let(::parseMachine)
        }.orEmpty()
    }

    /**
     * Runs a one-shot non-PTY command on the connected core or one of its federated machines
     * via official `herdr-core` `machine.exec` (zero `hc ls` pollution, zero remote files written).
     * Per wire spec, `input`, `stdout`, and `stderr` are Base64-encoded.
     */
    suspend fun execOnMachine(
        argv: List<String> = emptyList(),
        line: String? = null,
        input: ByteArray? = null,
        onMachine: String? = null,
        timeoutSec: Double = 20.0,
    ): ExecResult {
        if (!hello.hasMethod("machine.exec")) {
            throw RpcException(-32601, "unsupported", "machine.exec is not supported by this core")
        }
        val params = buildJsonObject {
            if (argv.isNotEmpty()) put("argv", buildJsonArray { argv.forEach { add(JsonPrimitive(it)) } })
            if (!line.isNullOrBlank()) put("line", line)
            if (input != null && input.isNotEmpty()) {
                put("input", Base64.getEncoder().encodeToString(input))
            }
            if (!onMachine.isNullOrBlank()) put("on", onMachine)
            put("timeout", timeoutSec.coerceIn(1.0, 120.0))
        }
        val rpcTimeoutMs = ((timeoutSec * 1000.0).toLong() + 8_000L).coerceAtLeast(10_000L)
        val res = call("machine.exec", params, timeoutMs = rpcTimeoutMs).jsonObject
        return ExecResult(
            code = res.int("code"),
            signal = res.int("signal"),
            ms = res.long("ms") ?: 0L,
            stdout = decodeBase64Utf8(res.str("stdout")),
            stderr = decodeBase64Utf8(res.str("stderr")),
            timedOut = res.bool("timed_out") ?: false,
            truncated = res.bool("truncated") ?: false,
        )
    }

    /**
     * Runs a one-shot non-PTY command directly on the entry IP host over a multiplexed SSH2
     * session channel when backed by `SshHcTransport` (so detached background daemons survive
     * after the command exits instead of being reaped by `herdr-core`'s `machine.exec`).
     * Falls back to `machine.exec` only for non-SSH test transports.
     */
    suspend fun execOnEntryHost(
        command: String,
        input: ByteArray? = null,
        timeoutSec: Double = 30.0,
    ): ExecResult {
        val timeoutMs = (timeoutSec.coerceIn(1.0, 120.0) * 1000.0).toLong()
        val direct = withContext(Dispatchers.IO) {
            transport.execOnEntryHost(command = command, input = input, timeoutMs = timeoutMs)
        }
        if (direct != null) return direct
        return execOnMachine(
            argv = listOf("/bin/sh", "-c", command),
            input = input,
            onMachine = null,
            timeoutSec = timeoutSec,
        )
    }

    private fun decodeBase64Utf8(encoded: String?): String {
        if (encoded.isNullOrEmpty()) return ""
        return runCatching {
            String(Base64.getDecoder().decode(encoded), StandardCharsets.UTF_8)
        }.getOrDefault("")
    }

    suspend fun getTerminal(address: String): TerminalRecord {
        val res = call("terminal.get", buildJsonObject { put("terminal", address) }).jsonObject
        return parseTerminal(res)
    }

    suspend fun readTerminal(address: String, lines: Int = 24): TerminalReadResult {
        val res = call(
            "terminal.read",
            buildJsonObject {
                put("terminal", address)
                if (lines > 0) put("lines", lines)
            },
            timeoutMs = 15_000L,
        ).jsonObject
        return TerminalReadResult(
            text = res.str("text").orEmpty(),
            complete = res["complete"]?.let { (it as? JsonPrimitive)?.content == "true" } ?: true,
            how = res.str("how") ?: "screen",
            why = res.str("why"),
        )
    }

    /** At-most-once mutation: NEVER auto-retried; long timeout because core waits ~3s after human typing. */
    suspend fun sendText(address: String, text: String, force: Boolean = false): JsonObject =
        call(
            "terminal.send",
            buildJsonObject {
                put("terminal", address)
                put("text", text)
                if (force) put("force", true)
            },
            timeoutMs = 35_000L,
        ).jsonObject

    /** At-most-once mutation. */
    suspend fun sendKeys(address: String, keys: List<String>): JsonObject =
        call(
            "terminal.keys",
            buildJsonObject {
                put("terminal", address)
                put("keys", buildJsonArray { keys.forEach { add(JsonPrimitive(it)) } })
            },
            timeoutMs = 35_000L,
        ).jsonObject

    suspend fun interruptTerminal(address: String, timeoutSec: Double = 8.0): JsonObject =
        call(
            "terminal.interrupt",
            buildJsonObject {
                put("terminal", address)
                put("timeout", timeoutSec)
            },
            timeoutMs = 20_000L,
        ).jsonObject

    suspend fun killTerminal(address: String): TerminalRecord {
        val res = call("terminal.kill", buildJsonObject { put("terminal", address) }, timeoutMs = 30_000L).jsonObject
        return parseTerminal(res)
    }

    suspend fun setLabels(address: String, labels: Map<String, String>): TerminalRecord {
        val res = call(
            "terminal.label",
            buildJsonObject {
                put("terminal", address)
                put("labels", buildJsonObject { labels.forEach { (k, v) -> put(k, v) } })
            },
        ).jsonObject
        return parseTerminal(res)
    }

    suspend fun writeFile(
        path: String,
        bytes: ByteArray,
        onMachine: String? = null,
        timeoutMs: Long = 45_000L,
    ): String {
        if (bytes.size > MAX_PUT_FILE_BYTES) {
            throw IOException("文件超过 8 MB 协议上限")
        }
        val b64 = Base64.getEncoder().encodeToString(bytes)
        val res = call(
            "file.write",
            buildJsonObject {
                put("path", path)
                put("data", b64)
                if (!onMachine.isNullOrBlank()) put("on", onMachine)
            },
            timeoutMs = timeoutMs,
        ).jsonObject
        return res.str("path")?.takeIf { it.isNotBlank() } ?: path
    }

    /**
     * Uploads raw file bytes (e.g. a compressed photo/screenshot) beside [address] on that terminal's
     * own machine and returns the remote filesystem path:
     * - Local entry-core terminals (>96 KiB) with chunk support: uses `terminal.put_begin/put_chunk/put_finish`
     *   for live progress, zero control-channel blocking, and clean `put_abort` cancellation.
     * - Federated remote terminals (`machine/t7`) or compact payloads: uses `terminal.put` (relayed natively by core).
     * - Older cores lacking `terminal.put`: falls back cleanly to `file.write` in `/tmp`.
     */
    suspend fun putTerminalFile(
        address: String,
        fileName: String,
        bytes: ByteArray,
        onProgress: ((Float) -> Unit)? = null,
    ): PutFileResult {
        if (bytes.isEmpty()) throw IOException("图片数据为空")
        if (bytes.size > MAX_PUT_FILE_BYTES) throw IOException("图片体积超过 8 MB 协议上限")
        val safeName = fileName.trim().ifBlank { "image.png" }

        val isLocalToEntry = !address.contains('/')
        val canChunk = isLocalToEntry &&
            bytes.size > PUT_CHUNK_THRESHOLD_BYTES &&
            hello.hasMethod("terminal.put_begin") &&
            hello.hasMethod("terminal.put_chunk") &&
            hello.hasMethod("terminal.put_finish")

        if (canChunk) {
            val transferId = UUID.randomUUID().toString().replace("-", "")
            call(
                "terminal.put_begin",
                buildJsonObject {
                    put("terminal", address)
                    put("name", safeName)
                    put("bytes", bytes.size)
                    put("transfer", transferId)
                },
                timeoutMs = 15_000L,
            )
            try {
                var offset = 0
                val encoder = Base64.getEncoder()
                while (offset < bytes.size) {
                    val end = minOf(offset + PUT_CHUNK_BYTES, bytes.size)
                    val piece = bytes.copyOfRange(offset, end)
                    call(
                        "terminal.put_chunk",
                        buildJsonObject {
                            put("transfer", transferId)
                            put("offset", offset)
                            put("data", encoder.encodeToString(piece))
                        },
                        timeoutMs = 25_000L,
                    )
                    offset = end
                    onProgress?.invoke((offset.toFloat() / bytes.size.toFloat()).coerceIn(0f, 0.96f))
                }
                val fin = call(
                    "terminal.put_finish",
                    buildJsonObject { put("transfer", transferId) },
                    timeoutMs = 20_000L,
                ).jsonObject
                onProgress?.invoke(1f)
                val landed = fin.str("path")?.takeIf { it.isNotBlank() }
                    ?: throw IOException("terminal.put_finish 未返回目标路径")
                return PutFileResult(path = landed, bytes = fin.long("bytes") ?: bytes.size.toLong())
            } catch (t: Throwable) {
                if (hello.hasMethod("terminal.put_abort") && !closed.get()) {
                    withContext(NonCancellable) {
                        runCatching {
                            call(
                                "terminal.put_abort",
                                buildJsonObject { put("transfer", transferId) },
                                timeoutMs = 5_000L,
                            )
                        }
                    }
                }
                throw t
            }
        }

        if (hello.hasMethod("terminal.put")) {
            val b64 = Base64.getEncoder().encodeToString(bytes)
            val res = call(
                "terminal.put",
                buildJsonObject {
                    put("terminal", address)
                    put("name", safeName)
                    put("data", b64)
                },
                timeoutMs = 60_000L,
            ).jsonObject
            onProgress?.invoke(1f)
            val landed = res.str("path")?.takeIf { it.isNotBlank() }
                ?: throw IOException("terminal.put 未返回目标路径")
            return PutFileResult(path = landed, bytes = res.long("bytes") ?: bytes.size.toLong())
        }

        if (hello.hasMethod("file.write")) {
            val machinePrefix = address.indexOf('/').takeIf { it > 0 }?.let { address.substring(0, it) }
            val fallbackPath = "/tmp/anywhere-img-${System.currentTimeMillis()}-$safeName"
            val landed = writeFile(path = fallbackPath, bytes = bytes, onMachine = machinePrefix, timeoutMs = 45_000L)
            onProgress?.invoke(1f)
            return PutFileResult(path = landed, bytes = bytes.size.toLong())
        }

        throw IOException("当前远端 hc 版本不支持 terminal.put 或 file.write")
    }

    suspend fun runTerminal(
        argv: List<String> = emptyList(),
        line: String? = null,
        name: String? = null,
        cwd: String? = null,
        onMachine: String? = null,
        keep: Boolean = true,
    ): TerminalRecord {
        val res = call(
            "terminal.run",
            buildJsonObject {
                if (argv.isNotEmpty()) put("argv", buildJsonArray { argv.forEach { add(JsonPrimitive(it)) } })
                if (!line.isNullOrBlank()) put("line", line)
                if (!name.isNullOrBlank()) put("name", name)
                if (!cwd.isNullOrBlank()) put("cwd", cwd)
                if (!onMachine.isNullOrBlank()) put("on", onMachine)
                put("keep", keep)
                put(
                    "env",
                    buildJsonObject {
                        put("TERM", "xterm-256color")
                        put("COLORTERM", "truecolor")
                        put("TERM_PROGRAM", "Anywhere")
                    },
                )
            },
            timeoutMs = 20_000L,
        ).jsonObject
        return parseTerminal(res)
    }

    suspend fun getHerdrLayoutDoc(onMachine: String? = null): HerdrLayoutDoc {
        val res = call(
            "doc.get",
            buildJsonObject {
                put("name", "herdr-app")
                if (!onMachine.isNullOrBlank()) put("on", onMachine)
            },
        ).jsonObject
        return parseHerdrDoc(res, onMachine)
    }

    suspend fun subscribeEvents(): EventSubscription {
        val res = call("events.subscribe", JsonObject(emptyMap()), timeoutMs = 15_000L).jsonObject
        val ch = res.int("channel") ?: throw IOException("events.subscribe did not return a framed channel")
        val seq = res.long("seq") ?: 0L
        val terms = (res["terminals"] as? JsonArray)?.mapNotNull {
            (it as? JsonObject)?.let(::parseTerminal)
        }.orEmpty()
        val stream = registerStream(ch)
        // Enlarge initial event stream window (+1 MiB) like HerdrKit so bursts never stall.
        sendCredit(ch, WireLimits.EVENT_CREDIT_BOOST)
        return EventSubscription(channel = ch, seq = seq, terminals = terms, stream = stream)
    }

    suspend fun attachTerminal(
        address: String,
        cols: Int,
        rows: Int,
        observe: Boolean = false,
        resumed: Boolean = false,
        history: Int = 200,
        display: DisplayFacts? = null,
    ): AttachedStream {
        val params = buildJsonObject {
            put("terminal", address)
            put("cols", cols.coerceAtLeast(0))
            put("rows", rows.coerceAtLeast(0))
            if (observe) put("observe", true)
            if (resumed) put("resumed", true)
            if (history > 0) put("history", history)
            if (display != null && !observe) {
                put(
                    "display",
                    buildJsonObject {
                        put("fg", display.fg)
                        put("bg", display.bg)
                        put("cursor", display.cursor)
                        if (display.cellWidthPx != null && display.cellHeightPx != null) {
                            put(
                                "cell",
                                buildJsonArray {
                                    add(JsonPrimitive(display.cellWidthPx))
                                    add(JsonPrimitive(display.cellHeightPx))
                                },
                            )
                        }
                    },
                )
            }
        }
        val res = try {
            call("terminal.attach", params, timeoutMs = 15_000L).jsonObject
        } catch (t: Throwable) {
            throw t
        }
        val ch = res.int("channel") ?: throw IOException("terminal.attach returned no channel")
        val termObj = res["terminal"] as? JsonObject
        val term = if (termObj != null) parseTerminal(termObj) else TerminalRecord(address = address, cols = cols, rows = rows)
        val stream = registerStream(ch)
        return AttachedStream(channel = ch, terminal = term, stream = stream)
    }

    override fun close() {
        failAll("Closed by client")
        scope.cancel()
    }

    companion object {
        const val MAX_PUT_FILE_BYTES = 8 * 1024 * 1024
        const val PUT_CHUNK_THRESHOLD_BYTES = 96 * 1024
        const val PUT_CHUNK_BYTES = 128 * 1024

        private val REQUIRED_METHODS = setOf(
            "hello",
            "events.subscribe",
            "terminal.list",
            "terminal.get",
            "terminal.attach",
            "doc.get",
        )
        private val REQUIRED_FEATURES = setOf("framed", "attach", "events", "status")

        private val handshakeWatchdog = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "anywhere-hello-watchdog").apply { isDaemon = true }
        }

        /**
         * Performs the Generation-1 framed `hello` handshake with a strict watchdog timeout
         * so stalled remote `hc` / dead TCP half-open channels NEVER hang indefinitely.
         */
        @Throws(IOException::class)
        fun connect(transport: ByteTransport, handshakeTimeoutMs: Long = 12_000L): CoreClient {
            val reader = FrameReader(transport.input)
            val timedOut = AtomicBoolean(false)
            val watchdogFuture = if (handshakeTimeoutMs > 0L) {
                handshakeWatchdog.schedule(
                    {
                        timedOut.set(true)
                        runCatching { transport.close() }
                    },
                    handshakeTimeoutMs,
                    TimeUnit.MILLISECONDS,
                )
            } else {
                null
            }

            val replyLine = try {
                val helloReq = "{\"jsonrpc\":\"2.0\",\"id\":0,\"method\":\"hello\",\"params\":{\"generation\":1,\"framed\":true}}\n"
                transport.output.write(helloReq.toByteArray(StandardCharsets.UTF_8))
                transport.output.flush()
                reader.readHelloLine()
            } catch (e: IOException) {
                if (timedOut.get()) {
                    throw IOException("等待远端 hc 握手超时（${handshakeTimeoutMs / 1000}s）", e)
                }
                val stderr = transport.stderrPreview().trim()
                if (stderr.isNotEmpty()) {
                    throw IOException("${e.message ?: "hello failed"} ($stderr)", e)
                }
                throw e
            } finally {
                watchdogFuture?.cancel(false)
            }

            val json = Json { ignoreUnknownKeys = true }
            val envelope = json.parseToJsonElement(replyLine).jsonObject
            val err = envelope["error"] as? JsonObject
            if (err != null) {
                throw parseRpcError(err)
            }
            val resultObj = envelope["result"] as? JsonObject
                ?: throw IOException("Missing hello result: $replyLine")
            val hello = parseHello(resultObj)

            if (hello.generation != 1) {
                throw IOException("Unsupported herdr-core protocol generation: ${hello.generation} (expected 1)")
            }
            if (!hello.framed) {
                throw IOException("herdr-core refused framed mode")
            }
            val missingMethods = REQUIRED_METHODS - hello.methods
            if (missingMethods.isNotEmpty()) {
                throw IOException("herdr-core missing required methods: ${missingMethods.joinToString()}")
            }
            val missingFeatures = REQUIRED_FEATURES - hello.features
            if (missingFeatures.isNotEmpty()) {
                throw IOException("herdr-core missing required features: ${missingFeatures.joinToString()}")
            }

            transport.enterStreamingMode()
            return CoreClient(transport, hello, reader).also { it.startLoops() }
        }
    }
}
