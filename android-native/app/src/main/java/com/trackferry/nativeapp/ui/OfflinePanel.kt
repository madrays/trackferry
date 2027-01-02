package com.trackferry.nativeapp.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.trackferry.nativeapp.TrackFerryApp
import com.trackferry.nativeapp.data.NetworkRepository
import com.trackferry.nativeapp.data.PlaySessions
import com.trackferry.nativeapp.data.catalogSlice
import com.trackferry.nativeapp.data.downloadable
import com.trackferry.nativeapp.data.localOwner
import com.trackferry.nativeapp.design.DesignTokens
import com.trackferry.nativeapp.design.GlassBottomSheet
import com.trackferry.nativeapp.design.spec
import com.trackferry.nativeapp.model.Track
import com.trackferry.nativeapp.network.AdminApiHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun TrackFerryApp.saveOffline(tracks: List<Track>, owner: NetworkRepository.ListSession, originals: Set<String> = emptySet()) {
    writeScope.launch {
        playbackResult {
            val added = networkRepository.queueDownloads(tracks, owner, originals)
            val skipped = withContext(Dispatchers.Default) { tracks.count { !it.downloadable } }
            owner.checkCurrent()
            val note = if (added == 0) "可下载的歌曲已保存或在排队" else "已加入 $added 首，可在「本机下载与缓存」查看"
            playbackStore.showSuccess(note + if (skipped > 0) "，跳过 $skipped 首不可下载的歌曲" else "")
        }.onFailure { if (owner.current()) playbackStore.setErrorMessage(it.message ?: "下载失败") }
    }
}

@Composable
internal fun DownloadCollection(
    tracks: List<Track> = emptyList(), catalog: AllSongsState? = null, range: String = "",
) {
    val app = LocalContext.current.applicationContext as? TrackFerryApp ?: return
    if (!AdminApiHelper.rememberIsLive(app)) return
    val owner = LocalListSession.current ?: return
    val downloads = if (catalog == null) remember(tracks) {
        tracks.filter(Track::downloadable).distinctBy(Track::id)
    } else emptyList()
    val total = catalog?.total ?: downloads.size
    if (total <= 0 || catalog?.loading == true || catalog?.error != null) return
    var confirm by remember(owner, tracks, total, catalog?.sort) { mutableStateOf(false) }
    QueueTool("下载到本机", songCount = total) { confirm = true }
    if (!confirm) return
    val sort = catalog?.sort ?: "added"
    DownloadConfirmation(total, range = range, onDismiss = { confirm = false }, read = {
        val songs = when {
            catalog == null -> downloads
            catalog.fromServer -> PlaySessions(owner).legacyLibrary(sort, total)
            else -> app.networkRepository.catalogSlice(byName = sort == "name")
        }
        owner.checkCurrent()
        songs
    }) { songs -> app.saveOffline(songs, owner) }
}

@Composable
internal fun DownloadConfirmation(
    total: Int, onDismiss: () -> Unit, read: suspend () -> List<Track>, range: String = "", save: (List<Track>) -> Unit,
) {
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    fun cancel() {
        // 先停止读表，避免在抽屉退出的同一帧把任务交给后台。
        scope.cancel()
        onDismiss()
    }
    Dialog(onDismissRequest = ::cancel, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        GlassBottomSheet(visible = true, title = "下载到本机", onDismiss = ::cancel) {
            Column(Modifier.fillMaxWidth().spec("downloads.confirm").verticalScroll(rememberScrollState())) {
                if (range.isBlank()) QueueNote("共 $total 首。只保存允许下载的曲库歌曲，已有下载会保留。下载可能占用较多空间和流量。")
                else QueueNote("$range · 可存 $total 首，跳过已下载")
                if (error.isNotEmpty()) QueueNote(error, true)
                ListenOption(if (busy) "正在读取列表…" else "开始下载", enabled = !busy) {
                    if (busy) return@ListenOption
                    busy = true
                    scope.launch {
                        playbackResult {
                            val songs = read()
                            currentCoroutineContext().ensureActive()
                            check(songs.size == total) { "曲库已更新，请重新打开" }
                            save(songs)
                            onDismiss()
                        }.onFailure {
                            error = it.message ?: "读取失败，请重试"
                            busy = false
                        }
                    }
                }
                ListenOption("取消", action = ::cancel)
            }
        }
    }
}

