package com.trackferry.nativeapp.design

import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.Role
import android.os.Build
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.FastOutSlowInEasing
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
import androidx.compose.runtime.CompositionLocalProvider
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
import androidx.compose.ui.graphics.drawscope.scale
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
val LocalHazeState = compositionLocalOf<HazeState?> { null }

/** 弹窗专用整屏模糊采样源（包含底部 Dock 与迷你播放条，仅弹窗打开时生效，平时零开销）。 */
val LocalSheetHazeState = compositionLocalOf<HazeState?> { null }
val LocalDialogDepth = staticCompositionLocalOf<androidx.compose.runtime.MutableIntState?> { null }
internal val LocalWindowBlurEnabled = compositionLocalOf { false }

internal enum class BackdropTarget { None, Page, Sheet, Window }

/** 同一时刻最多录制一层。视频有自己的画面，不能取下一页的背景。 */
internal fun visibleBackdrop(enabled: Boolean, dialogs: Int, sheet: Boolean, video: Boolean): BackdropTarget = when {
    !enabled || video -> BackdropTarget.None
    dialogs > 0 -> BackdropTarget.Window
    sheet -> BackdropTarget.Sheet
    else -> BackdropTarget.Page
}

/** 页面内关掉卡片模糊不影响单独窗口。第二个窗口隔着第一个窗口，不能借用主窗口的模糊。 */
@Composable
internal fun dialogBackdrop(visible: Boolean, popup: Boolean = false, ownScrim: Boolean = false): Boolean {
    val view = LocalView.current
    val window = (view.parent as? DialogWindowProvider)?.window
    if (ownScrim && window != null) {
        DisposableEffect(window) {
            val dim = window.attributes.dimAmount
            window.setDimAmount(0f)
            onDispose { window.setDimAmount(dim) }
        }
    }
    val depth = LocalDialogDepth.current ?: return false
    if (!visible || (!popup && window == null)) return false
    DisposableEffect(view, depth) {
        depth.intValue++
        onDispose { depth.intValue-- }
    }
    return depth.intValue == 1 && LocalWindowBlurEnabled.current
}

/** 页面内容和弹层的子控件只用轻量色层。 */
val LocalGlassBlurEnabled = staticCompositionLocalOf { true }

internal fun canSampleGlass(api: Int, enabled: Boolean, hardware: Boolean, highContrast: Boolean): Boolean =
    api >= Build.VERSION_CODES.S && enabled && hardware && !highContrast

@Composable
internal fun floatingFill(blurred: Boolean = LocalHazeState.current != null && LocalGlassBlurEnabled.current) =
    LocalPalette.current.glassColors(GlassLayer.Floating, blurred)

