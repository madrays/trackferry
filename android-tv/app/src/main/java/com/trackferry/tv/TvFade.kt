package com.trackferry.tv

import android.os.Handler
import androidx.media3.common.Format
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest

/** 音量包络只写音频输出，用户音量、遥控快照和媒体会话始终保持原值。 */
@UnstableApi
internal class FadeOutput(@Volatile var primary: Boolean = true) {
    @Volatile var warming = !primary
    @Volatile var level = if (primary) 1f else 0f
        private set
    @Volatile var sink: TapSink? = null
    private var audio: Handler? = null

    fun level(player: ExoPlayer, value: Float) {
        level = value
        val handler = audio ?: Handler(player.playbackLooper).also { audio = it }
        handler.post { sink?.applyLevel() }
    }
}

internal fun overlapMs(seconds: Int, remaining: Long, nextDuration: Long, buffered: Long,
                       current: Format?, next: Format?): Long {
    if (seconds <= 0 || current == null || next == null || current.sampleRate <= 0 ||
        current.channelCount !in 1..2 || current.sampleRate != next.sampleRate || current.channelCount != next.channelCount) return 0
    val length = minOf(seconds * 1000L, nextDuration / 2)
    return if (remaining in 250..length && buffered >= remaining) remaining else 0
}

internal fun fadeRatio(position: Long, oldRemaining: Long, length: Long): Float =
    (maxOf(position, length - oldRemaining).toFloat() / length.coerceAtLeast(1)).coerceIn(0f, 1f)

/** 仅在自然切歌时预备第二个解码器。交接前所有操作都可撤销，不改现有无缝队列。 */
@UnstableApi
internal class TvFade(
    private val player: () -> ExoPlayer, private val cached: (androidx.media3.common.MediaItem) -> Boolean,
    private val build: (FadeOutput) -> ExoPlayer, private val promote: (ExoPlayer, FadeOutput) -> Unit,
) : Player.Listener {
    private var active: ExoPlayer? = null
    private var other: ExoPlayer? = null
    private var incoming: FadeOutput? = null
    private var outgoing = false
    private var tried: String? = null
    private var length = 0L

    private fun follow(p: ExoPlayer?) {
        active?.removeListener(this)
        active = p
        p?.addListener(this)
    }

    suspend fun watch() {
        SoundSettings.fadeSeconds.collectLatest { seconds ->
            if (seconds == 0) return@collectLatest
            try {
                while (true) {
                    val p = player()
                    if (active !== p) follow(p)
                    step(p, seconds)
                    delay(if (outgoing) 16L else if (other != null) 40L else 300L)
                }
            } finally { close() }
        }
    }

    override fun onIsPlayingChanged(isPlaying: Boolean) { if (!isPlaying) cancel() }
    override fun onPositionDiscontinuity(old: Player.PositionInfo, new: Player.PositionInfo, reason: Int) = cancel()
    override fun onRepeatModeChanged(repeatMode: Int) = cancel()
    override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) = cancel()
    override fun onTimelineChanged(timeline: Timeline, reason: Int) {
        if (reason == Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED) cancel()
    }

    fun close() { cancel(); follow(null) }

    fun cancel() {
        tried = null
        val extra = other ?: return
        other = null
        if (outgoing) incoming?.level(player(), 1f)
        outgoing = false
        incoming = null
        extra.pause()
        extra.release()
    }

    internal fun step(p: ExoPlayer, seconds: Int) {
        if (seconds <= 0 || !p.isPlaying || NasPlayback.dragging.value || p.pauseAtEndOfMediaItems) { cancel(); return }
        if (outgoing) {
            val tail = other ?: return
            if (!tail.isPlaying || tail.playerError != null) { cancel(); return }
            val t = fadeRatio(p.currentPosition, tail.duration - tail.currentPosition, length)
            tail.volume = p.volume * (1f - t)
            incoming?.level(p, t)
            if (t >= 1f) cancel()
            return
        }
        val left = p.duration - p.currentPosition
        val next = p.nextForPreload()
        if (next == null || left !in 250L..(seconds * 1000L + 4500L) ||
            p.shuffleModeEnabled && p.nextMediaItemIndex == 0 || !cached(next)) {
            cancel()
            return
        }
        val standby = other
        if (standby == null) {
            if (next.mediaId == tried) return
            tried = next.mediaId
            val mix = FadeOutput(false)
            incoming = mix
            try {
                val warm = build(mix)
                other = warm
                warm.volume = p.volume
                mix.level(warm, 0f)
                warm.setMediaItem(next)
                warm.prepare()
            } catch (_: RuntimeException) { cancel(); tried = next.mediaId }
            return
        }
        if (standby.playerError != null || standby.currentMediaItem != next) { cancel(); tried = next.mediaId; return }
        if (standby.playbackState != Player.STATE_READY) return
        val span = overlapMs(seconds, left, standby.duration, standby.bufferedPosition, p.audioFormat, standby.audioFormat)
        if (span == 0L) return
        val mix = incoming ?: return
        // 先等出声时钟前进。设备无法并行解码时，原列表照常播完。
        if (!standby.playWhenReady) { standby.play(); return }
        if (!standby.isPlaying || standby.currentPosition <= 0) return
        val at = p.nextMediaItemIndex
        val entries = List(p.mediaItemCount, p::getMediaItemAt)
        if (at !in entries.indices || entries[at] != next) { cancel(); return }
        if (at > 0) standby.addMediaItems(0, entries.take(at))
        if (at < entries.lastIndex) standby.addMediaItems(entries.drop(at + 1))
        standby.volume = p.volume
        TvOrder.transfer(p, standby)
        length = span
        other = p
        outgoing = true
        follow(null)
        promote(standby, mix)
        follow(standby)
    }
}
