package com.trackferry.tv

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal sealed interface TvFavoriteView {
    val song: PlaylistSong
    data class Remove(override val song: PlaylistSong, val locations: List<FavoriteLocation>) : TvFavoriteView
    data class Result(
        override val song: PlaylistSong, val desired: Boolean, val reply: FavoriteWrite, val picked: FavoriteLocation?,
    ) : TvFavoriteView
}

internal fun favoriteSuccessMessage(desired: Boolean, reply: FavoriteWrite, pickedName: String?, autoScan: Boolean?): String = when {
    desired && reply.queued -> (if (reply.favorite) "已收藏，" else "已加入转存队列，") + queuedFavoriteMessage(autoScan)
    desired -> "已收藏"
    pickedName != null -> "已从「$pickedName」移除收藏"
    reply.favorite -> "仍有收藏，请刷新后核对"
    else -> "已从所有收藏位置移除"
}

/** 播放页和歌曲菜单共用的收藏状态机：即时翻心、失败回滚、多处选位置、旧服取消前确认与失败项重试。 */
internal class TvFavoriteFlow(private val scope: CoroutineScope) {
    private var state by mutableStateOf<FavoriteState?>(null)
    private var pending by mutableStateOf<Boolean?>(null)
    val favorite get() = pending ?: state?.favorite
    var view by mutableStateOf<TvFavoriteView?>(null); private set
    var error by mutableStateOf(""); private set
    var busy by mutableStateOf(false); private set
    private var nas: NasConnection? = null
    private var key: String? = null
    private var generation = 0
    private var onChanged: () -> Unit = {}
    private var onNotice: (String) -> Unit = {}
    private var onPanel: (Boolean) -> Unit = {}
    private var autoScan: () -> Boolean? = { null }

    fun bind(nas: NasConnection?, key: String?, onChanged: () -> Unit, onNotice: (String) -> Unit, onPanel: (Boolean) -> Unit, autoScan: () -> Boolean?) {
        this.onChanged = onChanged; this.onNotice = onNotice; this.onPanel = onPanel; this.autoScan = autoScan
        if (this.nas === nas && this.key == key) return
        this.nas = nas; this.key = key; generation++
        state = null; pending = null; view = null; error = ""; busy = false
    }

    suspend fun load(sentNas: NasConnection, sentKey: String, ref: SongRef) {
        val gen = generation
        val loaded = orNull { withContext(Dispatchers.IO) { sentNas.favoriteState(ref) } } ?: return
        if (nas === sentNas && key == sentKey && generation == gen) state = loaded
    }

    private fun show(next: TvFavoriteView?) {
        view = next; error = ""; onPanel(next != null)
    }

    fun close() { if (!busy) show(null) }

    fun toggle(song: PlaylistSong, shown: Boolean) = submit(song, !shown)

    fun remove(picked: FavoriteLocation?) {
        val active = view as? TvFavoriteView.Remove ?: return
        submit(active.song, false, picked)
    }

    fun retry() {
        val report = view as? TvFavoriteView.Result ?: return
        submit(report.song, report.desired, report.picked)
    }

    private fun submit(song: PlaylistSong, desired: Boolean, picked: FavoriteLocation? = null) {
        val server = nas ?: return
        if (busy || key == null) return
        val gen = ++generation
        val toggle = view == null
        val retry = (view as? TvFavoriteView.Result)?.reply
        if (toggle && state != null) pending = desired
        busy = true; error = ""
        scope.launch {
            try {
                var choice = picked
                if (toggle) {
                    val known = state
                    val fresh = if (desired && known != null) known else withContext(Dispatchers.IO) { server.favoriteState(song.ref) }
                    if (gen != generation) return@launch
                    // 以按下时看到的心形为准。空心重查发现已有收藏，只更新显示。
                    if (known?.missingFrom(fresh) == true) {
                        onNotice("暂时无法确认收藏位置，请稍后再试")
                        return@launch
                    }
                    state = fresh
                    if (desired == fresh.favorite) return@launch
                    if (fresh.needsConfirm) return@launch show(TvFavoriteView.Remove(song, fresh.locations))
                    choice = fresh.locations.singleOrNull()
                    pending = desired
                }
                val targets = retry?.failedIds ?: listOfNotNull(choice?.id)
                val write = withContext(Dispatchers.IO) { server.writeFavorite(song.ref, desired, targets) }
                if (write.changed && nas === server) onChanged()
                if (gen != generation) {
                    if (write.incomplete && nas === server) onNotice("《${song.title}》的收藏没有全部完成")
                    return@launch
                }
                val reply = if (retry == null) write else write.copy(targets = mergeFavoriteTargets(retry.targets, write.targets))
                val applied = reply.targets.filter { it.ok && it.status != "queued" }
                var locations = if (desired) applied.map { FavoriteLocation(it.id, it.name) }
                    else state?.locations.orEmpty().filterNot { loc -> applied.any { it.id == loc.id } }
                // 电视只能查单曲，空回执和空查询都不能证明未选的远端收藏已消失。
                if (!desired && !reply.favorite && locations.isNotEmpty()) {
                    val checked = orNull { withContext(Dispatchers.IO) { server.favoriteState(song.ref) } }
                    if (gen != generation) return@launch
                    locations = (locations + checked?.locations.orEmpty()).distinctBy { it.id }
                }
                val result = reply.copy(favorite = reply.favorite || locations.isNotEmpty())
                state = FavoriteState(result.favorite, locations)
                if (result.incomplete) return@launch show(TvFavoriteView.Result(song, desired, result, choice))
                val scan = autoScan() ?: if (result.queued) orNull { withContext(Dispatchers.IO) { server.acquire().autoScan } } else null
                if (gen != generation) return@launch
                show(null)
                onNotice(favoriteSuccessMessage(desired, result, choice?.name, scan))
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                val msg = e.tvMessage("暂时无法更新收藏")
                if (gen == generation) {
                    if (view != null) error = msg else onNotice(msg)
                } else if (nas === server) onNotice("《${song.title}》${if (desired) "收藏" else "取消收藏"}没成功：$msg")
            } finally {
                if (gen == generation) { busy = false; pending = null }
            }
        }
    }
}

