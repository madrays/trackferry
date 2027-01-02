package com.trackferry.nativeapp.data

import com.trackferry.nativeapp.model.Track
import java.io.File
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.Response

internal enum class PreloadNetwork { Off, Unmetered, All }

internal data class PreloadSettings(
    val network: PreloadNetwork = PreloadNetwork.Unmetered,
    val weakNetwork: Boolean = false,
    val limitMb: Int = 64,
) {
    init { require(limitMb in limits) }
    val limitBytes get() = limitMb * 1024L * 1024L
    companion object { val limits = listOf(32, 64, 128) }
}

/** 只在进程内索引。服务端和用户沿用播放存档分区，同一账号重新登录也换代。 */
internal data class PreloadKey(
    val owner: String,
    val generation: Long,
    val libraryVersion: Long,
    val trackId: String,
    val source: String,
    val origin: String,
    val addedMs: Long,
    val format: String,
    val audio: LibraryAudio,
    val codecPreference: String,
)

internal data class OfflineWma(val key: PreloadKey, val durationMs: Long, val sampleRateHz: Int)

/** 旧下载按编号和音质索引。还要在当前账号的离线曲库里找到同一版本的下载。 */
internal fun NetworkRepository.offlineWma(track: Track, owner: String): OfflineWma? {
    // 调用方已选定本机下载。即使联网，「我的下载」也要按同样的账号、版本和时长核对。
    if (track.id !in library.value.downloadedTrackIds) return null
    val audio = LibraryAudio.WmaMp3
    val key = preloadKey(track, audio.quality, owner, audio.codec) ?: return null
    val saved = getTrack(track.id) ?: return null
    if (!saved.isOfflineCached || !saved.isLibraryWma || saved.durationMs != track.durationMs ||
        key != preloadKey(saved, audio.quality, owner, audio.codec)) return null
    return OfflineWma(key, saved.durationMs, saved.sampleRateHz)
}

internal data class PreloadUsage(val waitingBytes: Long = 0, val playingBytes: Long = 0, val loading: Boolean = false) {
    val usedBytes get() = waitingBytes + playingBytes
}

/**
 * 同时只保留正在用的文件和一份待播音频。文件名随机，不占下载索引，也不使用下载的断点。
 * 只有收到完整响应后才交给播放器。清理和换账号可撤销写入，迟到的响应没有发布权。
 */
