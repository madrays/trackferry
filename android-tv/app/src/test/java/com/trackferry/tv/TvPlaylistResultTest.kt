package com.trackferry.tv

import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class TvPlaylistResultTest {
    private val item = Collection("沿海公路", "playlist", "p1", cover = "art")
    private val song = PlaylistSong(SongRef(7), "海风")
    private fun reply(targets: String, single: Boolean = false, scan: Boolean? = null): PlaylistResult {
        val nas = NasConnection(CarPageKit.link(), OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("""{"targets":[$targets]}""".toResponseBody()).build()
        }.build())
        val rows = if (single) nas.writePlaylists(listOf(item.id), song.ref)
            else nas.writeTrackBatch(item.id, (1L..8L).toList())
        return playlistResult(item, rows, single, scan)
    }

    @Test fun singleUsesTheSelectedPlaylistAndOnlyItsOwnStatus() {
        val added = reply("""{"id":"p2","status":"failed"},{"id":"p1","name":"曲库","status":"changed"}""", true)
        assertEquals(item, added.item)
        assertEquals(1, added.added)
        assertEquals(item.title, added.detail)
        assertFalse(added.summary.contains(item.title))
        assertTrue(added.canView)
        assertFalse(added.retry)
        val held = reply("""{"id":"p1","status":"unchanged"}""", true)
        assertEquals(1, held.unchanged)
        assertEquals(0, held.added)
        assertTrue(held.canView)
        assertFalse(held.changed)
    }

    @Test fun missingAmbiguousAndSkippedTargetsDoNotCountAsExisting() {
        for (targets in listOf("", """{"id":"p2","status":"changed"}""",
            """{"id":"p1","status":"changed"},{"id":"p1","status":"failed"}""",
            """{"id":"p1","status":"skipped"}""", """{"id":"p1","status":"other"}""")) {
            val receipt = reply(targets, true)
            assertTrue(receipt.retry)
            assertFalse(receipt.canView)
            assertFalse(receipt.changed)
        }
    }

    @Test fun queuedIsNotInThePlaylistAndScanPolicyIsNotAssumed() {
        for (scan in listOf(true, false, null)) {
            val pending = reply("""{"id":"p1","status":"queued"}""", true, scan)
            assertEquals(1, pending.queued)
            assertEquals(0, pending.added)
            assertFalse(pending.canView)
            assertFalse(pending.retry)
            assertEquals(scan, pending.autoScan)
            assertEquals(scan == true, pending.detail.contains("自动加入"))
            assertEquals(scan == false, pending.detail.contains("手动"))
            assertFalse(pending.detail.contains("重试"))
        }
    }

    @Test fun batchWithoutCountsCannotInventEightSuccesses() {
        val added = reply("""{"id":"p1","status":"changed"}""")
        assertEquals(0, added.added)
        assertTrue(added.canView)
        assertFalse(added.retry)
        val pending = reply("""{"id":"p1","status":"queued"}""")
        assertTrue(pending.pending)
        assertFalse(pending.canView)
        assertEquals(0, pending.added)
    }

    @Test fun batchKeepsAllCountsEvenWhenTheTargetFailed() {
        val mixed = reply("""{"id":"p1","status":"changed","added":3,"unchanged":5}""")
        assertEquals(3, mixed.added)
        assertEquals(5, mixed.unchanged)
        assertFalse(mixed.retry)
        val partial = reply("""{"id":"p1","status":"failed","added":2,"unchanged":3,"queued":1,"message":"列表已满"}""")
        assertEquals(2, partial.added)
        assertEquals(3, partial.unchanged)
        assertEquals(1, partial.queued)
        assertTrue(partial.detail.contains("列表已满"))
        assertTrue(partial.retry)
        assertTrue(partial.changed)
        val pending = reply("""{"id":"p1","status":"changed","added":1,"queued":7}""")
        assertEquals(1, pending.added)
        assertEquals(7, pending.queued)
        assertFalse(pending.retry)
    }
}
