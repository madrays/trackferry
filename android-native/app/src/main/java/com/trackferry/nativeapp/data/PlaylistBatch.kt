package com.trackferry.nativeapp.data

import com.trackferry.nativeapp.model.Track
import com.trackferry.nativeapp.network.WriteResults
import com.trackferry.nativeapp.network.WriteTarget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal const val playlistBatchSize = 2000

/** 不用镜像或可播子集判断某首是否缺失。未读全时保留待核对的那批。 */
internal fun playlistMembers(root: JSONObject): Set<Long> {
    val entries = root.getJSONArray("entries")
    check(root.getInt("total") == entries.length()) { "未读完整张歌单" }
    return buildSet {
        for (index in 0 until entries.length()) {
            val entry = entries.getJSONObject(index)
            val ref = entry.optString("ref").takeIf { it.startsWith("lib:") }?.removePrefix("lib:")?.toLongOrNull()
            when (entry.getString("state")) {
                "library" -> {
                    add(entry.getJSONObject("track").getLong("id").also { check(it > 0) })
                    if (ref != null && ref > 0) add(ref)
                }
                "missing", "online" -> if (ref != null && ref > 0) add(ref)
                else -> error("歌曲状态未确认")
            }
        }
    }
}

/** 同名歌单可以写到多个位置。只有完整回执能推进该位置的游标，重试先核对未确认部分。 */
internal class PlaylistBatch(
    private val tracks: List<Track>,
    private val read: suspend (String) -> Set<Long>,
    private val send: suspend (List<String>, List<Track>) -> WriteResults,
) {
    private class Position(val id: String, var remaining: List<Track>) {
        var added = 0
        var existing = 0
        var uncertain = false
        var partial: WriteTarget? = null
        var failure = ""
        var name = ""
        fun result() = WriteTarget(id, name, when {
            uncertain -> "unconfirmed"
            remaining.isNotEmpty() -> "failed"
            added > 0 -> "changed"
            else -> "unchanged"
        }, failure, added = added + (partial?.added ?: 0), unchanged = existing + (partial?.unchanged ?: 0),
            failed = partial?.let { remaining.size - it.added - it.unchanged } ?: if (uncertain) 0 else remaining.size)
    }

    private val distinct by lazy { tracks.distinctBy { checkNotNull(it.libraryNumber()) } }
    private val positions = mutableMapOf<String, Position>()
    private val lock = Mutex()

    suspend fun submit(ids: List<String>): WriteResults = withContext(Dispatchers.Default) {
        lock.withLock {
            val targets = ids.map { positions.getOrPut(it) { Position(it, distinct) } }
            for (p in targets) {
                p.failure = ""
                if (!p.uncertain) continue
                try {
                    val members = read(p.id)
                    val rest = p.remaining.filterNot { it.libraryNumber() in members }
                    val present = p.remaining.size - rest.size
                    // 只有回执明确说新增的，才能从核对到的成员中计作本次新增。
                    val confirmed = minOf(p.partial?.added ?: 0, present)
                    p.added += confirmed
                    p.existing += present - confirmed
                    p.partial = null
                    p.remaining = rest
                    p.uncertain = false
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { p.failure = "待核对 · ${e.message.orEmpty()}" }
            }
            while (true) {
                val ready = targets.filter { !it.uncertain && it.remaining.isNotEmpty() && it.failure.isEmpty() }
                if (ready.isEmpty()) break
                val group = ready.filter { it.remaining === ready.first().remaining }
                val songs = group.first().remaining
                val batch = songs.take(playlistBatchSize)
                val tail = songs.subList(batch.size, songs.size)
                group.forEach { it.uncertain = true }
                val results = try {
                    send(group.map { it.id }, batch).targets.associateBy { it.id }
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    group.forEach { it.failure = e.message ?: "写入中断" }
                    continue
                }
                for (p in group) {
                    val reply = results[p.id]
                    p.name = reply?.name.orEmpty()
                    if (reply != null && reply.status in setOf("changed", "unchanged") &&
                        reply.failed == 0 && reply.queued == 0 && reply.added >= 0 && reply.unchanged >= 0 &&
                        reply.added + reply.unchanged == batch.size) {
                        p.added += reply.added
                        p.existing += reply.unchanged
                        p.remaining = tail
                        p.uncertain = false
                    } else {
                        p.partial = reply?.takeIf { it.status == "failed" && it.queued == 0 &&
                            it.added >= 0 && it.unchanged >= 0 && it.failed > 0 &&
                            it.added + it.unchanged + it.failed == batch.size }
                        p.failure = reply?.message.orEmpty().ifBlank { "未确认整批结果" }
                        if (p.partial != null && tail.isNotEmpty()) p.failure += "，另有 ${tail.size} 首未提交"
                    }
                }
            }
            WriteResults(targets.map { it.result() })
        }
    }
}