internal class AudioPreloadCache(
    private val dir: File,
    private val clock: () -> Long,
) {
    private class Entry(val key: PreloadKey, val file: File, val size: Long, val time: Long) {
        val intact get() = file.isFile && file.length() == size
        var reusable = true
    }
    private var waiting: Entry? = null
    private var playing: Entry? = null
    private var fading: Entry? = null
    private val retainedBytes get() = (playing?.size ?: 0L) + (fading?.size ?: 0L)
    private var writer: Job? = null
    private var written = 0L
    private val _usage = MutableStateFlow(PreloadUsage())
    val usage = _usage.asStateFlow()

    init {
        // 进程被杀时可能来不及收尾。目录仅属于本功能，不扫描或删除下载目录。
        dir.listFiles()?.forEach { it.delete() }
    }

    private fun updateUsage() {
        _usage.value = PreloadUsage(waiting?.size ?: written, retainedBytes, writer != null)
    }

    @Synchronized
    fun trim(limit: Long) {
        val entry = waiting ?: return
        if (entry.size + retainedBytes > limit || !entry.intact ||
            clock() - entry.time !in 0L..MAX_AGE_MS) {
            entry.file.delete()
            waiting = null
            updateUsage()
        }
    }

    @Synchronized
    fun begin(key: PreloadKey, limit: Long, job: Job): Boolean {
        job.ensureActive()
        if (writer != null) return false
        trim(limit)
        if (waiting?.key == key || retainedBytes >= limit) return false
        waiting?.file?.delete()
        waiting = null
        writer = job
        updateUsage()
        return true
    }

    @Synchronized
    fun end(job: Job) {
        if (writer !== job) return
        writer = null
        written = 0L
        updateUsage()
    }

    fun receive(key: PreloadKey, response: Response, job: Job, limit: Long, current: (lossless: Boolean) -> Boolean) {
        job.ensureActive()
        val body = response.body ?: return
        val length = body.contentLength()
        val type = body.contentType() ?: return
        // 请求转码也可能回退原文件，读正文前用实际响应再核对一次网络限制。
        val lossless = type.subtype in LOSSLESS_TYPES || type.parameter("codecs").orEmpty().lowercase() in LOSSLESS_TYPES
        // 分段、清单、压缩、长度未知和错误页都留给正常播放处理，不尝试拼接。
        if (response.code != 200 || response.dtsFallback() || response.header("Content-Range") != null ||
            !response.header("Content-Encoding", "identity").equals("identity", ignoreCase = true) ||
            type.type != "audio" || type.subtype !in AUDIO_TYPES || !type.acceptsPlaybackCopy(key.audio.wmaMp3, key.audio.wmaOriginal) ||
            length <= 0L || length > limit - usage.value.playingBytes || !current(lossless)) return
        dir.mkdirs()
        val file = File.createTempFile("next-", ".part", dir)
        try {
            var total = 0L
            body.byteStream().use { input ->
                file.outputStream().use { output ->
                    val buffer = ByteArray(32 * 1024)
                    while (total < length) {
                        job.ensureActive()
                        val count = input.read(buffer, 0, minOf(length - total, buffer.size.toLong()).toInt())
                        if (count <= 0) return
                        job.ensureActive()
                        output.write(buffer, 0, count)
                        total += count
                        if (total == length || total - written >= 256 * 1024) synchronized(this) {
                            job.ensureActive()
                            written = total
                            updateUsage()
                        }
                    }
                    if (input.read() != -1) return
                }
            }
            if (file.length() != length || !current(lossless)) return
            synchronized(this) {
                job.ensureActive()
                if (writer !== job) return
                val complete = File(dir, file.nameWithoutExtension + ".audio")
                if (!file.renameTo(complete)) return
                written = 0L
                waiting = Entry(key, complete, length, clock())
                updateUsage()
            }
        } finally {
            file.delete()
        }
    }

    /** 只借给同一播放器的下一项。收到真正的自动切换事件前仍属待播，不释放在播文件。 */
    @Synchronized
    fun prepared(key: PreloadKey): File? {
        trim(Long.MAX_VALUE)
        return (playing?.takeIf { it.key == key && it.reusable && it.intact }
            ?: waiting?.takeIf { it.key == key })?.file
    }

    /** 两首重叠时旧文件仍在使用，但不能再被选作下一首。 */
    @Synchronized fun retainTail() {
        fading = playing
        playing = null
    }

    @Synchronized fun releaseTail() {
        fading?.file?.delete()
        fading = null
        updateUsage()
    }

    /** 重选当前曲也会重建播放项。先核对在播文件，再释放没有移交给新播放项的文件。 */
    @Synchronized
    fun startPlayback(key: PreloadKey?): File? {
        writer?.cancel()
        trim(Long.MAX_VALUE)
        val hit = playing?.takeIf { it.key == key && it.reusable && it.intact }
            ?: waiting?.takeIf { it.key == key }
        if (playing !== hit) playing?.file?.delete()
        if (waiting !== hit) waiting?.file?.delete()
        waiting = null
        playing = hit
        updateUsage()
        return hit?.file
    }

    @Synchronized
    fun cancelWriter() {
        writer?.cancel()
    }

    @Synchronized
    fun clear(): Long {
        writer?.cancel()
        playing?.reusable = false // 当前播放项仍可拖动和恢复，下一次选歌时释放。
        val removed = waiting?.size ?: 0L
        waiting?.file?.delete()
        waiting = null
        updateUsage()
        return removed
    }

    private companion object {
        const val MAX_AGE_MS = 30 * 60_000L
        val NEW_LOSSLESS = setOf("x-ape", "x-wavpack", "aiff", "x-aiff", "x-dsf", "x-dff", "x-tta", "x-tak")
        val AUDIO_TYPES = NEW_LOSSLESS + setOf("x-ms-wma", "vnd.dts", "x-musepack", "mpeg", "mp3", "mp4", "aac", "flac", "x-flac", "wav", "x-wav", "ogg", "opus", "x-m4a")
        val LOSSLESS_TYPES = NEW_LOSSLESS + setOf("flac", "x-flac", "wav", "x-wav", "alac", "pcm")
    }
}
