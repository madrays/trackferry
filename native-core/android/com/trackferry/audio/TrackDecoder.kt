package com.trackferry.audio

import androidx.annotation.Keep
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.ParserException
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.SeekPoint
import androidx.media3.extractor.TrackOutput
import java.io.IOException
import java.nio.ByteBuffer

internal object LocalFormats {
    private val bundled = linkedSetOf("opus", "ape", "wv", "aiff", "aif", "dsf", "dff", "tta", "tak", "mpc", "dts", "dts-wav")
    val available by lazy {
        try {
            val host = System.getProperty("trackferry.test.decoder")
            if (host == null) System.loadLibrary("tfdecode") else System.load(host)
            true
        } catch (_: UnsatisfiedLinkError) { false }
    }
    val supported by lazy { if (available) bundled else setOf("opus") }
    val originals by lazy { supported.joinToString(",") }
    private val types = setOf("audio/x-ape", "audio/x-wavpack", "audio/aiff", "audio/x-dsf", "audio/x-dff",
        "audio/x-tta", "audio/x-tak", "audio/x-musepack", "audio/vnd.dts", "audio/x-ms-wma")

    fun isOriginalType(value: String?) = value?.substringBefore(';')?.trim()?.lowercase() in types

    // DTS-CD looks like stereo PCM. Only inspect the data chunk, never artwork or tags.
    fun wave(bytes: ByteArray) = ByteBuffer.wrap(bytes).run { int == 0x52494646 && getInt(8) == 0x57415645 }

    private val pcmSubtype = byteArrayOf(1, 0, 0, 0, 0, 0, 16, 0, -128, 0, 0, -86, 0, 56, -101, 113)

    private fun stereoPcm16(bytes: ByteArray, at: Int, size: Int): Boolean {
        val fmt = ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        fun word(i: Int) = fmt.getShort(at + i).toInt() and 0xffff
        if (size < 16 || word(2) != 2 || word(12) != 4 || word(14) != 16) return false
        return word(0) == 1 || word(0) == 0xfffe && size >= 40 && word(16) == 22 &&
            (word(18) == 0 || word(18) == 16) && pcmSubtype.indices.all { bytes[at + 24 + it] == pcmSubtype[it] }
    }

    private data class Core(val bytes: Int, val samples: Int, val rate: Int)

    // Match the server's core-frame boundaries, including 14-bit packing.
    private fun core(buffer: ByteBuffer, start: Int): Core? {
        val sync = buffer.getInt(start)
        if (!dts(buffer, start)) return null
        val little = sync == 0xfe7f0180.toInt() || sync == 0xff1f00e8.toInt()
        val width = if (sync == 0x1fffe800 || sync == 0xff1f00e8.toInt()) 14 else 16
        var fields = 0L
        for (i in 0 until 12 step 2) {
            val word = buffer.getShort(start + i)
            val value = if (little) java.lang.Short.reverseBytes(word) else word
            fields = (fields shl width) or (value.toLong() and ((1L shl width) - 1))
        }
        fields = fields ushr (6 * width - 70)
        val size = ((fields ushr 10).toInt() and 16383) + 1
        val samples = (((fields ushr 24).toInt() and 127) + 1) * 32
        val rate = fields.toInt() and 15
        if (size < 96 || samples % 256 != 0 || (fields ushr 32 and 31) != 31L ||
            (fields ushr 4 and 63) >= 10 || (rate !in 1..3 && rate !in 6..8 && rate !in 11..13)) return null
        return Core(if (width == 14) (size * 8 + 13) / 14 * 2 else size, samples, rate)
    }

