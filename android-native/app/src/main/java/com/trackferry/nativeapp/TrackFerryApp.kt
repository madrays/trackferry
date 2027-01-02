package com.trackferry.nativeapp

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Network
import coil.ImageLoader
import coil.ImageLoaderFactory
import com.trackferry.nativeapp.data.AppPreferences
import com.trackferry.nativeapp.data.AudioCacheManager
import com.trackferry.nativeapp.data.NetworkRepository
import com.trackferry.nativeapp.data.localOwner
import com.trackferry.nativeapp.data.SandboxAudioGenerator
import com.trackferry.nativeapp.data.SandboxRepository
import com.trackferry.nativeapp.data.SwitchingRepository
import com.trackferry.nativeapp.data.TrackFerryRepository
import com.trackferry.nativeapp.design.DeviceTierDetector
import com.trackferry.nativeapp.design.TfHaptics
import com.trackferry.nativeapp.design.ThemePreset
import com.trackferry.nativeapp.model.PlaybackNotice
import com.trackferry.nativeapp.model.PerformanceTier
import com.trackferry.nativeapp.model.QualityTier
import com.trackferry.nativeapp.model.ClientMeInfo
import com.trackferry.nativeapp.model.RouteKind
import com.trackferry.nativeapp.model.RouteStatus
import com.trackferry.nativeapp.model.ServerConfig
import com.trackferry.nativeapp.network.ClientApiService
import com.trackferry.nativeapp.network.RouteSelector
import com.trackferry.nativeapp.network.ServerDiscovery
import com.trackferry.nativeapp.network.ServerGate
import com.trackferry.nativeapp.network.baseUrlFor
import com.trackferry.nativeapp.network.mergeServerUrls
import com.trackferry.nativeapp.network.connectionHint
import com.trackferry.nativeapp.player.AudioDspController
import com.trackferry.nativeapp.player.AppMvHost
import com.trackferry.nativeapp.player.MvController
import com.trackferry.nativeapp.player.PlaybackController
import com.trackferry.nativeapp.player.PlaybackStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * 应用单例容器：
 * - 0ms 同步初始化配置与曲库镜像；
 * - 通过 `SwitchingRepository` 在免登录测试模式与真实 TrackFerry 服务端之间热切换；
 * - 自动持久化主题、服务器配置、歌词偏移、译文开关与 EQ 预设。
 */
class TrackFerryApp : Application(), ImageLoaderFactory {
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    /** 界面发出的写入在这里跑：关抽屉、切页、切歌都不取消，结果照样送到。 */
    internal val writeScope = CoroutineScope(appScope.coroutineContext + Dispatchers.Main.immediate)

    lateinit var preferences: AppPreferences
        private set
    lateinit var haptics: TfHaptics
        private set
    lateinit var apiService: ClientApiService
        private set
    lateinit var routeSelector: RouteSelector
        private set
    lateinit var serverDiscovery: ServerDiscovery
        private set
    lateinit var sandboxRepository: SandboxRepository
        private set
    lateinit var networkRepository: NetworkRepository
        private set
    internal lateinit var nativeUpdates: com.trackferry.nativeapp.network.NativeUpdates
        private set
    lateinit var switchingRepository: SwitchingRepository
        private set
    lateinit var repository: TrackFerryRepository
        private set
    lateinit var audioGenerator: SandboxAudioGenerator
        private set
    lateinit var audioCacheManager: AudioCacheManager
        private set
    lateinit var audioDsp: AudioDspController
        private set
    lateinit var playbackStore: PlaybackStore
        private set
    lateinit var playbackController: PlaybackController
        private set

    lateinit var mv: MvController
        private set

    private val _themePreset = MutableStateFlow(ThemePreset.Night)
    val themePreset: StateFlow<ThemePreset> = _themePreset.asStateFlow()

    private val _themeMode = MutableStateFlow("system")
    val themeMode: StateFlow<String> = _themeMode.asStateFlow()

    private val _lightPreset = MutableStateFlow(ThemePreset.Mist)
    val lightPreset: StateFlow<ThemePreset> = _lightPreset.asStateFlow()

    private val _darkPreset = MutableStateFlow(ThemePreset.Night)
    val darkPreset: StateFlow<ThemePreset> = _darkPreset.asStateFlow()

    private val _performanceTier = MutableStateFlow(PerformanceTier.High)
    val performanceTier: StateFlow<PerformanceTier> = _performanceTier.asStateFlow()

    private val _serverConfig = MutableStateFlow(ServerConfig())
    val serverConfig: StateFlow<ServerConfig> = _serverConfig.asStateFlow()

