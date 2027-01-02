package com.trackferry.nativeapp.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.trackferry.nativeapp.TrackFerryApp
import com.trackferry.nativeapp.core.ArtistNameMatcher
import com.trackferry.nativeapp.data.NetworkRepository
import com.trackferry.nativeapp.design.DesignTokens
import com.trackferry.nativeapp.design.GlassBottomSheet
import com.trackferry.nativeapp.design.LocalPalette
import com.trackferry.nativeapp.design.spec
import com.trackferry.nativeapp.model.Track
import com.trackferry.nativeapp.network.ClientApiService
import com.trackferry.nativeapp.player.canStart
import java.net.URLEncoder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal data class RelatedGroup(val title: String, val songs: List<Track>)

internal fun relatedGroups(
    queue: List<Track>, album: List<Track>, artist: List<Track>, popular: List<Track>,
): List<RelatedGroup> = buildList {
    val ids = hashSetOf<String>()
    val names = hashSetOf<Pair<String, String>>()
    fun fresh(track: Track): Boolean {
        val id = track.id.removePrefix("online:")
        val name = ArtistNameMatcher.norm(track.title) to ArtistNameMatcher.norm(track.artist)
        val unseen = ids.add(id)
        return names.add(name) && unseen
    }
    queue.forEach { fresh(it) }
    fun group(label: String, songs: List<Track>, limit: Int = Int.MAX_VALUE) {
        val available = songs.asSequence().filter { it.canStart() && it.title.isNotBlank() && fresh(it) }.take(limit).toList()
        if (available.isNotEmpty()) add(RelatedGroup(label, available))
    }
    group("同张专辑", album)
    group("同一歌手", artist, 12)
    group("热门作品", popular, 12)
}

// 只用本次在线搜索返回的位置。重名专辑再核对歌手，不能只取搜索结果第一项。
internal suspend fun relatedOnline(
    album: Boolean, name: String, singer: String, base: String, quality: String, get: suspend (String) -> JSONObject,
): List<Track> {
    if (name.isBlank() || singer.isBlank()) return emptyList()
    val kind = if (album) "album" else "artist"
    fun encoded(value: String) = URLEncoder.encode(value, "UTF-8").replace("+", "%20")
    val results = get("/api/library/online/${kind}s?q=${encoded(name)}").optJSONArray("items") ?: return emptyList()
    val wanted = ArtistNameMatcher.norm(name)
    for (i in 0 until results.length()) {
        val item = results.optJSONObject(i) ?: continue
        if (ArtistNameMatcher.norm(item.optString("name")) != wanted) continue
        if (album && !NetworkRepository.artistMatches(item.optString("artist"), singer)) continue
        val source = item.optString("source")
        val id = item.optString("id")
        if (source.isBlank() || id.isBlank()) continue
        val detail = get("/api/lists/" + encoded("$kind:$source:$id"))
        val entries = detail.optJSONArray("entries") ?: return emptyList()
        return ClientApiService.parsePlaylistEntries(detail, base, qualityKey = quality)
            .mapIndexedNotNull { index, (song, _) ->
                val entry = entries.optJSONObject(index) ?: return@mapIndexedNotNull null
                song.takeIf { entry.optString("state") != "missing" && entry.optString("why").isBlank() &&
                    !entry.optBoolean("restricted") && entry.optString("dead").isBlank() && it.canStart() }
            }
    }
    return emptyList()
}

