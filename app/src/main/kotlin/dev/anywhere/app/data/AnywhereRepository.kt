package dev.anywhere.app.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import dev.anywhere.app.BuildConfig
import dev.anywhere.app.data.timeline.TerminalTimelineUi
import dev.anywhere.app.data.timeline.TimelineBrief
import dev.anywhere.app.data.timeline.TimelineEngine
import dev.anywhere.app.data.topology.ConnectPeerRequest
import dev.anywhere.app.data.topology.NativePeerEngine
import dev.anywhere.app.data.topology.RemoteNeighborSnapshot
import dev.anywhere.app.service.KeepAliveService
import dev.anywhere.app.ui.topology.TopoExternalPeer
import dev.anywhere.core.protocol.CoreClient
import dev.anywhere.core.protocol.DisplayFacts
import dev.anywhere.core.protocol.EffectiveAttention
import dev.anywhere.core.protocol.MachineInfo
import dev.anywhere.core.protocol.StatusTransition
import dev.anywhere.core.protocol.StreamEvent
import dev.anywhere.core.protocol.TerminalRecord
import dev.anywhere.core.protocol.WireLimits
import dev.anywhere.core.ssh.IpHostConfig
import dev.anywhere.core.vt.SpecialKey
import dev.anywhere.core.vt.VtEmulator
import dev.anywhere.core.vt.VtKeyEncoder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import java.util.LinkedHashMap
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Single source of truth coordinating all independent IP [HostSession]s, the Telegram-style
 * Central Dispatch state machine, Triage Radar, and the active 120Hz VT stream session.
 */
class AnywhereRepository(private val appContext: Context) {

    private val store = HostStore(appContext)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val deviceKey = store.getOrCreateDeviceKey()
    private val peerEngine = NativePeerEngine(appContext)
    private val timelineEngine = TimelineEngine(appContext)

    private val sessions = ConcurrentHashMap<String, HostSession>()
    private val sessionCollectorJobs = ConcurrentHashMap<String, Job>()
    private val seenEventKeys = ConcurrentHashMap.newKeySet<String>()
    private val msgSeq = AtomicLong(1L)

    // Remote AI summary model registry & card summary scheduler
    private data class CachedCardSummary(
        val signature: String,
        val summary: String,
        val updatedMs: Long,
    )

    private val modelsByHost = ConcurrentHashMap<String, List<RemoteModelOption>>()
    private val activeModelScans = AtomicLong(0L)
    private val draftingAgentsById = ConcurrentHashMap<String, String>()
    private val cardSummaryCache = ConcurrentHashMap<String, CachedCardSummary>()
    private val inFlightCardKeys = ConcurrentHashMap.newKeySet<String>()
    private val cardSummaryGate = Semaphore(2)
    private val dispatchSummaryGate = Semaphore(2)
    private val neighborProbeGate = Semaphore(3)
    private val persistMutex = Mutex()

    // Local-only timeline session pins & persistent AI session brief cache
    private val timelinePins = ConcurrentHashMap<String, String>()
    private val timelineBriefCache = ConcurrentHashMap<String, StoredSessionBriefDto>()
    private val timelineAiCooldownMs = ConcurrentHashMap<String, Long>()
    private val inFlightTimelineKeys = ConcurrentHashMap.newKeySet<String>()

    // 8-second Undo buffer for explicit Dispatch check-off actions
    private data class UndoRecord(
        val banner: UndoDismissBanner,
        val affectedMessageIds: List<String>,
        val hostId: String,
        val address: String,
        val prevSeenLabel: String?,
        val hadReportedTerminal: Boolean,
    )
    @Volatile
    private var lastUndoRecord: UndoRecord? = null
    private var undoExpiryJob: Job? = null

    @Volatile
    private var cachedHosts: List<IpHostConfig> = emptyList()

    private val _state = MutableStateFlow(
        AnywhereUiState(
            devicePublicKey = deviceKey.openSshPublicKey,
            deviceKeyFingerprint = deviceKey.fingerprintSha256,
        ),
    )
    val state: StateFlow<AnywhereUiState> = _state.asStateFlow()

    /** Monotonic frame generation tick for 120Hz Canvas terminal redraws without full screen recomposition. */
    private val _terminalFrameTick = MutableStateFlow(0L)
    val terminalFrameTick: StateFlow<Long> = _terminalFrameTick.asStateFlow()

    private var activeAttachJob: Job? = null
    private val activeAttachEpoch = AtomicLong(0L)
    @Volatile
    private var activeAttachClient: CoreClient? = null
    @Volatile
    private var activeAttachChannel: Int? = null
    @Volatile
    private var activeAttachDesiredCols: Int = 60
    @Volatile
    private var activeAttachDesiredRows: Int = 28

