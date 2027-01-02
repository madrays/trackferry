package com.trackferry.nativeapp.ui

import androidx.compose.ui.semantics.role
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.drawscope.clipRect
import com.trackferry.nativeapp.player.nextPlayMode
import com.trackferry.nativeapp.core.EqPresets
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.DisposableEffect
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.horizontalScroll
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.stateDescription
import kotlinx.coroutines.flow.collectLatest
import com.trackferry.nativeapp.network.AdminApiHelper
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import com.trackferry.nativeapp.R
import com.trackferry.nativeapp.core.LyricsParser
import com.trackferry.nativeapp.core.SourceCatalog
import com.trackferry.nativeapp.data.isLibraryWma
import com.trackferry.nativeapp.network.SongTech
import com.trackferry.nativeapp.design.actionInk
import com.trackferry.nativeapp.design.errorInk
import com.trackferry.nativeapp.design.LocalHighContrast
import com.trackferry.nativeapp.design.GlassLayer
import com.trackferry.nativeapp.design.glass
import com.trackferry.nativeapp.design.DesignTokens
import com.trackferry.nativeapp.design.SvgPathIcon
import com.trackferry.nativeapp.design.LiquidGlassSurface
import com.trackferry.nativeapp.design.LocalPalette
import com.trackferry.nativeapp.design.TfIcon
import com.trackferry.nativeapp.design.TfSlider
import com.trackferry.nativeapp.design.TfVectorIcon
import com.trackferry.nativeapp.design.rememberIosFlingBehavior
import com.trackferry.nativeapp.design.spec
import com.trackferry.nativeapp.design.toIcon
import com.trackferry.nativeapp.model.CommentItem
import com.trackferry.nativeapp.model.LyricLine
import com.trackferry.nativeapp.model.OutputKind
import com.trackferry.nativeapp.model.OutputTarget
import com.trackferry.nativeapp.model.PerformanceTier
import com.trackferry.nativeapp.model.PlaybackSnapshot
import com.trackferry.nativeapp.model.TalkLoadStatus
import com.trackferry.nativeapp.model.TalkUiState
import com.trackferry.nativeapp.model.SandboxSimulationState
import com.trackferry.nativeapp.stage.CoverArtwork
import com.trackferry.nativeapp.stage.FishProgressBar
import com.trackferry.nativeapp.stage.ReflectedPlayerCover
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

private enum class LyricFontSize(val label: String, val activeSp: Float, val idleSp: Float, val lineHeightSp: Float) {
    Small("小", 20f, 18f, 27f),
    Medium("中", 24f, 21f, 32f),
    Large("大", 28f, 24f, 37f),
}

/**
 * 顶部品牌栏：播放页和手机竖屏 MV 共用，图案与字标位置、大小、边距完全重合。
 */
@Composable
internal fun BrandTopBar(
    modifier: Modifier = Modifier,
    withSpec: Boolean = false,
    end: @Composable () -> Unit = {},
) {
    val palette = LocalPalette.current
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(
                top = DesignTokens.Layout.trackCoverRadiusDp,
                start = DesignTokens.Layout.trackCoverRadiusDp * 2,
                end = DesignTokens.Layout.gutterDp,
            )
            .height(DesignTokens.Layout.topbarBrandIconDp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Image(
            painter = com.trackferry.nativeapp.core.rememberBrandMarkPainter(),
            contentDescription = "TrackFerry",
            modifier = Modifier
                .size(DesignTokens.Layout.topbarBrandIconDp)
                .then(if (withSpec) Modifier.spec(id = "topbar.fish") else Modifier),
        )
        Spacer(Modifier.width(DesignTokens.Layout.dockCapsulePaddingDp + DesignTokens.Layout.dockCapsulePaddingDp / 2))
        Image(
            painter = painterResource(R.drawable.brand_wordmark),
            contentDescription = "TrackFerry",
            contentScale = ContentScale.Fit,
            colorFilter = androidx.compose.ui.graphics.ColorFilter.tint(palette.inkBright),
            modifier = Modifier
                .width(DesignTokens.Layout.controlMainIconDp * 2 + DesignTokens.Layout.gutterDp + DesignTokens.Layout.dockCapsulePaddingDp / 2)
                .height(DesignTokens.Layout.dockLensRadiusDp)
                .then(if (withSpec) Modifier.spec(id = "topbar.wordmark") else Modifier),
        )
        Box(
            contentAlignment = Alignment.CenterEnd,
            modifier = Modifier.weight(1f).padding(start = DesignTokens.Layout.spaceLgDp),
        ) { end() }
    }
}

