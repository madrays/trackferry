package com.trackferry.tv

import android.os.SystemClock
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.unit.dp
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/** 分钟按单调时钟计时。曲终由解码端在跨过媒体条目前停住，包含单曲循环。 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class TvSleep(private var player: ExoPlayer, private val scope: CoroutineScope) : Player.Listener {
    val minutes = MutableStateFlow(0)
    private var entry: String? = null
    private var job: Job? = null
    init { player.addListener(this) }

    fun set(value: Int) {
        job?.cancel()
        entry = player.currentMediaItem?.mediaId?.takeIf { value == -1 }
        player.pauseAtEndOfMediaItems = entry != null
        minutes.value = if (entry != null) -1 else value.coerceAtLeast(0)
        if (value <= 0) return
        val until = SystemClock.elapsedRealtime() + value * 60_000L
        job = scope.launch {
            while (true) {
                val left = until - SystemClock.elapsedRealtime()
                if (left <= 0) break
                minutes.value = ((left + 59_999) / 60_000).toInt()
                delay(minOf(left, 1_000L))
            }
            finish()
        }
    }

    private fun finish() {
        set(0)
        player.pause()
        NasPlayback.pauseMv?.invoke()
    }

    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
        if (entry != null && !playWhenReady && reason == Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM) finish()
    }

    override fun onPlaybackStateChanged(playbackState: Int) {
        if (entry != null && playbackState == Player.STATE_ENDED) finish()
    }

    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
        if (entry == null) return
        when {
            reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT || reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO -> finish()
            entry != mediaItem?.mediaId -> set(0)
        }
    }

    fun attach(next: ExoPlayer) {
        player.removeListener(this)
        player = next
        player.addListener(this)
        player.pauseAtEndOfMediaItems = entry != null
    }

    fun close() {
        set(0)
        player.removeListener(this)
    }
}

@Composable
internal fun SleepButton(timer: TvSleep) {
    var open by remember { mutableStateOf(false) }
    val minutes by timer.minutes.collectAsState()
    TopTool(when (minutes) { -1 -> "曲终暂停"; 0 -> "定时"; else -> "$minutes 分钟" }, null, accent = minutes != 0) { open = true }
    if (open) CarSheet("本机定时", { open = false }) { first ->
        fun choose(n: Int) { timer.set(n); open = false }
        TvButton("播完这首暂停", Modifier.focusRequester(first).fillMaxWidth(), selected = minutes == -1) { choose(-1) }
        for (pair in listOf(15 to 30, 45 to 60)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (n in listOf(pair.first, pair.second)) TvButton("$n 分钟", Modifier.weight(1f)) { choose(n) }
            }
        }
        if (minutes != 0) TvButton("取消定时", Modifier.fillMaxWidth()) { choose(0) }
        CarBack("关闭") { open = false }
    }
}