    private val _currentMe = MutableStateFlow(com.trackferry.nativeapp.model.ClientMeInfo.Unconfirmed)
    val currentMe: StateFlow<com.trackferry.nativeapp.model.ClientMeInfo> = _currentMe.asStateFlow()
    private val _openExperience = MutableStateFlow(false)
    val openExperienceSheet: StateFlow<Boolean> = _openExperience.asStateFlow()
    fun openExperience() {
        if (signedIn() && _currentMe.value.userId > 0) {
            appScope.launch { if (confirmIdentity()) _openExperience.value = true }
        } else _openExperience.value = true
    }
    fun consumeExperience() { _openExperience.value = false }

    private val identityMutex = Mutex()
    private val _identityError = MutableStateFlow(false)
    val identityError = _identityError.asStateFlow()
    private val _identityHint = MutableStateFlow("")
    val identityHint = _identityHint.asStateFlow()
    private val _writingMode = MutableStateFlow(false)
    val writingMode = _writingMode.asStateFlow()

    @Synchronized
    fun refreshCurrentMe() {
        if (!signedIn()) return
        if (_currentMe.value.userId == 0L && !_identityError.value && routeJob?.isActive == true) return
        if (_identityError.value || activeBaseUrl().isBlank()) {
            checkRoute()
        } else appScope.launch { confirmIdentity() }
    }

    private fun onExperienceChanged(token: String) {
        if (token.isBlank() || token != _serverConfig.value.deviceToken || !networkRepository.canUseHomeControl) return
        networkRepository.setHomeControlAllowed(false)
        appScope.launch {
            if (_serverConfig.value.deviceToken == token) confirmIdentity(restart = true)
        }
    }

    private suspend fun confirmIdentity(restart: Boolean = false, retry: Boolean = true): Boolean = identityMutex.withLock {
        if (!signedIn()) return@withLock false
        readIdentity(_serverConfig.value, restart, retry)
    }

    private suspend fun readIdentity(config: ServerConfig, restart: Boolean, retry: Boolean = true): Boolean {
        val route = _routeStatus.value
        val base = route.baseUrlFor(config) ?: return false
        val server = route.serverId
        val known = preferences.knowsExperience(server)
        fun sameAccount(): Boolean {
            val now = _serverConfig.value
            val current = _routeStatus.value
            return now.deviceToken == config.deviceToken && now.serverId == config.serverId &&
                current.serverId == server && current.baseUrlFor(now) == base
        }
        if (!sameAccount()) return false
        val first = apiService.fetchMe(base, config.deviceToken, known, server)
        if (!sameAccount()) return false
        val response = if (retry && first.isFailure) apiService.fetchMe(base, config.deviceToken, known, server) else first
        return withContext(Dispatchers.Main.immediate) {
            if (!sameAccount()) return@withContext false
            val previous = _currentMe.value
            val me = response.getOrElse { error ->
                // 未收到账号信息时保留本机播放记录和队列，家庭控制等重新确认后才开放。
                networkRepository.setHomeControlAllowed(false)
                val hint = error.connectionHint()
                    ?: "暂时无法确认播放权限，请检查网络后重试"
                _identityHint.value = hint
                // 管理权限待核实期间暂停设置和扫描。纯听模式断网仍能用本机播放。
                if (!previous.isLocalPlayer || error !is java.io.IOException || restart) {
                    _currentMe.value = ClientMeInfo.Unconfirmed
                } else if (!_identityError.value) playbackStore.setErrorMessage(hint)
                _identityError.value = true
                return@withContext false
            }
            // 暂时待确认也不能让同一令牌换到另一名成员的本机数据。
            val owner = playbackController.listening.partition
            if (previous.userId > 0 && previous.userId != me.userId || owner.isNotBlank() && owner != me.localOwner()) {
                onTokenRejected(config.deviceToken, base.toHttpUrl())
                return@withContext false
            }
            if (me.isLocalPlayer || me.experienceMode == "home_control") preferences.rememberExperience(me.serverId)
            if (me.serverId.isNotBlank() && previous.userId == 0L) {
                withContext(Dispatchers.IO) {
                    audioCacheManager.bindDownloads(this@TrackFerryApp, me.serverId, me.userId, ::sameAccount)
                    if (sameAccount()) networkRepository.refreshDownloads()
                }
                if (!sameAccount()) return@withContext false
            }
            networkRepository.setHomeControlAllowed(me.canUseHomeControl)
            if (!me.canUseHomeControl) playbackController.forceLocalExperience()
            else if (previous.isLocalPlayer || restart || _identityError.value && owner.isNotBlank()) networkRepository.resumeHomeControl()
            playbackController.listening.bind(me, base, ::sameAccount)
            if (!sameAccount()) return@withContext false
            me.localOwner()?.let { avatars.bind(it) }
            _currentMe.value = me
            _identityError.value = false
            _identityHint.value = ""
            syncServerNetworkUrls(me.networkHomeUrl, me.networkAwayUrl, me.networkAwayRemoved)
            true
        }
    }

