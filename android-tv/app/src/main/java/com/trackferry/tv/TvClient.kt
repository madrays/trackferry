package com.trackferry.tv

import com.trackferry.audio.LocalFormats
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Locale
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

private const val API = "api/tv/v1"
internal const val MEDIA_ORIGIN = "https://trackferry.invalid/$API/audio"
/** MV 的假地址；真的服务器和令牌在 [NasConnection.mv] 里才换上。 */
internal fun mvUrl(track: Long?, video: Long) = if (track == null) "https://trackferry.invalid/$API/mv/video/$video/stream"
    else "https://trackferry.invalid/$API/mv/$track/stream?v=$video"
/** 只认两种内部地址。第一项为空表示从文件夹打开，即使配过歌也只用视频编号。 */
internal fun mvOf(url: HttpUrl): Pair<Long?, Long>? {
    if (url.host != "trackferry.invalid" || !url.isHttps || url.port != 443 || url.fragment != null) return null
    if (url.query == null) {
        val id = Regex("/$API/mv/video/([1-9][0-9]{0,18})/stream").matchEntire(url.encodedPath)?.groupValues?.get(1)?.toLongOrNull() ?: return null
        return null to id
    }
    val track = Regex("/$API/mv/([1-9][0-9]{0,18})/stream").matchEntire(url.encodedPath)?.groupValues?.get(1)?.toLongOrNull() ?: return null
    val video = url.queryParameter("v")?.takeIf { it.matches(Regex("[1-9][0-9]{0,18}")) }?.toLongOrNull() ?: return null
    return if (url.querySize == 1) track to video else null
}
internal data class Server(val address: HttpUrl, val name: String, val pin: String, val web: Boolean = false) {
    // 离线打开时仍保留这条线路，所有带凭据的客户端共用同一个开关，包括改音质后。
    @Volatile var verifyBeforeUse = false
}
internal data class TvLink(
    val server: Server,
    val token: String,
    val alternate: Server? = null,
    val homeKbps: Int = 0,
    val awayKbps: Int = 320,
) {
    /** 当前生效的取流码率（0 为原文件；在家默认原文件，在外默认 320k）。 */
    val activeKbps: Int get() = if (server.web) awayKbps else homeKbps
    val hasBothRoutes: Boolean get() = alternate != null && alternate.address != server.address
}
internal data class TvNetworkInfo(val homeUrl: String, val awayUrl: String, val awayRemoved: List<String> = emptyList(), val tvPort: Int = 18562)

/**
 * 按服务端下发的地址算出第二个地址。服务端没有时保留原来的，只有管理员删掉的那个才去掉。
 * 在家地址换成电视直连接口：主机用服务端的，端口用服务端报的；接口没开就不动。
 */
internal fun TvLink.nextAlternate(info: TvNetworkInfo): Server? {
    if (server.web) {
        val host = info.homeUrl.toHttpUrlOrNull()?.host ?: return alternate
        if (info.tvPort !in 1..65535 || alternate?.web == false && alternate.address.host == host) return alternate
        return Server(HttpUrl.Builder().scheme("https").host(host).port(info.tvPort).build(), server.name, server.pin)
    }
    val away = info.awayUrl.takeIf { it.startsWith("https://", ignoreCase = true) }?.let(::serverAddress)
    if (away != null) return Server(away, server.name, server.pin, web = true)
    return alternate?.takeUnless { it.web && it.address.toString().trimEnd('/') in info.awayRemoved }
}
internal data class PairAttempt(val server: Server, val id: String, val seed: String, val token: String) {
    val code get() = pairCode(server.pin, id, seed, sha256(token))
}
internal data class NasTrack(val id: Long, val title: String, val artist: String, val album: String, val albumId: String, val duration: Long,
                             val cover: String = "", val online: String = "", val source: String = "", val restricted: Boolean = false, val note: String = "", val dead: String = "",
                             val origin: String = "", val byName: Boolean = false,
                             /** 外文歌的中文译名，只在搜索结果里显示。 */
                             val also: String = "",
                             /** 在线结果里服务端 restricted=true 的原始会员或付费标记；放不了的原因另看 [dead]。 */
                             val memberOnly: Boolean = false)
internal data class ListeningQueue(val tracks: List<NasTrack>, val playlist: String = "", val title: String = "", val ordered: Boolean = false,
                                   val resumeIndex: Int = -1, val resumePosition: Long = 0, val shuffled: Boolean = false,
                                   val about: ListAbout? = null, val total: Int = tracks.size, val offset: Int = 0,
                                   val startIndex: Int = resumeIndex.coerceAtLeast(0), val entries: Boolean = false)

/** 只在浏览或发起播放时请求一段。车机存歌、转存和加入歌单仍用整份。 */
internal data class TvSelection(
    val trackId: Long = 0, val online: String = "", val order: String = "",
    val shuffle: Boolean = false, val restart: Boolean = false, val browse: Int? = null,
)

internal const val TV_BROWSE_PAGE = 500
internal data class FolderPage(val offset: Int = 0, val query: String = "")

/** 列表的来历：怎么来的、歌从哪来、为什么这么排，服务端写好，各端照着显示。 */
internal data class ListAbout(val summary: String, val points: List<String>) {
    companion object {
        fun from(root: JSONObject?): ListAbout? {
            val o = root?.optJSONObject("about") ?: return null
            val summary = o.optString("summary").takeIf { it.isNotBlank() } ?: return null
            val arr = o.optJSONArray("points")
            return ListAbout(summary, buildList { if (arr != null) for (i in 0 until arr.length()) arr.optString(i).takeIf { it.isNotBlank() }?.let(::add) })
        }
    }
}
/** 全部歌曲的一页，与网页同一份服务端分页。 */
internal data class TrackCatalog(val items: List<NasTrack>, val page: Int, val pages: Int, val total: Int)
internal data class SearchResults(
    val tracks: List<NasTrack>,
    val unavailable: List<String> = emptyList(),
    /** 服务端给出的原始分页游标，和隐藏会员后的可见行无关。 */
    val page: Int = 1,
    val more: Boolean = false,
)
internal fun searchSongKey(track: NasTrack): String =
    track.online.ifBlank { "${track.id}\u0000${track.title}\u0000${track.artist}" }
/** 同一首在线结果只留先到的一份，保持平台返回顺序和原始字段。 */
internal fun dedupeSearchTracks(tracks: List<NasTrack>): List<NasTrack> {
    val seen = HashSet<String>()
    return tracks.filter { seen.add(searchSongKey(it)) }
}
private const val MAX_ONLINE_SEARCH_PAGE = 10
internal fun onlineSearchHasMore(page: Int, more: Boolean) = more && page in 1 until MAX_ONLINE_SEARCH_PAGE

internal fun onlineSearchResults(result: JSONObject, requestedPage: Int): SearchResults {
    val tracks = dedupeSearchTracks(result.optJSONArray("songs").objects().map(::onlineSearchTrack))
    val unavailable = result.optJSONArray("sources").objects()
        .filter { it.optString("state") in setOf("error", "timeout", "open") }
        .map { it.getString("source") }.distinct()
    val page = if (result.isNull("page")) requestedPage else result.optInt("page")
    return SearchResults(tracks, unavailable, page, onlineSearchHasMore(page, result.optBoolean("more")))
}

/** 只按原始页码和 more 翻页。整页重复或被隐藏，后面仍可能有新歌。 */
internal fun mergeOnlineSearch(old: SearchResults, next: SearchResults): SearchResults {
    if (next.page <= old.page || next.page !in 1..MAX_ONLINE_SEARCH_PAGE) return old.copy(more = false)
    val seen = old.tracks.mapTo(HashSet(), ::searchSongKey)
    val added = next.tracks.filter { seen.add(searchSongKey(it)) }
    return SearchResults(
        tracks = old.tracks + added,
        unavailable = (old.unavailable + next.unavailable).distinct(),
        page = next.page,
        more = onlineSearchHasMore(next.page, next.more),
    )
}
internal data class Collection(val title: String, val source: String, val id: String = "", val name: String = "", val artist: String = "", val cover: String = "", val count: Int = 0,
                                 val local: Boolean = false, val readOnly: Boolean = false)

internal val Collection.onlineList get() = source == "playlist" &&
    (id.startsWith("album:") || id.startsWith("artist:") || id.startsWith("mirror:"))
internal val NasTrack.canPlay get() = !restricted && !memberOnly && dead.isBlank() && (id > 0 || online.isNotBlank())
internal data class Shelf(
    val picks: List<NasTrack>,
    val collections: List<Collection>,
    val foldersEnabled: Boolean = false,
    val foldersAvailable: Boolean = false,
)

internal data class TvFolderNode(
    val id: String,
    val parentId: String = "",
    val name: String,
    val source: String = "",
    val sourceName: String = "",
    val cover: String = "",
    val previewCovers: List<String> = emptyList(),
    val directTracks: Int = 0,
    val totalTracks: Int = 0,
    val childCount: Int = 0,
    val randomExcluded: Boolean = false,
    val inheritedExcluded: Boolean = false,
    val directMvs: Int = 0,
    val totalMvs: Int = 0,
)

internal data class TvFolderBreadcrumb(val id: String, val name: String)

