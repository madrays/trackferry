package com.trackferry.tv

import android.content.Context
import android.util.AtomicFile
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.common.Player
import com.google.gson.Gson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

internal data class PastList(val songs: List<NasTrack>, val index: Int, val position: Long, val mode: String, val title: String) {
    val current get() = songs[index]
    fun putBack(player: Player) {
        player.pause()
        player.stop()
        player.setMediaItems(songs.map { it.mediaItem(true) }, index, position)
        player.startMode(mode, arranged = true)
    }
}

/** 单独按配对身份保存，不复用断线重连凭据、遥控命令或车机副本的归属。 */
internal class TvArchive(context: Context, link: TvLink) {
    companion object {
        private val io = Dispatchers.IO.limitedParallelism(1)
        private val gson = Gson()
    }
    private val owner = carOwner(link.server.pin, link.token)
    private val dir = context.noBackupFilesDir
    private val lists = AtomicFile(File(dir, "lists-$owner.gz"))

    private fun <T> read(file: AtomicFile, type: Class<Array<T>>): List<T> = try {
        GZIPInputStream(file.openRead()).bufferedReader().use { gson.fromJson(it, type).toList() }
    } catch (_: Exception) { emptyList() }

    private fun write(file: AtomicFile, items: List<*>) {
        val out = file.startWrite()
        try {
            val zip = GZIPOutputStream(out)
            val writer = zip.bufferedWriter()
            gson.toJson(items, writer)
            writer.flush()
            zip.finish()
            file.finishWrite(out)
            zip.close()
        } catch (e: Exception) {
            file.failWrite(out)
            throw e
        }
    }

    private val history = AtomicFile(File(dir, "recent-$owner.gz"))

    suspend fun recent(): List<NasTrack> = withContext(io) { read(history, Array<NasTrack>::class.java) }

    suspend fun heard(song: NasTrack) = withContext(io) {
        if (!song.canPlay) return@withContext
        val older = recent().filterNot { it.identity == song.identity }
        write(history, listOf(song) + older.take(99))
    }

    suspend fun clearRecent() = withContext(io) { write(history, emptyList<NasTrack>()) }

    suspend fun previous(): List<PastList> = withContext(io) {
        read(lists, Array<PastList>::class.java).filter { it.songs.size in 1..MAX_QUEUE && it.index in it.songs.indices }
    }

    suspend fun keep(snapshot: Playback, position: Long, name: String) = withContext(io) {
        if (snapshot.itemIndex !in snapshot.items.indices || snapshot.items.size > MAX_QUEUE) return@withContext
        val tracks = snapshot.items.map { it.song() ?: return@withContext }
        val recent = PastList(tracks, snapshot.itemIndex, position.coerceAtLeast(0), snapshot.mode, name)
        val all = mutableListOf(recent)
        var capacity = 2 * MAX_QUEUE - tracks.size
        for (list in previous()) {
            if (all.size >= 4 || list.songs.size > capacity) break
            if (list.songs.size == tracks.size && tracks.indices.all { list.songs[it].identity == tracks[it].identity }) continue
            all += list
            capacity -= list.songs.size
        }
        write(lists, all)
    }
}

@Composable
internal fun PastLists(nas: NasConnection, now: Playback, close: () -> Unit) {
    val context = LocalContext.current
    val snapshot = remember { now }
    var previous by remember { mutableStateOf<List<PastList>?>(null) }
    var error by remember { mutableStateOf(false) }
    LaunchedEffect(nas.pairing) { previous = TvArchive(context, nas.link).previous() }
    CarSheet("先前列表", close, scroll = false) { first ->
        TvButton("返回", Modifier.focusRequester(first), glyph = TvGlyph.Back, onClick = close)
        if (error) FitText("当前队列已变化，请重新打开", color = Accent, fontSize = 16.sp)
        if (previous?.isEmpty() == true) FitText("还没有换下的列表", color = Muted, fontSize = 16.sp)
        LazyColumn(Modifier.weight(1f, fill = false)) {
            keyedItems(previous.orEmpty(), key = { it.current.identity }) { list ->
                FerryTile(Modifier.fillMaxWidth(), onClick = {
                    if (PlaybackService.restoreList?.invoke(nas, snapshot, list) == true) close() else error = true
                }) {
                    Column(Modifier.padding(12.dp)) {
                        FitText(list.title.ifBlank { list.current.title }, color = Ink, fontSize = 18.sp)
                        FitText("${list.index + 1} / ${list.songs.size} · ${list.current.title} · ${clock(list.position)}", color = Muted, fontSize = 14.sp)
                    }
                }
            }
        }
    }
}

@Composable
internal fun RecentButton(nas: NasConnection) {
    var open by remember(nas.pairing) { mutableStateOf(false) }
    TvButton("最近播放") { open = true }
    if (!open) return
    val context = LocalContext.current
    val store = remember(nas.pairing) { TvArchive(context, nas.link) }
    val scope = rememberCoroutineScope()
    var confirm by remember { mutableStateOf(false) }
    var songs by remember { mutableStateOf<List<NasTrack>?>(null) }
    var error by remember { mutableStateOf("") }
    LaunchedEffect(store) { songs = store.recent() }
    CarSheet("最近播放", { open = false }, scroll = false) { first ->
        Row(Modifier.hang(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            TvButton(if (confirm) "取消" else "返回", Modifier.focusRequester(first)) {
                if (confirm) confirm = false else open = false
            }
            if (!songs.isNullOrEmpty()) TvButton(if (confirm) "确认清空本机记录" else "清空记录") {
                if (!confirm) confirm = true else scope.launch {
                    try {
                        store.clearRecent()
                        songs = emptyList()
                        error = ""
                        first.take()
                    } catch (_: java.io.IOException) { error = "清空失败，请重试" }
                    confirm = false
                }
            }
        }
        if (error.isNotBlank()) FitText(error, color = Accent, fontSize = 16.sp)
        if (songs?.isEmpty() == true) FitText("暂无播放记录", color = Muted, fontSize = 16.sp)
        LazyColumn(Modifier.weight(1f, fill = false)) {
            keyedItems(songs.orEmpty(), key = { it.identity }) { song ->
                TvTrackRow(nas, song) {
                    if (NasPlayback.connection?.pairing == nas.pairing &&
                        PlaybackService.playCatalog?.invoke(listOf(song), 0, true, null, 0) == true) open = false
                    else error = "播放连接已变化"
                }
            }
        }
    }
}
