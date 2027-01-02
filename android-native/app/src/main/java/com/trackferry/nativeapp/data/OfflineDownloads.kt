package com.trackferry.nativeapp.data

import com.trackferry.nativeapp.model.Track
import com.trackferry.nativeapp.network.connectionHint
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
internal data class DownloadRequest(val track: Track, val original: Boolean, val automatic: (() -> Boolean)? = null) {
    val id get() = track.id
    @Volatile var paused = false
}
internal data class OfflineFailure(val track: Track, val reason: String, val original: Boolean = false)
internal data class OfflineState(
    val active: Track? = null,
    val waiting: Int = 0,
    val failed: List<OfflineFailure> = emptyList(),
) {
    val paused get() = active == null && waiting > 0
}

/** 只追加、串行取流。勾选一批时已保存的文件不会因再次点选被移除。 */
internal class OfflineDownloads(
    private val scope: CoroutineScope,
    private val download: suspend (DownloadRequest) -> Unit,
) {
    private val waiting = linkedMapOf<String, DownloadRequest>()
    private val failed = linkedMapOf<String, OfflineFailure>()
    private val _state = MutableStateFlow(OfflineState())
    val state = _state.asStateFlow()
    private var running: Job? = null
    private var current: DownloadRequest? = null
    private var generation = 0L
    private var consecutiveFailures = 0

    private fun publish() { _state.value = OfflineState(current?.track, waiting.size, failed.values.toList()) }

    @Synchronized fun enqueue(tracks: List<Track>, pinned: Set<String>, originals: Set<String> = emptySet(),
        automatic: (() -> Boolean)? = null): Int {
        if (automatic != null && (_state.value.paused || !automatic())) return 0
        var added = 0
        for (track in tracks) {
            if (automatic != null && track.id in failed) continue
            val original = track.id in originals
            if (!track.downloadable || !original && track.id in pinned || track.id == current?.id || track.id in waiting) continue
            waiting[track.id] = DownloadRequest(track, original, automatic)
            failed.remove(track.id)
            added++
        }
        publish()
        if (running == null && added > 0) resume()
        return added
    }

    @Synchronized fun resume() {
        if (running != null) return
        consecutiveFailures = 0
        next()
    }

    private fun next() {
        val request = waiting.values.firstOrNull() ?: return
        val track = request.track
        waiting.remove(track.id)
        current = request
        val version = generation
        val task = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            var issue: OfflineFailure? = null
            try {
                currentCoroutineContext().ensureActive()
                if (request.automatic?.invoke() != false) download(request)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { issue = OfflineFailure(track, e.connectionHint() ?: e.message ?: "下载失败", request.original) }
            finally {
                synchronized(this@OfflineDownloads) {
                    if (version == generation) {
                        issue?.let { failed[track.id] = it }
                        consecutiveFailures = if (issue == null) 0 else consecutiveFailures + 1
                        current = null
                        running = null
                        // 断网或存储空间不足时保留待办，避免整库反复撞上同一个错误。
                        if (consecutiveFailures < 3) next()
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

    @Synchronized fun cancelAutomatic() {
        waiting.values.removeAll { it.automatic != null }
        val request = current
        if (request?.automatic != null) {
            request.paused = true
            cancel(request.id)
        } else publish()
    }

    @Synchronized fun cancel(id: String? = null, reset: Boolean = false) {
        if (id == null) waiting.clear() else waiting.remove(id)
        if (reset) failed.clear()
        if (id == null || current?.id == id) {
            generation++
            running?.cancel()
            running = null
            current = null
            consecutiveFailures = 0
            next()
        }
        publish()
    }
}