    private fun dtsWave(bytes: ByteArray, size: Int): Boolean {
        val buffer = ByteBuffer.wrap(bytes)
        var pcm = false
        var chunk = 12
        while (chunk + 8 <= size) {
            val length = Integer.reverseBytes(buffer.getInt(chunk + 4)).toLong() and 0xffffffffL
            val data = chunk + 8
            if (buffer.getInt(chunk) == 0x64617461) {
                if (!pcm) return false
                val end = minOf(size, data + minOf(length, 16384L).toInt())
                for (start in data..end - 12) {
                    val first = core(buffer, start) ?: continue
                    var next = start + first.bytes
                    while (next < end && bytes[next] == 0.toByte()) next++
                    if (next - start > maxOf(first.bytes, first.samples * 4) || next + 12 > end ||
                        buffer.getInt(next) != buffer.getInt(start)) continue
                    val second = core(buffer, next) ?: continue
                    if (first.rate == second.rate && next - data + second.bytes <= length) return true
                }
                return false
            }
            if (length > size - data) return false
            if (buffer.getInt(chunk) == 0x666d7420) pcm = stereoPcm16(bytes, data, length.toInt())
            chunk = data + length.toInt() + (length.toInt() and 1)
        }
        return false
    }

    // Packed DTS carries the last four sync bits in word three.
    private fun dts(buffer: ByteBuffer, start: Int) = when (buffer.getInt(start)) {
        0x7ffe8001, 0xfe7f0180.toInt() -> true
        0x1fffe800 -> (buffer.getShort(start + 4).toInt() and 0xfff0) == 0x07f0
        0xff1f00e8.toInt() -> (buffer.getShort(start + 4).toInt() and 0xf0ff) == 0xf007
        else -> false
    }

    // Opus and ordinary WAV still go through Media3.
    fun accepts(bytes: ByteArray, size: Int = bytes.size): Boolean {
        val buffer = ByteBuffer.wrap(bytes)
        return when (buffer.int) {
            0x4d414320, 0x7776706b, 0x44534420, 0x54544131, 0x7442614b, 0x4d50434b -> true // MAC , wvpk, DSD , TTA1, tBaK, MPCK
            0x52494646 -> wave(bytes) && dtsWave(bytes, size)
            0x464f524d -> buffer.getInt(8) == 0x41494646 || buffer.getInt(8) == 0x41494643
            0x46524d38 -> buffer.getInt(12) == 0x44534420
            0x3026b275 -> buffer.getInt(4) == 0x8e66cf11.toInt()
            else -> dts(buffer, 0) || buffer.getInt(0) ushr 8 == 0x4d502b
        }
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    fun wrap(source: DataSource): DataSource = if (available) DecodedSource(source) else source

    fun failed(error: PlaybackException) = generateSequence<Throwable>(error) { it.cause }.any { it is DecodeError }
}

internal class DecodeError : Exception()

@androidx.annotation.OptIn(UnstableApi::class)
private fun broken(): Nothing = throw ParserException.createForMalformedContainer("无法解码这首歌的原件", DecodeError())

// The bridge is owned by one open DataSource and never used on the audio output thread.
@Keep
internal class TrackDecoder(private val reader: (Long, ByteBuffer) -> Int) {
    fun readAt(offset: Long, dst: ByteBuffer): Int = reader(offset, dst)
    external fun open(size: Long, info: LongArray): Long
    external fun decode(handle: Long, pcm: ByteBuffer): Int
    external fun seek(handle: Long, frame: Long): Int
    external fun close(handle: Long)
}

private const val HEADER = 24
private const val MAGIC = 0x544650434d303031L // TFPCM001

/**
 * Above the download/car caches, present a seekable PCM stream to Media3. Loader offsets are
 * bytes in this stream. Only the decoder's absolute reads become ranges on the original DataSpec.
 * The small header carries timing even for files without an extension or Content-Length.
 */
@androidx.annotation.OptIn(UnstableApi::class)
private class DecodedSource(private val source: DataSource) : DataSource by source {
    private fun header(name: String) = source.responseHeaders.entries
        .firstOrNull { it.key.equals(name, true) }?.value?.firstOrNull()

