package com.trackferry.nativeapp.ui

import com.trackferry.audio.LocalFormats
import android.view.View
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToUp
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.viewinterop.AndroidView
import com.trackferry.nativeapp.TrackFerryApp
import com.trackferry.nativeapp.data.isLibraryWma
import com.trackferry.nativeapp.design.DesignTokens
import com.trackferry.nativeapp.design.GlassLayer
import com.trackferry.nativeapp.design.LocalPalette
import com.trackferry.nativeapp.design.glass
import com.trackferry.nativeapp.design.spec
import com.trackferry.nativeapp.model.OutputKind
import com.trackferry.nativeapp.model.SandboxSimulationState
import com.trackferry.nativeapp.model.TalkLoadStatus
import com.trackferry.nativeapp.model.TalkUiState
import com.trackferry.nativeapp.model.Track
import com.trackferry.nativeapp.network.LiveFlow
import com.trackferry.nativeapp.network.SongTech
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.sign

internal enum class PlayerPage(val label: String) { Cover("封面"), Lyrics("歌词"), Details("歌曲详情") }

internal fun Track.isWmaSource(tech: SongTech?) =
    isLibraryWma || id.toLongOrNull() != null && tech?.format.equals("wma", ignoreCase = true)

/** 播放页和详情共用当前出声版本。切歌后不能把上一首的音箱转码标记带过来。 */
internal fun Track.playbackQuality(
    tech: SongTech?, output: OutputKind, remote: LiveFlow?, simulation: SandboxSimulationState, compact: Boolean,
    localCopy: Boolean = false,
): String {
    if (simulation.weakNetworkDowngrade) return "AAC 192k"
    val mp3 = output == OutputKind.XiaoAi && remote?.convertedMp3 == true &&
        (remote.trackId > 0 && remote.trackId.toString() == id ||
            remote.onlineKey.isNotBlank() && remote.onlineKey.removePrefix("online:") == id.removePrefix("online:"))
    val text = when {
        localCopy && output == OutputKind.Local -> "转码 MP3 320k · 原 ${tech?.format?.uppercase()?.ifBlank { null } ?: qualityLabel}"
        isWmaSource(tech) && (output == OutputKind.Local && !LocalFormats.available || mp3) -> "转码 MP3 320k · 原 WMA"
        tech != null && tech.label.isNotBlank() -> {
            val label = if (compact) tech.shortLabel() else tech.label
            when {
                tech.from.isNotBlank() -> "转码 $label · 原 ${tech.from}"
                mp3 && tech.tier in listOf("hires", "lossless") -> "转码 MP3 320k · 原 ${tech.label}"
                else -> label
            }
        }
        qualityLabel.isNotBlank() -> qualityLabel
        else -> return note
    }
    return if (simulation.offlineCacheHit || isOfflineCached) "$text · 离线" else text
}

/** 以页宽为单位，拖动和吸附共用一个位置。切换方向时直接接住当前画面。 */
internal class PlayerPagerState(private val scope: CoroutineScope) {
    var page by mutableStateOf(PlayerPage.Lyrics)
        private set
    var position by mutableFloatStateOf(page.ordinal.toFloat())
        private set
    private var settling: Job? = null
    private var dragging by mutableStateOf(false)
    val moving by derivedStateOf { dragging || position != page.ordinal.toFloat() }

    fun drag(delta: Float) {
        settling?.cancel()
        dragging = true
        position = (position + delta).coerceIn(0f, PlayerPage.entries.lastIndex.toFloat())
    }

    fun release(commit: Boolean) {
        val delta = position - page.ordinal
        val next = if (commit && abs(delta) >= 0.14f) page.ordinal + delta.sign.toInt() else page.ordinal
        select(PlayerPage.entries[next])
    }

    fun select(next: PlayerPage) {
        settling?.cancel()
        page = next
        dragging = false
        val end = next.ordinal.toFloat()
        if (position == end) return
        settling = scope.launch {
            animate(position, end, animationSpec = spring(
                dampingRatio = 1f, stiffness = DesignTokens.Motion.springSnapStiffness, visibilityThreshold = 0.0005f,
            )) { value, _ -> position = value }
            position = end
        }
    }
}

