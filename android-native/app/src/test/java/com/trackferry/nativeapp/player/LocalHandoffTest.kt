package com.trackferry.nativeapp.player

import android.app.Application
import android.content.ComponentName
import android.os.Bundle
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.SilenceMediaSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.session.MediaSession
import androidx.test.core.app.ApplicationProvider
import com.trackferry.nativeapp.TrackFerryApp
import com.trackferry.nativeapp.core.TfCoreBridge
import com.trackferry.nativeapp.data.AudioCacheManager
import com.trackferry.nativeapp.data.InMemoryCacheIndexStore
import com.trackferry.nativeapp.data.NetworkRepository
import com.trackferry.nativeapp.data.SandboxAudioGenerator
import com.trackferry.nativeapp.model.ClientMeInfo
import com.trackferry.nativeapp.model.OutputKind
import com.trackferry.nativeapp.model.OutputTarget
import com.trackferry.nativeapp.model.PlayMode
import com.trackferry.nativeapp.model.RouteKind
import com.trackferry.nativeapp.model.RouteStatus
import com.trackferry.nativeapp.model.ServerConfig
import com.trackferry.nativeapp.network.ClientApiService
import com.trackferry.nativeapp.network.RouteSelector
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.net.ConnectException
import java.time.Duration
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch

