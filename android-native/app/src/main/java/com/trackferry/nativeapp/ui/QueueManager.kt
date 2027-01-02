package com.trackferry.nativeapp.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import com.trackferry.nativeapp.TrackFerryApp
import com.trackferry.nativeapp.data.NetworkRepository
import com.trackferry.nativeapp.data.PlaySessions
import com.trackferry.nativeapp.data.SavedSession
import com.trackferry.nativeapp.data.playlistSongs
import com.trackferry.nativeapp.data.libraryNumber
import com.trackferry.nativeapp.data.PlaylistBatch
import com.trackferry.nativeapp.design.DesignTokens
import com.trackferry.nativeapp.design.LocalPalette
import com.trackferry.nativeapp.design.errorInk
import com.trackferry.nativeapp.design.spec
import com.trackferry.nativeapp.model.PlaybackSnapshot
import com.trackferry.nativeapp.model.Track
import com.trackferry.nativeapp.player.canStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun queueMatches(queue: List<Track>, query: String): List<Int> {
    val terms = query.trim().split(Regex("\\s+")).filter(String::isNotEmpty)
    return queue.indices.filter { index ->
        val track = queue[index]
        terms.all { term -> track.title.contains(term, true) || track.artist.contains(term, true) || track.album.contains(term, true) }
    }
}

@Composable
internal fun QueueQuery(value: String, change: (String) -> Unit) {
    TokenTextField(value, change, "在列表里找歌名、歌手或专辑", Modifier.fillMaxWidth().spec("queue.find"))
}

