package com.trackferry.nativeapp.player

import com.trackferry.nativeapp.data.readSession
import com.trackferry.nativeapp.network.ClientApiService
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class CatalogPlaybackTest {
    @Test fun mediaPagesIncludeTheLastSongAndRejectOverflow() {
        assertEquals(5000..5029, mediaRange(100, 50, 5030))
        assertTrue(mediaRange(101, 50, 5030).isEmpty())
        assertTrue(mediaRange(Int.MAX_VALUE, Int.MAX_VALUE, 5030).isEmpty())
        assertTrue(mediaRange(-1, 50, 5030).isEmpty())
    }

    @Test fun searchUsesAnActualPlayableLibraryMatch() {
        fun hit(json: String) = ClientApiService.parseTrackObject(JSONObject(json), "", "", "original")
        val list = listOf(hit("""{"id":4,"title":"虚构之歌"}"""), hit("""{"id":2,"title":"虚构","restricted":true}"""),
            hit("""{"online":"music:99","title":"虚构"}"""), hit("""{"id":7,"title":"虚构"}"""))
        assertEquals("7", list.songMatch("虚构")?.id)
        assertNull(list.subList(1, 3).songMatch("虚构"))
    }

    private fun head() = JSONObject("""{"id":"sample","rev":1,"check":"a","total":1001,"mode":"loop","index":1000,
        "at":1010,"position_ms":80,"seq":7,"round":2}""")

    private fun page(from: Int, limit: Int) = head().put("window", JSONArray().apply {
        for (n in from until from + limit) put(JSONObject().put("slot", n + 10).put("index", n).put("round", 2)
            .put("id", n % 500 + 1).put("title", "虚构曲目$n").put("playable", true))
    })

    @Test fun sessionPreservesOccurrenceAndLastPage() = runBlocking {
        val calls = mutableListOf<Pair<Int, Int>>()
        val queue = readSession(head()) { _, first, limit -> calls.add(first to limit); page(first, limit) }
        assertEquals(listOf(0 to 500, 500 to 500, 1000 to 1), calls)
        assertEquals(1000, queue.index)
        assertEquals(queue.tracks.first().id, queue.tracks.last().id)
        assertEquals(1010, queue.slots.last())
        assertEquals(80L, queue.position)
    }

    @Test fun changedOrIncompleteWindowNeverBecomesAQueue() = runBlocking {
        for (fault in 0..4) {
            val result = runCatching {
                readSession(head()) { _, first, limit ->
                    if (first == 0) page(first, limit) else when (fault) {
                        0 -> page(0, limit)
                        1 -> page(first, limit).put("rev", 2)
                        2 -> page(first, limit - 1)
                        3 -> throw java.io.IOException("虚构断线")
                        else -> page(first, limit).also {
                            if (first == 1000) it.getJSONArray("window").getJSONObject(0).put("playable", false)
                        }
                    }
                }
            }
            assertTrue(result.isFailure)
        }
    }
}
