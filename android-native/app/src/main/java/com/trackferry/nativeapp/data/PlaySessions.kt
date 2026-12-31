package com.trackferry.nativeapp.data

import com.trackferry.nativeapp.core.ListRules
import com.trackferry.nativeapp.model.PlayMode
import com.trackferry.nativeapp.model.Track
import com.trackferry.nativeapp.network.AdminApiException
import com.trackferry.nativeapp.network.ClientApiService
import com.trackferry.nativeapp.network.FolderResumePayload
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
    check(!restricted && dead.isBlank() && sourceKey != "missing") { "列表含有不能转交的歌曲" }
    libraryNumber()?.let { return JSONObject().put("id", it) }
    val key = id.removePrefix("online:")
    check(':' in key && "://" !in key) {
        "列表里有不能转交的歌曲，请先移除"
    }
    return JSONObject().put("online", key).put("title", title.take(100)).put("artist", artist.take(100))
}

internal data class SavedSession(
    val id: String, val title: String, val current: String, val position: Long, val index: Int, val total: Int,
)

internal data class FolderPlayback(
    val id: String, val recursive: Boolean, val sort: String, val trackId: String? = null,
    val resume: FolderResumePayload? = null, val restart: Boolean = false,
) {
    val saved = resume?.takeIf { !restart && trackId == null && it.recursive == recursive }
    val selected = trackId ?: saved?.trackId
    val playbackId = "libfolder:$id" + if (recursive) ":recursive" else ""
}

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
        source: JSONObject, mode: PlayMode, position: Long?, start: Int? = null, trackId: Long? = null,
        fromStart: Boolean = false,
    ): JSONObject {
        val body = JSONObject().put("key", UUID.randomUUID().toString()).put("source", source)
            .put("mode", mode.wire).put("position_ms", position?.coerceAtLeast(0))
            .put("start", start).put("track_id", trackId)
        if (fromStart) body.put("from_start", true)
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
        val queue = readSession(view, owner.catalogBase(), owner::trackMetadata) { id, from, size ->
            owner.request("GET", sessionPath(id) + "/window?from=$from&limit=$size")
        }
        owner.checkCurrent()
        queue
    }

    /** 整库下载和旧服务端连播都按「全部歌曲」的页长读取，编号重复或总数变化时中止。 */
    suspend fun legacyLibrary(sort: String, expected: Int): List<Track> = withContext(Dispatchers.IO) {
        val pageSize = ListRules.LIBRARY_PAGE
        val tracks = ArrayList<Track>()
        val seen = hashSetOf<String>()
        do {
            val page = tracks.size / pageSize + 1
            val result = owner.request("GET", "/api/library/tracks?page=$page&size=$pageSize&sort=$sort")
            val count = result.getInt("total")
            val items = result.getJSONArray("items")
            check(count == expected && result.getInt("page") == page &&
                items.length() == minOf(pageSize, count - tracks.size) && items.length() > 0) { CHANGED }
            val base = owner.catalogBase()
            for (i in 0 until items.length()) {
                val track = ClientApiService.parseTrackObject(items.getJSONObject(i), base, "", "original").copy(streamUrl = null)
                check(track.libraryNumber() != null && seen.add(track.id)) { CHANGED }
                tracks.add(track)
            }
        } while (tracks.size < expected)
        tracks
    }

    suspend fun library(sort: String, track: Track?, mode: PlayMode, expected: Int?): JSONObject? {
        val source = if (track == null) JSONObject().put("type", "random").put("pool", "library")
            else JSONObject().put("type", "library").put("sort", sort)
        val view = try {
            create(source, mode, 0, trackId = track?.let { checkNotNull(it.libraryNumber()) })
        } catch (failure: AdminApiException) {
            if (failure.statusCode in listOf(404, 405) && failure.errorCode !in listOf("empty", "no_track")) return null
            throw failure
        }
        check(expected == null || view.getInt("total") == expected) { CHANGED }
        val first = initialTrack(view)
        check(track == null || first.id == track.id) { CHANGED }
        return view
    }

    fun initialTrack(view: JSONObject): Track {
        val rows = view.getJSONArray("window")
        val row = (0 until rows.length()).asSequence().map(rows::getJSONObject)
            .firstOrNull { it.getInt("slot") == view.getInt("at") && it.getInt("round") == view.getInt("round") }
        check(row != null && row.optLong("id") > 0L && row.optBoolean("playable")) { CHANGED }
        return ClientApiService.parseTrackObject(row, owner.catalogBase(), "", "original")
    }

    suspend fun folder(folder: FolderPlayback, mode: PlayMode): JSONObject = with(folder) {
        val number = selected?.toLongOrNull()?.takeIf { it > 0 }
        check(selected == null || number != null) { "曲目已移走，请刷新文件夹" }
        val source = JSONObject().put("type", "folder").put("id", id).put("recursive", recursive).put("sort", sort)
        val view = try {
            create(source, mode, if (trackId != null) 0L else saved?.positionMs,
                trackId = number, fromStart = restart)
        } catch (e: AdminApiException) {
            if (e.errorCode == "track_moved") error("曲目已移走，请刷新文件夹")
            if ((e.statusCode in listOf(404, 405) || e.errorCode == "no_sessions") &&
                e.errorCode !in listOf("empty", "no_folder", "no_track"))
                error("一次最多播放 20,000 首，请选择子目录或较小的歌单")
            throw e
        }
        check(selected == null || initialTrack(view).id == selected) { "曲目已移走，请刷新文件夹" }
        view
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

    private fun at(queue: SessionQueue, index: Int, position: Long, paused: Boolean) =
        JSONObject().put("op", "at").put("slot", queue.slots[index])
            .put("round", queue.round).put("position_ms", position.coerceAtLeast(0))
            .put("seq", ++queue.sequence).put("paused", paused)

    private suspend fun apply(queue: SessionQueue, revision: Long, ops: JSONArray): JSONObject {
        val body = JSONObject().put("rev", revision).put("check", queue.check).put("ops", ops)
        return owner.request("POST", sessionPath(queue.id) + "/ops", body).also { reply ->
            check(reply.getLong("seq") == queue.sequence && reply.optInt("skipped") == 0 &&
                (reply.optJSONArray("gone")?.length() ?: 0) == 0) { CHANGED }
        }
    }

    suspend fun report(queue: SessionQueue, index: Int, position: Long, paused: Boolean) = queue.lock.withLock {
        val reply = apply(queue, queue.revision, JSONArray().put(at(queue, index, position, paused)))
        check(reply.getLong("rev") == queue.revision && reply.getInt("at") == queue.slots[index] &&
            reply.getInt("total") == queue.tracks.size) { CHANGED }
    }

    /** 先报当前位置，确保移除的不是正在放的那次。每批操作最多两百条。 */
    suspend fun removeSlots(
        queue: SessionQueue, index: Int, position: Long, paused: Boolean, removed: Set<Int>,
        remaining: List<Track>, current: Int,
    ): SessionQueue = withContext(Dispatchers.IO) {
        queue.lock.withLock {
            check(index !in removed && remaining.size + removed.size == queue.slots.size) { CHANGED }
            var revision = queue.revision
            var count = queue.slots.size
            for (part in removed.chunked(199)) {
                currentCoroutineContext().ensureActive()
                val ops = JSONArray().put(at(queue, index, position, paused))
                part.forEach { slot ->
                    ops.put(JSONObject().put("op", "remove").put("slot", queue.slots[slot]).put("key", UUID.randomUUID().toString()))
                }
                val reply = apply(queue, revision, ops)
                count -= part.size
                check(reply.getInt("at") == queue.slots[index] && reply.getInt("total") == count &&
                    reply.getString("mode") == queue.mode.wire && reply.getInt("round") == queue.round) { CHANGED }
                revision = reply.getLong("rev")
            }
            val slots = queue.slots.filterIndexed { n, _ -> n !in removed }.toIntArray()
            SessionQueue(queue.id, revision, queue.check, queue.round, queue.sequence, remaining, slots,
                current, position, queue.mode, queue.playlist)
        }
    }

}