internal data class TvFolderDetail(
    val folder: TvFolderNode,
    val breadcrumbs: List<TvFolderBreadcrumb>,
    val children: List<TvFolderNode>,
    val tracks: List<NasTrack>,
    val ordered: Boolean = false,
    val remember: Boolean = false,
    val randomExcluded: Boolean = false,
    val inheritedFromName: String = "",
    val resumeIndex: Int = -1,
    val resumeTitle: String = "",
    val resumePositionMs: Long = 0L,
    val resumeRecursive: Boolean = false,
    val resumeTrackId: Long = 0L,
    val videos: List<MvItem> = emptyList(),
    val trackOffset: Int = 0,
    val trackTotal: Int = tracks.size,
)
/** 在线搜到的一张专辑或一位歌手：和网页一样当只读歌单打开、放，编号是「album:酷我:1287」这样的。 */
internal data class OnlineShelf(val kind: String, val id: String, val source: String, val name: String, val artist: String,
                                val cover: String, val songs: Int, val albums: Int, val released: Long, val origin: String = "") {
    val list get() = "$kind:$source:$id"
    val collection get() = Collection(name, "playlist", list, artist = if (kind == "album") artist else "", cover = cover, count = songs)
}
/** 一页在线专辑或歌手，more 是后面还有。 */
internal data class OnlinePage(val items: List<OnlineShelf>, val total: Int, val more: Boolean, val page: Int)
/** What a song really plays as: "FLAC 16bit 44.1kHz", "MP3 128k". */
internal data class TvTech(
    val label: String,
    val tier: String,
    val known: Boolean,
    val origin: String = "",
    val originName: String = "",
    val brand: String = "",
    val upstream: String = "",
    val source: String = "",
    val originalFormat: String = "",
) {
    val shown get() = when (tier) { "hires" -> "高解析 $label"; "lossless" -> "无损 $label"; else -> label }
}
/** 榜单：一个平台（网易云、酷我、酷狗、QQ 音乐）和它的几张榜。plays 为 false 的（QQ）放不了自己的歌，按歌名去别处找。 */
internal data class ChartPlatform(val key: String, val name: String, val plays: Boolean, val charts: List<ChartRef>)
internal data class ChartRef(val key: String, val title: String)
/** 榜上的一首：曲库有的带 track，在线能放的带 key，都没有就是放不了。 */
internal data class ChartEntry(val rank: Int, val title: String, val artist: String, val album: String, val duration: Long, val state: String,
                               val track: NasTrack?, val cover: String, val key: String, val source: String, val byName: Boolean, val origin: String = "", val blocked: Boolean = false) {
    /** 放给电视自己的那一首；放不了的是 null。 */
    val playable: NasTrack? get() = if (blocked) null else if (state == "library") track?.takeIf { it.canPlay } else if (state == "online" && key.isNotBlank())
        NasTrack(0, title, artist, album, "", duration, cover = cover, online = key, source = source, origin = origin, byName = byName) else null
}
internal data class ChartPage(val entries: List<ChartEntry>, val total: Int, val library: Int, val online: Int, val synced: Long, val about: ListAbout? = null)
/** 一首在线歌的预载情况；source、origin 是实际用的那一份，别家或服务器代放时才有。 */
internal data class TvPrep(val state: String, val why: String, val source: String, val origin: String)
internal data class TvVersion(val track: NasTrack, val tech: TvTech, val error: String)
internal data class TrackLyrics(val lines: List<LyricLine>, val offset: Long)
internal data class TvLyricCandidate(
    val id: String,
    val origin: String,
    val source: String,
    val originPlatform: String,
    val sourceLabel: String,
    val title: String,
    val artist: String,
    val album: String,
    val durationMs: Long,
    val format: String,
    val formatLabel: String,
    val lineCount: Int,
    val preview: String,
    val lyrics: String,
    val selected: Boolean,
)
internal data class TvLyricCandidates(val selected: String, val query: String, val items: List<TvLyricCandidate>)
/** 一台可以跟随的设备：kind 是 speaker 或 tv，state 是 playing、paused、idle、offline；at 是收到它的时刻。 */
internal data class FollowDevice(val id: String, val name: String, val kind: String, val state: String, val song: NasTrack?,
                                 val position: Long, val duration: Long, val at: Long = android.os.SystemClock.elapsedRealtime()) {
    val playing get() = state == "playing"
    val sounding get() = song != null && (state == "playing" || state == "paused")
}
internal fun followDevice(o: JSONObject) = FollowDevice(o.optString("id"), o.optString("name").ifBlank { "未命名设备" }, o.optString("kind"), o.optString("state"),
    o.optJSONObject("song")?.let { NasTrack(it.optLong("id"), it.optString("title"), it.optString("artist"), it.optString("album"), it.optString("album_id"),
        it.optLong("duration_ms"), it.optString("cover"), it.optString("online"), it.optString("source"),
        origin = it.optString("origin"), byName = it.optBoolean("by_name")) }?.takeIf { it.title.isNotBlank() },
    o.optLong("position_ms").coerceAtLeast(0), o.optLong("duration_ms").coerceAtLeast(0))
internal class TvHttpError(val status: Int, message: String, val code: String = "") : IOException(message) {
    // 网关和 Wi-Fi 登录页也会答 401。只有电视接口的明确拒绝能解除配对。
    val pairingRejected get() = status == 401 && code == "tv_unauthorized"
}
private const val MAX_APP = 80L shl 20

/** The app of the server's version, as the server has it ready (see internal/update/tv.go). */
internal data class TvApp(val version: String, val abi: String, val phase: String, val done: Long, val total: Long, val size: Long, val sha256: String, val error: String) {
    companion object {
        fun of(o: JSONObject) = TvApp(o.optString("version"), o.optString("abi"), o.optString("phase"), o.optLong("done"), o.optLong("total"),
            o.optLong("size"), o.optString("sha256"), o.optString("error"))
    }
}

private val random = SecureRandom()
private fun ByteArray.hex() = joinToString("") { "%02x".format(Locale.ROOT, it.toInt() and 255) }
private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
private fun sha256(s: String) = sha256(s.toByteArray(Charsets.UTF_8)).hex()
internal fun pairCode(pin: String, id: String, seed: String, tokenHash: String): String {
    val bytes = sha256("TrackFerry TV v1\n$pin\n$id\n$seed\n$tokenHash".toByteArray())
    return BigInteger(1, bytes.copyOf(8)).mod(BigInteger.valueOf(1_000_000)).toString().padStart(6, '0')
}

// Only an unauthenticated info probe can learn a key. All subsequent requests use an exact SPKI pin.
private class ServerTrust(private val expected: String?) : X509TrustManager {
    @Volatile var observed: String? = null
        private set

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) { throw CertificateException("Unexpected client certificate") }
    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        val leaf = chain?.firstOrNull() ?: throw CertificateException("Server key missing")
        leaf.checkValidity()
        val actual = sha256(leaf.publicKey.encoded).hex()
        if (expected != null && expected != actual) throw CertificateException("TrackFerry identity changed")
        observed = actual
    }
}

private fun client(trust: ServerTrust?): OkHttpClient {
    // 同一台 NAS 上同时有音频流、转存状态、封面、歌词和热评请求；提高同主机并发上限，防止媒体流和 acquire 被封面/热评堵超时。
    val dispatcher = okhttp3.Dispatcher().apply {
        maxRequests = 64
        maxRequestsPerHost = 24
    }
    val builder = OkHttpClient.Builder().dispatcher(dispatcher)
        .followRedirects(false).followSslRedirects(false)
        .connectTimeout(4, TimeUnit.SECONDS).readTimeout(12, TimeUnit.SECONDS)
    if (trust == null) return builder.build()
    val tls = SSLContext.getInstance("TLS")
    tls.init(null, arrayOf(trust), random)
    return builder.sslSocketFactory(tls.socketFactory, trust)
        .hostnameVerifier { _, _ -> trust.observed != null }
        .build()
}

private fun Server.transport() = client(if (web) null else ServerTrust(pin))

internal fun serverAddress(raw: String): HttpUrl? {
    val entered = raw.trim()
    if (entered.isEmpty()) return null
    val explicit = "://" in entered
    val url = (if (explicit) entered else "https://$entered").toHttpUrlOrNull() ?: return null
    if (url.username.isNotEmpty() || url.password.isNotEmpty() || url.query != null || url.fragment != null) return null
    if (!explicit && url.encodedPath != "/") return null
    val hasPort = entered.substringBefore('/').substringAfterLast(']').contains(':')
    return if (!explicit && !hasPort) url.newBuilder().port(18562).build() else url
}

/** 完整网址走网页端口，裸主机仍走固定公钥的电视直连端口。 */
internal fun webAddress(raw: String): HttpUrl? = serverAddress(raw)?.takeIf { "://" in raw }

internal object TvClient {
    fun probe(address: HttpUrl, expected: String? = null, web: Boolean = false, webClient: OkHttpClient? = null): Server {
        require(web || address.isHttps)
        val trust = if (web) null else ServerTrust(expected)
        // 反代可以复用原来的系统信任链。直连每次单独握手，核对这次实际看到的公钥。
        val reuse = webClient?.takeIf { web }
        val probe = reuse ?: client(trust)
        try {
            val info = if (!CarMode.on.value) get(probe, address, "info", null) else {
                // /info 不带凭据。登录页的 401 或收到应答后读不完正文，都不能证明服务身份。
                val request = Request.Builder().url(address.newBuilder().addPathSegments("$API/info").build()).build()
                probe.newCall(request).execute().use { response ->
                    try { readJson(response) } catch (e: IOException) {
                        if (e is TvHttpError && e.status != 401) throw e
                        throw IdentityMismatch()
                    }
                }
            }
            val pin = info.getString("id")
            if (!pin.matches(Regex("[0-9a-f]{64}")) || info.optInt("protocol") != 1 ||
                expected != null && pin != expected || !web && trust?.observed != pin ||
                web != info.optBoolean("web")) throw IdentityMismatch()
            return Server(address, info.getString("name"), pin, web)
        } finally { if (reuse == null) probe.connectionPool.evictAll() }
    }

    fun begin(server: Server, name: String): PairAttempt {
        val seed = ByteArray(32).also(random::nextBytes).hex()
        val token = ByteArray(32).also(random::nextBytes).hex()
        val http = server.transport()
        try {
            val body = JSONObject().put("name", name).put("commitment", sha256(seed)).put("token_hash", sha256(token))
            val id = post(http, server.address, "pair", body).getString("id")
            if (!id.matches(Regex("[0-9a-f]{32}"))) throw IOException("配对请求无效")
            val attempt = PairAttempt(server, id, seed, token)
            status(http, attempt) // makes this code visible to the authenticated approval endpoint
            return attempt
        } finally { http.connectionPool.evictAll() }
    }

    fun awaitApproval(attempt: PairAttempt): Boolean {
        val http = attempt.server.transport()
        try { return status(http, attempt) == "approved" }
        finally { http.connectionPool.evictAll() }
    }

    fun cancel(attempt: PairAttempt) {
        val http = attempt.server.transport()
        try { post(http, attempt.server.address, "pair/cancel", proof(attempt)) }
        finally { http.connectionPool.evictAll() }
    }

