package com.trackferry.audio

import android.app.Application
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.ParserException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.DiscardingTrackOutput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ForwardingTrackOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import java.io.File
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@androidx.annotation.OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class OriginalAudioTest {
    internal class Audio(val capture: java.io.ByteArrayOutputStream? = null) : ForwardingTrackOutput(DiscardingTrackOutput()), ExtractorOutput {
        lateinit var format: Format
        lateinit var map: SeekMap
        var position = -1L
        var bytes = 0L
        override fun track(id: Int, type: Int): TrackOutput = this
        override fun endTracks() = Unit
        override fun seekMap(seekMap: SeekMap) { map = seekMap }
        override fun format(format: Format) { this.format = format }
        override fun sampleData(data: androidx.media3.common.util.ParsableByteArray, length: Int) {
            capture?.write(data.data, data.position, length)
            super.sampleData(data, length)
        }
        override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
            position = timeUs
            bytes += size
        }
    }

    @Test fun sniffOnlyNewContainers() {
        for (prefix in listOf("fLaC", "ID3", "RIFF", "OggS", "MP4 ", "    ftyp", "FORM    ILBM"))
            assertFalse(LocalFormats.accepts(prefix.padEnd(16).toByteArray()))
        for (prefix in listOf("MAC ", "wvpk", "DSD ", "FRM8        DSD ", "FORM    AIFF", "MPCK", "tBaK", "TTA1"))
            assertTrue(LocalFormats.accepts(prefix.padEnd(16).toByteArray()))
        if (System.getProperty("trackferry.test.decoder") == null) assertEquals("opus", LocalFormats.originals)
    }

    @Test fun dtsOnlyInsideWaveData() {
        val sync = byteArrayOf(-1, 31, 0, -24)
        val wave = "RIFF....WAVEJUNK".toByteArray() + byteArrayOf(4, 0, 0, 0) + sync +
            "data".toByteArray() + byteArrayOf(16, 0, 0, 0)
        assertFalse(LocalFormats.accepts(wave + ByteArray(16)))
        // One sync word without a valid fmt chunk and another frame is not DTS.
        assertFalse(LocalFormats.accepts(wave + ByteArray(12) + sync))
    }

    @Test fun sharedDtsWaveCases() {
        val cases = generateSequence(File("").absoluteFile) { it.parentFile }
            .map { it.resolve("native-core/testdata/dts-wave.tsv") }.first { it.isFile }
        fun hex(text: String) = ByteArray(text.length / 2) {
            text.substring(it * 2, it * 2 + 2).toInt(16).toByte()
        }
        for (line in cases.readLines().drop(1)) {
            val v = line.split('\t')
            val fmt = hex(v[1])
            val data = ByteArray(8192)
            hex(v[2]).copyInto(data)
            hex(v[4]).copyInto(data, v[3].toInt())
            val wave = java.nio.ByteBuffer.allocate(28 + fmt.size + data.size).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                .put("RIFF....WAVEfmt ".toByteArray()).putInt(fmt.size).put(fmt)
                .put("data".toByteArray()).putInt(data.size).put(data).array()
            assertEquals(v[0], v[5] == "1", LocalFormats.accepts(wave))
        }
    }

    @Test fun packedDtsAndCoreProduceIdenticalPcm() {
        val dir = System.getProperty("trackferry.test.samples")?.let(::File) ?: return
        assertTrue("dts-wav" in LocalFormats.supported)
        fun pcm(name: String): ByteArray {
            val data = dir.resolve(name).readBytes()
            val source = LocalFormats.wrap(ByteArrayDataSource(data))
            val spec = DataSpec(Uri.parse("https://music.example.com/track"))
            try {
                source.open(spec)
                val bytes = java.io.ByteArrayOutputStream()
                val block = ByteArray(4096)
                while (true) {
                    val n = source.read(block, 0, block.size)
                    if (n == C.RESULT_END_OF_INPUT) break
                    bytes.write(block, 0, n)
                }
                val decoded = bytes.toByteArray()
                assertEquals("TFPCM001", String(decoded, 0, 8))
                assertEquals(176640 * 4 + 24, decoded.size)
                assertEquals(176640L, java.nio.ByteBuffer.wrap(decoded).getLong(16))
                source.close()
                val at = 24 + 44100 * 4
                source.open(spec.subrange(at.toLong()))
                val n = source.read(block, 0, block.size)
                assertTrue(n > 0)
                assertArrayEquals(decoded.copyOfRange(at, at + n), block.copyOf(n))
                return decoded.copyOfRange(24, decoded.size)
            } finally { source.close() }
        }
        val expected = pcm("core.dts")
        assertArrayEquals(expected, pcm("packed.wav"))
        assertArrayEquals(expected, pcm("padded.wav"))
        val ordinary = dir.resolve("pcm-sync.wav").readBytes()
        val source = LocalFormats.wrap(ByteArrayDataSource(ordinary))
        try {
            val spec = DataSpec(Uri.parse("https://music.example.com/pcm"))
            val input = DefaultExtractorInput(source, 0, source.open(spec))
            val copy = ByteArray(ordinary.size)
            input.readFully(copy, 0, copy.size)
            assertArrayEquals(ordinary, copy)
        } finally { source.close() }
    }

    @Test fun playbackThroughMedia3() {
        val dir = System.getProperty("trackferry.test.samples")?.let(::File)
        if (dir == null) {
            assertFalse(LocalFormats.available)
            return
        }
        assertTrue(LocalFormats.available)
        val spec = DataSpec(Uri.parse("https://music.example.com/track"))
        for (ext in listOf("ape", "wv", "aiff", "dsf", "dff", "tta", "tak", "mpc", "wma", "dts", "opus", "wav")) {
            val data = dir.resolve("tone.$ext").readBytes()
            val source = LocalFormats.wrap(ByteArrayDataSource(data))
            val output = Audio()
            val extractor = MusicExtractors().createExtractors().first()
            fun input(at: Long): DefaultExtractorInput {
                val size = source.open(spec.subrange(at))
                return DefaultExtractorInput(source, at, size)
            }
            try {
                val start = input(0)
                if (ext == "opus" || ext == "wav") {
                    assertFalse(extractor.sniff(start))
                    start.resetPeekPosition()
                    val copy = ByteArray(data.size)
                    start.readFully(copy, 0, copy.size)
                    assertArrayEquals(data, copy)
                    continue
                }
                assertTrue(ext, extractor.sniff(start))
                start.resetPeekPosition()
                extractor.init(output)
                extractor.seek(0, 0)
                while (extractor.read(start, PositionHolder()) != Extractor.RESULT_END_OF_INPUT) Unit
                assertEquals(MimeTypes.AUDIO_RAW, output.format.sampleMimeType)
                assertEquals(C.ENCODING_PCM_16BIT, output.format.pcmEncoding)
                val frames = output.bytes / (2 * output.format.channelCount)
                assertTrue(ext, frames.toDouble() / output.format.sampleRate in 3.8..4.2)
                assertTrue(ext, output.map.isSeekable)
                val point = output.map.getSeekPoints(2_000_000L).first
                source.close()
                val next = input(point.position)
                extractor.seek(point.position, point.timeUs)
                assertEquals(Extractor.RESULT_CONTINUE, extractor.read(next, PositionHolder()))
                assertEquals(ext, 2_000_000L, output.position)
            } finally {
                source.close()
                extractor.release()
            }
        }
    }

    @Test fun adjacentApeAndWavPackKeepAllPcmAtTheSeam() {
        val folder = System.getProperty("trackferry.test.samples")?.let(::File)
        if (folder == null) {
            assertEquals("opus", LocalFormats.originals)
            return
        }
        val wave = folder.resolve("tone.wav").readBytes()
        val chunks = java.nio.ByteBuffer.wrap(wave).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        var header = 12
        while (chunks.getInt(header) != 0x61746164) { // RIFF data
            val length = chunks.getInt(header + 4)
            header += 8 + length + (length and 1)
        }
        val start = header + 8
        val reference = wave.copyOfRange(start, start + 21804 * 4)
        for (formats in listOf(listOf("ape", "wv"), listOf("wv", "ape"))) {
            val pcm = java.io.ByteArrayOutputStream()
            for ((index, ext) in formats.withIndex()) {
                val file = folder.resolve("$index.$ext")
                val source = LocalFormats.wrap(ByteArrayDataSource(file.readBytes()))
                val extractor = MusicExtractors().createExtractors().first()
                try {
                    val input = DefaultExtractorInput(source, 0, source.open(DataSpec(Uri.fromFile(file))))
                    assertTrue(extractor.sniff(input))
                    input.resetPeekPosition()
                    val sink = Audio(pcm)
                    extractor.init(sink)
                    extractor.seek(0, 0)
                    while (extractor.read(input, PositionHolder()) != Extractor.RESULT_END_OF_INPUT) Unit
                    assertEquals(C.ENCODING_PCM_16BIT, sink.format.pcmEncoding)
                    assertEquals(44100, sink.format.sampleRate)
                    assertEquals(2, sink.format.channelCount)
                    assertEquals(if (index == 0) 12137L else 9667L, sink.bytes / 4)
                } finally {
                    extractor.release()
                    source.close()
                }
            }
            assertArrayEquals(reference, pcm.toByteArray())
        }
    }

    @Test fun seekRequestsOnlyTheApePacketAndKeepsTheOriginalCacheKey() {
        val dir = System.getProperty("trackferry.test.samples")?.let(::File)
        if (dir == null) {
            assertFalse(LocalFormats.available)
            return
        }
        val data = dir.resolve("long.ape").readBytes()
        val raw = ByteArrayDataSource(data)
        val ranges = mutableListOf<DataSpec>()
        var received = 0L
        val source = LocalFormats.wrap(object : DataSource by raw {
            override fun open(dataSpec: DataSpec): Long {
                ranges.add(dataSpec)
                return raw.open(dataSpec)
            }
            override fun read(buffer: ByteArray, offset: Int, length: Int) =
                raw.read(buffer, offset, length).also { if (it > 0) received += it }
            override fun getResponseHeaders() = mapOf("ETag" to listOf("version"))
        })
        val spec = DataSpec.Builder().setUri("https://music.example.com/track").setKey("song@@original").build()
        val extractor = PcmExtractor()
        try {
            val output = Audio()
            extractor.init(output)
            val start = DefaultExtractorInput(source, 0, source.open(spec))
            extractor.read(start, PositionHolder())
            source.close()
            val point = output.map.getSeekPoints(40_000_000L).first
            val next = DefaultExtractorInput(source, point.position, source.open(spec.subrange(point.position)))
            extractor.seek(point.position, point.timeUs)
            extractor.read(next, PositionHolder())
            assertEquals(40_000_000L, output.position)
            assertTrue(ranges.all { it.key == spec.key && it.uri == spec.uri })
            assertTrue(ranges.any { it.position > data.size * 0.8 && it.httpRequestHeaders["If-Range"] == "version" })
            assertTrue(received < data.size / 3)
        } finally { source.close() }
    }

    @Test fun aFullReopenCanSwitchBetweenServerAndDiskWithoutLosingTheSeek() {
        val folder = System.getProperty("trackferry.test.samples")?.let(::File) ?: return
        val original = folder.resolve("long.ape").readBytes()
        val raw = ByteArrayDataSource(original)
        var version: String? = "online"
        var changeInRange = false
        val input = object : DataSource by raw {
            override fun open(spec: DataSpec): Long {
                if (changeInRange && spec.position > 0L) version = "changed"
                return raw.open(spec)
            }
            override fun getResponseHeaders() = version?.let { mapOf("ETag" to listOf(it)) } ?: emptyMap()
        }
        val source = LocalFormats.wrap(input)
        val spec = DataSpec(Uri.parse("https://music.example.com/track"))
        val extractor = PcmExtractor()
        val sink = Audio()
        fun seek(): Long {
            val point = sink.map.getSeekPoints(40_000_000L).first
            try {
                val data = DefaultExtractorInput(source, point.position, source.open(spec.subrange(point.position)))
                extractor.seek(point.position, point.timeUs)
                extractor.read(data, PositionHolder())
                return sink.position
            } finally { source.close() }
        }
        try {
            extractor.init(sink)
            try {
                extractor.read(DefaultExtractorInput(source, 0, source.open(spec)), PositionHolder())
            } finally { source.close() }
            version = null
            assertEquals(40_000_000L, seek())
            // A cached range may have no headers. Conflicting server tags are a version change.
            version = "online"
            changeInRange = true
            val interrupted = assertThrows(IOException::class.java) { seek() }
            assertFalse(interrupted is ParserException)
            changeInRange = false
            assertEquals(40_000_000L, seek())
            version = "new-etag"
            assertEquals(40_000_000L, seek())
        } finally { extractor.release() }
    }

    @Test fun aReopenRejectsChangedPcmLayoutEvenWhenTheUrlAndEtagAreUnchanged() {
        val folder = System.getProperty("trackferry.test.samples")?.let(::File) ?: return
        var audio = ByteArrayDataSource(folder.resolve("0.ape").readBytes())
        val input = object : DataSource by audio {
            override fun open(spec: DataSpec) = audio.open(spec)
            override fun close() = audio.close()
            override fun read(buffer: ByteArray, offset: Int, length: Int) = audio.read(buffer, offset, length)
        }
        val source = LocalFormats.wrap(input)
        val spec = DataSpec(Uri.parse("https://music.example.com/track"))
        try { source.open(spec) } finally { source.close() }
        for (replacement in listOf("1.ape", "tone.tak", "tone.dsf")) {
            audio = ByteArrayDataSource(folder.resolve(replacement).readBytes())
            try {
                val changed = assertThrows(IOException::class.java) { source.open(spec) }
                assertFalse(changed is ParserException)
            } finally { source.close() }
        }
        audio = ByteArrayDataSource(folder.resolve("0.ape").readBytes())
        try { source.open(spec) } finally { source.close() }
    }

    @Test fun dataSourceErrorsKeepTheirType() {
        val dir = System.getProperty("trackferry.test.samples")?.let(::File)
        val spec = DataSpec(Uri.parse("https://music.example.com/track"))
        val broken = LocalFormats.wrap(ByteArrayDataSource("MAC ".padEnd(128).toByteArray()))
        try {
            if (dir == null) assertEquals(128L, broken.open(spec))
            else assertThrows(ParserException::class.java) { broken.open(spec) }
        } finally { broken.close() }
        if (dir == null) return
        val raw = ByteArrayDataSource(dir.resolve("long.ape").readBytes())
        var bytes = 0
        val network = IOException("offline")
        val reader = object : DataSource by raw {
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                if (bytes > 32768) throw network
                return raw.read(buffer, offset, length).also { bytes += it }
            }
        }
        val stream = LocalFormats.wrap(reader)
        try {
            assertSame(network, assertThrows(IOException::class.java) {
                stream.open(spec)
                val buf = ByteArray(4096)
                while (stream.read(buf, 0, buf.size) >= 0) Unit
            })
        } finally { stream.close() }
    }
}
