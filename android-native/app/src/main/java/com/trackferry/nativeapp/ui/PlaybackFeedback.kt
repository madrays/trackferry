package com.trackferry.nativeapp.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.graphics.graphicsLayer
import com.trackferry.nativeapp.design.TfIcon
import com.trackferry.nativeapp.design.TfVectorIcon
import com.trackferry.nativeapp.design.spec
import com.trackferry.nativeapp.model.PlaybackNotice.PlaylistAction
import com.trackferry.nativeapp.stage.CoverArtwork
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import com.trackferry.nativeapp.design.GlassLayer
import com.trackferry.nativeapp.design.actionInk
import com.trackferry.nativeapp.design.errorInk
import com.trackferry.nativeapp.design.DesignTokens
import com.trackferry.nativeapp.design.LiquidGlassSurface
import com.trackferry.nativeapp.design.LocalPalette
import com.trackferry.nativeapp.model.OutputKind
import com.trackferry.nativeapp.model.OutputTarget
import com.trackferry.nativeapp.model.PlaybackNotice
import com.trackferry.nativeapp.model.PlaybackSnapshot
import com.trackferry.nativeapp.network.LiveSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/** 纯图标按钮没有可供读屏的文字。保留原按钮的尺寸、裁切和按压反馈。 */
internal fun Modifier.iconButton(label: String, enabled: Boolean = true, onClick: () -> Unit) =
    semantics { contentDescription = label }.clickable(enabled = enabled, role = Role.Button, onClick = onClick)

internal fun PlaybackSnapshot.canSkipFromBar() = outputTargetId != "local" || queue.size >= 2

/** 正在放的能不能搬去别的设备，同网页 `SwitchOutput.tsx` 的 useMovable：暂停也能搬，缓冲和没有歌时不能。 */
internal fun PlaybackSnapshot.canMoveFrom(output: OutputTarget, live: LiveSnapshot, sandbox: Boolean): Boolean {
    if (currentTrack == null || isBuffering) return false
    if (sandbox) return true
    return when (output.kind) {
        OutputKind.Local -> true
        OutputKind.Tv, OutputKind.Cast -> output.isOnline && remotePhase != "buffering" && remotePhase != "idle"
        OutputKind.XiaoAi -> live.onSpeaker(output.id)?.let {
            (it.trackId > 0L || it.onlineKey.isNotBlank()) && (it.phase == "paused" || it.phase == "playing" && it.ours)
        } == true
    }
}

/** 不能拖的原因，同网页 `Home.tsx` 传给 Progress 的：能拖时缓冲中也能拖。本机没就绪前先当能拖，电视没报就当不能。 */
internal fun seekBlockReason(kind: OutputKind, waiting: Boolean, duration: Long, seekable: Boolean?): String? {
    val tv = kind == OutputKind.Tv || kind == OutputKind.Cast
    return when {
        duration > 0L && (seekable ?: (kind == OutputKind.Local)) -> null
        tv -> if (waiting) "电视正在缓冲，稍候即可拖动" else "电视当前暂不支持拖动进度"
        kind == OutputKind.XiaoAi -> "这首歌在音箱上暂不支持拖动进度"
        waiting && seekable != false -> "正在缓冲，稍候即可拖动"
        else -> "当前音频流不支持拖动进度"
    }
}

internal inline fun <T> playbackResult(block: () -> T): Result<T> = try {
    Result.success(block())
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: Exception) {
    Result.failure(failure)
}

/** 播放入口同步提交，之后通过已有播放状态等本机缓冲或远端交接结束。 */
internal class EntryPlayback(
    private val scope: CoroutineScope,
    private val playback: StateFlow<PlaybackSnapshot>?,
) {
    var waiting by mutableStateOf<String?>(null)
        private set
    private var failed by mutableStateOf(emptySet<String>())
    fun failed(key: String) = key in failed

    fun play(key: String, id: String, start: () -> Unit) {
        if (waiting != null) return
        waiting = key
        scope.launch {
            try {
                val output = playback?.value?.outputTargetId
                val error = playbackResult {
                    start()
                    if (playback == null) return@launch
                    val result = withTimeoutOrNull(30_000) {
                        playback.first { it.currentTrack?.id != id || it.outputTargetId != output || !it.isBuffering }
                    } ?: return@launch
                    if (result.currentTrack?.id != id || result.outputTargetId != output) return@launch
                    result.notice?.failed == true
                }.getOrDefault(true)
                failed = if (error) failed + key else failed - key
            } finally { waiting = null }
        }
    }
}

@Composable
internal fun rememberEntryPlayback(page: String, playback: StateFlow<PlaybackSnapshot>?): EntryPlayback =
    androidx.compose.runtime.key(page, LocalTabActive.current, LocalListSession.current) {
        val scope = rememberCoroutineScope()
        remember(scope, playback) { EntryPlayback(scope, playback) }
    }

@Composable
internal fun PlaybackSpinner(color: Color = LocalPalette.current.stone) {
    CircularProgressIndicator(
        modifier = Modifier.size(DesignTokens.Layout.controlSecondaryIconDp),
        strokeWidth = DesignTokens.Layout.space2xsDp,
        color = color,
    )
}