@androidx.annotation.OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class LocalHandoffTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val me = ClientMeInfo(serverId = "demo")
    private val base = "http://127.0.0.1:1"
    @Volatile private var route = RouteStatus(RouteKind.Lan, base, serverId = "demo")
    private val writes = ConcurrentLinkedQueue<JSONObject>()
    private val handoffs = ConcurrentLinkedQueue<JSONObject>()
    private val speakerPauses = ConcurrentLinkedQueue<Long>()
    @Volatile private var failure: ((JSONObject) -> Pair<Int, String>?)? = null
    @Volatile private var receipt = """{"confirmed":true,"run_id":77,"command":{"id":"load1"}}"""
    @Volatile private var tvPhase = "playing"
    /** 关着时 missing 一直取不到流，打开才报错。 */
    @Volatile private var fetching = CountDownLatch(0)
    /** 关着时 POST handoff 暂停等待，模拟目标音箱/电视确认过程。 */
    @Volatile private var handoffGate = CountDownLatch(0)
    @Volatile private var handoffSent = CountDownLatch(0)
    @Volatile private var controlStatus: (JSONObject) -> Int = { 200 }
    @Volatile private var sourcePauseStatus: () -> Int = { 200 }
    private val api = ClientApiService(OkHttpClient.Builder().addInterceptor { chain ->
        var status = 200
        val body = when (chain.request().url.pathSegments.last()) {
            "outputs" -> """{"tvs":[{"id":"tv","online":true},{"id":"cast","online":true,"kind":"dlna"}],"speakers":[{"id":"speaker","online":true}]}"""
            "commands", "progress", "control" -> {
                if (chain.request().method == "GET") """{"state":"playing"}""" else {
                    val buffer = Buffer().also { chain.request().body!!.writeTo(it) }
                    val command = JSONObject(buffer.readUtf8())
                    writes.add(command)
                    status = controlStatus(command)
                    if (command.optString("action") == "load") receipt else """{"confirmed":true}"""
                }
            }
            "pause" -> {
                val buffer = Buffer().also { chain.request().body!!.writeTo(it) }
                speakerPauses.add(JSONObject(buffer.readUtf8()).optLong("run_id"))
                status = sourcePauseStatus()
                """{"confirmed":true}"""
            }
            "play-sessions" -> {
                val body = JSONObject(Buffer().also { chain.request().body!!.writeTo(it) }.readUtf8())
                val count = body.getJSONObject("source").getJSONArray("songs").length()
                """{"id":"q","index":${body.getInt("start")},"total":$count,"at":0}"""
            }
            "snapshot" -> """{"playback":{"count":2,"index":0,"position_ms":81000,"phase":"$tvPhase",
                "mode":"loop","playlist_id":"tv-list","revision":"r"},
                "items":[{"id":99,"duration_ms":180000},{"id":98,"duration_ms":180000}]}"""
            "handoff" -> {
                if (chain.request().method == "GET") """{"run_id":5,"index":0,"position_ms":81000,"mode":"loop",
                    "items":[{"id":99},{"id":98}],"tracks":[{"id":99,"duration_ms":180000},{"id":98,"duration_ms":180000}]}"""
                else {
                    val buffer = Buffer().also { chain.request().body!!.writeTo(it) }
                    val sent = JSONObject(buffer.readUtf8())
                    handoffs.add(sent)
                    handoffSent.countDown()
                    handoffGate.await()
                    failure?.invoke(sent)?.let { status = it.first; it.second } ?: receipt
                }
            }
            else -> """{"confirmed":true}"""
        }
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(status).message("OK")
            .body(body.toResponseBody()).build()
    }.build())
    // 不启动后台实时流，电视快照和命令全部在本地应答。
    private val repository = NetworkRepository(context, api, RouteSelector(api),
        { ServerConfig(lanUrl = base, deviceToken = "demo", serverId = "demo") },
        { route }, scope = CoroutineScope(Job().apply { cancel() }))

    private fun controller() = PlaybackController(context, PlaybackStore(), AudioDspController(), repository,
        SandboxAudioGenerator(context.cacheDir))

    // 静音源由 ExoPlayer 自己计时，保留真实的准备、播完、清空和错误回调。
    private fun player(): ExoPlayer {
        shadowOf(context).declareComponentUnbindable(ComponentName(context, TrackFerryPlaybackService::class.java))
        val offline = OkHttpClient.Builder().addInterceptor { fetching.await(); throw ConnectException() }.build()
        val network = DefaultMediaSourceFactory(OkHttpDataSource.Factory(offline))
            .setLoadErrorHandlingPolicy(DefaultLoadErrorHandlingPolicy(0))
        val sources = object : MediaSource.Factory by network {
            override fun createMediaSource(mediaItem: MediaItem): MediaSource {
                if (mediaItem.localConfiguration?.uri?.lastPathSegment == "missing") return network.createMediaSource(mediaItem)
                val short = mediaItem.localConfiguration?.uri?.lastPathSegment == "short"
                return SilenceMediaSource(if (short) 10_000_000L else 200_000_000L).apply { updateMediaItem(mediaItem) }
            }
        }
        return ExoPlayer.Builder(context).setMediaSourceFactory(sources).build().apply {
            trackSelectionParameters = trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true).build()
        }
    }

    private suspend fun waitForPlayer(done: () -> Boolean) = withTimeout(5_000L) {
        while (!done()) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10))
            delay(2)
        }
    }

    private fun withSession(test: suspend (PlaybackController, Player) -> Unit) = runBlocking {
        val app = context as TrackFerryApp
        val original = app.playbackController
        val phone = PlaybackController(app, app.playbackStore, AudioDspController(), repository,
            SandboxAudioGenerator(app.cacheDir))
        phone.attachExternalPlayer(player())
        val field = TrackFerryApp::class.java.getDeclaredField("playbackController").apply { isAccessible = true }
        field.set(app, phone)
        val service = Robolectric.buildService(TrackFerryPlaybackService::class.java).create()
        try {
            val info = MediaSession.ControllerInfo.createTestOnlyControllerInfo(app.packageName, 1, 1, 1, 1, true, Bundle.EMPTY, false)
            test(phone, service.get().onGetSession(info)!!.player)
        } finally {
            service.destroy()
            field.set(app, original)
            phone.release()
        }
    }

    @Test fun manualPauseJustBeforeMedia3AutoClaimResumesTheNewSong() = runBlocking {
        val cache = AudioCacheManager(context.cacheDir, InMemoryCacheIndexStore(), OkHttpClient())
        val phone = PlaybackController(context, PlaybackStore(), AudioDspController(), repository,
            SandboxAudioGenerator(context.cacheDir), cache)
        val exo = player()
        var crossed = false
        exo.addListener(object : Player.Listener {
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) {
                    phone.pauseFromSession()
                    crossed = true
                }
            }
        })
        phone.attachExternalPlayer(exo)
        try {
            phone.listening.bind(me, base) { true }
            cache.putLocalFile("12", byteArrayOf(1, 2, 3), isPinned = true)
            val songs = listOf("11", "12", "13").map { id ->
                FakeMvHost.track(id).copy(streamUrl = api.streamUrl(base, id, "original"))
            }
            phone.playQueue(songs, startFromMs = 160_000L)
            waitForPlayer { exo.isPlaying && exo.mediaItemCount == 2 }
            exo.seekTo(199_850)
            waitForPlayer { crossed && !exo.isPlaying }
            assertFalse(phone.store.state.value.isPlaying)
            assertEquals(listOf("11"), repository.playHistory.value.map { it.trackId })
            phone.playFromSession()
            waitForPlayer { exo.isPlaying }
            assertEquals("12", exo.currentMediaItem?.mediaId)
            assertEquals(1, phone.store.state.value.currentIndex)
            assertEquals(listOf("12", "11"), repository.playHistory.value.map { it.trackId })
        } finally { phone.release() }
    }

    @Test fun revokedItemOnMedia3StaysSilentUntilTheReplacementIsReady() = runBlocking {
        val cache = AudioCacheManager(context.cacheDir, InMemoryCacheIndexStore(), OkHttpClient())
        val phone = PlaybackController(context, PlaybackStore(), AudioDspController(), repository,
            SandboxAudioGenerator(context.cacheDir), cache)
        val exo = player()
        var crossed = false
        val heard = mutableListOf<String?>()
        // 监听器按登记顺序接收 AUTO。故意在控制器认领之前改队列，复现播放线程已越过接缝的窗口。
        exo.addListener(object : Player.Listener {
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                if (reason != Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) return
                crossed = true
                repository.updateSimulation { it.copy(slowNetworkMs = 2_000L) }
                phone.store.moveQueueItem(2, 1)
            }
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (crossed && isPlaying) heard += exo.currentMediaItem?.mediaId
            }
        })
        phone.attachExternalPlayer(exo)
        try {
            phone.listening.bind(me, base) { true }
            cache.putLocalFile("12", byteArrayOf(1, 2, 3), isPinned = true)
            val songs = listOf("11", "12", "13").map { id ->
                FakeMvHost.track(id).copy(streamUrl = api.streamUrl(base, id, "original"))
            }
            phone.playQueue(songs, startFromMs = 160_000L)
            waitForPlayer { exo.isPlaying && exo.mediaItemCount == 2 }
            exo.seekTo(199_850)
            waitForPlayer { crossed && phone.store.state.value.currentTrack?.id == "13" }
            assertFalse(exo.isPlaying)
            waitForPlayer { exo.isPlaying && exo.currentMediaItem?.mediaId == "13" }
            assertFalse("换曲后播放器回报 $heard", "11" in heard)
            assertEquals(listOf("13", "11"), repository.playHistory.value.map { it.trackId })
        } finally { phone.release() }
    }

    @Test fun actualMedia3AutoTransitionHandsOffToSpeaker() = handoffAfterTransition("speaker")
    @Test fun actualMedia3AutoTransitionHandsOffToTv() = handoffAfterTransition("tv")

    private fun handoffAfterTransition(target: String) = runBlocking {
        repository.refreshOutputs().getOrThrow()
        val cache = AudioCacheManager(context.cacheDir, InMemoryCacheIndexStore(), OkHttpClient())
        val phone = PlaybackController(context, PlaybackStore(), AudioDspController(), repository,
            SandboxAudioGenerator(context.cacheDir), cache)
        val exo = player()
        val transitions = mutableListOf<Int>()
        phone.attachExternalPlayer(exo)
        exo.addListener(object : Player.Listener {
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) { transitions.add(reason) }
        })
        try {
            phone.listening.bind(me, base) { true }
            val queue = listOf("11", "12", "13").map { id ->
                cache.putLocalFile(id, byteArrayOf(1,2,3), isPinned = true)
                FakeMvHost.track(id).copy(streamUrl = api.streamUrl(base, id, "original"))
            }
            phone.playQueue(queue, startFromMs = 160_000L, playlistId = "album")
            waitForPlayer { exo.isPlaying && exo.mediaItemCount == 2 }
            val first = phone.occurrence
            val ahead = exo.getMediaItemAt(1)
            assertEquals("12", ahead.mediaId)
            assertEquals(queue[1].title, ahead.mediaMetadata.title)
            assertEquals(listOf("11"), repository.playHistory.value.map { it.trackId })
            exo.seekTo(199_850)
            waitForPlayer { phone.occurrence != first && exo.isPlaying }
            assertEquals(1, transitions.count { it == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO })
            assertEquals(ahead.mediaId, exo.currentMediaItem?.mediaId)
            assertEquals(0, exo.currentMediaItemIndex)
            assertEquals(1, exo.mediaItemCount)
            assertEquals(1, phone.store.state.value.currentIndex)
            assertEquals("album", phone.playlist)
            assertEquals(listOf("12", "11"), repository.playHistory.value.map { it.trackId })
            phone.seekTo(8_000)
            waitForPlayer { exo.isPlaying && exo.currentPosition >= 8_000 }
            val move = async { phone.switchOutputTo(target) }
            waitForPlayer { move.isCompleted }
            assertTrue(move.await().isSuccess)
            val sent = handoffs.single()
            assertEquals(1, sent.getInt("index"))
            assertEquals(12, sent.getJSONArray("items").getJSONObject(1).getInt("id"))
            assertTrue(sent.getLong("position_ms") in 8_000L..10_000L)
        } finally { phone.release() }
    }

    @Test @Config(application = TrackFerryApp::class)
    fun sessionStopWhileBufferingWaitsForPlayToRestart() = withSession { phone, session ->
        phone.playQueue(listOf(FakeMvHost.track("11").copy(streamUrl = "$base/song")))
        assertEquals(Player.STATE_BUFFERING, session.playbackState)
        assertTrue(session.playWhenReady)
        session.stop()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
        assertEquals(Player.STATE_IDLE, session.playbackState)
        assertFalse(session.playWhenReady)
        assertFalse(phone.store.state.value.isPlaying)
        assertFalse(phone.store.state.value.isBuffering)

        session.play()
        waitForPlayer { session.isPlaying }
        assertEquals("11", session.currentMediaItem?.mediaId)
        assertTrue(phone.store.state.value.isPlaying)
    }

    @Test @Config(application = TrackFerryApp::class)
    fun sessionStopCancelsPendingLoadBeforePlayerStarts() = withSession { phone, session ->
        repository.updateSimulation { it.copy(slowNetworkMs = 500L) }
        phone.playQueue(listOf(FakeMvHost.track("11").copy(streamUrl = "$base/song")))
        assertTrue(phone.store.state.value.isBuffering)
        session.stop()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertEquals(0, session.mediaItemCount)
        assertFalse(phone.store.state.value.isPlaying)
        assertFalse(phone.store.state.value.isBuffering)
    }

    @Test @Config(application = TrackFerryApp::class)
    fun unplugWhileResolvingNeedsExplicitPlayAndKeepsTheSeek() = withSession { phone, session ->
        repository.updateSimulation { it.copy(slowNetworkMs = 500L) }
        phone.playQueue(listOf(FakeMvHost.track("11").copy(streamUrl = "$base/song", durationMs = 180_000L)))
        assertTrue(phone.store.state.value.isPlaying)
        assertFalse(phone.store.clock.value.isPlaying)
        session.seekTo(42_000L)
        phone.onAudioOutputRemoved()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertFalse(session.playWhenReady)
        assertFalse(phone.store.state.value.isPlaying)
        assertFalse(phone.store.state.value.isBuffering)
        assertEquals(42_000L, phone.store.currentPositionMs())

        session.play()
        session.seekTo(64_000L)
        waitForPlayer { session.isPlaying }
        assertTrue(phone.store.clock.value.isPlaying)
        assertTrue(session.currentPosition in 64_000L..66_000L)
    }

    @Test @Config(application = TrackFerryApp::class)
    fun recordingOnlyResumesTheSameUninterruptedPlayback() = withSession { phone, session ->
        phone.playQueue(listOf(FakeMvHost.track("11").copy(streamUrl = "$base/song")))
        waitForPlayer { session.isPlaying }
        val resume = checkNotNull(phone.pauseForAnnouncement())
        assertFalse(session.playWhenReady)
        resume()
        waitForPlayer { session.isPlaying }

        val unplugged = checkNotNull(phone.pauseForAnnouncement())
        phone.onAudioOutputRemoved()
        unplugged()
        assertFalse(session.playWhenReady)

        session.play()
        waitForPlayer { session.isPlaying }
        val cancelled = checkNotNull(phone.pauseForAnnouncement())
        session.pause()
        cancelled()
        assertFalse(session.playWhenReady)
    }

    @Test @Config(application = TrackFerryApp::class)
    fun indexedSessionSeekChangesTheRecoveryPosition() = withSession { phone, session ->
        phone.playQueue(listOf(FakeMvHost.track("11").copy(streamUrl = "$base/missing", durationMs = 180_000L)))
        waitForPlayer { session.playerError != null }
        session.seekTo(session.currentMediaItemIndex, 37_000L)
        phone.resumeAfterRoute()
        assertEquals(37_000L, session.currentPosition)
    }

    @Test @Config(application = TrackFerryApp::class)
    fun sessionStopLeavesSpeakerPlayingButPauseStillControlsIt() = withSession { phone, session ->
        repository.refreshOutputs().getOrThrow()
        phone.selectOutputForControl("speaker")
        waitForPlayer { phone.store.state.value.isPlaying }
        session.stop()
        assertTrue(phone.store.state.value.isPlaying)
        assertTrue(writes.isEmpty())

        session.pause()
        waitForPlayer { writes.isNotEmpty() }
        assertEquals(listOf("pause"), writes.map { it.getString("action") })
    }

    @Test @Config(application = TrackFerryApp::class)
    fun localReplayWhileViewingTvReturnsToThePhoneAndPlaysThatSong() = withSession { phone, session ->
        repository.refreshOutputs().getOrThrow()
        val store = phone.store
        store.setQueue(listOf(FakeMvHost.track("11"), FakeMvHost.track("12")), 1, false)
        phone.selectOutputForControl("tv")
        waitForPlayer { store.state.value.currentTrack?.id == "99" }
        phone.replayLocal(FakeMvHost.track("17").copy(streamUrl = "$base/replay"))
        waitForPlayer { session.isPlaying }
        assertEquals("local", store.state.value.outputTargetId)
        assertEquals("17", store.state.value.currentTrack?.id)
        assertEquals("17", session.currentMediaItem?.mediaId)
        assertTrue(store.state.value.queue.none { it.id == "11" || it.id == "12" })
        phone.togglePlayPause()
        waitForPlayer { !session.playWhenReady }
        assertFalse(store.state.value.isPlaying)

        phone.selectOutputForControl("tv")
        waitForPlayer { store.state.value.currentTrack?.id == "99" }
        phone.replayLocal(FakeMvHost.track("18").copy(streamUrl = "$base/missing"))
        waitForPlayer { session.playerError != null }
        phone.routeStillLost() // 重新选线路后仍连不上
        waitForPlayer { store.state.value.notice?.failed == true }
        assertEquals("local", store.state.value.outputTargetId)
        assertEquals("18", store.state.value.currentTrack?.id)
        assertFalse(store.state.value.isPlaying)
        assertFalse(store.state.value.isBuffering)
        assertTrue(writes.isEmpty() && handoffs.isEmpty())
    }

    @Test fun removingCurrentReloadsItsSuccessorAndPreservesPause() = runBlocking {
        val phone = controller()
        val exo = player()
        phone.attachExternalPlayer(exo)
        try {
            val songs = (11..14).map { FakeMvHost.track(it.toString()).copy(streamUrl = "$base/song") }
            phone.playQueue(songs, startFromMs = 23_000L)
            waitForPlayer { exo.isPlaying }
            phone.removeQueueItem(0)
            assertEquals("12", exo.currentMediaItem?.mediaId)
            waitForPlayer { exo.isPlaying }
            phone.pauseFromSession()
            phone.seekTo(12_000L)
            phone.removeQueueItem(2)
            assertEquals(12_000L, exo.currentPosition)
            phone.removeQueueItem(0)
            assertEquals("13", exo.currentMediaItem?.mediaId)
            assertEquals(0L, exo.currentPosition)
            assertEquals(0L, phone.store.currentPositionMs())
            assertFalse(exo.playWhenReady)
        } finally { phone.release() }
    }

    @Test fun newRouteRetriesInterruptedPlaybackUnlessPaused() = runBlocking {
        val phone = controller()
        val exo = player()
        phone.attachExternalPlayer(exo)
        try {
            phone.playQueue(listOf(FakeMvHost.track("11").copy(streamUrl = "$base/missing")), startFromMs = 23_000L)
            waitForPlayer { exo.playerError != null }
            assertFalse(phone.store.state.value.isPlaying)
            phone.resumeAfterRoute()
            assertEquals(Player.STATE_BUFFERING, exo.playbackState)
            assertEquals(23_000L, exo.currentPosition)
            waitForPlayer { exo.playerError != null }
            phone.pauseFromSession()
            phone.resumeAfterRoute()
            assertEquals(Player.STATE_IDLE, exo.playbackState)
            assertFalse(exo.playWhenReady)
        } finally { phone.release() }
    }

    @Test fun waitingRecoveryUpdatesSeekPositionAndStopsAtEndOfQueue() = runBlocking {
        val phone = controller()
        val exo = player()
        phone.attachExternalPlayer(exo)
        try {
            phone.store.setPlayMode(PlayMode.Sequential)
            phone.playQueue(listOf(FakeMvHost.track("11").copy(streamUrl = "$base/missing")), startFromMs = 23_000L)
            waitForPlayer { exo.playerError != null }
            assertFalse(phone.store.state.value.isPlaying)

            // 拖进度和按上一首回开头不撤销续播，续播从新位置开始
            phone.seekTo(45_000L)
            phone.resumeAfterRoute()
            assertEquals(Player.STATE_BUFFERING, exo.playbackState)
            assertEquals(45_000L, exo.currentPosition)
            waitForPlayer { exo.playerError != null }

            phone.prevTrack()
            phone.resumeAfterRoute()
            assertEquals(Player.STATE_BUFFERING, exo.playbackState)
            assertEquals(0L, exo.currentPosition)
            waitForPlayer { exo.playerError != null }

            // 顺序播放无下一首时按下一首停下，线路恢复后不再自动出声
            phone.nextTrack()
            phone.resumeAfterRoute()
            assertEquals(Player.STATE_IDLE, exo.playbackState)
            assertFalse(exo.playWhenReady)
            assertFalse(phone.store.state.value.isBuffering)
        } finally { phone.release() }
    }

    @Test fun stopLocalAndAudioRemovalCancelPendingRecovery() = runBlocking {
        val phone = controller()
        val exo = player()
        phone.attachExternalPlayer(exo)
        try {
            val missing = FakeMvHost.track("11").copy(streamUrl = "$base/missing")
            phone.playQueue(listOf(missing), startFromMs = 15_000L)
            waitForPlayer { exo.playerError != null }
            // 队列页本机停止分支（等待时 isPlaying 为 false）：必须撤销续播并归零
            phone.stopLocalPlayback()
            assertEquals(0L, phone.store.currentPositionMs())
            phone.resumeAfterRoute()
            assertEquals(Player.STATE_IDLE, exo.playbackState)
            assertFalse(exo.playWhenReady)
            assertFalse(phone.store.state.value.isBuffering)

            // 等待续播期间耳机/蓝牙断开：撤销续播，线路恢复后不再外放
            phone.playQueue(listOf(missing), startFromMs = 15_000L)
            waitForPlayer { exo.playerError != null }
            phone.onAudioOutputRemoved()
            phone.resumeAfterRoute()
            assertEquals(Player.STATE_IDLE, exo.playbackState)
            assertFalse(exo.playWhenReady)
            assertFalse(phone.store.state.value.isBuffering)
        } finally { phone.release() }
    }

    @Test fun failedNextAfterSessionPauseReleasesTheOldTitle() = failedSkip("next")
    @Test fun failedPreviousAfterButtonPauseReleasesTheOldTitle() = failedSkip("previous")
    @Test fun lateSkipFailureLeavesTheNewSkipBuffering() = failedSkip("next", repeat = true)

    private fun failedSkip(action: String, repeat: Boolean = false) = runBlocking {
        repository.refreshOutputs().getOrThrow()
        val phone = controller()
        val gate = CountDownLatch(1)
        controlStatus = { command ->
            if (command.optString("action") == action) {
                gate.await()
                409
            } else 200
        }
        try {
            phone.selectOutputForControl("speaker")
            waitForPlayer { phone.store.state.value.isPlaying }
            val track = FakeMvHost.track()
            phone.store.setQueue(listOf(track))
            // 等到旧回调确实处理完再断言，避免仅等到假网络返回。
            val scope = PlaybackController::class.java.getDeclaredField("scope").apply { isAccessible = true }
                .get(phone) as CoroutineScope
            val parent = checkNotNull(scope.coroutineContext[Job])
            val before = parent.children.toSet()
            if (action == "next") phone.nextTrack() else phone.prevTrack()
            val skip = parent.children.filterNot { it in before }.toList()
            assertTrue(skip.isNotEmpty())
            waitForPlayer { writes.any { it.optString("action") == action } }
            if (repeat) phone.prevTrack()
            if (action == "next") phone.pauseFromSession() else phone.togglePlayPause()
            waitForPlayer { writes.any { it.optString("action") == "pause" } }
            gate.countDown()
            waitForPlayer { skip.all { it.isCompleted } }
            assertEquals(repeat, phone.store.state.value.isBuffering)
            assertFalse(phone.store.state.value.isPlaying)
            assertEquals(null, phone.store.state.value.notice)
            repository.liveClient.handleEvent("flow", """{"id":1,"device_id":"speaker",
                "run":{"song":{"title":"${track.title}"}},"player":{"phase":"paused","elapsed":12000}}""")
            if (!repeat) waitForPlayer { phone.store.currentPositionMs() == 12_000L }
            else assertTrue(phone.store.state.value.isBuffering)
        } finally {
            gate.countDown()
            phone.release()
        }
    }

    @Test fun failedSourcePauseRollsBackTheConfirmedTvTransfer() = runBlocking {
        repository.refreshOutputs().getOrThrow()
        val phone = controller()
        sourcePauseStatus = { 409 }
        try {
            phone.selectOutputForControl("speaker")
            val move = async { phone.switchOutputTo("tv") }
            waitForPlayer { move.isCompleted }
            assertTrue(move.await().isFailure)
            assertEquals("speaker", phone.store.state.value.outputTargetId)
            assertEquals("load1", writes.single { it.optString("action") == "pause" }.getString("load_id"))
        } finally { phone.release() }
    }

    @Test fun cancelledTvTransferOnlyUndoesTheLoadItConfirmed() = staleTvTransfer("account")
    @Test fun pausedDuringTvTransfer() = staleTvTransfer("pause")
    @Test fun nextDuringTvTransfer() = staleTvTransfer("next")
    @Test fun cancelledCallerDuringTvTransfer() = staleTvTransfer("cancel")

    private fun staleTvTransfer(action: String) = runBlocking {
        repository.refreshOutputs().getOrThrow()
        val phone = controller()
        val exo = player()
        phone.attachExternalPlayer(exo)
        handoffSent = CountDownLatch(1)
        handoffGate = CountDownLatch(1)
        try {
            phone.playQueue(listOf(FakeMvHost.track("11").copy(streamUrl = "$base/song"),
                FakeMvHost.track("12").copy(streamUrl = "$base/other")))
            waitForPlayer { exo.isPlaying }
            val move = async { phone.switchOutputTo("tv") }
            waitForPlayer { handoffSent.count == 0L }
            when (action) {
                "account" -> phone.forceLocalExperience()
                "pause" -> phone.pauseFromSession()
                "next" -> phone.nextTrack()
                "cancel" -> move.cancel()
            }
            handoffGate.countDown()
            waitForPlayer { move.isCompleted && writes.any { it.optString("action") == "pause" } }
            if (action != "cancel") assertTrue(move.await().isFailure)
            assertEquals("local", phone.store.state.value.outputTargetId)
            assertEquals(if (action == "next") "12" else "11", phone.store.state.value.currentTrack?.id)
            assertEquals(action != "pause", exo.playWhenReady)
            assertEquals("load1", writes.single { it.optString("action") == "pause" }.getString("load_id"))
        } finally {
            handoffGate.countDown()
            phone.release()
            exo.release()
        }
    }

    @Test fun staleSpeakerReceiptCannotPauseAnotherRun() = staleReceipt("speaker")
    @Test fun staleCastReceiptCannotPauseAnotherLoad() = staleReceipt("cast")
    @Test fun legacySpeakerWithoutRunDoesNotGetAnUnconditionalPause() = staleReceipt("speaker", true)
    @Test fun legacyCastWithoutLoadDoesNotGetAnUnconditionalPause() = staleReceipt("cast", true)

    private fun staleReceipt(target: String, legacy: Boolean = false) = runBlocking {
        repository.refreshOutputs().getOrThrow()
        val phone = controller()
        val exo = player()
        phone.attachExternalPlayer(exo)
        if (legacy) receipt = """{"confirmed":true}"""
        handoffSent = CountDownLatch(1)
        handoffGate = CountDownLatch(1)
        try {
            phone.playQueue(listOf(FakeMvHost.track("11").copy(streamUrl = "$base/song")))
            waitForPlayer { exo.isPlaying }
            val transfer = async { phone.switchOutputTo(target) }
            waitForPlayer { handoffSent.count == 0L }
            phone.pauseFromSession()
            // 目标已换成另一轮。服务端只会拒绝有旧编号的暂停，无条件暂停会误伤新歌。
            var newSongPlaying = true
            sourcePauseStatus = {
                if (speakerPauses.last() == 77L) 409 else { newSongPlaying = false; 200 }
            }
            controlStatus = {
                if (it.optString("load_id") == "load1") 409 else { newSongPlaying = false; 200 }
            }
            handoffGate.countDown()
            waitForPlayer { transfer.isCompleted }
            assertTrue(transfer.await().isFailure)
            assertTrue("其他人的新歌被暂停", newSongPlaying)
            assertEquals(if (!legacy && target == "speaker") listOf(77L) else emptyList(), speakerPauses.toList())
            assertEquals(if (!legacy && target == "cast") listOf("load1") else emptyList(),
                writes.filter { it.optString("action") == "pause" }.map { it.optString("load_id") })
        } finally {
            handoffGate.countDown()
            phone.release()
        }
    }

    @Test fun legacyQueueStartRetriesOnlyRejectedItemsAndNeverRecreatesTheSession() = runBlocking {
        repository.refreshOutputs().getOrThrow()
        val short = listOf("11", "12").map { FakeMvHost.track(it) }
        val long = (1..20001).map { FakeMvHost.track("$it") }
        val old = 400 to """{"error":"bad_queue","message":"队列或进度无效"}"""
        for (id in listOf("speaker", "cast")) {
            val target = repository.outputTargets.value.first { it.id == id }
            // 1.34 先从会话读实际下标，只有直接交队列才拒绝负下标。
            failure = { if (!it.has("from") && it.optInt("index") < 0) old else null }
            handoffs.clear()
            var undo: (suspend () -> Boolean)? = null
            repository.handoffToRemote(target, short, -1, 0, onUndo = { undo = it }).getOrThrow()
            assertEquals(listOf(-1, 0), handoffs.map { it.getInt("index") })
            assertEquals(handoffs.first().put("index", 0).toString(), handoffs.last().toString())
            assertTrue(checkNotNull(undo).invoke())
            handoffs.clear()
            writes.clear()
            repository.handoffToRemote(target, long, -1, 0).getOrThrow()
            val relay = (if (id == "speaker") handoffs else writes).single()
            assertEquals("q", relay.getJSONObject("from").getString("session"))
            assertEquals(-1, relay.getInt("index"))

            for ((index, error) in listOf(-1 to old, 0 to old, -1 to (400 to """{"error":"other"}"""),
                -1 to (409 to """{"error":"cannot_push","message":"不能转码"}"""))) {
                handoffs.clear()
                failure = { error }
                val rejected = repository.handoffToRemote(target, short, index, 0)
                assertTrue(rejected.isFailure)
                assertEquals(if (index == -1 && error == old) 2 else 1, handoffs.size)
                if (error.first == 409) assertEquals("不能转码", rejected.exceptionOrNull()?.message)
            }
        }
    }

    @Test fun skippedSongsAndUndoAreReadFromTheSameConfirmation() = runBlocking {
        repository.refreshOutputs().getOrThrow()
        receipt = """{"confirmed":true,"skipped":2,"run_id":77,"command":{"id":"load1"}}"""
        for (device in listOf("speaker", "cast")) for (session in listOf(null, JSONObject().put("session", "album"))) {
            val target = repository.outputTargets.value.first { it.id == device }
            var undo: (suspend () -> Boolean)? = null
            var skipped = 0
            repository.handoffToRemote(target, listOf("11", "12", "13").map { FakeMvHost.track(it) }, 0, 0,
                from = session, onUndo = { undo = it }, onSkipped = { skipped = it }).getOrThrow()
            assertEquals(2, skipped)
            assertTrue(checkNotNull(undo).invoke())
        }
        assertEquals(listOf(77L, 77L), speakerPauses.toList())
        assertEquals(listOf("load1", "load1"), writes.filter { it.optString("action") == "pause" }.map { it.getString("load_id") })
    }

    @Test fun relayWithdrawsOnlyTheConfirmedRunOrLoad() = runBlocking {
        repository.refreshOutputs().getOrThrow()
        for (device in listOf("speaker", "cast")) {
            val target = repository.outputTargets.value.first { it.id == device }
            var undo: (suspend () -> Boolean)? = null
            repository.handoffToRemote(target, listOf(FakeMvHost.track("11")), 0, 0,
                from = JSONObject().put("session", "album"), onUndo = { undo = it }).getOrThrow()
            assertTrue(checkNotNull(undo).invoke())
        }
        assertEquals(listOf(77L), speakerPauses.toList())
        assertEquals("load1", writes.single { it.optString("action") == "pause" }.getString("load_id"))
    }

    @Test fun repeatOneRejectsThePreviousRoundsHandoffPosition() = runBlocking {
        repository.refreshOutputs().getOrThrow()
        val phone = controller()
        val exo = player()
        phone.attachExternalPlayer(exo)
        handoffSent = CountDownLatch(1)
        handoffGate = CountDownLatch(1)
        try {
            phone.playQueue(listOf(FakeMvHost.track("11").copy(streamUrl = "$base/song")), startFromMs = 60_000L)
            phone.store.setPlayMode(PlayMode.RepeatOne)
            waitForPlayer { exo.isPlaying }
            val first = phone.occurrence
            val move = async { phone.switchOutputTo("speaker") }
            waitForPlayer { handoffSent.count == 0L }
            assertTrue(handoffs.single().getLong("position_ms") >= 60_000L)
            exo.seekTo(exo.duration)
            waitForPlayer { phone.occurrence != first && exo.isPlaying }
            handoffGate.countDown()
            waitForPlayer { move.isCompleted }
            assertTrue(move.await().isFailure)
            assertEquals("local", phone.store.state.value.outputTargetId)
            assertTrue(exo.isPlaying && exo.currentPosition < 60_000L)
            assertFalse(phone.store.state.value.isBuffering)
            assertEquals(listOf(77L), speakerPauses.toList())
        } finally {
            handoffGate.countDown()
            phone.release()
        }
    }

    @Test fun naturalEndDuringSpeakerHandoff() = naturalEndWhileWaiting("speaker")
    @Test fun naturalEndDuringTvHandoff() = naturalEndWhileWaiting("tv")
    @Test fun naturalEndDuringCastHandoff() = naturalEndWhileWaiting("cast")

    private fun naturalEndWhileWaiting(target: String) = runBlocking {
        repository.refreshOutputs().getOrThrow()
        val phone = controller()
        val exo = player()
        phone.attachExternalPlayer(exo)
        handoffSent = CountDownLatch(1)
        handoffGate = CountDownLatch(1)
        try {
            phone.playQueue(listOf("11", "12").map { FakeMvHost.track(it).copy(streamUrl = "$base/song") })
            waitForPlayer { exo.isPlaying }
            val transfer = async { phone.switchOutputTo(target) }
            waitForPlayer { handoffSent.count == 0L }
            exo.seekTo(exo.duration)
            waitForPlayer { exo.currentMediaItem?.mediaId == "12" && exo.isPlaying }
            handoffGate.countDown()
            waitForPlayer { transfer.isCompleted }
            assertTrue(transfer.await().isFailure)
            assertEquals("local", phone.store.state.value.outputTargetId)
            if (target == "speaker") {
                assertEquals(listOf(77L), speakerPauses.toList())
                assertTrue(writes.isEmpty())
            } else {
                val pause = writes.single { it.optString("action") == "pause" }
                assertEquals("load1", pause.getString("load_id"))
            }
        } finally {
            handoffGate.countDown()
            phone.release()
        }
    }

    @Test fun localChangeDuringRemoteHandoffCancelsTakeoverAndPausesTarget() = runBlocking {
        repository.refreshOutputs().getOrThrow()
        val phone = controller()
        val exo = player()
        phone.attachExternalPlayer(exo)
        handoffSent = CountDownLatch(1)
        handoffGate = CountDownLatch(1)
        fetching = CountDownLatch(1)
        try {
            val first = FakeMvHost.track("11").copy(streamUrl = "$base/song")
            val second = FakeMvHost.track("12").copy(streamUrl = "$base/missing")
            phone.playQueue(listOf(first, second))
            waitForPlayer { exo.isPlaying }

            val move = async { phone.switchOutputTo("speaker") }
            waitForPlayer { handoffSent.count == 0L }
            // 等音箱确认途中切到下一首（正在缓冲取流）
            phone.nextTrack()
            waitForPlayer { exo.currentMediaItem?.mediaId == "12" }
            assertTrue(phone.store.state.value.isBuffering)

            handoffGate.countDown()
            waitForPlayer { move.isCompleted }
            assertTrue(move.await().isFailure)
            assertEquals("local", phone.store.state.value.outputTargetId)
            assertEquals("12", phone.store.state.value.currentTrack?.id)
            assertTrue("新歌加载缓冲态不能被过期接力清掉", phone.store.state.value.isBuffering)
            assertEquals(listOf(77L), speakerPauses.toList())
            assertTrue(writes.isEmpty())

            // 再测等待音箱确认途中从通知栏/耳机暂停：不切输出且让刚启动的音箱暂停
            speakerPauses.clear()
            fetching.countDown()
            phone.playQueue(listOf(first))
            waitForPlayer { exo.isPlaying }
            handoffSent = CountDownLatch(1)
            handoffGate = CountDownLatch(1)
            val pausedMove = async { phone.switchOutputTo("speaker") }
            waitForPlayer { handoffSent.count == 0L }
            phone.pauseFromSession()
            handoffGate.countDown()
            waitForPlayer { pausedMove.isCompleted }
            assertTrue(pausedMove.await().isFailure)
            assertEquals("local", phone.store.state.value.outputTargetId)
            assertFalse(phone.store.state.value.isPlaying)
            assertFalse(phone.store.state.value.isBuffering)
            assertEquals(listOf(77L), speakerPauses.toList())
            assertTrue(writes.isEmpty())
        } finally {
            handoffGate.countDown()
            fetching.countDown()
            phone.release()
        }
    }

    @Test fun localPauseKeepsSourceWarning() = sourceReply("local")
    @Test fun tvPauseKeepsSourceWarning() = sourceReply("tv")
    @Test fun reselectingOutputDiscardsOldWarning() = sourceReply("local", reselect = true)
    @Test fun lateConfirmationKeepsNewError() = sourceReply("tv", confirmed = true, newerError = true)
    @Test fun lateFailureKeepsNewError() = sourceReply("local", newerError = true)

    @Test fun sourceWarningReplacesEarlierError() = tvSourceFailure(repeatError = false)
    @Test fun sourceWarningKeepsRepeatedErrorDuringHandoff() = tvSourceFailure(repeatError = true)

    private fun tvSourceFailure(repeatError: Boolean) = runBlocking {
        repository.refreshOutputs().getOrThrow()
        val phone = controller()
        val gate = CountDownLatch(1)
        controlStatus = { gate.await(); 409 }
        try {
            phone.selectOutputForControl("tv")
            waitForPlayer { phone.store.state.value.currentTrack?.id == "99" }
            phone.store.setErrorMessage("操作失败")
            val old = checkNotNull(phone.store.state.value.notice)
            val move = async { phone.switchOutputTo("speaker") }
            waitForPlayer { writes.any { it.optString("action") == "pause" } }
            assertEquals("speaker", phone.store.state.value.outputTargetId)
            assertTrue(phone.store.state.value.notice === old)
            if (repeatError) phone.store.setErrorMessage(old.text)
            val beforeReply = phone.store.state.value.notice
            gate.countDown()
            waitForPlayer { move.isCompleted }
            assertTrue(move.await().isSuccess)
            val notice = phone.store.state.value.notice
            assertTrue(notice?.failed == true)
            assertTrue(notice !== old)
            assertEquals(repeatError, notice === beforeReply)
        } finally {
            gate.countDown()
            phone.release()
        }
    }

    private fun sourceReply(
        target: String, reselect: Boolean = false, confirmed: Boolean = false, newerError: Boolean = false,
    ) = runBlocking {
        repository.refreshOutputs().getOrThrow()
        val phone = controller()
        val exo = player()
        phone.attachExternalPlayer(exo)
        val gate = CountDownLatch(1)
        val calls = java.util.concurrent.atomic.AtomicInteger()
        sourcePauseStatus = {
            calls.incrementAndGet()
            gate.await()
            if (confirmed) 200 else 409
        }
        try {
            phone.selectOutputForControl("speaker")
            val move = async { phone.switchOutputTo(target) }
            waitForPlayer { calls.get() == 1 && phone.store.state.value.currentTrack?.id == "99" }
            assertEquals(target, phone.store.state.value.outputTargetId)
            if (reselect) {
                phone.selectOutputForControl("speaker")
                phone.selectOutputForControl(target)
            } else if (!newerError) {
                phone.pauseFromSession()
                if (target == "tv") waitForPlayer { writes.any { it.optString("action") == "pause" } }
            }
            if (newerError) phone.store.setErrorMessage("新操作失败")
            val before = phone.store.state.value.notice
            gate.countDown()
            waitForPlayer { move.isCompleted }
            assertTrue(move.await().isSuccess)
            assertEquals(1, calls.get())
            val state = phone.store.state.value
            assertEquals(target, state.outputTargetId)
            if (reselect || newerError) assertTrue(before === state.notice)
            else {
                assertFalse(state.isPlaying)
                assertFalse(state.isBuffering)
                assertFalse(exo.playWhenReady)
                assertTrue(state.notice?.failed == true)
            }
        } finally {
            gate.countDown()
            phone.release()
        }
    }

    @Test fun pausedPhoneCanMoveToTvAndStartsThere() = runBlocking {
        repository.refreshOutputs().getOrThrow()
        val phone = controller()
        try {
            phone.store.setQueue(listOf(FakeMvHost.track("11")), autoPlay = false)
            phone.store.reconcileClock(23_000L)
            val move = async { phone.switchOutputTo("tv") }
            waitForPlayer { move.isCompleted }
            assertTrue(move.await().isSuccess)
            assertEquals("tv", phone.store.state.value.outputTargetId)
            assertTrue(phone.store.state.value.isPlaying)
            assertEquals(listOf(23_000L), handoffs.map { it.getLong("position_ms") })
        } finally { phone.release() }
    }

    @Test fun pausedTvCanMoveToThePhoneAndStartsHere() = runBlocking {
        tvPhase = "paused"
        repository.refreshOutputs().getOrThrow()
        val phone = controller()
        val exo = player()
        phone.attachExternalPlayer(exo)
        try {
            phone.selectOutputForControl("tv")
            waitForPlayer { phone.store.state.value.currentTrack?.id == "99" }
            assertFalse(phone.store.state.value.isPlaying)
            val move = async { phone.switchOutputTo("local") }
            waitForPlayer { move.isCompleted }
            assertTrue(move.await().isSuccess)
            assertEquals("local", phone.store.state.value.outputTargetId)
            assertTrue(exo.isPlaying)
        } finally { phone.release() }
    }

    @Test fun pausedTvCanChangeVersion() = pausedRemoteVersion("tv", OutputKind.Tv)
    @Test fun pausedSpeakerCanChangeVersion() = pausedRemoteVersion("speaker", OutputKind.XiaoAi)

    private fun pausedRemoteVersion(id: String, kind: OutputKind) = runBlocking {
        tvPhase = "paused"
        repository.refreshOutputs().getOrThrow()
        val phone = controller()
        try {
            phone.selectOutputForControl(id)
            val base = FakeMvHost.track("99")
            phone.store.setQueue(listOf(base), autoPlay = false)
            phone.store.setErrorMessage("之前的失败")
            phone.switchVersion(base, base.copy(id = "13"), OutputTarget(id, "那台", "", kind))
            val sent = handoffs.single()
            val items = sent.getJSONArray("items")
            assertEquals(listOf(13L, 98L), List(items.length()) { items.getJSONObject(it).getLong("id") })
            assertEquals(0, sent.getInt("index"))
            assertEquals(81_000L, sent.getLong("position_ms"))
            assertEquals(null, phone.store.state.value.notice)
        } finally { phone.release() }
    }

    @Test fun pausedVersionChangePreservesPositionAndUpcomingSongs() = runBlocking {
        val phone = controller()
        val exo = player()
        phone.attachExternalPlayer(exo)
        try {
            val local = OutputTarget("local", "本机", "", OutputKind.Local)
            val first = FakeMvHost.track("11").copy(streamUrl = "$base/first")
            val second = first.copy(id = "12", streamUrl = "$base/second")
            val version = first.copy(id = "13", streamUrl = "$base/other")
            phone.playQueue(listOf(first, second), playlistId = "list")
            waitForPlayer { exo.isPlaying }
            phone.togglePlayPause()
            waitForPlayer { !exo.playWhenReady }
            phone.seekTo(23_000L)
            var restarted = false
            exo.addListener(object : Player.Listener {
                override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                    if (playWhenReady) restarted = true
                }
            })
            val switch = launch { phone.switchVersion(first, version, local) }
            waitForPlayer { switch.isCompleted }
            assertFalse(restarted)
            assertFalse(exo.isPlaying)
            assertFalse(phone.store.state.value.isPlaying)
            assertEquals("13", exo.currentMediaItem?.mediaId)
            assertEquals(23_000L, exo.currentPosition)
            assertEquals(listOf("13", "12"), phone.store.state.value.queue.map { it.id })
            assertEquals("list", phone.playlist)
        } finally { phone.release() }
    }

    /** 在放的 11 停在 23 秒附近，换成 next；during 在取流途中做，做完才让取流有结果。 */
    private fun switching(
        path: String, durationMs: Long = 180_000L,
        during: suspend (PlaybackController, ExoPlayer, Job) -> Unit = { _, _, _ -> },
        after: suspend (PlaybackController, ExoPlayer, Throwable?) -> Unit,
    ) = runBlocking {
        val phone = controller()
        val exo = player()
        phone.attachExternalPlayer(exo)
        fetching = CountDownLatch(1)
        try {
            val first = FakeMvHost.track("11").copy(streamUrl = "$base/first", durationMs = 180_000L)
            val second = first.copy(id = "12", streamUrl = "$base/second")
            phone.playQueue(listOf(first, second), startFromMs = 23_000L)
            waitForPlayer { exo.isPlaying }
            var failure: Throwable? = null
            val switch = launch {
                try {
                    phone.switchVersion(first, first.copy(id = "13", streamUrl = "$base/$path", durationMs = durationMs),
                        OutputTarget("local", "本机", "", OutputKind.Local))
                } catch (e: IllegalStateException) { if (e !is kotlinx.coroutines.CancellationException) failure = e }
            }
            waitForPlayer { exo.currentMediaItem?.mediaId == "13" }
            during(phone, exo, switch)
            fetching.countDown()
            waitForPlayer { switch.isCompleted }
            after(phone, exo, failure)
        } finally {
            fetching.countDown()
            phone.release()
        }
    }

    @Test fun failedVersionGoesBackToTheOldOneAndKeepsPlaying() = switching("missing") { phone, exo, failure ->
        assertTrue(failure != null)
        waitForPlayer { exo.isPlaying }
        assertEquals("11", exo.currentMediaItem?.mediaId)
        assertEquals(listOf("11", "12"), phone.store.state.value.queue.map { it.id })
        assertTrue(phone.store.state.value.isPlaying)
        assertTrue(exo.currentPosition in 23_000L..30_000L)
    }

    @Test fun pausingWhileFetchingKeepsAFailedVersionSilent() = switching("missing", during = { phone, exo, _ ->
        phone.togglePlayPause()
        exo.addListener(object : Player.Listener {
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) = assertFalse(playWhenReady)
        })
    }) { phone, exo, failure ->
        assertTrue(failure != null)
        waitForPlayer { exo.playbackState == Player.STATE_READY }
        assertEquals("11", exo.currentMediaItem?.mediaId)
        assertFalse(exo.playWhenReady)
        assertFalse(phone.store.state.value.isPlaying)
        assertTrue(phone.store.currentPositionMs() in 23_000L..30_000L)
    }

    @Test fun pausingWhileFetchingStillFinishesTheVersion() = switching("other", during = { phone, _, _ ->
        phone.pauseFromSession()
    }) { phone, exo, failure ->
        assertEquals(null, failure)
        assertEquals("13", exo.currentMediaItem?.mediaId)
        assertEquals(Player.STATE_READY, exo.playbackState)
        assertFalse(exo.playWhenReady)
        assertEquals("13", phone.store.state.value.currentTrack?.id)
        assertFalse(phone.store.state.value.isPlaying)
    }

    @Test fun choosingAnotherSongWhileFetchingEndsTheSwitchQuietly() = switching("missing", during = { phone, _, switch ->
        phone.selectQueueIndex(1)
        waitForPlayer { switch.isCompleted }
        phone.store.setErrorMessage("新歌自己的失败")
    }) { phone, exo, failure ->
        assertEquals(null, failure)
        waitForPlayer { exo.isPlaying }
        assertEquals("12", exo.currentMediaItem?.mediaId)
        assertEquals("新歌自己的失败", phone.store.state.value.notice?.text)
    }

    @Test fun closingTheSheetStillRecoversAndSaysSo() = switching("missing", during = { _, _, switch ->
        switch.cancel()
    }) { phone, exo, _ ->
        waitForPlayer { exo.isPlaying && phone.store.state.value.notice?.failed == true }
        assertEquals("11", exo.currentMediaItem?.mediaId)
    }

    @Test fun shorterVersionDoesNotEndAtOnce() = switching("short", durationMs = 10_000L) { phone, exo, failure ->
        assertEquals(null, failure)
        assertEquals("13", phone.store.state.value.currentTrack?.id)
        assertTrue(exo.currentPosition in 9_950L until 10_000L)
    }

    @Test fun pausedFailedSongCanStillChangeVersion() = runBlocking {
        val phone = controller()
        val exo = player()
        phone.attachExternalPlayer(exo)
        try {
            val broken = FakeMvHost.track("11").copy(streamUrl = "$base/missing")
            phone.playQueue(listOf(broken))
            waitForPlayer { exo.playerError != null }
            val switch = launch {
                phone.switchVersion(broken, broken.copy(id = "13", streamUrl = "$base/other"),
                    OutputTarget("local", "本机", "", OutputKind.Local))
            }
            waitForPlayer { switch.isCompleted }
            assertEquals("13", exo.currentMediaItem?.mediaId)
            assertEquals(Player.STATE_READY, exo.playbackState)
            assertFalse(exo.playWhenReady)
        } finally { phone.release() }
    }

    @Test fun onlyConfirmedSearchStartsEnterRecentTracks() = runBlocking {
        val phone = controller()
        val exo = player()
        phone.attachExternalPlayer(exo)
        try {
            phone.listening.bind(me, base) { true }
            val bad = FakeMvHost.track("21").copy(streamUrl = "$base/missing")
            val good = FakeMvHost.track("22").copy(streamUrl = "$base/song")
            phone.playSearch(listOf(bad), 0)
            waitForPlayer { exo.playerError != null }
            assertEquals(0L, phone.sentRevision.value)
            assertTrue(repository.playHistory.value.isEmpty())
            phone.playSearch(listOf(good), 0)
            waitForPlayer { exo.isPlaying && phone.sentRevision.value == 1L }
            phone.pauseFromSession()
            phone.playFromSession()
            waitForPlayer { exo.isPlaying }
            assertEquals(1L, phone.sentRevision.value)
            assertEquals(listOf("22"), repository.playHistory.value.map { it.trackId })
        } finally { phone.release() }
    }

    @Test fun offlineTimerRequiresTheBoundAccountAndCannotControlOtherOutputsInListenMode() = runBlocking {
        val phone = controller()
        try {
            route = RouteStatus(RouteKind.Offline)
            phone.store.setQueue(listOf(FakeMvHost.track("11")), autoPlay = false)
            assertFalse(phone.listening.sleep(15))
            assertTrue(phone.store.state.value.notice?.failed == true)
            assertEquals(null, phone.listening.sleepPlan.value)
            phone.listening.bind(me.copy(experienceMode = "local_player"), base) { true }
            assertTrue(phone.listening.sleep(15))
            val deadline = phone.listening.until.value
            assertTrue(deadline > System.currentTimeMillis())
            phone.store.setOutputTarget("speaker")
            assertFalse(phone.listening.sleep(-1))
            assertEquals(deadline, phone.listening.until.value)
            assertTrue(writes.isEmpty())
            phone.store.setOutputTarget("local")
            assertTrue(phone.listening.sleep(-1))
            assertEquals(0L, phone.listening.until.value)
            assertTrue(phone.listening.takeEnd())
            assertFalse(phone.listening.takeEnd())
        } finally { phone.release() }
    }

    @Test fun sleepAtEndSurvivesPauseAndStopsBeforeRepeatOne() = runBlocking {
        val phone = controller()
        val exo = player()
        phone.attachExternalPlayer(exo)
        try {
            phone.listening.bind(me, base) { true }
            phone.playQueue(listOf(FakeMvHost.track("11"), FakeMvHost.track("12")))
            waitForPlayer { exo.isPlaying }
            phone.store.setPlayMode(com.trackferry.nativeapp.model.PlayMode.RepeatOne)
            phone.listening.sleep(-1)
            phone.pauseFromSession()
            phone.playFromSession()
            waitForPlayer { exo.isPlaying }
            assertTrue(phone.listening.sleepPlan.value?.afterSong == true)
            exo.seekTo(exo.duration)
            waitForPlayer { !exo.playWhenReady }
            assertEquals("11", phone.store.state.value.currentTrack?.id)
            assertEquals(0L, phone.store.currentPositionMs())
            assertEquals(null, phone.listening.sleepPlan.value)
        } finally { phone.release() }
    }

    @Test fun manualSwitchRetiresOnlyTheSongTimerAndAccountSwitchCancelsTheDeadline() = runBlocking {
        val phone = controller()
        phone.attachExternalPlayer(player())
        try {
            phone.listening.bind(me, base) { true }
            phone.playQueue(listOf(FakeMvHost.track("11"), FakeMvHost.track("11")))
            phone.listening.sleep(-1)
            val plan = checkNotNull(phone.listening.sleepPlan.value)
            assertFalse(plan.matchesEnd("speaker", phone.occurrence))
            phone.nextTrack()
            assertFalse(plan.matchesEnd("local", phone.occurrence))
            assertEquals(null, phone.listening.sleepPlan.value)
            phone.listening.sleep(15)
            phone.selectQueueIndex(0)
            assertTrue(phone.listening.until.value > 0)
            phone.listening.bind(me.copy(serverId = "another"), base) { true }
            assertEquals(0L, phone.listening.until.value)
            assertEquals(null, phone.listening.sleepPlan.value)
        } finally { phone.release() }
    }

    @Test fun devicePauseIsGuardedAgainstAnotherRunAndEntry() {
        val first = RemoteMoment(1, "r", "a", "song", 100, false) {}
        assertTrue(first.same(first.copy(left = 0)))
        assertFalse(first.same(first.copy(run = 2)))
        assertFalse(first.same(first.copy(entry = "b")))
        assertFalse(first.same(first.copy(revision = "changed")))
    }

    @Test fun endOfListParksAtStartUntilPlay() = runBlocking {
        val phone = controller()
        val exo = player()
        phone.attachExternalPlayer(exo)
        try {
            phone.listening.bind(me, base) { true }
            val archive = ListeningArchive(context.filesDir, me.serverId, me.userId)
            phone.playQueue(listOf(FakeMvHost.track("11")), startFromMs = 23_000L, playlistId = "phone-list")
            waitForPlayer { exo.isPlaying }
            waitForPlayer { archive.read(base).positionMs > 0 }
            // 进度请求体由 JNI 生成，普通 JVM 测试只检查播放器和本机存档。
            if (TfCoreBridge.isNativeAvailable) waitForPlayer { writes.isNotEmpty() }
            exo.seekTo(exo.duration)
            waitForPlayer { !exo.playWhenReady }
            assertEquals(0L, exo.currentPosition)
            assertEquals(0L, phone.store.currentPositionMs())
            waitForPlayer { exo.playbackState == Player.STATE_READY }
            assertEquals(false, phone.store.state.value.isPlaying)
            assertEquals(false, exo.isPlaying)
            waitForPlayer { archive.read(base).let { it.queue.singleOrNull()?.id == "11" && it.positionMs == 0L } }
            if (TfCoreBridge.isNativeAvailable) {
                waitForPlayer { writes.size >= 2 }
                assertEquals(listOf(false, true), writes.map { it.getBoolean("finished") })
                assertTrue(writes.last().getLong("position_ms") > 0)
            }
            phone.togglePlayPause()
            assertTrue(exo.isPlaying)
        } finally { phone.release() }
    }

    @Test fun forcedReturnDoesNotAdvanceTheLocalQueue() = interruptHandoff(force = true)
    @Test fun sessionPauseCancelsIncomingPlayback() = interruptHandoff(force = false)

    private fun interruptHandoff(force: Boolean) = runBlocking {
        repository.refreshOutputs().getOrThrow()
        val phone = controller()
        val exo = player()
        phone.attachExternalPlayer(exo)
        try {
            phone.store.setQueue(listOf(FakeMvHost.track("11"), FakeMvHost.track("12")), autoPlay = false)
            phone.selectOutputForControl("tv")
            waitForPlayer { phone.store.state.value.isPlaying }
            val attempt = async { phone.switchOutputTo("local") }
            withTimeout(5_000) { while (!exo.playWhenReady) delay(2) }
            assertEquals(Player.STATE_BUFFERING, exo.playbackState)
            if (force) phone.forceLocalExperience() else phone.pauseFromSession()
            assertEquals(false, exo.playWhenReady)
            waitForPlayer { attempt.isCompleted }
            assertTrue(attempt.await().isFailure)
            assertEquals(if (force) "local" else "tv", phone.store.state.value.outputTargetId)
            if (force) assertEquals("11", phone.store.state.value.currentTrack?.id)
            else {
                waitForPlayer { writes.isNotEmpty() }
                assertEquals(listOf("pause"), writes.map { it.getString("action") })
            }
            assertEquals(false, phone.store.state.value.isPlaying)
            assertEquals(0, exo.mediaItemCount)
        } finally { phone.release() }
    }

    @Test fun playButtonRetriesFailedMediaAtLastPosition() = retryAfterError(session = false)
    @Test fun sessionRetriesFailedMediaAtLastPosition() = retryAfterError(session = true)

    private fun retryAfterError(session: Boolean) = runBlocking {
        val cache = AudioCacheManager(context.cacheDir, InMemoryCacheIndexStore())
        val store = PlaybackStore(clockMs = android.os.SystemClock::elapsedRealtime)
        val phone = PlaybackController(context, store, AudioDspController(), repository,
            SandboxAudioGenerator(context.cacheDir), cache)
        val exo = player()
        phone.attachExternalPlayer(exo)
        try {
            phone.playQueue(listOf(FakeMvHost.track("11").copy(streamUrl = "$base/missing")), startFromMs = 23_000L)
            waitForPlayer { exo.playerError != null }
            assertEquals(Player.STATE_IDLE, exo.playbackState)
            assertEquals(23_000L, phone.store.currentPositionMs())
            // 模拟选路确认断网，重试时才能使用同曲其他音质的完整下载。
            route = RouteStatus(RouteKind.Offline, serverId = "demo")
            val downloaded = cache.putLocalFile("11", byteArrayOf(1), "192", isPinned = true)
            if (session) phone.playFromSession() else phone.togglePlayPause()
            assertEquals(Player.STATE_BUFFERING, exo.playbackState)
            assertEquals(downloaded.path, exo.currentMediaItem?.localConfiguration?.uri?.path)
            assertEquals(23_000L, exo.currentPosition)
            val loading = exo.currentMediaItem
            phone.playFromSession()
            assertTrue(loading === exo.currentMediaItem)
            waitForPlayer { exo.isPlaying }
        } finally { phone.release() }
    }

    @Test fun clearingPhoneWhileViewingTvKeepsPhoneMode() {
        val phone = controller()
        try {
            phone.store.setPlayMode(PlayMode.Shuffle)
            phone.selectOutputForControl("tv")
            phone.store.setPlayMode(PlayMode.Loop)
            phone.forgetLocalQueue()
            assertEquals(PlayMode.Loop, phone.store.state.value.playMode)
            phone.selectOutputForControl("local")
            assertEquals(PlayMode.Shuffle, phone.store.state.value.playMode)
            assertTrue(phone.store.state.value.queue.isEmpty())
        } finally { phone.release() }
    }

    @Test
    fun viewingAnotherDevicePreservesThePausedPhoneWithoutAPlayer() {
        val phone = controller()
        val store = phone.store
        store.setQueue(listOf(FakeMvHost.track("11"), FakeMvHost.track("12")), 1, false)
        store.setPlayMode(PlayMode.Shuffle)
        phone.restorePlaylist("phone-list")
        store.advanceClock(23_000) // 只走了播放时钟，界面快照里的位置还在 0
        for (forced in listOf(false, true)) {
            phone.selectOutputForControl("tv")
            store.setQueue(listOf(FakeMvHost.track("99")))
            store.setPlayMode(PlayMode.Loop)
            store.reconcileClock(81_000)
            phone.restorePlaylist("tv-list")
            if (forced) phone.forceLocalExperience() else phone.selectOutputForControl("local")
            assertEquals("12", store.state.value.currentTrack?.id)
            assertEquals(PlayMode.Shuffle, store.state.value.playMode)
            assertEquals(23_000L, store.currentPositionMs())
            assertEquals("phone-list", phone.playlist)
            assertEquals(false, store.state.value.isPlaying)
        }
        phone.release()
    }

    @Test fun failedStartKeepsLocalSessionAfterRestart() = handoff(clear = false, starts = false)
    @Test fun failedStartKeepsClearedSessionEmptyAfterRestart() = handoff(clear = true, starts = false)
    @Test fun confirmedStartSavesTheIncomingPlaylist() = handoff(clear = false, starts = true)

    private fun handoff(clear: Boolean, starts: Boolean) = runBlocking {
        repository.refreshOutputs().getOrThrow()
        val phone = controller()
        val store = phone.store
        phone.restorePlaylist("phone-list")
        store.setQueue(listOf(FakeMvHost.track("11"), FakeMvHost.track("12")), 1, false)
        store.setPlayMode(PlayMode.RepeatOne)
        store.reconcileClock(23_000)
        phone.listening.bind(me, base) { true }
        phone.selectOutputForControl("tv")
        if (clear) phone.forgetLocalQueue()
        var tried = false
        phone.attachExternalPlayer(object : ExoPlayer by ExoPlayer.Builder(context).build() {
            override fun prepare() = Unit
            override fun play() {
                tried = true
                phone.listening.save(periodic = true)
                phone.setForeground(false)
            }
            override fun getPlayWhenReady() = starts
            override fun isPlaying() = starts
        })
        val result = phone.switchOutputTo("local")
        assertTrue(tried)
        assertEquals(starts, result.isSuccess)
        assertEquals(if (starts) "local" else "tv", store.state.value.outputTargetId)
        // 同一写盘队列再写一个独立账号，读到它时前面的保存、清空都已完成。
        phone.listening.detach()
        store.clearQueue()
        store.setQueue(listOf(FakeMvHost.track("88")), autoPlay = false)
        phone.listening.bind(me.copy(userId = 2), base) { true }
        val marker = ListeningArchive(context.filesDir, me.serverId, 2)
        withTimeout(5_000) { while (marker.read(base).queue.isEmpty()) delay(10) }
        phone.listening.detach()
        phone.release()

        val reopened = controller()
        reopened.listening.bind(me, base) { true }
        val restored = reopened.store.state.value
        when {
            starts -> {
                assertEquals("99", restored.currentTrack?.id)
                assertEquals(PlayMode.Loop, restored.playMode)
                assertTrue(restored.positionMs in 81_000L..82_000L)
                assertEquals("tv-list", reopened.playlist)
            }
            clear -> assertTrue(restored.queue.isEmpty())
            else -> {
                assertEquals(listOf("11", "12"), restored.queue.map { it.id })
                assertEquals(1, restored.currentIndex)
                assertEquals(23_000L, reopened.store.currentPositionMs())
                assertEquals(PlayMode.RepeatOne, restored.playMode)
                assertEquals("phone-list", reopened.playlist)
            }
        }
        reopened.release()
    }

    @Test fun failedPositionWriteLeavesTheKeptListAvailable() = runBlocking {
        val phone = controller()
        phone.attachExternalPlayer(player())
        try {
            phone.listening.bind(me.copy(userId = 7), base) { true }
            val songs = listOf(FakeMvHost.track("11"), FakeMvHost.track("12"))
            phone.store.setQueue(songs, autoPlay = false)
            phone.playQueue(listOf(FakeMvHost.track("21").copy(streamUrl = "$base/song")))
            waitForPlayer { phone.listening.kept.value.size == 1 }
            val id = phone.listening.kept.value.single().id
            phone.listening.openKept(id) // 等之前的写入完成
            val directory = context.filesDir.resolve("listen").listFiles()!!.single()
            val block = directory.resolve("position.json.new")
            assertTrue(block.mkdir())
            phone.putBack(id)
            waitForPlayer { phone.store.state.value.currentTrack?.id == "11" && phone.store.state.value.notice?.failed == true }
            val read = async { phone.listening.openKept(id) }
            waitForPlayer { read.isCompleted }
            assertEquals(songs.map { it.id }, read.await().queue.map { it.id })
        } finally { phone.release() }
    }

    @Test fun playingInOrderKeepsPreviousShuffleAndRanks() = runBlocking {
        val phone = controller()
        phone.attachExternalPlayer(player())
        try {
            phone.listening.bind(me.copy(userId = 7), base) { true }
            val shuffled = listOf(FakeMvHost.track("12"), FakeMvHost.track("11"))
            phone.store.setQueue(shuffled, autoPlay = false, originalRanks = listOf(1, 0))
            phone.store.setPlayMode(PlayMode.Shuffle)
            phone.playInOrder(listOf(FakeMvHost.track("21").copy(streamUrl = "$base/song")))
            assertEquals(PlayMode.Loop, phone.store.state.value.playMode)
            waitForPlayer { phone.listening.kept.value.size == 1 }
            phone.putBack(phone.listening.kept.value.single().id)
            waitForPlayer { phone.store.state.value.currentTrack?.id == "12" }
            val restored = phone.store.state.value
            assertEquals(PlayMode.Shuffle, restored.playMode)
            assertEquals(listOf("12", "11"), restored.queue.map { it.id })
            assertEquals(listOf(1, 0), restored.originalRanks)
        } finally { phone.release() }
    }

    @Test fun replacedListComesBackWhereItStoppedWithoutPlaying() = runBlocking {
        val phone = controller()
        val exo = player()
        phone.attachExternalPlayer(exo)
        try {
            phone.listening.bind(me.copy(userId = 7), base) { true }
            fun song(id: String) = FakeMvHost.track(id).copy(streamUrl = "$base/$id", durationMs = 180_000L)
            phone.playQueue(listOf(song("11"), song("12")), 1, startFromMs = 23_000L, playlistId = "first")
            waitForPlayer { exo.isPlaying }
            phone.playQueue(listOf(song("21"), song("22")), playlistId = "second")
            waitForPlayer { phone.listening.kept.value.size == 1 && exo.isPlaying }
            assertEquals("普通换列表不弹提示", null, phone.store.state.value.notice)
            val row = phone.listening.kept.value.single()
            assertEquals("12", row.track.id)

            phone.putBack(row.id)
            waitForPlayer { phone.store.state.value.currentTrack?.id == "12" }
            waitForPlayer { phone.listening.kept.value.singleOrNull()?.track?.id == "21" }
            assertFalse(phone.store.state.value.isPlaying)
            assertFalse(exo.isPlaying)
            assertTrue(phone.store.currentPositionMs() in 23_000L..30_000L)
            assertEquals("first", phone.playlist)
            assertEquals(listOf("11", "12"), phone.store.state.value.queue.map { it.id })

            phone.stopAndClear()
            waitForPlayer { phone.listening.kept.value.size == 2 }
            phone.listening.detach()
            assertTrue("换账号后看不到", phone.listening.kept.value.isEmpty())
            phone.listening.bind(me.copy(userId = 8), base) { true }
            assertTrue(phone.listening.kept.value.isEmpty())
        } finally { phone.release() }
    }

    @Test fun returningWithTheSameSongsKeepsNothing() = runBlocking {
        repository.refreshOutputs().getOrThrow()
        val phone = controller()
        phone.attachExternalPlayer(player())
        try {
            phone.listening.bind(me.copy(userId = 10), base) { true }
            phone.store.setQueue(listOf(FakeMvHost.track("98"), FakeMvHost.track("99")), 1, false)
            phone.selectOutputForControl("tv")
            waitForPlayer { phone.store.state.value.currentTrack?.id == "99" }
            val move = async { phone.switchOutputTo("local") }
            waitForPlayer { move.isCompleted }
            assertTrue(move.await().isSuccess)
            assertEquals(null, phone.store.state.value.notice)
            assertTrue(phone.listening.kept.value.isEmpty())
        } finally { phone.release() }
    }

    @Test fun returningToThePhoneOffersItsOldList() = runBlocking {
        repository.refreshOutputs().getOrThrow()
        val phone = controller()
        val exo = player()
        phone.attachExternalPlayer(exo)
        try {
            phone.listening.bind(me.copy(userId = 9), base) { true }
            phone.store.setQueue(listOf(FakeMvHost.track("11"), FakeMvHost.track("12")), 1, false)
            phone.selectOutputForControl("tv")
            waitForPlayer { phone.store.state.value.currentTrack?.id == "99" }
            val move = async { phone.switchOutputTo("local") }
            waitForPlayer { move.isCompleted }
            assertTrue(move.await().isSuccess)
            val notice = phone.store.state.value.notice!!
            assertEquals("放回", notice.action?.label)
            notice.action!!.run()
            waitForPlayer { phone.store.state.value.currentTrack?.id == "12" }
            waitForPlayer { phone.listening.kept.value.singleOrNull()?.track?.id == "99" }
            assertFalse(phone.store.state.value.isPlaying)
        } finally { phone.release() }
    }
}
