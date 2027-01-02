package com.trackferry.nativeapp.player

import android.app.Application
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.exoplayer.audio.TrimmingAudioProcessor
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.DefaultExtractorInput
import com.trackferry.audio.MusicExtractors
import androidx.media3.extractor.DiscardingTrackOutput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ForwardingTrackOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.flac.FlacExtractor
import androidx.media3.extractor.mp3.Mp3Extractor
import androidx.media3.extractor.mp4.Mp4Extractor
import java.io.File
import java.io.RandomAccessFile
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@androidx.annotation.OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AudioSeamTest {
    private class Audio : ForwardingTrackOutput(DiscardingTrackOutput()), ExtractorOutput {
        lateinit var format: Format
        var duration = 0L
        var packets = 0
        override fun track(id: Int, type: Int): TrackOutput = this
        override fun endTracks() = Unit
        override fun seekMap(seekMap: SeekMap) = Unit
        override fun durationUs(durationUs: Long) { duration = durationUs }
        override fun format(format: Format) { this.format = format }
        override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) { packets++ }
    }

    private fun extract(name: String, item: AudioItem? = null): Audio {
        val path = generateSequence(File("").absoluteFile) { it.parentFile }
            .map { it.resolve("native-core/testdata/seam/$name") }.first { it.exists() }
        val factory = if (item == null) MusicExtractors() else ItemExtractors(item)
        val extractor = factory.createExtractors(Uri.fromFile(path), emptyMap()).first {
            when (path.extension) {
                "m4a" -> it.underlyingImplementation is Mp4Extractor
                "mp3" -> it.underlyingImplementation is Mp3Extractor
                else -> it.underlyingImplementation is FlacExtractor
            }
        }
        val audio = Audio()
        RandomAccessFile(path, "r").use { file ->
            fun input() = DefaultExtractorInput({ b, start, len -> file.read(b, start, len) }, file.filePointer, file.length())
            val position = PositionHolder()
            var stream = input()
            extractor.init(audio)
            while (true) when (extractor.read(stream, position)) {
                Extractor.RESULT_END_OF_INPUT -> break
                Extractor.RESULT_SEEK -> { file.seek(position.position); stream = input() }
            }
            extractor.release()
        }
        return audio
    }

    @Test fun eachDecodedFormatKeepsItsOwnGainWithoutChangingEncoderTrimming() {
        for (ext in listOf("flac", "mp3", "m4a")) {
            val item = AudioItem()
            val raw = extract("0.$ext").format
            val bound = extract("0.$ext", item).format
            org.junit.Assert.assertSame(item, bound.customData)
            assertEquals(raw.encoderDelay, bound.encoderDelay)
            assertEquals(raw.encoderPadding, bound.encoderPadding)
        }
    }

    // MediaCodec 不在宿主机运行。实际文件交给 Media3 解包，用带已知补白的 PCM 核对它的裁剪器。
    @Test fun bothSegmentsKeepEverySineSampleThroughMedia3Trimming() {
        val pcm = AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_16BIT)
        fun sample(i: Int) = (16_000 * sin(2 * PI * 111 * i / 12_137)).roundToInt().toShort()
        for (ext in listOf("flac", "mp3", "m4a")) {
            var offset = 0
            val trim = TrimmingAudioProcessor()
            for ((index, frames) in listOf(12_137, 9_667).withIndex()) {
                val audio = extract("$index.$ext")
                val format = audio.format
                val count = when (ext) {
                    "mp3" -> audio.packets * 1152
                    "m4a" -> audio.packets * 1024
                    else -> ((audio.duration * format.sampleRate + 500_000L) / 1_000_000L).toInt()
                }
                val head = when (ext) { "mp3" -> 576; "m4a" -> 1024; else -> 0 }
                assertEquals(head, format.encoderDelay)
                assertEquals("$ext $index", count - head - frames, format.encoderPadding)
                val data = ByteBuffer.allocateDirect(count * 4).order(ByteOrder.nativeOrder())
                repeat(count) { i ->
                    val value = if (i - head in 0 until frames) sample(offset + i - head) else Short.MAX_VALUE
                    data.putShort(value).putShort(value)
                }
                data.flip()
                trim.setTrimFrameCount(format.encoderDelay, format.encoderPadding)
                trim.configure(pcm)
                trim.flush(AudioProcessor.StreamMetadata.DEFAULT)
                val out = if (!trim.isActive) data else {
                    trim.queueInput(data)
                    val samples = trim.output
                    // DefaultAudioSink 先配置下一段，再结束上一段。
                    trim.configure(pcm)
                    trim.queueEndOfStream()
                    assertEquals(0, trim.output.remaining())
                    samples
                }
                assertEquals(frames * 4, out.remaining())
                if (System.getProperty("trackferry.test.nativeLibrary") != null) {
                    val dsp = TrackFerryPcmProcessor(AudioDspController())
                    dsp.configure(pcm)
                    dsp.flush(AudioProcessor.StreamMetadata.DEFAULT)
                    val processed = ByteBuffer.allocate(out.remaining())
                    val input = out.duplicate()
                    while (input.hasRemaining()) {
                        val length = minOf(input.remaining(), 73 * 4)
                        dsp.queueInput(input.slice().apply { limit(length) })
                        processed.put(dsp.output)
                        input.position(input.position() + length)
                    }
                    dsp.queueEndOfStream()
                    processed.put(dsp.output).flip()
                    assertEquals(out, processed)
                    dsp.reset()
                }
                repeat(frames) {
                    val expected = sample(offset++)
                    assertEquals(expected, out.short)
                    assertEquals(expected, out.short)
                }
            }
            assertEquals(21_804, offset)
        }
    }
}
