package com.trackferry.tv

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import okhttp3.Call
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.TimeUnit

/** 每轮只使用开工时的连接。取消同时中断正在等响应的调用，读写前后还要再查一次。 */
internal class NextRequest(
    val nas: NasConnection,
    val uri: Uri,
    val car: Boolean,
    val network: Network,
    val options: PreloadOptions,
    val limit: Long,
    private val allowed: () -> Boolean,
) : Call.Factory, Interceptor {
    @Volatile private var cancelled = false
    @Volatile private var rejected = false
    @Volatile private var call: Call? = null
    private val until = SystemClock.elapsedRealtime() + 90_000
    private val automatic = CarMode.keep.value
    private val kbps = uri.getQueryParameter("kbps")?.toIntOrNull()
    @Volatile var length = 0L
        private set

    // 暂时让路后可以再试。超时、格式不合适等实际失败仍只试一轮。
    fun interrupted() = cancelled || NasPlayback.dragging.value || nas !== NasPlayback.connection || nas.link.server.verifyBeforeUse ||
        car != CarMode.on.value || kbps != nas.link.kbpsNow() || options != PreloadSettings.options.value ||
        car && (automatic != CarMode.keep.value || !carCanPreload(nas))

    fun valid() = !interrupted() && !rejected && SystemClock.elapsedRealtime() < until
    fun check() {
        if (valid()) return
        if (interrupted()) cancel()
        throw IOException("已停止预加载")
    }
    fun cancel() { cancelled = true; call?.cancel() }
    fun track(next: Call): Call {
        call = next
        if (!allowed()) cancel()
        check()
        next.timeout().timeout((until - SystemClock.elapsedRealtime()).coerceAtLeast(1), TimeUnit.MILLISECONDS)
        return next
    }

    override fun newCall(request: Request): Call {
        check()
        return track(nas.audio(request, preload = this))
    }

    // 先于 Media3 检查响应，避免它读取整份错误页或在不支持 Range 时从头跳过大量数据。
    override fun intercept(chain: Interceptor.Chain): Response {
        check()
        val request = chain.request()
        val response = chain.proceed(request)
        val position = request.header("Range")?.substringAfter('=')?.substringBefore('-')?.toLongOrNull() ?: 0L
        if (!allowed()) cancel()
        try {
            check()
            // 续取起点已经失效。通知车机丢弃旧分片，不让 Media3 读取错误正文。
            if (car && response.code == 416 && position > 0) throw SongChanged()
        } catch (e: IOException) { response.close(); throw e }
        val type = response.header("Content-Type").orEmpty().substringBefore(';').trim().lowercase()
        val size = response.header("Content-Length")?.toLongOrNull()
        val bodySize = response.body?.contentLength() ?: -1
        val range = response.header("Content-Range")
        val total = versionOf(response.code, range, size?.toString(), null, 0)?.total
        if (response.header("X-TrackFerry-DTS-Fallback") == "1" ||
            (!type.startsWith("audio/") && type != "application/octet-stream") || "mpegurl" in type ||
            total == null || total > limit || size == null || size !in 1..(total - position) ||
            (bodySize >= 0 && bodySize != size) ||
            (response.code == 206 && range != "bytes $position-${position + size - 1}/$total") ||
            (response.code == 200 && position != 0L) || (!car && size != total)) {
            rejected = true
            response.close()
            throw IOException("音频不适合预加载")
        }
        if (position == 0L) {
            val head = try { response.peekBody(32).string().trimStart() } catch (e: IOException) {
                response.close()
                throw e
            }
            if (head.startsWith("#EXTM3U") || head.startsWith("<") || head.startsWith("{")) {
                rejected = true
                response.close()
                throw IOException("不缓存播放列表或错误页")
            }
        }
        length = size
        return response
    }
}

private fun carCanPreload(nas: NasConnection) = CarMode.keep.value != CarKeep.Off && !CarMode.keepPaused.value &&
    !CarNet.offline.value && !CarKeeper.downloading && CarKeeper.rejected !== nas

private fun MediaItem.canPreload(current: MediaItem, kbps: Int): Boolean {
    val id = identity?.toLongOrNull() ?: return false
    val uri = localConfiguration?.uri ?: return false
    return id > 0 && identity != current.identity && mediaMetadata.extras?.getBoolean("skip_preload") != true &&
        uri.toString().substringBefore('?') == MEDIA_ORIGIN && uri.getQueryParameter("track") == id.toString() &&
        uri.getQueryParameter("online") == null && uri.getQueryParameter("kbps") == kbps.toString()
}

