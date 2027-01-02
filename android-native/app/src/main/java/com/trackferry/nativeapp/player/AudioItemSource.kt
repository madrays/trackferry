package com.trackferry.nativeapp.player

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.extractor.*
import com.trackferry.audio.MusicExtractors

/** 无缝衔接时下一首会提前解码。让增益跟着解码的音轨，不能按界面上当前显示的歌取。 */
@androidx.annotation.OptIn(UnstableApi::class)
internal class AudioItemSource(private val data: DataSource.Factory) :
    MediaSource.Factory by DefaultMediaSourceFactory(data, MusicExtractors()) {
    override fun createMediaSource(mediaItem: MediaItem): MediaSource {
        val item = mediaItem.localConfiguration?.tag as? AudioItem
        val extractors = if (item == null) MusicExtractors() else ItemExtractors(item)
        return DefaultMediaSourceFactory(data, extractors).createMediaSource(mediaItem)
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
internal class ItemExtractors(private val item: AudioItem) : ExtractorsFactory {
    override fun createExtractors() = createExtractors(Uri.EMPTY, emptyMap())

    override fun createExtractors(uri: Uri, responseHeaders: Map<String, List<String>>): Array<Extractor> =
        MusicExtractors().createExtractors(uri, responseHeaders).map { extractor ->
            object : ForwardingExtractor(extractor) {
                override fun init(output: ExtractorOutput) = super.init(object : ForwardingExtractorOutput(output) {
                    override fun track(id: Int, type: Int): TrackOutput {
                        val target = super.track(id, type)
                        if (type != C.TRACK_TYPE_AUDIO) return target
                        return object : ForwardingTrackOutput(target) {
                            override fun format(format: Format) {
                                super.format(format.buildUpon().setCustomData(item).build())
                            }
                        }
                    }
                })
            }
        }.toTypedArray()
}