@Composable
internal fun QueueManager(app: TrackFerryApp, playback: PlaybackSnapshot, close: () -> Unit, select: (Int) -> Unit) {
    val queue = playback.queue
    val local = playback.outputTargetId == "local"
    val phone = app.playbackController
    val owner = LocalListSession.current?.takeUnless { app.switchingRepository.isSandboxMode() }
    val scope = rememberCoroutineScope()
    var query by remember { mutableStateOf("") }
    var selection by remember(queue) { mutableStateOf<Set<Int>?>(null) }
    var pending by remember(owner) { mutableStateOf<List<Track>?>(null) }
    var archive by remember { mutableStateOf(false) }
    var castQuery by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    fun back() {
        when {
            castQuery != null -> castQuery = null
            pending != null -> pending = null
            archive -> archive = false
            selection != null -> selection = null
            else -> close()
        }
    }
    BackHandler { back() }
    castQuery?.let { words ->
        CastSearch(app, playback.outputTargetId, words, back = { castQuery = null }, done = close)
        return
    }
    pending?.let { all ->
        if (all.size <= selectionLimit) BatchAddSheet(all, { pending = null }, { pending = null })
        else if (owner != null) {
            SplitQueue(app, owner, all) { pending = null }
            return
        }
    }
    if (archive && owner != null) {
        QueueArchives(app, owner, playback, { archive = false }, close)
        return
    }
    var matches by remember(query, queue) { mutableStateOf<List<Int>?>(null) }
    LaunchedEffect(queue, query, owner) {
        if (query.isBlank()) return@LaunchedEffect
        delay(180)
        val localHits = withContext(Dispatchers.Default) { queueMatches(queue, query) }
        matches = localHits
        val session = phone.currentSession() ?: return@LaunchedEffect
        if (owner != null && !app.networkRepository.isOffline) {
            playbackResult { PlaySessions(owner).find(session, query.trim()) }.onSuccess { hits ->
                if (hits.isNotEmpty() && queue === app.playbackStore.state.value.queue) {
                    matches = withContext(Dispatchers.Default) { (hits + localHits).distinct().sorted() }
                }
            }
        }
    }
    LaunchedEffect(playback.currentIndex) {
        selection?.takeIf { playback.currentIndex in it }?.let { selection = it - playback.currentIndex }
    }
    val chosen = selection
    val filter = query
    // 只有空查询才代表整份队列。防抖和检索期间还没有可全选的结果。
    val searching = filter.isNotBlank() && matches == null
    val rows = if (filter.isBlank()) null else matches.orEmpty()
    val count = rows?.size ?: queue.size
    val hidden = remember(chosen, rows, searching) {
        if (chosen.isNullOrEmpty() || rows == null || searching) 0
        else if (chosen.size < rows.size) chosen.count { rows.binarySearch(it) < 0 }
        else chosen.size - rows.count(chosen::contains)
    }
    var confirmHidden by remember(chosen, filter, hidden) { mutableStateOf(false) }
    fun edit(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        error = ""
        scope.launch {
            try { playbackResult { block() }.onFailure { error = it.message ?: "列表操作失败" } }
            finally { busy = false }
        }
    }
    LazyColumn(Modifier.fillMaxWidth().spec("queue.manage"), verticalArrangement = Arrangement.spacedBy(DesignTokens.Layout.spaceSmDp)) {
        item {
            FlowRow(modifier = Modifier.padding(bottom = DesignTokens.Layout.spaceMdDp),
                horizontalArrangement = Arrangement.spacedBy(DesignTokens.Layout.spaceSmDp),
                verticalArrangement = Arrangement.spacedBy(DesignTokens.Layout.spaceSmDp)) {
                QueueTool("返回") { back() }
                if (local && chosen == null) {
                    if (queue.size > 1) QueueTool("多选移除") { selection = emptySet() }
                    if (queue.isNotEmpty() && owner != null) QueueTool("整份存歌单") {
                        edit {
                            pending = withContext(Dispatchers.Default) {
                                queue.distinctBy { it.id.removePrefix("online:") }.also { tracks ->
                                    tracks.chunked(selectionLimit).forEach { playlistSongs(it) }
                                }
                            }
                        }
                    }
                    if (owner != null) QueueTool("播放存档") { archive = true }
                    DownloadCollection(queue)
                }
                if (chosen != null) {
                    QueueTool("全选结果", enabled = !busy && count > 0) {
                        if (query != filter || count == 0) return@QueueTool
                        edit {
                            val selected = withContext(Dispatchers.Default) {
                                (rows ?: queue.indices).filterNotTo(mutableSetOf()) { it == playback.currentIndex }
                            }
                            if (selection != null && query == filter) selection = selected
                        }
                    }
                    val confirmed = confirmHidden
                    val removeLabel = if (confirmed) "确认移除 ${chosen.size} 首" else "移除所选（${chosen.size}）"
                    QueueTool(removeLabel, chosen.isNotEmpty(), enabled = !busy && !searching && chosen.isNotEmpty()) {
                        if (query != filter || selection !== chosen || chosen.isEmpty() || searching) return@QueueTool
                        if (hidden > 0 && !confirmed) confirmHidden = true
                        else edit { phone.removeSelected(queue, chosen); selection = null }
                    }
                }
            }
            if (queue.isNotEmpty()) QueueQuery(query) { query = it }
            if (chosen != null) QueueNote(
                if (hidden > 0) "已选 ${chosen.size} 首，含当前筛选未显示的 $hidden 首。移除会包括这些歌。"
                else "批量移除会保留当前曲目",
                failed = hidden > 0,
            )
            if (!local && phone.tvNow?.whole == false) {
                QueueNote("先查当前附近的歌曲，整份列表需要分段读取。")
                if (query.isNotBlank()) QueueTool("查找完整列表") { castQuery = query.trim() }
            }
            if (busy) QueueNote("正在处理…")
            if (error.isNotBlank()) QueueNote(error, true)
            if (count == 0) QueueNote(if (queue.isEmpty()) "没有在放的歌" else if (searching) "正在查找…" else "没找到这首歌")
        }
        // 按位置惰性取行。重复的歌曲不共用标识，也不为整库生成一份键表。
        items(count) { n ->
            val index = rows?.get(n) ?: n
            val track = queue[index]
            val current = index == playback.currentIndex
            val picked = chosen?.contains(index) == true
            QueueSongRow(track.artwork, track.coverUrl, track.title,
                "第 ${index + 1} 首　" + track.dead.ifBlank { track.artist }, current = current,
                playing = current && playback.isPlaying, enabled = !busy && if (chosen != null) !current else track.canStart(),
                checked = chosen?.let { picked },
                playLabel = "播放第 ${index + 1} 首",
                onPlay = {
                    if (chosen != null) selection = selection?.let { if (index in it) it - index else it + index }
                    else if (app.playbackStore.state.value.queue === queue) { select(index); close() }
                    else error = "队列已刷新，请重新选择"
                }) {
                if (chosen != null) QueueNote(if (current) "保留" else if (picked) "已选" else "选择")
            }
        }
    }
}

