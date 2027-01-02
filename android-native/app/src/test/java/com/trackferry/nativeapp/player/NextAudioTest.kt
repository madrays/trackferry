package com.trackferry.nativeapp.player

import android.app.Application
import android.content.ComponentName
import android.net.ConnectivityManager
import android.net.NetworkInfo
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.SinglePeriodTimeline
import androidx.test.core.app.ApplicationProvider
import com.trackferry.nativeapp.data.AppPreferences
import com.trackferry.nativeapp.data.AudioCacheEntry
import com.trackferry.nativeapp.data.AudioCacheManager
import com.trackferry.nativeapp.data.CacheIndexStore
import com.trackferry.nativeapp.data.InMemoryCacheIndexStore
import com.trackferry.nativeapp.data.NetworkRepository
import com.trackferry.nativeapp.data.playbackQuality
import com.trackferry.nativeapp.data.PreloadNetwork
import com.trackferry.nativeapp.data.PreloadSettings
import com.trackferry.nativeapp.data.PreloadUsage
import com.trackferry.nativeapp.data.SandboxAudioGenerator
import com.trackferry.nativeapp.model.ClientMeInfo
import com.trackferry.nativeapp.model.PlayMode
import com.trackferry.nativeapp.model.QualityTier
import com.trackferry.nativeapp.model.RouteKind
import com.trackferry.nativeapp.model.RouteStatus
import com.trackferry.nativeapp.model.ServerConfig
import com.trackferry.nativeapp.model.Track
import com.trackferry.nativeapp.network.ClientApiService
import com.trackferry.nativeapp.network.RouteSelector
import com.trackferry.nativeapp.network.ServerGate
import java.io.File
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetworkInfo

