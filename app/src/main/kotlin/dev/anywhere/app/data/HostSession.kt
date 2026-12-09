package dev.anywhere.app.data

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
import dev.anywhere.core.ssh.SshHcTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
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
import java.util.concurrent.atomic.AtomicLong

/**
 * Owns one independent IP host SSH -> `hc connect` lifecycle with strict epoch isolation,
 * automatic credit flow control, RTT measurement, and exponential-backoff reconnection.
 */
class HostSession(
    initialConfig: IpHostConfig,
    private val devicePrivateKeyPem: () -> String,
    private val parentScope: CoroutineScope,
    private val onStatusTransition: (hostId: String, hostLabel: String, transition: StatusTransition, client: CoreClient) -> Unit,
    private val onMachinesReady: (hostId: String, hostLabel: String, coreName: String, client: CoreClient, machines: List<MachineInfo>) -> Unit = { _, _, _, _, _ -> },
) {
    private val _snapshot = MutableStateFlow(HostRuntimeSnapshot(config = initialConfig))
    val snapshot: StateFlow<HostRuntimeSnapshot> = _snapshot.asStateFlow()

    private val epochCounter = AtomicLong(0L)
    @Volatile
    private var activeClient: CoreClient? = null
    @Volatile
    private var config: IpHostConfig = initialConfig

    private var runnerJob: Job? = null

    fun currentClient(): CoreClient? = activeClient?.takeUnless { it.isClosed }

    fun currentConfig(): IpHostConfig = config

    fun start() {
        runnerJob?.cancel()
        if (!config.enabled) {
            _snapshot.update { it.copy(phase = HostConnectionPhase.IDLE, isStale = it.terminals.isNotEmpty()) }
            return
        }
        val myEpoch = epochCounter.incrementAndGet()
        runnerJob = parentScope.launch(Dispatchers.IO) {
            runLoop(myEpoch)
        }
    }

    fun updateConfig(newConfig: IpHostConfig, reconnect: Boolean = true) {
        config = newConfig
        _snapshot.update { it.copy(config = newConfig, pendingHostKey = null, lastError = null) }
        if (reconnect) start()
    }

    fun stop() {
        epochCounter.incrementAndGet()
        runnerJob?.cancel()
        runnerJob = null
        activeClient?.close()
        activeClient = null
        _snapshot.update { it.copy(phase = HostConnectionPhase.IDLE, rttMs = null, machineRtts = emptyMap(), isStale = it.terminals.isNotEmpty()) }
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

    private suspend fun CoroutineScope.runLoop(myEpoch: Long) {
        var backoffMs = 1_500L
        while (isActive && epochCounter.get() == myEpoch) {
            val cfg = config
            if (!cfg.enabled) break

            _snapshot.update { cur ->
                cur.copy(
                    phase = if (cur.terminals.isEmpty()) HostConnectionPhase.CONNECTING else HostConnectionPhase.RECONNECTING,
                    lastError = null,
                    pendingHostKey = null,
                    isStale = cur.terminals.isNotEmpty(),
                )
            }

            var client: CoreClient? = null
            try {
                val transport = SshHcTransport.open(cfg, devicePrivateKeyPem())
                val connectedAt = System.currentTimeMillis()
                client = CoreClient.connect(transport)
                val handshakeRtt = (System.currentTimeMillis() - connectedAt).coerceAtLeast(1L)
                if (epochCounter.get() != myEpoch) {
                    client.close()
                    return
                }
                activeClient = client
                backoffMs = 1_500L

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
                onMachinesReady(cfg.id, cfg.displayTitle, client.hello.coreName, client, machines)

                // Lightweight RTT heartbeat prober (entry host every 15s + connected federated machines every 30s)
                val rttJob = parentScope.launch(Dispatchers.IO) {
                    // Initial lightweight warm-up RTT probe for connected federated machines
                    probeFederatedRtts(client, myEpoch)
                    var tick = 0
                    while (isActive && epochCounter.get() == myEpoch && !client.isClosed) {
                        delay(15_000L)
                        if (epochCounter.get() != myEpoch || client.isClosed) break
                        val entryRtt = client.probeMachineRttMs(null, timeoutMs = 7_000L)
                        if (entryRtt != null && epochCounter.get() == myEpoch) {
                            _snapshot.update { s -> s.copy(rttMs = entryRtt) }
                        }
                        tick++
                        if (tick % 2 == 0 && epochCounter.get() == myEpoch && !client.isClosed) {
                            probeFederatedRtts(client, myEpoch)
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
                                        _snapshot.update { s -> s.copy(machines = freshMachines) }
                                        val nowConnected = freshMachines.filter { it.isConnected }.map { it.name }.toSet()
                                        if ((nowConnected - prevConnected).isNotEmpty()) {
                                            onMachinesReady(cfg.id, cfg.displayTitle, client.hello.coreName, client, freshMachines)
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
                if (epochCounter.get() == myEpoch) {
                    _snapshot.update {
                        it.copy(
                            phase = HostConnectionPhase.UNTRUSTED_HOST_KEY,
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
                return // Hard pause until user explicitly trusts host key
            } catch (e: HostKeyChangedException) {
                if (epochCounter.get() == myEpoch) {
                    _snapshot.update {
                        it.copy(
                            phase = HostConnectionPhase.HOST_KEY_CHANGED,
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
                return // Hard security stop
            } catch (t: Throwable) {
                if (epochCounter.get() == myEpoch) {
                    _snapshot.update {
                        it.copy(
                            phase = HostConnectionPhase.ERROR,
                            rttMs = null,
                            lastError = t.message?.take(160) ?: "连接中断",
                            isStale = it.terminals.isNotEmpty(),
                        )
                    }
                }
            } finally {
                if (activeClient === client) activeClient = null
                runCatching { client?.close() }
            }

            if (epochCounter.get() != myEpoch) return
            delay(backoffMs)
            backoffMs = (backoffMs * 2).coerceAtMost(25_000L)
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
}