    suspend fun setExperience(mode: String): Result<Unit> {
        if (!_writingMode.compareAndSet(false, true)) return Result.failure(IllegalStateException("正在保存…"))
        val original = _serverConfig.value
        return try {
            identityMutex.withLock {
                runCatching {
                    check(signedIn() && original == _serverConfig.value && _currentMe.value.canChangeMode) { "账号已变化，请重新打开" }
                    val base = _routeStatus.value.baseUrlFor(original) ?: error("暂时无法确认，点此重试")
                    val restart = networkRepository.canUseHomeControl
                    networkRepository.setHomeControlAllowed(false)
                    val result = apiService.setExperience(base, original.deviceToken, mode)
                    check(readIdentity(original, restart)) { "暂时无法确认，点此重试" }
                    if (_currentMe.value.experienceMode != mode) {
                        result.getOrThrow()
                        error("播放权限已变化")
                    }
                }
            }
        } finally { _writingMode.value = false }
    }

    private val _routeStatus = MutableStateFlow(RouteStatus())
    val routeStatus: StateFlow<RouteStatus> = _routeStatus.asStateFlow()

    /** 登录页顶部的说明，例如设备被移除后被退回登录页的原因。 */
    private val _signInNotice = MutableStateFlow<String?>(null)
    val signInNotice: StateFlow<String?> = _signInNotice.asStateFlow()

    private var routeJob: Job? = null
    // 首次确认身份后，前台恢复或切网仍可能取消正在探测的任务。由接手的任务补同步。
    private var syncPending = false

    @Volatile
    private var foreground = false
    internal val avatars by lazy { com.trackferry.nativeapp.data.LocalAvatars(this) }
    internal val downloadFollows by lazy { com.trackferry.nativeapp.data.DownloadFollows(this) }

    /** 封面和接口共用一个客户端，令牌与明文限制才管得到图片请求。 */
    override fun newImageLoader(): ImageLoader =
        ImageLoader.Builder(this).okHttpClient { apiService.okHttpClient() }.build()

