package com.trackferry.nativeapp.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.MpegAudioUtil
import com.trackferry.nativeapp.model.QualityTier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.DataInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.URLDecoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

data class AudioCacheEntry(
    val trackId: String,
    val filePath: String,
    val sizeBytes: Long,
    val etag: String = "",
    val quality: String = "original",
    val isPinned: Boolean = false,
    val lastAccessedMs: Long = System.currentTimeMillis(),
    val status: String = AudioCacheManager.STATUS_COMPLETE,
)

data class CacheStats(
    val usedBytes: Long = 0L,
    val limitBytes: Long = AudioCacheManager.DEFAULT_LIMIT_BYTES,
    val cachedTrackCount: Int = 0,
    val pinnedTrackCount: Int = 0,
) {
    val usedMb: Int get() = (usedBytes / (1024L * 1024L)).toInt()
    val limitMb: Int get() = (limitBytes / (1024L * 1024L)).toInt().coerceAtLeast(1)
}

/**
 * 音频缓存索引持久化抽象：
 * - Android 运行时使用 `SqliteCacheIndexStore`（`trackferry_cache.db`）；
 * - 纯 JVM 单元测试使用 `InMemoryCacheIndexStore`。
 */
interface CacheIndexStore {
    fun get(trackId: String): AudioCacheEntry?
    fun get(trackId: String, quality: String): AudioCacheEntry? = get(trackId)?.takeIf { it.quality == quality }
    fun getAll(): List<AudioCacheEntry>
    fun upsert(entry: AudioCacheEntry)
    fun touch(trackId: String, timestampMs: Long)
    fun touch(trackId: String, quality: String, timestampMs: Long) = touch(trackId, timestampMs)
    fun delete(trackId: String)
    fun delete(trackId: String, quality: String) = delete(trackId)
}

class InMemoryCacheIndexStore : CacheIndexStore {
    private val map = ConcurrentHashMap<String, AudioCacheEntry>()

    private fun key(trackId: String, quality: String): String = "$trackId@@${quality.ifBlank { "original" }}"

    override fun get(trackId: String): AudioCacheEntry? =
        map[key(trackId, "original")] ?: map.values.firstOrNull { it.trackId == trackId }

    override fun get(trackId: String, quality: String): AudioCacheEntry? = map[key(trackId, quality)]

    override fun getAll(): List<AudioCacheEntry> = map.values.toList()

    override fun upsert(entry: AudioCacheEntry) {
        map[key(entry.trackId, entry.quality)] = entry
    }

    override fun touch(trackId: String, timestampMs: Long) {
        map.keys.filter { it.startsWith("$trackId@@") }.forEach { k ->
            map.computeIfPresent(k) { _, old -> old.copy(lastAccessedMs = timestampMs) }
        }
    }

    override fun touch(trackId: String, quality: String, timestampMs: Long) {
        map.computeIfPresent(key(trackId, quality)) { _, old -> old.copy(lastAccessedMs = timestampMs) }
    }

    override fun delete(trackId: String) {
        map.keys.filter { it.startsWith("$trackId@@") }.forEach { map.remove(it) }
    }

    override fun delete(trackId: String, quality: String) {
        map.remove(key(trackId, quality))
    }
}

