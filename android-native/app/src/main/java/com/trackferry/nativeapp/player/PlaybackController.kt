package com.trackferry.nativeapp.player

import com.trackferry.audio.LocalFormats
import com.trackferry.audio.noAudioReason
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import org.json.JSONObject
import androidx.annotation.OptIn
import androidx.core.content.ContextCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Tracks
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import com.trackferry.nativeapp.data.AppPreferences
import com.trackferry.nativeapp.data.AudioCacheManager
import com.trackferry.nativeapp.data.NetworkRepository
import com.trackferry.nativeapp.data.LibraryAudio
import com.trackferry.nativeapp.data.FolderPlayback
import com.trackferry.nativeapp.data.PlaySessions
import com.trackferry.nativeapp.data.SessionQueue
import com.trackferry.nativeapp.data.songRef
import com.trackferry.nativeapp.core.ListRules
import com.trackferry.nativeapp.network.SpeakerHandoffSnapshot
import com.trackferry.nativeapp.data.catalogSlice
import com.trackferry.nativeapp.data.libraryNumber
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import com.trackferry.nativeapp.data.SandboxAudioGenerator
import com.trackferry.nativeapp.data.SwitchingRepository
import com.trackferry.nativeapp.data.TrackFerryRepository
import com.trackferry.nativeapp.data.offlineWma
import com.trackferry.nativeapp.data.playbackQuality
import com.trackferry.nativeapp.model.OutputKind
import com.trackferry.nativeapp.model.OutputTarget
import com.trackferry.nativeapp.model.PlayMode
import com.trackferry.nativeapp.model.PlaybackSnapshot
import com.trackferry.nativeapp.model.PlaybackNotice
import com.trackferry.nativeapp.model.QualityTier
import com.trackferry.nativeapp.model.Track
import com.trackferry.nativeapp.widget.TrackFerryWidgetUpdater
import com.trackferry.nativeapp.widget.WidgetPlaybackState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import kotlin.math.abs

/** 音箱进度和本机推算差多少以内算「同一处」，不跟着服务端的估算来回拉。 */
private const val REMOTE_SWITCH_WAIT_MS = 15_000L
private const val REMOTE_PUSH_WAIT_MS = 25_000L
private const val REMOTE_DRIFT_TOLERANCE_MS = 3_000L

/**
 * 统一播放控制器：
 * - 首帧 0ms 零阻塞：命中 `AudioCacheManager` 本地缓存秒开，未命中走带 Bearer Token 的流媒体；
 * - 自动将实时播放态与当前歌词同步至 Glance 桌面小组件。
 */