    override fun onCreate() {
        super.onCreate()
        com.trackferry.nativeapp.core.DiagLog.init(this)
        com.trackferry.nativeapp.core.BrandCatalog.init(this)
        preferences = AppPreferences(this)
        haptics = TfHaptics(this)
        apiService = ClientApiService(
            OkHttpClient.Builder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .addInterceptor(com.trackferry.nativeapp.network.DiagNetInterceptor)
                .addInterceptor(
                    ServerGate(
                        config = { _serverConfig.value },
                        activeBaseUrl = ::activeBaseUrl,
                        onTokenRejected = ::onTokenRejected,
                        allowHome = { ::networkRepository.isInitialized && networkRepository.canUseHomeControl },
                        onExperienceChanged = ::onExperienceChanged,
                    ),
                )
                .build(),
        )
        routeSelector = RouteSelector(apiService)
        serverDiscovery = ServerDiscovery(this)

        _themePreset.value = preferences.loadThemePreset()
        _themeMode.value = preferences.loadThemeMode()
        _lightPreset.value = preferences.loadLightPreset()
        _darkPreset.value = preferences.loadDarkPreset()
        _performanceTier.value = preferences.loadPerformanceTier(DeviceTierDetector.detect(this))
        val savedConfig = preferences.loadServerConfig()
        val migrated = preferences.migrateLegacyServer(savedConfig)
        _serverConfig.value = migrated ?: savedConfig
        if (_serverConfig.value.isSandboxMode) _currentMe.value = com.trackferry.nativeapp.model.ClientMeInfo()
        if (migrated != null) _signInNotice.value = "已经换成新版 App，请重新登录一次"
        _routeStatus.value = idleRoute(_serverConfig.value)

        sandboxRepository = SandboxRepository()
        networkRepository = NetworkRepository(
            context = this,
            apiService = apiService,
            routeSelector = routeSelector,
            serverConfigProvider = { _serverConfig.value },
            routeStatusProvider = { _routeStatus.value },
            onAuthenticated = ::updateServerConfig,
            scope = appScope,
            isOnWifiProvider = { isOnWifi() },
            audioCacheManagerProvider = { if (::audioCacheManager.isInitialized) audioCacheManager else null },
            canSettingsProvider = { _currentMe.value.canSettings },
            listeningProvider = { _currentMe.value.isLocalPlayer },
        )
        nativeUpdates = com.trackferry.nativeapp.network.NativeUpdates(this, CoroutineScope(appScope.coroutineContext + Dispatchers.Main.immediate))
        networkRepository.liveClient.onUpdate = nativeUpdates::receiveStatus
        networkRepository.liveClient.onExperienceChanged = ::onExperienceChanged
        networkRepository.liveClient.onNetworkChanged = ::syncServerNetworkUrls
        switchingRepository = SwitchingRepository(
            sandbox = sandboxRepository,
            network = networkRepository,
            serverConfig = _serverConfig,
        )
        repository = switchingRepository
        networkRepository.setHomeControlAllowed(false)

        audioGenerator = SandboxAudioGenerator(cacheDir)
        audioCacheManager = AudioCacheManager.createAndroid(
            context = this,
            okHttpClient = apiService.okHttpClient(),
            initialLimitMb = _serverConfig.value.cacheLimitMb,
            originalServer = _serverConfig.value.serverId,
        )
        audioDsp = AudioDspController().apply {
            restoreState(
                enabled = preferences.loadEqEnabled(),
                presetId = preferences.loadEqPresetId(),
                bandGains = preferences.loadEqBandGains(),
                preampDb = preferences.loadEqPreampDb(),
                autoPreamp = preferences.loadEqAutoPreamp(),
                bassBoost = preferences.loadEqBassBoost(),
                stereoWidth = preferences.loadEqStereoWidth(),
                balance = preferences.loadEqBalance(),
            )
        }

        runCatching {
            val am = getSystemService(android.media.AudioManager::class.java)
            am.registerAudioDeviceCallback(object : android.media.AudioDeviceCallback() {
                private var primed = false
                override fun onAudioDevicesAdded(added: Array<out android.media.AudioDeviceInfo>?) {
                    // 注册时系统会把现有设备回调一遍，这次不算变化
                    if (!primed) { primed = true; return }
                    com.trackferry.nativeapp.core.DiagLog.i("输出", "接入设备类型 " + added.orEmpty().filter { it.isSink }.joinToString { it.type.toString() })
                }
                override fun onAudioDevicesRemoved(removed: Array<out android.media.AudioDeviceInfo>?) {
                    val sinks = removed.orEmpty().filter { it.isSink }
                    com.trackferry.nativeapp.core.DiagLog.i("输出", "移除设备类型 " + sinks.joinToString { it.type.toString() })
                    if (::playbackController.isInitialized && sinks.any(::isHeadsetOrBluetoothOutput)) {
                        playbackController.onAudioOutputRemoved()
                    }
                }
            }, android.os.Handler(android.os.Looper.getMainLooper()))
        }

        // 仅沙盒演示模式注入演示曲库；正式模式等待身份确认后由 ListeningSession 按 serverId:userId 隔离恢复上次待播会话
        val initCfg = _serverConfig.value
        val initialTracks = if (initCfg.isSandboxMode) {
            repository.library.value.tracks.ifEmpty { sandboxRepository.library.value.tracks }
        } else {
            emptyList()
        }
        playbackStore = PlaybackStore(
            initialQueue = initialTracks,
            initialLyricOffsetMs = preferences.loadLyricOffsetMs(),
            initialShowTranslation = preferences.loadShowTranslation(),
            initialCommentBubbles = preferences.loadCommentBubbles(),
            initialPlayMode = com.trackferry.nativeapp.model.PlayMode.Loop, // 同网页：没选过时是顺序循环
        )
        networkRepository.downloadCodec = preferences::loadWebCodec
        networkRepository.onFavoriteConfirmed = playbackStore::setFavorite
        networkRepository.onWriteError = playbackStore::setErrorMessage
        networkRepository.onPlaylistQueued = { id, track ->
            val list = networkRepository.library.value.playlists.find { it.id == id || it.guid == id }
            if (track != null && list != null) {
                val row = PlaybackNotice.PlaylistRow(id, "1 首正在转存", list.name,
                    PlaybackNotice.PlaylistAction.Progress)
                playbackStore.showPlaylistResult(PlaybackNotice.PlaylistResult(
                    track, listOf(row), networkRepository.ListSession()::current, {}))
            } else playbackStore.showSuccess("1 首正在转存")
        }
        playbackController = PlaybackController(
            context = this,
            store = playbackStore,
            dsp = audioDsp,
            repository = repository,
            audioGenerator = audioGenerator,
            audioCacheManager = audioCacheManager,
            okHttpClient = apiService.okHttpClient(),
            tokenProvider = { _serverConfig.value.deviceToken },
        )

        playbackController.onConnectionLost = { checkRoute() }
        mv = MvController(AppMvHost(this), CoroutineScope(appScope.coroutineContext + Dispatchers.Main.immediate))
        watchMvList()
        appScope.launch {
            playbackStore.state.map { it.currentTrack?.id }.distinctUntilChanged().collect { tryHomeOnTrackChange() }
        }

        appScope.launch {
            playbackStore.state.map { it.showCommentBubbles }.distinctUntilChanged().collect {
                preferences.saveCommentBubbles(it)
            }
        }

        // 自动持久化歌词偏移与译文开关变更
        appScope.launch {
            playbackStore.state
                .map { it.lyricOffsetMs }
                .distinctUntilChanged()
                .collect { preferences.saveLyricOffsetMs(it) }
        }
        appScope.launch {
            playbackStore.state
                .map { it.showTranslation }
                .distinctUntilChanged()
                .collect { preferences.saveShowTranslation(it) }
        }
        appScope.launch {
            audioDsp.eqState
                .map { s ->
                    listOf(
                        s.enabled,
                        s.presetId,
                        s.bands.map { it.gainDb },
                        s.preampDb,
                        s.autoPreamp,
                        s.bassBoost,
                        s.stereoWidth,
                        s.balance,
                    )
                }
                .distinctUntilChanged()
                .collect {
                    val s = audioDsp.eqState.value
                    preferences.saveEqProfile(
                        enabled = s.enabled,
                        presetId = s.presetId,
                        bandGains = s.bands.map { it.gainDb },
                        preampDb = s.preampDb,
                        autoPreamp = s.autoPreamp,
                        bassBoost = s.bassBoost,
                        stereoWidth = s.stereoWidth,
                        balance = s.balance,
                    )
                }
        }

        downloadFollows.watch(appScope)
        watchNetwork()
        checkRoute(syncAfter = true)
    }