/**
 * 只跟随正在出声的播放器。主线程决定下一项，取流线程在 open 时先认领；
 * 即使 Media3 提早准备了下一段，也不会再启动一次预取。
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal class NextAudio(
    private val context: Context,
    private val scope: CoroutineScope,
    private val clock: () -> Long = SystemClock::elapsedRealtime,
) : Player.Listener {
    private var player: Player? = null
    private var since = 0L
    private var cleared: String? = null
    private var job: Job? = null
    @Volatile private var transfer: NextRequest? = null
    private val attempted = mutableSetOf<Uri>()
    private var loading = 0
    private val opened = linkedSetOf<Uri>()
    private val disk = NextFiles()
    private val sources = DefaultDataSource.Factory(context, OkHttpDataSource.Factory(NasPlayback.calls))
    private var monitor: ConnectivityManager? = null
    private val networkChanges = object : ConnectivityManager.NetworkCallback() {
        override fun onLost(network: Network) { transfer?.takeIf { it.network == network }?.cancel() }
        override fun onAvailable(network: Network) { transfer?.takeIf { it.network != network }?.cancel() }
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            val request = transfer ?: return
            if (request.network == network && request.options.network == PreloadNetwork.Free &&
                !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)) request.cancel()
        }
    }

    fun attach(to: Player) {
        player?.removeListener(this)
        player = to
        to.addListener(this)
        reset()
    }

    fun watch() {
        if (Build.VERSION.SDK_INT >= 24) monitor = runCatching {
            context.getSystemService(ConnectivityManager::class.java)?.also { it.registerDefaultNetworkCallback(networkChanges) }
        }.getOrNull()
        scope.launch { NasPlayback.connections.drop(1).collect { reset() } }
        scope.launch { NasPlayback.dragging.drop(1).collect { reset() } }
        scope.launch { PreloadSettings.options.drop(1).collect { reset() } }
        scope.launch { CarMode.keep.drop(1).collect { if (it != CarKeep.Off) cleared = null; reset() } }
        scope.launch { CarMode.on.drop(1).collect { cleared = null; reset() } }
        scope.launch { CarMode.keepPaused.drop(1).collect { if (it) cancel() } }
        scope.launch { CarMode.keepMetered.drop(1).collect { if (!it) cancel() } }
        scope.launch { CarNet.offline.drop(1).collect { if (it) cancel() } }
        scope.launch {
            while (true) {
                delay(750)
                step()
            }
        }
    }

    override fun onTimelineChanged(timeline: Timeline, reason: Int) {
        if (reason == Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED) reset(keepNext = true)
    }

    override fun onPositionDiscontinuity(old: Player.PositionInfo, new: Player.PositionInfo, reason: Int) {
        if (old.mediaItem?.mediaId != new.mediaItem?.mediaId) {
            cleared = null
            old.mediaItem?.localConfiguration?.uri?.let { synchronized(this) { opened.remove(it) } }
        }
        reset()
    }

    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
        if (mediaItem?.mediaId != cleared) cleared = null
        reset()
    }

    override fun onRepeatModeChanged(repeatMode: Int) = reset()
    override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) = reset()
    override fun onIsPlayingChanged(isPlaying: Boolean) = reset(keepNext = true)
    override fun onPlaybackStateChanged(playbackState: Int) {
        if (playbackState == Player.STATE_IDLE || playbackState == Player.STATE_ENDED) reset()
    }

    fun clear() {
        cleared = player?.currentMediaItem?.mediaId
        reset()
    }

    fun close() {
        runCatching { monitor?.unregisterNetworkCallback(networkChanges) }
        player?.removeListener(this)
        player = null
        reset()
    }

    @Synchronized private fun cancel() {
        transfer?.cancel()
        transfer = null
    }

    @Synchronized private fun reset(keepNext: Boolean = false) {
        cancel()
        since = clock()
        attempted.clear()
        loading = 0
        val current = player?.currentMediaItem
        val nas = NasPlayback.connection
        // 暂停或改队尾时，已经存完且仍是同一条目的下一首可以继续用。
        val next = if (keepNext && disk.used.value > 0 && !CarMode.on.value && current?.identity != null &&
            current.mediaId != cleared && nas != null && PreloadSettings.options.value.network != PreloadNetwork.Off) {
            player?.nextForPreload()?.takeIf { it.canPreload(current, nas.link.kbpsNow()) }?.localConfiguration?.uri
        } else null
        disk.retain(current?.localConfiguration?.uri, next)
        if (current == null) opened.clear()
    }

    fun step() {
        val p = player ?: return
        if (!p.isPlaying || NasPlayback.dragging.value || clock() - since < 3_000) { cancel(); return }
        val current = p.currentMediaItem
        val nas = NasPlayback.connection
        val car = CarMode.on.value
        val options = PreloadSettings.options.value
        val remaining = p.duration - p.currentPosition
        if (current?.identity == null || current.mediaId == cleared || nas == null ||
            nas.link.server.verifyBeforeUse || car && !carCanPreload(nas) || p.duration <= 0 ||
            !options.ready(car, remaining, p.bufferedPosition - p.currentPosition)) {
            cancel()
            return
        }
        // 先限定队列位置，再过滤不可预取的歌。普通电视永远只看下一项。
        val items = if (car) p.carAhead().distinctBy { it.identity } else listOfNotNull(p.nextForPreload())
        val candidates = items.filter { it.canPreload(current, nas.link.kbpsNow()) }
        val running = transfer
        if (running != null) {
            loading = if (car && p.isLoading) loading + 1 else 0
            if (loading >= 3 || running.interrupted() || candidates.none { it.localConfiguration?.uri == running.uri } ||
                running.network != preloadNetwork(context, nas, options, car)) running.cancel()
            return
        }
        loading = 0
        if (job?.isCompleted == false || p.isLoading) return
        // 播放器已经缓冲到下一首时，不重复取它。车机仍可准备窗口内更后的歌。
        val buffered = if (p.totalBufferedDuration > remaining + 500) items.firstOrNull()?.localConfiguration?.uri else null
        val item = synchronized(this) {
            candidates.firstOrNull {
                val uri = it.localConfiguration?.uri
                uri != null && uri != buffered && uri !in attempted && uri !in opened && !disk.contains(uri)
            }
        } ?: return
        val uri = item.localConfiguration?.uri ?: return
        val id = item.identity?.toLongOrNull() ?: return
        val network = preloadNetwork(context, nas, options, car) ?: return
        synchronized(this) {
            if (uri in opened) return
            val limit = if (car) minOf(CarMode.keep.value.bytes, 128L shl 20) else options.limit - disk.used.value
            if (limit <= 0) return
            val request = NextRequest(nas, uri, car, network, options, limit) { preloadNetwork(context, nas, options, car) == network }
            transfer = request
            job = scope.launch(Dispatchers.IO) {
                try {
                    request.check()
                    if (car) storeInCar(request, item, id) else disk.fetch(context, request)
                } catch (_: Exception) {
                    // 网络、空间或格式不合适时只放弃这一次，正式播放照常取流。
                } finally {
                    synchronized(this@NextAudio) {
                        if (transfer === request) {
                            if (!request.interrupted()) attempted.add(uri)
                            transfer = null
                        }
                    }
                }
            }
        }
    }

    private fun storeInCar(request: NextRequest, item: MediaItem, id: Long) {
        if (request.uri.compatibleOnly) return
        val nas = request.nas
        val want = request.uri.getQueryParameter("kbps")?.toIntOrNull() ?: return
        CarStore.open(context)
        request.check()
        val mine = CarLibrary.owner(nas.link)
        if (CarStore.leaving(id) || CarStore.unplayable(id) || CarStore.busy(id) || CarStore.kept(id)) return
        item.song()?.let { CarStore.describe(it, mine) }
        val have = CarStore.stored(id, mine)
        if (pickCopy(want, have, offline = false) !in have) {
            CarStore.writer(id, want, preload = request)?.cache() ?: return
        } else CarStore.check(id, preload = request)
        request.check()
        if (CarStore.stored(id, mine).isNotEmpty()) CarStore.dress(nas, id, request)
    }

    val used get() = disk.used

    /** Media3 的正常无缝缓冲先到时让路。车机始终由 CarStore.Source 选副本、读分片。 */
    @Synchronized private fun claim(uri: Uri): NextFile? {
        if (uri.host != "trackferry.invalid" || uri.getQueryParameter("track") == null) return null
        opened.add(uri)
        if (opened.size > 8) opened.remove(opened.first())
        if (transfer?.uri == uri) cancel()
        return disk.claim(uri)
    }

    /** 第二路解码只用已存完整的副本，不为淡化额外取流。 */
    fun cached(item: MediaItem): Boolean {
        val uri = item.localConfiguration?.uri ?: return false
        return if (CarMode.on.value) CarStore.hasChosenCopy(uri) else disk.contains(uri)
    }

    fun source(warming: () -> Boolean = { false }): DataSource {
        val raw = sources.createDataSource()
        return PlaybackSource(if (CarMode.on.value) CarStore.Source(raw, context, warming) else raw, warming)
    }

    private inner class PlaybackSource(private val plain: DataSource, private val warming: () -> Boolean) : DataSource by plain {
        private var file: NextFile? = null
        private var original: DataSpec? = null
        private var position = 0L
        private var end = 0L
        override fun open(spec: DataSpec): Long {
            val found = claim(spec.uri)
            if (found == null) {
                if (warming() && !CarMode.on.value) throw IOException("预加载副本已失效")
                return plain.open(spec)
            }
            if (spec.position > found.size) {
                disk.release(found)
                return plain.open(spec)
            }
            file = found
            original = spec
            position = spec.position
            end = if (spec.length == C.LENGTH_UNSET.toLong()) found.size else position + minOf(found.size - position, spec.length)
            return end - position
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            val found = file ?: return plain.read(buffer, offset, length)
            if (length == 0) return 0
            if (position == end) return C.RESULT_END_OF_INPUT
            try {
                val n = found.read(position, buffer, offset, minOf(end - position, length.toLong()).toInt())
                if (n <= 0) throw IOException("缓存读取中断")
                position += n
                return n
            } catch (e: IOException) {
                val spec = original ?: throw e
                disk.release(found, broken = true)
                file = null
                if (warming() || found.nas !== NasPlayback.connection) throw e
                plain.open(spec.subrange(position - spec.position))
                return plain.read(buffer, offset, length)
            }
        }

        override fun getUri(): Uri? = file?.uri ?: plain.uri
        override fun getResponseHeaders(): Map<String, List<String>> = if (file != null) emptyMap() else plain.responseHeaders
        override fun close() {
            val found = file
            file = null
            original = null
            if (found == null) plain.close() else disk.release(found)
        }
    }
}

