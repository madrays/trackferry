package com.trackferry.nativeapp.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.SnapshotMutationPolicy
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.structuralEqualityPolicy
import com.trackferry.nativeapp.model.PlaybackSnapshot
import com.trackferry.nativeapp.player.PlaybackClock

// 根页面只关心歌曲、播控和队列等状态。进度校准和拖动预览由歌词、进度条直接读原快照。
private object PagePlaybackPolicy : SnapshotMutationPolicy<PlaybackSnapshot> {
    override fun equivalent(a: PlaybackSnapshot, b: PlaybackSnapshot): Boolean =
        a === b || a == b.copy(
            positionMs = a.positionMs,
            scrubPreviewMs = a.scrubPreviewMs,
            pendingSeekTargetMs = a.pendingSeekTargetMs,
            pendingSeekStartedAtMs = a.pendingSeekStartedAtMs,
        )
}

@Composable
internal fun rememberPagePlayback(source: State<PlaybackSnapshot>): State<PlaybackSnapshot> =
    remember(source) { derivedStateOf(PagePlaybackPolicy) { source.value } }

internal data class SongPosition(
    val anchor: PlaybackClock?,
    val previewMs: Long?,
    val fallbackMs: Long,
) {
    fun now(): Long = previewMs ?: anchor?.positionAt(System.currentTimeMillis()) ?: fallbackMs
}

private fun PlaybackSnapshot.positionAt(anchor: PlaybackClock?): SongPosition {
    val preview = if (isScrubbing) scrubPreviewMs else pendingSeekTargetMs
    return SongPosition(anchor, preview, displayPositionMs)
}

@Composable
internal fun rememberSongPosition(source: State<PlaybackSnapshot>): State<SongPosition> {
    val clock = LocalPlaybackClock.current
    if (!LocalTabActive.current) {
        // 离屏和被抽屉盖住时保留静帧，回来再订阅最新时钟和预览。
        return remember(source, clock) {
            mutableStateOf(Snapshot.withoutReadObservation { source.value.positionAt(clock?.value) })
        }
    }
    val anchor = clock?.collectAsState()
    return remember(source, anchor) {
        derivedStateOf(structuralEqualityPolicy()) { source.value.positionAt(anchor?.value) }
    }
}
