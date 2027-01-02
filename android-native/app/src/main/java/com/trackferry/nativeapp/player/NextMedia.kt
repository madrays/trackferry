package com.trackferry.nativeapp.player

import android.net.Uri
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import com.trackferry.nativeapp.data.AudioCacheEntry
import com.trackferry.nativeapp.data.LibraryAudio
import com.trackferry.nativeapp.data.PreloadKey
import com.trackferry.nativeapp.model.PlaybackSnapshot
import com.trackferry.nativeapp.model.Track
import java.io.File

@androidx.annotation.OptIn(UnstableApi::class)
internal fun Track.musicItem(uri: Uri, quality: String, wmaMp3: Boolean, tag: AudioItem = AudioItem()): MediaItem =
    MediaItem.Builder()
        .setMediaId(id)
        .setCustomCacheKey("$id@@$quality")
        .apply { if (wmaMp3) setMimeType(MimeTypes.AUDIO_MPEG) }
        .setUri(uri)
        .setTag(tag)
        .setMediaMetadata(
            MediaMetadata.Builder()
                .setTitle(title)
                .setDisplayTitle(title)
                .setArtist(artist)
                .setSubtitle(artist)
                .setAlbumTitle(album)
                .setArtworkUri(sessionArtworkUri())
                .build()
        )
        .build()

internal class AudioItem(val entry: AudioCacheEntry? = null, val compatible: Boolean = false) {
    var requested = false
    @Volatile var serverGain = 1f
}

/** 每个待播项有自己的标记。相同的歌、文件和位置也可能来自两轮不同的预取。 */
@androidx.annotation.OptIn(UnstableApi::class)
internal class NextMedia(
    val player: ExoPlayer,
    val occurrence: Long,
    private val before: PlaybackSnapshot,
    val index: Int,
    val key: PreloadKey,
    entry: AudioCacheEntry?,
    val quality: String,
    val file: File,
) {
    val track = before.queue[index]
    private val token = AudioItem(entry)
    val temporary = entry == null
    val mp3 = key.audio.wmaMp3 || entry?.quality == LibraryAudio.WMA_MP3_CACHE
    val item = track.musicItem(Uri.fromFile(file), entry?.quality ?: key.audio.cacheQuality, mp3, token)

    val entered get() = owns(player.currentMediaItem)

    fun owns(media: MediaItem?): Boolean = media?.localConfiguration?.tag === token

    fun matches(now: PlaybackSnapshot) = now.queue === before.queue && now.currentIndex == before.currentIndex &&
        now.playMode == before.playMode && now.qualityTier == before.qualityTier &&
        now.qualityApplyNonce == before.qualityApplyNonce && now.outputTargetId == "local" &&
        !now.isScrubbing && now.pendingSeekTargetMs == null

    fun withdraw() {
        if (player.currentMediaItemIndex == 0 && player.mediaItemCount == 2 && owns(player.getMediaItemAt(1)))
            player.removeMediaItem(1)
    }
}
