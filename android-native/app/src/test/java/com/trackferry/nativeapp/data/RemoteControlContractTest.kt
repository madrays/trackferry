package com.trackferry.nativeapp.data

import com.sun.net.httpserver.HttpServer
import com.trackferry.nativeapp.core.ListRules
import com.trackferry.nativeapp.model.OutputKind
import com.trackferry.nativeapp.model.OutputTarget
import com.trackferry.nativeapp.model.QualityTier
import com.trackferry.nativeapp.model.RouteKind
import com.trackferry.nativeapp.model.RouteStatus
import com.trackferry.nativeapp.model.ServerConfig
import com.trackferry.nativeapp.network.ClientApiService
import com.trackferry.nativeapp.network.RouteSelector
import com.trackferry.nativeapp.player.PlaybackStore
import com.trackferry.nativeapp.player.SleepTarget
import com.trackferry.nativeapp.player.waitToPause
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

class RemoteControlContractTest {
    private lateinit var server: HttpServer
    private lateinit var filesDir: File
    private val lastBody = AtomicReference("")

    @Before
    fun setUp() {
        filesDir = kotlin.io.path.createTempDirectory("tf_remote_control").toFile()
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = Executors.newCachedThreadPool()
            createContext("/api/client/v1/outputs/tv-1/commands") { exchange ->
                lastBody.set(exchange.requestBody.bufferedReader().use { it.readText() })
                val body = """{"confirmed":true}""".toByteArray(StandardCharsets.UTF_8)
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
            createContext("/api/devices/sp-1/control") { exchange ->
                lastBody.set(exchange.requestBody.bufferedReader().use { it.readText() })
                exchange.sendResponseHeaders(204, -1)
                exchange.close()
            }
            start()
        }
    }

    @After
    fun tearDown() {
        server.stop(0)
        filesDir.deleteRecursively()
    }

    private fun localRepository(): NetworkRepository {
        val base = "http://127.0.0.1:${server.address.port}"
        val service = ClientApiService()
        return NetworkRepository(
            filesDir = filesDir, apiService = service, routeSelector = RouteSelector(service),
            serverConfigProvider = { ServerConfig(lanUrl = base, serverId = "srv", deviceToken = "demo") },
            routeStatusProvider = { RouteStatus(RouteKind.Lan, base, serverId = "srv") },
        )
    }

    @Test fun libraryCreationSelectsTheRealTrackAndRandomUsesTheWholePool() = runBlocking {
        server.createContext("/api/client/v1/play-sessions") { exchange ->
            lastBody.set(exchange.requestBody.bufferedReader().use { it.readText() })
            val view = """{"id":"virtual","rev":2,"at":512,"index":512,"total":513,"round":0,
                "window":[{"slot":512,"index":512,"round":0,"id":71,"title":"虚构歌曲","playable":true}]}""".toByteArray()
            exchange.sendResponseHeaders(201, view.size.toLong())
            exchange.responseBody.use { it.write(view) }
        }
        val api = PlaySessions(localRepository().ListSession())
        val song = ClientApiService.parseTrackObject(JSONObject("""{"id":71,"title":"虚构歌曲"}"""), "", "", "original")
        api.library("name", song, com.trackferry.nativeapp.model.PlayMode.Sequential, 513)
        val request = JSONObject(lastBody.get())
        assertEquals(71, request.getInt("track_id"))
        assertEquals("name", request.getJSONObject("source").getString("sort"))
        assertFalse(request.has("start"))
        api.library("added", null, com.trackferry.nativeapp.model.PlayMode.Shuffle, null)
        val random = JSONObject(lastBody.get())
        assertEquals("random", random.getJSONObject("source").getString("type"))
        assertFalse(random.has("track_id"))
    }