@OptIn(UnstableApi::class)
class PlaybackController(
    private val context: Context,
    val store: PlaybackStore,
    val dsp: AudioDspController,
    private val repository: TrackFerryRepository,
    private val audioGenerator: SandboxAudioGenerator,
    private val audioCacheManager: AudioCacheManager? = null,
    private val okHttpClient: OkHttpClient? = null,
    private val tokenProvider: (() -> String)? = null,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val preferences by lazy { AppPreferences(context) }
    internal val normalizeVolume get() = preferences.normalizeVolume
    internal fun setNormalizeVolume(enabled: Boolean) {
        preferences.saveNormalizeVolume(enabled)
        if (enabled) store.state.value.currentTrack?.let { loadGain(player?.currentMediaItem, it) }
    }

    private fun loadGain(media: MediaItem?, track: Track) {
        if (!normalizeVolume.value || store.state.value.outputTargetId != "local" || media?.mediaId != track.id) return
        val item = media.localConfiguration?.tag as? AudioItem ?: return
        if (item.requested) return
        val repo = activeNetworkRepository()?.takeUnless { it.isOffline } ?: return
        val session = repo.ListSession()
        item.requested = true
        scope.launch {
            val tech = repo.fetchSongTech(track, gain = true).getOrNull()
            if (session.current()) item.serverGain = tech?.replayLevel() ?: 1f
        }
    }

    internal val listening by lazy { ListeningSession(context.filesDir, this, scope) }
    internal val nextAudio = audioCacheManager?.let {
        NextAudio(scope, store, it, preferences, ::activeNetworkRepository,
            { listening.partition }, listening.until) { preloadAccess(context) }
    }
    @Volatile private var networkStream = false
    private var preloadedUri: Uri? = null
    internal val playlist get() = activePlaylistId
    private var playRequest = 0L
    private var audioOutputRevision = 0L
    internal fun restorePlaylist(id: String?) {
        activePlaylistId = id
        activePlaylistSessionMs = System.currentTimeMillis()
        lastProgressReportWallMs = 0L
    }

    @Volatile private var player: ExoPlayer? = null
    internal var sessionPlayerChanged: ((ExoPlayer) -> Unit)? = null
    internal val fadeMillis get() = preferences.fadeMillis
    internal fun setFadeMillis(ms: Int) {
        if (ms != fadeMillis.value) fadeJob?.cancel()
        preferences.saveFadeMillis(ms)
    }
    private var fadeJob: Job? = null
    private var triedFade: Any? = null
    internal var fadePlayer: () -> ExoPlayer = { createPlayer(focus = false) }
    private var preferDownloads = false
    private var catalogJob: Job? = null
    internal val loadingLibrary get() = catalogJob?.isActive == true
    private var boundSession: SessionQueue? = null
    private var reportJob: Job? = null
    private var lastReport = 0L

    private var loadJob: Job? = null
    private var driftJob: Job? = null
    private var clockJob: Job? = null
    private var remoteSyncJob: Job? = null
    private var tvSnapshot: NetworkRepository.TvSnapshot? = null

    /** 选中的电视或投屏最近一次报来的状态。 */
    internal val localSeekable: Boolean? get() = player?.takeIf {
        it.playbackState == Player.STATE_READY && it.currentMediaItem?.mediaId == store.state.value.currentTrack?.id
    }?.isCurrentMediaItemSeekable
    internal val tvNow: NetworkRepository.TvSnapshot? get() = tvSnapshot
    private fun skippedNotice(n: Int) = if (n > 0) "，已跳过 ${n} 首音箱放不了的歌" else ""
    private var unavailableSongs = 0
    private var activeTrackId: String? = null
    internal val localCopy = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
    private var activeQualityKey: String = QualityTier.Original.key
    /** 放到一半线路断了：记下请求序号、位置和音质，选好新线路后从这里接着放。 */
    internal data class Interrupted(
        val trackId: String,
        val positionMs: Long,
        val qualityKey: String,
        val atMs: Long,
        val requestId: Long,
        val wasPlaying: Boolean,
        val compatible: Boolean = false,
    )
    private var interrupted: Interrupted? = null
    private var recoveredTrackId: String? = null
    private var recoveries = 0

    internal fun cancelPendingRecovery() {
        if (interrupted != null) store.setBuffering(false)
        interrupted = null
    }

    /** 取流中或等待断线续播时，ExoPlayer 可能还没开始监听拔出事件。 */
    internal fun onAudioOutputRemoved() {
        scope.launch {
            fadeJob?.cancel()
            nextAudio?.withdraw()
            audioOutputRevision++
            val s = store.state.value
            if (s.outputTargetId != "local") return@launch
            if (interrupted != null || s.isPlaying && loadJob?.isActive == true) pauseFromSession()
        }
    }

    /** 停止本机播放并回到开头；等待断线续播时一并撤销，停下后不再自动出声。 */
    fun stopLocalPlayback() {
        val wasPlaying = store.state.value.isPlaying
        cancelPendingRecovery()
        playRequest++
        loadJob?.cancel()
        store.setBuffering(false)
        store.setOptimisticPlaying(false)
        player?.let {
            it.playWhenReady = false
            it.pause()
        }
        if (wasPlaying) reportPlaylistProgressIfActive(finished = false, force = true)
        seekTo(0L)
        pushWidgetState(force = true)
    }
    internal var onConnectionLost: (() -> Unit)? = null
    private var activePlaylistId: String? = null
    private var activePlaylistSessionMs: Long = 0L
    private var lastProgressReportWallMs: Long = 0L
    private var isUsingSandboxSynth: Boolean = false
    private var isForeground: Boolean = true
    private var serviceStarted: Boolean = false
    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var lastWidgetPushMs: Long = 0L
    private var handoffEpoch = 0L
    private var handoffRevision = 0L
    private fun homeAllowed() = activeNetworkRepository()?.canUseHomeControl != false

    // 一次点播只在真正起播时落历史。暂停、切音质和断线续播沿用，重复曲目各有自己的序号。
    internal var occurrence = 0L
        private set
    private var nextOccurrence = 0L
    private var installedOccurrence = -1L
    private var heardOccurrence = -1L
    private var searchedOccurrence = -1L
    private var searchedOwner = ""
    private var searchedTrack = ""
    internal val sentRevision = kotlinx.coroutines.flow.MutableStateFlow(0L)

    internal fun playSearch(queue: List<Track>, index: Int) {
        val selected = queue.getOrNull(index) ?: return
        if (!selected.canStart()) return
        searchedOwner = listening.partition
        searchedTrack = selected.id
        searchedOccurrence = nextOccurrence + 1
        if (queue.size > 1) playQueue(queue, index) else playTrack(selected)
    }

    private fun confirmedSearch(track: Track) {
        if (searchedOccurrence != occurrence || searchedTrack != track.id ||
            searchedOwner.isBlank() || searchedOwner != listening.partition || listening.active) return
        searchedOccurrence = -1
        val old = preferences.loadRecentSentTracks(searchedOwner)
        preferences.saveRecentSentTracks(searchedOwner, listOf(track.copy(streamUrl = null)) + old.filterNot { it.id == track.id })
        sentRevision.value++
    }

    private fun confirmedHere() {
        if (installedOccurrence != occurrence) return
        val state = store.state.value
        val track = state.currentTrack ?: return
        if (state.outputTargetId != "local" || track.id != activeTrackId || track.id != player?.currentMediaItem?.mediaId) return
        loadGain(player?.currentMediaItem, track)
        if (heardOccurrence == occurrence) return
        heardOccurrence = occurrence
        val token = player?.currentMediaItem?.localConfiguration?.tag as? AudioItem
        token?.entry?.let { audioCacheManager?.markPlayed(it) }
        if (listening.active) listening.heard(track, occurrence) else repository.recordPlayHistory(track, "本机")
        confirmedSearch(track)
        reportSession(force = true)
    }

    // The installed item owns the decision. Repeating the same song creates a new occurrence.
    private fun MediaItem?.usesCompatibility() = (this?.localConfiguration?.tag as? AudioItem)?.compatible == true

    private fun Track.extendedOriginal(): Boolean {
        if (libraryNumber() == null) return false
        val format = qualityLabel.substringBefore(' ').lowercase()
        return format == "wma" || format in LocalFormats.supported
    }

    private fun adoptNext(nextAudio: NextAudio, exo: ExoPlayer, next: NextMedia) {
        audioCacheManager?.playingFile(exo, next.file.absolutePath.takeUnless { next.temporary })
        val file = nextAudio.startPlayback(next.track.takeIf { next.temporary }, next.quality)
        playRequest++
        listening.songChanged()
        occurrence = ++nextOccurrence
        installedOccurrence = occurrence
        activeTrackId = next.track.id
        activeQualityKey = next.quality
        localCopy.value = next.track.id.takeIf { next.mp3 }
        preloadedUri = next.item.localConfiguration?.uri.takeIf { next.temporary }
        networkStream = false
        interrupted = null
        listening.saveTransition {
            store.selectTrackAt(next.index, autoPlay = exo.playWhenReady, autoAdvance = true)
            if (next.temporary && file != next.file) {
                prepareAndPlay(next.track, 0L, autoPlay = exo.playWhenReady, retryAfterPreloadError = true)
                return@saveTransition
            }
            store.setBuffering(exo.playbackState == Player.STATE_BUFFERING)
            val position = exo.currentPosition.coerceAtLeast(0L)
            store.reconcileClock(position, exo.duration.takeIf { it > 0L }, isPlaying = exo.playWhenReady)
            if (exo.isPlaying) confirmedHere() else store.holdClock(position)
            reportPlaylistProgressIfActive(finished = false, force = true)
        }
        pushWidgetState(force = true)
    }

    private val playerListener = object : Player.Listener {
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            val exo = player ?: return
            if (reason != Player.MEDIA_ITEM_TRANSITION_REASON_AUTO || exo.currentMediaItemIndex != 1 ||
                mediaItem?.localConfiguration?.tag == null || mediaItem.localConfiguration?.tag !== exo.currentMediaItem?.localConfiguration?.tag) return
            val next = nextAudio?.take(exo, mediaItem, occurrence)
            val state = store.state.value
            if (next == null || listening.sleepPlan.value?.matchesEnd("local", occurrence) == true ||
                listening.until.value.let { it > 0L && it <= System.currentTimeMillis() }) {
                // 原曲已结束，下一项又被撤销，两项都不能再播。停止后清空，按最新队列和定时处理曲终。
                exo.stop()
                exo.clearMediaItems()
                audioCacheManager?.playingFile(exo, null)
                if (state.outputTargetId == "local" && state.isPlaying && installedOccurrence == occurrence)
                    handleTrackEnded()
                return
            }
            // 自动切换通常没有 isPlaying 的边沿。先接管文件和条目，再发布进度、历史和系统媒体信息。
            exo.removeMediaItem(0)
            adoptNext(nextAudio, exo, next)
        }

        // 旧服务端和升级前的下载有时已经是兼容版本，按实际选中的音轨显示。
        override fun onTracksChanged(tracks: Tracks) {
            val state = store.state.value
            val song = state.currentTrack ?: return
            if (state.outputTargetId != "local" || activeTrackId != song.id || installedOccurrence != occurrence ||
                activeQualityKey != QualityTier.Original.key || !song.extendedOriginal()) return
            val mime = tracks.groups.firstOrNull { it.type == C.TRACK_TYPE_AUDIO && it.isSelected }
                ?.getTrackFormat(0)?.sampleMimeType ?: return
            localCopy.value = song.id.takeIf { mime == MimeTypes.AUDIO_MPEG }
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            // 同一轮回调里，先收到通知的监听器可能已经暂停。只认播放器此刻的状态。
            val exo = player ?: return
            if (isPlaying != exo.isPlaying) return
            if (!isPlaying) { fadeJob?.cancel(); nextAudio?.interrupt() }
            if (store.state.value.outputTargetId != "local") return
            if (isPlaying) {
                if (listening.checkDeadline() || installedOccurrence != occurrence ||
                    exo.currentMediaItem?.mediaId != activeTrackId) return
                confirmedHere()
                store.setBuffering(false)
            }
            // 缓冲、焦点中断时只冻结时钟，播放意图由 playWhenReady 控制。
            val position = currentScaledPositionMs()
            store.reconcileClock(position)
            if (!isPlaying && store.state.value.isPlaying) store.holdClock(position)
            pushWidgetState(force = true)
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (store.state.value.outputTargetId != "local") return
            // 耳机拔出、音频焦点丢失或锁屏/通知栏切播控时，同步取消待恢复任务与加载并校正 UI 播放态
            if (!playWhenReady) {
                fadeJob?.cancel()
                cancelPendingRecovery()
                playRequest++
                loadJob?.cancel()
                store.setBuffering(false)
            }
            store.reconcileClock(
                actualPositionMs = currentScaledPositionMs(),
                isPlaying = playWhenReady,
            )
            if (playWhenReady && player?.isPlaying != true) store.holdClock(currentScaledPositionMs())
            pushWidgetState(force = true)
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState == Player.STATE_ENDED && player?.playbackState != Player.STATE_ENDED) return
            if (playbackState != Player.STATE_READY) nextAudio?.interrupt()
            if (store.state.value.outputTargetId != "local") return
            when (playbackState) {
                Player.STATE_BUFFERING -> store.setBuffering(true)
                Player.STATE_READY -> {
                    unavailableSongs = 0
                    if (player?.isPlaying == true || player?.playWhenReady == false ||
                        player?.playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE) {
                        store.setBuffering(false)
                    }
                }
                Player.STATE_IDLE, Player.STATE_ENDED -> store.setBuffering(false)
            }
            if (playbackState == Player.STATE_ENDED) {
                handleTrackEnded()
            }
        }

        override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
            if (error is ExoPlaybackException && nextAudio?.rejectFailedItem(error) == true) {
                // 保持原来的 playWhenReady，焦点中断或来电时不能自行恢复播放。
                player?.prepare()
                return
            }
            nextAudio?.withdraw()
            nextAudio?.interrupt()
            val s = store.state.value
            val current = s.currentTrack
            val exo = player
            val item = exo?.currentMediaItem
            val config = item?.localConfiguration
            val unsupported = current?.extendedOriginal() == true && activeQualityKey == QualityTier.Original.key &&
                localCopy.value != current.id && error.errorCode in setOf(
                    PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED, PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
                    PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED, PlaybackException.ERROR_CODE_DECODING_FAILED)
            if (exo != null && item != null && config != null && (LocalFormats.failed(error) || unsupported) &&
                !item.usesCompatibility() &&
                (s.outputTargetId != "local" || current?.id == item.mediaId && installedOccurrence == occurrence)) {
                val audio = LibraryAudio.Compatible
                val fallback = activeNetworkRepository()?.libraryStream(item.mediaId, audio.quality)
                if (fallback != null) {
                    // 保留同一播放条目和播放意愿。改用单独的键，避免缓存再次送回坏原件。
                    val at = exo.currentPosition.coerceAtLeast(0L)
                    val copy = item.buildUpon().setUri(audio.url(fallback).toString()).setTag(AudioItem(compatible = true))
                        .setCustomCacheKey("${item.mediaId}@@${audio.cacheQuality}")
                        .setMimeType(MimeTypes.AUDIO_MPEG).build()
                    preloadedUri = null
                    networkStream = true
                    localCopy.value = item.mediaId
                    exo.setMediaItem(copy, at)
                    audioCacheManager?.playingFile(exo, null)
                    exo.prepare()
                    return
                }
            }
            // 临时文件被回收或无法解码时只重试一次，离线时也可用同曲其他音质的完整下载。
            if (preloadedUri != null && preloadedUri == player?.currentMediaItem?.localConfiguration?.uri &&
                s.outputTargetId == "local" && current != null && current.id == activeTrackId) {
                preloadedUri = null
                prepareAndPlay(current, currentScaledPositionMs(), autoPlay = s.isPlaying,
                    keepQualityKey = activeQualityKey, retryAfterPreloadError = true)
                return
            }
            com.trackferry.nativeapp.core.DiagLog.e(
                "播放",
                "${error.errorCodeName}（输出 ${store.state.value.outputTargetId}）：${store.state.value.currentTrack?.title.orEmpty()}",
                error,
            )
            if (store.state.value.outputTargetId != "local") return
            val reason = error.noAudioReason()
            if (!reason.isNullOrBlank() && current != null && current.id == activeTrackId) {
                val notify = unavailableSongs == 0
                if (s.isPlaying && s.playMode != PlayMode.RepeatOne && ++unavailableSongs < minOf(3, s.queue.size)) {
                    nextTrack()
                    if (notify) store.setErrorMessage(reason)
                    return
                }
                store.setErrorMessage(reason)
                store.setBuffering(false)
                store.reconcileClock(currentScaledPositionMs(), isPlaying = false)
                return
            }
            rememberInterruption(error)
            store.setBuffering(interrupted != null)
            store.reconcileClock(currentScaledPositionMs(), isPlaying = false)
            if (interrupted == null) store.setErrorMessage(if (!listening.active) "播放失败：${error.localizedMessage ?: error.errorCodeName}" else when (error.errorCode) {
                androidx.media3.common.PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                androidx.media3.common.PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT -> "暂时连不上服务器"
                androidx.media3.common.PlaybackException.ERROR_CODE_DECODING_FAILED,
                androidx.media3.common.PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED -> "这台设备暂时无法播放这个版本"
                androidx.media3.common.PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS -> "这首歌暂时放不了"
                else -> "播放中断了"
            })
            pushWidgetState(force = true)
        }

        override fun onAudioSessionIdChanged(audioSessionId: Int) {
            if (audioSessionId > 0) {
                dsp.attachToSession(audioSessionId)
            }
        }
    }

    init {
        scope.launch {
            repository.library.collect { lib ->
                val old = store.state.value.queue
                if (old.size <= 1000) store.syncTrackMetadata(lib.tracks)
                else {
                    val updated = withContext(Dispatchers.Default) {
                        val known = lib.tracks.associateBy(Track::id)
                        old.map { track ->
                            val fresh = known[track.id]
                            if (fresh == null || !track.canStart()) track else fresh
                        }.takeUnless { it == old }
                    }
                    if (updated != null && old === store.state.value.queue) {
                        store.refreshMetadata(old, updated)
                        boundSession?.takeIf { it.tracks === old }?.tracks = updated
                    }
                }
            }
        }
        scope.launch {
            store.state
                .map { it.qualityApplyNonce to it.qualityTier }
                .distinctUntilChanged { a, b -> a.first == b.first }
                .drop(1)
                .collect { (_, tier) ->
                    onQualityTierChanged(tier)
                }
        }
        scope.launch {
            store.state
                .map { it.outputTargetId }
                .distinctUntilChanged()
                .collect { targetId ->
                    restartRemoteObserver(targetId)
                }
        }
        startClockLoop()
        pushWidgetState(force = true)
    }

    private fun restartRemoteObserver(targetId: String) {
        remoteSyncJob?.cancel()
        remoteSyncJob = null
        tvSnapshot = null
        if (targetId == "local") {
            store.clearRemotePlaybackMeta()
            return
        }
        val netRepo = activeNetworkRepository() ?: return
        if (!netRepo.canUseHomeControl) return
        netRepo.liveClient.ensureRunning()
        remoteSyncJob = scope.launch {
            // 1. 监听 /api/live SSE 实时推送：跟随远程音箱播放/暂停、估算进度与切歌
            launch {
                netRepo.liveState.collect { snap ->
                    if (store.state.value.outputTargetId != targetId) return@collect
                    if (activeRemoteTarget()?.kind != OutputKind.XiaoAi) return@collect
                    val flow = snap.onDeck(targetId)
                    if (flow == null) {
                        // 换歌的空档里旧的一轮已结束、新的还没起来：不当成停了
                        if (!remoteSwitchPending() && store.state.value.currentTrack != null) store.showRemoteIdle()
                        return@collect
                    }
                    applyRemoteLiveFlow(netRepo, snap, flow)
                }
            }
            // 2. 定期拉取 /api/devices/{id}/control，同步音箱真实音量、播放方式与服务器队列总数（如 501 首）
            while (true) {
                if (store.state.value.outputTargetId != targetId) break
                if (!remoteSwitchPending() && (remoteSkipRequest != null || remoteExpectTitle != null)) {
                    endRemoteSwitch() // 等太久没换过来：撤掉过场，按实际状态显示
                    store.setBuffering(false)
                }
                val target = repository.outputTargets.value.firstOrNull { it.id == targetId }
                if (target?.kind == OutputKind.Tv || target?.kind == OutputKind.Cast) {
                    refreshTv(netRepo, targetId)
                    delay(2500L)
                    continue
                }
                if (target?.kind == OutputKind.XiaoAi) {
                    netRepo.fetchSpeakerControlState(targetId).onSuccess { ctl ->
                        if (store.state.value.outputTargetId != targetId) return@onSuccess
                        ctl.volume?.let { v -> store.setVolume((v.coerceIn(0, 100) / 100f)) }
                        when (ctl.mode) {
                            "order" -> store.setPlayMode(PlayMode.Sequential)
                            "loop" -> store.setPlayMode(PlayMode.Loop)
                            "one" -> store.setPlayMode(PlayMode.RepeatOne)
                            "shuffle" -> store.setPlayMode(PlayMode.Shuffle)
                        }
                        store.updateRemotePlaybackMeta(
                            queueCount = ctl.queueCount,
                            listName = ctl.queueListName,
                        )
                        if (ctl.state == "playing" && !store.state.value.isPlaying) {
                            store.reconcileClock(store.currentPositionMs(), isPlaying = true)
                            store.setBuffering(false)
                        } else if ((ctl.state == "paused" || ctl.state == "idle" && store.state.value.currentTrack == null) && store.state.value.isPlaying) {
                            store.reconcileClock(store.currentPositionMs(), isPlaying = false)
                            store.setBuffering(false)
                        }
                    }
                }
                delay(6_000L)
            }
        }
    }

    private var tvRead = 0L

    private suspend fun refreshTv(network: NetworkRepository, device: String) {
        val request = ++tvRead
        val result = network.tvSnapshot(device)
        if (request != tvRead || store.state.value.outputTargetId != device) return
        val snapshot = result.getOrElse {
            if (tvSnapshot == null) store.setErrorMessage(it.message ?: "读取电视队列失败")
            return
        }
        if (remoteSwitchPending() && remoteExpectTitle != null &&
            snapshot.tracks.getOrNull(snapshot.index)?.title != remoteExpectTitle) return
        endRemoteSwitch()
        val old = tvSnapshot
        tvSnapshot = snapshot
        if (snapshot.index !in snapshot.tracks.indices || snapshot.phase == "idle" && snapshot.tracks.isEmpty()) {
            store.showRemoteIdle()
            return
        }
        val playing = snapshot.phase == "playing"
        if (old?.revision != snapshot.revision || old.index != snapshot.index ||
            store.state.value.queue != snapshot.tracks) {
            store.setQueue(snapshot.tracks, snapshot.index, playing)
        }
        store.updateRemotePlaybackMeta(snapshot.tracks.size, snapshot.list, snapshot.phase)
        store.reconcileClock(snapshot.position, snapshot.tracks[snapshot.index].durationMs, playing)
        store.setBuffering(snapshot.phase == "buffering")
        snapshot.volume?.let { store.setVolume(it / 100f) }
        store.setPlayMode(when (snapshot.mode) {
            "loop" -> PlayMode.Loop
            "shuffle" -> PlayMode.Shuffle
            "one" -> PlayMode.RepeatOne
            else -> PlayMode.Sequential
        })
    }

    private val editingTv = kotlinx.coroutines.flow.MutableStateFlow<Pair<String, Int>?>(null)
    internal val tvQueueEdit: kotlinx.coroutines.flow.StateFlow<Pair<String, Int>?> = editingTv

    private fun editTvQueue(action: String, index: Int) {
        val network = activeNetworkRepository() ?: return
        val snapshot = tvSnapshot
        if (snapshot == null || store.state.value.outputTargetId != snapshot.device) {
            store.setErrorMessage("正在等待电视同步队列")
            return
        }
        val edit = snapshot.device to index
        // 同一台一次只改一处；别的电视还没回应时，不挡这台。
        if (editingTv.value?.first == snapshot.device) return
        editingTv.value = edit
        scope.launch {
            try {
                val failure = network.tvQueueCommand(snapshot, action, index).exceptionOrNull()
                if (failure is kotlinx.coroutines.CancellationException) throw failure
                refreshTv(network, snapshot.device)
                if (failure != null && store.state.value.outputTargetId == snapshot.device) {
                    store.setErrorMessage(failure.message ?: "电视队列修改失败")
                }
            } finally { editingTv.compareAndSet(edit, null) }
        }
    }

    fun removeQueueItem(index: Int) {
        val before = store.state.value
        if (before.outputTargetId != "local" && !isSandboxMode()) return editTvQueue("remove", index)
        if (before.queue.size > 1 && index == before.currentIndex) {
            val at = index.coerceAtMost(before.queue.lastIndex - 1)
            val next = if (at < index) at else index + 1
            if (!before.queue[next].canStart()) {
                store.setErrorMessage("下一首暂时不可用，请先移除失效歌曲")
                return
            }
        }
        store.removeFromQueue(index)
        val after = store.state.value
        if (index != before.currentIndex || after.queue.size == before.queue.size) return
        val track = after.currentTrack ?: return
        cancelPendingRecovery()
        playRequest++
        driftJob?.cancel()
        loadJob?.cancel()
        player?.stop()
        listening.songChanged()
        occurrence = ++nextOccurrence
        store.selectTrackAt(after.currentIndex, autoPlay = before.isPlaying)
        prepareAndPlay(track, startFromMs = 0L, autoPlay = before.isPlaying)
        reportPlaylistProgressIfActive(finished = false, force = true)
    }

    private suspend fun applyRemoteLiveFlow(
        netRepo: NetworkRepository,
        snap: com.trackferry.nativeapp.network.LiveSnapshot,
        flow: com.trackferry.nativeapp.network.LiveFlow,
    ) {
        val phase = flow.phase
        val remotePlaying = phase == "playing"
        val remoteBuffering = phase == "resuming" || (phase.isBlank() && flow.outcome == "running")
        flow.volume?.let { v -> store.setVolume(v.coerceIn(0, 100) / 100f) }
        // 刚让它切上一首/下一首：还是原来那首就说明没换过来，旧状态不往界面上放，过场接着放
        if (remoteSwitchPending()) {
            val leaving = remoteLeavingTitle
            val expect = remoteExpectTitle
            if (leaving != null && (flow.title.isBlank() || flow.title == leaving)) return
            if (expect != null && !flow.title.equals(expect, ignoreCase = true)) return
            endRemoteSwitch()
        }
        store.updateRemotePlaybackMeta(phase = phase)
        store.setBuffering(remoteBuffering)

        // 若音箱已切到另一首歌，自动把当前展示曲目同步为音箱正在放的歌
        val cur = store.state.value.currentTrack
        val remoteId = when {
            flow.trackId > 0L -> flow.trackId.toString()
            flow.onlineKey.isNotBlank() -> flow.onlineKey.removePrefix("online:")
            else -> ""
        }
        val curCleanId = cur?.id?.removePrefix("online:").orEmpty()
        if (flow.title.isNotBlank() && ((remoteId.isNotBlank() && remoteId != curCleanId) || cur == null || cur.title != flow.title)) {
            val libMatch = if (flow.trackId > 0L) {
                kotlinx.coroutines.withContext(Dispatchers.IO) { netRepo.getTrack(flow.trackId.toString()) }
            } else null
            val resolvedTrack = libMatch ?: run {
                val srcKey = com.trackferry.nativeapp.core.SourceCatalog.sourceKeyOf(flow.onlineKey, flow.source)
                val coverUrl = netRepo.resolveCoverUrlForLive(flow.cover)
                val draftTrack = Track(
                    id = remoteId.ifBlank { "remote-${flow.id}" },
                    title = flow.title,
                    artist = flow.artist,
                    artistId = "",
                    album = flow.album,
                    albumId = "",
                    durationMs = flow.durationMs.coerceAtLeast(0L),
                    coverUrl = coverUrl,
                    artwork = com.trackferry.nativeapp.network.ClientApiService.paletteForSeed("${flow.title}-${flow.artist}"),
                    sourcePlatform = com.trackferry.nativeapp.core.SourceCatalog.sourceDisplayName(srcKey, flow.origin).ifBlank { "曲库" },
                    sourceKey = srcKey,
                    origin = flow.origin,
                )
                netRepo.ensurePlayableTrack(draftTrack, store.state.value.qualityTier.key)
            }
            if (!homeAllowed() || store.state.value.outputTargetId != flow.deviceId) return
            store.setQueue(listOf(resolvedTrack), 0, autoPlay = remotePlaying)
        }

        if (phase.isNotBlank()) {
            val estPos = snap.estimatedPositionMs(flow)
            val dur = flow.durationMs.takeIf { it > 0L }
            val now = store.state.value
            val ours = store.currentPositionMs()
            // 同一首、两边都在放、只差一点：沿用本机推算的位置。服务端每次推来的估算前后差几百毫秒，
            // 照单全收会让进度和歌词来回跳（歌词「反复横跳」）
            val steady = remotePlaying && now.isPlaying && now.pendingSeekTargetMs == null &&
                now.currentTrack?.title == flow.title && abs(ours - estPos) < REMOTE_DRIFT_TOLERANCE_MS
            store.reconcileClock(
                actualPositionMs = if (steady) ours else estPos,
                actualDurationMs = dur,
                isPlaying = remotePlaying,
            )
        }
    }

    // 让远端切上一首/下一首后，等它真换过来前的那首歌名与期限
    @Volatile private var remoteLeavingTitle: String? = null
    private var remoteSkipRequest: Long? = null
    @Volatile private var remoteExpectTitle: String? = null
    @Volatile private var remoteSwitchUntilMs = 0L

    private fun remoteSwitchPending(): Boolean = System.currentTimeMillis() < remoteSwitchUntilMs

    private fun beginRemoteSkip() {
        remoteSkipRequest = playRequest
        remoteExpectTitle = null
        remoteLeavingTitle = store.state.value.currentTrack?.title
        remoteSwitchUntilMs = System.currentTimeMillis() + REMOTE_SWITCH_WAIT_MS
        store.setBuffering(true)
    }

    private fun endRemoteSwitch() {
        remoteSkipRequest = null
        remoteExpectTitle = null
        remoteLeavingTitle = null
        remoteSwitchUntilMs = 0L
    }

    fun wakeRemoteSpeaker() {
        val target = activeRemoteTarget() ?: return
        if (target.kind != OutputKind.XiaoAi) return
        val netRepo = activeNetworkRepository() ?: return
        val request = playRequest
        scope.launch {
            netRepo.sendRemoteControl(target, "wake").onSuccess {
                if (!currentControl(target, request)) return@onSuccess
                store.showSuccess("已唤醒，直接说话就行")
            }.onFailure { err ->
                if (!currentControl(target, request)) return@onFailure
                store.setErrorMessage(err.message ?: "唤醒 ${target.name} 失败")
            }
        }
    }

    fun stopRemoteSpeaker() {
        val target = activeRemoteTarget() ?: return
        val netRepo = activeNetworkRepository() ?: return
        val request = ++playRequest
        scope.launch {
            netRepo.sendRemoteControl(target, "stop").onSuccess {
                if (!currentControl(target, request)) return@onSuccess
                store.reconcileClock(0L, isPlaying = false)
                store.setBuffering(false)
                store.clearRemotePlaybackMeta()
            }.onFailure { err ->
                if (!currentControl(target, request)) return@onFailure
                store.setErrorMessage(err.message ?: "停止 ${target.name} 失败")
            }
        }
    }

    fun forceLocalExperience() {
        handoffEpoch++
        remoteSyncJob?.cancel()
        remoteSyncJob = null
        tvRead++
        tvSnapshot = null
        if (store.state.value.outputTargetId == "local") {
            if (remoteSwitchPending()) {
                endRemoteSwitch()
                store.setBuffering(player?.playbackState == Player.STATE_BUFFERING)
            }
            return
        }
        selectOutputForControl("local")
    }

    private var savedSession: SessionQueue? = null
    private var savedPreferDownloads = false
    private var savedOccurrence = 0L
    private var savedInstalled = -1L
    private var savedHeard = -1L

    private fun saveBeforeRemote() {
        savedSession = currentSession()
        savedPreferDownloads = preferDownloads
        savedOccurrence = occurrence
        savedInstalled = installedOccurrence
        savedHeard = heardOccurrence
        if (activeTrackId != null && activeTrackId == store.state.value.currentTrack?.id && player != null) {
            store.reconcileClock(currentScaledPositionMs())
        }
        store.saveLocalSession(activePlaylistId, activePlaylistSessionMs)
        listening.save()
    }

    private fun rememberInterruption(error: androidx.media3.common.PlaybackException) {
        val s = store.state.value
        val track = s.currentTrack ?: return
        val network = error.errorCode == androidx.media3.common.PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
            error.errorCode == androidx.media3.common.PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT
        if (!network || !s.isPlaying || activeTrackId != track.id) return
        if (recoveredTrackId != track.id) recoveries = 0
        if (recoveries >= MAX_RECOVERIES) return
        interrupted = Interrupted(
            trackId = track.id,
            positionMs = currentScaledPositionMs(),
            qualityKey = activeQualityKey,
            atMs = android.os.SystemClock.elapsedRealtime(),
            requestId = playRequest,
            wasPlaying = s.isPlaying,
            compatible = player?.currentMediaItem.usesCompatibility(),
        )
        onConnectionLost?.invoke()
    }

    /** 线路重新选好后，在主线程串行校验最新播放意图：未暂停、未切歌、未切输出且在窗口内才从断点续播。 */
    internal fun resumeAfterRoute() {
        scope.launch {
            if (listening.checkDeadline()) return@launch
            val cut = interrupted ?: return@launch
            interrupted = null
            store.setBuffering(false)
            val s = store.state.value
            val nowMs = android.os.SystemClock.elapsedRealtime()
            if (!shouldResumeAfterRoute(cut, playRequest, s.currentTrack?.id, s.outputTargetId, cut.wasPlaying, nowMs)) {
                return@launch
            }
            val track = s.currentTrack ?: return@launch
            recoveredTrackId = cut.trackId
            recoveries++
            store.setErrorMessage(null)
            store.setOptimisticPlaying(true)
            prepareAndPlay(track, startFromMs = cut.positionMs, keepQualityKey = cut.qualityKey, compatible = cut.compatible)
        }
    }

    /** 两条线路都不通：在主线程串行更新提示，停在原位置。 */
    internal fun routeStillLost() {
        scope.launch {
            if (interrupted == null) return@launch
            store.setBuffering(false)
            store.setErrorMessage("暂时连不上服务器")
        }
    }

    private fun onQualityTierChanged(tier: QualityTier) {
        val s = store.state.value
        val track = s.currentTrack ?: return
        if (tier.key == activeQualityKey) return
        activeQualityKey = tier.key
        // 会话条目只保存歌曲身份。重新取流时按当前连接和音质解析地址。
        val canResolve = !track.streamUrl.isNullOrBlank() || activeNetworkRepository()?.isOffline == false &&
            (track.libraryNumber() != null || ':' in track.id)
        if (canResolve && !preferDownloads && s.outputTargetId == "local" && (s.isPlaying || activeTrackId == track.id)) {
            val pos = store.currentPositionMs()
            val shouldPlay = s.isPlaying
            prepareAndPlay(track, startFromMs = pos, autoPlay = shouldPlay)
        }
    }

    private fun resolveStreamUri(rawUrl: String, qualityKey: String): Uri {
        val cleanQuality = qualityKey.ifBlank { "original" }
        val url = if (rawUrl.contains("quality=")) {
            rawUrl.replace(Regex("([?&])quality=[^&]*"), "$1quality=$cleanQuality")
        } else if (rawUrl.contains("/api/client/v1/stream/")) {
            val sep = if (rawUrl.contains("?")) "&" else "?"
            "$rawUrl${sep}quality=$cleanQuality"
        } else {
            rawUrl
        }
        return Uri.parse(url)
    }

    /**
     * 供 `TrackFerryPlaybackService` 复用全进程唯一的 `ExoPlayer` 实例，
     * 彻底避免 Controller 与 Service 各自建实例导致的幽灵声道无法暂停问题。
     */
    internal fun getOrCreatePlayer(): ExoPlayer = ensurePlayer()

    internal fun onServiceDestroyed() {
        sessionPlayerChanged = null
        serviceStarted = false
        controllerFuture = null
    }

    /** 供锁屏 / 通知栏 / 蓝牙耳机通过 MediaSession 直接触发恢复播放（与 App 内按钮同源）。 */
    internal fun playFromSession() {
        val s = store.state.value
        store.remotePlayAction(true, isSandboxMode())?.let { action ->
            playRequest++
            dispatchRemoteControl(action)
            pushWidgetState(force = true)
            return
        }
        val track = s.currentTrack ?: return
        if (s.isPlaying && loadJob?.isActive == true) return
        if (!s.isPlaying) playRequest++
        store.setOptimisticPlaying(true)
        resumeLocal(track)
        pushWidgetState(force = true)
    }

    private fun resumeLocal(track: Track) {
        if (loadJob?.isActive == true && store.state.value.isBuffering) return
        val curExo = player
        if (activeTrackId != track.id || curExo == null || curExo.mediaItemCount == 0 ||
            curExo.playbackState == Player.STATE_IDLE) {
            prepareAndPlay(track, startFromMs = store.currentPositionMs())
        } else {
            applyEffectiveVolume()
            curExo.play()
        }
    }

    /** 供锁屏 / 通知栏 / 蓝牙耳机通过 MediaSession 直接触发暂停（与 App 内按钮同源）。 */
    internal fun pauseFromSession() {
        fadeJob?.cancel()
        catalogJob?.cancel()
        cancelPendingRecovery()
        playRequest++
        store.setOptimisticPlaying(false)
        loadJob?.cancel()
        // 接回还在缓冲时就撤销起播，不能等下一次轮询才静音。
        player?.pause()
        if (store.state.value.outputTargetId != "local" && !isSandboxMode()) {
            dispatchRemoteControl("pause")
            pushWidgetState(force = true)
            return
        }
        store.setBuffering(false)
        reportSession(force = true)
        reportPlaylistProgressIfActive(finished = false, force = true)
        pushWidgetState(force = true)
    }

    private fun releasePreload() {
        player?.let { audioCacheManager?.playingFile(it, null) }
        nextAudio?.startPlayback(null, activeQualityKey)
        preloadedUri = null
        networkStream = false
    }

    fun attachExternalPlayer(exoPlayer: ExoPlayer) {
        if (player === exoPlayer) return
        fadeJob?.cancel()
        nextAudio?.withdraw()
        val oldPlayer = player
        oldPlayer?.let {
            it.removeListener(playerListener)
            runCatching {
                it.playWhenReady = false
                it.pause()
                it.stop()
                it.release()
            }
        }
        oldPlayer?.removeAnalyticsListener(AudioDiag.analytics)
        releasePreload()
        player = exoPlayer
        exoPlayer.addListener(playerListener)
        exoPlayer.addAnalyticsListener(AudioDiag.analytics)
        applyEffectiveVolume()
        dsp.attachToSession(exoPlayer.audioSessionId)
    }

    private fun ensurePlayer(): ExoPlayer = player ?: createPlayer(focus = true).also { exo ->
        bindPlayer(exo)
        applyEffectiveVolume()
    }

    private fun bindPlayer(exo: ExoPlayer) {
        player = exo
        exo.addListener(playerListener)
        exo.addAnalyticsListener(AudioDiag.analytics)
        dsp.attachToSession(exo.audioSessionId)
    }

    private fun createPlayer(focus: Boolean): ExoPlayer {
        var created: ExoPlayer? = null
        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()
        val renderers = object : DefaultRenderersFactory(context) {
            override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioOutputPlaybackParameters: Boolean): SpectrumSink {
                val processor = TrackFerryPcmProcessor(dsp) { normalizeVolume.value }
                val output = DefaultAudioSink.Builder(context)
                    .setEnableFloatOutput(false)
                    .setEnableAudioOutputPlaybackParameters(enableAudioOutputPlaybackParameters)
                    .setAudioProcessors(arrayOf(processor))
                    .build()
                return SpectrumSink(output, store, processor) { created != null && player === created }
            }
        }
        val builder = ExoPlayer.Builder(context, renderers)
            .setLoadControl(AudioLoadControl { networkStream && nextAudio?.settings?.value?.weakNetwork == true })
            .setAudioAttributes(audioAttributes, focus)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)

        val client = okHttpClient
        if (client != null) {
            val dsFactory = CacheAwareDataSourceFactory(
                context = context,
                okHttpClient = client,
                audioCacheManager = audioCacheManager,
                tokenProvider = tokenProvider,
            )
            builder.setMediaSourceFactory(AudioItemSource { LocalFormats.wrap(dsFactory.createDataSource()) })
        } else {
            val plain = androidx.media3.datasource.DefaultDataSource.Factory(context)
            builder.setMediaSourceFactory(AudioItemSource { LocalFormats.wrap(plain.createDataSource()) })
        }

        return builder.build().also { created = it }
    }

    /** 诊断用：音频链路完整快照（输出设备、AudioTrack、均衡器真实参数、系统音效）。 */
    fun audioDebugReport(): String = AudioDiag.report(context, player, dsp)

    fun setForeground(foreground: Boolean) {
        isForeground = foreground
        if (foreground) listening.checkDeadline() else listening.save()
    }

    /** 录音只恢复自己暂停的本机歌曲。期间的播控、拔耳机和定时停止优先。 */
    internal fun pauseForAnnouncement(): (() -> Unit)? {
        val before = store.state.value
        val track = before.currentTrack ?: return null
        if (!before.isPlaying || before.outputTargetId != "local") return null
        val deadline = listening.until.value
        val output = audioOutputRevision
        pauseFromSession()
        val request = playRequest
        return {
            val now = store.state.value
            if (request == playRequest && output == audioOutputRevision &&
                !now.isPlaying && now.outputTargetId == "local" && now.currentTrack?.id == track.id &&
                (deadline <= 0L || System.currentTimeMillis() < deadline) && !listening.checkDeadline()
            ) togglePlayPause()
        }
    }

    fun togglePlayPause() {
        val s = store.state.value
        val nextPlaying = !s.isPlaying
        store.remotePlayAction(nextPlaying, isSandboxMode())?.let { action ->
            playRequest++
            dispatchRemoteControl(action)
            pushWidgetState(force = true)
            return
        }
        val track = s.currentTrack ?: return
        playRequest++
        store.setOptimisticPlaying(nextPlaying)

        if (nextPlaying) {
            ensureServiceStarted()
            resumeLocal(track)
        } else {
            cancelPendingRecovery()
            loadJob?.cancel()
            store.setBuffering(false)
            player?.let {
                it.playWhenReady = false
                it.pause()
            }
            reportSession(force = true)
            reportPlaylistProgressIfActive(finished = false, force = true)
        }
        pushWidgetState(force = true)
    }

    internal fun isSandboxMode(): Boolean = when (repository) {
        is SwitchingRepository -> repository.isSandboxMode()
        is NetworkRepository -> false
        else -> true
    }

    private fun activeNetworkRepository(): NetworkRepository? = when (repository) {
        is NetworkRepository -> repository
        is SwitchingRepository -> if (!repository.isSandboxMode()) repository.network else null
        else -> null
    }

    private var reportedOnline = -1L
    private var nextOnlineReport = 0L
    private var onlineReport: Job? = null

    // 单独点歌也有播放编号。只转达出声时的播放器位置，留不留、何时留由服务端判断。
    private fun reportOnlineProgress(track: Track, positionMs: Long) {
        if (!networkStream || installedOccurrence != occurrence || ':' !in track.id) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (reportedOnline == occurrence && (now < nextOnlineReport || onlineReport?.isActive == true)) return
        val network = activeNetworkRepository()?.takeUnless { it.isOffline } ?: return
        val owner = network.ListSession()
        val play = occurrence
        reportedOnline = play
        nextOnlineReport = now + 5_000L
        onlineReport = scope.launch {
            try {
                if (owner.reportOnlineProgress(track.id.removePrefix("online:"), play, positionMs) &&
                    reportedOnline == play) nextOnlineReport = Long.MAX_VALUE
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { /* 下次只发最新位置。 */ }
        }
    }

    private fun reportPlaylistProgressIfActive(finished: Boolean, force: Boolean = false) {
        if (store.state.value.outputTargetId != "local") return
        val plId = activePlaylistId ?: return
        val track = store.state.value.currentTrack ?: return
        val netRepo = activeNetworkRepository() ?: return
        val now = System.currentTimeMillis()
        if (!force && now - lastProgressReportWallMs < 10_000L) return
        lastProgressReportWallMs = now
        val posMs = store.currentPositionMs()
        val sessMs = activePlaylistSessionMs.takeIf { it > 0L } ?: now
        scope.launch {
            netRepo.reportPlaylistProgress(
                playlistId = plId,
                track = track,
                positionMs = posMs,
                finished = finished,
                sessionMs = sessMs,
            )
        }
    }

    internal fun sleepOutput() = activeRemoteTarget()
    internal suspend fun waitForRemotePause(target: OutputTarget, plan: SleepTarget) {
        checkNotNull(activeNetworkRepository()) { "设备不可用" }.waitToPause(target, plan)
    }

    private fun activeRemoteTarget(): OutputTarget? {
        if (!homeAllowed()) return null
        val id = store.state.value.outputTargetId
        if (id == "local") return null
        return repository.outputTargets.value.firstOrNull { it.id == id }
    }

    private fun currentControl(target: OutputTarget, request: Long) =
        homeAllowed() && request == playRequest && store.state.value.outputTargetId == target.id

    private fun dispatchRemoteControl(
        action: String,
        volume: Int? = null,
        mode: String? = null,
        positionMs: Long? = null,
    ) {
        val target = activeRemoteTarget() ?: run {
            com.trackferry.nativeapp.core.DiagLog.w("控制", "$action 没发出去：找不到当前输出 ${store.state.value.outputTargetId}")
            store.setErrorMessage("找不到当前播放设备，请重新选择")
            store.setBuffering(false)
            endRemoteSwitch()
            return
        }
        val netRepo = activeNetworkRepository() ?: return
        val shown = store.state.value
        val request = playRequest
        val started = android.os.SystemClock.elapsedRealtime()
        scope.launch {
            netRepo.sendRemoteControl(
                target = target,
                action = action,
                volume = volume,
                mode = mode,
                positionMs = positionMs,
            ).onSuccess {
                // 「暂停不了」时看这一行：发的是不是 pause、按下时界面以为它在不在放
                com.trackferry.nativeapp.core.DiagLog.i(
                    "控制",
                    "$action → ${target.name} 成功 ${android.os.SystemClock.elapsedRealtime() - started}ms（按下时界面显示${if (shown.isPlaying) "在放" else "停着"} · ${shown.currentTrack?.title ?: "无歌"}）",
                )
            }.onFailure { err ->
                // 后来的暂停只接管播放状态。换歌失败仍要撤掉自己的过场，不能撤掉下一次换歌或推送。
                if (action == "next" || action == "previous") {
                    if (remoteSkipRequest != request || !homeAllowed() || store.state.value.outputTargetId != target.id) return@onFailure
                    endRemoteSwitch()
                    store.setBuffering(false)
                }
                if (!currentControl(target, request)) return@onFailure
                if (action == "play" || action == "pause") {
                    if (store.state.value.isPlaying == shown.isPlaying) store.setOptimisticPlaying(action == "pause")
                }
                com.trackferry.nativeapp.core.DiagLog.e("控制", "$action → ${target.name}（按下时界面显示${if (shown.isPlaying) "在放" else "停着"}）", err)
                store.setErrorMessage(err.message ?: "控制 ${target.name} 失败")
            }
        }
    }

    fun selectOutputForControl(targetId: String) {
        if (targetId != "local" && !homeAllowed()) return
        nextAudio?.withdraw()
        handoffRevision++
        val prevTargetId = store.state.value.outputTargetId
        cancelPendingRecovery()
        playRequest++
        if (prevTargetId == "local" && targetId != "local") saveBeforeRemote()
        if (prevTargetId != "local" && targetId == "local") {
            // 在输出仍是远端时恢复，避免监听先把远端列表当成本机列表保存。
            player?.pause()
            val saved = store.restoreLocalSession()
            if (saved != null && saved.state.queue.isNotEmpty()) {
                preferDownloads = savedPreferDownloads
                boundSession = savedSession
                occurrence = savedOccurrence
                installedOccurrence = savedInstalled
                heardOccurrence = savedHeard
            }
            savedSession = null
            activePlaylistId = saved?.playlist
            activePlaylistSessionMs = saved?.sessionMs ?: 0L
            lastProgressReportWallMs = 0L
            if (saved == null) store.clearQueue()
        }
        store.setOutputTarget(targetId)
        store.setErrorMessage(null)
        store.setBuffering(false)
        endRemoteSwitch()
        if (targetId == "local") {
            // 切回本机观看时，彻底清除远端音箱元数据，并严格以本机真实 ExoPlayer 状态校准（推走暂停后必显示「停着」而非「仍在播放」）
            store.clearRemotePlaybackMeta()
            store.setVolume(1f)
            val loaded = activeTrackId != null && activeTrackId == store.state.value.currentTrack?.id
            val localPlaying = loaded && player?.let { it.isPlaying || it.playWhenReady } == true
            val localPosMs = if (player != null && loaded) {
                currentScaledPositionMs()
            } else {
                store.currentPositionMs()
            }
            store.reconcileClock(
                actualPositionMs = localPosMs,
                isPlaying = localPlaying,
            )
            pushWidgetState(force = true)
            return
        }
        if (prevTargetId == "local") {
            loadJob?.cancel()
            player?.let {
                it.playWhenReady = false
                it.pause()
            }
        }
        store.clearRemotePlaybackMeta()
        // 若目标音箱正在播放，立刻从实时流同步它的曲目与进度；若空闲则立即置为未播放，绝不把上台设备的播放态串过来
        val netRepo = activeNetworkRepository()
        val snap = netRepo?.liveState?.value
        val flow = snap?.onDeck(targetId)
        if (netRepo != null && snap != null && flow != null) {
            scope.launch { applyRemoteLiveFlow(netRepo, snap, flow) }
        } else {
            // 这台没在放：页面清成「没在放」，不留上一台的歌和进度
            store.showRemoteIdle()
        }
        pushWidgetState(force = true)
    }

    fun cyclePlayMode(): PlayMode {
        val next = store.cyclePlayMode()
        if (store.state.value.outputTargetId != "local" && !isSandboxMode()) {
            val wire = next.wire
            dispatchRemoteControl("mode", mode = wire)
        } else if (next != PlayMode.RepeatOne) {
            // 同网页：换到单曲循环不动顺序；换到随机真打乱，换回顺序或循环排回原样
            store.arrange(next == PlayMode.Shuffle)
            pushWidgetState(force = true)
        }
        return next
    }

    /** 从记录里选了在本机重放：先切回看本机，再照常点歌。原设备不受影响，加载失败也走平常的提示。 */
    internal fun replayLocal(track: Track) {
        if (store.state.value.outputTargetId != "local") selectOutputForControl("local")
        playTrack(track)
    }

    private fun relayFrom(id: String, speaker: SpeakerHandoffSnapshot?, tv: NetworkRepository.TvSnapshot?): JSONObject? =
        when {
            speaker?.whole == false -> JSONObject().put("output", id).put("run_id", speaker.runId)
            tv?.whole == false -> JSONObject().put("output", "tv:$id").put("revision", tv.revision).put("entry", tv.entry)
            else -> null
        }

    /** 只替换正在听的那一项。本机暂停时换完仍停着；音箱和电视同网页，换完就起播。 */
    internal suspend fun switchVersion(base: Track, next: Track, output: OutputTarget) {
        val before = store.state.value
        val request = playRequest
        fun unchanged() = request == playRequest && store.state.value.let {
            it.outputTargetId == output.id && it.currentTrack?.id == base.id
        }
        check(unchanged()) { "等这首开始播放后才能换。" }
        if (output.kind == OutputKind.Local) {
            // 抽屉中途关掉也要换完或退回；那时失败改用底部提示。
            val swap = scope.async { switchLocalVersion(base, next) }
            try {
                swap.await()
            } catch (closed: kotlinx.coroutines.CancellationException) {
                scope.launch { runCatching { swap.await() }.onFailure { store.setErrorMessage(it.message) } }
                throw closed
            }
            return
        }
        val network = checkNotNull(activeNetworkRepository()) { "无法连接到播放设备" }
        val speaker = if (output.kind == OutputKind.XiaoAi) network.takeSpeakerSnapshot(output.id, before.qualityTier.key).getOrThrow() else null
        val tv = if (speaker == null) network.takeTvSnapshot(output.id).getOrThrow() else null
        if (!unchanged()) return // 用户已经换了别的
        val tracks = speaker?.tracks ?: checkNotNull(tv).tracks
        val index = speaker?.index ?: checkNotNull(tv).index
        check(tracks.getOrNull(index)?.id?.removePrefix("online:") == base.id.removePrefix("online:")) { "那边已经不在放这首了" }
        check(tv?.phase != "buffering") { "电视还没有可接续的播放" }
        val playlist = speaker?.playlistId ?: tv?.playlistId
        val from = relayFrom(output.id, speaker, tv)?.put("swap", next.songRef())
        val items = speaker?.items?.takeIf { it.size == tracks.size }?.toMutableList()?.apply {
            this[index] = com.trackferry.nativeapp.network.HandoffRefItem(
                id = next.id.toLongOrNull() ?: 0L,
                online = if (next.id.toLongOrNull() == null) next.id.removePrefix("online:") else "",
                title = next.title, artist = next.artist,
            )
        }
        check(network.handoffToRemote(
            output, tracks.toMutableList().apply { this[index] = next }, index,
            speaker?.positionMs ?: checkNotNull(tv).position,
            mode = speaker?.mode ?: checkNotNull(tv).mode, playlistId = playlist,
            listName = speaker?.listName ?: tv?.list, drift = speaker?.drift ?: tv?.drift,
            sessionMs = if (playlist == null) 0L else System.currentTimeMillis(), explicitItems = items, from = from,
        ).getOrThrow()) { "播放设备没有确认" }
        before.notice?.let(store::dismissNotice) // 只清换之前留下的，途中新出的照样显示
    }

    /** 同 here.ts 的 swap 和 broken：换不成就退回原来的版本和位置，放不放照用户最后的意思。 */
    private suspend fun switchLocalVersion(base: Track, next: Track) {
        val at = store.currentPositionMs()
        val position = if (next.durationMs > 0L) withinTrack(at, next.durationMs) else at
        val playing = store.state.value.isPlaying
        // 出错停下的播放器还留着播放意图，先收掉，免得装新版本时把自己的加载取消。
        if (!playing) player?.pause()
        playRequest++
        listening.songChanged()
        occurrence = ++nextOccurrence
        store.replaceCurrentTrack(next)
        store.reconcileClock(position, next.durationMs, playing)
        if (playing) ensureServiceStarted()
        prepareAndPlay(next, position, autoPlay = playing)
        var loading = loadJob
        // 有了别的加载，或歌、输出变了：用户已经换了别的，不再管这次。
        fun replaced() = loadJob !== loading || store.state.value.let {
            it.outputTargetId != "local" || it.currentTrack?.id != next.id
        }
        val ready = kotlinx.coroutines.withTimeoutOrNull(20_000L) {
            while (!replaced()) {
                if (loading?.isCancelled == true) {
                    // 还没装进播放器就按了暂停：照样装好，停着。
                    prepareAndPlay(next, store.currentPositionMs(), autoPlay = false)
                    loading = loadJob
                } else if (loading?.isCompleted == true) {
                    val local = player
                    if (local == null || local.playerError != null || local.currentMediaItem?.mediaId != next.id) return@withTimeoutOrNull false
                    if (local.playbackState == Player.STATE_READY || local.playbackState == Player.STATE_IDLE) break
                }
                delay(40L)
            }
            true
        } == true
        if (ready || replaced()) return
        store.state.value.notice?.takeIf { it.failed }?.let(store::dismissNotice)
        // 出错不会改播放意图，用户暂停才会：取流期间停下的，退回后也不出声。
        val resume = player?.playWhenReady == true
        playRequest++
        store.replaceCurrentTrack(base)
        store.reconcileClock(at, base.durationMs, resume)
        prepareAndPlay(base, at, autoPlay = resume)
        loadJob?.join()
        error("这个版本暂时放不了，已回到原来的版本")
    }

    /** 本机现在的列表和位置；看着音箱或电视时没有。 */
    private fun localNow() = store.state.value.takeIf { it.outputTargetId == "local" && it.currentTrack != null }
        ?.let { PlaybackStore.LocalSession(it.copy(positionMs = store.currentPositionMs()), activePlaylistId, 0L) }

    /** 把换下来的留着，能放回。连同正在用的一共留 3 张，同服务端的播放会话。 */
    private fun shelve(old: PlaybackStore.LocalSession?, room: Int = 2, next: List<Track>? = null, without: String? = null): String? {
        val name = old?.playlist?.let { id ->
            val library = repository.library.value
            library.playlists.firstOrNull { it.id == id || it.guid == id }?.name ?: library.neteasePlaylists.firstOrNull { it.id == id }?.name
        }.orEmpty()
        return listening.shelve(old?.state, old?.playlist, name, room, next, without)
    }

    /** 放回留着的一张：停在原来的歌和进度，等人按播放；正在用的换下来留着。 */
    internal fun putBack(id: String) {
        scope.launch {
            val request = playRequest
            val account = listening.partition
            val saved = try {
                listening.openKept(id)
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (failure: Exception) {
                // 读的时候换了账号或退出了，不在新界面上提示
                if (account == listening.partition) store.setErrorMessage(failure.message ?: "这张列表读不出来了")
                return@launch
            }
            // 存下来以后收藏、歌名可能改过，换成曲库里现在的
            val queue = withContext(Dispatchers.Default) {
                val now = repository.library.value.tracks.associateBy { it.id }
                saved.queue.map { if (it.canStart()) now[it.id] ?: it else it }
            }
            if (!queue[saved.index].canStart()) {
                if (request == playRequest && account == listening.partition)
                    store.setErrorMessage("存档里的当前曲目已失效，保留原有列表")
                return@launch
            }
            prepareQueue(queue, saved.index, saved.originalRanks) { ready ->
                if (request != playRequest || account != listening.partition) return@prepareQueue
                if (store.state.value.outputTargetId != "local") selectOutputForControl("local")
                installPaused(ready, saved.mode, saved.positionMs, saved.playlist, id, null)
            }
        }
    }

    private fun installPaused(
        ready: PlaybackStore, mode: PlayMode, position: Long, playlist: String?, localId: String?, session: SessionQueue?,
    ) {
        val old = localNow()
        cancelPendingRecovery()
        playRequest++
        catalogJob?.cancel()
        driftJob?.cancel()
        loadJob?.cancel()
        activeTrackId = null
        isUsingSandboxSynth = false
        player?.run {
            pause()
            stop()
            clearMediaItems()
        }
        releasePreload()
        listening.songChanged(replaced = true)
        occurrence = ++nextOccurrence
        boundSession = session
        preferDownloads = false
        store.adopt(ready, autoPlay = false)
        store.setPlayMode(mode)
        store.reconcileClock(position, isPlaying = false)
        store.setBuffering(false)
        restorePlaylist(playlist)
        shelve(old, next = store.state.value.queue, without = localId)
        listening.save()
        pushWidgetState(force = true)
    }

    internal suspend fun restoreServer(owner: NetworkRepository.ListSession, id: String) {
        val request = playRequest
        val before = store.state.value
        val account = listening.partition
        owner.checkCurrent()
        val saved = PlaySessions(owner).restore(id)
        val ranks = if (saved.mode == PlayMode.Shuffle) saved.slots.asList() else emptyList()
        prepareQueue(saved.tracks, saved.index, ranks) { ready ->
            owner.checkCurrent()
            check(account == listening.partition && request == playRequest && before.queue === store.state.value.queue &&
                store.state.value.outputTargetId == "local") { "播放已变化，请重新选择" }
            installPaused(ready, saved.mode, saved.position, saved.playlist, null, saved)
        }
    }

    internal suspend fun removeSelected(expected: List<Track>, indices: Set<Int>) {
        val before = store.state.value
        val origin = store.playOrigin
        check(before.outputTargetId == "local" && before.queue === expected) { "列表已更新" }
        val original = currentSession()
        val network = activeNetworkRepository()
        val owner = network?.ListSession()
        val edit = withContext(Dispatchers.Default) { withoutSelected(before, indices) }
        prepareQueue(edit.queue, edit.currentIndex, edit.originalRanks) { ready ->
            val now = store.state.value
            check(origin === store.playOrigin && now.queue === expected && now.currentIndex == before.currentIndex &&
                now.outputTargetId == "local" && now.playMode == before.playMode) { "播放已变化，请重新选择" }
            driftJob?.cancel()
            boundSession = null
            store.adoptEdit(ready)
            listening.save()
        }
        if (original != null && network != null && owner != null) {
            val position = store.currentPositionMs()
            scope.launch {
                try {
                    val updated = PlaySessions(owner).removeSlots(original, before.currentIndex, position,
                        !before.isPlaying, indices, edit.queue, edit.currentIndex)
                    if (owner.current() && store.state.value.queue === edit.queue) {
                        boundSession = updated
                        reportSession(force = true)
                    }
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) {
                    if (owner.current() && store.state.value.queue === edit.queue)
                        store.setErrorMessage("已从本机移除，服务端存档未确认，请重新保存当前列表")
                }
            }
        }
    }

    internal fun currentSession(): SessionQueue? = boundSession?.takeIf {
        val now = store.state.value
        now.outputTargetId == "local" && now.queue === it.tracks && now.playMode == it.mode
    }

    private fun reportSession(force: Boolean = false) {
        val queue = currentSession() ?: return
        val network = activeNetworkRepository() ?: return
        val now = android.os.SystemClock.elapsedRealtime()
        if (network.isOffline || !force && (now - lastReport < 10_000 || reportJob?.isActive == true)) return
        lastReport = now
        val state = store.state.value
        val at = store.currentPositionMs()
        val api = PlaySessions(network.ListSession())
        reportJob = scope.launch {
            try { api.report(queue, state.currentIndex, at, !state.isPlaying) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { /* 本机存档仍在，下一次只报最新进度。 */ }
        }
    }

    private suspend fun prepareQueue(
        tracks: List<Track>, index: Int, ranks: List<Int> = emptyList(), shuffle: Boolean = false,
        accept: (PlaybackStore) -> Unit,
    ) {
        val prepared = PlaybackStore()
        try {
            withContext(Dispatchers.Default) {
                prepared.setQueue(tracks, index, false, ranks)
                if (shuffle) prepared.arrange(true)
            }
            accept(prepared)
        } finally { prepared.closeQueue() }
    }

    internal suspend fun randomLibrary() {
        playLibrary(null, "added", online = true)
        catalogJob?.join()
    }

    internal fun playLibrary(
        track: Track?, sort: String, online: Boolean, total: Int? = null, onPhone: Boolean = false,
    ) = playCatalog(track, sort, online, total, onPhone, null)

    internal suspend fun playLargeFolder(folder: FolderPlayback) {
        playCatalog(null, folder.sort, true, null, false, folder)
        val task = catalogJob ?: return
        try { task.join() } catch (e: CancellationException) { task.cancel(); throw e }
    }

    private fun playCatalog(
        track: Track?, sort: String, online: Boolean, total: Int?, onPhone: Boolean, folder: FolderPlayback?,
    ) {
        val network = activeNetworkRepository() ?: return
        if (track != null && (track.libraryNumber() == null || !track.canStart())) {
            store.setErrorMessage("这首歌无法播放，请重新选择")
            return
        }
        val owner = network.ListSession()
        val before = store.state.value
        val mode = when {
            folder != null -> if (folder.restart) PlayMode.Sequential else before.playMode
            track == null -> PlayMode.Shuffle
            onPhone && before.outputTargetId != "local" -> PlayMode.Sequential
            else -> before.playMode
        }
        val request = playRequest
        val origin = store.playOrigin
        val output = audioOutputRevision
        fun current() = request == playRequest && store.playOrigin === origin && owner.current() &&
            activeNetworkRepository() === network && output == audioOutputRevision && store.state.value.playMode == before.playMode
        catalogJob?.cancel()
        catalogJob = scope.launch {
            try {
                val api = PlaySessions(owner)
                val useServer = online && !network.isOffline && (track == null || total != null)
                val target = if (!onPhone) activeRemoteTarget() else null
                check(onPhone || before.outputTargetId == "local" || target != null) { "找不到目标播放设备" }
                if (useServer && target?.kind == OutputKind.Tv) {
                    network.playTvSource(target, folder, sort, track, mode.wire)
                    if (current()) store.showSuccess("已送往 ${target.name}")
                    return@launch
                }
                val view = when {
                    !useServer -> null
                    folder == null -> api.library(sort, track, mode, total)
                    else -> try { api.folder(folder, mode) } catch (_: java.io.IOException) { null }
                }
                if (!current()) return@launch
                if (view != null && target != null && target.kind in listOf(OutputKind.XiaoAi, OutputKind.Cast)) {
                    val from = JSONObject().put("session", view.getString("id"))
                    var skipped = 0
                    val position = if (folder == null) 0L else view.getLong("position_ms")
                    val start = if (track == null && folder?.selected == null && position == 0L) -1 else 0
                    network.handoffToRemote(target, listOf(track ?: api.initialTrack(view)), start,
                        position, view.getString("mode"),
                        playlistId = folder?.let { view.optString("playlist_id").ifBlank { it.playbackId } },
                        sessionMs = if (folder == null) 0L else System.currentTimeMillis(),
                        listName = view.optString("list"), drift = false, from = from, onSkipped = { skipped = it }).getOrThrow()
                    if (current()) store.showSuccess("已送往 ${target.name}" + skippedNotice(skipped))
                    return@launch
                }
                val session = try { view?.let { api.read(it) } } catch (e: java.io.IOException) {
                    if (folder == null) throw e
                    null
                }
                if (!current()) return@launch
                val tracks = when {
                    session != null -> session.tracks
                    folder != null -> network.offlineFolderTracks(folder)
                    track == null && useServer -> network.fetchHereRandomList(before.qualityTier.key, libraryRandom = true).getOrThrow().second
                    track == null -> withContext(Dispatchers.IO) {
                        val ids = network.library.value.downloadedTrackIds
                        network.catalogSlice().filter { it.id in ids && it.canStart() }.shuffled()
                    }
                    useServer -> api.legacyLibrary(sort, checkNotNull(total))
                    else -> network.catalogSlice(byName = sort == "name")
                }
                check(tracks.isNotEmpty()) { if (network.isOffline) "没有可离线播放的歌曲" else "没有可播放的歌曲" }
                val selected = folder?.selected ?: track?.id
                val index = session?.index ?: if (selected == null) 0 else
                    withContext(Dispatchers.Default) { tracks.indexOfFirst { it.id == selected } }
                if (folder != null && selected != null) check(tracks.getOrNull(index)?.id == selected) { "曲目已移走，请刷新文件夹" }
                check(index in tracks.indices && (total == null || tracks.size == total)) { "曲库已更新，请刷新后再试" }
                if (!current()) return@launch
                val ranks = if (session?.mode == PlayMode.Shuffle) session.slots.asList() else emptyList()
                prepareQueue(tracks, index, ranks, shuffle = (track != null || folder != null) && session == null && mode == PlayMode.Shuffle) { ready ->
                    if (!current()) return@prepareQueue
                    if (onPhone && before.outputTargetId != "local") selectOutputForControl("local")
                    boundSession = session
                    val position = if (folder == null) 0L else session?.position ?: folder.saved?.positionMs ?: 0L
                    startQueue(tracks, if (target != null && selected == null && position == 0L) -1 else index, position, folder?.let { session?.playlist ?: it.playbackId }, session?.mode ?: mode, ready)
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (current()) store.setErrorMessage((e.message ?: "整份曲库读取失败") +
                    if (track != null && !onPhone) "。可重试或选择播放本页" else "")
            }
        }
        if (loadingLibrary) {
            val task = catalogJob
            store.showSuccess("正在读取完整播放列表", PlaybackNotice.Action("取消") { task?.cancel() })
        }
    }

    fun playTrack(track: Track, startFromMs: Long = 0L) {
        if (!track.canStart()) {
            store.setErrorMessage("这首歌暂时无法播放，请选择其他歌曲")
            return
        }
        catalogJob?.cancel()
        boundSession = null
        preferDownloads = false
        if (store.state.value.outputTargetId == "local") shelve(localNow(), next = listOf(track))
        playRequest++
        activePlaylistId = null
        driftJob?.cancel()
        if (store.state.value.outputTargetId == "local") listening.songChanged(replaced = true)
        occurrence = ++nextOccurrence
        store.setQueue(listOf(track), startIndex = 0, autoPlay = true)
        if (startFromMs > 0L) {
            store.commitScrub(startFromMs)
        }
        val targetId = store.state.value.outputTargetId
        if (targetId != "local" && !isSandboxMode()) {
            handoffToOutput(targetId)
            pushWidgetState(force = true)
            return
        }
        ensureServiceStarted()
        prepareAndPlay(track, startFromMs = startFromMs)
        pushWidgetState(force = true)
        requestServerDriftList(track.id)
    }

    /** 同 web/src/here.ts drift()：单曲在本机开播后，一次跟上 ListRules.FOLLOW 首服务端抽的随机歌，只跟这一次。 */
    private fun requestServerDriftList(anchorTrackId: String) {
        if (isSandboxMode()) return
        val netRepo = activeNetworkRepository() ?: return
        driftJob?.cancel()
        driftJob = scope.launch(Dispatchers.IO) {
            val qualityKey = store.state.value.qualityTier.key
            netRepo.fetchHereRandomList(qualityKey).onSuccess { (listName, songs) ->
                val cur = store.state.value
                if (isActive && cur.outputTargetId == "local" && cur.currentTrack?.id == anchorTrackId &&
                    (cur.queue.size == 1 || listening.active)) {
                    store.appendDriftTracks(songs, listName)
                }
            }
        }
    }

    internal fun playDownloads(tracks: List<Track>, index: Int) {
        if (index !in tracks.indices) return
        val owner = listening.partition
        val request = playRequest
        catalogJob?.cancel()
        catalogJob = scope.launch {
            val mode = store.state.value.playMode
            prepareQueue(tracks, index, shuffle = mode == PlayMode.Shuffle) { prepared ->
                if (owner != listening.partition || playRequest != request) return@prepareQueue
                if (store.state.value.outputTargetId != "local") selectOutputForControl("local")
                boundSession = null
                startQueue(tracks, index, 0, null, mode, prepared, offline = true)
            }
        }
    }

    fun playQueue(tracks: List<Track>, startIndex: Int = -1, startFromMs: Long = 0L, playlistId: String? = null, ordered: Boolean = false, shuffled: Boolean = false) {
        val mode = when {
            ordered -> PlayMode.Sequential
            shuffled -> PlayMode.Shuffle
            else -> null
        }
        startQueue(tracks, startIndex, startFromMs, playlistId, mode)
    }

    private fun startQueue(
        tracks: List<Track>, startIndex: Int, startFromMs: Long, playlistId: String?, mode: PlayMode?,
        prepared: PlaybackStore? = null, offline: Boolean = false,
    ) {
        if (tracks.isEmpty()) return
        val selected = startIndex.coerceIn(0, tracks.lastIndex)
        if (!tracks[selected].canStart()) {
            store.setErrorMessage("这首歌暂时无法播放，请选择其他歌曲")
            return
        }
        if (prepared == null && tracks.size > 1000) {
            val request = playRequest
            val origin = store.playOrigin
            val initial = store.state.value
            val partition = listening.partition
            val shuffle = mode == null && initial.playMode == PlayMode.Shuffle && initial.outputTargetId == "local"
            catalogJob?.cancel()
            catalogJob = scope.launch {
                prepareQueue(tracks, selected, shuffle = shuffle) { ready ->
                    if (request != playRequest || origin !== store.playOrigin || partition != listening.partition ||
                        store.state.value.playMode != initial.playMode) return@prepareQueue
                    boundSession = null
                    startQueue(tracks, startIndex, startFromMs, playlistId, mode ?: initial.playMode, ready, offline)
                }
            }
            return
        }
        preferDownloads = offline
        if (prepared == null) {
            catalogJob?.cancel()
            boundSession = null
        }
        if (store.state.value.outputTargetId == "local") shelve(localNow(), next = tracks)
        driftJob?.cancel()
        playRequest++
        activePlaylistId = playlistId?.takeIf { it.isNotBlank() }
        activePlaylistSessionMs = System.currentTimeMillis()
        lastProgressReportWallMs = 0L
        if (store.state.value.outputTargetId == "local") listening.songChanged(replaced = true)
        occurrence = ++nextOccurrence
        if (prepared == null) store.setQueue(tracks, selected, autoPlay = true)
        else store.adopt(prepared, autoPlay = true)
        // 列表设了“始终按顺序”：和音箱、网页一样换成顺序播放，放完就停，推到音箱和电视也带着这个模式
        if (mode != null) {
            store.setPlayMode(mode)
        } else if (store.state.value.playMode == PlayMode.Shuffle && (store.state.value.outputTargetId == "local" || isSandboxMode())) {
            store.arrange(true) // 随机模式下开一张列表：点的这首先放，其余真打乱
        }
        if (startFromMs > 0L) {
            store.commitScrub(startFromMs)
        }
        val targetId = store.state.value.outputTargetId
        if (targetId != "local" && !isSandboxMode()) {
            handoffToOutput(targetId, startIndex)
            pushWidgetState(force = true)
            return
        }
        ensureServiceStarted()
        prepareAndPlay(tracks[startIndex.coerceIn(0, tracks.lastIndex)], startFromMs = startFromMs)
        reportPlaylistProgressIfActive(finished = false, force = true)
        pushWidgetState(force = true)
    }

    /** 正在随机时照列表原来的先后从头放，放完接着循环；播放方式也跟着换过去（同网页的“按名次”“按顺序”）。 */
    fun playInOrder(tracks: List<Track>, playlistId: String? = null) {
        startQueue(tracks, 0, 0L, playlistId, PlayMode.Loop)
    }

    internal fun appendRelated(expected: PlaybackSnapshot, songs: List<Track>): Int {
        val count = store.appendRelated(expected, songs)
        if (count > 0) {
            driftJob?.cancel()
            boundSession = null
            listening.save()
        }
        return count
    }

    fun enqueue(track: Track, next: Boolean) {
        if (!track.canStart()) {
            store.setErrorMessage("这首歌暂时无法加入队列")
            return
        }
        if (store.state.value.outputTargetId == "local") {
            val state = store.state.value
            if (state.currentTrack == null) {
                if (listening.active) playTrack(track) else store.enqueue(track, next)
                return
            }
            if (state.currentTrack?.id == track.id) return
            val position = (state.currentIndex + 1..state.queue.lastIndex).firstOrNull { state.queue[it].id == track.id }
                ?: state.queue.indexOfFirst { it.id == track.id }
            if (position >= 0) {
                val target = when {
                    !next -> state.queue.lastIndex
                    position > state.currentIndex -> state.currentIndex + 1
                    else -> state.currentIndex
                }
                store.moveQueueItem(position, target)
                return
            }
            store.enqueue(track, next)
            return
        }
        val target = activeRemoteTarget()
        val network = activeNetworkRepository()
        if (target == null || network == null) {
            store.setErrorMessage("无法连接到播放设备")
            return
        }
        scope.launch {
            val result = network.queueRemote(target, track, next)
            if (store.state.value.outputTargetId == target.id)
                result.onSuccess { store.showSuccess(it) }
                    .onFailure { store.setErrorMessage(it.message ?: "队列操作失败") }
        }
    }

    fun selectQueueIndex(index: Int) = selectQueueIndex(index, autoAdvance = false)

    private fun selectQueueIndex(index: Int, autoAdvance: Boolean) {
        val snapshot = store.state.value
        if (index !in snapshot.queue.indices) return
        if (snapshot.outputTargetId == "local" && !snapshot.queue[index].canStart()) {
            store.setErrorMessage("这首歌暂时无法播放")
            return
        }
        playRequest++
        val kind = activeRemoteTarget()?.kind
        if (!isSandboxMode() && (kind == OutputKind.Tv || kind == OutputKind.Cast)) {
            editTvQueue("jump", index)
            return
        }
        listening.songChanged()
        occurrence = ++nextOccurrence
        store.selectTrackAt(index, autoAdvance = autoAdvance)
        val track = store.state.value.currentTrack ?: return
        val targetId = store.state.value.outputTargetId
        if (targetId != "local" && !isSandboxMode()) {
            handoffToOutput(targetId)
            pushWidgetState(force = true)
            return
        }
        ensureServiceStarted()
        prepareAndPlay(track, startFromMs = 0L)
        reportPlaylistProgressIfActive(finished = false, force = true)
        pushWidgetState(force = true)
    }

    fun nextTrack() {
        if (store.state.value.outputTargetId != "local" && !isSandboxMode()) {
            playRequest++
            // 下一首是哪首由音箱那边的队列定（随机、点歌都在那边），不在本机猜一首先显示，等它换过来
            beginRemoteSkip()
            dispatchRemoteControl("next")
            return
        }
        val next = store.computeNextIndex()
        val nextIdx = store.state.value.playableIndex(next)
        if (nextIdx < 0) {
            cancelPendingRecovery()
            playRequest++
            loadJob?.cancel()
            store.setBuffering(false)
            player?.pause()
            store.setOptimisticPlaying(false)
            reportSession(force = true)
            reportPlaylistProgressIfActive(finished = false, force = true)
            pushWidgetState(force = true)
            return
        }
        selectQueueIndex(nextIdx)
    }

    fun prevTrack() {
        if (store.state.value.outputTargetId != "local" && !isSandboxMode()) {
            if (store.currentPositionMs() > 4_000L) {
                seekTo(0L)
                return
            }
            playRequest++
            beginRemoteSkip()
            dispatchRemoteControl("previous")
            return
        }
        if (store.currentPositionMs() > 4_000L) {
            seekTo(0L)
            return
        }
        val prevIdx = store.computePrevIndex()
        selectQueueIndex(store.state.value.playableIndex(prevIdx, backwards = true))
    }

    /** 结尾留一点余量，免得一跳过去就算播完。 */
    private fun withinTrack(ms: Long, durationMs: Long) = ms.coerceIn(0L, durationMs.coerceAtLeast(100L) - 50L)

    fun seekTo(targetMs: Long) {
        fadeJob?.cancel()
        nextAudio?.withdraw()
        nextAudio?.interrupt()
        store.commitScrub(targetMs)
        if (store.state.value.outputTargetId != "local" && !isSandboxMode()) {
            dispatchRemoteControl("seek", positionMs = targetMs)
            return
        }
        val track = store.state.value.currentTrack ?: return
        // 新歌尚未装入播放器，不要用上一首的时长裁剪，也不要拖动上一首。
        if (loadJob?.isActive == true) {
            store.holdClock(store.currentPositionMs())
            return
        }
        val exo = player
        val exoDur = exo?.duration?.takeIf { it > 0L && it != C.TIME_UNSET }
        val durationMs = exoDur ?: track.durationMs
        val clampedMs = if (durationMs > 0L) withinTrack(targetMs, durationMs) else targetMs.coerceAtLeast(0L)
        interrupted?.takeIf { it.trackId == track.id }?.let { cut ->
            interrupted = cut.copy(positionMs = clampedMs)
        }
        if (exo == null) return
        val mappedMs = if (isUsingSandboxSynth) {
            val synthDur = exoDur ?: 12_000L
            (targetMs % synthDur).coerceIn(0L, (synthDur - 50L).coerceAtLeast(0L))
        } else {
            clampedMs
        }
        exo.seekTo(mappedMs)
        if (!exo.isPlaying && store.state.value.isPlaying) store.holdClock(clampedMs)
    }

    fun setVolume(volume: Float) {
        if (store.state.value.outputTargetId == "local") {
            store.setVolume(1f)
            applyEffectiveVolume()
            return
        }
        store.setVolume(volume)
        if (!isSandboxMode()) {
            dispatchRemoteControl("volume", volume = (volume.coerceIn(0f, 1f) * 100f).toInt())
        }
    }

    /**
     * 无缝切换输出（1:1 对齐 `web/src/components/SwitchOutput.tsx` + `web/src/handoff.ts`）：
     * - 推往音箱/电视时先发接力请求并等待服务端确认目标已响起来，成功后再暂停本机并切目标；
     * - 失败时本机保持继续播放，不打断听歌，并把明确错误原因返回给界面；
     * - 从小爱音箱切回本机或切往另一台设备时，先读音箱实时快照，接上后再暂停源音箱。
     */
    suspend fun switchOutputTo(
        targetId: String,
        onStage: (String) -> Unit = {},
        startIndex: Int? = null,
    ): Result<String> {
        nextAudio?.withdraw()
        val epoch = handoffEpoch
        val revision = ++handoffRevision
        val request = playRequest
        val output = audioOutputRevision
        fun stale() = epoch != handoffEpoch || !homeAllowed()
        fun expired() = Result.failure<String>(IllegalStateException("播放权限已变化"))
        if (stale()) return expired()
        val s = store.state.value
        val prevTargetId = s.outputTargetId
        val targets = repository.outputTargets.value
        val target = targets.firstOrNull { it.id == targetId }
            ?: if (targetId == "local") OutputTarget("local", "本机", "", OutputKind.Local, true, volume = 1f) else null
            ?: return Result.failure(IllegalStateException("找不到目标输出设备"))
        val netRepo = activeNetworkRepository()

        // 沙盒模式或未联网：本地切换显示目标
        if (netRepo == null) {
            store.setOutputTarget(targetId)
            store.setErrorMessage(null)
            if (targetId == "local") {
                if (s.isPlaying) {
                    s.currentTrack?.let { prepareAndPlay(it, store.currentPositionMs()) }
                }
            } else {
                loadJob?.cancel()
                player?.let {
                    it.playWhenReady = false
                    it.pause()
                }
            }
            return Result.success(target.name)
        }

        val session = netRepo.ListSession()
        val account = listening.partition
        // 新输出上的暂停不取消原设备的确认。重新选设备、开始另一次交接或切服后不再提示。
        fun sameHandoff() = revision == handoffRevision && !stale() && store.state.value.outputTargetId == targetId &&
            activeNetworkRepository() === netRepo && session.current() && account == listening.partition
        val prevTarget = targets.firstOrNull { it.id == prevTargetId }
        val moving = prevTargetId != targetId && prevTargetId != "local"
        if (moving && prevTarget == null) return Result.failure(IllegalStateException("原设备已不在线"))
        onStage("正在读取进度…")
        val asked = android.os.SystemClock.elapsedRealtime()
        val sourceSnap = if (moving && prevTarget?.kind == OutputKind.XiaoAi)
            netRepo.takeSpeakerSnapshot(prevTargetId, s.qualityTier.key).getOrElse { return Result.failure(it) }
            else null
        val sourceTv = if (moving && sourceSnap == null)
            netRepo.takeTvSnapshot(prevTargetId).getOrElse { return Result.failure(it) }
            else null
        if (stale() || !session.current()) return expired()
        fun pending() = revision == handoffRevision && session.current() && !stale() && request == playRequest &&
            store.state.value.outputTargetId == prevTargetId && account == listening.partition && activeNetworkRepository() === netRepo
        if (!pending()) return Result.failure(IllegalStateException("播放已变化，已取消接力"))
        var from = relayFrom(prevTargetId, sourceSnap, sourceTv)
        val sourceMode = sourceSnap?.mode ?: sourceTv?.mode ?: s.playMode.wire
        var sourcePosition = sourceSnap?.positionMs ?: sourceTv?.position ?: store.currentPositionMs()
        val sessions = PlaySessions(session)
        val incoming = if (targetId == "local" && from != null) {
            onStage("正在读取整份播放列表…")
            try {
                val source = JSONObject(from.toString()).put("type", "output")
                val view = sessions.create(source, PlayMode.entries.first { it.wire == sourceMode }, sourcePosition)
                val queue = sessions.read(view)
                val selected = sourceSnap?.tracks?.singleOrNull() ?: sourceTv?.tracks?.singleOrNull()
                check(queue.tracks[queue.index].id == selected?.id && queue.tracks.size > ListRules.MAX_QUEUE &&
                    (sourceTv == null || queue.tracks.size == sourceTv.total)) { "原设备的列表已变化" }
                if (!pending()) return Result.failure(IllegalStateException("已取消接力"))
                val same = if (sourceSnap != null) {
                    val expected = netRepo.fetchSpeakerControlState(prevTargetId).getOrThrow().queueCount
                    check(expected == queue.tracks.size) { "音箱的队列数量不一致，可能包含重复曲目" }
                    val fresh = netRepo.takeSpeakerSnapshot(prevTargetId).getOrThrow()
                    sourcePosition = fresh.positionMs
                    fresh.runId == sourceSnap.runId
                } else {
                    val fresh = netRepo.takeTvSnapshot(prevTargetId).getOrThrow()
                    sourcePosition = fresh.position
                    sourceTv != null && fresh.revision == sourceTv.revision && fresh.entry == sourceTv.entry
                }
                check(same) { "原设备已经换歌" }
                queue
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { return Result.failure(IllegalStateException("未能接收完整列表，原设备继续播放。"+ e.message)) }
        } else null
        val sourceTracks = incoming?.tracks ?: sourceSnap?.tracks ?: sourceTv?.tracks ?: s.queue
        val sourceIndex = incoming?.index ?: sourceSnap?.index ?: sourceTv?.index ?: s.currentIndex
        if (!moving && targetId != "local" && target.kind != OutputKind.Tv && sourceTracks.size > ListRules.MAX_QUEUE) {
            val bound = boundSession?.takeIf { it.tracks === sourceTracks && it.mode.wire == sourceMode }
            val id = try {
                if (bound == null) sessions.save(sourceTracks, sourceIndex, s.playMode, sourcePosition)
                else try {
                    sessions.report(bound, sourceIndex, sourcePosition, !s.isPlaying)
                    bound.id
                } catch (e: com.trackferry.nativeapp.network.AdminApiException) {
                    if (e.statusCode != 404 && e.statusCode != 410) throw e
                    sessions.save(sourceTracks, sourceIndex, s.playMode, sourcePosition)
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { return Result.failure(IllegalStateException("完整列表未能交给设备，原队列已保留。"+ e.message)) }
            if (store.state.value.queue !== s.queue || store.state.value.playMode != s.playMode) {
                return Result.failure(IllegalStateException("队列已改变，请重新接力"))
            }
            from = JSONObject().put("session", id)
        }
        if (!pending()) return Result.failure(IllegalStateException("已取消接力"))
        val sourcePlaylist = if (moving) sourceSnap?.playlistId ?: sourceTv?.playlistId else activePlaylistId
        if (sourceIndex !in sourceTracks.indices || store.state.value.outputTargetId != prevTargetId)
            return Result.failure(IllegalStateException("当前没有可接续的歌曲"))
        suspend fun pauseSource(): Boolean {
            if (!sameHandoff()) return false
            val paused = when {
                sourceSnap != null -> sourceSnap.runId > 0 && netRepo.pauseSpeakerHandoff(prevTargetId, sourceSnap.runId).isSuccess
                sourceTv != null -> netRepo.tvQueueCommand(sourceTv, "pause", sourceTv.index).isSuccess
                else -> true
            }
            // 远端之间切换可能还留着交接前的错误。只让交接后新出的错误优先。
            val notice = store.state.value.notice
            if (!paused && sameHandoff() && (notice === s.notice || notice?.failed != true)) {
                store.setErrorMessage(if (targetId == "local") "本机已接上，原设备未确认暂停" else "已接力，原设备未确认暂停")
            }
            return paused
        }
        if (targetId == "local") {
            if (!moving) return Result.success(target.name)
            fun cancelled() = Result.failure<String>(IllegalStateException("已取消接回本机"))
            fun superseded() = request != playRequest || output != audioOutputRevision ||
                store.state.value.outputTargetId != prevTargetId
            onStage("正在切回本机…")
            if (!sourceTracks[sourceIndex].canStart()) return Result.failure(IllegalStateException("当前曲目已失效，原设备继续播放"))
            val track = netRepo.ensurePlayableTrack(sourceTracks[sourceIndex], s.qualityTier.key)
            if (stale()) return expired()
            if (superseded()) return cancelled()
            val position = sourcePosition + when {
                incoming != null -> 0L
                sourceSnap != null -> (android.os.SystemClock.elapsedRealtime() - asked) / 2
                else -> 0L
            }
            val ready = PlaybackStore()
            try {
                withContext(Dispatchers.Default) {
                    val tracks = if (incoming != null) sourceTracks else sourceTracks.toMutableList().apply { this[sourceIndex] = track }
                    ready.setQueue(tracks, sourceIndex, false)
                }
                if (!pending() || superseded()) return cancelled()
                // 等播放器确认起播再发布本机队列。期间监听、定时和退后台保存仍只看到远端。
                ensureServiceStarted()
                prepareAndPlay(track, position, takingOverFrom = prevTargetId)
                val loading = loadJob
                var started = false
                try {
                    started = kotlinx.coroutines.withTimeoutOrNull(20_000L) {
                        loading?.join()
                        while (pending() && !superseded() && loadJob === loading) {
                            val local = player ?: break
                            if (local.currentMediaItem?.mediaId != track.id || local.playerError != null || !local.playWhenReady) break
                            if (local.isPlaying) return@withTimeoutOrNull true
                            delay(40L)
                        }
                        false
                    } == true
                } finally {
                    if (!started && loadJob === loading) {
                        loading?.cancel()
                        player?.stop()
                        player?.clearMediaItems()
                        releasePreload()
                        activeTrackId = null
                    }
                }
                if (stale()) return expired()
                if (superseded()) return cancelled()
                if (!started) return Result.failure(IllegalStateException("本机未能起播，保留原设备播放"))
                savedSession = null
                val old = store.dropLocalSession()?.takeIf { it.state.currentTrack != null }
                val replaced = shelve(old, next = sourceTracks)
                restorePlaylist(sourcePlaylist)
                activeTrackId = track.id
                boundSession = incoming
                preferDownloads = false
                store.adopt(ready, autoPlay = true)
                PlayMode.entries.find { it.wire == (sourceSnap?.mode ?: sourceTv?.mode) }?.let(store::setPlayMode)
                store.reconcileClock(currentScaledPositionMs(), isPlaying = true)
                store.setVolume(1f)
                endRemoteSwitch()
                store.setBuffering(false)
                store.setOutputTarget("local")
                listening.songChanged(replaced = true)
                occurrence = ++nextOccurrence
                installedOccurrence = occurrence
                confirmedHere()
                val paused = pauseSource()
                if (stale()) return expired()
                if (request != playRequest || !sameHandoff()) return Result.success(target.name)
                if (paused && old != null && replaced != null && kotlinx.coroutines.withContext(Dispatchers.Default) {
                        ListeningArchive.worthKeeping(old.state, old.playlist, sourceTracks)
                    } && sameHandoff() && request == playRequest && store.state.value.notice?.failed != true) {
                    store.showSuccess("已接过来，原来的列表已保留", PlaybackNotice.Action("放回") { putBack(replaced) })
                }
                pushWidgetState(force = true)
                return Result.success(target.name)
            } finally { ready.closeQueue() }
        }

        // 场景 2：推往远程音箱或电视
        if (request != playRequest) return Result.failure(IllegalStateException("播放状态已变化，已取消接力"))
        onStage("正在等它接上…")
        // 即使调用方已取消，也等回执，只撤回本次确认的播放。
        val caller = kotlinx.coroutines.currentCoroutineContext()[Job]
        return scope.async {
            if (remoteSkipRequest != null) endRemoteSwitch()
            store.setBuffering(true)
            try {
                var undo: (suspend () -> Boolean)? = null
                var skipped = 0
                val res = netRepo.handoffToRemote(
                    onSkipped = { skipped = it },
                    target = target, queue = sourceTracks, index = startIndex ?: sourceIndex, positionMs = if (startIndex == -1) 0 else sourcePosition,
                    mode = sourceMode, playlistId = sourcePlaylist,
                    listName = sourceSnap?.listName ?: sourceTv?.list,
                    drift = sourceSnap?.drift ?: sourceTv?.drift ?: (sourceTracks.size == 1 && sourcePlaylist == null),
                    sessionMs = if (sourcePlaylist == null) 0L else System.currentTimeMillis(),
                    explicitItems = sourceSnap?.items?.takeIf { it.isNotEmpty() }, from = from,
                    onUndo = { undo = it },
                )
                res.exceptionOrNull()?.let { return@async Result.failure<String>(it) }
                val edited = prevTargetId == "local" &&
                    (s.queue !== store.state.value.queue || s.playMode != store.state.value.playMode)
                if (!pending() || edited || caller?.isActive == false) {
                    val message = when (undo?.invoke()) {
                        true -> "已取消接力"
                        false -> "接力已取消，${target.name}未确认撤回"
                        null -> "接力已取消，服务端未返回播放编号，请检查${target.name}的播放状态"
                    }
                    return@async Result.failure<String>(IllegalStateException(message))
                }
                if (targetId == prevTargetId) confirmedSearch(sourceTracks[sourceIndex])
                if (prevTargetId == "local") {
                    cancelPendingRecovery()
                    saveBeforeRemote()
                }
                // 先切输出，防止本机暂停回调覆盖远端播放状态。
                store.setOutputTarget(targetId)
                store.reconcileClock(actualPositionMs = sourcePosition, isPlaying = true)
                if (prevTargetId == "local") {
                    loadJob?.cancel()
                    player?.pause()
                }
                if (moving) store.setBuffering(false)
                val paused = pauseSource()
                if (!paused && target.kind == OutputKind.Tv && sameHandoff() && request == playRequest) {
                    val withdrawn = undo?.invoke() == true
                    if (withdrawn && sameHandoff() && request == playRequest) selectOutputForControl(prevTargetId)
                    return@async Result.failure<String>(IllegalStateException(
                        if (withdrawn) "原设备未确认暂停，已撤回电视播放" else "请检查原设备和电视的播放状态"))
                }
                if (stale()) return@async expired()
                if (paused && sameHandoff() && request == playRequest && store.state.value.notice === s.notice) {
                    store.setErrorMessage(null)
                }
                pushWidgetState(force = true)
                if (prevTargetId == targetId && skipped > 0) store.showSuccess("已送往 ${target.name}" + skippedNotice(skipped))
                Result.success(target.name + skippedNotice(skipped))
            } finally {
                if (request == playRequest && revision == handoffRevision) store.setBuffering(false)
            }
        }.await()
    }

    fun handoffToOutput(targetId: String, startIndex: Int? = null) {
        if (!homeAllowed()) return
        val epoch = handoffEpoch
        val request = playRequest
        // 推过去的这首真响起来之前，实时流里还是原来那首：不往界面上放
        remoteSkipRequest = null
        remoteExpectTitle = store.state.value.currentTrack?.title
        remoteLeavingTitle = null
        remoteSwitchUntilMs = System.currentTimeMillis() + REMOTE_PUSH_WAIT_MS
        store.setBuffering(true)
        scope.launch {
            switchOutputTo(targetId, startIndex = startIndex).onSuccess {
                if (epoch != handoffEpoch || request != playRequest || !homeAllowed()) return@onSuccess
                // 服务端已确认响了：再给几秒让实时流赶上，歌名写法不同也不一直挡着
                if (remoteSwitchPending()) remoteSwitchUntilMs = System.currentTimeMillis() + 6_000L
            }.onFailure { err ->
                if (epoch != handoffEpoch || request != playRequest || !homeAllowed()) return@onFailure
                endRemoteSwitch()
                store.setBuffering(false)
                val targetName = repository.outputTargets.value.firstOrNull { it.id == targetId }?.name ?: "目标设备"
                store.setErrorMessage(err.message ?: "推送到 $targetName 失败")
            }
        }
    }

    // 常态音量交给系统，只有两首重叠时临时改变两路比例。
    private fun effectiveTargetVolume(): Float = 1f

    private fun applyEffectiveVolume() {
        player?.volume = effectiveTargetVolume()
    }

    private fun prepareAndPlay(
        track: Track, startFromMs: Long, autoPlay: Boolean = true, keepQualityKey: String? = null,
        takingOverFrom: String? = null, retryAfterPreloadError: Boolean = false,
        compatible: Boolean = takingOverFrom == null && installedOccurrence == occurrence &&
            activeTrackId == track.id && player?.currentMediaItem.usesCompatibility(),
    ) {
        fadeJob?.cancel()
        nextAudio?.withdraw()
        nextAudio?.interrupt()
        interrupted = null
        loadJob?.cancel()
        if (autoPlay && store.state.value.outputTargetId == "local") {
            // 点播/切歌瞬间立即进入取流等待态（1:1 对齐 Web here.ts:359），直至 ExoPlayer 真正出声再熄灭
            store.setBuffering(true)
            store.holdClock(startFromMs)
        }
        loadJob = scope.launch {
            val sim = repository.simulation.value
            if (sim.slowNetworkMs > 0L) {
                store.setBuffering(true)
                delay(sim.slowNetworkMs)
            }
            val exo = ensurePlayer()
            val requested = keepQualityKey ?: store.state.value.qualityTier.key
            val network = activeNetworkRepository()
            // Only the original is off limits for this occurrence. A user-selected rate
            // uses the usual stream, codec preference and cache key.
            val audio = if (compatible && requested == QualityTier.Original.key) LibraryAudio.Compatible
                else network?.libraryAudio(track, requested, preferences.loadWebCodec())
            val cacheQuality = audio?.cacheQuality ?: requested
            val cachedLocal = audioCacheManager?.playbackEntry(track.id, cacheQuality,
                offline = !compatible && (preferDownloads && takingOverFrom == null ||
                    (keepQualityKey == null || retryAfterPreloadError) && network?.isOffline == true)) {
                network?.offlineWma(track, listening.partition)
            }
            if (!compatible && preferDownloads && takingOverFrom == null && cachedLocal == null) {
                exo.pause()
                store.setBuffering(false)
                store.setOptimisticPlaying(false)
                store.setErrorMessage("本机文件不可用，请到「本机下载与缓存」重新下载")
                return@launch
            }
            val qualityKey = audio.playbackQuality(requested, cachedLocal)
            activeQualityKey = qualityKey
            val preloaded = nextAudio?.startPlayback(
                track.takeIf { !compatible && cachedLocal == null && !retryAfterPreloadError && takingOverFrom == null }, qualityKey)
            val localFile = cachedLocal?.let { java.io.File(it.filePath) } ?: preloaded
            val resolvedStreamUrl = when {
                localFile != null -> null
                compatible -> network?.libraryStream(track.id, qualityKey)
                else -> track.streamUrl?.takeIf { it.isNotBlank() } ?: network?.resolveStreamUrlForTrack(track, qualityKey)
            }
            val mediaUri: Uri
            val synthMode: Boolean
            when {
                localFile != null -> {
                    mediaUri = Uri.fromFile(localFile)
                    synthMode = false
                }
                !resolvedStreamUrl.isNullOrBlank() -> {
                    mediaUri = if (audio != null) Uri.parse(audio.url(resolvedStreamUrl).toString())
                        else resolveStreamUri(resolvedStreamUrl, qualityKey)
                    synthMode = false
                }
                isSandboxMode() -> {
                    val asset = audioGenerator.getOrCreateAudio(track.id, track.chordProfile)
                    mediaUri = Uri.fromFile(asset.file)
                    synthMode = true
                }
                else -> {
                    // 正式模式下无本地缓存且无流地址，绝不静默播放 12s 沙盒合成音
                    isUsingSandboxSynth = false
                    exo.pause()
                    store.setBuffering(false)
                    store.setOptimisticPlaying(false)
                    store.setErrorMessage("《${track.title}》暂无可用播放地址")
                    pushWidgetState(force = true)
                    return@launch
                }
            }
            if (unavailableSongs == 0) store.setErrorMessage(null)
            isUsingSandboxSynth = synthMode

            val mp3 = audio?.wmaMp3 == true || cachedLocal?.quality == LibraryAudio.WMA_MP3_CACHE
            val mediaItem = track.musicItem(mediaUri, cachedLocal?.quality ?: cacheQuality, mp3,
                AudioItem(compatible = compatible))

            if (takingOverFrom != null && store.state.value.outputTargetId != takingOverFrom) return@launch
            activeTrackId = if (takingOverFrom == null) track.id else null
            installedOccurrence = if (takingOverFrom == null) occurrence else -1L
            val seek = if (takingOverFrom == null) store.state.value.pendingSeekTargetMs else null
            val start = when {
                seek == null -> startFromMs
                track.durationMs > 0L -> withinTrack(seek, track.durationMs)
                else -> seek
            }
            localCopy.value = track.id.takeIf { mp3 }
            preloadedUri = mediaUri.takeIf { preloaded != null }
            networkStream = mediaUri.scheme == "http" || mediaUri.scheme == "https"
            exo.setMediaItem(mediaItem)
            audioCacheManager?.playingFile(exo, cachedLocal?.filePath)
            // 仅沙盒合成音用播放器循环。真实音频由自动衔接或列表曲终驱动。
            exo.repeatMode = if (synthMode) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
            exo.prepare()
            if (start > 0L) {
                exo.seekTo(if (synthMode) start % 12_000L else start)
            }
            val state = store.state.value
            if (autoPlay && (takingOverFrom != null || state.isPlaying && state.outputTargetId == "local")) {
                applyEffectiveVolume()
                exo.play()
                if (takingOverFrom == null && exo.isPlaying) confirmedHere()
                if (takingOverFrom == null && !exo.isPlaying) store.holdClock(start)
                // 网络流等待 ExoPlayer 真实进入 STATE_READY / onIsPlayingChanged(true) 再关闭取流光弧；本地合成音或已就绪缓存直接结束等待
                if (synthMode || (localFile != null && exo.playbackState == Player.STATE_READY)) {
                    store.setBuffering(false)
                }
            } else {
                exo.playWhenReady = false
                exo.pause()
                store.setBuffering(false)
            }
            dsp.attachToSession(exo.audioSessionId)
            pushWidgetState(force = true)
        }
    }

    private fun handleTrackEnded() {
        if (listening.checkDeadline()) return
        if (listening.takeEnd()) {
            nextAudio?.interrupt()
            pauseFromSession()
            seekTo(0L)
            store.reconcileClock(0L, isPlaying = false)
            listening.save()
            reportSession(force = true)
            pushWidgetState(force = true)
            return
        }
        val mode = store.state.value.playMode
        if (mode == PlayMode.RepeatOne) {
            playRequest++
            occurrence = ++nextOccurrence
            installedOccurrence = occurrence
            seekTo(0L)
            store.state.value.currentTrack?.let(::resumeLocal)
        } else {
            val next = store.computeNextIndex(autoAdvance = true)
            val nextIdx = store.state.value.playableIndex(next)
            if (nextIdx < 0) {
                reportPlaylistProgressIfActive(finished = true, force = true)
                player?.pause()
                seekTo(0L)
                store.reconcileClock(0L, isPlaying = false)
                // 状态先变、时钟后停，订阅方抢在中间存档会多记几毫秒；时钟停稳后再存一次 0。只写本机存档，不上报。
                listening.save()
                pushWidgetState(force = true)
            } else {
                selectQueueIndex(nextIdx, autoAdvance = true)
            }
        }
    }

    private fun ensureServiceStarted() {
        if (serviceStarted && controllerFuture != null) return
        serviceStarted = true
        runCatching {
            // 规范通过 MediaController + SessionToken 绑定 MediaLibraryService：
            // 无论前台点播还是锁屏/小组件/耳机后台恢复，Media3 都会自动拉起服务并展示通知栏与锁屏播控卡片，
            // 彻底规避 Android 8+ 后台 startService 限制与 ForegroundServiceDidNotStartInTimeException。
            val token = SessionToken(context, ComponentName(context, TrackFerryPlaybackService::class.java))
            controllerFuture = MediaController.Builder(context, token).buildAsync()
        }
        if (isForeground) {
            runCatching {
                context.startService(Intent(context, TrackFerryPlaybackService::class.java))
            }
        }
    }

    private var lastTickWallMs = System.currentTimeMillis()
    private var lastWidgetKey = ""

    /** 只为已经备好的本地文件开启第二路。交接前始终保留 Media3 原来的自动衔接。 */
    private fun stageFade(next: NextMedia, request: Long) {
        val audio = nextAudio ?: return
        val old = next.player
        val token = next.item.localConfiguration?.tag ?: return
        val duration = old.duration
        val window = minOf(fadeMillis.value.toLong(), duration / 2)
        if (window <= 0 || duration - old.currentPosition > window + 5000L ||
            fadeJob?.isActive == true || triedFade === token || next.track.id == activeTrackId) return
        triedFade = token
        fadeJob = scope.launch {
            val incoming = try { fadePlayer() } catch (_: Exception) { return@launch }
            var adopted = false
            try {
                // 只有准备好的下一首可以参与混音。准备失败仍走原来的曲终逻辑。
                val overlap = try {
                    incoming.volume = 0f
                    incoming.setMediaItem(next.item)
                    incoming.prepare()
                    while (true) {
                        if (audio.prepared !== next || player !== old || !old.isPlaying || next.entered ||
                            playRequest != request || installedOccurrence != occurrence || !store.state.value.isPlaying) return@launch
                        val remaining = duration - old.currentPosition
                        if (remaining < 150L || incoming.playerError != null ||
                            listening.sleepPlan.value?.matchesEnd("local", occurrence) == true ||
                            listening.until.value.let { it > 0L && it <= System.currentTimeMillis() + remaining }) return@launch
                        if (incoming.playbackState == Player.STATE_READY && incoming.duration > 0 &&
                            remaining <= minOf(window, incoming.duration / 2)) break
                        delay((remaining - window).coerceIn(20L, 200L))
                    }
                    incoming.play()
                    if (!incoming.isPlaying || !next.owns(incoming.currentMediaItem)) return@launch
                    duration - old.currentPosition
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { return@launch }
                if (!audio.takeForFade(next, occurrence)) return@launch

                // 新曲从此唯一拥有队列、时钟、媒体键和历史，旧曲只剩一段不再接收命令的尾音。
                adopted = true
                old.removeListener(playerListener)
                old.removeAnalyticsListener(AudioDiag.analytics)
                old.setAudioAttributes(old.audioAttributes, false)
                incoming.setAudioAttributes(incoming.audioAttributes, true)
                bindPlayer(incoming)
                sessionPlayerChanged?.invoke(incoming)
                adoptNext(audio, incoming, next)
                val version = playRequest
                while (player === incoming && playRequest == version && old.isPlaying && incoming.isPlaying &&
                    store.state.value.isPlaying && store.state.value.outputTargetId == "local") {
                    // 用两路播放头而非墙钟推进。暂停、拖动或切歌时立即收掉尾音。
                    val elapsed = maxOf(incoming.currentPosition, old.currentPosition - (duration - overlap))
                    val fraction = (elapsed.toFloat() / overlap).coerceIn(0f, 1f)
                    old.volume = 1f - fraction
                    incoming.volume = fraction
                    if (fraction >= 1f) break
                    delay(16L)
                }
            } finally {
                if (adopted) {
                    old.volume = 0f
                    if (player === incoming) applyEffectiveVolume()
                    old.release()
                    audioCacheManager?.playingFile(old, null)
                    audioCacheManager?.preloads?.releaseTail()
                } else incoming.release()
            }
        }
    }

    private fun startClockLoop() {
        clockJob?.cancel()
        clockJob = scope.launch {
            while (isActive) {
                val now = System.currentTimeMillis()
                listening.checkDeadline()
                if (store.state.value.isPlaying) listening.save(periodic = true)
                val dt = (now - lastTickWallMs).coerceIn(16L, 250L)
                lastTickWallMs = now

                val s = store.state.value
                val track = s.currentTrack

                if (s.isPlaying && track != null && s.outputTargetId == "local") {
                    val exo = player
                    // 读取旧媒体或在缓冲、焦点中断期间外推时间都会让歌词来回跳。
                    if (exo == null || !exo.isPlaying || exo.currentMediaItem?.mediaId != track.id || loadJob?.isActive == true) {
                        nextAudio?.interrupt()
                        delay(500L)
                        continue
                    }
                    confirmedHere()
                    val nextPos: Long
                    val actualDur: Long
                    if (!isUsingSandboxSynth) {
                        actualDur = exo.duration.takeIf { it > 0L && it != C.TIME_UNSET } ?: track.durationMs
                        nextPos = exo.currentPosition.coerceAtLeast(0L)
                        store.advanceClock(actualPositionMs = nextPos, actualDurationMs = actualDur)
                        reportOnlineProgress(track, nextPos)
                        val end = listening.sleepPlan.value?.matchesEnd("local", occurrence) == true
                        if (!preferDownloads && !end)
                            nextAudio?.tick(nextPos, actualDur - nextPos, exo.totalBufferedDuration, exo.isLoading)
                        else nextAudio?.interrupt()
                        if (end) nextAudio?.withdraw()
                        else if (installedOccurrence == occurrence) {
                            val request = playRequest
                            nextAudio?.stage(exo, occurrence, actualDur - nextPos, preferDownloads) {
                                player === exo && request == playRequest && installedOccurrence == occurrence &&
                                    listening.sleepPlan.value?.matchesEnd("local", occurrence) != true
                            }
                            nextAudio?.prepared?.let { next ->
                                if (normalizeVolume.value) loadGain(next.item, next.track)
                                if (fadeMillis.value > 0) stageFade(next, request)
                            }
                        }
                    } else {
                        actualDur = track.durationMs
                        nextPos = (store.currentPositionMs() + dt)
                        if (nextPos >= actualDur) {
                            handleTrackEnded()
                        } else {
                            store.advanceClock(actualPositionMs = nextPos, actualDurationMs = actualDur)
                        }
                    }
                    reportSession()
                    reportPlaylistProgressIfActive(finished = false, force = false)
                    if (now - lastWidgetPushMs >= 1_500L) {
                        lastWidgetPushMs = now
                        pushWidgetState(force = false)
                    }
                }
                delay(500L)
            }
        }
    }

    private fun pushWidgetState(force: Boolean) {
        val s = store.state.value
        val track = s.currentTrack
        val pos = store.currentPositionMs() + s.lyricOffsetMs
        scope.launch(Dispatchers.IO) {
            val lyrics = track?.let { repository.getLyrics(it.id) }.orEmpty()
            val lyricText = lyrics.lastOrNull { it.startMs <= pos }?.text
                ?: lyrics.firstOrNull()?.text
                ?: if (track?.isInstrumental == true) "纯音乐，请静心聆听" else ""
            val key = "${track?.id}|${s.isPlaying}|$lyricText"
            if (!force && key == lastWidgetKey) return@launch
            lastWidgetKey = key

            val widgetState = WidgetPlaybackState(
                title = track?.title ?: "未播放",
                artist = track?.artist ?: "TrackFerry",
                lyric = lyricText,
                isPlaying = s.isPlaying,
                qualityLabel = s.qualityTier.shortLabel.substringBefore(" · "),
            )
            TrackFerryWidgetUpdater.syncAndRefresh(context, widgetState, force = force)
        }
    }

    private fun currentScaledPositionMs(): Long {
        val cur = store.currentPositionMs()
        val exo = player ?: return cur
        return if (isUsingSandboxSynth) cur else exo.currentPosition.coerceAtLeast(0L)
    }

    /** 清掉这台设备的播放列表：在本机听就停下；正看着音箱或电视时只丢掉本机列表和存档队列，不动远端正放的歌。 */
    fun forgetLocalQueue() {
        listening.forgetKept()
        if (store.state.value.outputTargetId == "local" || isSandboxMode()) stopAndClear(keep = false)
        else {
            savedSession = null
            store.clearSavedLocalQueue()
            listening.forgetQueue()
            // 本机播放器里还留着切去音箱/电视前暂停的旧歌，一并清掉，切回本机不带上旧进度；
            // 只动本机播放器，不停远端、不清远端队列、不停远端同步，也不动远端在用的播放列表记号
            scope.launch {
                cancelPendingRecovery()
                playRequest++
                loadJob?.cancel()
                activeTrackId = null
                isUsingSandboxSynth = false
                player?.run {
                    stop()
                    clearMediaItems()
                }
                releasePreload()
                pushWidgetState(force = true)
            }
        }
    }

    /** 停掉本机播放并清空队列，原来的列表默认留着能放回；正在音箱或电视上放的不受影响。可在任意线程调用。 */
    fun stopAndClear(keep: Boolean = true) {
        preferDownloads = false
        catalogJob?.cancel()
        boundSession = null
        if (keep) localNow()?.let { shelve(it, room = 3) }
        listening.clearPhoneTimer()
        handoffEpoch++
        driftJob?.cancel()
        remoteSyncJob?.cancel()
        savedSession = null
        store.dropLocalSession()
        store.clearQueue()
        listening.save()
        scope.launch {
            cancelPendingRecovery()
            playRequest++
            loadJob?.cancel()
            activeTrackId = null
            activePlaylistId = null
            isUsingSandboxSynth = false
            player?.run {
                stop()
                clearMediaItems()
            }
            releasePreload()
            pushWidgetState(force = true)
        }
    }

    fun release() {
        fadeJob?.cancel()
        nextAudio?.withdraw()
        listening.clearPhoneTimer()
        catalogJob?.cancel()
        onlineReport?.cancel()
        reportJob?.cancel()
        handoffEpoch++
        loadJob?.cancel()
        clockJob?.cancel()
        controllerFuture?.let { MediaController.releaseFuture(it) }
        controllerFuture = null
        dsp.release()
        player?.removeListener(playerListener)
        player?.release()
        releasePreload()
        player = null
    }
}

internal fun shouldResumeAfterRoute(
    cut: PlaybackController.Interrupted,
    currentRequestId: Long,
    currentTrackId: String?,
    outputTargetId: String,
    isPlayingIntent: Boolean,
    nowMs: Long,
): Boolean =
    cut.requestId == currentRequestId &&
        currentTrackId == cut.trackId &&
        outputTargetId == "local" &&
        isPlayingIntent &&
        nowMs - cut.atMs in 0..RECOVERY_WINDOW_MS

private const val MAX_RECOVERIES = 3
private const val RECOVERY_WINDOW_MS = 60_000L