@Composable
internal fun rememberPlayerPager(): PlayerPagerState {
    val scope = rememberCoroutineScope()
    return remember(scope) { PlayerPagerState(scope) }
}

/** 平板的气泡在独立封面栏，只让那一栏和歌词视口共用横滑，不覆盖播控。 */
internal fun Modifier.playerPageDrag(state: PlayerPagerState, enabled: Boolean): Modifier {
    if (!enabled) return this
    return pointerInput(state) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            var horizontal = false
            var commit = false
            try {
                while (true) {
                    val change = awaitPointerEvent(PointerEventPass.Initial).changes.singleOrNull() ?: break
                    if (change.id != down.id || change.isConsumed) break
                    if (change.changedToUp()) {
                        if (horizontal) {
                            commit = true
                            change.consume()
                        }
                        break
                    }
                    if (!change.pressed) break
                    val dx = if (horizontal) change.position.x - change.previousPosition.x else {
                        val delta = change.position - down.position
                        val slop = viewConfiguration.touchSlop
                        if (maxOf(abs(delta.x), abs(delta.y)) <= slop) continue
                        // 先判方向再消费。竖滑交给歌词或详情，轻点交给行内操作。
                        if (abs(delta.y) >= abs(delta.x)) break
                        horizontal = true
                        delta.x - delta.x.sign * slop
                    }
                    change.consume()
                    state.drag(-dx / size.width.coerceAtLeast(1))
                }
            } finally {
                if (horizontal) state.release(commit)
            }
        }
    }
}

@Composable
internal fun PlayerPager(
    state: PlayerPagerState, enabled: Boolean, modifier: Modifier = Modifier, content: @Composable (PlayerPage) -> Unit,
) {
    val active = LocalTabActive.current
    val gestures = if (!enabled) Modifier else Modifier.semantics {
        customActions = PlayerPage.entries.filterNot { it == state.page }.map { target ->
            CustomAccessibilityAction("显示" + target.label) { state.select(target); true }
        }
    }
    Box(modifier.clipToBounds().then(gestures).playerPageDrag(state, enabled)) {
        for (stage in PlayerPage.entries) {
            val visible by remember(state, stage) {
                derivedStateOf { state.page == stage || abs(state.position - stage.ordinal) < 1f }
            }
            if (!visible) continue
            val current = state.page == stage
            androidx.compose.runtime.key(stage) {
                Box(Modifier.matchParentSize().graphicsLayer {
                    translationX = (stage.ordinal - state.position) * size.width
                }.then(if (current) Modifier else Modifier.clearAndSetSemantics { })) {
                    CompositionLocalProvider(LocalTabActive provides (active && current)) { content(stage) }
                }
            }
        }
    }
}