    private lateinit var spec: DataSpec
    private data class Layout(val rate: Long, val channels: Long, val frames: Long)
    private var layout: Layout? = null
    private var prefix = ByteArray(16)
    private var prefixSize = 0
    private var position = 0L
    private var cursor = 0L
    private var handle = 0L
    private var stride = 0
    private val input by lazy { ByteArray(32 * 1024) }
    private val output by lazy { ByteBuffer.allocateDirect(16 * 1024) }
    private val decoder = TrackDecoder(::readAt)
    private val header = ByteArray(HEADER)
    private data class Origin(val tag: String?, val uri: android.net.Uri?)
    private fun origin() = Origin(header("ETag"), source.uri)
    private lateinit var opened: Origin

    override fun open(dataSpec: DataSpec): Long {
        if (dataSpec.position != 0L && layout == null) return source.open(dataSpec)
        spec = if (dataSpec.position == 0L) dataSpec
            else dataSpec.buildUpon().setPosition(0).setLength(C.LENGTH_UNSET.toLong()).build()
        val length = source.open(spec)
        cursor = 0L
        position = 0L
        prefixSize = 0
        fun readPrefix(count: Int) {
            if (prefix.size < count) prefix = prefix.copyOf(count)
            while (prefixSize < count) {
                val n = source.read(prefix, prefixSize, count - prefixSize)
                if (n <= 0) break
                prefixSize += n
            }
        }
        readPrefix(16)
        val probe = if (prefixSize == 16 && LocalFormats.wave(prefix)) 32 * 1024 else 16
        if (probe > prefixSize) readPrefix(probe)
        if (prefixSize < 16 || !LocalFormats.accepts(prefix, prefixSize)) {
            // A damaged signature still belongs to the declared original. Never treat a
            // shortened network response as a codec failure.
            if (length > prefixSize && prefixSize < probe) throw IOException("音频读取中断")
            if (layout != null || LocalFormats.isOriginalType(header("Content-Type"))) broken()
            return length
        }
        // A complete reopen starts a new decoder. The cache may now own the bytes.
        // The extractor keeps its seek map, so the PCM timeline must still match.
        opened = origin()
        val info = LongArray(4)
        handle = decoder.open(length, info)
        if (handle == 0L) broken()
        val (rate, channels, frames) = info
        val current = Layout(rate, channels, frames)
        if (layout != null && layout != current) throw IOException("歌曲已更新")
        layout = current
        stride = channels.toInt() * 2
        ByteBuffer.wrap(header).putLong(MAGIC).putInt(rate.toInt()).putInt(channels.toInt()).putLong(frames)
        position = dataSpec.position
        output.limit(0)
        if (position > HEADER) {
            val bytes = position - HEADER
            checkResult(decoder.seek(handle, bytes / stride))
            if (bytes % stride != 0L) {
                if (!fill()) broken()
                output.position((bytes % stride).toInt())
            }
        }
        // Decoder duration may be estimated. Never truncate the final packet to this estimate.
        return C.LENGTH_UNSET.toLong()
    }

    private fun readAt(offset: Long, dst: ByteBuffer): Int {
        if (offset < prefixSize) {
            val n = minOf(prefixSize - offset.toInt(), dst.remaining())
            dst.put(prefix, offset.toInt(), n)
            return n
        }
        if (offset != cursor + prefixSize) {
            source.close()
            val builder = spec.buildUpon().setPosition(offset)
            opened.tag?.let { builder.setHttpRequestHeaders(spec.httpRequestHeaders + ("If-Range" to it)) }
            source.open(builder.build())
            // CacheDataSource hides headers on disk spans of the same guarded URI.
            // A phone download has its own file URI, even without a validator.
            val next = origin()
            if (next.uri != opened.uri || next.tag != null && opened.tag != null && next.tag != opened.tag)
                throw IOException("歌曲来源已切换，请重新读取")
            cursor = offset - prefixSize
        }
        val n = source.read(input, 0, minOf(input.size, dst.remaining()))
        if (n <= 0) return 0
        dst.put(input, 0, n)
        cursor += n
        return n
    }

