package com.trackferry.nativeapp.ui

import android.animation.ValueAnimator
import android.content.Context
import android.content.pm.ActivityInfo
import android.view.SurfaceView
import android.view.accessibility.AccessibilityManager
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.trackferry.nativeapp.design.DesignTokens
import com.trackferry.nativeapp.design.GlassBottomSheet
import com.trackferry.nativeapp.design.LiquidGlassSurface
import com.trackferry.nativeapp.design.LocalHazeState
import com.trackferry.nativeapp.design.LocalPalette
import com.trackferry.nativeapp.design.LocalSheetHazeState
import com.trackferry.nativeapp.design.SvgPathIcon
import com.trackferry.nativeapp.design.TfIcon
import com.trackferry.nativeapp.design.TfSlider
import com.trackferry.nativeapp.design.TfVectorIcon
import com.trackferry.nativeapp.model.Track
import com.trackferry.nativeapp.player.MvController
import com.trackferry.nativeapp.player.MvItem
import com.trackferry.nativeapp.player.MvPhase
import com.trackferry.nativeapp.player.MvRules
import com.trackferry.nativeapp.player.MvShow
import com.trackferry.nativeapp.stage.CoverArtwork
import com.trackferry.nativeapp.stage.LocalCoverAuthToken
import com.trackferry.nativeapp.stage.formatDuration
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val SWAP_PATH = "M4 8h13M14 5l3 3-3 3M20 16H7M10 13l-3 3 3 3"
private const val BACK_TEN_PATH = "M4.4 4.8v3.9h3.9M4.8 8.7A8.3 8.3 0 1 1 3.7 13"
private const val AHEAD_TEN_PATH = "M19.6 4.8v3.9h-3.9M19.2 8.7A8.3 8.3 0 1 0 20.3 13"
private const val FILL_PATH = "M4 9V4h5M20 15v5h-5M15 4h5v5M9 20H4v-5"
private const val UNFILL_PATH = "M9 4v5H4M15 20v-5h5M20 9h-5V4M4 15h5v5"
private const val TEN_MS = 10_000L
private const val REST_MS = 3_000L

private fun animated() = ValueAnimator.areAnimatorsEnabled()

/** 看 MV 的整页，盖在所有页面上面；没在看时什么都不画。 */
@Composable
internal fun MvHostLayer(mv: MvController) {
    val show by mv.show.collectAsState()
    val context = LocalContext.current
    DisposableEffect(mv) {
        onDispose { if (context.findActivity()?.isChangingConfigurations != true) mv.abandon() }
    }
    var last by remember { mutableStateOf<MvShow?>(null) }
    show?.let { last = it }
    val move = remember(show == null) { animated() }
    AnimatedVisibility(
        visible = show != null,
        enter = if (move) fadeIn(tween(240)) + scaleIn(tween(360), initialScale = 0.96f) else EnterTransition.None,
        exit = if (move) fadeOut(tween(200)) else ExitTransition.None,
    ) {
        // 关掉时播放器已经放开，淡出那一下只画封面
        val s = show ?: last?.copy(seen = false, playing = false) ?: return@AnimatedVisibility
        CompositionLocalProvider(LocalHazeState provides null, LocalSheetHazeState provides null) {
            MvScreen(mv, s, leaving = show == null)
        }
    }
}

