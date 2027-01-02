package com.trackferry.nativeapp.player

import android.app.Application
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.Metadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.extractor.metadata.id3.TextInformationFrame
import androidx.media3.extractor.metadata.vorbis.VorbisComment
import androidx.test.core.app.ApplicationProvider
import com.trackferry.nativeapp.data.AppPreferences
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@androidx.annotation.OptIn(UnstableApi::class)
class ReplayGainTest {
    private val track = TextInformationFrame("TXXX", "replaygain_track_gain", listOf("+6.0 dB"))
    private val album = VorbisComment("REPLAYGAIN_ALBUM_GAIN", "-6 dB")
    private val peak = VorbisComment("REPLAYGAIN_TRACK_PEAK", "0.98")

    @Test fun usesMatchingPeakAndNeverInfersGainFromPeakAlone() {
        assertEquals(1f, replayGain(null), 0f)
        assertEquals(1f, replayGain(Metadata(peak)), 0f)
        for (bad in listOf("NaN", "-Infinity", "102 dB", "bad")) {
            assertEquals(1f, replayGain(Metadata(VorbisComment("REPLAYGAIN_TRACK_GAIN", bad))), 0f)
        }
        assertEquals(0.501f, replayGain(Metadata(album)), 0.001f)
        assertEquals(1.995f, replayGain(Metadata(album, track)), 0.001f)
        assertEquals(1f, replayGain(Metadata(track, peak)), 0.001f)
    }

    @Test fun decodedSamplesRespectSwitchAndResetWhenTheNextStreamHasNoTags() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val settings = AppPreferences(app)
        val dsp = AudioDspController()
        val processor = TrackFerryPcmProcessor(dsp) { settings.normalizeVolume.value }
        val output = Proxy.newProxyInstance(AudioSink::class.java.classLoader, arrayOf(AudioSink::class.java)) { _, _, _ -> null } as AudioSink
        val sink = SpectrumSink(output, PlaybackStore(), processor)
        fun start(metadata: Metadata?) {
            sink.configure(Format.Builder().setSampleMimeType(MimeTypes.AUDIO_RAW).setMetadata(metadata).build(), 0, null)
            processor.configure(AudioProcessor.AudioFormat(48000, 1, C.ENCODING_PCM_16BIT))
            processor.flush(AudioProcessor.StreamMetadata.DEFAULT)
        }
        fun sample(): Int {
            val pcm = ByteBuffer.allocateDirect(1024).order(ByteOrder.nativeOrder())
            repeat(512) { pcm.putShort(1000) }
            pcm.flip()
            processor.queueInput(pcm)
            return processor.output.short.toInt()
        }
        start(Metadata(album))
        assertEquals(1000, sample())
        settings.saveNormalizeVolume(true)
        assertTrue(AppPreferences(app).normalizeVolume.value)
        assertTrue(sample() in 500..502)
        dsp.setBypassed(true)
        assertEquals(1000, sample())
        dsp.setBypassed(false)
        start(null)
        assertEquals(1000, sample())
        processor.reset()
    }
}
