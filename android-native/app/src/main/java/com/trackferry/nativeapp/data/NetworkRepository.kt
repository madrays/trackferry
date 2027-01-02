package com.trackferry.nativeapp.data

import android.content.Context
import android.os.SystemClock
import androidx.compose.ui.graphics.Color
import com.trackferry.nativeapp.core.DiagLog
import com.trackferry.nativeapp.core.LyricsParser
import com.trackferry.nativeapp.core.ListRules
import com.trackferry.nativeapp.core.PinyinSearch
import com.trackferry.nativeapp.core.SourceCatalog
import com.trackferry.nativeapp.core.TfCoreBridge
import com.trackferry.nativeapp.model.Album
import com.trackferry.nativeapp.model.Artist
import com.trackferry.nativeapp.model.ArtworkPalette
import com.trackferry.nativeapp.model.AuthResult
import com.trackferry.nativeapp.model.ChartBoard
import com.trackferry.nativeapp.model.CommentItem
import com.trackferry.nativeapp.model.LibrarySnapshot
import com.trackferry.nativeapp.model.LyricLine
import com.trackferry.nativeapp.model.NeteasePlaylist
import com.trackferry.nativeapp.model.OutputKind
import com.trackferry.nativeapp.model.OutputTarget
import com.trackferry.nativeapp.model.PairingSession
import com.trackferry.nativeapp.model.PlayHistoryEntry
import com.trackferry.nativeapp.model.Playlist
import com.trackferry.nativeapp.model.RouteKind
import com.trackferry.nativeapp.model.RouteStatus
import com.trackferry.nativeapp.model.SandboxSimulationState
import com.trackferry.nativeapp.model.ServerConfig
import com.trackferry.nativeapp.model.SyncedPlaylistSummary
import com.trackferry.nativeapp.model.TalkLoadStatus
import com.trackferry.nativeapp.model.TalkUiState
import com.trackferry.nativeapp.model.Track
import com.trackferry.nativeapp.network.ClientApiService
import com.trackferry.nativeapp.network.FolderDetailPayload
import com.trackferry.nativeapp.network.FolderTreePayload
import com.trackferry.nativeapp.network.libraryJson
import com.trackferry.nativeapp.network.rows
import com.trackferry.nativeapp.network.FavoriteState
import com.trackferry.nativeapp.network.WriteResults
import com.trackferry.nativeapp.network.WriteTarget
import com.trackferry.nativeapp.network.CommentsPagePayload
import com.trackferry.nativeapp.network.LyricsPayload
import com.trackferry.nativeapp.network.LibrarySyncPayload
import com.trackferry.nativeapp.network.HandoffPayload
import com.trackferry.nativeapp.network.HandoffRefItem
import com.trackferry.nativeapp.network.LiveEventClient
import com.trackferry.nativeapp.network.LiveSnapshot
import com.trackferry.nativeapp.network.AdminApiException
import com.trackferry.nativeapp.network.RouteSelector
import com.trackferry.nativeapp.network.baseUrlFor
import com.trackferry.nativeapp.network.oneShot
import com.trackferry.nativeapp.network.parseSpeakerTimerReply
import com.trackferry.nativeapp.network.SongTech
import com.trackferry.nativeapp.network.SpeakerControlState
import com.trackferry.nativeapp.network.SpeakerHandoffSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write
import kotlin.math.abs

/**
 * 真实远程服务端数据源：
 * - 对接 `/api/client/v1` 全套接口与 `RouteSelector` 双链路选路；
 * - 将曲库镜像与播放历史持久化至 `filesDir/library_mirror.json`，冷启动与断网时秒显上次数据；
 * - 所有网络写入均采用乐观更新 + 后台同步 + 降级容错。
 */