@Composable
private fun MvScreen(mv: MvController, s: MvShow, leaving: Boolean) {
    val view = LocalView.current
    val context = LocalContext.current
    val focus = LocalFocusManager.current
    val pagePalette = LocalPalette.current
    val scope = rememberCoroutineScope()
    var area by remember { mutableStateOf(Size.Zero) }
    var full by rememberSaveable { mutableStateOf(false) }
    var more by remember { mutableStateOf(false) }
    val wide = full || area.width > area.height
    val palette = if (wide) DesignTokens.NightPalette else pagePalette
    val item = s.item
    val ratio = when {
        s.ratio > 0f -> s.ratio
        item != null && item.width > 0 && item.height > 0 -> item.width.toFloat() / item.height
        else -> 16f / 9f
    }
    val on = s.phase == MvPhase.ON || s.phase == MvPhase.OPENING || s.phase == MvPhase.HUSHING

    LaunchedEffect(Unit) { focus.clearFocus() }
    LaunchedEffect(leaving, on) { if (leaving || !on) full = false }
    BackHandler(enabled = !leaving) { if (more) more = false else if (full) full = false else mv.close() }

    DisposableEffect(s.playing) {
        view.keepScreenOn = s.playing
        onDispose { view.keepScreenOn = false }
    }
    val pageDark by rememberUpdatedState(pagePalette.isDark)
    val barsLight = if (leaving) !pagePalette.isDark else !palette.isDark
    SideEffect {
        val bars = context.findActivity()?.window?.let { WindowInsetsControllerCompat(it, view) } ?: return@SideEffect
        bars.isAppearanceLightStatusBars = barsLight
        bars.isAppearanceLightNavigationBars = barsLight
    }
    DisposableEffect(Unit) {
        onDispose {
            val bars = context.findActivity()?.window?.let { WindowInsetsControllerCompat(it, view) } ?: return@onDispose
            bars.isAppearanceLightStatusBars = !pageDark
            bars.isAppearanceLightNavigationBars = !pageDark
        }
    }
    val tall = ratio < 1f
    DisposableEffect(full, tall) {
        val activity = context.findActivity()
        if (!full || activity == null) return@DisposableEffect onDispose {}
        val was = activity.requestedOrientation
        val bars = WindowCompat.getInsetsController(activity.window, view)
        activity.requestedOrientation =
            if (tall) ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT else ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        bars.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        bars.hide(WindowInsetsCompat.Type.systemBars())
        onDispose {
            if (!activity.isChangingConfigurations) {
                activity.requestedOrientation = was
                bars.show(WindowInsetsCompat.Type.systemBars())
            }
        }
    }

    // 三秒不动，按钮淡出；开着读屏时一直留着
    var touched by remember { mutableIntStateOf(0) }
    var idle by remember { mutableStateOf(false) }
    var scrubbing by remember { mutableStateOf(false) }
    val spoken = remember(touched) {
        (context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager)?.isTouchExplorationEnabled == true
    }
    LaunchedEffect(touched, s.playing, more, scrubbing, full) {
        idle = false
        if (!scrubbing) {
            delay(REST_MS)
            idle = true
        }
    }
    val hidden = idle && s.playing && s.seen && s.phase == MvPhase.ON && !more && !spoken && !leaving
    val fade by animateFloatAsState(if (hidden) 0f else 1f, if (animated()) tween(260) else snap(), label = "MvControls")

    val act = { f: () -> Unit -> { touched++; f() } }
    val tap by rememberUpdatedState({ if (hidden) touched++ else if (s.phase == MvPhase.ON && s.playing) idle = true else touched++ })
    val twice by rememberUpdatedState({ left: Boolean -> if (s.phase == MvPhase.ON) mv.jump(if (left) -TEN_MS else TEN_MS) })
    val touch = Modifier.pointerInput(Unit) {
        detectTapGestures(onTap = { tap() }, onDoubleTap = { twice(it.x < size.width / 2f) })
    }

    // 下滑关闭（仅竖屏非全屏；横屏和全屏不响应，免得拉系统栏误关）
    val pulled = remember { Animatable(0f) }
    val enough = with(LocalDensity.current) { DesignTokens.Layout.auroraPanelDp.toPx() }
    LaunchedEffect(wide) { if (wide) pulled.snapTo(0f) }
    fun settle() {
        scope.launch { if (animated()) pulled.animateTo(0f) else pulled.snapTo(0f) }
    }

    CompositionLocalProvider(LocalPalette provides palette) {
        Box(
            Modifier
                .fillMaxSize()
                .semantics { paneTitle = "《${s.track.title}》的 MV" }
                .pointerInput(Unit) { detectTapGestures { } } // 底下的页面不接手指
                .then(
                    if (wide) Modifier else Modifier.pointerInput(Unit) {
                        detectVerticalDragGestures(
                            onDragEnd = { if (pulled.value > enough) mv.close() else settle() },
                            onDragCancel = { settle() },
                            onVerticalDrag = { change, by ->
                                change.consume()
                                scope.launch { pulled.snapTo((pulled.value + by).coerceAtLeast(0f)) }
                            },
                        )
                    }
                )
                .offset { IntOffset(0, pulled.value.roundToInt()) },
        ) {
            MvBack(s.track, wide)
            MvStageLayout(wide = wide, ratio = ratio, onArea = { area = it }) {
                Box(Modifier.layoutId(Slot.Frame).clipToBounds()) {
                    MvFrame(mv, s, on)
                }
                if (!hidden) Box(Modifier.layoutId(Slot.Touch).then(touch))
                Row(
                    Modifier.layoutId(Slot.Top).fillMaxWidth().alpha(fade)
                        .then(if (wide) Modifier.background(Brush.verticalGradient(listOf(palette.bg.copy(alpha = 0.7f), Color.Transparent))) else Modifier)
                        .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
                        .padding(horizontal = DesignTokens.Layout.spaceSmDp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    MvButton("关闭 MV", act { mv.close() }) { TfVectorIcon(TfIcon.Close, palette.ink) }
                    if (s.items.size > 1) {
                        Row(
                            Modifier.heightIn(min = DesignTokens.Layout.trackCoverSizeDp).clip(CircleShape)
                                .clickable(role = Role.Button, onClick = act { more = true })
                                .padding(horizontal = DesignTokens.Layout.spaceXlDp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(DesignTokens.Layout.spaceSmDp),
                        ) {
                            SvgPathIcon(SWAP_PATH, palette.ink2, size = DesignTokens.Layout.folderPanelRadiusDp)
                            Text("换一个", color = palette.ink2, fontSize = DesignTokens.TypeSize.body)
                        }
                    }
                }
                Column(
                    Modifier.layoutId(Slot.Deck).fillMaxWidth()
                        .then(if (wide) Modifier.alpha(fade).background(Brush.verticalGradient(listOf(Color.Transparent, palette.bg.copy(alpha = 0.8f)))) else Modifier)
                        .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal))
                        .padding(horizontal = DesignTokens.Layout.space2xlDp, vertical = DesignTokens.Layout.spaceXlDp),
                ) {
                    // 进度条自己两头留了 8dp，歌名和时间跟着缩进才对得齐
                    Column(Modifier.padding(horizontal = DesignTokens.Layout.spaceMdDp)) { MvName(s.track, item) }
                    if (on) Column(Modifier.alpha(if (wide) 1f else fade)) {
                        MvSeek(mv, item, onScrub = { scrubbing = it })
                        MvHands(mv, s, wide, full, act, onFull = { full = !full })
                    }
                }
                if (!on) Box(Modifier.layoutId(Slot.Say)) { MvSaid(mv, s) }
                if (hidden) Box(Modifier.layoutId(Slot.Cover).then(touch))
            }
            GlassBottomSheet(visible = more && !leaving, title = "换一个 MV", onDismiss = { more = false }) {
                MvChoices(mv, s) { more = false }
            }
        }
    }
}

