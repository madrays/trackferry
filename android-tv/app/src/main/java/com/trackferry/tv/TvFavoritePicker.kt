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

/** 取消多处收藏的选择面板，以及部分失败时的逐项结果与定点重试面板。 */
internal sealed interface TvFavoriteView {
    val song: PlaylistSong
    data class Remove(override val song: PlaylistSong, val locations: List<FavoriteLocation>) : TvFavoriteView
    data class Result(override val song: PlaylistSong, val desired: Boolean, val targets: List<WriteTarget>) : TvFavoriteView {
        val failedIds get() = targets.filter { it.retryable }.map { it.id }
    }
}

internal fun favoriteSuccessMessage(
    desired: Boolean,
    reply: FavoriteWrite,
    legacyAll: Boolean,
    pickedName: String?,
    autoScan: Boolean?,
): String = when {
    desired && reply.queued -> queuedFavoriteMessage(autoScan)
    desired -> "已收藏"
    legacyAll || !reply.hasTargets -> "服务端未提供收藏位置，已撤掉全部收藏"
    pickedName != null && reply.favorite -> "已从「$pickedName」移除收藏，其余位置仍保留"
    pickedName != null -> "已从「$pickedName」移除收藏"
    else -> "已从所有收藏位置移除"
}

/** 复用 FerryTile 与 TvButton，电视遥控焦点和车机触控共用同一份界面。 */
@Composable
internal fun TvFavoritePanel(
    view: TvFavoriteView,
    busy: Boolean,
    error: String,
    first: FocusRequester,
    modifier: Modifier = Modifier,
    onRemove: (targets: List<String>, pickedName: String?) -> Unit,
    onRetry: (failedIds: List<String>) -> Unit,
    onClose: () -> Unit,
) {
    var activeChoice by remember(view) { mutableStateOf<String?>(null) }
    LaunchedEffect(busy) { if (!busy) activeChoice = null }
    LaunchedEffect(view) {
        withFrameNanos {}
        first.take()
    }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        when (view) {
            is TvFavoriteView.Remove -> {
                Text("从哪里移除收藏", color = Ink, fontSize = 30.sp, fontWeight = FontWeight.SemiBold)
                FitText("《${view.song.title}》", color = Muted, fontSize = 16.sp)
                if (error.isNotBlank()) Text(error, color = Accent, fontSize = 15.sp)
                Column(
                    Modifier.weight(1f, fill = false).carScroll().padding(vertical = 2.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    FerryTile(
                        Modifier.fillMaxWidth().focusRequester(first),
                        enabled = !busy,
                        onClick = {
                            activeChoice = "all"
                            onRemove(emptyList(), null)
                        },
                    ) {
                        Row(
                            Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                            horizontalArrangement = Arrangement.spacedBy(14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            FitText("从所有收藏位置移除", Modifier.weight(1f), color = Ink, fontSize = 18.sp)
                            if (busy && activeChoice == "all") Text("正在移除…", color = Teal, fontSize = 14.sp)
                        }
                    }
                    view.locations.forEach { location ->
                        FerryTile(
                            Modifier.fillMaxWidth(),
                            enabled = !busy,
                            onClick = {
                                activeChoice = location.id
                                onRemove(listOf(location.id), location.name)
                            },
                        ) {
                            Row(
                                Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                                horizontalArrangement = Arrangement.spacedBy(14.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                FitText(location.name, Modifier.weight(1f), color = Ink, fontSize = 18.sp)
                                if (busy && activeChoice == location.id) Text("正在移除…", color = Teal, fontSize = 14.sp)
                            }
                        }
                    }
                }
            }
            is TvFavoriteView.Result -> {
                Text(if (view.desired) "收藏结果" else "取消收藏结果", color = Ink, fontSize = 30.sp, fontWeight = FontWeight.SemiBold)
                Column(
                    Modifier.weight(1f, fill = false).carScroll().padding(vertical = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    view.targets.forEach { target ->
                        val shape = RoundedCornerShape(14.dp)
                        Column(
                            Modifier.fillMaxWidth().clip(shape)
                                .border(1.dp, if (target.retryable) Accent.copy(alpha = .48f) else Ink.copy(alpha = .10f), shape)
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(3.dp),
                        ) {
                            FitText(target.name, color = Ink, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                            Text(target.favoriteDetail, color = if (target.retryable) Accent else Muted, fontSize = 14.sp)
                        }
                    }
                }
                if (error.isNotBlank()) Text(error, color = Accent, fontSize = 14.sp)
                val failedIds = view.failedIds
                Row(Modifier.padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (failedIds.isNotEmpty()) {
                        TvButton(
                            if (busy) "正在重试…" else "重试失败的位置",
                            Modifier.focusRequester(first),
                            enabled = !busy,
                            tone = Accent,
                        ) { onRetry(failedIds) }
                    }
                    TvButton(
                        "关闭",
                        if (failedIds.isEmpty()) Modifier.focusRequester(first) else Modifier,
                        enabled = !busy,
                        onClick = onClose,
                    )
                }
            }
        }
    }
}
