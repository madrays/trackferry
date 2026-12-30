package com.trackferry.nativeapp.data

import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.ForwardingSource
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AudioPreloadCacheTest {
    @get:Rule val folder = TemporaryFolder()
    private val request = Request.Builder().url("http://127.0.0.1:1/api/client/v1/download/7?quality=320").build()
    private val key = PreloadKey("demo:1", 1, 1, "7", "library", "folder", 1, "flac", LibraryAudio("320"), "mp3")
    private var time = 1_000L
    private val calls = AtomicInteger()
    private var response: (Int) -> ResponseBody = { audio() }
    private val http = OkHttpClient.Builder().addInterceptor { chain ->
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
            .body(response(calls.incrementAndGet())).build()
    }.build()
    private val cache by lazy {
        AudioCacheManager(folder.root, InMemoryCacheIndexStore(), http, clockMs = { time })
    }

    private fun audio(
        data: String = "abcdef", size: Long = data.length.toLong(), type: String = "audio/mpeg",
        beforeRead: () -> Unit = {},
    ) = object : ResponseBody() {
        private val bytes = object : ForwardingSource(Buffer().writeUtf8(data)) {
            override fun read(sink: Buffer, byteCount: Long): Long {
                beforeRead()
                return super.read(sink, byteCount)
            }
        }.buffer()
        override fun contentType() = type.toMediaType()
        override fun contentLength() = size
        override fun source(): BufferedSource = bytes
    }

    @Test fun fullFilesAreReusedAndPlayingBytesCountTowardsTheLimit() = runBlocking {
        val pinned = cache.putLocalFile("8", "pinned".toByteArray(), "192", isPinned = true)
        cache.preload(key, request, 10) { true }
        cache.preload(key, request, 10) { true }
        assertEquals(1, calls.get())
        assertEquals(6L, cache.preloads.usage.value.usedBytes)
        assertNull(cache.getCompleteFile("7", "320"))
        val playing = checkNotNull(cache.preloads.startPlayback(key))
        val other = key.copy(trackId = "8")
        cache.preload(other, request, 10) { true }
        assertEquals(PreloadUsage(playingBytes = 6), cache.preloads.usage.value)
        cache.preload(other, request, 12) { true }
        assertEquals(12L, cache.preloads.usage.value.usedBytes)
        cache.preloads.trim(5)
        assertEquals(6L, cache.preloads.usage.value.usedBytes)
        cache.preload(other, request, 12) { true }
        cache.clearTemporaryCache()
        assertEquals("abcdef", playing.readText())
        assertEquals("pinned", pinned.readText())
        assertNull(cache.preloads.startPlayback(other))
        assertFalse(playing.exists())
        assertEquals(setOf("8"), cache.getPinnedTrackIds())
    }

    @Test fun shortLongUnknownAndUnsupportedBodiesAreNeverPublished() = runBlocking {
        var reads = 0
        for (body in listOf(audio(size = -1) { reads++ }, audio(size = Long.MAX_VALUE) { reads++ },
            audio(type = "text/html") { reads++ }, audio(size = 0) { reads++ }, audio(size = 7), audio(size = 5))) {
            response = { body }
            cache.preload(key, request, 8) { true }
            assertNull(cache.preloads.startPlayback(key))
        }
        assertEquals(0, reads)
        response = { audio { throw IOException("offline") } }
        assertTrue(runCatching { cache.preload(key, request, 8) { true } }.isFailure)
        assertEquals(PreloadUsage(), cache.preloads.usage.value)
        assertFalse(folder.root.walk().any { it.isFile })
    }

    @Test fun rejectedLosslessFallbacksAreClosedBeforeReadingTheBody() = runBlocking {
        var reads = 0
        for (type in listOf("audio/flac", "audio/x-flac", "audio/wav", "audio/x-wav", "audio/mp4; codecs=alac")) {
            response = { audio(type = type) { reads++ } }
            cache.preload(key, request, 8) { lossless -> !lossless }
            assertEquals(PreloadUsage(), cache.preloads.usage.value)
        }
        assertEquals(0, reads)
        assertFalse(folder.root.walk().any { it.isFile })
        for (type in listOf("audio/mpeg", "audio/aac", "audio/mp4")) {
            response = { audio(type = type) }
            cache.preload(key, request, 8) { lossless -> !lossless }
            assertEquals("abcdef", cache.preloads.startPlayback(key)?.readText())
            cache.preloads.startPlayback(null)
        }
    }

    @Test fun wrongOwnerVersionSourceCodecQualityOrExpiredFileIsAMiss() = runBlocking {
        for (other in listOf(key.copy(owner = "demo:2"), key.copy(owner = "other:1"), key.copy(generation = 2),
            key.copy(libraryVersion = 2), key.copy(source = "folder"), key.copy(origin = "other"),
            key.copy(audio = LibraryAudio("320", "aac")), key.copy(codecPreference = "aac"),
            key.copy(audio = LibraryAudio("128")), key.copy(audio = LibraryAudio.WmaMp3))) {
            cache.preload(key, request, 8) { true }
            assertNull(cache.preloads.startPlayback(other))
        }
        cache.preload(key, request, 8) { true }
        time += 3_600_000L
        assertNull(cache.preloads.startPlayback(key))
        cache.preload(key, request, 8) { true }
        folder.root.walk().single { it.isFile }.writeText("cut")
        assertNull(cache.preloads.startPlayback(key))
    }

    @Test fun onlyAnIntactUnclearedPlayingFileCanBeSelectedAgainWithTheSameKey() = runBlocking {
        suspend fun start(): File {
            cache.preload(key, request, 8) { true }
            return checkNotNull(cache.preloads.startPlayback(key))
        }
        val first = start()
        assertEquals(first, cache.preloads.startPlayback(key))
        assertEquals(PreloadUsage(playingBytes = 6), cache.preloads.usage.value)
        first.writeText("cut")
        assertNull(cache.preloads.startPlayback(key))
        assertFalse(first.exists())

        val cleared = start()
        cache.clearTemporaryCache()
        assertEquals("abcdef", cleared.readText())
        assertNull(cache.preloads.startPlayback(key))
        assertFalse(cleared.exists())

        for (other in listOf(key.copy(owner = "demo:2"), key.copy(owner = "other:1"), key.copy(generation = 2),
            key.copy(libraryVersion = 2), key.copy(audio = LibraryAudio("192")), key.copy(audio = LibraryAudio("320", "aac")))) {
            val playing = start()
            assertNull(cache.preloads.startPlayback(other))
            assertFalse(playing.exists())
        }
    }

    @Test fun wmaPlaybackCopiesRejectWrongMimeBeforeReadingAndNeverResumeAnOriginal() = runBlocking {
        val wma = key.copy(format = "WMA", audio = LibraryAudio.WmaMp3)
        val mp3 = request.newBuilder().url(wma.audio.url(request.url.toString())).build()
        val original = request.url.newBuilder().setQueryParameter("quality", "original").build().toString()
        val part = cache.partFileFor("7", "original").apply { writeText("raw") }
        var reads = 0
        for (type in listOf("audio/x-ms-wma", "audio/x-ms-asf", "audio/aac", "audio/flac", "text/html")) {
            response = { audio(type = type) { reads++ } }
            cache.preload(wma, mp3, 8) { true }
            assertNull(cache.preloads.startPlayback(wma))
            assertTrue(cache.downloadTrack("7", mp3.url.toString(), "320").isFailure)
            assertTrue(cache.getPinnedTrackIds().isEmpty())
        }
        assertEquals(0, reads)
        assertEquals("raw", part.readText())
        response = { audio(type = "audio/mpeg") }
        val cached = cache.downloadTrack("7", mp3.url.toString(), "320").getOrThrow()
        assertEquals("abcdef", cached.readText())
        assertEquals(cached, cache.getCompleteFileByUri(mp3.url.toString()))
        assertNull(cache.getCompleteFileByUri(original))
        assertNull(cache.getCompleteFileByUri(request.url.toString()))
        assertNull(cache.getCompleteFileByUri(request.url.toString() + "&wma=original"))
        assertNull(cache.playbackEntry("7", "original", offline = true))
        assertEquals("raw", part.readText())
        val before = calls.get()
        cache.preload(wma, mp3, 8) { true }
        assertEquals(before, calls.get())
    }

    @Test fun cancelledReaderCannotReplaceExplicitDownloadOrLeaveAPartFile() = runBlocking {
        val reading = CountDownLatch(1)
        val resume = CountDownLatch(1)
        response = { number ->
            if (number == 1) audio {
                reading.countDown()
                check(resume.await(5, TimeUnit.SECONDS))
            } else audio("offline")
        }
        val yielded = AtomicInteger()
        val early = launch(Dispatchers.IO) {
            cache.preload(key, request, 8, onDownloadBusy = { yielded.incrementAndGet() }) { true }
        }
        try {
            assertTrue(reading.await(5, TimeUnit.SECONDS))
            val pinned = cache.downloadTrack("7", request.url.toString(), "320").getOrThrow()
            assertEquals("offline", pinned.readText())
        } finally {
            resume.countDown()
            early.join()
        }
        assertEquals(0, yielded.get())
        assertNull(cache.preloads.startPlayback(key))
        cache.preload(key, request, 8) { true }
        assertEquals(2, calls.get())
        assertEquals("offline", cache.getCompleteFile("7", "320")?.readText())
        assertFalse(folder.root.walk().any { it.extension == "part" })
    }

    @Test fun startupOnlySweepsThePreloadDirectory() {
        val orphan = File(folder.newFolder("next"), "interrupted.part").apply { writeText("x") }
        val download = folder.newFile("7_320.part").apply { writeText("resume") }
        assertEquals(0L, cache.preloads.usage.value.usedBytes)
        assertFalse(orphan.exists())
        assertEquals("resume", download.readText())
    }
}