@Composable
fun HomeScreen(
    playback: PlaybackSnapshot,
    lyrics: List<LyricLine>,
    lyricSource: String = "",
    lyricChosen: Boolean = false,
    lyricFailed: Boolean = false,
    offsetFailed: Boolean = false,
    seekReason: String? = null,
    comments: List<CommentItem>,
    talk: TalkUiState = TalkUiState(if (comments.isEmpty()) TalkLoadStatus.Empty else TalkLoadStatus.Ready, comments),
    onRetryComments: () -> Unit = {},
    positionSource: State<PlaybackSnapshot>? = null,
    activeOutput: OutputTarget,
    simulation: SandboxSimulationState,
    performanceTier: PerformanceTier,
    onToggleFavorite: () -> Unit,
    onOpenAddToPlaylist: () -> Unit,
    onOpenQualitySheet: () -> Unit,
    onAdjustLyricOffset: (Long) -> Unit,
    onResetLyricOffset: () -> Unit,
    onOpenQueueSheet: () -> Unit,
    onOpenEqSheet: () -> Unit,
    onOpenOutputSheet: () -> Unit,
    onOpenSwitchOutputSheet: () -> Unit = onOpenOutputSheet,
    onOpenCommentsSheet: (at: String?) -> Unit,
    onToggleCommentBubbles: () -> Unit,
    onOpenHistorySheet: () -> Unit,
    onOpenFlowPage: () -> Unit = {},
    onWakeSpeaker: () -> Unit = {},
    onVolumeChange: (Float) -> Unit = {},
    onCyclePlayMode: () -> Unit,
    onPrev: () -> Unit,
    onTogglePlayPause: () -> Unit,
    onNext: () -> Unit,
    onBeginScrub: (Long) -> Unit,
    onUpdateScrub: (Long) -> Unit,
    onCommitScrub: (Long) -> Unit,
    onCancelScrub: () -> Unit = {},
    onSeekToLyric: (Long) -> Unit,
    onOpenSearch: () -> Unit = {},
    onOpenSay: () -> Unit = {},
    onOpenSearchQuery: (String) -> Unit = { onOpenSearch() },
    onOpenLibrary: () -> Unit = {},
    onOpenLibraryRoute: (LibraryRoute) -> Unit = { onOpenLibrary() },
    onToggleTranslation: () -> Unit = {},
    dockClearance: androidx.compose.ui.unit.Dp = DesignTokens.Layout.dockHeightDp + DesignTokens.Layout.dockBottomMarginDp,
    modifier: Modifier = Modifier,
    /** 顶栏右侧的空位，和品牌字同一行，不盖住任何内容。 */
    topBarEnd: @Composable () -> Unit = {},
    /** 封面（没歌时是小鱼）底边在屏幕里的位置，像素；没有封面的布局给空。水线贴着它。 */
    onRaftBottom: (Float?) -> Unit = {},
    /** 顶栏下面的提示条，没有提示时什么都不画。 */
    notices: @Composable () -> Unit = {},
) {
    val palette = LocalPalette.current
    val tabActive = LocalTabActive.current
    val context = androidx.compose.ui.platform.LocalContext.current
    val app = remember(context) { context.applicationContext as? com.trackferry.nativeapp.TrackFerryApp }
    val currentMe = app?.currentMe?.collectAsState()?.value ?: com.trackferry.nativeapp.model.ClientMeInfo()
    val canOpenFlow = canAccessMoreSubPage(MoreSubPage.Flow, currentMe.canSettings, currentMe.canManageAnyAlarm)
    val position = rememberSongPosition(positionSource ?: rememberUpdatedState(playback))
    val clockRunning by remember(position) { derivedStateOf { position.value.anchor?.isPlaying != false } }
    val advancing = tabActive && playback.isPlaying && clockRunning

    val track = playback.currentTrack
    val listen = LocalListening.current
    val library = if (listen) app?.repository?.library?.collectAsState()?.value else null
    val speakerSleep = LocalSpeakerSleep.current
    val timer = (listen || speakerSleep != null) &&
        app?.playbackController?.listening?.sleepPlan?.collectAsState()?.value?.id == playback.outputTargetId
    val playlist = if (listen) app?.playbackController?.playlist else null
    val listenContext = if (listen) resolveListenContext(track, playlist, library?.playlists.orEmpty()) else null
    var randomContextBusy by remember { mutableStateOf(false) }
    val sourceCatalog by SourceCatalog.state.collectAsState()
    val uiScope = rememberCoroutineScope()
    var songTech by remember(track?.id, playback.qualityTier, activeOutput.id) { mutableStateOf<SongTech?>(null) }
    val transfers = LocalTransfers.current
    var acquireBusy by remember(track?.id, transfers) { mutableStateOf(false) }
    var acquireDone by remember(track?.id, transfers) { mutableStateOf(false) }
    val isLive = AdminApiHelper.rememberIsLive(app)
    var acquireReady by remember(app, listen, isLive, transfers) { mutableStateOf(!listen && !isLive) }
    LaunchedEffect(app, listen, isLive, transfers) {
        acquireReady = when {
            listen || app == null -> false
            !isLive -> true
            transfers == null -> false
            else -> AdminApiHelper.requestJson(app, "GET", "/api/acquire")
                .getOrNull()?.optJSONObject("status")?.optBoolean("ready", false) == true
        }
    }
    var inlineVolumeOpen by remember(activeOutput.id) { mutableStateOf(false) }
    var inlineVolumeLastTouch by remember(activeOutput.id) { mutableIntStateOf(0) }

    // 原地音箱音量条 5 秒无操作自动收起（1:1 对齐 Deck.tsx:32-36）
    LaunchedEffect(inlineVolumeOpen, inlineVolumeLastTouch) {
        if (!inlineVolumeOpen) return@LaunchedEffect
        delay(5_000L)
        inlineVolumeOpen = false
    }

    // 1:1 对齐 web/src/components/Quality.tsx:72-87：切歌或改本机音质时向 /api/tech 读取真实音质、存放来源与上游分类
    LaunchedEffect(track?.id, playback.qualityTier, activeOutput.id) {
        songTech = null
        val cur = track ?: return@LaunchedEffect
        val liveApp = app ?: return@LaunchedEffect
        if (liveApp.switchingRepository.isSandboxMode()) return@LaunchedEffect
        val isOnline = cur.id.contains(':') || (cur.id.toLongOrNull() == null)
        val reqKbps = playback.qualityTier.bitrateKbps.takeIf {
            activeOutput.kind == OutputKind.Local && !isOnline && !cur.isLibraryWma && it > 0
        }
        var tries = 0
        while (tries < 6) {
            val fetched = liveApp.networkRepository.fetchSongTech(cur, kbps = reqKbps, codec = "aac",
                localOriginal = activeOutput.kind == OutputKind.Local && playback.qualityTier.key == "original").getOrNull()
            if (fetched != null) {
                songTech = fetched
                val making = reqKbps != null && fetched.from.isBlank() &&
                    (fetched.tier == "hires" || fetched.tier == "lossless" || fetched.kbps > (reqKbps * 1.1).toInt())
                if ((fetched.known || !isOnline) && !making) break
            } else {
                break
            }
            tries += 1
            delay(3_000L)
        }
    }
    val pager = androidx.compose.runtime.key(track == null) { rememberPlayerPager() }
    val page = pager.page
    var immersive by remember(track == null) { mutableStateOf(false) }
    val largeCoverMode = page == PlayerPage.Cover
    var showLyricTools by remember { mutableStateOf(false) }
    fun changePage(next: PlayerPage) = pager.select(next)
    LaunchedEffect(page) { if (page != PlayerPage.Lyrics) showLyricTools = false }
    var lyricFontSize by remember(tabActive) {
        mutableStateOf(
            runCatching { LyricFontSize.valueOf(app?.preferences?.loadLyricFontSize() ?: "Medium") }
                .getOrDefault(LyricFontSize.Medium)
        )
    }
    val showTranslation = playback.showTranslation

    val focus = rememberLyricFocus(track?.id, lyrics, playback.lyricOffsetMs, position, tabActive && page != PlayerPage.Details)

    // 播放器按钮的读屏名称和网页同一套说法
    val eq = app?.audioDsp?.eqState?.collectAsState()?.value
    val eqPreset = eq?.takeIf { it.enabled && !it.bypassed }?.presetId ?: "flat"
    val eqName = if (eqPreset == "custom") "自定义" else EqPresets.presets.firstOrNull { it.id == eqPreset }?.name ?: "原声"
    val volumePercent = (playback.volume.coerceIn(0f, 1f) * 100f).roundToInt()

    val cfg = LocalConfiguration.current
    // 双栏右侧要叠下标题、歌词、进度和播控，矮窗口放不下：改用左歌词右播控的矮布局
    val isShortWide = cfg.screenWidthDp >= 600 && cfg.screenHeightDp < 600
    val isTabletWide = !isShortWide && cfg.screenWidthDp >= 700 && (cfg.screenWidthDp > cfg.screenHeightDp || cfg.screenWidthDp >= 840)

    val toolsVisible = showLyricTools && page == PlayerPage.Lyrics && track != null && lyrics.isNotEmpty()
    BackHandler(enabled = tabActive && (inlineVolumeOpen || page != PlayerPage.Lyrics || toolsVisible || immersive)) {
        when {
            inlineVolumeOpen -> inlineVolumeOpen = false
            toolsVisible -> showLyricTools = false
            page != PlayerPage.Lyrics -> changePage(PlayerPage.Lyrics)
            else -> immersive = false
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .statusBarsPadding()
            .padding(bottom = maxOf(dockClearance, navBarBottom() + DesignTokens.Layout.dockHeightDp + DesignTokens.Layout.dockBottomMarginDp)
                + DesignTokens.Layout.spaceXlDp),
    ) {
        // 手机横屏高度很紧，品牌栏让位给歌词和播控
        if (immersive && track != null) {
            Row(Modifier.fillMaxWidth().padding(horizontal = DesignTokens.Layout.gutterDp),
                verticalAlignment = Alignment.CenterVertically) {
                Text(track.title, color = palette.inkBright, fontSize = DesignTokens.TypeSize.bodyLarge,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).clickable(onClickLabel = "歌曲详情") { changePage(PlayerPage.Details) })
                QueueTool("退出沉浸") { immersive = false }
            }
        } else if (!isShortWide || cfg.screenHeightDp >= 480) {
            // 1. 顶栏 .topbar（严格对齐 spec.json：topbar.fish x=16 y=8 40×40，topbar.wordmark x=62 y=14.5 100×27）
            BrandTopBar(withSpec = true, end = topBarEnd)
        }

        if (!immersive) notices()

        // 内外网切网提示条（仅模拟或真实切网时轻巧浮现）
        AnimatedVisibility(visible = !immersive && !simulation.routeNotice.isNullOrBlank()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = DesignTokens.Layout.gutterDp)
                    .padding(bottom = DesignTokens.Layout.trackCoverRadiusDp)
                    .clip(RoundedCornerShape(DesignTokens.Layout.dockBottomMarginDp))
                    .glass(palette, GlassLayer.Card)
                    .padding(horizontal = DesignTokens.Layout.dockBottomMarginDp, vertical = DesignTokens.Layout.sheetHandleHeightDp),
            ) {
                Text(
                    text = simulation.routeNotice.orEmpty(),
                    color = palette.ink2,
                    fontSize = DesignTokens.TypeSize.micro,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        // 可复用的主播控行与底部操作行（竖屏铺在页面底部，平板宽屏收进右栏与标题/歌词对齐）
        @Composable
        fun TransportAndFoot(horizontalPad: Dp, compactSpacing: Boolean) {
            // 5. 主播控行（竖屏严格对齐 spec.json；平板宽屏右栏内收紧，不拉成跨屏空洞）
            val outputTitle = activeOutput.name
            // 本机没有歌时三个键都暗着按不动，只有一首时上下首按不动（网页 Deck 的 off / alone）
            val here = activeOutput.kind == OutputKind.Local
            val idle = here && playback.queue.isEmpty()
            val alone = here && playback.queue.size < 2
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = if (compactSpacing) horizontalPad else horizontalPad - DesignTokens.Layout.nowBarCoverRadiusDp)
                    .height(DesignTokens.Layout.dockHeightDp - DesignTokens.Layout.dockCapsulePaddingDp / 2),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(DesignTokens.Layout.trackCoverSizeDp)
                        .deckButton("${outputTitle}播放方式：${playback.playMode.label}，点一下换成${nextPlayMode(playback.playMode).label}", onClick = onCyclePlayMode),
                    contentAlignment = Alignment.Center,
                ) {
                    TfVectorIcon(
                        icon = playback.playMode.toIcon(),
                        tint = palette.ink2,
                        size = DesignTokens.Layout.controlIconDp,
                    )
                }

                Spacer(Modifier.weight(1f))

                Box(
                    modifier = Modifier
                        .size(DesignTokens.Layout.trackCoverSizeDp)
                        .spec(id = "home.prev", radius = DesignTokens.Layout.controlSecondaryIconDp)
                        .deckButton("${outputTitle}上一首", enabled = !alone, onClick = onPrev),
                    contentAlignment = Alignment.Center,
                ) {
                    TfVectorIcon(
                        icon = TfIcon.Prev,
                        tint = palette.ink,
                        size = DesignTokens.Layout.controlIconDp,
                    )
                }

                if (compactSpacing) {
                    Spacer(Modifier.width(DesignTokens.Layout.gutterDp))
                } else {
                    Spacer(Modifier.weight(1f))
                }

                Box(
                    modifier = Modifier
                        .size(DesignTokens.Layout.dockHeightDp - DesignTokens.Layout.dockCapsulePaddingDp / 2)
                        .spec(id = "home.play", radius = DesignTokens.Layout.dockCapsuleRadiusDp - DesignTokens.Layout.dockCapsulePaddingDp / 4),
                    contentAlignment = Alignment.Center,
                ) {
                    PlayPauseOrbButton(
                        isPlaying = playback.isPlaying,
                        isBuffering = playback.isBuffering,
                        label = outputTitle + if (playback.isPlaying) "暂停" else "播放",
                        enabled = !idle,
                        onClick = onTogglePlayPause,
                    )
                }

                if (compactSpacing) {
                    Spacer(Modifier.width(DesignTokens.Layout.gutterDp))
                } else {
                    Spacer(Modifier.weight(1f))
                }

                Box(
                    modifier = Modifier
                        .size(DesignTokens.Layout.trackCoverSizeDp)
                        .deckButton("${outputTitle}下一首", enabled = !alone, onClick = onNext),
                    contentAlignment = Alignment.Center,
                ) {
                    TfVectorIcon(
                        icon = TfIcon.Next,
                        tint = palette.ink,
                        size = DesignTokens.Layout.controlIconDp,
                    )
                }

                Spacer(Modifier.weight(1f))

                // 播放列表 + 右上角数字角标
                val displayQueueCount = if (activeOutput.kind == OutputKind.XiaoAi && playback.remoteQueueCount > 0) {
                    playback.remoteQueueCount
                } else {
                    playback.queue.size
                }
                Box(
                    modifier = Modifier
                        .size(DesignTokens.Layout.trackCoverSizeDp)
                        .deckButton(
                            outputTitle + if (displayQueueCount > 0) "播放列表，$displayQueueCount 首" else "播放列表",
                            onClick = onOpenQueueSheet,
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    TfVectorIcon(
                        icon = TfIcon.Queue,
                        tint = palette.ink2,
                        size = DesignTokens.Layout.controlIconDp,
                    )
                    if (displayQueueCount > 1) {
                        Box(
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .padding(top = DesignTokens.Layout.sheetHandleHeightDp, end = DesignTokens.Layout.dockCapsulePaddingDp)
                                .clip(RoundedCornerShape(DesignTokens.Layout.trackCoverRadiusDp))
                                .glass(palette, GlassLayer.Notice)
                                .padding(horizontal = DesignTokens.Layout.sheetHandleHeightDp, vertical = DesignTokens.Layout.dockCapsulePaddingDp / 4),
                        ) {
                            Text(
                                text = if (displayQueueCount > 999) "999+" else displayQueueCount.toString(),
                                color = palette.ink,
                                fontSize = DesignTokens.TypeSize.dockLabel,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }
                }
            }

            // 6. 底部操作行 .deck-foot（1:1 对齐 Deck.tsx:82-91 + Home.tsx:419-427 + spec.json）
            // 网页按钮自己的字号是 15，里面的设备名是 14
            val chipFontStyle = TextStyle(fontSize = DesignTokens.TypeSize.body, fontWeight = FontWeight.Medium)
            val chipNameStyle = TextStyle(fontSize = DesignTokens.TypeSize.folderNote, fontWeight = FontWeight.Medium)
            val isSpeakerOutput = activeOutput.kind == OutputKind.XiaoAi
            val isLocalOutput = activeOutput.kind == OutputKind.Local
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = horizontalPad)
                    .height(DesignTokens.Layout.chipHeightDp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (inlineVolumeOpen && !isLocalOutput) {
                    // 原地展开的内联音量滑块（1:1 对齐 Deck.tsx:23-53, 83）
                    DeckFootIconButton(
                        icon = if (playback.volume <= 0.005f) TfIcon.Mute else TfIcon.Volume,
                        label = "收起音量",
                        active = true,
                        onClick = { inlineVolumeOpen = false },
                    )
                    Spacer(Modifier.width(DesignTokens.Layout.trackCoverRadiusDp))
                    TfSlider(
                        value = playback.volume.coerceIn(0f, 1f),
                        label = "${activeOutput.name}音量",
                        onValueChange = { v ->
                            inlineVolumeLastTouch += 1
                            onVolumeChange(v)
                        },
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(DesignTokens.Layout.trackCoverRadiusDp))
                    Text(
                        text = "${(playback.volume.coerceIn(0f, 1f) * 100f).roundToInt()}",
                        color = palette.ink2,
                        fontSize = DesignTokens.TypeSize.caption,
                        modifier = Modifier.width(DesignTokens.Layout.controlSecondaryIconDp + DesignTokens.Layout.trackCoverRadiusDp),
                    )
                } else {
                    Box(
                        modifier = Modifier.weight(1f),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        val chipText = if (listen) {
                            if (listenContext is ListenContextAction.Random && randomContextBusy) "正在准备…"
                            else listenContext?.label ?: "随机听听"
                        } else activeOutput.name
                        val chipClick: () -> Unit = {
                            if (!listen) {
                                onOpenOutputSheet()
                            } else when (val action = listenContext) {
                                is ListenContextAction.Route -> onOpenLibraryRoute(action.route)
                                is ListenContextAction.Search -> onOpenSearchQuery(action.query)
                                is ListenContextAction.Random, null -> {
                                    if (!randomContextBusy && app != null) {
                                        randomContextBusy = true
                                        uiScope.launch {
                                            playRandomLibraryTracks(app)
                                            randomContextBusy = false
                                        }
                                    }
                                }
                            }
                        }
                        Row(
                            modifier = Modifier
                                .height(DesignTokens.Layout.chipHeightDp)
                                .spec(id = if (listen) "listen.home.source" else "home.outputChip", radius = DesignTokens.Layout.dockBottomMarginDp, font = chipFontStyle)
                                .then(if (listen) Modifier.widthIn(min = DesignTokens.Layout.listenSourceMinWidthDp) else Modifier)
                                .clip(RoundedCornerShape(DesignTokens.Layout.dockBottomMarginDp))
                                .clickable(enabled = !(listen && listenContext is ListenContextAction.Random && randomContextBusy), onClick = chipClick)
                                .then(if (listen) Modifier else Modifier.semantics { contentDescription = "播放设备：$chipText" }),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (listen) SvgPathIcon(listenContext?.iconPath ?: LISTEN_ICON_SHUFFLE, palette.ink2, size = DesignTokens.Layout.gutterDp)
                            else OutputDeviceGlyph(kind = activeOutput.kind, tint = palette.ink2, iconSize = DesignTokens.Layout.deviceIconDp)
                            Spacer(Modifier.width(DesignTokens.Layout.trackCoverRadiusDp))
                            Text(
                                text = chipText,
                                color = palette.ink2,
                                style = chipNameStyle,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                            if (!listen) {
                                Spacer(Modifier.width(DesignTokens.Layout.spaceMdDp))
                                TfVectorIcon(icon = TfIcon.ChevronDown, tint = palette.ink3, size = DesignTokens.Layout.dockBottomMarginDp)
                            }
                        }
                    }

                    // 音箱有额外的唤醒和定时按钮，窄屏给设备名留出空间，操作区可横滑。
                    val foot = if (compactSpacing) Modifier else Modifier.offset(x = DesignTokens.Layout.nowBarCoverRadiusDp)
                    Row(
                        modifier = if (speakerSleep != null && track != null)
                            foot.weight(3f, fill = false).horizontalScroll(rememberScrollState()) else foot,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (isLocalOutput) {
                            Box(
                                modifier = Modifier
                                    .size(DesignTokens.Layout.chipHeightDp)
                                    .spec(id = "home.footButton", radius = DesignTokens.Layout.chipRadiusDp),
                                contentAlignment = Alignment.Center,
                            ) {
                                DeckFootIconButton(
                                    icon = TfIcon.Equalizer,
                                    label = "音效：$eqName",
                                    active = eqPreset != "flat",
                                    onClick = onOpenEqSheet,
                                )
                            }
                        } else {
                            // 音箱/电视：音量 + 唤醒小爱（对齐 Deck.tsx:86-87）
                            Box(
                                modifier = Modifier
                                    .size(DesignTokens.Layout.chipHeightDp)
                                    .spec(id = "home.footButton", radius = DesignTokens.Layout.chipRadiusDp),
                                contentAlignment = Alignment.Center,
                            ) {
                                DeckFootIconButton(
                                    icon = if (playback.volume <= 0.005f) TfIcon.Mute else TfIcon.Volume,
                                    label = "${activeOutput.name}音量 $volumePercent",
                                    active = false,
                                    onClick = {
                                        inlineVolumeLastTouch += 1
                                        inlineVolumeOpen = true
                                    },
                                )
                            }
                            if (isSpeakerOutput) {
                                DeckFootIconButton(
                                    icon = TfIcon.Wake,
                                    label = "${activeOutput.name}唤醒",
                                    active = false,
                                    onClick = onWakeSpeaker,
                                )
                            }
                        }
                        if (listen) SleepButton(null, timer, false, onOpenSwitchOutputSheet)
                        else if (speakerSleep != null) {
                            val actions = LocalTrackFerryActions.current
                            val reading = speakerSleep.reading
                            SleepButton(activeOutput.name, timer || reading.timer?.running == true,
                                reading.timer?.state == "failed" || reading.error != null) { actions?.openPlayerPanel(SheetRoute.Sleep) }
                        }
                        if (track != null) {
                            if (!listen) DeckFootIconButton(
                                icon = TfIcon.Cast,
                                label = "切换输出",
                                active = false,
                                onClick = onOpenSwitchOutputSheet,
                            )
                            if (isSpeakerOutput && canOpenFlow) {
                                DeckFootIconButton(
                                    icon = TfIcon.FlowRoute,
                                    label = "看它怎么走",
                                    active = false,
                                    onClick = onOpenFlowPage,
                                )
                            }
                            DeckFootCommentButton(
                                active = playback.showCommentBubbles && comments.isNotEmpty(),
                                talk = talk,
                                onRetry = onRetryComments,
                                onEmpty = { app?.playbackStore?.showSuccess(it) },
                                onToggleBubbles = onToggleCommentBubbles,
                                onOpenComments = { onOpenCommentsSheet(null) },
                            )
                        }
                        if (listen) Box(Modifier.spec("listen.home.history")) {
                            DeckFootHistoryButton(label = "最近播放", onClick = onOpenHistorySheet)
                        } else DeckFootHistoryButton(label = "点歌记录", onClick = onOpenHistorySheet)
                    }
                }
            }
        }

        // 2. 空态居中舞台（track == null，竖屏 1:1 对齐 home-night.png，平板宽屏横向舒展不挤出屏）
        if (track == null) {
            val hintStyle = TextStyle(
                fontSize = DesignTokens.TypeSize.body,
                fontWeight = FontWeight(400),
            )
            val titleStyle = TextStyle(
                fontSize = 38.sp,
                lineHeight = 43.5.sp,
                fontWeight = FontWeight(480),
            )
            val idleHintText = when (activeOutput.kind) {
                OutputKind.XiaoAi -> "对音箱说“小爱同学，播放晴天”"
                else -> "从曲库或搜索里选一首"
            }
            val idleTitleText = when (activeOutput.kind) {
                OutputKind.Local -> if (listen) "今天听点什么？" else "在本机上听"
                OutputKind.XiaoAi -> "说一声就来"
                OutputKind.Tv, OutputKind.Cast -> "在${activeOutput.name}上听"
            }
            if (isTabletWide || isShortWide) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .padding(horizontal = DesignTokens.Layout.space7xlDp + DesignTokens.Layout.spaceXlDp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center,
                ) {
                    BrandOnWater(
                        animate = tabActive,
                        modifier = Modifier
                            .size(DesignTokens.Layout.updateGateRingDp + DesignTokens.Layout.updateBadgeDp)
                            .raftBottom(onRaftBottom)
                            .spec(id = "home.cover", radius = DesignTokens.Layout.dockCapsulePaddingDp * 0),
                    )
                    Spacer(Modifier.width(DesignTokens.Layout.space7xlDp + DesignTokens.Layout.space2xlDp))
                    Column(horizontalAlignment = Alignment.Start) {
                        Box(
                            modifier = Modifier
                                .height(DesignTokens.Layout.controlSecondaryIconDp)
                                .spec(id = "home.hint", font = hintStyle),
                            contentAlignment = Alignment.CenterStart,
                        ) {
                            Text(text = idleHintText, color = palette.ink2, style = hintStyle)
                        }
                        Spacer(Modifier.height(DesignTokens.Layout.spaceSmDp))
                        Box(
                            modifier = Modifier
                                .height(DesignTokens.Layout.trackCoverSizeDp)
                                .spec(id = "home.title", font = titleStyle),
                            contentAlignment = Alignment.CenterStart,
                        ) {
                            Text(text = idleTitleText, color = palette.inkBright, style = titleStyle)
                        }
                        Spacer(Modifier.height(DesignTokens.Layout.gutterDp))
                        if (listen) {
                            val available = (library?.trackCount ?: library?.tracks?.size ?: 0) > 0
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(DesignTokens.Layout.spaceMdDp)) {
                                if (available) RandomPlay(app, true, idle = true)
                                else Text(if (library?.isSyncing == true) "正在读取曲库" else "曲库里还没有歌",
                                    color = palette.ink2, fontSize = DesignTokens.TypeSize.body)
                                Text(if (available) "去曲库" else "去搜索", color = palette.ink2, fontSize = DesignTokens.TypeSize.bodyLarge,
                                    modifier = Modifier.clickable(onClick = if (available) onOpenLibrary else onOpenSearch).padding(DesignTokens.Layout.spaceMdDp))
                            }
                        } else Text(
                            text = if (activeOutput.kind == OutputKind.XiaoAi) "看看都能怎么说" else "去找歌",
                            color = palette.ink2,
                            fontSize = DesignTokens.TypeSize.bodyLarge,
                            textDecoration = TextDecoration.Underline,
                            modifier = Modifier
                                .clickable(role = Role.Button, onClick = if (activeOutput.kind == OutputKind.XiaoAi) onOpenSay else onOpenSearch)
                                .padding(vertical = DesignTokens.Layout.dockCapsulePaddingDp),
                        )
                    }
                }
                Box(
                    modifier = Modifier.fillMaxWidth(),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(
                        modifier = Modifier
                            .widthIn(max = DesignTokens.Layout.updateGateMaxWidthDp + DesignTokens.Layout.dockHeightDp)
                            .fillMaxWidth(),
                    ) {
                        TransportAndFoot(horizontalPad = DesignTokens.Layout.gutterDp, compactSpacing = true)
                    }
                }
            } else {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    // 网页 `.scene` 顶上留 56，小鱼取 62vw 和 27svh 里小的；矮屏幕再小一号
                    val low = cfg.screenHeightDp <= 720
                    val pageHeight = cfg.screenHeightDp.dp - WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
                    val raft = minOf(cfg.screenWidthDp.dp * if (low) 0.50f else 0.62f, pageHeight * if (low) 0.20f else 0.27f)
                        .coerceAtMost(DesignTokens.Layout.raftDp)
                    Spacer(Modifier.height(DesignTokens.Layout.spaceMdDp))
                    BrandOnWater(
                        animate = tabActive,
                        modifier = Modifier
                            .size(raft)
                            .raftBottom(onRaftBottom)
                            .spec(id = "home.cover", radius = DesignTokens.Layout.dockCapsulePaddingDp * 0),
                    )
                    Spacer(Modifier.height(if (low) DesignTokens.Layout.space2xlDp else DesignTokens.Layout.chipRadiusDp))
                    Box(
                        modifier = Modifier
                            .height(DesignTokens.Layout.controlSecondaryIconDp)
                            .spec(id = "home.hint", font = hintStyle),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = idleHintText,
                            color = palette.ink2,
                            style = hintStyle,
                        )
                    }
                    Spacer(Modifier.height(DesignTokens.Layout.dockCapsulePaddingDp))
                    Box(
                        modifier = Modifier
                            .height(DesignTokens.Layout.trackCoverSizeDp)
                            .spec(id = "home.title", font = titleStyle),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = idleTitleText,
                            color = palette.inkBright,
                            style = titleStyle,
                        )
                    }
                    Spacer(Modifier.height(DesignTokens.Layout.space3xlDp))
                    if (listen) {
                        val available = (library?.trackCount ?: library?.tracks?.size ?: 0) > 0
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(DesignTokens.Layout.spaceMdDp)) {
                            if (available) RandomPlay(app, true, idle = true)
                            else Text(if (library?.isSyncing == true) "正在读取曲库" else "曲库里还没有歌",
                                color = palette.ink2, fontSize = DesignTokens.TypeSize.body)
                            Text(if (available) "去曲库" else "去搜索", color = palette.ink2, fontSize = DesignTokens.TypeSize.bodyLarge,
                                modifier = Modifier.clickable(onClick = if (available) onOpenLibrary else onOpenSearch).padding(DesignTokens.Layout.spaceMdDp))
                        }
                    } else Text(
                        text = if (activeOutput.kind == OutputKind.XiaoAi) "看看都能怎么说" else "去找歌",
                        color = palette.ink2,
                        fontSize = DesignTokens.TypeSize.bodyLarge,
                        textDecoration = TextDecoration.Underline,
                        modifier = Modifier
                            .clickable(role = Role.Button, onClick = if (activeOutput.kind == OutputKind.XiaoAi) onOpenSay else onOpenSearch)
                            .padding(vertical = DesignTokens.Layout.dockCapsulePaddingDp),
                    )
                }
                TransportAndFoot(horizontalPad = DesignTokens.Layout.gutterDp, compactSpacing = false)
            }
        } else {
            var showLyricPicker by remember(track.id) { mutableStateOf(false) }
            if (showLyricPicker) {
                LyricsPickerDialog(
                    app = app,
                    track = track,
                    onApplied = { app?.networkRepository?.replaceLyrics(track.id, it) },
                    onDismiss = { showLyricPicker = false },
                )
            }
            val localCopy = activeOutput.kind == OutputKind.Local &&
                app?.playbackController?.localCopy?.collectAsState()?.value == track.id
            @Composable
            fun currentQuality(): String {
                val remote = if (activeOutput.kind == OutputKind.XiaoAi)
                    app?.networkRepository?.liveState?.collectAsState()?.value?.onDeck(activeOutput.id) else null
                return track.playbackQuality(songTech, activeOutput.kind, remote, simulation, localCopy)
            }

            val isOnlineTrack = track.id.contains(':') || track.id.toLongOrNull() == null

            @Composable
            fun TrackMetaActionsRow(tight: Boolean) {
                val layout = DesignTokens.Layout
                // 来源、音质各自完整排版，整组按钮在剩余空间不足时一起换行。
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(if (tight) layout.spaceXlDp else layout.spaceSmDp),
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    val tech = songTech
                    val keyedFrom = if (isOnlineTrack) SourceCatalog.onlineFrom(track.id, track.sourceKey.takeIf { it != "library" && it != "online" }) else ""
                    val playedFrom = if (!isOnlineTrack) {
                        when (tech?.origin) {
                            "server" -> tech.brand.ifBlank { "server" }
                            "feiniu" -> "feiniu"
                            "folder" -> "folder"
                            else -> track.sourceKey.ifBlank { "library" }
                        }
                    } else {
                        // 按歌名找的还没找到时不写来源，免得先写错、过一会儿又变
                        tech?.source?.ifBlank { null } ?: keyedFrom
                    }
                    val resolvedUpstream = if (isOnlineTrack) {
                        SourceCatalog.resolveOrigin(tech?.upstream?.ifBlank { null } ?: track.origin)
                    } else null
                    val fromLabel = if (!isOnlineTrack) {
                        when (tech?.origin) {
                            "server", "feiniu", "folder" -> tech.originName.ifBlank { SourceCatalog.sourceDisplayName(playedFrom, null, sourceCatalog) }
                            else -> SourceCatalog.sourceDisplayName(playedFrom, null, sourceCatalog)
                        }
                    } else {
                        SourceCatalog.sourceDisplayName(playedFrom, resolvedUpstream, sourceCatalog)
                    }
                    val qualityText = currentQuality()
                    val isLosslessTier = !localCopy && !track.isWmaSource(tech) && (tech?.tier == "hires" || tech?.tier == "lossless")
                    if (playedFrom.isNotBlank() || qualityText.isNotBlank()) {
                        val style = TextStyle(
                            fontSize = DesignTokens.TypeSize.micro,
                            lineHeight = DesignTokens.TypeSize.microLineHeight,
                            fontWeight = FontWeight.Medium,
                        )
                        val radius = layout.space5xlDp / 2
                        val shape = RoundedCornerShape(radius)
                        FlowRow(
                            modifier = Modifier
                                .spec("home.quality", radius = radius, font = style)
                                .clip(shape)
                                .border(DesignTokens.Glass.borderWidth, palette.lineSoft, shape)
                                .clickable(role = Role.Button, onClick = onOpenQualitySheet)
                                .glass(palette, if (isLosslessTier) GlassLayer.Selected else GlassLayer.Control)
                                .padding(
                                    start = if (playedFrom.isBlank()) layout.spaceLgDp else layout.spaceSmDp,
                                    end = layout.spaceLgDp, top = layout.sheetHandleHeightDp, bottom = layout.sheetHandleHeightDp,
                                ),
                            horizontalArrangement = Arrangement.spacedBy(layout.space2xlDp),
                            verticalArrangement = Arrangement.spacedBy(layout.spaceXsDp),
                            itemVerticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (playedFrom.isNotBlank()) {
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(layout.spaceXsDp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    SourceBadgeIcon(
                                        source = playedFrom,
                                        origin = resolvedUpstream,
                                        brand = tech?.brand?.takeIf { it.isNotBlank() },
                                        size = layout.space3xlDp,
                                    )
                                    if (fromLabel.isNotBlank()) Text(fromLabel, color = palette.ink.copy(alpha = .84f), style = style)
                                }
                            }
                            if (qualityText.isNotBlank()) {
                                Text(
                                    text = qualityText, color = palette.ink, style = style, fontWeight = FontWeight.SemiBold,
                                    // 同行时分隔线在两项正中，换行到左端时落在胶囊外。
                                    modifier = if (playedFrom.isBlank()) Modifier else Modifier.drawBehind {
                                        val x = -layout.space2xlDp.toPx() / 2
                                        val inset = (size.height - layout.spaceXlDp.toPx()) / 2
                                        drawLine(palette.ink.copy(alpha = .24f), Offset(x, inset),
                                            Offset(x, size.height - inset), DesignTokens.Glass.borderWidth.toPx())
                                    },
                                )
                            }
                        }
                    }
                    Row(
                        modifier = Modifier.weight(1f, fill = false).spec("home.trackActions"),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(DesignTokens.Layout.folderTouchDp)
                                .clip(CircleShape)
                                .semantics { contentDescription = (if (track.isFavorite) "取消收藏" else "收藏") + track.title }
                                .clickable(role = Role.Button, onClick = onToggleFavorite),
                            contentAlignment = Alignment.Center,
                        ) {
                            TfVectorIcon(
                                icon = if (track.isFavorite) TfIcon.HeartFilled else TfIcon.HeartOutline,
                                tint = if (track.isFavorite) palette.heart else palette.ink2,
                                size = DesignTokens.Layout.chipRadiusDp,
                            )
                        }
                        Box(
                            modifier = Modifier
                                .size(DesignTokens.Layout.folderTouchDp)
                                .clip(CircleShape)
                                .semantics { contentDescription = "把${track.title}加入歌单" }
                                .clickable(role = Role.Button, onClick = onOpenAddToPlaylist),
                            contentAlignment = Alignment.Center,
                        ) {
                            TfVectorIcon(
                                icon = TfIcon.AddToPlaylist,
                                tint = palette.ink2,
                                size = DesignTokens.Layout.chipRadiusDp,
                            )
                        }
                        if (LocalMv.current.has(track)) {
                            if (tight) Spacer(Modifier.width(DesignTokens.Layout.dockCapsulePaddingDp))
                            MvTag(track, big = true)
                        }
                        if (lyrics.isEmpty()) {
                            Box(
                                modifier = Modifier.size(DesignTokens.Layout.folderTouchDp).clip(CircleShape)
                                    .semantics { contentDescription = "手动查找歌词" }
                                    .clickable(role = Role.Button) { showLyricPicker = true }
                                    .glass(palette, GlassLayer.Control),
                                contentAlignment = Alignment.Center,
                            ) {
                                TfVectorIcon(TfIcon.Search, palette.ink2, size = DesignTokens.Layout.folderToolbarRadiusDp)
                            }
                        }
                        // 对齐 Home.tsx:495 AcquireButton：在线歌曲且服务端已配置转存时展示「转存到曲库」下载键
                        if (isOnlineTrack && !listen && acquireReady) {
                            if (tight) Spacer(Modifier.width(DesignTokens.Layout.dockCapsulePaddingDp / 2))
                            Box(
                                modifier = Modifier
                                    .size(DesignTokens.Layout.sheetHandleWidthDp)
                                    .clip(CircleShape)
                                    .semantics { contentDescription = "把${track.title}转存到曲库" }
                                    .clickable(enabled = !acquireBusy, role = Role.Button) {
                                        val liveApp = app ?: return@clickable
                                        if (liveApp.switchingRepository.isSandboxMode()) {
                                            acquireDone = true
                                            liveApp.playbackStore.showSuccess("《${track.title}》已加入转存队列")
                                            return@clickable
                                        }
                                        acquireBusy = true
                                        liveApp.writeScope.launch {
                                            playbackResult { submitSingle(checkNotNull(transfers).session, AcquireSong(track, "online")) }
                                                .onSuccess { acquireDone = liveApp.singleReceipt(track.title, it, transfers) }
                                                .onFailure { if (transfers?.session?.current() == true) liveApp.playbackStore.setErrorMessage(it.message ?: "转存失败") }
                                            acquireBusy = false
                                        }
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                if (acquireBusy) PlaybackSpinner() else TfVectorIcon(
                                    icon = if (acquireDone) TfIcon.Check else TfIcon.Download,
                                    tint = if (acquireDone) palette.ok else palette.ink2,
                                    size = DesignTokens.Layout.chipRadiusDp,
                                )
                            }
                        }
                    }
                }
            }


            val songProgress: @Composable () -> Unit = {
                val at = position.value
                val estimated = activeOutput.kind == OutputKind.XiaoAi
                androidx.compose.runtime.key(track.id, activeOutput.id, playback.currentIndex) {
                    FishProgressBar(
                        positionMs = at.fallbackMs,
                        durationMs = playback.durationMs,
                        isPlaying = advancing,
                        isScrubbing = playback.isScrubbing,
                        isWaiting = playback.isBuffering,
                        blockedReason = seekReason,
                        onBeginScrub = onBeginScrub,
                        onUpdateScrub = onUpdateScrub,
                        onCommitScrub = onCommitScrub,
                        onCancelScrub = onCancelScrub,
                        clockAnchor = at.anchor,
                        overridePositionMs = at.previewMs,
                        estimated = estimated,
                        progressLabel = if (estimated) "音箱估算播放进度" else "播放进度",
                        modifier = Modifier.spec("home.progress"),
                    )
                }
            }

            var commentFocused by remember(track.id) { mutableStateOf(false) }
            val canSwipe = tabActive && !showLyricPicker && !playback.isScrubbing && !commentFocused

            @Composable
            fun StageBubbles(modifier: Modifier) {
                if (immersive || !playback.showCommentBubbles || comments.isEmpty()) return
                CommentBubblesOverlay(
                    trackKey = track.id,
                    comments = comments,
                    paused = !advancing || pager.moving,
                    onOpenAllComments = onOpenCommentsSheet,
                    onLitChanged = { commentFocused = it },
                    modifier = modifier,
                )
            }

            @Composable
            fun SongLyrics(forceStartAlign: Boolean = false) {
                LyricsStageArea(
                    trackKey = track.id,
                    lyrics = lyrics,
                    focus = focus,
                    position = position,
                    advancing = advancing && page == PlayerPage.Lyrics,
                    offsetMs = playback.lyricOffsetMs,
                    showTranslation = showTranslation,
                    fontSize = lyricFontSize,
                    performanceTier = performanceTier,
                    onSeekToLine = onSeekToLyric,
                    retry = if (lyricFailed) ({ app?.networkRepository?.retryLyrics(track.id) }) else null,
                    forceStartAlign = forceStartAlign,
                )
                // 气泡与歌词同属可拖动的歌词页，按在气泡上也能横滑，取消后保留原位置。
                if (!isTabletWide) StageBubbles(
                    if (isShortWide) Modifier.fillMaxSize() else Modifier.fillMaxSize()
                        .padding(top = DesignTokens.Layout.trackCoverRadiusDp, bottom = DesignTokens.Layout.searchBoxHeightDp),
                )
            }

            @Composable
            fun SongPages(forceStartAlign: Boolean = false) {
                PlayerLight(app, advancing && !showLyricPicker && !playback.isBuffering)
                PlayerPager(
                    state = pager, enabled = canSwipe,
                    modifier = Modifier.fillMaxSize().spec("home.pages"),
                ) { stage ->
                    when (stage) {
                        PlayerPage.Lyrics -> SongLyrics(forceStartAlign)
                        PlayerPage.Details -> PlayerDetails(
                            app, track, songTech, currentQuality(), activeOutput.name, playback.outputTargetId, talk, playback.showCommentBubbles, immersive,
                            toggleImmersive = {
                                immersive = !immersive
                                changePage(PlayerPage.Lyrics)
                            },
                            showLyrics = { changePage(PlayerPage.Lyrics) }, showCover = { changePage(PlayerPage.Cover) },
                            quality = onOpenQualitySheet, search = onOpenSearchQuery, openComments = onOpenCommentsSheet,
                            retry = onRetryComments, toggleBubbles = onToggleCommentBubbles,
                        )
                        PlayerPage.Cover -> {
                            Column(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .spec("home.largeCover")
                                    .clickable(
                                        interactionSource = remember { MutableInteractionSource() },
                                        indication = null,
                                        role = Role.Button,
                                        onClickLabel = "显示歌词",
                                        onClick = { changePage(PlayerPage.Lyrics) },
                                    ),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.Center,
                            ) {
                                CoverArtwork(
                                    artwork = track.artwork,
                                    size = DesignTokens.Layout.raftDp,
                                    cornerRadius = DesignTokens.Layout.chipRadiusDp,
                                    modifier = Modifier.weight(1f, fill = false)
                                        .widthIn(max = DesignTokens.Layout.raftDp)
                                        .aspectRatio(1f),
                                    hideArtwork = simulation.hideCover,
                                    coverUrl = track.coverUrl,
                                )
                                Spacer(Modifier.height(DesignTokens.Layout.gutterDp))
                                val curLine = lyrics.getOrNull(focus.value.index)?.text
                                    ?: if (lyrics.isEmpty()) "纯音乐 · 静心聆听" else track.title
                                Text(
                                    text = curLine,
                                    color = palette.ink,
                                    fontSize = DesignTokens.TypeSize.bodyLarge,
                                    lineHeight = DesignTokens.TypeSize.bodyLargeLineHeight,
                                    textAlign = TextAlign.Center,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }

            // 公共歌词右下角微调工具条
            @Composable
            fun LyricToolsAnchor(modifier: Modifier) {
                if (lyrics.isEmpty() || page != PlayerPage.Lyrics || pager.moving) return
                Box(modifier = modifier.zIndex(5f)) {
                    AnimatedContent(
                        targetState = showLyricTools,
                        transitionSpec = {
                            (fadeIn(tween(180)) + scaleIn(initialScale = 0.92f, animationSpec = tween(180))) togetherWith
                                (fadeOut(tween(140)) + scaleOut(targetScale = 0.94f, animationSpec = tween(140)))
                        },
                        label = "LyricInlineTools",
                    ) { expanded ->
                        if (expanded) {
                            val hasTranslation = remember(lyrics) { lyrics.any { !it.translation.isNullOrBlank() } }
                            LyricInlineToolsBar(
                                offsetMs = playback.lyricOffsetMs,
                                fontSize = lyricFontSize,
                                hasTranslation = hasTranslation,
                                timed = lyrics.any { it.startMs >= 0L },
                                saveFailed = offsetFailed,
                                showTranslation = showTranslation,
                                onToggleTranslation = onToggleTranslation,
                                onAdjustOffset = onAdjustLyricOffset,
                                onResetOffset = onResetLyricOffset,
                                onSelectFontSize = {
                                    lyricFontSize = it
                                    app?.preferences?.saveLyricFontSize(it.name)
                                },
                                onOpenSourcePicker = { showLyricPicker = true },
                                onClose = { showLyricTools = false },
                            )
                        } else {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(DesignTokens.Layout.dockCapsulePaddingDp),
                            ) {
                                if (lyricSource.isNotBlank() && (lyricSource != track.sourceKey || lyricChosen)) {
                                    val label = SourceCatalog.stopLabel(lyricSource, sourceCatalog).ifBlank { lyricSource }
                                    Text(
                                        text = "歌词来自 $label" + if (lyricChosen) " · 已指定" else "",
                                        color = if (lyricChosen) palette.actionInk() else palette.ink2,
                                        fontSize = DesignTokens.TypeSize.caption,
                                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f, fill = false)
                                            .clickable(role = Role.Button) { showLyricPicker = true }
                                            .glass(palette, GlassLayer.Notice, RoundedCornerShape(DesignTokens.Layout.spaceSmDp))
                                            .padding(vertical = DesignTokens.Layout.spaceMdDp),
                                    )
                                } else {
                                    Box(
                                        modifier = Modifier.size(DesignTokens.Layout.chipHeightDp).clip(CircleShape)
                                            .semantics { contentDescription = if (lyricChosen) "歌词已指定，切换来源" else "选择歌词来源" }
                                            .clickable(role = Role.Button) { showLyricPicker = true }
                                            .glass(palette, if (lyricChosen) GlassLayer.Selected else GlassLayer.Control),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        TfVectorIcon(TfIcon.Search, if (lyricChosen) palette.actionInk() else palette.ink2,
                                            size = DesignTokens.Layout.folderToolbarRadiusDp)
                                    }
                                }
                                Box(
                                    modifier = Modifier
                                        .size(DesignTokens.Layout.chipHeightDp)
                                        .clip(CircleShape)
                                        .semantics { contentDescription = "调整歌词" }
                                        .clickable(role = Role.Button) { showLyricTools = true }
                                        .glass(palette, if (playback.lyricOffsetMs != 0L) GlassLayer.Selected else GlassLayer.Control),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    TfVectorIcon(
                                        icon = TfIcon.LyricOffset,
                                        tint = if (playback.lyricOffsetMs != 0L) palette.actionInk() else palette.ink2,
                                        size = DesignTokens.Layout.deviceIconDp,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            @Composable
            fun StageFooter(modifier: Modifier) {
                val controls = page == PlayerPage.Lyrics && lyrics.isNotEmpty()
                Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.Bottom) {
                    Box(Modifier.weight(1f)) {
                        if (app != null && advancing && performanceTier != PerformanceTier.Low &&
                            playback.outputTargetId == "local" && activeOutput.kind == OutputKind.Local &&
                            !playback.isBuffering && !playback.isScrubbing && playback.pendingSeekTargetMs == null &&
                            page != PlayerPage.Details && !toolsVisible && !showLyricPicker && !pager.moving) {
                            val inset = if (controls) DesignTokens.Layout.spaceXlDp else DesignTokens.Layout.chipHeightDp
                            com.trackferry.nativeapp.stage.PlayerSpectrum(app.playbackStore, track, Modifier.padding(horizontal = inset))
                        }
                    }
                    LyricToolsAnchor(Modifier)
                }
            }

            val artistAlbumText = listOf(track.artist, track.album)
                .map { it.trim() }
                .filter { it.isNotBlank() }
                .joinToString("　")

            if (isTabletWide) {
                // 平板/宽屏 1:1 复刻 Web 双栏舞台：左大封面+真实水面倒影+热评气泡，右大标题+左对齐歌词+小鱼进度条+精炼播控
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .padding(
                            horizontal = DesignTokens.Layout.space7xlDp + DesignTokens.Layout.spaceXlDp,
                            vertical = DesignTokens.Layout.spaceMdDp,
                        ),
                    horizontalArrangement = Arrangement.spacedBy(DesignTokens.Layout.space7xlDp + DesignTokens.Layout.space2xlDp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    // 左栏：居中大封面 + 真实 AGSL 水面倒影 + 专属热评飘浮气泡（彻底不遮挡右栏歌词）
                    BoxWithConstraints(
                        modifier = Modifier
                            .weight(0.45f)
                            .fillMaxHeight(),
                        contentAlignment = Alignment.Center,
                    ) {
                        val paneH = maxHeight
                        val idealCover = minOf(maxWidth * 0.78f, paneH * 0.52f)
                            .coerceIn(DesignTokens.Layout.updateGateRingDp, DesignTokens.Layout.controlPlayMaxWidthDp)
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(top = DesignTokens.Layout.spaceXlDp),
                            contentAlignment = Alignment.TopCenter,
                        ) {
                            ReflectedPlayerCover(
                                animateReflection = advancing && performanceTier != PerformanceTier.Low,
                                artwork = track.artwork,
                                coverSize = idealCover,
                                cornerRadius = DesignTokens.Layout.space2xlDp,
                                hideArtwork = simulation.hideCover,
                                coverUrl = track.coverUrl,
                                modifier = Modifier
                                    .padding(top = ((paneH - idealCover * 1.72f) / 2f).coerceAtLeast(DesignTokens.Layout.spaceMdDp))
                                    .raftBottom(onRaftBottom, idealCover),
                            )
                        }
                        if (page == PlayerPage.Lyrics) StageBubbles(
                            Modifier.fillMaxSize().padding(vertical = DesignTokens.Layout.spaceXlDp)
                                .playerPageDrag(pager, canSwipe),
                        )
                    }

                    // 右栏：来源提示 + 大标题 + 音质收藏 + 左对齐歌词舞台 + 小鱼进度条 + 精炼播控
                    Column(
                        modifier = Modifier
                            .weight(0.55f)
                            .fillMaxHeight()
                            .padding(top = DesignTokens.Layout.spaceMdDp),
                    ) {
                        val stageOutputHint = when (activeOutput.kind) {
                            OutputKind.Local -> "在本机放"
                            OutputKind.XiaoAi -> "在 ${activeOutput.name} 放"
                            OutputKind.Tv, OutputKind.Cast -> "在 ${activeOutput.name} 上放"
                        }
                        Text(
                            text = stageOutputHint,
                            color = palette.ink3,
                            fontSize = DesignTokens.TypeSize.caption,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Spacer(Modifier.height(DesignTokens.Layout.spaceXsDp))
                        Text(
                            text = track.title,
                            modifier = Modifier.clickable(onClickLabel = "歌曲详情") { changePage(PlayerPage.Details) },
                            color = palette.inkBright,
                            fontSize = DesignTokens.TypeSize.displayLarge,
                            lineHeight = DesignTokens.TypeSize.displayLargeLineHeight,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = if (cfg.screenHeightDp < 720) 1 else 2, // 矮一点的平板把高度留给歌词
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (artistAlbumText.isNotBlank()) {
                            Spacer(Modifier.height(DesignTokens.Layout.spaceSmDp))
                            Text(
                                text = artistAlbumText,
                                color = palette.ink2,
                                fontSize = DesignTokens.TypeSize.bodyLarge,
                                lineHeight = DesignTokens.TypeSize.bodyLargeLineHeight,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Spacer(Modifier.height(DesignTokens.Layout.spaceLgDp))
                        TrackMetaActionsRow(tight = true)

                        Spacer(Modifier.height(DesignTokens.Layout.spaceXlDp))

                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f)
                                .testTag("home.lyricStage"),
                        ) {
                            SongPages(forceStartAlign = true)
                            StageFooter(Modifier.align(Alignment.BottomCenter))
                        }

                        Spacer(Modifier.height(DesignTokens.Layout.spaceMdDp))

                        songProgress()
                        Spacer(Modifier.height(DesignTokens.Layout.spaceXsDp))
                        TransportAndFoot(horizontalPad = DesignTokens.Layout.dockCapsulePaddingDp * 0, compactSpacing = true)
                    }
                }
            } else if (isShortWide) {
                // 手机横屏、矮窗口：左边歌名和歌词，右边进度和播控，播控与输出切换始终完整可点
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .padding(horizontal = DesignTokens.Layout.gutterDp),
                    horizontalArrangement = Arrangement.spacedBy(DesignTokens.Layout.space7xlDp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f).fillMaxHeight().padding(top = DesignTokens.Layout.spaceMdDp)) {
                        Text(
                            text = track.title,
                            modifier = Modifier.clickable(onClickLabel = "歌曲详情") { changePage(PlayerPage.Details) },
                            color = palette.inkBright,
                            fontSize = DesignTokens.TypeSize.titleHero,
                            lineHeight = DesignTokens.TypeSize.titleHeroLineHeight,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (artistAlbumText.isNotBlank()) {
                            Text(
                                text = artistAlbumText,
                                color = palette.ink2,
                                fontSize = DesignTokens.TypeSize.body,
                                lineHeight = DesignTokens.TypeSize.bodyLineHeight,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f)
                                .testTag("home.lyricStage"),
                        ) {
                            SongPages(forceStartAlign = true)
                            StageFooter(Modifier.align(Alignment.BottomCenter))
                        }
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        TrackMetaActionsRow(tight = true)
                        songProgress()
                        TransportAndFoot(horizontalPad = DesignTokens.Layout.dockCapsulePaddingDp * 0, compactSpacing = true)
                    }
                }
            } else {
                // 手机竖屏：像素级保持原样
                if (!immersive) {
                    Spacer(Modifier.height(DesignTokens.Layout.sheetHandleHeightDp))

                    // 2. 左上角 76dp 封面（带真实水面倒影）+ 右侧歌名/歌手/音质/收藏/加歌单
                    // 操作行向右借用外边距，歌名和歌手仍保留原来的右边距。
                    val actionInset = DesignTokens.Layout.spaceXlDp
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = DesignTokens.Layout.gutterDp, end = DesignTokens.Layout.gutterDp - actionInset),
                    ) {
                        ReflectedPlayerCover(
                            animateReflection = advancing && performanceTier != PerformanceTier.Low,
                            artwork = track.artwork,
                            coverSize = DesignTokens.Layout.playerCoverDp,
                            cornerRadius = DesignTokens.Layout.playerCoverRadiusDp,
                            hideArtwork = simulation.hideCover,
                            coverUrl = track.coverUrl,
                            modifier = Modifier.raftBottom(onRaftBottom, DesignTokens.Layout.playerCoverDp)
                                .semantics { contentDescription = "${track.title}封面" }
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null,
                                    role = Role.Button,
                                    onClickLabel = if (largeCoverMode) "显示歌词" else "放大封面",
                                    onClick = { changePage(if (largeCoverMode) PlayerPage.Lyrics else PlayerPage.Cover) },
                                ),
                        )

                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = DesignTokens.Layout.playerTitleStartPaddingDp, top = DesignTokens.Layout.dockCapsulePaddingDp / 2),
                        ) {
                            Text(
                                text = track.title,
                                color = palette.inkBright,
                                fontSize = DesignTokens.TypeSize.titleHero,
                                lineHeight = DesignTokens.TypeSize.titleHeroLineHeight,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(end = actionInset)
                                    .clickable(role = Role.Button, onClickLabel = "歌曲详情") { changePage(PlayerPage.Details) },
                            )
                            Spacer(Modifier.height(DesignTokens.Layout.dockCapsulePaddingDp))
                            Text(
                                text = artistAlbumText,
                                color = palette.ink2,
                                fontSize = DesignTokens.TypeSize.body,
                                lineHeight = DesignTokens.TypeSize.bodyLineHeight,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(end = actionInset),
                            )
                            Spacer(Modifier.height(DesignTokens.Layout.trackCoverRadiusDp))
                            TrackMetaActionsRow(tight = false)
                        }
                    }
                }

                // 3. 歌词与放大封面共用舞台，热评和歌词工具浮在歌词上方。
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = DesignTokens.Layout.gutterDp)
                        .weight(1f),
                ) {
                    SongPages()
                    StageFooter(Modifier.align(Alignment.BottomCenter))
                }

                // 4. 小鱼进度条（Canvas 绘制阶段直读时钟插值，零外层重组）
                Box(modifier = Modifier.padding(horizontal = DesignTokens.Layout.gutterDp)) {
                    songProgress()
                }
                Spacer(Modifier.height(DesignTokens.Layout.sheetHandleHeightDp))
                TransportAndFoot(horizontalPad = DesignTokens.Layout.gutterDp, compactSpacing = false)
            }
        }
    }
}

