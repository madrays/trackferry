package com.trackferry.audio

import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.PositionHolder
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException

/** Only the HTTP peer is simulated. Observe the URI and headers returned by the actual cache. */
@androidx.annotation.OptIn(UnstableApi::class)
internal class ApeRanges(dir: File) {
    val audio = dir.resolve("long.ape").readBytes()
    private val wave = dir.resolve("long.wav").readBytes()
    private val start = wave.size - 45 * 44100 * 4
    val requests = mutableListOf<Int>()
    val opens = mutableListOf<Pair<Uri?, String?>>()
    var offline = false
    var modified = "Sat, 01 Jan 2022 00:00:00 GMT"
    val http = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        val range = request.header("Range")?.substringAfter('=') ?: "0-"
        val from = range.substringBefore('-').toInt()
        val end = range.substringAfter('-').toIntOrNull()?.coerceAtMost(audio.lastIndex) ?: audio.lastIndex
        requests += from
        if (offline) throw IOException("offline")
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("OK").code(206)
            .header("Content-Type", "audio/x-ape").header("Content-Length", (end - from + 1).toString())
            .header("ETag", "\"v1\"").header("Last-Modified", modified)
            .header("Content-Range", "bytes $from-$end/${audio.size}")
            .body(audio.copyOfRange(from, end + 1).toResponseBody("audio/x-ape".toMediaType())).build()
    }.build()

    fun decoded(source: DataSource, onOpen: () -> Unit = {}) = LocalFormats.wrap(object : DataSource by source {
        override fun getResponseHeaders() = source.responseHeaders
        override fun open(spec: DataSpec): Long = source.open(spec).also {
            opens += source.uri to source.responseHeaders.entries.firstOrNull { it.key.equals("ETag", true) }?.value?.firstOrNull()
            onOpen()
        }
    })

    private val pcm = ByteArrayOutputStream()
    private val sink = OriginalAudioTest.Audio(pcm)
    private val extractor = PcmExtractor().apply { init(sink) }
    fun play(source: DataSource, spec: DataSpec, seconds: Int) {
        pcm.reset()
        val point = if (seconds == 0) null else sink.map.getSeekPoints(seconds * 1_000_000L).first
        val at = point?.position ?: 0L
        try {
            val input = DefaultExtractorInput(source, at, source.open(spec.subrange(at)))
            extractor.seek(at, seconds * 1_000_000L)
            if (point == null) extractor.read(input, PositionHolder())
            extractor.read(input, PositionHolder())
            assertEquals(seconds * 1_000_000L, sink.position)
            val offset = start + seconds * 44100 * 4
            assertTrue(pcm.size() > 0)
            assertArrayEquals(wave.copyOfRange(offset, offset + pcm.size()), pcm.toByteArray())
        } finally { source.close() }
    }
}