    private fun proof(attempt: PairAttempt): JSONObject = JSONObject().put("id", attempt.id).put("seed", attempt.seed)

    private fun status(http: OkHttpClient, attempt: PairAttempt): String = post(http, attempt.server.address, "pair/status",
        proof(attempt)).getString("status")

    private fun post(http: OkHttpClient, address: HttpUrl, path: String, request: JSONObject): JSONObject =
        json(http, Request.Builder().url(address.newBuilder().addPathSegments("$API/$path").build())
            .post(request.toString().toRequestBody("application/json".toMediaType())).build())

    internal fun folderUrl(address: HttpUrl, id: String) =
        address.newBuilder().addPathSegments("$API/folders").addPathSegment(id.ifBlank { "root" })

    internal fun get(http: OkHttpClient, address: HttpUrl, path: String, token: String?, query: List<Pair<String, String>> = emptyList()): JSONObject {
        return json(http, request(address, path, token, query))
    }

    internal fun request(address: HttpUrl, path: String, token: String?, query: List<Pair<String, String>>): Request {
        val url = address.newBuilder().addPathSegments("$API/$path")
        for ((k, v) in query) url.addQueryParameter(k, v)
        val req = Request.Builder().url(url.build())
        if (token != null) req.header("Authorization", "Bearer $token")
        return req.build()
    }

    internal fun json(http: OkHttpClient, request: Request, preload: NextRequest? = null): JSONObject =
        http.newCall(request).also { preload?.track(it) }.execute().use(::readJson)

    internal fun body(response: Response): okhttp3.ResponseBody {
        val body = response.body ?: throw IOException("服务器没有返回数据")
        if (!response.isSuccessful) {
            val detail = runCatching { JSONObject(response.peekBody(8192).string()) }.getOrNull()
            throw TvHttpError(response.code, detail?.optString("message")?.takeIf { it.isNotBlank() } ?: "服务器暂不可用（${response.code}）", detail?.optString("error").orEmpty())
        }
        return body
    }

    private fun readJson(response: Response): JSONObject {
        body(response)
        val content = response.peekBody(32L * 1024 * 1024 + 1)
        if (content.contentLength() > 32L * 1024 * 1024) throw IOException("曲库响应过大")
        return JSONObject(content.string())
    }
}

internal class IdentityMismatch : IOException("服务身份或版本不匹配")

internal fun needsVerification(error: Throwable?) = error == null || generateSequence(error) { it.cause }.any {
    it is TvHttpError || it is IdentityMismatch || it is javax.net.ssl.SSLException || it is CertificateException || it is org.json.JSONException
}

internal fun Server.guarded(client: OkHttpClient): OkHttpClient = client.newBuilder().apply {
    interceptors().add(0) { chain ->
        if (verifyBeforeUse) throw IOException("还没认出这台服务器")
        chain.proceed(chain.request())
    }
}.build()

internal class NasConnection(val link: TvLink, private val transport: OkHttpClient = link.server.transport()) {
    // 只在同一连接的首页和播放页间复用，不同服务器的曲目编号可以相同。
    val lyricCache = LruCache<String, TrackLyrics>(16)
    val techCache = LruCache<String, TvTech>(20)
    val commentCache = LruCache<String, TvComments>(8)
    private val art = object : LruCache<String, Bitmap>(28 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
    }
    // 开车机前建好的连接也可能碰到登录页。关闭时沿用电视原来的客户端和超时。
    private class Clients(val http: OkHttpClient) {
        val patient by lazy { http.newBuilder().readTimeout(35, TimeUnit.SECONDS).build() }
        val batchHttp by lazy { http.newBuilder().readTimeout(105, TimeUnit.SECONDS).build() }
        val videoHttp by lazy { http.newBuilder().readTimeout(20, TimeUnit.SECONDS).build() }
        val audioHttp by lazy { http.newBuilder().readTimeout(35, TimeUnit.SECONDS).build() }
    }
    // 存歌可能要等服务端转完整首（上限三分钟），播放器仍用原来的 35 秒。
    private val keepHttp by lazy { car.http.newBuilder().readTimeout(210, TimeUnit.SECONDS).build() }
    private val tv = Clients(transport)
    private val car by lazy { Clients(link.server.guarded(transport)) }
    private val clients get() = if (CarMode.on.value || link.server.verifyBeforeUse) car else tv
    private val http get() = clients.http
    private fun get(path: String, vararg query: Pair<String, String>) = TvClient.get(http, link.server.address, path, link.token, query.toList())
    fun shelf(batch: Long): Shelf {
        val result = get("shelf", "batch" to batch.toString())
        val lists = mutableListOf(Collection("我喜欢的音乐", "favorites", count = result.optInt("favorite_count")))
        result.optJSONArray("albums").objects().forEach { lists += Collection(it.getString("name"), "album", it.getString("id"), artist = it.optString("artist"), cover = it.optString("cover"), count = it.optInt("tracks")) }
        result.optJSONArray("artists").objects().forEach { lists += Collection(it.getString("name"), "artist", name = it.getString("name"), cover = it.optString("cover"), count = it.optInt("tracks")) }
        val playlists = try { playlists() }
        catch (e: TvHttpError) { if (e.status == 502) emptyList() else throw e }
        lists += playlists
        val enabled = result.optBoolean("folders_enabled")
        // 首页还没报可用时，按目录摘要确认一次，只有 MV 也能进。不拉整棵树。
        val available = result.optBoolean("folders_available") || enabled && try {
            get("folders/tree", "summary" to "1").optBoolean("available")
        } catch (e: TvHttpError) {
            if (e.status == 401) throw e
            false
        } catch (_: IOException) { false }
        catch (_: org.json.JSONException) { false }
        return Shelf(
            result.optJSONArray("picks").tracks(),
            lists,
            foldersEnabled = enabled,
            foldersAvailable = available,
        )
    }

