package com.trackferry.nativeapp.ui

import com.trackferry.nativeapp.data.SandboxRepository
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AcquireBatchTest {
    private val overview = JSONObject("""{"batch_supported":true,"status":{"ready":true},"tasks":[
        {"id":"1","title":"已有任务","status":"queued"},
        {"id":"2","title":"已保存","status":"failed","saved_path":"demo"}]}""")
    private fun missing(title: String) = AcquireSong(null, "missing", title)

    @Test fun menuCountsAreDistinctAndOnlyEligibleLibrarySongsDownload() {
        val song = SandboxRepository().library.value.tracks.first().copy(id = "17", sourceKey = "library")
        val plan = planAcquire(listOf(AcquireSong(song, "library"), AcquireSong(song, "library"),
            AcquireSong(song.copy(id = "19", restricted = true), "library"),
            AcquireSong(song.copy(id = "online:name:春风"), "online", "春风", artist = ""),
            missing("春 风"), missing("已有任务"), missing("已保存"), missing("失效").copy(blocked = true)), overview)
        assertEquals(listOf(song), plan.downloads)
        assertEquals(1, plan.songs.size)
        assertFalse(plan.songs.single().json().has("key"))
    }

    @Test fun wholeSourceAndExplicitSongsDoNotMix() = runBlocking {
        val plan = planAcquire(List(101) { missing("曲目$it") }, overview)
        for (source in listOf("local:7", "chart:demo:hot", "album:demo:5", "artist:demo:2", "", null)) {
            val batch = submitAcquire("示例", source, plan) { path, body ->
                assertEquals("batches", path)
                assertEquals(1, body.length())
                when (source) {
                    "" -> assertTrue(body.getBoolean("missing"))
                    null -> assertEquals(101, body.getJSONArray("songs").length())
                    else -> assertEquals(source, body.getString("playlist_id"))
                }
                JSONObject("""{"batch_id":"one","submitted":99,"finished":false}""")
            }
            assertEquals(99, batch.submitted)
            assertTrue(batch.active)
        }
    }

    @Test fun receiptGapsStopLegacySubmissionAndDoNotIncludeForeignTasks() = runBlocking {
        val plan = planAcquire(List(121) { missing("第$it") }, JSONObject())
        var calls = 0
        val batch = submitAcquire("缺歌清单", "", plan) { _, body ->
            calls++
            val tasks = JSONArray()
            repeat(body.getJSONArray("songs").length()) {
                tasks.put(JSONObject().put("id", if (calls == 1) "task$it" else "").put("status", "queued"))
            }
            JSONObject().put("tasks", tasks)
        }
        assertEquals(2, calls)
        assertNotNull(batch.issue)
        assertEquals(50, batch.submitted)
        val recent = batch.tasks.take(2).map { it.copy(status = "done", result = "pending_scan") }
        val stale = batch.readLegacy(recent + recent.first().copy(id = "other"))
        assertEquals(recent, stale.tasks)
        assertTrue(stale.progress.contains("48"))
    }

    @Test fun resultsOverrideOldFileAndTrackFields() {
        val batch = JSONObject("""{"batch_id":"b","submitted":4,"finished":true,"imported":1,"pending_scan":1,
            "unsynced":1,"failed":1,"tasks":[{"id":"1","result":"pending_scan","status":"done","track_id":8},
            {"id":"2","result":"unsynced","status":"failed"},{"id":"3","status":"failed","saved_path":"demo","result":"failed"}]}""").acquireBatch()
        assertEquals(listOf(AcquireOutcome.Saved, AcquireOutcome.Unsynced, AcquireOutcome.DownloadFailed), batch.tasks.map { it.outcome() })
        assertEquals(listOf("2","1","1"), Regex("[0-9]+").findAll(batch.progress).map { it.value }.toList())
    }
}
