package com.trackferry.tv

import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetworkCapabilities
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** 保留 Media3 真队列、曲目切换和监听器，只替换本机没有解码器时拿不到的缓冲进度。 */
@androidx.annotation.OptIn(UnstableApi::class)
internal open class BufferedQueue(player: Player) : ForwardingPlayer(player) {
    var left = 55_000L
    var headroom = 42_000L
    var playing = true
    var loading = false
    override fun isPlaying() = playing
    override fun isLoading() = loading
    override fun getDuration() = 240_000L
    override fun getCurrentPosition() = duration - left
    override fun getBufferedPosition() = currentPosition + minOf(left, headroom)
    override fun getTotalBufferedDuration() = headroom
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32], manifest = Config.NONE)
@androidx.annotation.OptIn(UnstableApi::class)
class NextAudioTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val scopeJob = SupervisorJob()
    private val scope = CoroutineScope(scopeJob + Dispatchers.Main.immediate)
    private lateinit var player: ExoPlayer
    private lateinit var queue: BufferedQueue
    private lateinit var ahead: NextAudio
    private var time = 0L
    private val calls = CopyOnWriteArrayList<Call>()
    private val tracks = CopyOnWriteArrayList<String>()
    private val bytes = ByteArray(64 * 1024 + 7) { (it % 107).toByte() }
    private val link = TvLink(Server("https://music.example.com/".toHttpUrl(), "曲库", "test"), "test", homeKbps = 192)
    private var mime = "audio/mpeg"
    private var length: Long? = bytes.size.toLong()
    private var beforeResponse: (() -> Unit)? = null
    private var connected = true
    private val fake = OkHttpClient.Builder().addInterceptor { chain ->
        val req = chain.request()
        val audio = req.url.encodedPath.endsWith("/audio")
        val body = if (audio) {
            calls.add(chain.call())
            tracks.add(req.url.queryParameter("track").orEmpty())
            beforeResponse?.invoke()
            if (!connected) throw IOException("无网络")
            bytes
        } else "{}".toByteArray()
        val type = if (audio) mime else "application/json"
        Response.Builder().request(req).protocol(Protocol.HTTP_1_1).message("OK").code(200)
            .header("Content-Type", type)
            .apply { length?.let { header("Content-Length", if (audio) it.toString() else body.size.toString()) } }
            .body(body.toResponseBody(type.toMediaType())).build()
    }.build()
    private fun song(id: Long) = NasTrack(id, "曲目 $id", "", "", "", 240_000)
    private fun uri(index: Int = 1) = player.getMediaItemAt(index).localConfiguration!!.uri
    private fun start() { time += 4_000; ahead.step() }
    private fun finish() = runBlocking { scopeJob.children.toList().joinAll() }
    private fun preload() { start(); finish() }
    private fun duringRequest(block: (Call) -> Unit) {
        val entered = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        beforeResponse = { entered.countDown(); proceed.await(4, TimeUnit.SECONDS) }
        try {
            start()
            assertTrue(entered.await(4, TimeUnit.SECONDS))
            block(calls.last())
        } finally {
            beforeResponse = null
            proceed.countDown()
            finish()
        }
    }

    private fun enableCar() {
        CarMode.choose(app, CarKeep.Half)
        CarMode.choose(app, true)
    }

    @Before fun setUp() {
        NasPlayback.connection = NasConnection(link, fake)
        CarMode.choose(app, false)
        PreloadSettings.choose(app, PreloadOptions(PreloadNetwork.All))
        player = ExoPlayer.Builder(app).build()
        TvOrder.keepListOrder(player)
        player.setMediaItems((1L..3L).map { song(it).mediaItem(true) })
        queue = BufferedQueue(player)
        ahead = NextAudio(app, scope) { time }
        ahead.attach(queue)
    }

    @Test fun compatibleRetryKeepsTheQueueAndPositionAndCannotRepeat() {
        val before = (0 until player.mediaItemCount).map { player.getMediaItemAt(it).mediaId }
        player.seekTo(1, 23000L)
        val error = androidx.media3.common.PlaybackException("bad", com.trackferry.audio.DecodeError(),
            androidx.media3.common.PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED)
        val target = object : ForwardingPlayer(player) { override fun prepare() = Unit }
        assertTrue(target.retryCompatible(error))
        assertEquals(before, (0 until player.mediaItemCount).map { player.getMediaItemAt(it).mediaId })
        assertEquals(1, player.currentMediaItemIndex)
        assertEquals(23000L, player.currentPosition)
        assertFalse(player.playWhenReady)
        assertEquals("1", player.currentMediaItem!!.localConfiguration!!.uri.getQueryParameter("compat"))
        assertFalse(target.retryCompatible(error))
    }

    @Test fun audioAndCarKeepUseTheSameDecoderAndCompatibilityBypassesIt() {
        val nas = NasConnection(link.copy(homeKbps = 0), fake)
        fun url(keep: Boolean, suffix: String) = nas.audio(okhttp3.Request.Builder()
            .url("$MEDIA_ORIGIN?track=1&kbps=0$suffix").build(), keeping = keep).request().url
        val direct = url(false, "")
        assertEquals(direct, url(true, ""))
        assertEquals(com.trackferry.audio.LocalFormats.originals, direct.queryParameter("originals"))
        assertNull(url(false, "&compat=1").queryParameter("originals"))
        assertEquals("mp3", url(false, "&compat=1").queryParameter("wma"))
    }

    @Test fun sameSongReportsAChangeWhenTheSelectedAudioSwitchesToMp3() {
        var mime = androidx.media3.common.MimeTypes.AUDIO_RAW
        val view = object : ForwardingPlayer(player) {
            override fun getCurrentTracks(): androidx.media3.common.Tracks {
                val format = androidx.media3.common.Format.Builder().setSampleMimeType(mime).setAverageBitrate(192000).build()
                val group = androidx.media3.common.Tracks.Group(androidx.media3.common.TrackGroup(format),
                    false, intArrayOf(C.FORMAT_HANDLED), booleanArrayOf(true))
                return androidx.media3.common.Tracks(listOf(group))
            }
        }
        val direct = view.snapshot()
        mime = androidx.media3.common.MimeTypes.AUDIO_MPEG
        val copied = view.snapshot(direct.items)
        assertNotEquals(direct, copied)
        val original = TvTech("APE", "lossless", true)
        assertEquals(original, direct.playedQuality(original))
        assertEquals("MP3 192k", copied.playedQuality(original)?.label)
        assertNotEquals("lossless", copied.playedQuality(original)?.tier)
        val dts = TvTech("MP3", "high", true, originalFormat = "dts-wav")
        assertEquals("DTS-WAV", direct.playedQuality(dts)?.label)
        assertEquals("MP3 192k", copied.playedQuality(dts)?.label)
    }

    @After fun stop() {
        ahead.close()
        finish()
        scope.cancel()
        player.release()
        if (CarMode.on.value) {
            CarStore.wipe()
            CarStore.release()
            CarMode.choose(app, false)
        }
        CarNet.reset()
        NasPlayback.dragging.value = false
        PreloadSettings.choose(app, PreloadOptions())
        NasPlayback.connection = null
    }

    private fun DataSource.takeAll(): ByteArray {
        val out = ByteArrayOutputStream()
        val chunk = ByteArray(1000)
        while (true) {
            val n = read(chunk, 0, chunk.size)
            if (n == C.RESULT_END_OF_INPUT) break
            out.write(chunk, 0, n)
        }
        return out.toByteArray()
    }

    private fun play(spec: DataSpec = DataSpec(uri())): ByteArray {
        val from = ahead.source()
        return try { from.open(spec); from.takeAll() } finally { from.close() }
    }

    @Test fun onlyOneRealEntryIsReadAndRangesStillPlayWithoutNetwork() {
        ahead.step()
        assertTrue(calls.isEmpty())
        preload()
        preload()
        assertEquals(listOf("2"), tracks)
        assertEquals(bytes.size.toLong(), ahead.used.value)
        val url = calls.single().request().url
        assertEquals("192", url.queryParameter("kbps"))
        assertEquals(setOf("track", "kbps"), url.queryParameterNames)
        connected = false
        player.seekToDefaultPosition(1)
        assertArrayEquals(bytes, play())
        assertArrayEquals(bytes.copyOfRange(27, 4030), play(DataSpec(uri()).subrange(27, 4003)))
        ahead.clear()
        assertArrayEquals(bytes, play())
        player.seekToDefaultPosition(2)
        assertEquals(0L, ahead.used.value)
        assertEquals(1, calls.size)
    }

    @Test fun pauseAndAppendingToTheTailKeepTheCompletedNextEntryOffline() {
        preload()
        connected = false
        queue.playing = false
        ahead.onIsPlayingChanged(false)
        assertEquals(bytes.size.toLong(), ahead.used.value)
        player.addMediaItem(song(4).mediaItem(true))
        queue.playing = true
        ahead.onIsPlayingChanged(true)
        preload()
        player.seekToDefaultPosition(1)
        assertArrayEquals(bytes, play())
        assertEquals(listOf("2"), tracks)
    }

    @Test fun replacingTheNextEntryOrClearingWhilePausedReleasesIt() {
        preload()
        player.replaceMediaItem(1, song(2).mediaItem(true))
        assertEquals(0L, ahead.used.value)
        preload()
        ahead.onIsPlayingChanged(false)
        ahead.clear()
        ahead.onIsPlayingChanged(true)
        player.addMediaItem(song(4).mediaItem(true))
        preload()
        assertEquals(0L, ahead.used.value)
        assertEquals(listOf("2", "2"), tracks)
    }

    @Test fun disablingPreloadCannotClaimACompletedButUnopenedFile() {
        preload()
        PreloadSettings.choose(app, PreloadOptions(PreloadNetwork.Off))
        assertArrayEquals(bytes, play())
        assertEquals(listOf("2", "2"), tracks)
        assertEquals(0L, ahead.used.value)
    }

    @Test fun clearingRetiresAReaderOnlyAfterCloseAndDoesNotRepopulateThisTrack() {
        preload()
        val from = ahead.source()
        try {
            from.open(DataSpec(uri()))
            ahead.clear()
            assertEquals(bytes.size.toLong(), ahead.used.value)
            assertArrayEquals(bytes, from.takeAll())
        } finally { from.close() }
        assertEquals(0L, ahead.used.value)
        preload()
        assertEquals(1, calls.size)
    }

    @Test fun normalGaplessLoadingWinsAndNetworkFailureIsNotAPlayerError() {
        queue.loading = true
        preload()
        queue.loading = false
        queue.headroom = 2_000
        preload()
        queue.headroom = 70_000
        preload()
        assertTrue(calls.isEmpty())
        queue.headroom = 45_000
        play()
        preload()
        assertEquals(listOf("2"), tracks)
        player.addMediaItem(1, song(4).mediaItem(true))
        connected = false
        preload()
        assertEquals(listOf("2", "4"), tracks)
        assertEquals(0L, ahead.used.value)
        assertNull(player.playerError)
        connected = true
        assertArrayEquals(bytes, play())
        assertEquals(listOf("2", "4", "4"), tracks)
    }

    @Test fun unsupportedAndRestrictedItemsNeverSkipForwardOrConsumeOnlinePlayback() {
        for (item in listOf(song(2).copy(restricted = true), song(2).copy(memberOnly = true),
            song(2).copy(dead = "失效"), song(0).copy(online = "demo/song"), song(1))) {
            player.replaceMediaItem(1, item.mediaItem(true))
            preload()
        }
        player.replaceMediaItem(1, song(2).mediaItem(true))
        queue.playing = false
        preload()
        queue.playing = true
        NasPlayback.dragging.value = true
        preload()
        NasPlayback.dragging.value = false
        player.repeatMode = Player.REPEAT_MODE_ONE
        preload()
        assertTrue(calls.isEmpty())
        assertEquals(0, player.currentMediaItemIndex)
    }

    @Test fun noLengthOversizeErrorPageAndTruncationFallBackToNormalOpen() {
        for ((i, size) in listOf(null, 0L, 65L shl 20, bytes.size + 7L, bytes.size.toLong()).withIndex()) {
            player.replaceMediaItem(1, song(i + 10L).mediaItem(true))
            length = size
            mime = if (i == 4) "text/html" else "audio/mpeg"
            preload()
            preload()
            assertEquals(0L, ahead.used.value)
        }
        assertEquals(5, calls.size)
        assertNull(player.playerError)
        mime = "audio/mpeg"
        assertArrayEquals(bytes, play())
        assertEquals(6, calls.size)
    }

    @Test fun clearingOrChangingOrderWhileWaitingCancelsTheCallAndLateBytesCannotReturn() {
        val entered = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        beforeResponse = { entered.countDown(); proceed.await(4, TimeUnit.SECONDS) }
        try {
            start()
            assertTrue(entered.await(4, TimeUnit.SECONDS))
            player.addMediaItem(1, song(9).mediaItem(true))
            assertTrue(calls.single().isCanceled())
            ahead.clear()
        } finally { proceed.countDown() }
        finish()
        assertEquals(0L, ahead.used.value)
        preload()
        assertEquals(listOf("2"), tracks)
        assertEquals("9", queue.nextForPreload()?.identity)
    }

    @Test fun changingRouteOrPairingNeverPlaysAnEarlierResponse() {
        val away = link.copy(server = link.server.copy(web = true), awayKbps = 128)
        beforeResponse = { NasPlayback.connection = NasConnection(away, fake) }
        preload()
        assertEquals(0L, ahead.used.value)
        beforeResponse = null
        player.refreshRates()
        preload()
        assertEquals("128", calls.last().request().url.queryParameter("kbps"))
        assertEquals(bytes.size.toLong(), ahead.used.value)
        NasPlayback.connection = NasConnection(away.copy(token = "another"), fake)
        assertArrayEquals(bytes, play())
        assertEquals(3, calls.size)
        assertEquals(0L, ahead.used.value)
    }

    @Test fun changingModesAndTurningPreloadOffCannotPublishLateBytes() {
        CarMode.choose(app, CarKeep.Off)
        for (switchMode in listOf(false, true)) {
            val entered = CountDownLatch(1)
            val proceed = CountDownLatch(1)
            beforeResponse = { entered.countDown(); proceed.await(4, TimeUnit.SECONDS) }
            player.replaceMediaItem(1, song(if (switchMode) 9 else 8).mediaItem(true))
            try {
                start()
                assertTrue(entered.await(4, TimeUnit.SECONDS))
                if (switchMode) CarMode.choose(app, true)
                else PreloadSettings.choose(app, PreloadOptions(PreloadNetwork.Off))
                ahead.step()
                assertTrue(calls.last().isCanceled())
            } finally { proceed.countDown() }
            finish()
            assertEquals(0L, ahead.used.value)
            assertEquals(0L, CarStore.used.value)
            PreloadSettings.choose(app, PreloadOptions(PreloadNetwork.All))
        }
        assertEquals(listOf("8", "9"), tracks)
    }

    @Test fun expiredBytesAndOtherOccurrencesOfTheSameSongUseTheOrdinarySource() {
        preload()
        assertArrayEquals(bytes, play(DataSpec(song(2).mediaItem(true).localConfiguration!!.uri)))
        assertEquals(2, calls.size)
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMinutes(6))
        assertArrayEquals(bytes, play())
        assertEquals(3, calls.size)
        assertEquals(0L, ahead.used.value)
    }

    @Test fun shuffleWrapsToTheRealFirstEntryAndPredictionDoesNotChangeTheQueue() {
        player.seekToDefaultPosition(2)
        player.startMode("order")
        assertNull(player.nextForPreload())
        player.startMode("shuffle", arranged = true)
        val before = List(3) { player.getMediaItemAt(it).mediaId }
        preload()
        assertEquals(listOf("1"), tracks)
        assertEquals(2, player.currentMediaItemIndex)
        assertEquals(before, List(3) { player.getMediaItemAt(it).mediaId })
        player.repeatMode = Player.REPEAT_MODE_ONE
        assertEquals(0L, ahead.used.value)
        assertNull(player.nextForPreload())
        player.setMediaItem(song(4).mediaItem(true))
        player.repeatMode = Player.REPEAT_MODE_ALL
        assertNull(player.nextForPreload())
    }

    @Test fun evenTheLargestQueueReadsJustTheActualNextItem() {
        val inspected = mutableListOf<Int>()
        val large = object : BufferedQueue(player) {
            override fun getMediaItemCount() = MAX_QUEUE
            override fun getNextMediaItemIndex() = MAX_QUEUE - 1
            override fun getMediaItemAt(index: Int): MediaItem {
                inspected.add(index)
                return this@NextAudioTest.player.getMediaItemAt(1)
            }
        }
        ahead.attach(large)
        preload()
        assertEquals(listOf(MAX_QUEUE - 1), inspected)
        assertEquals(listOf("2"), tracks)
    }

    @Suppress("DEPRECATION")
    @Test fun meteringCanInterruptAndResumeTheSameEntryWithoutReconnecting() {
        val cm = app.getSystemService(ConnectivityManager::class.java)
        val original = cm.activeNetworkInfo
        try {
            shadowOf(cm).setActiveNetworkInfo(org.robolectric.shadows.ShadowNetworkInfo.newInstance(
                android.net.NetworkInfo.DetailedState.CONNECTED, ConnectivityManager.TYPE_WIFI, 0, true, true))
            val network = checkNotNull(cm.activeNetwork)
            val free = ShadowNetworkCapabilities.newInstance()
            shadowOf(free).addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            shadowOf(cm).setNetworkCapabilities(network, free)
            PreloadSettings.choose(app, PreloadOptions())
            duringRequest { call ->
                shadowOf(cm).setNetworkCapabilities(network, ShadowNetworkCapabilities.newInstance())
                ahead.step()
                assertTrue(call.isCanceled())
            }
            preload()
            assertEquals(listOf("2"), tracks)
            shadowOf(cm).setNetworkCapabilities(network, free)
            preload()
            assertEquals(listOf("2", "2"), tracks)
            connected = false
            assertArrayEquals(bytes, play())
        } finally { shadowOf(cm).setActiveNetworkInfo(original) }
    }

    @Test fun carPausingStorageAllowsTheSameCandidateToResume() {
        enableCar()
        try {
            duringRequest { call ->
                CarKeeper.pause(app)
                ahead.step()
                assertTrue(call.isCanceled())
            }
            preload()
            assertEquals(listOf("2"), tracks)
            assertTrue(CarStore.stored(2).isEmpty())
        } finally { CarKeeper.resume(app) }
        preload()
        assertEquals(listOf("2", "2"), tracks)
        assertEquals(setOf(192), CarStore.stored(2))
    }

    @Test fun carYieldsToSustainedLoadingAndResumesAfterItStops() {
        enableCar()
        queue.left = 45_000
        queue.headroom = 20_000
        duringRequest { call ->
            queue.loading = true
            repeat(2) { ahead.step() }
            assertFalse(call.isCanceled())
            queue.loading = false
            ahead.step()
            queue.loading = true
            repeat(2) { ahead.step() }
            assertFalse(call.isCanceled())
            ahead.step()
            assertTrue(call.isCanceled())
        }
        preload()
        assertEquals(listOf("2"), tracks)
        queue.loading = false
        preload()
        assertEquals(listOf("2", "2"), tracks)
        assertEquals(setOf(192), CarStore.stored(2))
    }

    @Test fun carStoresOnlyThreeCandidatesSeriallyAndKeepsTheirSpace() {
        enableCar()
        player.setMediaItems((1L..6L).map { song(it).mediaItem(true) }, 4, 0)
        player.repeatMode = Player.REPEAT_MODE_ALL
        CarStore.open(app)
        val driver = CarDriver(player, scope)
        try {
            driver.step()
            finish()
            assertEquals(setOf(5L, 6L, 1L, 2L), CarStore.keep)
            duringRequest { call ->
                repeat(4) { ahead.step() }
                assertFalse(call.isCanceled())
                assertEquals(listOf("6"), tracks)
            }
            repeat(4) { preload() }
            assertEquals(listOf("6", "1", "2"), tracks)
            assertEquals(setOf(6L, 1L, 2L), CarStore.tracks())
            assertEquals(4, player.currentMediaItemIndex)
            player.repeatMode = Player.REPEAT_MODE_OFF
            assertEquals(listOf("6"), queue.carAhead().map { it.identity })
            player.repeatMode = Player.REPEAT_MODE_ONE
            assertTrue(queue.carAhead().isEmpty())
        } finally { driver.stop() }
    }

    @Test fun carNeverExtendsTheWindowPastOnlineRestrictedOrRepeatedSongs() {
        enableCar()
        player.setMediaItems(listOf(song(1), song(0).copy(online = "demo/song"),
            song(2).copy(restricted = true), song(3), song(4)).map { it.mediaItem(true) })
        repeat(4) { preload() }
        assertEquals(listOf("3"), tracks)
        player.setMediaItems(listOf(1L, 1L, 5L, 5L, 6L).map { song(it).mediaItem(true) })
        repeat(4) { preload() }
        assertEquals(listOf("3", "5"), tracks)
    }

    @Test fun carSkipsThePlayersBufferAndClearingCancelsTheRestOfTheWindow() {
        enableCar()
        player.addMediaItem(song(4).mediaItem(true))
        queue.headroom = queue.left + 2_000
        preload()
        assertEquals(listOf("3"), tracks)
        duringRequest { call ->
            ahead.clear()
            CarStore.clear(1)
            assertTrue(call.isCanceled())
        }
        queue.headroom = 42_000
        player.addMediaItem(song(5).mediaItem(true))
        ahead.onIsPlayingChanged(true)
        repeat(3) { preload() }
        assertTrue(CarStore.tracks().isEmpty())
        assertEquals(listOf("3", "4"), tracks)
    }

    @Test fun carUsesOneSimpleCacheAndHonoursExistingHotspotConsentAndOfflineCopy() {
        CarMode.choose(app, CarKeep.Half)
        CarMode.choose(app, true)
        val away = link.copy(server = link.server.copy(web = true), awayKbps = 192)
        NasPlayback.connection = NasConnection(away, fake)
        CarKeeper.allowMetered(app, false)
        preload()
        assertTrue(calls.isEmpty())
        CarKeeper.confirmHotspot(app)
        preload()
        assertEquals(listOf("2"), tracks)
        assertEquals(setOf(192), CarStore.stored(2))
        assertEquals(0L, ahead.used.value)
        assertTrue(CarStore.used.value >= bytes.size)
        CarNet.lost()
        connected = false
        assertArrayEquals(bytes, play())
        assertEquals(1, calls.size)
        CarStore.clear(2)
        assertTrue(CarStore.stored(2).isEmpty())
        CarStore.tidy(null)
        assertEquals(0L, CarStore.used.value)
        CarKeeper.allowMetered(app, false)
    }

    @Suppress("DEPRECATION")
    @Test fun noNetworkOrCarStorageOffNeverStartsASecondDownload() {
        val cm = app.getSystemService(ConnectivityManager::class.java)
        val original = cm.activeNetworkInfo
        try {
            shadowOf(cm).setActiveNetworkInfo(null)
            preload()
            assertTrue(calls.isEmpty())
        } finally { shadowOf(cm).setActiveNetworkInfo(original) }
        CarMode.choose(app, CarKeep.Off)
        CarMode.choose(app, true)
        preload()
        assertTrue(calls.isEmpty())
    }
}
