package com.trackferry.nativeapp.data

import com.trackferry.nativeapp.model.PlayMode
import com.trackferry.nativeapp.model.Track
import com.trackferry.nativeapp.network.AdminApiException
import com.trackferry.nativeapp.network.ClientApiService
import java.net.URLEncoder
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

private const val SESSIONS = "/api/client/v1/play-sessions"
private const val CHANGED = "播放列表已更新，请重新选择"
private fun path(value: String) = URLEncoder.encode(value, "UTF-8").replace("+", "%20")
internal fun sessionPath(id: String) = "$SESSIONS/${path(id)}"

internal fun Track.songRef(): JSONObject {
    libraryNumber()?.let { return JSONObject().put("id", it) }
    val key = id.removePrefix("online:")
    check(':' in key && "://" !in key && !restricted && dead.isBlank() && sourceKey != "missing") {
        "列表里有不能转交的歌曲，请先移除"
    }
    return JSONObject().put("online", key).put("title", title.take(100)).put("artist", artist.take(100))
}

internal data class SavedSession(
    val id: String, val title: String, val current: String, val position: Long, val index: Int, val total: Int,
)

internal class PlaySessions(private val owner: NetworkRepository.ListSession) {
    suspend fun list(): List<SavedSession> {
        val items = owner.request("GET", SESSIONS).getJSONArray("sessions")
        return List(items.length()) { i ->
            val item = items.getJSONObject(i)
            SavedSession(item.getString("id"), item.optString("list"), item.optJSONObject("current")?.optString("title").orEmpty(),
                item.optLong("position_ms"), item.getInt("index"), item.getInt("total"))
        }
    }

    suspend fun remove(id: String) { owner.request("DELETE", sessionPath(id)) }

    suspend fun restore(id: String) = read(owner.request("POST", sessionPath(id) + "/restore").also {
        check(it.getString("id") == id) { CHANGED }
    })

    suspend fun create(
        source: JSONObject, mode: PlayMode, position: Long, start: Int? = null, trackId: Long? = null,
    ): JSONObject {
        val body = JSONObject().put("key", UUID.randomUUID().toString()).put("source", source)
            .put("mode", mode.wire).put("position_ms", position.coerceAtLeast(0))
            .put("start", start).put("track_id", trackId)
        return owner.request("POST", SESSIONS, body).also {
            check(it.optInt("skipped") == 0 && it.getInt("total") > 0 && it.getInt("at") >= 0) {
                "部分歌曲已失效，保留原来的播放列表"
            }
        }
    }

    suspend fun save(queue: List<Track>, index: Int, mode: PlayMode, position: Long): String = withContext(Dispatchers.IO) {
        val refs = JSONArray()
        val seen = HashSet<String>()
        queue.forEach {
            currentCoroutineContext().ensureActive()
            check(seen.add(it.id.removePrefix("online:"))) { "服务端会合并重复曲目，请使用本机列表" }
            refs.put(it.songRef())
        }
        val body = JSONObject().put("type", "songs").put("songs", refs).put("dealt", true)
        val view = create(body, mode, position, start = index)
        check(view.getInt("total") == queue.size && view.getInt("index") == index) { CHANGED }
        view.getString("id")
    }

    suspend fun read(view: JSONObject): SessionQueue = withContext(Dispatchers.IO) {
        val queue = readSession(view) { id, from, size ->
            owner.request("GET", sessionPath(id) + "/window?from=$from&limit=$size")
        }
        owner.checkCurrent()
        queue
    }

    /** 旧服务端只支持曲库页。按同一排序取到末页，编号重复或总数变化时不替换队列。 */
    suspend fun legacyLibrary(sort: String, expected: Int): List<Track> = withContext(Dispatchers.IO) {
        val tracks = ArrayList<Track>()
        val seen = hashSetOf<String>()
        do {
            val page = tracks.size / 100 + 1
            val result = owner.request("GET", "/api/library/tracks?page=$page&size=100&sort=$sort")
            val count = result.getInt("total")
            val items = result.getJSONArray("items")
            check(count == expected && result.getInt("page") == page &&
                items.length() == minOf(100, count - tracks.size) && items.length() > 0) { CHANGED }
            for (i in 0 until items.length()) {
                val track = ClientApiService.parseTrackObject(items.getJSONObject(i), "", "", "original")
                check(track.libraryNumber() != null && seen.add(track.id)) { CHANGED }
                tracks.add(track)
            }
        } while (tracks.size < expected)
        tracks
    }

