package dev.anywhere.app.data

import dev.anywhere.core.protocol.ByteTransport
import dev.anywhere.core.protocol.CoreClient
import dev.anywhere.core.protocol.EventReducer
import dev.anywhere.core.protocol.HerdrLayoutDoc
import dev.anywhere.core.protocol.MachineInfo
import dev.anywhere.core.protocol.StatusTransition
import dev.anywhere.core.protocol.StreamEvent
import dev.anywhere.core.protocol.WireLimits
import dev.anywhere.core.ssh.HostKeyChangedException
import dev.anywhere.core.ssh.HostKeyUntrustedException
import dev.anywhere.core.ssh.IpHostConfig
import dev.anywhere.core.ssh.SshAuthenticationException
import dev.anywhere.core.ssh.SshHcTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.random.Random

/**
 * Owns one independent IP host SSH -> `hc connect` lifecycle with:
 * - Strict epoch isolation & immediate abort of in-flight handshakes on restart/stop
 * - Active zombie-socket detection (consecutive probe failure reaper + fast resume/network-switch probe)
 * - Permanent error hard-stop (host key / SSH auth / missing `hc`) to prevent fail2ban lockouts
 * - Interruptible exponential backoff with random jitter & instant wake on network/foreground events
 */
class HostSession(
    initialConfig: IpHostConfig,
    private val devicePrivateKeyPem: () -> String,
    private val parentScope: CoroutineScope,
    private val onStatusTransition: (hostId: String, hostLabel: String, transition: StatusTransition, client: CoreClient) -> Unit,
    private val onMachinesReady: (hostId: String, hostLabel: String, coreName: String, client: CoreClient, machines: List<MachineInfo>) -> Unit = { _, _, _, _, _ -> },
    private val onClientConnected: (hostId: String, client: CoreClient) -> Unit = { _, _ -> },
    private val transportFactory: (IpHostConfig, String, (Closeable) -> Unit) -> ByteTransport = { cfg, pem, onHandle ->
        SshHcTransport.open(cfg, pem, onHandleCreated = onHandle)
    },
    private val initialBackoffMs: Long = DEFAULT_INITIAL_BACKOFF_MS,
    private val maxBackoffMs: Long = DEFAULT_MAX_BACKOFF_MS,
    private val heartbeatIntervalMs: Long = DEFAULT_HEARTBEAT_INTERVAL_MS,
    private val heartbeatProbeTimeoutMs: Long = DEFAULT_HEARTBEAT_TIMEOUT_MS,
) {
    private val _snapshot = MutableStateFlow(HostRuntimeSnapshot(config = initialConfig))
    val snapshot: StateFlow<HostRuntimeSnapshot> = _snapshot.asStateFlow()

    private val epochCounter = AtomicLong(0L)
    private val inFlightHandle = AtomicReference<Closeable?>(null)
    private val wakeSignal = Channel<Unit>(capacity = Channel.CONFLATED)
    private val fastProbeInFlight = AtomicBoolean(false)

    @Volatile
    private var activeClient: CoreClient? = null
    @Volatile
    private var config: IpHostConfig = initialConfig
    @Volatile
    private var networkAvailable: Boolean = true
    @Volatile
    private var hardPaused: Boolean = false
    @Volatile
    private var lastFastProbeMs: Long = 0L

    private var runnerJob: Job? = null

    fun currentClient(): CoreClient? = activeClient?.takeUnless { it.isClosed }

    fun currentConfig(): IpHostConfig = config

    fun isEnabled(): Boolean = config.enabled

    fun isHardPaused(): Boolean = hardPaused

    fun start() {
        hardPaused = false
        val myEpoch = epochCounter.incrementAndGet()
        abortActiveConnections()
        runnerJob?.cancel()
        if (!config.enabled) {
            _snapshot.update {
                it.copy(
                    phase = HostConnectionPhase.IDLE,
                    rttMs = null,
                    machineRtts = emptyMap(),
                    isStale = it.terminals.isNotEmpty(),
                )
            }
            return
        }
        runnerJob = parentScope.launch(Dispatchers.IO) {
            runLoop(myEpoch)
        }
    }

    fun updateConfig(newConfig: IpHostConfig, reconnect: Boolean = true) {
        config = newConfig
        hardPaused = false
        _snapshot.update { it.copy(config = newConfig, pendingHostKey = null, lastError = null) }
        if (reconnect) start()
    }

    fun stop() {
        hardPaused = false
        epochCounter.incrementAndGet()
        abortActiveConnections()
        runnerJob?.cancel()
        runnerJob = null
        _snapshot.update {
            it.copy(
                phase = HostConnectionPhase.IDLE,
                rttMs = null,
                machineRtts = emptyMap(),
                isStale = it.terminals.isNotEmpty(),
            )
        }
    }

    /**
     * Called on Android ConnectivityManager network availability/switch events and Activity foreground resume.
     * - If sleeping in backoff (and not hard-paused on auth/hostkey), wakes immediately with reset backoff.
     * - If currently CONNECTED and [probeLiveSocket] is true, runs a fast 2.8s probe:
     *   healthy sockets stay seamlessly alive (0ms flicker); half-open zombie sockets are severed immediately.
     */
    fun nudgeFromSystem(
        isNetworkAvailable: Boolean = networkAvailable,
        probeLiveSocket: Boolean = true,
        resetBackoff: Boolean = true,
        forceProbe: Boolean = false,
    ) {
        networkAvailable = isNetworkAvailable
        if (!config.enabled || hardPaused) return

        val client = currentClient()
        if (client != null) {
            if (probeLiveSocket && isNetworkAvailable) {
                triggerFastLivenessProbe(client, force = forceProbe)
            }
            return
        }

        if (!isNetworkAvailable) return

        // If runner loop is somehow inactive while enabled & not hard-paused, restart it cleanly
        if (runnerJob?.isActive != true) {
            start()
            return
        }

        if (resetBackoff) {
            wakeSignal.trySend(Unit)
        }
    }

    suspend fun probeMachineNow(machineName: String?): Long? {
        val client = currentClient() ?: return null
        val ms = client.probeMachineRttMs(machineName, timeoutMs = 5_000L) ?: return null
        _snapshot.update { s ->
            if (machineName.isNullOrBlank()) {
                s.copy(rttMs = ms)
            } else {
                s.copy(machineRtts = s.machineRtts + (machineName to ms))
            }
        }
        return ms
    }

    suspend fun refreshMachinesNow(refreshDocs: Boolean = false): List<MachineInfo>? {
        val client = currentClient() ?: return null
        val fresh = runCatching { client.listMachines() }.getOrNull() ?: return null
        val updatedDocs = if (refreshDocs) {
            fetchAllDocs(client, fresh.filter { it.isConnected }.map { it.name })
        } else {
            null
        }
        val liveNames = fresh.map { it.name }.toSet()
        _snapshot.update { s ->
            s.copy(
                machines = fresh,
                docsByMachine = updatedDocs ?: s.docsByMachine,
                machineRtts = s.machineRtts.filterKeys { it in liveNames },
            )
        }
        return fresh
    }

    private fun abortActiveConnections() {
        val oldClient = activeClient
        activeClient = null
        val oldHandshake = inFlightHandle.getAndSet(null)
        if (oldClient != null || oldHandshake != null) {
            // Close off-main-thread cleanly so UI button taps never stall on socket teardown
            parentScope.launch(Dispatchers.IO) {
                runCatching { oldClient?.close() }
                runCatching { oldHandshake?.close() }
            }
        }
    }

    private fun triggerFastLivenessProbe(client: CoreClient, force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastFastProbeMs < FAST_PROBE_DEBOUNCE_MS) return
        if (!fastProbeInFlight.compareAndSet(false, true)) return
        lastFastProbeMs = now
        val myEpoch = epochCounter.get()
        parentScope.launch(Dispatchers.IO) {
            try {
                if (epochCounter.get() != myEpoch || client.isClosed) return@launch
                val probeStartMs = System.currentTimeMillis()
                val rtt = client.probeMachineRttMs(null, timeoutMs = FAST_PROBE_TIMEOUT_MS)
                if (epochCounter.get() != myEpoch || client.isClosed) return@launch
                if (rtt != null) {
                    _snapshot.update { s -> s.copy(rttMs = rtt) }
                } else if (client.lastInboundActivityMs <= probeStartMs) {
                    // Half-open zombie socket (zero inbound frames during probe window) -> sever immediately!
                    runCatching { client.close() }
                }
            } finally {
                fastProbeInFlight.set(false)
            }
        }
    }

    private suspend fun CoroutineScope.runLoop(myEpoch: Long) {
        var backoffMs = initialBackoffMs
        while (isActive && epochCounter.get() == myEpoch) {
            val cfg = config
            if (!cfg.enabled) break

            // Drain any stale wake notifications before starting an attempt
            while (wakeSignal.tryReceive().isSuccess) { /* drain */ }

            if (!networkAvailable) {
                _snapshot.update { cur ->
                    cur.copy(
                        phase = HostConnectionPhase.RECONNECTING,
                        rttMs = null,
                        machineRtts = emptyMap(),
                        lastError = "等待网络恢复…",
                        isStale = cur.terminals.isNotEmpty(),
                    )
                }
                val woke = withTimeoutOrNull(OFFLINE_POLL_WAIT_MS) { wakeSignal.receive() } != null
                if (woke) backoffMs = initialBackoffMs
                continue
            }

            _snapshot.update { cur ->
                cur.copy(
                    phase = if (cur.terminals.isEmpty()) HostConnectionPhase.CONNECTING else HostConnectionPhase.RECONNECTING,
                    lastError = null,
                    pendingHostKey = null,
                    isStale = cur.terminals.isNotEmpty(),
                )
            }

            var client: CoreClient? = null
            var localHandle: Closeable? = null
            try {
                val transport = transportFactory(cfg, devicePrivateKeyPem()) { handle ->
                    localHandle = handle
                    if (epochCounter.get() == myEpoch) {
                        inFlightHandle.set(handle)
                    } else {
                        runCatching { handle.close() }
                    }
                }
                if (epochCounter.get() != myEpoch) {
                    runCatching { transport.close() }
                    return
                }
                val connectedAt = System.currentTimeMillis()
                client = CoreClient.connect(transport)
                val handshakeRtt = (System.currentTimeMillis() - connectedAt).coerceAtLeast(1L)
                if (localHandle != null) inFlightHandle.compareAndSet(localHandle, null)

                if (epochCounter.get() != myEpoch) {
                    client.close()
                    return
                }
                activeClient = client
                backoffMs = initialBackoffMs

                val sub = client.subscribeEvents()
                val reducer = EventReducer(initialSeq = sub.seq, initialTerminals = sub.terminals)
                val machines = runCatching { client.listMachines() }.getOrDefault(emptyList())
                val docs = fetchAllDocs(client, machines.filter { it.isConnected }.map { it.name })

                if (epochCounter.get() != myEpoch) {
                    client.close()
                    return
                }

                _snapshot.update {
                    it.copy(
                        phase = HostConnectionPhase.CONNECTED,
                        coreId = client.hello.coreId,
                        coreName = client.hello.coreName,
                        coreVersion = client.hello.version,
                        rttMs = handshakeRtt,
                        lastError = null,
                        pendingHostKey = null,
                        terminals = reducer.snapshot(),
                        machines = machines,
                        docsByMachine = docs,
                        isStale = false,
                    )
                }
                onClientConnected(cfg.id, client)
                onMachinesReady(cfg.id, cfg.displayTitle, client.hello.coreName, client, machines)

                // Active liveness & RTT prober: reaps half-open zombie sockets after 2 consecutive timeouts
                val rttJob = parentScope.launch(Dispatchers.IO) {
                    probeFederatedRtts(client, myEpoch)
                    var tick = 0
                    var consecutiveFailures = 0
                    while (isActive && epochCounter.get() == myEpoch && !client.isClosed) {
                        val retryDelay = minOf(RETRY_PROBE_DELAY_MS, heartbeatIntervalMs)
                        val waitMs = if (consecutiveFailures > 0) retryDelay else heartbeatIntervalMs
                        delay(waitMs)
                        if (epochCounter.get() != myEpoch || client.isClosed) break

                        val probeStartMs = System.currentTimeMillis()
                        val entryRtt = client.probeMachineRttMs(null, timeoutMs = heartbeatProbeTimeoutMs)
                        if (epochCounter.get() != myEpoch || client.isClosed) break

                        if (entryRtt != null) {
                            consecutiveFailures = 0
                            _snapshot.update { s -> s.copy(rttMs = entryRtt) }
                            tick++
                            if (tick % 2 == 0) {
                                probeFederatedRtts(client, myEpoch)
                            }
                        } else if (client.lastInboundActivityMs > probeStartMs) {
                            // Wire is actively delivering frames (e.g. terminal attach stream on a weak link):
                            // RPC reply is merely head-of-line queued behind live traffic — do NOT false-kill!
                            consecutiveFailures = 0
                        } else {
                            consecutiveFailures++
                            if (consecutiveFailures >= MAX_CONSECUTIVE_PROBE_FAILURES) {
                                // Proactively close the half-open zombie socket so runLoop reconnects cleanly
                                runCatching { client.close() }
                                break
                            }
                        }
                    }
                }

                try {
                    var uncredited = 0
                    for (ev in sub.stream) {
                        if (epochCounter.get() != myEpoch) break
                        when (ev) {
                            is StreamEvent.Data -> {
                                val step = reducer.pushBytes(ev.bytes)
                                uncredited += ev.bytes.size
                                if (uncredited >= WireLimits.CREDIT_BATCH_THRESHOLD || step.terminalsChanged || step.heartbeatSeq != null) {
                                    client.sendCredit(sub.channel, uncredited)
                                    uncredited = 0
                                }
                                if (step.terminalsChanged) {
                                    _snapshot.update { s -> s.copy(terminals = reducer.snapshot(), isStale = false) }
                                }
                                if (step.machinesDirty) {
                                    val prevConnected = _snapshot.value.machines.filter { it.isConnected }.map { it.name }.toSet()
                                    val freshMachines = runCatching { client.listMachines() }.getOrNull()
                                    if (freshMachines != null && epochCounter.get() == myEpoch) {
                                        val liveNames = freshMachines.map { it.name }.toSet()
                                        val nowConnected = freshMachines.filter { it.isConnected }.map { it.name }.toSet()
                                        val newlyConnected = nowConnected - prevConnected
                                        val updatedDocs = if (newlyConnected.isNotEmpty()) {
                                            _snapshot.value.docsByMachine.toMutableMap().apply {
                                                for (mName in newlyConnected) {
                                                    runCatching { client.getHerdrLayoutDoc(mName) }.getOrNull()?.let { doc ->
                                                        this[mName] = doc
                                                    }
                                                }
                                            }
                                        } else {
                                            null
                                        }
                                        if (epochCounter.get() == myEpoch) {
                                            _snapshot.update { s ->
                                                s.copy(
                                                    machines = freshMachines,
                                                    docsByMachine = updatedDocs ?: s.docsByMachine,
                                                    machineRtts = s.machineRtts.filterKeys { it in liveNames },
                                                )
                                            }
                                            if (newlyConnected.isNotEmpty()) {
                                                onMachinesReady(cfg.id, cfg.displayTitle, client.hello.coreName, client, freshMachines)
                                            }
                                        }
                                    }
                                }
                                if (step.dirtyDocMachines.isNotEmpty() || step.resynced) {
                                    val targets = if (step.resynced) {
                                        listOf<String?>(null) + _snapshot.value.machines.filter { it.isConnected }.map { it.name }
                                    } else {
                                        step.dirtyDocMachines.toList()
                                    }
                                    val updatedDocs = _snapshot.value.docsByMachine.toMutableMap()
                                    for (m in targets) {
                                        runCatching { client.getHerdrLayoutDoc(m) }.getOrNull()?.let { doc ->
                                            updatedDocs[m] = doc
                                        }
                                    }
                                    if (epochCounter.get() == myEpoch) {
                                        _snapshot.update { s -> s.copy(docsByMachine = updatedDocs) }
                                    }
                                }
                                for (tr in step.statusTransitions) {
                                    onStatusTransition(cfg.id, cfg.displayTitle, tr, client)
                                }
                            }
                            is StreamEvent.Closed, StreamEvent.Lost -> break
                        }
                    }
                } finally {
                    rttJob.cancel()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: HostKeyUntrustedException) {
                hardPaused = true
                if (epochCounter.get() == myEpoch) {
                    _snapshot.update {
                        it.copy(
                            phase = HostConnectionPhase.UNTRUSTED_HOST_KEY,
                            rttMs = null,
                            machineRtts = emptyMap(),
                            lastError = "首次连接，需要确认主机指纹",
                            pendingHostKey = PendingHostKeyPrompt(
                                hostId = cfg.id,
                                host = e.host,
                                port = e.port,
                                algorithm = e.algorithm,
                                actualSha256 = e.sha256Fingerprint,
                            ),
                            isStale = it.terminals.isNotEmpty(),
                        )
                    }
                }
                return
            } catch (e: HostKeyChangedException) {
                hardPaused = true
                if (epochCounter.get() == myEpoch) {
                    _snapshot.update {
                        it.copy(
                            phase = HostConnectionPhase.HOST_KEY_CHANGED,
                            rttMs = null,
                            machineRtts = emptyMap(),
                            lastError = "安全警告：主机指纹发生变化！",
                            pendingHostKey = PendingHostKeyPrompt(
                                hostId = cfg.id,
                                host = e.host,
                                port = e.port,
                                algorithm = e.algorithm,
                                actualSha256 = e.actualSha256,
                                expectedSha256 = e.expectedSha256,
                            ),
                            isStale = it.terminals.isNotEmpty(),
                        )
                    }
                }
                return
            } catch (e: SshAuthenticationException) {
                hardPaused = true
                if (epochCounter.get() == myEpoch) {
                    _snapshot.update {
                        it.copy(
                            phase = HostConnectionPhase.ERROR,
                            rttMs = null,
                            machineRtts = emptyMap(),
                            lastError = e.message?.take(160) ?: "SSH 认证失败，请检查凭证后手动重连",
                            isStale = it.terminals.isNotEmpty(),
                        )
                    }
                }
                return // Hard pause: never hammer remote sshd & risk fail2ban lockout!
            } catch (t: Throwable) {
                val permanent = isPermanentRemoteError(t)
                if (permanent) hardPaused = true
                if (epochCounter.get() == myEpoch) {
                    _snapshot.update {
                        it.copy(
                            phase = HostConnectionPhase.ERROR,
                            rttMs = null,
                            machineRtts = emptyMap(),
                            lastError = formatFriendlyError(t),
                            isStale = it.terminals.isNotEmpty(),
                        )
                    }
                }
                if (permanent) return
            } finally {
                if (localHandle != null) inFlightHandle.compareAndSet(localHandle, null)
                if (activeClient === client) activeClient = null
                runCatching { client?.close() }
                if (client == null && localHandle != null) {
                    runCatching { localHandle?.close() }
                }
            }

            if (epochCounter.get() != myEpoch) return
            // Interruptible jittered exponential backoff: wakes in <1ms on network restore or foreground resume
            val sleepMs = applyJitter(backoffMs)
            val wokeEarly = withTimeoutOrNull(sleepMs) { wakeSignal.receive() } != null
            backoffMs = if (wokeEarly) {
                initialBackoffMs
            } else {
                (backoffMs * 2).coerceAtMost(maxBackoffMs)
            }
        }
    }

    private suspend fun probeFederatedRtts(client: CoreClient, myEpoch: Long) {
        val targets = _snapshot.value.machines.filter { it.isConnected && it.name.isNotBlank() }.map { it.name }
        if (targets.isEmpty() || epochCounter.get() != myEpoch || client.isClosed) return
        val gate = Semaphore(2)
        val measured = coroutineScope {
            targets.map { mName ->
                async {
                    gate.withPermit {
                        if (epochCounter.get() != myEpoch || client.isClosed) return@withPermit null
                        client.probeMachineRttMs(mName, timeoutMs = 4_000L)?.let { mName to it }
                    }
                }
            }.awaitAll().filterNotNull().toMap()
        }
        if (measured.isNotEmpty() && epochCounter.get() == myEpoch) {
            _snapshot.update { s -> s.copy(machineRtts = s.machineRtts + measured) }
        }
    }

    private suspend fun fetchAllDocs(client: CoreClient, connectedMachines: List<String>): Map<String?, HerdrLayoutDoc> {
        val out = LinkedHashMap<String?, HerdrLayoutDoc>()
        runCatching { client.getHerdrLayoutDoc(null) }.getOrNull()?.let { out[null] = it }
        for (m in connectedMachines) {
            runCatching { client.getHerdrLayoutDoc(m) }.getOrNull()?.let { out[m] = it }
        }
        return out
    }

    companion object {
        private const val DEFAULT_INITIAL_BACKOFF_MS = 1_500L
        private const val DEFAULT_MAX_BACKOFF_MS = 20_000L
        private const val OFFLINE_POLL_WAIT_MS = 30_000L
        private const val DEFAULT_HEARTBEAT_INTERVAL_MS = 15_000L
        private const val DEFAULT_HEARTBEAT_TIMEOUT_MS = 5_000L
        private const val RETRY_PROBE_DELAY_MS = 3_000L
        private const val MAX_CONSECUTIVE_PROBE_FAILURES = 2
        private const val FAST_PROBE_TIMEOUT_MS = 2_800L
        private const val FAST_PROBE_DEBOUNCE_MS = 2_000L

        internal fun isPermanentRemoteError(t: Throwable): Boolean {
            if (t is SshAuthenticationException || t is HostKeyUntrustedException || t is HostKeyChangedException) {
                return true
            }
            val msg = t.message?.lowercase().orEmpty()
            return msg.contains("hc not found") ||
                msg.contains("exit 127") ||
                msg.contains("non-json text before hello") ||
                msg.contains("unsupported herdr-core protocol") ||
                msg.contains("missing required methods") ||
                msg.contains("missing required features") ||
                msg.contains("ssh username is required")
        }

        private fun formatFriendlyError(t: Throwable): String {
            val raw = t.message.orEmpty()
            return when {
                raw.contains("hc not found", ignoreCase = true) ->
                    "远端未找到 hc / herdr-core，请确认已安装或在节点设置中指定路径"
                raw.contains("non-JSON text before hello", ignoreCase = true) ->
                    "远端 shell 登录脚本输出了非 JSON 文本，请检查 MOTD / .bashrc"
                raw.isBlank() -> "连接中断，正在重连…"
                else -> raw.take(160)
            }
        }

        private fun applyJitter(baseMs: Long): Long {
            val spread = (baseMs * 0.2).toLong().coerceAtLeast(1L)
            val delta = Random.nextLong(-spread, spread + 1L)
            return (baseMs + delta).coerceAtLeast(250L)
        }
    }
}