@Composable
internal fun OfflinePanel(app: TrackFerryApp, close: () -> Unit) {
    val repo = app.networkRepository
    val owner = LocalListSession.current ?: return
    val library by repo.library.collectAsState()
    val downloads = repo.offlineDownloads
    val status by downloads.state.collectAsState()
    val stats by app.audioCacheManager.cacheStats.collectAsState()
    var query by remember(owner) { mutableStateOf("") }
    var rows by remember(owner, query) { mutableStateOf<List<Track>?>(null) }
    var missing by remember(owner, query) { mutableStateOf<List<String>>(emptyList()) }
    var removing by remember(owner, query) { mutableStateOf("") }
    LaunchedEffect(owner) { withContext(Dispatchers.IO) { if (owner.current()) repo.refreshDownloads() } }
    LaunchedEffect(owner, library.downloadedTrackIds, library.catalogRevision, query) {
        if (status.active != null || query.isNotBlank()) kotlinx.coroutines.delay(250)
        val ids = library.downloadedTrackIds
        val (visible, absent) = withContext(Dispatchers.IO) {
            val tracks = repo.tracksForPlaylist(ids.toList()).associateBy(Track::id)
            val all = ids.mapNotNull { tracks[it] ?: repo.getTrack(it) }.filter { it.downloadable }
            val listed = if (query.isBlank()) all else queueMatches(all, query).map(all::get)
            listed to (ids - all.mapTo(hashSetOf(), Track::id)).toList()
        }
        if (owner.current()) { rows = visible; missing = absent }
    }
    if (removing.isNotEmpty()) RemoveDownloadDialog(app, owner, removing, { removing = "" }) { removing = "" }
    val songs = rows.orEmpty()
    LazyColumn(Modifier.fillMaxWidth().spec("downloads.manage")) {
        item {
            QueueNote("已保存 ${stats.pinnedTrackCount} 首　音频占用 ${stats.usedMb} MB")
            FollowedLists(app)
            status.active?.let { active ->
                val progress by app.audioCacheManager.downloadProgress.collectAsState()
                val percent = progress[active.id]?.let { " · ${(it * 100).toInt()}%" }.orEmpty()
                QueueNote("正在下载《${active.title}》$percent　等待 ${status.waiting} 首")
                FlowRow(horizontalArrangement = Arrangement.spacedBy(DesignTokens.Layout.spaceSmDp)) {
                    QueueTool("取消这首") { downloads.cancel(active.id) }
                    if (status.waiting > 0) QueueTool("取消剩余下载") { downloads.cancel() }
                }
            }
            if (status.paused) {
                QueueNote("连续下载失败，已暂停。还有 ${status.waiting} 首等待下载。", true)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(DesignTokens.Layout.spaceSmDp)) {
                    QueueTool("继续下载") { downloads.resume() }
                    QueueTool("取消剩余下载") { downloads.cancel() }
                }
            }
            if (status.failed.isNotEmpty()) {
                QueueTool("重试失败的 ${status.failed.size} 首") { app.saveOffline(status.failed.map { it.track }, owner, status.failed.filter { it.original }.map { it.track.id }.toSet()) }
            }
        }
        keyedItems(status.failed, key = { "failed-" + it.track.id }) { failed ->
            ListenOption("重试 · " + failed.track.title, failed.reason) { app.saveOffline(listOf(failed.track), owner, if (failed.original) setOf(failed.track.id) else emptySet()) }
        }
        item {
            if (library.downloadedTrackIds.isNotEmpty()) QueueQuery(query) { query = it }
            if (songs.isEmpty()) QueueNote(when {
                rows == null -> "正在读取下载…"
                query.isNotBlank() -> "没找到这首歌"
                else -> "还没有可播放的下载"
            })
        }
        keyedItemsIndexed(songs, "download", Track::id) { index, track ->
            QueueSongRow(track.artwork, track.coverUrl, track.title, track.artist, onPlay = {
                app.playbackController.playDownloads(songs, index)
                close()
            }) {
                QueueTool("移除") { removing = track.id }
            }
        }
        if (query.isBlank()) keyedItems(missing, key = { "missing-$it" }) { id ->
            ListenOption("曲库中已找不到的下载", "移除下载") {
                removing = id
            }
        }
    }
}