class NetworkRepository(
    private val filesDir: File,
    private val apiService: ClientApiService,
    private val routeSelector: RouteSelector,
    private val serverConfigProvider: () -> ServerConfig,
    private val routeStatusProvider: () -> RouteStatus = { RouteStatus() },
    private val onAuthenticated: (ServerConfig, RouteStatus) -> Unit = { _, _ -> },
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val isOnWifiProvider: () -> Boolean = { true },
    private val audioCacheManagerProvider: () -> AudioCacheManager? = { null },
    private val canSettingsProvider: () -> Boolean = { true },
    private val listeningProvider: () -> Boolean = { false },
) : TrackFerryRepository {

    constructor(
        context: Context,
        apiService: ClientApiService,
        routeSelector: RouteSelector,
        serverConfigProvider: () -> ServerConfig,
        routeStatusProvider: () -> RouteStatus = { RouteStatus() },
        onAuthenticated: (ServerConfig, RouteStatus) -> Unit = { _, _ -> },
        scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
        isOnWifiProvider: () -> Boolean = { true },
        audioCacheManagerProvider: () -> AudioCacheManager? = { null },
        canSettingsProvider: () -> Boolean = { true },
        listeningProvider: () -> Boolean = { false },
    ) : this(
        filesDir = context.filesDir,
        apiService = apiService,
        routeSelector = routeSelector,
        serverConfigProvider = serverConfigProvider,
        routeStatusProvider = routeStatusProvider,
        onAuthenticated = onAuthenticated,
        scope = scope,
        isOnWifiProvider = isOnWifiProvider,
        audioCacheManagerProvider = audioCacheManagerProvider,
        canSettingsProvider = canSettingsProvider,
        listeningProvider = listeningProvider,
    )

    private val mirrorFile: File get() = File(filesDir, "library_mirror.json")
    private val libraryStateFile: File get() = File(filesDir, "library_state.json")
    private val rustDbFile: File get() = File(filesDir, "tf_library.sqlite3")
    private val mirrorAccess = ReentrantReadWriteLock()
    @Volatile private var sqliteMirror = 0L
    private val openedArtists = ConcurrentHashMap<String, Artist>()

    private fun ensureSqliteMirror(): Long {
        if (!TfCoreBridge.isNativeAvailable) return 0L
        return mirrorAccess.write {
            if (sqliteMirror == 0L) {
                filesDir.mkdirs()
                sqliteMirror = TfCoreBridge.openMirror(rustDbFile.absolutePath)
            }
            sqliteMirror
        }
    }

    private fun mirrorCall(handle: Long, command: String): JSONObject? = mirrorAccess.read {
        if (handle == 0L || handle != sqliteMirror) null else TfCoreBridge.mirrorCall(handle, command)
    }

    private fun mirrorResult(handle: Long, command: String): Any? {
        val response = mirrorCall(handle, command) ?: error("本地曲库已关闭")
        check(response.optBoolean("ok")) { response.optString("error", "本地曲库操作失败") }
        return response.opt("data").takeUnless { it == JSONObject.NULL }
    }

    private fun mirrorQuery(command: JSONObject): Any? {
        val handle = sqliteMirror
        if (handle == 0L) return null
        return runCatching { mirrorResult(handle, command.toString()) }.getOrNull()
    }

    private fun mirrorBaseUrl(): String {
        val cfg = serverConfigProvider()
        return resolveConnection()?.first ?: cfg.lanUrl.ifBlank { cfg.wanUrl }.trimEnd('/')
    }

    private fun mirrorTrack(obj: JSONObject): Track {
        val track = ClientApiService.parseTrackObject(obj, mirrorBaseUrl(), "", activeQualityKey())
        return track.copy(isOfflineCached = track.id in _library.value.downloadedTrackIds)
    }

    private fun <T> mirrorRows(array: JSONArray?, convert: (JSONObject) -> T): List<T> = buildList {
        if (array != null) for (index in 0 until array.length()) {
            array.optJSONObject(index)?.let { add(convert(it)) }
        }
    }

    internal data class CatalogPage<T>(val rows: List<T>, val next: JSONObject?, val reset: Boolean)

    private fun <T> mirrorPage(
        kind: String, after: JSONObject?, limit: Int, order: String = "default", convert: (JSONObject) -> T,
    ): CatalogPage<T>? {
        val page = mirrorQuery(JSONObject().put("op", "page").put("kind", kind).put("limit", limit)
            .put("after", after ?: JSONObject.NULL).put("order", order)) as? JSONObject ?: return null
        return CatalogPage(mirrorRows(page.optJSONArray("rows"), convert),
            page.optJSONObject("next"), page.optBoolean("reset"))
    }

    internal fun albumPage(after: JSONObject?, limit: Int = 60, order: String = "default"): CatalogPage<Album>? =
        mirrorPage("albums", after, limit, order) { ClientApiService.parseMirrorAlbum(it, mirrorBaseUrl()) }

    internal fun artistPage(after: JSONObject?, limit: Int = 60, order: String = "default"): CatalogPage<Artist>? =
        mirrorPage("artists", after, limit, order) {
            ClientApiService.parseMirrorArtist(it, mirrorBaseUrl()).also { artist -> openedArtists[artist.id] = artist }
        }

    /** 本地镜像里的歌曲，按收录时间从新到旧，游标分页（「全部歌曲」离线时用）。 */
    internal fun trackPage(after: JSONObject?, limit: Int = 50): CatalogPage<Track>? =
        mirrorPage("tracks", after, limit, convert = ::mirrorTrack)

    internal fun findArtist(id: String): Artist? = openedArtists[id]

    internal fun findArtistByName(name: String): Artist? =
        (mirrorQuery(JSONObject().put("op", "artist_by_name").put("name", name)) as? JSONObject)
            ?.let { ClientApiService.parseMirrorArtist(it, mirrorBaseUrl()) }

    internal fun findAlbum(id: String): Album? =
        (mirrorQuery(JSONObject().put("op", "album").put("id", id)) as? JSONObject)
            ?.let { ClientApiService.parseMirrorAlbum(it, mirrorBaseUrl()) }

    // JNI 返回的字符串已经独立于句柄；释放读锁后逐行转换，避免再同时保留整棵 JSON 树。
    private fun <T> readMirror(command: JSONObject, read: (com.google.gson.stream.JsonReader) -> T): T? {
        val raw = mirrorAccess.read {
            val handle = sqliteMirror
            if (handle == 0L) null else TfCoreBridge.mirrorJson(handle, command.toString())
        } ?: return null
        return runCatching { raw.reader().libraryJson(mirror = true, read) }
            .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }.getOrNull()
    }

    private fun mirrorTracks(command: JSONObject): List<Track>? = readMirror(command) { input ->
        val base = mirrorBaseUrl()
        val quality = activeQualityKey()
        val downloaded = _library.value.downloadedTrackIds
        buildList {
            input.rows {
                val track = ClientApiService.parseTrackObject(it, base, "", quality)
                add(track.copy(isOfflineCached = track.id in downloaded))
            }
        }
    }

    internal fun tracksForAlbum(id: String): List<Track>? =
        mirrorTracks(JSONObject().put("op", "album_tracks").put("id", id))

    internal fun favoriteTracks(limit: Int = 0): List<Track>? =
        mirrorTracks(JSONObject().put("op", "favorites").put("limit", limit))

    internal suspend fun loadFoldersTree(summary: Boolean = false): Result<FolderTreePayload> = withContext(Dispatchers.IO) {
        val conn = resolveConnection()
        val online = conn?.let { apiService.getFoldersTree(it.first, it.second, summary) }
        ensureActive()
        if (online != null && online.exceptionOrNull() !is java.io.IOException) return@withContext online
        val tree = readMirror(JSONObject().put("op", "folder_tree")) { apiService.readFolderTree(it, conn?.first.orEmpty()) }
            ?: return@withContext online ?: Result.failure(IllegalStateException("离线状态下暂无本地目录树"))
        // 空镜像不能把网络超时变成“目录不可用”，也不能撤销已显示的预览。
        if (!tree.available && online != null) return@withContext online
        Result.success(tree)
    }

    /** 离线沿用镜像的目录顺序，逐批补资料，避免一次传递整夹的 JSON。 */
    internal suspend fun offlineFolderTracks(folder: FolderPlayback): List<Track> = withContext(Dispatchers.IO) {
        val owner = ListSession()
        awaitMirror()
        owner.checkCurrent()
        val revision = library.value.catalogRevision
        val request = JSONObject().put("op", "folder_tracks").put("id", folder.id)
            .put("recursive", folder.recursive).put("sort", folder.sort).put("ids_only", true)
        val ids = readMirror(request) { input ->
            input.beginArray()
            val result = buildList { while (input.hasNext()) add(input.nextString()) }
            input.endArray()
            result
        } ?: error("离线目录暂不可用")
        val rows = ArrayList<Track>(ids.size)
        while (rows.size < ids.size) {
            ensureActive()
            owner.checkCurrent()
            val batch = ids.subList(rows.size, minOf(rows.size + 500, ids.size))
            val tracks = tracksForPlaylist(batch)
            check(revision == library.value.catalogRevision && tracks.size == batch.size &&
                tracks.indices.all { tracks[it].id == batch[it] }) { "文件夹已更新，请刷新后再试" }
            rows.addAll(tracks)
        }
        owner.checkCurrent()
        rows
    }

    internal suspend fun loadFolderDetail(
        folderId: String,
        childSort: String = "name",
        sort: String = "",
        recursive: Boolean? = null,
        onPreview: ((FolderDetailPayload) -> Unit)? = null,
    ): Result<FolderDetailPayload> = withContext(Dispatchers.IO) {
        val started = System.nanoTime()
        fun logRead(result: Result<FolderDetailPayload>, source: String): Result<FolderDetailPayload> {
            if (recursive == null) {
                val count = result.getOrNull()?.tracks?.size?.toString() ?: "未知"
                val elapsed = (System.nanoTime() - started) / 1_000_000
                DiagLog.i("文件夹", "$source · $count 首 · ${elapsed}ms" + if (result.isFailure) " · 读取失败" else "")
            }
            return result
        }
        val conn = resolveConnection()
        val quality = activeQualityKey()
        val online = conn?.let { apiService.getFolderDetail(it.first, it.second, folderId, childSort, sort, quality, recursive, onPreview) }
        ensureActive()
        if (online != null && online.exceptionOrNull() !is java.io.IOException) return@withContext logRead(online, "在线")
        val request = JSONObject().put("op", "folder_detail").put("id", folderId).put("child_sort", childSort).put("sort", sort)
        val detail = readMirror(request) {
            apiService.readFolder(it, mirrorBaseUrl(), conn?.second.orEmpty(), quality, null, if (recursive == null) onPreview else null)
        } ?: return@withContext logRead(online ?: Result.failure(IllegalStateException("找不到这个文件夹")),
            if (online == null) "离线" else "在线")
        val tracks = if (recursive == true) {
            mirrorTracks(JSONObject().put("op", "folder_tracks").put("id", folderId).put("recursive", true).put("sort", sort))
                ?: return@withContext Result.failure(IllegalStateException("离线目录暂不可用"))
        } else detail.tracks
        logRead(Result.success(detail.copy(tracks = tracks, playbackId = detail.listId + if (recursive == true) ":recursive" else "")), "离线")
    }

    internal suspend fun setFolderListening(
        listId: String,
        listening: com.trackferry.nativeapp.network.FolderListeningPayload,
    ): Result<com.trackferry.nativeapp.network.FolderListeningPayload> = withContext(Dispatchers.IO) {
        val (baseUrl, token) = resolveConnection()
            ?: return@withContext Result.failure(IllegalStateException("需要连接服务端才能修改顺序与进度"))
        apiService.setListListening(baseUrl, token, listId, listening)
    }

    internal suspend fun setFolderRandomExclusion(
        listId: String,
        exclude: Boolean,
    ): Result<Boolean> = withContext(Dispatchers.IO) {
        val (baseUrl, token) = resolveConnection()
            ?: return@withContext Result.failure(IllegalStateException("需要连接服务端才能修改随机排除"))
        apiService.setListRandomExclusion(baseUrl, token, listId, exclude)
    }

    private val favoriteWrites = Mutex()
    private val confirmedFavorites = kotlinx.coroutines.flow.MutableSharedFlow<Pair<String, Boolean>>(extraBufferCapacity = 16)
    internal val favoriteChanges: kotlinx.coroutines.flow.SharedFlow<Pair<String, Boolean>> = confirmedFavorites
    private val onlineFavorites = ConcurrentHashMap<String, Track>()
    internal var onFavoriteConfirmed: (String, Boolean) -> Unit = { _, _ -> }
    internal var onWriteError: (String) -> Unit = {}
    internal var onPlaylistQueued: (String, Track?) -> Unit = { _, _ -> }

    /** [source] 只看某一处的收藏，空的是全部。 */
    internal suspend fun readFavorites(limit: Int = 0, source: String = "", from: Int = 0): Result<ClientApiService.FavoritePage> = withContext(Dispatchers.IO) {
        val generation = syncGeneration.get()
        val (baseUrl, token) = resolveConnection()
            ?: return@withContext Result.failure(IllegalStateException("离线，仅显示本地收藏"))
        val tracks = mutableListOf<Track>()
        val rows = mutableListOf<ClientApiService.FavoriteRow>()
        var first: ClientApiService.FavoritePage? = null
        var total: Int
        do {
            val page = apiService.getFavorites(baseUrl, token, from + tracks.size,
                if (limit == 0) 200 else minOf(200, limit - tracks.size), source = source, qualityKey = activeQualityKey())
                .getOrElse { return@withContext Result.failure(it) }
            if (generation != syncGeneration.get()) return@withContext Result.failure(IllegalStateException("服务端已切换"))
            total = page.total
            if (page.tracks.isEmpty() && from + tracks.size < total)
                return@withContext Result.failure(IllegalStateException("收藏清单不完整"))
            tracks.addAll(page.tracks)
            rows.addAll(page.rows)
            if (first == null) first = page // 来历说明只有第一页带
        } while (from + tracks.size < total && (limit == 0 || tracks.size < limit))
        if (limit == 0 && source.isEmpty()) onlineFavorites.clear()
        tracks.filter { it.id.toLongOrNull() == null }.forEach { onlineFavorites[it.id] = it }
        Result.success(first!!.copy(tracks = tracks, total = total, next = from + tracks.size, rows = rows.takeIf { it.size == tracks.size }.orEmpty()))
    }

    internal data class LibraryShelf(val tracks: List<Track>, val albums: List<Album>)

    internal suspend fun randomLibraryShelf(previous: LibraryShelf?): LibraryShelf? = withContext(Dispatchers.IO) {
        val request = JSONObject().put("op", "shelf")
            .put("previous_tracks", JSONArray(previous?.tracks.orEmpty().map(Track::id)))
            .put("previous_albums", JSONArray(previous?.albums.orEmpty().map(Album::id)))
        val sample = mirrorQuery(request) as? JSONObject ?: return@withContext null
        val baseUrl = mirrorBaseUrl()
        LibraryShelf(
            tracks = mirrorRows(sample.optJSONArray("tracks"), ::mirrorTrack),
            albums = mirrorRows(sample.optJSONArray("albums")) { ClientApiService.parseMirrorAlbum(it, baseUrl) },
        )
    }

    internal suspend fun tracksForPlaylist(ids: List<String>): List<Track> = withContext(Dispatchers.IO) {
        if (ids.isEmpty()) return@withContext emptyList()
        val request = JSONObject().put("op", "tracks_by_ids").put("ids", JSONArray(ids))
        mirrorTracks(request) ?: ids.mapNotNull(::getTrack)
    }

    private fun publishMirror(stats: JSONObject) {
        mirrorVersion = stats.optLong("version")
        catalogTag = stats.optString("catalog_tag")
        val tracks = mirrorPage("tracks", null, 60, convert = ::mirrorTrack)?.rows.orEmpty()
        val albums = albumPage(null, 24)?.rows.orEmpty()
        val artists = artistPage(null, 24)?.rows.orEmpty()
        _library.update { current ->
            current.copy(
                tracks = tracks, albums = albums, artists = artists,
                trackCount = stats.optInt("track_count"), albumCount = stats.optInt("album_count"),
                artistCount = stats.optInt("artist_count"), catalogRevision = current.catalogRevision + 1,
            )
        }
    }

    @Volatile
    private var rustDbHandle: Long = 0L

    @Synchronized
    private fun ensureRustLibraryHandle(): Long {
        if (!TfCoreBridge.isNativeAvailable) return 0L
        if (ensureSqliteMirror() != 0L) return 0L
        if (rustDbHandle != 0L) return rustDbHandle
        runCatching {
            filesDir.mkdirs()
            rustDbHandle = TfCoreBridge.openLibrary(rustDbFile.absolutePath)
            android.util.Log.i("TfCore", "已挂载原生 Rust 核心：${TfCoreBridge.coreVersion()}，db=${rustDbFile.name}，handle=$rustDbHandle")
        }
        return rustDbHandle
    }

    /** 离线/本地曲库快速检索：优先走 Rust `tf-core` SQLite FTS5 + 拼音 + 简繁索引，无原生库或索引未热时平滑回退 Kotlin。 */
    fun searchLocalTracks(query: String, limit: Int = 200): List<Track> {
        val trimmed = query.trim()
        val snapTracks = _library.value.tracks
        if (trimmed.isEmpty()) return snapTracks.take(limit)
        val indexed = mirrorQuery(JSONObject().put("op", "search").put("query", trimmed).put("limit", limit))
        if (indexed is JSONArray) return mirrorRows(indexed, ::mirrorTrack)
        val handle = ensureRustLibraryHandle()
        if (handle != 0L) {
            val res = TfCoreBridge.searchTracksJson(handle, trimmed, limit)
            val arr = rustTrackArray(res)
            if (arr != null && arr.length() > 0) {
                val byId = HashMap<String, Track>(snapTracks.size)
                snapTracks.forEach { byId[it.id] = it }
                val hit = ArrayList<Track>(arr.length())
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    // 搜索结果每项是 {track, score, match_reason}，按歌手查是直接的曲目
                    val o = item.optJSONObject("track") ?: item
                    val id = o.optString("id").ifBlank { o.opt("id")?.toString().orEmpty() }
                    val existing = byId[id]
                    if (existing != null) hit.add(existing)
                }
                if (hit.isNotEmpty()) return hit
            }
        }
        return PinyinSearch.searchTracks(snapTracks, trimmed).take(limit)
    }

    /** 按歌手查询曲库曲目：优先走 Rust `tf-core` 同源简繁与合唱拆词索引，未命中或无原生库时回退内存过滤。 */
    fun tracksForArtist(artistName: String, artistId: String = ""): List<Track> {
        val snapTracks = _library.value.tracks
        mirrorTracks(JSONObject().put("op", "artist_tracks").put("name", artistName))?.let { return it }
        val handle = ensureRustLibraryHandle()
        if (handle != 0L && artistName.isNotBlank()) {
            val res = TfCoreBridge.tracksByArtistJson(handle, artistName)
            val arr = rustTrackArray(res)
            if (arr != null && arr.length() > 0) {
                val byId = HashMap<String, Track>(snapTracks.size)
                snapTracks.forEach { byId[it.id] = it }
                val hit = ArrayList<Track>(arr.length())
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    // 搜索结果每项是 {track, score, match_reason}，按歌手查是直接的曲目
                    val o = item.optJSONObject("track") ?: item
                    val id = o.optString("id").ifBlank { o.opt("id")?.toString().orEmpty() }
                    val existing = byId[id]
                    if (existing != null) hit.add(existing)
                }
                if (hit.isNotEmpty()) return hit
            }
        }
        return filterTracksForArtist(snapTracks, artistName, artistId)
    }

    @Volatile
    private var mirrorVersion: Long = 0L

    @Volatile
    private var catalogTag: String = ""

    private val _library = MutableStateFlow(LibrarySnapshot())
    override val library: StateFlow<LibrarySnapshot> = _library.asStateFlow()

    @Volatile private var homeAllowed = true
    val canUseHomeControl get() = homeAllowed
    internal val isOffline get() = routeStatusProvider().kind == RouteKind.Offline
    internal val unmeteredLosslessOnly get() = serverConfigProvider().wifiOnlyLosslessDownload
    private val homeGeneration = AtomicLong()
    val liveClient = LiveEventClient(scope = scope) { if (homeAllowed) resolveConnection() else null }
    val liveState: StateFlow<LiveSnapshot> = liveClient.state

    private val _outputTargets = MutableStateFlow(
        listOf(
            OutputTarget(
                id = "local",
                name = "本机",
                subtitle = "Android 手机 · 实时直出",
                kind = OutputKind.Local,
                isOnline = true,
                volume = 1f,
            )
        )
    )
    override val outputTargets: StateFlow<List<OutputTarget>> = _outputTargets.asStateFlow()

    private val _simulation = MutableStateFlow(SandboxSimulationState())
    override val simulation: StateFlow<SandboxSimulationState> = _simulation.asStateFlow()

    private val _playHistory = MutableStateFlow<List<PlayHistoryEntry>>(emptyList())
    override val playHistory: StateFlow<List<PlayHistoryEntry>> = _playHistory.asStateFlow()

    /** 每次异步回填歌词、热评或榜单缓存后递增，驱动订阅方重组。 */
    private val _dataRevision = MutableStateFlow(0)
    val dataRevision: StateFlow<Int> = _dataRevision.asStateFlow()

    private val syncMutex = Mutex()
    private val syncGeneration = AtomicLong(0L)
    internal data class Words(val lines: List<LyricLine>, val from: String, val choice: String, val origin: String)
    private val lyricsCache = ConcurrentHashMap<String, Words>()
    private val failedLyrics = ConcurrentHashMap.newKeySet<String>()
    private val failedOffsets = ConcurrentHashMap.newKeySet<String>()
    internal fun words(id: String) = lyricsCache[id]
    internal fun lyricsFailed(id: String) = id in failedLyrics
    internal fun offsetFailed(id: String) = id in failedOffsets
    internal fun retryLyrics(id: String) {
        failedLyrics.remove(id)
        getLyrics(id)
        _dataRevision.update { it + 1 }
    }
    private val lyricOffsetsCache = ConcurrentHashMap<String, Long>()
    private val commentsStore = CommentsCacheStore()
    private val chartsCache = ConcurrentHashMap<String, List<ChartBoard>>()
    private val searchCache = ConcurrentHashMap<String, List<Track>>()
    // 写入前发出的目录请求不能在创建、改名或删除成功后把旧清单盖回来。
    private val playlistRevision = AtomicLong()
    private val playlistTracksCache = ConcurrentHashMap<String, List<Track>>()
    private val stalePlaylists = ConcurrentHashMap.newKeySet<String>()
    private val playlistEntryRefMap = ConcurrentHashMap<String, String>()
    private val inflightLyrics = ConcurrentHashMap<String, Any>()
    private val inflightCharts = ConcurrentHashMap.newKeySet<String>()

    private fun encodePathSegment(raw: String): String =
        java.net.URLEncoder.encode(raw, "UTF-8").replace("+", "%20")

    fun rememberPlaylistEntryRef(playlistId: String, trackId: String, ref: String) {
        if (ref.isNotBlank()) {
            playlistEntryRefMap["$playlistId|$trackId"] = ref
        }
    }

    private fun playlistKeys(ids: Collection<String>): Set<String> {
        val keys = ids.filterTo(mutableSetOf()) { it.isNotBlank() }
        if (keys.isEmpty()) return emptySet()
        _library.value.playlists.forEach { list ->
            if (list.id in keys && list.guid.isNotBlank()) keys += list.guid
            if (list.guid in keys && list.id.isNotBlank()) keys += list.id
        }
        return keys
    }

    internal fun isPlaylistTracksStale(playlistId: String): Boolean =
        playlistKeys(listOf(playlistId)).any { it in stalePlaylists }

    internal fun clearPlaylistTracksStale(playlistId: String) {
        stalePlaylists.removeAll(playlistKeys(listOf(playlistId)))
    }

    /** 歌单曲目独立存入 playlistTracksCache，绝不污染全局 _library.tracks（防止在线曲/失效曲混入曲库统计与流重写）。 */
    fun cachePlaylistTracks(playlistId: String, tracks: List<Track>, totalCount: Int = tracks.size) {
        val keys = playlistKeys(listOf(playlistId))
        playlistTracksCache[playlistId] = tracks
        keys.forEach { if (it != playlistId) playlistTracksCache.remove(it) }
        stalePlaylists.removeAll(keys)
        _library.update { snap ->
            snap.copy(
                playlists = snap.playlists.map { pl ->
                    if (pl.id == playlistId || pl.guid == playlistId) {
                        pl.copy(
                            trackIds = tracks.map { it.id },
                            trackCount = maxOf(totalCount, tracks.size),
                        )
                    } else pl
                },
            )
        }
    }

    fun getCachedPlaylistTracks(playlistId: String): List<Track> = playlistTracksCache[playlistId].orEmpty()

    /** 标记歌单曲目需向服务端重读：只清内存曲目缓存，不清空也不持久化空 trackIds，断网时可退回现有列表。 */
    internal fun invalidatePlaylistTracks(ids: Set<String>) {
        val keys = playlistKeys(ids)
        if (keys.isEmpty()) return
        playlistRevision.incrementAndGet()
        keys.forEach {
            playlistTracksCache.remove(it)
            stalePlaylists.add(it)
        }
    }

    fun streamRefForTrackId(trackId: String): String =
        if (trackId.toLongOrNull() != null) trackId else "online:${trackId.removePrefix("online:")}"

    fun cachedLyricOffsetMs(trackId: String): Long? = lyricOffsetsCache[trackId]

    fun updateLyricOffsetRemote(trackId: String, offsetMs: Long) {
        lyricOffsetsCache[trackId] = offsetMs
        val numId = trackId.toLongOrNull() ?: return
        scope.launch {
            val result = resolveConnection()?.let { (baseUrl, token) ->
                apiService.updateLyricOffset(baseUrl, token, numId, offsetMs)
            }
            result?.exceptionOrNull()?.let { if (it is kotlinx.coroutines.CancellationException) throw it }
            if (lyricOffsetsCache[trackId] == offsetMs) {
                if (result?.getOrNull() == true) failedOffsets.remove(trackId) else failedOffsets.add(trackId)
                _dataRevision.update { it + 1 }
            }
        }
    }

    // 几万首的镜像要读一会儿，不能挡住启动；同步和写盘都等它读完
    private val mirrorLoad = scope.launch(Dispatchers.IO) { loadMirrorFromDisk() }

    internal suspend fun awaitMirror() = mirrorLoad.join()

    override fun getTrack(trackId: String): Track? {
        return _library.value.tracks.firstOrNull { it.id == trackId }
            ?: (mirrorQuery(JSONObject().put("op", "track").put("id", trackId)) as? JSONObject)?.let(::mirrorTrack)
            ?: onlineFavorites[trackId]
            ?: playlistTracksCache.values.asSequence().flatten().firstOrNull { it.id == trackId }
            ?: searchCache.values.flatten().firstOrNull { it.id == trackId }
            ?: chartsCache.values.flatten().flatMap { it.items }.map { it.track }.firstOrNull { it.id == trackId }
    }

    override fun getLyrics(trackId: String): List<LyricLine> {
        if (_simulation.value.forceInstrumental) return emptyList()
        lyricsCache[trackId]?.let { return it.lines }
        if (trackId in failedLyrics) return emptyList()
        val request = Any()
        if (inflightLyrics.putIfAbsent(trackId, request) == null) {
            scope.launch {
                try {
                    val (baseUrl, token) = checkNotNull(resolveConnection())
                    val numericId = trackId.toLongOrNull()
                    val payload = apiService.getLyrics(
                        baseUrl = baseUrl, token = token, trackId = numericId,
                        onlineKey = if (numericId == null) trackId.removePrefix("online:") else null,
                    ).getOrThrow()
                    val words = parseWords(payload)
                    if (inflightLyrics.remove(trackId, request)) {
                        lyricsCache[trackId] = words
                        lyricOffsetsCache.putIfAbsent(trackId, payload.offsetMs)
                        _dataRevision.update { it + 1 }
                    }
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    if (inflightLyrics.remove(trackId, request)) {
                        failedLyrics.add(trackId)
                        _dataRevision.update { it + 1 }
                    }
                } finally {
                    inflightLyrics.remove(trackId, request)
                }
            }
        }
        return emptyList()
    }

    private fun parseWords(payload: LyricsPayload) = Words(
        LyricsParser.parse(payload.lrc, payload.translation), payload.from, payload.choice, payload.origin,
    )

    /** 切换来源后旧请求即使晚到也不能覆盖用户的选择。 */
    fun replaceLyrics(trackId: String, payload: LyricsPayload) {
        inflightLyrics.remove(trackId)
        failedLyrics.remove(trackId)
        lyricsCache[trackId] = parseWords(payload)
        _dataRevision.update { it + 1 }
    }

    override fun getComments(trackId: String): List<CommentItem> {
        val track = getTrack(trackId)
        return fetchCommentsInternal(
            cacheKey = trackId,
            title = track?.title.orEmpty(),
            artist = track?.artist.orEmpty(),
            onlineKey = if (trackId.toLongOrNull() == null) trackId.removePrefix("online:") else null,
        )
    }

    /** 携带完整曲目元信息读取热评：避免在线搜索/远程音箱曲目不在本地曲库缓存时丢失 title/artist 导致评论为空。 */
    fun getCommentsForTrack(track: Track): List<CommentItem> {
        val onlineKey = if (track.id.toLongOrNull() == null || !isLibraryTrack(track)) {
            resolveOnlineKeyForTrack(track)
        } else null
        return fetchCommentsInternal(
            cacheKey = track.id,
            title = track.title,
            artist = track.artist,
            onlineKey = onlineKey,
        )
    }

    /** 读取歌曲热评状态：区分加载中、已就绪、暂无热评（含设置关闭）与网络/5xx 失败可重试。 */
    fun getCommentsStateForTrack(track: Track): TalkUiState {
        val onlineKey = if (track.id.toLongOrNull() == null || !isLibraryTrack(track)) {
            resolveOnlineKeyForTrack(track)
        } else null
        val cacheKey = track.id
        commentsStore.stateOf(cacheKey)?.let { return it }
        if (track.title.isBlank() && onlineKey.isNullOrBlank()) {
            return TalkUiState(status = TalkLoadStatus.Empty, items = emptyList(), off = false)
        }
        if (resolveConnection() == null) return TalkUiState(status = TalkLoadStatus.Failed)
        fetchCommentsInternal(
            cacheKey = cacheKey,
            title = track.title,
            artist = track.artist,
            onlineKey = onlineKey,
        )
        return TalkUiState(status = TalkLoadStatus.Loading)
    }

    /** 没取到热评时由用户点一下重新加载。 */
    fun retryCommentsForTrack(track: Track) {
        val onlineKey = if (track.id.toLongOrNull() == null || !isLibraryTrack(track)) {
            resolveOnlineKeyForTrack(track)
        } else null
        if (track.title.isBlank() && onlineKey.isNullOrBlank()) return
        val cacheKey = track.id
        val gen = commentsStore.retry(cacheKey) ?: return
        _dataRevision.update { it + 1 }
        launchCommentsFetch(
            cacheKey = cacheKey,
            gen = gen,
            title = track.title,
            artist = track.artist,
            onlineKey = onlineKey,
        )
    }

    /** 播放页换到别的歌再回来、或重新打开播放页时，把上次没取到的热评再取一次；同一首停着不动时不调用。 */
    fun retryFailedCommentsForPlayer(track: Track) {
        val onlineKey = if (track.id.toLongOrNull() == null || !isLibraryTrack(track)) {
            resolveOnlineKeyForTrack(track)
        } else null
        if (track.title.isBlank() && onlineKey.isNullOrBlank()) return
        val cacheKey = track.id
        if (commentsStore.stateOf(cacheKey)?.status != TalkLoadStatus.Failed) return
        val gen = commentsStore.retry(cacheKey) ?: return
        _dataRevision.update { it + 1 }
        launchCommentsFetch(
            cacheKey = cacheKey,
            gen = gen,
            title = track.title,
            artist = track.artist,
            onlineKey = onlineKey,
        )
    }

    /** 热评设置变更后清空缓存，让播放页与 MV 立刻按最新开关重读。 */
    fun clearCommentsCache() {
        commentsStore.clear()
        _dataRevision.update { it + 1 }
    }

    private fun fetchCommentsInternal(
        cacheKey: String,
        title: String,
        artist: String,
        onlineKey: String?,
    ): List<CommentItem> {
        commentsStore.cachedItems(cacheKey)?.let { return it }
        if (title.isBlank() && onlineKey.isNullOrBlank()) return emptyList()
        val gen = commentsStore.tryBeginFetch(cacheKey) ?: return emptyList()
        launchCommentsFetch(
            cacheKey = cacheKey,
            gen = gen,
            title = title,
            artist = artist,
            onlineKey = onlineKey,
        )
        return emptyList()
    }

    private fun launchCommentsFetch(
        cacheKey: String,
        gen: Long,
        title: String,
        artist: String,
        onlineKey: String?,
    ) {
        scope.launch {
            try {
                val (baseUrl, token) = resolveConnection() ?: run {
                    if (commentsStore.recordFailure(cacheKey, gen, retryable = true)) _dataRevision.update { it + 1 }
                    return@launch
                }
                val res = apiService.getCommentsPage(
                    baseUrl = baseUrl,
                    token = token,
                    title = title,
                    artist = artist,
                    onlineKey = onlineKey,
                )
                val updated = res.fold(
                    onSuccess = { page -> commentsStore.recordSuccess(cacheKey, gen, page) },
                    onFailure = { err ->
                        if (err is kotlinx.coroutines.CancellationException) throw err
                        val status = (err as? com.trackferry.nativeapp.network.HttpStatusException)?.statusCode ?: 0
                        commentsStore.recordFailure(cacheKey, gen, retryable = status == 0 || status >= 500)
                    },
                )
                if (updated) {
                    _dataRevision.update { it + 1 }
                }
            } finally {
                commentsStore.finishFetch(cacheKey, gen)
            }
        }
    }

    override fun getCharts(platform: String): List<ChartBoard> {
        val key = platformKeyForApi(platform)
        chartsCache[platform]?.let { return it }
        chartsCache[key]?.let { return it }
        if (inflightCharts.add(key)) {
            scope.launch {
                try {
                    val (baseUrl, token) = resolveConnection() ?: return@launch
                    val res = apiService.getCharts(
                        baseUrl = baseUrl,
                        token = token,
                        platform = key,
                        qualityKey = activeQualityKey(),
                    )
                    res.onSuccess { boards ->
                        if (boards.isNotEmpty()) {
                            chartsCache[platform] = boards
                            chartsCache[key] = boards
                            _dataRevision.update { it + 1 }
                        }
                    }
                } finally {
                    inflightCharts.remove(key)
                }
            }
        }
        return emptyList()
    }

    override fun getOnlineSearchResults(query: String): List<Track> {
        val q = query.trim()
        if (q.isEmpty()) return _library.value.tracks.take(8)
        searchCache[q]?.let { return it }
        scope.launch {
            val (baseUrl, token) = resolveConnection() ?: return@launch
            apiService.search(
                baseUrl = baseUrl,
                token = token,
                query = q,
                scope = "online",
                qualityKey = activeQualityKey(),
            ).onSuccess { list ->
                searchCache[q] = list
                _dataRevision.update { it + 1 }
            }
        }
        return searchLocalTracks(q)
    }

    /**
     * 绑定账号、服务器、沙盒和使用模式。重试、批量及先建后加都沿用这次身份。
     * 地址由服务端推送更新，家庭控制在重新确认身份时会短暂关闭，都不算换了身份。
     */
    internal inner class ListSession {
        private val identity = identity()
        private fun identity() = serverConfigProvider().let { listOf(it.deviceToken, it.serverId, it.isSandboxMode, listeningProvider()) }
        fun current() = identity == identity()

        fun checkCurrent() = check(current()) { "服务端或账号已切换，请重新打开" }

        private fun connection(): Pair<String, String> {
            checkCurrent()
            val connection = resolveConnection() ?: error("未连接到 TrackFerry 服务端")
            checkCurrent()
            return connection
        }

        suspend fun request(method: String, path: String, body: JSONObject? = null): JSONObject = withContext(Dispatchers.IO) {
            val (base, token) = connection()
            val response = postAdminJson(base, token, method, path, body)
            checkCurrent()
            response.getOrThrow()
        }

        suspend fun reportOnlineProgress(key: String, play: Long, positionMs: Long): Boolean {
            val (base, token) = connection()
            return apiService.reportOnlineProgress(base, token, key, play, positionMs) && current()
        }

        fun catalogBase(): String = connection().first

        /** 会话里的曲库歌缺少文件格式。按批补齐对应镜像的字段，后续播放仍取当前线路。 */
        suspend fun trackMetadata(ids: List<String>): Map<String, Track> {
            checkCurrent()
            if (ids.isEmpty() || sqliteMirror == 0L) return emptyMap()
            return tracksForPlaylist(ids).associateBy(Track::id).also { checkCurrent() }
        }

        suspend fun downloadPlaylistZip(file: java.io.File) = withContext(Dispatchers.IO) {
            val (base, token) = connection()
            val request = okhttp3.Request.Builder().url("$base/api/client/v1/playlists/export.zip")
                .header("Authorization", "Bearer $token").build()
            val client = apiService.okHttpClient().newBuilder().readTimeout(40, java.util.concurrent.TimeUnit.SECONDS).build()
            client.newCall(request).execute().use { response ->
                checkCurrent()
                if (!response.isSuccessful) {
                    val message = if (response.code == 404) "当前服务端不支持导出全部歌单" else
                        ClientApiService.extractErrorMessage(response.body?.string().orEmpty(), "导出歌单失败")
                    error(message)
                }
                val body = response.body ?: error("没有收到歌单备份")
                check(body.contentType()?.subtype == "zip") { "未收到 ZIP 歌单备份，请检查服务端版本" }
                ensureActive()
                body.byteStream().use { input ->
                    file.outputStream().use { output ->
                        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            ensureActive()
                            checkCurrent()
                            output.write(buffer, 0, n)
                        }
                    }
                }
                check(file.length() > 0L) { "没有收到歌单备份" }
            }
        }

        suspend fun favoriteState(track: Track): FavoriteState {
            val (base, token) = connection()
            val id = if (track.id.toLongOrNull() != null) track.id else resolveOnlineKeyForTrack(track)
            return apiService.favoriteState(base, token, id).also { checkCurrent() }
        }

        suspend fun writeFavorite(track: Track, enabled: Boolean, targets: List<String>): WriteResults = withContext(Dispatchers.IO) {
            favoriteWrites.withLock {
                val (baseUrl, token) = connection()
                val trackId = track.id
                val numericId = trackId.toLongOrNull()
                val key = if (numericId == null) resolveOnlineKeyForTrack(track) else null
                val result = if (enabled) apiService.addFavorite(baseUrl, token, numericId, key, track.title, track.artist, targets)
                    else apiService.removeFavorite(baseUrl, token, numericId, key, targets)
                checkCurrent()
                val reply = result.getOrThrow()
                val favorite = reply.favorite
                syncMutex.withLock {
                    checkCurrent()
                    if (sqliteMirror != 0L && numericId != null) {
                        mirrorCall(sqliteMirror, JSONObject().put("op", "set_favorite").put("id", trackId)
                            .put("enabled", favorite).toString())
                    }
                    if (numericId == null) {
                        if (favorite) onlineFavorites[trackId] = track.copy(isFavorite = true)
                        else onlineFavorites.remove(trackId)
                    }
                    _library.update { snap -> snap.copy(
                        tracks = snap.tracks.map { if (it.id == trackId) it.copy(isFavorite = favorite) else it },
                        catalogRevision = snap.catalogRevision + 1,
                    ) }
                    confirmedFavorites.emit(trackId to favorite)
                    onFavoriteConfirmed(trackId, favorite)
                    persistMirrorAsync()
                }
                reply.results
            }
        }
    }

    override fun toggleFavorite(trackId: String) {
        getTrack(trackId)?.let { setFavorite(it, !it.isFavorite) }
    }

    override fun setFavorite(track: Track, enabled: Boolean) {
        val session = ListSession()
        scope.launch {
            runCatching {
                check(enabled || !session.favoriteState(track).needsChoice) { "请选择要移除的收藏位置" }
                val results = session.writeFavorite(track, enabled, emptyList())
                check(!results.incomplete) { results.targets.joinToString("；") { it.name + " · " + it.detail } }
            }.onFailure { if (session.current()) onWriteError(it.message ?: "收藏未确认，请刷新") }
        }
    }

    /** 批量保留显示顺序和每张歌单的结果。纯听模式单曲要分别调用各歌单的接口。 */
    internal suspend fun addTracksToPlaylists(
        ids: List<String>, tracks: List<Track>, session: ListSession = ListSession(),
        single: Boolean = false, names: Map<String, String> = emptyMap(),
    ): WriteResults {
        require(ids.size in 1..30) { "请选择 1 到 30 张歌单" }
        val body = JSONObject().put("ids", JSONArray(ids))
        val results = if (single) {
            val track = tracks.single()
            val song = JSONObject().apply {
                val numeric = track.id.toLongOrNull()
                if (numeric != null) put("track_id", numeric) else {
                    put("key", resolveOnlineKeyForTrack(track))
                    if (homeAllowed) put("title", track.title).put("artist", track.artist).put("album", track.album)
                }
            }
            if (homeAllowed) {
                WriteResults.playlists(session.request("POST", "/api/lists/playlist-writes", body.put("song", song)), ids)
            } else WriteResults(ids.map { id ->
                val name = names[id] ?: id
                try {
                    val r = session.request("POST", "/api/library/playlists/${encodePathSegment(id)}/tracks", song)
                    WriteTarget(id, name, when {
                        r.optBoolean("queued") -> "queued"
                        r.getBoolean("changed") -> "changed"
                        else -> "unchanged"
                    })
                } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (e: Exception) {
                    session.checkCurrent()
                    WriteTarget(id, name, "failed", e.message ?: "加入歌单失败")
                }
            })
        } else {
            val songs = withContext(Dispatchers.Default) { playlistSongs(tracks) }
            WriteResults.playlists(session.request("POST", "/api/lists/playlist-writes/batch", body.put("songs", songs)), ids)
        }
        session.checkCurrent()
        invalidatePlaylistTracks(results.targets.filter {
            it.status in setOf("changed", "queued") || it.added > 0 || it.queued > 0
        }.mapTo(mutableSetOf()) { it.id })
        scope.launch { if (session.current()) refreshPlaylists() }
        return results
    }

    /** 转存任务按服务端上限分批。一次操作只能写入开始时选定的服务器。 */
    suspend fun acquireTracks(tracks: List<Track>): Result<String> = withContext(Dispatchers.IO) {
        val generation = syncGeneration.get()
        val connection = resolveConnection() ?: return@withContext Result.failure(IllegalStateException("未连接到 TrackFerry 服务端"))
        val pending = tracks.distinctBy { it.id }
        var confirmed = 0
        var existing = 0
        var failed = 0
        try {
            for (chunk in pending.chunked(50)) {
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                check(homeAllowed && generation == syncGeneration.get()) { "服务端或播放模式已切换" }
                val songs = JSONArray()
                for (track in chunk) {
                    val item = JSONObject().put("title", track.title).put("artist", track.artist).put("album", track.album)
                    val key = resolveOnlineKeyForTrack(track)
                    if (key.isNotBlank() && !key.startsWith("name:")) item.put("key", key)
                    songs.put(item)
                }
                val result = postAdminJson(connection.first, connection.second, "POST", "/api/acquire/tasks", JSONObject().put("songs", songs)).getOrThrow()
                val tasks = result.getJSONArray("tasks")
                check(tasks.length() == chunk.size) { "部分任务未确认" }
                for (i in 0 until tasks.length()) when (tasks.getJSONObject(i).optString("status")) {
                    "existed" -> existing++
                    "failed" -> failed++
                }
                confirmed += chunk.size
            }
            Result.success("队列中 ${confirmed - existing - failed} 首，曲库已有 $existing 首，失败 $failed 首")
        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Exception) {
            Result.failure(IllegalStateException("已确认 $confirmed 首，剩余 ${pending.size - confirmed} 首请核对队列后重试。${e.message}"))
        }
    }

    override suspend fun addTrackToPlaylist(playlistId: String, trackId: String) {
        val track = withContext(Dispatchers.IO) { getTrack(trackId) }
        val song = JSONObject().apply {
            val number = trackId.toLongOrNull()
            if (number != null) put("track_id", number)
            else put("key", track?.let(::resolveOnlineKeyForTrack) ?: trackId.removePrefix("online:"))
            track?.let {
                put("title", it.title)
                put("artist", it.artist)
            }
        }
        if (!homeAllowed) {
            song.remove("title")
            song.remove("artist")
            val reply = confirmedWrite("POST", "/api/library/playlists/${encodePathSegment(playlistId)}/tracks", song).getOrThrow()
            if (reply.optBoolean("queued")) {
                invalidatePlaylistTracks(setOf(playlistId))
                onPlaylistQueued(playlistId, track)
            } else if (reply.getBoolean("changed")) {
                val keys = playlistKeys(listOf(playlistId))
                if (track != null) {
                    keys.forEach { key -> playlistTracksCache.computeIfPresent(key) { _, rows -> rows + track } }
                    stalePlaylists.addAll(keys)
                } else {
                    invalidatePlaylistTracks(setOf(playlistId))
                }
                updatePlaylist(playlistId) { it.copy(trackIds = it.trackIds + trackId, trackCount = it.trackCount + 1) }
            }
            return
        }
        val body = JSONObject().put("ids", JSONArray().put(playlistId)).put("song", song)
        val response = confirmedWrite("POST", "/api/lists/playlist-writes", body).getOrThrow()
        val result = TfCoreBridge.writeOutcome(response, listOf(playlistId)) ?: error("未收到歌单写入结果")
        check(result.getString("error").isBlank()) { result.getString("error") }
        if (result.optInt("queued") > 0) {
            invalidatePlaylistTracks(setOf(playlistId))
            onPlaylistQueued(playlistId, track)
            return
        }
        if (result.optInt("changed") > 0) {
            val keys = playlistKeys(listOf(playlistId))
            if (track != null) {
                keys.forEach { key -> playlistTracksCache.computeIfPresent(key) { _, rows -> rows + track } }
                stalePlaylists.addAll(keys)
            } else {
                invalidatePlaylistTracks(setOf(playlistId))
            }
            updatePlaylist(playlistId) { it.copy(trackIds = it.trackIds + trackId, trackCount = it.trackCount + 1) }
        }
    }

    private fun updatePlaylist(id: String, change: (Playlist) -> Playlist) {
        playlistRevision.incrementAndGet()
        _library.update { snapshot ->
            snapshot.copy(playlists = snapshot.playlists.map { if (it.id == id || it.guid == id) change(it) else it })
        }
        persistMirrorAsync()
    }

    override suspend fun removeTrackFromPlaylist(playlistId: String, trackId: String) {
        val ref = playlistEntryRefMap["$playlistId|$trackId"] ?: error("未找到歌单条目标识，请刷新歌单")
        check(removePlaylistEntry(ListSession(), playlistId, ref, trackId)) { "歌单已有变化，请刷新后再试" }
    }

    internal suspend fun removePlaylistEntry(session: ListSession, playlistId: String, ref: String, trackId: String): Boolean {
        require(ref.isNotBlank()) { "未找到歌单条目标识，请刷新歌单" }
        val response = session.request("DELETE", "/api/lists/${encodePathSegment(playlistId)}/items", JSONObject().put("ref", ref))
        session.checkCurrent()
        val changed = response.opt("changed") as? Boolean ?: error("服务器未确认移除结果，请刷新歌单")
        // 条目标识过期时歌还在，本地不能先删
        if (!changed) return false
        playlistEntryRefMap.remove("$playlistId|$trackId", ref)
        invalidatePlaylistTracks(setOf(playlistId))
        updatePlaylist(playlistId) { playlist ->
            val ids = playlist.trackIds.toMutableList()
            val present = ids.remove(trackId)
            playlist.copy(trackIds = ids, trackCount = if (present) (playlist.trackCount - 1).coerceAtLeast(0) else playlist.trackCount)
        }
        return true
    }

    override suspend fun createPlaylist(name: String, description: String): Playlist =
        createPlaylistAt(ListSession(), name, "local")

    internal suspend fun createPlaylistAt(session: ListSession, name: String, source: String): Playlist {
        val trimmed = name.trim()
        require(trimmed.isNotEmpty()) { "请输入歌单名" }
        val response = session.request("POST", "/api/lists", JSONObject().put("name", trimmed).put("source", source))
        session.checkCurrent()
        val guid = response.optString("guid").ifBlank { response.optString("id") }
        check(guid.isNotBlank()) { "新建歌单返回缺少标识" }
        if (!response.has("local")) response.put("local", source == "local")
        if (!response.has("name")) response.put("name", trimmed)
        val playlist = ClientApiService.parsePlaylistObject(response).copy(updatedLabel = "刚刚创建")
        playlistTracksCache.remove(guid)
        playlistTracksCache.remove(playlist.id)
        stalePlaylists.remove(guid)
        stalePlaylists.remove(playlist.id)
        playlistRevision.incrementAndGet()
        _library.update { snap ->
            snap.copy(playlists = listOf(playlist) + snap.playlists.filterNot { it.id == playlist.id || it.guid == guid })
        }
        persistMirrorAsync()
        return playlist
    }

    override suspend fun renamePlaylist(playlistId: String, name: String) {
        val trimmed = name.trim()
        require(trimmed.isNotEmpty()) { "请输入歌单名" }
        val response = ListSession().request("PATCH", "/api/lists/${encodePathSegment(playlistId)}", JSONObject().put("name", trimmed))
        val saved = response.optString("name").ifBlank { trimmed }
        updatePlaylist(playlistId) { it.copy(name = saved, updatedLabel = "刚刚重命名") }
    }

    override suspend fun deletePlaylist(playlistId: String) {
        ListSession().request("DELETE", "/api/lists/${encodePathSegment(playlistId)}")
        playlistRevision.incrementAndGet()
        playlistKeys(listOf(playlistId)).forEach {
            playlistTracksCache.remove(it)
            stalePlaylists.remove(it)
        }
        playlistEntryRefMap.keys.removeAll { it.startsWith("$playlistId|") }
        _library.update { snap ->
            snap.copy(playlists = snap.playlists.filterNot { it.id == playlistId || it.guid == playlistId })
        }
        persistMirrorAsync()
    }

    private suspend fun confirmedWrite(method: String, path: String, body: JSONObject?): Result<JSONObject> =
        withContext(Dispatchers.IO) {
            val generation = syncGeneration.get()
            val (baseUrl, token) = resolveConnection()
                ?: return@withContext Result.failure(IllegalStateException("未连接到 TrackFerry 服务端"))
            postAdminJson(baseUrl, token, method, path, body).mapCatching { response ->
                check(generation == syncGeneration.get()) { "服务端已切换" }
                response
            }
        }

    override suspend fun followNeteasePlaylist(linkOrId: String?, liked: Boolean): Result<NeteasePlaylist> {
        if (!canSettingsProvider()) return Result.failure(IllegalStateException("只有管理员可以添加网易云歌单"))
        val key = if (liked) "liked" else linkOrId?.trim().orEmpty()
        if (key.isEmpty()) return Result.failure(IllegalArgumentException("请输入网易云歌单的分享链接或 ID"))
        val snap = _library.value
        val existing = snap.neteasePlaylists.firstOrNull { (liked && it.liked) || it.id.endsWith(":$key") }
        if (existing != null) return Result.success(existing)
        val body = if (liked) JSONObject().put("liked", true) else JSONObject().put("link", key)
        val response = confirmedWrite("POST", "/api/lists/netease", body).getOrElse { return Result.failure(it) }
        val list = response.optJSONObject("list") ?: response
        val id = list.optString("guid").ifBlank { list.optString("id") }
        if (id.isBlank()) return Result.failure(IllegalStateException("未收到歌单编号"))
        playlistTracksCache.remove(id)
        stalePlaylists.remove(id)
        val created = NeteasePlaylist(
            id = id,
            name = list.optString("name", "网易云歌单"),
            trackCount = list.optInt("trackCount"),
            liked = liked,
            syncedAtMs = list.optLong("synced_ms"),
            artwork = ClientApiService.paletteForSeed(id),
            entries = emptyList(),
            summary = SyncedPlaylistSummary(),
        )
        _library.update { current ->
            current.copy(
                neteasePlaylists = listOf(created) + current.neteasePlaylists.filterNot { it.id == id },
                neteaseAccountPlaylists = current.neteaseAccountPlaylists.map { item ->
                    if ((liked && item.liked) || item.id == key) item.copy(followed = true) else item
                },
            )
        }
        _dataRevision.update { it + 1 }
        return Result.success(created)
    }

    override suspend fun syncNeteasePlaylist(id: String): Result<Unit> {
        if (!canSettingsProvider()) return Result.failure(IllegalStateException("只有管理员可以刷新网易云歌单"))
        val result = confirmedWrite("POST", "/api/lists/${encodePathSegment(id)}/sync", JSONObject()).mapCatching {
            check(it.optString("guid") == id) { "服务端未确认这张歌单" }
            check(it.optString("sync_error").isBlank()) { it.optString("sync_error") }
            it
        }.onSuccess { invalidatePlaylistTracks(setOf(id)) }
        _library.update { current ->
            current.copy(
                neteasePlaylists = current.neteasePlaylists.map { pl ->
                    if (pl.id != id) pl else result.fold(
                        onSuccess = { pl.copy(syncedAtMs = it.optLong("synced_ms", pl.syncedAtMs), trackCount = it.optInt("trackCount", pl.trackCount), syncError = null, entries = emptyList()) },
                        onFailure = { pl.copy(syncError = it.message ?: "同步失败") },
                    )
                }
            )
        }
        return result.map { Unit }
    }

    override suspend fun unfollowNeteasePlaylist(id: String): Result<Unit> {
        confirmedWrite("DELETE", "/api/lists/${encodePathSegment(id)}", null).getOrElse { return Result.failure(it) }
        playlistTracksCache.remove(id)
        stalePlaylists.remove(id)
        val rawKey = id.substringAfterLast(':')
        _library.update { current ->
            current.copy(
                neteasePlaylists = current.neteasePlaylists.filterNot { it.id == id },
                neteaseAccountPlaylists = current.neteaseAccountPlaylists.map { item ->
                    if (item.id == rawKey || (rawKey == "liked" && item.liked)) item.copy(followed = false) else item
                },
            )
        }
        return Result.success(Unit)
    }

    override suspend fun saveChartAsPlaylist(platform: String, chartKey: String): Playlist? {
        val boards = getCharts(platform)
        val board = boards.firstOrNull { it.key == chartKey || it.boardName == chartKey } ?: boards.firstOrNull()
        val tracks = board?.items?.map { it.track }.orEmpty()
        val platKey = platformKeyForApi(platform)
        val cKey = board?.key?.ifBlank { chartKey } ?: chartKey
        val result = confirmedWrite("POST", "/api/charts/${encodePathSegment(platKey)}/${encodePathSegment(cKey)}/save", JSONObject()).getOrNull() ?: return null
        val saved = result.optJSONObject("list") ?: result
        val savedId = saved.optString("guid").ifBlank { saved.optString("id") }.ifBlank { return null }
        val playlist = Playlist(
            id = savedId,
            guid = savedId,
            name = saved.optString("name", "${board?.platform ?: platform} · ${board?.boardName ?: chartKey}"),
            description = "来自榜单收藏（${tracks.size} 首）",
            trackIds = tracks.map { it.id },
            artwork = tracks.firstOrNull()?.artwork ?: ClientApiService.paletteForSeed(savedId),
            updatedLabel = "刚刚转存",
            trackCount = saved.optInt("trackCount", tracks.size),
        )
        playlistRevision.incrementAndGet()
        if (tracks.isNotEmpty()) {
            playlistTracksCache[savedId] = tracks
            clearPlaylistTracksStale(savedId)
        } else {
            playlistTracksCache.remove(savedId)
            stalePlaylists.add(savedId)
        }
        _library.update { snap ->
            snap.copy(
                playlists = listOf(playlist) + snap.playlists.filterNot { it.id == savedId || it.guid == savedId },
            )
        }
        persistMirrorAsync()
        return playlist
    }

    private fun postAdminJson(baseUrl: String, token: String, method: String, path: String, body: JSONObject?): Result<JSONObject> {
        return runCatching {
            val media = "application/json; charset=utf-8".toMediaType()
            val sleepTimer = path.startsWith("/api/devices/") && path.endsWith("/sleep-timer")
            val reqBody = body?.toString()?.toRequestBody(media)?.let { payload ->
                // 也禁止 OkHttp 按 503 Retry-After 自动重放改时或取消。
                if (sleepTimer) payload.oneShot() else payload
            }
            val builder = okhttp3.Request.Builder()
                .url("${baseUrl.trimEnd('/')}$path")
                .header("Authorization", "Bearer $token")
                .header("X-Requested-With", "trackferry")
            when (method.uppercase()) {
                "POST" -> builder.post(reqBody ?: "{}".toRequestBody(media))
                "PATCH" -> builder.patch(reqBody ?: "{}".toRequestBody(media))
                "PUT" -> builder.put(reqBody ?: "{}".toRequestBody(media))
                "DELETE" -> if (reqBody != null) builder.delete(reqBody) else builder.delete()
                else -> builder.get()
            }
            val client = apiService.okHttpClient()
            val timeout = when {
                path == "/api/lists/playlist-writes/batch" -> 105L
                body?.optBoolean("wait_for_confirmation") == true || path.substringBefore('?').endsWith("/handoff") -> 30L
                path.endsWith("/sync") || path == "/api/lists/netease" -> 65L
                else -> 0L
            }
            val transport = when {
                sleepTimer -> client.newBuilder().followRedirects(false).retryOnConnectionFailure(false).build()
                timeout > 0 -> client.newBuilder().readTimeout(timeout, java.util.concurrent.TimeUnit.SECONDS)
                    .callTimeout(timeout + 5, java.util.concurrent.TimeUnit.SECONDS).build()
                else -> client
            }
            transport.newCall(builder.build()).execute().use { resp ->
                val text = resp.body?.string().orEmpty().trim()
                if (sleepTimer) return@use parseSpeakerTimerReply(resp.code, text, resp.header("Content-Type"))
                if (!resp.isSuccessful) throw com.trackferry.nativeapp.network.AdminApiException(
                    resp.code, com.trackferry.nativeapp.network.parseAdminApiException(resp.code, text).errorCode,
                    ClientApiService.extractErrorMessage(text, "HTTP ${resp.code}"),
                )
                if (text.isBlank()) JSONObject() else JSONObject(text)
            }
        }
    }

    override fun recordPlayHistory(track: Track, outputName: String) {
        val entry = PlayHistoryEntry(
            id = "hist-${System.currentTimeMillis()}-${abs(track.id.hashCode()) % 1000}",
            trackId = track.id,
            title = track.title,
            artist = track.artist,
            album = track.album,
            sourceLabel = track.sourcePlatform,
            outputName = outputName.ifBlank { "本机" },
            playedAtMs = System.currentTimeMillis(),
            artwork = track.artwork,
        )
        _playHistory.update { list ->
            (listOf(entry) + list.filterNot { it.trackId == track.id && (entry.playedAtMs - it.playedAtMs) < 30_000L })
                .take(100)
        }
        persistMirrorAsync()
    }

    /** 切服或退出登录时清空全部内存缓存与磁盘镜像，彻底防止跨服串数据。 */
    @Synchronized
    fun clearLocalMirrorAndCaches() {
        syncGeneration.incrementAndGet()
        audioCacheManagerProvider()?.preloads?.clear()
        offlineDownloads.cancel(reset = true)
        audioCacheManagerProvider()?.cancelDownloads()
        mirrorVersion = 0L
        catalogTag = ""
        lyricsCache.clear()
        failedLyrics.clear()
        failedOffsets.clear()
        lyricOffsetsCache.clear()
        commentsStore.clear()
        chartsCache.clear()
        searchCache.clear()
        playlistTracksCache.clear()
        stalePlaylists.clear()
        onlineFavorites.clear()
        playlistEntryRefMap.clear()
        inflightLyrics.clear()
        inflightCharts.clear()
        _library.value = LibrarySnapshot(cacheUsedMb = audioCacheManagerProvider()?.cacheStats?.value?.usedMb ?: 0)
        _playHistory.value = emptyList()
        _outputTargets.value = listOf(
            OutputTarget(
                id = "local",
                name = "本机",
                subtitle = "Android 手机 · 实时直出",
                kind = OutputKind.Local,
                isOnline = true,
                volume = 1f,
            )
        )
        _dataRevision.update { it + 1 }
        openedArtists.clear()
        runCatching {
            mirrorAccess.write {
                if (sqliteMirror != 0L) {
                    TfCoreBridge.closeMirror(sqliteMirror)
                    sqliteMirror = 0L
                }
                if (rustDbHandle != 0L) {
                    TfCoreBridge.closeLibrary(rustDbHandle)
                    rustDbHandle = 0L
                }
                if (rustDbFile.exists()) rustDbFile.delete()
                File(rustDbFile.absolutePath + "-wal").takeIf { it.exists() }?.delete()
                File(rustDbFile.absolutePath + "-shm").takeIf { it.exists() }?.delete()
            }
        }
        runCatching { if (mirrorFile.exists()) mirrorFile.delete() }
        runCatching { if (libraryStateFile.exists()) libraryStateFile.delete() }
    }

    internal var downloadCodec: () -> String = { "" }
    internal val offlineDownloads = OfflineDownloads(scope, ::downloadOne)

    internal suspend fun queueDownloads(tracks: List<Track>, session: ListSession): Int = withContext(Dispatchers.IO) {
        val cache = checkNotNull(audioCacheManagerProvider()) { "本机下载不可用" }
        check(resolveConnection() != null) { "当前离线，连接后可下载" }
        val pinned = cache.getPinnedTrackIds()
        val allowed = tracks.filter(Track::downloadable)
        check(allowed.isNotEmpty()) { "只能下载可播放的曲库歌曲" }
        synchronized(this@NetworkRepository) {
            session.checkCurrent()
            check(!serverConfigProvider().isSandboxMode) { "演示模式不能下载" }
            offlineDownloads.enqueue(allowed, pinned)
        }
    }

    internal fun refreshDownloads() {
        val generation = syncGeneration.get()
        val cache = audioCacheManagerProvider() ?: return
        val pinned = cache.getPinnedTrackIds()
        _library.update { snapshot ->
            if (generation != syncGeneration.get()) return@update snapshot
            snapshot.copy(downloadedTrackIds = pinned, cacheUsedMb = cache.cacheStats.value.usedMb,
                tracks = snapshot.tracks.map { it.copy(isOfflineCached = it.id in pinned) })
        }
    }

    private suspend fun downloadOne(track: Track) {
        val owner = ListSession()
        val generation = syncGeneration.get()
        val cache = checkNotNull(audioCacheManagerProvider()) { "本机下载不可用" }
        val id = track.id
        val song = getTrack(id) ?: track
        check(song.downloadable && track.downloadable && song.id == id) { "只能下载可播放的曲库歌曲" }
        val (base, auth) = resolveConnection() ?: error("网络不可用，连接后重试")
        val audio = checkNotNull(libraryAudio(song, activeQualityKey(), downloadCodec())) { "歌曲来源不支持离线保存" }
        val url = apiService.downloadUrl(base, id, audio.quality, song.title, song.artist)
        owner.checkCurrent()
        cache.downloadTrack(id, audio.url(url).toString(), audio.quality, isPinned = true, authToken = auth,
            wifiOnlyLossless = unmeteredLosslessOnly, stillCurrent = { owner.current() && generation == syncGeneration.get() })
            .getOrThrow()
        owner.checkCurrent()
        updateDownload(id, true, generation)
    }

    private fun updateDownload(id: String, pinned: Boolean, generation: Long) {
        val cache = audioCacheManagerProvider() ?: return
        _library.update { snap ->
            if (generation != syncGeneration.get()) return@update snap
            snap.copy(
                downloadedTrackIds = if (pinned) snap.downloadedTrackIds + id else snap.downloadedTrackIds - id,
                tracks = snap.tracks.map { if (it.id == id) it.copy(isOfflineCached = pinned) else it },
                cacheUsedMb = cache.cacheStats.value.usedMb,
            )
        }
        if (generation == syncGeneration.get() && offlineDownloads.state.value.waiting == 0) persistMirrorAsync()
    }

    internal fun removeDownload(id: String) {
        val session = ListSession()
        val generation = syncGeneration.get()
        scope.launch(Dispatchers.IO) {
            synchronized(this@NetworkRepository) {
                if (!session.current() || generation != syncGeneration.get()) return@launch
                offlineDownloads.cancel(id)
                audioCacheManagerProvider()?.removeTrack(id)
                updateDownload(id, false, generation)
            }
        }
    }

    override fun toggleDownload(trackId: String) {
        if (trackId in _library.value.downloadedTrackIds) return removeDownload(trackId)
        val session = ListSession()
        scope.launch(Dispatchers.IO) {
            try {
                val track = checkNotNull(getTrack(trackId)) { "这首歌已不在曲库里" }
                queueDownloads(listOf(track), session)
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { if (session.current()) onWriteError(e.message ?: "下载失败") }
        }
    }

    suspend fun reportPlaylistProgress(
        playlistId: String,
        track: Track,
        positionMs: Long,
        finished: Boolean,
        sessionMs: Long,
    ): Result<Boolean> {
        val (baseUrl, token) = resolveConnection()
            ?: return Result.failure(IllegalStateException("未连接到服务端"))
        val numId = track.id.toLongOrNull()?.takeIf { it > 0L }
        val onlineKey = if (numId == null) {
            track.id.removePrefix("online:").let { raw ->
                if (raw.contains(':')) raw else "${track.sourceKey.ifBlank { "online" }}:$raw"
            }
        } else null
        return apiService.reportPlaylistProgress(
            baseUrl = baseUrl,
            token = token,
            playlistId = playlistId,
            trackId = numId,
            onlineKey = onlineKey,
            positionMs = positionMs,
            finished = finished,
            sessionMs = sessionMs,
            sampledMs = System.currentTimeMillis(),
        )
    }

    override fun updateSimulation(transform: (SandboxSimulationState) -> SandboxSimulationState) {
        _simulation.update(transform)
    }

    /** 选路时就记下是哪次登录，排队期间重新登录了就交给新账号自己同步。 */
    internal fun syncAfterRoute() {
        val gen = syncGeneration.get()
        scope.launch { syncLibrary(gen) }
    }

    override suspend fun syncLibrary(): Result<Int> = syncLibrary(syncGeneration.get())

    private suspend fun syncLibrary(gen: Long): Result<Int> {
        // 歌单列表独立并发拉取，不阻塞在几万首曲目的同步锁里，进曲库秒显飞牛/远程/本地歌单
        scope.launch { if (gen == syncGeneration.get()) refreshPlaylists() }
        return syncMutex.withLock {
            mirrorLoad.join()
            if (gen != syncGeneration.get()) return@withLock Result.success(0)
            _library.update { if (gen == syncGeneration.get()) it.copy(isSyncing = true) else it }
            var error: String? = null
            try {
                // 几万首的合并不能占着主线程
                withContext(Dispatchers.Default) { syncLibraryPages(gen) }
                    .onFailure { error = it.message ?: "同步曲库失败" }
            } finally {
                _library.update { if (gen == syncGeneration.get()) it.copy(isSyncing = false, syncError = error) else it }
            }
        }
    }

    /** 独立拉取全部来源歌单（飞牛音乐、Navidrome、Jellyfin、Emby、本地），不等待曲库全量分页同步。 */
    suspend fun refreshPlaylists(): Result<List<Playlist>> = withContext(Dispatchers.IO) {
        val gen = syncGeneration.get()
        val revision = playlistRevision.get()
        val (baseUrl, token) = resolveConnection()
            ?: return@withContext Result.failure(IllegalStateException("未连接到 TrackFerry 服务端"))
        postAdminJson(baseUrl, token, "GET", "/api/library/playlists?source=all", null).map { res ->
            val allPlaylists = ClientApiService.parsePlaylistsJson(res.toString(), baseUrl)
            android.util.Log.i("TfCore", "歌单已刷新：count=${allPlaylists.size}，rawKeys=${res.names()}")
            val unavailable = res.optJSONArray("unavailable")?.let { items ->
                (0 until items.length()).mapNotNull { items.optJSONObject(it)?.optString("name")?.takeIf(String::isNotBlank) }
            }.orEmpty()
            if (gen == syncGeneration.get() && revision == playlistRevision.get() && res.optJSONArray("playlists") != null) {
                val sources = ClientApiService.playlistSources(res)
                if (allPlaylists.isEmpty() && unavailable.isNotEmpty()) {
                    _library.update { cur ->
                        if (gen != syncGeneration.get() || revision != playlistRevision.get()) cur
                        else cur.copy(playlistSources = sources, unavailablePlaylists = unavailable)
                    }
                    return@map allPlaylists
                }
                val prevById = _library.value.playlists.associateBy { it.id }
                val mergedPls = allPlaylists.map { pl ->
                    val prev = prevById[pl.id] ?: prevById[pl.guid]
                    if (pl.trackIds.isEmpty() && prev != null && prev.trackIds.isNotEmpty()) {
                        pl.copy(trackIds = prev.trackIds)
                    } else pl
                }
                _library.update { cur ->
                    if (gen != syncGeneration.get() || revision != playlistRevision.get()) cur
                    else cur.copy(playlists = mergedPls, playlistSources = sources, unavailablePlaylists = unavailable)
                }
                val handle = ensureRustLibraryHandle()
                val plArr = res.optJSONArray("playlists")
                if (handle != 0L && plArr != null) {
                    TfCoreBridge.replacePlaylistsJson(handle, plArr.toString())
                }
                persistMirrorAsync()
            }
            allPlaylists
        }.onFailure { err ->
            android.util.Log.w("TfCore", "歌单刷新失败：${err.message}")
        }
    }

    private suspend fun syncLibraryPages(gen: Long): Result<Int> {
        val cfg = serverConfigProvider()
        val token = cfg.deviceToken
        if (token.isBlank()) {
            return Result.failure(IllegalStateException("尚未登录或配对，缺少设备令牌"))
        }
        // 离线手动同步只自行探测一次。应用选出线路后，每页和重试都跟随当前地址，保留原游标。
        val initial = routeStatusProvider()
        var probed = if (initial.baseUrlFor(cfg) == null) routeSelector.selectRoute(cfg, isOnWifiProvider()).first else null
        val serverId = probed?.serverId ?: initial.serverId
        fun pageBase(): String? {
            val now = serverConfigProvider()
            if (gen != syncGeneration.get() || now.deviceToken != token || now.serverId != cfg.serverId) return null
            val active = routeStatusProvider()
            if (active != initial) probed = null
            return (probed ?: active).takeIf { it.serverId == serverId }?.baseUrlFor(now)
        }
        val firstBase = pageBase()
            ?: return Result.failure(IllegalStateException("服务端地址不可达，已保持本地曲库镜像"))
        val handle = ensureSqliteMirror()
        if (handle != 0L) return syncSqlitePages(handle, gen, token, ::pageBase)

        val qualityKey = activeQualityKey()
        var cursor = 0L
        var currentSince = mirrorVersion
        var isFull = false
        val accumulatedTracks = mutableListOf<Track>()
        val deletedTrackIds = mutableSetOf<String>()
        val deletedPlaylistIds = mutableSetOf<String>()
        var catalog: LibrarySyncPayload? = null
        var latestPlaylists: List<Playlist> = emptyList()
        var newestVersion = mirrorVersion
        var completedAllPages = false

        suspend fun fetchPage(): Result<LibrarySyncPayload> {
            val base = pageBase() ?: return Result.failure(IllegalStateException("未连接到 TrackFerry 服务端"))
            return apiService.syncLibrary(base, token, since = currentSince, limit = 1000, cursor = cursor,
                qualityKey = qualityKey, catalogTag = catalogTag)
        }

        // 单页 1000 首，安全上限 200 页（支持 20 万首大型曲库），消除原 4000 首截断丢曲
        for (page in 0 until 200) {
            if (gen != syncGeneration.get()) return Result.success(0)
            var res = fetchPage()
            // 大曲库要取几十页，偶尔一页失败不该让整次同步作废
            for (retry in 1..2) {
                if (res.isSuccess || gen != syncGeneration.get()) break
                delay(retry * 1_000L)
                res = fetchPage()
            }
            val payload = res.getOrElse { return Result.failure(it) }
            if (gen != syncGeneration.get()) return Result.success(0)
            if (page > 0 && (payload.fullSync != isFull || isFull && payload.version != newestVersion)) {
                return Result.failure(IllegalStateException("同步期间曲库已更新，请重新同步"))
            }
            if (payload.hasMore && (if (payload.fullSync) payload.nextCursor <= cursor else payload.version <= currentSince)) {
                return Result.failure(IllegalStateException("曲库分页未推进，请重新同步"))
            }
            if (payload.rawJson.isNotBlank()) {
                val handle = ensureRustLibraryHandle()
                if (handle != 0L) {
                    TfCoreBridge.applySyncPageJson(handle, payload.rawJson, page == 0)
                }
            }
            if (page == 0 && payload.fullSync) {
                isFull = true
            }
            accumulatedTracks.addAll(payload.tracks)
            deletedTrackIds.addAll(payload.deletedTrackIds)
            deletedPlaylistIds.addAll(payload.deletedPlaylistIds)
            if (payload.catalogTag.isNotBlank()) catalog = payload
            if (payload.playlists.isNotEmpty()) latestPlaylists = payload.playlists
            newestVersion = payload.version
            if (!payload.hasMore) {
                completedAllPages = true
                break
            }
            if (isFull) cursor = payload.nextCursor else currentSince = payload.version
        }

        if (gen != syncGeneration.get()) return Result.success(0)
        if (!completedAllPages) return Result.failure(IllegalStateException("曲库分页尚未完成，已保留原镜像"))

        val currentSnap = _library.value
        val cacheMgr = audioCacheManagerProvider()
        val downloaded = cacheMgr?.getPinnedTrackIds() ?: currentSnap.downloadedTrackIds
        val mergedTrackMap = linkedMapOf<String, Track>()
        if (!isFull) {
            currentSnap.tracks.forEach { mergedTrackMap[it.id] = it }
        }
        accumulatedTracks.forEach { t ->
            mergedTrackMap[t.id] = t.copy(isOfflineCached = t.id in downloaded)
        }
        deletedTrackIds.forEach { mergedTrackMap.remove(it) }

        val baseUrl = pageBase() ?: firstBase
        val mergedTracks = mergedTrackMap.values.map { t ->
            if (t.sourceKey == "missing") {
                t.copy(streamUrl = null)
            } else {
                val streamRef = streamRefForTrackId(t.id)
                val stream = apiService.streamUrl(baseUrl, streamRef, qualityKey, t.title, t.artist)
                t.copy(streamUrl = stream)
            }
        }

        // 专辑和歌手由服务端归好类，这里直接换上；标记没变时清单为空，沿用手里的
        val fresh = catalog?.takeIf { it.catalogTag != catalogTag }
        val mergedAlbums = fillAlbumTracks(fresh?.albums ?: currentSnap.albums, mergedTracks)
        val mergedArtists = fresh?.artists ?: currentSnap.artists

        val playlistMap = linkedMapOf<String, Playlist>()
        if (!isFull) {
            currentSnap.playlists.forEach { playlistMap[it.id] = it }
        }
        latestPlaylists.forEach { pl ->
            val prev = playlistMap[pl.id]
            playlistMap[pl.id] = if (pl.trackIds.isEmpty() && prev != null) {
                pl.copy(trackIds = prev.trackIds)
            } else pl
        }
        deletedPlaylistIds.forEach { playlistMap.remove(it) }

        if (gen != syncGeneration.get()) return Result.success(0)

        mirrorVersion = newestVersion
        catalog?.let { catalogTag = it.catalogTag }
        _library.value = currentSnap.copy(
            tracks = mergedTracks,
            albums = mergedAlbums,
            artists = mergedArtists,
            playlists = playlistMap.values.toList(),
            downloadedTrackIds = downloaded,
            cacheUsedMb = cacheMgr?.cacheStats?.value?.usedMb ?: currentSnap.cacheUsedMb,
        )
        saveMirrorToDisk()

        pageBase()?.let { refreshLibrarySideData(gen, it, token) }
        return Result.success(mergedTracks.size)
    }

    private suspend fun syncSqlitePages(handle: Long, gen: Long, token: String, pageBase: () -> String?): Result<Int> {
        var begun = false
        return try {
            var next = mirrorResult(handle, """{"op":"begin"}""") as JSONObject
            begun = true
            suspend fun fetchPage(): Result<String> {
                val base = pageBase() ?: return Result.failure(IllegalStateException("未连接到 TrackFerry 服务端"))
                return apiService.syncLibraryRaw(base, token, next.optLong("since"), 1000,
                    next.optLong("cursor"), next.optString("catalog_tag"))
            }
            while (true) {
                if (gen != syncGeneration.get()) return Result.success(0)
                var response = fetchPage()
                var failedAttempts = 0
                while (response.isFailure && gen == syncGeneration.get()) {
                    failedAttempts++
                    val retryDelay = (TfCoreBridge.clientPolicy("library_retry") {
                        put("failed_attempts", failedAttempts)
                    } as? Number)?.toLong() ?: if (failedAttempts <= 2) 250L * failedAttempts else -1L
                    if (retryDelay < 0) break
                    delay(retryDelay)
                    if (gen != syncGeneration.get()) return Result.success(0)
                    response = fetchPage()
                }
                if (gen != syncGeneration.get()) return Result.success(0)
                val raw = response.getOrThrow()
                next = mirrorResult(handle, """{"op":"apply","page":$raw}""") as? JSONObject ?: break
            }
            if (gen != syncGeneration.get()) return Result.success(0)
            val stats = mirrorResult(handle, """{"op":"commit"}""") as JSONObject
            begun = false
            if (gen != syncGeneration.get()) return Result.success(0)
            publishMirror(stats)
            saveMirrorToDisk()
            scope.launch { pageBase()?.let { refreshLibrarySideData(gen, it, token) } }
            Result.success(stats.optInt("track_count"))
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Result.failure(error)
        } finally {
            if (begun) mirrorCall(handle, """{"op":"abort"}""")
        }
    }

    /** 只重读关注的网易云歌单。 */
    internal suspend fun refreshNeteasePlaylists(): Result<Unit> = withContext(Dispatchers.IO) {
        val gen = syncGeneration.get()
        val (baseUrl, token) = resolveConnection()
            ?: return@withContext Result.failure(IllegalStateException("未连接到 TrackFerry 服务端"))
        readNeteasePlaylists(baseUrl, token) { gen == syncGeneration.get() }
    }

    private suspend fun readNeteasePlaylists(baseUrl: String, token: String, current: () -> Boolean): Result<Unit> {
        return postAdminJson(baseUrl, token, "GET", "/api/lists/netease", null).map { res ->
            if (!current()) return@map
            val linkedFlag = if (res.has("linked")) res.optBoolean("linked", false) else null
            val arr = res.optJSONArray("lists") ?: res.optJSONArray("playlists") ?: res.optJSONArray("items")
            val parsed: List<NeteasePlaylist>? = if (arr != null) {
                buildList {
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        val id = o.optString("guid").ifBlank { o.optString("id") }.ifBlank { continue }
                        val name = o.optString("name", "网易云歌单")
                        val cov = o.optString("coverId").ifBlank { o.optString("cover") }
                        add(
                            NeteasePlaylist(
                                id = id,
                                name = name,
                                trackCount = o.optInt("trackCount", o.optInt("tracks", 0)),
                                liked = o.optBoolean("liked", false),
                                syncedAtMs = o.optLong("synced_ms", 0L),
                                syncError = o.optString("sync_error").ifBlank { null },
                                coverUrl = if (cov.isNotBlank()) apiService.coverUrl(baseUrl, cov) else null,
                                artwork = ClientApiService.paletteForSeed(id + name),
                            ),
                        )
                    }
                }
            } else null
            _library.update { cur ->
                cur.copy(
                    neteaseLinked = linkedFlag ?: cur.neteaseLinked,
                    neteasePlaylists = parsed ?: cur.neteasePlaylists,
                    neteaseAccountPlaylists = if (linkedFlag == false) emptyList() else cur.neteaseAccountPlaylists,
                )
            }
        }
    }

    private suspend fun refreshLibrarySideData(gen: Long, baseUrl: String, token: String) {
        // 顺带刷新可接力输出设备、在线音源元信息（含 Subsonic 名称/角标）与网易云关注歌单，失败不影响曲库同步结果
        val epoch = homeGeneration.get()
        fun current() = homeAllowed && epoch == homeGeneration.get() && gen == syncGeneration.get()
        if (current()) {
            liveClient.ensureRunning()
        } else {
            return
        }
        apiService.getOutputs(baseUrl, token).onSuccess { targets ->
            publishOutputs(epoch, targets)
        }
        if (!current()) return
        postAdminJson(baseUrl, token, "GET", "/api/sources", null).onSuccess { res ->
            if (current()) {
                SourceCatalog.learnFromSourcesJson(res.optJSONArray("sources"), whole = true)
            }
        }
        // 拉取完整歌单列表（含飞牛音乐、Navidrome、Jellyfin、Emby 与本地歌单），解决 /api/client/v1/library/sync 仅返回部分本地歌单的问题
        if (!current()) return
        refreshPlaylists()
        if (!current()) return
        readNeteasePlaylists(baseUrl, token, ::current)
        if (!current()) return
        postAdminJson(baseUrl, token, "GET", "/api/lists/netease/mine", null).onSuccess { res ->
            if (!current()) return@onSuccess
            val arr = res.optJSONArray("lists") ?: res.optJSONArray("playlists") ?: res.optJSONArray("items")
            val followedIds = _library.value.neteasePlaylists.map { it.id.substringAfterLast(':') }.toSet()
            val hasLiked = _library.value.neteasePlaylists.any { it.liked }
            val parsed: List<com.trackferry.nativeapp.model.NeteaseAccountPlaylist> = if (arr != null) {
                buildList {
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        val id = o.optString("id").ifBlank { o.optString("guid") }.ifBlank { continue }
                        val name = o.optString("name", "网易云歌单")
                        val liked = o.optBoolean("liked", false)
                        val cov = o.optString("cover").ifBlank { o.optString("coverId") }
                        val followedVal = o.opt("followed")
                        val isFollowed = when (followedVal) {
                            is Boolean -> followedVal
                            is String -> followedVal.isNotBlank()
                            else -> false
                        } || id in followedIds || (liked && hasLiked)
                        add(
                            com.trackferry.nativeapp.model.NeteaseAccountPlaylist(
                                id = id,
                                name = name,
                                count = o.optInt("count", o.optInt("trackCount", 0)),
                                liked = liked,
                                mine = o.optBoolean("mine", true),
                                owner = o.optString("owner", ""),
                                followed = isFollowed,
                                coverUrl = if (cov.isNotBlank()) apiService.coverUrl(baseUrl, cov) else null,
                                artwork = ClientApiService.paletteForSeed("ne-acc-$id-$name"),
                            ),
                        )
                    }
                }
            } else emptyList()
            _library.update { cur -> cur.copy(neteaseLinked = true, neteaseAccountPlaylists = parsed) }
        }

    }

    @Synchronized
    private fun publishOutputs(epoch: Long, targets: List<OutputTarget>) {
        if (homeAllowed && epoch == homeGeneration.get() && targets.isNotEmpty()) _outputTargets.value = targets
    }

    @Synchronized
    fun setHomeControlAllowed(allowed: Boolean) {
        if (homeAllowed == allowed) return
        homeAllowed = allowed
        homeGeneration.incrementAndGet()
        if (!allowed) {
            liveClient.stop()
            _outputTargets.update { targets -> targets.filter { it.kind == OutputKind.Local } }
        }
    }

    fun resumeHomeControl() {
        val (base, token) = resolveConnection() ?: return
        val generation = syncGeneration.get()
        scope.launch { refreshLibrarySideData(generation, base, token) }
    }

    override suspend fun loginWithPassword(
        baseUrl: String,
        password: String,
        deviceName: String,
        username: String?,
    ): AuthResult {
        val generation = syncGeneration.get()
        val result = apiService.loginWithPassword(baseUrl, password, deviceName, username = username)
        if (result.ok && result.token.isNotBlank() && generation == syncGeneration.get()) {
            applyAuthCredentials(
                baseUrl = baseUrl,
                token = result.token,
                deviceId = result.deviceId,
                serverId = result.serverId,
                serverName = result.serverName,
            )
        }
        return result
    }

    override suspend fun startPairing(baseUrl: String, deviceName: String): PairingSession {
        return apiService.startPairing(baseUrl, deviceName)
    }

    override suspend fun pollPairing(baseUrl: String, pairId: String): PairingSession {
        val generation = syncGeneration.get()
        val session = apiService.pollPairing(baseUrl, pairId)
        if (session.status == "approved" && session.token.isNotBlank() && generation == syncGeneration.get()) {
            applyAuthCredentials(
                baseUrl = baseUrl,
                token = session.token,
                deviceId = session.deviceId,
                serverId = session.serverId,
                serverName = "",
            )
            scope.launch { syncLibrary() }
        }
        return session
    }

    /** 主动刷新可接力输出设备列表（打开「看哪台音箱」或「切换输出」前调用）。 */
    suspend fun refreshOutputs(): Result<List<OutputTarget>> {
        val epoch = homeGeneration.get()
        if (!homeAllowed) {
            val local = _outputTargets.value.firstOrNull { it.kind == OutputKind.Local } ?: OutputTarget(
                id = "local", name = "本机", subtitle = "Android 手机 · 实时直出",
                kind = OutputKind.Local, isOnline = true, volume = 1f,
            )
            _outputTargets.value = listOf(local)
            return Result.success(listOf(local))
        }
        val (baseUrl, token) = resolveConnection()
            ?: return Result.failure(IllegalStateException("未连接到 TrackFerry 服务端"))
        return apiService.getOutputs(baseUrl, token).map { targets ->
            publishOutputs(epoch, targets)
            if (epoch == homeGeneration.get() && homeAllowed) targets else _outputTargets.value
        }
    }

    /** 查询指定曲目的真实音质、存放来源与上游分类（对齐 `GET /api/tech`）。 */
    suspend fun fetchSongTech(track: Track, kbps: Int? = null, codec: String? = null, localOriginal: Boolean = false): Result<SongTech> {
        val (baseUrl, token) = resolveConnection()
            ?: return Result.failure(IllegalStateException("未连接到 TrackFerry 服务端"))
        val numId = track.id.toLongOrNull()
        val isLibrary = numId != null && numId > 0L && isLibraryTrack(track)
        return if (isLibrary) {
            val formats = if (localOriginal) libraryAudio(track, "original", "")?.originals.orEmpty() else ""
            apiService.getSongTech(baseUrl, token, trackId = numId, kbps = kbps, codec = codec, originals = formats)
        } else {
            val onlineKey = resolveOnlineKeyForTrack(track)
            apiService.getSongTech(baseUrl, token, onlineKey = onlineKey)
        }
    }

    suspend fun takeSpeakerSnapshot(deviceId: String, qualityKey: String = "original"): Result<SpeakerHandoffSnapshot> {
        if (!homeAllowed) return Result.failure(IllegalStateException("当前使用纯听模式"))
        val (baseUrl, token) = resolveConnection()
            ?: return Result.failure(IllegalStateException("未连接到 TrackFerry 服务端"))
        return apiService.getSpeakerHandoffSnapshot(baseUrl, token, deviceId, qualityKey)
    }

    suspend fun fetchHereRandomList(qualityKey: String = "original", libraryRandom: Boolean = false): Result<Pair<String, List<Track>>> {
        val (baseUrl, token) = resolveConnection()
            ?: return Result.failure(IllegalStateException("未连接到 TrackFerry 服务端"))
        return apiService.getHereRandomList(baseUrl, token, qualityKey, libraryRandom)
    }

    suspend fun fetchSpeakerControlState(deviceId: String): Result<SpeakerControlState> {
        if (!homeAllowed) return Result.failure(IllegalStateException("当前使用纯听模式"))
        val (baseUrl, token) = resolveConnection()
            ?: return Result.failure(IllegalStateException("未连接到 TrackFerry 服务端"))
        return apiService.getSpeakerControlState(baseUrl, token, deviceId)
    }

    suspend fun enqueueAcquire(track: Track): Result<String> {
        if (!homeAllowed) return Result.failure(IllegalStateException("当前使用纯听模式"))
        val (baseUrl, token) = resolveConnection()
            ?: return Result.failure(IllegalStateException("未连接到 TrackFerry 服务端"))
        val onlineKey = resolveOnlineKeyForTrack(track)
        return apiService.enqueueAcquire(baseUrl, token, onlineKey, track.title, track.artist, track.album)
    }

    suspend fun resolveCoverUrlForLive(rawCover: String): String? {
        if (rawCover.isBlank()) return null
        val (baseUrl, _) = resolveConnection() ?: return null
        return apiService.coverUrl(baseUrl, rawCover)
    }

    internal fun libraryStream(id: String, quality: String): String? {
        if ((id.toLongOrNull() ?: 0L) <= 0L || isOffline) return null
        val cfg = serverConfigProvider()
        val base = routeStatusProvider().baseUrlFor(cfg) ?: return null
        if (cfg.isSandboxMode || cfg.deviceToken.isBlank()) return null
        return apiService.streamUrl(base, id, quality)
    }

    /** 正式播放与预取共用。非标准曲库地址返回 null，空编码沿用服务端默认值。 */
    internal fun libraryAudio(track: Track, quality: String, codecPreference: String): LibraryAudio? {
        val id = track.libraryNumber()?.toString() ?: return null
        // 接力和播放记录有时只给编号，优先沿用本地曲库里的格式。
        val song = if (track.qualityLabel.isBlank()) getTrack(id) ?: track else track
        val wma = song.isLibraryWma
        val audio = LibraryAudio.select(quality, song.qualityLabel.trim().substringBefore(' '), wma)
        val raw = track.streamUrl
        if (!raw.isNullOrBlank()) {
            val cfg = serverConfigProvider()
            val url = raw.toHttpUrlOrNull() ?: return null
            if (url.fragment != null || url.queryParameterNames.any { it != "quality" && it != "codec" && it != "originals" && !(wma && it == "wma") } ||
                url.queryParameterValues("quality").size > 1 || url.queryParameterValues("codec").size > 1) return null
            val path = url.newBuilder().query(null).build()
            if (listOf(cfg.lanUrl, cfg.wanUrl).none { base ->
                    base.isNotBlank() && apiService.streamUrl(base, id, quality).substringBefore('?').toHttpUrlOrNull() == path
                }) return null
            if (!wma && "codec" in url.queryParameterNames) {
                val codec = url.queryParameter("codec").orEmpty().takeIf { it in listOf("", "aac", "mp3") } ?: return null
                return audio.copy(codec = codec)
            }
        }
        return if (!wma && quality != "original" && quality.isNotBlank() && codecPreference == "aac")
            audio.copy(codec = "aac") else audio
    }

    /** 在线取流会换源和记录不可播，只预取确定的曲库版本。自定义流、额外参数均走原播放路径。 */
    internal fun preloadKey(track: Track, quality: String, owner: String, codecPreference: String): PreloadKey? {
        val id = track.libraryNumber()?.toString() ?: return null
        val cfg = serverConfigProvider()
        val routeServer = routeStatusProvider().serverId
        if (track.restricted || track.dead.isNotBlank() || cfg.isSandboxMode || cfg.deviceToken.isBlank() ||
            cfg.serverId.isBlank() || owner.substringBeforeLast(':', "") != cfg.serverId ||
            routeServer.isNotBlank() && routeServer != cfg.serverId) return null
        val audio = libraryAudio(track, quality, codecPreference) ?: return null
        return PreloadKey(owner, syncGeneration.get(), mirrorVersion, id, track.sourceKey, track.origin,
            track.addedMs, track.qualityLabel, audio, if (audio.wmaMp3) audio.codec else codecPreference)
    }

    /** 两个入口共用曲库转码。完整文件入口不读写播放器的尾部重试记录。 */
    internal fun preloadRequest(key: PreloadKey): Request? {
        val cfg = serverConfigProvider()
        val base = routeStatusProvider().baseUrlFor(cfg) ?: return null
        if (cfg.deviceToken.isBlank() || cfg.serverId.isBlank() ||
            key.owner.substringBeforeLast(':', "") != cfg.serverId || syncGeneration.get() != key.generation ||
            key.libraryVersion != mirrorVersion) return null
        val url = apiService.downloadUrl(base, key.trackId, key.audio.quality)
        return Request.Builder().url(key.audio.url(url))
            .header("Authorization", "Bearer ${cfg.deviceToken}")
            .header("Accept-Encoding", "identity")
            .header("Cache-Control", "no-store")
            .header("Priority", "u=7, i")
            .build()
    }

    /** 按当前连接与音质档位实时补算曲目播放流地址，防止接力或 SSE 同步出的曲目缺少 streamUrl 导致本机无法起播。 */
    suspend fun resolveStreamUrlForTrack(track: Track, qualityKey: String = "original"): String? {
        if (!track.streamUrl.isNullOrBlank()) return track.streamUrl
        val (baseUrl, _) = resolveConnection() ?: return null
        val numId = track.id.toLongOrNull()
        val ref = when {
            numId != null && numId > 0L && isLibraryTrack(track) -> numId.toString()
            track.id.startsWith("online:") -> track.id
            track.id.contains(':') -> "online:${track.id}"
            track.sourceKey.isNotBlank() && !isLibraryTrack(track) && track.id.isNotBlank() && !track.id.startsWith("remote-") ->
                "online:${track.sourceKey}:${track.id}"
            else -> return null
        }
        return apiService.streamUrl(baseUrl, ref, qualityKey.ifBlank { "original" }, track.title, track.artist)
    }

    suspend fun ensurePlayableTrack(track: Track, qualityKey: String = "original"): Track {
        val url = resolveStreamUrlForTrack(track, qualityKey)
        return if (!url.isNullOrBlank() && track.streamUrl != url) track.copy(streamUrl = url) else track
    }

    suspend fun pauseSpeakerHandoff(deviceId: String, runId: Long): Result<Boolean> {
        if (!homeAllowed) return Result.failure(IllegalStateException("当前使用纯听模式"))
        val (baseUrl, token) = resolveConnection()
            ?: return Result.failure(IllegalStateException("未连接到 TrackFerry 服务端"))
        return apiService.pauseSpeakerHandoff(baseUrl, token, deviceId, runId)
    }

    private fun isLibraryTrack(track: Track): Boolean = track.inLibrary()

    private fun resolveOnlineKeyForTrack(track: Track): String {
        val raw = track.id.removePrefix("online:").trim()
        return if (raw.contains(':')) raw else "${track.sourceKey.ifBlank { "online" }}:$raw"
    }

    // 短队列、整库和会话都只撤回原连接上已确认的那一次播放。旧服没有编号时不注册暂停。
    private fun confirmedLoad(base: String, token: String, target: OutputTarget, reply: JSONObject,
                              onUndo: ((suspend () -> Boolean) -> Unit)?, onSkipped: (Int) -> Unit) {
        reply.optInt("skipped").takeIf { it > 0 }?.let(onSkipped)
        if (onUndo == null) return
        if (target.kind == OutputKind.XiaoAi) {
            val run = reply.optLong("run_id").takeIf { it > 0 } ?: return
            onUndo { apiService.pauseSpeakerHandoff(base, token, target.id, run).isSuccess }
        } else {
            val load = (reply.optJSONObject("command")?.opt("id") as? String)?.takeIf { it.isNotBlank() } ?: return
            onUndo {
                withContext(Dispatchers.IO) {
                    postAdminJson(base, token, "POST", "/api/client/v1/outputs/${encodePathSegment(target.id)}/commands",
                        JSONObject().put("action", "pause").put("load_id", load).put("wait_for_confirmation", true))
                        .getOrNull()?.optBoolean("confirmed") == true
                }
            }
        }
    }

    private suspend fun loadOutput(owner: ListSession, target: OutputTarget, body: JSONObject, total: Int = 0,
                                   onUndo: ((suspend () -> Boolean) -> Unit)? = null,
                                   onSkipped: (Int) -> Unit = {}): Boolean = withContext(Dispatchers.IO) {
        check(homeAllowed) { "当前使用纯听模式" }
        val (base, token) = resolveConnection() ?: error("未连接服务器")
        owner.checkCurrent()
        val id = encodePathSegment(target.id)
        val path = if (target.kind == OutputKind.XiaoAi) "/api/devices/$id/handoff" else {
            body.put("action", "load").put("wait_for_confirmation", true)
            "/api/client/v1/outputs/$id/commands" + when {
                total > ListRules.MAX_QUEUE -> "?total=$total"
                body.optString("source") == "library_random" -> "?full_random=1"
                else -> ""
            }
        }
        val reply = postAdminJson(base, token, "POST", path, body).getOrThrow()
        check(reply.optBoolean("confirmed")) { "目标未确认接力，原设备继续播放" }
        confirmedLoad(base, token, target, reply, onUndo, onSkipped)
        if (onUndo == null) owner.checkCurrent()
        true
    }

    internal suspend fun playTvSource(target: OutputTarget, folder: FolderPlayback?, sort: String, track: Track?, mode: String) {
        val source = if (folder != null) "folder" else if (track == null) "library_random" else "library"
        val body = JSONObject().put("source", source).put("mode", mode).put("order", sort)
        if (folder != null) {
            body.put("source_id", folder.id).put("only", if (folder.recursive) "recursive" else "direct")
                .put("from_start", folder.restart).put("playlist_id", folder.playbackId).put("session_ms", System.currentTimeMillis())
            folder.saved?.let { body.put("position_ms", it.positionMs) }
        }
        (folder?.selected ?: track?.id)?.let {
            val id = it.toLongOrNull()
            check(id != null && id > 0) { "曲目已移走，请刷新" }
            body.put("track_id", id)
        }
        val owner = ListSession()
        // 旧服会静默忽略 full_random，只返回 500 首。沿用原来的随机会话，
        // 直接交会话编号，避免先发一份短列表到电视。更早的无会话服务仍走原随机来源。
        if (source == "library_random" && !target.tvFullRandom) {
            PlaySessions(owner).library(sort, null, com.trackferry.nativeapp.model.PlayMode.Shuffle, null)?.let { view ->
                body.remove("source")
                body.put("from", JSONObject().put("session", view.getString("id")))
                    .put("list", view.optString("list")).put("drift", false)
            }
        }
        var undo: (suspend () -> Boolean)? = null
        try {
            // 阻塞的请求可能在取消后才确认。回到主线程之前先保留原连接上的撤回操作。
            loadOutput(owner, target, body, onUndo = { undo = it })
        } finally {
            if (!currentCoroutineContext().isActive || !owner.current() || !homeAllowed) {
                withContext(NonCancellable) { undo?.invoke() }
            }
        }
    }

    suspend fun handoffToRemote(
        target: OutputTarget,
        queue: List<Track>,
        index: Int,
        positionMs: Long,
        mode: String = "order",
        playlistId: String? = null,
        listName: String? = null,
        drift: Boolean? = null,
        sessionMs: Long = 0L,
        explicitItems: List<HandoffRefItem>? = null,
        from: JSONObject? = null,
        onUndo: ((suspend () -> Boolean) -> Unit)? = null,
        onSkipped: (Int) -> Unit = {},
    ): Result<Boolean> {
        if (!homeAllowed) return Result.failure(IllegalStateException("当前使用纯听模式"))
        if (queue.isEmpty() || index !in -1..queue.lastIndex || explicitItems != null && explicitItems.size != queue.size) {
            return Result.failure(IllegalArgumentException("队列已变化，请重新选择"))
        }
        // -1 只用于整单。电视和播放会话仍接收真实位置。
        val at = index.coerceAtLeast(0)
        if (from != null || queue.size > ListRules.MAX_QUEUE) {
            val owner = ListSession()
            return runCatching {
                check(target.kind != OutputKind.Local) { "请选择远端设备" }
                val body = JSONObject().put("mode", mode).put("position_ms", positionMs.coerceAtLeast(0))
                    .put("playlist_id", playlistId).put("list", listName).put("drift", drift).put("session_ms", sessionMs)
                if (target.kind == OutputKind.Tv) {
                    if (from != null) body.put("from", from)
                    else withContext(Dispatchers.Default) {
                        val size = ListRules.MAX_QUEUE
                        val offset = (at - size / 2).coerceIn(0, queue.size - size)
                        val positions = if (mode == "shuffle") {
                            val order = IntArray(queue.size) { it }
                            order[0] = at
                            order[at] = 0
                            for (i in 1 until size) {
                                val j = kotlin.random.Random.nextInt(i, order.size)
                                val next = order[j]
                                order[j] = order[i]
                                order[i] = next
                            }
                            order
                        } else null
                        val refs = JSONArray()
                        repeat(size) { refs.put(queue[positions?.get(it) ?: (offset + it)].songRef()) }
                        body.put("items", refs).put("index", if (positions == null) at - offset else 0)
                    }
                    owner.checkCurrent()
                    return@runCatching loadOutput(owner, target, body, if (from == null) queue.size else 0, onUndo)
                }
                body.put("from", from ?: JSONObject().put("session", PlaySessions(owner).save(
                    queue, at, com.trackferry.nativeapp.model.PlayMode.entries.first { it.wire == mode }, positionMs,
                )))
                if (index == -1) body.put("index", -1)
                loadOutput(owner, target, body, onUndo = onUndo, onSkipped = onSkipped)
            }
        }
        val (baseUrl, token) = resolveConnection()
            ?: return Result.failure(IllegalStateException("未连接到 TrackFerry 服务端"))
        val targetType = when (target.kind) {
            OutputKind.XiaoAi -> "speaker"
            OutputKind.Tv, OutputKind.Cast -> "tv"
            OutputKind.Local -> return Result.success(true)
        }
        // 使用 items 同时承载曲库曲目与在线曲目，严格区分曲库数字 ID 与在线键，彻底避免 404/400
        val refItems = explicitItems ?: withContext(Dispatchers.Default) { queue.map { track ->
            val numId = track.id.toLongOrNull()
            if (numId != null && numId > 0L && isLibraryTrack(track)) {
                HandoffRefItem(id = numId, title = track.title, artist = track.artist)
            } else {
                HandoffRefItem(online = resolveOnlineKeyForTrack(track), title = track.title, artist = track.artist)
            }
        } }
        if (refItems.isEmpty()) {
            return Result.failure(IllegalStateException("当前没有可接力的曲目"))
        }
        val payload = HandoffPayload(
            targetType = targetType,
            targetId = target.id,
            items = refItems,
            index = if (target.kind == OutputKind.Tv) at else index,
            positionMs = positionMs.coerceAtLeast(0L),
            mode = mode,
            listName = listName,
            playlistId = playlistId,
            sessionMs = sessionMs,
            drift = drift,
        )
        return apiService.handoff(baseUrl, token, payload, directSpeaker = target.kind == OutputKind.XiaoAi) { reply ->
            confirmedLoad(baseUrl, token, target, reply, onUndo, onSkipped)
        }
    }

    data class TvSnapshot(
        val device: String, val revision: String, val entry: String, val tracks: List<Track>,
        val index: Int, val position: Long, val phase: String, val mode: String, val volume: Int?,
        val list: String, val playlistId: String?, val drift: Boolean,
        /** false：列表太长，[tracks] 只是正在放的那首附近的一段 */
        val whole: Boolean = true,
        val seekable: Boolean? = null,
        val total: Int = tracks.size,
    )

    suspend fun takeTvSnapshot(id: String): Result<TvSnapshot> = tvSnapshot(id, relay = true)

    suspend fun tvSnapshot(id: String, relay: Boolean = false): Result<TvSnapshot> = withContext(Dispatchers.IO) {
        if (!homeAllowed) return@withContext Result.failure(IllegalStateException("当前使用纯听模式"))
        val (base, token) = resolveConnection()
            ?: return@withContext Result.failure(IllegalStateException("未连接服务器"))
        val suffix = if (relay) "?relay=1" else ""
        postAdminJson(base, token, "GET", "/api/client/v1/outputs/${encodePathSegment(id)}/snapshot$suffix", null).mapCatching { response ->
            val state = response.getJSONObject("playback")
            val items = response.getJSONArray("items")
            val quality = activeQualityKey()
            val tracks = List(items.length()) { index ->
                ClientApiService.parseTrackObject(items.getJSONObject(index), base, token, quality)
            }
            val total = state.optInt("count")
            val partial = relay && !response.optBoolean("whole", true)
            if (partial) check(total > ListRules.MAX_QUEUE && tracks.size == 1 && state.optInt("index", -1) in 0 until total &&
                state.optString("revision").isNotBlank() && state.optString("entry").isNotBlank()) {
                "列表超过 20,000 首，缺少完整接力信息，原设备继续播放"
            } else check(total == tracks.size) { "正在等待电视同步队列" }
            TvSnapshot(id, state.optString("revision"), state.optString("entry"), tracks, if (partial) 0 else state.optInt("index"),
                state.optLong("position_ms"), state.optString("phase"), state.optString("mode"),
                state.optInt("volume", -1).takeIf { it in 0..100 }, state.optString("list"),
                state.optString("playlist_id").ifBlank { null }, state.optBoolean("drift"),
                response.optBoolean("whole", true), state.takeIf { it.has("seekable") }?.optBoolean("seekable"), total)
        }
    }

    /** 投屏长列表按原始位置取页。不能拿给旧客户端的相对下标与带偏移的版本号拼接。 */
    internal suspend fun tvWindow(owner: ListSession, snapshot: TvSnapshot, from: Int): List<Track> = withContext(Dispatchers.IO) {
        check(homeAllowed && !snapshot.whole && from in 0 until snapshot.total) { "设备队列不可用" }
        val path = "/api/client/v1/outputs/${encodePathSegment(snapshot.device)}/snapshot?from=$from"
        val reply = owner.request("GET", path)
        val now = reply.getJSONObject("playback")
        val items = reply.getJSONArray("items")
        check(now.getString("revision") == snapshot.revision && now.getString("entry") == snapshot.entry &&
            now.getInt("count") == snapshot.total && reply.getInt("from") == from &&
            items.length() == minOf(ListRules.PAGE, snapshot.total - from)) { "设备队列已更新，请返回重试" }
        val base = owner.catalogBase()
        List(items.length()) { ClientApiService.parseTrackObject(items.getJSONObject(it), base, "", activeQualityKey()) }
    }

    suspend fun tvQueueCommand(snapshot: TvSnapshot, action: String, index: Int): Result<Unit> {
        if (!homeAllowed) return Result.failure(IllegalStateException("当前使用纯听模式"))
        val count = if (action == "jump" && !snapshot.whole && snapshot.total > ListRules.MAX_QUEUE)
            snapshot.total else snapshot.tracks.size
        if (snapshot.revision.isBlank() || index !in 0 until count)
            return Result.failure(IllegalStateException("队列已更新，请刷新"))
        val body = JSONObject().put("action", action).put("index", index).put("revision", snapshot.revision)
            .put("entry", snapshot.entry).put("wait_for_confirmation", true)
        return confirmedWrite("POST", "/api/client/v1/outputs/${encodePathSegment(snapshot.device)}/commands", body)
            .mapCatching { check(it.optBoolean("confirmed")) { "电视未确认操作" } }
    }

    suspend fun queueRemote(target: OutputTarget, track: Track, next: Boolean): Result<String> {
        if (!homeAllowed) return Result.failure(IllegalStateException("当前使用纯听模式"))
        val tv = target.kind == OutputKind.Tv || target.kind == OutputKind.Cast
        val body = TfCoreBridge.clientPolicy("queue_insert") {
            put("tv", tv)
            put("next", next)
            put("id", if (isLibraryTrack(track)) track.id else resolveOnlineKeyForTrack(track))
            put("title", track.title)
            put("artist", track.artist)
        } as? JSONObject ?: return Result.failure(IllegalStateException("无法生成队列操作"))
        if (body.has("error")) return Result.failure(IllegalStateException(body.optString("error")))
        val device = encodePathSegment(target.id)
        val path = if (tv) "/api/client/v1/outputs/$device/commands" else "/api/devices/$device/play"
        return confirmedWrite("POST", path, body).mapCatching {
            if (tv) check(it.optBoolean("confirmed")) { "电视未确认队列操作" }
            if (!tv && !it.optBoolean("queued")) "已向音箱发送播放请求"
            else if (next) "已加入下一首" else "已放到队尾"
        }
    }

    internal fun timerAllowed(id: String) = homeAllowed && !listeningProvider() &&
        !serverConfigProvider().isSandboxMode && outputTargets.value.any {
            it.id == id && it.kind == OutputKind.XiaoAi && it.speakerTimerAllowed
        }

    private val serversWithSpeakerTimers = ConcurrentHashMap.newKeySet<String>()

    /** 面板绑定一台音箱和一条已确认的线路。切网后需重新读取版本。 */
    internal inner class SpeakerTimerSession(val id: String, private val clock: () -> Long = SystemClock::elapsedRealtime) {
        private val owner = ListSession()
        private val epoch = homeGeneration.get()
        private val serverId = routeStatusProvider().serverId
        private val connection = resolveConnection()

        fun current() = epoch == homeGeneration.get() && owner.current() && timerAllowed(id) &&
            serverId == routeStatusProvider().serverId && connection == resolveConnection()

        suspend fun request(minutes: Int? = null, expected: SpeakerTimer? = null): SpeakerTimer? = withContext(Dispatchers.IO) {
            val (url, auth) = connection ?: error("未连接到 TrackFerry 服务端")
            check(current())
            ensureActive()
            val body = minutes?.let {
                require(it in 0..1440 && expected != null)
                check(expected.writable(clock())) { "请先重新读取定时" }
                JSONObject().put("minutes", it).put("expected_revision", expected.revision)
            }
            val sent = clock()
            val result = postAdminJson(url, auth, if (body == null) "GET" else "POST",
                "/api/devices/${encodePathSegment(id)}/sleep-timer", body)
            val received = clock()
            ensureActive()
            check(current())
            val failure = result.exceptionOrNull()
            // 同一服务端换账号、线路或使用模式后，仍不能把缺失路由当成旧服。
            if (failure is AdminApiException) {
                when (failure.statusCode to failure.errorCode) {
                    409 to "device_off", 404 to "no_device" -> serversWithSpeakerTimers.add(serverId)
                    404 to "not_found" -> if (body == null && serverId !in serversWithSpeakerTimers) return@withContext null
                }
            }
            val timer = SpeakerTimer.parse(result.getOrThrow())
            serversWithSpeakerTimers.add(serverId)
            if (minutes != null) {
                if (timer.state == "failed") throw SpeakerTimerWriteFailed()
                check(if (minutes == 0) timer.state == "idle" else timer.state == "active" && timer.revision != expected?.revision)
            }
            timer.copy(sampledAt = sent + (received - sent) / 2)
        }

        suspend fun pause(runId: Long, expected: SpeakerTimer?) = withContext(Dispatchers.IO) {
            val (url, auth) = connection ?: error("未连接到 TrackFerry 服务端")
            check(current())
            ensureActive()
            check(if (expected == null) serverId !in serversWithSpeakerTimers else !expected.running) { "请重新确认服务端定时" }
            apiService.pauseSpeakerHandoff(url, auth, id, runId, expectedSleepRevision = expected?.revision).getOrThrow()
        }
    }

    suspend fun sendRemoteControl(
        target: OutputTarget,
        action: String,
        volume: Int? = null,
        mode: String? = null,
        positionMs: Long? = null,
        mvRun: Long? = null,
    ): Result<JSONObject> {
        if (!homeAllowed) return Result.failure(IllegalStateException("当前使用纯听模式"))
        val (baseUrl, token) = resolveConnection()
            ?: return Result.failure(IllegalStateException("未连接到 TrackFerry 服务端"))
        if (target.kind == OutputKind.Local) return Result.success(JSONObject())
        val body = JSONObject().apply {
            put("action", action)
            if (mvRun != null && target.kind == OutputKind.XiaoAi) put("run_id", mvRun)
            if (volume != null) put("volume", volume.coerceIn(0, 100))
            if (!mode.isNullOrBlank()) put("mode", mode)
            if (positionMs != null) {
                if (target.kind == OutputKind.Tv || target.kind == OutputKind.Cast) {
                    put("position_ms", positionMs.coerceAtLeast(0L))
                } else {
                    put("position", positionMs.coerceAtLeast(0L))
                }
            }
        }
        val path = when (target.kind) {
            OutputKind.Tv, OutputKind.Cast -> "/api/client/v1/outputs/${encodePathSegment(target.id)}/commands"
            OutputKind.XiaoAi -> "/api/devices/${encodePathSegment(target.id)}/control"
            OutputKind.Local -> return Result.success(JSONObject())
        }
        // 调用方（播放控制）在主线程协程里，这里必须切到 IO，否则抛 NetworkOnMainThreadException（无消息）
        val tv = target.kind == OutputKind.Tv || target.kind == OutputKind.Cast
        if (tv) body.put("wait_for_confirmation", true)
        return withContext(Dispatchers.IO) {
            postAdminJson(baseUrl, token, "POST", path, body).mapCatching {
                if (tv) check(it.optBoolean("confirmed")) { "电视未确认操作" }
                it
            }
        }
    }

    private fun applyAuthCredentials(
        baseUrl: String,
        token: String,
        deviceId: String,
        serverId: String,
        serverName: String,
    ) {
        val cleanUrl = baseUrl.trimEnd('/')
        val current = serverConfigProvider()
        // HTTPS 或公网地址记成「公网地址」，局域网明文记成「局域网地址」
        val isHttpsWan = cleanUrl.startsWith("https://") ||
            !com.trackferry.nativeapp.network.ServerGate.isLocalHost(cleanUrl.toHttpUrlOrNull()?.host.orEmpty())
        // 换了另一台服务端，原来那台的另一个地址就不能留着
        val sameServer = serverId.isBlank() || current.serverId.isBlank() || serverId == current.serverId
        val updated = current.copy(
            lanUrl = if (!isHttpsWan && cleanUrl.isNotBlank()) cleanUrl else if (sameServer) current.lanUrl else "",
            wanUrl = if (isHttpsWan && cleanUrl.isNotBlank()) cleanUrl else if (sameServer) current.wanUrl else "",
            deviceId = deviceId.ifBlank { current.deviceId },
            deviceToken = token,
            serverId = serverId.ifBlank { current.serverId },
            serverName = serverName.ifBlank { current.serverName },
            isSandboxMode = false,
        )
        // 两个地址可能都没变，不能从新旧配置的差异推断这次登录用了哪一个。
        onAuthenticated(updated, RouteStatus(
            kind = if (isHttpsWan) RouteKind.Wan else RouteKind.Lan,
            activeUrl = cleanUrl,
            serverId = serverId,
        ))
    }

    private fun resolveConnection(): Pair<String, String>? {
        val cfg = serverConfigProvider()
        val token = cfg.deviceToken
        if (token.isBlank()) return null
        val baseUrl = routeStatusProvider().baseUrlFor(cfg) ?: return null
        return baseUrl to token
    }

    private fun activeQualityKey(): String {
        val cfg = serverConfigProvider()
        val route = routeStatusProvider()
        return when (route.kind) {
            RouteKind.Wan -> cfg.wanQuality.key
            else -> cfg.lanQuality.key
        }
    }

    private fun platformKeyForApi(platform: String): String {
        return when (platform.trim().lowercase()) {
            "网易云", "网易云音乐", "netease" -> "netease"
            "酷我", "酷我音乐", "kuwo" -> "kuwo"
            "酷狗", "酷狗音乐", "kugou" -> "kugou"
            "qq", "qq 音乐", "qq音乐" -> "qq"
            else -> platform.trim().lowercase()
        }
    }

    /** 把曲目编号填进服务端给的专辑里，按碟号、音轨号排好。 */
    private fun fillAlbumTracks(albums: List<Album>, tracks: List<Track>): List<Album> {
        val byAlbum = tracks.groupBy { it.albumId }
        val order = compareBy<Track>({ it.discNo }, { it.trackNo }, { it.title })
        return albums.map { a -> a.copy(trackIds = byAlbum[a.id].orEmpty().sortedWith(order).map { it.id }) }
    }

    companion object {
        fun splitArtistNames(raw: String): List<String> =
            com.trackferry.nativeapp.core.ArtistNameMatcher.splitArtistNames(raw)

        fun artistMatches(credit: String, artistName: String): Boolean =
            com.trackferry.nativeapp.core.ArtistNameMatcher.matches(credit, artistName)

        fun trackMatchesArtist(track: Track, artistName: String, artistId: String = ""): Boolean {
            if (artistId.isNotBlank() && track.artistId == artistId) return true
            if (artistName.isBlank()) return false
            return com.trackferry.nativeapp.core.ArtistNameMatcher.matches(track.artist, artistName)
        }

        /** 针对大曲库过滤优化：先归一化目标歌手名，避免对每首歌重复做繁简与标点归一。 */
        fun filterTracksForArtist(tracks: List<Track>, artistName: String, artistId: String = ""): List<Track> {
            val wantNorm = com.trackferry.nativeapp.core.ArtistNameMatcher.norm(artistName)
            if (wantNorm.isEmpty() && artistId.isBlank()) return emptyList()
            return tracks.filter { track ->
                (artistId.isNotBlank() && track.artistId == artistId) ||
                    com.trackferry.nativeapp.core.ArtistNameMatcher.matchesNormalized(track.artist, wantNorm)
            }
        }

        fun filterAlbumsForArtist(albums: List<Album>, artistName: String, artistId: String = ""): List<Album> {
            val wantNorm = com.trackferry.nativeapp.core.ArtistNameMatcher.norm(artistName)
            if (wantNorm.isEmpty() && artistId.isBlank()) return emptyList()
            return albums.filter { alb ->
                (artistId.isNotBlank() && alb.artistId == artistId) ||
                    com.trackferry.nativeapp.core.ArtistNameMatcher.matchesNormalized(alb.artist, wantNorm)
            }
        }
    }

    private fun persistMirrorAsync() {
        scope.launch {
            mirrorLoad.join()
            saveMirrorToDisk()
        }
    }

    private fun trackToMirror(t: Track): JSONObject = JSONObject()
        .put("id", t.id)
        .put("title", t.title)
        .put("artist", t.artist)
        .put("artist_id", t.artistId)
        .put("album", t.album)
        .put("album_id", t.albumId)
        .put("duration_ms", t.durationMs)
        .put("quality_label", t.qualityLabel)
        .put("sample_rate", t.sampleRateHz)
        .put("bit_depth", t.bitDepth)
        .put("cover_url", t.coverUrl ?: "")
        .put("stream_url", t.streamUrl ?: "")
        .put("favorite", t.isFavorite)
        .put("offline", t.isOfflineCached)
        .put("instrumental", t.isInstrumental)
        .put("source_platform", t.sourcePlatform)
        .put("source_key", t.sourceKey)
        .put("chord_profile", t.chordProfile)
        .put("added_ms", t.addedMs)
        .put("disc_no", t.discNo)
        .put("track_no", t.trackNo)

    @Synchronized
    internal fun saveMirrorToDisk(): Boolean {
        return runCatching {
            if (!filesDir.exists()) filesDir.mkdirs()
            val sqlite = sqliteMirror != 0L
            val destination = if (sqlite) libraryStateFile else mirrorFile
            val snap = _library.value
            val root = JSONObject().apply {
                put("version", mirrorVersion)
                put("catalog_tag", catalogTag)
                if (!sqlite) put("albums", JSONArray().apply {
                    snap.albums.forEach { a ->
                        put(
                            JSONObject()
                                .put("id", a.id)
                                .put("name", a.title)
                                .put("artist", a.artist)
                                .put("cover_url", a.coverUrl ?: "")
                                .put("added_ms", a.addedMs)
                        )
                    }
                })
                if (!sqlite) put("artists", JSONArray().apply {
                    snap.artists.forEach { a ->
                        put(
                            JSONObject()
                                .put("name", a.name)
                                .put("cover_url", a.coverUrl ?: "")
                                .put("tracks", a.trackCount)
                                .put("albums", a.albumCount)
                        )
                    }
                })
                put("cache_used_mb", snap.cacheUsedMb)
                put("downloaded_ids", JSONArray(snap.downloadedTrackIds.toList()))
                put("playlists", JSONArray().apply {
                    snap.playlists.forEach { pl ->
                        put(
                            JSONObject()
                                .put("id", pl.id)
                                .put("guid", pl.guid)
                                .put("name", pl.name)
                                .put("description", pl.description)
                                .put("track_ids", JSONArray(pl.trackIds))
                                .put("track_count", pl.trackCount)
                                .put("cover_url", pl.coverUrl ?: "")
                                .put("local", pl.isLocal)
                                .put("read_only", pl.readOnly)
                                .put("can_manage", pl.canManage)
                                .put("managers_label", pl.managersLabel)
                                .put("deletable", pl.deletable)
                                .put("from_source", pl.fromLabel)
                                .put("last_played_index", pl.lastPlayedIndex)
                                .put("last_played_position_ms", pl.lastPlayedPositionMs)
                                .put("updated_label", pl.updatedLabel)
                        )
                    }
                })
                put("play_history", JSONArray().apply {
                    _playHistory.value.forEach { h ->
                        put(
                            JSONObject()
                                .put("id", h.id)
                                .put("track_id", h.trackId)
                                .put("title", h.title)
                                .put("artist", h.artist)
                                .put("album", h.album)
                                .put("source_label", h.sourceLabel)
                                .put("output_name", h.outputName)
                                .put("played_at_ms", h.playedAtMs)
                        )
                    }
                })
            }
            val tmp = File(filesDir, "${destination.name}.tmp")
            // 第一行是除曲目外的全部内容，之后每行一首歌：几万首一次拼成整段 JSON 会撑爆内存
            tmp.bufferedWriter().use { out ->
                out.write(root.toString())
                if (!sqlite) snap.tracks.forEach { t ->
                    out.write("\n")
                    out.write(trackToMirror(t).toString())
                }
            }
            if (!tmp.renameTo(destination)) {
                tmp.copyTo(destination, overwrite = true)
                tmp.delete()
            }
            true
        }.getOrDefault(false)
    }

    @Synchronized
    internal fun loadMirrorFromDisk() {
        runCatching {
            val handle = ensureSqliteMirror()
            if (handle == 0L) {
                if (mirrorFile.exists()) mirrorFile.bufferedReader().use { readMirror(it) }
                return
            }
            var stats = mirrorResult(handle, """{"op":"stats"}""") as JSONObject
            if (mirrorFile.exists()) {
                val loaded = mirrorFile.bufferedReader().use { readMirror(it) }
                if (loaded && _library.value.tracks.isNotEmpty()) stats = importLegacyMirror(handle)
                publishMirror(stats)
                if (loaded && saveMirrorToDisk()) mirrorFile.delete()
            } else {
                if (libraryStateFile.exists()) libraryStateFile.bufferedReader().use { readMirror(it) }
                publishMirror(stats)
            }
        }
    }

    private fun importLegacyMirror(handle: Long): JSONObject {
        val snapshot = _library.value
        val version = mirrorVersion
        val tag = catalogTag
        mirrorResult(handle, """{"op":"begin","force":true}""")
        try {
            val size = 500
            for (offset in snapshot.tracks.indices step size) {
                val end = (offset + size).coerceAtMost(snapshot.tracks.size)
                val tracks = JSONArray(snapshot.tracks.subList(offset, end).map { row ->
                    trackToMirror(row).put("format", row.qualityLabel.substringBefore(' '))
                        .put("is_instrumental", row.isInstrumental)
                })
                val page = JSONObject().put("version", version).put("full_sync", true)
                    .put("has_more", end < snapshot.tracks.size).put("next_cursor", end)
                    .put("tracks", tracks)
                if (offset == 0) {
                    page.put("catalog_tag", tag)
                    page.put("albums", JSONArray(snapshot.albums.map { album ->
                        JSONObject().put("id", album.id).put("name", album.title).put("artist", album.artist)
                            .put("cover", album.coverUrl ?: "").put("added_ms", album.addedMs)
                            .put("tracks", album.trackIds.size)
                    }))
                    page.put("artists", JSONArray(snapshot.artists.map { artist ->
                        JSONObject().put("name", artist.name).put("cover", artist.coverUrl ?: "")
                            .put("tracks", artist.trackCount).put("albums", artist.albumCount)
                    }))
                }
                mirrorResult(handle, """{"op":"apply","page":$page}""")
            }
            return mirrorResult(handle, """{"op":"commit"}""") as JSONObject
        } finally {
            mirrorCall(handle, """{"op":"abort"}""")
        }
    }

    private fun readMirror(lines: java.io.BufferedReader): Boolean {
        val raw = lines.readLine().orEmpty()
        if (raw.isBlank()) return false
        val root = JSONObject(raw)
        val oldTracks = root.optJSONArray("tracks")
        if (!root.has("catalog_tag") && oldTracks == null) return false
        val cacheUsedMb = root.optInt("cache_used_mb", 0)
        val downloadedArr = root.optJSONArray("downloaded_ids") ?: JSONArray()
        val downloadedIds = buildSet {
            for (i in 0 until downloadedArr.length()) {
                val v = downloadedArr.optString(i)
                if (v.isNotBlank()) add(v)
            }
        }
        val tracks = buildList {
            var index = 0
            while (true) {
                val obj = if (oldTracks != null) {
                    if (index >= oldTracks.length()) break
                    oldTracks.optJSONObject(index++) ?: continue
                } else {
                    JSONObject(lines.readLine() ?: break)
                }
                val id = obj.optString("id").ifBlank { continue }
                val title = obj.optString("title", "未命名曲目")
                val album = obj.optString("album", "未知专辑")
                add(
                    Track(
                        id = id,
                        title = title,
                        artist = obj.optString("artist", "未知歌手"),
                        artistId = obj.optString("artist_id", "art-0"),
                        album = album,
                        albumId = obj.optString("album_id", "alb-0"),
                        durationMs = obj.optLong("duration_ms").coerceAtLeast(0L),
                        qualityLabel = obj.optString("quality_label", ""),
                        sampleRateHz = obj.optInt("sample_rate", 0),
                        bitDepth = obj.optInt("bit_depth", 0),
                        coverUrl = obj.optString("cover_url").ifBlank { null },
                        artwork = ClientApiService.paletteForSeed("$id-$album-$title"),
                        isFavorite = obj.optBoolean("favorite", false),
                        isOfflineCached = obj.optBoolean("offline", id in downloadedIds),
                        isInstrumental = obj.optBoolean("instrumental", false),
                        streamUrl = obj.optString("stream_url").ifBlank { null },
                        sourcePlatform = obj.optString("source_platform", "曲库"),
                        sourceKey = obj.optString("source_key", "library"),
                        chordProfile = obj.optInt("chord_profile", 0),
                        addedMs = obj.optLong("added_ms", 0L),
                        discNo = obj.optInt("disc_no", 0),
                        trackNo = obj.optInt("track_no", 0),
                    )
                )
            }
        }
        val playlistsArr = root.optJSONArray("playlists") ?: JSONArray()
        val playlists = buildList(playlistsArr.length()) {
            for (i in 0 until playlistsArr.length()) {
                val obj = playlistsArr.optJSONObject(i) ?: continue
                val id = obj.optString("id").ifBlank { continue }
                val name = obj.optString("name", "未命名歌单")
                val idsArr = obj.optJSONArray("track_ids") ?: JSONArray()
                val ids = buildList(idsArr.length()) {
                    for (j in 0 until idsArr.length()) {
                        val v = idsArr.optString(j)
                        if (v.isNotBlank()) add(v)
                    }
                }
                add(
                    Playlist(
                        id = id,
                        name = name,
                        description = obj.optString("description"),
                        trackIds = ids,
                        artwork = ClientApiService.paletteForSeed(id + name),
                        lastPlayedIndex = obj.optInt("last_played_index", 0),
                        lastPlayedPositionMs = obj.optLong("last_played_position_ms", 0L),
                        updatedLabel = obj.optString("updated_label", "离线镜像"),
                        guid = obj.optString("guid", id),
                        trackCount = obj.optInt("track_count", ids.size),
                        coverUrl = obj.optString("cover_url").ifBlank { null },
                        isLocal = obj.optBoolean("local", false),
                        readOnly = obj.optBoolean("read_only", false),
                        fromLabel = obj.optString("from_source", ""),
                        canManage = obj.optBoolean("can_manage", true),
                        managersLabel = obj.optString("managers_label", ""),
                        deletable = obj.optBoolean("deletable", false),
                    )
                )
            }
        }
        val albumsArr = root.optJSONArray("albums") ?: JSONArray()
        val albums = List(albumsArr.length()) { i ->
            val o = albumsArr.getJSONObject(i)
            val id = o.optString("id")
            val name = o.optString("name")
            val artist = o.optString("artist")
            Album(
                id = id,
                title = name,
                artist = artist,
                artistId = "art-${abs(artist.hashCode())}",
                year = 0,
                trackIds = emptyList(),
                artwork = ClientApiService.paletteForSeed(id + name),
                coverUrl = o.optString("cover_url").ifBlank { null },
                addedMs = o.optLong("added_ms", 0L),
            )
        }
        val artistsArr = root.optJSONArray("artists") ?: JSONArray()
        val artists = List(artistsArr.length()) { i ->
            val o = artistsArr.getJSONObject(i)
            val name = o.optString("name")
            Artist(
                id = "art-${abs(name.hashCode())}",
                name = name,
                bio = "",
                trackCount = o.optInt("tracks", 0),
                albumCount = o.optInt("albums", 0),
                artwork = ClientApiService.paletteForSeed(name),
                coverUrl = o.optString("cover_url").ifBlank { null },
            )
        }
        mirrorVersion = root.optLong("version", 0L)
        catalogTag = root.optString("catalog_tag")
        _library.value = LibrarySnapshot(
            tracks = tracks,
            albums = fillAlbumTracks(albums, tracks),
            artists = artists,
            playlists = playlists,
            downloadedTrackIds = downloadedIds,
            cacheUsedMb = cacheUsedMb,
        )

        val histArr = root.optJSONArray("play_history") ?: JSONArray()
        val history = buildList(histArr.length()) {
            for (i in 0 until histArr.length()) {
                val obj = histArr.optJSONObject(i) ?: continue
                val id = obj.optString("id").ifBlank { "hist-$i" }
                val trackId = obj.optString("track_id").ifBlank { continue }
                val title = obj.optString("title", "未命名曲目")
                val album = obj.optString("album", "未知专辑")
                add(
                    PlayHistoryEntry(
                        id = id,
                        trackId = trackId,
                        title = title,
                        artist = obj.optString("artist", "未知歌手"),
                        album = album,
                        sourceLabel = obj.optString("source_label", "曲库"),
                        outputName = obj.optString("output_name", "本机"),
                        playedAtMs = obj.optLong("played_at_ms", 0L),
                        artwork = ClientApiService.paletteForSeed("$trackId-$album-$title"),
                    )
                )
            }
        }
        _playHistory.value = history
        return true
    }
}