    private fun serveLibraryPages(reply: (Int) -> JSONObject): List<Map<String, String>> {
        val requests = java.util.concurrent.CopyOnWriteArrayList<Map<String, String>>()
        server.createContext("/api/library/tracks") { exchange ->
            val query = exchange.requestURI.query.split('&').associate { it.substringBefore('=') to it.substringAfter('=') }
            requests.add(query)
            val body = reply(query.getValue("page").toInt()).toString().toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        return requests
    }

    private fun libraryPage(page: Int, total: Int, repeatFirst: Boolean = false): JSONObject {
        val size = ListRules.LIBRARY_PAGE
        val first = if (repeatFirst) 0 else (page - 1) * size
        val rows = org.json.JSONArray()
        for (id in first + 1..minOf(total, first + size)) rows.put(JSONObject().put("id", id).put("title", "歌曲$id"))
        return JSONObject().put("items", rows).put("total", total).put("page", page)
    }

    @Test fun legacyLibraryStopsAtTheLastFullOrPartialPage() = runBlocking {
        val size = ListRules.LIBRARY_PAGE
        val total = java.util.concurrent.atomic.AtomicInteger()
        val requests = serveLibraryPages { page -> libraryPage(page, total.get()) }
        val api = PlaySessions(localRepository().ListSession())
        for (count in listOf(size, size + 1, size * 2)) {
            total.set(count)
            val start = requests.size
            val songs = api.legacyLibrary("name", count)
            assertEquals((1..count).map { it.toString() }, songs.map { it.id })
            val pages = requests.drop(start)
            assertEquals(if (count == size) listOf("1") else listOf("1", "2"), pages.map { it["page"] })
            assertTrue(pages.all { it["size"] == size.toString() && it["sort"] == "name" })
        }
    }

    @Test fun legacyLibraryRejectsChangedTotalEvenWhenThePageIsFull() = runBlocking {
        val total = ListRules.LIBRARY_PAGE * 2 + 1
        val requests = serveLibraryPages { page -> libraryPage(page, if (page == 1) total else total + 1) }
        val api = PlaySessions(localRepository().ListSession())
        val failure = runCatching { api.legacyLibrary("added", total) }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
        assertEquals(listOf("1", "2"), requests.map { it["page"] })
    }

    @Test fun legacyLibraryUsesTheTailAndRejectsRepeatedPages() = runBlocking {
        val repeat = java.util.concurrent.atomic.AtomicBoolean()
        serveLibraryPages { page -> libraryPage(page, 309, repeat.get()) }
        val api = PlaySessions(localRepository().ListSession())
        val songs = api.legacyLibrary("added", 309)
        assertEquals("309", songs.last().id)
        assertEquals(309, songs.size)
        repeat.set(true)
        assertTrue(runCatching { api.legacyLibrary("added", 309) }.exceptionOrNull() is IllegalStateException)
    }

    @Test fun sessionRestoresAPausedPositionAndEditsOnlySelectedSlots() = runBlocking {
        val repository = localRepository()
        val calls = java.util.concurrent.CopyOnWriteArrayList<String>()
        val replies = java.util.concurrent.CopyOnWriteArrayList<JSONObject>()
        val path = "/api/client/v1/play-sessions"
        val view = JSONObject("""{"id":"set-a","rev":4,"check":"same","index":1,"at":11,"mode":"loop",
            "seq":6,"round":3,"total":3,"list":"虚构列表","position_ms":450}""")
        val rows = org.json.JSONArray().apply {
            for (n in 0 until 3) put(JSONObject().put("id", n + 1).put("title", "曲目$n")
                .put("index", n).put("slot", n + 10).put("round", 3).put("playable", true))
        }
        server.createContext(path) { exchange ->
            val route = exchange.requestURI.path.removePrefix(path)
            calls.add(exchange.requestMethod + route)
            val result = when (route) {
                "" -> JSONObject().put("sessions", org.json.JSONArray().put(view))
                "/set-a/restore" -> view
                "/set-a/window" -> JSONObject(view.toString()).put("window", rows)
                "/set-a/find" -> JSONObject().put("rev", 4).put("songs", org.json.JSONArray().put(rows.get(2)))
                "/set-a/ops" -> {
                    val body = JSONObject(exchange.requestBody.bufferedReader().use { it.readText() })
                    replies.add(body)
                    val ops = body.getJSONArray("ops")
                    JSONObject(view.toString()).put("seq", ops.getJSONObject(0).getLong("seq"))
                        .put("rev", if (ops.length() > 1) 5 else 4).put("total", 4 - ops.length())
                }
                else -> JSONObject()
            }
            val bytes = result.toString().toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        val sessions = PlaySessions(repository.ListSession())
        val entry = sessions.list().single()
        val restored = sessions.restore(entry.id)
        assertEquals(1, restored.index)
        assertEquals(450L, restored.position)
        assertEquals("2", restored.tracks[restored.index].id)
        assertEquals(listOf(2), sessions.find(restored, "曲目2"))
        sessions.report(restored, 1, 460, true)
        val edited = sessions.removeSlots(restored, 1, 480, true, setOf(0, 2), listOf(restored.tracks[1]), 0)
        assertEquals(listOf(11), edited.slots.toList())
        assertEquals(5L, edited.revision)
        val commands = replies.last().getJSONArray("ops")
        assertEquals(8L, commands.getJSONObject(0).getLong("seq"))
        assertTrue(commands.getJSONObject(0).getBoolean("paused"))
        assertEquals(listOf(10, 12), (1..2).map { commands.getJSONObject(it).getInt("slot") })
        assertTrue(commands.getJSONObject(1).getString("key") != commands.getJSONObject(2).getString("key"))
        sessions.remove(entry.id)
        assertEquals("DELETE/set-a", calls.last())
        assertTrue(calls.contains("POST/set-a/restore") && calls.contains("GET/set-a/window"))
    }

    @Test
    fun longCastListIsShownButNotMoved() = runBlocking {
        server.createContext("/api/client/v1/outputs/tv-1/snapshot") { exchange ->
            val body = """{"playback":{"revision":"r0@5","entry":"e","index":0,"count":1,"phase":"playing"},
                "items":[{"id":1,"title":"甲"}],"whole":false}""".toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        val repository = localRepository()
        assertEquals("甲", repository.tvSnapshot("tv-1").getOrThrow().tracks.single().title)
        assertTrue(repository.takeTvSnapshot("tv-1").exceptionOrNull()?.message.orEmpty().contains("20,000"))
    }

    @Test fun songTimerUsesTheCapturedDeviceAndRejectsAChangedTrack() = runBlocking {
        val repository = localRepository()
        server.createContext("/api/client/v1/outputs/tv-1/snapshot") { exchange ->
            val body = """{"playback":{"revision":"first","entry":"second","index":0,"count":1,
                "position_ms":5000,"phase":"playing"},"items":[{"id":17,"title":"虚构歌曲","duration_ms":5000}]}""".toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        val target = OutputTarget("tv-1", "虚构设备", "", OutputKind.Tv)
        val end = SleepTarget("tv-1", target.name, 0, 0, "17")
        assertTrue(runCatching { repository.waitToPause(target.copy(id = "tv-2"), end) }.isFailure)
        assertTrue(runCatching { repository.waitToPause(target, end.copy(trackId = "18")) }.isFailure)
        assertEquals("", lastBody.get())
        repository.waitToPause(target, end)
        val body = JSONObject(lastBody.get())
        assertEquals("pause", body.getString("action"))
        assertEquals("first", body.getString("revision"))
        assertEquals("second", body.getString("entry"))
    }

    @Test fun castLastWindowJumpsByAbsoluteIndexAndRejectsChangedRevision() = runBlocking {
        val repository = localRepository()
        var revision = "rev"
        server.createContext("/api/client/v1/outputs/tv-1/snapshot") { exchange ->
            val body = """{"from":22000,"playback":{"count":22001,"revision":"$revision","entry":"entry"},
                "items":[{"id":177,"title":"末首"}]}""".toByteArray()
            exchange.sendResponseHeaders(if (exchange.requestURI.query == "from=22000") 200 else 400, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        val state = NetworkRepository.TvSnapshot("tv-1", "rev", "entry", emptyList(), 0, 0,
            "playing", "order", null, "", null, false, whole = false, total = 22001)
        val owner = repository.ListSession()
        assertEquals("177", repository.tvWindow(owner, state, 22000).single().id)
        repository.tvQueueCommand(state, "jump", 22000).getOrThrow()
        assertEquals(22000, JSONObject(lastBody.get()).getInt("index"))
        revision = "changed"
        assertTrue(runCatching { repository.tvWindow(owner, state, 22000) }.isFailure)
    }

    @Test fun longTvPushPreservesRepeatedOnlineSongsAndTheirPositions() = runBlocking {
        val repository = localRepository()
        val song = ClientApiService.parseTrackObject(JSONObject("""{"id":71,"title":"曲库"}"""), "", "", "original")
        val online = song.copy(id = "online:demo:7", title = "远山", artist = "歌手", sourceKey = "demo")
        val rows = List(20001) { if (it == 10 || it == 20000) online else song }
        val tv = OutputTarget("tv-1", "测试电视", "", OutputKind.Tv)
        repository.handoffToRemote(tv, rows, 20000, 9123).getOrThrow()
        val sent = JSONObject(lastBody.get())
        assertEquals(19999, sent.getInt("index"))
        assertEquals(9123, sent.getInt("position_ms"))
        val items = sent.getJSONArray("items")
        assertEquals(20000, items.length())
        for (i in listOf(9, 19999)) {
            assertEquals("demo:7", items.getJSONObject(i).getString("online"))
            assertEquals("远山", items.getJSONObject(i).getString("title"))
        }
        assertFalse(items.getJSONObject(0).has("title"))
    }

    @Test fun relayUsesTheDeviceCommandAndNeverSendsOneSongAsTheWholeList() = runBlocking {
        val repository = localRepository()
        server.createContext("/api/client/v1/outputs/source/snapshot") { exchange ->
            val body = """{"playback":{"revision":"r4","entry":"e3","index":22000,"count":22001,"phase":"playing"},
                "items":[{"id":9,"title":"虚构末首"}],"whole":false}""".toByteArray()
            exchange.sendResponseHeaders(if (exchange.requestURI.query == "relay=1") 200 else 400, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        val source = repository.takeTvSnapshot("source").getOrThrow()
        assertFalse(source.whole)
        assertEquals(22001, source.total)
        assertEquals("9", source.tracks[source.index].id)
        val cast = OutputTarget("tv-1", "虚构设备", "", OutputKind.Cast)
        val from = JSONObject().put("output", "tv:source").put("revision", source.revision).put("entry", source.entry)
        repository.handoffToRemote(cast, source.tracks, 0, 80L, from = from).getOrThrow()
        val body = JSONObject(lastBody.get())
        assertEquals("load", body.getString("action"))
        assertEquals("e3", body.getJSONObject("from").getString("entry"))
        assertFalse(body.has("items"))
        assertTrue(body.getBoolean("wait_for_confirmation"))
        lastBody.set("")
        // 配对电视也由服务端从原设备取，不能把快照中的一首当作整份送走。
        repository.handoffToRemote(cast.copy(kind = OutputKind.Tv), source.tracks, 0, 80L, from = from).getOrThrow()
        val tv = JSONObject(lastBody.get())
        assertEquals("r4", tv.getJSONObject("from").getString("revision"))
        assertEquals("e3", tv.getJSONObject("from").getString("entry"))
        assertEquals(80L, tv.getLong("position_ms"))
        assertTrue(tv.getBoolean("wait_for_confirmation"))
        assertFalse(tv.has("items"))
    }

    @Test
    fun folderResumeUsesTrackIdentityAndRecursiveScope() = runBlocking {
        val id = "fld:files:root"
        server.createContext("/api/client/v1/folders/$id") { exchange ->
            lastBody.set(exchange.requestURI.query)
            val body = """{"folder":{"id":"$id"},"tracks":[{"id":2,"title":"乙"},{"id":1,"title":"甲"}],
                "listening":{"ordered":true,"remember":true},"playback_id":"libfolder:$id:recursive",
                "resume":{"recursive":true,"track_id":1,"index":0,"position_ms":3200}}""".toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        val queue = ClientApiService().getFolderDetail(
            "http://127.0.0.1:${server.address.port}", "demo", id, recursive = true,
        ).getOrThrow()
        val resume = requireNotNull(queue.resume)
        assertTrue(lastBody.get().contains("only=recursive"))
        assertTrue(resume.recursive && queue.listening.ordered)
        assertEquals("libfolder:$id:recursive", queue.playbackId)
        assertEquals(1, queue.indexFor(resume))
        assertEquals(-1, queue.indexFor(resume.copy(trackId = "missing")))
        val client = ClientApiService()
        val base = "http://127.0.0.1:${server.address.port}"
        client.getFolderDetail(base, "demo", id, recursive = false).getOrThrow()
        assertTrue(lastBody.get().contains("only=direct"))
        client.getFolderDetail(base, "demo", id).getOrThrow()
        assertFalse(lastBody.get().contains("only="))
        server.createContext("/api/client/v1/folders/tree") { exchange ->
            lastBody.set(exchange.requestURI.query)
            val body = """{"enabled":true,"available":true}""".toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        val summary = client.getFoldersTree(base, "demo", summary = true).getOrThrow()
        assertEquals("summary=1", lastBody.get())
        assertTrue(summary.enabled && summary.available && summary.nodes.isEmpty())
    }

    @Test
    fun remoteSeekUsesTheProtocolFieldForEachTargetType() = runBlocking {
        val baseUrl = "http://127.0.0.1:${server.address.port}"
        val config = ServerConfig(
            lanUrl = baseUrl,
            serverId = "srv-remote-control",
            deviceToken = "device-token",
            lanQuality = QualityTier.Original,
        )
        val route = RouteStatus(RouteKind.Lan, baseUrl, serverId = config.serverId)
        val repository = NetworkRepository(
            filesDir = filesDir,
            apiService = ClientApiService(),
            routeSelector = RouteSelector(ClientApiService()),
            serverConfigProvider = { config },
            routeStatusProvider = { route },
        )

        val tv = OutputTarget("tv-1", "电视", "", OutputKind.Tv)
        assertTrue(repository.sendRemoteControl(tv, "seek", positionMs = 12_345L).isSuccess)
        val tvBody = JSONObject(lastBody.get())
        assertEquals(12_345L, tvBody.getLong("position_ms"))
        assertFalse(tvBody.has("position"))

        val speaker = OutputTarget("sp-1", "音箱", "", OutputKind.XiaoAi)
        val store = PlaybackStore(initialQueue = emptyList())
        assertEquals(null, store.remotePlayAction(true, sandbox = false))
        store.setOutputTarget(speaker.id)
        store.showRemoteIdle()
        for (playing in listOf(true, false)) {
            val action = requireNotNull(store.remotePlayAction(playing, sandbox = false))
            assertTrue(repository.sendRemoteControl(speaker, action).isSuccess)
            assertEquals(if (playing) "play" else "pause", JSONObject(lastBody.get()).getString("action"))
            assertEquals(playing, store.state.value.isPlaying)
        }
        repository.setHomeControlAllowed(false)
        assertTrue(repository.sendRemoteControl(speaker, "play").isFailure)
        assertEquals("pause", JSONObject(lastBody.get()).getString("action"))
        repository.setHomeControlAllowed(true)
        assertTrue(repository.sendRemoteControl(speaker, "seek", positionMs = 23_456L).isSuccess)
        val speakerBody = JSONObject(lastBody.get())
        assertEquals(23_456L, speakerBody.getLong("position"))
        assertFalse(speakerBody.has("position_ms"))
    }
}
