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
    data class Remove(override val song: PlaylistSong, val locations: List<FavoriteLocation>, val legacyAll: Boolean = false) : TvFavoriteView
    data class Result(
        override val song: PlaylistSong, val desired: Boolean, val targets: List<WriteTarget>,
        val pickedName: String? = null, val legacyAll: Boolean = false,
    ) : TvFavoriteView {
        val failedIds get() = targets.filter { it.retryable }.map { it.id }
    }
}

internal fun favoriteSuccessMessage(desired: Boolean, reply: FavoriteWrite, pickedName: String?, autoScan: Boolean?): String = when {
    desired && reply.queued -> queuedFavoriteMessage(autoScan)
    desired -> "已收藏"
    pickedName != null -> "已从「$pickedName」移除收藏"
    else -> "已从所有收藏位置移除"
}

/** 播放页和歌曲菜单共用的收藏状态机：即时翻心、失败回滚、多处选位置、旧服取消前确认与失败项重试。 */
internal class TvFavoriteFlow(private val scope: CoroutineScope) {
    var favorite by mutableStateOf<Boolean?>(null); private set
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
        favorite = null; view = null; error = ""; busy = false
    }

    private fun isCurrent(sentNas: NasConnection, sentKey: String) = nas === sentNas && key == sentKey

    suspend fun load(sentNas: NasConnection, sentKey: String, ref: SongRef) {
        val gen = generation
        val loaded = orNull { withContext(Dispatchers.IO) { sentNas.favoriteState(ref) } } ?: return
        if (isCurrent(sentNas, sentKey) && generation == gen) favorite = loaded.favorite
    }

    fun close() { if (!busy) { view = null; error = ""; onPanel(false) } }

    fun toggle(song: PlaylistSong) {
        val sentNas = nas ?: return; val sentKey = key ?: return
        if (busy) return
        generation++
        val known = favorite
        if (known == false) {
            favorite = true
            commit(sentNas, sentKey, song, true, emptyList(), rollbackTo = false)
            return
        }
        if (known == true) favorite = false
        busy = true; error = ""
        scope.launch {
            var handoff = false
            try {
                val state = withContext(Dispatchers.IO) { sentNas.favoriteState(song.ref) }
                if (!isCurrent(sentNas, sentKey)) return@launch
                when {
                    state.needsConfirm -> { favorite = true; view = TvFavoriteView.Remove(song, state.locations, !state.hasLocations); onPanel(true) }
                    !state.favorite && state.locations.isEmpty() -> if (known == true) {
                        favorite = false; onChanged(); onNotice("已取消收藏")
                    } else {
                        favorite = true; busy = false; handoff = true
                        commit(sentNas, sentKey, song, true, emptyList(), rollbackTo = false)
                    }
                    else -> {
                        val single = state.locations.single()
                        favorite = false; busy = false; handoff = true
                        commit(sentNas, sentKey, song, false, listOf(single.id), pickedName = single.name, rollbackTo = true)
                    }
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (isCurrent(sentNas, sentKey)) { favorite = known; onNotice(e.tvMessage("暂时无法更新收藏")) } }
            finally { if (!handoff && isCurrent(sentNas, sentKey)) busy = false }
        }
    }

    fun remove(targets: List<String>, pickedName: String?, legacyAll: Boolean) {
        val active = view as? TvFavoriteView.Remove ?: return
        commit(nas ?: return, key ?: return, active.song, false, targets, legacyAll, pickedName)
    }

    fun retry(failedIds: List<String>) {
        val report = view as? TvFavoriteView.Result ?: return
        commit(nas ?: return, key ?: return, report.song, report.desired, failedIds, report.legacyAll, report.pickedName, report.targets)
    }

    private fun commit(
        sentNas: NasConnection, sentKey: String, song: PlaylistSong, desired: Boolean, targets: List<String>,
        legacyAll: Boolean = false, pickedName: String? = null, previous: List<WriteTarget>? = null, rollbackTo: Boolean? = null,
    ) {
        if (busy) return
        generation++; busy = true; error = ""
        scope.launch {
            try {
                val reply = withContext(Dispatchers.IO) { sentNas.writeFavorite(song.ref, desired, targets) }
                val merged = mergeFavoriteTargets(previous, reply.targets, targets)
                if (reply.changed) onChanged()
                if (!isCurrent(sentNas, sentKey)) {
                    if (merged.any { !it.ok }) onNotice("《${song.title}》的收藏没有全部完成")
                    return@launch
                }
                favorite = reply.favorite
                if (merged.any { !it.ok }) { view = TvFavoriteView.Result(song, desired, merged, pickedName, legacyAll); onPanel(true); return@launch }
                val scan = autoScan() ?: if (reply.queued) orNull { withContext(Dispatchers.IO) { sentNas.acquire().autoScan } } else null
                view = null; onPanel(false)
                onNotice(favoriteSuccessMessage(desired, reply, pickedName, scan))
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                val msg = e.tvMessage("暂时无法更新收藏")
                if (isCurrent(sentNas, sentKey)) {
                    if (rollbackTo != null) favorite = rollbackTo
                    if (view != null) error = msg else onNotice(msg)
                } else onNotice("《${song.title}》${if (desired) "收藏" else "取消收藏"}没成功：$msg")
            } finally { if (isCurrent(sentNas, sentKey)) busy = false }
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
internal fun TvFavoritePanel(
    view: TvFavoriteView, busy: Boolean, error: String, first: FocusRequester, modifier: Modifier = Modifier,
    onRemove: (targets: List<String>, pickedName: String?, legacyAll: Boolean) -> Unit,
    onRetry: (failedIds: List<String>) -> Unit, onClose: () -> Unit,
) {
    var activeChoice by remember(view) { mutableStateOf<String?>(null) }
    LaunchedEffect(busy) { if (!busy) activeChoice = null }
    LaunchedEffect(view) { withFrameNanos {}; first.take() }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        when (view) {
            is TvFavoriteView.Remove -> {
                Text("从哪里移除收藏", color = Ink, fontSize = 30.sp, fontWeight = FontWeight.SemiBold)
                FitText("《${view.song.title}》", color = Muted, fontSize = 16.sp)
                if (view.legacyAll) Text("服务端未提供收藏位置，继续将移除全部收藏", color = Accent, fontSize = 15.sp)
                if (error.isNotBlank()) Text(error, color = Accent, fontSize = 15.sp)
                Column(Modifier.weight(1f, fill = false).carScroll().padding(vertical = 2.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    ChoiceTile("从所有收藏位置移除", Modifier.fillMaxWidth().focusRequester(first), busy, activeChoice == "all") {
                        activeChoice = "all"; onRemove(emptyList(), null, view.legacyAll)
                    }
                    view.locations.forEach { loc ->
                        ChoiceTile(loc.name, Modifier.fillMaxWidth(), busy, activeChoice == loc.id) {
                            activeChoice = loc.id; onRemove(listOf(loc.id), loc.name, false)
                        }
                    }
                    if (view.legacyAll) ChoiceTile("取消", Modifier.fillMaxWidth(), busy, false, onClick = onClose)
                }
            }
            is TvFavoriteView.Result -> {
                Text(if (view.desired) "收藏结果" else "取消收藏结果", color = Ink, fontSize = 30.sp, fontWeight = FontWeight.SemiBold)
                Column(Modifier.weight(1f, fill = false).carScroll().padding(vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    view.targets.filterNot { it.ok }.forEach { target ->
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
                val failedIds = view.failedIds
                Row(Modifier.padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (failedIds.isNotEmpty()) TvButton(if (busy) "正在重试…" else "重试失败的位置", Modifier.focusRequester(first), enabled = !busy, tone = Accent) { onRetry(failedIds) }
                    TvButton("关闭", if (failedIds.isEmpty()) Modifier.focusRequester(first) else Modifier, enabled = !busy, onClick = onClose)
                }
            }
        }
    }
}