private enum class Slot { Frame, Touch, Top, Deck, Say, Cover }

/**
 * 竖着：画面在上，歌名和按钮跟在下面。横着和全屏：画面占满，按钮盖在上面。
 * 两种用同一棵树来摆，转屏时画面不用重建。
 */
@Composable
private fun MvStageLayout(wide: Boolean, ratio: Float, onArea: (Size) -> Unit, content: @Composable () -> Unit) {
    val gap = with(LocalDensity.current) { DesignTokens.Layout.space5xlDp.roundToPx() }
    Layout(content = content, modifier = Modifier.fillMaxSize()) { items, c ->
        val w = c.maxWidth
        val h = c.maxHeight
        onArea(Size(w.toFloat(), h.toFloat()))
        val loose = Constraints(maxWidth = w, maxHeight = h)
        fun at(slot: Slot) = items.firstOrNull { it.layoutId == slot }
        val top = at(Slot.Top)!!.measure(loose)
        val deck = at(Slot.Deck)!!.measure(loose)
        val room = if (wide) h else (h - top.height - deck.height).coerceAtLeast(h / 4)
        val fw = minOf(w, (room * ratio).roundToInt()).coerceAtLeast(1)
        val fh = minOf(room, (w / ratio).roundToInt()).coerceAtLeast(1)
        val y = if (wide) (h - fh) / 2 else top.height + minOf(gap, (room - fh) / 2)
        val frame = at(Slot.Frame)!!.measure(Constraints.fixed(fw, fh))
        val touch = at(Slot.Touch)?.measure(Constraints.fixed(w, if (wide) h else fh))
        val cover = at(Slot.Cover)?.measure(Constraints.fixed(w, h))
        val say = at(Slot.Say)?.measure(Constraints(maxWidth = w, maxHeight = (h - top.height).coerceAtLeast(0)))
        layout(w, h) {
            frame.place((w - fw) / 2, y)
            touch?.place(0, if (wide) 0 else y)
            deck.place(0, if (wide) h - deck.height else y + fh)
            top.place(0, 0)
            say?.let { it.place((w - it.width) / 2, (y + (fh - it.height) / 2).coerceIn(top.height, maxOf(top.height, h - it.height))) }
            cover?.place(0, 0)
        }
    }
}