    suspend fun library(sort: String, track: Track, mode: PlayMode, expected: Int): JSONObject? {
        val source = JSONObject().put("type", "library").put("sort", sort)
        val view = try {
            create(source, mode, 0, trackId = checkNotNull(track.libraryNumber()))
        } catch (failure: AdminApiException) {
            if (failure.statusCode in listOf(404, 405) && failure.errorCode !in listOf("empty", "no_track")) return null
            throw failure
        }
        check(view.getInt("total") == expected) { CHANGED }
        val rows = view.getJSONArray("window")
        check((0 until rows.length()).any {
            val row = rows.getJSONObject(it)
            row.getInt("slot") == view.getInt("at") && row.optLong("id") == track.libraryNumber() && row.optBoolean("playable")
        }) { CHANGED }
        return view
    }

    suspend fun find(queue: SessionQueue, query: String): List<Int> {
        val answer = owner.request("GET", sessionPath(queue.id) + "/find?q=" + path(query))
        check(answer.getLong("rev") == queue.revision) { CHANGED }
        val songs = answer.optJSONArray("songs") ?: return emptyList()
        return List(songs.length()) { n ->
            val row = songs.getJSONObject(n)
            row.getInt("index").also { check(queue.slots.getOrNull(it) == row.getInt("slot")) { CHANGED } }
        }
    }

    suspend fun report(queue: SessionQueue, index: Int, position: Long, paused: Boolean) = queue.lock.withLock {
        val at = JSONObject().put("op", "at").put("slot", queue.slots[index])
            .put("round", queue.round).put("position_ms", position.coerceAtLeast(0))
            .put("seq", ++queue.sequence).put("paused", paused)
        val body = JSONObject().put("rev", queue.revision).put("check", queue.check)
            .put("ops", JSONArray().put(at))
        val reply = owner.request("POST", sessionPath(queue.id) + "/ops", body)
        check(reply.getLong("rev") == queue.revision && reply.getInt("at") == queue.slots[index] &&
            reply.getLong("seq") == queue.sequence && reply.getInt("total") == queue.tracks.size) { CHANGED }
    }
}

internal class SessionQueue(
    val id: String, val revision: Long, val check: String, val round: Int, var sequence: Long,
    val tracks: List<Track>, val slots: IntArray, val index: Int, val position: Long,
    val mode: PlayMode, val playlist: String?,
) {
    val lock = Mutex()
}

/** 只取当前一轮。窗口可能绕回开头，重复曲目靠 slot 区分，不能用歌曲编号去重。 */
internal suspend fun readSession(
    head: JSONObject, window: suspend (String, Int, Int) -> JSONObject,
): SessionQueue {
    val id = head.getString("id")
    val total = head.getInt("total")
    val index = head.getInt("index")
    val revision = head.getLong("rev")
    val round = head.getInt("round")
    val check = head.getString("check")
    val mode = PlayMode.entries.first { it.wire == head.getString("mode") }
    check(index in 0 until total && head.optInt("skipped") == 0) { CHANGED }
    val tracks = ArrayList<Track>()
    val slots = IntArray(total)
    val seen = hashSetOf<Int>()
    while (tracks.size < total) {
        currentCoroutineContext().ensureActive()
        val size = minOf(500, total - tracks.size)
        val page = window(id, tracks.size, size)
        check(page.getString("id") == id && page.getLong("rev") == revision && page.getInt("round") == round &&
            page.getString("check") == check && page.getInt("total") == total && page.getInt("at") == head.getInt("at")) { CHANGED }
        val rows = page.getJSONArray("window")
        check(rows.length() == size) { CHANGED }
        for (n in 0 until size) {
            val row = rows.getJSONObject(n)
            val slot = row.getInt("slot")
            check(row.getInt("index") == tracks.size && row.getInt("round") == round && slot >= 0 && seen.add(slot)) { CHANGED }
            check(row.optLong("id") > 0 || ':' in row.optString("online")) { CHANGED }
            slots[tracks.size] = slot
            val track = ClientApiService.parseTrackObject(row, "", "", "original")
            tracks.add(if (row.getBoolean("playable")) track else track.copy(dead = row.optString("why").ifBlank { "歌曲已失效" }))
        }
    }
    check(slots[index] == head.getInt("at") && tracks[index].dead.isBlank() && !tracks[index].restricted) {
        "这首歌已失效，保留原来的播放列表"
    }
    return SessionQueue(id, revision, check, round, head.getLong("seq"), tracks, slots, index,
        head.getLong("position_ms"), mode, head.optString("playlist_id").ifBlank { null })
}