/**
 * 原地展开的悬浮歌词微工具条（1:1 复刻 `Lyrics.tsx:169-173` + `app.css:1123` `.lyric-tools`）：
 * 两个独立浅灰圆角胶囊组 `[ −0.1 秒 | 还原 / 提前 X.X 秒 | +0.1 秒 ]`、`[ 小 | 中 | 大 ]` + 最右侧独立无底 `✕`。
 */
@Composable
private fun LyricInlineToolsBar(
    offsetMs: Long,
    fontSize: LyricFontSize,
    timed: Boolean,
    saveFailed: Boolean,
    hasTranslation: Boolean = false,
    showTranslation: Boolean = true,
    onToggleTranslation: () -> Unit = {},
    onAdjustOffset: (Long) -> Unit,
    onResetOffset: () -> Unit,
    onSelectFontSize: (LyricFontSize) -> Unit,
    onOpenSourcePicker: () -> Unit = {},
    onClose: () -> Unit,
) {
    val palette = LocalPalette.current
    val offsetLabel = when {
        saveFailed -> "重试保存"
        offsetMs == 0L -> "还原"
        offsetMs > 0L -> "提前 ${String.format(Locale.US, "%.1f", offsetMs / 1000f)} 秒"
        else -> "延后 ${String.format(Locale.US, "%.1f", abs(offsetMs) / 1000f)} 秒"
    }
    // 窄屏和大字下整组横滑，收起键始终留在右边。
    val groupShape = RoundedCornerShape(DesignTokens.Layout.chipRadiusDp)
    Row(
        modifier = Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(DesignTokens.Layout.nowBarRadiusDp))
            .glass(palette, GlassLayer.Notice)
            .padding(DesignTokens.Layout.spaceXsDp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier = Modifier.weight(1f).horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(DesignTokens.Layout.spaceMdDp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (timed) Row(
                modifier = Modifier
                    .clip(groupShape)
                    .glass(palette, GlassLayer.Track)
                    .padding(DesignTokens.Layout.dockCapsulePaddingDp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                InlineToolChip(label = "−0.1 秒", active = false) { onAdjustOffset(-100L) }
                InlineToolChip(
                    label = offsetLabel,
                    active = false,
                    enabled = saveFailed || offsetMs != 0L,
                ) { if (saveFailed) onAdjustOffset(0L) else onResetOffset() }
                InlineToolChip(label = "+0.1 秒", active = false) { onAdjustOffset(100L) }
            }

            Row(
                modifier = Modifier
                    .clip(groupShape)
                    .glass(palette, GlassLayer.Track)
                    .padding(DesignTokens.Layout.dockCapsulePaddingDp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                LyricFontSize.entries.forEach { sz ->
                    InlineToolChip(
                        label = sz.label,
                        active = fontSize == sz,
                        horizontalPad = DesignTokens.Layout.playerCoverRadiusDp,
                    ) { onSelectFontSize(sz) }
                }
                if (hasTranslation) {
                    InlineToolChip(
                        label = "译",
                        active = showTranslation,
                        horizontalPad = DesignTokens.Layout.playerCoverRadiusDp,
                    ) { onToggleTranslation() }
                }
                InlineToolChip(
                    label = "源",
                    active = false,
                    horizontalPad = DesignTokens.Layout.playerCoverRadiusDp,
                ) { onOpenSourcePicker() }
            }
        }
        Box(
            modifier = Modifier
                .size(DesignTokens.Layout.chipHeightDp)
                .clip(CircleShape)
                .iconButton("收起歌词调整", onClick = onClose),
            contentAlignment = Alignment.Center,
        ) {
            TfVectorIcon(icon = TfIcon.Close, tint = palette.ink2, size = DesignTokens.Layout.dockBottomMarginDp)
        }
    }
}

@Composable
private fun InlineToolChip(
    label: String,
    active: Boolean,
    enabled: Boolean = true,
    horizontalPad: androidx.compose.ui.unit.Dp = DesignTokens.Layout.playerCoverRadiusDp,
    onClick: () -> Unit,
) {
    val palette = LocalPalette.current
    val chipDim = DesignTokens.Layout.chipHeightDp
    Box(
        modifier = Modifier
            .heightIn(min = chipDim)
            .widthIn(min = chipDim)
            .clip(CircleShape)
            .glass(palette, if (active) GlassLayer.Thumb else GlassLayer.Quiet)
            .semantics { if (active) selected = true }
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = horizontalPad),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = when {
                active -> palette.ink
                enabled -> palette.ink2
                else -> palette.ink3
            },
            fontSize = DesignTokens.TypeSize.caption,
            fontWeight = FontWeight.Normal,
            maxLines = 1,
        )
    }
}