/** 临时文件创建后立即取消目录项，只有本次服务持有的文件描述符能读，进程退出也会回收。 */
private class NextFile(val nas: NasConnection, val uri: Uri, val size: Long, private val file: RandomAccessFile) {
    val created = SystemClock.elapsedRealtime()
    var claimed = false
    var readers = 0
    var retired = false
    @Synchronized fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
        file.seek(position)
        return file.read(buffer, offset, length)
    }
    fun close() { runCatching { file.close() } }
}

/** 普通电视不打开车机数据库。最多留当前和待播两份，正在读和正在写的字节也计入上限。 */
@androidx.annotation.OptIn(UnstableApi::class)
private class NextFiles {
    val used = MutableStateFlow(0L)
    private val files = mutableListOf<NextFile>()
    private var writing = 0L

    @Synchronized private fun count(bytes: Long = writing) {
        writing = bytes
        used.value = files.sumOf { it.size } + writing
    }

    @Synchronized fun contains(uri: Uri) = files.any { it.uri == uri && !it.retired }

    @Synchronized fun claim(uri: Uri): NextFile? {
        val saved = files.firstOrNull { !it.retired && it.uri == uri } ?: return null
        if (CarMode.on.value || saved.nas !== NasPlayback.connection ||
            !saved.claimed && (PreloadSettings.options.value.network == PreloadNetwork.Off ||
                SystemClock.elapsedRealtime() - saved.created >= 300_000L)) {
            retire(saved)
            return null
        }
        saved.claimed = true
        saved.readers++
        return saved
    }

