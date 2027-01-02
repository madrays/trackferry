package com.trackferry.tv

import okhttp3.HttpUrl.Companion.toHttpUrl
import kotlinx.coroutines.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.buffer
import okio.source
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32], manifest = Config.NONE)
class LargeFolderTest {
    @get:Rule val files = TemporaryFolder()

    @Test fun titlesOver32MiBAreReadableThroughTheLastSong() {
        val data = files.newFile()
        val title = "春日列车经过山野".repeat(33)
        data.bufferedWriter().use { out ->
            out.write("""{"folder":{"id":"f","name":"山谷","direct_tracks":50000,"direct_mvs":1,"total_mvs":1},
                "videos":[{"id":9223372036854775806,"name":"列车","duration_ms":5000000000,
                "size":9007199254740993,"width":1920,"height":1080,"track_id":50000,"cover":"a"}],"tracks":[""")
            for (id in 1..50000) {
                if (id != 1) out.write(",")
                out.write("""{"id":$id,"title":"$title","duration_ms":62000,"cover":"c"}""")
            }
            out.write("""],"resume":{"track_id":50000,"position_ms":1234}}""")
        }
        assertTrue(data.length() > 32L * 1024 * 1024)
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(data.source().buffer().asResponseBody(null, data.length())).build()
        }.build()
        val nas = NasConnection(TvLink(Server("http://127.0.0.1".toHttpUrl(), "", ""), ""), http)
        var first: TvFolderDetail? = null
        val detail = runBlocking { nas.folderDetail("f", onPreview = { first = it }) }
        assertEquals(50000, first?.folder?.directTracks)
        assertTrue(checkNotNull(first).tracks.size in 1 until detail.tracks.size)
        assertEquals(detail.videos, first?.videos)
        assertEquals(MvItem(Long.MAX_VALUE - 1, "列车", "", "", "", 1920, 1080, 5000000000L,
            9007199254740993L, 50000L, "a"), detail.videos.single())
        // 旧服务端仍发整层，电视只留当前页；最后一页也要读到完整的长标题和尾部断点。
        assertEquals(TV_BROWSE_PAGE, detail.tracks.size)
        assertEquals(50000, detail.trackTotal)
        val last = runBlocking { nas.folderDetail("f", page = FolderPage(50000 - TV_BROWSE_PAGE)) }
        assertEquals(TV_BROWSE_PAGE, last.tracks.size)
        assertEquals(50000L, last.tracks.last().id)
        assertEquals(title, last.tracks.last().title)
        assertEquals(50000L, detail.resumeTrackId)
        assertEquals(1234L, detail.resumePositionMs)
    }

    @Test fun longPlaybackUsesServerSelectionWithoutChangingTheBrowsePageOrResume() = runBlocking {
        val rows = (150001..170000).joinToString(",") { """{"id":$it,"title":"歌曲$it"}""" }
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val url = chain.request().url
            val body = when {
                url.queryParameter("track_from") != null -> {
                    assertEquals("500", url.queryParameter("track_from"))
                    assertEquals("歌曲", url.queryParameter("track_q"))
                    """{"folder":{"id":"f","direct_tracks":170000},"track_from":500,"track_total":501,
                        "tracks":[{"id":170000,"title":"歌曲170000"}]}"""
                }
                url.queryParameter("browse") != null -> {
                    assertEquals("1", url.queryParameter("window"))
                    """{"from":0,"total":170000,"tracks":[{"id":1,"title":"歌曲1"}],"resume":{"index":169999,"track_id":170000,"position_ms":321}}"""
                }
                else -> {
                    assertEquals("170000", url.queryParameter("track_id"))
                    assertEquals("recursive", url.queryParameter("only"))
                    assertEquals("1", url.queryParameter("window"))
                    """{"index":19999,"total":170000,"tracks":[$rows],"playlist_id":"libfolder:f:recursive",
                        "listening":{"remember":true},"resume":{"index":169999,"track_id":170000,"position_ms":321}}"""
                }
            }
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody()).build()
        }.build()
        val nas = NasConnection(TvLink(Server("http://127.0.0.1".toHttpUrl(), "", ""), ""), http)
        val page = nas.folderDetail("f", page = FolderPage(500, "歌曲"))
        assertEquals(501, page.trackTotal)
        assertEquals(500, page.trackOffset)
        val song = page.tracks.single()
        val browse = nas.listeningQueue(Collection("旅途", "playlist", "p"), selection = TvSelection(browse = 0))
        assertEquals(169999, browse.resumeIndex)
        val queue = nas.listeningQueue(Collection("旅途", "folder", "f"), "recursive", TvSelection(trackId = song.id))
        assertEquals(170000, queue.total)
        assertEquals(MAX_QUEUE, queue.tracks.size)
        assertEquals(song.id, queue.tracks[queue.startIndex].id)
        assertEquals(queue.startIndex, queue.resumeIndex)
        assertEquals(321L, queue.resumePosition)
        assertEquals("libfolder:f:recursive", queue.playlist)
    }

    @Test fun shortQueuesAndOldServerRefusalsKeepTheirMeaning() = runBlocking {
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val url = chain.request().url
            val short = url.queryParameter("source") == "folder"
            val body = if (short) """{"tracks":[{"id":1,"title":"甲"},{"id":2,"title":"乙"}],
                "resume":{"track_id":1,"position_ms":321}}"""
                else """{"error":"large_queue","message":"请缩小范围"}"""
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(if (short) 200 else 400).message("local")
                .body(body.toResponseBody()).build()
        }.build()
        val nas = NasConnection(TvLink(Server("http://127.0.0.1".toHttpUrl(), "", ""), ""), http)
        val item = Collection("旅途", "folder", "f")
        val queue = nas.listeningQueue(item, "direct", TvSelection(trackId = 2))
        assertEquals(listOf(1L, 2L), queue.tracks.map { it.id })
        assertEquals(1, queue.startIndex)
        assertEquals(0, queue.resumeIndex)
        val error = runCatching {
            nas.listeningQueue(Collection("全部歌曲", "library"), selection = TvSelection(trackId = 2, order = "name"))
        }.exceptionOrNull()
        assertEquals("large_queue", (error as? TvHttpError)?.code)
    }

    @Test fun reorderedFieldsRulesAndOnlineQueueEntriesSurviveStreaming() {
        val body = """{"tracks":[{"title":"甲","id":8,"cover":"c","duration_ms":1000},
            {"title":"乙","id":0,"online":"demo:b","source":"demo","by_name":true},
            {"title":"甲","id":8}],"playlist_id":"p","name":"旅途",
            "listening":{"remember":true,"ordered":true},"resume":{"online":"demo:b","position_ms":321},
            "about":{"summary":"山谷","points":["晨光"]}}"""
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody()).build()
        }.build()
        val nas = NasConnection(TvLink(Server("http://127.0.0.1".toHttpUrl(), "", ""), ""), http)
        val queue = runBlocking { nas.listeningQueue(Collection("旅途", "playlist", "p")) }
        assertEquals(listOf(8L, 0L, 8L), queue.tracks.map { it.id })
        assertTrue(queue.ordered && queue.tracks[1].byName)
        assertEquals(1, queue.resumeIndex)
        assertEquals(321L, queue.resumePosition)
        assertEquals("p", queue.playlist)
        assertEquals(listOf("晨光"), queue.about?.points)
    }

    private fun folder(body: String) = runBlocking {
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody()).build()
        }.build()
        NasConnection(TvLink(Server("http://127.0.0.1".toHttpUrl(), "", ""), ""), http).folderDetail()
    }

    @Test fun decimalMillisecondsSurviveStreaming() {
        val d = folder("""{"folder":{"id":"f"},"tracks":[{"id":8,"title":"晨光","duration_ms":180000.0}]}""")
        assertEquals(180000L, d.tracks.single().duration)
        assertEquals(0, d.folder.directMvs)
        assertEquals(0, d.folder.totalMvs)
        assertTrue(d.videos.isEmpty())
    }

    @Test fun onlyVideosUnderAChildDoNotCountAsLocalSongsOrVideos() {
        val root = folder("""{"folder":{"id":"all","total_mvs":1,"child_count":1},
            "children":[{"id":"fld:mv:root","name":"MV 文件夹","source":"mv","direct_mvs":1,"total_mvs":1}]}""")
        assertEquals(1, root.folder.totalMvs)
        assertEquals(0, root.folder.directMvs)
        assertTrue(root.tracks.isEmpty() && root.videos.isEmpty())
        val child = root.children.single()
        assertEquals("fld:mv:root", child.id)
        assertEquals("mv", child.source)
        assertEquals(1, child.directMvs)
        assertEquals(0, child.totalTracks)
        val d = folder("""{"videos":[{"id":3,"name":"初雪","container":"mkv","video":"hevc","audio":"aac"}],
            "folder":{"id":"fld:mv:root","source":"mv","direct_mvs":1,"total_mvs":1}}""")
        assertTrue(d.tracks.isEmpty())
        assertEquals(MvItem(3, "初雪", "mkv", "hevc", "aac", 0, 0, 0), d.videos.single())
    }

    @Test fun directDownloadReadsFilteredPagesWithoutVideosOrSubfolders() = runBlocking {
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val offset = request.url.queryParameter("track_from")!!.toInt()
            assertEquals("歌曲", request.url.queryParameter("track_q"))
            val rows = (offset + 1..minOf(offset + TV_BROWSE_PAGE, 501)).joinToString(",") { """{"id":$it,"title":"歌曲$it"}""" }
            val body = """{"folder":{"id":"f","name":"山谷","direct_tracks":25000,"total_tracks":35000},
                "children":[{"id":"c","name":"子目录","direct_tracks":10000}],"videos":[{"id":900,"name":"歌曲"}],
                "track_from":$offset,"track_total":501,"tracks":[$rows]}"""
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK").body(body.toResponseBody()).build()
        }.build()
        val nas = NasConnection(CarPageKit.link(), http)
        val first = nas.folderDetail("f", page = FolderPage(500, "歌曲"))
        assertEquals((1L..501L).toList(), nas.directDownload(first, "歌曲").map { it.id })
    }

    @Test fun matchingNamesKeepsOnlyLocalVideosAndSongsInServerOrder() {
        val d = folder("""{"folder":{"id":"music","source":"files","direct_tracks":2,"total_tracks":3,
            "direct_mvs":3,"total_mvs":4},"children":[{"id":"sub","name":"Lake","total_mvs":1}],
            "tracks":[{"id":1,"title":"Cloud"},{"id":2,"title":"Lake"}],
            "videos":[{"id":2,"name":"Lake II"},{"id":3,"name":"Cloud","track_id":2},
            {"id":1,"name":"Lake I","track_id":1}]}""")
        val found = d.matching(" lake ")
        assertEquals(listOf(2L, 1L), found.videos.map { it.id })
        assertEquals(listOf(2L), found.tracks.map { it.id })
        assertTrue(found.children.isEmpty())
        assertEquals(4, found.folder.totalMvs)
        assertEquals(3, found.folder.totalTracks)
        assertTrue(d.matching("晴").videos.isEmpty())
        assertSame(d, d.matching(""))
    }

    @Test fun folderSummaryAndDirectVideoUseTheTvRoute() {
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val url = chain.request().url
            val body = when (url.encodedPath) {
                "/music/api/tv/v1/shelf" -> """{"folders_enabled":true,"folders_available":false}"""
                "/music/api/tv/v1/playlists" -> "{}"
                "/music/api/tv/v1/folders/tree" -> {
                    assertEquals("1", url.queryParameter("summary"))
                    """{"enabled":true,"available":true}"""
                }
                else -> error("意外的请求")
            }
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody()).build()
        }.build()
        val nas = NasConnection(TvLink(Server("http://127.0.0.1/music/".toHttpUrl(), "", ""), ""), http)
        assertTrue(nas.shelf(1).foldersAvailable)
        val request = okhttp3.Request.Builder().url(mvUrl(null, Long.MAX_VALUE)).header("Range", "bytes=30-").build()
        val stream = nas.mv(request).request()
        assertEquals("/music/api/tv/v1/mv/video/9223372036854775807/stream", stream.url.encodedPath)
        assertNull(stream.url.query)
        assertEquals("bytes=30-", stream.header("Range"))
    }

    @Test fun folderQueuesIgnoreVideosEvenWhenTheirNumbersOverlap() {
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val body = """{"videos":[{"id":8,"name":"夜航"},{"id":9,"track_id":8,"name":"橙光"}],
                "tracks":[{"id":8,"title":"晨光"}],"resume":{"track_id":9,"position_ms":2000}}"""
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody()).build()
        }.build()
        val nas = NasConnection(TvLink(Server("http://127.0.0.1".toHttpUrl(), "", ""), ""), http)
        for (only in listOf("direct", "recursive")) {
            val queue = runBlocking { nas.listeningQueue(Collection("山谷", "folder", "a"), only) }
            assertEquals(listOf("晨光"), queue.tracks.map { it.title })
            assertEquals(-1, queue.resumeIndex)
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
            val nas = NasConnection(TvLink(Server("http://127.0.0.1".toHttpUrl(), "", ""), ""), http)
            val job = launch(Dispatchers.IO) {
                if (detail) nas.folderDetail() else nas.listeningQueue(Collection("旅途", "playlist", "p"))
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
