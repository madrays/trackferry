package com.trackferry.tv

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

/** 一次只点一张歌单。回包的 name 是曲库位置，歌单名和封面来自 id 对应的那张卡片。 */
internal data class PlaylistResult(
    val item: Collection,
    val target: WriteTarget?,
    val autoScan: Boolean? = null,
    val error: String = "",
) {
    val added get() = target?.added ?: 0
    val unchanged get() = target?.unchanged ?: 0
    val queued get() = target?.queued ?: 0
    val pending get() = queued > 0 || target?.status == "queued"
    val canView get() = added > 0 || unchanged > 0 || target?.status == "changed" || target?.status == "unchanged"
    val retry get() = target?.ok != true
    val changed get() = added > 0 || target?.status == "changed" || pending

    val summary: String get() = buildList {
        if (added > 0) add("已加入 $added 首")
        if (unchanged > 0) add("$unchanged 首已在歌单中")
        if (pending) add(if (queued > 0) "$queued 首正在转存" else "正在转存")
        if (retry && isNotEmpty()) add("部分没加上")
        if (isEmpty()) add(when (target?.status) {
            "changed" -> "已加入歌单"
            "unchanged" -> "已在歌单中"
            "failed", "skipped" -> "没能加入"
            else -> "未确认写入"
        })
    }.joinToString(" · ")

    val detail: String get() = buildList {
        add(item.title)
        if (retry) {
            // 批量失败的 message 前面是同一组计数，给末尾的实际原因留位置。
            val reason = target?.message.orEmpty().ifBlank { error }.ifBlank { "歌单没有确认写入" }
            add(if (canView || pending) reason.substringAfterLast("首未加入：").ifBlank { reason } else reason)
        }
        if (pending) add(when (autoScan) {
            true -> "入库后自动加入歌单"
            false -> "自动扫描已关，请手动扫描曲库后再加入歌单"
            null -> "入库后请查看歌单"
        })
    }.joinToString(" · ")
}

internal fun playlistResult(
    item: Collection, targets: List<WriteTarget>, single: Boolean, autoScan: Boolean?,
): PlaylistResult {
    val target = targets.singleOrNull { it.id == item.id }
        ?: return PlaylistResult(item, null, error = "没有收到这张歌单的结果")
    // 单曲接口只给状态。批量结果各项并存，绝不拿勾选数充当新增数。
    val counted = if (single && target.added == 0 && target.unchanged == 0 && target.queued == 0)
        target.copy(added = if (target.status == "changed") 1 else 0,
            unchanged = if (target.status == "unchanged") 1 else 0,
            queued = if (target.status == "queued") 1 else 0)
    else target
    return PlaylistResult(item, counted, autoScan)
}

/** 列表、搜索、榜单的菜单收起后由原页面显示结果，不另开窗口。 */
internal val LocalPlaylistResult = compositionLocalOf<(PlaylistResult) -> Unit> { {} }

@Composable
internal fun PlaylistTip(
    nas: NasConnection, result: PlaylistResult?, modifier: Modifier = Modifier,
    dismiss: (() -> Unit)? = null, action: FocusRequester? = null, open: ((Collection) -> Unit)? = null,
) {
    var reading by remember(result) { mutableStateOf(false) }
    LaunchedEffect(result, reading) {
        if (result != null && !reading && dismiss != null) {
            delay(if (result.pending) 6500 else 4800)
            dismiss()
        }
    }
    GlassTip(result, modifier.widthIn(max = if (dismiss == null) 600.dp else 466.dp)) { receipt ->
        val item = receipt.item
        val color = when {
            receipt.retry -> Accent
            receipt.pending -> Gold
            else -> Teal
        }
        val icon = when {
            receipt.retry -> TvGlyph.About
            receipt.pending -> TvGlyph.Download
            else -> TvGlyph.SaveList
        }
        val compact = LocalCarFrame.current?.narrow == true
        val size = if (compact) 36.dp else 42.dp
        Row(Modifier.semantics { liveRegion = LiveRegionMode.Polite }
            .padding(horizontal = 14.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            FerryCover(item.title, rememberArtwork(nas, item.cover), Modifier.size(size), radius = 8)
            Column(Modifier.weight(1f, fill = false), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    StageIcon(icon, Modifier.size(16.dp), color)
                    FitText(receipt.summary, color = color, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                }
                FitText(receipt.detail, color = if (receipt.retry) Ink else Muted, fontSize = 13.5.sp)
            }
            if (receipt.canView && open != null && action != null) {
                TvButton("看这张歌单", Modifier.focusRequester(action), glyph = TvGlyph.Queue, tone = Ink, enabled = result != null,
                    look = ButtonLook.Quiet, onFocus = { reading = it }) {
                    if (result != null) open(item)
                }
            }
        }
    }
}
