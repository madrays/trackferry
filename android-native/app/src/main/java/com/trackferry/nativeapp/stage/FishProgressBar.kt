package com.trackferry.nativeapp.stage

import android.animation.ValueAnimator
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitHorizontalTouchSlopOrCancellation
import androidx.compose.foundation.gestures.horizontalDrag
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.LongState
import androidx.compose.ui.semantics.disabled
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.trackferry.nativeapp.core.rememberBrandHeroPainter
import com.trackferry.nativeapp.core.BrandCatalog
import com.trackferry.nativeapp.design.DesignTokens
import com.trackferry.nativeapp.design.LocalPalette
import com.trackferry.nativeapp.player.PlaybackClock
import com.trackferry.nativeapp.ui.LocalTabActive
import kotlinx.coroutines.delay
import kotlin.math.PI
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * 小鱼进度条：
 * - 左右 36dp 等宽数字时间（13sp, tnum），左侧时间仅整秒变化时独立更新，不触发外层重组；
 * - 中间 3dp 细轨道 + 青→蜜桃渐变已播条；
 * - 进度点上是正版 `fish_atlas.webp` 精灵图，复刻 `Fish.tsx` 的竖向切片水纱摆尾算法；
 * - 进度与游动全部在 Canvas 绘制阶段按帧计算，静止或后台 Tab 彻底停帧（0 耗电 0 重组）。
 */