    private fun parseFolderNode(o: JSONObject): TvFolderNode {
        val previews = mutableListOf<String>()
        val arr = o.optJSONArray("preview_covers")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val v = arr.optString(i).trim()
                if (v.isNotEmpty()) previews += v
            }
        }
        return TvFolderNode(
            id = o.optString("id"),
            parentId = o.optString("parent_id"),
            name = o.optString("name"),
            source = o.optString("source"),
            sourceName = o.optString("source_name"),
            cover = o.optString("cover"),
            previewCovers = previews,
            directTracks = o.optInt("direct_tracks"),
            totalTracks = o.optInt("total_tracks"),
            directMvs = o.optInt("direct_mvs"),
            totalMvs = o.optInt("total_mvs"),
            childCount = o.optInt("child_count"),
            randomExcluded = o.optBoolean("random_excluded"),
            inheritedExcluded = o.optBoolean("inherited_excluded"),
        )
    }

    private data class SongRows(
        val header: JSONObject, val children: List<TvFolderNode>, val tracks: List<NasTrack>, val videos: List<MvItem>,
    )

    // 文件夹和播放列表可能超过普通 JSON 响应的上限。只给单行建临时对象，元数据可以在歌曲之后到达。
    private suspend fun readSongs(
        request: Request,
        preview: ((TvFolderDetail) -> Unit)? = null, page: FolderPage? = null,
    ): SongRows = withContext(Dispatchers.IO) {
        val call = http.newCall(request)
        suspendCancellableCoroutine { pending ->
            pending.invokeOnCancellation { call.cancel() }
            pending.resumeWith(runCatching { call.execute().use { readSongs(it, preview, page) } })
        }
    }

    private fun readSongs(
        response: Response, preview: ((TvFolderDetail) -> Unit)?, page: FolderPage?,
    ): SongRows {
        val tracks = ArrayList<NasTrack>()
        val children = ArrayList<TvFolderNode>()
        val videos = ArrayList<MvItem>()
        val header = JsonObject()
        JsonReader(TvClient.body(response).charStream()).use { input ->
            input.beginObject()
            while (input.hasNext()) {
                val name = input.nextName()
                when (name) {
                    "tracks" -> tracks.clear()
                    "children" -> children.clear()
                    "videos" -> videos.clear()
                    else -> {
                        header.add(name, JsonParser.parseReader(input))
                        continue
                    }
                }
                if (input.peek() == JsonToken.NULL) {
                    input.skipValue()
                    continue
                }
                // 旧服务端会先写目录头，再分批写整层歌曲。只保留当前页，继续读完校验总数和尾部字段。
                val legacy = page?.takeIf { name == "tracks" && !header.has("track_from") &&
                    (header.getAsJsonObject("folder")?.get("direct_tracks")?.asInt ?: 0) > MAX_QUEUE }
                var rows = 0
                var matches = 0
                input.beginArray()
                while (input.hasNext()) {
                    if (input.peek() != JsonToken.BEGIN_OBJECT) {
                        input.skipValue()
                    } else if (name == "children") {
                        children.add(parseFolderNode(input.readRow()))
                    } else if (name == "videos") {
                        val row = input.readRow()
                        if (row.optLong("id") > 0) videos.add(mvItem(row))
                    } else {
                        rows++
                        if (legacy != null) {
                            if (legacy.query.isEmpty() && matches++ !in legacy.offset until legacy.offset + TV_BROWSE_PAGE) {
                                input.skipValue()
                                continue
                            }
                            val row = input.readRow()
                            if (legacy.query.isNotEmpty() && (!row.optString("title").contains(legacy.query, true) ||
                                    matches++ !in legacy.offset until legacy.offset + TV_BROWSE_PAGE)) continue
                            tracks.add(song(row))
                        } else {
                            if (tracks.size == MAX_QUEUE && (page != null || response.request.url.queryParameter("window") == "1"))
                                throw TvHttpError(400, "列表超过 20,000 首，请更新服务端", "large_queue")
                            tracks.add(song(input.readRow()))
                        }
                        if (tracks.size == 64 && preview != null && header.has("folder")) {
                            val meta = JSONObject(header.toString())
                            if (meta.optJSONObject("folder")?.optInt("direct_tracks") ?: 0 > 512) {
                                preview(folder(meta, children.toList(), tracks.toList(), videos.toList()))
                            }
                        }
                    }
                }
                input.endArray()
                if (legacy != null) {
                    check(rows == header.getAsJsonObject("folder").get("direct_tracks").asInt) { "文件夹数据不完整" }
                    header.addProperty("track_from", legacy.offset)
                    header.addProperty("track_total", matches)
                }
            }
            input.endObject()
            check(input.peek() == JsonToken.END_DOCUMENT) { "曲库数据不完整" }
        }
        return SongRows(JSONObject(header.toString()), children, tracks, videos)
    }

    suspend fun folderDetail(id: String = "", childSort: String = "name", sort: String = "", page: FolderPage = FolderPage(), onPreview: ((TvFolderDetail) -> Unit)? = null): TvFolderDetail {
        val url = TvClient.folderUrl(link.server.address, id).addQueryParameter("track_from", page.offset.toString())
        if (page.query.isNotBlank()) url.addQueryParameter("track_q", page.query)
        if (childSort.isNotBlank()) url.addQueryParameter("child_sort", childSort)
        if (sort.isNotBlank()) url.addQueryParameter("sort", sort)
        val (r, children, tracks, videos) = readSongs(Request.Builder().url(url.build())
            .header("Authorization", "Bearer ${link.token}").build(), onPreview, page)
        val node = r.optJSONObject("folder")
        val expected = if (r.has("track_from")) minOf(TV_BROWSE_PAGE, r.getInt("track_total") - r.getInt("track_from"))
            else node?.optInt("direct_tracks", tracks.size)
        check(node != null && !node.isNull("id") && node.optString("id").isNotBlank() && expected == tracks.size) { "文件夹数据不完整" }
        return folder(r, children, tracks, videos)
    }

    private fun folder(r: JSONObject, children: List<TvFolderNode>, tracks: List<NasTrack>, videos: List<MvItem>): TvFolderDetail {
        val folder = parseFolderNode(r.optJSONObject("folder") ?: JSONObject())
        val breadcrumbs = r.optJSONArray("breadcrumbs").objects().map { TvFolderBreadcrumb(it.optString("id"), it.optString("name")) }
        val rules = r.optJSONObject("listening")
        val inherited = r.optJSONObject("inherited_random_excluded_from")?.optString("name").orEmpty()
        val resume = r.optJSONObject("resume")
        return TvFolderDetail(
            folder = folder,
            breadcrumbs = breadcrumbs,
            children = children,
            tracks = tracks,
            videos = videos,
            trackOffset = r.optInt("track_from"),
            trackTotal = r.optInt("track_total", tracks.size),
            ordered = rules?.optBoolean("ordered") == true,
            remember = rules?.optBoolean("remember") == true,
            randomExcluded = r.optBoolean("random_excluded"),
            inheritedFromName = inherited,
            resumeIndex = resume?.optInt("index", -1) ?: -1,
            resumeTitle = resume?.optString("title").orEmpty(),
            resumePositionMs = resume?.optLong("position_ms", 0L) ?: 0L,
            resumeRecursive = resume?.optBoolean("recursive") == true,
            resumeTrackId = resume?.optLong("track_id") ?: 0L,
        )
    }
    fun search(q: String, online: Boolean = false, page: Int = 1): SearchResults {
        if (!online) return SearchResults(get("search", "q" to q).optJSONArray("tracks").tracks())
        val result = get("online", "q" to q, "page" to page.toString())
        sourceLabels()
        return onlineSearchResults(result, page)
    }
    /** 在线的专辑（kind = "album"）或歌手（"artist"），一页 20 个，与网页搜索页同一份。 */
    fun onlineShelves(kind: String, q: String, page: Int = 1): OnlinePage {
        val r = get("online/${kind}s", "q" to q, "page" to page.toString())
        return OnlinePage(r.optJSONArray("items").objects().map {
            OnlineShelf(it.optString("kind", kind), it.getString("id"), it.getString("source"), it.optString("name"), it.optString("artist"),
                it.optString("cover"), it.optInt("songs"), it.optInt("albums"), it.optLong("released_ms"), it.optString("origin"))
        }, r.optInt("total"), r.optBoolean("more"), r.optInt("page", page))
    }
    fun charts() = get("charts").optJSONArray("platforms").objects().map { p ->
        ChartPlatform(p.getString("key"), p.optString("name"), p.optBoolean("plays", true),
            p.optJSONArray("charts").objects().map { ChartRef(it.getString("key"), it.optString("title")) })
    }
    /** 一个平台的每张榜里曲库有几首。 */
    fun chartCounts(platform: String): Map<String, Int> = get("charts/$platform").optJSONArray("charts").objects()
        .filter { it.optString("error").isEmpty() }
        .associate { it.getString("key") to (it.optJSONObject("summary")?.optInt("library") ?: 0) }
    fun chart(platform: String, key: String): ChartPage {
        val r = get("charts/$platform/$key")
        val s = r.optJSONObject("summary") ?: JSONObject()
        val entries = r.optJSONArray("entries").objects().mapIndexed { i, e ->
            ChartEntry(i + 1, e.optString("title"), e.optString("artist"), e.optString("album"), e.optLong("duration_ms"), e.optString("state"),
                e.optJSONObject("track")?.let { JSONArray().put(it) }.tracks().firstOrNull(),
                e.optString("cover"), e.optString("key"), e.optString("source"), e.optBoolean("by_name"), e.optString("origin"),
                e.optBoolean("restricted") || e.optString("why").isNotBlank() || e.optString("dead").isNotBlank())
        }
        return ChartPage(entries, s.optInt("total", entries.size), s.optInt("library"), s.optInt("online"), r.optLong("synced_ms"), ListAbout.from(r))
    }
    /** 把榜单现在的样子存成歌单，回名字和存了几首。 */
    fun saveChart(platform: String, key: String): Pair<String, Int> {
        val r = post("charts/$platform/$key/save", JSONObject().put("name", ""))
        return (r.optJSONObject("list")?.optString("name").orEmpty()) to r.optInt("added")
    }
    /** 全部歌曲的一页（50 首）：sort 为 name 按歌名，否则按收录时间从新到旧。 */
    fun allTracks(page: Int, sort: String): TrackCatalog = get("tracks", "page" to page.toString(), "sort" to sort).let {
        TrackCatalog(it.optJSONArray("items").tracks(), it.optInt("page", page), it.optInt("pages", 1).coerceAtLeast(1), it.optInt("total"))
    }
    fun playlists() = get("playlists", "source" to "all").optJSONArray("playlists").objects().map {
        Collection(it.getString("name"), "playlist", it.getString("guid"), artist = it.optString("from"),
            cover = it.optString("coverId").takeUnless { value -> value == "null" }.orEmpty(), count = it.optInt("trackCount"),
            local = it.optBoolean("local"), readOnly = it.optBoolean("read_only"))
    }
    /** 曲库或在线歌的收藏状态和所在位置。 */
    fun favoriteState(song: SongRef): FavoriteState = parseFavoriteState(
        if (song.online) get("online/favorite", "key" to song.key)
        else get("tracks/${song.track}/favorite")
    )
    /** 收藏或取消收藏一首歌。targets 为空表示全部适用位置，非空表示指定位置或重试失败项。 */
    fun writeFavorite(song: SongRef, on: Boolean, targets: List<String> = emptyList()): FavoriteWrite {
        val body = JSONObject().put("on", on)
        if (song.online) body.put("key", song.key)
        if (targets.isNotEmpty()) body.put("targets", JSONArray(targets))
        val path = if (song.online) "online/favorite" else "tracks/${song.track}/favorite"
        return parseFavoriteWrite(write("PUT", path, body), on, targets)
    }
    /**
     * 把一首歌加进一张或几张歌单，和网页同一份：曲库的歌给 id，在线歌给 key；
     * 在线歌加进飞牛等曲库服务器的歌单时，服务器先转存再加，那一处回 queued。
     */
    fun writePlaylists(ids: List<String>, song: SongRef): List<WriteTarget> {
        val body = JSONObject().put("ids", JSONArray(ids)).put("song", song.json())
        return slowPost("lists/playlist-writes", body).optJSONArray("targets").objects().map(::writeTarget)
    }
    fun writeTrackBatch(id: String, tracks: List<Long>): List<WriteTarget> {
        require(tracks.size in 1..2000)
        val songs = JSONArray().apply { tracks.forEach { put(SongRef(it).json()) } }
        val body = JSONObject().put("ids", JSONArray(listOf(id))).put("songs", songs)
        val reply = slowPost("lists/playlist-writes/batch", body, clients.batchHttp)
        return reply.optJSONArray("targets").objects().map(::writeTarget)
    }
    /** 转存的概况：能不能转存、最近的任务各到哪一步。 */
    fun acquire() = TvAcquire.of(get("acquire"))
    /** 把一首在线歌加进转存队列，回这首的任务和新的概况。 */
    fun enqueueAcquire(track: NasTrack): Pair<TvAcquireTask?, TvAcquire> {
        val result = enqueueAcquireBatch(listOf(track))
        if (result.problem != null) throw result.problem
        return result.tasks.firstOrNull() to result.overview
    }

    /** 数量和编码后字节数同时受限。后续分片出错时保留已确认结果，并刷新任务状态。 */
    fun enqueueAcquireBatch(tracks: List<NasTrack>): AcquireBatchResult {
        val songs = tracks.filter { it.id <= 0 && (it.online.isNotBlank() || it.title.isNotBlank()) }
            .distinctBy { it.online.ifBlank { it.title + "\u0000" + it.artist } }
        val added = mutableListOf<TvAcquireTask>()
        var overview: TvAcquire? = null
        var confirmed = 0
        var pending = 0
        try {
            while (confirmed < songs.size) {
                val arr = JSONArray()
                var bytes = 12
                for (track in songs.subList(confirmed, minOf(confirmed + 50, songs.size))) {
                    val song = JSONObject().put("title", track.title).put("artist", track.artist).put("album", track.album)
                    if (track.online.isNotBlank() && !track.byName) song.put("key", track.online)
                    val size = song.toString().toByteArray().size + 1
                    // 旧服务端的上限为 16 KiB。单首超过时单独提交，由新服务端校验。
                    if (arr.length() > 0 && bytes + size > 16 * 1024) break
                    arr.put(song)
                    bytes += size
                }
                if (Thread.currentThread().isInterrupted) throw kotlinx.coroutines.CancellationException("已取消转存")
                pending = arr.length()
                val r = slowPost("acquire/tasks", JSONObject().put("songs", arr))
                val tasks = r.getJSONArray("tasks").objects().map(TvAcquireTask::of)
                if (tasks.size != pending) throw IOException("转存结果不完整")
                added += tasks
                confirmed += pending
                pending = 0
                overview = TvAcquire.of(r.getJSONObject("overview"))
            }
        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Exception) {
            if (e is TvHttpError && e.status == 401) throw e
            if (Thread.currentThread().isInterrupted) throw kotlinx.coroutines.CancellationException("已取消转存")
            if (songs.size == 1) throw e
            val latest = try { acquire() } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
                catch (_: Exception) { overview ?: throw e }
            return AcquireBatchResult(added, latest, pending, songs.size - confirmed - pending, e)
        }
        return AcquireBatchResult(added, overview ?: acquire())
    }
    fun addToPlaylist(guid: String, id: Long): Boolean {
        val path = link.server.address.newBuilder().addPathSegments("$API/playlists").addPathSegment(guid).addPathSegment("tracks").build()
        return write("POST", path, JSONObject().put("track_id", id)).getBoolean("changed")
    }
    private fun write(method: String, path: String, data: JSONObject) =
        write(method, link.server.address.newBuilder().addPathSegments("$API/$path").build(), data)
    private fun write(method: String, url: HttpUrl, data: JSONObject): JSONObject = TvClient.json(http, Request.Builder()
        .url(url).header("Authorization", "Bearer ${link.token}")
        .method(method, data.toString().toRequestBody("application/json".toMediaType())).build())
    private fun post(path: String, data: JSONObject): JSONObject = write("POST", path, data)
    /** 写歌单这类服务器要多等一会儿的：读超时放到 35 秒。 */
    private fun slowPost(path: String, data: JSONObject, transport: OkHttpClient = clients.patient): JSONObject = TvClient.json(transport, Request.Builder()
        .url(link.server.address.newBuilder().addPathSegments("$API/$path").build()).header("Authorization", "Bearer ${link.token}")
        .post(data.toString().toRequestBody("application/json".toMediaType())).build())
    fun verifyServer() {
        val server = link.server
        TvClient.probe(server.address, server.pin, server.web, if (CarMode.on.value) transport else null)
    }
    fun sync(data: JSONObject): JSONObject {
        val server = link.server
        if (server.verifyBeforeUse) {
            verifyServer()
            server.verifyBeforeUse = false
        }
        return post("sync",data)
    }
    fun resolve(refs: JSONArray) = post("resolve",JSONObject().put("items",refs)).optJSONArray("tracks").tracks()
    // 长接力已在服务端取好范围，逐行读资料，避免同时留着整棵 JSON 和两万首歌。
    suspend fun resolveWindow(refs: JSONArray): List<NasTrack> {
        val request = TvClient.request(link.server.address, "resolve", link.token, emptyList()).newBuilder()
            .post(JSONObject().put("items", refs).toString().toRequestBody("application/json".toMediaType())).build()
        return readSongs(request).tracks.also { check(it.size == refs.length()) { "接力列表不完整" } }
    }
    fun pending(id: String) = get("pending", "command" to id).optBoolean("pending")
    suspend fun queue(item: Collection) = listeningQueue(item).tracks
    suspend fun listeningQueue(item: Collection, only: String = "", selection: TvSelection? = null): ListeningQueue {
        val params = mutableListOf("source" to item.source, "id" to item.id, "name" to item.name)
        if (only.isNotBlank()) params += "only" to only
        selection?.let {
            params += "window" to "1"
            if (it.trackId > 0) params += "track_id" to it.trackId.toString()
            else if (it.online.isNotBlank()) params += "online" to it.online
            if (it.order.isNotBlank()) params += "order" to it.order
            if (it.shuffle) params += "shuffle" to "1"
            if (it.restart) params += "from_start" to "1"
            if (it.browse != null) params += "browse" to it.browse.toString()
            if (it.browse != null && item.onlineList) params += "entries" to "1"
        }
        val (data, _, tracks) = readSongs(TvClient.request(link.server.address, "queue", link.token, params))
        val rules = data.optJSONObject("listening")
        val resume = data.optJSONObject("resume")
        val selected = resume?.let { saved -> tracks.indexOfFirst { track ->
            if (track.id > 0) track.id == saved.optLong("track_id") else track.online == saved.optString("online")
        } } ?: -1
        val ordered = rules?.optBoolean("ordered") == true
        val total = data.optInt("total", tracks.size)
        val browsing = selection?.browse != null && total > MAX_QUEUE
        val start = data.optInt("index", when {
            selection == null -> selected.coerceAtLeast(0)
            selection.trackId > 0 -> tracks.indexOfFirst { it.id == selection.trackId }
            selection.online.isNotEmpty() -> tracks.indexOfFirst { it.online == selection.online }
            selection.restart -> 0
            else -> selected.coerceAtLeast(0)
        })
        if (total > MAX_QUEUE && !browsing) {
            check(tracks.size == MAX_QUEUE && start in tracks.indices) { "播放列表不完整" }
            if (selection != null && (selection.trackId > 0 && tracks[start].id != selection.trackId ||
                    selection.online.isNotEmpty() && tracks[start].online != selection.online))
                throw TvHttpError(409, "歌曲已移走，请刷新列表")
        }
        return ListeningQueue(tracks, data.optString("playlist_id").takeIf { rules?.optBoolean("remember") == true }.orEmpty(),
            data.optString("name"), ordered, if (browsing) resume?.optInt("index", -1) ?: -1 else selected,
            resume?.optLong("position_ms") ?: 0, shuffled = item.source == "library_random" && !ordered,
            about = ListAbout.from(data), total = total, offset = data.optInt("from"), startIndex = start, entries = data.optBoolean("entries"))
    }
    /** Songs to go on with after one put on alone, as the browser does. */
    fun drift() = get("queue", "source" to "random").optJSONArray("tracks").tracks()
    /** Keeps this song's lyric offset on the server, for every end alike. */
    fun setLyricsOffset(id: Long, ms: Long) = write("PUT", "lyrics/$id/offset", JSONObject().put("offset_ms", ms)).optLong("offset_ms")
    fun appStatus(abi: String) = TvApp.of(get("app", "abi" to abi))
    fun prepareApp(abi: String) = TvApp.of(write("POST", link.server.address.newBuilder().addPathSegments("$API/app")
        .addQueryParameter("abi", abi).build(), JSONObject()))
    /**
     * Fetches the app the server checked and checks it once more here: the sum must be the one the
     * server read from the signed release, or the file is thrown away.
     */
    fun downloadApp(abi: String, into: java.io.File, expected: String, progress: (Long, Long) -> Unit) {
        val url = link.server.address.newBuilder().addPathSegments("$API/app/apk").addQueryParameter("abi", abi).build()
        val slow = http.newBuilder().readTimeout(60, TimeUnit.SECONDS).build()
        slow.newCall(Request.Builder().url(url).header("Authorization", "Bearer ${link.token}").build()).execute().use { response ->
            if (!response.isSuccessful) throw TvHttpError(response.code, runCatching { JSONObject(response.peekBody(8192).string()).optString("message") }
                .getOrNull()?.takeIf { it.isNotBlank() } ?: "取不到新版应用（${response.code}）")
            val sum = response.header("X-TrackFerry-SHA256").orEmpty()
            if (sum != expected || !sum.matches(Regex("[0-9a-f]{64}"))) throw IOException("新版应用的校验值不对")
            val body = response.body ?: throw IOException("服务器没有返回数据")
            val total = body.contentLength()
            if (total > MAX_APP) throw IOException("新版应用过大")
            val digest = MessageDigest.getInstance("SHA-256")
            var done = 0L
            into.outputStream().use { out ->
                body.byteStream().use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        done += n
                        if (done > MAX_APP) throw IOException("新版应用过大")
                        digest.update(buffer, 0, n)
                        out.write(buffer, 0, n)
                        progress(done, total)
                    }
                }
            }
            if (digest.digest().hex() != expected) { into.delete(); throw IOException("新版应用下载不完整，请重试") }
        }
    }
    fun originalFormat(id: Long): String {
        val data = get("tech", "track" to id.toString())
        val format = data.optString("original_format").ifBlank { data.optString("format") }.lowercase()
        if (format.isBlank() || data.optBoolean("cue") || data.optBoolean("strm") ||
            data.optBoolean("dts") && !format.startsWith("dts") ||
            format == "wma" && !LocalFormats.available ||
            data.optBoolean("compatibility") && format !in LocalFormats.supported) throw NotOriginal()
        return format
    }

    fun tech(ref: String): TvTech = (if (ref.toLongOrNull() != null) get("tech", "track" to ref) else get("tech", "online" to ref)).tech()
    fun versions(title: String, artist: String, fresh: Boolean = false): List<TvVersion> {
        sourceLabels()
        return get("versions", *listOfNotNull("title" to title, "artist" to artist, if (fresh) "fresh" to "1" else null).toTypedArray()).optJSONArray("versions").objects().map {
            TvVersion(NasTrack(it.optLong("track_id"), it.optString("title"), it.optString("artist"), it.optString("album"), "", it.optLong("duration_ms"),
                it.optString("cover"), it.optString("online"), it.optString("source"), origin = it.optString("origin")), it.optJSONObject("tech")?.tech() ?: TvTech("", "", false), it.optString("error"))
        }
    }
    fun lyrics(id: Long, preload: NextRequest? = null): TrackLyrics {
        preload?.check()
        val response = if (CarMode.on.value) CarStore.lyrics(id) {
            TvClient.json(http, TvClient.request(link.server.address, "lyrics/$id", link.token, emptyList()), preload)
                .also { preload?.check() }
        } else get("lyrics/$id")
        return response.trackLyrics()
    }
    /** 读取当前曲目的多条内置与在线歌词候选（支持自定义关键词重搜）。 */
    fun lyricsCandidates(trackId: Long?, onlineKey: String?, query: String? = null): TvLyricCandidates {
        val o = if (trackId != null) {
            get("lyrics/$trackId/candidates", *listOfNotNull(query?.takeIf { it.isNotBlank() }?.let { "q" to it }).toTypedArray())
        } else {
            get("online-lyrics/candidates", *listOfNotNull("key" to onlineKey.orEmpty(), query?.takeIf { it.isNotBlank() }?.let { "q" to it }).toTypedArray())
        }
        val items = o.optJSONArray("candidates").objects().map {
            TvLyricCandidate(
                id = it.optString("id"),
                origin = it.optString("origin"),
                source = it.optString("source"),
                originPlatform = it.optString("origin_platform"),
                sourceLabel = it.optString("source_label"),
                title = it.optString("title"),
                artist = it.optString("artist"),
                album = it.optString("album"),
                durationMs = it.optLong("duration_ms"),
                format = it.optString("format"),
                formatLabel = it.optString("format_label"),
                lineCount = it.optInt("line_count"),
                preview = it.optString("preview"),
                lyrics = it.optString("lyrics"),
                selected = it.optBoolean("selected"),
            )
        }
        return TvLyricCandidates(o.optString("selected", "auto").ifBlank { "auto" }, o.optString("query"), items)
    }
    /** 保存用户选中的歌词来源（或恢复自动匹配）并立即返回最新歌词。 */
    fun saveLyricsChoice(trackId: Long?, onlineKey: String?, mode: String, cand: TvLyricCandidate? = null): TrackLyrics {
        val o = if (trackId != null) {
            val body = JSONObject().put("mode", mode)
            if (cand != null) {
                body.put("candidate_id", cand.id)
                    .put("source", cand.source)
                    .put("source_label", cand.sourceLabel)
                    .put("lyrics", cand.lyrics)
            }
            write("PUT", "lyrics/$trackId/choice", body)
        } else {
            val body = JSONObject()
                .put("key", onlineKey.orEmpty())
                .put("source", cand?.source.orEmpty())
                .put("lyrics", cand?.lyrics.orEmpty())
            write("PUT", "online-lyrics/choice", body)
        }
        return o.trackLyrics()
    }
    /** 歌曲热评的一页，按点赞排；online 是在线歌的 key，曲库的歌只给歌名和歌手。 */
    fun comments(title: String, artist: String, online: String?, offset: Int = 0) = TvComments.of(get("comments",
        *listOfNotNull("title" to title, "artist" to artist, online?.let { "online" to it }, "tab" to "hot", "offset" to offset.toString()).toTypedArray()))
    /** Lyrics a platform has for an online song; its offset is kept on this screen only. */
    /** 播放队列里在线歌的预载情况：已备好、在准备、放不了，以及实际用哪一份。 */
    fun prepared(songs: List<Triple<String, String, String>>): Map<String, TvPrep> {
        val list = JSONArray()
        songs.forEach { (key, title, artist) -> list.put(JSONObject().put("key", key).put("title", title).put("artist", artist)) }
        val o = post("online-prepared", JSONObject().put("songs", list))
        return o.keys().asSequence().associateWith { k ->
            val p = o.getJSONObject(k)
            val v = p.optJSONObject("as")
            TvPrep(p.optString("state"), p.optString("why"), v?.optString("source").orEmpty(), v?.optString("origin").orEmpty())
        }
    }
    fun onlineLyrics(key: String) = get("online-lyrics", "key" to key).trackLyrics()
    /** 能跟随的音箱和电视，在放的排前面（#57）。 */
    fun follows(): List<FollowDevice> = get("follow").optJSONArray("devices").objects().map(::followDevice)
    /** 一台设备此刻在放什么、放到哪；它已不在时是 404。 */
    fun follow(id: String): FollowDevice {
        val url = link.server.address.newBuilder().addPathSegments("$API/follow").addPathSegment(id).build()
        // 服务器给的是它答话那一刻的进度，大约在一来一回的正中；按正中算，网络慢时歌词也不落后
        val sent = android.os.SystemClock.elapsedRealtime()
        val o = TvClient.json(http, Request.Builder().url(url).header("Authorization", "Bearer ${link.token}").build())
        val back = android.os.SystemClock.elapsedRealtime()
        return followDevice(o).copy(at = (sent + back) / 2)
    }
    fun peekArtwork(id: String, large: Boolean): Bitmap? {
        if (!id.matches(Regex("[A-Za-z0-9_:.-]{1,700}"))) return null
        val size = if (large) 600 else 160
        return art.get("$id/$size")
    }

    fun peekSongArt(id: String, title: String, artist: String, album: String, large: Boolean, quick: Boolean): Bitmap? {
        if (id.isNotBlank()) peekArtwork(id, large)?.let { return it }
        if (title.isBlank() || artist.isBlank()) return null
        val size = if (large) 600 else 160
        return art.get("find/$title/$artist/$album/$size/$quick")
    }

    fun artwork(id: String, large: Boolean): Bitmap? {
        // A platform's cover is named by its address, so its id runs long; a server's
        // (Navidrome、Jellyfin、Emby) carries its prefix, "nd:" and the like.
        if (!id.matches(Regex("[A-Za-z0-9_:.-]{1,700}"))) return null
        val size = if (large) 600 else 160
        val url = link.server.address.newBuilder().addPathSegments("$API/cover").addPathSegment(id)
            .addQueryParameter("size", size.toString()).build()
        if (CarMode.on.value) return carImage(url, "$id/$size", size, CarStore.artName(id, "", "", ""))
        return image(url, "$id/$size", size)
    }
    /** 车机没网时用本机存的封面。 */
    private fun carImage(url: HttpUrl, key: String, size: Int, name: String): Bitmap? {
        fun kept() = CarStore.picture(name, size)?.also { art.put(key, it) }
        if (CarNet.offline.value) return art.get(key) ?: kept()
        return try { image(url, key, size) } catch (e: IOException) { kept() ?: throw e }
    }
    /** 存歌时一起存的封面原图：先用它自己的，没有就按歌名找，和 rememberSongArt 同一个顺序。 */
    fun carArt(song: NasTrack, preload: NextRequest? = null): ByteArray? {
        fun bytes(url: HttpUrl) = http.newCall(Request.Builder().url(url).header("Authorization", "Bearer ${link.token}").build())
            .also { preload?.track(it) }.execute().use { r ->
            if (r.code == 401 || temporaryStatus(r.code)) throw TvHttpError(r.code, "封面暂不可用")
            r.takeIf { it.isSuccessful }?.peekBody(2L * 1024 * 1024 + 1)?.bytes()?.takeIf { it.size in 1..2 * 1024 * 1024 }
        }
        val base = { link.server.address.newBuilder().addPathSegments("$API/cover").addQueryParameter("size", "600") }
        return (if (song.cover.matches(Regex("[A-Za-z0-9_:.-]{1,700}"))) bytes(base().addPathSegment(song.cover).build()) else null)
            ?: if (song.title.isBlank() || song.artist.isBlank()) null else bytes(base().addPathSegment("find").addQueryParameter("title", song.title)
                .addQueryParameter("artist", song.artist).apply { if (song.album.isNotBlank()) addQueryParameter("album", song.album) }.build())
    }

    /**
     * 自己没有封面的歌：问服务器要它的那一张，和网页同一个答案（曲库里同一首的、找过的、
     * 平台上同一首的）。quick 只查已有的，列表里用，不让服务器为一页歌跑去平台。
     */
    /** 自己加的音乐服务器（Subsonic 等）的名字；内置平台不在这里。读不到时下次再问。 */
    fun sourceLabels(): Map<String, String> {
        val now = System.currentTimeMillis()
        labels?.let { if (now - labelsAt < 10 * 60_000) return it }
        if (now - labelsAt < 30_000) return labels.orEmpty()
        labelsAt = now
        return try {
            val all = get("sources").optJSONArray("sources").objects()
            // 每台服务器的软件和自选角标，来源图标的右下角照着画
            tvServers = all.filter { it.optString("source").startsWith("subsonic-") }
                .associate { it.getString("source") to TvServerMark(it.optString("brand").lowercase(), it.optString("badge")) }
            all.filter { it.optString("label").isNotBlank() }
                .associate { it.getString("source") to it.getString("label") }
                .also { labels = it; tvLabels = it }
        } catch (e: Exception) { labels.orEmpty() }
    }
    @Volatile private var labels: Map<String, String>? = null
    @Volatile private var labelsAt = 0L
    fun findArtwork(title: String, artist: String, album: String, large: Boolean, quick: Boolean): Bitmap? {
        if (title.isBlank() || artist.isBlank()) return null
        val size = if (large) 600 else 160
        val key = "find/$title/$artist/$album/$size/$quick"
        missed[key]?.let { if (System.currentTimeMillis() - it < 5 * 60_000) return null }
        val url = link.server.address.newBuilder().addPathSegments("$API/cover/find")
            .addQueryParameter("title", title).addQueryParameter("artist", artist)
            .apply { if (album.isNotBlank()) addQueryParameter("album", album); if (quick) addQueryParameter("quick", "1") }
            .addQueryParameter("size", size.toString()).build()
        if (CarMode.on.value && CarNet.offline.value) return carImage(url, key, size, CarStore.artName("", title, artist, album))
        return image(url, key, size).also {
            if (it != null) return@also
            // 记太多就把过期的丢掉，还多就全清，别让它一直涨
            if (missed.size >= 500) {
                val now = System.currentTimeMillis()
                for ((id, at) in missed) if (now - at >= 5 * 60_000) missed.remove(id, at)
                if (missed.size >= 500) missed.clear()
            }
            missed[key] = System.currentTimeMillis()
        }
    }
    /** 刚问过、服务器说没有的，过一会儿再问。 */
    private val missed = java.util.concurrent.ConcurrentHashMap<String, Long>()

    private fun image(url: HttpUrl, key: String, size: Int): Bitmap? {
        art.get(key)?.let { return it }
        val req = Request.Builder().url(url).header("Authorization", "Bearer ${link.token}").build()
        return http.newCall(req).execute().use { response ->
            if (!response.isSuccessful) return@use null
            val cap = 2L * 1024 * 1024
            val body = response.peekBody(cap + 1)
            if (body.contentLength() > cap) return@use null
            val data = body.bytes()
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
            val side = maxOf(bounds.outWidth, bounds.outHeight)
            if (side !in 1..8192) return@use null
            val opts = BitmapFactory.Options().apply { inSampleSize = Integer.highestOneBit((side / size).coerceAtLeast(1)) }
            BitmapFactory.decodeByteArray(data, 0, data.size, opts)?.also { art.put(key, it) }
        }
    }

    /** 从服务端拉取管理员设置的界面形象预设；旧服务端无此接口时返回 null。 */
    fun brand(): JSONObject? = try {
        get("brand")
    } catch (_: Exception) {
        null
    }

    /** 拉取自定义界面形象 160×160 透明图标。 */
    fun brandMark(version: Long): Bitmap? {
        val url = link.server.address.newBuilder().addPathSegments("$API/brand/mark")
            .apply { if (version > 0) addQueryParameter("v", version.toString()) }
            .build()
        return image(url, "brand/mark/$version", 160)
    }

    /** 从服务端拉取最新的在家/在外地址，供电视自动保存第二个地址（无需重新配对）。 */
    fun network(): TvNetworkInfo {
        val r = get("network")
        val removed = r.optJSONArray("away_removed")
        return TvNetworkInfo(
            homeUrl = r.optString("home_url", "").trim().trimEnd('/'),
            awayUrl = r.optString("away_url", "").trim().trimEnd('/'),
            awayRemoved = if (removed == null) emptyList() else List(removed.length()) { removed.optString(it).trim().trimEnd('/') },
            tvPort = r.optInt("tv_port", 18562),
        )
    }

    /** 哪些歌有 MV。[tag] 是上次的 ETag，没变时返回 null；旧服务端没有这个接口，当作一首都没有。 */
    fun mvTracks(tag: String): Pair<String, Set<Long>>? {
        val request = Request.Builder().url(link.server.address.newBuilder().addPathSegments("$API/mv").build())
            .header("Authorization", "Bearer ${link.token}")
        if (tag.isNotEmpty()) request.header("If-None-Match", tag)
        return http.newCall(request.build()).execute().use { response ->
            if (response.code == 304) return null
            if (response.code == 404) return "" to emptySet()
            if (!response.isSuccessful) throw TvHttpError(response.code, "服务器暂不可用（${response.code}）")
            val ids = JSONObject(response.peekBody(8L * 1024 * 1024).string()).optJSONArray("tracks")
            response.header("ETag").orEmpty() to if (ids == null) emptySet() else HashSet<Long>(ids.length() * 2).apply { for (i in 0 until ids.length()) add(ids.getLong(i)) }
        }
    }
    /** 一首歌的 MV，第一个是默认的。 */
    fun mvs(track: Long): List<MvItem> = get("mv/$track").optJSONArray("items").objects().map(::mvItem)
    private fun mvItem(it: JSONObject) =
        MvItem(it.getLong("id"), it.optString("name"), it.optString("container"), it.optString("video"), it.optString("audio"),
            it.optInt("width"), it.optInt("height"), it.optLong("duration_ms"), it.optLong("size"),
            it.optLong("track_id").takeIf { id -> id > 0 }, it.optString("cover"))

    fun mv(request: Request): Call {
        val (track, video) = mvOf(request.url) ?: throw IOException("不支持的视频地址")
        val base = link.server.address.newBuilder()
        val url = if (track == null) base.addPathSegments("$API/mv/video/$video/stream").build()
            else base.addPathSegments("$API/mv/$track/stream").addQueryParameter("v", video.toString()).build()
        return clients.videoHttp.newCall(request.newBuilder().url(url).header("Authorization", "Bearer ${link.token}").build())
    }

    /** 在线音源取流可能需等待上游解析，给音频专用客户端更宽裕的读超时且独立于普通接口。 */
    fun audio(request: Request, keeping: Boolean = false, preload: NextRequest? = null, original: String? = null): Call {
        val url = link.server.address.newBuilder().addPathSegments("$API/audio")
        for (key in listOf("track","online","title","artist")) request.url.queryParameter(key)?.let { url.addQueryParameter(key,it) }
        val lockedParam = request.url.queryParameter("kbps")?.toIntOrNull()
        val kbps = lockedParam ?: link.activeKbps
        if (kbps > 0 && request.url.queryParameter("track") != null && request.url.queryParameter("online") == null) {
            url.addQueryParameter("kbps", kbps.toString())
        } else if (kbps == 0 && request.url.queryParameter("track") != null && request.url.queryParameter("online") == null) {
            if (request.url.queryParameter("compat") == "1") {
                url.addQueryParameter("wma", "mp3")
            } else {
                url.addQueryParameter("originals", LocalFormats.originals)
                if (LocalFormats.available) url.addQueryParameter("wma", "original")
            }
        }
        val client = when {
            preload != null -> clients.audioHttp.newBuilder().apply { interceptors().add(0, preload) }.build()
            original != null -> keepHttp.newBuilder().apply {
                interceptors().add(0) { chain ->
                    val response = chain.proceed(chain.request())
                    if (response.isSuccessful) try {
                        val atStart = response.code == 200 || response.header("Content-Range")?.startsWith("bytes 0-") == true
                        if (response.header("X-TrackFerry-DTS-Fallback") == "1" ||
                            response.header("Content-Type")?.startsWith("audio/mpeg") == true && original != "mp3" ||
                            atStart && !originalHeader(original, response.peekBody(16).bytes())) throw NotOriginal()
                    } catch (e: Exception) { response.close(); throw e }
                    response
                }
            }.build()
            keeping -> keepHttp
            else -> clients.audioHttp
        }
        return client.newCall(request.newBuilder().url(url.build()).header("Authorization", "Bearer ${link.token}").build())
    }
}