/** 封面取色作背景：把很小的封面放大铺开，再盖一层底色。 */
@Composable
private fun MvBack(track: Track, wide: Boolean) {
    val palette = LocalPalette.current
    Box(Modifier.fillMaxSize().background(palette.bg).clipToBounds()) {
        MvBlur(track, Modifier.fillMaxSize())
        Box(
            Modifier.fillMaxSize().background(
                Brush.verticalGradient(listOf(0.58f, 0.70f, 0.84f).map { palette.bg.copy(alpha = if (wide) 0.84f else it) })
            )
        )
    }
}

@Composable
private fun MvBlur(track: Track, modifier: Modifier) {
    val context = LocalContext.current
    val token = LocalCoverAuthToken.current
    Box(modifier.background(Brush.verticalGradient(listOf(track.artwork.primary, track.artwork.secondary)))) {
        if (!track.coverUrl.isNullOrBlank()) {
            val request = remember(track.coverUrl, token) {
                ImageRequest.Builder(context).data(track.coverUrl).size(32).crossfade(false)
                    .apply { if (token.isNotBlank()) addHeader("Authorization", "Bearer $token") }
                    .build()
            }
            AsyncImage(
                model = request, contentDescription = null, contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize().blur(DesignTokens.Glass.sheetBlurRadius),
            )
        }
    }
}

@Composable
private fun MvFrame(mv: MvController, s: MvShow, on: Boolean) {
    val palette = LocalPalette.current
    if (on) {
        AndroidView(
            factory = { SurfaceView(it).also(mv::attach) },
            onRelease = mv::detach,
            modifier = Modifier.fillMaxSize().clearAndSetSemantics { },
        )
    }
    // 出画面前先显示封面，盖住还没有内容的画面
    val shown = s.seen && on
    val cover by animateFloatAsState(if (shown) 0f else 1f, if (shown && animated()) tween(320) else snap(), label = "MvCover")
    if (cover > 0f) {
        Box(Modifier.fillMaxSize().alpha(cover), contentAlignment = Alignment.Center) {
            MvBlur(s.track, Modifier.fillMaxSize())
            Box(Modifier.fillMaxSize().background(palette.bg.copy(alpha = 0.4f)))
            if (on) CoverArtwork(
                artwork = s.track.artwork,
                size = DesignTokens.Layout.updateGateRingDp,
                cornerRadius = DesignTokens.Layout.spaceXlDp,
                coverUrl = s.track.coverUrl,
            )
        }
    }
    val busy = s.phase == MvPhase.OPENING || s.phase == MvPhase.HUSHING || s.phase == MvPhase.ON && (s.waiting || s.playing && !s.seen)
    if (busy) {
        val note = if (s.phase == MvPhase.HUSHING) "正在请${s.far}停下…" else ""
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Column(
                Modifier.clip(RoundedCornerShape(DesignTokens.Layout.folderPanelRadiusDp))
                    .background(DesignTokens.NightPalette.panel.copy(alpha = 0.6f))
                    .padding(DesignTokens.Layout.space2xlDp)
                    .semantics(mergeDescendants = true) {
                        liveRegion = LiveRegionMode.Polite
                        if (note.isEmpty()) contentDescription = "正在加载 MV"
                    },
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(DesignTokens.Layout.spaceMdDp),
            ) {
                CircularProgressIndicator(
                    color = DesignTokens.NightPalette.ink,
                    strokeWidth = DesignTokens.Layout.space2xsDp,
                    modifier = Modifier.size(DesignTokens.Layout.space5xlDp),
                )
                if (note.isNotEmpty()) Text(note, color = DesignTokens.NightPalette.ink, fontSize = DesignTokens.TypeSize.caption)
            }
        }
    }
}

@Composable
private fun MvName(track: Track, item: MvItem?) {
    val palette = LocalPalette.current
    Text(
        text = track.title, color = palette.inkBright, fontSize = DesignTokens.TypeSize.titleHero,
        lineHeight = DesignTokens.TypeSize.titleHeroLineHeight, fontWeight = FontWeight.SemiBold,
        maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.semantics { heading() },
    )
    val sharp = item?.let { MvRules.sharpness(it.width, it.height) }.orEmpty()
    Text(
        text = listOf(track.artist, "MV $sharp".trim()).filter { it.isNotBlank() }.joinToString(" · "),
        color = palette.ink2, fontSize = DesignTokens.TypeSize.body, lineHeight = DesignTokens.TypeSize.bodyLineHeight,
        maxLines = 1, overflow = TextOverflow.Ellipsis,
    )
}

