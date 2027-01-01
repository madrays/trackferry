package com.trackferry.nativeapp.player

import android.app.Application
import android.content.ComponentName
import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ApplicationProvider
import com.trackferry.nativeapp.data.AudioCacheManager
import com.trackferry.nativeapp.data.FolderPlayback
import com.trackferry.nativeapp.data.InMemoryCacheIndexStore
import com.trackferry.nativeapp.data.NetworkRepository
import com.trackferry.nativeapp.data.SandboxAudioGenerator
import com.trackferry.nativeapp.model.ClientMeInfo
import com.trackferry.nativeapp.model.PlayMode
import com.trackferry.nativeapp.model.RouteKind
import com.trackferry.nativeapp.model.RouteStatus
import com.trackferry.nativeapp.model.ServerConfig
import com.trackferry.nativeapp.network.ClientApiService
import com.trackferry.nativeapp.network.FolderResumePayload
import com.trackferry.nativeapp.network.RouteSelector
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@androidx.annotation.OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class LargeFolderPlaybackTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val base = "http://127.0.0.1:1"
    private val count = 170_000
    private val playlist = "libfolder:demo:recursive"
    private val cache = AudioCacheManager(app.cacheDir, InMemoryCacheIndexStore())
    private val folder = FolderPlayback("demo", true, "title")
    @Volatile private var route = RouteStatus(RouteKind.Lan, base, serverId = "demo")
    @Volatile private var creation = JSONObject()
    @Volatile private var handoff = JSONObject()
    @Volatile private var paused = false
    @Volatile private var tvConfirmed = false
    private var fullRandom = false
    private val randomRequests = java.util.concurrent.CopyOnWriteArrayList<String>()
    @Volatile private var commandReply: ((JSONObject, okhttp3.Request) -> String)? = null
    @Volatile private var phonePaused = false
    @Volatile private var failure = 0
    private var index = 0
    private var shuffle = false
    private var position = 0L
    private fun slot(i: Int) = if (shuffle) (i + 90_000) % count else i
    private fun page(from: Int, limit: Int): String {
        val rows = (from until from + limit).joinToString(",") { i ->
            val id = slot(i) + 1
            """{"slot":${slot(i)},"index":$i,"round":0,"id":$id,"title":"歌曲$id","duration_ms":180000,"playable":true}"""
        }
        val mode = if (shuffle) "shuffle" else "order"
        return """{"id":"q","rev":1,"round":0,"seq":0,"total":$count,"at":${slot(index)},"index":$index,
            "position_ms":$position,"check":"same","mode":"$mode","window":[$rows]}"""
    }
    private val http = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        val url = request.url
        randomRequests.add(url.pathSegments.last())
        var status = 200
        fun body() = JSONObject(Buffer().also { request.body!!.writeTo(it) }.readUtf8())
        val result = when (url.pathSegments.last()) {
            "sync" -> {
                val from = url.queryParameter("cursor")?.toIntOrNull() ?: 0
                val end = minOf(from + 1000, count)
                val rows = (from + 1..end).joinToString(",") { n ->
                    """{"id":$n,"title":"歌曲$n","duration_ms":180000,"source_kind":"files","folder_rel":"demo/$n.flac"}"""
                }
                """{"version":1,"full_sync":true,"has_more":${end < count},"next_cursor":$end,"tracks":[$rows]}"""
            }
            "outputs" -> JSONObject("""{"speakers":[{"id":"speaker","online":true}],"tvs":[{"id":"tv","online":true}]}""")
                .apply { if (fullRandom) put("tv_full_random", true) }.toString()
            "commands" -> {
                handoff = body()
                commandReply?.invoke(handoff, request) ?: """{"confirmed":$tvConfirmed}"""
            }
            "play-sessions" -> {
                creation = body()
                if (failure != 0) {
                    status = failure
                    if (failure == 409) """{"error":"track_moved"}""" else "{}"
                } else {
                    position = if (creation.optBoolean("from_start")) 0 else creation.optLong("position_ms", 7200)
                    shuffle = creation.getString("mode") == "shuffle" && !creation.optBoolean("from_start")
                    index = when {
                        creation.optBoolean("from_start") || shuffle -> 0
                        else -> creation.optInt("track_id", 20000) - 1
                    }
                    if (creation.optJSONObject("source")?.optString("type") == "random")
                        JSONObject(page(index, 1)).put("total", 650).toString()
                    else page(index, 1)
                }
            }
            "window" -> page(url.queryParameter("from")!!.toInt(), url.queryParameter("limit")!!.toInt())
            "ops" -> {
                val op = body().getJSONArray("ops").getJSONObject(0)
                """{"rev":1,"seq":${op.getLong("seq")},"at":${op.getInt("slot")},"total":$count}"""
            }
            "control" -> """{"queue":{"total":$count,"next":[]},"state":"playing"}"""
            "handoff" -> if (request.method == "POST") {
                handoff = body()
                """{"confirmed":true}"""
            } else """{"whole":false,"run_id":8,"mode":"order","playlist_id":"$playlist","position_ms":7200,
                "index":0,"items":[{"id":20000}],"tracks":[{"id":20000,"title":"歌曲20000","duration_ms":180000}]}"""
            "pause" -> { paused = true; """{"confirmed":true}""" }
            else -> "{}"
        }
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status).message("local")
            .body(result.toResponseBody()).build()
    }.build()
    private val api = ClientApiService(http)
    private val repo = NetworkRepository(app, api, RouteSelector(api),
        { ServerConfig(lanUrl = base, deviceToken = "demo", serverId = "demo") }, { route },
        scope = CoroutineScope(Job().apply { cancel() }))
    private var media = MediaItem.EMPTY
    private fun phone(): PlaybackController {
        shadowOf(app).declareComponentUnbindable(ComponentName(app, TrackFerryPlaybackService::class.java))
        val phone = PlaybackController(app, PlaybackStore(), AudioDspController(), repo, SandboxAudioGenerator(app.cacheDir), cache)
        phone.attachExternalPlayer(object : ExoPlayer by ExoPlayer.Builder(app).build() {
            override fun setMediaItem(mediaItem: MediaItem) { media = mediaItem }
            override fun getCurrentMediaItem() = media
            override fun prepare() = Unit
            override fun play() = Unit
            override fun pause() { phonePaused = true }
            override fun getPlayWhenReady() = true
            override fun isPlaying() = true
        })
        return phone
    }

    // 播放器停止后仍可恢复上次列表。测试里模拟进程退出，额外释放队列和原生句柄。
    private fun PlaybackController.shutdown() {
        stopAndClear(keep = false)
        store.closeQueue()
        release()
        shadowOf(Looper.getMainLooper()).idle()
    }

    private suspend fun waitFor(done: () -> Boolean) = withTimeout(90_000L) {
        while (!done()) { shadowOf(Looper.getMainLooper()).idle(); delay(2) }
    }

    private suspend fun PlaybackController.startFolder(request: FolderPlayback) = coroutineScope {
        val loading = async { playLargeFolder(request) }
        waitFor { loading.isCompleted }
        loading.await()
    }

    @Test fun offlineMirrorStartsARecursiveQueueById() = runBlocking {
        val native = com.trackferry.nativeapp.core.TfCoreBridge.isNativeAvailable
        if (native) assertEquals(count, repo.syncLibrary().getOrThrow())
        route = RouteStatus(RouteKind.Offline, serverId = "demo")
        val downloaded = cache.putLocalFile("85000", byteArrayOf(1), "192", isPinned = true)
        val phone = phone()
        try {
            phone.startFolder(FolderPlayback("fld:files:root", true, "source", "85000"))
            if (!native) {
                // 普通 JVM 没有 SQLite 镜像，不能另起随机播放或把空列表当成功。
                assertTrue(phone.store.state.value.notice?.failed == true)
                assertTrue(phone.store.state.value.queue.isEmpty())
                assertEquals(0, creation.length())
                return@runBlocking
            }
            assertEquals(phone.store.state.value.notice?.text, count, phone.store.state.value.queue.size)
            assertEquals("85000", media.mediaId)
            assertEquals(downloaded.path, media.localConfiguration?.uri?.path)
            assertEquals("libfolder:fld:files:root:recursive", phone.playlist)
            assertEquals(0, creation.length())
        } finally {
            phone.shutdown()
            repo.clearLocalMirrorAndCaches()
        }
    }

    @Test fun folderAndLibraryStartAtTheSameMiddleSong() = runBlocking {
        repo.setHomeControlAllowed(false)
        for (isFolder in listOf(false, true)) {
            val phone = phone()
            try {
                phone.store.setPlayMode(PlayMode.Sequential)
                val song = FakeMvHost.track("85000").copy(sourceKey = "library")
                val runtime = Runtime.getRuntime()
                fun used(): Long { runtime.gc(); return runtime.totalMemory() - runtime.freeMemory() }
                val before = used()
                val started = System.nanoTime()
                if (isFolder) phone.startFolder(folder.copy(recursive = false, trackId = song.id))
                else phone.playLibrary(song, "name", true, count)
                waitFor { !phone.loadingLibrary }
                val elapsed = (System.nanoTime() - started) / 1_000_000
                println("folder=$isFolder $elapsed ms retained=${used() - before} bytes")
                assertEquals(phone.store.state.value.notice?.text, count, phone.store.state.value.queue.size)
                assertEquals(song.id, phone.store.state.value.currentTrack?.id)
                assertEquals(song.id, media.mediaId)
                val source = creation.getJSONObject("source")
                assertEquals(if (isFolder) "folder" else "library", source.getString("type"))
                assertEquals(85000, creation.getInt("track_id"))
                if (isFolder) {
                    assertFalse(source.getBoolean("recursive"))
                    assertEquals("title", source.getString("sort"))
                    assertEquals("libfolder:demo", phone.playlist)
                }
            } finally { phone.shutdown() }
        }
    }

    @Test fun oldServerRandomKeepsAll650Tracks() = tvRandom(false)
    @Test fun newServerRandomUsesTheSourceWithoutCreatingASession() = tvRandom(true)

    private fun tvRandom(supported: Boolean) = runBlocking {
        fullRandom = supported
        repo.refreshOutputs().getOrThrow()
        val phone = phone()
        try {
            phone.store.setOutputTarget("tv")
            var received = 0
            commandReply = { command, request ->
                received = when {
                    command.optJSONObject("from")?.optString("session") == "q" &&
                        creation.getJSONObject("source").getString("type") == "random" -> 650
                    supported && request.url.queryParameter("full_random") == "1" &&
                        command.optString("source") == "library_random" -> 650
                    else -> 500
                }
                """{"confirmed":true,"command":{"id":"random"}}"""
            }
            val random = async { phone.randomLibrary() }
            waitFor { random.isCompleted }
            random.await()
            assertEquals(650, received)
            assertEquals(if (supported) listOf("outputs", "commands") else listOf("outputs", "play-sessions", "commands"),
                randomRequests.filter { it in setOf("outputs", "commands", "ping", "play-sessions", "window") })
        } finally { phone.shutdown() }
    }

    @Test fun cancelledTvFolderUsesTheOriginalConnection() = cancelSource(true)
    @Test fun cancelledTvLibraryCannotWithdrawTheNewLoad() = cancelSource(false)

    private fun cancelSource(isFolder: Boolean) = runBlocking {
        repo.refreshOutputs().getOrThrow()
        val phone = phone()
        val gate = java.util.concurrent.CountDownLatch(1)
        val sent = java.util.concurrent.CopyOnWriteArrayList<Pair<String, JSONObject>>()
        commandReply = { command, request ->
            val first = sent.isEmpty()
            sent.add(request.url.host + ":" + request.url.port to command)
            if (first) check(gate.await(10, java.util.concurrent.TimeUnit.SECONDS))
            val id = if (first) "first" else "second"
            """{"confirmed":true,"command":{"id":"$id"}}"""
        }
        try {
            phone.store.setOutputTarget("tv")
            val song = FakeMvHost.track("7").copy(sourceKey = "library")
            val task = if (isFolder) async { phone.playLargeFolder(folder) } else null
            if (!isFolder) phone.playLibrary(song, "added", true, count)
            val cancel = if (isFolder) null else checkNotNull(phone.store.state.value.notice?.action)
            waitFor { sent.isNotEmpty() }
            assertEquals(if (isFolder) "folder" else "library", sent.first().second.getString("source"))
            (cancel ?: checkNotNull(phone.store.state.value.notice?.action)).run()
            if (isFolder) route = RouteStatus(RouteKind.Lan, "http://127.0.0.1:2", serverId = "demo")
            else {
                phone.playLibrary(song.copy(id = "8"), "added", true, count)
                waitFor { sent.size == 2 && !phone.loadingLibrary }
            }
            gate.countDown()
            withTimeout(5000) { waitFor { sent.any { it.second.optString("action") == "pause" } } }
            val (address, undo) = sent.single { it.second.optString("action") == "pause" }
            assertEquals("127.0.0.1:1", address)
            assertEquals("first", undo.getString("load_id"))
            if (task != null) {
                waitFor { task.isCompleted }
                task.await()
            }
        } finally {
            gate.countDown()
            phone.shutdown()
        }
    }

    @Test fun longTvRelayKeepsThePhonePlayingUntilConfirmed() = runBlocking {
        repo.refreshOutputs().getOrThrow()
        val phone = phone()
        try {
            phone.store.setPlayMode(PlayMode.Sequential)
            phone.startFolder(folder)
            phonePaused = false
            creation = JSONObject()
            for (confirmed in listOf(false, true)) {
                tvConfirmed = confirmed
                val moving = async { phone.switchOutputTo("tv") }
                waitFor { moving.isCompleted }
                assertEquals(confirmed, moving.await().isSuccess)
                assertEquals(confirmed, phonePaused)
                assertEquals(if (confirmed) "tv" else "local", phone.store.state.value.outputTargetId)
                assertEquals(0, creation.length())
                val items = handoff.getJSONArray("items")
                assertEquals(20000, items.length())
                assertEquals(20000, items.getJSONObject(handoff.getInt("index")).getInt("id"))
                assertEquals(playlist, handoff.getString("playlist_id"))
                assertEquals(7200L, handoff.getLong("position_ms"))
                assertTrue(handoff.getBoolean("wait_for_confirmation"))
                assertFalse(handoff.has("from"))
            }
            handoff = JSONObject()
            phone.startFolder(folder.copy(trackId = "170000"))
            assertEquals(0, creation.length())
            assertEquals("folder", handoff.getString("source"))
            assertEquals(170000, handoff.getInt("track_id"))
            assertEquals("recursive", handoff.getString("only"))
            assertEquals("title", handoff.getString("order"))
        } finally { phone.shutdown() }
    }

    @Test fun onlyANewFolderRoundHasNoStart() = runBlocking {
        repo.refreshOutputs().getOrThrow()
        val phone = phone()
        try {
            phone.store.setOutputTarget("speaker")
            phone.startFolder(folder)
            assertEquals("q", handoff.getJSONObject("from").getString("session"))
            assertEquals(7200L, handoff.getLong("position_ms"))
            assertEquals(0, handoff.optInt("index"))
            phone.startFolder(folder.copy(restart = true))
            assertEquals(-1, handoff.optInt("index"))
            assertEquals(0L, handoff.getLong("position_ms"))
            phone.startFolder(folder.copy(trackId = "20000"))
            assertEquals(0, handoff.optInt("index"))
        } finally { phone.shutdown() }
    }

    @Test fun resumeRelayRestartAndOfflineAdvanceKeepTheFullRound() = runBlocking {
        repo.refreshOutputs().getOrThrow()
        val phone = phone()
        try {
            phone.store.setPlayMode(PlayMode.Sequential)
            phone.startFolder(folder)
            assertFalse(creation.has("position_ms"))
            assertTrue(creation.getJSONObject("source").getBoolean("recursive"))
            assertEquals("20000", media.mediaId)
            assertEquals(7200L, phone.store.currentPositionMs())
            assertEquals(playlist, phone.playlist)
            ListeningArchive(app.filesDir, "demo", 7L).save(phone.store.state.value, phone.store.currentPositionMs(), phone.playlist, emptyList())
            for (target in listOf("speaker", "local")) {
                val moving = async { phone.switchOutputTo(target) }
                waitFor { moving.isCompleted }
                moving.await().getOrThrow()
                assertEquals(target, phone.store.state.value.outputTargetId)
            }
            assertTrue(paused)
            assertEquals("q", handoff.getJSONObject("from").getString("session"))
            assertEquals(playlist, handoff.getString("playlist_id"))
            assertEquals("output", creation.getJSONObject("source").getString("type"))
            assertEquals(count, phone.store.state.value.queue.size)
            assertEquals("20000", phone.store.state.value.currentTrack?.id)
            assertEquals(playlist, phone.playlist)
        } finally { phone.shutdown() }
        val other = phone()
        try {
            route = RouteStatus(RouteKind.Offline, serverId = "demo")
            val file = cache.putLocalFile("20001", byteArrayOf(1), "192", isPinned = true)
            other.listening.bind(ClientMeInfo(serverId = "demo", userId = 7), base) { true }
            assertEquals(playlist, other.playlist)
            assertEquals(7200L, other.store.currentPositionMs())
            assertEquals(count, other.store.state.value.queue.size)
            val next = other.store.computeNextIndex(autoAdvance = true)
            other.selectQueueIndex(next)
            assertEquals("20001", media.mediaId)
            assertEquals(file.path, media.localConfiguration?.uri?.path)
            other.store.removeFromQueue(next + 1)
            assertEquals(count - 1, other.store.state.value.queue.size)
            assertEquals("20003", other.store.state.value.queue[next + 1].id)
        } finally { other.shutdown() }
    }

    @Test fun shuffleUsesTheWholeFolderAndOldOrMovedResultsKeepIt() = runBlocking {
        val phone = phone()
        try {
            phone.store.setPlayMode(PlayMode.Shuffle)
            phone.startFolder(folder)
            checkShuffledQueue(phone)
            failure = 0
            phone.startFolder(folder.copy(restart = true, resume = FolderResumePayload(trackId = "20000", recursive = true)))
            assertTrue(creation.getBoolean("from_start"))
            assertFalse(creation.has("track_id"))
            assertEquals("1", phone.store.state.value.currentTrack?.id)
            assertEquals(PlayMode.Sequential, phone.store.state.value.playMode)
            assertEquals(0L, phone.store.currentPositionMs())
            phone.startFolder(folder.copy(resume = FolderResumePayload(trackId = "85000", recursive = true, positionMs = 4123)))
            assertEquals(85000, creation.getInt("track_id"))
            assertEquals(4123L, phone.store.currentPositionMs())
        } finally { phone.shutdown() }
    }

    private suspend fun checkShuffledQueue(phone: PlaybackController) {
        val state = phone.store.state.value
        assertEquals("90001", state.currentTrack?.id)
        assertEquals("90002", state.queue[phone.store.computeNextIndex()].id)
        assertEquals(0, state.originalRanks[80000])
        for (status in listOf(404, 409)) {
            failure = status
            phone.startFolder(folder.copy(trackId = "20001"))
            assertSame(state.queue, phone.store.state.value.queue)
            assertTrue(phone.store.state.value.notice?.failed == true)
        }
    }
}