@Composable
internal fun QueueNote(text: String, failed: Boolean = false) {
    Text(text, color = if (failed) LocalPalette.current.errorInk() else LocalPalette.current.ink2,
        fontSize = DesignTokens.TypeSize.caption, modifier = Modifier.padding(DesignTokens.Layout.spaceSmDp))
}

@Composable
private fun QueueArchives(
    app: TrackFerryApp, owner: NetworkRepository.ListSession, playback: PlaybackSnapshot, back: () -> Unit, done: () -> Unit,
) {
    val controller = app.playbackController
    val local by controller.listening.kept.collectAsState()
    val sessions = remember(owner) { PlaySessions(owner) }
    var saved by remember { mutableStateOf<List<SavedSession>>(emptyList()) }
    var error by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var remove by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    fun run(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        error = ""
        scope.launch {
            try {
                playbackResult { block() }.onFailure { error = it.message ?: "服务端存档不可用，请稍后再试" }
            } finally { busy = false }
        }
    }
    fun refresh() = run { saved = sessions.list() }
    LaunchedEffect(owner) { refresh() }
    LazyColumn(Modifier.fillMaxWidth().spec("queue.archives")) {
        item { QueueTool("返回") { back() } }
        if (local.isNotEmpty()) item { QueueNote("本机保留的列表") }
        keyedItems(local, key = { "local-" + it.id }) { entry ->
            ListenOption(entry.list.ifBlank { entry.track.title }, "本机 · 第 ${entry.index + 1} 首，共 ${entry.total} 首", enabled = !busy) {
                controller.putBack(entry.id)
                done()
            }
            QueueTool(if (remove == "local-" + entry.id) "确认删除" else "删除本机存档") {
                if (remove == "local-" + entry.id) controller.listening.forgetKept(entry.id)
                else remove = "local-" + entry.id
            }
        }
        item {
            QueueNote("服务端保留最近三份列表，放回后停在原进度。")
            if (playback.queue.isNotEmpty()) QueueTool("保存当前列表") {
                run {
                    val state = app.playbackStore.state.value
                    check(state.queue === playback.queue && state.outputTargetId == "local") { "队列已变化" }
                    sessions.save(state.queue, state.currentIndex, state.playMode, app.playbackStore.currentPositionMs())
                    saved = sessions.list()
                }
            }
            if (busy) QueueNote("正在读取或保存…")
            if (error.isNotBlank()) { QueueNote(error, true); QueueTool("重新读取") { refresh() } }
            else if (!busy && saved.isEmpty()) QueueNote("还没有服务端存档")
        }
        keyedItems(saved, key = { "server-" + it.id }) { entry ->
            ListenOption(entry.title.ifBlank { entry.current },
                "第 ${entry.index + 1} 首，共 ${entry.total} 首　${entry.current}　${formatTrackDurationText(entry.position)}",
                enabled = !busy && entry.total > 0) {
                run { controller.restoreServer(owner, entry.id); done() }
            }
            QueueTool(if (remove == entry.id) "确认删除" else "删除服务端存档") {
                if (remove == entry.id) run { sessions.remove(entry.id); saved = sessions.list() }
                else remove = entry.id
            }
        }
    }
}