private fun JSONObject.trackLyrics() =
    TrackLyrics(withTranslations(readLyrics(optString("lyrics")), optString("translation")), optLong("offset_ms"))

internal class NotOriginal : IOException("未取得可播放的原件")

internal fun originalHeader(format: String, bytes: ByteArray): Boolean {
    if (bytes.size < 16) return false
    val head = bytes.toString(Charsets.ISO_8859_1)
    val frame = bytes[0].toInt() == -1 && bytes[1].toInt() and 0xe0 == 0xe0
    return when (format) {
        "mp3" -> head.startsWith("ID3") || frame
        "flac" -> head.startsWith("fLaC")
        "mp4", "m4a", "alac" -> head.substring(4, 8) == "ftyp"
        "wav", "wave", "dts-wav" -> head.startsWith("RIFF") && head.substring(8, 12) == "WAVE"
        "opus", "ogg", "vorbis" -> head.startsWith("OggS")
        "aac" -> frame && bytes[1].toInt() and 6 == 0
        else -> LocalFormats.accepts(bytes)
    }
}

private fun JSONObject.tech() = TvTech(
    originalFormat = optString("original_format"),
    label = optString("label"),
    tier = optString("tier"),
    known = optBoolean("known"),
    origin = optString("origin"),
    originName = optString("origin_name"),
    brand = optString("brand"),
    upstream = optString("upstream"),
    source = optString("source"),
)
internal fun JSONArray?.objects(): List<JSONObject> = if (this == null) emptyList() else List(length(), ::getJSONObject)
private fun JsonReader.readRow(): JSONObject {
    val row = JSONObject()
    beginObject()
    while (hasNext()) {
        val field = nextName()
        when (peek()) {
            JsonToken.BOOLEAN -> row.put(field, nextBoolean())
            JsonToken.NUMBER -> row.put(field, nextString().let { it.toLongOrNull() ?: it.toDouble() })
            JsonToken.STRING -> row.put(field, nextString())
            JsonToken.BEGIN_ARRAY -> if (field == "preview_covers") {
                val covers = JSONArray()
                beginArray()
                while (hasNext()) if (peek() == JsonToken.STRING) covers.put(nextString()) else skipValue()
                endArray()
                row.put(field, covers)
            } else skipValue()
            else -> skipValue()
        }
    }
    endObject()
    return row
}

