package com.trackferry.nativeapp.data

import com.trackferry.nativeapp.network.WriteResults
import com.trackferry.nativeapp.network.WriteTarget
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PlaylistBatchTest {
    private val song = SandboxRepository().library.value.tracks.first().copy(sourceKey = "library")
    private val songs = (1..2002).map { song.copy(id = it.toString()) }

    @Test fun partialFirstBatchCountsUnsentSongsAndRetriesOnlyMissingOnes() = runBlocking {
        val writes = mutableListOf<List<String>>()
        val batch = PlaylistBatch(songs + songs.first(), { (1L..1999L).toSet() }) { _, tracks ->
            writes += tracks.map { it.id }
            WriteResults(listOf(if (writes.size == 1)
                WriteTarget("a", "", "failed", "写入中断", added = 1997, unchanged = 2, failed = 1)
            else WriteTarget("a", "", "changed", added = tracks.size)))
        }
        val first = batch.submit(listOf("a")).targets.single()
        assertEquals(3, first.failed)
        assertEquals(2002, first.added + first.unchanged + first.failed)
        assertTrue("写入中断" in first.message)
        val done = batch.submit(listOf("a")).targets.single()
        assertEquals(listOf("2000", "2001", "2002"), writes.last())
        assertEquals(2000, done.added)
        assertEquals(2, done.unchanged)
        assertFalse(done.incomplete)
    }

    @Test fun onlyMissingTargetsAreReadAndOnlyRemainingSongsAreWritten() = runBlocking {
        val writes = mutableListOf<Pair<List<String>, List<String>>>()
        val reads = mutableListOf<String>()
        val batch = PlaylistBatch(songs + songs.first(), { id ->
            reads += id
            (1L..1999L).toSet() + 2001L
        }) { ids, tracks ->
            writes += ids to tracks.map { it.id }
            WriteResults(ids.filterNot { it == "b" && writes.size == 1 }.map {
                WriteTarget(it, it, "changed", added = tracks.size)
            })
        }
        val first = batch.submit(listOf("a","b"))
        assertEquals(2002, first.targets.first().added)
        assertEquals(listOf("b"), first.failedIds)
        val fixed = batch.submit(first.failedIds).targets.single()
        assertEquals(2, fixed.added)
        assertEquals(2000, fixed.unchanged)
        assertEquals(listOf("b"), reads)
        assertEquals(listOf(2000, 2, 2), writes.map { it.second.size })
        assertEquals(listOf("a") to listOf("2001", "2002"), writes[1])
        assertEquals(listOf("b") to listOf("2000", "2002"), writes[2])
    }

    @Test fun partialResultsAndReadErrorsDoNotReplayTheConfirmedPrefix() = runBlocking {
        var reads = 0
        val sizes = mutableListOf<Int>()
        val batch = PlaylistBatch(songs, {
            when (++reads) {
                1 -> playlistMembers(JSONObject("""{"total":1,"entries":[]}"""))
                2 -> error("已撤权")
                else -> playlistMembers(JSONObject("""{"total":1,"entries":[{"state":"library","track":{"id":2001}}]}"""))
            }
        }) { _, tracks ->
            sizes += tracks.size
            WriteResults(listOf(if (sizes.size == 2) WriteTarget("a", "", "failed", added = 1, failed = 1)
                else WriteTarget("a", "", "changed", added = tracks.size)))
        }
        repeat(3) { assertTrue(batch.submit(listOf("a")).incomplete) }
        val done = batch.submit(listOf("a")).targets.single()
        assertFalse(done.incomplete)
        assertEquals(2002, done.added)
        assertEquals(0, done.unchanged)
        assertEquals(listOf(2000, 2, 1), sizes)
    }

    @Test fun droppedConnectionAfterCommitDoesNotCountFoundSongsAsNew() = runBlocking {
        var writes = 0
        val batch = PlaylistBatch(songs.take(2), { setOf(1L, 2L) }) { _, _ ->
            writes++
            error("连接中断")
        }
        assertTrue(batch.submit(listOf("a")).incomplete)
        val result = batch.submit(listOf("a")).targets.single()
        assertEquals(1, writes)
        assertEquals(2, result.unchanged)
        assertEquals(0, result.added)
    }

    @Test fun unknownEntriesCannotStandForAnEmptyList() {
        listOf("{}", """{"total":1,"entries":[{}]}""", """{"total":1,"entries":[{"state":"library"}]}""").forEach {
            assertTrue(runCatching { playlistMembers(JSONObject(it)) }.isFailure)
        }
    }
}
