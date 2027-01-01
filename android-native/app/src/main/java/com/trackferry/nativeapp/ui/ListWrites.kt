package com.trackferry.nativeapp.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import com.trackferry.nativeapp.TrackFerryApp
import com.trackferry.nativeapp.data.NetworkRepository
import com.trackferry.nativeapp.design.GlassLayer
import com.trackferry.nativeapp.design.glass
import com.trackferry.nativeapp.design.errorInk
import com.trackferry.nativeapp.design.DesignTokens.Layout as L
import com.trackferry.nativeapp.design.DesignTokens.TypeSize as T
import com.trackferry.nativeapp.design.LocalPalette
import com.trackferry.nativeapp.design.spec
import com.trackferry.nativeapp.model.Track
import com.trackferry.nativeapp.model.PlaybackNotice
import com.trackferry.nativeapp.model.PlaybackNotice.PlaylistAction
import com.trackferry.nativeapp.model.PlaybackNotice.PlaylistRow
import com.trackferry.nativeapp.network.WriteTarget
import com.trackferry.nativeapp.network.WriteResults
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

internal val LocalListSession = staticCompositionLocalOf<NetworkRepository.ListSession?> { null }

@Composable
internal fun WriteResultsPanel(results: WriteResults, busy: Boolean, error: String?, onRetry: (List<String>) -> Unit) {
    val palette = LocalPalette.current
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(L.spaceMdDp)) {
        results.targets.forEach { target ->
            Column(
                Modifier.fillMaxWidth().spec("lists.result", radius = L.spaceXlDp)
                    .glass(palette, if (target.status == "failed") GlassLayer.Warning else GlassLayer.Inset, RoundedCornerShape(L.spaceXlDp))
                    .padding(horizontal = L.spaceXlDp, vertical = L.spaceLgDp),
                verticalArrangement = Arrangement.spacedBy(L.spaceXsDp),
            ) {
                Text(target.name, color = palette.ink, fontSize = T.body, fontWeight = FontWeight.SemiBold)
                Text(target.detail, color = if (target.status == "failed") palette.errorInk() else palette.ink2, fontSize = T.caption)
            }
        }
        if (error != null) Text(error, color = palette.bad, fontSize = T.caption)
        if (results.failedIds.isNotEmpty()) PwaButton(text = "重试失败的位置", small = true, enabled = !busy,
            onClick = { onRetry(results.failedIds) })
    }
}

private class FavoriteAsk(val track: Track, val choices: List<Pair<String, String>> = emptyList(), val report: WriteResults? = null) {
    var error by mutableStateOf<String?>(null)
}

/** 写入跑在应用里，一定做完。[place] 是点红心时的页面和歌，变了就不再弹窗，没成功的改用底部提示。 */
@Composable
internal fun rememberFavoriteAction(app: TrackFerryApp, session: NetworkRepository.ListSession, place: Any?, currentTrackId: String?): (Track) -> Unit {
    val writing = remember { mutableStateMapOf<String, Boolean>() }
    val latest by rememberUpdatedState(session to place)
    var ask by remember(session, place) { mutableStateOf<FavoriteAsk?>(null) }

    // 只撤回自己发出的那条，不能清掉后来出现的播放或加歌提示。
    var failure by remember { mutableStateOf<com.trackferry.nativeapp.model.PlaybackNotice?>(null) }
    fun clearFailure() {
        failure?.let(app.playbackStore::dismissNotice)
        failure = null
    }
    fun reportFailure(message: String) {
        app.playbackStore.setErrorMessage(message)
        failure = app.playbackStore.state.value.notice?.takeIf { it.failed && it.text == message }
    }
    DisposableEffect(currentTrackId) { onDispose { clearFailure() } }

    fun submit(track: Track, ids: List<String>? = null) {
        if (track.id in writing || track.sourceKey == "missing") return
        clearFailure()
        if (app.serverConfig.value.isSandboxMode) {
            app.playbackStore.setFavorite(track.id, !track.isFavorite)
            app.repository.setFavorite(track, !track.isFavorite)
            return
        }
        if (!session.current()) {
            reportFailure("服务端或账号已切换，请再点一次")
            return
        }
        val here = session to place
        // 同页连点几首时，别的歌正开着弹窗也不能抢
        fun canAsk() = latest == here && ask.let { it == null || it.track.id == track.id }
        val name = "《${track.title}》"
        writing[track.id] = true
        ask?.error = null
        app.writeScope.launch {
            try {
                playbackResult {
                    if (track.isFavorite && ids == null) {
                        val state = session.favoriteState(track)
                        if (state.needsChoice) {
                            if (canAsk()) ask = FavoriteAsk(track, state.locations)
                            else reportFailure("${name}收藏在多个位置，还没有移除，请回到这首歌再选")
                            return@launch
                        }
                    }
                    session.writeFavorite(track, !track.isFavorite, ids.orEmpty())
                }.onSuccess { result ->
                    when {
                        !session.current() -> Unit
                        !result.incomplete -> if (ask?.track?.id == track.id) ask = null
                        canAsk() -> ask = FavoriteAsk(track, report = result)
                        else -> reportFailure("${name}的收藏没有全部完成。${result.problems}")
                    }
                }.onFailure {
                    if (!session.current()) return@launch
                    val message = it.message ?: "收藏未确认，请刷新"
                    val open = ask?.takeIf { a -> latest == here && a.track.id == track.id }
                    if (open != null) open.error = message
                    else reportFailure("${name}${if (track.isFavorite) "取消收藏" else "收藏"}没成功：$message")
                }
            } finally { writing.remove(track.id) }
        }
    }

    ask?.let { current ->
        val track = current.track
        val results = current.report
        val busy = track.id in writing
        val palette = LocalPalette.current
        val title = if (results == null) "从哪里移除收藏" else if (track.isFavorite) "取消收藏结果" else "收藏结果"
        UpdateDialog(title, onDismiss = { if (track.id !in writing) ask = null }) {
            if (results == null) {
                Text("《${track.title}》", color = palette.ink2, fontSize = T.caption)
                Column {
                    SheetOptionRow(onClick = if (busy) null else ({ submit(track, emptyList()) })) {
                        Text("从所有收藏位置移除", color = palette.ink, fontSize = T.body)
                    }
                    current.choices.forEach { (id, name) ->
                        SheetOptionRow(onClick = if (busy) null else ({ submit(track, listOf(id)) })) {
                            Text(name, color = palette.ink, fontSize = T.body)
                        }
                    }
                }
                current.error?.let { Text(it, color = palette.bad, fontSize = T.caption) }
            } else WriteResultsPanel(results, busy, current.error) { submit(track, it) }
        }
    }
    return remember(session, place) { { track -> submit(track) } }
}

