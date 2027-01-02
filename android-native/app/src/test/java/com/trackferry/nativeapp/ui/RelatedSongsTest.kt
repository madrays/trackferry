package com.trackferry.nativeapp.ui

import com.trackferry.nativeapp.data.SandboxRepository
import com.trackferry.nativeapp.player.PlaybackStore
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class RelatedSongsTest {
    private val sample = SandboxRepository().library.value.tracks.first()
    private fun song(n: Int) = sample.copy(id = "$n", artist = "白帆", title = "晴天$n", sourceKey = "library")

    @Test fun excludeTheQueueUnavailableSongsAndEarlierRecommendationsAcrossSources() {
        val album = listOf(song(1), song(2), song(3), song(4).copy(restricted = true))
        val artist = listOf(song(2), song(3).copy(id = "online:demo:33"), song(5), song(6).copy(dead = "下架"))
        val popular = listOf(song(1).copy(id = "online:demo:11"), song(5), song(7))
        val groups = relatedGroups(listOf(song(1), song(2)), album, artist, popular)
        assertEquals(listOf(song(3),song(5),song(7)), groups.map { it.songs.single() })
    }

    @Test fun onlineResultsRequireTheSameArtistAndSkipMissingOrBlockedSongs() = runBlocking {
        val paths = mutableListOf<String>()
        val rows = relatedOnline(true, "春天", "白帆", "", "original") { path ->
            paths += path
            if ("online" in path) JSONObject("""{"items":[
                {"name":"春天","artist":"小舟","source":"demo","id":"1"},
                {"name":"春天","artist":"白帆","source":"demo","id":"2"}]}""")
            else JSONObject("""{"entries":[{"state":"online","key":"demo:12","title":"晴天"},
                {"state":"online","key":"demo:15","restricted":true},{"state":"missing","title":"错过"},
                {"state":"online","key":"demo:16","why":"失效"}]}""")
        }
        assertEquals(2, paths.size)
        assertEquals("/api/lists/album%3Ademo%3A2", paths.last())
        assertEquals("demo:12", rows.single().id)
    }

    @Test fun appendingDoesNotTakeOverPlaybackChangeProgressOrReorderOldSongs() {
        for (playing in listOf(false, true)) {
            val queue = listOf(song(1), song(2), song(3))
            val store = PlaybackStore(queue, initialIndex = 1, initialPositionMs = 15000)
            store.setOptimisticPlaying(playing)
            val before = store.state.value
            val clock = store.clock.value
            assertEquals(2, store.appendRelated(before, listOf(song(3), song(4), song(5), song(4))))
            assertEquals(before.copy(queue = queue + listOf(song(4),song(5))), store.state.value)
            assertSame(clock, store.clock.value)
            assertTrue(runCatching { store.appendRelated(before, listOf(song(6))) }.isFailure)
            val later = store.state.value
            store.setOutputTarget("speaker")
            assertTrue(runCatching { store.appendRelated(later, listOf(song(6))) }.isFailure)
            assertTrue(runCatching { store.appendRelated(store.state.value, listOf(song(6))) }.isFailure)
            assertEquals(5, store.state.value.queue.size)
        }
    }
}