@androidx.annotation.OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class NextAudioTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val base = "http://127.0.0.1:1/music"
    private val config = ServerConfig(lanUrl = base, serverId = "demo", deviceToken = "demo")
    @Volatile private var route = RouteStatus(RouteKind.Lan, base, serverId = "demo")
    private val requests = CopyOnWriteArrayList<Request>()
    private var reply: () -> Unit = {}
    private var dtsFallback = false
    private var responseType = "audio/mpeg"
    private var responseBytes = "abcdef".toByteArray()
    private val http = OkHttpClient.Builder()
        .addInterceptor(ServerGate({ config }, { route.activeUrl }, { _, _ -> error("unexpected rejection") }))
        .addInterceptor { chain ->
            requests.add(chain.request())
            reply()
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .header("Content-Type", responseType)
                .apply { if (dtsFallback) header("X-TrackFerry-DTS-Fallback", "1") }
                .body(responseBytes.toResponseBody(responseType.toMediaType())).build()
        }.build()
    private val api = ClientApiService(http)
    private val indexStore = InMemoryCacheIndexStore()
    private var cacheClock = 0L
    private val cache = AudioCacheManager(context.cacheDir, indexStore, http, clockMs = { cacheClock.takeIf { it > 0L } ?: System.currentTimeMillis() })
    private val repo = NetworkRepository(context, api, RouteSelector(api), { config }, { route },
        scope = CoroutineScope(Job().apply { cancel() }), audioCacheManagerProvider = { cache })
    private val queue = listOf("11", "12", "13").map { FakeMvHost.track(it).copy(streamUrl = api.streamUrl(base, it, "original")) }
    private val store = PlaybackStore().apply { setQualityTier(QualityTier.High320) }

    @Before fun useExternalPlayer() {
        // 测试直接挂接播放器，避免推进主时钟时收到没有组件名的模拟服务回调。
        shadowOf(context).declareComponentUnbindable(ComponentName(context, TrackFerryPlaybackService::class.java))
    }

    private class RecordingPlayer(context: Application) : ExoPlayer by ExoPlayer.Builder(context).build() {
        lateinit var listener: Player.Listener
        var item = MediaItem.EMPTY
        var position = 0L
        var playing = false
        override fun isPlaying() = playing
        override fun addListener(listener: Player.Listener) { this.listener = listener }
        override fun setMediaItem(mediaItem: MediaItem) { item = mediaItem; position = 0L; playing = false }
        override fun setMediaItem(mediaItem: MediaItem, startPositionMs: Long) {
            item = mediaItem
            position = startPositionMs
            playing = false
        }
        override fun getCurrentMediaItem() = item
        override fun getCurrentPosition() = position
        override fun seekTo(positionMs: Long) { position = positionMs }
        override fun prepare() = Unit
        override fun play() = Unit
    }

    private fun withPlayer(test: suspend (PlaybackController, RecordingPlayer) -> Unit) = runBlocking {
        val phone = PlaybackController(context, store, AudioDspController(), repo, SandboxAudioGenerator(context.cacheDir), cache, http)
        val player = RecordingPlayer(context)
        phone.attachExternalPlayer(player)
        try {
            phone.listening.bind(ClientMeInfo(serverId = "demo", experienceMode = "local_player"), base) { true }
            test(phone, player)
        } finally { phone.release() }
    }

    private suspend fun playPreloadedNext(phone: PlaybackController, player: RecordingPlayer): File {
        phone.playQueue(queue)
        val key = checkNotNull(repo.preloadKey(queue[1], "320", phone.listening.partition, AppPreferences(context).loadWebCodec()))
        cache.preload(key, checkNotNull(repo.preloadRequest(key)), 8) { true }
        phone.nextTrack()
        player.playing = true
        player.listener.onIsPlayingChanged(true)
        val uri = checkNotNull(player.item.localConfiguration).uri
        assertEquals("file", uri.scheme)
        assertEquals("12@@320", player.item.localConfiguration?.customCacheKey)
        return File(checkNotNull(uri.path)).also { assertEquals("abcdef", it.readText()) }
    }

    // 让尾部、暂停和旧回调按测试指定的顺序到来，不启动声卡。
    private class PairPlayer(context: Application) : ExoPlayer by ExoPlayer.Builder(context).build() {
        lateinit var listener: Player.Listener
        private val items = mutableListOf<MediaItem>()
        var at = 0L
        var index = 0
        var running = false
        var opens = 0
        var ended = false
        override fun addListener(listener: Player.Listener) { this.listener = listener }
        override fun setMediaItem(mediaItem: MediaItem) {
            opens++
            items.clear()
            items.add(mediaItem)
            index = 0
            at = 0L
            ended = false
        }
        override fun addMediaItem(mediaItem: MediaItem) { items.add(mediaItem) }
        override fun clearMediaItems() { items.clear(); index = 0; at = 0L }
        override fun removeMediaItem(position: Int) {
            items.removeAt(position)
            if (index > position) index--
        }
        override fun getMediaItemCount() = items.size
        override fun getMediaItemAt(index: Int) = items[index]
        override fun getCurrentMediaItem() = items.getOrNull(index)
        override fun getCurrentMediaItemIndex() = index
        override fun getDuration() = 180_000L
        override fun getCurrentPosition() = at
        override fun getTotalBufferedDuration() = 60_000L
        private var stopped = false
        override fun stop() { stopped = true }
        override fun getPlaybackState() = when {
            stopped -> Player.STATE_IDLE
            ended -> Player.STATE_ENDED
            else -> Player.STATE_READY
        }
        override fun seekTo(mediaItemIndex: Int, positionMs: Long) { index = mediaItemIndex; at = positionMs }
        override fun getPlayWhenReady() = running
        override fun isPlaying() = running && !ended && !stopped
        override fun seekTo(positionMs: Long) { at = positionMs }
        override fun prepare() { stopped = false }
        override fun play() { running = true }
        override fun pause() { running = false }
        fun cross() {
            at = 350L
            index = 1
            listener.onMediaItemTransition(items[1], Player.MEDIA_ITEM_TRANSITION_REASON_AUTO)
        }
    }

    private fun withPair(test: suspend (PlaybackController, PairPlayer) -> Unit) = runBlocking {
        val phone = PlaybackController(context, store, AudioDspController(), repo, SandboxAudioGenerator(context.cacheDir), cache, http)
        val player = PairPlayer(context)
        phone.attachExternalPlayer(player)
        try {
            phone.listening.bind(ClientMeInfo(serverId = "demo"), base) { true }
            test(phone, player)
        } finally { phone.release() }
    }

    private suspend fun PairPlayer.waitForNext(): MediaItem {
        store.setBuffering(false)
        at = 145_000L
        withTimeout(5_000L) {
            while (mediaItemCount != 2) {
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50))
                delay(5L)
            }
        }
        return getMediaItemAt(1)
    }

    @Test fun tvHandoffUsesPublishedFormatOrLooksUpMissingFormatLocally() = runBlocking {
        responseType = "application/json"
        responseBytes = """{"playback":{"phase":"playing","count":3,"index":1},"items":[
            {"id":11,"title":"新快照","format":"ape"},{"id":12,"title":"旧快照"},{"id":13,"title":"无本机记录"}]}""".toByteArray()
        repo.cachePlaylistTracks("test", listOf(queue[0].copy(qualityLabel = "FLAC"), queue[1].copy(qualityLabel = "APE")))
        val rows = repo.takeTvSnapshot("tv").getOrThrow().tracks
        assertEquals(listOf("11", "12", "13"), rows.map { it.id })
        val expected = if (com.trackferry.audio.LocalFormats.available) "ape" else null
        assertEquals(listOf(expected, expected, null), rows.map { song ->
            checkNotNull(repo.libraryAudio(song, "original", "mp3")).url(base).queryParameter("originals")
        })
    }

    @Test fun aLocalDownloadDisappearingDuringAnApeSeekChangesTheActualUri() {
        val folder = System.getProperty("trackferry.test.samples")?.let(::File) ?: return
        val peer = com.trackferry.audio.ApeRanges(folder)
        val song = queue.first().copy(qualityLabel = "APE")
        val audio = checkNotNull(repo.libraryAudio(song, "original", "mp3"))
        val spec = DataSpec.Builder().setUri(audio.url(song.streamUrl!!).toString())
            .setKey("${song.id}@@${audio.cacheQuality}").build()
        val raw = CacheAwareDataSourceFactory(context, peer.http, audioCacheManager = cache).createDataSource()
        var remove: File? = null
        val source = peer.decoded(raw) {
            remove?.let { assertTrue(it.delete()); remove = null }
        }
        peer.play(source, spec, 0)
        val file = cache.putLocalFile(song.id, peer.audio, audio.cacheQuality, isPinned = true)
        peer.play(source, spec, 20)
        peer.opens.clear()
        remove = file
        val error = org.junit.Assert.assertThrows(java.io.IOException::class.java) { peer.play(source, spec, 30) }
        assertFalse(error is androidx.media3.common.ParserException)
        assertEquals(android.net.Uri.fromFile(file) to null, peer.opens.first())
        assertEquals(spec.uri to "\"v1\"", peer.opens.last())
        peer.play(source, spec, 30)
    }

    @Test fun extendedPreloadAndDirectStreamUseTheSameVariantAndPlayer() = withPair { phone, player ->
        val song = queue[1].copy(qualityLabel = "APE 16/44.1")
        store.setQualityTier(QualityTier.Original, applyImmediately = false)
        val enabled = com.trackferry.audio.LocalFormats.available
        val key = checkNotNull(repo.preloadKey(song, "original", phone.listening.partition, AppPreferences(context).loadWebCodec()))
        val request = checkNotNull(repo.preloadRequest(key))
        val declared = if (enabled) "ape" else null
        assertEquals(declared, request.url.queryParameter("originals"))
        if (enabled) cache.putLocalFile(song.id, "old-mp3".toByteArray(), "original")
        phone.playQueue(listOf(song))
        val live = checkNotNull(player.currentMediaItem?.localConfiguration)
        assertEquals(declared, live.uri.getQueryParameter("originals"))
        assertEquals("original", live.uri.getQueryParameter("quality"))
        assertEquals(live.customCacheKey, "${song.id}@@${key.audio.cacheQuality}")
        phone.playQueue(listOf(queue.first(), song))
        val opens = player.opens
        assertEquals(queue.first().id, repo.playHistory.value.first().trackId)
        if (enabled) {
            responseBytes = File(System.getProperty("trackferry.test.samples"), "1.ape").readBytes()
            responseType = "audio/x-ape"
        }
        cache.preload(key, request, responseBytes.size.toLong() + 1) { true }
        val staged = checkNotNull(player.waitForNext().localConfiguration)
        assertEquals(live.customCacheKey, staged.customCacheKey)
        org.junit.Assert.assertArrayEquals(responseBytes, File(staged.uri.path!!).readBytes())
        player.cross()
        assertEquals(opens, player.opens)
        assertEquals(1, player.mediaItemCount)
        assertEquals(song.id, store.state.value.currentTrack?.id)
        assertEquals(350L, player.currentPosition)
        // Recent repeats of a track replace its previous history row.
        assertEquals(listOf(song.id, queue.first().id), repo.playHistory.value.map { it.trackId })
    }

    @Test fun dtsFallbackIsNeitherAPreloadNorAnOfflineOriginal() = runBlocking {
        for ((index, format) in listOf("dts", "dts-wav").withIndex()) {
            val song = queue.first().copy(id = (701 + index).toString(), qualityLabel = format.uppercase(), streamUrl = null)
            val key = checkNotNull(repo.preloadKey(song, "original", "demo:1", "mp3"))
                .copy(audio = com.trackferry.nativeapp.data.LibraryAudio("original", originals = format))
            val request = checkNotNull(repo.preloadRequest(key))
            val url = request.url.toString()
            assertEquals(format, request.url.queryParameter("originals"))
            responseType = "audio/mpeg"
            dtsFallback = index == 0 // an older server sends only the actual media type
            cache.preload(key, request, 64) { true }
            assertNull(cache.preloads.prepared(key))
            assertTrue(cache.downloadTrack(song.id, url).isFailure)
            assertNull(cache.getCompleteFileByUri(url))
            dtsFallback = false
            responseType = "audio/vnd.dts"
            responseBytes = "returned-$format".toByteArray()
            val file = cache.downloadTrack(song.id, url).getOrThrow()
            org.junit.Assert.assertArrayEquals(responseBytes, file.readBytes())
            assertEquals(file, cache.getCompleteFileByUri(url))
        }
    }

    @Test fun declaredFormatKeysSurviveDownloadsAndReturnToNormalQualityOnResume() = runBlocking {
        for ((index, format) in listOf("ape", "wv", "aif", "aiff", "opus", "dsf", "dff", "tta", "tak", "mpc", "dts", "dts-wav").withIndex()) {
            val song = queue[1].copy(id = (100 + index).toString(), qualityLabel = format.uppercase(), streamUrl = null)
            val key = checkNotNull(repo.preloadKey(song, "original", "demo:1", "mp3"))
            val url = checkNotNull(repo.preloadRequest(key)).url
            val declared = format.takeIf { it == "opus" || com.trackferry.audio.LocalFormats.available }
            assertEquals(declared, url.queryParameter("originals"))
            assertEquals(if (declared == null) "original" else "original-$format", key.audio.cacheQuality)
            // A DTS original must now actually be returned as DTS; a returned MP3 is tested below.
            if (declared == "dts" || declared == "dts-wav") responseType = "audio/vnd.dts"
            val saved = cache.downloadTrack(song.id, url.toString(), isPinned = true).getOrThrow()
            assertEquals(saved, cache.getCompleteFileByUri(url.toString()))
            val lower = checkNotNull(repo.libraryAudio(song.copy(streamUrl = api.streamUrl(base, song.id, "original") +
                "&originals=$format"), "192", "aac"))
            assertNull(lower.url(url.toString()).queryParameter("originals"))
            val entry = checkNotNull(cache.findPlaybackEntry(song.id, lower.cacheQuality, offline = true))
            assertEquals(saved.path, entry.filePath)
            assertEquals("original", lower.playbackQuality("192", entry))
        }
    }

    @Test fun opusSeamAndStreamSelectTheSameOriginalInsteadOfAnOlderCompatibilityCopy() = withPair { phone, player ->
        val song = queue[1].copy(qualityLabel = "OPUS")
        store.setQualityTier(QualityTier.Original, applyImmediately = false)
        val old = cache.putLocalFile(song.id, "mp3".toByteArray(), "original")
        phone.playQueue(listOf(song))
        val live = checkNotNull(player.currentMediaItem?.localConfiguration)
        assertEquals("opus", live.uri.getQueryParameter("originals"))
        val key = checkNotNull(repo.preloadKey(song, "original", phone.listening.partition, AppPreferences(context).loadWebCodec()))
        val request = checkNotNull(repo.preloadRequest(key))
        assertEquals("opus", request.url.queryParameter("originals"))
        assertNull(cache.getCompleteFileByUri(request.url.toString()))
        assertEquals(old, cache.getCompleteFile(song.id, "original"))
        phone.playQueue(listOf(queue.first(), song))
        responseType = "audio/ogg"
        cache.preload(key, request, 8) { true }
        val staged = checkNotNull(player.waitForNext().localConfiguration)
        assertEquals(live.customCacheKey, staged.customCacheKey)
        assertEquals("abcdef", File(checkNotNull(staged.uri.path)).readText())
        player.cross()
        player.listener.onMediaItemTransition(player.currentMediaItem, Player.MEDIA_ITEM_TRANSITION_REASON_AUTO)
        assertEquals(song.id, store.state.value.currentTrack?.id)
        assertEquals(6L, cache.preloads.usage.value.playingBytes)
    }

    @Test fun opusDownloadAndPreloadLookUpTheSameVariantAcrossQualityChanges() = runBlocking {
        val song = queue[1].copy(qualityLabel = "Opus")
        val key = checkNotNull(repo.preloadKey(song, "original", "demo:1", "mp3"))
        val url = checkNotNull(repo.preloadRequest(key)).url
        responseType = "audio/ogg"
        val saved = cache.downloadTrack(song.id, url.toString()).getOrThrow()
        assertEquals(saved, cache.getCompleteFileByUri(url.toString()))
        assertEquals(saved, cache.getCompleteFile(song.id, key.audio.cacheQuality))
        assertNull(cache.getCompleteFile(song.id, "original"))
        val lower = checkNotNull(repo.preloadKey(song.copy(streamUrl = api.streamUrl(base, song.id, "original") + "&originals=opus"),
            "192", "demo:1", "aac"))
        assertNull(checkNotNull(repo.preloadRequest(lower)).url.queryParameter("originals"))
        assertNull(cache.findPlaybackEntry(song.id, lower.audio.cacheQuality, offline = false))
        val pinned = checkNotNull(cache.findPlaybackEntry(song.id, lower.audio.cacheQuality, offline = true))
        assertEquals(saved.absolutePath, pinned.filePath)
        assertEquals("original", lower.audio.playbackQuality("192", pinned))
    }

    @Test fun removingAnActiveQualityWaitsForPlaybackToReleaseIt() = withPair { phone, player ->
        val saved = cache.putLocalFile("11", ByteArray(1024), "320", isPinned = true)
        val other = cache.putLocalFile("11", ByteArray(1024), "192", isPinned = true)
        cache.putLocalFile("12", ByteArray(1024), "320", isPinned = true)
        phone.playQueue(queue)
        player.waitForNext()
        cache.removePinned("11", "320")
        assertEquals(listOf("192"), cache.pinnedQualities("11"))
        cache.clearTemporaryCache()
        assertTrue(saved.isFile)
        player.cross()
        assertFalse(saved.exists())
        assertTrue(other.isFile)
    }

    @Test fun stagingDoesNotPromoteAnUnheardSongInTheEvictionOrder() = withPair { phone, player ->
        cacheClock = 10L
        val old = cache.putLocalFile("12", ByteArray(1024), "320")
        cacheClock++
        val newer = cache.putLocalFile("13", ByteArray(1024), "320")
        cacheClock++
        phone.playQueue(queue)
        player.waitForNext()
        phone.nextAudio!!.withdraw()
        cache.setLimitBytes(1024)
        assertFalse(old.exists())
        assertTrue(newer.exists())
    }

    @Test fun stagingTouchesTheFileOnlyWhenPlaybackActuallyCrosses() = withPair { phone, player ->
        cacheClock = 10L
        cache.putLocalFile("12", ByteArray(1024), "320")
        cacheClock++
        phone.playQueue(queue)
        player.waitForNext()
        cacheClock++
        player.cross()
        assertEquals(cacheClock, indexStore.get("12", "320")!!.lastAccessedMs)
    }

    @Test fun queuedPlayingEventCannotUndoPauseOfTheItemAlreadyEntered() = withPair { phone, player ->
        cache.putLocalFile("12", ByteArray(1024), "320")
        phone.playQueue(queue)
        val next = player.waitForNext()
        player.index = 1
        player.at = 350L
        phone.pauseFromSession()
        player.listener.onMediaItemTransition(next, Player.MEDIA_ITEM_TRANSITION_REASON_AUTO)
        player.listener.onIsPlayingChanged(true) // 先前的播放事件晚于暂停到达
        assertEquals("12", store.state.value.currentTrack?.id)
        assertFalse(store.state.value.isPlaying)
        assertEquals(listOf("11"), repo.playHistory.value.map { it.trackId })
        phone.playFromSession()
        player.listener.onIsPlayingChanged(true)
        assertEquals(350L, player.currentPosition)
        assertEquals("12", player.currentMediaItem?.mediaId)
        assertEquals(1, player.opens)
        assertEquals(listOf("12", "11"), repo.playHistory.value.map { it.trackId })
    }

    @Test fun revokedAutoTransitionDoesNotRestartThePreviousIntroWhileResolving() = withPair { phone, player ->
        cache.putLocalFile("12", ByteArray(1024), "320")
        phone.playQueue(queue)
        val old = player.waitForNext()
        // 播放线程已过接缝，主线程还没处理 AUTO。此时把第三首移到下一位，取流要等两秒。
        player.index = 1
        store.moveQueueItem(2, 1)
        repo.updateSimulation { it.copy(slowNetworkMs = 2_000L) }
        player.listener.onMediaItemTransition(old, Player.MEDIA_ITEM_TRANSITION_REASON_AUTO)
        assertEquals("13", store.state.value.currentTrack?.id)
        assertFalse("取流期间不应重新播放上一首", player.isPlaying)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(2_100L))
        assertEquals("13", player.currentMediaItem?.mediaId)
        assertTrue(player.isPlaying)
    }

    @Test fun onlyOptingInQueriesGainForThePlayingItemAndThePreparedFile() = withPair { phone, player ->
        responseBytes = """{"replay_gain_db":6,"replay_peak":0.8}""".toByteArray()
        cache.putLocalFile("12", ByteArray(64), "320", isPinned = true)
        phone.playQueue(queue)
        val next = player.waitForNext()
        assertTrue(requests.none { it.url.encodedPath.endsWith("/api/tech") })
        phone.setNormalizeVolume(true)
        val current = player.currentMediaItem!!.localConfiguration!!.tag as AudioItem
        val prepared = next.localConfiguration!!.tag as AudioItem
        withTimeout(5000) {
            while (current.serverGain == 1f || prepared.serverGain == 1f) {
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
                delay(5)
            }
        }
        assertEquals(1.225f, current.serverGain, 0.001f)
        assertEquals(1.225f, prepared.serverGain, 0.001f)
        assertEquals(listOf("11", "12"), requests.filter { it.url.queryParameter("gain") == "1" }
            .map { it.url.queryParameter("track") }.sortedBy { it })
    }

    @Test fun fadeFollowsBothPlaybackHeadsAndHandsOffExactlyOnce() = withPair { phone, first ->
        assertEquals(0, phone.fadeMillis.value)
        phone.setFadeMillis(4000)
        assertEquals(4000, AppPreferences(context).fadeMillis.value)
        val second = PairPlayer(context)
        var rebound = 0
        phone.fadePlayer = { second }
        phone.sessionPlayerChanged = { assertTrue(it === second); rebound++ }
        cache.putLocalFile("12", ByteArray(64), "320", isPinned = true)
        phone.playQueue(queue)
        val prepared = first.waitForNext()
        val main = shadowOf(Looper.getMainLooper())
        first.at = 173_000L
        main.idleFor(Duration.ofMillis(550))
        assertEquals("11", store.state.value.currentTrack?.id)
        assertFalse(second.running)
        first.at = 176_000L
        main.idleFor(Duration.ofMillis(250))
        assertEquals(1, rebound)
        assertEquals(1, first.mediaItemCount)
        assertTrue(second.isPlaying && first.isPlaying)
        assertEquals("12", store.state.value.currentTrack?.id)
        assertEquals(1, store.state.value.currentIndex)
        assertEquals(0f, second.volume, 0.001f)
        first.at = 178_000L
        second.at = 2000L
        main.idleFor(Duration.ofMillis(550))
        assertEquals(0.5f, first.volume, 0.01f)
        assertEquals(0.5f, second.volume, 0.01f)
        assertTrue(store.currentPositionMs() in 2000L..2600L)
        first.listener.onMediaItemTransition(prepared, Player.MEDIA_ITEM_TRANSITION_REASON_AUTO)
        phone.pauseFromSession()
        assertEquals(1f, second.volume, 0.001f)
        assertFalse(second.isPlaying)
        assertEquals(1, repo.playHistory.value.count { it.trackId == "12" })
        assertEquals(1, rebound)
    }

    @Test fun failedFadePreparationKeepsGaplessAndManualSkipDoesNotPlayTwice() = withPair { phone, first ->
        phone.setFadeMillis(3000)
        var attempts = 0
        phone.fadePlayer = { attempts++; error("第二路不可用") }
        queue.forEach { cache.putLocalFile(it.id, ByteArray(64), "320", isPinned = true) }
        phone.playQueue(queue)
        first.waitForNext()
        first.at = 178_000L
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1100))
        assertEquals(1, attempts)
        assertEquals(2, first.mediaItemCount)
        assertEquals(1f, first.volume, 0f)
        first.cross()
        assertEquals("12", store.state.value.currentTrack?.id)
        phone.nextTrack()
        assertEquals("13", store.state.value.currentTrack?.id)
        assertEquals(1, repo.playHistory.value.count { it.trackId == "12" })
    }

    @Test fun repeatOneAndSleepPreventTheSecondDecoderFromStarting() = withPair { phone, first ->
        phone.setFadeMillis(4000)
        var attempts = 0
        phone.fadePlayer = { attempts++; error("不能启动第二路") }
        queue.forEach { cache.putLocalFile(it.id, ByteArray(64), "320", isPinned = true) }
        phone.playQueue(queue)
        store.setPlayMode(PlayMode.RepeatOne)
        assertEquals("11", first.waitForNext().mediaId)
        first.at = 178_000L
        val main = shadowOf(Looper.getMainLooper())
        main.idleFor(Duration.ofMillis(550))
        store.setPlayMode(PlayMode.Loop)
        assertEquals("12", first.waitForNext().mediaId)
        phone.listening.sleep(-1)
        first.at = 178_000L
        main.idleFor(Duration.ofMillis(550))
        assertEquals(0, attempts)
        assertEquals(1, first.mediaItemCount)
        assertEquals("11", store.state.value.currentTrack?.id)
    }

    @Test fun oneAutoTransitionEnqueuesOneSnapshotWithHistoryAndRealPosition() = withPair { phone, player ->
        val me = ClientMeInfo(serverId = "demo", experienceMode = "local_player")
        phone.listening.bind(me, base) { true }
        cache.putLocalFile("12", ByteArray(1024), "320")
        phone.playQueue(queue)
        player.waitForNext()
        val locked = CountDownLatch(1)
        val release = CountDownLatch(1)
        phone.listening.save { locked.countDown(); release.await(5, TimeUnit.SECONDS) }
        assertTrue(locked.await(5, TimeUnit.SECONDS))
        try {
            // 锁住写盘消费者，仅检查这一次同步切换投递的写请求，再按原序放回。
            val field = ListeningSession::class.java.getDeclaredField("pending").apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            val writes = field.get(phone.listening) as kotlinx.coroutines.channels.Channel<Any>
            player.cross()
            val pending = generateSequence { writes.tryReceive().getOrNull() }.toList()
            pending.forEach { writes.trySend(it).getOrThrow() }
            assertEquals(1, pending.size)
        } finally { release.countDown() }
        val disk = ListeningArchive(context.filesDir, me.serverId, me.userId)
        withTimeout(5_000) {
            while (disk.read(base).index != 1) delay(5)
        }
        val saved = disk.read(base)
        assertEquals("12", saved.recent.first().track.id)
        assertEquals("12", saved.queue[saved.index].id)
        assertTrue(saved.positionMs in 350L..999L)
    }

    @Test fun preloadedFileIsAdoptedOnceEvenIfOfflineAndNoPlayingEventArrives() = withPair { phone, player ->
        phone.playQueue(queue)
        val key = checkNotNull(repo.preloadKey(queue[1], "320", phone.listening.partition, AppPreferences(context).loadWebCodec()))
        cache.preload(key, checkNotNull(repo.preloadRequest(key)), 8) { true }
        val prepared = player.waitForNext()
        val file = File(prepared.localConfiguration!!.uri.path!!)
        assertEquals(6L, cache.preloads.usage.value.waitingBytes)
        assertEquals(listOf("11"), repo.playHistory.value.map { it.trackId })
        route = RouteStatus(RouteKind.Offline, serverId = "demo")
        val previous = phone.occurrence
        player.cross()
        player.listener.onMediaItemTransition(prepared, Player.MEDIA_ITEM_TRANSITION_REASON_AUTO)
        player.listener.onPlaybackStateChanged(Player.STATE_ENDED)
        player.listener.onIsPlayingChanged(true)
        assertEquals(previous + 1L, phone.occurrence)
        assertEquals(1, store.state.value.currentIndex)
        assertEquals(350L, store.state.value.positionMs)
        assertEquals(1, player.opens)
        assertEquals(1, player.mediaItemCount)
        assertEquals("12@@320", player.currentMediaItem?.localConfiguration?.customCacheKey)
        assertEquals(listOf("12", "11"), repo.playHistory.value.map { it.trackId })
        phone.nextAudio!!.clear()
        assertTrue(file.exists())
        assertEquals(PreloadUsage(playingBytes = 6), cache.preloads.usage.value)
        phone.stopAndClear()
        assertFalse(file.exists())
    }

    @Test fun queuedMediaCannotSurviveAnEditOutputTimerOrQualityChange() = withPair { phone, player ->
        queue.forEach { cache.putLocalFile(it.id, byteArrayOf(1,2,3), "320", isPinned = true) }
        phone.playQueue(queue)
        val first = player.waitForNext()
        store.moveQueueItem(2, 1)
        assertEquals(1, player.mediaItemCount)
        assertEquals("13", player.waitForNext().mediaId)
        store.removeFromQueue(1)
        assertEquals(1, player.mediaItemCount)
        assertEquals("12", player.waitForNext().mediaId)
        store.enqueueNext(queue[2])
        assertEquals(1, player.mediaItemCount)
        assertEquals("13", player.waitForNext().mediaId)
        store.setPlayMode(PlayMode.Shuffle)
        assertEquals(1, player.mediaItemCount)
        player.waitForNext()
        store.setQualityTier(QualityTier.Standard192, applyImmediately = false)
        assertEquals(1, player.mediaItemCount)
        store.setQualityTier(QualityTier.High320, applyImmediately = false)
        player.waitForNext()
        phone.onAudioOutputRemoved()
        assertEquals(1, player.mediaItemCount)
        player.waitForNext()
        phone.pauseFromSession()
        assertEquals(1, player.mediaItemCount)
        phone.playFromSession()
        player.waitForNext()
        assertTrue(phone.listening.sleep(-1))
        assertEquals(1, player.mediaItemCount)
        player.listener.onMediaItemTransition(first, Player.MEDIA_ITEM_TRANSITION_REASON_AUTO)
        player.ended = true
        player.listener.onPlaybackStateChanged(Player.STATE_ENDED)
        assertFalse(store.state.value.isPlaying)
        assertEquals("11", store.state.value.currentTrack?.id)
        assertEquals(listOf("11"), repo.playHistory.value.map { it.trackId })
    }

    @Test fun minuteDeadlineSurvivesTheSeamAndStopsTheNewOccurrence() = withPair { phone, player ->
        queue.forEach { cache.putLocalFile(it.id, byteArrayOf(1,2,3), "320", isPinned = true) }
        phone.playQueue(queue)
        player.waitForNext()
        assertTrue(phone.listening.sleep(15))
        val deadline = phone.listening.until.value
        player.waitForNext()
        player.cross()
        assertEquals(1, store.state.value.currentIndex)
        assertEquals(deadline, phone.listening.until.value)
        player.waitForNext()
        assertFalse(phone.listening.checkDeadline(deadline - 1))
        assertTrue(phone.listening.checkDeadline(deadline))
        assertFalse(player.running)
        assertEquals(1, player.mediaItemCount)
        assertEquals(1, store.state.value.currentIndex)
        assertEquals(null, phone.listening.sleepPlan.value)
    }

    @Test fun failedAutomaticFileReopensAtTheSamePositionAndNeverCountsTwice() = withPair { phone, player ->
        phone.playQueue(queue)
        val key = checkNotNull(repo.preloadKey(queue[1], "320", phone.listening.partition, AppPreferences(context).loadWebCodec()))
        cache.preload(key, checkNotNull(repo.preloadRequest(key)), 8) { true }
        val file = File(player.waitForNext().localConfiguration!!.uri.path!!)
        player.cross()
        player.at = 4_000
        player.listener.onPlayerError(PlaybackException("read", null, PlaybackException.ERROR_CODE_IO_UNSPECIFIED))
        player.listener.onIsPlayingChanged(true)
        assertEquals(4_000L, player.currentPosition)
        assertEquals("http", player.currentMediaItem?.localConfiguration?.uri?.scheme)
        assertFalse(file.exists())
        assertEquals(listOf("12", "11"), repo.playHistory.value.map { it.trackId })
    }

    @Test fun clearingAReadyFileWithdrawsItAndLateSelectionCannotConsumeIt() = withPair { phone, player ->
        phone.playQueue(queue)
        val key = checkNotNull(repo.preloadKey(queue[1], "320", phone.listening.partition, AppPreferences(context).loadWebCodec()))
        cache.preload(key, checkNotNull(repo.preloadRequest(key)), 8) { true }
        val old = player.waitForNext()
        val file = File(old.localConfiguration!!.uri.path!!)
        phone.nextAudio!!.clear()
        assertEquals(1, player.mediaItemCount)
        assertFalse(file.exists())
        phone.selectQueueIndex(2)
        player.listener.onMediaItemTransition(old, Player.MEDIA_ITEM_TRANSITION_REASON_AUTO)
        assertEquals("13", store.state.value.currentTrack?.id)
        assertEquals("13", player.currentMediaItem?.mediaId)
        assertFalse(repo.playHistory.value.any { it.trackId == "12" })
    }

    @Test fun repeatedFilesUseQueuePositionsAndUnknownShuffleWrapIsNotGuessed() = withPair { phone, player ->
        cache.putLocalFile("11", byteArrayOf(1,2,3), "320", isPinned = true)
        phone.playQueue(listOf(queue[0], queue[0], queue[1]))
        val first = phone.occurrence
        player.waitForNext()
        player.cross()
        assertEquals(1, store.state.value.currentIndex)
        store.setPlayMode(PlayMode.RepeatOne)
        player.waitForNext()
        player.cross()
        assertEquals(1, store.state.value.currentIndex)
        assertEquals(first + 2, phone.occurrence)
        assertEquals(1, player.opens)
        phone.playQueue(queue, startIndex = 2, shuffled = true)
        store.setBuffering(false)
        player.at = 145_000L
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertEquals(1, player.mediaItemCount)
        store.setPlayMode(PlayMode.Loop)
        player.waitForNext()
        player.cross()
        assertEquals(0, store.state.value.currentIndex)
    }

    @Test fun reselectingTheCurrentSongFromRecentPlaysOfflineReopensItsPreload() = withPlayer { phone, player ->
        val playing = playPreloadedNext(phone, player)
        route = RouteStatus(RouteKind.Offline, serverId = "demo")
        phone.playTrack(phone.listening.recent.value.first().track)
        assertEquals(playing.path, player.item.localConfiguration?.uri?.path)
        assertEquals("abcdef", playing.readText())
        assertTrue(cache.getPinnedTrackIds().isEmpty())
        phone.stopAndClear()
        assertFalse(playing.exists())
    }

    @Test fun failedPreloadRetriesAtTheSamePositionWithAPinnedQualityOnlyWhenOffline() = withPlayer { phone, player ->
        val pinned = cache.putLocalFile("12", "offline".toByteArray(), "192", isPinned = true)
        val playing = playPreloadedNext(phone, player)
        route = RouteStatus(RouteKind.Offline, serverId = "demo")
        player.position = 18_000L
        player.listener.onPlayerError(PlaybackException("decode", null, PlaybackException.ERROR_CODE_DECODING_FAILED))
        assertFalse(playing.exists())
        assertEquals(pinned.path, player.item.localConfiguration?.uri?.path)
        assertEquals("12@@192", player.item.localConfiguration?.customCacheKey)
        assertEquals(18_000L, player.position)
        assertEquals(QualityTier.High320, store.state.value.qualityTier)
        assertTrue(store.state.value.isPlaying)
        assertEquals(PreloadUsage(), cache.preloads.usage.value)
    }

    @Test fun failedPreloadOnlineUsesTheRequestedStreamAndNeverReopensTheBadFile() = withPlayer { phone, player ->
        AppPreferences(context).saveWebCodec("aac")
        cache.putLocalFile("12", "offline".toByteArray(), "192", isPinned = true)
        val playing = playPreloadedNext(phone, player)
        player.listener.onPlayerError(PlaybackException("read", null, PlaybackException.ERROR_CODE_IO_UNSPECIFIED))
        assertFalse(playing.exists())
        val stream = checkNotNull(player.item.localConfiguration).uri
        assertEquals("http", stream.scheme)
        assertEquals("320", stream.getQueryParameter("quality"))
        assertEquals("aac", requests.single().url.queryParameter("codec"))
        assertEquals("aac", stream.getQueryParameter("codec"))
        assertEquals(PreloadUsage(), cache.preloads.usage.value)
    }

    @Test fun libraryStreamAndPreloadUseTheSameCodecIncludingExplicitOverrides() = withPlayer { phone, player ->
        val track = ClientApiService.parseTrackObject(JSONObject("""{"id":12,"format":"flac"}"""), base, "", "original")
        val prefs = AppPreferences(context)
        val sources = CacheAwareDataSourceFactory(context, http, audioCacheManager = cache)
        fun checkCodec(song: Track, preference: String, expected: String?, tier: QualityTier = QualityTier.High320) {
            prefs.saveWebCodec(preference)
            store.setQualityTier(tier, applyImmediately = false)
            phone.playQueue(listOf(song))
            val local = checkNotNull(player.item.localConfiguration)
            val source = sources.createDataSource()
            try {
                source.open(DataSpec.Builder().setUri(local.uri).setKey(local.customCacheKey).build())
                val bytes = ByteArray(6)
                assertEquals(6, source.read(bytes, 0, bytes.size))
                assertEquals("abcdef", bytes.decodeToString())
            } finally { source.close() }
            val stream = requests.last().url
            val key = checkNotNull(repo.preloadKey(song, tier.key, phone.listening.partition, prefs.loadWebCodec()))
            val download = checkNotNull(repo.preloadRequest(key)).url
            assertEquals("/music/api/client/v1/stream/12", stream.encodedPath)
            assertEquals("/music/api/client/v1/download/12", download.encodedPath)
            assertEquals(tier.key, stream.queryParameter("quality"))
            assertEquals(tier.key, download.queryParameter("quality"))
            assertEquals(listOfNotNull(expected), stream.queryParameterValues("codec"))
            assertEquals(listOfNotNull(expected), download.queryParameterValues("codec"))
            assertEquals(expected.orEmpty(), key.audio.codec)
            assertNull(stream.queryParameter("wma"))
            assertNull(download.queryParameter("wma"))
        }
        checkCodec(track, "aac", "aac")
        checkCodec(track.copy(streamUrl = null), "aac", "aac", QualityTier.Standard192)
        checkCodec(track, "mp3", null)
        checkCodec(track, "aac", null, QualityTier.Original)
        checkCodec(track.copy(streamUrl = track.streamUrl + "&codec=mp3"), "aac", "mp3")
        checkCodec(track.copy(streamUrl = track.streamUrl + "&codec=aac"), "mp3", "aac")
        checkCodec(track.copy(qualityLabel = "MP3 320k · CUE 分轨"), "aac", null, QualityTier.Original)
        checkCodec(track.copy(qualityLabel = "MP3 320k · WMA 转码"), "aac", null, QualityTier.Original)
    }

    @Test fun originalDecodeFailureReplacesOnlyThisItemOnceAtItsClock() = withPlayer { phone, player ->
        store.setQualityTier(QualityTier.Original, applyImmediately = false)
        val song = queue.first().copy(qualityLabel = "APE")
        phone.playQueue(listOf(song, queue.last()))
        player.position = 31000L
        val error = PlaybackException("decode", com.trackferry.audio.DecodeError(),
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED)
        player.listener.onPlayerError(error)
        val copy = player.item
        val config = checkNotNull(copy.localConfiguration)
        assertEquals(song.id, copy.mediaId)
        assertEquals(31000L, player.currentPosition)
        assertNull(config.uri.getQueryParameter("originals"))
        assertEquals("mp3", config.uri.getQueryParameter("wma"))
        assertEquals(song.id, phone.localCopy.value)
        assertEquals(song, store.state.value.currentTrack)
        player.listener.onPlayerError(error)
        assertTrue(copy === player.item)
    }

    @Test fun changingTierAfterAnOriginalFailedHonorsTheSelectedRateWithoutRetryingTheOriginal() = withPlayer { phone, player ->
        store.setQualityTier(QualityTier.Original, applyImmediately = false)
        val song = queue.first().copy(qualityLabel = "APE")
        phone.playQueue(listOf(song))
        player.position = 31000L
        store.reconcileClock(31000L)
        player.listener.onPlayerError(PlaybackException("decode", com.trackferry.audio.DecodeError(),
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED))
        val fallbackKey = player.item.localConfiguration!!.customCacheKey
        store.holdClock(player.currentPosition) // 换源等待期间，进度跟随测试播放器固定在原位置。
        store.setQualityTier(QualityTier.Saver128)
        shadowOf(Looper.getMainLooper()).idle()
        val selected = player.item.localConfiguration!!
        assertEquals("128", selected.uri.getQueryParameter("quality"))
        assertNull(selected.uri.getQueryParameter("originals"))
        assertEquals("${song.id}@@128", selected.customCacheKey)
        assertEquals(31000L, player.currentPosition)
        store.setQualityTier(QualityTier.Original)
        shadowOf(Looper.getMainLooper()).idle()
        val copy = player.item.localConfiguration!!
        assertEquals(fallbackKey, copy.customCacheKey)
        assertNull(copy.uri.getQueryParameter("originals"))
    }

    @Test fun originalDownloadAndPlaybackDeclareTheSameDecoder() {
        val raw = checkNotNull(repo.libraryAudio(wmaTrack(), "original", "aac"))
        val request = checkNotNull(repo.preloadRequest(checkNotNull(repo.preloadKey(wmaTrack(), "original", "demo:1", "aac"))))
        val stream = raw.url(api.streamUrl(base, "12", "original"))
        val enabled = com.trackferry.audio.LocalFormats.available
        assertEquals(if (enabled) "original" else "mp3", stream.queryParameter("wma"))
        assertEquals(stream.queryParameter("wma"), request.url.queryParameter("wma"))
        assertEquals(stream.queryParameter("originals"), request.url.queryParameter("originals"))
        // WMA uses its own parameter. APE is declared only on an APE request.
        assertNull(stream.queryParameter("originals"))
        val ape = queue.first().copy(qualityLabel = "APE")
        val selected = checkNotNull(repo.libraryAudio(ape, "original", "aac"))
        assertEquals(if (enabled) "ape" else null, selected.url(base).queryParameter("originals"))
        assertEquals("mp3", repo.libraryAudio(wmaTrack(), "192", "aac")!!.url(base).queryParameter("wma"))
    }


    @Test fun myDownloadsOpensThePinnedWmaCopyEvenWhileConnected() = withPlayer { phone, player ->
        store.setQualityTier(QualityTier.Original, applyImmediately = false)
        File(context.filesDir, "library_mirror.json").writeText(
            """{"version":1,"catalog_tag":"demo","downloaded_ids":["12"]}
               |{"id":"12","quality_label":"WMA","added_ms":1,"duration_ms":96000,"stream_url":"${api.streamUrl(base, "12", "original")}"}""".trimMargin()
        )
        repo.loadMirrorFromDisk()
        val song = checkNotNull(repo.getTrack("12"))
        val pinned = cache.putLocalFile(song.id, "legacy".toByteArray(), "wma-mp3", isPinned = true)
        phone.playDownloads(listOf(song), 0)
        withTimeout(5000) {
            while (player.item == MediaItem.EMPTY && store.state.value.notice == null) {
                shadowOf(Looper.getMainLooper()).idle()
                delay(5)
            }
        }
        assertEquals(pinned.path, player.item.localConfiguration?.uri?.path)
        assertTrue(requests.isEmpty())
        assertEquals(song.id, phone.localCopy.value)
    }

    @Test fun compatibilitySurvivesReroutingButDoesNotLeakToANewOccurrence() = withPlayer { phone, player ->
        store.setQualityTier(QualityTier.Original, applyImmediately = false)
        val song = queue.first().copy(qualityLabel = "APE")
        phone.playQueue(listOf(song, queue.last()))
        val failed = PlaybackException("decode", com.trackferry.audio.DecodeError(),
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED)
        player.listener.onPlayerError(failed)
        val copyKey = player.item.localConfiguration!!.customCacheKey
        val original = checkNotNull(repo.libraryAudio(song, "original", "mp3"))
        cache.putLocalFile(song.id, "unreadable".toByteArray(), original.cacheQuality, isPinned = true)
        player.position = 24000L
        player.listener.onPlayerError(PlaybackException("offline", null, PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED))
        phone.resumeAfterRoute()
        val resumed = checkNotNull(player.item.localConfiguration)
        assertEquals(copyKey, resumed.customCacheKey)
        assertNull(resumed.uri.getQueryParameter("originals"))
        assertEquals("http", resumed.uri.scheme)
        assertEquals(24000L, player.currentPosition)
        phone.playTrack(song)
        assertNotEquals(copyKey, player.item.localConfiguration!!.customCacheKey)
        assertEquals("file", player.item.localConfiguration!!.uri.scheme)
    }

    @Test fun aRejectedCopyKeepsTheServerReasonWhenTheQueueAdvances() = withPlayer { phone, player ->
        phone.playQueue(queue)
        val reason = "源文件暂时不能转换"
        val http = androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException(
            502, null, null, emptyMap(), DataSpec(player.item.localConfiguration!!.uri),
            JSONObject().put("error", "no_audio").put("message", reason).toString().toByteArray())
        player.listener.onPlayerError(PlaybackException("failure", http, PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(queue[1].id, player.item.mediaId)
        assertEquals(reason, store.state.value.notice?.text)
    }

    // Without the module the original tier also has to request MP3. With it installed,
    // exercise the same compatibility path by explicitly choosing a compressed tier.
    private val wmaCompatibilityTier get() = if (com.trackferry.audio.LocalFormats.available)
        QualityTier.High320 else QualityTier.Original

    private fun wmaTrack() = ClientApiService.parseTrackObject(
        JSONObject("""{"id":12,"format":"wma","source_kind":"feiniu","bits":16,"sample_rate":44100}"""),
        base, "", "original",
    )

    @Test fun folderWmaAndPointersKeepTheirOwnPlaybackAndPreloadFormats() {
        fun checkAudio(row: String, wma: Boolean) {
            val track = ClientApiService.parseTrackObject(JSONObject(row), base, "", "192")
            val audio = checkNotNull(repo.libraryAudio(track, "192", "aac"))
            val key = checkNotNull(repo.preloadKey(track, "192", "demo:1", "aac"))
            val preload = checkNotNull(repo.preloadRequest(key)).url
            assertEquals(audio, key.audio)
            assertEquals(if (wma) "mp3" else null, preload.queryParameter("wma"))
            assertEquals(if (wma) "mp3" else "aac", preload.queryParameter("codec"))
            assertEquals(if (wma) "320" else "192", preload.queryParameter("quality"))
        }
        checkAudio("""{"id":3,"format":"wma","source_kind":"files","folder_rel":"晨雾.WMA"}""", true)
        checkAudio("""{"id":"3","codec":"wma","source_kind":"files","folder_rel":"晨雾.WMA","media_version":"v3"}""", true)
        checkAudio("""{"id":"4","codec":"wma","source_kind":"files","folder_rel":"现场/溪水.wma.STRM"}""", false)
        checkAudio("""{"id":4,"format":"wma","path":"溪水.strm"}""", false)
        checkAudio("""{"id":5,"format":"wma","cue":{"index":1}}""", false)
        checkAudio("""{"id":6,"format":"mp3","codec":"wma"}""", false)
        val pointer = ClientApiService.parseSongTechJson("""{"format":"wma","origin":"folder","strm":true}""")
        assertFalse(pointer.format.equals("wma", ignoreCase = true))
    }

    @Test fun wmaPlaysAndPreloadsTheSameMp3WithoutChangingAacOrUsingAnOldOriginal() = withPlayer { phone, player ->
        val prefs = AppPreferences(context)
        prefs.saveWebCodec("aac")
        store.setQualityTier(wmaCompatibilityTier, applyImmediately = false)
        val track = wmaTrack()
        val song = track.copy(streamUrl = track.streamUrl + "&codec=aac&wma=original")
        cache.putLocalFile(song.id, "raw".toByteArray(), "original", isPinned = true)
        cache.putLocalFile(song.id, "old".toByteArray(), "320", isPinned = true)
        phone.playQueue(listOf(song))
        val local = checkNotNull(player.item.localConfiguration)
        assertEquals("audio/mpeg", local.mimeType)
        assertEquals("http", local.uri.scheme)
        val source = CacheAwareDataSourceFactory(context, http, audioCacheManager = cache).createDataSource()
        try {
            source.open(DataSpec.Builder().setUri(local.uri).setKey(local.customCacheKey).build())
            val bytes = ByteArray(6)
            assertEquals(6, source.read(bytes, 0, bytes.size))
            assertEquals("abcdef", bytes.decodeToString())
        } finally { source.close() }
        val stream = requests.single().url
        val key = checkNotNull(repo.preloadKey(song, wmaCompatibilityTier.key, phone.listening.partition, "aac"))
        assertEquals(key, repo.preloadKey(song, "128", phone.listening.partition, "mp3"))
        val request = checkNotNull(repo.preloadRequest(key))
        assertEquals("/music/api/client/v1/stream/12", stream.encodedPath)
        assertEquals("/music/api/client/v1/download/12", request.url.encodedPath)
        for (url in listOf(stream, request.url)) {
            assertEquals(listOf("mp3"), url.queryParameterValues("wma"))
            assertEquals(listOf("mp3"), url.queryParameterValues("codec"))
            assertEquals(listOf("320"), url.queryParameterValues("quality"))
        }
        assertNull(repo.preloadKey(song.copy(restricted = true), "original", phone.listening.partition, "aac"))
        assertNull(repo.preloadKey(song.copy(dead = "expired"), "original", phone.listening.partition, "aac"))
        assertNull(api.downloadUrl(base, song.id, "original").toHttpUrl().queryParameter("wma"))

        phone.playQueue(listOf(queue.first(), song))
        cache.preload(key, request, 8) { true }
        route = RouteStatus(RouteKind.Offline, serverId = "demo")
        phone.nextTrack()
        val preloaded = checkNotNull(player.item.localConfiguration)
        assertEquals("file", preloaded.uri.scheme)
        assertEquals("abcdef", File(checkNotNull(preloaded.uri.path)).readText())
        assertEquals("audio/mpeg", preloaded.mimeType)
        assertEquals(local.customCacheKey, preloaded.customCacheKey)
        assertEquals("aac", prefs.loadWebCodec())
        assertEquals(wmaCompatibilityTier, store.state.value.qualityTier)
        assertEquals(2, requests.size)
    }

    @Test fun wmaStreamRejectsAnOriginalResponseWithoutRetryingAsOriginal() = withPlayer { phone, player ->
        responseType = "audio/x-ms-wma"
        phone.playQueue(listOf(wmaTrack()))
        val local = checkNotNull(player.item.localConfiguration)
        val source = CacheAwareDataSourceFactory(context, http, audioCacheManager = cache).createDataSource()
        try {
            val spec = DataSpec.Builder().setUri(local.uri).setKey(local.customCacheKey).build()
            assertTrue(runCatching { source.open(spec) }.exceptionOrNull() is java.io.IOException)
        } finally { source.close() }
        assertEquals("mp3", requests.single().url.queryParameter("wma"))
    }

    @Test fun offlineDownloadAndHandoffUseTheSameWmaCopyAcrossQualityChanges() = withPlayer { phone, player ->
        val scope = CoroutineScope(Job() + Dispatchers.IO)
        try {
            val downloads = NetworkRepository(context, api, RouteSelector(api), { config.copy(lanQuality = wmaCompatibilityTier) }, { route },
                scope = scope, audioCacheManagerProvider = { cache })
            downloads.awaitMirror()
            val song = wmaTrack()
            downloads.cachePlaylistTracks("list", listOf(song))
            downloads.toggleDownload(song.id)
            withTimeout(5_000) { downloads.library.first { song.id in it.downloadedTrackIds } }
            val request = requests.single().url
            assertEquals("/music/api/client/v1/download/12", request.encodedPath)
            assertEquals("mp3", request.queryParameter("wma"))
            assertEquals("mp3", request.queryParameter("codec"))
            assertNull(cache.getCompleteFile(song.id, "original"))
            val pinned = checkNotNull(cache.getCompleteFileByUri(request.toString()))
            assertEquals("abcdef", pinned.readText())

            repo.cachePlaylistTracks("list", listOf(song))
            route = RouteStatus(RouteKind.Offline, serverId = "demo")
            store.setQualityTier(QualityTier.Saver128, applyImmediately = false)
            phone.playQueue(listOf(queue[1].copy(streamUrl = null)))
            val local = checkNotNull(player.item.localConfiguration)
            assertEquals(pinned.path, local.uri.path)
            assertEquals("audio/mpeg", local.mimeType)
            assertEquals(QualityTier.Saver128, store.state.value.qualityTier)
            assertEquals(1, requests.size)
        } finally { scope.cancel() }
    }

    @Test fun oldNumericWmaDownloadBeatsPreloadOnlyForTheSameOfflineLibrarySong() = withPlayer { phone, player ->
        // 旧客户端给下载地址和缓存都传数字档位。假服务返回 192 kbps、48 kHz 的 MP3 帧。
        val frame = byteArrayOf(0xff.toByte(), 0xfb.toByte(), 0xb4.toByte(), 0) + ByteArray(572)
        responseBytes = frame + frame + frame + frame
        val url = api.downloadUrl(base, "12", "192")
        val pinned = cache.downloadTrack("12", url, "192", isPinned = true).getOrThrow()
        assertNull(requests.single().url.queryParameter("wma"))
        assertEquals("192", requests.single().url.queryParameter("quality"))
        File(context.filesDir, "library_mirror.json").writeText(
            """{"version":1,"catalog_tag":"demo","downloaded_ids":["12"]}
               |{"id":"12","quality_label":"WMA","added_ms":1,"duration_ms":96,"stream_url":"${api.streamUrl(base, "12", "192")}"}""".trimMargin()
        )
        repo.loadMirrorFromDisk()
        val song = checkNotNull(repo.getTrack("12"))
        assertTrue(song.isOfflineCached)
        phone.playQueue(listOf(song))
        val online = checkNotNull(player.item.localConfiguration)
        assertEquals("http", online.uri.scheme)
        assertEquals("mp3", online.uri.getQueryParameter("wma"))
        val key = checkNotNull(repo.preloadKey(song, "320", phone.listening.partition, "mp3"))
        cache.preload(key, checkNotNull(repo.preloadRequest(key)), 4096) { true }
        assertTrue(cache.preloads.usage.value.waitingBytes > 0)

        route = RouteStatus(RouteKind.Offline, serverId = "demo")
        phone.playQueue(listOf(song))
        withTimeout(5_000) {
            while (player.item.localConfiguration?.uri?.scheme != "file") {
                shadowOf(Looper.getMainLooper()).idle()
                delay(2)
            }
        }
        val local = checkNotNull(player.item.localConfiguration)
        assertEquals(pinned.path, local.uri.path)
        assertEquals("12@@192", local.customCacheKey)
        assertEquals("audio/mpeg", local.mimeType)
        assertEquals(QualityTier.High320, store.state.value.qualityTier)
        assertEquals(PreloadUsage(), cache.preloads.usage.value)
        assertEquals(2, requests.size)

        for (other in listOf(song.copy(addedMs = 2), song.copy(origin = "other"), song.copy(restricted = true))) {
            phone.playQueue(listOf(other))
            assertEquals("http", player.item.localConfiguration?.uri?.scheme)
        }
        route = RouteStatus(RouteKind.Lan, base, serverId = "demo")
        phone.playQueue(listOf(song))
        assertEquals(online.uri, player.item.localConfiguration?.uri)
        assertTrue(pinned.readBytes().contentEquals(responseBytes))
    }

    @Test fun onlineProgressUsesThePlayingItemAndStopsAfterConfirmation() = withPair { phone, player ->
        responseType = "application/json"
        responseBytes = """{"done":true}""".toByteArray()
        val online = queue[1].copy(id = "online:site:12", sourceKey = "site",
            streamUrl = api.streamUrl(base, "online:site:12", "original"))
        fun reports() = requests.filter { it.url.encodedPath.endsWith("/online/progress") }
        val looper = shadowOf(Looper.getMainLooper())
        phone.playQueue(listOf(online))
        player.running = false
        player.at = 37_000L
        looper.idleFor(Duration.ofSeconds(6))
        assertTrue(reports().isEmpty())
        player.running = true
        withTimeout(5_000L) {
            while (reports().isEmpty()) {
                looper.idleFor(Duration.ofMillis(100))
                delay(5)
            }
        }
        val req = reports().single()
        assertEquals("PUT", req.method)
        assertEquals("Bearer " + config.deviceToken, req.header("Authorization"))
        val buffer = okio.Buffer()
        req.body!!.writeTo(buffer)
        val sample = JSONObject(buffer.readUtf8())
        assertEquals("site:12", sample.getString("online"))
        assertEquals(37_000L, sample.getLong("position_ms"))
        assertEquals(phone.occurrence, sample.getLong("play"))
        player.at += 7_000L
        looper.idleFor(Duration.ofSeconds(7))
        assertEquals(1, reports().size)
    }

    @Test fun libraryCodecPreferenceDoesNotRewriteOnlineHintsOrCustomStreams() = withPlayer { phone, player ->
        AppPreferences(context).saveWebCodec("aac")
        val online = queue[1].copy(id = "online:site:12", sourceKey = "site", qualityLabel = "WMA",
            streamUrl = api.streamUrl(base, "online:site:12", "original", "灯塔", "雾港乐队"))
        phone.playQueue(listOf(online))
        val uri = checkNotNull(player.item.localConfiguration).uri
        assertEquals("灯塔", uri.getQueryParameter("title"))
        assertEquals("雾港乐队", uri.getQueryParameter("artist"))
        assertNull(uri.getQueryParameter("codec"))
        assertNull(uri.getQueryParameter("wma"))
        val custom = queue[1].copy(streamUrl = base + "/custom/12")
        phone.playQueue(listOf(custom))
        assertEquals(custom.streamUrl, player.item.localConfiguration?.uri.toString())
        assertNull(repo.preloadKey(custom, "320", phone.listening.partition, "aac"))
    }

    @Test fun preferencesAndSystemRestrictionsAreIndependentOfTheBufferChoice() {
        val prefs = AppPreferences(context)
        val initial = prefs.loadPreloadSettings()
        assertEquals(PreloadSettings(PreloadNetwork.Unmetered, false, 64), initial)
        assertFalse(initial.allows(PreloadAccess.Unknown, QualityTier.Standard192, false))
        assertFalse(initial.allows(PreloadAccess.Metered, QualityTier.Standard192, false))
        assertTrue(initial.allows(PreloadAccess.Unmetered, QualityTier.Original, true))
        val all = PreloadSettings(PreloadNetwork.All, true, 128)
        prefs.savePreloadSettings(all)
        assertEquals(all, AppPreferences(context).loadPreloadSettings())
        assertTrue(all.allows(PreloadAccess.Unknown, QualityTier.High320, true))
        assertFalse(all.allows(PreloadAccess.Unknown, QualityTier.High320, true, losslessResponse = true))
        assertTrue(all.allows(PreloadAccess.Metered, QualityTier.High320, false, losslessResponse = true))
        assertFalse(all.allows(PreloadAccess.Blocked, QualityTier.High320, false))
        assertFalse(all.allows(PreloadAccess.Metered, QualityTier.Original, true))
        assertTrue(all.allows(PreloadAccess.Metered, QualityTier.Original, false))
        assertFalse(all.copy(network = PreloadNetwork.Off).allows(PreloadAccess.Unmetered, QualityTier.High320, false))
    }

    // 等本次时钟触发的工作结束，包含未发出请求或没有发布文件的情况。
    private suspend fun NextAudio.tickAndWait(parent: Job, position: Long) {
        val existing = parent.children.toSet()
        tick(position, 60_000L - position, 40_000L)
        withTimeout(5_000L) { parent.children.filterNot { it in existing }.toList().joinAll() }
    }

    @Test fun wmaUsesTheMp3NetworkPolicyAndStillNeedsMobileDataPermission() = runBlocking {
        val parent = Job()
        val scope = CoroutineScope(parent + Dispatchers.Main.immediate)
        val audio = NextAudio(scope, store, cache, AppPreferences(context), { repo }, { "demo:1" }, MutableStateFlow(0L)) {
            PreloadAccess.Metered
        }
        try {
            val song = wmaTrack().copy(streamUrl = null)
            store.setQualityTier(wmaCompatibilityTier, false)
            store.setQueue(listOf(queue.first(), song))
            audio.tickAndWait(parent, 0)
            audio.tickAndWait(parent, 5_000)
            assertTrue(requests.isEmpty())
            audio.update(PreloadSettings(network = PreloadNetwork.All))
            audio.tickAndWait(parent, 10_000)
            audio.tickAndWait(parent, 15_000)
            assertEquals("mp3", requests.single().url.queryParameter("wma"))
            assertEquals("abcdef", audio.startPlayback(song, wmaCompatibilityTier.key)?.readText())
        } finally { scope.cancel() }
    }

    @Test fun meteredLosslessFallbackIsNotRetriedAndSuccessfulTranscodesStillPreload() = runBlocking {
        val parent = Job()
        val scope = CoroutineScope(parent + Dispatchers.Main.immediate)
        var access = PreloadAccess.Metered
        val audio = NextAudio(scope, store, cache, AppPreferences(context), { repo }, { "demo:1" }, MutableStateFlow(0L)) { access }
        try {
            store.setQueue(queue)
            audio.update(PreloadSettings(network = PreloadNetwork.All))
            responseType = "audio/flac"
            audio.tickAndWait(parent, 0)
            audio.tickAndWait(parent, 5_000)
            audio.tickAndWait(parent, 10_000)
            assertEquals("320", requests.single().url.queryParameter("quality"))
            assertEquals(PreloadUsage(), audio.usage.value)

            for (type in listOf("audio/mp4", "audio/mpeg", "audio/flac")) {
                if (type == "audio/flac") access = PreloadAccess.Unmetered
                responseType = type
                audio.startPlayback(queue.first(), "320")
                audio.tickAndWait(parent, 0)
                audio.tickAndWait(parent, 5_000)
                assertEquals("abcdef", audio.startPlayback(queue[1], "320")?.readText())
            }
        } finally { scope.cancel() }
    }

    @Test fun nextSongCanPreloadAfterYieldingBeforeTheFirstRequest() = runBlocking {
        val parent = Job()
        val scope = CoroutineScope(parent + Dispatchers.Main.immediate)
        val started = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val entries = InMemoryCacheIndexStore()
        val index = object : CacheIndexStore by entries {
            override fun get(trackId: String, quality: String): AudioCacheEntry? {
                // 手动下载已占用通道，还在查本地文件，尚未报告进度。
                if (trackId == "13") {
                    started.countDown()
                    check(finish.await(5, TimeUnit.SECONDS))
                }
                return entries.get(trackId, quality)
            }
        }
        val files = AudioCacheManager(File(context.cacheDir, "busy"), index, http)
        val audio = NextAudio(scope, store, files, AppPreferences(context), { repo }, { "demo:1" }, MutableStateFlow(0L)) {
            PreloadAccess.Unmetered
        }
        try {
            store.setQueue(queue)
            audio.tickAndWait(parent, 0)
            val manual = async(Dispatchers.IO) {
                files.downloadTrack("13", api.downloadUrl(base, "13", "192"), "192").getOrThrow()
            }
            try {
                assertTrue(started.await(5, TimeUnit.SECONDS))
                audio.tickAndWait(parent, 5_000)
                assertTrue(requests.isEmpty())
            } finally { finish.countDown() }
            manual.await()
            audio.tickAndWait(parent, 10_000)
            audio.tickAndWait(parent, 15_000)
            assertEquals(listOf("13", "12"), requests.map { it.url.pathSegments.last() })
            assertEquals("abcdef", audio.startPlayback(queue[1], "320")?.readText())
            assertEquals(setOf("13"), files.getPinnedTrackIds())
        } finally { scope.cancel() }
    }

    @Test fun changingTheBufferProfileChangesTheCurrentPlayersLoadingDecision() {
        var weak = false
        val control = AudioLoadControl { weak }
        val id = PlayerId.UNSET
        val timeline = SinglePeriodTimeline(200_000_000, true, false, false, null, MediaItem.fromUri(base))
        val period = MediaSource.MediaPeriodId(timeline.getUidOfPeriod(0))
        fun loading(bufferUs: Long) = control.shouldContinueLoading(LoadControl.Parameters(
            id, timeline, period, 0, bufferUs, 1f, true, false, C.TIME_UNSET, C.TIME_UNSET))
        control.onPrepared(id)
        try {
            assertFalse(loading(55_000_000L))
            weak = true
            assertTrue(loading(55_000_000L))
            assertFalse(loading(91_000_000L))
            weak = false
            assertFalse(loading(55_000_000L))
        } finally {
            control.onReleased(id)
        }
    }

    @Test fun preloadRequiresAnAuthorizedLibrarySourceAndPreservesTheStreamCodec() {
        val track = queue[1]
        fun keyFor(song: Track) = repo.preloadKey(song, "320", "demo:1", "aac")
        assertNull(repo.preloadKey(track, "320", "", "aac"))
        assertNull(repo.preloadKey(track, "320", "other:1", "aac"))
        assertNull(keyFor(track.copy(restricted = true)))
        assertNull(keyFor(track.copy(dead = "expired")))
        assertNull(keyFor(track.copy(sourceKey = "online")))
        assertNull(keyFor(track.copy(id = "online:site:12")))
        assertNull(keyFor(track.copy(streamUrl = api.streamUrl(base, "13", "320"))))
        assertNull(keyFor(track.copy(streamUrl = api.streamUrl("http://127.0.0.1:2", "12", "320"))))
        val key = checkNotNull(keyFor(track.copy(streamUrl = track.streamUrl + "&codec=aac")))
        val request = checkNotNull(repo.preloadRequest(key))
        assertEquals("aac", request.url.queryParameter("codec"))
        assertEquals("320", request.url.queryParameter("quality"))
        assertEquals("/music/api/client/v1/download/12", request.url.encodedPath)
        val confirmed = route
        route = confirmed.copy(serverId = "")
        assertNull(repo.preloadRequest(key))
        route = confirmed.copy(kind = RouteKind.Wan)
        assertNull(repo.preloadRequest(key))
        route = confirmed.copy(serverId = "changed")
        assertNull(repo.preloadRequest(key))
        assertNull(keyFor(track))
    }

    @Suppress("DEPRECATION")
    @Test fun clockPreparesOnlyNextAndRealSelectionAndSeeksUseItsBytesAfterNetworkLoss() = runBlocking {
        AppPreferences(context).saveWebCodec("aac")
        val cm = checkNotNull(context.getSystemService(ConnectivityManager::class.java))
        shadowOf(cm).setRestrictBackgroundStatus(ConnectivityManager.RESTRICT_BACKGROUND_STATUS_DISABLED)
        shadowOf(cm).setActiveNetworkInfo(ShadowNetworkInfo.newInstance(NetworkInfo.DetailedState.CONNECTED,
            ConnectivityManager.TYPE_WIFI, 0, true, true))
        val phone = PlaybackController(context, store, AudioDspController(), repo, SandboxAudioGenerator(context.cacheDir), cache, http)
        val audio = checkNotNull(phone.nextAudio)
        audio.update(PreloadSettings(network = PreloadNetwork.All))
        var item = MediaItem.EMPTY
        var position = 150_000L
        var prepared = 0
        phone.attachExternalPlayer(object : ExoPlayer by ExoPlayer.Builder(context).build() {
            override fun setMediaItem(mediaItem: MediaItem) { item = mediaItem }
            override fun getCurrentMediaItem() = item
            override fun getCurrentPosition() = position
            override fun getDuration() = 200_000L
            override fun getTotalBufferedDuration() = 40_000L
            override fun isPlaying() = true
            override fun prepare() { prepared++ }
            override fun play() = Unit
        })
        try {
            phone.listening.bind(ClientMeInfo(serverId = "demo"), base) { true }
            phone.playQueue(queue)
            store.setBuffering(false)
            val main = shadowOf(Looper.getMainLooper())
            main.idleFor(Duration.ofMillis(550))
            assertTrue(requests.isEmpty())
            position += 5_000L
            main.idleFor(Duration.ofMillis(550))
            withTimeout(5_000) { audio.usage.first { !it.loading && it.waitingBytes > 0 } }
            assertEquals(1, prepared)
            assertEquals(listOf("11"), repo.playHistory.value.map { it.trackId })
            val request = requests.single()
            assertEquals("/music/api/client/v1/download/12", request.url.encodedPath)
            assertEquals("320", request.url.queryParameter("quality"))
            assertEquals("aac", request.url.queryParameter("codec"))
            assertNotNull(request.header("Authorization"))
            assertTrue(cache.getPinnedTrackIds().isEmpty())

            route = RouteStatus(RouteKind.Offline, serverId = "demo")
            audio.update(PreloadSettings(PreloadNetwork.Off))
            phone.nextTrack()
            assertEquals("12", item.mediaId)
            val local = checkNotNull(item.localConfiguration)
            assertEquals("file", local.uri.scheme)
            val sources = CacheAwareDataSourceFactory(context, http, audioCacheManager = cache)
            for (offset in listOf(0L, 3L)) {
                audio.clear()
                val source = sources.createDataSource()
                try {
                    source.open(DataSpec.Builder().setUri(local.uri).setKey(local.customCacheKey).setPosition(offset).build())
                    val result = ByteArray(3)
                    assertEquals(3, source.read(result, 0, 3))
                    assertEquals(if (offset == 0L) "abc" else "def", result.decodeToString())
                } finally { source.close() }
            }
            assertEquals(1, requests.size)
            phone.stopAndClear()
            assertEquals(PreloadUsage(), audio.usage.value)
        } finally { phone.release() }
    }

    @Test fun weakNetworkWaitsForTheCurrentLoadAndClearStaysEmpty() = runBlocking {
        val scope = CoroutineScope(Job() + Dispatchers.Main.immediate)
        val audio = NextAudio(scope, store, cache, AppPreferences(context), { repo }, { "demo:1" }, MutableStateFlow(0L)) {
            PreloadAccess.Unmetered
        }
        try {
            store.setQueue(queue)
            audio.update(PreloadSettings(weakNetwork = true))
            audio.tick(0, 90_000, 70_000)
            audio.tick(5_000, 85_000, 20_000)
            audio.tick(10_000, 80_000, 60_000)
            audio.tick(15_000, 75_000, 60_000, loading = true)
            assertTrue(requests.isEmpty())
            audio.tick(20_000, 70_000, 60_000)
            withTimeout(5_000) { audio.usage.first { !it.loading && it.waitingBytes > 0 } }
            assertEquals(1, requests.size)
            audio.clear()
            audio.tick(25_000, 65_000, 60_000)
            audio.tick(30_000, 60_000, 60_000)
            assertEquals(PreloadUsage(), audio.usage.value)
            assertEquals(1, requests.size)
        } finally { scope.cancel() }
    }

    @Test fun interruptionDuringReadCannotRepublishOrShowAPlaybackError() = runBlocking {
        val scope = CoroutineScope(Job() + Dispatchers.Main.immediate)
        val deadline = MutableStateFlow(0L)
        val audio = NextAudio(scope, store, cache, AppPreferences(context), { repo }, { "demo:1" }, deadline) {
            PreloadAccess.Unmetered
        }
        val changes: List<() -> Unit> = listOf(
            { store.beginScrub(5_000) }, { store.setBuffering(true) }, { store.setOptimisticPlaying(false) },
            { store.setPlayMode(PlayMode.RepeatOne) }, { store.moveQueueItem(2, 1) },
            { store.setOutputTarget("tv") }, { store.setQualityTier(QualityTier.Saver128, false) },
            { deadline.value = System.currentTimeMillis() + 1_000L },
            { audio.tick(8_000, 34_000, 1_000) }, { audio.clear() },
            { audio.update(PreloadSettings(PreloadNetwork.Off)) },
            { route = RouteStatus(RouteKind.Offline) }, { repo.clearLocalMirrorAndCaches() },
        )
        try {
            for ((index, change) in changes.withIndex()) {
                val started = CountDownLatch(1)
                val finish = CountDownLatch(1)
                reply = { started.countDown(); check(finish.await(5, TimeUnit.SECONDS)) }
                deadline.value = 0L
                route = RouteStatus(RouteKind.Lan, base, serverId = "demo")
                store.setOutputTarget("local")
                store.setQueue(queue)
                store.setBuffering(false)
                store.setQualityTier(QualityTier.High320, false)
                store.setPlayMode(PlayMode.Sequential)
                audio.startPlayback(queue.first(), "320")
                audio.update(PreloadSettings())
                audio.tick(0, 50_000, 40_000)
                audio.tick(5_000, 45_000, 35_000)
                try {
                    assertTrue("change $index", started.await(5, TimeUnit.SECONDS))
                    change()
                } finally { finish.countDown() }
                withTimeout(5_000) { audio.usage.first { !it.loading } }
                assertEquals("change $index", PreloadUsage(), audio.usage.value)
                assertNull(store.state.value.notice)
            }
        } finally { scope.cancel() }
    }
}