internal class SessionQueue(
    val id: String, val revision: Long, val check: String, val round: Int, var sequence: Long,
    var tracks: List<Track>, val slots: IntArray, val index: Int, val position: Long,
    val mode: PlayMode, val playlist: String?,
) {
    val lock = Mutex()
}

/** 只取当前一轮。窗口可能绕回开头，重复曲目靠 slot 区分，不能用歌曲编号去重。 */
internal suspend fun readSession(
    head: JSONObject, base: String = "", metadata: suspend (List<String>) -> Map<String, Track> = { emptyMap() },
    window: suspend (String, Int, Int) -> JSONObject,
): SessionQueue {
    val id = head.getString("id")
    val total = head.getInt("total")
    val index = head.getInt("index")
    val revision = head.getLong("rev")
    val round = head.getInt("round")
    val stamp = head.getString("check")
    val mode = PlayMode.entries.first { it.wire == head.getString("mode") }
    check(index in 0 until total && head.optInt("skipped") == 0) { CHANGED }
    val tracks = ArrayList<Track>()
    val slots = IntArray(total)
    val seen = hashSetOf<Int>()
    while (tracks.size < total) {
        currentCoroutineContext().ensureActive()
        val size = minOf(500, total - tracks.size)
        val initial = head.optJSONArray("window")
        val page = if (tracks.isEmpty() && total == size && initial?.length() == size &&
            initial.getJSONObject(0).optInt("index") == 0) head else window(id, tracks.size, size)
        check(page.getString("id") == id && page.getLong("rev") == revision && page.getInt("round") == round &&
            page.getString("check") == stamp && page.getInt("total") == total && page.getInt("at") == head.getInt("at")) { CHANGED }
        val rows = page.getJSONArray("window")
        check(rows.length() == size) { CHANGED }
        val cached = metadata((0 until size).mapNotNull { n ->
            rows.getJSONObject(n).optLong("id").takeIf { it > 0 }?.toString()
        })
        for (n in 0 until size) {
            val row = rows.getJSONObject(n)
            val slot = row.getInt("slot")
            check(row.getInt("index") == tracks.size && row.getInt("round") == round && slot >= 0 && seen.add(slot)) { CHANGED }
            val playable = row.getBoolean("playable")
            check(!playable || row.optLong("id") > 0 || ':' in row.optString("online")) { CHANGED }
            slots[tracks.size] = slot
            val parsed = ClientApiService.parseTrackObject(row, base, "", "original")
            val local = cached[parsed.id]
            val track = if (local == null) parsed.copy(streamUrl = null) else parsed.copy(
                streamUrl = null, qualityLabel = local.qualityLabel, sourceKey = local.sourceKey, origin = local.origin,
                sourcePlatform = local.sourcePlatform, isOfflineCached = local.isOfflineCached, addedMs = local.addedMs,
                isFavorite = local.isFavorite, sampleRateHz = local.sampleRateHz, bitDepth = local.bitDepth,
                restricted = parsed.restricted || local.restricted, dead = parsed.dead.ifBlank { local.dead },
            )
            tracks.add(if (playable) track else track.copy(dead = row.optString("why").ifBlank { "歌曲已失效" }))
        }
    }
    check(slots[index] == head.getInt("at") && tracks[index].dead.isBlank() && !tracks[index].restricted) {
        "这首歌已失效，保留原来的播放列表"
    }
    return SessionQueue(id, revision, stamp, round, head.getLong("seq"), tracks, slots, index,
        head.getLong("position_ms"), mode, head.optString("playlist_id").ifBlank { null })
}