    private fun checkResult(result: Int) {
        if (result == -2) throw IOException("音频读取中断")
        if (result < 0) broken()
    }

    private fun fill(): Boolean {
        output.clear()
        val n = decoder.decode(handle, output)
        checkResult(n)
        output.limit(n * stride)
        return n > 0
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        val start = if (layout != null) header else prefix
        val left = (if (layout != null) HEADER else prefixSize) - position
        if (left > 0) {
            val n = minOf(length, left.toInt())
            start.copyInto(buffer, offset, position.toInt(), position.toInt() + n)
            position += n
            return n
        }
        if (layout == null) return source.read(buffer, offset, length)
        if (!output.hasRemaining() && !fill()) return C.RESULT_END_OF_INPUT
        val n = minOf(length, output.remaining())
        output.get(buffer, offset, n)
        position += n
        return n
    }

    override fun close() {
        if (handle != 0L) decoder.close(handle)
        handle = 0
        prefixSize = 0
        source.close()
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
internal class PcmExtractor : Extractor {
    private lateinit var sink: ExtractorOutput
    private lateinit var track: TrackOutput
    private var rate = 0L
    private var stride = 0
    private var frame = 0L
    private val bytes = ByteArray(8192)
    private val samples = ParsableByteArray(bytes)

    override fun sniff(input: ExtractorInput): Boolean {
        return input.peekFully(bytes, 0, 8, true) && ByteBuffer.wrap(bytes).long == MAGIC
    }

    override fun init(output: ExtractorOutput) { sink = output }
    override fun release() {}
    override fun seek(position: Long, timeUs: Long) {
        frame = if (position > HEADER && stride != 0) (position - HEADER) / stride else 0
    }

    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int {
        if (input.position == 0L) {
            input.readFully(bytes, 0, HEADER)
            if (rate != 0L) return Extractor.RESULT_CONTINUE
            val head = ByteBuffer.wrap(bytes)
            if (head.long != MAGIC) broken()
            rate = head.int.toLong()
            val channels = head.int
            val frames = head.long
            if (rate !in 8000..192000 || channels !in 1..2 || frames < 0) broken()
            stride = channels * 2
            track = sink.track(0, C.TRACK_TYPE_AUDIO)
            track.format(Format.Builder().setSampleMimeType(MimeTypes.AUDIO_RAW)
                .setPcmEncoding(C.ENCODING_PCM_16BIT).setSampleRate(rate.toInt()).setChannelCount(channels)
                .setMaxInputSize(bytes.size).build())
            sink.seekMap(object : SeekMap {
                override fun isSeekable() = frames > 0
                override fun getDurationUs() = if (frames > 0) frames * C.MICROS_PER_SECOND / rate else C.TIME_UNSET
                override fun getSeekPoints(timeUs: Long): SeekMap.SeekPoints {
                    val target = (timeUs * rate / C.MICROS_PER_SECOND).coerceIn(0, (frames - 1).coerceAtLeast(0))
                    return SeekMap.SeekPoints(SeekPoint(target * C.MICROS_PER_SECOND / rate, HEADER + target * stride))
                }
            })
            sink.endTracks()
            return Extractor.RESULT_CONTINUE
        }
        val count = input.read(bytes, 0, bytes.size)
        if (count == C.RESULT_END_OF_INPUT) return Extractor.RESULT_END_OF_INPUT
        if (count % stride != 0) broken()
        samples.reset(bytes, count)
        track.sampleData(samples, count)
        track.sampleMetadata(frame * C.MICROS_PER_SECOND / rate, C.BUFFER_FLAG_KEY_FRAME, count, 0, null)
        frame += count / stride
        return Extractor.RESULT_CONTINUE
    }
}
