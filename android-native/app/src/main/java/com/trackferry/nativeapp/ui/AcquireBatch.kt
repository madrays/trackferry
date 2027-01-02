package com.trackferry.nativeapp.ui

import com.trackferry.nativeapp.data.downloadable
import com.trackferry.nativeapp.model.Track
import com.trackferry.nativeapp.model.byName
import java.text.Normalizer
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

internal data class AcquireSong(
    val track: Track?,
    val state: String,
    val title: String = track?.title.orEmpty(),
    val artist: String = track?.artist.orEmpty(),
    val album: String = track?.album.orEmpty(),
    val blocked: Boolean = false,
    val byName: Boolean = track?.byName == true,
) {
    val key = if (state != "online" || track == null || byName) "" else
        track.id.removePrefix("online:").let { if (':' in it) it else "${track.sourceKey}:$it" }

    fun json() = JSONObject().put("title", title).put("artist", artist).put("album", album)
        .apply { if (key.isNotBlank()) put("key", key) }
}

private fun normalized(text: String) =
    Normalizer.normalize(text, Normalizer.Form.NFKC).lowercase(Locale.ROOT).filter(Char::isLetterOrDigit)

private fun identities(key: String, title: String, artist: String): List<String> = listOfNotNull(
    key.takeIf(String::isNotBlank),
    normalized(title).takeIf(String::isNotEmpty)?.let { "$it\u0000${normalized(artist)}" },
)

internal fun collectionDownloads(rows: List<AcquireSong>) = rows.mapNotNull { row ->
    row.track?.takeIf { row.state == "library" && !row.blocked && it.downloadable }
}.distinctBy { it.id }

internal data class AcquirePlan(
    val songs: List<AcquireSong>, val downloads: List<Track>, val skipped: String,
    val ready: Boolean, val modern: Boolean, val upgrade: Boolean,
) {
    fun body(source: String?): JSONObject = when (source) {
        null -> JSONObject().put("songs", JSONArray(songs.map { it.json() }))
        "" -> JSONObject().put("missing", true)
        else -> JSONObject().put("playlist_id", source)
    }
}

// 与网页共用同一套估数规则。整份提交只传来源，最终以服务端重新查库的结果为准。
internal fun planAcquire(rows: List<AcquireSong>, overview: JSONObject): AcquirePlan {
    val reserved = buildMap {
        for (task in parseAcquireTasksJson(overview).orEmpty()) {
            if (task.isActive || task.status == "done" && task.outcome() != AcquireOutcome.Indexed ||
                task.isFailed && (task.savedPath.isNotBlank() || task.wantFavorites + task.wantPlaylists > 0 ||
                    task.outcome() == AcquireOutcome.Unsynced)) {
                identities(task.key, task.title, task.artist).forEach { put(it, task) }
            }
        }
    }
    val seen = hashSetOf<String>()
    val skip = linkedMapOf<String, Int>()
    val songs = rows.filter { song ->
        val ids = identities(song.key, song.title, song.artist)
        val reason = when {
            song.state == "library" -> "曲库已有"
            song.blocked || ids.isEmpty() -> "需核对"
            ids.map { seen.add(it) }.any { !it } -> "重复"
            else -> ids.firstNotNullOfOrNull(reserved::get)?.let { if (it.isActive) "已排队" else "保留原任务" }
        }
        if (reason != null) skip[reason] = (skip[reason] ?: 0) + 1
        reason == null
    }
    val downloads = collectionDownloads(rows)
    val settings = overview.optJSONObject("settings")
    val modern = overview.optBoolean("batch_supported")
    return AcquirePlan(songs, downloads,
        if (skip["曲库已有"] == rows.size) "已全部在曲库" else skip.entries.joinToString(" · ") { "${it.key} ${it.value}" },
        overview.optJSONObject("status")?.optBoolean("ready") == true, modern,
        !modern && settings?.optString("duplicate_policy") == "upgrade" && settings.optString("prefer_quality") == "lossless")
}

internal data class AcquireBatch(
    val id: String, val name: String, val submitted: Int, val progress: String, val finished: Boolean,
    val tasks: List<AcquireTaskItem> = emptyList(), val retained: List<AcquireTaskItem> = emptyList(),
    val issue: String? = null,
) {
    val active get() = !finished || retained.any { it.isActive }

    // 同一批的概览和详情会随进度变化。旧服没有批次号，仍按原回执区分。
    fun sameBatch(other: AcquireBatch?) = if (id.isNotEmpty()) id == other?.id else this == other
}

