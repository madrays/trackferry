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
import okhttp3.ResponseBody.Companion.toResponseBody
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
    private val wmaKey = key.copy(format = "WMA", audio = LibraryAudio.WmaMp3)
    private val wmaSong = OfflineWma(wmaKey, 72, 48000)
    private val index = InMemoryCacheIndexStore()
    private var time = 1_000L
    private val calls = AtomicInteger()
    private var response: (Int) -> ResponseBody = { audio() }
    private val http = OkHttpClient.Builder().addInterceptor { chain ->
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
            .body(response(calls.incrementAndGet())).build()
    }.build()
    private val cache by lazy {
        AudioCacheManager(folder.root, index, http, clockMs = { time })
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

    @Test fun originalChecksTheActualFileAndRemovingItKeepsAnotherQuality() = runBlocking {
        val previous = cache.putLocalFile("7", "old".toByteArray(), "192", isPinned = true)
        val url = request.url.newBuilder().setQueryParameter("quality", "original").build().toString()
        response = { audio(data = "ID3", type = "audio/flac") }
        assertTrue(cache.downloadTrack("7", url, originalFormat = "flac").isFailure)
        assertEquals(listOf("192"), cache.pinnedQualities("7"))
        response = { audio(data = "fLaC0123456789", type = "audio/flac") }
        val saved = cache.downloadTrack("7", url, originalFormat = "flac").getOrThrow()
        assertEquals(1, cache.cacheStats.value.pinnedTrackCount)
        assertEquals(true, cache.pinnedVersions("7", "flac")["original"])
        assertEquals(false, cache.pinnedVersions("7", "wma")["original"])
        assertTrue(cache.downloadTrack("7", url, originalFormat = "wma").isFailure)
        cache.removePinned("7", "original")
        assertFalse(saved.exists())
        assertTrue(previous.isFile)
        assertEquals(setOf("7"), cache.getPinnedTrackIds())
    }

    @Test fun originalMp3DownloadKeepsLargeId3TagsWithAndWithoutFooter() = runBlocking {
        val url = request.url.newBuilder().setQueryParameter("quality", "original").build().toString()
        for (hasFooter in listOf(false, true)) {
            // ID3v2.4 的长度 00 01 00 00 表示 16 KiB，不含头尾各 10 字节。
            val fields = byteArrayOf(4, 0, if (hasFooter) 0x10 else 0, 0, 1, 0, 0)
            val footer = if (hasFooter) "3DI".toByteArray() + fields else byteArrayOf()
            val data = "ID3".toByteArray() + fields + ByteArray(16 * 1024) + footer + mp3Frame()
            response = { data.toResponseBody("audio/mpeg".toMediaType()) }

            val saved = cache.downloadTrack("7", url, originalFormat = "mp3").getOrThrow()
            assertTrue(saved.readBytes().contentEquals(data))
            assertEquals(true, cache.pinnedVersions("7", "mp3")["original"])
            cache.removePinned("7", "original")
        }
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

    @Test fun oldPreloadSurvivesClearUntilTheFadeEnds() = runBlocking {
        cache.preload(key, request, 16) { true }
        val old = checkNotNull(cache.preloads.startPlayback(key))
        val next = key.copy(trackId = "8")
        cache.preload(next, request, 16) { true }
        cache.preloads.retainTail()
        val current = checkNotNull(cache.preloads.startPlayback(next))
        cache.preloads.clear()
        assertTrue(old.isFile && current.isFile)
        assertEquals(12L, cache.preloads.usage.value.playingBytes)
        cache.preloads.releaseTail()
        assertFalse(old.exists())
        assertTrue(current.isFile)
        assertEquals(6L, cache.preloads.usage.value.playingBytes)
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
        val wma = wmaKey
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

    private fun mp3Frame() = byteArrayOf(0xff.toByte(), 0xfb.toByte(), 0x94.toByte(), 0) + ByteArray(380)

    @Test fun onlyCompletePinnedNumericMp3DownloadsCanBackOfflineWmaPlayback() = runBlocking {
        val quality = wmaKey.audio.cacheQuality
        suspend fun select() = cache.playbackEntry("7", quality, offline = true) { wmaSong }
        // MPEG-1 Layer III，128 kbps、48 kHz，每帧 384 字节。
        val frame = mp3Frame()
        val tag = byteArrayOf(73, 68, 51, 4, 0, 0, 0, 0, 0, 1, 0)
        val mp3 = tag + frame + frame + frame
        val original = cache.putLocalFile("7", mp3, "original", isPinned = true)
        cache.putLocalFile("8", mp3, "128", isPinned = true)
        cache.putLocalFile("7", mp3, "128")
        assertNull(select())

        val asf = byteArrayOf(0x30, 0x26, 0xb2.toByte(), 0x75, 0x8e.toByte(), 0x66)
        for (data in listOf(asf + mp3, tag, tag + asf, frame, mp3.copyOf(mp3.size - 1),
            byteArrayOf(0xff.toByte(), 0xf1.toByte(), 0x50, 0) + ByteArray(764))) {
            val bad = cache.putLocalFile("7", data, "128", isPinned = true)
            assertNull(select())
            assertTrue(bad.readBytes().contentEquals(data))
        }
        val file = cache.putLocalFile("7", mp3, "128", isPinned = true)
        val entry = checkNotNull(index.get("7", "128"))
        index.upsert(entry.copy(status = AudioCacheManager.STATUS_DOWNLOADING))
        assertNull(select())
        index.upsert(entry.copy(sizeBytes = entry.sizeBytes + 1))
        assertNull(select())
        assertTrue(file.isFile)
        val part = cache.partFileFor("7", "128").apply { writeBytes(mp3) }
        index.upsert(entry.copy(filePath = part.absolutePath))
        assertNull(select())
        index.upsert(entry)
        cache.putLocalFile("7", asf, "320", isPinned = true)
        assertEquals(file.path, select()?.filePath)
        assertNull(cache.playbackEntry("7", quality, offline = true) { wmaSong.copy(durationMs = 180_000) })
        assertNull(cache.getCompleteFile("7", quality))
        val current = cache.putLocalFile("7", "current".toByteArray(), quality, isPinned = true)
        assertEquals(current.path, select()?.filePath)
        assertTrue(listOf(file, original, part).all { it.readBytes().contentEquals(mp3) })
    }

    @Test fun legacyWmaDownloadRequiresAnUnchangedOfflineSelection() = runBlocking {
        val quality = wmaKey.audio.cacheQuality
        val pinned = cache.putLocalFile("7", mp3Frame() + mp3Frame(), "128", isPinned = true)
        assertNull(cache.playbackEntry("7", quality, offline = false) { wmaSong })
        assertNull(cache.playbackEntry("7", quality, offline = true))
        for (changed in listOf(null, wmaKey.copy(owner = "demo:2"), wmaKey.copy(owner = "other:1"),
            wmaKey.copy(generation = 2), wmaKey.copy(libraryVersion = 2), wmaKey.copy(addedMs = 2))) {
            var current: OfflineWma? = wmaSong
            assertNull(cache.playbackEntry("7", quality, offline = true) {
                current.also { current = changed?.let { wmaSong.copy(key = it) } }
            })
        }
        assertEquals(pinned.path, cache.playbackEntry("7", quality, offline = true) { wmaSong }?.filePath)
        assertTrue(pinned.isFile)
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

    @Test fun automaticPauseKeepsTheResumePointAndTheOtherQuality() = runBlocking {
        val pinned = cache.putLocalFile("7", "kept".toByteArray(), "192", isPinned = true)
        val partial = folder.newFile("7_320.part").apply { writeText("resume") }
        val started = CountDownLatch(1)
        val finish = CountDownLatch(1)
        response = {
            started.countDown()
            check(finish.await(5, TimeUnit.SECONDS))
            throw java.net.ConnectException()
        }
        val worker = launch(Dispatchers.IO) {
            cache.downloadTrack("7", request.url.toString(), "320", paused = { true })
        }
        try {
            assertTrue(started.await(5, TimeUnit.SECONDS))
            worker.cancel()
        } finally {
            finish.countDown()
            worker.join()
        }
        assertEquals("resume", partial.readText())
        assertEquals(partial.path, index.get("7", "320")?.filePath)
        assertEquals("kept", pinned.readText())
        assertEquals(listOf("192"), cache.pinnedQualities("7"))
    }

    @Test fun startupOnlySweepsThePreloadDirectory() {
        val orphan = File(folder.newFolder("next"), "interrupted.part").apply { writeText("x") }
        val download = folder.newFile("7_320.part").apply { writeText("resume") }
        assertEquals(0L, cache.preloads.usage.value.usedBytes)
        assertFalse(orphan.exists())
        assertEquals("resume", download.readText())
    }
}
