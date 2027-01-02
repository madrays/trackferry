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
    private val albumPeak = VorbisComment("REPLAYGAIN_ALBUM_PEAK", "0.8")
    private val trackPeak = VorbisComment("REPLAYGAIN_TRACK_PEAK", "0.4")
    private val peak = VorbisComment("REPLAYGAIN_TRACK_PEAK", "0.98")

    @Test fun usesMatchingPeakAndNeverInfersGainFromPeakAlone() {
        assertNull(replayGain(null))
        assertNull(replayGain(Metadata(peak)))
        assertNull(replayGain(Metadata(track, albumPeak)))
        assertNull(replayGain(Metadata(album, peak)))
        for (bad in listOf("NaN", "-Infinity", "102 dB", "bad")) {
            assertNull(replayGain(Metadata(VorbisComment("REPLAYGAIN_TRACK_GAIN", bad), peak)))
        }
        assertEquals(0.501f, replayGain(Metadata(album, albumPeak))!!, 0.001f)
        assertEquals(1.995f, replayGain(Metadata(album, track, albumPeak, trackPeak))!!, 0.001f)
        assertEquals(1f, replayGain(Metadata(track, peak))!!, 0.001f)
    }

    @Test fun optionalServerTagsKeepZeroAndDoNotMixTrackAndAlbum() {
        fun read(json: String) = com.trackferry.nativeapp.network.ClientApiService.parseSongTechJson(json).replayLevel()
        assertNull(read("{}"))
        assertNull(read("""{"replay_gain_db":-3,"replay_album_peak":0.95}"""))
        assertNull(read("""{"replay_peak":1,"replay_gain_db":"invalid"}"""))
        assertEquals(1f, read("""{"replay_gain_db":0,"replay_peak":0.9,"replay_album_gain_db":-10}""")!!, 0f)
        assertEquals(0.1f, read("""{"replay_album_gain_db":-20,"replay_album_peak":0.75}""")!!, 0.001f)
    }

    @Test fun decodedSamplesRespectSwitchAndResetWhenTheNextStreamHasNoTags() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val settings = AppPreferences(app)
        val dsp = AudioDspController()
        val processor = TrackFerryPcmProcessor(dsp) { settings.normalizeVolume.value }
        val output = Proxy.newProxyInstance(AudioSink::class.java.classLoader, arrayOf(AudioSink::class.java)) { _, _, _ -> null } as AudioSink
        val sink = SpectrumSink(output, PlaybackStore(), processor)
        // 48 kHz 的原生限幅器保留 95 帧前视。切开关不会丢掉之前已交给它的声音。
        val latency = if (com.trackferry.nativeapp.core.TfCoreBridge.isNativeAvailable) 95 else 0
        var prior: Int? = null
        fun start(metadata: Metadata?) {
            prior = null
            sink.configure(Format.Builder().setSampleMimeType(MimeTypes.AUDIO_RAW).setMetadata(metadata).build(), 0, null)
            processor.configure(AudioProcessor.AudioFormat(48000, 1, C.ENCODING_PCM_16BIT))
            processor.flush(AudioProcessor.StreamMetadata.DEFAULT)
        }
        fun checkBlock(expected: Int) {
            val pcm = ByteBuffer.allocateDirect(1024).order(ByteOrder.nativeOrder())
            repeat(512) { pcm.putShort(1000) }
            pcm.flip()
            processor.queueInput(pcm)
            val samples = processor.output
            val previous = prior
            if (previous != null) repeat(latency) { assertEquals(previous, samples.short.toInt()) }
            assertEquals(512 - latency, samples.remaining() / 2)
            repeat(512 - latency) { assertEquals(expected, samples.short.toInt()) }
            prior = expected
        }
        start(Metadata(album, albumPeak))
        checkBlock(1000)
        settings.saveNormalizeVolume(true)
        assertTrue(AppPreferences(app).normalizeVolume.value)
        checkBlock(501)
        dsp.setBypassed(true)
        checkBlock(1000)
        dsp.setBypassed(false)
        start(null)
        checkBlock(1000)
        val old = AudioItem()
        val next = AudioItem()
        fun format(item: AudioItem) = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_RAW).setCustomData(item).build()
        sink.configure(format(old), 0, null)
        old.serverGain = 0.25f
        checkBlock(250)
        sink.configure(format(next), 0, null)
        old.serverGain = 2f
        checkBlock(1000)
        next.serverGain = 0.5f
        checkBlock(500)
        processor.queueEndOfStream()
        val tail = processor.output
        assertEquals(latency * 2, tail.remaining())
        repeat(latency) { assertEquals(500, tail.short.toInt()) }
        processor.reset()
    }
}
