package com.trackferry.nativeapp.network

import com.trackferry.nativeapp.data.NetworkRepository
import com.trackferry.nativeapp.model.RouteKind
import com.trackferry.nativeapp.model.RouteStatus
import com.trackferry.nativeapp.model.ServerConfig
import kotlinx.coroutines.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.net.SocketTimeoutException

class FolderReadTest {
    @get:Rule val files = TemporaryFolder()
    private val base = "http://127.0.0.1"

    private fun repository(service: ClientApiService) = NetworkRepository(files.root, service, RouteSelector(service),
        { ServerConfig(lanUrl = base, deviceToken = "demo", serverId = "fake") },
        { RouteStatus(RouteKind.Lan, base, serverId = "fake") })

    private fun api(body: () -> String) = ClientApiService(OkHttpClient.Builder().addInterceptor { chain ->
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200)
            .message("OK").body(body().toResponseBody()).build()
    }.build())

    @Test fun timeoutWithoutMirrorDoesNotBecomeMissingFolder() = runBlocking {
        var fail = true
        val service = api {
            if (fail) throw SocketTimeoutException()
            """{"folder":{"id":"fld:files:root","direct_tracks":0},"children":[],"tracks":[]}"""
        }
        val repo = repository(service)
        assertTrue(repo.loadFolderDetail("root").exceptionOrNull() is SocketTimeoutException)
        assertTrue(repo.loadFoldersTree().exceptionOrNull() is SocketTimeoutException)
        fail = false
        assertEquals("fld:files:root", repo.loadFolderDetail("root").getOrThrow().folder.id)
    }

    @Test fun incompleteFolderMustNotLookEmpty() = runBlocking {
        for (body in listOf("{}", """{"folder":{"id":"d","direct_tracks":2},"tracks":[{"id":1}]}""")) {
            assertTrue(api { body }.getFolderDetail(base, "demo", "d").isFailure)
        }
    }

    @Test fun mirrorAndNetworkKeepOrderDuplicateIdsAndLargeNumbers() {
        val id = 9007199254740993L
        val folder = """{"tracks":[{"id":$id,"title":"甲","favorite":true,"duration_ms":1000},
            {"id":3,"title":"乙","duration_ms":3000},{"id":$id,"title":"甲","duration_ms":1000}],
            "children":[{"id":"c","name":"子目录","preview_covers":["cover"]}],
            "folder":{"id":"d","direct_tracks":3},"resume":{"track_id":3,"position_ms":123}}"""
        val service = api { folder }
        val network = runBlocking { service.getFolderDetail(base, "demo", "d").getOrThrow() }
        val offline = """{"ok":true,"data":$folder}""".reader().libraryJson(mirror = true) {
            service.readFolder(it, base, "", "original", null, null)
        }
        assertEquals(network, offline)
        assertTrue(network.videos.isEmpty())
        assertEquals(0, network.folder.directMvs)
        assertEquals(0, network.children.single().totalMvs)
        assertEquals(listOf(id.toString(), "3", id.toString()), offline.tracks.map { it.id })
        assertTrue(offline.tracks.first().isFavorite)
        assertEquals(5000L, offline.durationMs)
        assertEquals(1, offline.indexFor(offline.resume))
        assertEquals(123L, offline.resume?.positionMs)
        assertEquals(1, offline.children.single().previewCoverUrls.size)
    }

    @Test fun videoOnlyBranchUsesReturnedIdsAndHasNoSongQueue() = runBlocking {
        val root = """{"id":"all","total_mvs":1,"child_count":1}"""
        val child = """{"id":"v:concert","parent_id":"all","source":"mv","name":"MV 文件夹","direct_mvs":1,"total_mvs":1}"""
        val tree = api { """{"available":true,"root_id":"all","nodes":[$root,$child]}""" }
            .getFoldersTree(base, "demo").getOrThrow()
        assertEquals(0, tree.nodes.first().directMvs)
        assertEquals(1, tree.nodes.first().totalMvs)
        val branch = folder("""{"folder":$root,"children":[$child],"tracks":[]}""")
        assertTrue(branch.videos.isEmpty())
        assertEquals(tree.nodes.last(), branch.children.single())
        assertEquals(0, branch.children.single().totalTracks)
        val leaf = folder("""{"folder":$child,"tracks":[],"videos":[{"id":9007199254740993,"name":"现场","audio":""}]}""")
        val video = leaf.videos.single()
        assertEquals(9007199254740993L, video.id)
        assertNull(video.trackId)
        assertNull(video.coverUrl)
        assertEquals("", video.video)
        assertEquals(-1, leaf.indexFor(null))
        assertEquals("$base/api/client/v1/mv/video/9007199254740993/stream",
            api { "" }.folderVideoStreamUrl("$base/", video.id))
    }

    @Test fun previewIncludesHeaderVideosAndOnlyQueriesKeepSongsSeparate() = runBlocking {
        val songs = (1..520).joinToString(",") { """{"id":$it,"title":"第 $it 首","duration_ms":1000}""" }
        val body = """{"folder":{"id":"music","source":"files","direct_tracks":520,"total_tracks":520,"direct_mvs":1,"total_mvs":2},
            "videos":[{"id":7,"track_id":9007199254740993,"cover":"art","name":"星河","container":"mkv",
            "video":"h264","audio":"aac","width":1920,"height":1080,"size":9007199254740995,"duration_ms":4800000000}],
            "tracks":[$songs]}"""
        val service = api { body }
        var preview: FolderDetailPayload? = null
        val detail = service.getFolderDetail(base, "demo", "music", onPreview = { preview = it }).getOrThrow()
        assertEquals(64, preview?.tracks?.size)
        assertEquals(detail.videos, preview?.videos)
        assertEquals(520_000L, detail.durationMs)
        assertEquals(1, detail.folder.directMvs)
        assertEquals(2, detail.folder.totalMvs)
        val item = detail.videos.single()
        assertEquals(7L, item.id)
        assertEquals(9007199254740993L, item.trackId)
        assertEquals(9007199254740995L, item.size)
        assertEquals(4800000000L, item.durationMs)
        assertEquals(service.coverUrl(base, "art"), item.coverUrl)
        assertEquals(1920 to 1080, item.width to item.height)
        for (recursive in listOf(false, true)) {
            val queue = service.getFolderDetail(base, "demo", "music", recursive = recursive,
                onPreview = { fail("播放队列必须等歌曲读完") }).getOrThrow()
            assertTrue(queue.videos.isEmpty())
            assertEquals((1..520).map(Int::toString), queue.tracks.map { it.id })
        }
    }

    @Test fun brokenTailCannotBePlayedAsAPartialFolder() = runBlocking {
        val songs = (1..80).joinToString(",") { """{"id":$it,"title":"第 $it 首"}""" }
        val service = api { """{"folder":{"id":"d","direct_tracks":2000},"tracks":[$songs,""" }
        var first: FolderDetailPayload? = null
        val result = service.getFolderDetail(base, "demo", "d", onPreview = { first = it })
        assertTrue(result.isFailure)
        assertEquals("1", first?.tracks?.first()?.id)
    }

    private fun folder(body: String) = runBlocking { api { body }.getFolderDetail(base, "demo", "d").getOrThrow() }

    @Test fun nullRowsAndReplacedTreeAreIgnored() = runBlocking {
        val body = """{"available":true,"nodes":[{"id":"a"}],"nodes":[null,{"id":"b"}]}"""
        assertEquals("b", api { body }.getFoldersTree(base, "demo").getOrThrow().nodes.single().id)
    }

    @Test(expected = CancellationException::class)
    fun cancellationIsNotAReadFailure() {
        runBlocking {
            val service = api { throw CancellationException() }
            service.getFolderDetail(base, "demo", "d")
        }
    }

    @Test fun nullFolderIdIsIncomplete() {
        assertTrue(runCatching { folder("""{"folder":{"id":null},"tracks":[]}""") }.isFailure)
    }

    @Test fun lastArraysReplaceEarlierRows() {
        val d = folder("""{"folder":{"id":"d","direct_tracks":1},
            "children":[{"id":"old"}],"children":null,"tracks":[{"id":1,"title":"晨光"}],
            "tracks":[{"id":2,"title":"晚风"}]}""")
        assertTrue(d.children.isEmpty())
        assertEquals("晚风", d.tracks.single().title)
    }

    @Test fun cancellingBlockedReadsClosesTheCall() = runBlocking {
        for (detail in listOf(true, false)) {
            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            lateinit var call: okhttp3.Call
            val http = OkHttpClient.Builder().addInterceptor { chain ->
                call = chain.call()
                started.countDown()
                release.await(5, TimeUnit.SECONDS)
                throw java.io.IOException()
            }.build()
            val service = ClientApiService(http)
            val repo = repository(service)
            val job = launch(Dispatchers.IO) {
                if (detail) repo.loadFolderDetail("d") else repo.loadFoldersTree()
            }
            try {
                assertTrue(started.await(5, TimeUnit.SECONDS))
                job.cancel()
                assertTrue(call.isCanceled())
            } finally {
                release.countDown()
                job.cancelAndJoin()
            }
        }
    }
}

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [35], application = android.app.Application::class)
class AndroidFolderJsonTest {
    @Test fun androidNullIsNotARealFolderId() {
        val api = ClientApiService(OkHttpClient())
        val result = runCatching {
            """{"folder":{"id":null},"tracks":[]}""".reader().libraryJson {
                api.readFolder(it, "", "", "original", null, null)
            }
        }
        assertTrue(result.isFailure)
    }
}