/** 本地歌单每张最多两千首。重试时从未确认的那张继续，不再建一份同名歌单。 */
@Composable
private fun SplitQueue(app: TrackFerryApp, owner: NetworkRepository.ListSession, queue: List<Track>, close: () -> Unit) {
    val count = (queue.size - 1) / selectionLimit + 1
    var name by remember { mutableStateOf("") }
    var saved by remember { mutableIntStateOf(0) }
    var created by remember(owner, queue) { mutableStateOf<String?>(null) }
    var batch by remember(owner, queue) { mutableStateOf<PlaylistBatch?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    LazyColumn(Modifier.fillMaxWidth()) {
        item {
            QueueNote("去重后共 ${queue.size} 首，按播放顺序分成 $count 张本地歌单。已存 $saved 张。")
            TokenTextField(name, { name = it }, "歌单名", enabled = !busy && created == null && saved == 0)
            if (error.isNotEmpty()) QueueNote(error, true)
            if (!busy) QueueTool(if (error.isEmpty()) "分成 $count 张保存" else "继续保存") {
                if (name.isBlank() || busy) return@QueueTool
                busy = true
                error = ""
                scope.launch {
                    try {
                        playbackResult {
                            while (saved < count) {
                                currentCoroutineContext().ensureActive()
                                owner.checkCurrent()
                                val part = queue.subList(saved * selectionLimit, minOf(queue.size, (saved + 1) * selectionLimit))
                                val id = created ?: app.networkRepository.createPlaylistAt(owner, "${name.trim()} · ${saved + 1}", "local")
                                    .guid.also { created = it }
                                if (batch == null && part.all { it.libraryNumber() != null }) batch = owner.playlistBatch(part)
                                val result = batch?.submit(listOf(id)) ?: app.networkRepository.addTracksToPlaylists(listOf(id), part, owner)
                                check(!result.incomplete) { result.problems }
                                created = null
                                batch = null
                                saved++
                            }
                            app.playbackStore.showSuccess("已保存 $saved 张歌单")
                            close()
                        }.onFailure { error = it.message ?: "保存失败" }
                    } finally { busy = false }
                }
            }
            QueueTool(if (busy) "停止后续保存" else "返回") { close() }
        }
    }
}

@Composable
private fun CastSearch(app: TrackFerryApp, id: String, query: String, back: () -> Unit, done: () -> Unit) {
    val owner = LocalListSession.current ?: return
    val matches = remember { mutableStateListOf<Pair<Int, Track>>() }
    var state by remember { mutableStateOf<NetworkRepository.TvSnapshot?>(null) }
    var read by remember { mutableIntStateOf(0) }
    var error by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(id, owner, query) {
        playbackResult {
            val snapshot = app.networkRepository.takeTvSnapshot(id).getOrThrow()
            check(!snapshot.whole) { "设备列表已更新，请返回重新打开" }
            state = snapshot
            while (read < snapshot.total) {
                currentCoroutineContext().ensureActive()
                val page = app.networkRepository.tvWindow(owner, snapshot, read)
                val found = withContext(Dispatchers.Default) { queueMatches(page, query) }
                matches.addAll(found.map { (read + it) to page[it] })
                read += page.size
            }
        }.onFailure { error = it.message ?: "读取失败，请返回重试" }
    }
    LazyColumn(Modifier.fillMaxWidth().spec("queue.cast.find")) {
        item {
            QueueTool("返回") { back() }
            QueueNote("查找「$query」　已查 $read / ${state?.total ?: 0} 首，匹配 ${matches.size} 首")
            if (error.isNotBlank()) QueueNote(error, true)
        }
        keyedItemsIndexed(matches, "cast", { it.first.toString() }) { _, (index, track) ->
            QueueSongRow(track.artwork, track.coverUrl, track.title, "第 ${index + 1} 首　${track.artist}",
                enabled = !busy && track.canStart(), onPlay = {
                    val snapshot = state ?: return@QueueSongRow
                    if (busy || app.playbackStore.state.value.outputTargetId != id) return@QueueSongRow
                    busy = true
                    scope.launch {
                        try {
                            owner.checkCurrent()
                            app.networkRepository.tvQueueCommand(snapshot, "jump", index).getOrThrow()
                            done()
                        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                        catch (e: Exception) { error = e.message ?: "设备未确认切歌" }
                        finally { busy = false }
                    }
                })
        }
    }
}
