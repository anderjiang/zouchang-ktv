package com.winktv.server

import com.winktv.data.db.KtvDatabase
import com.winktv.data.settings.KtvSettingsSnapshot
import com.winktv.data.settings.KtvSettingsStore
import com.winktv.data.settings.VolumeStartupStrategy
import com.winktv.data.storage.AppPaths
import com.winktv.data.storage.WindowsStorageVolumeProvider
import com.winktv.domain.parser.ChannelMap
import com.winktv.domain.parser.FileNameParser
import com.winktv.domain.parser.TinyPinyinInitials
import com.winktv.domain.player.KtvPlaybackState
import com.winktv.domain.player.KtvPlayer
import com.winktv.domain.player.KtvPlayerState
import com.winktv.domain.scan.LibraryManager
import com.winktv.domain.scan.MediaLibraryScanner
import com.winktv.domain.scan.ScanOptions
import com.winktv.domain.scan.ScanSummary
import com.winktv.domain.youtube.NewPipeYouTubeService
import com.winktv.playback.mpv.MpvAudioChannelAutoDetector
import com.winktv.playback.mpv.MpvKtvPlayer
import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoWSD.WebSocketFrame
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.File
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Windows 桌面版核心協調器（取代 Android KtvControlService + MediaScanService + StorageEventReceiver）：
 * 統一管理資料庫、設定、播放器、區網伺服器、USB 熱插拔監測與背景掃描。
 */