/** 折射只在独立的背景层进行。底栏可传入 [dock]，让同一次背景采样跟随手指。 */
@Composable
internal fun LiquidGlassSurface(
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(DesignTokens.Layout.dockCapsuleRadiusDp),
    elevation: Dp = DesignTokens.Layout.spaceLgDp,
    layer: GlassLayer = GlassLayer.Card,
    backdropBlurred: Boolean = false,
    blurRadius: Dp = DesignTokens.Glass.blurRadius,
    refraction: Boolean = false,
    refractionRadius: Dp = DesignTokens.Layout.dockCapsuleRadiusDp,
    refractionTintAlpha: Float? = null,
    dock: DockGlass? = null,
    content: @Composable BoxScope.() -> Unit,
) {
    val p = LocalPalette.current
    // 绝不跨窗口或从卡片内部采样。外部窗口已经在主窗口统一处理过背景。
    val hazeState = when {
        backdropBlurred || LocalView.current.parent is DialogWindowProvider -> null
        layer == GlassLayer.Sheet -> LocalSheetHazeState.current
        layer == GlassLayer.Floating || layer == GlassLayer.Notice || layer == GlassLayer.Error -> LocalHazeState.current
        else -> null
    }
    val eligible = blurRadius > 0.dp && (hazeState != null || refraction) && canSampleGlass(
        Build.VERSION.SDK_INT, LocalGlassBlurEnabled.current, LocalView.current.isHardwareAccelerated, LocalHighContrast.current,
    )
    val useRealBlur = eligible && hazeState != null
    val colors = if (layer == GlassLayer.Floating) floatingFill(useRealBlur)
        else p.glassColors(layer, useRealBlur || backdropBlurred)

    val shell = if (elevation > 0.dp) {
        Modifier.shadow(
            elevation = elevation,
            shape = shape,
            clip = true,
            ambientColor = Color.Black.copy(alpha = if (p.isDark) 0.24f else 0.08f),
            spotColor = Color.Black.copy(alpha = if (p.isDark) 0.30f else 0.10f),
        )
    } else Modifier.clip(shape)

    // 抽屉盖住时保留小范围着色器，返回时不用重新编译。
    val lens = refraction && layer == GlassLayer.Floating && eligible
    var measure: Modifier = Modifier
    val optics = if (lens && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        val cornerPx = with(LocalDensity.current) { refractionRadius.toPx() }
        val surfaceColor = (if (!p.isDark && dock == null) p.waterTop else p.glassFill).copy(alpha = 1f)
        val resolvedTintAlpha = refractionTintAlpha ?: if (p.isDark) 0.14f else 0.20f
        if (dock != null) {
            val filter = remember(cornerPx, p.isDark, resolvedTintAlpha, surfaceColor) {
                runCatching { DockRefraction(cornerPx, p.isDark, resolvedTintAlpha, surfaceColor) }.getOrNull()
            }
            if (!useRealBlur || filter == null || filter.failed) null else Modifier.graphicsLayer {
                // 折叠时直接取本图层当帧尺寸，运动时只更新背景层的效果。
                renderEffect = filter.effect(size, if (dock.opacity > 0f) dock.frame(size, this) else null)
            }
        } else {
            var boxSize by remember { mutableStateOf(IntSize.Zero) }
            measure = Modifier.onSizeChanged { boxSize = it }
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
            if (!useRealBlur || effect == null) null else Modifier.graphicsLayer { renderEffect = effect }
        }
    } else null

    // 保持内容在同一个组合位置。首帧测量、遮挡、降档和着色器失败只切换背景。
    val backdrop = if (useRealBlur) {
        val radius = if (optics == null) blurRadius
            else if (blurRadius > DesignTokens.Layout.spaceXlDp) DesignTokens.Glass.blurRadius / 2
            else DesignTokens.Layout.dockCapsulePaddingDp - DesignTokens.Layout.hairlineDp / 2
        val style = remember(p.bg, radius) {
            HazeStyle(
                backgroundColor = p.bg,
                blurRadius = radius,
                tint = HazeTint(Color.Transparent),
                noiseFactor = 0f,
            )
        }
        Modifier.hazeEffect(state = hazeState!!, style = style)
    } else Modifier
    val surface = if (optics == null) backdrop.glass(colors).glassEdge(shape, p, layer) else Modifier
    Box(
        modifier = modifier.then(measure).then(shell).then(surface),
    ) {
        if (optics != null) Box(Modifier.matchParentSize().then(optics).then(backdrop))
        content()
    }
}

/** 只给外侧轮廓一道随光线变化的边，内层沿用父面的柔光。 */
internal fun Modifier.glassEdge(shape: Shape, p: TrackFerryPalette, layer: GlassLayer): Modifier = drawWithCache {
    val outer = layer == GlassLayer.Sheet || layer == GlassLayer.Floating ||
        layer == GlassLayer.Notice || layer == GlassLayer.Error
    val strength = if (!outer) 0.52f else if (p.isDark) 1f else 0.62f
    val sheenHeight = minOf(size.height * 0.42f, DesignTokens.Layout.playerCoverDp.toPx()).coerceAtLeast(1f)
    val sheen = Brush.verticalGradient(
        0f to p.glassTopHighlight.copy(alpha = p.glassTopHighlight.alpha * 0.38f * strength),
        1f to p.glassTopHighlight.copy(alpha = 0f),
        endY = sheenHeight,
    )
    val rim = Brush.linearGradient(
        0f to p.glassRimStart.copy(alpha = p.glassRimStart.alpha * 0.51f * strength),
        0.48f to p.glassRimMid.copy(alpha = p.glassRimMid.alpha * 0.52f * strength),
        1f to p.glassRimEnd.copy(alpha = p.glassRimEnd.alpha * 0.45f * strength),
    )
    val width = DesignTokens.Glass.borderWidth.toPx().coerceAtLeast(1f)
    val inner = Size((size.width - width).coerceAtLeast(0f), (size.height - width).coerceAtLeast(0f))
    val outline = shape.createOutline(inner, layoutDirection, this)
    val stroke = Stroke(width)
    onDrawWithContent {
        drawRect(brush = sheen, size = size.copy(height = sheenHeight))
        drawContent()
        if (inner.minDimension > 0f) inset(width / 2f, width / 2f) {
            drawOutline(outline, brush = rim, style = stroke)
        }
    }
}

/**
 * 非首页滚动列表底部柔和渐变承托：
 * 让悬浮在列表之上的液态玻璃 MiniNowBar 与 Dock 保持通透光学质感，同时不被底下滚过的文字干扰阅读。
 */