    // Lightweight 2-slot LRU cache of recently detached terminal emulators so back-and-forth
    // peeking on weak networks paints in 0ms and reattaches with a compact 400-line delta replay.
    private data class CachedTerminalView(
        val emulator: VtEmulator,
        val loadedHistoryLines: Int,
        val savedAtMs: Long,
    )
    private val terminalCacheLock = Any()
    private val recentTerminalCache = object : LinkedHashMap<String, CachedTerminalView>(4, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedTerminalView>?): Boolean {
            return size > MAX_CACHED_TERMINALS
        }
    }

    @Volatile
    private var systemNetworkAvailable: Boolean = true
    @Volatile
    private var appEnteredForeground: Boolean = false
    @Volatile
    private var lastNetworkHandle: Long = -1L
    @Volatile
    private var lastTransportMask: Int = -1

    private var updateCheckJob: Job? = null
    private var updateDownloadJob: Job? = null
    @Volatile
    private var lastUpdateCheckMs: Long = 0L

    init {
        val prefs = store.loadPrefs()
        val savedHosts = store.loadHosts()
        cachedHosts = savedHosts
        lastUpdateCheckMs = prefs.lastUpdateCheckMs
        timelinePins.putAll(prefs.timelinePins)
        timelineBriefCache.putAll(prefs.timelineBriefCache)
        _state.update {
            it.copy(
                darkTheme = prefs.darkTheme,
                terminalFontSp = prefs.terminalFontSp,
                fitPhoneOnOpen = prefs.fitPhoneOnOpen,
                selectedSummaryModelKey = prefs.selectedSummaryModelKey,
                machineProfiles = prefs.machineProfiles,
                expandedMachineIds = prefs.expandedMachineIds.toSet(),
                expandedSpaceIds = prefs.expandedSpaceIds.toSet(),
                skippedUpdateVersion = prefs.skippedUpdateVersion,
            )
        }
        registerNetworkMonitor()
        for (host in savedHosts) {
            mountSession(host)
        }
        rebuildSnapshot()

        // Clean stale update APKs and run throttled silent background check (max 1x / 6h)
        scope.launch(Dispatchers.IO) {
            UpdateManager.cleanStaleCache(appContext)
            delay(2_500L)
            val now = System.currentTimeMillis()
            if (now - lastUpdateCheckMs >= AUTO_UPDATE_INTERVAL_MS) {
                checkForUpdates(manual = false)
            }
        }
    }

    // ---- IP Host Management ----

    fun saveHost(config: IpHostConfig) {
        val normalized = config.copy(
            id = config.id.ifBlank { UUID.randomUUID().toString() },
            host = config.host.trim(),
            username = config.username.trim(),
            label = config.label.trim(),
        )
        val existing = cachedHosts.toMutableList()
        val idx = existing.indexOfFirst { it.id == normalized.id }
        if (idx >= 0) existing[idx] = normalized else existing.add(normalized)
        cachedHosts = existing
        persistHostsAsync(existing)

        val currentSession = sessions[normalized.id]
        if (currentSession != null) {
            currentSession.updateConfig(normalized, reconnect = true)
        } else {
            mountSession(normalized)
        }
        rebuildSnapshot()
    }

    fun deleteHost(hostId: String) {
        sessionCollectorJobs.remove(hostId)?.cancel()
        sessions.remove(hostId)?.stop()
        modelsByHost.remove(hostId)
        _state.update { s ->
            s.copy(
                peerCapabilityByHost = s.peerCapabilityByHost - hostId,
                peerLinksByHost = s.peerLinksByHost - hostId,
                neighborsByHost = s.neighborsByHost - hostId,
                timelineByTerminal = s.timelineByTerminal.filterKeys { !it.startsWith("$hostId::") },
            )
        }
        val updated = cachedHosts.filterNot { it.id == hostId }
        cachedHosts = updated
        persistHostsAsync(updated)
        publishDiscoveredModels()
        if (_state.value.activeTerminal?.hostId == hostId) {
            detachActiveTerminal()
        }
        rebuildSnapshot()
    }

    fun reconnectHost(hostId: String) {
        sessions[hostId]?.start()
    }

    /** Called from [dev.anywhere.app.MainActivity.onResume] when user unlocks or returns to the app. */
    fun onAppForegroundResumed() {
        val wasForeground = appEnteredForeground
        appEnteredForeground = true
        val hasNet = querySystemNetworkOnline()
        systemNetworkAvailable = hasNet
        for (session in sessions.values) {
            session.nudgeFromSystem(
                isNetworkAvailable = hasNet,
                probeLiveSocket = true,
                resetBackoff = true,
                forceProbe = false,
            )
        }
        if (hasNet) {
            ensureActiveTerminalAttached()
        }
        if (!wasForeground) {
            rebuildSnapshot()
        }
    }

    /** Called from [dev.anywhere.app.MainActivity.onStop] so no new FGS is started while backgrounded. */
    fun onAppBackgrounded() {
        appEnteredForeground = false
    }

    private fun registerNetworkMonitor() {
        runCatching {
            val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
            val activeNet = cm.activeNetwork
            systemNetworkAvailable = activeNet != null
            if (activeNet != null) {
                lastNetworkHandle = activeNet.networkHandle
                cm.getNetworkCapabilities(activeNet)?.let { lastTransportMask = transportMask(it) }
            }
            cm.registerDefaultNetworkCallback(
                object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        val handle = network.networkHandle
                        val switched = lastNetworkHandle != -1L && lastNetworkHandle != handle
                        lastNetworkHandle = handle
                        cm.getNetworkCapabilities(network)?.let { lastTransportMask = transportMask(it) }
                        systemNetworkAvailable = true
                        for (session in sessions.values) {
                            session.nudgeFromSystem(
                                isNetworkAvailable = true,
                                probeLiveSocket = true,
                                resetBackoff = true,
                                forceProbe = switched,
                            )
                        }
                        ensureActiveTerminalAttached()
                    }

                    override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                        val mask = transportMask(networkCapabilities)
                        val prevMask = lastTransportMask
                        lastTransportMask = mask
                        lastNetworkHandle = network.networkHandle
                        systemNetworkAvailable = true
                        // Detect VPN / Tailscale / Wi-Fi<->Cellular transport shifts on the same default network
                        if (prevMask != -1 && prevMask != mask) {
                            for (session in sessions.values) {
                                session.nudgeFromSystem(
                                    isNetworkAvailable = true,
                                    probeLiveSocket = true,
                                    resetBackoff = true,
                                    forceProbe = true,
                                )
                            }
                            ensureActiveTerminalAttached()
                        }
                    }

                    override fun onLost(network: Network) {
                        // On Android, Wi-Fi -> 5G often fires onAvailable(5G) BEFORE onLost(Wi-Fi).
                        // Only mark offline if no OTHER active default network currently exists.
                        val currentActive = cm.activeNetwork
                        val stillOnline = currentActive != null && currentActive != network
                        systemNetworkAvailable = stillOnline
                        if (!stillOnline) {
                            lastNetworkHandle = -1L
                            lastTransportMask = -1
                            for (session in sessions.values) {
                                session.nudgeFromSystem(
                                    isNetworkAvailable = false,
                                    probeLiveSocket = false,
                                    resetBackoff = false,
                                )
                            }
                        } else {
                            // Network fell back to another active interface -> probe sockets immediately
                            lastNetworkHandle = currentActive.networkHandle
                            cm.getNetworkCapabilities(currentActive)?.let { lastTransportMask = transportMask(it) }
                            for (session in sessions.values) {
                                session.nudgeFromSystem(
                                    isNetworkAvailable = true,
                                    probeLiveSocket = true,
                                    resetBackoff = true,
                                    forceProbe = true,
                                )
                            }
                        }
                    }
                },
            )
        }
    }

    private fun querySystemNetworkOnline(): Boolean = runCatching {
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        cm?.activeNetwork != null
    }.getOrDefault(true)

    private fun transportMask(caps: NetworkCapabilities): Int {
        var m = 0
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) m = m or 1
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) m = m or 2
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) m = m or 4
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) m = m or 8
        return m
    }

    fun trustAndReconnectHostKey(hostId: String, sha256Fingerprint: String) {
        val hosts = cachedHosts.toMutableList()
        val idx = hosts.indexOfFirst { it.id == hostId }
        if (idx < 0) return
        val updated = hosts[idx].copy(pinnedHostKeySha256 = sha256Fingerprint)
        hosts[idx] = updated
        cachedHosts = hosts
        persistHostsAsync(hosts)
        sessions[hostId]?.updateConfig(updated, reconnect = true)
        rebuildSnapshot()
    }

    fun dismissHostKeyPrompt(hostId: String) {
        sessions[hostId]?.stop()
        rebuildSnapshot()
    }

    private fun mountSession(config: IpHostConfig) {
        val session = HostSession(
            initialConfig = config,
            devicePrivateKeyPem = { deviceKey.privateKeyPkcs8Pem },
            parentScope = scope,
            onStatusTransition = { hostId, hostLabel, transition, client ->
                handleStatusTransition(hostId, hostLabel, transition, client)
            },
            onMachinesReady = { hostId, hostLabel, coreName, client, machines ->
                scanModelsForHost(hostId, hostLabel, coreName, client, machines)
            },
            onClientConnected = { hostId, _ ->
                handleHostConnected(hostId)
            },
        )
        sessions[config.id] = session
        session.nudgeFromSystem(
            isNetworkAvailable = systemNetworkAvailable,
            probeLiveSocket = false,
            resetBackoff = false,
        )
        sessionCollectorJobs[config.id] = scope.launch {
            session.snapshot.collect {
                rebuildSnapshot()
            }
        }
        if (config.enabled) session.start()
    }

    // ---- Preferences ----

    fun toggleTheme() {
        val next = !_state.value.darkTheme
        _state.update { it.copy(darkTheme = next) }
        persistPrefs()
    }

    fun setTerminalFontSp(sp: Float) {
        val clamped = sp.coerceIn(9.5f, 22f)
        _state.update { it.copy(terminalFontSp = clamped) }
        persistPrefs()
    }

    fun setFitPhoneOnOpen(enabled: Boolean) {
        _state.update { it.copy(fitPhoneOnOpen = enabled) }
        persistPrefs()
    }

    fun clearToast() {
        _state.update { it.copy(toastMessage = null) }
    }

    private fun flashToast(msg: String) {
        _state.update { it.copy(toastMessage = msg) }
        scope.launch {
            delay(2_600L)
            _state.update { if (it.toastMessage == msg) it.copy(toastMessage = null) else it }
        }
    }

    fun showToast(msg: String) {
        flashToast(msg)
    }

    fun selectDispatchTarget(globalKey: String?) {
        _state.update { s ->
            val keepQuote = globalKey != null && s.replyQuote?.globalKey == globalKey
            s.copy(
                dispatchTargetKey = globalKey,
                replyQuote = if (keepQuote) s.replyQuote else null,
            )
        }
    }

    // ---- Space Machine Profile, Expansion & On-Demand RTT Probing ----

    fun setMachineKindOverride(nodeId: String, kind: String?) {
        updateMachineProfile(nodeId) { it.copy(kind = kind) }
    }

    fun toggleMachinePinned(nodeId: String) {
        updateMachineProfile(nodeId) { prev ->
            val next = !prev.pinned
            prev.copy(pinned = next, archived = if (next) false else prev.archived)
        }
    }

    fun toggleMachineArchived(nodeId: String) {
        updateMachineProfile(nodeId) { prev ->
            val next = !prev.archived
            prev.copy(archived = next, pinned = if (next) false else prev.pinned)
        }
    }

    fun resetMachineProfile(nodeId: String) {
        _state.update { s -> s.copy(machineProfiles = s.machineProfiles - nodeId) }
        persistPrefs()
    }

    private fun updateMachineProfile(nodeId: String, transform: (MachineProfileDto) -> MachineProfileDto) {
        _state.update { s ->
            val cur = s.machineProfiles[nodeId] ?: MachineProfileDto()
            val next = transform(cur)
            val updated = if (next.isDefault) s.machineProfiles - nodeId else s.machineProfiles + (nodeId to next)
            s.copy(machineProfiles = updated)
        }
        persistPrefs()
    }

    fun toggleMachineExpanded(nodeId: String) {
        _state.update { s ->
            val next = if (nodeId in s.expandedMachineIds) s.expandedMachineIds - nodeId else s.expandedMachineIds + nodeId
            s.copy(expandedMachineIds = next)
        }
        persistPrefs()
    }

    fun toggleSpaceExpanded(spaceId: String, currentlyExpanded: Boolean) {
        _state.update { s ->
            val next = if (currentlyExpanded) s.expandedSpaceIds - spaceId else s.expandedSpaceIds + spaceId
            s.copy(expandedSpaceIds = next)
        }
        persistPrefs()
    }

    fun probeMachineRtt(hostId: String, machineName: String?) {
        val probeKey = "$hostId::${machineName ?: "_local"}"
        if (probeKey in _state.value.probingRttKeys) return
        val session = sessions[hostId] ?: return
        _state.update { it.copy(probingRttKeys = it.probingRttKeys + probeKey) }
        scope.launch(Dispatchers.IO) {
            try {
                val ms = session.probeMachineNow(machineName)
                if (ms != null) {
                    flashToast("${machineName ?: session.currentConfig().displayTitle} · ${ms}ms")
                } else {
                    flashToast("测速超时，请检查连接")
                }
            } finally {
                _state.update { it.copy(probingRttKeys = it.probingRttKeys - probeKey) }
            }
        }
    }

    private fun persistHostsAsync(hosts: List<IpHostConfig>) {
        val snapshot = hosts.toList()
        scope.launch(Dispatchers.IO) {
            persistMutex.withLock {
                store.saveHosts(snapshot)
            }
        }
    }

    private fun persistPrefs() {
        val s = _state.value
        val dto = AppPrefsDto(
            darkTheme = s.darkTheme,
            terminalFontSp = s.terminalFontSp,
            fitPhoneOnOpen = s.fitPhoneOnOpen,
            selectedSummaryModelKey = s.selectedSummaryModelKey,
            machineProfiles = s.machineProfiles,
            expandedMachineIds = s.expandedMachineIds.toList(),
            expandedSpaceIds = s.expandedSpaceIds.toList(),
            skippedUpdateVersion = s.skippedUpdateVersion,
            lastUpdateCheckMs = lastUpdateCheckMs,
            timelinePins = timelinePins.entries.take(MAX_TIMELINE_PINS).associate { it.key to it.value },
            timelineBriefCache = timelineBriefCache.entries
                .sortedByDescending { it.value.updatedMs }
                .take(MAX_TIMELINE_BRIEF_CACHE)
                .associate { it.key to it.value },
        )
        scope.launch(Dispatchers.IO) {
            persistMutex.withLock {
                store.savePrefs(dto)
            }
        }
    }

    // ---- GitHub Releases OTA Auto-Update ----

    fun checkForUpdates(manual: Boolean) {
        val curState = _state.value.updateState
        if (curState is UpdateUiState.Downloading) {
            if (manual) _state.update { it.copy(updateDialogOpen = true) }
            return
        }
        if (curState is UpdateUiState.ReadyToInstall && manual) {
            _state.update { it.copy(updateDialogOpen = true) }
            return
        }
        if (updateCheckJob?.isActive == true) {
            if (manual) _state.update { it.copy(updateDialogOpen = true) }
            return
        }

        updateCheckJob = scope.launch(Dispatchers.IO) {
            if (manual) {
                _state.update { it.copy(updateState = UpdateUiState.Checking) }
            }
            val result = UpdateManager.fetchLatestManifest()
            val now = System.currentTimeMillis()
            lastUpdateCheckMs = now
            persistPrefs()

            result.onSuccess { manifest ->
                if (UpdateManager.isNewerRelease(manifest)) {
                    _state.update { s ->
                        val nextSkipped = if (manual && s.skippedUpdateVersion == manifest.versionName) "" else s.skippedUpdateVersion
                        s.copy(
                            updateState = UpdateUiState.Available(manifest),
                            skippedUpdateVersion = nextSkipped,
                            updateBannerDismissed = false,
                            updateDialogOpen = if (manual) true else s.updateDialogOpen,
                        )
                    }
                    if (manual) persistPrefs()
                } else {
                    _state.update { it.copy(updateState = UpdateUiState.UpToDate(now)) }
                    if (manual) {
                        flashToast("当前已是最新版本 v${BuildConfig.VERSION_NAME}")
                    }
                }
            }.onFailure { err ->
                if (manual) {
                    val msg = err.message?.takeIf { it.isNotBlank() } ?: "无法连接到 GitHub Release"
                    _state.update { it.copy(updateState = UpdateUiState.Error(msg)) }
                    flashToast("检查更新失败：$msg")
                }
            }
        }
    }

    fun openUpdateDialog() {
        val cur = _state.value.updateState
        if (cur.activeManifest != null) {
            _state.update { it.copy(updateDialogOpen = true) }
        } else {
            checkForUpdates(manual = true)
        }
    }

    fun dismissUpdateDialog() {
        _state.update { it.copy(updateDialogOpen = false) }
    }

    fun dismissUpdateBanner() {
        _state.update { it.copy(updateBannerDismissed = true) }
    }

    fun skipUpdateVersion(versionName: String) {
        _state.update {
            it.copy(
                skippedUpdateVersion = versionName,
                updateDialogOpen = false,
                updateBannerDismissed = true,
            )
        }
        persistPrefs()
        flashToast("已忽略 v${versionName.removePrefix("v")}")
    }

    fun downloadAndInstallUpdate() {
        val manifest = _state.value.updateState.activeManifest ?: return
        if (updateDownloadJob?.isActive == true) return
        updateDownloadJob = scope.launch(Dispatchers.IO) {
            _state.update {
                it.copy(
                    updateState = UpdateUiState.Downloading(
                        manifest = manifest,
                        progress = 0f,
                        downloadedBytes = 0L,
                        totalBytes = manifest.sizeBytes,
                    ),
                    updateDialogOpen = true,
                )
            }
            runCatching {
                UpdateManager.downloadVerifiedApk(appContext, manifest) { progress, downloaded, total ->
                    _state.update { s ->
                        if (s.updateState is UpdateUiState.Downloading) {
                            s.copy(
                                updateState = UpdateUiState.Downloading(
                                    manifest = manifest,
                                    progress = progress,
                                    downloadedBytes = downloaded,
                                    totalBytes = total,
                                ),
                            )
                        } else {
                            s
                        }
                    }
                }
            }.onSuccess { apkFile ->
                _state.update {
                    it.copy(
                        updateState = UpdateUiState.ReadyToInstall(manifest, apkFile.absolutePath),
                        updateDialogOpen = true,
                    )
                }
                installDownloadedUpdate()
            }.onFailure { err ->
                if (err is CancellationException) {
                    _state.update { it.copy(updateState = UpdateUiState.Available(manifest)) }
                } else {
                    val msg = err.message?.takeIf { it.isNotBlank() } ?: "下载失败"
                    _state.update { it.copy(updateState = UpdateUiState.Error(msg, manifest)) }
                }
            }
        }
    }

    fun cancelUpdateDownload() {
        updateDownloadJob?.cancel()
        updateDownloadJob = null
    }

    fun installDownloadedUpdate() {
        val ready = _state.value.updateState as? UpdateUiState.ReadyToInstall ?: return
        val file = java.io.File(ready.apkPath)
        when (UpdateManager.launchApkInstaller(appContext, file)) {
            InstallLaunchResult.LAUNCHED -> Unit
            InstallLaunchResult.NEEDS_PERMISSION -> {
                flashToast("请先开启「允许安装应用」权限，返回后点「安装更新」")
            }
            InstallLaunchResult.FAILED -> {
                _state.update { it.copy(updateState = UpdateUiState.Error("无法拉起系统安装器，请重试", ready.manifest)) }
            }
        }
    }

    // ---- Remote Summary Model Discovery & Radar Card Summaries ----

    fun selectSummaryModel(modelKey: String) {
        val target = _state.value.discoveredModels.find { it.key == modelKey } ?: return
        _state.update { it.copy(selectedSummaryModelKey = modelKey) }
        persistPrefs()
        flashToast("摘要模型：${target.displayName} · ${target.sourceLabel}")
        ensureRadarSummaries(force = false)
    }

    fun rescanSummaryModels(showToast: Boolean = true) {
        val onlineSessions = sessions.entries.mapNotNull { (hostId, session) ->
            val client = session.currentClient() ?: return@mapNotNull null
            val snap = session.snapshot.value
            Triple(hostId, snap, client)
        }
        if (onlineSessions.isEmpty()) {
            if (showToast) flashToast("暂无已连接的设备可扫描")
            return
        }
        scope.launch(Dispatchers.IO) {
            beginModelScan()
            try {
                coroutineScope {
                    onlineSessions.map { (hostId, snap, client) ->
                        async {
                            val found = SummaryEngine.scanHostModels(
                                hostId = hostId,
                                hostLabel = snap.config.displayTitle,
                                coreName = snap.coreName,
                                client = client,
                                connectedMachines = snap.machines,
                            )
                            modelsByHost[hostId] = found
                        }
                    }.awaitAll()
                }
                publishDiscoveredModels()
                if (showToast) {
                    val count = _state.value.discoveredModels.size
                    val devices = _state.value.discoveredModels.map { "${it.sourceHostId}:${it.sourceLabel}" }.distinct().size
                    flashToast(if (count > 0) "已从 $devices 台设备扫描到 $count 个模型" else "未在已连设备找到 models.json")
                }
                ensureRadarSummaries(force = false)
            } finally {
                endModelScan()
            }
        }
    }

    fun refreshAllSummaries() {
        val livePair = resolveLiveSummaryModel()
        if (livePair == null) {
            flashToast("尚未发现可用摘要模型，正在扫描设备…")
            rescanSummaryModels(showToast = true)
            return
        }
        cardSummaryCache.clear()
        flashToast("正在使用 ${livePair.second.displayName} 刷新摘要…")
        ensureRadarSummaries(force = true)
    }

    fun ensureRadarSummaries(force: Boolean = false) {
        if (resolveLiveSummaryModel() == null) return
        val stateSnap = _state.value
        val byKey = stateSnap.terminals.associateBy { it.globalKey }
        val prioritized = LinkedHashMap<String, UnifiedTerminal>()
        for (t in stateSnap.terminals) {
            if (!t.record.isLive) continue
            if (t.attention == EffectiveAttention.BLOCKED ||
                t.attention == EffectiveAttention.ERROR ||
                t.attention == EffectiveAttention.DONE ||
                t.attention == EffectiveAttention.WORKING
            ) {
                prioritized[t.globalKey] = t
            }
        }
        for (rk in stateSnap.recentKeys) {
            val t = byKey[rk] ?: continue
            if (t.record.isLive) prioritized.putIfAbsent(t.globalKey, t)
        }
        val targets = prioritized.values.take(MAX_RADAR_SUMMARIES)
        if (targets.isEmpty()) return

        val now = System.currentTimeMillis()
        for (term in targets) {
            val sig = "${term.attention.name}:${term.record.turn}"
            val cached = cardSummaryCache[term.globalKey]
            val fresh = if (force || cached == null || cached.signature != sig) {
                false
            } else if (term.attention == EffectiveAttention.WORKING) {
                (now - cached.updatedMs) < WORKING_SUMMARY_COOLDOWN_MS
            } else {
                true
            }
            if (fresh) continue
            if (!inFlightCardKeys.add(term.globalKey)) continue

            scope.launch(Dispatchers.IO) {
                try {
                    cardSummaryGate.withPermit {
                        val termClient = sessions[term.hostId]?.currentClient() ?: return@withPermit
                        val (summaryClient, model) = resolveLiveSummaryModel() ?: return@withPermit
                        val rawScreen = runCatching { termClient.readTerminal(term.record.address, lines = 30).text }.getOrNull()
                        val cleaned = cleanScreenLines(rawScreen)
                        if (cleaned.isEmpty()) return@withPermit
                        val statusWord = term.record.status?.state ?: term.attention.name.lowercase()
                        val res = SummaryEngine.summarize(
                            client = summaryClient,
                            model = model,
                            status = statusWord,
                            title = term.displayName,
                            screen = cleaned.takeLast(30).joinToString("\n"),
                            mode = SummaryMode.CARD,
                        )
                        if (res.isSuccess) {
                            cardSummaryCache[term.globalKey] = CachedCardSummary(
                                signature = sig,
                                summary = res.summary,
                                updatedMs = System.currentTimeMillis(),
                            )
                            _state.update { s ->
                                s.copy(cardSummaries = s.cardSummaries + (term.globalKey to res.summary))
                            }
                        }
                    }
                } finally {
                    inFlightCardKeys.remove(term.globalKey)
                }
            }
        }
    }

    private fun scanModelsForHost(
        hostId: String,
        hostLabel: String,
        coreName: String,
        client: CoreClient,
        machines: List<MachineInfo>,
    ) {
        scope.launch(Dispatchers.IO) {
            beginModelScan()
            try {
                val found = SummaryEngine.scanHostModels(
                    hostId = hostId,
                    hostLabel = hostLabel,
                    coreName = coreName,
                    client = client,
                    connectedMachines = machines,
                )
                modelsByHost[hostId] = found
                publishDiscoveredModels()
                // Cold-start / reconnect hydration: surface any already-waiting (blocked/error/done)
                // terminals straight into Central Dispatch with AI summaries!
                hydratePendingTerminalsForHost(hostId, hostLabel, client)
                if (found.isNotEmpty()) {
                    ensureRadarSummaries(force = false)
                }
                // Silently inspect entry hub capability, existing reverse links (zero hub spawn), & 1st-hop neighbors
                refreshTopologyHost(hostId, forceNeighbors = false)
            } finally {
                endModelScan()
            }
        }
    }

    private fun beginModelScan() {
        activeModelScans.incrementAndGet()
        _state.update { it.copy(scanningModels = true) }
    }

    private fun endModelScan() {
        val remaining = activeModelScans.decrementAndGet().coerceAtLeast(0L)
        if (remaining == 0L) {
            _state.update { it.copy(scanningModels = false, lastModelScanMs = System.currentTimeMillis()) }
        }
    }

    private fun publishDiscoveredModels() {
        val orderedHostIds = cachedHosts.map { it.id }
        val merged = buildList {
            for (hid in orderedHostIds) {
                modelsByHost[hid]?.let { addAll(it) }
            }
            for ((hid, list) in modelsByHost) {
                if (hid !in orderedHostIds) addAll(list)
            }
        }
        _state.update { it.copy(discoveredModels = merged) }
    }

    private fun resolveLiveSummaryModel(): Pair<CoreClient, RemoteModelOption>? {
        val snap = _state.value
        val onlineModels = snap.discoveredModels.filter { opt ->
            val session = sessions[opt.sourceHostId] ?: return@filter false
            val client = session.currentClient() ?: return@filter false
            if (client.isClosed) return@filter false
            if (opt.sourceMachine == null) {
                true
            } else {
                session.snapshot.value.machines.any { it.name == opt.sourceMachine && it.isConnected }
            }
        }
        val picked = SummaryEngine.pickDefaultModel(onlineModels, snap.selectedSummaryModelKey) ?: return null
        val client = sessions[picked.sourceHostId]?.currentClient() ?: return null
        return client to picked
    }

    private fun publishDraftingAgents() {
        val names = draftingAgentsById.values.distinct()
        _state.update { it.copy(draftingAgents = names) }
    }

    // ---- State Aggregation ----

    private fun rebuildSnapshot() {
        val allHosts = cachedHosts.mapNotNull { cfg -> sessions[cfg.id]?.snapshot?.value }

        val unified = buildList {
            for (h in allHosts) {
                val spaceLookup = buildSpaceLookup(h)
                for (rec in h.terminals) {
                    if (!rec.isLive) continue
                    val info = spaceLookup[rec.address]
                    val spName = info?.first ?: rec.labels["where"].orEmpty()
                    val spFolder = info?.second?.takeIf { it.isNotBlank() } ?: rec.effectiveCwd
                    val tbName = info?.third.orEmpty()
                    add(
                        UnifiedTerminal(
                            hostId = h.config.id,
                            hostLabel = h.config.displayTitle,
                            hostEndpoint = h.config.endpointLabel,
                            record = rec,
                            spaceName = spName.ifBlank {
                                rec.effectiveCwd.trimEnd('/').substringAfterLast('/').takeIf { it.isNotBlank() && it != "~" }.orEmpty()
                            },
                            spaceFolder = spFolder,
                            tabName = tbName,
                            isStale = h.isStale,
                        ),
                    )
                }
            }
        }.sortedWith(
            compareBy<UnifiedTerminal> { it.attention.rank }
                .thenByDescending { it.record.lastActivityMs },
        )

        _state.update { cur ->
            val liveByKey = unified.associateBy { it.globalKey }

            // Reverse cross-device sync (Desktop -> Phone):
            // If an agent was handled on Mac (`herdr.seen >= sourceTurn` -> IDLE) or resumed WORKING,
            // auto-resolve its pending bubbles seamlessly so mobile never shows stale phantom alerts!
            val syncedMessages = cur.messages.map { m ->
                if (m.role != DispatchRole.AGENT || m.isResolved) {
                    m
                } else {
                    val live = liveByKey[m.globalKey]
                    val att = live?.attention
                    val seenTurn = live?.record?.labels?.get("herdr.seen")?.toLongOrNull()
                    val resumedWorking = att == EffectiveAttention.WORKING
                    val markedSeenOnOtherDevice = !m.manuallyReopened &&
                        att == EffectiveAttention.IDLE &&
                        seenTurn != null &&
                        seenTurn >= m.sourceTurn
                    if (resumedWorking || markedSeenOnOtherDevice) {
                        m.copy(isResolved = true)
                    } else {
                        m
                    }
                }
            }

            // Reconcile optimistic Pin overrides once herdr-core echoes back matching label state
            val cleanedPins = if (cur.optimisticPins.isEmpty()) {
                cur.optimisticPins
            } else {
                cur.optimisticPins.filter { (key, desired) ->
                    val live = liveByKey[key]
                    live != null && live.record.isPinned != desired
                }
            }

            val updatedActive = cur.activeTerminal?.let { act ->
                val hostSnap = allHosts.find { it.config.id == act.hostId }
                val hostHardPaused = sessions[act.hostId]?.isHardPaused() == true
                val live = liveByKey[act.globalKey]
                var nextAct = if (live != null) {
                    // In Desktop Wide mode, mirror desktop resizes cleanly into the local VT grid
                    if (!act.fitPhoneMode && live.record.cols > 1 && live.record.rows > 1) {
                        val (curC, curR, _) = act.emulator.metrics()
                        if (curC != live.record.cols || curR != live.record.rows) {
                            _terminalFrameTick.value = act.emulator.resize(live.record.cols, live.record.rows)
                        }
                    }
                    act.copy(
                        title = live.displayName,
                        subtitle = live.locationLabel,
                        statusWord = live.record.status?.state,
                        blockKind = live.record.status?.kind,
                    )
                } else {
                    act
                }
                if (hostHardPaused && !nextAct.isConnected && nextAct.isConnecting) {
                    nextAct = nextAct.copy(
                        isConnecting = false,
                        errorMessage = hostSnap?.lastError?.takeIf { it.isNotBlank() } ?: "节点认证或配置异常，请检查后重连",
                    )
                }
                nextAct
            }
            cur.copy(
                hosts = allHosts,
                terminals = unified,
                messages = syncedMessages,
                optimisticPins = cleanedPins,
                activeTerminal = updatedActive,
            )
        }

        val snap = _state.value
        val liveOnline = allHosts.count { it.phase == HostConnectionPhase.CONNECTED }
        // Only keep FGS alive for nodes that are actively reconnecting after prior connection (not cold-start unverified hosts)
        val activeReconnecting = allHosts.count { host ->
            host.config.enabled &&
                sessions[host.config.id]?.isHardPaused() != true &&
                (host.phase == HostConnectionPhase.RECONNECTING ||
                    (host.phase == HostConnectionPhase.ERROR && host.terminals.isNotEmpty()))
        }
        KeepAliveService.sync(
            context = appContext,
            onlineCount = liveOnline,
            reconnectingCount = activeReconnecting,
            pendingCount = snap.unifiedPendingCount,
            allowStartForeground = appEnteredForeground,
        )
    }

    private fun buildSpaceLookup(host: HostRuntimeSnapshot): Map<String, Triple<String, String, String>> {
        val map = HashMap<String, Triple<String, String, String>>()
        for ((_, doc) in host.docsByMachine) {
            for (sp in doc.spaces) {
                val spLabel = sp.displayName
                val spFolder = sp.folder
                for (tb in sp.tabs) {
                    for (addr in tb.terminalAddresses) {
                        map[addr] = Triple(spLabel, spFolder, tb.name)
                    }
                }
            }
        }
        return map
    }

    // ---- Central Dispatch (Telegram-Grade Group Chat State Machine) ----

    private fun handleStatusTransition(
        hostId: String,
        hostLabel: String,
        transition: StatusTransition,
        client: CoreClient,
    ) {
        val rec = transition.current
        if (!rec.isLive) return
        val attention = rec.effectiveAttention()
        val globalKey = "$hostId::${rec.address}"

        // If an agent resumed working in its terminal, any prior pending bubbles from it are naturally resolved!
        if (attention == EffectiveAttention.WORKING) {
            _state.update { s ->
                s.copy(
                    messages = s.messages.map { m ->
                        if (m.role == DispatchRole.AGENT && m.globalKey == globalKey && !m.isResolved) {
                            m.copy(isResolved = true)
                        } else {
                            m
                        }
                    },
                )
            }
            return
        }

        if (attention != EffectiveAttention.BLOCKED &&
            attention != EffectiveAttention.ERROR &&
            attention != EffectiveAttention.DONE
        ) {
            return
        }

        enqueueAgentReport(hostId, hostLabel, rec, client)
    }

    private fun hydratePendingTerminalsForHost(hostId: String, hostLabel: String, client: CoreClient) {
        val snap = sessions[hostId]?.snapshot?.value ?: return
        val pending = snap.terminals
            .filter { rec ->
                rec.isLive && when (rec.effectiveAttention()) {
                    EffectiveAttention.BLOCKED, EffectiveAttention.ERROR, EffectiveAttention.DONE -> true
                    else -> false
                }
            }
            .sortedBy { it.lastActivityMs } // oldest -> newest so latest waits at the foot of chat
        for (rec in pending) {
            enqueueAgentReport(hostId, hostLabel, rec, client)
        }
    }

    private fun enqueueAgentReport(
        hostId: String,
        hostLabel: String,
        rec: TerminalRecord,
        client: CoreClient,
    ) {
        val attention = rec.effectiveAttention()
        val globalKey = "$hostId::${rec.address}"
        val word = rec.status?.state ?: attention.name.lowercase()
        val dedupKey = "$globalKey::${rec.turn}::$word"
        if (!seenEventKeys.add(dedupKey)) return

        val draftId = "draft-${msgSeq.getAndIncrement()}"
        draftingAgentsById[draftId] = rec.displayTitle
        publishDraftingAgents()

        scope.launch(Dispatchers.IO) {
            try {
                dispatchSummaryGate.withPermit {
                    // Pull 40 clean lines for AI summary + 16-line collapsible `原屏`
                    val screenText = runCatching { client.readTerminal(rec.address, lines = 40).text }.getOrNull()
                    val cleanedLines = cleanScreenLines(screenText)
                    val isBlocked = attention == EffectiveAttention.BLOCKED || attention == EffectiveAttention.ERROR

                    // Summary-First Delivery: wait for remote AI summary on model-owning host before notifying chat
                    val summaryPair = resolveLiveSummaryModel()
                    val aiResult = if (summaryPair != null && cleanedLines.isNotEmpty()) {
                        SummaryEngine.summarize(
                            client = summaryPair.first,
                            model = summaryPair.second,
                            status = word,
                            title = rec.displayTitle,
                            screen = cleanedLines.takeLast(40).joinToString("\n"),
                            mode = SummaryMode.CHAT,
                        )
                    } else {
                        null
                    }

                    // If the agent already resumed working or was marked seen on another device while summarizing, skip phantom alert!
                    val latestTerm = _state.value.terminals.find { it.globalKey == globalKey }
                    val latestAttention = latestTerm?.attention
                    if (latestAttention == EffectiveAttention.WORKING || latestAttention == EffectiveAttention.IDLE) {
                        return@withPermit
                    }

                    val reportText = aiResult?.takeIf { it.isSuccess }?.summary
                        ?: buildConciseReport(rec, cleanedLines, word)
                    // Hard safety floor: blocked/error is ALWAYS action-required; AI [FYI] only trusted on clean done
                    val isAction = when {
                        isBlocked -> true
                        aiResult != null && aiResult.isSuccess -> aiResult.kind != ChatSummaryKind.FYI
                        else -> !looksPureFyi(reportText)
                    }

                    val msg = DispatchMessage(
                        id = "ag-${msgSeq.getAndIncrement()}-${System.currentTimeMillis()}",
                        role = DispatchRole.AGENT,
                        hostId = hostId,
                        address = rec.address,
                        globalKey = globalKey,
                        senderName = rec.displayTitle,
                        locationLabel = latestTerm?.locationLabel ?: listOfNotNull(rec.machinePrefix ?: hostLabel, rec.labels["where"]).joinToString(" · "),
                        programName = rec.programName,
                        text = reportText,
                        statusWord = word,
                        blockKind = rec.status?.kind,
                        isActionRequired = isAction,
                        isResolved = false,
                        sourceTurn = rec.turn,
                        createdMs = System.currentTimeMillis(),
                        screenPreview = cleanedLines.takeLast(16).joinToString("\n").takeIf { it.isNotBlank() },
                    )
                    _state.update { s ->
                        s.copy(messages = (s.messages + msg).takeLast(MAX_MESSAGES))
                    }
                    recordRecent(globalKey)
                    rebuildSnapshot()
                    ensureRadarSummaries(force = false)
                }
            } finally {
                draftingAgentsById.remove(draftId)
                publishDraftingAgents()
            }
        }
    }

    fun setReplyQuote(msg: DispatchMessage?) {
        _state.update {
            it.copy(
                dispatchTargetKey = msg?.globalKey,
                replyQuote = msg?.let { m ->
                    ReplyQuote(
                        messageId = m.id,
                        globalKey = m.globalKey,
                        hostId = m.hostId,
                        address = m.address,
                        senderName = m.senderName,
                        previewText = m.text.take(72),
                    )
                },
            )
        }
    }

    fun toggleMessageResolved(messageId: String) {
        val target = _state.value.messages.find { it.id == messageId && it.role == DispatchRole.AGENT } ?: return
        val nextResolved = !target.isResolved
        val term = _state.value.terminals.find { it.globalKey == target.globalKey }
        val prevSeen = term?.record?.labels?.get("herdr.seen")
        _state.update { s ->
            s.copy(
                messages = s.messages.map { m ->
                    if (m.id == messageId && m.role == DispatchRole.AGENT) {
                        m.copy(
                            isResolved = nextResolved,
                            resolvedByReply = false,
                            manuallyReopened = !nextResolved,
                        )
                    } else {
                        m
                    }
                },
            )
        }
        // Sync cross-device `herdr.seen=<turn>` when user explicitly checks off on phone!
        if (nextResolved) {
            term?.let { markTerminalSeen(it) }
            recordRecent(target.globalKey)
            armUndoDismiss(
                label = target.senderName,
                globalKey = target.globalKey,
                messageId = messageId,
                affectedMessageIds = listOf(messageId),
                hostId = target.hostId,
                address = target.address,
                prevSeenLabel = prevSeen,
                hadReportedTerminal = term?.record?.reported == true,
            )
        }
        rebuildSnapshot()
    }

    /**
     * Resolves a pending terminal directly from the Live Focus Sheet:
     * resolves any active Dispatch bubbles for it AND writes `herdr.seen=<turn>` back to `hc`.
     */
    fun resolveTerminalPending(globalKey: String) {
        val term = _state.value.terminals.find { it.globalKey == globalKey }
        val affectedIds = _state.value.messages
            .filter { it.role == DispatchRole.AGENT && it.globalKey == globalKey && !it.isResolved }
            .map { it.id }
        val prevSeen = term?.record?.labels?.get("herdr.seen")
        _state.update { s ->
            s.copy(
                messages = s.messages.map { m ->
                    if (m.role == DispatchRole.AGENT && m.globalKey == globalKey && !m.isResolved) {
                        m.copy(isResolved = true, resolvedByReply = false, manuallyReopened = false)
                    } else {
                        m
                    }
                },
            )
        }
        if (term != null) {
            markTerminalSeen(term)
            recordRecent(globalKey)
            armUndoDismiss(
                label = term.displayName,
                globalKey = globalKey,
                messageId = affectedIds.lastOrNull(),
                affectedMessageIds = affectedIds,
                hostId = term.hostId,
                address = term.record.address,
                prevSeenLabel = prevSeen,
                hadReportedTerminal = term.record.reported,
            )
        }
        rebuildSnapshot()
    }

    private fun armUndoDismiss(
        label: String,
        globalKey: String,
        messageId: String?,
        affectedMessageIds: List<String>,
        hostId: String,
        address: String,
        prevSeenLabel: String?,
        hadReportedTerminal: Boolean,
    ) {
        undoExpiryJob?.cancel()
        val id = "undo-${msgSeq.getAndIncrement()}"
        val banner = UndoDismissBanner(
            id = id,
            label = label,
            globalKey = globalKey,
            messageId = messageId,
            expiresAtMs = System.currentTimeMillis() + UNDO_DISMISS_WINDOW_MS,
        )
        lastUndoRecord = UndoRecord(
            banner = banner,
            affectedMessageIds = affectedMessageIds,
            hostId = hostId,
            address = address,
            prevSeenLabel = prevSeenLabel,
            hadReportedTerminal = hadReportedTerminal,
        )
        _state.update { it.copy(pendingUndoDismiss = banner) }
        undoExpiryJob = scope.launch {
            delay(UNDO_DISMISS_WINDOW_MS)
            if (lastUndoRecord?.banner?.id == id) {
                lastUndoRecord = null
                _state.update { s ->
                    if (s.pendingUndoDismiss?.id == id) s.copy(pendingUndoDismiss = null) else s
                }
            }
        }
    }

    fun undoLastDismiss() {
        undoExpiryJob?.cancel()
        val rec = lastUndoRecord ?: run {
            _state.update { it.copy(pendingUndoDismiss = null) }
            return
        }
        lastUndoRecord = null
        val restoreIds = rec.affectedMessageIds.toSet()
        _state.update { s ->
            s.copy(
                pendingUndoDismiss = null,
                messages = if (restoreIds.isNotEmpty()) {
                    s.messages.map { m ->
                        if (m.id in restoreIds && m.role == DispatchRole.AGENT) {
                            m.copy(isResolved = false, resolvedByReply = false, manuallyReopened = true)
                        } else {
                            m
                        }
                    }
                } else {
                    s.messages
                },
            )
        }
        if (rec.hadReportedTerminal) {
            scope.launch(Dispatchers.IO) {
                val client = sessions[rec.hostId]?.currentClient() ?: return@launch
                runCatching {
                    client.setLabels(rec.address, mapOf("herdr.seen" to (rec.prevSeenLabel ?: "")))
                }
            }
        }
        rebuildSnapshot()
    }

    /**
     * Cross-device Pin toggle writing `herdr.pinned=1` / `""` to `herdr-core` with 0ms optimistic UI,
     * staying 100% compatible with Anytime desktop sidebar Pins.
     */
    fun togglePinTerminal(globalKey: String) {
        val snap = _state.value
        val term = snap.terminals.find { it.globalKey == globalKey } ?: return
        val nextPinned = !snap.isTerminalPinned(term)
        _state.update { s -> s.copy(optimisticPins = s.optimisticPins + (globalKey to nextPinned)) }
        scope.launch(Dispatchers.IO) {
            val client = sessions[term.hostId]?.currentClient()
            val ok = if (client != null) {
                runCatching {
                    client.setLabels(term.record.address, mapOf("herdr.pinned" to if (nextPinned) "1" else ""))
                }.isSuccess
            } else {
                false
            }
            if (!ok) {
                _state.update { s -> s.copy(optimisticPins = s.optimisticPins - globalKey) }
                flashToast("置顶同步失败，请检查设备连接")
            }
        }
    }

    fun promoteFyiToAction(messageId: String) {
        _state.update { s ->
            s.copy(
                messages = s.messages.map { m ->
                    if (m.id == messageId && m.role == DispatchRole.AGENT) {
                        m.copy(isActionRequired = true, isResolved = false)
                    } else {
                        m
                    }
                },
            )
        }
        rebuildSnapshot()
    }

    /** Pure browsing: expanding `原屏` NEVER alters message pending/resolved state! */
    fun toggleScreenPreview(messageId: String) {
        val target = _state.value.messages.find { it.id == messageId } ?: return
        val nextExpanded = !target.screenExpanded
        val needFetch = nextExpanded && target.screenPreview.isNullOrBlank()
        _state.update { s ->
            s.copy(
                messages = s.messages.map { m ->
                    if (m.id == messageId) m.copy(screenExpanded = nextExpanded, screenLoading = needFetch) else m
                },
            )
        }
        if (needFetch) {
            scope.launch(Dispatchers.IO) {
                val client = sessions[target.hostId]?.currentClient()
                val text = if (client != null) {
                    runCatching { client.readTerminal(target.address, lines = 16).text }
                        .map { cleanScreenLines(it).takeLast(16).joinToString("\n") }
                        .getOrElse { "(读取失败: ${it.message})" }
                } else {
                    "(节点未连接)"
                }
                _state.update { s ->
                    s.copy(
                        messages = s.messages.map { m ->
                            if (m.id == messageId) {
                                m.copy(screenPreview = text.ifBlank { "(无屏幕输出)" }, screenLoading = false)
                            } else {
                                m
                            }
                        },
                    )
                }
            }
        }
    }

    fun clearMessages() {
        _state.update { it.copy(messages = emptyList(), replyQuote = null) }
        rebuildSnapshot()
    }

    /**
     * 0ms optimistic `@Agent` dispatch reply:
     * - Immediately appends user bubble and marks target's pending bubbles as resolved
     * - Sends at-most-once via `terminal.send` (force=true when blocked)
     * - Cleanly rolls back resolution state on delivery failure
     */
    fun sendDispatchReply(target: UnifiedTerminal, rawBody: String) {
        val body = rawBody.trim()
        if (body.isEmpty()) return
        val quote = _state.value.replyQuote
        val userMsgId = "usr-${msgSeq.getAndIncrement()}-${System.currentTimeMillis()}"

        // Snapshot prior resolved states for clean failure rollback
        val rollbackMap = _state.value.messages
            .filter { it.role == DispatchRole.AGENT && it.globalKey == target.globalKey && !it.isResolved }
            .associate { it.id to (it.isResolved to it.resolvedByReply) }

        val userMsg = DispatchMessage(
            id = userMsgId,
            role = DispatchRole.USER,
            hostId = target.hostId,
            address = target.record.address,
            globalKey = target.globalKey,
            senderName = "我",
            locationLabel = "",
            programName = "user",
            text = body,
            quoteName = quote?.senderName,
            quoteText = quote?.previewText,
            deliveryState = DeliveryState.SENDING,
            targetNames = listOf(target.displayName),
            createdMs = System.currentTimeMillis(),
        )

        _state.update { s ->
            val resolvedMsgs = s.messages.map { m ->
                if (m.id in rollbackMap || (quote != null && m.id == quote.messageId)) {
                    m.copy(isResolved = true, resolvedByReply = true)
                } else {
                    m
                }
            }
            s.copy(
                messages = (resolvedMsgs + userMsg).takeLast(MAX_MESSAGES),
                replyQuote = null,
            )
        }
        recordRecent(target.globalKey)

        scope.launch(Dispatchers.IO) {
            val client = sessions[target.hostId]?.currentClient()
            val sendRes = if (client == null) {
                Result.failure(IllegalStateException("节点未连接"))
            } else {
                val force = target.attention == EffectiveAttention.BLOCKED || target.attention == EffectiveAttention.ERROR
                runCatching { client.sendText(target.record.address, body, force = force) }
            }

            if (sendRes.isSuccess) {
                // Replying means handled: sync `herdr.seen=<turn>` across desktop & phone!
                markTerminalSeen(target)
                _state.update { s ->
                    s.copy(
                        messages = s.messages.map { m ->
                            if (m.id == userMsgId) m.copy(deliveryState = DeliveryState.SENT) else m
                        },
                    )
                }
            } else {
                val errMsg = sendRes.exceptionOrNull()?.message ?: "发送失败"
                _state.update { s ->
                    s.copy(
                        messages = s.messages.map { m ->
                            when {
                                m.id == userMsgId -> m.copy(deliveryState = DeliveryState.FAILED, errorText = errMsg)
                                m.id in rollbackMap -> {
                                    val (prevRes, prevRep) = rollbackMap.getValue(m.id)
                                    m.copy(isResolved = prevRes, resolvedByReply = prevRep)
                                }
                                else -> m
                            }
                        },
                    )
                }
                flashToast("发送失败：$errMsg")
            }
            rebuildSnapshot()
        }
    }

    // ---- Live 120Hz Interactive Terminal Controller ----

    fun openTerminal(globalKey: String, cols: Int = 60, rows: Int = 28) {
        val term = _state.value.terminals.find { it.globalKey == globalKey } ?: return
        detachActiveTerminal()
        recordRecent(globalKey)

        val fitMode = _state.value.fitPhoneOnOpen
        val initCols = if (fitMode) cols.coerceIn(30, 200) else term.record.cols.coerceIn(40, 240)
        val initRows = if (fitMode) rows.coerceIn(12, 90) else term.record.rows.coerceIn(16, 120)
        activeAttachDesiredCols = initCols
        activeAttachDesiredRows = initRows

        val cached = synchronized(terminalCacheLock) { recentTerminalCache.remove(globalKey) }
        val hasWarmCache = cached != null &&
            (System.currentTimeMillis() - cached.savedAtMs) <= TERMINAL_CACHE_TTL_MS
        val emulator = if (hasWarmCache) {
            cached!!.emulator.also {
                val (c, r, _) = it.metrics()
                if (fitMode && (c != initCols || r != initRows)) {
                    it.resize(initCols, initRows)
                }
            }
        } else {
            VtEmulator(initialCols = initCols, initialRows = initRows)
        }
        val historyLines = if (hasWarmCache) REATTACH_HISTORY_LINES else INITIAL_ATTACH_HISTORY_LINES

        _state.update {
            it.copy(
                activeTerminal = ActiveTerminalUi(
                    globalKey = globalKey,
                    hostId = term.hostId,
                    address = term.record.address,
                    title = term.displayName,
                    subtitle = term.locationLabel,
                    statusWord = term.record.status?.state,
                    blockKind = term.record.status?.kind,
                    emulator = emulator,
                    isConnected = false,
                    isConnecting = true,
                    fitPhoneMode = fitMode,
                    loadedHistoryLines = historyLines,
                    canLoadMoreHistory = historyLines < MAX_EXPANDED_HISTORY_LINES,
                    isSyncingReplay = hasWarmCache,
                ),
            )
        }

        // Per Minimum Mental Model ("跳转不代表已处理"): peeking at a terminal records Recent
        // but does NOT prematurely clear `herdr.seen` until user replies or checks off.
        launchAttachStream(
            globalKey = globalKey,
            hostId = term.hostId,
            address = term.record.address,
            emulator = emulator,
            fitMode = fitMode,
            reqCols = initCols,
            reqRows = initRows,
            historyLines = historyLines,
            maxStagingMs = NORMAL_MAX_STAGING_MS,
        )
    }

    private fun handleHostConnected(hostId: String) {
        val act = _state.value.activeTerminal ?: return
        if (act.hostId != hostId) return
        ensureActiveTerminalAttached()
    }

    private fun ensureActiveTerminalAttached() {
        val act = _state.value.activeTerminal ?: return
        val session = sessions[act.hostId] ?: return
        val liveClient = session.currentClient() ?: return
        val alreadyHealthy = act.isConnected &&
            activeAttachClient === liveClient &&
            !liveClient.isClosed &&
            activeAttachChannel != null &&
            activeAttachJob?.isActive == true
        if (alreadyHealthy) return

        val (curCols, curRows, _) = act.emulator.metrics()
        val targetCols = if (act.fitPhoneMode) activeAttachDesiredCols.coerceIn(30, 200) else curCols
        val targetRows = if (act.fitPhoneMode) activeAttachDesiredRows.coerceIn(12, 90) else curRows
        _state.update { s ->
            val cur = s.activeTerminal
            if (cur?.globalKey == act.globalKey) {
                s.copy(
                    activeTerminal = cur.copy(
                        isConnecting = true,
                        isSyncingReplay = true,
                        loadedHistoryLines = REATTACH_HISTORY_LINES,
                        canLoadMoreHistory = REATTACH_HISTORY_LINES < MAX_EXPANDED_HISTORY_LINES,
                        errorMessage = "正在重新接入终端流…",
                    ),
                )
            } else {
                s
            }
        }
        launchAttachStream(
            globalKey = act.globalKey,
            hostId = act.hostId,
            address = act.address,
            emulator = act.emulator,
            fitMode = act.fitPhoneMode,
            reqCols = targetCols,
            reqRows = targetRows,
            historyLines = REATTACH_HISTORY_LINES,
            maxStagingMs = NORMAL_MAX_STAGING_MS,
        )
    }

    /**
     * On-demand history expansion (`400/1200 -> 4000 -> 12000` lines) triggered explicitly when the user
     * wants deeper scrollback, using silent dual-buffer catch-up so the current viewport never flashes blank.
     */
    fun loadMoreTerminalHistory() {
        val act = _state.value.activeTerminal ?: return
        val nextHistory = when {
            act.loadedHistoryLines < MEDIUM_EXPANDED_HISTORY_LINES -> MEDIUM_EXPANDED_HISTORY_LINES
            act.loadedHistoryLines < MAX_EXPANDED_HISTORY_LINES -> MAX_EXPANDED_HISTORY_LINES
            else -> {
                flashToast("已加载最大历史深度（$MAX_EXPANDED_HISTORY_LINES 行）")
                return
            }
        }
        val oldCh = activeAttachChannel
        val oldClient = activeAttachClient
        activeAttachEpoch.incrementAndGet()
        activeAttachJob?.cancel()
        activeAttachChannel = null
        activeAttachClient = null
        if (oldCh != null && oldClient != null && !oldClient.isClosed) {
            oldClient.detachStream(oldCh)
        }
        val (curCols, curRows, _) = act.emulator.metrics()
        val targetCols = if (act.fitPhoneMode) activeAttachDesiredCols.coerceIn(30, 200) else curCols
        val targetRows = if (act.fitPhoneMode) activeAttachDesiredRows.coerceIn(12, 90) else curRows
        _state.update { s ->
            val cur = s.activeTerminal
            if (cur?.globalKey == act.globalKey) {
                s.copy(
                    activeTerminal = cur.copy(
                        isSyncingReplay = true,
                        loadedHistoryLines = nextHistory,
                        canLoadMoreHistory = nextHistory < MAX_EXPANDED_HISTORY_LINES,
                        errorMessage = null,
                    ),
                )
            } else {
                s
            }
        }
        launchAttachStream(
            globalKey = act.globalKey,
            hostId = act.hostId,
            address = act.address,
            emulator = act.emulator,
            fitMode = act.fitPhoneMode,
            reqCols = targetCols,
            reqRows = targetRows,
            historyLines = nextHistory,
            maxStagingMs = EXPANDED_MAX_STAGING_MS,
            onReplayCommittedToast = "已加载最近 $nextHistory 行历史",
        )
    }

    private fun launchAttachStream(
        globalKey: String,
        hostId: String,
        address: String,
        emulator: VtEmulator,
        fitMode: Boolean,
        reqCols: Int,
        reqRows: Int,
        historyLines: Int = INITIAL_ATTACH_HISTORY_LINES,
        maxStagingMs: Long = NORMAL_MAX_STAGING_MS,
        onReplayCommittedToast: String? = null,
    ) {
        val myAttachEpoch = activeAttachEpoch.incrementAndGet()
        activeAttachJob?.cancel()
        activeAttachJob = scope.launch(Dispatchers.IO) {
            val session = sessions[hostId]
            val client = session?.currentClient()
            if (client == null) {
                val canAutoRecover = session != null && session.isEnabled() && !session.isHardPaused()
                if (canAutoRecover) {
                    session?.nudgeFromSystem(
                        isNetworkAvailable = systemNetworkAvailable,
                        probeLiveSocket = false,
                        resetBackoff = true,
                    )
                }
                if (activeAttachEpoch.get() == myAttachEpoch) {
                    val waitMsg = when {
                        canAutoRecover -> "节点重连中，恢复后自动接入…"
                        else -> session?.snapshot?.value?.lastError?.takeIf { it.isNotBlank() } ?: "当前节点未连接"
                    }
                    _state.update { s ->
                        val cur = s.activeTerminal
                        if (cur?.globalKey == globalKey) {
                            s.copy(
                                activeTerminal = cur.copy(
                                    isConnected = false,
                                    isConnecting = canAutoRecover,
                                    isSyncingReplay = false,
                                    errorMessage = waitMsg,
                                ),
                            )
                        } else {
                            s
                        }
                    }
                }
                return@launch
            }
            try {
                val dark = _state.value.darkTheme
                val facts = DisplayFacts(
                    fg = if (dark) "#dce0e6" else "#3d4652",
                    bg = if (dark) "#111317" else "#fbf8f2",
                    cursor = if (dark) "#d8dfec" else "#2f8fa6",
                )
                val attached = client.attachTerminal(
                    address = address,
                    cols = if (fitMode) reqCols else 0,
                    rows = if (fitMode) reqRows else 0,
                    observe = false,
                    resumed = !fitMode, // Desktop Wide mode: non-intrusive, never steals Mac split size!
                    history = historyLines,
                    display = if (fitMode) facts else null,
                )
                if (activeAttachEpoch.get() != myAttachEpoch) {
                    if (!client.isClosed) client.detachStream(attached.channel)
                    return@launch
                }
                activeAttachClient = client
                activeAttachChannel = attached.channel
                // Keep attach flow-control window modest (matching desktop herdr-app; NO +1 MiB burst)
                // so weak-network replays never starve SSH heartbeat RPCs or interactive keystrokes!
                val stageCols = if (!fitMode && attached.terminal.cols > 1) {
                    attached.terminal.cols.coerceIn(40, 240)
                } else {
                    reqCols.coerceIn(30, 220)
                }
                val stageRows = if (!fitMode && attached.terminal.rows > 1) {
                    attached.terminal.rows.coerceIn(16, 120)
                } else {
                    reqRows.coerceIn(12, 120)
                }
                val staging = VtEmulator(initialCols = stageCols, initialRows = stageRows)

                _state.update { s ->
                    val cur = s.activeTerminal
                    if (cur?.globalKey == globalKey) {
                        s.copy(
                            activeTerminal = cur.copy(
                                isConnected = true,
                                isConnecting = false,
                                isSyncingReplay = true,
                                errorMessage = null,
                            ),
                        )
                    } else {
                        s
                    }
                }
                if (fitMode) client.sendFocus(attached.channel, true)

                var uncredited = 0
                fun creditIfNeeded(chunkBytes: Int) {
                    uncredited += chunkBytes
                    if (uncredited >= WireLimits.CREDIT_BATCH_THRESHOLD || chunkBytes < 4_096) {
                        client.sendCredit(attached.channel, uncredited)
                        uncredited = 0
                    }
                }

                fun handleTerminalClosed() {
                    if (activeAttachChannel == attached.channel) activeAttachChannel = null
                    if (activeAttachClient === client) activeAttachClient = null
                    _state.update { s ->
                        val cur = s.activeTerminal
                        if (cur?.globalKey == globalKey) {
                            s.copy(
                                activeTerminal = cur.copy(
                                    isConnected = false,
                                    isConnecting = false,
                                    isSyncingReplay = false,
                                    errorMessage = "终端进程已结束",
                                ),
                            )
                        } else {
                            s
                        }
                    }
                }

                fun handleStreamLost() {
                    if (activeAttachChannel == attached.channel) activeAttachChannel = null
                    if (activeAttachClient === client) activeAttachClient = null
                    val hostAutoRecover = session.isEnabled() && !session.isHardPaused()
                    _state.update { s ->
                        val cur = s.activeTerminal
                        if (cur?.globalKey == globalKey) {
                            s.copy(
                                activeTerminal = cur.copy(
                                    isConnected = false,
                                    isConnecting = hostAutoRecover,
                                    isSyncingReplay = false,
                                    errorMessage = if (hostAutoRecover) "连接已断开，正在自动重连…" else "连接已断开",
                                ),
                            )
                        } else {
                            s
                        }
                    }
                    val freshClient = session.currentClient()
                    if (freshClient != null && freshClient !== client && activeAttachEpoch.get() == myAttachEpoch) {
                        ensureActiveTerminalAttached()
                    }
                }

                fun commitStaging() {
                    val gen = emulator.adoptFrom(staging)
                    _terminalFrameTick.value = gen
                    _state.update { s ->
                        val cur = s.activeTerminal
                        if (cur?.globalKey == globalKey) {
                            s.copy(activeTerminal = cur.copy(isSyncingReplay = false))
                        } else {
                            s
                        }
                    }
                    if (!onReplayCommittedToast.isNullOrBlank()) {
                        flashToast(onReplayCommittedToast)
                    }
                }

                // Phase 1: Dual-buffer silent replay catch-up.
                // Eats the initial history replay off-screen and swaps atomically in 1 frame once
                // the burst settles (140ms quiet) or reaches maxStagingMs — zero "scroll from line 1" flicker!
                var stagedBytes = 0
                var burstStartMs = 0L
                var stagingActive = true
                while (stagingActive && activeAttachEpoch.get() == myAttachEpoch) {
                    val recv = if (stagedBytes == 0) {
                        attached.stream.receiveCatching()
                    } else {
                        withTimeoutOrNull(REPLAY_IDLE_SETTLE_MS) { attached.stream.receiveCatching() }
                    }
                    if (activeAttachEpoch.get() != myAttachEpoch) break
                    if (recv == null) {
                        // Replay burst settled cleanly -> atomic single-frame swap!
                        commitStaging()
                        stagingActive = false
                        break
                    }
                    if (recv.isClosed) {
                        if (stagedBytes > 0) commitStaging()
                        handleStreamLost()
                        return@launch
                    }
                    when (val ev = recv.getOrNull()) {
                        is StreamEvent.Data -> {
                            if (stagedBytes == 0) burstStartMs = System.currentTimeMillis()
                            staging.feed(ev.bytes)
                            stagedBytes += ev.bytes.size
                            creditIfNeeded(ev.bytes.size)
                            if (System.currentTimeMillis() - burstStartMs >= maxStagingMs) {
                                commitStaging()
                                stagingActive = false
                            }
                        }
                        is StreamEvent.Closed -> {
                            if (stagedBytes > 0) commitStaging()
                            handleTerminalClosed()
                            return@launch
                        }
                        StreamEvent.Lost, null -> {
                            if (stagedBytes > 0) commitStaging()
                            handleStreamLost()
                            return@launch
                        }
                    }
                }

                // Phase 2: Steady live streaming with 33ms burst coalescing (0ms interactive echo latency).
                var dirtyFrame = false
                var pendingGen = _terminalFrameTick.value
                var lastPublishMs = System.currentTimeMillis()
                while (activeAttachEpoch.get() == myAttachEpoch) {
                    val recv = if (dirtyFrame) {
                        withTimeoutOrNull(LIVE_FRAME_COALESCE_MS) { attached.stream.receiveCatching() }
                    } else {
                        attached.stream.receiveCatching()
                    }
                    if (activeAttachEpoch.get() != myAttachEpoch) break
                    if (recv == null) {
                        _terminalFrameTick.value = pendingGen
                        dirtyFrame = false
                        lastPublishMs = System.currentTimeMillis()
                        continue
                    }
                    if (recv.isClosed) {
                        if (dirtyFrame) _terminalFrameTick.value = pendingGen
                        handleStreamLost()
                        break
                    }
                    when (val ev = recv.getOrNull()) {
                        is StreamEvent.Data -> {
                            val gen = emulator.feed(ev.bytes)
                            val now = System.currentTimeMillis()
                            if (ev.bytes.size <= 512 || now - lastPublishMs >= LIVE_FRAME_COALESCE_MS) {
                                _terminalFrameTick.value = gen
                                dirtyFrame = false
                                lastPublishMs = now
                            } else {
                                pendingGen = gen
                                dirtyFrame = true
                            }
                            creditIfNeeded(ev.bytes.size)
                        }
                        is StreamEvent.Closed -> {
                            if (dirtyFrame) _terminalFrameTick.value = pendingGen
                            handleTerminalClosed()
                            break
                        }
                        StreamEvent.Lost, null -> {
                            if (dirtyFrame) _terminalFrameTick.value = pendingGen
                            handleStreamLost()
                            break
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                if (activeAttachEpoch.get() == myAttachEpoch) {
                    val hostDisconnected = session.currentClient() == null
                    val willRecover = hostDisconnected && session.isEnabled() && !session.isHardPaused()
                    _state.update { s ->
                        val cur = s.activeTerminal
                        if (cur?.globalKey == globalKey) {
                            s.copy(
                                activeTerminal = cur.copy(
                                    isConnecting = willRecover,
                                    isConnected = false,
                                    isSyncingReplay = false,
                                    errorMessage = if (willRecover) "连接中断，等待节点恢复后自动接入…" else (t.message ?: "附加失败"),
                                ),
                            )
                        } else {
                            s
                        }
                    }
                }
            }
        }
    }

    fun resizeActiveTerminal(cols: Int, rows: Int) {
        val act = _state.value.activeTerminal ?: return
        if (!act.fitPhoneMode) return
        val c = cols.coerceIn(28, 220)
        val r = rows.coerceIn(10, 120)
        activeAttachDesiredCols = c
        activeAttachDesiredRows = r
        val (curC, curR, _) = act.emulator.metrics()
        if (curC == c && curR == r) return
        val gen = act.emulator.resize(c, r)
        _terminalFrameTick.value = gen
        val ch = activeAttachChannel
        val client = activeAttachClient
        if (ch != null && client != null && !client.isClosed) {
            client.sendResize(ch, c, r)
        }
    }

    /**
     * Switches cleanly between:
     * - `fitPhone = true` ("适配"): sends RESIZE + FOCUS 1 so remote TUI reflows cleanly to phone columns
     * - `fitPhone = false` ("宽屏"): cleanly detaches & reattaches with `resumed=true, cols=0, rows=0`
     *   so `herdr-core` hands size ownership back to desktop immediately and repaints wide desktop layout!
     */
    fun setFitPhoneMode(fitPhone: Boolean, phoneCols: Int, phoneRows: Int) {
        val act = _state.value.activeTerminal ?: return
        if (act.fitPhoneMode == fitPhone) return
        setFitPhoneOnOpen(fitPhone)

        _state.update { s ->
            s.copy(activeTerminal = s.activeTerminal?.copy(fitPhoneMode = fitPhone))
        }

        if (fitPhone) {
            val c = phoneCols.coerceIn(30, 200)
            val r = phoneRows.coerceIn(12, 90)
            activeAttachDesiredCols = c
            activeAttachDesiredRows = r
            _terminalFrameTick.value = act.emulator.resize(c, r)
            val ch = activeAttachChannel
            val client = activeAttachClient
            if (ch != null && client != null && !client.isClosed) {
                client.sendResize(ch, c, r)
                client.sendFocus(ch, true)
            }
            flashToast("适配屏幕 · ${c}×${r}")
        } else {
            // Release size ownership cleanly back to desktop, then reattach non-intrusively!
            val oldCh = activeAttachChannel
            val oldClient = activeAttachClient
            activeAttachEpoch.incrementAndGet()
            activeAttachJob?.cancel()
            activeAttachChannel = null
            activeAttachClient = null
            if (oldCh != null && oldClient != null && !oldClient.isClosed) {
                oldClient.sendFocus(oldCh, false)
                oldClient.detachStream(oldCh)
            }
            _state.update { s ->
                s.copy(activeTerminal = s.activeTerminal?.copy(isConnecting = true, errorMessage = null))
            }
            scope.launch(Dispatchers.IO) {
                delay(80L)
                val cur = _state.value.activeTerminal
                if (cur?.globalKey == act.globalKey && !cur.fitPhoneMode) {
                    launchAttachStream(
                        globalKey = cur.globalKey,
                        hostId = cur.hostId,
                        address = cur.address,
                        emulator = cur.emulator,
                        fitMode = false,
                        reqCols = 0,
                        reqRows = 0,
                        historyLines = REATTACH_HISTORY_LINES,
                        maxStagingMs = NORMAL_MAX_STAGING_MS,
                    )
                }
            }
            flashToast("桌面宽屏 · 双指缩放 / 自由拖拽")
        }
    }

    fun sendTerminalText(text: String, ctrlHeld: Boolean = false) {
        val act = _state.value.activeTerminal ?: return
        val snap = act.emulator.snapshot()
        val bytes = VtKeyEncoder.encodeText(text, ctrlHeld = ctrlHeld, bracketedPaste = snap.bracketedPasteMode)
        sendTerminalRawBytes(bytes)
    }

    fun sendTerminalSpecialKey(key: SpecialKey) {
        val act = _state.value.activeTerminal ?: return
        val snap = act.emulator.snapshot()
        val bytes = VtKeyEncoder.encodeSpecial(key, appCursor = snap.appCursorMode)
        sendTerminalRawBytes(bytes)
    }

    /**
     * Forwards SGR/X10 mouse wheel events (or alternate-screen arrow fallback) so full-screen TUIs
     * such as Claude Code, Pi, OpenCode, tmux, and vim scroll infinitely through their conversation history.
     */
    fun sendTerminalMouseWheel(up: Boolean, col: Int, row: Int) {
        val act = _state.value.activeTerminal ?: return
        val (usingAlt, mouseTracking, mouseSgr) = act.emulator.scrollModes()
        val bytes = when {
            mouseTracking -> VtKeyEncoder.encodeMouseWheel(up = up, col = col, row = row, sgrMode = mouseSgr)
            usingAlt -> VtKeyEncoder.encodeSpecial(
                if (up) SpecialKey.UP else SpecialKey.DOWN,
                appCursor = act.emulator.snapshot().appCursorMode,
            )
            else -> return
        }
        sendTerminalRawBytes(bytes)
    }

    private fun sendTerminalRawBytes(bytes: ByteArray) {
        if (bytes.isEmpty()) return
        val ch = activeAttachChannel ?: return
        val client = activeAttachClient ?: return
        client.sendStreamInput(ch, bytes)
    }

    fun interruptActiveTerminal() {
        val act = _state.value.activeTerminal ?: return
        scope.launch(Dispatchers.IO) {
            val client = sessions[act.hostId]?.currentClient() ?: return@launch
            runCatching { client.interruptTerminal(act.address) }
                .onSuccess { flashToast("已发送中断信号") }
                .onFailure { flashToast("中断失败: ${it.message}") }
        }
    }

    fun interruptTerminal(globalKey: String) {
        val term = _state.value.terminals.find { it.globalKey == globalKey } ?: return
        scope.launch(Dispatchers.IO) {
            val client = sessions[term.hostId]?.currentClient() ?: return@launch
            runCatching { client.interruptTerminal(term.record.address) }
                .onSuccess { flashToast("已向 ${term.displayName} 发送 Ctrl+C") }
                .onFailure { flashToast("中断失败: ${it.message}") }
        }
    }

    fun killTerminal(globalKey: String) {
        val term = _state.value.terminals.find { it.globalKey == globalKey } ?: return
        scope.launch(Dispatchers.IO) {
            val client = sessions[term.hostId]?.currentClient() ?: return@launch
            runCatching { client.killTerminal(term.record.address) }
                .onSuccess {
                    if (_state.value.activeTerminal?.globalKey == globalKey) detachActiveTerminal(cacheView = false)
                    synchronized(terminalCacheLock) { recentTerminalCache.remove(globalKey) }
                    flashToast("已结束 ${term.displayName}")
                }
                .onFailure { flashToast("结束失败: ${it.message}") }
        }
    }

    fun spawnShellOnHost(hostId: String, onMachine: String? = null, cwd: String? = null) {
        scope.launch(Dispatchers.IO) {
            val client = sessions[hostId]?.currentClient()
            if (client == null) {
                flashToast("节点未连接")
                return@launch
            }
            val cleanCwd = cwd?.trim()?.takeIf { it.isNotBlank() && it != "~" }
            runCatching { client.runTerminal(cwd = cleanCwd, onMachine = onMachine, keep = true) }
                .onSuccess { rec ->
                    delay(120L)
                    openTerminal("$hostId::${rec.address}")
                }
                .onFailure { flashToast("新建终端失败: ${it.message}") }
        }
    }

    fun detachActiveTerminal(cacheView: Boolean = true) {
        val current = _state.value.activeTerminal
        if (cacheView && current != null) {
            val (_, _, sb) = current.emulator.metrics()
            if (sb > 0 || current.isConnected) {
                synchronized(terminalCacheLock) {
                    recentTerminalCache[current.globalKey] = CachedTerminalView(
                        emulator = current.emulator,
                        loadedHistoryLines = current.loadedHistoryLines,
                        savedAtMs = System.currentTimeMillis(),
                    )
                }
            }
        }
        activeAttachEpoch.incrementAndGet()
        activeAttachJob?.cancel()
        activeAttachJob = null
        val ch = activeAttachChannel
        val client = activeAttachClient
        activeAttachChannel = null
        activeAttachClient = null
        if (ch != null && client != null && !client.isClosed) {
            client.sendFocus(ch, false)
            client.detachStream(ch)
        }
        _state.update { it.copy(activeTerminal = null) }
    }

    private fun markTerminalSeen(term: UnifiedTerminal) {
        if (!term.record.reported) return
        val seen = term.record.labels["herdr.seen"]?.toLongOrNull()
        if (seen != null && seen >= term.record.turn) return
        scope.launch(Dispatchers.IO) {
            val client = sessions[term.hostId]?.currentClient() ?: return@launch
            runCatching {
                client.setLabels(term.record.address, mapOf("herdr.seen" to term.record.turn.toString()))
            }
        }
    }

    private fun recordRecent(globalKey: String) {
        _state.update { s ->
            val next = (listOf(globalKey) + s.recentKeys.filterNot { it == globalKey }).take(12)
            s.copy(recentKeys = next)
        }
    }

    // ---- Pure-Native Reverse HC Peer Engine & 1st-Hop Neighbor Probing ----

    fun refreshTopologyHost(hostId: String, forceNeighbors: Boolean = false) {
        val session = sessions[hostId] ?: return
        val client = session.currentClient() ?: return
        if (client.isClosed) return

        scope.launch(Dispatchers.IO) {
            val snap = session.snapshot.value
            val capJob = async { peerEngine.checkHubEligibility(client) }
            val linksJob = async { peerEngine.listPeers(client) }
            val cap = capJob.await()
            val links = linksJob.await()

            _state.update { s ->
                s.copy(
                    peerCapabilityByHost = s.peerCapabilityByHost + (hostId to cap),
                    peerLinksByHost = s.peerLinksByHost + (hostId to links),
                )
            }

            // Read-only 1st-hop neighbor probing across online machines (respecting 90s TTL unless forced)
            val now = System.currentTimeMillis()
            val existing = _state.value.neighborsByHost[hostId].orEmpty()
            val toProbe = snap.machines
                .filter { it.isConnected && it.name.isNotBlank() }
                .filter { m ->
                    if (forceNeighbors) return@filter true
                    val prev = existing[m.name]
                    prev == null || (now - prev.fetchedAtMs) >= NEIGHBOR_CACHE_TTL_MS
                }
            if (toProbe.isEmpty()) return@launch

            val results: List<RemoteNeighborSnapshot> = coroutineScope {
                toProbe.map { m ->
                    async {
                        neighborProbeGate.withPermit {
                            peerEngine.probeMachineNeighbors(client, m.name)
                        }
                    }
                }.awaitAll()
            }
            _state.update { s ->
                val merged = LinkedHashMap<String, RemoteNeighborSnapshot>(s.neighborsByHost[hostId].orEmpty())
                for (r in results) {
                    merged[r.machineName] = r
                }
                s.copy(neighborsByHost = s.neighborsByHost + (hostId to merged))
            }
        }
    }

    fun connectPeerLink(
        hostId: String,
        request: ConnectPeerRequest,
        onResult: (ok: Boolean, linkId: String?, msg: String) -> Unit,
    ) {
        val client = sessions[hostId]?.currentClient()
        if (client == null || client.isClosed) {
            onResult(false, null, "入口中枢未连接")
            return
        }
        scope.launch(Dispatchers.IO) {
            val res = peerEngine.connectPeer(client, request)
            val refreshedLinks = peerEngine.listPeers(client)
            val refreshedNeighbor = runCatching {
                peerEngine.probeMachineNeighbors(client, request.consumer)
            }.getOrNull()

            _state.update { s ->
                val nextNeighbors = if (refreshedNeighbor != null) {
                    val map = LinkedHashMap<String, RemoteNeighborSnapshot>(s.neighborsByHost[hostId].orEmpty())
                    map[request.consumer] = refreshedNeighbor
                    s.neighborsByHost + (hostId to map)
                } else {
                    s.neighborsByHost
                }
                s.copy(
                    peerLinksByHost = s.peerLinksByHost + (hostId to refreshedLinks),
                    neighborsByHost = nextNeighbors,
                )
            }
            val msg = if (res.ok) {
                "已反向挂载 ${request.alias} 到 ${request.consumer}"
            } else {
                res.error ?: "反向挂载失败"
            }
            onResult(res.ok, res.link?.linkId, msg)
        }
    }

    fun disconnectPeerLink(
        hostId: String,
        linkId: String,
        onDone: (String) -> Unit,
    ) {
        val client = sessions[hostId]?.currentClient()
        if (client == null || client.isClosed) {
            onDone("入口中枢未连接")
            return
        }
        val consumerName = _state.value.peerLinksByHost[hostId]?.find { it.linkId == linkId }?.consumer?.machine
        scope.launch(Dispatchers.IO) {
            val res = peerEngine.disconnectPeer(client, linkId)
            val refreshedLinks = peerEngine.listPeers(client)
            val refreshedNeighbor = consumerName?.let {
                runCatching { peerEngine.probeMachineNeighbors(client, it) }.getOrNull()
            }
            _state.update { s ->
                val nextNeighbors = if (consumerName != null && refreshedNeighbor != null) {
                    val map = LinkedHashMap<String, RemoteNeighborSnapshot>(s.neighborsByHost[hostId].orEmpty())
                    map[consumerName] = refreshedNeighbor
                    s.neighborsByHost + (hostId to map)
                } else {
                    s.neighborsByHost
                }
                s.copy(
                    peerLinksByHost = s.peerLinksByHost + (hostId to refreshedLinks),
                    neighborsByHost = nextNeighbors,
                )
            }
            onDone(if (res.ok) "已干净断开反向通道" else (res.error ?: "断开失败"))
        }
    }

    fun disconnectAllPeerLinks(
        hostId: String,
        onDone: (String) -> Unit,
    ) {
        val client = sessions[hostId]?.currentClient()
        if (client == null || client.isClosed) {
            onDone("入口中枢未连接")
            return
        }
        scope.launch(Dispatchers.IO) {
            val res = peerEngine.disconnectAllPeers(client)
            val refreshedLinks = peerEngine.listPeers(client)
            _state.update { s ->
                s.copy(peerLinksByHost = s.peerLinksByHost + (hostId to refreshedLinks))
            }
            refreshTopologyHost(hostId, forceNeighbors = true)
            onDone(if (res.ok) "已断开全部本地发起的反向通道" else (res.error ?: "操作失败"))
        }
    }

    fun removeExternalPeerLink(
        hostId: String,
        ext: TopoExternalPeer,
        onDone: (ok: Boolean, msg: String) -> Unit,
    ) {
        val client = sessions[hostId]?.currentClient()
        if (client == null || client.isClosed) {
            onDone(false, "入口中枢未连接")
            return
        }
        scope.launch(Dispatchers.IO) {
            val res = peerEngine.removeExternalPeer(
                client = client,
                consumerMachine = ext.consumerMachine,
                alias = ext.alias,
                peerId = ext.peerId,
                source = ext.source,
            )
            val refreshedNeighbor = runCatching {
                peerEngine.probeMachineNeighbors(client, ext.consumerMachine)
            }.getOrNull()
            if (refreshedNeighbor != null) {
                _state.update { s ->
                    val map = LinkedHashMap<String, RemoteNeighborSnapshot>(s.neighborsByHost[hostId].orEmpty())
                    map[ext.consumerMachine] = refreshedNeighbor
                    s.copy(neighborsByHost = s.neighborsByHost + (hostId to map))
                }
            }
            if (res.isSuccess) {
                onDone(true, "已从 ${ext.consumerMachine} 移除临时挂载 ${ext.alias}")
            } else {
                onDone(false, res.exceptionOrNull()?.message ?: "移除失败")
            }
        }
    }

    // ---- Zero-Intrusion 1v1 Terminal Timeline (脉络) & Auto-Cached AI Session Brief ----

    fun refreshTerminalTimeline(globalKey: String, forceAiBrief: Boolean = false) {
        val term = _state.value.terminals.find { it.globalKey == globalKey } ?: return
        val client = sessions[term.hostId]?.currentClient()
        if (client == null || client.isClosed) {
            _state.update { s ->
                val cur = s.timelineByTerminal[globalKey] ?: TerminalTimelineUi(globalKey = globalKey)
                s.copy(
                    timelineByTerminal = s.timelineByTerminal + (
                        globalKey to cur.copy(
                            binding = if (cur.turns.isNotEmpty()) cur.binding else "error",
                            isLoading = false,
                            errorText = "设备当前离线",
                        )
                    ),
                )
            }
            return
        }

        if (!forceAiBrief && !inFlightTimelineKeys.add(globalKey)) return

        _state.update { s ->
            val cur = s.timelineByTerminal[globalKey] ?: TerminalTimelineUi(globalKey = globalKey)
            s.copy(
                timelineByTerminal = s.timelineByTerminal + (
                    globalKey to cur.copy(
                        isLoading = !forceAiBrief,
                        isAiRefreshing = forceAiBrief || cur.isAiRefreshing,
                        errorText = null,
                    )
                ),
            )
        }

        scope.launch(Dispatchers.IO) {
            try {
                val previous = _state.value.timelineByTerminal[globalKey]
                val pinned = timelinePins[globalKey]
                var extracted = timelineEngine.extractTimeline(
                    client = client,
                    term = term,
                    pinnedPath = pinned,
                    previous = previous,
                )

                // Check persistent AI brief cache for instant 0ms hydration when transcript hasn't changed
                val cacheKey = buildBriefCacheKey(extracted)
                val cachedDto = if (cacheKey != null) timelineBriefCache[cacheKey] else null
                if (!forceAiBrief && cachedDto != null && extracted.brief != null) {
                    extracted = extracted.copy(
                        brief = extracted.brief.copy(
                            goal = cachedDto.goal.ifBlank { extracted.brief.goal },
                            now = cachedDto.now.ifBlank { extracted.brief.now },
                            next = cachedDto.next.ifBlank { extracted.brief.next },
                            isAiDigest = true,
                            modelLabel = cachedDto.usedModelId,
                        ),
                    )
                }

                _state.update { s ->
                    s.copy(timelineByTerminal = s.timelineByTerminal + (globalKey to extracted))
                }

                // Auto-upgrade brief via remote summary model (respecting cooldowns & cache)
                val liveModel = resolveLiveSummaryModel()
                val nowMs = System.currentTimeMillis()
                val cooldownUntil = timelineAiCooldownMs[globalKey] ?: 0L
                val needsAi = extracted.turns.isNotEmpty() &&
                    extracted.brief != null &&
                    (forceAiBrief || (!extracted.brief.isAiDigest && nowMs >= cooldownUntil))

                if (liveModel != null && needsAi) {
                    val (summaryClient, model) = liveModel
                    _state.update { s ->
                        val cur = s.timelineByTerminal[globalKey] ?: extracted
                        s.copy(timelineByTerminal = s.timelineByTerminal + (globalKey to cur.copy(isAiRefreshing = true)))
                    }
                    val digestCtx = TimelineEngine.buildBriefDigestContext(extracted)
                    val statusWord = term.record.status?.state ?: term.attention.name.lowercase()
                    val aiRes = SummaryEngine.summarizeBrief(
                        client = summaryClient,
                        model = model,
                        status = statusWord,
                        title = extracted.sessionTitle.ifBlank { term.displayName },
                        digestContext = digestCtx,
                    )
                    if (aiRes.isSuccess) {
                        val nextBrief = (extracted.brief ?: TimelineBrief("", "", "")).copy(
                            goal = aiRes.goal.ifBlank { extracted.brief?.goal.orEmpty() },
                            now = aiRes.now.ifBlank { extracted.brief?.now.orEmpty() },
                            next = aiRes.next.ifBlank { extracted.brief?.next.orEmpty() },
                            isAiDigest = true,
                            modelLabel = model.displayName,
                        )
                        if (cacheKey != null) {
                            timelineBriefCache[cacheKey] = StoredSessionBriefDto(
                                goal = nextBrief.goal,
                                now = nextBrief.now,
                                next = nextBrief.next,
                                usedModelId = model.displayName,
                                signature = cacheKey,
                                updatedMs = System.currentTimeMillis(),
                            )
                            persistPrefs()
                        }
                        val nextCooldown = if (term.attention == EffectiveAttention.WORKING) {
                            System.currentTimeMillis() + TIMELINE_AI_WORKING_COOLDOWN_MS
                        } else {
                            0L
                        }
                        if (nextCooldown > 0L) timelineAiCooldownMs[globalKey] = nextCooldown
                        _state.update { s ->
                            val cur = s.timelineByTerminal[globalKey] ?: extracted
                            s.copy(
                                timelineByTerminal = s.timelineByTerminal + (
                                    globalKey to cur.copy(brief = nextBrief, isAiRefreshing = false)
                                ),
                            )
                        }
                    } else {
                        timelineAiCooldownMs[globalKey] = System.currentTimeMillis() + TIMELINE_AI_ERROR_COOLDOWN_MS
                        _state.update { s ->
                            val cur = s.timelineByTerminal[globalKey] ?: extracted
                            s.copy(timelineByTerminal = s.timelineByTerminal + (globalKey to cur.copy(isAiRefreshing = false)))
                        }
                        if (forceAiBrief) {
                            flashToast("AI 简报提炼暂不可用，已保留本地简报")
                        }
                    }
                }
            } finally {
                inFlightTimelineKeys.remove(globalKey)
            }
        }
    }

    fun pinTerminalTimelineSession(globalKey: String, path: String?) {
        if (path.isNullOrBlank()) {
            timelinePins.remove(globalKey)
            flashToast("已恢复自动会话匹配")
        } else {
            timelinePins[globalKey] = path
            flashToast("已本地固定该会话映射")
        }
        persistPrefs()
        // Clear previous fileIdentity so extractor reloads the newly pinned transcript immediately
        _state.update { s ->
            val cur = s.timelineByTerminal[globalKey]
            if (cur != null) {
                s.copy(
                    timelineByTerminal = s.timelineByTerminal + (
                        globalKey to cur.copy(pinnedPath = path, fileIdentity = null)
                    ),
                )
            } else {
                s
            }
        }
        refreshTerminalTimeline(globalKey, forceAiBrief = false)
    }

    private fun buildBriefCacheKey(ui: TerminalTimelineUi): String? {
        if (ui.source.isBlank() || ui.sessionId.isBlank() || ui.turns.isEmpty()) return null
        val sz = ui.fileIdentity?.size ?: 0L
        return "${ui.source}:${ui.sessionId}:$sz:${ui.turns.size}"
    }

    companion object {
        private const val MAX_MESSAGES = 120
        private const val MAX_RADAR_SUMMARIES = 12
        private const val WORKING_SUMMARY_COOLDOWN_MS = 25_000L
        private const val AUTO_UPDATE_INTERVAL_MS = 6L * 60L * 60L * 1000L
        private const val UNDO_DISMISS_WINDOW_MS = 8_000L
        private const val NEIGHBOR_CACHE_TTL_MS = 90_000L
        private const val TIMELINE_AI_WORKING_COOLDOWN_MS = 45_000L
        private const val TIMELINE_AI_ERROR_COOLDOWN_MS = 60_000L
        private const val MAX_TIMELINE_PINS = 80
        private const val MAX_TIMELINE_BRIEF_CACHE = 60
        private const val INITIAL_ATTACH_HISTORY_LINES = 1_200
        private const val REATTACH_HISTORY_LINES = 400
        private const val MEDIUM_EXPANDED_HISTORY_LINES = 4_000
        private const val MAX_EXPANDED_HISTORY_LINES = 12_000
        private const val REPLAY_IDLE_SETTLE_MS = 140L
        private const val NORMAL_MAX_STAGING_MS = 900L
        private const val EXPANDED_MAX_STAGING_MS = 2_400L
        private const val LIVE_FRAME_COALESCE_MS = 33L
        private const val MAX_CACHED_TERMINALS = 2
        private const val TERMINAL_CACHE_TTL_MS = 5L * 60L * 1000L

        private fun cleanScreenLines(raw: String?): List<String> {
            if (raw.isNullOrBlank()) return emptyList()
            return raw
                .replace(Regex("\u001B\\][^\u0007\u001B]*(?:\u0007|\u001B\\\\)"), "")
                .replace(Regex("\u001B\\[[0-?]*[ -/]*[@-~]"), "")
                .replace("\r", "")
                .split('\n')
                .map { it.trimEnd() }
                .filter { line ->
                    val t = line.trim()
                    t.isNotEmpty() && !t.startsWith("[hc] incomplete:") && !Regex("^[─━═\\-_=·•\\s]{4,}$").matches(t)
                }
        }

        private fun buildConciseReport(rec: TerminalRecord, lines: List<String>, word: String): String {
            val msg = rec.status?.msg?.trim().orEmpty()
            if (msg.isNotBlank()) return msg
            val tail = lines.asReversed().firstOrNull { it.trim().length >= 4 }?.trim()
            if (!tail.isNullOrBlank()) return if (tail.length > 110) "${tail.take(109)}…" else tail
            return when (word.lowercase()) {
                "blocked" -> if (rec.status?.kind == "permission") "等待你的权限审批" else "等待你的确认或输入"
                "error" -> "执行出现异常，请检查终端"
                else -> "本轮任务已完成"
            }
        }

        private fun looksPureFyi(text: String): Boolean {
            val t = text.lowercase()
            val needsAction = listOf("?", "？", "等待", "审批", "确认", "失败", "error", "failed", "approve", "是否")
                .any { it in t }
            return !needsAction && (t.contains("巡检") || t.contains("已推送") || t.contains("无异常"))
        }
    }
}