private data class LyricFocus(val index: Int, val interlude: Boolean)

// 拖动与时钟校准都用最新的落点。仅跨行或进入、离开间奏时通知列表。
@Composable
private fun rememberLyricFocus(
    track: String?,
    lyrics: List<LyricLine>,
    offsetMs: Long,
    position: State<SongPosition>,
    active: Boolean,
): State<LyricFocus> {
    fun at(ms: Long): LyricFocus {
        val index = LyricsParser.findActiveLineIndex(lyrics, ms, offsetMs)
        return LyricFocus(index, LyricsParser.isInterlude(lyrics, index, ms, offsetMs))
    }
    val focus = remember(track, lyrics) {
        mutableStateOf(at(Snapshot.withoutReadObservation { position.value.now() }))
    }
    LaunchedEffect(focus, offsetMs, position, active) {
        if (!active || lyrics.isEmpty() || lyrics.first().startMs < 0L) return@LaunchedEffect
        snapshotFlow { position.value }.collectLatest { sample ->
            focus.value = at(sample.now())
            if (sample.previewMs == null && sample.anchor?.isPlaying == true) {
                while (true) {
                    delay(200L)
                    focus.value = at(sample.now())
                }
            }
        }
    }
    return focus
}

@Composable
private fun LyricsStageArea(
    retry: (() -> Unit)?,
    trackKey: String,
    lyrics: List<LyricLine>,
    focus: State<LyricFocus>,
    advancing: Boolean,
    position: State<SongPosition>,
    offsetMs: Long,
    showTranslation: Boolean,
    fontSize: LyricFontSize,
    performanceTier: PerformanceTier,
    onSeekToLine: (Long) -> Unit,
    forceStartAlign: Boolean = false,
) {
    val palette = LocalPalette.current
    val (activeIndex, inInterlude) = focus.value
    val highContrast = LocalHighContrast.current
    val listState = androidx.compose.runtime.key(trackKey) { rememberLazyListState() }
    val fling = rememberIosFlingBehavior()
    val isDragged by listState.interactionSource.collectIsDraggedAsState()
    var freeScroll by remember(trackKey) { mutableStateOf(false) }

    LaunchedEffect(trackKey, isDragged) {
        if (isDragged) {
            freeScroll = true
        } else if (freeScroll) {
            delay(4_000L)
            freeScroll = false
        }
    }

    val animateDots = advancing && android.animation.ValueAnimator.areAnimatorsEnabled()
    if (lyrics.isEmpty()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(top = 36.dp),
            verticalArrangement = Arrangement.Top,
        ) {
            if (retry != null) {
                Text("歌词没取到，点一下再试", color = palette.errorInk(), fontSize = DesignTokens.TypeSize.body,
                    modifier = Modifier.clickable(role = Role.Button, onClick = retry)
                        .glass(palette, GlassLayer.Warning, RoundedCornerShape(DesignTokens.Layout.spaceMdDp))
                        .padding(DesignTokens.Layout.spaceMdDp))
                return@Column
            }
            BreathingInterludeDots(animateDots)
            Spacer(Modifier.height(DesignTokens.Layout.dockBottomMarginDp))
            Text(
                text = if (LocalListening.current) "暂无歌词" else "纯音乐，请欣赏",
                color = palette.ink2,
                fontSize = DesignTokens.TypeSize.lyricIdle,
                fontWeight = FontWeight.Medium,
            )
        }
        return
    }

    val isPlainText = remember(lyrics) { lyrics.isNotEmpty() && lyrics.all { it.startMs < 0L } }

    BoxWithConstraints(Modifier.fillMaxSize().spec("home.lyrics")) {
    val wide = !forceStartAlign && maxWidth >= DesignTokens.Layout.controlPlayMaxWidthDp * 1.5f
    val align = if (wide) TextAlign.Center else TextAlign.Start
    val active = LocalTabActive.current
    LaunchedEffect(activeIndex, freeScroll, trackKey, lyrics, maxHeight, maxWidth, fontSize, showTranslation, inInterlude, active) {
        // 回到前奏时，第一句仍高亮，列表也要跟着回到第一句。
        val target = activeIndex.coerceAtLeast(0)
        if (!active || isPlainText || freeScroll || target !in lyrics.indices || constraints.maxHeight <= 0) return@LaunchedEffect
        withFrameNanos { }
        fun currentLine() = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.index == target }
        if (currentLine() == null) {
            listState.scrollToItem(target)
            withFrameNanos { }
        }
        val row = currentLine() ?: return@LaunchedEffect
        val layout = listState.layoutInfo
        val delta = row.offset + row.size / 2f - (layout.viewportStartOffset + layout.viewportEndOffset) / 2f
        if (abs(delta) > 1f) listState.animateScrollBy(delta, tween(320, easing = FastOutSlowInEasing))
    }
    LazyColumn(
        state = listState,
        flingBehavior = fling,
        contentPadding = if (isPlainText) PaddingValues(vertical = DesignTokens.Layout.dockBottomMarginDp)
            else PaddingValues(vertical = maxHeight / 2),
        verticalArrangement = Arrangement.spacedBy(DesignTokens.Layout.gutterDp),
        modifier = Modifier.fillMaxSize(),
    ) {
        keyedItemsIndexed(lyrics, prefix = "lyric", id = { it.startMs.toString() }) { idx, line ->
            val resolvedActive = activeIndex.coerceAtLeast(0)
            val distance = abs(idx - resolvedActive)
            val isActive = !isPlainText && (idx == activeIndex || (activeIndex == -1 && idx == 0))
            // 只用明度区分远近，滚动时不为每一行分配模糊图层。
            val lineAlpha = when {
                isActive -> 1f
                highContrast -> if (freeScroll || isPlainText) 1f else 0.84f
                isPlainText -> 0.90f
                freeScroll -> 0.86f
                distance == 1 -> 0.72f
                distance == 2 -> 0.54f
                else -> 0.38f
            }
            val smoothColor by animateColorAsState(
                targetValue = if (isActive) palette.inkBright else palette.ink,
                animationSpec = tween(durationMillis = 260),
                label = "LyricLineColor",
            )

            Column(
                horizontalAlignment = if (wide) Alignment.CenterHorizontally else Alignment.Start,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(DesignTokens.Layout.playerCoverRadiusDp))
                    .then(if (isActive) Modifier.spec("home.lyrics.active") else Modifier)
                    .then(if (line.startMs < 0L) Modifier else Modifier.clickable(
                        role = Role.Button, onClickLabel = "跳到这句",
                    ) {
                        freeScroll = false
                        onSeekToLine(line.startMs)
                    })
                    .padding(vertical = DesignTokens.Layout.space2xsDp),
            ) {
                if (isActive) {
                    KaraokeActiveLineText(
                        line = line,
                        align = align,
                        position = position,
                        offsetMs = offsetMs,
                        fontSize = fontSize,
                        everyFrame = line.words.isNotEmpty() || performanceTier != PerformanceTier.Low,
                    )
                } else {
                    Text(
                        text = line.text,
                        textAlign = align,
                        color = smoothColor.copy(alpha = lineAlpha),
                        fontSize = fontSize.idleSp.sp,
                        lineHeight = fontSize.lineHeightSp.sp,
                        fontWeight = FontWeight.Medium,
                    )
                }

                if (showTranslation && !line.translation.isNullOrBlank()) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = line.translation,
                        textAlign = align,
                        color = palette.ink2.copy(alpha = palette.ink2.alpha * lineAlpha),
                        fontSize = DesignTokens.TypeSize.body,
                        lineHeight = DesignTokens.TypeSize.bodyLineHeight,
                    )
                }

                // 曲中长间奏呼吸点紧贴当前行正下方渲染，不随列表滚动出屏
                if (isActive && (inInterlude || activeIndex < 0)) {
                    Spacer(Modifier.height(DesignTokens.Layout.dockBottomMarginDp))
                    BreathingInterludeDots(animateDots)
                }
            }
        }
    }
    }
}

