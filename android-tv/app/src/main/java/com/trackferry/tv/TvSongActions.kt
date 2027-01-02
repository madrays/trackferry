package com.trackferry.tv

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.border
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.tv.material3.Text
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 长按一首歌弹出的操作，和网页歌曲菜单对应：收藏、加入歌单、看 MV、转存到曲库、去搜一下。
 */
@Composable
internal fun TvSongActions(nas: NasConnection, song: NasTrack, onDismiss: () -> Unit, look: ((String) -> Unit)? = null, changed: () -> Unit = {}) {
    val mv = LocalMvHost.current
    val showResult = LocalPlaylistResult.current
    var busy by remember { mutableStateOf(false) }
    val track = song
    val online = track.id <= 0
    val key = if (online) track.online.takeIf { it.isNotBlank() } else track.id.toString()
    val ref = remember(track) { SongRef.of(track) }
    var acquire by remember { mutableStateOf<TvAcquire?>(null) }
    var task by remember { mutableStateOf<TvAcquireTask?>(null) }
    var said by remember { mutableStateOf("") }
    var picking by remember { mutableStateOf(false) }
    val fav = rememberTvFavoriteFlow(nas, key, ref, onChanged = changed, onNotice = { said = it }, autoScan = { acquire?.autoScan })
    val locked = busy || fav.busy
    Dialog(onDismissRequest = { if (!locked) onDismiss() }, properties = DialogProperties(usePlatformDefaultWidth = false)) { CarScaled {
        var poll by remember { mutableStateOf(0) } // 点了下载就加一，重新开始看进度
        val first = remember { FocusRequester() }
        val favPanelFocus = remember { FocusRequester() }
        val scope = rememberCoroutineScope()
        LaunchedEffect(key, online, poll) {
            if (!online || key == null) return@LaunchedEffect
            // 看能不能转存、这首是不是已经在队列里；下着就隔几秒再看一眼
            while (true) {
                try {
                    val a = withContext(Dispatchers.IO) { nas.acquire() }
                    acquire = a
                    task = a.tasks.firstOrNull { t -> t.id == task?.id } ?: a.tasks.firstOrNull { it.key == key }
                        ?: a.tasks.firstOrNull { it.title.equals(track.title, true) && it.artist.equals(track.artist, true) }
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { }
                if (task?.active != true) { delay(10_000); if (task?.active != true) return@LaunchedEffect }
                delay(3_000)
            }
        }
        var picked by remember { mutableStateOf(false) }
        val pickFocus = remember { FocusRequester() }
        LaunchedEffect(picking, fav.view != null) {
            withFrameNanos {}
            when {
                picking -> picked = true
                fav.view != null -> picked = false
                picked && pickFocus.take() -> Unit
                else -> first.take()
            }
        }
        fun closeSubOrDialog() {
            if (locked) return
            when {
                picking -> picking = false
                fav.view != null -> fav.close()
                else -> onDismiss()
            }
        }
        BackHandler(picking || fav.view != null) { closeSubOrDialog() }
        fun act(work: suspend () -> String) {
            if (locked) return
            busy = true
            scope.launch {
                said = try { work() } catch (e: CancellationException) { throw e } catch (e: Exception) { e.tvMessage("没办成，稍后再试") }
                finally { busy = false }
            }
        }
    GlassScrim(::closeSubOrDialog) {
        val shape = RoundedCornerShape(24.dp)
        val inSubPanel = picking || fav.view != null
        val car = LocalCarFrame.current != null
        Column(Modifier.padding(vertical = 12.dp).widthIn(max = 620.dp).fillMaxWidth(panelPart(.54f)).heightIn(max = 620.dp)
            .glass(shape).carPanel()
            .padding(horizontal = 26.dp, vertical = 22.dp).then(if (inSubPanel) Modifier else Modifier.verticalScroll(rememberScrollState())), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (picking) {
                CarBack { closeSubOrDialog() }
                TvPlaylistPicker(nas, PlaylistSong(track), changed = changed) {
                    onDismiss()
                    showResult(it)
                }
                return@Column
            }
            if (fav.view != null) {
                CarBack { closeSubOrDialog() }
                TvFavoritePanel(fav, favPanelFocus)
                return@Column
            }
            Row(Modifier.padding(bottom = 8.dp), horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    FitText(track.title, color = Ink, fontSize = 24.sp, fontWeight = FontWeight.SemiBold)
                    FitText(listOf(track.artist, track.album).filter { it.isNotBlank() }.joinToString(" · ").ifBlank { "没有歌手信息" },
                        color = Muted, fontSize = 14.sp)
                }
                if (online) TrackOrigin(song, Modifier.widthIn(max = 180.dp)) else LibraryPill()
                if (car) GlyphButton("关闭", TvGlyph.Close, enabled = !locked, onClick = ::closeSubOrDialog)
            }
            if (said.isNotBlank() || locked) Text(if (locked) "正在处理…" else said, color = if (locked) Muted else Ink, fontSize = 14.sp)
            var focusSet = false
            fun mod(): Modifier = if (!focusSet) { focusSet = true; Modifier.fillMaxWidth().focusRequester(first) } else Modifier.fillMaxWidth()
            if (key != null) {
                val starred = fav.favorite == true
                ActionRow(if (starred) "取消收藏" else "收藏", TvGlyph.Favorite, mod(), enabled = !locked, on = starred) {
                    fav.toggle(PlaylistSong(track), starred)
                }
                ActionRow("加入歌单", TvGlyph.Add, mod().focusRequester(pickFocus), enabled = !locked) { said = ""; picking = true }
                if (track.canPlay) {
                    fun insert(next: Boolean) {
                        val player = PlaybackService.localQueue
                        when {
                            player == null || NasPlayback.connection?.pairing != nas.pairing -> said = "播放连接已变化"
                            player.enqueue(listOf(track), next) -> onDismiss()
                            else -> said = "播放队列已满"
                        }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        ActionRow("下一首放", TvGlyph.Next, Modifier.weight(1f), enabled = !locked) { insert(true) }
                        ActionRow("放到队尾", TvGlyph.Queue, Modifier.weight(1f), enabled = !locked) { insert(false) }
                    }
                }
                if (LocalCarFrame.current != null && !online) {
                    val (words, press) = rememberCarSong(track) { said = it }
                    ActionRow(words.label, TvGlyph.Download, mod(), on = words.on, note = words.note, onClick = press)
                    val context = androidx.compose.ui.platform.LocalContext.current
                    if (!carOffline()) ActionRow("本次存原件", TvGlyph.SaveList, mod(), enabled = !locked) {
                        onDismiss()
                        CarPicks.original(context, nas, track)
                    }
                }
                if (mv != null && hasMv(track.id)) ActionRow("看 MV", TvGlyph.Film, mod()) {
                    onDismiss()
                    mv.open(MvSong(track.id, track.title, track.artist, track.album, track.cover))
                }
                val t = task
                val canGet = acquire?.let { it.on && it.ready } == true
                if (online && (canGet || t != null)) ActionRow(t?.actionLabel ?: "转存到曲库",
                    TvGlyph.Download, mod(), enabled = !locked, note = acquire?.via?.takeIf { it.isNotEmpty() && t == null }?.let { "经$it" } ?: "") {
                    if (t != null && t.status != "failed") { said = "《${track.title}》${t.label}"; return@ActionRow }
                    act {
                        val (added, a) = withContext(Dispatchers.IO) { nas.enqueueAcquire(track) }
                        acquire = a
                        task = added
                        poll++
                        if (added != null && !added.active) "《${track.title}》${added.label}" else "《${track.title}》已加入转存队列"
                    }
                }
                if (online && t != null && (t.hint.warning || t.hint == AcquireHint.Saved)) {
                    val detail = t.detail
                    if (detail.isNotBlank()) Text(detail, color = if (t.hint.warning) Accent else Muted, fontSize = 14.sp)
                }
            }
            if (look != null) ActionRow("去搜一下", TvGlyph.Search, mod()) { onDismiss(); look("${track.title} ${track.artist}".trim()) }
            if (!car || key == null) ActionRow("关闭", TvGlyph.Close, mod(), onClick = onDismiss)
        }
        }
    } }
}

@Composable
internal fun AcquireRowAction(hint: AcquireHint, onClick: () -> Unit) {
    RowActionIcon(
        label = hint.text.ifEmpty { "转存到曲库" },
        glyph = TvGlyph.Download,
        tint = if (hint.warning) Accent else Teal,
        text = hint.text,
        onClick = onClick,
    )
}

@Composable
private fun ActionRow(label: String, glyph: TvGlyph, modifier: Modifier, enabled: Boolean = true, on: Boolean = false, note: String = "", onClick: () -> Unit) {
    FerryTile(modifier, onClick = onClick, enabled = enabled) {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 11.dp), horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
            StageIcon(glyph, Modifier.size(18.dp), if (on) Accent else Ink)
            FitText(label, Modifier.weight(1f), color = Ink, fontSize = 17.sp)
            if (note.isNotBlank()) Text(note, color = Muted, fontSize = 12.sp, maxLines = 1)
        }
    }
}
