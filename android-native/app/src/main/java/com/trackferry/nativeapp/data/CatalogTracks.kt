package com.trackferry.nativeapp.data

import com.trackferry.nativeapp.model.Track
import java.text.Collator
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal typealias TrackPageReader = (JSONObject?, Int) -> NetworkRepository.CatalogPage<Track>?

/** 游标属于某一版曲库。重走时连前一段一起丢弃，不能把两版目录拼起来。 */
internal suspend fun <T> readCatalog(
    count: Int,
    fetch: TrackPageReader,
    from: Int = 0,
    until: Int = count,
    convert: (Track) -> T,
): List<T>? {
    if (from < 0 || until !in from..count) return null
    if (from == until) return emptyList()
    repeat(2) { attempt ->
        val rows = ArrayList<T>()
        val ids = HashSet<String>()
        var after: JSONObject? = null
        var seen = 0
        while (seen < until) {
            currentCoroutineContext().ensureActive()
            val limit = minOf(1000, until - seen)
            val page = fetch(after, limit) ?: return null
            if (page.reset) {
                if (attempt > 0 || seen == 0) return null
                break
            }
            if (page.rows.isEmpty() || page.rows.size > limit) return null
            for (track in page.rows) {
                if (!ids.add(track.id)) return null
                if (seen++ >= from) rows.add(convert(track))
            }
            if (seen == count && page.next != null) return null
            if (seen == until) return rows
            if (page.next == null || page.next.toString() == after?.toString()) return null
            after = page.next
        }
    }
    return null
}

internal fun <T> List<T>.bySongName(title: (T) -> String): List<T> {
    val collator = Collator.getInstance(Locale.CHINA)
    return sortedWith { a, b -> collator.compare(title(a), title(b)) }
}

internal suspend fun NetworkRepository.catalogSlice(
    from: Int = 0, limit: Int = Int.MAX_VALUE, byName: Boolean = false,
): List<Track> = withContext(Dispatchers.IO) {
    val owner = ListSession()
    awaitMirror()
    owner.checkCurrent()
    val snapshot = library.value
    val count = snapshot.trackCount ?: snapshot.tracks.size
    require(from >= 0 && limit >= 0)
    if (from >= count || limit == 0) return@withContext emptyList()
    val end = from + minOf(limit, count - from)
    val rows = if (snapshot.trackCount == null) snapshot.tracks.subList(from, end)
    else readCatalog(count, ::trackPage, from, end) { it }
    check(rows != null && snapshot.catalogRevision == library.value.catalogRevision) { "曲库已更新，请重新选择" }
    owner.checkCurrent()
    if (byName) rows.bySongName(Track::title) else rows
}