/**
 * 正在唱的这一行：有逐字时间就跟着字走，没有就按这一句的时长匀速扫过。
 * 进度只触发这一行重绘，绝不连带重组外层 HomeScreen 或整个歌词 LazyColumn。
 */
@Composable
private fun KaraokeActiveLineText(
    line: LyricLine,
    align: TextAlign,
    position: State<SongPosition>,
    offsetMs: Long,
    fontSize: LyricFontSize,
    everyFrame: Boolean,
) {
    val palette = LocalPalette.current
    val tabActive = LocalTabActive.current
    val timing = position.value
    val clockAnchor = timing.anchor
    // 进度只在绘制阶段读：每帧刷新扫色，但整行不重组、不重排（以前 33ms 一次重组，高刷屏上会一格一格跳）
    val progress = remember(line) {
        mutableFloatStateOf(LyricsParser.lineProgress(line, timing.now(), offsetMs))
    }

    LaunchedEffect(line, timing, offsetMs, tabActive, everyFrame) {
        fun sample() {
            progress.floatValue = LyricsParser.lineProgress(line, timing.now(), offsetMs)
        }
        sample()
        if (timing.previewMs != null || clockAnchor == null || !tabActive || !clockAnchor.isPlaying) {
            return@LaunchedEffect
        }
        while (progress.floatValue < 1f) {
            // 前奏里还没开唱，不用每帧醒来；省电档的匀速扫过和网页一样每秒约 30 次
            val wait = line.startMs - offsetMs - timing.now()
            if (wait > 0L) delay(wait) else if (!everyFrame) delay(33L)
            withFrameNanos { sample() }
        }
    }

    val glowColor = if (palette.isDark) palette.stoneSoft.copy(alpha = 0.95f) else palette.stone
    var sweep by remember { mutableStateOf<Pair<TextLayoutResult, List<SweepRow>>?>(null) }
    Text(
        text = line.text,
        textAlign = align,
        style = TextStyle(
            color = palette.inkBright,
            fontSize = fontSize.activeSp.sp,
            lineHeight = fontSize.lineHeightSp.sp,
            fontWeight = FontWeight.Bold,
        ),
        onTextLayout = { sweep = it to sweepRows(it) },
        modifier = Modifier.drawWithContent {
            val (layout, rows) = sweep ?: return@drawWithContent drawContent()
            val soft = size.width * 0.045f
            val p = progress.floatValue
            drawSweep(layout, rows, p, palette.inkBright, glowColor, palette.ink2, behind = soft, ahead = soft)
        },
    )
}

