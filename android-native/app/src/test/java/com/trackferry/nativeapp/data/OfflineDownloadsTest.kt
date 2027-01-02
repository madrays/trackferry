package com.trackferry.nativeapp.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.trackferry.nativeapp.model.Track
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class OfflineDownloadsTest {
    private fun song(id: String): Track = SandboxRepository().library.value.tracks.first()
        .copy(id = id, sourceKey = "library", title = "虚构歌曲$id", restricted = false, dead = "", streamUrl = null)

    @Test fun submittedOrderSkipsExistingAndUnauthorizedAndRetriesOnlyFailures() = runBlocking {
        val attempts = mutableListOf<String>()
        val work = OfflineDownloads(this) { track ->
            attempts.add(track.id)
            if (attempts.size == 1) throw java.io.IOException("虚构弱网")
        }
        val selection = listOf(song("1"), song("2"), song("2"), song("3").copy(restricted = true),
            song("music:4"), song("5").copy(dead = "失效"), song("6"), song("7").copy(sourceKey = "music"))
        assertEquals(2, work.enqueue(selection, setOf("1")))
        val finished = withTimeout(5_000) { work.state.first { it.active == null } }
        assertEquals(listOf("2", "6"), attempts)
        assertEquals(listOf("2"), finished.failed.map { it.track.id })
        assertEquals(1, work.enqueue(finished.failed.map { it.track }, setOf("1", "6")))
        withTimeout(5_000) { work.state.first { it.active == null } }
        assertTrue(work.state.value.failed.isEmpty())
        assertEquals(listOf("2", "6", "2"), attempts)
    }

    @Test fun explicitOriginalKeepsItsQualityOnRetryAndDoesNotChangeTheNextRequest() = runBlocking {
        val requests = mutableListOf<DownloadRequest>()
        val work = OfflineDownloads(this) {
            requests.add(it)
            if (requests.size == 1) error("断线")
        }
        val pinned = setOf("1", "2")
        assertEquals(1, work.enqueue(listOf(song("1"), song("2")), pinned, setOf("1")))
        val failure = withTimeout(5000) { work.state.first { it.failed.isNotEmpty() } }.failed.single()
        assertTrue(failure.original)
        work.enqueue(listOf(failure.track, song("3")), pinned, setOf(failure.track.id))
        withTimeout(5000) { work.state.first { it.active == null } }
        assertEquals(listOf("1" to true, "1" to true, "3" to false), requests.map { it.id to it.original })
    }

    @Test fun sustainedOutageParksRemainingDownloadsUntilRetry() = runBlocking {
        var offline = true
        val completed = mutableListOf<String>()
        val work = OfflineDownloads(this) { track ->
            if (offline) throw java.io.IOException("模拟断线")
            completed.add(track.id)
        }
        work.enqueue(List(8) { song((it + 1).toString()) }, emptySet())
        val paused = withTimeout(5_000) { work.state.first { it.paused } }
        assertTrue(paused.waiting > 0)
        assertEquals(8, paused.waiting + paused.failed.size)
        offline = false
        work.enqueue(paused.failed.map { it.track }, emptySet())
        withTimeout(5_000) { work.state.first { it.active == null && it.waiting == 0 } }
        assertEquals((1..8).map { it.toString() }.toSet(), completed.toSet())
        assertEquals(8, completed.size)
    }

    @Test fun stoppingAutomaticWorkDoesNotCancelManualDownloadsOrRetryTheirFailures() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val attempts = java.util.concurrent.CopyOnWriteArrayList<String>()
        val work = OfflineDownloads(this) {
            attempts += it.id
            if (it.id == "1") { started.complete(Unit); awaitCancellation() }
            if (it.id == "3") error("已失败")
        }
        val selection = listOf(song("1"), song("2"), song("4"))
        assertEquals(0, work.enqueue(selection, emptySet(), automatic = { false }))
        assertEquals(2, work.enqueue(selection, setOf("4"), automatic = { true }))
        withTimeout(5000) { started.await() }
        work.enqueue(listOf(song("3")), emptySet())
        work.cancelAutomatic()
        withTimeout(5000) { work.state.first { it.active == null } }
        assertEquals(listOf("1", "3"), attempts.toList())
        assertEquals(0, work.enqueue(listOf(song("3")), emptySet(), automatic = { true }))
    }

    @Test fun cancellingAnAccountDropsPendingWork() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val attempts = mutableListOf<String>()
        val work = OfflineDownloads(this) {
            attempts.add(it.id)
            started.complete(Unit)
            awaitCancellation()
        }
        work.enqueue(listOf(song("11"), song("12")), emptySet())
        withTimeout(5_000) { started.await() }
        work.cancel(reset = true)
        assertEquals(listOf("11"), attempts)
        assertEquals(OfflineState(), work.state.value)
    }

    @Test fun pinnedFilesAreIsolatedAndReturnWithTheirOwner() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val cache = AudioCacheManager.createAndroid(context, okhttp3.OkHttpClient())
        cache.bindDownloads(context, "demo-a", 1L) { true }
        cache.putLocalFile("7", byteArrayOf(1, 3, 5), isPinned = true)
        cache.bindDownloads(context, "demo-b", 1L) { true }
        assertNull(cache.getCompleteFile("7"))
        cache.bindDownloads(context, "demo-a", 2L) { true }
        assertNull(cache.getCompleteFile("7"))
        cache.bindDownloads(context, "demo-a", 1L) { true }
        assertArrayEquals(byteArrayOf(1, 3, 5), cache.getCompleteFile("7")?.readBytes())
    }
}
