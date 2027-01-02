package com.trackferry.tv

import androidx.media3.common.C
import androidx.media3.common.Metadata
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.extractor.metadata.id3.TextInformationFrame
import androidx.media3.extractor.metadata.vorbis.VorbisComment
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.nio.ByteBuffer
import java.nio.ByteOrder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class TvLevelTest {
    @Test fun taggedPcmUsesPeakAndResetsOnMissingOrInvalidMetadata() {
        val levels = TrackLevels()
        val processor = EqProcessor(levels)
        processor.configure(AudioProcessor.AudioFormat(44100, 2, C.ENCODING_PCM_16BIT))
        processor.flush()
        fun sample(): Int {
            val b = ByteBuffer.allocateDirect(4).order(ByteOrder.nativeOrder())
            b.putShort(12000).putShort(12000).flip()
            processor.queueInput(b)
            return processor.output.order(ByteOrder.nativeOrder()).short.toInt()
        }
        val gain = VorbisComment("REPLAYGAIN_TRACK_GAIN", "6 dB")
        val peak = VorbisComment("replaygain_track_peak", "0.8")
        try {
            levels.update(Metadata(gain, peak))
            assertEquals(12000, sample())
            SoundSettings.normalize.value = true
            assertTrue(sample() in 14998..15001)
            levels.update(Metadata(TextInformationFrame("TXXX", "REPLAYGAIN_TRACK_GAIN", listOf("-6.02 dB")), peak))
            assertTrue(sample() in 5999..6002)
            for (tags in listOf(Metadata(gain), Metadata(gain, VorbisComment("replaygain_track_peak", "NaN")), null)) {
                levels.update(tags)
                assertEquals(12000, sample())
            }
        } finally { SoundSettings.normalize.value = false }
    }
}