@Composable
private fun MvSeek(mv: MvController, item: MvItem?, onScrub: (Boolean) -> Unit) {
    val palette = LocalPalette.current
    val clock by mv.clock.collectAsState()
    val total = clock.totalMs.takeIf { it > 0 } ?: item?.durationMs ?: 0L
    var aim by remember { mutableFloatStateOf(-1f) }
    val at = if (aim >= 0f) aim else if (total > 0) (clock.atMs.toFloat() / total).coerceIn(0f, 1f) else 0f
    val loaded = if (total > 0) (clock.loadedMs.toFloat() / total).coerceIn(0f, 1f) else 0f
    val track = palette.ink.copy(alpha = 0.2f)
    fun go(to: Float) = mv.seekTo((to * total).toLong())
    Box(
        Modifier.fillMaxWidth().heightIn(min = DesignTokens.Layout.trackCoverSizeDp).clearAndSetSemantics {
            contentDescription = "MV 进度"
            stateDescription = "${formatDuration((at * total).toLong())}，共 ${formatDuration(total)}"
            progressBarRangeInfo = ProgressBarRangeInfo(at, 0f..1f)
            setProgress { go(it.coerceIn(0f, 1f)); true }
        },
        contentAlignment = Alignment.Center,
    ) {
        TfSlider(
            value = at,
            onValueChange = { if (total > 0) { aim = it; onScrub(true) } },
            onValueChangeFinished = {
                if (aim >= 0f) go(aim)
                aim = -1f
                onScrub(false)
            },
            activeColor = palette.stone,
            trackColor = track,
            modifier = Modifier.drawBehind {
                val inset = DesignTokens.Layout.spaceMdDp.toPx()
                val thick = DesignTokens.Layout.spaceXsDp.toPx()
                drawRoundRect(
                    track, Offset(inset, (size.height - thick) / 2), Size((size.width - inset * 2) * loaded, thick), CornerRadius(thick / 2)
                )
            },
        )
    }
}

@Composable
private fun MvTime(mv: MvController, item: MvItem?, modifier: Modifier) {
    val clock by mv.clock.collectAsState()
    val total = clock.totalMs.takeIf { it > 0 } ?: item?.durationMs ?: 0L
    Text(
        text = "${formatDuration(clock.atMs)} / ${if (total > 0) formatDuration(total) else "–:––"}",
        color = LocalPalette.current.ink2, fontSize = DesignTokens.TypeSize.caption, maxLines = 1, modifier = modifier,
    )
}

@Composable
private fun MvHands(mv: MvController, s: MvShow, wide: Boolean, full: Boolean, act: (() -> Unit) -> () -> Unit, onFull: () -> Unit) {
    val palette = LocalPalette.current
    val main = @Composable {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(if (wide) DesignTokens.Layout.gutterDp else DesignTokens.Layout.folderResumeHeightDp),
        ) {
            MvTen("后退 10 秒", BACK_TEN_PATH, act { mv.jump(-TEN_MS) })
            MvButton(if (s.playing) "暂停" else "播放", act { mv.toggle() }, big = true) {
                TfVectorIcon(if (s.playing) TfIcon.Pause else TfIcon.Play, palette.ink, size = DesignTokens.Layout.controlMainIconDp)
            }
            MvTen("前进 10 秒", AHEAD_TEN_PATH, act { mv.jump(TEN_MS) })
        }
    }
    val fill = @Composable {
        MvButton(if (full) "退出全屏" else "全屏", act(onFull)) { SvgPathIcon(if (full) UNFILL_PATH else FILL_PATH, palette.ink) }
    }
    if (wide) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            MvTime(mv, s.item, Modifier.weight(1f).padding(start = DesignTokens.Layout.spaceMdDp))
            main()
            Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) { fill() }
        }
    } else {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            MvTime(mv, s.item, Modifier.weight(1f).padding(start = DesignTokens.Layout.spaceMdDp))
            fill()
        }
        Box(Modifier.fillMaxWidth().padding(vertical = DesignTokens.Layout.spaceLgDp), contentAlignment = Alignment.Center) { main() }
    }
}

@Composable
private fun MvButton(label: String, onClick: () -> Unit, big: Boolean = false, content: @Composable () -> Unit) {
    Box(
        Modifier
            .size(if (big) DesignTokens.Layout.updateBadgeDp else DesignTokens.Layout.trackCoverSizeDp)
            .clip(CircleShape)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) { content() }
}