private fun JSONArray?.tracks() = objects().map(::song)
/** 只有原始布尔 restricted=true 才算会员或付费；缺省、null 和不认识的值都保留。dead 另算，不能当会员标记。 */
internal fun onlineSearchTrack(it: JSONObject): NasTrack {
    val dead = it.optString("dead")
    val memberOnly = it.opt("restricted") == true
    return NasTrack(0, it.getString("title"), it.optString("artist"), it.optString("album"), "", it.optLong("duration_ms"),
        cover = it.optString("cover"), online = it.getString("key"), source = it.optString("source"),
        // 旧服务的字符串 "true" 仍要锁定，但不作为明确的会员标记隐藏。
        restricted = it.optBoolean("restricted") || dead.isNotEmpty(), note = it.optString("note"), dead = dead,
        origin = it.optString("origin"), also = it.optString("also"), memberOnly = memberOnly)
}
private fun song(it: JSONObject) =
    NasTrack(it.getLong("id"), it.getString("title"), it.optString("artist"), it.optString("album"), it.optString("album_id"), it.optLong("duration_ms"), it.optString("cover"), it.optString("online"),
        source = it.optString("source"), origin = it.optString("origin"), byName = it.optBoolean("by_name"),
        restricted = it.optBoolean("restricted") || it.optString("why").isNotBlank() ||
            it.has("state") && it.optString("state") !in setOf("library", "online"), dead = it.optString("dead"))

