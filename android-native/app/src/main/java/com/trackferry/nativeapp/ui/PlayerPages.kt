package com.trackferry.nativeapp.ui

import android.view.View
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.viewinterop.AndroidView
import com.trackferry.nativeapp.TrackFerryApp
import com.trackferry.nativeapp.design.DesignTokens
import com.trackferry.nativeapp.design.LocalPalette
import com.trackferry.nativeapp.design.spec
import com.trackferry.nativeapp.model.TalkLoadStatus
import com.trackferry.nativeapp.model.TalkUiState
import com.trackferry.nativeapp.model.Track
import com.trackferry.nativeapp.network.SongTech

internal enum class PlayerPage(val label: String) { Cover("封面"), Lyrics("歌词"), Details("歌曲详情") }

/** 只在舞台内抢横向手势。竖向滚动、点歌词、拖进度和弹窗沿用各自的处理。 */
internal fun Modifier.playerSwipe(page: PlayerPage, enabled: Boolean, change: (PlayerPage) -> Unit): Modifier {
    if (!enabled) return this
    return semantics {
        customActions = PlayerPage.entries.filterNot { it == page }.map { target ->
            CustomAccessibilityAction("显示" + target.label) { change(target); true }
        }
    }.pointerInput(page) {
        var distance = 0f
        detectHorizontalDragGestures(
            onDragStart = { distance = 0f },
            onDragCancel = { distance = 0f },
            onHorizontalDrag = { _, delta -> distance += delta },
            onDragEnd = {
                if (kotlin.math.abs(distance) >= size.width * 0.14f) {
                    val index = page.ordinal + if (distance < 0f) 1 else -1
                    PlayerPage.entries.getOrNull(index)?.let(change)
                }
            },
        )
    }
}

@Composable
internal fun PlayerLightSetting(app: TrackFerryApp) {
    val enabled by app.preferences.keepPlayerAwake.collectAsState()
    ListenOption("播放页常亮", "仅在前台播放时保持亮屏", chosen = enabled, tag = "player.awake") {
        app.preferences.saveKeepPlayerAwake(!enabled)
    }
}

/** 用独立的子视图持有常亮请求，退出舞台时不覆盖 MV 或别的视图的请求。 */
@Composable
internal fun PlayerLight(app: TrackFerryApp?, active: Boolean) {
    if (!active || app == null) return
    val enabled by app.preferences.keepPlayerAwake.collectAsState()
    if (enabled) PlayerLightView()
}

@Composable
internal fun PlayerLightView() {
    AndroidView(
        factory = { context -> View(context).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            keepScreenOn = true
        } },
        modifier = Modifier.size(DesignTokens.Layout.hairlineDp).spec("player.awake.attached"),
        onReset = null,
        onRelease = { it.keepScreenOn = false },
        update = {},
    )
}

@Composable
internal fun PlayerDetails(
    app: TrackFerryApp?, track: Track, tech: SongTech?, output: String, talk: TalkUiState,
    bubbles: Boolean, immersive: Boolean, toggleImmersive: () -> Unit,
    showLyrics: () -> Unit, showCover: () -> Unit, quality: () -> Unit, search: (String) -> Unit,
    openComments: (String?) -> Unit, retry: () -> Unit, toggleBubbles: () -> Unit,
) {
    val palette = LocalPalette.current
    val actions = LocalTrackFerryActions.current
    androidx.compose.runtime.key(track.id) {
        Column(
            Modifier.fillMaxSize().spec("home.songDetails").verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(DesignTokens.Layout.spaceSmDp),
        ) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(DesignTokens.Layout.spaceSmDp),
                verticalArrangement = Arrangement.spacedBy(DesignTokens.Layout.spaceSmDp)) {
                QueueTool("歌词", onClick = showLyrics)
                QueueTool("封面", onClick = showCover)
                QueueTool(if (immersive) "退出沉浸" else "沉浸播放", immersive, toggleImmersive)
                if (actions != null) QueueTool("睡眠定时") { actions.openPlayerPanel(SheetRoute.Sleep) }
            }
            Text(track.title, color = palette.inkBright, fontSize = DesignTokens.TypeSize.titleHero)
            val source = tech?.originName?.takeIf { it.isNotBlank() } ?: track.sourcePlatform
            QueueNote(listOf(output, source, formatTrackDurationText(track.durationMs)).filter { it.isNotBlank() }.joinToString(" · "))
            if (track.artist.isNotBlank()) ListenOption("歌手", track.artist) { search(track.artist) }
            if (track.album.isNotBlank()) ListenOption("专辑", track.album) { search(track.album) }
            ListenOption("音质与版本", tech?.label?.takeIf { it.isNotBlank() } ?: track.qualityLabel, action = quality)
            if (app != null) PlayerLightSetting(app)
            when (talk.status) {
                TalkLoadStatus.Loading -> QueueNote("热评加载中")
                TalkLoadStatus.Failed -> ListenOption("热评没取到，点一下再试", action = retry)
                TalkLoadStatus.Empty -> QueueNote(if (talk.off) "热评已在设置中关闭" else "这首歌暂无热评")
                TalkLoadStatus.Ready -> {
                    ListenOption("查看全部热评", tag = "player.comments") { openComments(null) }
                    ListenOption("热评气泡", chosen = bubbles, action = toggleBubbles)
                    talk.items.take(3).forEach { item ->
                        ListenOption(item.author, item.content) { openComments(item.id) }
                    }
                }
            }
        }
    }
}