    /** 哪些歌有 MV：登录确认、线路恢复和曲库变化时各问一次，回到前台由界面来叫；看 MV 期间监听歌和远端变化。 */
    private fun watchMvList() {
        appScope.launch(Dispatchers.Main.immediate) {
            var lastUser = 0L
            var pending = false
            var wasOnline = false
            combine(_currentMe, _routeStatus, networkRepository.library) { me, route, library ->
                listOf(me.userId, me.canSettings, route.kind != RouteKind.Offline, library.catalogRevision)
            }.distinctUntilChanged().collectLatest { key ->
                val user = key[0] as Long
                val online = key[2] as Boolean
                // 身份未确认期间保留进行中的保存和扫描。切换服务器或登录凭据另由 reset 清理。
                if (user > 0) {
                    if (key[1] == false || lastUser != 0L && lastUser != user) mv.stopFolderScan()
                    else if (pending || online && !wasOnline) mv.retryFolderScan()
                    lastUser = user
                }
                pending = user == 0L
                wasOnline = online
                if (pending || !online) return@collectLatest
                delay(MV_SETTLE_MS) // 同步时曲库会连着变几次，等它停下来
                mv.refresh()
            }
        }
        appScope.launch(Dispatchers.Main.immediate) {
            mv.show.map { it != null }.distinctUntilChanged().collectLatest { open ->
                if (!open) return@collectLatest
                launch {
                    playbackStore.state
                        .map { listOf(it.outputTargetId, it.currentTrack?.id, it.currentIndex, it.isPlaying, it.remotePhase, it.queue.size) }
                        .distinctUntilChanged()
                        .collect { mv.check() }
                }
                launch { networkRepository.liveState.collect { mv.check() } }
                launch { playbackController.listening.until.collect { mv.check() } }
            }
        }
    }

    private fun idleRoute(config: ServerConfig) = if (config.isSandboxMode) {
        RouteStatus(kind = RouteKind.Sandbox, activeUrl = "sandbox://local")
    } else {
        RouteStatus(kind = RouteKind.Offline, serverId = config.serverId)
    }

    private fun signedIn(): Boolean = _serverConfig.value.let { !it.isSandboxMode && it.deviceToken.isNotBlank() }

