package com.trackferry.nativeapp.design

import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.Role
import android.os.Build
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.inset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogWindowProvider
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.HazeStyle
import dev.chrisbanes.haze.HazeTint
import dev.chrisbanes.haze.hazeEffect
import kotlin.math.roundToInt

/** 全局实时背景模糊采样源状态，由根容器通过 `Modifier.hazeSource` 挂载并提供。 */
val LocalHazeState = staticCompositionLocalOf<HazeState?> { null }

/** 弹窗专用整屏模糊采样源（包含底部 Dock 与迷你播放条，仅弹窗打开时生效，平时零开销）。 */
val LocalSheetHazeState = compositionLocalOf<HazeState?> { null }
val LocalDialogDepth = staticCompositionLocalOf<androidx.compose.runtime.MutableIntState?> { null }

@Composable
internal fun dialogBackdrop(visible: Boolean): Boolean {
    val depth = LocalDialogDepth.current
    val dialog = (LocalView.current.parent as? DialogWindowProvider)?.window
    if (!visible || dialog == null || depth == null) return false
    DisposableEffect(dialog, depth) {
        depth.intValue++
        onDispose { depth.intValue-- }
    }
    return true
}

/** 是否启用实时液态玻璃背景模糊（中/高画质档开启，省电档或低版本自动降级）。 */
val LocalGlassBlurEnabled = staticCompositionLocalOf { true }

/**
 * 浮在列表上面的底栏、搜索圆钮和迷你播放条用的底色。能模糊时用通透的 [glass]；
 * 省电档、旧系统没有模糊，透明的底会让列表的字叠上来，就用抽屉的实底，同网页“减少透明度”。
 */
@Composable
internal fun floatingFill(glass: Color = LocalPalette.current.glassFill): Color =
    if (LocalHazeState.current != null && LocalGlassBlurEnabled.current) glass
    else glass.compositeOver(LocalPalette.current.sheetSolid)