/** 要收藏、加歌单的一首：曲库的歌按 id，在线歌按 key。 */
internal data class SongRef(val track: Long = 0, val key: String = "", val title: String = "", val artist: String = "", val album: String = "") {
    val online get() = track <= 0
    fun json(): JSONObject = if (track > 0) JSONObject().put("track_id", track)
        else JSONObject().put("key", key).put("title", title).put("artist", artist).apply { if (album.isNotBlank()) put("album", album) }
    companion object {
        fun of(t: NasTrack) = SongRef(t.id.takeIf { it > 0 } ?: 0, if (t.id > 0) "" else t.online, t.title, t.artist, t.album)
    }
}
/** 收藏或歌单的一处写入结果：changed、unchanged、queued（先转存再加）、skipped、failed。 */
internal data class WriteTarget(
    val id: String, val name: String, val status: String, val message: String,
    val added: Int = 0, val unchanged: Int = 0, val queued: Int = 0,
) {
    val ok get() = status == "changed" || status == "unchanged" || status == "queued"
    val retryable get() = status == "failed" || status == "unconfirmed"
    val failureDetail get() = when {
        ok -> ""
        message.isNotBlank() -> message
        status == "skipped" -> "已跳过"
        status == "unconfirmed" -> "未确认结果"
        else -> "没能更新"
    }
}
/** 收藏所在的一个位置：id 用于定点移除，name 展示给用户。 */
internal data class FavoriteLocation(val id: String, val name: String)
internal data class FavoriteState(val favorite: Boolean, val locations: List<FavoriteLocation> = emptyList()) {
    val needsConfirm get() = favorite && locations.size != 1