@Composable
private fun BreathingInterludeDots(animate: Boolean) {
    val palette = LocalPalette.current
    // 只拿 State，点的明暗在绘制阶段算，呼吸时不重组
    val pulse = if (animate) rememberInfiniteTransition(label = "Interlude").animateFloat(
        initialValue = 0f,
        targetValue = 3f,
        animationSpec = infiniteRepeatable(
            animation = tween(1800, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "DotsPulse",
    ) else null
    Row(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        for (i in 0..2) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .drawBehind {
                        val d = abs((pulse?.value ?: 1f) - i)
                        val a = (1f - d.coerceAtMost(1f)) * 0.55f + 0.30f
                        drawCircle(color = palette.ink2.copy(alpha = a))
                    },
            )
        }
    }
}

@Composable
internal fun TransportIcon(playing: Boolean, tint: Color, size: Dp, modifier: Modifier = Modifier) {
    androidx.compose.animation.Crossfade(playing, modifier, animationSpec = tween(140), label = "PlayPause") { pause ->
        TfVectorIcon(if (pause) TfIcon.Pause else TfIcon.Play, tint, size = size)
    }
}

@Composable
private fun PlayPauseOrbButton(
    isPlaying: Boolean,
    isBuffering: Boolean,
    label: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val palette = LocalPalette.current
    val isWaiting = isBuffering && LocalTabActive.current
    // 1:1 对齐 ferry.css:116-183「液态水光环 + 柔光弥散 + 细水波纹 + 图标呼吸」
    // 三个动画只在取流等待时挂上：平时不挂，过渡就不再每帧要帧；值都在绘制阶段读，等待时也不重组
    val waitAnims = if (isWaiting && android.animation.ValueAnimator.areAnimatorsEnabled()) {
        val transition = rememberInfiniteTransition(label = "PlayRing")
        PlayRingAnims(
            sweepAngle = transition.animateFloat(
                initialValue = 0f,
                targetValue = 360f,
                animationSpec = infiniteRepeatable(
                    animation = tween(1350, easing = FastOutSlowInEasing),
                    repeatMode = RepeatMode.Restart,
                ),
                label = "RingRot",
            ),
            waterPulse = transition.animateFloat(
                initialValue = 0f,
                targetValue = 1f,
                animationSpec = infiniteRepeatable(
                    animation = tween(2200, easing = FastOutSlowInEasing),
                    repeatMode = RepeatMode.Restart,
                ),
                label = "WaterPulse",
            ),
            iconBreathe = transition.animateFloat(
                initialValue = 0f,
                targetValue = 1f,
                animationSpec = infiniteRepeatable(
                    animation = tween(1000, easing = FastOutSlowInEasing),
                    repeatMode = RepeatMode.Reverse,
                ),
                label = "IconBreathe",
            ),
        )
    } else {
        null
    }

    Box(
        modifier = Modifier
            .size(DesignTokens.Layout.controlMainIconDp + DesignTokens.Layout.gutterDp)
            .alpha(if (enabled) 1f else DISABLED_ALPHA)
            .then(if (isBuffering) Modifier.semantics { stateDescription = "正在缓冲" } else Modifier)
            .iconButton(label, enabled, onClick)
            .glass(palette, if (isBuffering) GlassLayer.Inset else GlassLayer.Thumb, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        if (isWaiting && waitAnims == null) {
            Box(Modifier.fillMaxSize().border(DesignTokens.Glass.borderWidth, palette.stone, CircleShape))
        }
        if (waitAnims != null) {
            val halo = remember(palette) {
                Brush.sweepGradient(
                    0.00f to Color.Transparent,
                    0.42f to Color.Transparent,
                    0.72f to palette.teal.copy(alpha = 0.34f),
                    0.94f to palette.stone.copy(alpha = 0.52f),
                    1.00f to Color.Transparent,
                )
            }
            val ring = remember(palette) {
                Brush.sweepGradient(
                    0.00f to Color.Transparent,
                    0.35f to Color.Transparent,
                    0.58f to palette.teal.copy(alpha = 0.28f),
                    0.78f to palette.teal.copy(alpha = 0.85f),
                    0.92f to palette.stone,
                    0.97f to palette.stoneSoft,
                    1.00f to Color.Transparent,
                )
            }
            Canvas(modifier = Modifier.fillMaxSize()) {
                val waterPulse = waitAnims.waterPulse.value
                val sweepAngle = waitAnims.sweepAngle.value
                val strokeW = (DesignTokens.Glass.borderWidth * 3.2f).toPx()
                val glowW = (DesignTokens.Glass.borderWidth * 7.5f).toPx()
                val inset = strokeW * 1.4f
                val arcSize = Size(size.width - inset * 2, size.height - inset * 2)
                val cx = size.width / 2f
                val cy = size.height / 2f

                // 1) 细水波脉冲向外扩散（ferry.css .ctl.ctl-main.is-waiting::after）
                val pulseScale = 0.96f + 0.46f * waterPulse
                val pulseAlpha = (0.55f * (1f - waterPulse)).coerceIn(0f, 1f)
                drawCircle(
                    color = palette.teal.copy(alpha = 0.38f * pulseAlpha),
                    radius = (size.minDimension * 0.46f) * pulseScale,
                    center = Offset(cx, cy),
                    style = Stroke(width = DesignTokens.Glass.borderWidth.toPx() * 1.3f),
                )

                // 2 & 3) 绕圆心整体旋转 360° 渐变光弧（sweepGradient 固定在画布坐标系，必须配合 rotate 才会真正流转）
                rotate(degrees = sweepAngle, pivot = Offset(cx, cy)) {
                    // 外层柔和弥散光晕（ferry.css .ctl-halo::after）
                    drawArc(
                        brush = halo,
                        startAngle = 0f,
                        sweepAngle = 360f,
                        useCenter = false,
                        topLeft = Offset(inset, inset),
                        size = arcSize,
                        style = Stroke(width = glowW, cap = StrokeCap.Round),
                    )

                    // 主体液态光弧：渐隐长尾 → 冰青 → 琥珀金 → 暖白光头（ferry.css .ctl-halo::before）
                    drawArc(
                        brush = ring,
                        startAngle = 0f,
                        sweepAngle = 360f,
                        useCenter = false,
                        topLeft = Offset(inset, inset),
                        size = arcSize,
                        style = Stroke(width = strokeW, cap = StrokeCap.Round),
                    )
                }
            }
        }
        TransportIcon(
            playing = isPlaying,
            tint = palette.inkBright,
            size = DesignTokens.Layout.controlMainGlyphDp,
            modifier = Modifier.graphicsLayer {
                val breathe = waitAnims?.iconBreathe?.value
                val iconScale = if (breathe != null) 1f - 0.06f * breathe else 1f
                scaleX = iconScale
                scaleY = iconScale
                alpha = if (breathe != null) 0.82f - 0.34f * breathe else 1f
            },
        )
    }
}

/**
 * 没放歌时浮在水上的主题形象，同网页 `Fish` 的 water：身子往下沉一截，框的底边就是水线，下面是淡淡的倒影。
 * 倒影画在框外，不占地方；跟着换格一起重画，自己不加动画。
 */
@Composable
internal fun BrandOnWater(
    animate: Boolean,
    modifier: Modifier = Modifier,
    description: String = "在本机上听",
) {
    val painter = com.trackferry.nativeapp.core.rememberBrandHeroPainter(animate = animate)
    Spacer(
        modifier
            .semantics { contentDescription = description; role = Role.Image }
            .drawBehind {
                val sunk = size.height * 0.13f
                clipRect(top = 0f, bottom = size.height * 1.5f) {
                    withTransform({ scale(1f, -1f, Offset(0f, size.height)) }) {
                        translate(top = sunk) { with(painter) { draw(size, alpha = 0.2f) } }
                    }
                    translate(top = sunk) { with(painter) { draw(size) } }
                }
            },
    )
}

/** 报告封面底边在屏幕里的位置；[height] 是封面本身的高，倒影不算。离开这个布局时收回。 */
@Composable
private fun Modifier.raftBottom(report: (Float?) -> Unit, height: Dp? = null): Modifier {
    val latest by rememberUpdatedState(report)
    val px = with(LocalDensity.current) { height?.toPx() }
    DisposableEffect(Unit) { onDispose { latest(null) } }
    return onGloballyPositioned { latest(it.positionInRoot().y + (px ?: it.size.height.toFloat())) }
}

private const val DISABLED_ALPHA = 0.5f

/** 主播放键之外保留轻量圆形操作面，热区和读屏名称不随按压变化。 */
@Composable
private fun Modifier.deckButton(label: String, enabled: Boolean = true, onClick: () -> Unit): Modifier = this
    .alpha(if (enabled) 1f else DISABLED_ALPHA)
    .clip(CircleShape)
    .iconButton(label, enabled, onClick)
    .glass(LocalPalette.current, if (enabled) GlassLayer.Inset else GlassLayer.Quiet)

private class PlayRingAnims(
    val sweepAngle: State<Float>,
    val waterPulse: State<Float>,
    val iconBreathe: State<Float>,
)

@Composable
internal fun MiniWaveBars(isPlaying: Boolean, tint: Color) {
    // 暂停时不挂动画，过渡就停帧；播放时值只在下面的 Canvas 里读
    val bars = if (isPlaying && LocalTabActive.current) {
        val transition = rememberInfiniteTransition(label = "MiniWave")
        listOf(
            transition.animateFloat(
                initialValue = 0.35f,
                targetValue = 1f,
                animationSpec = infiniteRepeatable(tween(460), RepeatMode.Reverse),
                label = "w1",
            ),
            transition.animateFloat(
                initialValue = 0.85f,
                targetValue = 0.25f,
                animationSpec = infiniteRepeatable(tween(580), RepeatMode.Reverse),
                label = "w2",
            ),
            transition.animateFloat(
                initialValue = 0.45f,
                targetValue = 0.95f,
                animationSpec = infiniteRepeatable(tween(510), RepeatMode.Reverse),
                label = "w3",
            ),
        )
    } else {
        null
    }
    Canvas(modifier = Modifier.size(width = 14.dp, height = 13.dp)) {
        val bw = 2.2.dp.toPx()
        val gap = 2.4.dp.toPx()
        repeat(3) { i ->
            val f = bars?.get(i)?.value ?: when (i) {
                0 -> 0.85f
                1 -> 0.45f
                else -> 0.30f
            }
            val h = size.height * f
            val x = i * (bw + gap)
            drawLine(
                color = tint,
                start = Offset(x + bw / 2f, size.height),
                end = Offset(x + bw / 2f, size.height - h),
                strokeWidth = bw,
                cap = StrokeCap.Round,
            )
        }
    }
}

@Composable
internal fun SleepButton(speaker: String?, active: Boolean, failed: Boolean, open: () -> Unit) {
    val palette = LocalPalette.current
    val label = speaker?.let { "$it 睡眠定时" } ?: "睡眠定时"
    Box(Modifier.size(DesignTokens.Layout.chipHeightDp)
        .spec(if (speaker == null) "listen.home.timer" else "speaker.sleep-timer.open")
        .semantics { contentDescription = when {
            failed -> "$label，未确认"
            active -> "$label，已开启"
            else -> label
        } }
        .clip(CircleShape).clickable(role = Role.Button, onClick = open), contentAlignment = Alignment.Center) {
        SvgPathIcon("M20.5 14.8A9 9 0 0 1 9.2 3.5a9 9 0 1 0 11.3 11.3ZM15 5h5l-5 5h5",
            if (failed) palette.errorInk() else if (active) palette.stone else palette.ink2, size = DesignTokens.Layout.chipRadiusDp)
    }
}

@Composable
private fun DeckFootIconButton(
    icon: TfIcon,
    label: String,
    active: Boolean,
    onClick: () -> Unit,
) {
    val palette = LocalPalette.current
    Box(
        modifier = Modifier
            .size(DesignTokens.Layout.chipHeightDp)
            .clip(CircleShape)
            .semantics { contentDescription = label }
            .clickable(role = Role.Button, onClick = onClick)
            .glass(palette, if (active) GlassLayer.Selected else GlassLayer.Quiet),
        contentAlignment = Alignment.Center,
    ) {
        TfVectorIcon(
            icon = icon,
            tint = if (active) palette.stone else palette.ink2,
            size = DesignTokens.Layout.chipRadiusDp,
            strokeWidthDp = 1.65.dp,
        )
    }
}

/**
 * 底栏热评开关按钮（对齐 `comments.css:39 .foot-talk.on`）：
 * - 有热评且开启时图标激活高亮 + 轻柔圆形底；
 * - 单击切换热评气泡显示/隐藏，长按总能打开抽屉，读取失败时点击重试。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun DeckFootCommentButton(
    active: Boolean,
    talk: TalkUiState,
    onRetry: () -> Unit,
    onEmpty: (String) -> Unit,
    onToggleBubbles: () -> Unit,
    onOpenComments: () -> Unit,
) {
    val palette = LocalPalette.current
    val ready = talk.status == TalkLoadStatus.Ready && talk.items.isNotEmpty()
    val loading = talk.status == TalkLoadStatus.Loading
    val failed = talk.status == TalkLoadStatus.Failed
    val label = when {
        loading -> "热评加载中"
        failed -> "热评没取到，点一下再试"
        !ready -> if (talk.off) "热评已在设置中关闭" else "这首歌暂无热评"
        active -> "收起热评气泡"
        else -> "飘出热评气泡"
    }
    Box(
        modifier = Modifier
            .size(DesignTokens.Layout.chipHeightDp)
            .clip(CircleShape)
            .glass(palette, if (active) GlassLayer.Selected else GlassLayer.Quiet)
            .alpha(if (ready || failed) 1f else 0.45f)
            .semantics { contentDescription = label }
            .combinedClickable(
                role = Role.Button,
                onClick = {
                    when {
                        loading -> Unit
                        ready -> onToggleBubbles()
                        failed -> onRetry()
                        else -> onEmpty(label)
                    }
                },
                onLongClick = onOpenComments,
            ),
        contentAlignment = Alignment.Center,
    ) {
        if (loading) PlaybackSpinner() else TfVectorIcon(
            icon = TfIcon.Comment,
            tint = if (active) palette.ink else palette.ink2,
            size = DesignTokens.Layout.chipRadiusDp,
            strokeWidthDp = 1.65.dp,
        )
    }
}

/**
 * `.deck-foot` 最右侧「点歌记录」时钟回溯图标（严格对齐 PWA 截图右下角图标）。
 */
@Composable
private fun DeckFootHistoryButton(
    label: String,
    onClick: () -> Unit,
) {
    val palette = LocalPalette.current
    Box(
        modifier = Modifier
            .size(DesignTokens.Layout.chipHeightDp)
            .clip(CircleShape)
            .semantics { contentDescription = label }
            .clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        SvgPathIcon(
            "M12 7.5V12l3 2M4.6 9.5A8 8 0 1 1 4 12M4 5.5v4.2h4.2",
            tint = palette.ink2,
            size = DesignTokens.Layout.chipRadiusDp,
        )
    }
}