/** 折射只在独立的背景层进行。底栏可传入 [dock]，让同一次背景采样跟随手指。 */
@Composable
fun LiquidGlassSurface(
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(DesignTokens.Layout.dockCapsuleRadiusDp),
    elevation: Dp = 10.dp,
    fillOverride: Color? = null,
    blurRadius: Dp = DesignTokens.Glass.blurRadius,
    refraction: Boolean = false,
    refractionRadius: Dp = DesignTokens.Layout.dockCapsuleRadiusDp,
    refractionTintAlpha: Float? = null,
    dock: DockGlass? = null,
    content: @Composable BoxScope.() -> Unit,
) {
    val p = LocalPalette.current
    val fill = fillOverride ?: p.glassFill
    val hazeState = LocalHazeState.current
    val blurEnabled = LocalGlassBlurEnabled.current
    val useRealBlur = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
        hazeState != null &&
        blurEnabled &&
        blurRadius > 0.dp

    val shadowModifier = if (elevation > 0.dp) {
        Modifier.shadow(
            elevation = elevation,
            shape = shape,
            ambientColor = Color.Black.copy(alpha = if (p.isDark) 0.24f else 0.08f),
            spotColor = Color.Black.copy(alpha = if (p.isDark) 0.30f else 0.10f),
        )
    } else {
        Modifier
    }

    if (refraction && useRealBlur && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        val cornerPx = with(LocalDensity.current) { refractionRadius.toPx() }
        val surfaceColor = fill.copy(alpha = 1f)
        val resolvedTintAlpha = refractionTintAlpha ?: if (p.isDark) 0.14f else 0.20f
        var boxSize by remember { mutableStateOf(IntSize.Zero) }
        val optics = if (dock != null) {
            val filter = remember(cornerPx, p.isDark, resolvedTintAlpha, surfaceColor) {
                runCatching { DockRefraction(cornerPx, p.isDark, resolvedTintAlpha, surfaceColor) }.getOrNull()
            }
            if (filter == null || filter.failed) null else Modifier.graphicsLayer {
                // 折叠时直接取本图层当帧尺寸，运动时只更新背景层的效果。
                renderEffect = filter.effect(size, if (dock.opacity > 0f) dock.frame(size, this) else null)
            }
        } else {
            val shader = remember { LiquidGlassRefraction.createShader() }
            val effect = remember(boxSize, cornerPx, p.isDark, resolvedTintAlpha, surfaceColor) {
                LiquidGlassRefraction.createEffect(
                    holder = shader,
                    widthPx = boxSize.width.toFloat(),
                    heightPx = boxSize.height.toFloat(),
                    cornerRadiusPx = cornerPx,
                    isDark = p.isDark,
                    tintAlpha = resolvedTintAlpha,
                    surfaceColor = surfaceColor,
                )
            }
            Modifier.graphicsLayer { renderEffect = effect }
        }

        // 折射不可用时回到下方带底色的 Haze，没有采样源时沿用实底。
        if (optics != null) {
            val lensBlur = if (blurRadius > DesignTokens.Layout.spaceXlDp) DesignTokens.Glass.blurRadius / 2
            else DesignTokens.Layout.dockCapsulePaddingDp - DesignTokens.Layout.hairlineDp / 2
            val lensHazeStyle = remember(lensBlur) {
                HazeStyle(
                    backgroundColor = Color.Transparent,
                    blurRadius = lensBlur,
                    tint = HazeTint(Color.Transparent),
                    noiseFactor = 0f,
                )
            }
            Box(
                modifier = modifier
                    .then(shadowModifier)
                    .clip(shape)
                    .background(surfaceColor)
                    .then(if (dock == null) Modifier.onSizeChanged { boxSize = it } else Modifier),
            ) {
                Box(
                    modifier = Modifier
                        .matchParentSize()
                        .then(optics)
                        .hazeEffect(state = hazeState!!, style = lensHazeStyle),
                )
                content()
            }
            return
        }
    }

    val surfaceBackdropModifier = if (useRealBlur) {
        val hazeStyle = remember(p.isDark, blurRadius, fill) {
            HazeStyle(
                backgroundColor = Color.Transparent,
                blurRadius = blurRadius,
                tint = HazeTint(fill),
                noiseFactor = 0f,
            )
        }
        Modifier.hazeEffect(state = hazeState!!, style = hazeStyle)
    } else {
        Modifier.background(fill)
    }

    Box(
        modifier = modifier
            .then(shadowModifier)
            .clip(shape)
            .then(surfaceBackdropModifier)
            .drawWithCache {
                // 内部顶部微弱镜面反光层：柔和温润，杜绝硬切横线与塑料亮带
                val sheenHeight = minOf(size.height * 0.42f, DesignTokens.Layout.playerCoverDp.toPx())
                val sheen = if (sheenHeight > 1f) Brush.verticalGradient(
                    0.0f to p.glassTopHighlight.copy(alpha = if (p.isDark) 0.065f else 0.26f),
                    0.45f to p.glassTopHighlight.copy(alpha = if (p.isDark) 0.018f else 0.07f),
                    1.0f to Color.Transparent,
                    endY = sheenHeight,
                ) else null

                // 温润极细发丝玻璃边（对角微光，贴合边缘不生硬、无锯齿毛刺）
                val strokePx = (DesignTokens.Glass.borderWidth.toPx() * 0.85f).coerceAtLeast(1f)
                val insetPx = strokePx * 0.5f
                val rimStops = if (p.isDark) {
                    arrayOf(
                        0.00f to Color.White.copy(alpha = 0.22f),
                        0.16f to Color.White.copy(alpha = 0.10f),
                        0.36f to Color.White.copy(alpha = 0.04f),
                        0.56f to Color.White.copy(alpha = 0.025f),
                        0.76f to Color.White.copy(alpha = 0.055f),
                        1.00f to Color.White.copy(alpha = 0.14f),
                    )
                } else {
                    arrayOf(
                        0.00f to Color.White.copy(alpha = 0.72f),
                        0.18f to Color.White.copy(alpha = 0.38f),
                        0.40f to Color.White.copy(alpha = 0.08f),
                        0.60f to Color.White.copy(alpha = 0.05f),
                        0.82f to Color.White.copy(alpha = 0.30f),
                        1.00f to Color.White.copy(alpha = 0.60f),
                    )
                }
                val rimBrush = Brush.linearGradient(
                    colorStops = rimStops,
                    start = Offset(size.width * 0.12f, 0f),
                    end = Offset(size.width * 0.88f, size.height),
                )
                val innerSize = Size(
                    width = (size.width - insetPx * 2f).coerceAtLeast(1f),
                    height = (size.height - insetPx * 2f).coerceAtLeast(1f),
                )
                val innerOutline = shape.createOutline(innerSize, layoutDirection, this)
                val stroke = Stroke(width = strokePx)
                onDrawWithContent {
                    if (sheen != null) drawRect(brush = sheen, size = size.copy(height = sheenHeight))
                    drawContent()
                    inset(horizontal = insetPx, vertical = insetPx) {
                        if (!p.isDark) drawOutline(innerOutline, color = p.line.copy(alpha = 0.20f), style = stroke)
                        drawOutline(innerOutline, brush = rimBrush, style = stroke)
                    }
                }
            },
        content = content,
    )
}