@Composable
internal fun RelatedSongs(app: TrackFerryApp, track: Track) {
    val session = LocalListSession.current ?: return
    val singer = remember(track.artist) { artistCredits(track.artist).second.firstOrNull().orEmpty() }
    if (singer.isBlank() && track.album.isBlank()) return
    var open by remember(session, track.id) { mutableStateOf(false) }
    ListenOption("顺着听", tag = "player.related", forward = true) { open = true }
    if (!open) return
    val state by rememberPagePlayback(app.playbackStore.state.collectAsState())
    if (state.outputTargetId != "local" || state.currentTrack?.id != track.id) return
    var attempt by remember { mutableIntStateOf(0) }
    var groups by remember { mutableStateOf(emptyList<RelatedGroup>()) }
    var owner by remember { mutableStateOf(state) }
    var loading by remember { mutableStateOf(true) }
    var issue by remember { mutableStateOf<String?>(null) }
    val queue = state.queue
    LaunchedEffect(session, track, attempt, queue, state.currentIndex) {
        val expected = state
        loading = true
        issue = null
        val repo = app.networkRepository
        val sandbox = app.switchingRepository.isSandboxMode()
        val offline = !sandbox && repo.isOffline
        val snapshot = app.repository.library.value
        val (libraryAlbum, libraryArtist) = withContext(Dispatchers.IO) {
            val artist = when {
                singer.isBlank() -> emptyList()
                sandbox -> NetworkRepository.filterTracksForArtist(snapshot.tracks, singer)
                else -> repo.tracksForArtist(singer)
            }
            val album = when {
                track.album.isBlank() -> emptyList()
                sandbox -> snapshot.tracks.filter { it.albumId == track.albumId && it.album == track.album }
                else -> track.albumId.takeIf { it.isNotBlank() }?.let(repo::tracksForAlbum).orEmpty()
            }.ifEmpty { artist.filter { track.album.isNotBlank() && it.album == track.album } }
            fun available(songs: List<Track>) = if (offline) songs.filter { it.id in snapshot.downloadedTrackIds } else songs
            available(album) to available(artist)
        }
        suspend fun display(album: List<Track>, popular: List<Track>) {
            val result = withContext(Dispatchers.Default) {
                relatedGroups(queue, libraryAlbum + album, libraryArtist, popular)
            }
            if (session.current()) { groups = result; owner = expected }
        }
        display(emptyList(), emptyList())
        if (!offline && !sandbox && singer.isNotBlank()) coroutineScope {
            val base = app.activeBaseUrl()
            val quality = state.qualityTier.key
            suspend fun shelf(album: Boolean, name: String) = playbackResult {
                withContext(Dispatchers.IO) {
                    relatedOnline(album, name, singer, base, quality) { session.request("GET", it) }
                }
            }.getOrElse { issue = "在线推荐读取失败"; emptyList() }
            val album = async { shelf(true, track.album) }
            val popular = async { shelf(false, singer) }
            display(album.await(), popular.await())
        }
        loading = false
    }

    fun close() { open = false }
    Dialog(onDismissRequest = ::close, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        GlassBottomSheet(visible = true, title = "顺着听", onDismiss = ::close) {
            RelatedList(groups, loading, issue, retry = { attempt++ }) { songs ->
                if (!session.current()) return@RelatedList
                playbackResult { app.playbackController.appendRelated(owner, songs) }
                    .onSuccess { close(); app.playbackStore.showSuccess("已加入队尾 $it 首") }
                    .onFailure { issue = it.message ?: "请重新选择" }
            }
        }
    }
}

@Composable
internal fun RelatedList(groups: List<RelatedGroup>, loading: Boolean, issue: String?,
    retry: () -> Unit, append: (List<Track>) -> Unit) {
    val palette = LocalPalette.current
    val layout = DesignTokens.Layout
    val expanded = remember { mutableStateMapOf<String, Boolean>() }
    LazyColumn(Modifier.fillMaxWidth().spec("related.groups"), verticalArrangement = Arrangement.spacedBy(layout.spaceSmDp)) {
        for (group in groups) {
            item(key = group.title) {
                Row(Modifier.fillMaxWidth().padding(top = layout.spaceSmDp), verticalAlignment = Alignment.CenterVertically) {
                    Text(group.title, color = palette.inkBright, fontWeight = FontWeight.SemiBold,
                        fontSize = DesignTokens.TypeSize.bodyLarge, modifier = Modifier.weight(1f),
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Box(Modifier.spec("related.append.${group.title}")) {
                        PwaButton("加入队尾 · ${group.songs.size} 首", small = true, onClick = { append(group.songs) })
                    }
                }
            }
            val all = expanded[group.title] == true
            keyedItems(if (all) group.songs else group.songs.take(3), key = { "${group.title}:${it.id}" }) { song ->
                QueueSongRow(song.artwork, song.coverUrl, song.title, song.artist, song.sourceKey, song.origin,
                    playLabel = "把${song.title}加入队尾", onPlay = { append(listOf(song)) })
            }
            if (group.songs.size > 3) item(key = "${group.title}.more") {
                QueueTool(if (all) "收起" else "查看全部 ${group.songs.size} 首") { expanded[group.title] = !all }
            }
        }
        if (loading) item { PlaybackSpinner() }
        else if (issue != null) item { ListenOption("$issue · 重试", action = retry) }
        else if (groups.isEmpty()) item { EmptyState("暂无可加入队尾的歌曲") }
    }
}
