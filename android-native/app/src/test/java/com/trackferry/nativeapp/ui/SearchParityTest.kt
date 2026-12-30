package com.trackferry.nativeapp.ui

import com.trackferry.nativeapp.data.AppPreferences
import com.trackferry.nativeapp.data.SandboxRepository
import com.trackferry.nativeapp.network.ClientApiService
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SearchParityTest {
    @Test fun specificTitlePlaysAloneAndArtistQueueKeepsOnlyChosenVersion() {
        val a = SandboxRepository().library.value.tracks.first().copy(id = "1", title = "海边")
        val b = a.copy(id = "2", title = "傍晚")
        val live = a.copy(id = "3", title = "海边 (Live)")
        val rows = listOf(a, b, live, b.copy(id = "4", title = "无声", restricted = true))
        assertEquals(listOf(live) to 0, searchQueue("海边", live, rows))
        assertEquals(listOf(b, live) to 1, searchQueue("乐队", live, rows))
    }

    @Test fun partialOutageIsVisible() {
        val list = org.json.JSONArray("""[{"state":"ok","source":"qq"},{"state":"open","source":"kuwo"}]""")
        assertTrue(unansweredSources(list).isNotEmpty())
    }

    @Test fun onlineMembershipFilterOnlyHidesExplicitlyRestrictedSongs() {
        val base = SandboxRepository().library.value.tracks.first()
            .copy(id = "a", title = "海边", restricted = false, dead = "", note = "")
        val restricted = base.copy(id = "b", title = "会员", restricted = true)
        val deadOnly = base.copy(id = "c", title = "试听", dead = "试听片段", restricted = false)
        val noted = base.copy(id = "d", title = "备注", note = "要会员", restricted = false)
        val raw = listOf(restricted, base, deadOnly, noted)
        assertEquals(listOf("a", "c", "d"), filterOnlineSearchTracks(raw, showRestricted = false).map { it.id })
        assertEquals(listOf("b", "a", "c", "d"), filterOnlineSearchTracks(raw, showRestricted = true).map { it.id })
        assertEquals(1, hiddenOnlineRestrictedCount(raw, showRestricted = false))
        assertEquals(0, hiddenOnlineRestrictedCount(raw, showRestricted = true))
        assertTrue(searchTrackUnavailable(online = true, track = restricted))
        assertTrue(searchTrackUnavailable(online = true, track = deadOnly))
        assertFalse(searchTrackUnavailable(online = false, track = restricted))
    }

    @Test fun missingOrUnknownRestrictedFlagStaysVisibleAndDeadStaysSeparate() {
        val parsed = ClientApiService.parseSearchJson(
            """{"songs":[
                {"key":"a:1","source":"a","title":"缺省"},
                {"key":"a:2","source":"a","title":"空值","restricted":null},
                {"key":"a:3","source":"a","title":"未知","restricted":"maybe"},
                {"key":"a:4","source":"a","title":"会员","restricted":true},
                {"key":"a:5","source":"a","title":"试听","restricted":false,"dead":"试听片段","note":"会员"}
            ]}""",
        )
        assertEquals(
            listOf("a:1", "a:2", "a:3", "a:5"),
            filterOnlineSearchTracks(parsed, showRestricted = false).map { it.id },
        )
        val deadOnly = parsed.first { it.id == "a:5" }
        assertTrue(deadOnly.dead.isNotBlank())
        assertFalse(deadOnly.restricted)
        assertTrue(searchTrackUnavailable(online = true, track = deadOnly))
    }

    @Test fun stringTrueStaysVisibleButLockedIncludingAfterSavingRecentTracks() {
        val parsed = ClientApiService.parseSearchJson(
            """{"songs":[
                {"key":"a:1","title":"普通"},
                {"key":"a:2","title":"字符串","restricted":"true"},
                {"key":"a:3","title":"会员","restricted":true},
                {"key":"a:4","title":"数字","restricted":1}
            ]}""",
        )
        val store = AppPreferences(RuntimeEnvironment.getApplication())
        val owner = "test-search-lock:1:false"
        store.saveRecentSentTracks(owner, parsed)
        for (rows in listOf(parsed, store.loadRecentSentTracks(owner))) {
            assertEquals(listOf("a:1", "a:2", "a:4"), filterOnlineSearchTracks(rows, false).map { it.id })
            assertEquals(1, hiddenOnlineRestrictedCount(rows, false))
            assertEquals(listOf("a:2", "a:3"), rows.filter { searchTrackUnavailable(true, it) }.map { it.id })
            assertEquals(listOf(rows[0], rows[3]) to 0, searchQueue("歌手", rows[0], rows))
        }
    }

    @Test fun rawOnlineResultsKeepDedupOrderAndPagingSemantics() {
        val base = SandboxRepository().library.value.tracks.first()
        val normal = base.copy(id = "n", title = "普通", restricted = false, dead = "")
        val restricted = base.copy(id = "r", title = "会员", restricted = true, dead = "")
        val first = JSONObject("""{"page":1,"more":true}""")
        val paged = nextOnlineSearchPage(emptySet(), listOf(normal, restricted, normal, restricted), 1, first)
        assertEquals(listOf("n", "r"), paged.fresh.map { it.id })
        assertEquals(2, paged.nextPage)

        val hiddenOnly = nextOnlineSearchPage(setOf("n"), listOf(restricted), 2, JSONObject("""{"page":2,"more":true}"""))
        assertTrue(hiddenOnly.fresh.isNotEmpty())
        assertTrue(filterOnlineSearchTracks(hiddenOnly.fresh, showRestricted = false).isEmpty())
        assertEquals(3, hiddenOnly.nextPage)

        val repeated = nextOnlineSearchPage(setOf("n", "r"), listOf(normal, restricted), 2, first)
        assertTrue(repeated.fresh.isEmpty())
        assertNull(repeated.nextPage)

        val merged = mergeOnlineSearchTracks(listOf(normal), listOf(restricted, normal, restricted))
        assertEquals(listOf("n", "r"), merged.map { it.id })
        assertEquals(listOf("n", "r"), filterOnlineSearchTracks(merged, showRestricted = true).map { it.id })
        assertTrue(onlineLoadMoreVisible(onlineScope = true, filterTab = 0, visibleTracks = emptyList(), hasMore = true))
        assertTrue(onlineLoadMoreVisible(onlineScope = true, filterTab = 1, visibleTracks = emptyList(), hasMore = true))
        assertFalse(onlineLoadMoreVisible(onlineScope = true, filterTab = 0, visibleTracks = listOf(normal), hasMore = true))
        assertFalse(onlineLoadMoreVisible(onlineScope = true, filterTab = 1, visibleTracks = emptyList(), hasMore = false))
        assertFalse(onlineLoadMoreVisible(onlineScope = false, filterTab = 1, visibleTracks = emptyList(), hasMore = true))
    }

    @Test fun duplicateSecondPageStillReachesOrdinarySongOnThirdPage() {
        val base = SandboxRepository().library.value.tracks.first()
        val member = base.copy(id = "r", title = "会员", restricted = true)
        val normal = base.copy(id = "n", title = "普通", restricted = false)
        val first = nextOnlineSearchPage(emptySet(), listOf(member), 1, JSONObject("""{"page":1,"more":true}"""))
        val second = nextOnlineSearchPage(setOf(member.id), listOf(member), requireNotNull(first.nextPage),
            JSONObject("""{"page":2,"more":true}"""))
        assertTrue(second.fresh.isEmpty())
        assertEquals(3, second.nextPage)
        val visible = filterOnlineSearchTracks(first.fresh + second.fresh, false)
        assertTrue(visible.isEmpty())
        assertTrue(onlineLoadMoreVisible(true, 0, visible, second.nextPage != null))
        assertTrue(onlineLoadMoreVisible(true, 1, visible, second.nextPage != null))

        val third = nextOnlineSearchPage(setOf(member.id), listOf(normal), requireNotNull(second.nextPage),
            JSONObject("""{"page":3,"more":false}"""))
        assertNull(third.nextPage)
        val raw = first.fresh + second.fresh + third.fresh
        assertEquals(listOf(normal), filterOnlineSearchTracks(raw, false))
        assertEquals(listOf(member, normal), filterOnlineSearchTracks(raw, true))
    }

    @Test fun emptyPagesFollowServerProgressAndRespectTheTenPageLimit() {
        fun next(requested: Int, page: Int?, more: Boolean = true) = nextOnlineSearchPage(
            emptySet(), emptyList(), requested, JSONObject().put("page", page).put("more", more),
        ).nextPage
        assertEquals(3, next(2, null))
        assertEquals(5, next(2, 4))
        assertEquals(10, next(9, 9))
        assertNull(next(10, null))
        assertNull(next(10, 10))
        assertNull(next(2, 11))
        assertNull(next(1, 0))
        assertNull(next(3, 2))
        assertNull(next(2, 2, more = false))
    }

    @Test fun queueStillSkipsRestrictedAndDeadSongsWhenToggleShowsThem() {
        val a = SandboxRepository().library.value.tracks.first().copy(id = "1", title = "海边")
        val b = a.copy(id = "2", title = "傍晚")
        val live = a.copy(id = "3", title = "海边 (Live)")
        val rows = listOf(
            a,
            b,
            live,
            b.copy(id = "4", title = "无声", restricted = true),
            b.copy(id = "5", title = "试听", dead = "试听片段", restricted = false),
        )
        assertEquals(listOf(b, live) to 1, searchQueue("乐队", live, rows))
    }

    @Test fun membershipSwitchPreferenceDefaultsOffAndFollowsOwnerScope() {
        val context = RuntimeEnvironment.getApplication()
        val store = AppPreferences(context)
        val ownerA = "test-search-a:1:false"
        val ownerB = "test-search-a:2:false"
        val ownerC = "test-search-b:1:false"
        assertFalse(store.loadSearchShowRestricted(ownerA))
        store.saveSearchHistory(listOf("海边"), ownerA)
        store.saveSearchShowRestricted(true, ownerA)
        assertTrue(store.loadSearchShowRestricted(ownerA))
        assertFalse(store.loadSearchShowRestricted(ownerB))
        assertFalse(store.loadSearchShowRestricted(ownerC))
        assertTrue(AppPreferences(context).loadSearchShowRestricted(ownerA))
        assertEquals(listOf("海边"), store.loadSearchHistory(ownerA))
        store.saveSearchShowRestricted(false, ownerA)
        assertFalse(store.loadSearchShowRestricted(ownerA))
        assertFalse(store.loadSearchShowRestricted("test-search-new:1:false"))
    }

    @Test fun searchPreferenceOwnerSeparatesServerUserAndMode() {
        assertEquals("srv:1:false", searchPreferenceOwner("srv", "http://a", 1L, false))
        assertNotEquals(
            searchPreferenceOwner("srv", "http://a", 1L, false),
            searchPreferenceOwner("srv", "http://a", 2L, false),
        )
        assertNotEquals(
            searchPreferenceOwner("srv", "http://a", 1L, false),
            searchPreferenceOwner("srv", "http://a", 1L, true),
        )
        assertNotEquals(
            searchPreferenceOwner("", "http://a", 1L, false),
            searchPreferenceOwner("", "http://b", 1L, false),
        )
    }
}
