package com.trackferry.tv

import androidx.media3.exoplayer.ExoPlayer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class TvQueueTest {
    private fun song(id: Long) = CarPageKit.song(id).copy(artist = "歌手", album = "专辑")
    private fun withQueue(test: (ExoPlayer) -> Unit) {
        val player = ExoPlayer.Builder(RuntimeEnvironment.getApplication()).build()
        try {
            player.setMediaItems(listOf(1L, 2L, 1L).map { song(it).mediaItem(true) }, 1, 5400)
            test(player)
        } finally { player.release() }
    }

    @Test fun searchUsesSlotsBeforeAndBeyondTheUpcomingPage() = withQueue { player ->
        val items = MutableList(MAX_QUEUE) { player.getMediaItemAt(1) }
        items[0] = player.getMediaItemAt(0)
        items[items.lastIndex] = player.getMediaItemAt(2)
        assertEquals(listOf(0, items.lastIndex), queueMatches(items, " 歌 1 "))
        assertEquals(MAX_QUEUE, queueMatches(items, "专辑").size)
        assertEquals(MAX_QUEUE, queueMatches(items, "歌手").size)
        assertTrue(queueMatches(items, "不存在").isEmpty())
        player.seekToDefaultPosition(queueMatches(player.snapshot().items, "歌 1").last())
        assertEquals(2, player.currentMediaItemIndex)
    }

    @Test fun insertAndMoveAcrossLoopBoundaryKeepCurrentSlot() = withQueue { player ->
        val old = player.snapshot()
        player.repeatMode = androidx.media3.common.Player.REPEAT_MODE_ALL
        assertFalse(player.movePending(1, 1))
        assertTrue(player.movePending(2, 1))
        assertEquals(old.items[2].mediaId, player.getMediaItemAt(0).mediaId)
        assertTrue(player.enqueue(listOf(song(5)), true))
        assertEquals("5", player.getMediaItemAt(2).identity)
        player.removeMediaItem(0)
        assertEquals(old.mediaId, player.currentMediaItem?.mediaId)
        assertEquals(5400, player.currentPosition)
        assertFalse(player.playWhenReady)
        assertFalse(player.enqueue(listOf(song(8).copy(restricted = true))))
    }

    @Test fun removeBySlotKeepsCurrentAndRejectsStaleSelection() = withQueue { player ->
        val before = player.snapshot()
        assertFalse(TvOrder.remove(player, before, setOf(0, 1)))
        assertTrue(TvOrder.remove(player, before, setOf(0, 2)))
        assertEquals(before.mediaId, player.currentMediaItem?.mediaId)
        assertEquals(1, player.mediaItemCount)
        assertEquals(5400L, player.currentPosition)
        assertFalse(player.playWhenReady)
        player.enqueue(listOf(song(1), song(1)))
        assertFalse(TvOrder.remove(player, before, setOf(2)))
        assertEquals(3, player.mediaItemCount)
    }

    @Test fun archivesKeepRepeatedSlotsAndPauseWithoutReusingCommands() = withQueue { player ->
        kotlinx.coroutines.runBlocking {
            val app = RuntimeEnvironment.getApplication()
            val link = CarPageKit.link()
            val store = TvArchive(app, link)
            val now = player.snapshot()
            repeat(6) { n ->
                player.enqueue(listOf(song(12L + n)))
                store.keep(player.snapshot(), 1200, "列表")
            }
            store.keep(now, 5400, "")
            store.keep(now, 6100, "")
            val previous = TvArchive(app, link).previous()
            assertEquals(4, previous.size)
            assertTrue(TvArchive(app, link.copy(token = "other")).previous().isEmpty())
            player.playWhenReady = true
            previous.first().putBack(player)
            assertFalse(player.playWhenReady)
            assertEquals(listOf("1", "2", "1"), player.snapshot().items.map { it.identity })
            assertEquals(1, player.currentMediaItemIndex)
            assertEquals(6100L, player.currentPosition)
            assertNotEquals(now.mediaId, player.currentMediaItem?.mediaId)
        }
    }

    @Test fun recentIsBoundedPerPairAndClearingLeavesPastLists() = withQueue { player ->
        kotlinx.coroutines.runBlocking {
            val app = RuntimeEnvironment.getApplication()
            val link = CarPageKit.link()
            val a = TvArchive(app, link)
            val b = TvArchive(app, link.copy(token = "other"))
            a.keep(player.snapshot(), 0, "")
            b.heard(song(5))
            for (id in 1..102) a.heard(song(id.toLong()))
            a.heard(song(8))
            assertEquals(100, a.recent().size)
            assertEquals(8L, a.recent().first().id)
            assertEquals(1, a.recent().count { it.id == 8L })
            a.clearRecent()
            assertTrue(a.recent().isEmpty())
            assertEquals(listOf(song(5)), b.recent())
            assertEquals(1, a.previous().size)
        }
    }

    @Test fun relatedGroupsAndAppend() = withQueue { player ->
        val now = player.snapshot()
        val groups = relatedGroups(song(2), now.items.mapNotNull { it.song() },
            listOf(song(1), song(3), song(4).copy(album = "别的")),
            listOf(song(5).copy(artist = "同名专辑"), song(6).copy(restricted = true)),
            listOf(song(3), song(7), song(8).copy(title = "歌 7")))
        assertEquals(listOf(3L, 4L, 7L), groups.flatMap { it.songs }.map { it.id })
        assertFalse(player.enqueue(List(MAX_QUEUE) { song(5) }))
        assertTrue(player.matches(now))
        assertTrue(player.enqueue(groups.flatMap { it.songs }))
        assertFalse(player.matches(now))
        assertEquals(now.mediaId, player.currentMediaItem?.mediaId)
        assertEquals(5400L, player.currentPosition)
        assertFalse(player.playWhenReady)
        assertEquals("7", player.getMediaItemAt(5).identity)
    }
}
