package com.trackferry.audio

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.ForwardingExtractor
import androidx.media3.extractor.ForwardingExtractorOutput
import androidx.media3.extractor.ForwardingTrackOutput
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.mp4.Mp4Extractor

/** 保留 Media3 的格式探测、MP3 延迟和已有标签。只补齐 AAC-LC 末包中未计入时间表的采样。 */
@androidx.annotation.OptIn(UnstableApi::class)
internal class MusicExtractors(
    private val defaults: DefaultExtractorsFactory = DefaultExtractorsFactory(),
) : ExtractorsFactory by defaults {
    override fun createExtractors(): Array<Extractor> = createExtractors(Uri.EMPTY, emptyMap())

    override fun createExtractors(uri: Uri, responseHeaders: Map<String, List<String>>): Array<Extractor> {
        val standard = defaults.createExtractors(uri, responseHeaders).map { extractor ->
            val mp4 = extractor.underlyingImplementation as? Mp4Extractor
            if (mp4 == null) extractor else object : ForwardingExtractor(extractor) {
                override fun init(output: ExtractorOutput) = super.init(MusicOutput(output, mp4))
            }
        }.toTypedArray()
        return if (LocalFormats.available) arrayOf<Extractor>(PcmExtractor(), *standard) else standard
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
private class MusicOutput(output: ExtractorOutput, private val mp4: Mp4Extractor) : ForwardingExtractorOutput(output) {
    private val pending = mutableListOf<() -> Unit>()
    private var tracks = 0

    override fun track(id: Int, type: Int): TrackOutput {
        val target = super.track(id, type)
        val index = tracks++
        if (type != C.TRACK_TYPE_AUDIO) return target
        return object : ForwardingTrackOutput(target) {
            private var lengthUs = C.TIME_UNSET
            override fun durationUs(durationUs: Long) {
                lengthUs = durationUs
                super.durationUs(durationUs)
            }

            override fun format(format: Format) {
                if (format.sampleMimeType != MimeTypes.AUDIO_AAC || format.codecs != "mp4a.40.2" ||
                    format.encoderDelay <= 0 || format.encoderPadding != 0 || format.sampleRate <= 0 ||
                    lengthUs !in 1..Long.MAX_VALUE / format.sampleRate - 1) return super.format(format)

                // endTracks 前 Mp4Extractor 还没有装好采样表。只借用表的长度和头两个时间戳。
                pending.add {
                    val times = mp4.getSampleTimestampsUs(index)
                    fun frames(us: Long) = (us * format.sampleRate + 500_000L) / 1_000_000L
                    val tail = times.size * 1024L - format.encoderDelay - frames(lengthUs)
                    val complete = if (times.size >= 2 && frames(times[1] - times[0]) == 1024L && tail in 1..1023)
                        format.buildUpon().setEncoderPadding(tail.toInt()).build() else format
                    target.format(complete)
                }
            }
        }
    }

    override fun endTracks() {
        pending.forEach { it() }
        pending.clear()
        super.endTracks()
    }
}
