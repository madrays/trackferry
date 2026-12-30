package com.trackferry.tv

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** 在线搜索会员歌曲开关：只按原始 restricted 隐藏，dead 继续锁定；分页看原始游标；偏好按服务器分开。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class TvSearchMembershipTest {
    private fun online(key: String, memberOnly: Boolean = false, dead: String = "") = NasTrack(
        id = 0, title = key, artist = "歌手", album = "", albumId = "", duration = 180_000,
        online = key, source = "kuwo", restricted = memberOnly || dead.isNotEmpty(), dead = dead, memberOnly = memberOnly,
    )

    private fun result(
        vararg tracks: NasTrack,
        page: Int = 1,
        more: Boolean = false,
        unavailable: List<String> = emptyList(),
    ) = SearchResults(tracks.toList(), unavailable, page, more)

    @Before fun clearPreferences() {
        RuntimeEnvironment.getApplication().getSharedPreferences("search", 0).edit().clear().commit()
    }

    @Test fun onlyRawMembershipFlagIsHiddenAndDeadStaysLocked() {
        val free = online("kuwo:1")
        val member = online("kuwo:2", memberOnly = true)
        val dead = online("kuwo:3", dead = "expired")
        val both = online("kuwo:4", memberOnly = true, dead = "expired")
        val raw = result(free, member, dead, both)
        assertEquals(listOf(free, dead), searchVisibleTracks(raw, TvSearchSource.Online, showMembers = false))
        assertEquals(2, searchHiddenMembers(raw, TvSearchSource.Online, showMembers = false))
        assertEquals(listOf(free, member, dead, both), searchVisibleTracks(raw, TvSearchSource.Online, showMembers = true))
        assertEquals(0, searchHiddenMembers(raw, TvSearchSource.Online, showMembers = true))
        assertTrue("dead 仍然禁止播放", dead.restricted)
        assertFalse("dead 不算会员标记", dead.memberOnly)
        assertTrue("会员和放不了合起来仍禁止播放", both.restricted)
        assertTrue("打开开关不解除会员锁定", member.restricted)
    }

    @Test fun localLibraryIsNeverFiltered() {
        val track = online("local:1", memberOnly = true)
        val raw = result(track)
        assertEquals(listOf(track), searchVisibleTracks(raw, TvSearchSource.Library, showMembers = false))
        assertEquals(0, searchHiddenMembers(raw, TvSearchSource.Library, showMembers = false))
    }

    @Test fun rawMembershipOnlyReadsBooleanRestricted() {
        val member = onlineSearchTrack(JSONObject().put("key", "kuwo:1").put("title", "会员歌").put("restricted", true))
        val dead = onlineSearchTrack(JSONObject().put("key", "kuwo:2").put("title", "失效歌").put("restricted", false).put("dead", "expired"))
        val missing = onlineSearchTrack(JSONObject().put("key", "kuwo:3").put("title", "没写标记").put("note", "会员专享"))
        val unknown = onlineSearchTrack(JSONObject().put("key", "kuwo:4").put("title", "未知标记").put("restricted", "true"))
        assertTrue(member.memberOnly)
        assertTrue(member.restricted)
        assertFalse(dead.memberOnly)
        assertTrue(dead.restricted)
        assertEquals("expired", dead.dead)
        assertFalse("缺省或文案都不算会员", missing.memberOnly)
        assertFalse(missing.restricted)
        assertFalse("非布尔值按未知保留", unknown.memberOnly)
        assertTrue("字符串 true 仍按原播放规则锁定", unknown.restricted)
        val raw = result(member, dead, missing, unknown)
        assertEquals(listOf(dead, missing, unknown), searchVisibleTracks(raw, TvSearchSource.Online, showMembers = false))
        assertEquals(listOf(member, dead, unknown), searchVisibleTracks(raw, TvSearchSource.Online, showMembers = true).filter { it.restricted })
    }

    @Test fun allMembersHiddenStillHasResultsAndCanLoadMore() {
        val allHidden = result(online("kuwo:1", memberOnly = true), online("kuwo:2", memberOnly = true), page = 1, more = true)
        assertEquals(emptyList<NasTrack>(), searchVisibleTracks(allHidden, TvSearchSource.Online, showMembers = false))
        assertEquals(2, searchHiddenMembers(allHidden, TvSearchSource.Online, showMembers = false))
        assertFalse("全隐藏不报无结果", searchHasNoResults(allHidden, TvSearchSource.Online, showShelves = false))
        assertFalse("没有可见歌曲但还有页也不是无结果", searchHasNoResults(result(page = 1, more = true), TvSearchSource.Online, showShelves = false))
        assertTrue(searchHasNoResults(result(), TvSearchSource.Online, showShelves = false))
        assertFalse(searchHasNoResults(result(), TvSearchSource.Online, showShelves = true))
    }

    @Test fun paginationDedupesRawResultsAndStopsOnNoProgress() {
        val free = online("kuwo:1")
        val member = online("kuwo:2", memberOnly = true)
        val dead = online("kuwo:3", dead = "expired")
        val added = online("kugou:4")
        val first = result(free, member, unavailable = listOf("migu"), page = 1, more = true)
        val next = result(member, dead, added, page = 2, more = true, unavailable = listOf("qq"))
        val merged = mergeOnlineSearch(first, next)
        assertEquals(listOf(free, member, dead, added), merged.tracks)
        assertEquals(2, merged.page)
        assertTrue(merged.more)
        assertEquals(listOf(free, dead, added), searchVisibleTracks(merged, TvSearchSource.Online, showMembers = false))
        // 两页里的同一首会员歌只计一次，单独失效的歌仍可见。
        assertEquals(1, searchHiddenMembers(merged, TvSearchSource.Online, showMembers = false))
        assertEquals(listOf("migu", "qq"), merged.unavailable)
        // 歌曲重复，但服务端页码继续前进。
        val repeats = mergeOnlineSearch(merged, result(member, dead, page = 3, more = true))
        assertEquals(merged.tracks, repeats.tracks)
        assertTrue(repeats.more)
        assertEquals(3, repeats.page)
        val samePage = mergeOnlineSearch(merged, result(online("kugou:5"), page = 2, more = true))
        assertFalse("页码不前进也停止", samePage.more)
        assertEquals(merged.tracks, samePage.tracks)
        assertFalse(mergeOnlineSearch(merged, result(page = 1, more = true)).more)
    }

    @Test fun repeatedHiddenPageStillLeadsToTheFirstFreeSong() {
        val a = online("kuwo:1", memberOnly = true)
        val b = online("kuwo:2", memberOnly = true)
        val free = online("kuwo:3")
        val first = result(a, b, page = 1, more = true)
        val second = mergeOnlineSearch(first, result(a, b, page = 2, more = true))
        assertEquals(2, second.page)
        assertTrue(second.more)
        assertEquals(listOf(a, b), second.tracks)
        assertEquals(2, searchHiddenMembers(second, TvSearchSource.Online, showMembers = false))
        assertTrue(searchVisibleTracks(second, TvSearchSource.Online, showMembers = false).isEmpty())
        val third = mergeOnlineSearch(second, result(free, page = 3, more = false))
        assertEquals(3, third.page)
        assertFalse(third.more)
        assertEquals(listOf(free), searchVisibleTracks(third, TvSearchSource.Online, showMembers = false))
        assertEquals(listOf(a, b, free), searchVisibleTracks(third, TvSearchSource.Online, showMembers = true))
    }

    @Test fun emptyLegacyPageUsesRequestedPageAndNeverOffersPageEleven() {
        val response = JSONObject().put("more", true)
        val empty = mergeOnlineSearch(result(page = 1, more = true), onlineSearchResults(response, requestedPage = 2))
        assertEquals(2, empty.page)
        assertTrue(empty.more)
        val ninth = onlineSearchResults(response.put("page", 9), requestedPage = 3)
        assertEquals(9, ninth.page)
        assertTrue(ninth.more)
        val last = mergeOnlineSearch(ninth, result(online("kuwo:10"), page = 10, more = true))
        assertEquals(10, last.page)
        assertEquals(listOf(online("kuwo:10")), last.tracks)
        assertFalse(last.more)
        for (page in listOf(-1, 0, 10, 11)) {
            assertFalse(onlineSearchResults(response.put("page", page), requestedPage = 1).more)
        }
        assertFalse(mergeOnlineSearch(ninth, result(page = 11, more = true)).more)
    }

    @Test fun manualMoreRetriesOnlyAfterFailureAndIgnoresOldButton() {
        val state = TvSearchState()
        state.lookOnline("A")
        state.loaded = state.request
        val first = result(online("kuwo:1", memberOnly = true), page = 1, more = true)
        state.results = first
        assertEquals(2, state.beginPage(first))
        assertNull(state.beginPage(first))
        state.pageError = "timeout"
        state.paging = false
        assertEquals(2, state.beginPage(first))
        assertTrue(state.pageError.isEmpty())
        state.results = mergeOnlineSearch(first, first.copy(page = 2))
        state.paging = false
        assertNull(state.beginPage(first))
        assertEquals(3, state.beginPage(state.results))
        val previous = state.results
        assertTrue(state.submit("B", TvSearchSource.Online, busy = false))
        assertFalse(state.paging)
        assertNull(state.beginPage(previous))
        state.loaded = state.request
        state.results = result(page = 1, more = false)
        assertNull(state.beginPage(state.results))
        state.results = result(page = 10, more = true)
        assertNull(state.beginPage(state.results))
    }

    @Test fun onlyConfirmedChangesSupersedeAnInFlightSearch() {
        val state = TvSearchState()
        state.lookOnline("A")
        val first = state.request
        val generation = state.generation
        assertFalse(state.submit(" A ", TvSearchSource.Online, busy = true))
        state.query = "B"
        assertTrue("草稿保留原搜索", state.isCurrent(first, generation))
        assertTrue(state.submit(state.query, state.source, busy = true))
        assertEquals(TvSearchRequest("B", TvSearchSource.Online), state.request)
        assertNull(state.loaded)
        assertFalse(state.isCurrent(first, generation))
        assertTrue(state.submit("A", TvSearchSource.Online, busy = true))
        assertFalse("重新搜 A 也不能接收第一次的回调", state.isCurrent(first, generation))
        assertTrue(state.submit("A", TvSearchSource.Library, busy = true))
        assertTrue("失败后可以重试同一搜索", state.submit("A", TvSearchSource.Library, busy = false))
    }

    @Test fun preferenceDefaultsOffAndIsScopedPerServer() {
        val context = RuntimeEnvironment.getApplication()
        assertFalse(SearchSettings.showMembers(context, "server-a"))
        SearchSettings.setShowMembers(context, "server-a", true)
        assertTrue(SearchSettings.showMembers(context, "server-a"))
        assertFalse("另一台服务器保持默认关", SearchSettings.showMembers(context, "server-b"))
        SearchSettings.setShowMembers(context, "server-b", true)
        SearchSettings.setShowMembers(context, "server-a", false)
        assertFalse(SearchSettings.showMembers(context, "server-a"))
        assertTrue(SearchSettings.showMembers(context, "server-b"))
    }
}
