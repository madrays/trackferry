package com.trackferry.nativeapp.ui

import com.trackferry.nativeapp.model.SyncedPlaylistEntry
import com.trackferry.nativeapp.network.ClientApiService
import org.junit.Assert.*
import org.junit.Test

class SongFilterTest {
    @Test fun missingIncludesPlayableOnlineUnavailableAndRestrictedSongsInOriginalRankOrder() {
        val board = ClientApiService.parseChartsJson("""{"entries":[
            {"state":"library","track":{"id":9,"title":"曲库"}},
            {"state":"online","key":"demo:1","title":"可播"},
            {"state":"missing","title":"待找"},
            {"state":"online","key":"demo:2","title":"限制","restricted":true},
            {"state":"online","key":"demo:3","title":"下架","why":"失效"},
            {"state":"online","key":"demo:4","title":"试听","dead":"失效"}
        ]}""").single()
        assertTrue(board.completeEntries)
        fun ranks(filter: SongFilter) = board.items.filter { filter.accepts(it.state == "library", it.playable()) }.map { it.rank }
        assertEquals(listOf(1), ranks(SongFilter.Library))
        assertEquals(listOf(2,3,4,5,6), ranks(SongFilter.Missing))
        assertEquals(listOf(1,2), ranks(SongFilter.Playable))
        assertEquals(listOf(2), board.items.filter { it.rank in ranks(SongFilter.Missing) && it.playable() }.map { it.rank })
        board.items.forEach { row ->
            val entry = SyncedPlaylistEntry(row.ref, row.track.title, "", state = row.state, track = row.track, why = row.why)
            assertEquals(row.playable(), entry.playable())
            assertFalse(entry.copy(track = null).playable())
        }
    }

    @Test fun legacyOrPartialViewsCannotClaimWholeChartCoverage() {
        for (json in listOf("""{"tracks":[{"id":7}]}""", """{"entries":[{"state":"library"}],"summary":{"total":3}}""")) {
            assertFalse(ClientApiService.parseChartsJson(json).single().completeEntries)
        }
    }
}