    fun missingFrom(current: FavoriteState) = (favorite && !current.favorite) ||
        locations.any { old -> current.locations.none { it.id == old.id } }
}

/** 一次收藏写入回执。只移除其中一处时，favorite 仍可为 true。 */
internal data class FavoriteWrite(val favorite: Boolean, val targets: List<WriteTarget>) {
    val incomplete get() = targets.any { !it.ok }
    val failedIds get() = targets.filter { it.retryable }.map { it.id }
    val queued get() = targets.any { it.status == "queued" }
    val changed get() = targets.isEmpty() || targets.any { it.status == "changed" || it.status == "queued" }
}

internal fun parseFavoriteState(root: JSONObject): FavoriteState {
    val favorite = root.opt("favorite") as? Boolean ?: throw IOException("无法确认收藏状态")
    if (root.isNull("locations")) return FavoriteState(favorite)
    val raw = root.optJSONArray("locations") ?: throw IOException("无法确认收藏位置")
    val locations = List(raw.length()) { i ->
        val item = raw.optJSONObject(i) ?: throw IOException("无法确认收藏位置")
        val id = (item.opt("id") as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: throw IOException("无法确认收藏位置")
        FavoriteLocation(id, item.optString("name").ifBlank { id })
    }.distinctBy { it.id }
    return FavoriteState(favorite || locations.isNotEmpty(), locations)
}
internal fun parseFavoriteWrite(root: JSONObject, desired: Boolean, requestedTargets: List<String>): FavoriteWrite {
    val favorite = root.opt("favorite") as? Boolean ?: throw IOException("服务器未确认收藏状态")
    if (!root.has("targets") || root.isNull("targets")) {
        if (requestedTargets.isNotEmpty() || favorite != desired) throw IOException("服务器未确认收藏状态")
        return FavoriteWrite(favorite, emptyList())
    }
    val raw = root.optJSONArray("targets") ?: throw IOException("未收到有效的收藏结果")
    val parsed = buildList {
        for (i in 0 until raw.length()) {
            val obj = raw.optJSONObject(i) ?: throw IOException("未收到有效的收藏结果")
            val target = writeTarget(obj)
            if (target.id.isBlank() || target.status !in setOf("changed", "unchanged", "queued", "failed", "skipped")) {
                throw IOException("未收到有效的收藏结果")
            }
            add(target.copy(name = target.name.ifBlank { target.id }))
        }
    }
    val received = parsed.map { it.id }.toSet()
    if (parsed.isEmpty() || received.size != parsed.size ||
        (requestedTargets.isNotEmpty() && received != requestedTargets.toSet())
    ) {
        throw IOException("未收到全部收藏结果，请刷新后核对")
    }
    val queuedOnly = desired && parsed.all { it.status == "queued" }
    val checkTotal = desired || requestedTargets.isEmpty()
    if (checkTotal && favorite != desired && !queuedOnly && parsed.all { it.ok }) throw IOException("服务器未确认收藏状态")
    return FavoriteWrite(favorite, parsed)
}
internal fun mergeFavoriteTargets(previous: List<WriteTarget>, retry: List<WriteTarget>): List<WriteTarget> {
    // parseFavoriteWrite 已确认重试回执与所选位置完全一致。
    val byId = retry.associateBy { it.id }
    return previous.map { byId[it.id] ?: it }
}
private fun writeTarget(o: JSONObject) = WriteTarget(
    o.optString("id"), o.optString("name"), o.optString("status"), o.opt("message") as? String ?: "",
    o.optInt("added").coerceAtLeast(0), o.optInt("unchanged").coerceAtLeast(0), o.optInt("queued").coerceAtLeast(0),
)
internal data class AcquireBatchResult(
    val tasks: List<TvAcquireTask>, val overview: TvAcquire,
    val uncertain: Int = 0, val remaining: Int = 0, val problem: Exception? = null,
) {
    val message: String get() = buildList {
        val queued = tasks.count { it.active }
        if (queued > 0) add("队列中 $queued 首")
        tasks.filterNot { it.active }.groupingBy { it.hint }.eachCount().forEach { (hint, n) -> add("${hint.text} $n 首") }
        if (uncertain > 0) add("未确认 $uncertain 首")
        if (remaining > 0) add("未提交 $remaining 首")
        if (problem != null) add(problem.tvMessage("请核对队列后重试"))
    }.joinToString("，").ifBlank { "没有需要转存的歌曲" }
}

/** 行尾只放简短结果，歌曲菜单里再显示原因和下一步。 */
internal enum class AcquireHint(val text: String, val warning: Boolean = false) {
    Available(""), Retry("重试", true),
    Queued("排队中"), Downloading("转存中"), Tagging("整理信息"), Scanning("等待入库"),
    Saved("已保存"), Imported("已入库"), Existed("曲库已有"),
    Unindexed("已存未入库", true), Unsynced("已入库未同步", true),
    DownloadFailed("下载失败", true), Incomplete("未完成", true), Unknown("状态未知"),
}

// 电视重新转存只提交歌曲。补同步要按原任务编号重试，才能带上原来的目标。
internal const val RETRY_ACQUIRE_ON_WEB = "请管理员在网页「设置 → 找歌 → 转存」打开原任务，点「重试这首」"
private val legacySyncFailure = Regex("(?:但)?收藏和歌单(?:有的)?没同步上?$")

/** 电视不接收保存路径。重试会沿用任务编号，先看本次结果，再用曲目编号补足旧消息。 */
internal data class TvAcquireTask(val id: String, val key: String, val title: String, val artist: String, val status: String, val message: String, val trackId: Long) {
    val active get() = status in setOf("queued", "downloading", "tagging", "scanning")
    val hint = when (status) {
        "queued" -> AcquireHint.Queued
        "downloading" -> AcquireHint.Downloading
        "tagging" -> AcquireHint.Tagging
        "scanning" -> AcquireHint.Scanning
        "existed" -> AcquireHint.Existed
        "done", "failed" -> {
            val failed = status == "failed"
            val reason = message.trim()
            when {
                failed && reason.startsWith("下载失败") -> AcquireHint.DownloadFailed
                reason.startsWith("已存好") || reason.startsWith("已存进文件夹") ->
                    if (failed || "还没扫到" in reason) AcquireHint.Unindexed else AcquireHint.Saved
                trackId > 0 || reason.startsWith("已入库") || reason.startsWith("曲库里已经有了") ->
                    if (failed) AcquireHint.Unsynced else AcquireHint.Imported
                !failed -> AcquireHint.Saved
                reason.isEmpty() -> AcquireHint.Incomplete
                else -> AcquireHint.DownloadFailed
            }
        }
        else -> AcquireHint.Unknown
    }
    val label get() = hint.text
    private val afterSave get() = hint == AcquireHint.Unindexed || hint == AcquireHint.Unsynced
    val shortActionLabel get() = if (status == "failed" && !afterSave) "重试转存" else label
    val actionLabel get() = when {
        afterSave -> "$label · 无需重复转存"
        status == "failed" -> "$label · 重试"
        else -> "转存到曲库 · $label"
    }
    val detail: String get() {
        if (!afterSave) return message
        // 旧消息笼统地说两项都没同步，电视概览没有具体的回写目标。
        val reason = message.trim().substringBefore("。请先").removeSuffix("；点重试再同步")
            .replace(legacySyncFailure, "同步未完成").ifBlank { label }
        val indexed = hint == AcquireHint.Unsynced
        val check = if (indexed) "确认目标曲库有这首歌，并检查写入权限" else "确认转存目录在目标曲库的扫描范围内"
        val next = when {
            status != "failed" -> ""
            indexed -> "。$RETRY_ACQUIRE_ON_WEB"
            else -> "。入库后，$RETRY_ACQUIRE_ON_WEB"
        }
        return "$reason。请先$check$next"
    }
    companion object {
        fun of(o: JSONObject) = TvAcquireTask(o.optString("id"), o.optString("key"), o.optString("title"), o.optString("artist"),
            o.optString("status"), o.opt("message") as? String ?: "", o.optLong("track_id"))
    }
}
/** 转存的概况。ready 是能下；autoPlaylist 是在线歌可以加进曲库服务器的歌单。 */
internal data class TvAcquire(val on: Boolean, val ready: Boolean, val autoPlaylist: Boolean, val error: String, val tasks: List<TvAcquireTask>, val via: String = "", val autoScan: Boolean? = null) {
    companion object {
        fun of(o: JSONObject) = TvAcquire(o.optBoolean("on"), o.optBoolean("ready"), o.optBoolean("auto_playlist"), o.optString("error"),
            o.optJSONArray("tasks").objects().map(TvAcquireTask::of), o.optString("via"), o.opt("auto_scan") as? Boolean)
    }
}

internal object NasPlayback {
    val connections = MutableStateFlow<NasConnection?>(null)
    var connection: NasConnection?
        get() = connections.value
        set(value) { connections.value = value }
    @Volatile var visible = false
    val dragging = MutableStateFlow(false)
    val revoked = MutableStateFlow(false)
    val remoteSelection = MutableStateFlow<String?>(null)
    val relocated = MutableStateFlow<NasConnection?>(null)
    /** 开着 MV 时，遥控发来的暂停也要告诉它。 */
    var pauseMv: (() -> Unit)? = null
    val calls = Call.Factory { request ->
        if (request.url.host != "trackferry.invalid" || request.url.encodedPath != "/$API/audio") throw IOException("不支持的音频地址")
        (connection ?: throw IOException("电视尚未连接曲库")).audio(request)
    }
    /** MV 单独一个口子，只放行 [mvUrl] 的两种地址；放歌的 [calls] 仍然只取 /audio。 */
    val videos = Call.Factory { request -> (connection ?: throw IOException("电视尚未连接曲库")).mv(request) }
}
