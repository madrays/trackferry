package com.trackferry.tv

import androidx.media3.common.C
import androidx.media3.common.Metadata
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.common.Player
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
    /** 保留 Media3 真条目、顺序和暂停意愿，只替换设备的解码就绪与出声时钟。 */
    private class Clocked(val real: ExoPlayer) : ExoPlayer by real {
        var at = 0L
        var closed = false
        override fun prepare() {}
        override fun getPlaybackState() = Player.STATE_READY
        override fun getDuration() = 10000L
        override fun getCurrentPosition() = at
        override fun getBufferedPosition() = 10000L
        override fun isPlaying() = real.playWhenReady
        override fun getAudioFormat() = androidx.media3.common.Format.Builder().setSampleRate(44100).setChannelCount(2).build()
        override fun release() { closed = true; real.release() }
    }

    @Test fun secondDecoderHandsOverOnceAndStopsOnPause() {
        fun deck() = Clocked(ExoPlayer.Builder(org.robolectric.RuntimeEnvironment.getApplication()).build())
        val first = deck()
        val second = deck()
        val songs = (1L..3).map { CarPageKit.song(it).mediaItem(true) }
        first.setMediaItems(songs, 0, 0)
        first.at = 8500
        first.play()
        var ready = false
        var switches = 0
        var active = first
        val fade = TvFade({ active }, { ready }, { second }) { next, _ -> switches++; active = next as Clocked }
        try {
            fade.step(first, 2)
            assertNull(second.currentMediaItem)
            ready = true
            first.repeatMode = Player.REPEAT_MODE_ONE
            fade.step(first, 2)
            assertNull(second.currentMediaItem)
            first.repeatMode = Player.REPEAT_MODE_OFF
            first.pauseAtEndOfMediaItems = true
            fade.step(first, 2)
            assertNull(second.currentMediaItem)
            first.pauseAtEndOfMediaItems = false
            fade.step(first, 2)
            fade.step(first, 2)
            assertEquals(0, switches)
            second.at = 25
            fade.step(first, 2)
            assertEquals(1, switches)
            assertSame(second, active)
            assertEquals(songs[1].mediaId, active.currentMediaItem?.mediaId)
            assertEquals(songs.map { it.mediaId }, active.snapshot().items.map { it.mediaId })
            second.at = 750
            fade.step(second, 2)
            assertEquals(.5f, first.volume, .001f)
            second.pause()
            fade.step(second, 2)
            assertTrue(first.closed)
            assertFalse(active.playWhenReady)
            assertEquals(1, switches)
        } finally {
            fade.close()
            if (!first.closed) first.release()
            if (!second.closed) second.release()
        }
    }

    @Test fun crossfadeRequiresMatchingPreparedDecodersAndFollowsPlayout() {
        val format = androidx.media3.common.Format.Builder().setSampleRate(44100).setChannelCount(2).build()
        val other = format.buildUpon().setSampleRate(48000).build()
        assertEquals(0L, overlapMs(0, 1000, 3000, 3000, format, format))
        assertEquals(0L, overlapMs(3, 1000, 3000, 800, format, format))
        assertEquals(0L, overlapMs(3, 1000, 3000, 3000, format, other))
        assertEquals(0L, overlapMs(3, 1600, 3000, 3000, format, format))
        assertEquals(1400L, overlapMs(3, 1400, 3000, 3000, format, format))
        assertEquals(.5f, fadeRatio(700, 700, 1400), 0f)
        assertEquals(1f, fadeRatio(1350, 0, 1400), 0f)
    }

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