/**
 * 非首页滚动列表底部柔和渐变承托：
 * 让悬浮在列表之上的液态玻璃 MiniNowBar 与 Dock 保持通透光学质感，同时不被底下滚过的文字干扰阅读。
 */
@Composable
fun BottomGlassScrim(
    modifier: Modifier = Modifier,
    height: Dp = 186.dp,
) {
    val p = LocalPalette.current
    val base = if (p.isDark) p.bg else p.waterBot
    val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(height + navBottom)
            .background(
                Brush.verticalGradient(
                    0.00f to Color.Transparent,
                    0.45f to base.copy(alpha = if (p.isDark) 0.18f else 0.22f),
                    0.80f to base.copy(alpha = if (p.isDark) 0.42f else 0.48f),
                    1.00f to base.copy(alpha = if (p.isDark) 0.62f else 0.66f),
                )
            ),
    )
}

/**
 * 多级底部抽屉。滚动内容优先处理拖动，抽屉只接手未被消费的纵向手势。
 */
@Composable
fun GlassBottomSheet(
    visible: Boolean,
    title: String,
    subtitle: String? = null,
    subtitleColor: Color? = null,
    onDismiss: () -> Unit,
    headerAction: (@Composable () -> Unit)? = null,
    showBack: Boolean = false,
    onBack: (() -> Unit)? = null,
    /** 内容离抽屉两边的距离。选项行自己带内边距的抽屉（播放列表、播放设备）用网页的 10。 */
    bodyPadding: Dp = DesignTokens.Layout.gutterDp,
    subtitleMaxLines: Int = 1,
    content: @Composable ColumnScope.() -> Unit,
) {
    val p = LocalPalette.current
    val configuration = LocalConfiguration.current
    val maxSheetHeight = remember(configuration.screenHeightDp) {
        (configuration.screenHeightDp * 0.86f).dp.coerceAtMost(740.dp)
    }
    val drag = rememberDragOffset()
    val dismissOnDrag by rememberUpdatedState(onDismiss)
    LaunchedEffect(visible) {
        drag.move(if (visible) 0f else drag.px)
    }

    com.trackferry.nativeapp.ui.EndTypingWithKeyboard()

    // 若位于 Dialog 窗口内，关闭 Android 系统默认深黑 dim，仅保留下方轻柔玻璃遮罩
    (LocalView.current.parent as? DialogWindowProvider)?.window?.setDimAmount(0f)

    val external = dialogBackdrop(visible)
    val hazeState = if (external) null else LocalSheetHazeState.current
    val hasRealBlur = external && LocalDialogDepth.current?.intValue == 1 ||
        hazeState != null && LocalGlassBlurEnabled.current
    val sheetTint = p.sheetSolid.copy(alpha = if (!hasRealBlur) 1f else if (p.isDark) 0.72f else 0.66f)

    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(220, easing = FastOutSlowInEasing)),
        exit = fadeOut(tween(180, easing = FastOutSlowInEasing)),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = if (p.isDark) 0.36f else 0.18f))
                // 退场时只保留画面，不让第二次点击重复提交或穿透到下方。
                .then(if (visible) Modifier else Modifier.clearAndSetSemantics { }.pointerInput(Unit) {
                    awaitPointerEventScope {
                        while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
                    }
                })
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onDismiss,
                ),
            contentAlignment = Alignment.BottomCenter,
        ) {
            val sheetShape = RoundedCornerShape(DesignTokens.Layout.sheetRadiusDp)
            androidx.compose.runtime.CompositionLocalProvider(LocalHazeState provides hazeState) {
                LiquidGlassSurface(
                    shape = sheetShape,
                    elevation = 0.dp,
                    fillOverride = sheetTint,
                    blurRadius = DesignTokens.Glass.sheetBlurRadius,
                    modifier = Modifier
                        .animateEnterExit(
                            enter = slideInVertically(
                                animationSpec = spring(
                                    dampingRatio = 0.84f,
                                    stiffness = Spring.StiffnessMediumLow,
                                ),
                                initialOffsetY = { (it * 0.45f).roundToInt() },
                            ),
                            exit = slideOutVertically(
                                animationSpec = tween(200, easing = FastOutSlowInEasing),
                                targetOffsetY = { (it * 0.5f).roundToInt() },
                            ),
                        )
                        .widthIn(max = DesignTokens.Layout.updateGateMaxWidthDp + DesignTokens.Layout.updateGateRingDp)
                        .fillMaxWidth()
                        .windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime))
                        .padding(horizontal = DesignTokens.Layout.trackCoverRadiusDp, vertical = DesignTokens.Layout.trackCoverRadiusDp)
                        .heightIn(max = maxSheetHeight)
                        .semantics { paneTitle = title }
                        .pointerInput(visible, drag) {
                            if (!visible) return@pointerInput
                            val dismissDistance = (DesignTokens.Layout.nowBarHeightDp + DesignTokens.Layout.controlSecondaryIconDp).toPx()
                            detectVerticalDragGestures(
                                onDragEnd = {
                                    if (drag.px > dismissDistance) dismissOnDrag()
                                    // 写入中不让关时仍需回弹。
                                    drag.release()
                                },
                                onDragCancel = drag::release,
                                onVerticalDrag = { _, delta -> drag.move((drag.px + delta).coerceAtLeast(0f)) },
                            )
                        }
                        .graphicsLayer { translationY = drag.px.coerceAtLeast(0f) }
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = {},
                        ),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .animateContentSize(animationSpec = TfMotion.sheetSpring())
                            .padding(top = DesignTokens.Layout.spaceMdDp, bottom = DesignTokens.Layout.spaceXlDp),
                    ) {
                        // 顶部手势条
                        Box(
                            modifier = Modifier.fillMaxWidth(),
                            contentAlignment = Alignment.Center,
                        ) {
                            Box(
                                modifier = Modifier
                                    .width(DesignTokens.Layout.sheetHandleWidthDp)
                                    .height(DesignTokens.Layout.sheetHandleHeightDp)
                                    .clip(RoundedCornerShape(3.dp))
                                    .background(p.ink3.copy(alpha = 0.45f)),
                            )
                        }
                        Spacer(Modifier.height(DesignTokens.Layout.nowBarCoverRadiusDp))
                        // 标题左边离屏幕 32，关闭按钮右边 28（网页 `.sheet-head`）
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = DesignTokens.Layout.sheetCloseDp)
                                .padding(start = DesignTokens.Layout.controlSecondaryIconDp, end = DesignTokens.Layout.deviceIconDp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (showBack) {
                                Box(
                                    modifier = Modifier
                                        .size(DesignTokens.Layout.sheetCloseDp)
                                        .clip(CircleShape)
                                        .background(p.ink.copy(alpha = 0.11f))
                                        .semantics { contentDescription = "返回" }
                                        .clickable(role = Role.Button) { (onBack ?: onDismiss).invoke() },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    TfVectorIcon(icon = TfIcon.Back, tint = p.ink, size = 16.dp)
                                }
                                Spacer(Modifier.width(10.dp))
                            }
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = title,
                                    color = p.ink,
                                    fontSize = DesignTokens.TypeSize.sheetTitle,
                                    lineHeight = DesignTokens.TypeSize.sheetTitleLineHeight,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (!subtitle.isNullOrBlank()) {
                                    Spacer(Modifier.height(2.dp))
                                    Text(
                                        text = subtitle,
                                        color = subtitleColor ?: p.ink2,
                                        fontSize = DesignTokens.TypeSize.caption,
                                        lineHeight = DesignTokens.TypeSize.captionLineHeight,
                                        maxLines = subtitleMaxLines,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                            if (headerAction != null) {
                                Spacer(Modifier.width(8.dp))
                                headerAction()
                            }
                            Spacer(Modifier.width(8.dp))
                            // 右侧 36dp 圆形关闭按钮（关闭整个弹窗栈）
                            Box(
                                modifier = Modifier
                                    .size(DesignTokens.Layout.sheetCloseDp)
                                    .clip(CircleShape)
                                    .background(p.ink.copy(alpha = 0.11f))
                                    .semantics { contentDescription = "关闭" }
                                    .clickable(role = Role.Button, onClick = onDismiss),
                                contentAlignment = Alignment.Center,
                            ) {
                                TfVectorIcon(icon = TfIcon.Close, tint = p.ink2, size = 15.dp)
                            }
                        }
                        Spacer(Modifier.height(DesignTokens.Layout.spaceLgDp))
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f, fill = false)
                                .padding(horizontal = bodyPadding),
                        ) {
                            content()
                        }
                    }
                }
            }
        }
    }
}

/** 轻量物理按压微缩放反馈（纯 graphicsLayer 零重组）：用于按钮、卡片入口、播控键。 */
fun Modifier.pressScale(
    interactionSource: MutableInteractionSource,
    scaleDown: Float = 0.965f,
): Modifier = composed {
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) scaleDown else 1f,
        animationSpec = spring(dampingRatio = 0.72f, stiffness = 560f),
        label = "PressScale",
    )
    this.graphicsLayer {
        scaleX = scale
        scaleY = scale
    }
}