@Composable
fun FishProgressBar(
    positionMs: Long,
    durationMs: Long,
    isPlaying: Boolean,
    isScrubbing: Boolean,
    onBeginScrub: (Long) -> Unit,
    onUpdateScrub: (Long) -> Unit,
    onCommitScrub: (Long) -> Unit,
    modifier: Modifier = Modifier,
    clockAnchor: PlaybackClock? = null,
    overridePositionMs: Long? = null,
    estimated: Boolean = false,
    isWaiting: Boolean = false,
    blockedReason: String? = null,
    bufferedMs: Long = 0L,
    progressLabel: String? = null,
    compactHeight: Boolean = false,
    textShadow: Shadow? = null,
    onCancelScrub: () -> Unit = {},
) {
    val palette = LocalPalette.current
    val context = LocalContext.current
    val tabActive = LocalTabActive.current

    val brand by BrandCatalog.state.collectAsState()
    val motion = tabActive && ValueAnimator.areAnimatorsEnabled()
    val running = motion && (isPlaying || isScrubbing || isWaiting)
    val fishAtlas = if (brand.isSwim) remember(context, brand.activeSpec.atlasRes) { BrandCatalog.atlas(context, brand.activeSpec.atlasRes) } else null
    val brandHero = if (!brand.isSwim) rememberBrandHeroPainter(animate = running) else null

    var phase by remember { mutableFloatStateOf(0f) }
    var shimmerFrac by remember { mutableFloatStateOf(0f) }
    var hint by remember(blockedReason) { mutableIntStateOf(0) }
    LaunchedEffect(hint) {
        if (hint > 0) {
            kotlinx.coroutines.delay(2_200L)
            hint = 0
        }
    }
    var trackWidthPx by remember { mutableIntStateOf(1) }
    val progressBrush = remember(palette, trackWidthPx) {
        Brush.horizontalGradient(listOf(palette.teal, palette.peach), endX = trackWidthPx.toFloat())
    }
    val shimmerBrush = remember(palette, trackWidthPx, isWaiting) {
        if (!isWaiting) null else Brush.horizontalGradient(
            0.00f to Color.Transparent,
            0.45f to palette.teal.copy(alpha = 0.42f),
            0.72f to palette.stone.copy(alpha = 0.52f),
            1.00f to Color.Transparent,
            endX = trackWidthPx * 0.38f,
        )
    }
    val begin by rememberUpdatedState(onBeginScrub)
    val update by rememberUpdatedState(onUpdateScrub)
    val commit by rememberUpdatedState(onCommitScrub)
    val cancelScrub by rememberUpdatedState(onCancelScrub)
    val elapsed = rememberElapsedSeconds(positionMs, clockAnchor, overridePositionMs, tabActive, isPlaying)

    // 仅在前台可见、开启动效且正在播放/拖动/取流缓冲时驱动 60/120fps 绘制阶段插值；暂停/后台/关动效立即停帧
    LaunchedEffect(running, isScrubbing, isWaiting) {
        if (!running) return@LaunchedEffect
        var lastNanos = 0L
        while (true) {
            withFrameNanos { now ->
                if (lastNanos != 0L) {
                    val dt = ((now - lastNanos) / 1_000_000_000f).coerceIn(0f, 0.05f)
                    val speed = if (isScrubbing) 4.2f else 2.1f
                    phase = (phase + dt * speed) % (2f * PI.toFloat())
                    if (isWaiting) {
                        shimmerFrac = (shimmerFrac + dt / 1.75f) % 1f
                    }
                }
                lastNanos = now
            }
        }
    }

    val safeDuration = durationMs.coerceAtLeast(1L)
    val trackHeight = if (compactHeight) DesignTokens.Layout.folderRowIconDp else DesignTokens.Layout.folderGlyphLargeDp
    val semanticsModifier = if (progressLabel != null) {
        Modifier.clearAndSetSemantics {
            val currentMs = overridePositionMs ?: when {
                clockAnchor == null -> positionMs
                isPlaying -> elapsed.longValue * 1000L
                else -> clockAnchor.positionAt(System.currentTimeMillis())
            }
            val currentFrac = if (durationMs > 0L) (currentMs.toFloat() / safeDuration).coerceIn(0f, 1f) else 0f
            contentDescription = progressLabel
            val time = if (durationMs > 0L) {
                "${formatDuration(currentMs)}，共 ${formatDuration(durationMs)}"
            } else {
                formatDuration(currentMs)
            }
            stateDescription = if (blockedReason == null) time else "$time，$blockedReason"
            progressBarRangeInfo = ProgressBarRangeInfo(currentFrac, 0f..1f)
            if (blockedReason != null || durationMs <= 0L) {
                disabled()
            } else {
                setProgress {
                    commit((it.coerceIn(0f, 1f) * durationMs).toLong())
                    true
                }
            }
        }
    } else Modifier

    Row(
        modifier = modifier.fillMaxWidth().then(semanticsModifier),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        FishElapsedTimeText(
            elapsed = elapsed,
            estimated = estimated,
            textShadow = textShadow,
        )

        Box(
            modifier = Modifier
                .weight(1f)
                .height(trackHeight)
                .onSizeChanged { trackWidthPx = it.width.coerceAtLeast(1) }
                .pointerInput(durationMs, blockedReason, tabActive) {
                    if (!tabActive) return@pointerInput
                    if (blockedReason != null) {
                        detectTapGestures(onPress = { hint++ })
                        return@pointerInput
                    }
                    detectTapGestures { offset ->
                        if (durationMs <= 0L) return@detectTapGestures
                        val ratio = (offset.x / trackWidthPx.toFloat()).coerceIn(0f, 1f)
                        commit((ratio * durationMs).toLong())
                    }
                }
                .pointerInput(durationMs, blockedReason, tabActive) {
                    if (!tabActive) return@pointerInput
                    if (blockedReason != null || durationMs <= 0L) return@pointerInput
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        val first = awaitHorizontalTouchSlopOrCancellation(down.id) { change, _ -> change.consume() }
                            ?: return@awaitEachGesture
                        val width = size.width.coerceAtLeast(1).toFloat()
                        val height = size.height.coerceAtLeast(1).toFloat()
                        var x = down.position.x
                        var finger = x
                        // 只缩放新移动的距离。竖直移开或回到轨道时，已选的时间不变。
                        fun move(position: Offset): Long {
                            val distance = kotlin.math.abs(position.y - height / 2) / height
                            val speed = 1f / (1f + (distance - 0.5f).coerceAtLeast(0f) * 3f).coerceAtMost(16f)
                            x = (x + (position.x - finger) * speed).coerceIn(0f, width)
                            finger = position.x
                            return (x / width * durationMs).toLong()
                        }
                        var last = move(first.position)
                        begin(last)
                        var finished = false
                        try {
                            finished = horizontalDrag(first.id) { change ->
                                change.consume()
                                last = move(change.position)
                                update(last)
                            }
                        } finally {
                            if (finished) commit(last) else cancelScrub()
                        }
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            if (hint > 0 && blockedReason != null) {
                Text(blockedReason, color = palette.ink, fontSize = DesignTokens.TypeSize.micro, textAlign = TextAlign.Center)
            } else Canvas(modifier = Modifier.fillMaxWidth().height(trackHeight)) {
                val curPhase = if (motion) phase else 0f
                // 系统关动画时仍跟着整秒刷新进度，不为摆尾请求帧。
                val livePosMs = overridePositionMs ?: when {
                    clockAnchor == null -> positionMs
                    !motion && isPlaying -> elapsed.longValue * 1000L
                    else -> clockAnchor.positionAt(System.currentTimeMillis())
                }
                val fraction = if (durationMs > 0L) (livePosMs.toFloat() / safeDuration.toFloat()).coerceIn(0f, 1f) else 0f
                val trackH = 3.dp.toPx()
                val cy = size.height / 2f
                val corner = CornerRadius(trackH / 2f, trackH / 2f)

                // 未播底轨
                drawRoundRect(
                    color = palette.line,
                    topLeft = Offset(0f, cy - trackH / 2f),
                    size = Size(size.width, trackH),
                    cornerRadius = corner,
                )

                // 已缓冲条
                if (bufferedMs > 0L && durationMs > 0L) {
                    val bufW = (size.width * (bufferedMs.toFloat() / safeDuration.toFloat()).coerceIn(0f, 1f))
                        .coerceIn(0f, size.width)
                    if (bufW > 1f) {
                        drawRoundRect(
                            color = palette.teal.copy(alpha = if (palette.isDark) 0.28f else 0.24f),
                            topLeft = Offset(0f, cy - trackH / 2f),
                            size = Size(bufW, trackH),
                            cornerRadius = corner,
                        )
                    }
                }

                // 已播渐变条（青 → 蜜桃）
                val activeW = (size.width * fraction).coerceIn(0f, size.width)
                if (activeW > 1f) {
                    drawRoundRect(
                        brush = progressBrush,
                        topLeft = Offset(0f, cy - trackH / 2f),
                        size = Size(activeW, trackH),
                        cornerRadius = corner,
                    )
                }

                // 取流等待态：水下微光柔和掠过整条轨道（1:1 复刻 ferry.css:186-206 .swim-shimmer）
                if (motion && shimmerBrush != null && size.width > 1f) {
                    val bandW = size.width * 0.38f
                    val startX = -bandW + (size.width + bandW * 2f) * shimmerFrac
                    val clampedLeft = startX.coerceIn(0f, size.width)
                    val clampedRight = (startX + bandW).coerceIn(0f, size.width)
                    if (clampedRight > clampedLeft) {
                        translate(left = startX) {
                            drawRoundRect(
                                brush = shimmerBrush,
                                topLeft = Offset(clampedLeft - startX, cy - trackH / 2f),
                                size = Size(clampedRight - clampedLeft, trackH),
                                cornerRadius = corner,
                            )
                        }
                    }
                }

                // 进度点形象：默认锦鲤沿用切片摆尾动画；其余预设按四格播放，自定义保持整图
                val atlas = fishAtlas
                val hero = brandHero
                if (hero != null) {
                    val baseSize = DesignTokens.Layout.space6xlDp.toPx()
                    val isPulse = brand.preset != "custom" && brand.activeSpec.motion == "pulse"
                    val scale = if (isPulse && running) 1f + sin(curPhase) * 0.06f else 1f
                    val drawSize = (baseSize * scale).roundToInt().coerceAtLeast(1)
                    val bobPx = if (running) sin(curPhase) * DesignTokens.Layout.space2xsDp.toPx() else 0f
                    val left = (activeW - drawSize * 0.5f).coerceIn(-drawSize * 0.15f, (size.width - drawSize * 0.85f).coerceAtLeast(-drawSize * 0.15f))
                    val top = cy - drawSize * 0.5f + bobPx
                    translate(left, top) { with(hero) { draw(Size(drawSize.toFloat(), drawSize.toFloat())) } }
                } else if (atlas != null) {
                    val fishSizePx = 30.dp.toPx()
                    val cellW = atlas.width / 2
                    val cellH = atlas.height / 2
                    // 拖动时切换到 dart 帧（左下），播放用 idle（左上）
                    val cellCol = 0
                    val cellRow = if (motion && isScrubbing) 1 else 0
                    val srcBaseX = cellCol * cellW
                    val srcBaseY = cellRow * cellH

                    val fishLeft = (activeW - fishSizePx * 0.62f).coerceIn(-fishSizePx * 0.25f, (size.width - fishSizePx * 0.75f).coerceAtLeast(-fishSizePx * 0.25f))
                    val fishTop = cy - fishSizePx * 0.52f
                    val strips = 22
                    val amp = if (isScrubbing) 0.045f else if (isPlaying) 0.032f else 0.015f

                    for (i in 0 until strips) {
                        val a = (i * fishSizePx / strips).roundToInt()
                        val b = ((i + 1) * fishSizePx / strips).roundToInt()
                        val back = 1f - i.toFloat() / (strips - 1).toFloat()
                        val yWave = amp * fishSizePx * back.pow(1.7f) * sin(curPhase - back * 3.6f)
                        val srcX = srcBaseX + (i * cellW / strips)
                        val srcW = ((i + 1) * cellW / strips - (i * cellW / strips)).coerceAtLeast(1)

                        drawImage(
                            image = atlas,
                            srcOffset = IntOffset(srcX, srcBaseY),
                            srcSize = IntSize(srcW, cellH),
                            dstOffset = IntOffset((fishLeft + a).roundToInt(), (fishTop + yWave).roundToInt()),
                            dstSize = IntSize((b - a).coerceAtLeast(1), fishSizePx.roundToInt()),
                        )
                    }
                } else {
                    drawCircle(
                        color = palette.peach,
                        radius = 5.dp.toPx(),
                        center = Offset(activeW, cy),
                    )
                }
            }
        }

        Text(
            text = remember(durationMs) { if (durationMs > 0L) formatDuration(safeDuration) else "–:––" },
            maxLines = 1,
            color = palette.ink2,
            style = TextStyle(
                fontSize = DesignTokens.TypeSize.caption,
                lineHeight = DesignTokens.TypeSize.captionLineHeight,
                fontFeatureSettings = "tnum",
                shadow = textShadow,
            ),
            textAlign = TextAlign.End,
            modifier = Modifier.widthIn(min = DesignTokens.Layout.sheetHandleWidthDp),
        )
    }
}

fun formatDuration(ms: Long): String {
    val totalSec = (ms / 1000L).coerceAtLeast(0L)
    val min = totalSec / 60L
    val sec = totalSec % 60L
    return "%d:%02d".format(min, sec)
}

@Composable
private fun rememberElapsedSeconds(
    fallbackPositionMs: Long,
    clockAnchor: PlaybackClock?,
    overridePositionMs: Long?,
    tabActive: Boolean,
    isPlaying: Boolean,
): LongState {
    if (!tabActive || !isPlaying || overridePositionMs != null || clockAnchor?.isPlaying != true) {
        val ms = overridePositionMs ?: clockAnchor?.positionAt(System.currentTimeMillis()) ?: fallbackPositionMs
        val seconds = (ms / 1000L).coerceAtLeast(0L)
        return remember(seconds) { mutableLongStateOf(seconds) }
    }
    val elapsed = remember(clockAnchor) {
        mutableLongStateOf(clockAnchor.positionAt(System.currentTimeMillis()) / 1000L)
    }
    LaunchedEffect(clockAnchor) {
        while (true) {
            val ms = clockAnchor.positionAt(System.currentTimeMillis())
            elapsed.longValue = ms / 1000L
            if (clockAnchor.durationMs > 0 && ms >= clockAnchor.durationMs) break
            delay(1000L - ms % 1000L)
        }
    }
    return elapsed
}

@Composable
private fun FishElapsedTimeText(elapsed: LongState, estimated: Boolean, textShadow: Shadow?) {
    val palette = LocalPalette.current
    Text(
        text = (if (estimated) "≈" else "") + formatDuration(elapsed.longValue * 1000L),
        maxLines = 1,
        color = palette.ink2,
        style = TextStyle(
            fontSize = DesignTokens.TypeSize.caption,
            lineHeight = DesignTokens.TypeSize.captionLineHeight,
            fontFeatureSettings = "tnum",
            shadow = textShadow,
        ),
        textAlign = TextAlign.Start,
        modifier = Modifier.widthIn(min = if (estimated) DesignTokens.Layout.trackCoverSizeDp else DesignTokens.Layout.sheetHandleWidthDp),
    )
}