@Composable
internal fun RemoveDownloadDialog(app: TrackFerryApp, owner: NetworkRepository.ListSession, id: String,
    cancel: () -> Unit, done: () -> Unit) {
    val qualities by produceState<Map<String, Boolean>?>(null, owner, id) {
        value = withContext(Dispatchers.IO) {
            val format = app.networkRepository.getTrack(id)?.qualityLabel.orEmpty().substringBefore(' ').lowercase()
            app.audioCacheManager.pinnedVersions(id, format)
        }
    }
    UpdateDialog("移除下载", cancel) {
        if (qualities == null) PlaybackSpinner()
        else if (qualities.isNullOrEmpty()) ListenOption("已移除", action = cancel)
        else qualities.orEmpty().forEach { (key, original) ->
            val name = when {
                original -> "原文件"
                key.toIntOrNull() != null -> "${key}k"
                key.startsWith("original") -> "已有副本"
                else -> "兼容版"
            }
            ListenOption("移除 · $name") {
                if (owner.current()) {
                    app.currentMe.value.localOwner()?.let { app.downloadFollows.removed(it, id) }
                    app.networkRepository.removeDownload(id, key)
                }
                done()
            }
        }
        ListenOption("取消", action = cancel)
    }
}

@Composable
internal fun FollowDownloads(id: String, name: String) {
    val app = LocalContext.current.applicationContext as? TrackFerryApp ?: return
    val owner = app.currentMe.collectAsState().value.localOwner() ?: return
    val session = LocalListSession.current ?: return
    val follows = app.downloadFollows
    val revision by follows.revision.collectAsState()
    val active = remember(owner, id, revision) { id in follows.lists(owner) }
    var confirm by remember(owner, id) { mutableStateOf(false) }
    Box(Modifier.spec("downloads.follow")) {
        QueueTool(if (active) "已自动下载" else "自动下载", pressed = active) {
            if (!session.current()) return@QueueTool
            if (active) follows.set(owner, id, null) else confirm = true
        }
    }
    if (confirm) UpdateDialog(if (id == "favorites") "自动下载全部收藏" else "自动下载整张歌单", { confirm = false }) {
        QueueNote("前台非计费网络补存曲库歌，移出仍保留")
        ListenOption("开启自动下载") {
            if (session.current()) follows.set(owner, id, name)
            confirm = false
        }
        ListenOption("取消") { confirm = false }
    }
}

@Composable
private fun FollowedLists(app: TrackFerryApp) {
    val owner = app.currentMe.collectAsState().value.localOwner() ?: return
    val follows = app.downloadFollows
    val revision by follows.revision.collectAsState()
    val lists = remember(owner, revision) { follows.lists(owner) }
    if (lists.isEmpty()) return
    val failed by follows.failed.collectAsState()
    var open by remember(owner) { mutableStateOf(false) }
    QueueTool("自动下载 · ${lists.size}" + if (failed.isEmpty()) "" else " · 读取失败") { open = true }
    if (open) UpdateDialog("自动下载", { open = false }) {
        lists.forEach { (id, name) ->
            ListenOption(name, if (id in failed) "读取失败 · 停止跟踪" else "停止跟踪") {
                follows.set(owner, id, null)
                if (lists.size == 1) open = false
            }
        }
        ListenOption("立即检查") { follows.refresh(); open = false }
    }
}