@Composable
internal fun BottomNotice(
    notice: PlaybackNotice, onDismiss: () -> Unit, modifier: Modifier = Modifier, pending: Boolean = false,
    onOpenPlaylist: (String) -> Unit = {}, onProgress: (() -> Unit)? = null,
) {
    val palette = LocalPalette.current
    LaunchedEffect(notice, pending) {
        if (pending) return@LaunchedEffect
        delay(notice.durationMs)
        onDismiss()
    }
    notice.playlist?.let { result ->
        PlaylistNotice(result, modifier, onDismiss, onOpenPlaylist, onProgress)
        return
    }
    // 警示色融进同一层，保留当前主题的冷暖和可读的正文。
    val ink = if (notice.failed) palette.errorInk() else palette.ink
    LiquidGlassSurface(
        shape = RoundedCornerShape(DesignTokens.Layout.chipRadiusDp),
        layer = if (notice.failed) GlassLayer.Error else GlassLayer.Notice,
        modifier = modifier.padding(DesignTokens.Layout.dockBottomMarginDp)
            .widthIn(max = DesignTokens.Layout.updateGateMaxWidthDp)
            .clickable(onClick = onDismiss),
    ) {
        Row(
            Modifier.padding(horizontal = DesignTokens.Layout.gutterDp, vertical = DesignTokens.Layout.dockBottomMarginDp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(DesignTokens.Layout.spaceLgDp),
        ) {
            val dot = if (notice.failed) palette.bad else palette.ok
            if (pending) PlaybackSpinner() else Box(Modifier.size(DesignTokens.Layout.spaceMdDp).drawBehind {
                drawCircle(dot.copy(alpha = if (notice.failed) 0.18f else 0.16f), radius = size.minDimension)
                drawCircle(dot)
            })
            Text(
                text = notice.text,
                color = ink,
                fontSize = DesignTokens.TypeSize.caption,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())
                    .semantics { liveRegion = if (notice.failed) LiveRegionMode.Assertive else LiveRegionMode.Polite },
            )
            notice.action?.let { action ->
                Text(
                    text = action.label, color = palette.actionInk(), fontSize = DesignTokens.TypeSize.body,
                    modifier = Modifier.clickable { onDismiss(); action.run() }.padding(DesignTokens.Layout.spaceMdDp),
                )
            }
        }
    }
}

@Composable
private fun PlaylistNotice(
    result: PlaybackNotice.PlaylistResult, modifier: Modifier, onDismiss: () -> Unit,
    onOpenPlaylist: (String) -> Unit, onProgress: (() -> Unit)?,
) {
    val p = LocalPalette.current
    val layout = DesignTokens.Layout
    val enter = remember(result) { Animatable(0f) }
    LaunchedEffect(result) { enter.animateTo(1f, tween(DesignTokens.Motion.easeOutMs)) }
    LiquidGlassSurface(
        shape = RoundedCornerShape(layout.chipRadiusDp),
        layer = GlassLayer.Notice,
        modifier = modifier.padding(layout.dockBottomMarginDp)
            .widthIn(max = layout.updateGateMaxWidthDp).heightIn(max = layout.controlPlayMaxWidthDp)
            .graphicsLayer {
                alpha = enter.value
                translationY = layout.gutterDp.toPx() * (1 - enter.value)
            }
            .spec("lists.notice", radius = layout.chipRadiusDp)
            .semantics { liveRegion = LiveRegionMode.Polite },
    ) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(vertical = layout.spaceXsDp)) {
            result.rows.forEach { row ->
                val retry = row.action == PlaylistAction.Retry
                val progress = row.action == PlaylistAction.Progress && onProgress != null
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = layout.space2xlDp, vertical = layout.spaceMdDp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(layout.spaceLgDp),
                ) {
                    Box {
                        CoverArtwork(result.track.artwork, layout.nowBarCoverSizeDp, layout.nowBarCoverRadiusDp,
                            coverUrl = result.track.coverUrl)
                        val color = when (row.action) {
                            PlaylistAction.Retry -> p.errorInk()
                            PlaylistAction.Progress -> p.actionInk()
                            PlaylistAction.List -> p.ok
                        }
                        Box(Modifier.align(Alignment.BottomEnd).background(p.elevated2, CircleShape).padding(layout.space2xsDp)) {
                            TfVectorIcon(when (row.action) {
                                PlaylistAction.Retry -> TfIcon.Refresh
                                PlaylistAction.Progress -> TfIcon.Download
                                PlaylistAction.List -> TfIcon.Check
                            }, tint = color, size = layout.space2xlDp)
                        }
                    }
                    Column(Modifier.weight(1f).clickable(onClick = onDismiss)) {
                        Text(row.title, color = p.ink, fontSize = DesignTokens.TypeSize.body, fontWeight = FontWeight.SemiBold)
                        Text(row.detail, color = p.ink2, fontSize = DesignTokens.TypeSize.caption)
                    }
                    PwaButton(when { retry -> "重试"; progress -> "看进度"; else -> "看歌单" },
                        small = true, kind = if (retry) PwaBtnKind.Danger else PwaBtnKind.Default, onClick = {
                            onDismiss()
                            if (result.current()) when {
                                retry -> result.retry(row.id)
                                progress -> onProgress?.invoke()
                                else -> onOpenPlaylist(row.id)
                            }
                        })
                }
            }
        }
    }
}