@Composable
internal fun rememberTvFavoriteFlow(
    nas: NasConnection?, key: String?, ref: SongRef?, onChanged: () -> Unit,
    onNotice: (String) -> Unit, onPanel: (Boolean) -> Unit = {}, autoScan: () -> Boolean? = { null },
): TvFavoriteFlow {
    val scope = rememberCoroutineScope()
    val flow = remember(scope) { TvFavoriteFlow(scope) }
    flow.bind(nas, key, onChanged, onNotice, onPanel, autoScan)
    LaunchedEffect(nas, key) { if (nas != null && key != null && ref != null) flow.load(nas, key, ref) }
    return flow
}

@Composable
private fun ChoiceTile(label: String, modifier: Modifier, busy: Boolean, active: Boolean, onClick: () -> Unit) {
    FerryTile(modifier, enabled = !busy, onClick = onClick) {
        Row(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
            FitText(label, Modifier.weight(1f), color = Ink, fontSize = 18.sp)
            if (busy && active) Text("正在移除…", color = Teal, fontSize = 14.sp)
        }
    }
}

/** 复用 FerryTile 与 TvButton，电视遥控焦点和车机触控共用同一份界面。 */
@Composable
internal fun TvFavoritePanel(flow: TvFavoriteFlow, first: FocusRequester, modifier: Modifier = Modifier) {
    val view = flow.view ?: return
    val busy = flow.busy
    val error = flow.error
    var activeChoice by remember(view) { mutableStateOf<String?>(null) }
    LaunchedEffect(busy) { if (!busy) activeChoice = null }
    LaunchedEffect(view) { withFrameNanos {}; first.take() }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        when (view) {
            is TvFavoriteView.Remove -> {
                if (view.locations.isEmpty()) {
                    Text("要在所有位置取消《${view.song.title}》的收藏吗？", color = Ink, fontSize = 24.sp, fontWeight = FontWeight.SemiBold)
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        TvButton("保留", Modifier.focusRequester(first), enabled = !busy, onClick = flow::close)
                        TvButton("全部移除", enabled = !busy, tone = Accent) { flow.remove(null) }
                    }
                } else {
                    Text("从哪里移除收藏", color = Ink, fontSize = 30.sp, fontWeight = FontWeight.SemiBold)
                    FitText("《${view.song.title}》", color = Muted, fontSize = 16.sp)
                    Column(Modifier.weight(1f, fill = false).carScroll().padding(vertical = 2.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        ChoiceTile("从所有收藏位置移除", Modifier.fillMaxWidth().focusRequester(first), busy, activeChoice == "all") {
                            activeChoice = "all"; flow.remove(null)
                        }
                        view.locations.forEach { loc ->
                            ChoiceTile(loc.name, Modifier.fillMaxWidth(), busy, activeChoice == loc.id) {
                                activeChoice = loc.id; flow.remove(loc)
                            }
                        }
                    }
                }
                if (error.isNotBlank()) Text(error, color = Accent, fontSize = 15.sp)
            }
            is TvFavoriteView.Result -> {
                Text(if (view.desired) "收藏结果" else "取消收藏结果", color = Ink, fontSize = 30.sp, fontWeight = FontWeight.SemiBold)
                Column(Modifier.weight(1f, fill = false).carScroll().padding(vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    view.reply.targets.filterNot { it.ok }.forEach { target ->
                        val shape = RoundedCornerShape(14.dp)
                        Column(
                            Modifier.fillMaxWidth().clip(shape)
                                .border(1.dp, if (target.retryable) Accent.copy(alpha = .48f) else Ink.copy(alpha = .10f), shape)
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(3.dp),
                        ) {
                            FitText(target.name, color = Ink, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                            Text(target.failureDetail, color = if (target.retryable) Accent else Muted, fontSize = 14.sp)
                        }
                    }
                }
                if (error.isNotBlank()) Text(error, color = Accent, fontSize = 14.sp)
                val failedIds = view.reply.failedIds
                Row(Modifier.padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (failedIds.isNotEmpty()) TvButton(if (busy) "正在重试…" else "重试失败的位置", Modifier.focusRequester(first), enabled = !busy, tone = Accent, onClick = flow::retry)
                    TvButton("关闭", if (failedIds.isEmpty()) Modifier.focusRequester(first) else Modifier, enabled = !busy, onClick = flow::close)
                }
            }
        }
    }
}
