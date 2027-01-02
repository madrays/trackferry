package com.trackferry.tv

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.common.Player
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext

/** 编辑在服务的主线程一次完成，队列不通过控制器传回。 */
internal fun Player.enqueue(tracks: List<NasTrack>, next: Boolean = false): Boolean {
    if (tracks.isEmpty() || tracks.size > MAX_QUEUE - mediaItemCount || tracks.any { !it.canPlay }) return false
    val at = if (next && mediaItemCount > 0) currentMediaItemIndex + 1 else mediaItemCount
    addMediaItems(at, tracks.map { it.mediaItem(true) })
    return true
}

internal fun NasConnection.queuePlayer(expected: Playback): Player? =
    PlaybackService.localQueue?.takeIf { NasPlayback.connection?.pairing == pairing && it.matches(expected) }

internal data class RelatedGroup(val name: String, val songs: List<NasTrack>)

internal fun relatedGroups(current: NasTrack, queue: List<NasTrack>, library: List<NasTrack>,
                           album: List<NasTrack>, popular: List<NasTrack>): List<RelatedGroup> {
    val identities = HashSet<String>()
    val names = HashSet<Pair<String, String>>()
    fun fresh(t: NasTrack) = identities.add(t.identity) && names.add(t.title.trim().lowercase() to t.artist.trim().lowercase())
    fresh(current)
    queue.forEach { fresh(it) }
    val artists = singers(current.artist)
    fun same(t: NasTrack) = singers(t.artist).any { who -> artists.any { it.equals(who, true) } }
    fun group(name: String, tracks: List<NasTrack>, match: (NasTrack) -> Boolean) =
        RelatedGroup(name, tracks.asSequence().filter { it.canPlay && match(it) && fresh(it) }.take(12).toList())
    return listOf(
        group("同专辑", library + album) { current.album.isNotBlank() && current.album.equals(it.album, true) &&
            (same(it) || current.albumId.isNotBlank() && current.albumId == it.albumId) },
        group("同歌手", library, ::same),
        group("热门作品", popular, ::same),
    ).filter { it.songs.isNotEmpty() }
}

private suspend fun NasConnection.related(song: NasTrack, queue: Playback) = coroutineScope {
    val artist = singers(song.artist).firstOrNull().orEmpty()
    fun load(read: suspend () -> List<NasTrack>) = async(Dispatchers.IO) {
        try { read() } catch (e: CancellationException) { throw e } catch (_: Exception) { emptyList() }
    }
    val library = load { if (artist.isBlank()) emptyList() else this@related.queue(Collection(artist, "artist", name = artist)) }
    val album = load {
        if (song.album.isBlank()) return@load emptyList()
        val local = song.albumId.ifBlank { search(song.album).tracks.firstOrNull {
            it.album.equals(song.album, true) && it.artist.equals(song.artist, true)
        }?.albumId.orEmpty() }
        if (local.isNotEmpty()) this@related.queue(Collection(song.album, "album", local))
        else onlineShelves("album", song.album).items.firstOrNull {
            it.name.equals(song.album, true) && singers(it.artist).any { name -> name.equals(artist, true) }
        }?.let { this@related.queue(it.collection) }.orEmpty()
    }
    val popular = load {
        if (artist.isBlank()) return@load emptyList()
        onlineShelves("artist", artist).items.firstOrNull { it.name.equals(artist, true) }
            ?.let { this@related.queue(it.collection) } ?: search(artist, online = true).tracks
    }
    relatedGroups(song, queue.items.mapNotNull { it.song() }, library.await(), album.await(), popular.await())
}

@Composable
internal fun RelatedSongs(nas: NasConnection, now: Playback, close: () -> Unit) {
    val snapshot = remember { now }
    var groups by remember { mutableStateOf<List<RelatedGroup>?>(null) }
    var selected by remember { mutableIntStateOf(0) }
    var error by remember { mutableStateOf("") }
    var retry by remember { mutableIntStateOf(0) }
    LaunchedEffect(retry) {
        groups = null
        val current = snapshot.items.getOrNull(snapshot.itemIndex)?.song()
        groups = if (current != null) nas.related(current, snapshot) else emptyList()
    }
    fun append(tracks: List<NasTrack>) {
        val player = nas.queuePlayer(snapshot)
        if (player == null) error = "队列已变化，请重新打开"
        else if (!player.enqueue(tracks)) error = "队列空间不足"
        else close()
    }
    CarSheet("顺着听", close, scroll = false) { first ->
        val group = groups?.getOrNull(selected)
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.hang()) {
            TvButton("返回", Modifier.focusRequester(first), glyph = TvGlyph.Back, onClick = close)
            CarTools(6.dp) {
                groups.orEmpty().forEachIndexed { i, g ->
                    TvButton(g.name, selected = i == selected) { selected = i }
                }
            }
        }
        when {
            groups == null -> FitText("正在找歌…", color = Muted, fontSize = 16.sp)
            group == null -> TvButton("暂时没找到 · 重试") { retry++ }
            else -> {
                TvButton("这 ${group.songs.size} 首放到队尾", primary = true, glyph = TvGlyph.Add) { append(group.songs) }
                if (error.isNotBlank()) FitText(error, color = Accent, fontSize = 15.sp)
                LazyColumn(Modifier.weight(1f, fill = false)) {
                    keyedItems(group.songs, key = { it.identity }) { song ->
                        TvTrackRow(nas, song) { append(listOf(song)) }
                    }
                }
            }
        }
    }
}