    /** 换 Wi-Fi、切到移动网络、断网恢复时重新选路，不用等用户手动测速。 */
    private fun watchNetwork() {
        runCatching {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
            cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = changed()
                override fun onLost(network: Network) = changed()
                private fun changed() {
                    downloadFollows.refresh()
                    audioCacheManager.preloads.cancelWriter()
                    checkRoute(delayMs = NETWORK_SETTLE_MS)
                }

                private var unmetered: Boolean? = null
                override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                    val free = networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                    if (unmetered != free) {
                        audioCacheManager.preloads.cancelWriter()
                        downloadFollows.refresh()
                    }
                    unmetered = free
                }
            })
        }
    }

    fun setForeground(value: Boolean) {
        foreground = value
        downloadFollows.foreground(value)
        if (value) checkRoute()
    }

    /** 重新选路。之前离线、现在连上了就补一次同步；在前台仍连不上时隔一会儿再试。 */
    @Synchronized
    private fun checkRoute(delayMs: Long = 0L, syncAfter: Boolean = false, loginRoute: RouteStatus? = null) {
        routeJob?.cancel()
        if (!signedIn()) {
            syncPending = false
            return
        }
        if (syncAfter || _currentMe.value.userId == 0L || activeBaseUrl().isBlank()) syncPending = true
        routeJob = appScope.launch {
            delay(delayMs)
            // 登录地址只优先一次。即使确认失败，也先按原来的内外网规则重新选路再试。
            var confirmedAt = if (loginRoute != null && confirmIdentity(retry = false)) loginRoute.activeUrl else null
            while (signedIn()) {
                probeRoute()
                val base = activeBaseUrl()
                val alreadyConfirmed = base == confirmedAt && _currentMe.value.userId > 0L
                confirmedAt = null
                if (base.isNotBlank()) {
                    if (!alreadyConfirmed && !confirmIdentity()) {
                        if (!foreground) return@launch
                        delay(RETRY_MS)
                        continue
                    }
                    // 只有仍在负责选路的任务能领走同步。同步本身不跟着下一次选路取消。
                    val context = currentCoroutineContext()
                    synchronized(this@TrackFerryApp) {
                        context.ensureActive()
                        if (syncPending && activeBaseUrl() == base && _currentMe.value.userId > 0L) {
                            syncPending = false
                            networkRepository.syncAfterRoute()
                        }
                    }
                    return@launch
                }
                if (_currentMe.value.userId == 0L) {
                    _identityHint.value = _routeStatus.value.bannerMessage.orEmpty()
                    _identityError.value = true
                }
                if (!foreground) return@launch
                delay(RETRY_MS)
            }
        }
    }

    private fun onTokenRejected(token: String, base: HttpUrl) {
        // 多个请求会同时收到拒绝，只处理第一个；期间已经重新登录的也不能误退
        synchronized(this) {
            val cfg = _serverConfig.value
            if (cfg.isSandboxMode || cfg.deviceToken != token) return
            // 和选路结果的写入共用锁，避免收到拒绝到清除登录之间又切了线路。
            if (!ServerGate.isCurrentBase(base, cfg, activeBaseUrl())) return
            _signInNotice.value = "这台设备已被移除，请重新登录"
            updateServerConfig(cfg.copy(deviceToken = "", deviceId = ""))
        }
    }

    /** 退出登录：通知服务端作废令牌（连不上也照样退），地址留着，下次只填密码。 */
    fun signOut() {
        val cfg = _serverConfig.value
        val base = activeBaseUrl()
        _signInNotice.value = null
        updateServerConfig(cfg.copy(deviceToken = "", deviceId = "", isSandboxMode = false))
        if (cfg.deviceToken.isNotBlank() && base.isNotBlank()) appScope.launch { apiService.logout(base, cfg.deviceToken) }
    }

    /** 实时检测当前是否处于 Wi-Fi / 有线局域网（供 RouteSelector 决定是否探测局域网地址）。 */
    fun isOnWifi(): Boolean {
        return runCatching {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
            val active = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(active) ?: return false
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
        }.getOrDefault(false)
    }

    fun activeBaseUrl(): String = _routeStatus.value.baseUrlFor(_serverConfig.value).orEmpty()

    fun setThemePreset(preset: ThemePreset, keepSystemModeIfMatched: Boolean = false, systemDark: Boolean = false) {
        _themePreset.value = preset
        preferences.saveThemePreset(preset)
        if (preset.isDark) {
            _darkPreset.value = preset
            preferences.saveDarkPreset(preset)
        } else {
            _lightPreset.value = preset
            preferences.saveLightPreset(preset)
        }
        val staysSystem = keepSystemModeIfMatched && _themeMode.value == "system" && (preset.isDark == systemDark)
        if (!staysSystem) {
            val nextMode = if (preset.isDark) "dark" else "light"
            _themeMode.value = nextMode
            preferences.saveThemeMode(nextMode)
        }
    }

    /** 仅更新日间或夜间偏好预设，不强行改写当前外观模式（1:1 对齐 Web ThisDevice.tsx）。 */
    fun setTonePreset(preset: ThemePreset, systemDark: Boolean = false) {
        if (preset.isDark) {
            _darkPreset.value = preset
            preferences.saveDarkPreset(preset)
        } else {
            _lightPreset.value = preset
            preferences.saveLightPreset(preset)
        }
        val resolved = resolveThemePreset(systemDark)
        _themePreset.value = resolved
        preferences.saveThemePreset(resolved)
    }

    fun setThemeMode(mode: String, systemDark: Boolean = false) {
        val clean = if (mode in setOf("system", "light", "dark")) mode else "system"
        _themeMode.value = clean
        preferences.saveThemeMode(clean)
        val resolved = resolveThemePreset(systemDark)
        _themePreset.value = resolved
        preferences.saveThemePreset(resolved)
    }

    fun resolveThemePreset(systemDark: Boolean): ThemePreset = when (_themeMode.value) {
        "light" -> _lightPreset.value
        "dark" -> _darkPreset.value
        else -> if (systemDark) _darkPreset.value else _lightPreset.value
    }

    fun setPerformanceTier(tier: PerformanceTier) {
        _performanceTier.value = tier
        preferences.savePerformanceTier(tier)
    }

    fun updateServerConfig(config: ServerConfig) = updateServerConfig(config, null)

    @Synchronized
    private fun updateServerConfig(config: ServerConfig, loginRoute: RouteStatus?) {
        val prev = _serverConfig.value
        val modeChanged = prev.isSandboxMode != config.isSandboxMode
        // 只改地址不算换服务端：选路时会核对 server_id，对不上的地址不会用
        val accountChanged = prev.serverId != config.serverId || prev.deviceToken != config.deviceToken
        val addressChanged = prev.lanUrl != config.lanUrl || prev.wanUrl != config.wanUrl
        if (accountChanged || modeChanged || addressChanged) audioCacheManager.preloads.clear()
        if (accountChanged || modeChanged) {
            if (prev.deviceToken.isNotBlank() && config.deviceToken.isBlank()) avatars.forget()
            networkRepository.setHomeControlAllowed(false)
            playbackController.listening.detach()
            _currentMe.value = if (config.isSandboxMode) ClientMeInfo() else ClientMeInfo.Unconfirmed
            _identityError.value = false
            _identityHint.value = ""
            if (prev.deviceToken.isNotBlank()) consumeExperience()
        }
        val initial = loginRoute?.takeIf { it.baseUrlFor(config) != null }
        val reselect = modeChanged || accountChanged || addressChanged || initial != null
        if (reselect) _routeStatus.value = idleRoute(config)
        _serverConfig.value = config
        preferences.saveServerConfig(config)
        preferences.saveWifiOnlyLossless(config.wifiOnlyLosslessDownload)
        audioCacheManager.setLimitMb(config.cacheLimitMb)
        if (config.deviceToken.isNotBlank() && prev.deviceToken != config.deviceToken) _signInNotice.value = null

        if (accountChanged) networkRepository.clearLocalMirrorAndCaches()
        if (accountChanged || modeChanged) com.trackferry.nativeapp.ui.clearListCoversCache()
        if (accountChanged) nativeUpdates.resetConnection()
        if (accountChanged || modeChanged) appScope.launch(Dispatchers.Main.immediate) { mv.reset() }
        if (!reselect) refreshCurrentMe()
        if (modeChanged || accountChanged) {
            playbackController.stopAndClear()
            if (config.isSandboxMode) playbackStore.setQueue(sandboxRepository.library.value.tracks, autoPlay = false)
        }
        if (reselect) {
            if (initial != null) _routeStatus.value = initial
            checkRoute(syncAfter = modeChanged || accountChanged, loginRoute = initial)
        }
    }

    suspend fun probeRoute(isOnWifi: Boolean = isOnWifi()) {
        val before = _serverConfig.value
        val previousKind = _routeStatus.value.kind
        val (status, quality) = routeSelector.selectRoute(before, isOnWifi)
        val context = currentCoroutineContext()
        synchronized(this) {
            context.ensureActive()
            val now = _serverConfig.value
            // 同一台服务端重新登录时，旧探测也不能覆盖新登录的地址。
            if (now.deviceToken != before.deviceToken || now.serverId != before.serverId || now.lanUrl != before.lanUrl ||
                now.wanUrl != before.wanUrl || now.isSandboxMode != before.isSandboxMode) return
            _routeStatus.value = status
            if (status.kind == RouteKind.Offline && signedIn()) syncPending = true
        }
        if (status.kind == RouteKind.Lan || status.kind == RouteKind.Wan) {
            nativeUpdates.checkProtocol(status.minClientProtocol)
            nativeUpdates.refresh()
            appScope.launch {
                com.trackferry.nativeapp.core.BrandCatalog.sync(status.activeUrl, apiService.okHttpClient(), this@TrackFerryApp)
            }
        }
        // 链路或网络类型变化时更新下一首生效的音质，不打断正在播放的歌曲；离线时不降档
        val nextQuality = if (!isOnWifi && status.kind == RouteKind.Lan) before.wanQuality else quality
        if (status.kind != RouteKind.Offline && (status.kind != previousKind || playbackStore.state.value.qualityTier != nextQuality)) {
            playbackStore.setQualityTier(nextQuality, applyImmediately = false)
        }
        if (status.kind == RouteKind.Lan || status.kind == RouteKind.Wan) playbackController.resumeAfterRoute()
        else if (status.kind == RouteKind.Offline) playbackController.routeStillLost()
    }

    /** 判断当前是否同时配置了在家和在外两条线路。 */
    fun hasBothRoutes(): Boolean = _serverConfig.value.let { it.lanUrl.isNotBlank() && it.wanUrl.isNotBlank() && it.lanUrl != it.wanUrl }

    /** 判断当前是否应使用「在外」音质（走移动流量、当前连在外线路，或仅配了在外地址）。 */
    fun isAwayQualityContext(): Boolean {
        val cfg = _serverConfig.value
        if (cfg.isSandboxMode) return false
        if (cfg.lanUrl.isBlank() && cfg.wanUrl.isNotBlank()) return true
        if (_routeStatus.value.kind == RouteKind.Wan) return true
        return !isOnWifi()
    }

    /** 播放页手动切换音质：立刻生效并记到当前线路，换网后不会被默认档覆盖。 */
    fun setCurrentRouteQuality(tier: QualityTier, applyImmediately: Boolean = true) {
        val cfg = _serverConfig.value
        val updated = if (isAwayQualityContext()) {
            cfg.copy(wanQuality = tier)
        } else {
            cfg.copy(lanQuality = tier)
        }
        _serverConfig.value = updated
        preferences.saveServerConfig(updated)
        playbackStore.setQualityTier(tier, applyImmediately = applyImmediately)
    }

    /** 设置页修改「在家」音质（不打断当前播放，下一首生效）。 */
    fun setHomeQuality(tier: QualityTier) {
        val updated = _serverConfig.value.copy(lanQuality = tier)
        _serverConfig.value = updated
        preferences.saveServerConfig(updated)
        if (!isAwayQualityContext()) {
            playbackStore.setQualityTier(tier, applyImmediately = false)
        }
    }

    /** 设置页修改「在外」音质（不打断当前播放，下一首生效）。 */
    fun setAwayQuality(tier: QualityTier) {
        val updated = _serverConfig.value.copy(wanQuality = tier)
        _serverConfig.value = updated
        preferences.saveServerConfig(updated)
        if (isAwayQualityContext()) {
            playbackStore.setQualityTier(tier, applyImmediately = false)
        }
    }

    /** 接收服务端下发的在家/在外地址，落盘后向服务端回报本机存的在外地址。 */
    internal fun syncServerNetworkUrls(homeUrl: String, awayUrl: String, awayRemoved: List<String>) {
        val cfg = _serverConfig.value
        if (cfg.isSandboxMode || cfg.deviceToken.isBlank()) return
        saveUrls(cfg, mergeServerUrls(cfg, homeUrl, awayUrl, awayRemoved))
        val home = homeUrl.trim().trimEnd('/')
        appScope.launch {
            // 本机已有在家地址时，新的确实连得上才换，免得把能用的换成连不上的
            val cur = _serverConfig.value
            if (cur.deviceToken != cfg.deviceToken || cur.serverId != cfg.serverId || cur.isSandboxMode) return@launch
            if (home.isNotBlank() && home != cur.lanUrl.trimEnd('/') && routeSelector.reaches(home, cur.serverId)) {
                saveUrls(cur, cur.copy(lanUrl = home))
            }
            val now = _serverConfig.value
            if (now.deviceToken != cfg.deviceToken || now.serverId != cfg.serverId) return@launch
            val base = _routeStatus.value.baseUrlFor(now) ?: return@launch
            apiService.ackNetworkSync(base, cfg.deviceToken, now.wanUrl)
        }
    }

    @Synchronized
    private fun saveUrls(from: ServerConfig, to: ServerConfig) {
        if (_serverConfig.value != from || from == to) return
        _serverConfig.value = to
        preferences.saveServerConfig(to)
        // 正在用的地址已经不在了，重新选路；还在的话不打断
        if (_routeStatus.value.baseUrlFor(to) == null) checkRoute()
    }

    /** 走在外线路且连着 Wi-Fi 或网线时，换歌顺便试一下在家地址，通了才重新选路。 */
    private fun tryHomeOnTrackChange() {
        val cfg = _serverConfig.value
        if (!signedIn() || _routeStatus.value.kind != RouteKind.Wan || cfg.lanUrl.isBlank() || !isOnWifi()) return
        appScope.launch { if (routeSelector.reaches(cfg.lanUrl, cfg.serverId)) checkRoute() }
    }

    private fun isHeadsetOrBluetoothOutput(info: android.media.AudioDeviceInfo): Boolean = when (info.type) {
        android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET,
        android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
        android.media.AudioDeviceInfo.TYPE_USB_HEADSET,
        android.media.AudioDeviceInfo.TYPE_USB_DEVICE,
        android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
        android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> true
        else -> android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S &&
            (info.type == android.media.AudioDeviceInfo.TYPE_BLE_HEADSET ||
                info.type == android.media.AudioDeviceInfo.TYPE_BLE_SPEAKER)
    }

    private companion object {
        const val NETWORK_SETTLE_MS = 800L
        const val MV_SETTLE_MS = 1_200L
        const val RETRY_MS = 15_000L
    }
}
