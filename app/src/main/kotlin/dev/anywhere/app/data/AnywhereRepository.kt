package dev.anywhere.app.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import dev.anywhere.app.BuildConfig
import dev.anywhere.app.ui.terminal.TerminalImageSender
import dev.anywhere.app.data.timeline.InboxTracker
import dev.anywhere.app.data.timeline.TerminalTimelineUi
import dev.anywhere.app.data.timeline.TimelineBrief
import dev.anywhere.app.data.timeline.TimelineEngine
import dev.anywhere.app.data.topology.ConnectPeerRequest
import dev.anywhere.app.data.topology.NativePeerEngine
import dev.anywhere.app.data.topology.PeerSignatureParser
import dev.anywhere.app.data.topology.RemoteNeighborSnapshot
import dev.anywhere.app.service.KeepAliveService
import dev.anywhere.app.ui.topology.TopoExternalPeer
import dev.anywhere.core.protocol.CoreClient
import dev.anywhere.core.protocol.DisplayFacts
import dev.anywhere.core.protocol.EffectiveAttention
import dev.anywhere.core.protocol.MachineInfo
import dev.anywhere.core.protocol.StatusTransition
import dev.anywhere.core.protocol.StreamEvent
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
    private val undoSeq = AtomicLong(1L)

    // Authoritative Global Notification Inbox reducer & persisted per-incarnation dismissals
    private val inboxTracker = InboxTracker()
    private val dismissedDoneTurns = ConcurrentHashMap<String, Long>()

    // Remote AI summary model registry & card summary scheduler
    private data class CachedCardSummary(
        val signature: String,
        val summary: String,
        val updatedMs: Long,
    )

    private val modelsByHost = ConcurrentHashMap<String, List<RemoteModelOption>>()
    private val activeModelScans = AtomicLong(0L)
    private val cardSummaryCache = ConcurrentHashMap<String, CachedCardSummary>()
    private val inFlightCardKeys = ConcurrentHashMap.newKeySet<String>()
    private val cardSummaryGate = Semaphore(2)
    private val neighborProbeGate = Semaphore(3)
    private val inFlightTopologyRefreshHosts = ConcurrentHashMap.newKeySet<String>()
    private val inFlightRediscoverHosts = ConcurrentHashMap.newKeySet<String>()
    private val persistMutex = Mutex()

    // Local-only timeline session pins & persistent AI session brief cache
    private val timelinePins = ConcurrentHashMap<String, String>()
    private val timelineBriefCache = ConcurrentHashMap<String, StoredSessionBriefDto>()
    private val timelineAiCooldownMs = ConcurrentHashMap<String, Long>()
    private val inFlightTimelineKeys = ConcurrentHashMap.newKeySet<String>()

    // 8-second Undo buffer for explicit Inbox `✓` check-off actions
    private data class UndoRecord(
        val banner: UndoDismissBanner,
        val hostId: String,
        val address: String,
        val turn: Long,
        val prevDismissedTurn: Long?,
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
    private var activeImageUploadJob: Job? = null
    private val activeAttachEpoch = AtomicLong(0L)
    @Volatile
    private var activeAttachClient: CoreClient? = null
    @Volatile
    private var activeAttachChannel: Int? = null
    @Volatile
    private var activeAttachDesiredCols: Int = 60
    @Volatile
    private var activeAttachDesiredRows: Int = 28
    @Volatile
    private var activeCellWidthPx: Int = 9
    @Volatile
    private var activeCellHeightPx: Int = 18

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
        dismissedDoneTurns.putAll(prefs.dismissedDoneTurns)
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
            dismissedDoneTurns = dismissedDoneTurns.entries
                .take(MAX_DISMISSED_TURNS)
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
                                val nextCards = s.cardSummaries + (term.globalKey to res.summary)
                                val nextInbox = inboxTracker.reconcile(
                                    terminals = s.terminals,
                                    cardSummaries = nextCards,
                                    dismissedTurns = dismissedDoneTurns,
                                )
                                s.copy(cardSummaries = nextCards, inbox = nextInbox)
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

            // Reconcile Global Notification Inbox (root terminals, blocked sub-agent rollups, latched done)
            val nextInbox = inboxTracker.reconcile(
                terminals = unified,
                cardSummaries = cur.cardSummaries,
                dismissedTurns = dismissedDoneTurns,
            )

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
                inbox = nextInbox,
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
            pendingCount = snap.pendingCount,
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

    // ---- Status Transition Hooks & Global Inbox Actions ----

    private fun handleStatusTransition(
        hostId: String,
        @Suppress("UNUSED_PARAMETER") hostLabel: String,
        transition: StatusTransition,
        @Suppress("UNUSED_PARAMETER") client: CoreClient,
    ) {
        val rec = transition.current
        if (!rec.isLive) return
        val attention = rec.effectiveAttention()
        val globalKey = "$hostId::${rec.address}"

        if (attention == EffectiveAttention.BLOCKED ||
            attention == EffectiveAttention.ERROR ||
            attention == EffectiveAttention.DONE ||
            attention == EffectiveAttention.WORKING
        ) {
            ensureRadarSummaries(force = false)
            if (_state.value.activeTerminal?.globalKey == globalKey) {
                refreshTerminalTimeline(globalKey, forceAiBrief = false)
            }
        }
    }

    /**
     * Explicitly marks a `done` terminal handled from the Timeline Stacked Notification Deck or Spaces:
     * - Records local dismissal for this terminal incarnation + turn (persisted across restarts)
     * - Writes `herdr.seen=<turn>` to `herdr-core` for cross-device parity
     * - Arms an 8-second Undo banner so accidental taps are 100% reversible
     */
    fun dismissInboxDone(globalKey: String) {
        val term = _state.value.terminals.find { it.globalKey == globalKey } ?: return
        if (term.attention == EffectiveAttention.BLOCKED || term.attention == EffectiveAttention.ERROR) return
        val dKey = InboxTracker.dismissalKey(globalKey, term.record)
        val prevDismissed = dismissedDoneTurns[dKey]
        val prevSeen = term.record.labels["herdr.seen"]

        dismissedDoneTurns[dKey] = term.record.turn
        inboxTracker.clearLatch(dKey)
        markTerminalSeen(term)
        recordRecent(globalKey)
        persistPrefs()

        armUndoDismiss(
            label = term.displayName,
            globalKey = globalKey,
            dismissKey = dKey,
            hostId = term.hostId,
            address = term.record.address,
            turn = term.record.turn,
            prevDismissedTurn = prevDismissed,
            prevSeenLabel = prevSeen,
            hadReportedTerminal = term.record.reported,
        )
        rebuildSnapshot()
    }

    private fun armUndoDismiss(
        label: String,
        globalKey: String,
        dismissKey: String,
        hostId: String,
        address: String,
        turn: Long,
        prevDismissedTurn: Long?,
        prevSeenLabel: String?,
        hadReportedTerminal: Boolean,
    ) {
        undoExpiryJob?.cancel()
        val id = "undo-${undoSeq.getAndIncrement()}"
        val banner = UndoDismissBanner(
            id = id,
            label = label,
            globalKey = globalKey,
            dismissKey = dismissKey,
            expiresAtMs = System.currentTimeMillis() + UNDO_DISMISS_WINDOW_MS,
        )
        lastUndoRecord = UndoRecord(
            banner = banner,
            hostId = hostId,
            address = address,
            turn = turn,
            prevDismissedTurn = prevDismissedTurn,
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
        _state.update { it.copy(pendingUndoDismiss = null) }

        // Never resurrect a dismissal if the terminal has already exited or moved to a newer turn
        val live = _state.value.terminals.find { it.globalKey == rec.banner.globalKey && it.record.isLive }
        if (live == null || live.record.turn > rec.turn) {
            return
        }

        if (rec.prevDismissedTurn != null) {
            dismissedDoneTurns[rec.banner.dismissKey] = rec.prevDismissedTurn
        } else {
            dismissedDoneTurns.remove(rec.banner.dismissKey)
        }
        persistPrefs()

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

    // ---- Live 120Hz Interactive Terminal Controller ----

    fun openTerminal(globalKey: String, cols: Int = 60, rows: Int = 28, openTimeline: Boolean = false) {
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
                    openTimelineOnLaunch = openTimeline,
                ),
            )
        }
        if (openTimeline) {
            refreshTerminalTimeline(globalKey, forceAiBrief = false)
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
                    cellWidthPx = activeCellWidthPx,
                    cellHeightPx = activeCellHeightPx,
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
                val staging = VtEmulator(initialCols = stageCols, initialRows = stageRows).apply {
                    setCellPixelSize(activeCellWidthPx, activeCellHeightPx)
                }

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

    fun updateTerminalCellMetrics(cellWidthPx: Int, cellHeightPx: Int) {
        val cw = cellWidthPx.coerceIn(5, 48)
        val ch = cellHeightPx.coerceIn(10, 96)
        val changed = cw != activeCellWidthPx || ch != activeCellHeightPx
        activeCellWidthPx = cw
        activeCellHeightPx = ch
        val act = _state.value.activeTerminal ?: return
        act.emulator.setCellPixelSize(cw, ch)
        if (!changed || !act.fitPhoneMode) return
        val chId = activeAttachChannel ?: return
        val client = activeAttachClient ?: return
        if (client.isClosed) return
        val dark = _state.value.darkTheme
        client.sendFacts(
            chId,
            DisplayFacts(
                fg = if (dark) "#dce0e6" else "#3d4652",
                bg = if (dark) "#111317" else "#fbf8f2",
                cursor = if (dark) "#d8dfec" else "#2f8fa6",
                cellWidthPx = cw,
                cellHeightPx = ch,
            ),
        )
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

    fun cancelActiveImageUpload() {
        val job = activeImageUploadJob
        activeImageUploadJob = null
        job?.cancel()
        _state.update { s ->
            val cur = s.activeTerminal
            if (cur?.imageUpload != null) {
                s.copy(activeTerminal = cur.copy(imageUpload = null))
            } else {
                s
            }
        }
        if (job != null) flashToast("已取消图片上传")
    }

    /**
     * Compresses (EXIF-corrected, HEIC-safe, max 1920px) and uploads 1..4 images to the active terminal's
     * machine via `herdr-core` `terminal.put` (chunked on local entry core, natively relayed on 1/2-hop
     * federated machines), then pastes the landed remote path(s) into the terminal WITHOUT pressing Enter
     * so the user can add text instructions before submitting.
     */
    fun sendImagesToActiveTerminal(uris: List<Uri>) {
        if (uris.isEmpty()) return
        val act = _state.value.activeTerminal ?: return
        if (activeImageUploadJob?.isActive == true) {
            flashToast("正在上传图片，请稍候…")
            return
        }
        val client = sessions[act.hostId]?.currentClient()
        if (client == null || client.isClosed || !act.isConnected) {
            flashToast("终端未连接，无法发送图片")
            return
        }

        val batch = uris.take(4)
        val targetKey = act.globalKey
        val targetAddress = act.address
        val isFederated = targetAddress.contains('/')

        fun updateUpload(ui: TerminalImageUploadUi?) {
            _state.update { s ->
                val cur = s.activeTerminal
                if (cur?.globalKey == targetKey) {
                    s.copy(activeTerminal = cur.copy(imageUpload = ui))
                } else {
                    s
                }
            }
        }

        activeImageUploadJob = scope.launch(Dispatchers.IO) {
            var sentCount = 0
            var totalSentBytes = 0L
            var lastError: String? = null
            try {
                for ((idx, uri) in batch.withIndex()) {
                    val curIdx = idx + 1
                    val total = batch.size
                    updateUpload(
                        TerminalImageUploadUi(
                            fileName = if (total > 1) "图片 $curIdx/$total" else "正在读取图片",
                            currentIndex = curIdx,
                            totalCount = total,
                            stageLabel = "正在压缩与校准方向…",
                            progress = null,
                        ),
                    )
                    val prepRes = TerminalImageSender.prepareImage(
                        context = appContext,
                        uri = uri,
                        isFederatedRemote = isFederated,
                    )
                    val prepared = prepRes.getOrNull()
                    if (prepared == null) {
                        lastError = prepRes.exceptionOrNull()?.message ?: "图片读取失败"
                        continue
                    }

                    val canShowChunkProgress = !isFederated &&
                        prepared.bytes.size > CoreClient.PUT_CHUNK_THRESHOLD_BYTES &&
                        client.hello.hasMethod("terminal.put_begin")
                    updateUpload(
                        TerminalImageUploadUi(
                            fileName = prepared.fileName,
                            currentIndex = curIdx,
                            totalCount = total,
                            stageLabel = if (isFederated) "正在经中继上传…" else "正在上传…",
                            progress = if (canShowChunkProgress) 0f else null,
                            sizeBytes = prepared.bytes.size.toLong(),
                        ),
                    )

                    val putRes = try {
                        client.putTerminalFile(
                            address = targetAddress,
                            fileName = prepared.fileName,
                            bytes = prepared.bytes,
                            onProgress = if (canShowChunkProgress) {
                                { pct ->
                                    updateUpload(
                                        TerminalImageUploadUi(
                                            fileName = prepared.fileName,
                                            currentIndex = curIdx,
                                            totalCount = total,
                                            stageLabel = "正在上传…",
                                            progress = pct,
                                            sizeBytes = prepared.bytes.size.toLong(),
                                        ),
                                    )
                                }
                            } else {
                                null
                            },
                        )
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        lastError = t.message?.take(90) ?: "上传失败"
                        continue
                    }

                    // Guard against terminal switch during async upload
                    val liveAct = _state.value.activeTerminal
                    if (liveAct?.globalKey != targetKey || !liveAct.isConnected) break

                    val safePath = TerminalImageSender.formatInjectedPath(putRes.path)
                    if (safePath.isNotEmpty()) {
                        val bracketed = liveAct.emulator.snapshot().bracketedPasteMode
                        if (bracketed) {
                            // Pure bracketed-pasted path triggers instant `[Image #N]` attachment in Claude Code / Pi / Codex
                            sendTerminalRawBytes(VtKeyEncoder.encodeText(safePath, bracketedPaste = true))
                            delay(25L)
                            sendTerminalRawBytes(byteArrayOf(' '.code.toByte()))
                        } else {
                            sendTerminalRawBytes("$safePath ".toByteArray(Charsets.UTF_8))
                        }
                        sentCount++
                        totalSentBytes += putRes.bytes
                        if (curIdx < total) delay(60L)
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } finally {
                updateUpload(null)
                if (activeImageUploadJob?.isActive != true) activeImageUploadJob = null
            }

            val sizeText = TerminalImageSender.formatCompactBytes(totalSentBytes)
            when {
                sentCount > 0 && lastError == null -> {
                    val label = if (sentCount == 1) {
                        "已发送图片 ($sizeText)，可补充文字后发送"
                    } else {
                        "已发送 $sentCount 张图片 ($sizeText)"
                    }
                    flashToast(label)
                }
                sentCount > 0 && lastError != null -> {
                    flashToast("已发送 $sentCount/${batch.size} 张图片，部分失败：$lastError")
                }
                lastError != null -> {
                    flashToast("图片发送失败：$lastError")
                }
            }
        }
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
        activeImageUploadJob?.cancel()
        activeImageUploadJob = null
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

    private data class HostRediscoverResult(
        val hostLabel: String,
        val removedCount: Int = 0,
        val addedCount: Int = 0,
        val failedCount: Int = 0,
        val probedParents: Int = 0,
        val error: String? = null,
    )

    /**
     * Clears all managed bridged/relayed downstream machines on the directly connected 0-level entry host(s)
     * (strictly preserving 1-hop direct SSH machines & inbound reverse HC mounts), then probes every online
     * 1-hop direct jump host once and re-bridges all valid downstream servers.
     */
    fun rediscoverDownstream(
        hostId: String? = null,
        onDone: ((String) -> Unit)? = null,
    ) {
        val requestedIds = if (hostId != null) {
            listOf(hostId)
        } else {
            sessions.entries
                .filter { it.value.currentClient() != null }
                .map { it.key }
        }
        if (requestedIds.isEmpty()) {
            val msg = "暂无在线入口主机，无法重发现下游服务器"
            flashToast(msg)
            onDone?.invoke(msg)
            return
        }
        val toRun = requestedIds.filter { inFlightRediscoverHosts.add(it) }
        if (toRun.isEmpty()) {
            val msg = "正在重新发现下游服务器，请稍候…"
            flashToast(msg)
            onDone?.invoke(msg)
            return
        }

        _state.update { s -> s.copy(rediscoveringHostIds = s.rediscoveringHostIds + toRun) }
        flashToast("正在清空旧借道并重新发现下游服务器…")

        scope.launch(Dispatchers.IO) {
            try {
                val results = coroutineScope {
                    toRun.map { hid -> async { rediscoverSingleHostDownstream(hid) } }.awaitAll()
                }
                val summary = formatRediscoverSummary(results)
                flashToast(summary)
                onDone?.invoke(summary)
            } finally {
                for (hid in toRun) inFlightRediscoverHosts.remove(hid)
                _state.update { s -> s.copy(rediscoveringHostIds = s.rediscoveringHostIds - toRun.toSet()) }
            }
        }
    }

    private suspend fun rediscoverSingleHostDownstream(hostId: String): HostRediscoverResult {
        val session = sessions[hostId] ?: return HostRediscoverResult(hostLabel = hostId, error = "节点不存在")
        val snap = session.snapshot.value
        val hostLabel = snap.config.displayTitle
        val client = session.currentClient()
            ?: return HostRediscoverResult(hostLabel = hostLabel, error = "入口主机当前离线")

        // Phase 1: Clear ONLY managed bridged/relayed downstream machines on the 0-level entry host
        val initialMachines = runCatching { client.listMachines() }
            .getOrElse { return HostRediscoverResult(hostLabel = hostLabel, error = "读取主机列表失败") }
        val managedOld = initialMachines.filter { PeerSignatureParser.isManagedBridgedMachine(it) }
        var removedCount = 0
        for (old in managedOld) {
            if (peerEngine.removeLocalMachine(client, old.name).isSuccess) {
                removedCount++
            }
        }

        // Refresh clean baseline after cleanup so UI & deduplication sets are 100% consistent
        val baselineMachines = session.refreshMachinesNow(refreshDocs = false)
            ?: runCatching { client.listMachines() }.getOrDefault(emptyList())
        val entryCoreId = snap.coreId.takeIf { it.isNotBlank() }
            ?: client.hello.coreId.takeIf { it.isNotBlank() }

        // Phase 2: Probe every online 1-hop direct jump host in parallel & re-bridge valid downstream servers
        val directParents = baselineMachines.filter { m ->
            m.name.isNotBlank() &&
                !m.via &&
                !m.temporary &&
                !PeerSignatureParser.isInboundReverseMachine(m) &&
                m.isConnected &&
                PeerSignatureParser.isValidSshTarget(m.target) &&
                PeerSignatureParser.isValidSession(m.session)
        }
        val adapter = peerEngine.detectRelayAdapter(client)
        val probedParents = if (directParents.isEmpty()) {
            emptyList()
        } else {
            coroutineScope {
                directParents.map { parent ->
                    async {
                        neighborProbeGate.withPermit {
                            parent to peerEngine.probeMachineNeighbors(client, parent.name, parent.session)
                        }
                    }
                }.awaitAll()
            }
        }

        val usedNames = baselineMachines.map { it.name }.filter { it.isNotBlank() }.toMutableSet()
        val knownCoreIds = baselineMachines
            .filter { !it.temporary && !PeerSignatureParser.isInboundReverseMachine(it) && it.id.isNotBlank() }
            .map { it.id }
            .toMutableSet()
        if (entryCoreId != null) knownCoreIds.add(entryCoreId)

        var addedCount = 0
        var failedCount = 0
        for ((parent, parentSnap) in probedParents) {
            if (parentSnap.error != null) continue
            if (parent.id.isNotBlank() && !parentSnap.coreId.isNullOrBlank() && parentSnap.coreId != parent.id) {
                continue
            }
            for (nb in parentSnap.neighbors) {
                if (nb.via || nb.temporary || nb.isReversePeer) continue
                val cid = nb.coreId?.takeIf { it.isNotBlank() } ?: continue
                if (cid in knownCoreIds) continue
                if (nb.remoteState != "connected") continue
                if (!PeerSignatureParser.isValidSshTarget(nb.sanitizedTarget)) continue
                if (!PeerSignatureParser.isValidSession(nb.session)) continue

                val viaCmd = NativePeerEngine.buildRelayViaCommand(
                    adapter = adapter,
                    parentName = parent.name,
                    parentTarget = parent.target,
                    destTarget = nb.sanitizedTarget,
                ) ?: continue
                val localName = PeerSignatureParser.pickLocalRelayAlias(
                    remoteName = nb.remoteName,
                    parentName = parent.name,
                    usedNames = usedNames,
                ) ?: continue

                val addRes = peerEngine.addBridgedMachine(
                    client = client,
                    localName = localName,
                    viaCmd = viaCmd,
                    session = nb.session,
                    expectedCoreId = cid,
                )
                if (addRes.isSuccess) {
                    addedCount++
                    usedNames.add(localName)
                    knownCoreIds.add(cid)
                } else {
                    failedCount++
                }
            }
        }

        // Phase 3: Atomically sync machines + layout docs + topology neighbors
        session.refreshMachinesNow(refreshDocs = true)
        if (probedParents.isNotEmpty()) {
            _state.update { s ->
                val merged = LinkedHashMap<String, RemoteNeighborSnapshot>(s.neighborsByHost[hostId].orEmpty())
                for ((parent, parentSnap) in probedParents) {
                    merged[parent.name] = parentSnap
                }
                s.copy(neighborsByHost = s.neighborsByHost + (hostId to merged))
            }
        }
        refreshTopologyHost(hostId, forceNeighbors = true)

        return HostRediscoverResult(
            hostLabel = hostLabel,
            removedCount = removedCount,
            addedCount = addedCount,
            failedCount = failedCount,
            probedParents = directParents.size,
        )
    }

    private fun formatRediscoverSummary(results: List<HostRediscoverResult>): String {
        val errors = results.filter { it.error != null }
        if (errors.size == results.size) {
            return "重发现失败：${errors.first().error}"
        }
        val removed = results.sumOf { it.removedCount }
        val added = results.sumOf { it.addedCount }
        val failed = results.sumOf { it.failedCount }
        val probed = results.sumOf { it.probedParents }
        return when {
            removed == 0 && added == 0 && failed == 0 ->
                if (probed > 0) "重发现完成：已扫描 $probed 台一级节点，暂无可接入下游" else "当前 0 级入口暂无在线一级节点"
            failed > 0 ->
                "重发现完成：清空 $removed 台，接入 $added 台，失败 $failed 台"
            else ->
                "重发现完成：清空 $removed 台，接入 $added 台下游节点"
        }
    }

    fun refreshTopologyHost(hostId: String, forceNeighbors: Boolean = false) {
        val session = sessions[hostId] ?: return
        val client = session.currentClient() ?: return
        if (client.isClosed) return
        if (!forceNeighbors && !inFlightTopologyRefreshHosts.add(hostId)) return

        scope.launch(Dispatchers.IO) {
            try {
                val prevCap = _state.value.peerCapabilityByHost[hostId]
                val needCapCheck = forceNeighbors || prevCap == null || !prevCap.checked || !prevCap.available
                val capJob = if (needCapCheck) async { peerEngine.checkHubEligibility(client) } else null
                val linksJob = async { peerEngine.listPeers(client) }
                val machinesJob = if (forceNeighbors) async { session.refreshMachinesNow() } else null
                val cap = capJob?.await() ?: prevCap
                val links = linksJob.await()
                val freshMachines = machinesJob?.await() ?: session.snapshot.value.machines

                _state.update { s ->
                    s.copy(
                        peerCapabilityByHost = if (cap != null) s.peerCapabilityByHost + (hostId to cap) else s.peerCapabilityByHost,
                        peerLinksByHost = s.peerLinksByHost + (hostId to links),
                    )
                }

                // Read-only 1st-hop neighbor probing across online permanent machines (excluding temporary/inbound reverse mounts)
                val now = System.currentTimeMillis()
                val existing = _state.value.neighborsByHost[hostId].orEmpty()
                val toProbe = freshMachines
                    .filter { m ->
                        m.isConnected &&
                            m.name.isNotBlank() &&
                            !m.temporary &&
                            !PeerSignatureParser.isInboundReverseMachine(m)
                    }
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
                                peerEngine.probeMachineNeighbors(client, m.name, m.session)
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
            } finally {
                inFlightTopologyRefreshHosts.remove(hostId)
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
            val verifiedLive = res.ok &&
                res.link != null &&
                refreshedLinks.any { it.linkId == res.link.linkId && it.isLive }
            val msg = when {
                verifiedLive -> {
                    val finalAlias = res.link!!.alias.takeIf { it.isNotBlank() } ?: request.alias.ifBlank { "peer" }
                    "已在 ${request.consumer} 挂载 HC 设备「$finalAlias」"
                }
                res.ok -> "反向挂载建立后守护进程未保持存活，请重试或检查中枢 SSH/守护状态"
                else -> res.error ?: "反向挂载失败"
            }
            onResult(verifiedLive, if (verifiedLive) res.link?.linkId else null, msg)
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
            val msg = if (!res.ok) {
                res.error ?: "断开失败"
            } else {
                val alias = res.link?.alias?.takeIf { it.isNotBlank() } ?: "设备"
                val machine = res.link?.consumer?.machine ?: consumerName ?: "远端"
                when (res.link?.cleanupState) {
                    "removed" -> "已断开并从 $machine 移除设备「$alias」"
                    "cleaning" -> "已切断中枢桥接 · 远端设备「$alias」正在清理"
                    null -> "已断开反向通道"
                    else -> "已切断中枢桥接，但 $machine 上「$alias」移除未确认，请检查远端 hc machine ls"
                }
            }
            onDone(msg)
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
            val msg = if (!res.ok) {
                res.error ?: "操作失败"
            } else {
                val unconfirmed = res.links.filter { it.cleanupState != null && it.cleanupState != "removed" }
                when {
                    unconfirmed.isEmpty() -> "已断开全部反向 HC 链路并移除远端临时设备"
                    unconfirmed.all { it.cleanupState == "cleaning" } -> "已切断全部中枢桥接 · ${unconfirmed.size} 条远端设备正在清理"
                    else -> "已切断全部中枢桥接，但有 ${unconfirmed.size} 条远端设备未确认移除"
                }
            }
            onDone(msg)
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
            if (ext.consumerMachine == "local") {
                sessions[hostId]?.refreshMachinesNow()
            } else {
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
            }
            if (res.isSuccess) {
                val loc = if (ext.consumerMachine == "local") "入口中枢" else ext.consumerMachine
                onDone(true, "已从 $loc 移除临时设备「${ext.alias}」")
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
        private const val MAX_RADAR_SUMMARIES = 12
        private const val MAX_DISMISSED_TURNS = 120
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
    }
}
