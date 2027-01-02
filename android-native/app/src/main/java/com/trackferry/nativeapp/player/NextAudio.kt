package com.trackferry.nativeapp.player

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.LoadControl
import com.trackferry.nativeapp.data.AppPreferences
import com.trackferry.nativeapp.data.AudioCacheManager
import com.trackferry.nativeapp.data.NetworkRepository
import com.trackferry.nativeapp.data.PreloadKey
import com.trackferry.nativeapp.data.offlineWma
import com.trackferry.nativeapp.data.playbackQuality
import com.trackferry.nativeapp.data.PreloadNetwork
import com.trackferry.nativeapp.data.PreloadSettings
import com.trackferry.nativeapp.model.PlaybackSnapshot
import com.trackferry.nativeapp.model.QualityTier
import com.trackferry.nativeapp.model.Track
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 沿用播放器原有的分配器、起播和重缓冲规则。只在弱网档给当前网络流多留一些余量。 */
@androidx.annotation.OptIn(UnstableApi::class)
internal class AudioLoadControl(private val extend: () -> Boolean) : DefaultLoadControl() {
    private val budget = (Runtime.getRuntime().maxMemory() / 8).coerceAtMost(32L shl 20)

    override fun shouldContinueLoading(parameters: LoadControl.Parameters): Boolean =
        super.shouldContinueLoading(parameters) ||
            extend() && parameters.bufferedDurationUs < 90_000_000L &&
            getAllocator(parameters.playerId).totalBytesAllocated < budget
}

internal enum class PreloadAccess { Blocked, Unknown, Metered, Unmetered }

internal fun preloadAccess(context: Context): PreloadAccess = runCatching {
    val cm = context.getSystemService(ConnectivityManager::class.java) ?: return@runCatching PreloadAccess.Blocked
    if (cm.restrictBackgroundStatus != ConnectivityManager.RESTRICT_BACKGROUND_STATUS_DISABLED) return@runCatching PreloadAccess.Blocked
    val active = cm.activeNetwork ?: return@runCatching PreloadAccess.Blocked
    val caps = cm.getNetworkCapabilities(active) ?: return@runCatching PreloadAccess.Unknown
    if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) && !cm.isActiveNetworkMetered)
        PreloadAccess.Unmetered else PreloadAccess.Metered
}.getOrDefault(PreloadAccess.Blocked)

internal fun PreloadSettings.allows(
    access: PreloadAccess, quality: QualityTier, wifiOnlyLossless: Boolean, losslessResponse: Boolean = false,
): Boolean {
    if (network == PreloadNetwork.Off || access == PreloadAccess.Blocked) return false
    if (access == PreloadAccess.Unmetered) return true
    return network == PreloadNetwork.All && !(wifiOnlyLossless && (quality == QualityTier.Original || losslessResponse))
}

private fun PlaybackSnapshot.mayPreload() = outputTargetId == "local" && isPlaying && !isBuffering &&
    !isScrubbing && pendingSeekTargetMs == null && nextForPreload() != null

