package com.trackferry.tv

import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import android.net.ConnectivityManager
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.test.resetMain
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.buffer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32], manifest = Config.NONE)
@androidx.annotation.OptIn(UnstableApi::class)
class CarCacheTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val link = TvLink(Server("https://music.example.com/".toHttpUrl(), "家", "a", web = true), "test")
    private var type = "audio/mpeg"
    private var tag: String? = null
    private var fallback = false
    private var wrongRange = false
    private var total = 100
    private var rejectRange = false
    private var onAudio: (() -> Unit)? = null
    private var infoCode = 200
    private var syncCode = 401
    private var syncError = """{"error":"tv_unauthorized"}"""
    private var onInfo: (() -> Unit)? = null
    private val requests = mutableListOf<String>()
    private val rates = mutableListOf<Int>()
    private val extras = mutableListOf<String>()
    private val fake = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        val path = request.url.encodedPath
        if (path.endsWith("/info") || path.endsWith("/sync") || path.endsWith("/resolve")) {
            val action = path.substringAfterLast('/')
            requests += action
            assertEquals(action != "info", request.header("Authorization") != null)
            val response = when (action) {
                "info" -> {
                    onInfo?.invoke()
                    infoCode to """{"id":"${"a".repeat(64)}","protocol":1,"name":"家","web":true}"""
                }
                "sync" -> syncCode to if (syncCode == 401) syncError else "{}"
                else -> 200 to "<html>"
            }
            return@addInterceptor Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .message("test").code(response.first).body(response.second.toResponseBody()).build()
        }
        if (!path.endsWith("/audio")) {
            extras += path
            val data = if (path.endsWith("/cover/album")) java.io.ByteArrayOutputStream().apply {
                Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, this)
            }.toByteArray() else """{"lyrics":"[00:01]小路","offset_ms":100}""".toByteArray()
            return@addInterceptor Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("OK").code(200)
                .body(data.toResponseBody()).build()
        }
        val rate = request.url.queryParameter("kbps")?.toInt() ?: 0
        onAudio?.invoke()
        rates.add(rate)
        val start = request.header("Range")?.substringAfter('=')?.substringBefore('-')?.toInt() ?: 0
        if (rejectRange && start > 0) return@addInterceptor Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
            .message("Range").code(416).header("Content-Range", "bytes */5").body(ByteArray(0).toResponseBody()).build()
        val end = minOf(100, total)
        val bytes = ByteArray(end - start) { if (type == "audio/vnd.dts") 42 else rate.toByte() }
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("OK").code(206)
            .header("Content-Type", type).header("Content-Length", bytes.size.toString())
            .apply {
                tag?.let { header("ETag", it) }
                if (fallback) header("X-TrackFerry-DTS-Fallback", "1")
            }
            .header("Content-Range", "bytes " + (if (wrongRange) 0 else start) + "-${end - 1}/$total")
            .body(bytes.toResponseBody(type.toMediaType())).build()
    }.build()

    @Before fun prepare() {
        NasPlayback.connection = NasConnection(link, fake)
        CarMode.choose(app, CarKeep.Half)
        CarMode.choose(app, true)
        CarStore.open(app)
    }
    @After fun clean() {
        CarStore.wipe()
        CarStore.release()
        CarMode.choose(app, false)
        CarNet.reset()
        NasPlayback.revoked.value = false
        NasPlayback.connection = null
    }

    private fun source() = CarStore.Source(ByteArrayDataSource(byteArrayOf(1)))
    private fun preload(): NextRequest {
        val network = checkNotNull(app.getSystemService(ConnectivityManager::class.java).activeNetwork)
        return NextRequest(checkNotNull(NasPlayback.connection), mediaUri("1", "", ""), true, network,
            PreloadSettings.options.value, 1024L) { true }
    }
    private fun read(spec: DataSpec): Byte {
        val from = source()
        val buffer = ByteArray(100)
        try {
            from.open(spec)
            while (from.read(buffer, 0, buffer.size) != C.RESULT_END_OF_INPUT) { }
            return buffer[0]
        } finally { from.close() }
    }

    @Test fun reusedSourceForwardsHeadersAndNewTransferListeners() {
        val from = source()
        val spec = DataSpec(mediaUri("1", "", ""))
        try {
            from.open(spec)
            assertEquals(type, from.responseHeaders["Content-Type"]?.single())
        } finally { from.close() }

        var received = 0
        from.addTransferListener(object : TransferListener {
            override fun onTransferInitializing(source: DataSource, spec: DataSpec, network: Boolean) {}
            override fun onTransferStart(source: DataSource, spec: DataSpec, network: Boolean) {}
            override fun onBytesTransferred(source: DataSource, spec: DataSpec, network: Boolean, bytes: Int) {
                if (network) received += bytes
            }
            override fun onTransferEnd(source: DataSource, spec: DataSpec, network: Boolean) {}
        })
        try {
            from.open(spec)
            val read = from.read(ByteArray(10), 0, 10)
            assertTrue(read > 0)
            assertEquals(read, received)
        } finally { from.close() }
    }

    @Test fun wrongRangeNeverFillsAHoleAndClearStopsAnOpenSink() {
        val spec = DataSpec(mediaUri("1", "", ""))
        wrongRange = true
        assertThrows(IOException::class.java) { read(spec.subrange(25)) }
        assertEquals(0L, CarStore.used.value)
        wrongRange = false
        val from = source()
        from.open(spec)
        assertEquals(10, from.read(ByteArray(10), 0, 10))
        CarStore.clear(null)
        assertEquals(90, from.read(ByteArray(90), 0, 90))
        from.close()
        assertTrue(CarStore.stored(1).isEmpty())
        assertEquals(0L, CarStore.used.value)
    }

    @Test fun lateNameSurvivesReopenAndPendingDeletionSurvivesPowerLoss() {
        CarStore.writer(1, 320)!!.cache()
        CarStore.describe(NasTrack(1, "短歌", "", "", "", 0))
        CarStore.release()
        CarStore.open(app)
        assertEquals("短歌", CarStore.songs.value.single().song.title)
        CarStore.clear(1)
        assertTrue(CarStore.songs.value.isEmpty())
        CarStore.release()
        CarStore.open(app)
        assertTrue(CarStore.stored(1).isEmpty())
        assertEquals(0L, CarStore.used.value)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun preloadedTrackGetsArtworkAndLyricsBeforeItPlays() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val player = ExoPlayer.Builder(app).build()
        try {
            val songs = listOf(NasTrack(1, "当前", "", "", "", 0), NasTrack(2, "接下来", "", "", "", 0, "album"))
            player.setMediaItems(songs.map { it.mediaItem(true) })
            CarStore.writer(2, 320)!!.cache()
            CarKeeper.allowMetered(app, true)
            PreloadSettings.choose(app, PreloadOptions(PreloadNetwork.All))
            var time = 0L
            val ahead = coroutineScope {
                NextAudio(app, this) { time }.also {
                    it.attach(BufferedQueue(player))
                    time = 4_000
                    it.step()
                }
            }
            ahead.close()
            assertEquals(2, extras.size)
            assertEquals(listOf(320), rates)
            assertTrue(CarStore.used.value > 100L)
            CarStore.release()
            CarStore.open(app)
            CarNet.lost()
            val offline = NasConnection(link, fake)
            assertNotNull(offline.artwork("album", true))
            assertEquals(100L, offline.lyrics(2).offset)
            assertTrue(offline.lyrics(2).lines.isNotEmpty())
            assertTrue(offline.lyrics(1).lines.isEmpty())
            assertEquals(2, extras.size)
        } finally {
            PreloadSettings.choose(app, PreloadOptions())
            CarKeeper.allowMetered(app, false)
            player.release()
            Dispatchers.resetMain()
        }
    }

    @Test fun offlineWaitStopsLoadingAndOnlyResumesIfStillWanted() = runTest {
        val player = ExoPlayer.Builder(app).setMediaSourceFactory(DefaultMediaSourceFactory {
            ByteArrayDataSource(ByteArray(100))
        }).build()
        val driver = CarDriver(player, this)
        try {
            player.setMediaItems((1L..3L).map { NasTrack(it, "歌", "", "", "", 0).mediaItem(true) }, 2, 0)
            CarNet.lost()
            player.play()
            player.prepare()
            driver.step()
            assertTrue(CarNet.stuck.value)
            assertEquals(Player.STATE_IDLE, player.playbackState)
            player.togglePlayback(player.snapshot(), car = true)
            CarNet.back()
            driver.online()
            assertFalse(player.playWhenReady)
            assertEquals(Player.STATE_IDLE, player.playbackState)
            player.play()
            player.prepare()
            CarNet.lost()
            driver.step()
            assertEquals(Player.STATE_IDLE, player.playbackState)
            CarNet.back()
            driver.online()
            assertEquals(Player.STATE_BUFFERING, player.playbackState)
            CarStore.writer(1, 320)!!.cache()
            CarNet.lost()
            driver.step()
            assertEquals(0, player.currentMediaItemIndex)
            assertFalse(CarNet.stuck.value)
        } finally { driver.stop(); player.release() }
    }

    @Test fun explicitHttpProbesTheWebPortAndChecksIdentity() {
        val address = requireNotNull(webAddress("http://music.example.com:18561/music"))
        val server = TvClient.probe(address, "a".repeat(64), true, fake)
        assertTrue(server.web)
        assertEquals(address, server.address)
        assertThrows(IdentityMismatch::class.java) { TvClient.probe(address, "b".repeat(64), true, fake) }
        assertThrows(IllegalArgumentException::class.java) { TvClient.probe(address, web = false) }
        assertEquals(listOf("info", "info"), requests)
    }

    @Test fun proxyLoginCannotRevokeEvenIfInfoRemainsPublic() = runBlocking {
        syncError = "<html>login</html>"
        val nas = NasConnection(link.copy(server = link.server.copy(pin = "a".repeat(64))), fake)
        NasPlayback.connection = nas
        val credentials = app.getSharedPreferences("tv_connection", 0)
        credentials.edit().putString("link", "test").apply()
        CarStore.writer(1, 320)!!.cache()
        val player = ExoPlayer.Builder(app).build()
        try {
            player.setMediaItem(NasTrack(1, "歌", "", "", "", 0).mediaItem(true))
            player.play()
            coroutineScope {
                val remote = TvRemote(app, player, this) {}
                remote.begin()
                try { withTimeout(5_000) { combine(CarNet.offline, NasPlayback.revoked) { off, revoked -> off || revoked }.first { it } } }
                finally { remote.close() }
            }
            assertEquals(listOf("sync", "info"), requests)
            assertSame(nas, NasPlayback.connection)
            assertFalse(NasPlayback.revoked.value)
            assertEquals("test", credentials.getString("link", null))
            assertEquals(1, player.mediaItemCount)
            assertEquals(setOf(320), CarStore.stored(1))
            CarMode.choose(app, false)
            val error = assertThrows(TvHttpError::class.java) { NasConnection(nas.link.copy(server = nas.link.server.copy()), fake).sync(org.json.JSONObject()) }
            assertFalse(error.handedOver { fail("普通 401 不应解除电视配对") })
            assertTrue(error.tvMessage("").contains("反代"))
        } finally { player.release() }
    }

    @Test fun blockedHttpAndDnsGiveDifferentAdvice() {
        val blocked = java.net.UnknownServiceException("CLEARTEXT communication to demo.invalid not permitted")
        assertTrue(blocked.tvMessage("").contains("HTTPS"))
        assertTrue(java.net.UnknownHostException().tvMessage("").contains("DNS"))
    }

    @Test fun brokenInfoBodyAlsoRequiresVerification() {
        val broken = object : okio.ForwardingSource(okio.Buffer()) {
            override fun read(sink: okio.Buffer, byteCount: Long): Long = throw IOException("读取中断")
        }
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(broken.buffer().asResponseBody()).build()
        }.build()
        assertThrows(IdentityMismatch::class.java) { TvClient.probe(link.server.address, link.server.pin, true, http) }
    }

    @Test fun probe401OnlyChangesTheCarFailure() {
        infoCode = 401
        fun probe() = TvClient.probe(link.server.address, link.server.pin, true, fake)
        assertThrows(IdentityMismatch::class.java) { probe() }
        CarMode.choose(app, false)
        assertEquals(401, assertThrows(TvHttpError::class.java) { probe() }.status)
    }

    @Test fun changedConnectionDuringProbeCannotRevokeTheNewPairing() = runTest {
        val server = link.server.copy(pin = "a".repeat(64))
        NasPlayback.connection = NasConnection(link.copy(server = server), fake)
        val reported = CompletableDeferred<Unit>()
        val next = NasConnection(link.copy(server = server.copy(), token = "new"), fake.newBuilder().apply {
            interceptors().add(0) { chain -> chain.proceed(chain.request()).also { reported.complete(Unit) } }
        }.build())
        onInfo = { NasPlayback.connection = next; syncCode = 200 }
        val player = ExoPlayer.Builder(app).build()
        try {
            player.setMediaItem(NasTrack(1, "歌", "", "", "", 0).mediaItem(true))
            player.play()
            coroutineScope {
                val remote = TvRemote(app, player, this) {}
                remote.begin()
                try { reported.await() } finally { remote.close() }
            }
            assertSame(next, NasPlayback.connection)
            assertFalse(NasPlayback.revoked.value)
            assertEquals(1, player.mediaItemCount)
        } finally { player.release() }
    }

    @Test fun loginPageKeepsPairingQueueAndAudioUntilTheSameHostIsVerified() = runBlocking {
        val server = link.server.copy(pin = "a".repeat(64))
        CarMode.choose(app, false)
        val nas = NasConnection(link.copy(server = server), fake)
        NasPlayback.connection = nas
        CarMode.choose(app, true)
        CarStore.writer(1, 320)!!.cache()
        // 在出错前已经建好的音频请求也不能发出去。
        val audio = nas.audio(okhttp3.Request.Builder().url(MEDIA_ORIGIN).build())
        infoCode = 401
        val player = ExoPlayer.Builder(app).build()
        try {
            player.setMediaItem(NasTrack(1, "歌", "", "", "", 0).mediaItem(true))
            player.play()
            coroutineScope {
                val remote = TvRemote(app, player, this) {}
                remote.begin()
                try { withTimeout(5_000) { combine(CarNet.offline, NasPlayback.revoked) { off, revoked -> off || revoked }.first { it } } }
                finally { remote.close() }
            }
            assertSame(nas, NasPlayback.connection)
            assertFalse(NasPlayback.revoked.value)
            assertTrue(CarNet.offline.value)
            assertTrue(player.playWhenReady)
            assertEquals(1, player.mediaItemCount)
            assertEquals(setOf(320), CarStore.stored(1))
            assertThrows(IOException::class.java) { nas.resolve(org.json.JSONArray()) }
            assertThrows(IOException::class.java) { audio.execute().close() }
            assertEquals(listOf(320), rates)
            assertEquals(listOf("sync", "info"), requests)
            assertThrows(IdentityMismatch::class.java) { nas.sync(org.json.JSONObject()) }
            infoCode = 200
            syncCode = 200
            nas.sync(org.json.JSONObject())
            assertFalse(server.verifyBeforeUse)
            assertEquals(listOf("sync", "info", "info", "info", "sync"), requests)
        } finally { player.release() }
    }

    @Test fun backgroundRejectionRemovesPairingAndStoredAudioWithoutAnActivity() = runTest {
        NasPlayback.connection = NasConnection(link.copy(server = link.server.copy(pin = "a".repeat(64))), fake)
        CarStore.writer(1, 320)!!.cache()
        val credentials = app.getSharedPreferences("tv_connection", 0)
        credentials.edit().putString("link", "test").apply()
        val player = ExoPlayer.Builder(app).build()
        try {
            player.setMediaItem(NasTrack(1, "歌", "", "", "", 0).mediaItem(true))
            player.play()
            coroutineScope {
                val remote = TvRemote(app, player, this) {}
                remote.begin()
                try { NasPlayback.revoked.first { it } } finally { remote.close() }
            }
            assertEquals(listOf("sync", "info"), requests)
            assertFalse(credentials.contains("link"))
            assertNull(NasPlayback.connection)
            assertFalse(player.playWhenReady)
            assertEquals(0L, CarStore.used.value)
            assertEquals(0, player.mediaItemCount)
        } finally { player.release() }
    }

    @Test fun htmlOnRestoreKeepsLocalQueueAtRestWithoutFetchingAudio() = runTest {
        val song = NasTrack(1, "上次的歌", "", "", "", 0)
        CarStore.keepQueue(listOf(song), link)
        app.getSharedPreferences("tv_playback", 0).edit().putString("a", """{"position_ms":1234}""")
            .putString("a:queue", """[{"id":1}]""").apply()
        val player = ExoPlayer.Builder(app).setMediaSourceFactory(DefaultMediaSourceFactory {
            ByteArrayDataSource(ByteArray(100))
        }).build()
        try {
            coroutineScope {
                val remote = TvRemote(app, player, this) {}
                remote.begin()
                try {
                    suspendCancellableCoroutine { ready ->
                        player.addListener(object : Player.Listener {
                            override fun onMediaItemTransition(mediaItem: androidx.media3.common.MediaItem?, reason: Int) {
                                player.removeListener(this)
                                ready.resumeWith(Result.success(Unit))
                            }
                        })
                    }
                    assertTrue(CarNet.offline.value)
                    assertEquals(song.title, player.currentMediaItem?.mediaMetadata?.title)
                    assertEquals(1234L, player.currentPosition)
                    assertEquals(Player.STATE_IDLE, player.playbackState)
                    assertFalse(player.playWhenReady)
                } finally { remote.close() }
            }
        } finally { player.release() }
    }

    @Test fun oldVersionDisappearsImmediatelyAndAfterPowerLoss() {
        CarStore.writer(1, 320)!!.cache()
        CarStore.describe(NasTrack(1, "旧歌", "", "", "", 0))
        assertEquals(1, CarStore.songs.value.size)
        total = 101
        CarStore.check(1, Long.MAX_VALUE)
        assertTrue(CarStore.songs.value.isEmpty())
        CarStore.release()
        CarStore.open(app)
        assertTrue(CarStore.stored(1).isEmpty())
        assertEquals(0L, CarStore.used.value)
    }

    @Test fun preloadCheckReplacesTheOnlyCopyAtTheRequestedRateBeforePlayback() {
        CarStore.writer(1, 320)!!.cache()
        total = 83
        CarStore.check(1, Long.MAX_VALUE, preload())
        assertTrue(CarStore.stored(1).isEmpty())
        assertEquals(0L, CarStore.used.value)
        CarStore.tidy(1)
        assertEquals(320.toByte(), read(DataSpec(mediaUri("1", "", ""))))
        assertEquals(listOf(320, 320, 320), rates)
        assertEquals(83L, CarStore.used.value)
        assertEquals(setOf(320), CarStore.stored(1))
    }

    @Test fun preloadCheckRetiresAnOpenCopyOnlyForNewEntries() {
        CarStore.writer(1, 320)!!.cache()
        val uri = mediaUri("1", "", "")
        val playing = source()
        try {
            playing.open(DataSpec(uri))
            total = 83
            CarStore.check(1, Long.MAX_VALUE, preload())
            CarStore.tidy(null)
            assertTrue(CarStore.leaving(1))
            assertEquals(100L, CarStore.used.value)
            // 新条目走普通取流，原来的读者和它的后续 Range 仍用旧文件。
            assertEquals(1.toByte(), read(DataSpec(mediaUri("1", "", ""))))
            val sample = ByteArray(1)
            assertEquals(1, playing.read(sample, 0, 1))
            assertEquals(320.toByte(), sample[0])
            assertEquals(320.toByte(), read(DataSpec(uri).subrange(50)))
        } finally { playing.close(); CarStore.ended(uri) }
        CarStore.tidy(null)
        assertEquals(0L, CarStore.used.value)
    }

    @Test fun lateVersionCheckCannotInvalidateAReplacementAfterClear() {
        CarStore.writer(1, 320)!!.cache()
        onAudio = {
            assertFalse(Thread.holdsLock(CarStore))
            onAudio = null
            CarStore.clear(null)
            CarStore.writer(1, 320)!!.cache()
            total = 101
        }
        CarStore.check(1, Long.MAX_VALUE)
        assertEquals(setOf(320), CarStore.stored(1))
    }

    @Test fun lateDriverExitLeavesNewDriverInControl() = runBlocking {
        val player = ExoPlayer.Builder(app).build()
        try {
            val item = NasTrack(1, "歌", "", "", "", 0).mediaItem(true)
            player.setMediaItem(item)
            val first = launch { drive(app, player) }
            suspend fun waitForDriver(old: (() -> Unit)?) = withTimeout(5_000) {
                while (CarStore.stopAhead == null || CarStore.stopAhead === old) delay(5)
                requireNotNull(CarStore.stopAhead)
            }
            val old = waitForDriver(null)
            val next = launch { drive(app, player) }
            val current = waitForDriver(old)
            CarStore.writer(1, 128)!!.cache()
            CarNet.lost()
            val spec = DataSpec(item.localConfiguration!!.uri)
            read(spec)
            first.cancelAndJoin()
            assertSame(current, CarStore.stopAhead)
            assertTrue(CarNet.offline.value)
            assertNotNull(CarStore.playingCopy(spec.uri))
            next.cancelAndJoin()
            assertNull(CarStore.stopAhead)
            assertNull(CarStore.playingCopy(spec.uri))
            assertFalse(CarNet.offline.value)
        } finally { player.release() }
    }

    @Test fun aLoginPageCannotInvalidateGoodAudio() {
        CarStore.writer(1, 320)!!.cache()
        type = "text/html"
        assertThrows(IOException::class.java) { CarStore.check(1, Long.MAX_VALUE) }
        assertEquals(setOf(320), CarStore.stored(1))
    }

    @Test fun rangeReopensKeepTheCopyUntilThisPlayEnds() {
        CarStore.writer(1, 128)!!.cache()
        val spec = DataSpec(mediaUri("1", "", ""))
        CarNet.lost()
        assertEquals(128.toByte(), read(spec))
        CarNet.back()
        assertEquals(128.toByte(), read(spec.subrange(25)))
        assertEquals("128", CarStore.playingCopy(spec.uri)?.getQueryParameter("kbps"))
        CarStore.ended(spec.uri)
        assertNull(CarStore.playingCopy(spec.uri))
        assertEquals(320.toByte(), read(spec))
        assertEquals(listOf(128, 320), rates)
    }

    @Test fun explicitCopiesSurvivePressureAndPlayAtHomeEvenWithAutomaticStorageOff() = runBlocking(Dispatchers.IO) {
        CarStore.writer(1, 192)!!.cache()
        CarStore.writer(2, 192)!!.cache()
        val owner = CarLibrary.owner(link)
        val songs = listOf(1L, 3L).map { NasTrack(it, "歌", "", "", "a", 0) }
        val key = KeepKey("playlist", "p")
        CarLibrary.select(owner, key, "歌单", "", ListeningQueue(songs), 320)
        CarStore.selectionChanged()
        val free = CarStore.freeSpace
        try {
            CarStore.freeSpace = { spareSpace(it.totalSpace) + 10 }
            val failure = assertThrows(IOException::class.java) { CarStore.writer(3, 320)!!.cache() }
            assertEquals(90L, generateSequence<Throwable>(failure) { it.cause }.filterIsInstance<NoRoom>().first().shortage)
            assertEquals(setOf(1L), CarStore.tracks())
            CarMode.choose(app, CarKeep.Off)
            CarStore.clear(null)
            NasPlayback.connection = NasConnection(link.copy(server = link.server.copy(web = false)), fake)
            assertEquals(192.toByte(), read(DataSpec(mediaUri("1", "", ""))))
            assertEquals(listOf(192, 192, 320), rates)
            CarLibrary.remove(owner, key)
            CarStore.selectionChanged()
            CarStore.tidy(null)
            assertTrue(CarStore.tracks().isEmpty())
        } finally { CarStore.freeSpace = free }
    }

    @Test fun tooLargeToFitNeverSacrificesAutomaticSongs() = runBlocking(Dispatchers.IO) {
        CarStore.writer(1, 320)!!.cache()
        CarKeeper.select(app, NasTrack(3, "大歌", "", "", "", 0))
        val free = CarStore.freeSpace
        try {
            CarStore.freeSpace = { spareSpace(it.totalSpace) + 10 }
            total = 500
            for (id in listOf(2L, 3L)) {
                assertThrows(IOException::class.java) { CarStore.writer(id, 320)!!.cache() }
                assertEquals(setOf(1L), CarStore.tracks())
            }
        } finally { CarStore.freeSpace = free }
    }

    private fun part(rate: Int) {
        val uri = android.net.Uri.parse(MEDIA_ORIGIN).buildUpon().appendQueryParameter("track", "1")
            .appendQueryParameter("kbps", rate.toString()).build()
        val from = source()
        try {
            from.open(DataSpec(uri))
            assertEquals(10, from.read(ByteArray(10), 0, 10))
        } finally { from.close(); CarStore.ended(uri) }
    }

    private fun original() = DataSpec(android.net.Uri.parse(MEDIA_ORIGIN).buildUpon()
        .appendQueryParameter("track", "1").appendQueryParameter("kbps", "0").build())

    @Test fun sharedDtsTracksKeepTheVerifiedMp3AsTheirNormalCopy() {
        // A shared album has no standalone original. Its MP3 has no fallback marker.
        tag = "\"verified-mp3\""
        CarStore.writer(1, 0)!!.cache()
        assertEquals(setOf(0), CarStore.stored(1))
        CarNet.lost()
        assertEquals(0.toByte(), read(original().subrange(24)))
        assertEquals(listOf(0), rates)
    }

    @Test fun fallbackSeekNeverReadsOrSpoilsALaterOriginal() {
        val spec = original()
        val playing = source()
        fallback = true
        tag = "\"mp3\""
        try {
            playing.open(spec)
            assertEquals(10, playing.read(ByteArray(10), 0, 10))
        } finally { playing.close() }
        // The player still has buffered MP3. No media-item transition occurred.
        fallback = false
        tag = "\"dts\""
        type = "audio/vnd.dts"
        CarStore.writer(1, 0)!!.cache()
        assertEquals(setOf(0), CarStore.stored(1))
        assertThrows(SongChanged::class.java) {
            try {
                playing.open(spec.subrange(10))
                playing.read(ByteArray(1), 0, 1)
            } finally { playing.close() }
        }
        assertFalse(CarStore.spoil(spec.uri))
        assertEquals(setOf(0), CarStore.stored(1))
        val calls = rates.size
        assertEquals(42.toByte(), read(spec.subrange(10)))
        assertEquals(calls, rates.size)
    }

    @Test fun fallbackReopensCheckTheNetworkVersionEvenWhenStorageWasOff() {
        val spec = original()
        val http = androidx.media3.datasource.okhttp.OkHttpDataSource.Factory(NasPlayback.calls).createDataSource()
        val playing = CarStore.Source(http)
        fun sample(at: Long): Byte {
            try {
                playing.open(spec.subrange(at))
                val bytes = ByteArray(1)
                assertEquals(1, playing.read(bytes, 0, 1))
                return bytes[0]
            } finally { playing.close() }
        }

        CarMode.choose(app, CarKeep.Off)
        fallback = true
        tag = "\"mp3\""
        assertEquals(0.toByte(), sample(0))
        CarMode.choose(app, CarKeep.Half)
        fallback = false
        type = "audio/vnd.dts"
        tag = "\"dts\""
        CarStore.writer(1, 0)!!.cache()
        fallback = true
        type = "audio/mpeg"
        tag = "\"mp3\""
        assertEquals(0.toByte(), sample(25))
        tag = "\"another-mp3\""
        assertThrows(SongChanged::class.java) { sample(50) }
        assertFalse(CarStore.spoil(spec.uri))
        assertEquals(setOf(0), CarStore.stored(1))
    }

    @Test fun fallbackPlayingDoesNotLockOrOwnTheOriginalSlot() {
        val spec = original()
        val playing = source()
        fallback = true
        tag = "\"mp3\""
        try {
            playing.open(spec)
            assertEquals(10, playing.read(ByteArray(10), 0, 10))
            fallback = false
            tag = "\"dts\""
            type = "audio/vnd.dts"
            CarStore.writer(1, 0)!!.cache()
            assertEquals(setOf(0), CarStore.stored(1))
            assertFalse(CarStore.spoil(spec.uri))
            val bytes = ByteArray(10)
            assertEquals(10, playing.read(bytes, 0, bytes.size))
            assertEquals(0.toByte(), bytes[0])
        } finally { playing.close() }
        assertEquals(setOf(0), CarStore.stored(1))
        assertEquals(listOf(0, 0), rates) // one playback and one writer, no second fetch on handover
    }

    @Test fun fallbackPlaysWithoutOccupyingOriginalSpans() {
        val uri = android.net.Uri.parse(MEDIA_ORIGIN).buildUpon().appendQueryParameter("track", "1")
            .appendQueryParameter("kbps", "0").build()
        fallback = true
        tag = "\"mp3\""
        total = 50
        read(DataSpec(uri))
        CarStore.ended(uri)
        assertEquals(0L, CarStore.used.value)
        assertTrue(CarStore.stored(1).isEmpty())
        assertThrows(IOException::class.java) { CarStore.writer(1, 0)!!.cache() }
        assertEquals(0L, CarStore.used.value)
        fallback = false
        type = "audio/vnd.dts"
        tag = "\"dts\""
        total = 100
        CarStore.writer(1, 0)!!.cache()
        assertEquals(setOf(0), CarStore.stored(1))
        assertEquals(100L, CarStore.used.value)
    }

    @Test fun sameLengthOriginalWithNewETagCannotResumeThePreviousFile() {
        tag = "\"one\""
        part(0)
        tag = "\"two\""
        val error = assertThrows(IOException::class.java) { CarStore.writer(1, 0)!!.cache() }
        assertTrue(generateSequence<Throwable>(error) { it.cause }.any { it is SongChanged })
        assertEquals(0L, CarStore.used.value)
        CarStore.writer(1, 0)!!.cache()
        assertEquals(setOf(0), CarStore.stored(1))
    }

    @Test fun rangePastNewEndDiscardsOnlyTheFragmentAndRestarts() {
        part(320)
        rejectRange = true
        val error = assertThrows(IOException::class.java) { CarStore.writer(1, 320)!!.cache() }
        assertTrue(generateSequence<Throwable>(error) { it.cause }.any { it is SongChanged })
        assertEquals(0L, CarStore.used.value)
        CarStore.writer(1, 320)!!.cache()
        assertEquals(setOf(320), CarStore.stored(1))
    }

    @Test fun preload416DropsTheOldPrefixAndTheNextAttemptStartsAtZero() {
        part(320)
        total = 5
        rejectRange = true
        val error = assertThrows(IOException::class.java) { CarStore.writer(1, 320, preload = preload())!!.cache() }
        assertTrue(generateSequence<Throwable>(error) { it.cause }.any { it is SongChanged })
        assertEquals(listOf(320, 320), rates)
        assertEquals(0L, CarStore.used.value)
        CarStore.writer(1, 320, preload = preload())!!.cache()
        assertEquals(5L, CarStore.used.value)
        assertEquals(setOf(320), CarStore.stored(1))
    }

    @Test fun latePreload416LeavesANewlySelectedDownloadAlone() {
        part(320)
        rejectRange = true
        onAudio = { runBlocking { CarKeeper.select(app, NasTrack(1, "小路", "", "", "", 0)) } }
        assertThrows(IOException::class.java) { CarStore.writer(1, 320, preload = preload())!!.cache() }
        CarStore.clear(null)
        assertTrue(CarStore.kept(1))
        assertEquals(10L, CarStore.used.value)
        assertFalse(CarStore.leaving(1))
    }

    @Test fun truncatedUnfinishedFragmentIsDiscardedBeforeResume() = runBlocking(Dispatchers.IO) {
        CarKeeper.select(app, NasTrack(1, "短歌", "", "", "", 0))
        part(320)
        CarStore.release()
        val fragment = java.io.File(app.noBackupFilesDir, "car_songs").walkTopDown().single { it.extension == "exo" }
        java.io.RandomAccessFile(fragment, "rw").use { it.setLength(3) }
        CarStore.open(app)
        assertEquals(0L, CarStore.used.value)
        CarStore.writer(1, 320)!!.cache()
        CarStore.flush()
        assertEquals(100L, CarStore.used.value)
        assertEquals(setOf(320), CarStore.stored(1))
    }

    @Test fun truncatedRecentFragmentIsFetchedAgainWithoutLosingTheOtherPart() = runBlocking(Dispatchers.IO) {
        part(320)
        CarStore.writer(1, 320)!!.cache()
        CarKeeper.select(app, NasTrack(1, "短歌", "", "", "", 0))
        CarStore.release()
        val fragment = java.io.File(app.noBackupFilesDir, "car_songs").walkTopDown().single { it.extension == "exo" && it.length() == 90L }
        java.io.RandomAccessFile(fragment, "rw").use { it.setLength(12) }
        CarStore.open(app)
        assertTrue(CarStore.stored(1).isEmpty())
        assertEquals(10L, CarStore.used.value)
        CarStore.writer(1, 320)!!.cache()
        assertEquals(setOf(320), CarStore.stored(1))
        assertEquals(3, rates.size)
    }

    @Test fun spaceIsReservedUntilWritersClose() {
        val free = CarStore.freeSpace
        val player = source()
        try {
            CarStore.freeSpace = { spareSpace(it.totalSpace) + 150 }
            player.open(DataSpec(mediaUri("1", "", "")))
            assertEquals(50L, CarStore.available())
            assertThrows(IOException::class.java) { CarStore.writer(2, 320)!!.cache() }
            assertTrue(CarStore.stored(2).isEmpty())
        } finally { player.close(); CarStore.freeSpace = free }
    }

    @Test fun corruptionPreservesOriginalAndRebuildsKeptSongsBeforeEviction() = runBlocking {
        val song = NasTrack(1, "保留", "歌手", "专辑", "abc", 180000)
        CarStore.writer(1, 192)!!.cache()
        CarKeeper.select(app, song) // 从自动副本转为特意存，之前连歌名都没有。
        CarStore.writer(2, 320)!!.cache()
        CarStore.release()
        val db = java.io.File(app.noBackupFilesDir, "car_library.db")
        val broken = ByteArray(4096) { 42 }
        db.writeBytes(broken)
        NasPlayback.connection = NasConnection(link.copy(token = "new"), fake)
        CarStore.open(app)
        CarStore.clear(null)
        assertEquals(setOf(1L), CarStore.tracks())
        assertEquals(song, CarStore.songs.value.single().song)
        assertTrue(app.noBackupFilesDir.listFiles()!!.any { it.name.startsWith("car_library.db.") && it.readBytes().contentEquals(broken) })
        val usage = CarKeeper.usage(app).single()
        assertEquals(1, usage.stored)
        assertEquals(song, CarLibrary.tasks(usage.owner).getValue(1).song)
        CarKeeper.select(app, song.copy(id = 3))
        assertEquals(2, CarKeeper.usage(app).single().total)
        CarKeeper.deleteKept(app, usage.owner)
        assertTrue(CarStore.tracks().isEmpty())
    }

    @Test fun onlyRequestedPartialAndCompleteCopiesAreProtected() = runBlocking(Dispatchers.IO) {
        part(192)
        part(320)
        CarKeeper.select(app, NasTrack(1, "歌", "", "", "", 0))
        assertEquals(20L, CarStore.used.value)
        assertEquals(10L, CarKeeper.usage(app).single().bytes)
        CarStore.clear(null)
        assertEquals(10L, CarStore.used.value)
        CarStore.writer(1, 192)!!.cache()
        CarStore.clear(null)
        assertEquals(setOf(192), CarStore.stored(1))
        assertEquals(100L, CarStore.used.value)
    }

    @Test fun failedCacheMarkKeepsDeletionPendingUntilTheIndexIsWritable() = runBlocking(Dispatchers.IO) {
        val song = NasTrack(1, "路上", "", "", "", 0)
        CarStore.describe(song)
        CarStore.writer(1, 320)!!.cache()
        CarStore.clear(1)
        assertTrue(CarStore.leaving(1))
        StandaloneDatabaseProvider(app).use { provider ->
            val db = provider.writableDatabase
            val table = db.rawQuery("SELECT name FROM sqlite_master WHERE type='table' AND name LIKE 'ExoPlayerCacheIndex%'", null).use {
                assertTrue(it.moveToFirst())
                it.getString(0)
            }
            db.execSQL("CREATE TRIGGER blocked BEFORE INSERT ON $table BEGIN SELECT RAISE(ABORT,'full'); END")
            try {
                CarKeeper.select(app, song)
                assertTrue(CarStore.leaving(1))
                // SimpleCache 先改内存再落盘，第二次回读也不能当作写成功。
                CarStore.selectionChanged()
                assertTrue(CarStore.leaving(1))
                CarStore.tidy(null)
                assertEquals(100L, CarStore.used.value)
            } finally { db.execSQL("DROP TRIGGER blocked") }
        }
        CarStore.selectionChanged()
        assertFalse(CarStore.leaving(1))
        CarStore.release()
        CarStore.open(app)
        assertEquals(setOf(320), CarStore.stored(1))
    }

    @Test fun failedBadCopyWriteStillSwitchesCopiesAndSkipsWithoutDeleting() = runBlocking {
        val song = NasTrack(1, "放不了", "", "", "", 0)
        val next = song.copy(id = 2)
        CarKeeper.select(app, song)
        CarStore.writer(1, 320)!!.cache()
        CarStore.writer(1, 192)!!.cache()
        CarStore.writer(2, 320)!!.cache()
        CarNet.lost()
        val player = ExoPlayer.Builder(app).build()
        try {
            player.setMediaItems(listOf(song.mediaItem(true), next.mediaItem(true)))
            player.play()
            val file = java.io.File(app.noBackupFilesDir, "car_library.db")
            SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
                db.execSQL("CREATE TRIGGER blocked BEFORE INSERT ON unplayable BEGIN SELECT RAISE(ABORT,'full'); END")
                val spec = DataSpec(player.currentMediaItem!!.localConfiguration!!.uri)
                assertEquals(320.toByte(), read(spec))
                assertTrue(CarStore.spoil(spec.uri))
                CarKeeper.select(app, next)
                assertEquals(192.toByte(), read(spec))
                coroutineScope {
                    CarDriver(player, this).onPlayerError(PlaybackException("坏副本", null,
                        PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED))
                }
                assertTrue(CarStore.unplayable(1))
                db.execSQL("DROP TRIGGER blocked")
            }
            coroutineScope { CarDriver(player, this).step() }
            assertEquals(1, player.currentMediaItemIndex)
            CarKeeper.retry(1)
            assertEquals(setOf(320, 192), CarStore.stored(1))
            assertEquals(listOf(320, 192, 320), rates)
        } finally { player.release() }
    }

    @Test fun offlineDecoderFailureSkipsToAStoredSongIncludingRepeatedSteps() = runBlocking {
        val song = NasTrack(1, "本机不能解码", "", "", "", 0)
        val next = song.copy(id = 2)
        CarKeeper.select(app, song)
        CarStore.writer(1, 0)!!.cache()
        CarStore.writer(2, 320)!!.cache()
        CarNet.lost()
        val player = ExoPlayer.Builder(app).build()
        try {
            player.setMediaItems(listOf(song.mediaItem(true), next.mediaItem(true)))
            player.play()
            val uri = player.currentMediaItem!!.localConfiguration!!.uri
            read(DataSpec(uri))
            assertTrue(CarStore.playable(uri))
            val failure = PlaybackException("decoder", com.trackferry.audio.DecodeError(),
                PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED)
            coroutineScope { CarDriver(player, this).onPlayerError(failure) }
            coroutineScope { CarDriver(player, this).step() }
            assertEquals(1, player.currentMediaItemIndex)
            assertEquals(listOf(0, 320), rates)
            assertEquals(200L, CarStore.used.value)
        } finally { player.release() }
    }

    @Test fun rejectedOriginalIsNotAPlayableCopyOfTheCompatibilityRequest() = runBlocking {
        val song = NasTrack(1, "曲目", "", "", "", 0)
        CarStore.writer(1, 0)!!.cache()
        CarNet.lost()
        val original = song.mediaItem(true).localConfiguration!!.uri
        val compatible = original.buildUpon().appendQueryParameter("compat", "1").build()
        assertTrue(CarStore.playable(original))
        assertFalse(CarStore.playable(compatible))
    }


    @Test fun compatiblePlaybackUsesStoredCompressedBytesInsteadOfRequestingOrOpeningTheOriginal() = runBlocking {
        CarStore.writer(1, 0)!!.cache()
        CarStore.writer(1, 192)!!.cache()
        val original = mediaUri("1", "", "")
        val compatible = original.buildUpon().appendQueryParameter("compat", "1").build()
        CarNet.lost()
        val spec = DataSpec(compatible)
        assertTrue(CarStore.playable(compatible))
        assertEquals(192.toByte(), read(spec))
        assertEquals(192.toByte(), read(spec.subrange(12)))
        assertEquals(listOf(0, 192), rates)
    }

    @Test fun badKeptAudioSurvivesReconciliationSkipsAndWaitsForUserRetry() = runBlocking {
        val song = NasTrack(1, "车机不支持", "", "", "", 0)
        val next = song.copy(id = 2)
        CarKeeper.select(app, song)
        CarStore.writer(1, 320)!!.cache()
        CarStore.writer(2, 320)!!.cache()
        val uri = mediaUri("1", "", "")
        read(DataSpec(uri))
        assertFalse(CarStore.spoil(uri))
        CarStore.release()
        CarStore.open(app)
        assertEquals(200L, CarStore.used.value)
        CarNet.lost()
        val monitor = launch(Dispatchers.IO) { CarKeeper.monitor(app) { _, _ -> } }
        val player = ExoPlayer.Builder(app).build()
        try {
            val state = withTimeout(5000) { CarKeeper.state.first { it.total == 1 } }
            assertEquals(KeepPhase.Failed, state.songs.getValue(1).phase)
            player.setMediaItems(listOf(song.mediaItem(true), next.mediaItem(true)))
            player.play()
            coroutineScope { CarDriver(player, this).step() }
            assertEquals(1, player.currentMediaItemIndex)
            assertEquals(setOf(2L), CarStore.tracks())
            CarKeeper.retry(1)
            assertEquals(setOf(1L, 2L), CarStore.tracks())
            assertEquals(listOf(320, 320), rates)
            val auto = mediaUri("2", "", "")
            read(DataSpec(auto))
            assertTrue(CarStore.spoil(auto))
            assertTrue(CarStore.stored(2).isEmpty())
        } finally { monitor.cancelAndJoin(); player.release() }
    }

    @Test fun noSpaceForArtworkStillLeavesItToRetry() = runBlocking {
        CarKeeper.select(app, NasTrack(1, "歌", "歌手", "", "", 0, "album"))
        CarStore.writer(1, 320)!!.cache()
        val free = CarStore.freeSpace
        try {
            CarStore.freeSpace = { spareSpace(it.totalSpace) }
            assertThrows(IOException::class.java) { CarStore.dress(NasPlayback.connection!!, 1) }
        } finally { CarStore.freeSpace = free }
        CarStore.dress(NasPlayback.connection!!, 1)
        assertEquals(2, extras.count { it.endsWith("/cover/album") })
    }

    @Test fun offlineUnselectUsesNamedLocalServerAndEstimatesExcludeOnlineAndDuplicates() = runBlocking {
        val song = NasTrack(1, "歌", "", "", "", 180_000)
        val songs = listOf(song, song, song.copy(id = 2), song.copy(id = 0, online = "online"))
        assertEquals(KeepEstimate(14_400_000, 0), CarKeeper.estimate(app, songs, 320))
        assertEquals(KeepEstimate(8_640_000, 0), CarKeeper.estimate(app, songs, 192))
        assertEquals(KeepEstimate(0, 2), CarKeeper.estimate(app, songs, 0))
        CarStore.writer(1, 0)!!.cache()
        assertEquals(KeepEstimate(100, 1), CarKeeper.estimate(app, songs, 0))
        CarStore.writer(2, 0)!!.cache()
        assertEquals(KeepEstimate(200, 0), CarKeeper.estimate(app, songs, 0))
        val free = CarStore.freeSpace
        try {
            CarStore.freeSpace = {
                assertNotSame(android.os.Looper.getMainLooper().thread, Thread.currentThread())
                spareSpace(it.totalSpace) + 1234
            }
            assertEquals(1234L, CarKeeper.available(app))
        } finally { CarStore.freeSpace = free }
        CarKeeper.select(app, song)
        val usage = CarKeeper.usage(app).single()
        assertEquals(link.server.name, usage.name)
        NasPlayback.connection = null
        assertTrue(runCatching { CarKeeper.retry() }.exceptionOrNull() is IllegalStateException)
        assertTrue(runCatching { CarKeeper.select(app, song) }.exceptionOrNull() is IllegalStateException)
        CarKeeper.unselect(KeepKey.song(1), usage.owner)
        assertTrue(CarKeeper.usage(app).isEmpty())
    }

    @Test fun failedReplacementKeepsThePlayableRateAcrossReopen() = runBlocking {
        CarKeeper.select(app, NasTrack(1, "歌", "", "", "", 0))
        CarStore.writer(1, 320)!!.cache()
        CarMode.keepQuality(app, 192)
        CarKeeper.rekeep(CarLibrary.owner(link), listOf(1), 192)
        CarStore.writer(1, 192)!!.cache()
        val spec = DataSpec(mediaUri("1", "", ""))
        assertEquals(192.toByte(), read(spec))
        CarStore.spoil(spec.uri)
        CarStore.release()
        CarStore.open(app)
        assertEquals(setOf(320), CarStore.stored(1))
        assertFalse(CarStore.unplayable(1))
        assertEquals(320.toByte(), read(spec))
        CarStore.ended(spec.uri)
        val monitor = launch(Dispatchers.IO) { CarKeeper.monitor(app) { _, _ -> } }
        try {
            val state = withTimeout(5000) { CarKeeper.state.first { it.total == 1 } }
            assertEquals(KeepPhase.Failed, state.songs.getValue(1).phase)
            assertTrue(state.songs.getValue(1).fallback)
            assertEquals(1L, state.queue(KeepKey.song(1))!!.tracks.single().id)
            CarKeeper.retry(1)
            assertEquals(192.toByte(), read(spec))
            assertEquals(listOf(320, 192), rates)
        } finally { monitor.cancelAndJoin() }
    }

    @Test fun rekeepRestartsUnfinishedAndUnplayableSongsWhenGiven() = runBlocking {
        val song = NasTrack(1, "歌", "", "", "", 0)
        CarKeeper.select(app, song)
        CarKeeper.select(app, song.copy(id = 2))
        part(320)
        CarStore.writer(2, 320)!!.cache()
        val spec = DataSpec(mediaUri("2", "", ""))
        read(spec)
        CarStore.spoil(spec.uri)
        CarMode.keepQuality(app, 192)
        CarKeeper.rekeep(CarLibrary.owner(link), listOf(1, 2), 192)
        val tasks = CarLibrary.tasks(CarLibrary.owner(link))
        assertEquals(listOf(192, 192), tasks.values.map { it.kbps })
        assertTrue(tasks.values.all { it.phase == KeepPhase.Pending })
        CarStore.writer(2, 192)!!.cache()
        assertEquals(setOf(192), CarStore.stored(2))
    }

    @Test fun qualityChangePrefersTheNewRateOnlyWhenReady() = runBlocking {
        CarKeeper.select(app, NasTrack(1, "歌", "", "", "", 0))
        CarStore.writer(1, 320)!!.cache()
        CarMode.keepQuality(app, 192)
        CarKeeper.rekeep(CarLibrary.owner(link), listOf(1), 192)
        CarStore.clear(null)
        assertEquals(setOf(320), CarStore.stored(1))
        val first = DataSpec(mediaUri("1", "", ""))
        assertEquals(320.toByte(), read(first))
        CarStore.writer(1, 192)!!.cache()
        assertEquals(100L, CarKeeper.usage(app).single().bytes)
        CarStore.clear(1)
        assertEquals(320.toByte(), read(first.subrange(50)))
        CarStore.ended(first.uri)
        CarStore.tidy(null)
        assertEquals(100L, CarStore.used.value)
        assertEquals(setOf(192), CarStore.stored(1))
        assertEquals(192.toByte(), read(DataSpec(mediaUri("1", "", ""))))
        assertEquals(listOf(320, 192), rates)
    }

    @Test fun rebuildingOwnerTableUsesExistingCacheKeys() = runBlocking(Dispatchers.IO) {
        CarStore.writer(1, 320)!!.cache()
        CarStore.release()
        assertTrue(java.io.File(app.noBackupFilesDir, "car_library.db").delete())
        CarStore.open(app)
        assertEquals(320.toByte(), read(DataSpec(mediaUri("1", "", ""))))
        assertEquals(listOf(320), rates)
    }

    @Test fun userCanRemoveOnlyOtherServersOrOnlyAutomaticCopies() = runBlocking {
        val first = NasTrack(1, "本机", "歌手", "", "", 0)
        val second = link.copy(server = link.server.copy(pin = "b"))
        CarKeeper.select(app, first)
        withContext(Dispatchers.IO) {
            CarStore.writer(1, 192)!!.cache()
            CarStore.writer(2, 192)!!.cache()
        }
        CarKeeper.clearAutomatic()
        assertEquals(setOf(1L), CarStore.tracks())
        val usage = CarKeeper.usage(app, except = second).single()
        assertEquals(100L, usage.bytes)
        assertTrue(CarKeeper.usage(app, except = link.copy(token = "new")).isEmpty())
        NasPlayback.connection = NasConnection(second, fake)
        CarKeeper.select(app, first)
        withContext(Dispatchers.IO) {
            CarStore.tidy(null)
            CarStore.writer(1, 320)!!.cache()
        }
        CarKeeper.deleteKept(app, usage.owner)
        assertEquals(setOf(320), CarStore.stored(1))
        assertEquals(100L, CarKeeper.usage(app).single().bytes)
        assertEquals(100L, CarStore.used.value)
        CarKeeper.deleteKept(app, CarKeeper.usage(app).single().owner)
        assertTrue(CarKeeper.usage(app).isEmpty())
        assertTrue(CarStore.tracks().isEmpty())
    }

    @Test fun explicitSongSurvivesSwitchOffVerifiedRejectionAndPairingAgain() = runBlocking {
        val original = link.copy(server = link.server.copy(pin = "a".repeat(64)))
        NasPlayback.connection = NasConnection(original, fake)
        val song = NasTrack(1, "车里的歌", "", "", "", 0)
        CarKeeper.select(app, song)
        withContext(Dispatchers.IO) {
            CarStore.describe(song)
            CarStore.writer(1, 192)!!.cache()
            CarStore.writer(2, 320)!!.cache()
            CarMode.choose(app, false)
            CarStore.wipe()
            CarStore.release()
            CarMode.choose(app, true)
            CarStore.open(app)
        }
        assertEquals(setOf(1L), CarStore.tracks())
        val player = ExoPlayer.Builder(app).build()
        try {
            player.setMediaItem(song.mediaItem(true))
            player.play()
            coroutineScope {
                val remote = TvRemote(app, player, this) {}
                remote.begin()
                try { withTimeout(5000) { NasPlayback.revoked.first { it } } } finally { remote.close() }
            }
            assertNull(NasPlayback.connection)
            assertEquals(100L, CarKeeper.usage(app).single().bytes)
            withContext(Dispatchers.IO) {
                CarStore.release()
                NasPlayback.connection = NasConnection(original.copy(server = original.server.copy(), token = "new"), fake)
                CarStore.open(app)
                CarStore.tidy(null)
                assertEquals(192.toByte(), read(DataSpec(mediaUri("1", "", ""))))
            }
            assertEquals(listOf(192, 320), rates)
            assertEquals(song.title, CarStore.songs.value.single().song.title)
        } finally { player.release() }
    }

    @Test fun sameCoverIdOnAnotherServerCannotReadThePreviousArtwork() = runBlocking(Dispatchers.IO) {
        val song = NasTrack(1, "歌", "歌手", "", "", 0, "album")
        CarKeeper.select(app, song)
        CarStore.describe(song)
        CarStore.writer(1, 320)!!.cache()
        CarStore.dress(NasPlayback.connection!!, 1)
        CarNet.lost()
        val other = NasConnection(link.copy(server = link.server.copy(pin = "b")), fake)
        NasPlayback.connection = other
        CarStore.open(app)
        assertNull(other.artwork("album", true))
        val original = NasConnection(link.copy(token = "renewed"), fake)
        NasPlayback.connection = original
        CarStore.open(app)
        assertNotNull(original.artwork("album", true))
    }
}