private fun progress(imported: Int, pending: Int, failed: Int, total: Int, done: Boolean) =
    if (done) "已入库 $imported · 待扫描 $pending · 未完成 $failed" else "已处理 ${imported + pending + failed} / $total"

internal fun JSONObject.acquireBatch(): AcquireBatch {
    val count = getInt("submitted")
    val done = getBoolean("finished")
    val summary = if (count > 0) progress(optInt("imported") + optInt("unsynced"), optInt("pending_scan"), optInt("failed"), count, done)
    else listOf("existing" to "曲库已有", "already_queued" to "已排队", "duplicates" to "重复",
        "skipped" to "需核对", "retained" to "保留原任务").mapNotNull { (key, label) ->
        optInt(key).takeIf { it > 0 }?.let { "$label $it" }
    }.joinToString(" · ").ifBlank { "本次没有新增任务" }
    return AcquireBatch(getString("batch_id").also { check(it.isNotBlank()) }, optString("name").ifBlank { "转存进度" },
        count, summary, done, parseAcquireTasksJson(this).orEmpty(), parseAcquireTasksJson(this, "retained_tasks").orEmpty())
}

internal fun JSONObject.recentBatches(): List<AcquireBatch> {
    val list = optJSONArray("batches") ?: return emptyList()
    return List(list.length()) { list.getJSONObject(it).acquireBatch() }
}

internal val AcquireTaskItem.group get() = when (outcome()) {
    AcquireOutcome.Indexed, AcquireOutcome.Existed, AcquireOutcome.Unsynced -> "imported"
    AcquireOutcome.Saved, AcquireOutcome.Unindexed -> "pending"
    AcquireOutcome.DownloadFailed, AcquireOutcome.Failed -> "incomplete"
    null -> "active"
}

internal fun AcquireBatch.readLegacy(recent: List<AcquireTaskItem>): AcquireBatch {
    val latest = recent.associateBy { it.id }
    val updated = tasks.mapNotNull { latest[it.id] ?: it.takeUnless { task -> task.isActive } }
    val missing = submitted - updated.size
    val done = updated.none { it.isActive }
    val imported = updated.count { it.group == "imported" }
    val pending = updated.count { it.group == "pending" }
    val failed = updated.count { it.group == "incomplete" }
    return copy(tasks = sortAcquireTasks(updated), finished = done,
        progress = if (missing > 0) "$missing 首进度已失效，请重新核对曲库" else progress(imported, pending, failed, submitted, done))
}

internal suspend fun submitAcquire(
    name: String, source: String?, plan: AcquirePlan, post: suspend (String, JSONObject) -> JSONObject,
): AcquireBatch = withContext(Dispatchers.Default) {
    if (plan.modern) return@withContext post("batches", plan.body(source)).acquireBatch()
    val confirmed = linkedMapOf<String, AcquireTaskItem>()
    var sent = 0
    var pending = 0
    val issue = playbackResult {
        while (sent < plan.songs.size) {
            val chunk = plan.songs.subList(sent, minOf(sent + 50, plan.songs.size)).map { it.json() }.toMutableList()
            fun body() = JSONObject().put("songs", JSONArray(chunk))
            while (body().toString().toByteArray().size > 512 * 1024) {
                check(chunk.size > 1) { "这首歌的信息过长" }
                chunk.removeAt(chunk.lastIndex)
            }
            pending = chunk.size
            val response = post("tasks", body())
            val receipts = response.getJSONArray("tasks")
            val items = parseAcquireTasksJson(response).orEmpty()
            check(items.size == pending && items.all { it.isActive || it.isDone || it.isFailed } &&
                (0 until pending).all { receipts.getJSONObject(it).let { t -> t.optString("id").isNotBlank() && t.has("status") } }) {
                "服务器未确认整批任务"
            }
            items.forEach { confirmed[it.id] = it }
            sent += pending
            pending = 0
        }
    }.exceptionOrNull()?.let { "已确认 $sent 首 · 未确认 $pending 首 · 未提交 ${plan.songs.size - sent - pending} 首。${it.message}" }
    AcquireBatch("", name, confirmed.size, "已确认 ${confirmed.size} 首", false, confirmed.values.toList(), issue = issue)
}