/** 播放器主线程决定时机，复用它的时钟，不创建第二个播放器或排队播放请求。 */
@androidx.annotation.OptIn(UnstableApi::class)
internal class NextAudio(
    private val scope: CoroutineScope,
    private val store: PlaybackStore,
    private val cache: AudioCacheManager,
    private val preferences: AppPreferences,
    private val repository: () -> NetworkRepository?,
    private val owner: () -> String,
    private val until: StateFlow<Long>,
    private val access: () -> PreloadAccess,
) {
    private val _settings = MutableStateFlow(preferences.loadPreloadSettings())
    val settings = _settings.asStateFlow()
    val usage = cache.preloads.usage
    private var stableSince: Long? = null
    private var transfer: Job? = null
    private val attempted = AtomicReference<PreloadKey?>()
    private var cleared = false
    private var ahead: NextMedia? = null
    val prepared get() = ahead
    private var lookup: Job? = null
    private var checked: PreloadKey? = null
    private var checkedReady = false

    init {
        scope.launch {
            var previous = store.state.value
            store.state.collect { state ->
                val changed = previous.queue !== state.queue || previous.currentIndex != state.currentIndex ||
                    previous.playMode != state.playMode || previous.qualityTier != state.qualityTier ||
                    previous.qualityApplyNonce != state.qualityApplyNonce || previous.outputTargetId != state.outputTargetId
                if (changed || !state.mayPreload()) interrupt()
                // 暂停只撤掉还没进入的下一项。已经跨过接缝就由 AUTO 认领，保留暂停意图。
                if (changed || state.isScrubbing || state.pendingSeekTargetMs != null ||
                    !state.isPlaying && ahead?.entered != true) withdraw()
                previous = state
            }
        }
        scope.launch { until.collect { interrupt(); withdraw() } }
        scope.launch {
            usage.collect {
                if (it.waitingBytes == 0L && ahead?.temporary == true && ahead?.file?.exists() == false) withdraw()
            }
        }
    }

    fun update(value: PreloadSettings) {
        if (value == settings.value) return
        withdraw()
        interrupt()
        cleared = false
        attempted.set(null)
        _settings.value = value
        preferences.savePreloadSettings(value)
        cache.preloads.trim(value.limitBytes)
    }

    fun clear() {
        withdraw()
        interrupt()
        cleared = true // 清完不要在下一次时钟回调里又把同一首取回来
        cache.preloads.clear()
    }

    fun interrupt() {
        stableSince = null
        transfer?.cancel()
        transfer = null
    }

    fun startPlayback(track: Track?, quality: String): File? {
        withdraw()
        interrupt()
        attempted.set(null)
        cleared = false
        val key = if (track != null && usage.value.usedBytes > 0L)
            repository()?.preloadKey(track, quality, owner(), preferences.loadWebCodec()) else null
        return cache.preloads.startPlayback(key)
    }

    /** 只动待播项。暂停、拖动和清理都不能让正在播放的文件失去所有权。 */
    fun withdraw() {
        checked = null
        lookup?.cancel()
        lookup = null
        val old = ahead
        ahead = null
        old?.withdraw()
    }

    // Media3 有时在当前曲还没放完时就报告下一项的读错。只处理明确指向待播窗口的错误。
    fun rejectFailedItem(error: ExoPlaybackException): Boolean {
        val next = ahead ?: return false
        val exo = next.player
        val timeline = exo.currentTimeline
        val uid = error.mediaPeriodId?.periodUid ?: return false
        val period = timeline.getIndexOfPeriod(uid)
        if (period < 0 || timeline.getPeriod(period, Timeline.Period()).windowIndex != 1 ||
            exo.currentMediaItemIndex != 0 || exo.mediaItemCount != 2 || !next.owns(exo.getMediaItemAt(1))) return false
        withdraw()
        interrupt()
        if (next.temporary) cache.preloads.clear()
        cleared = true
        return true
    }

    fun take(player: ExoPlayer, item: MediaItem?, occurrence: Long): NextMedia? {
        val next = ahead ?: return null
        if (next.player !== player || !next.owns(item) || !next.entered) return null
        ahead = null
        return next.takeIf { valid(it, occurrence) }
    }

    fun takeForFade(next: NextMedia, occurrence: Long): Boolean {
        if (ahead !== next || next.entered || !valid(next, occurrence) || !next.file.isFile) return false
        next.withdraw()
        ahead = null
        cache.preloads.retainTail()
        return true
    }

    private fun valid(next: NextMedia, occurrence: Long): Boolean {
        val state = store.state.value
        if (next.occurrence != occurrence || !next.matches(state) || next.index != state.nextKnownIndex() ||
            repository()?.preloadKey(next.track, state.qualityTier.key, owner(), preferences.loadWebCodec()) != next.key)
            return false
        return true
    }

    /** 完整下载与预取文件共用同一个待播位置，查索引不占播放器主线程，绝不为衔接额外取流。 */
    fun stage(player: ExoPlayer, occurrence: Long, remainingMs: Long, downloads: Boolean, current: () -> Boolean) {
        val state = store.state.value
        val policy = settings.value
        val deadline = until.value
        val repo = repository()
        if (state.isBuffering || remainingMs <= 0L) return
        if (cleared || policy.network == PreloadNetwork.Off || repo == null || !state.isPlaying ||
            state.outputTargetId != "local" || state.isScrubbing || state.pendingSeekTargetMs != null ||
            remainingMs > (if (policy.weakNetwork) 90_000L else 60_000L) ||
            deadline > 0 && deadline - System.currentTimeMillis() <= remainingMs) return withdraw()
        val index = state.nextKnownIndex()
        val track = state.queue.getOrNull(index) ?: return withdraw()
        val quality = state.qualityTier.key
        val key = repo.preloadKey(track, quality, owner(), preferences.loadWebCodec()) ?: return withdraw()
        ahead?.let {
            if (it.occurrence == occurrence && it.key == key && it.matches(state)) return
            withdraw()
        }
        if (player.mediaItemCount != 1 || player.currentMediaItemIndex != 0 ||
            !player.isPlaying || player.playbackState != Player.STATE_READY) return
        val ready = !usage.value.loading && usage.value.waitingBytes > 0
        if (checked == key && checkedReady == ready) return
        withdraw()
        checked = key
        checkedReady = ready
        lookup = scope.launch {
            val candidate = try {
                withContext(Dispatchers.IO) {
                    val entry = cache.findPlaybackEntry(track.id, key.audio.cacheQuality, downloads || repo.isOffline) {
                        repo.offlineWma(track, key.owner)
                    }
                    val file = if (entry != null) File(entry.filePath) else if (!downloads) cache.preloads.prepared(key) else null
                    val actual = key.audio.playbackQuality(quality, entry)
                    file?.let { NextMedia(player, occurrence, state, index, key, entry, actual, it) }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null // 离线索引可能已被切换账号的操作关闭，留给正常切歌处理。
            } ?: return@launch
            if (!isActive || !current() || !candidate.matches(store.state.value) || !candidate.file.isFile ||
                player.mediaItemCount != 1 || !player.isPlaying || player.playbackState != Player.STATE_READY ||
                repo !== repository() || key != repo.preloadKey(track, quality, owner(), preferences.loadWebCodec())) return@launch
            ahead = candidate
            player.addMediaItem(candidate.item)
        }
    }

    fun tick(positionMs: Long, remainingMs: Long, bufferedMs: Long, loading: Boolean = false) {
        val state = store.state.value
        val policy = settings.value
        val weak = policy.weakNetwork
        val deadline = until.value
        val repo = repository()
        val running = transfer?.isActive == true
        val margin = if (weak) 45_000L else 25_000L
        val required = if (running) margin / 2 else margin
        if (cleared || repo == null || repo.isOffline || !state.mayPreload() || policy.network == PreloadNetwork.Off ||
            remainingMs <= 0L || deadline > 0 && deadline - System.currentTimeMillis() <= remainingMs ||
            bufferedMs < required && bufferedMs < remainingMs - 250L) return interrupt()

        val start = stableSince ?: positionMs.also { stableSince = it }
        if (positionMs - start < 4_000L || remainingMs > (if (weak) 90_000L else 60_000L)) {
            if (running) interrupt()
            return
        }
        if (!running && (loading || remainingMs < 4_000L)) return
        val next = state.nextForPreload() ?: return
        val key = repo.preloadKey(next, state.qualityTier.key, owner(), preferences.loadWebCodec()) ?: return interrupt()
        val previous = attempted.get()
        if (previous == key && !running) return
        val tier = if (key.audio.wmaMp3) QualityTier.High320 else state.qualityTier
        if (!policy.allows(access(), tier, repo.unmeteredLosslessOnly)) return interrupt()
        if (previous == key || cache.downloadProgress.value.isNotEmpty()) return
        transfer?.cancel()
        attempted.set(key)
        transfer = scope.launch(Dispatchers.IO) {
            try {
                val request = repo.preloadRequest(key) ?: return@launch
                cache.preload(key, request, policy.limitBytes, onDownloadBusy = {
                    // 下载可能恰好在时钟检查后开始。只撤销本次尚未发请求的占位。
                    attempted.compareAndSet(key, null)
                }) { lossless ->
                    val now = store.state.value
                    isActive && now.mayPreload() && now.queue === state.queue && now.currentIndex == state.currentIndex &&
                        now.playMode == state.playMode && now.qualityTier == state.qualityTier && until.value == deadline &&
                        policy == settings.value && policy.allows(access(), tier, repo.unmeteredLosslessOnly, lossless) &&
                        repo === repository() && !repo.isOffline &&
                        repo.preloadKey(next, now.qualityTier.key, owner(), preferences.loadWebCodec()) == key
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // 仅这次机会失效。正常切歌仍由原来的路径取流、报错和恢复。
            }
        }
    }

}