@Composable
internal fun PlayerLightSetting(app: TrackFerryApp) {
    val enabled by app.preferences.keepPlayerAwake.collectAsState()
    ListenSwitch("播放页常亮", enabled, "仅在前台播放时保持亮屏", "player.awake", app.preferences::saveKeepPlayerAwake)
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

/** 遮罩只作用在详情视口。到边后放开该侧，滚动只更新绘制，不重排文字。 */
internal fun Modifier.detailEdges(scroll: ScrollState): Modifier = graphicsLayer {
    compositingStrategy = if (scroll.canScrollBackward || scroll.canScrollForward)
        CompositingStrategy.Offscreen else CompositingStrategy.Auto
}.drawWithCache {
    val band = minOf(DesignTokens.Layout.controlSecondaryIconDp.toPx(), size.height / 4f)
    if (band <= 0f) return@drawWithCache onDrawWithContent { drawContent() }
    val extent = Size(size.width, band)
    val start = Brush.verticalGradient(listOf(Color.Black, Color.Transparent), endY = band)
    val end = Brush.verticalGradient(listOf(Color.Transparent, Color.Black), startY = size.height - band, endY = size.height)
    onDrawWithContent {
        drawContent()
        if (scroll.canScrollBackward) {
            drawRect(start, size = extent, alpha = (scroll.value / band).coerceIn(0f, 1f), blendMode = BlendMode.DstOut)
        }
        if (scroll.canScrollForward) {
            drawRect(end, topLeft = Offset(0f, size.height - band), size = extent,
                alpha = ((scroll.maxValue - scroll.value) / band).coerceIn(0f, 1f), blendMode = BlendMode.DstOut)
        }
    }
}

@Composable
internal fun PlayerDetails(
    app: TrackFerryApp?, track: Track, tech: SongTech?, qualityText: String, output: String, outputId: String, talk: TalkUiState,
    bubbles: Boolean, immersive: Boolean, toggleImmersive: () -> Unit,
    showLyrics: () -> Unit, showCover: () -> Unit, quality: () -> Unit, search: (String) -> Unit,
    openComments: (String?) -> Unit, retry: () -> Unit, toggleBubbles: () -> Unit,
) {
    val palette = LocalPalette.current
    val actions = LocalTrackFerryActions.current
    val sleep = app?.playbackController?.listening?.sleepPlan?.collectAsState()?.value
        ?.takeIf { it.id == outputId }
    val speaker = LocalSpeakerSleep.current
    val layout = DesignTokens.Layout
    androidx.compose.runtime.key(track.id) {
        val scroll = rememberScrollState()
        Column(
            Modifier.fillMaxSize().spec("home.songDetails").detailEdges(scroll).verticalScroll(scroll),
            verticalArrangement = Arrangement.spacedBy(layout.spaceSmDp),
        ) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(layout.spaceSmDp)) {
                QueueTool("歌词", onClick = showLyrics)
                QueueTool("封面", onClick = showCover)
                QueueTool(if (immersive) "退出沉浸" else "沉浸播放", immersive, onClick = toggleImmersive)
                if (actions != null) QueueTool("睡眠定时", sleep != null || speaker?.reading?.timer?.running == true) {
                    actions.openPlayerPanel(SheetRoute.Sleep)
                }
            }
            val source = tech?.originName?.takeIf { it.isNotBlank() } ?: track.sourcePlatform
            QueueNote(listOf(output, source, formatTrackDurationText(track.durationMs)).filter { it.isNotBlank() }.joinToString(" · "))
            sleep?.let { QueueNote(it.description()) }
            if (speaker != null && sleep == null) SpeakerSleepSummary(output, speaker.reading)
            Column(Modifier.fillMaxWidth().glass(palette, GlassLayer.Inset, RoundedCornerShape(layout.chipRadiusDp))) {
                if (track.artist.isNotBlank()) ListenOption("歌手", track.artist, forward = true) { search(track.artist) }
                if (track.album.isNotBlank()) ListenOption("专辑", track.album, forward = true) { search(track.album) }
                ListenOption("音质与版本", qualityText, forward = true, action = quality)
                if (outputId == "local" && app != null) RelatedSongs(app, track)
            }
            if (app != null) PlayerLightSetting(app)
            when (talk.status) {
                TalkLoadStatus.Loading -> QueueNote("热评加载中")
                TalkLoadStatus.Failed -> ListenOption("热评没取到，点一下再试", forward = true, action = retry)
                TalkLoadStatus.Empty -> QueueNote(if (talk.off) "热评已在「设置 → 找歌 → 歌曲热评」关闭" else "这首歌暂无热评")
                TalkLoadStatus.Ready -> {
                    ListenOption("查看全部热评", tag = "player.comments", forward = true) { openComments(null) }
                    ListenSwitch("热评气泡", bubbles) { toggleBubbles() }
                    talk.items.take(3).forEach { item ->
                        ListenOption(item.author, item.content, forward = true) { openComments(item.id) }
                    }
                }
            }
        }
    }
}