    @Synchronized fun retain(current: Uri?, next: Uri?) {
        files.toList().filter { (it.uri != current && it.uri != next) || CarMode.on.value || it.nas !== NasPlayback.connection }.forEach(::retire)
    }

    @Synchronized fun release(file: NextFile, broken: Boolean = false) {
        file.readers--
        if (file.retired || broken) retire(file)
    }

    private fun retire(file: NextFile) {
        file.retired = true
        if (file.readers == 0 && files.remove(file)) { file.close(); count() }
    }

    fun fetch(context: Context, request: NextRequest) {
        val source = OkHttpDataSource.Factory(request).createDataSource()
        var target: RandomAccessFile? = null
        try {
            source.open(DataSpec(request.uri))
            request.check()
            val total = request.length
            if (total !in 1..request.limit) return
            val dir = context.cacheDir
            if (dir.usableSpace < total + (64L shl 20)) return
            val path = File.createTempFile("next-", ".tmp", dir)
            val file = try { RandomAccessFile(path, "rw").also { target = it } } finally { path.delete() }
            if (path.exists()) return
            val buffer = ByteArray(32 * 1024)
            var bytes = 0L
            while (bytes < total) {
                request.check()
                val n = source.read(buffer, 0, minOf(total - bytes, buffer.size.toLong()).toInt())
                if (n <= 0) return
                request.check()
                file.write(buffer, 0, n)
                bytes += n
                if (bytes == total || bytes - writing >= 256 * 1024L) count(bytes)
            }
            synchronized(this) {
                request.check()
                if (file.length() != total) return
                files.add(NextFile(request.nas, request.uri, total, file))
                target = null
                count(0)
            }
        } finally {
            runCatching { target?.close() }
            count(0)
            source.close()
        }
    }
}