class KtvController(
    val settingsStore: KtvSettingsStore = KtvSettingsStore(AppPaths.settingsFile()),
    val database: KtvDatabase = KtvDatabase(AppPaths.databaseFile()),
    playerFactory: () -> KtvPlayer = { MpvKtvPlayer() }
) : Closeable {
    data class ServerStatus(
        val state: State = State.STARTING,
        val port: Int = 0,
        val lanIp: String? = null,
        val error: String? = null
    ) {
        enum class State { STARTING, RUNNING, FAILED }

        fun urlOrNull(): String? =
            if (state == State.RUNNING && port > 0 && !lanIp.isNullOrBlank()) "http://$lanIp:$port" else null
    }

    data class ScanStatus(
        val scanning: Boolean = false,
        val label: String = "",
        val lastSummary: ScanSummary? = null,
        val lastCompletedAt: Long = 0L
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val playerCommandExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "winktv-player-cmd").apply { isDaemon = true }
    }
    private val serverMutex = Mutex()
    @Volatile private var isDestroyed = false

    val volumeProvider = WindowsStorageVolumeProvider(
        customLocalFoldersProvider = { settingsStore.load().localLibraryFolders }
    )
    val player: KtvPlayer = playerFactory()
    val youtubeService = NewPipeYouTubeService(maxHeight = settingsStore.load().youtubeMaxHeight)
    val pinAuth = PinAuthManager(settingsStore)
    val libraryManager = LibraryManager(database, volumeProvider)

    private val _serverStatus = MutableStateFlow(ServerStatus())
    val serverStatus: StateFlow<ServerStatus> = _serverStatus.asStateFlow()

    private val _scanStatus = MutableStateFlow(ScanStatus())
    val scanStatus: StateFlow<ScanStatus> = _scanStatus.asStateFlow()

    private val _remoteDpadEvents = MutableSharedFlow<String>(extraBufferCapacity = 32)
    val remoteDpadEvents: SharedFlow<String> = _remoteDpadEvents.asSharedFlow()

    private val _playbackNotices = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val playbackNotices: SharedFlow<String> = _playbackNotices.asSharedFlow()

    @Volatile private var server: KtvHttpWebSocketServer? = null
    @Volatile private var serverStartError: String? = null
    private var lastAddress = ""
    private val wasEnded = AtomicBoolean(false)
    private val wasError = AtomicBoolean(false)
    @Volatile private var lastErrorTrackId: String? = null
    private val consecutiveErrors = AtomicInteger(0)
    private val stateJobLock = Any()
    private val playCountLock = Any()
    private val playCountTracker = PlaybackPlayCountTracker()
    private var errorSkipJob: Job? = null
    private var nextTrackJob: Job? = null
    private var lastRemovableRoots: Set<String> = emptySet()

    val backend: SqliteKtvControlBackend = SqliteKtvControlBackend(
        db = database,
        player = player,
        settingsStore = settingsStore,
        onRemoteDpad = { key -> _remoteDpadEvents.tryEmit(key) },
        backgroundScope = scope,
        channelDetector = MpvAudioChannelAutoDetector::detect,
        youtubeService = youtubeService,
        onPlaybackNotice = { msg ->
            _playbackNotices.tryEmit(msg)
            server?.broadcast("error", mapOf("message" to msg))
        }
    )

    private fun samplePlayCountThreshold(state: KtvPlayerState) {
        if (isDestroyed) return
        val songId = synchronized(playCountLock) {
            playCountTracker.onPlayerState(state)
        } ?: return
        scope.launch {
            runCatching { backend.recordSongPlayed(songId) }
        }
    }

    fun checkExternalDatabaseChangesAsync() {
        if (isDestroyed) return
        scope.launch { checkExternalDatabaseChanges() }
    }

    private suspend fun checkExternalDatabaseChanges() {
        if (isDestroyed) return
        val changed = runCatching { database.pollExternalChanges() }.getOrDefault(false)
        if (changed) {
            server?.broadcast("library.changed", mapOf("epoch" to database.songsCacheEpoch))
        }
    }

    fun start(
        startHttpServer: Boolean = true,
        runInitialScan: Boolean = true,
        scanLocalOnStartup: Boolean = false
    ) {
        val initial = settingsStore.load()
        applyPlayerSettings(initial, applyStartupVolume = true)
        lastRemovableRoots = currentRemovablePaths()

        if (startHttpServer) {
            scope.launch {
                serverMutex.withLock {
                    if (isDestroyed) return@withLock
                    try {
                        val (startedServer, actualPort) = startServerWithFallback(initial.serverPort)
                        if (isDestroyed) {
                            runCatching { startedServer.stop() }
                            return@withLock
                        }
                        server = startedServer
                        serverStartError = if (actualPort == initial.serverPort) null
                        else "Port ${initial.serverPort} 已被占用或攔截，已改用 Port $actualPort"
                    } catch (e: Exception) {
                        server = null
                        serverStartError = e.message ?: "Port ${initial.serverPort} 啟動失敗"
                    }
                    if (!isDestroyed) {
                        refreshServerStatusLocked(broadcastIfChanged = false)
                    }
                }
            }
        }

        // 監聽播放狀態變化：通知手機端、非同步自動切下一首、錯誤跳過保護
        scope.launch {
            player.state.distinctUntilChanged { old, new ->
                old.copy(positionMs = 0L) == new.copy(positionMs = 0L)
            }.collect { state ->
                samplePlayCountThreshold(state)
                server?.broadcast("player.changed", KtvPlayerStateWire.toMap(state))
                if (state.playbackState == KtvPlaybackState.READY && state.isPlaying) {
                    consecutiveErrors.set(0)
                    wasError.set(false)
                    lastErrorTrackId = null
                }
                if (state.playbackState == KtvPlaybackState.ENDED) {
                    if (wasEnded.compareAndSet(false, true)) {
                        synchronized(stateJobLock) {
                            if (nextTrackJob?.isActive != true) {
                                nextTrackJob = scope.launch { backend.startNext() }
                            }
                        }
                    }
                } else {
                    wasEnded.set(false)
                }
                if (state.playbackState == KtvPlaybackState.ERROR) {
                    val failedId = state.currentTrack?.id
                    val isNewError = wasError.compareAndSet(false, true) ||
                        (failedId != null && failedId != lastErrorTrackId)
                    if (isNewError) {
                        lastErrorTrackId = failedId
                        val errs = consecutiveErrors.incrementAndGet()
                        val title = state.currentTrack?.title ?: "未知歌曲"
                        val errDetail = state.errorMessage?.let { " — $it" }.orEmpty()
                        _playbackNotices.tryEmit("播放失敗：《$title》$errDetail")
                        synchronized(stateJobLock) {
                            errorSkipJob?.cancel()
                            if (errs <= MAX_CONSECUTIVE_ERROR_SKIPS) {
                                errorSkipJob = scope.launch {
                                    delay(600)
                                    // 於獨立協程執行切歌，避免新曲進入 BUFFERING 時在 state collector 中自我取消
                                    scope.launch {
                                        backend.handlePlaybackError(failedId)
                                    }
                                }
                            } else {
                                errorSkipJob = null
                                player.setPlaylist(emptyList())
                            }
                        }
                    }
                } else {
                    wasError.set(false)
                    lastErrorTrackId = null
                    synchronized(stateJobLock) {
                        errorSkipJob?.cancel()
                        errorSkipJob = null
                    }
                }
            }
        }

        scope.launch {
            database.queueDao().observeQueue().collect {
                server?.broadcast("queue.changed", backend.queue())
            }
        }
        scope.launch {
            database.favoriteDao().observeKeys().distinctUntilChanged().drop(1).collect {
                server?.broadcast("favorites.changed", mapOf("ok" to true))
            }
        }
        scope.launch {
            database.favoriteDao().observeLists().distinctUntilChanged().drop(1).collect {
                server?.broadcast("favorites.changed", mapOf("ok" to true))
            }
        }

        // 定期推播播放進度（1s/5s）、系統音量（3s）與區網位址檢查（15s）
        scope.launch {
            var lastSysVolAt = 0L
            var lastNetCheckAt = 0L
            while (!isDestroyed) {
                val interval = if (player.state.value.isPlaying) 1_000L else 5_000L
                delay(interval)
                val now = System.currentTimeMillis()
                if (now - lastNetCheckAt >= 15_000L) {
                    lastNetCheckAt = now
                    publishAddressIfChanged()
                }
                if (now - lastSysVolAt >= 3_000L) {
                    lastSysVolAt = now
                    player.refreshSystemVolume()
                }
                val currentSt = player.state.value
                if (currentSt.currentTrack != null) {
                    samplePlayCountThreshold(currentSt)
                    server?.broadcast("player.position", KtvPlayerStateWire.toMap(currentSt))
                }
            }
        }

        // 輪詢 Windows USB 隨身碟插拔狀態與跨進程資料庫變更（例如 SongMgr.exe）
        scope.launch {
            while (!isDestroyed) {
                delay(3_000L)
                checkUsbMountChanges()
                checkExternalDatabaseChanges()
            }
        }

        if (runInitialScan) {
            scope.launch {
                val initialSettings = settingsStore.load()
                val preScanner = MediaLibraryScanner(
                    database = database,
                    parser = FileNameParser(TinyPinyinInitials(), defaultChannelMap = initialSettings.defaultChannelMap),
                    volumeProvider = volumeProvider
                )
                preScanner.deactivateRemovableVolumes(initialSettings.removeUnavailableFromQueue)
                val resumed = backend.startNext()
                if (scanLocalOnStartup) {
                    scanLocalAsync(deactivateRemovable = false)
                }
                if (!resumed) {
                    backend.startIdlePublicPlaybackIfNeeded()
                }
            }
        }
    }

    fun serverUrl(): String {
        val port = serverPort()
        if (port <= 0) return "http://0.0.0.0:0"
        val ip = LanAddressResolver.ipv4Addresses().firstOrNull() ?: "0.0.0.0"
        return "http://$ip:$port"
    }

    fun serverPort(): Int = server?.listeningPort?.takeIf { it > 0 } ?: 0
    fun connectedClients(): Int = server?.connectedClientCount() ?: 0
    fun serverError(): String? = serverStartError

    fun refreshNetworkAddress() {
        scope.launch { publishAddressIfChanged() }
    }

    fun addSong(songId: String, insertFirst: Boolean = false, requestedBy: String? = null) {
        scope.launch { addSongAsync(songId, insertFirst, requestedBy) }
    }

    suspend fun addSongAsync(songId: String, insertFirst: Boolean = false, requestedBy: String? = null): Boolean = try {
        consecutiveErrors.set(0)
        backend.add(songId, insertFirst, requestedBy)
        true
    } catch (e: Exception) {
        _playbackNotices.tryEmit(e.message ?: "點歌失敗")
        false
    }

    fun playNextFromQueue() {
        scope.launch {
            consecutiveErrors.set(0)
            backend.startNext()
        }
    }

    /**
     * 在專屬單一背景執行緒循序執行播放器命令，避免 Swing EDT 直接阻塞在 libmpv 原生鎖上。
     */
    fun runPlayerCommandAsync(action: (KtvPlayer) -> Unit) {
        if (isDestroyed || playerCommandExecutor.isShutdown) return
        runCatching {
            playerCommandExecutor.execute {
                if (!isDestroyed) {
                    runCatching { action(player) }
                }
            }
        }
    }

    fun togglePlayOrStartIdle() {
        scope.launch {
            if (player.state.value.currentTrack == null) {
                consecutiveErrors.set(0)
                if (!backend.startNext()) {
                    _playbackNotices.tryEmit("待播清單為空，請先點歌")
                }
            } else {
                player.togglePlayPause()
            }
        }
    }

    fun moveQueueEntry(entryId: String, position: Int) {
        scope.launch { runCatching { backend.reorder(entryId, position) } }
    }

    fun removeQueueEntry(entryId: String) {
        scope.launch { runCatching { backend.remove(entryId) } }
    }

    fun setQueueEntryKey(entryId: String, keySemitones: Int?) {
        scope.launch { runCatching { backend.setQueueKey(entryId, keySemitones) } }
    }

    suspend fun setSongPreferredKeyAsync(songId: String, keySemitones: Int?): Result<Int?> = runCatching {
        backend.setSongPreferredKey(songId, keySemitones)
    }

    fun clearQueue() {
        scope.launch { runCatching { backend.clearQueue() } }
    }

    suspend fun toggleFavoriteAsync(songId: String, currentlyFavorite: Boolean, listId: String? = null) {
        runCatching {
            if (currentlyFavorite) backend.removeFavorite(songId, listId) else backend.addFavorite(songId, listId)
        }
    }

    suspend fun createFavoriteListAsync(name: String): Result<String> = runCatching {
        backend.createFavoriteList(name)["id"] as String
    }

    suspend fun renameFavoriteListAsync(listId: String, name: String): Result<Unit> = runCatching {
        backend.renameFavoriteList(listId, name)
        Unit
    }

    suspend fun deleteFavoriteListAsync(listId: String): Result<Unit> = runCatching {
        backend.deleteFavoriteList(listId)
    }

    suspend fun setSongFavoriteListsAsync(songId: String, listIds: List<String>): Result<List<String>> = runCatching {
        backend.setSongFavoriteLists(songId, listIds)
    }

    suspend fun setSongChannelMapAsync(songId: String, channelMap: ChannelMap): ChannelMap? = try {
        backend.setSongChannelMap(songId, channelMap)
    } catch (_: Exception) {
        null
    }

    suspend fun cycleSongChannelMapAsync(songId: String): ChannelMap? = try {
        backend.cycleSongChannelMap(songId)
    } catch (_: Exception) {
        null
    }

    fun saveAppVolumePreference(volume: Int) {
        settingsStore.saveLastAppVolume(volume)
    }

    fun saveAppVolumePreferenceAsync(volume: Int) {
        scope.launch {
            runCatching { settingsStore.saveLastAppVolume(volume) }
        }
    }

    suspend fun scanLocalAsync(deactivateRemovable: Boolean = false, forceRefresh: Boolean = false): ScanSummary {
        _scanStatus.value = _scanStatus.value.copy(scanning = true, label = "正在掃描本機曲庫…")
        var completedSummary: ScanSummary? = null
        try {
            val settings = settingsStore.load()
            val scanner = MediaLibraryScanner(
                database = database,
                parser = FileNameParser(TinyPinyinInitials(), defaultChannelMap = settings.defaultChannelMap),
                volumeProvider = volumeProvider
            )
            val summary = scanner.scanLocal(
                options = ScanOptions(
                    excludedPaths = settings.excludedPaths,
                    removeUnavailableFromQueue = settings.removeUnavailableFromQueue,
                    forceRefresh = forceRefresh
                ),
                deactivateRemovable = deactivateRemovable
            )
            completedSummary = summary
            _scanStatus.value = ScanStatus(
                scanning = false,
                label = "本機掃描完成（共 ${summary.scannedFiles} 首，更新 ${summary.changedFiles} 首）",
                lastSummary = summary,
                lastCompletedAt = System.currentTimeMillis()
            )
            if (!deactivateRemovable) {
                backend.startIdlePublicPlaybackIfNeeded()
            }
            return summary
        } finally {
            if (completedSummary == null) {
                _scanStatus.value = _scanStatus.value.copy(scanning = false, label = "本機掃描已中止")
            }
        }
    }

    suspend fun scanRemovableAsync(
        targetDirectory: File? = null,
        forceRefresh: Boolean = false
    ): ScanSummary {
        val startLabel = if (targetDirectory != null) {
            "正在掃描指定 USB 資料夾：${targetDirectory.name.ifBlank { targetDirectory.absolutePath }}…"
        } else {
            "正在掃描 USB 隨身碟曲庫…"
        }
        _scanStatus.value = _scanStatus.value.copy(scanning = true, label = startLabel)
        var completedSummary: ScanSummary? = null
        try {
            val settings = settingsStore.load()
            val scanner = MediaLibraryScanner(
                database = database,
                parser = FileNameParser(TinyPinyinInitials(), defaultChannelMap = settings.defaultChannelMap),
                volumeProvider = volumeProvider
            )
            val scanOptions = ScanOptions(
                excludedPaths = settings.excludedPaths,
                removeUnavailableFromQueue = settings.removeUnavailableFromQueue,
                forceRefresh = forceRefresh
            )
            val summary = if (targetDirectory != null) {
                scanner.scanRemovableDirectory(targetDirectory, scanOptions)
            } else {
                scanner.scanRemovable(scanOptions)
            }
            completedSummary = summary
            _scanStatus.value = ScanStatus(
                scanning = false,
                label = buildString {
                    append("USB 掃描完成（共 ${summary.scannedFiles} 首，新增/更新 ${summary.changedFiles} 首")
                    if (summary.skippedDuplicateFiles > 0) append("，略過本機重複 ${summary.skippedDuplicateFiles} 首")
                    append("）")
                },
                lastSummary = summary,
                lastCompletedAt = System.currentTimeMillis()
            )
            backend.startIdlePublicPlaybackIfNeeded()
            return summary
        } finally {
            if (completedSummary == null) {
                _scanStatus.value = _scanStatus.value.copy(scanning = false, label = "USB 掃描已中止")
            }
        }
    }

    suspend fun applySettingsAsync(previous: KtvSettingsSnapshot, updated: KtvSettingsSnapshot): Result<Unit> =
        withContext(Dispatchers.IO) {
            if (previous.serverPort != updated.serverPort || server == null) {
                val portResult = serverMutex.withLock { restartHttpServerInternal(updated.serverPort) }
                if (portResult.isFailure) {
                    return@withContext portResult
                }
            }
            settingsStore.save(updated)
            applyPlayerSettings(updated, applyStartupVolume = false)
            youtubeService.maxHeight = updated.youtubeMaxHeight
            backend.onPublicPlaybackSettingsChanged(previous, updated)
            if (previous.lanPin != updated.lanPin) {
                pinAuth.invalidateTokens()
                server?.closeAllSockets("PIN 設定已更新，請重新驗證", WebSocketFrame.CloseCode.PolicyViolation)
            }
            if (previous.localLibraryFolders != updated.localLibraryFolders ||
                previous.excludedPaths != updated.excludedPaths
            ) {
                scope.launch { scanLocalAsync(deactivateRemovable = false) }
            }
            Result.success(Unit)
        }

    private fun applyPlayerSettings(snapshot: KtvSettingsSnapshot, applyStartupVolume: Boolean) {
        player.setResetKeyOnTrackChange(snapshot.resetKeyOnTrackChange)
        player.setResetVocalOnTrackChange(snapshot.resetVocalOnTrackChange, snapshot.defaultVocalMode)
        player.setPlaybackMode(snapshot.playbackMode)
        player.setMaxAppVolume(snapshot.maxAppVolume)
        player.setShowOsdLyricsAndInfo(snapshot.showSongInfoOnOsd)
        player.setAudioDevice(snapshot.audioDevice)
        if (applyStartupVolume) {
            player.setVocalMode(snapshot.defaultVocalMode)
            val targetVol = when (snapshot.volumeStartupStrategy) {
                VolumeStartupStrategy.REMEMBER_LAST -> snapshot.lastAppVolume
                VolumeStartupStrategy.SAFE_DEFAULT_80 -> 80
            }.coerceIn(0, snapshot.maxAppVolume)
            player.setAppVolume(targetVol)
        }
    }

    private suspend fun checkUsbMountChanges() {
        val current = currentRemovablePaths()
        if (current == lastRemovableRoots) return
        val removed = lastRemovableRoots - current
        val added = current - lastRemovableRoots
        lastRemovableRoots = current
        if (removed.isEmpty() && added.isEmpty()) return

        val settings = settingsStore.load()
        val scanner = MediaLibraryScanner(
            database = database,
            parser = FileNameParser(TinyPinyinInitials(), defaultChannelMap = settings.defaultChannelMap),
            volumeProvider = volumeProvider
        )
        for (path in removed) {
            scanner.markUnmounted(path, settings.removeUnmountedFromQueue)
        }
        for (path in added) {
            scanner.syncMountStatus(path)
        }
    }

    private fun currentRemovablePaths(): Set<String> =
        volumeProvider.mountedRoots()
            .filter { it.removable }
            .map {
                val trimmed = it.root.absolutePath.trimEnd('\\', '/')
                if (trimmed.length == 2 && trimmed[1] == ':' && trimmed[0].isLetter()) "$trimmed\\" else trimmed
            }
            .toSet()

    private fun restartHttpServerInternal(port: Int): Result<Unit> {
        if (port !in 1024..65535) return Result.failure(IllegalArgumentException("Port 必須介於 1024 至 65535"))
        val oldServer = server
        val oldPort = oldServer?.listeningPort?.takeIf { it > 0 }
        if (oldPort == port && verifyServerSelfProbe(port) == null) {
            serverStartError = null
            refreshServerStatusLocked(broadcastIfChanged = true)
            return Result.success(Unit)
        }
        val candidate = KtvHttpWebSocketServer(port, backend, pinAuth)
        try {
            candidate.start(KtvHttpWebSocketServer.WS_SOCKET_READ_TIMEOUT_MS, false)
            verifyServerSelfProbe(candidate.listeningPort)?.let { reason ->
                throw IllegalStateException(reason)
            }
        } catch (e: Exception) {
            runCatching { candidate.stop() }
            serverStartError = e.message ?: "Port $port 無法使用"
            refreshServerStatusLocked(broadcastIfChanged = false)
            return Result.failure(IllegalStateException("無法啟動 Port $port（可能已被佔用或防火牆攔截）", e))
        }

        return try {
            oldServer?.closeAllSockets("HTTP Port 已變更")
            oldServer?.stop()
            server = candidate
            serverStartError = null
            refreshServerStatusLocked(broadcastIfChanged = true)
            Result.success(Unit)
        } catch (e: Exception) {
            runCatching { candidate.stop() }
            server = oldServer
            serverStartError = e.message ?: "Port $port 切換失敗"
            refreshServerStatusLocked(broadcastIfChanged = false)
            Result.failure(IllegalStateException("無法啟動 Port $port", e))
        }
    }

    private fun startServerWithFallback(preferredPort: Int): Pair<KtvHttpWebSocketServer, Int> {
        var lastFailure: Exception? = null
        repeat(21) { offset ->
            if (isDestroyed) throw IllegalStateException("服務已關閉")
            val port = 1024 + ((preferredPort - 1024 + offset) % (65535 - 1024 + 1))
            val candidate = KtvHttpWebSocketServer(port, backend, pinAuth)
            try {
                candidate.start(KtvHttpWebSocketServer.WS_SOCKET_READ_TIMEOUT_MS, false)
                if (isDestroyed) {
                    runCatching { candidate.stop() }
                    throw IllegalStateException("服務已關閉")
                }
                val actualPort = candidate.listeningPort
                verifyServerSelfProbe(actualPort)?.let { reason ->
                    throw IllegalStateException(reason)
                }
                return candidate to actualPort
            } catch (e: Exception) {
                lastFailure = e
                runCatching { candidate.stop() }
            }
        }
        throw IllegalStateException("Port $preferredPort 至後續 20 個 Port 均無法啟動", lastFailure)
    }

    private fun verifyServerSelfProbe(port: Int): String? {
        val loopbackResult = probeInfoEndpoint("127.0.0.1", port)
        if (loopbackResult != ProbeOutcome.VALID) {
            return "Port $port 本機驗證未通過（可能被其他程式佔用）"
        }
        return null
    }

    private enum class ProbeOutcome { VALID, HIJACKED, UNREACHABLE }

    private fun probeInfoEndpoint(host: String, port: Int): ProbeOutcome {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL("http://$host:$port/api/v1/info").openConnection(Proxy.NO_PROXY) as HttpURLConnection).apply {
                connectTimeout = 350
                readTimeout = 350
                instanceFollowRedirects = false
                requestMethod = "GET"
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code == 200 && isValidDiyKtvInfoJson(body, port)) ProbeOutcome.VALID else ProbeOutcome.HIJACKED
        } catch (_: javax.net.ssl.SSLException) {
            ProbeOutcome.HIJACKED
        } catch (_: Exception) {
            ProbeOutcome.UNREACHABLE
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    private suspend fun publishAddressIfChanged() {
        if (serverMutex.isLocked) return
        serverMutex.withLock {
            refreshServerStatusLocked(broadcastIfChanged = true)
        }
    }

    private fun refreshServerStatusLocked(broadcastIfChanged: Boolean) {
        val port = serverPort()
        val lanIp = LanAddressResolver.ipv4Addresses().firstOrNull()
        val state = if (port > 0) ServerStatus.State.RUNNING else ServerStatus.State.FAILED
        _serverStatus.value = ServerStatus(
            state = state,
            port = port,
            lanIp = lanIp,
            error = serverStartError
        )
        val current = addressText()
        if (current != lastAddress) {
            lastAddress = current
            if (broadcastIfChanged && port > 0) {
                server?.broadcast("server.address", mapOf("url" to current))
            }
        }
    }

    private fun addressText(): String {
        val port = serverPort()
        if (port <= 0) return "區網伺服器尚未啟動"
        val addresses = LanAddressResolver.ipv4Addresses()
        return if (addresses.isEmpty()) "http://0.0.0.0:$port" else addresses.joinToString("  ") { "http://$it:$port" }
    }

    override fun close() {
        if (isDestroyed) return
        isDestroyed = true
        synchronized(stateJobLock) {
            errorSkipJob?.cancel()
            errorSkipJob = null
            nextTrackJob?.cancel()
            nextTrackJob = null
        }
        scope.coroutineContext[Job]?.cancel()
        runCatching { playerCommandExecutor.shutdownNow() }
        val activeServer = server
        server = null
        if (activeServer != null) {
            runCatching { activeServer.closeAllSockets("zouchang-ktv 已關閉") }
            runCatching { activeServer.stop() }
        }
        runCatching { player.release() }
        runCatching { database.close() }
    }

    companion object {
        private const val MAX_CONSECUTIVE_ERROR_SKIPS = 3

        fun isValidDiyKtvInfoJson(body: String, expectedPort: Int): Boolean {
            val trimmed = body.trim()
            if (!trimmed.startsWith("{") || !trimmed.endsWith("}")) return false
            val hasService = Regex("\"service\"\\s*:\\s*\"diyktv\"").containsMatchIn(trimmed)
            val hasPort = Regex("\"port\"\\s*:\\s*$expectedPort(?=[,}\\s])").containsMatchIn(trimmed)
            return hasService && hasPort
        }
    }
}
