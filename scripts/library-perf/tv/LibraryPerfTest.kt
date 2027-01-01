package com.trackferry.tv

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import kotlin.system.measureNanoTime

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class LibraryPerfTest {
    @Test fun readPages() {
        val dir = File(requireNotNull(System.getenv("TF_PERF_FIXTURE")))
        val pages = listOf("shelf", "playlists", "tracks", "search", "root").associateWith {
            File(dir, "tv-$it.json").readBytes()
        }
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val bytes = pages.getValue(request.url.pathSegments.last())
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(bytes.toResponseBody()).build()
        }.build()
        val nas = NasConnection(CarPageKit.link(), http)
        val result = JSONObject()
        fun time(key: String, run: () -> Unit) {
            result.put("tvClient.$key", measureNanoTime(run) / 1e6)
        }
        time("shelf") { check(nas.shelf(0).picks.isNotEmpty()) }
        time("page") { check(nas.allTracks(1, "added").items.size == 50) }
        time("search") { check(nas.search("海").tracks.isNotEmpty()) }
        time("root") { check(runBlocking { nas.folderDetail() }.children.isNotEmpty()) }
        File(dir, "tv.json").writeText(result.toString())
    }
}
