package com.trackferry.nativeapp.data

import com.trackferry.nativeapp.model.Track
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal val Track.downloadable get() = libraryNumber() != null && !restricted && dead.isBlank()
internal data class OfflineFailure(val track: Track, val reason: String)
internal data class OfflineState(
    val active: Track? = null,
    val waiting: Int = 0,
    val failed: List<OfflineFailure> = emptyList(),
)

/** 只追加、串行取流。勾选一批时已保存的文件不会因再次点选被移除。 */
internal class OfflineDownloads(
    private val scope: CoroutineScope,
    private val download: suspend (Track) -> Unit,
) {
    private val waiting = linkedMapOf<String, Track>()
    private val failed = linkedMapOf<String, OfflineFailure>()
    private val _state = MutableStateFlow(OfflineState())
    val state = _state.asStateFlow()
    private var running: Job? = null
    private var current: Track? = null
    private var generation = 0L

    private fun publish() { _state.value = OfflineState(current, waiting.size, failed.values.toList()) }

    @Synchronized fun enqueue(tracks: List<Track>, pinned: Set<String>): Int {
        var added = 0
        for (track in tracks) {
            if (!track.downloadable || track.id in pinned || track.id == current?.id || track.id in waiting) continue
            waiting[track.id] = track
            failed.remove(track.id)
            added++
        }
        publish()
        if (running == null) next()
        return added
    }

    private fun next() {
        val track = waiting.values.firstOrNull() ?: return
        waiting.remove(track.id)
        current = track
        val version = generation
        val task = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            var issue: OfflineFailure? = null
            try {
                currentCoroutineContext().ensureActive()
                download(track)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { issue = OfflineFailure(track, e.message ?: "下载失败") }
            finally {
                synchronized(this@OfflineDownloads) {
                    if (version == generation) {
                        issue?.let { failed[track.id] = it }
                        current = null
                        running = null
                        next()
                        publish()
                    }
                }
            }
        }
        running = task
        publish()
        task.start()
    }

    @Synchronized fun contains(id: String) = id in waiting || id == current?.id

    @Synchronized fun cancel(id: String? = null, reset: Boolean = false) {
        if (id == null) waiting.clear() else waiting.remove(id)
        if (reset) failed.clear()
        if (id == null || current?.id == id) {
            generation++
            running?.cancel()
            running = null
            current = null
            next()
        }
        publish()
    }
}
