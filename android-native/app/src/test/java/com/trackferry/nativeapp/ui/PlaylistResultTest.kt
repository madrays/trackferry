package com.trackferry.nativeapp.ui

import com.trackferry.nativeapp.network.WriteResults
import com.trackferry.nativeapp.network.WriteTarget
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PlaylistResultTest {
    @Test fun sharedPlaylistActions() {
        val cases = JSONArray(File(requireNotNull(System.getProperty("trackferry.policy.fixtures"))).readText())
        for (i in 0 until cases.length()) {
            val case = cases.getJSONObject(i)
            val expected = case.optJSONArray("playlist_actions") ?: continue
            val request = case.getJSONObject("request")
            val ids = request.getJSONArray("expected")
            val results = WriteResults.playlists(request, List(ids.length()) { ids.getString(it) })
            val rows = results.targets.flatMap { it.playlistRows("通勤", it.name, false, true) }
            assertEquals(List(expected.length()) { expected.getString(it) }, rows.map { it.action.name.lowercase() })
        }
    }

    @Test fun onlySingleWritesInferOneAndManualScanNeverPromisesSync() {
        val target = WriteTarget("a", "本地", "queued")
        val single = target.playlistRows("通勤", null, true, false).single()
        assertTrue("1" in single.title && "手动加入" in single.detail && "自动加入" !in single.detail)
        val unknown = target.playlistRows("通勤", null, false, null).single()
        assertFalse(unknown.title.any(Char::isDigit) || "自动" in unknown.detail)
        val done = target.copy(status = "changed", added = 2, unchanged = 3).playlistRows("通勤", null, false, null).single()
        assertEquals("23", done.title.filter(Char::isDigit))
    }

    @Test fun missingOrAmbiguousRepliesCannotInvalidateConfirmedWrites() {
        val result = WriteResults.playlists(JSONObject("""{"targets":[{"id":"b","status":"changed"},
            {"id":"a","status":"queued"},{"id":"b","status":"unchanged"}]}"""), listOf("a", "b", "c"))
        assertEquals(listOf("b", "c"), result.failedIds)
        val updated = result.withRetry(WriteResults(listOf(WriteTarget("c", "", "unchanged"))), listOf("c"))
        assertEquals(listOf("queued", "unconfirmed", "unchanged"), updated.targets.map { it.status })
    }
}