@Composable
private fun MvTen(label: String, path: String, onClick: () -> Unit) {
    val palette = LocalPalette.current
    MvButton(label, onClick) {
        SvgPathIcon(path, palette.ink, size = DesignTokens.Layout.space7xlDp)
        Text(
            "10", color = palette.ink, fontSize = DesignTokens.TypeSize.tag, lineHeight = DesignTokens.TypeSize.tag,
            fontWeight = FontWeight.Bold, modifier = Modifier.clearAndSetSemantics { },
        )
    }
}

/** 没在放的时候说清楚为什么，以及接下来能做什么。 */
@Composable
private fun MvSaid(mv: MvController, s: MvShow) {
    val palette = LocalPalette.current
    val title = when (s.phase) {
        MvPhase.BLOCKED -> "这里放不了这个 MV"
        MvPhase.HELD -> "MV 还没开始放"
        MvPhase.ASKING -> "用流量看 MV？"
        else -> "MV 停下了"
    }
    val text = if (s.phase != MvPhase.ASKING) s.why else {
        val mb = (s.item?.size ?: 0L) / 1_000_000.0
        val size = if (mb >= 1000) "约 %.1f GB".format(mb / 1000) else if (mb > 0) "约 ${maxOf(1, mb.roundToInt())} MB" else "可能比较大"
        "你现在不在家里的网络，这个 MV $size。同意一次，以后不再问。"
    }
    LiquidGlassSurface(
        modifier = Modifier.padding(DesignTokens.Layout.gutterDp).widthIn(max = DesignTokens.Layout.updateGateMaxWidthDp),
        shape = RoundedCornerShape(DesignTokens.Layout.chipRadiusDp),
        fillOverride = palette.sheetSolid.copy(alpha = 0.94f),
    ) {
        Column(
            Modifier.verticalScroll(rememberScrollState()).padding(DesignTokens.Layout.space4xlDp)
                .semantics { liveRegion = LiveRegionMode.Assertive },
            verticalArrangement = Arrangement.spacedBy(DesignTokens.Layout.spaceMdDp),
        ) {
            Text(title, color = palette.inkBright, fontSize = DesignTokens.TypeSize.bodyLarge, fontWeight = FontWeight.SemiBold)
            Text(text, color = palette.ink2, fontSize = DesignTokens.TypeSize.body, lineHeight = DesignTokens.TypeSize.bodyLineHeight)
            Row(
                Modifier.padding(top = DesignTokens.Layout.spaceSmDp),
                horizontalArrangement = Arrangement.spacedBy(DesignTokens.Layout.spaceLgDp),
            ) {
                when (s.phase) {
                    MvPhase.ASKING -> PwaButton("看 MV", mv::agree, PwaBtnKind.Primary)
                    MvPhase.BLOCKED -> Unit
                    else -> PwaButton("重试", mv::retry, PwaBtnKind.Primary)
                }
                PwaButton(
                    if (s.phase == MvPhase.ASKING) "先不看" else "回到歌曲", mv::close,
                    if (s.phase == MvPhase.BLOCKED) PwaBtnKind.Primary else PwaBtnKind.Default,
                )
            }
        }
    }
}

@Composable
private fun MvChoices(mv: MvController, s: MvShow, onDone: () -> Unit) {
    val palette = LocalPalette.current
    Column(Modifier.verticalScroll(rememberScrollState())) {
        s.items.forEach { v ->
            val fits = remember(v) { mv.playable(v) }
            val facts = listOfNotNull(
                MvRules.sharpness(v.width, v.height), v.container.uppercase(),
                if (v.durationMs > 0) formatDuration(v.durationMs) else null, if (fits) null else "这台手机放不了",
            ).filter { it.isNotBlank() }.joinToString(" · ")
            SheetOptionRow(
                selected = v.id == s.item?.id,
                onClick = if (fits) ({ onDone(); mv.swap(v) }) else null,
                modifier = if (fits) Modifier else Modifier.alpha(0.5f),
            ) {
                TfVectorIcon(TfIcon.Film, palette.ink2, size = DesignTokens.Layout.chipRadiusDp)
                Spacer(Modifier.width(DesignTokens.Layout.spaceXlDp))
                Column(Modifier.weight(1f)) {
                    Text(v.name, color = palette.ink, fontSize = DesignTokens.TypeSize.body, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(facts, color = palette.ink3, fontSize = DesignTokens.TypeSize.caption, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}