/** 歌曲菜单里的「转存到曲库」。同一首还在提交时不重复发，别的歌照常。 */
@Composable
internal fun rememberEntryAcquire(app: TrackFerryApp, session: NetworkRepository.ListSession): (Track) -> Unit {
    val sending = remember { mutableSetOf<Any>() }
    return { track ->
        val song = listOf(track.id, track.title, track.artist)
        if (sending.add(song)) app.writeScope.launch {
            try {
                playbackResult {
                    val item = JSONObject().put("title", track.title).put("artist", track.artist).put("album", track.album)
                    if (track.sourceKey != "missing") item.put("key", track.id.removePrefix("online:"))
                    session.request("POST", "/api/acquire/tasks", JSONObject().put("songs", JSONArray().put(item)))
                        .getJSONArray("tasks").getJSONObject(0)
                }.onSuccess {
                    if (!session.current()) return@onSuccess
                    val (ok, message) = acquireSubmission(track.title, it)
                    if (ok) app.playbackStore.showSuccess(message) else app.playbackStore.setErrorMessage(message)
                }.onFailure { if (session.current()) app.playbackStore.setErrorMessage(it.message ?: "转存提交失败") }
            } finally { sending.remove(song) }
        }
    }
}

/** 一张歌单可能同时有已加入、正在转存和未加入的歌，每项都保留自己的去向。 */
internal fun WriteTarget.playlistRows(name: String, source: String?, single: Boolean, autoScan: Boolean?): List<PlaylistRow> = buildList {
    val location = source?.ifBlank { null } ?: this@playlistRows.name.takeUnless { it == id || it.isBlank() }
    fun row(action: PlaylistAction, title: String, detail: String = "") {
        val subtitle = listOfNotNull(name, location?.takeUnless { it == name }, detail.ifBlank { null }).joinToString(" · ")
        add(PlaylistRow(id, title, subtitle, action))
    }
    fun count(n: Int, state: String) = if (single && status == state && n == 0) 1 else n
    val addedCount = count(added, "changed")
    val existing = count(unchanged, "unchanged")
    val pending = count(queued, "queued")
    val done = listOfNotNull(
        if (addedCount > 0) "已加入 $addedCount 首" else if (status == "changed") "已加入" else null,
        if (existing > 0) "$existing 首已在歌单中" else if (status == "unchanged") "已在歌单中" else null,
    ).joinToString("，")
    if (done.isNotEmpty()) row(PlaylistAction.List, done)
    if (pending > 0 || status == "queued") {
        row(PlaylistAction.Progress, if (pending > 0) "$pending 首正在转存" else "正在转存", when (autoScan) {
            true -> "入库后自动加入"
            false -> "自动扫描已关闭，扫描曲库后请手动加入"
            null -> ""
        })
    }
    if (incomplete) row(PlaylistAction.Retry, when {
        failed > 0 -> "$failed 首未加入"
        status == "unconfirmed" -> "未确认加入"
        else -> "未加入"
    }, message.trim())
}

/** 重试沿用原歌曲、目标编号和会话，不能再次建歌单，也不依赖已经收起的抽屉。 */
internal class PlaylistWrite(
    private val app: TrackFerryApp,
    private val session: NetworkRepository.ListSession,
    private val tracks: List<Track>,
    private val single: Boolean,
    private val names: Map<String, String>,
    private val sources: Map<String, String>,
    private val autoScan: Boolean?,
) {
    suspend fun submit(ids: List<String>, previous: WriteResults? = null): Boolean {
        if (!session.current()) return false
        val reply = playbackResult {
            app.networkRepository.addTracksToPlaylists(ids, tracks, session, single, sources)
        }.getOrElse { e ->
            WriteResults(ids.map { WriteTarget(it, "", "unconfirmed", e.message ?: "未收到有效的写入结果") })
        }
        if (!session.current()) return false
        val result = previous?.withRetry(reply, ids) ?: reply
        val rows = result.targets.flatMap { target ->
            target.playlistRows(names.getValue(target.id), sources[target.id], single, autoScan)
        }
        val cover = tracks.firstOrNull { !it.coverUrl.isNullOrBlank() } ?: tracks.first()
        app.playbackStore.showPlaylistResult(PlaybackNotice.PlaylistResult(cover, rows, session::current) { id ->
            if (session.current() && result.targets.any { it.id == id && it.incomplete }) {
                app.writeScope.launch { submit(listOf(id), result) }
            }
        })
        return !result.incomplete
    }
}