/**
 * tf-core 的 JNI 统一返回 `{"ok": true, "data": [...]}`；失败时 `ok` 为假。
 * 以前这里读 `tracks` 字段，永远取不到，每次都静默退回内存遍历。
 */
internal fun rustTrackArray(res: org.json.JSONObject?): org.json.JSONArray? {
    if (res == null || !res.optBoolean("ok", false)) {
        res?.optString("error")?.takeIf { it.isNotBlank() }?.let { android.util.Log.w("TfCore", "原生曲库查询失败：$it") }
        return null
    }
    return res.optJSONArray("data")
}

/** 是曲库里的歌，不是在线搜来的。 */
internal fun Track.inLibrary(): Boolean {
    if (id.contains(':')) return false
    val sk = sourceKey.trim().lowercase()
    return sk.isBlank() || sk == "library" || sk == "feiniu" || sk == "folder" ||
        sk == "navidrome" || sk == "jellyfin" || sk == "emby"
}

/** 曲库里的编号；在线的歌没有。 */
internal fun Track.libraryNumber(): Long? = if (inLibrary()) id.toLongOrNull()?.takeIf { it > 0 } else null

/** 歌单按歌曲身份去重；播放队列仍然保留每次出现的位置。 */
internal fun playlistSongs(tracks: List<Track>): JSONArray {
    val songs = JSONArray()
    val seen = hashSetOf<String>()
    tracks.forEach { track ->
        val number = track.libraryNumber()
        val song = if (number != null) JSONObject().put("track_id", number)
        else {
            val ref = track.songRef()
            JSONObject().put("key", ref.getString("online")).put("title", track.title)
                .put("artist", track.artist).put("album", track.album).put("duration_ms", track.durationMs)
        }
        if (seen.add(track.id.removePrefix("online:"))) songs.put(song)
    }
    require(songs.length() in 1..2000) { "一次请选择 1 到 2,000 首" }
    return songs
}