class SqliteCacheIndexStore(context: Context, partition: String = "") :
    SQLiteOpenHelper(context.applicationContext, if (partition.isBlank()) DB_NAME else "audio_$partition.db", null, DB_VERSION),
    CacheIndexStore {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_NAME (
                track_id TEXT NOT NULL,
                file_path TEXT NOT NULL,
                size_bytes INTEGER NOT NULL DEFAULT 0,
                etag TEXT NOT NULL DEFAULT '',
                quality TEXT NOT NULL DEFAULT 'original',
                is_pinned INTEGER NOT NULL DEFAULT 0,
                last_accessed_ms INTEGER NOT NULL DEFAULT 0,
                status TEXT NOT NULL DEFAULT 'complete',
                PRIMARY KEY (track_id, quality)
            )
            """.trimIndent()
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS idx_audio_cache_lru ON $TABLE_NAME (is_pinned, last_accessed_ms)"
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE $TABLE_NAME RENAME TO ${TABLE_NAME}_v1")
            onCreate(db)
            db.execSQL(
                """
                INSERT OR REPLACE INTO $TABLE_NAME (track_id, file_path, size_bytes, etag, quality, is_pinned, last_accessed_ms, status)
                SELECT track_id, file_path, size_bytes, etag, quality, is_pinned, last_accessed_ms, status FROM ${TABLE_NAME}_v1
                """.trimIndent()
            )
            db.execSQL("DROP TABLE IF EXISTS ${TABLE_NAME}_v1")
        }
    }

    @Synchronized
    override fun get(trackId: String): AudioCacheEntry? {
        return get(trackId, "original") ?: runCatching {
            readableDatabase.query(
                TABLE_NAME,
                COLUMNS,
                "track_id = ?",
                arrayOf(trackId),
                null,
                null,
                "last_accessed_ms DESC",
                "1",
            ).use { cursor ->
                if (!cursor.moveToFirst()) return null
                cursorToEntry(cursor)
            }
        }.getOrNull()
    }

    @Synchronized
    override fun get(trackId: String, quality: String): AudioCacheEntry? {
        val q = quality.ifBlank { "original" }
        return runCatching {
            readableDatabase.query(
                TABLE_NAME,
                COLUMNS,
                "track_id = ? AND quality = ?",
                arrayOf(trackId, q),
                null,
                null,
                null,
                "1",
            ).use { cursor ->
                if (!cursor.moveToFirst()) return null
                cursorToEntry(cursor)
            }
        }.getOrNull()
    }

    @Synchronized
    override fun getAll(): List<AudioCacheEntry> {
        return runCatching {
            val result = mutableListOf<AudioCacheEntry>()
            readableDatabase.query(
                TABLE_NAME,
                COLUMNS,
                null,
                null,
                null,
                null,
                "last_accessed_ms ASC",
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    result.add(cursorToEntry(cursor))
                }
            }
            result
        }.getOrDefault(emptyList())
    }

    @Synchronized
    override fun upsert(entry: AudioCacheEntry) {
        runCatching {
            val cv = ContentValues().apply {
                put("track_id", entry.trackId)
                put("file_path", entry.filePath)
                put("size_bytes", entry.sizeBytes)
                put("etag", entry.etag)
                put("quality", entry.quality.ifBlank { "original" })
                put("is_pinned", if (entry.isPinned) 1 else 0)
                put("last_accessed_ms", entry.lastAccessedMs)
                put("status", entry.status)
            }
            writableDatabase.insertWithOnConflict(TABLE_NAME, null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        }
    }

    @Synchronized
    override fun touch(trackId: String, timestampMs: Long) {
        runCatching {
            val cv = ContentValues().apply {
                put("last_accessed_ms", timestampMs)
            }
            writableDatabase.update(TABLE_NAME, cv, "track_id = ?", arrayOf(trackId))
        }
    }

    @Synchronized
    override fun touch(trackId: String, quality: String, timestampMs: Long) {
        runCatching {
            val cv = ContentValues().apply {
                put("last_accessed_ms", timestampMs)
            }
            writableDatabase.update(TABLE_NAME, cv, "track_id = ? AND quality = ?", arrayOf(trackId, quality.ifBlank { "original" }))
        }
    }

    @Synchronized
    override fun delete(trackId: String) {
        runCatching {
            writableDatabase.delete(TABLE_NAME, "track_id = ?", arrayOf(trackId))
        }
    }

    @Synchronized
    override fun delete(trackId: String, quality: String) {
        runCatching {
            writableDatabase.delete(TABLE_NAME, "track_id = ? AND quality = ?", arrayOf(trackId, quality.ifBlank { "original" }))
        }
    }

    private fun cursorToEntry(c: android.database.Cursor): AudioCacheEntry {
        return AudioCacheEntry(
            trackId = c.getString(0),
            filePath = c.getString(1),
            sizeBytes = c.getLong(2),
            etag = c.getString(3) ?: "",
            quality = c.getString(4) ?: "original",
            isPinned = c.getInt(5) != 0,
            lastAccessedMs = c.getLong(6),
            status = c.getString(7) ?: AudioCacheManager.STATUS_COMPLETE,
        )
    }

    companion object {
        private const val DB_NAME = "trackferry_cache.db"
        private const val DB_VERSION = 2
        private const val TABLE_NAME = "audio_cache_entries"
        private val COLUMNS = arrayOf(
            "track_id",
            "file_path",
            "size_bytes",
            "etag",
            "quality",
            "is_pinned",
            "last_accessed_ms",
            "status",
        )
    }
}

/**
 * 全端唯一的真实磁盘音频缓存与下载池：
 * - SQLite 持久化索引（`trackferry_cache.db`），同时提供纯 JVM 可测接口；
 * - HTTP `Range` 断点续传下载到 `.part` 临时文件，校验完成后原子落盘；
 * - LRU 容量上限自动淘汰（默认 2GB），绝对保护 `isPinned = true` 的显式离线下载曲目；
 * - 仅 Wi-Fi 下载无损守卫（检测 `NET_CAPABILITY_NOT_METERED`）。
 */
class AudioCacheManager(
    @Volatile private var cacheDir: File,
    @Volatile private var indexStore: CacheIndexStore,
    private val okHttpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build(),
    initialLimitBytes: Long = DEFAULT_LIMIT_BYTES,
    private val isUnmeteredNetwork: () -> Boolean = { true },
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private val lock = Any()
    private val downloads = mutableMapOf<String, Job>()
    private val playing = mutableMapOf<Any, String>()
    private val removed = mutableMapOf<String, AudioCacheEntry>()
    internal val preloads = AudioPreloadCache(File(cacheDir, "next"), clockMs)
    private val preloadTransfer = Mutex()

    @Volatile
    private var limitBytes: Long = initialLimitBytes.coerceAtLeast(1024L)

    private val _cacheStats = MutableStateFlow(CacheStats(limitBytes = limitBytes))
    val cacheStats: StateFlow<CacheStats> = _cacheStats.asStateFlow()

    private val _downloadProgress = MutableStateFlow<Map<String, Float>>(emptyMap())
    val downloadProgress: StateFlow<Map<String, Float>> = _downloadProgress.asStateFlow()

    init {
        if (!cacheDir.exists()) {
            cacheDir.mkdirs()
        }
        refreshStats()
    }

    private val cacheRoot = cacheDir
    private var owner = ""

    /** 旧版只有一份下载索引。首次确认原服务器的用户后沿用，其他账号分别建索引，不删除原文件。 */
    internal suspend fun bindDownloads(context: Context, server: String, user: Long, valid: () -> Boolean) {
        if (server.isBlank() || user <= 0L) return
        val key = downloadPartition("$server:$user")
        if (key == owner || !valid()) return
        val writers = synchronized(lock) { downloads.values.toList() }
        writers.forEach { it.cancel() }
        writers.forEach { it.join() }
        synchronized(lock) {
            if (!valid()) return
            val prefs = context.getSharedPreferences("download_owner", Context.MODE_PRIVATE)
            val original = prefs.getString("server", null)
            if (original == null) prefs.edit().putString("server", downloadPartition(server)).apply()
            if (!prefs.contains("account") && (original == null || original == downloadPartition(server))) {
                prefs.edit().putString("account", key).apply()
            }
            val partition = if (prefs.getString("account", null) == key) "" else key
            preloads.clear()
            (indexStore as? SqliteCacheIndexStore)?.close()
            indexStore = SqliteCacheIndexStore(context, partition)
            cacheDir = if (partition.isEmpty()) cacheRoot else File(cacheRoot, partition)
            cacheDir.mkdirs()
            owner = key
            refreshStats()
        }
    }

    fun setLimitBytes(newLimitBytes: Long) {
        limitBytes = newLimitBytes.coerceAtLeast(1024L)
        evictIfNeeded()
        refreshStats()
    }

    fun setLimitMb(limitMb: Int) {
        setLimitBytes(limitMb.coerceAtLeast(16).toLong() * 1024L * 1024L)
    }

    /**
     * 查找已落盘且完整的本地音频文件，命中后更新最近访问时间（LRU）。
     * 指定 `quality` 时严格按 `(trackId, quality)` 命中，防止切换音质后仍播旧码率文件。
     */
    fun getCompleteFile(trackId: String, quality: String? = null): File? {
        if (trackId.isBlank()) return null
        val entry = if (quality.isNullOrBlank()) {
            indexStore.get(trackId)?.takeUnless { it.quality == LibraryAudio.WMA_MP3_CACHE }
        } else {
            indexStore.get(trackId, quality)
        } ?: return null
        return complete(entry)?.also(::markPlayed)?.let { File(it.filePath) }
    }

    internal suspend fun playbackEntry(
        trackId: String, quality: String, offline: Boolean, offlineWma: () -> OfflineWma? = { null },
    ): AudioCacheEntry? = findPlaybackEntry(trackId, quality, offline, offlineWma)?.also(::markPlayed)

    /** 正式打开和预选用同一套音质及版本规则。仅选择候选文件不会更新最近播放时间。 */
    internal suspend fun findPlaybackEntry(
        trackId: String, quality: String, offline: Boolean, offlineWma: () -> OfflineWma? = { null },
    ): AudioCacheEntry? {
        complete(indexStore.get(trackId, quality))?.let { return it }
        if (!offline) return null
        // 旧版按数字码率保存转码下载。只能在离线起播时选用，不补写兼容键或改动原件。
        val previousWma = if (quality == "original") offlineWma() else null
        if (previousWma != null) {
            complete(indexStore.get(trackId, LibraryAudio.WMA_MP3_CACHE))?.takeIf { it.isPinned }?.let { return it }
        }
        val legacy = previousWma ?: if (quality == LibraryAudio.WMA_MP3_CACHE) {
            offlineWma()?.takeIf { it.key.trackId == trackId && it.key.audio.wmaMp3 } ?: return null
        } else null
        for (key in downloadQualities) {
            if (key == quality || legacy != null && key.toIntOrNull() == null) continue
            val entry = indexStore.get(trackId, key) ?: continue
            if (!entry.isPinned) continue
            if (legacy != null) {
                val file = entry.intactFile() ?: continue
                if (file != finalFileFor(trackId, key).absoluteFile || !file.isCompleteMp3(legacy)) continue
                // 读文件期间可能换了账号、线路、曲库版本，或用户已移除下载。
                if (offlineWma() != legacy) return null
                if (indexStore.get(trackId, key) != entry) continue
            }
            if (complete(entry) != null) return entry
        }
        return null
    }

    /** 旧索引没有响应格式。核对连续的 Layer III 帧和文件结尾，单独的 ID3 标签不能证明是 MP3。 */
    @androidx.annotation.OptIn(UnstableApi::class)
    private suspend fun File.isCompleteMp3(song: OfflineWma): Boolean = withContext(Dispatchers.IO) {
        try {
            DataInputStream(inputStream().buffered()).use { input ->
                val total = length()
                var left = total
                val frame = MpegAudioUtil.Header()
                var rate = 0
                var count = 0L
                while (left > 0) {
                    ensureActive()
                    val bits = input.readInt()
                    if (left == total && bits ushr 8 == 0x494433) {
                        val version = bits and 0xff
                        if (version !in 2..4) return@use false
                        input.readUnsignedByte()
                        val flags = input.readUnsignedByte()
                        var size = 0
                        repeat(4) {
                            val b = input.readUnsignedByte()
                            if (b >= 128) return@use false
                            size = (size shl 7) or b
                        }
                        if (version == 4 && flags and 0x10 != 0) size += 10
                        if (size + 10 > left || input.skipBytes(size) != size) return@use false
                        left -= size + 10
                        continue
                    }
                    if (!frame.setForHeaderData(bits) || frame.mimeType != MimeTypes.AUDIO_MPEG ||
                        count > 0 && frame.sampleRate != rate ||
                        frame.frameSize > left || input.skipBytes(frame.frameSize - 4) != frame.frameSize - 4) return@use false
                    rate = frame.sampleRate
                    left -= frame.frameSize
                    count++
                }
                if (count < 2) return@use false
                if (song.durationMs <= 0) return@use true
                // 沿用服务端 WMA 转码的时长容差，只有输入输出都是 48 kHz 才允许少一个尾段。
                val gap = song.durationMs - count * frame.samplesPerFrame * 1000 / rate
                gap in -250L..250L || song.sampleRateHz == 48000 && rate == 48000 && gap in 1L..2350L
            }
        } catch (_: IOException) {
            false
        }
    }

    /** 查内嵌封面时只读完整文件，不把预加载算成播放或改动淘汰顺序。 */
    internal fun artworkFiles(trackId: String): Sequence<File> =
        (downloadQualities.asSequence() + LibraryAudio.WMA_MP3_CACHE)
            .mapNotNull { indexStore.get(trackId, it)?.intactFile() }

    private fun AudioCacheEntry.intactFile(): File? = File(filePath).takeIf {
        status == STATUS_COMPLETE && it.isFile && sizeBytes > 0L && it.length() == sizeBytes
    }

    private fun complete(entry: AudioCacheEntry?): AudioCacheEntry? {
        if (entry?.status != STATUS_COMPLETE) return null
        if (entry.intactFile() == null) {
            indexStore.delete(entry.trackId, entry.quality)
            refreshStats()
            return null
        }
        return entry
    }

    internal fun markPlayed(entry: AudioCacheEntry) {
        indexStore.touch(entry.trackId, entry.quality, clockMs())
    }

    /**
     * 根据流媒体或下载 URL 提取 `trackId` 与 `quality` 并查询完整缓存。
     * 支持 `/api/client/v1/stream/<trackRef>?quality=...` 与 `/api/client/v1/download/<trackRef>?quality=...`。
     */
    fun getCompleteFileByUri(uriString: String): File? {
        val trackId = extractTrackIdFromUri(uriString) ?: return null
        val quality = extractQualityFromUri(uriString)
        return getCompleteFile(trackId, quality)
    }

    /**
     * 返回所有已固定离线下载的曲目 ID。
     */
    fun getPinnedTrackIds(): Set<String> {
        return indexStore.getAll()
            .asSequence()
            .filter { it.isPinned && it.status == STATUS_COMPLETE && it.intactFile() != null }
            .map { it.trackId }
            .toSet()
    }

    /**
     * 直接写入/注册本地文件到缓存池（用于本地播放缓存或测试）。
     */
    fun putLocalFile(
        trackId: String,
        sourceBytes: ByteArray,
        quality: String = "original",
        isPinned: Boolean = false,
        etag: String = "",
    ): File {
        synchronized(lock) {
            if (!cacheDir.exists()) cacheDir.mkdirs()
            val target = finalFileFor(trackId, quality)
            target.writeBytes(sourceBytes)
            indexStore.upsert(
                AudioCacheEntry(
                    trackId = trackId,
                    filePath = target.absolutePath,
                    sizeBytes = target.length(),
                    etag = etag,
                    quality = quality,
                    isPinned = isPinned,
                    lastAccessedMs = clockMs(),
                    status = STATUS_COMPLETE,
                )
            )
            evictIfNeeded()
            refreshStats()
            return target
        }
    }

    /**
     * HTTP `Range` 断点续传下载：
     * - 已有 `.part` 临时文件时发送 `Range: bytes=<offset>-` 续传；
     * - 校验完成后原子重命名为最终文件并更新 SQLite；
     * - 若开启 `wifiOnlyLossless` 且请求无损原音但当前非不计费 Wi-Fi，拒绝下载。
     */
    suspend fun downloadTrack(
        trackId: String,
        url: String,
        quality: String = "original",
        isPinned: Boolean = true,
        authToken: String = "",
        wifiOnlyLossless: Boolean = false,
        originalFormat: String? = null,
        paused: () -> Boolean = { false },
        stillCurrent: () -> Boolean = { true },
    ): Result<File> = withContext(Dispatchers.IO) {
        val job = coroutineContext.job
        val normalizedQuality = LibraryAudio.playbackVariant(url.substringAfter('?', "").split('&')) ?: quality.ifBlank { "original" }
        synchronized(lock) {
            if (!stillCurrent()) return@withContext Result.failure(IllegalStateException("服务端已切换"))
            if (trackId in downloads) return@withContext Result.failure(IllegalStateException("正在下载"))
            preloads.cancelWriter()
            downloads[trackId] = job
        }
        try {
            transfer(trackId, url, normalizedQuality, isPinned, authToken, wifiOnlyLossless, job, originalFormat)
        } finally {
            synchronized(lock) {
                downloads.remove(trackId)
                clearProgress(trackId)
                // 网络中断或自动补存暂停时保留断点。主动取消只清理这次下载，不碰同曲的其他音质。
                if (job.isCancelled && !paused() && indexStore.get(trackId, normalizedQuality)?.status == STATUS_DOWNLOADING) {
                    partFileFor(trackId, normalizedQuality).delete()
                    indexStore.delete(trackId, normalizedQuality)
                }
            }
        }
    }

    internal fun cancelDownload(trackId: String) {
        synchronized(lock) { downloads[trackId]?.cancel() }
    }

    internal fun cancelDownloads() {
        synchronized(lock) { downloads.values.forEach { it.cancel() } }
    }

    private suspend fun <T> readDownload(request: Request, consume: (Response) -> T): T =
        suspendCancellableCoroutine { pending ->
            val call = okHttpClient.newCall(request)
            pending.invokeOnCancellation { call.cancel() }
            pending.resumeWith(runCatching { call.execute().use(consume) })
        }

    /** 和手动下载共用认证客户端与取消路径。先等已取消的读流退出，任何手动下载都优先。 */
    internal suspend fun preload(
        key: PreloadKey, request: Request, limit: Long,
        onDownloadBusy: () -> Unit = {},
        current: (lossless: Boolean) -> Boolean,
    ) =
        withContext(Dispatchers.IO) {
            preloadTransfer.withLock {
                withTimeoutOrNull(90_000L) {
                    val job = coroutineContext.job
                    if (!current(false)) return@withTimeoutOrNull
                    synchronized(lock) {
                        if (downloads.isNotEmpty()) return@withTimeoutOrNull onDownloadBusy()
                        // 不触碰下载的断点和 LRU，也不把残缺文件误当作命中。
                        if (indexStore.get(key.trackId, key.audio.cacheQuality)?.intactFile() != null) return@withTimeoutOrNull
                        if (!preloads.begin(key, limit, job)) return@withTimeoutOrNull
                    }
                    try {
                        job.ensureActive()
                        if (!current(false)) return@withTimeoutOrNull
                        readDownload(request) { preloads.receive(key, it, job, limit, current) }
                    } finally {
                        preloads.end(job)
                    }
                }
            }
        }

    private suspend fun transfer(
        trackId: String, url: String, normalizedQuality: String, isPinned: Boolean,
        authToken: String, wifiOnlyLossless: Boolean, job: Job, originalFormat: String?,
    ): Result<File> {
        return runCatching {
            job.ensureActive()
            val existing = getCompleteFile(trackId, normalizedQuality)
            if (existing != null) {
                originalFormat?.let { existing.verifyOriginal(it) }
                val old = indexStore.get(trackId, normalizedQuality)
                if (isPinned && old != null && !old.isPinned) {
                    indexStore.upsert(old.copy(isPinned = true, lastAccessedMs = clockMs()))
                    refreshStats()
                }
                return@runCatching existing
            }

            if (wifiOnlyLossless && LibraryAudio.tier(normalizedQuality).equals("original", ignoreCase = true) && !isUnmeteredNetwork()) {
                throw IllegalStateException("原文件只在非计费网络下载，当前已暂停")
            }

            if (!cacheDir.exists()) cacheDir.mkdirs()
            val partFile = partFileFor(trackId, normalizedQuality)
            val finalFile = finalFileFor(trackId, normalizedQuality)
            var attempt = 0
            while (attempt < 2) {
                job.ensureActive()
                attempt++
                val existingOffset = if (partFile.isFile) partFile.length() else 0L
                val prevEtag = if (attempt == 1) indexStore.get(trackId, normalizedQuality)?.etag.orEmpty() else ""
                indexStore.upsert(
                    AudioCacheEntry(
                        trackId = trackId,
                        filePath = partFile.absolutePath,
                        sizeBytes = existingOffset,
                        etag = prevEtag,
                        quality = normalizedQuality,
                        isPinned = isPinned,
                        lastAccessedMs = clockMs(),
                        status = STATUS_DOWNLOADING,
                    )
                )
                updateProgress(trackId, if (existingOffset > 0L) 0.05f else 0f)

                val reqBuilder = Request.Builder().url(url).get()
                if (authToken.isNotBlank()) {
                    reqBuilder.header("Authorization", "Bearer $authToken")
                }
                if (existingOffset > 0L) {
                    reqBuilder.header("Range", "bytes=$existingOffset-")
                    if (prevEtag.isNotBlank()) {
                        reqBuilder.header("If-Range", prevEtag)
                    }
                } else if (prevEtag.isNotBlank() && finalFile.isFile) {
                    reqBuilder.header("If-None-Match", prevEtag)
                }

                var shouldRetryClean = false
                val committed: File? = readDownload(reqBuilder.build()) { resp ->
                    job.ensureActive()
                    if (resp.dtsFallback()) {
                        // Never append a fallback to a previously verified DTS range.
                        if (existingOffset == 0L) indexStore.delete(trackId, normalizedQuality)
                        throw IOException("暂时只能播放兼容 MP3，请稍后重试下载 DTS 原件")
                    }
                    if (resp.code == 304 && finalFile.isFile) {
                        originalFormat?.let { finalFile.verifyOriginal(it) }
                        indexStore.upsert(
                            AudioCacheEntry(
                                trackId = trackId,
                                filePath = finalFile.absolutePath,
                                sizeBytes = finalFile.length(),
                                etag = resp.header("ETag").orEmpty().ifBlank { prevEtag },
                                quality = normalizedQuality,
                                isPinned = isPinned,
                                lastAccessedMs = clockMs(),
                                status = STATUS_COMPLETE,
                            )
                        )
                        refreshStats()
                        clearProgress(trackId)
                        return@readDownload finalFile
                    }
                    val etag = resp.header("ETag").orEmpty()
                    val range = resp.header("Content-Range")
                    val mismatch = resp.code == 206 && (
                        !validResumeRange(range, existingOffset, resp.body?.contentLength() ?: -1L) ||
                            existingOffset > 0L && prevEtag.isNotBlank() && etag.isNotBlank() && etag != prevEtag
                        )
                    if (resp.code == 416 || mismatch) {
                        // 起点或文件版本对不上时绝不追加，清掉断点后只整包重试一次。
                        if (partFile.exists()) partFile.delete()
                        if (attempt < 2) {
                            shouldRetryClean = true
                            return@readDownload null
                        }
                        throw IOException("下载范围无效（HTTP ${resp.code}），已清理残留临时文件")
                    }
                    if (!resp.isSuccessful) {
                        throw IOException("下载失败：HTTP ${resp.code}")
                    }

                    val isPartial = resp.code == 206 && existingOffset > 0L
                    val body = resp.body ?: throw IOException("服务端返回空音频流")
                    if (!body.contentType().acceptsPlaybackCopy(normalizedQuality == LibraryAudio.WMA_MP3_CACHE,
                            normalizedQuality == "original" && resp.request.url.queryParameter("wma") == "original")) {
                        throw IOException("服务端没有返回可播放的音频格式")
                    }
                    val contentLength = body.contentLength()
                    val totalExpected = if (resp.code == 206) checkNotNull(parseTotalLengthFromContentRange(range)) else contentLength
                    val version = etag.ifBlank { if (isPartial) prevEtag else "" }

                    var written = if (isPartial) existingOffset else 0L
                    body.byteStream().use { input ->
                        val file = synchronized(lock) {
                            job.ensureActive()
                            FileOutputStream(partFile, isPartial)
                        }
                        file.use { output ->
                            // 读到一半断网时，下次请求就能带上本次响应的 If-Range。
                            if (version != prevEtag) synchronized(lock) {
                                job.ensureActive()
                                indexStore.get(trackId, normalizedQuality)?.let { indexStore.upsert(it.copy(etag = version)) }
                            }
                            val buffer = ByteArray(16 * 1024)
                            var percent = -1
                            while (true) {
                                job.ensureActive()
                                val read = input.read(buffer)
                                if (read <= 0) break
                                output.write(buffer, 0, read)
                                written += read
                                if (totalExpected > 0L) {
                                    val next = (written.toDouble() * 100 / totalExpected).toInt().coerceIn(0, 99)
                                    if (next != percent) {
                                        percent = next
                                        updateProgress(trackId, next / 100f)
                                    }
                                }
                            }
                            output.flush()
                        }
                    }

                    if (written == 0L || totalExpected >= 0L && partFile.length() != totalExpected) {
                        throw IOException("音频下载不完整：期望 $totalExpected 字节，实际 ${partFile.length()} 字节")
                    }

                    if (originalFormat != null) {
                        try {
                            partFile.verifyOriginal(originalFormat)
                        } catch (e: IOException) {
                            partFile.delete()
                            indexStore.delete(trackId, normalizedQuality)
                            throw e
                        }
                    }
                    commitPartFile(trackId, partFile, finalFile, normalizedQuality, isPinned, version, job)
                    finalFile
                }
                if (committed != null) return@runCatching committed
                if (!shouldRetryClean) break
            }
            throw IOException("音频下载失败")
        }
    }

    private fun commitPartFile(
        trackId: String,
        partFile: File,
        finalFile: File,
        quality: String,
        isPinned: Boolean,
        etag: String,
        job: Job,
    ) {
        synchronized(lock) {
            job.ensureActive()
            if (finalFile.exists()) finalFile.delete()
            val renamed = partFile.renameTo(finalFile)
            if (!renamed) {
                partFile.copyTo(finalFile, overwrite = true)
                partFile.delete()
            }
            indexStore.upsert(
                AudioCacheEntry(
                    trackId = trackId,
                    filePath = finalFile.absolutePath,
                    sizeBytes = finalFile.length(),
                    etag = etag,
                    quality = quality,
                    isPinned = isPinned,
                    lastAccessedMs = clockMs(),
                    status = STATUS_COMPLETE,
                )
            )
            evictIfNeeded()
            refreshStats()
            clearProgress(trackId)
        }
    }

    /**
     * LRU 容量上限自动淘汰：
     * 仅按 `lastAccessedMs` 从旧到新淘汰 `isPinned == false` 的临时缓存，
     * 绝对保护显式离线下载（`isPinned == true`）曲目。
     */
    fun evictIfNeeded(): Long {
        synchronized(lock) {
            val all = indexStore.getAll()
            var total = all.filter { it.status == STATUS_COMPLETE }.sumOf { it.sizeBytes }
            if (total <= limitBytes) return 0L

            val candidates = all
                .filter { !it.isPinned && it.status == STATUS_COMPLETE && it.filePath !in playing.values }
                .sortedBy { it.lastAccessedMs }

            var freed = 0L
            for (entry in candidates) {
                if (total <= limitBytes) break
                val file = File(entry.filePath)
                if (file.exists()) file.delete()
                indexStore.delete(entry.trackId, entry.quality)
                total -= entry.sizeBytes
                freed += entry.sizeBytes
            }
            refreshStats()
            return freed
        }
    }

    /**
     * 一键清理所有非固定（临时播放）缓存，绝对保留显式离线下载曲目。
     */
    fun clearTemporaryCache(): Long {
        synchronized(lock) {
            val all = indexStore.getAll()
            var freed = preloads.clear()
            for (entry in all) {
                if (entry.isPinned || entry.trackId in downloads || entry.filePath in playing.values) continue
                val file = File(entry.filePath)
                if (file.exists()) file.delete()
                indexStore.delete(entry.trackId, entry.quality)
                freed += entry.sizeBytes
            }
            // 同时清理孤立的 .part 临时文件
            val active = all.filter { it.trackId in downloads }.mapTo(HashSet<String>()) { it.filePath }
            cacheDir.listFiles()?.forEach { f ->
                if (f.name.endsWith(".part") && f.absolutePath !in active) {
                    freed += f.length()
                    f.delete()
                }
            }
            refreshStats()
            return freed
        }
    }

    /** 仅用于明确要求清空当前分区全部数据的操作。 */
    fun clearAll() {
        synchronized(lock) {
            preloads.clear()
            cancelDownloads()
            indexStore.getAll().forEach { entry ->
                File(entry.filePath).delete()
                indexStore.delete(entry.trackId, entry.quality)
            }
            cacheDir.listFiles()?.forEach { f ->
                if (f.name.endsWith(".part") || f.name.endsWith(".audio")) f.delete()
            }
            refreshStats()
        }
    }

    /** 当前文件可能在拖动时重开，也可能还在另一播放器上淡出。最后一个使用者放手后再删。 */
    internal fun playingFile(player: Any, path: String?) = synchronized(lock) {
        val last = if (path == null) playing.remove(player) else playing.put(player, path)
        if (last == null || last in playing.values) return@synchronized
        val old = removed.remove(last) ?: return@synchronized
        val current = indexStore.get(old.trackId, old.quality)
        if (current?.filePath != last || current.isPinned || current.status != STATUS_COMPLETE) return@synchronized
        File(last).delete()
        indexStore.delete(old.trackId, old.quality)
        refreshStats()
    }

    internal fun pinnedQualities(id: String) = synchronized(lock) {
        (downloadQualities + LibraryAudio.WMA_MP3_CACHE).filter { key ->
            indexStore.get(id, key)?.let { it.isPinned && it.status == STATUS_COMPLETE && it.intactFile() != null } == true
        }
    }

    internal fun pinnedVersions(id: String, format: String): Map<String, Boolean> {
        val versions = synchronized(lock) { pinnedQualities(id).mapNotNull { indexStore.get(id, it) } }
        return versions.associate { entry ->
            val original = LibraryAudio.tier(entry.quality) == "original" && try {
                File(entry.filePath).verifyOriginal(format)
                true
            } catch (_: IOException) { false }
            entry.quality to original
        }
    }

    internal fun removePinned(id: String, quality: String?) = synchronized(lock) {
        val key = quality ?: pinnedQualities(id).singleOrNull() ?: return@synchronized
        val entry = indexStore.get(id, key)?.takeIf { it.isPinned && it.status == STATUS_COMPLETE } ?: return@synchronized
        if (entry.filePath in playing.values) {
            indexStore.upsert(entry.copy(isPinned = false))
            removed[entry.filePath] = entry
        } else {
            File(entry.filePath).delete()
            indexStore.delete(id, key)
        }
        refreshStats()
    }

    fun partFileFor(trackId: String, quality: String = "original"): File {
        return File(cacheDir, "${sanitizeFileName(trackId)}_${sanitizeFileName(quality)}.part")
    }

    fun finalFileFor(trackId: String, quality: String = "original"): File {
        return File(cacheDir, "${sanitizeFileName(trackId)}_${sanitizeFileName(quality)}.audio")
    }

    fun refreshStats() {
        val entries = indexStore.getAll().filter { it.status == STATUS_COMPLETE }
        val used = entries.sumOf { entry ->
            val f = File(entry.filePath)
            if (f.isFile) f.length() else entry.sizeBytes
        }
        val pinnedCount = entries.filter { it.isPinned }.distinctBy { it.trackId }.size
        _cacheStats.value = CacheStats(
            usedBytes = used,
            limitBytes = limitBytes,
            cachedTrackCount = entries.size,
            pinnedTrackCount = pinnedCount,
        )
    }

    private fun updateProgress(trackId: String, progress: Float) {
        _downloadProgress.update { it + (trackId to progress.coerceIn(0f, 1f)) }
    }

    private fun clearProgress(trackId: String) {
        _downloadProgress.update { it - trackId }
    }

    companion object {
        const val DEFAULT_LIMIT_BYTES: Long = 2L * 1024L * 1024L * 1024L // 2GB
        const val STATUS_DOWNLOADING = "downloading"
        const val STATUS_COMPLETE = "complete"

        fun createAndroid(
            context: Context,
            okHttpClient: OkHttpClient,
            initialLimitMb: Int = 2048,
            originalServer: String = "",
        ): AudioCacheManager {
            val appCtx = context.applicationContext
            val prefs = appCtx.getSharedPreferences("download_owner", Context.MODE_PRIVATE)
            if (originalServer.isNotBlank() && !prefs.contains("server")) {
                prefs.edit().putString("server", downloadPartition(originalServer)).apply()
            }
            val dir = File(appCtx.filesDir, "audio_cache")
            return AudioCacheManager(
                cacheDir = dir,
                indexStore = SqliteCacheIndexStore(appCtx),
                okHttpClient = okHttpClient,
                initialLimitBytes = initialLimitMb.coerceAtLeast(64).toLong() * 1024L * 1024L,
                isUnmeteredNetwork = { isUnmeteredAndroidNetwork(appCtx) },
            )
        }

        fun isUnmeteredAndroidNetwork(context: Context): Boolean {
            return runCatching {
                val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                    ?: return true
                val active = cm.activeNetwork ?: return false
                val caps = cm.getNetworkCapabilities(active) ?: return false
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            }.getOrDefault(true)
        }

        fun extractTrackIdFromUri(uriString: String): String? {
            if (uriString.isBlank()) return null
            val withoutQuery = uriString.substringBefore('?')
            val markers = listOf("/api/client/v1/stream/", "/api/client/v1/download/")
            for (marker in markers) {
                val idx = withoutQuery.indexOf(marker)
                if (idx >= 0) {
                    val segment = withoutQuery.substring(idx + marker.length).substringBefore('/')
                    if (segment.isNotBlank()) {
                        return runCatching { URLDecoder.decode(segment, "UTF-8") }.getOrDefault(segment)
                    }
                }
            }
            return null
        }

        private val downloadQualities = QualityTier.entries.map { it.key } + LibraryAudio.originalKeys

        fun extractQualityFromUri(uriString: String): String? {
            val query = uriString.substringAfter('?', "")
            if (query.isBlank()) return null
            val parts = query.split('&')
            LibraryAudio.playbackVariant(parts)?.let { return it }
            if ("wma=original" in parts) return "original"
            return parts
                .mapNotNull { part ->
                    val kv = part.split('=', limit = 2)
                    if (kv.size == 2 && kv[0] == "quality") {
                        runCatching { URLDecoder.decode(kv[1], "UTF-8") }.getOrDefault(kv[1])
                    } else null
                }
                .firstOrNull { it.isNotBlank() }
        }

        private val byteRange = Regex("""bytes\s+(\d+)-(\d+)/(\d+)""", RegexOption.IGNORE_CASE)

        internal fun validResumeRange(header: String?, offset: Long, length: Long): Boolean {
            val parts = byteRange.matchEntire(header?.trim() ?: return false)?.groupValues ?: return false
            val start = parts[1].toLongOrNull() ?: return false
            val end = parts[2].toLongOrNull() ?: return false
            val total = parts[3].toLongOrNull() ?: return false
            return start == offset && start <= end && end < total && (length < 0 || end - start + 1 == length)
        }

        internal fun parseTotalLengthFromContentRange(header: String?): Long? {
            if (header.isNullOrBlank()) return null
            val slashIdx = header.lastIndexOf('/')
            if (slashIdx < 0) return null
            return header.substring(slashIdx + 1).trim().toLongOrNull()
        }

        private fun sanitizeFileName(raw: String): String {
            return raw.replace(Regex("[^a-zA-Z0-9._-]"), "_").take(80).ifBlank { "track" }
        }
    }
}

private fun downloadPartition(owner: String): String = java.security.MessageDigest.getInstance("SHA-256")
    .digest(owner.toByteArray()).joinToString("") { "%02x".format(it) }