@Composable
fun BottomGlassScrim(
    modifier: Modifier = Modifier,
    height: Dp = 186.dp,
    occupiedHeightPx: (() -> Int)? = null,
) {
    val p = LocalPalette.current
    val base = p.waterBot
    val isolate = !LocalGlassBlurEnabled.current || LocalHazeState.current == null
    val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(height + navBottom)
            .drawWithCache {
                // 单行、折叠和两行底栏按实际覆盖范围遮字，不让浓色留在空出来的列表上。
                val nav = navBottom.toPx()
                val bottom = (size.height - nav).coerceAtLeast(1f)
                val fade = DesignTokens.Layout.trackCoverSizeDp.toPx()
                val floor = base.copy(alpha = if (isolate) 0.91f else 0.62f)
                val brush = Brush.verticalGradient(
                    0f to base.copy(alpha = 0f),
                    0.16f to base.copy(alpha = if (isolate) 0.24f else 0.06f),
                    0.32f to base.copy(alpha = if (isolate) 0.80f else 0.15f),
                    0.66f to base.copy(alpha = if (isolate) 0.86f else 0.36f),
                    1f to floor,
                    endY = bottom,
                )
                onDrawBehind {
                    val occupied = occupiedHeightPx?.invoke()?.takeIf { it > 0 }?.toFloat() ?: size.height
                    val span = (occupied - nav + fade).coerceIn(1f, bottom)
                    scale(1f, span / bottom, Offset(0f, bottom)) {
                        drawRect(brush, size = Size(size.width, bottom))
                    }
                    if (size.height > bottom) drawRect(floor, Offset(0f, bottom), Size(size.width, size.height - bottom))
                }
            },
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
    /** 播放列表和播放设备的选项行自带内边距，标题对齐行内的封面或图标。 */
    insetRows: Boolean = false,
    subtitleMaxLines: Int = 1,
    content: @Composable ColumnScope.() -> Unit,
) {
    val p = LocalPalette.current
    val bodyPadding = if (insetRows) DesignTokens.Layout.spaceLgDp else DesignTokens.Layout.gutterDp
    val headerStart = if (insetRows) bodyPadding + DesignTokens.Layout.space2xlDp else bodyPadding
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

    val externalBlur = dialogBackdrop(visible, ownScrim = true)
    val sampled = externalBlur || (LocalView.current.parent !is DialogWindowProvider &&
        LocalSheetHazeState.current != null && LocalGlassBlurEnabled.current)
    val scrim = if (sampled) (if (p.isDark) 0.29f else 0.15f) else (if (p.isDark) 0.48f else 0.32f)

    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(165, easing = FastOutSlowInEasing)),
        exit = fadeOut(tween(145, easing = FastOutSlowInEasing)),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = scrim))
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
            CompositionLocalProvider(LocalHazeState provides null) {
                LiquidGlassSurface(
                    shape = sheetShape,
                    elevation = 0.dp,
                    layer = GlassLayer.Sheet,
                    backdropBlurred = externalBlur,
                    blurRadius = DesignTokens.Glass.sheetBlurRadius,
                    modifier = Modifier
                        .animateEnterExit(
                            enter = slideInVertically(
                                animationSpec = spring(
                                    dampingRatio = DesignTokens.Motion.springSheetDamping,
                                    stiffness = DesignTokens.Motion.springSnapStiffness,
                                ),
                                initialOffsetY = { (it * 0.28f).roundToInt() },
                            ),
                            exit = slideOutVertically(
                                animationSpec = tween(150, easing = FastOutSlowInEasing),
                                targetOffsetY = { (it * 0.32f).roundToInt() },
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
                                onDragStart = { drag.move(drag.px.coerceAtLeast(0f)) },
                                onDragEnd = {
                                    if (drag.px > dismissDistance) dismissOnDrag()
                                    // 写入中不让关时仍需回弹。
                                    drag.release()
                                },
                                onDragCancel = drag::release,
                                onVerticalDrag = { _, delta -> drag.pullBy(delta) },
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
                        // 标题或返回键与下面的内容共用左边线。
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = DesignTokens.Layout.sheetCloseDp)
                                .padding(start = headerStart, end = DesignTokens.Layout.deviceIconDp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (showBack) {
                                Box(
                                    modifier = Modifier
                                        .size(DesignTokens.Layout.sheetCloseDp)
                                        .clip(CircleShape)
                                        .semantics { contentDescription = "返回" }
                                        .clickable(role = Role.Button) { (onBack ?: onDismiss).invoke() }
                                        .glass(p, GlassLayer.Control),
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
                                    .semantics { contentDescription = "关闭" }
                                    .clickable(role = Role.Button, onClick = onDismiss)
                                    .glass(p, GlassLayer.Control),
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
                            CompositionLocalProvider(
                                LocalGlassBlurEnabled provides false,
                                LocalSheetHazeState provides null,
                            ) { content() }
                        }
                    }
                }
            }
        }
    }
}
