package com.trackferry.tv

import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.node.CompositionLocalConsumerModifierNode
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.currentValueOf
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.unit.LayoutDirection
import androidx.tv.material3.Border
import androidx.tv.material3.ClickableSurfaceDefaults
import kotlin.math.abs

/** 柔和象牙白焦点实底上的高对比深炭字色。 */
internal val GlassDarkInk = Color(0xFF10151B)

/** 全站统一焦点光环色：纯净柔白，不与任何专辑封面抢戏，暗底彩底皆一眼明确。 */
internal val FocusRing = Color(0xF0F6F8FB)

/** 更新提醒小圆点等语义提示暖色（不用于焦点描边）。 */
internal val FocusAmber = Color(0xFFF2B134)

/** 弹窗全屏暗幕遮罩色，彻底压住背景干扰，保证弹窗文字锐利可读。 */
internal val DialogScrim = Color(0xD204060A)

/** 关闭时全部玻璃退化为轻量半透明底加细边，供低端电视保持流畅。 */
internal val LocalGlassEffects = staticCompositionLocalOf { true }

/** 位于独立 Dialog 弹窗或次级玻璃容器内部时为 true。 */
internal val LocalInOverlay = staticCompositionLocalOf { false }

/** 彻底清除 tv.material3.Surface 默认的按压灰底、禁用灰底与默认外边框。 */
@Composable
internal fun clearSurfaceColors(
    content: Color = Ink,
    focusedContent: Color = content,
    disabledContent: Color = content,
) = ClickableSurfaceDefaults.colors(
    containerColor = Color.Transparent,
    contentColor = content,
    focusedContainerColor = Color.Transparent,
    focusedContentColor = focusedContent,
    pressedContainerColor = Color.Transparent,
    pressedContentColor = focusedContent,
    disabledContainerColor = Color.Transparent,
    disabledContentColor = disabledContent,
)

@Composable
internal fun clearSurfaceBorder() = ClickableSurfaceDefaults.border(
    border = Border.None,
    focusedBorder = Border.None,
    pressedBorder = Border.None,
    disabledBorder = Border.None,
    focusedDisabledBorder = Border.None,
)

/** 纯正中性深黑基底，不把封面染色拖偏成青灰。 */
internal val StageVoid = Color(0xFF0B0B0E)

/**
 * 纯净克制的液态玻璃材质：
 * 轻暗磨砂衬底 + 上亮下暗白纱 + 轻盈左上高光 + 三段对角锐利亮边。
 * 全部 Brush 与 Outline 按尺寸缓存，绘制阶段零分配。
 */
internal data class GlassStyle(
    val veilTop: Float,
    val veilBottom: Float,
    val sheen: Float,
    val rim: Float,
    val base: Color = Color.Transparent,
) {
    companion object {
        /** 设置页右栏、播放页面板、搜索框等：高通透水晶玻璃，让背后光影自然穿透。 */
        val Panel = GlassStyle(
            veilTop = 0.20f,
            veilBottom = 0.08f,
            sheen = 0.14f,
            rim = 0.62f,
            base = Color(0x1A080E16),
        )

        /** 圆形播控键与静止态玻璃按键：轻透晶莹、绝不发黑发闷。 */
        val Pill = GlassStyle(
            veilTop = 0.22f,
            veilBottom = 0.10f,
            sheen = 0.18f,
            rim = 0.58f,
            base = Color(0x14080E16),
        )

        /** 主行动按键（播放/暂停大圆键、主操作键）：更通透明亮的水晶高光感。 */
        val Primary = GlassStyle(
            veilTop = 0.34f,
            veilBottom = 0.18f,
            sheen = 0.24f,
            rim = 0.82f,
            base = Color(0x1E101924),
        )

        /** 浮层内部的子控件与徽标容器。 */
        val Inset = GlassStyle(
            veilTop = 0.16f,
            veilBottom = 0.07f,
            sheen = 0.10f,
            rim = 0.42f,
            base = Color(0x200A1018),
        )

        /** 极轻透弱强调态。 */
        val Subtle = GlassStyle(
            veilTop = 0.08f,
            veilBottom = 0.03f,
            sheen = 0f,
            rim = 0.20f,
        )

        /** 列表行与输入框聚焦态：干净通透的柔白光带。 */
        val Lit = GlassStyle(
            veilTop = 0.24f,
            veilBottom = 0.13f,
            sheen = 0.16f,
            rim = 0.64f,
            base = Color(0x1E0A1018),
        )

        /** 沉浸舞台（播放页与首屏播控）聚焦态：通透晶亮白纱 + 锐利亮边，背景色彩自然透出，清晰而不刺眼。 */
        val Halo = GlassStyle(
            veilTop = 0.40f,
            veilBottom = 0.24f,
            sheen = 0.26f,
            rim = 0.96f,
            base = Color(0x1EFFFFFF),
        )

        /** 独立弹窗本体（配合背后暗幕遮罩）：深邃但保留通透毛玻璃呼吸感与亮边，绝非死黑砖块。 */
        val Dense = GlassStyle(
            veilTop = 0.16f,
            veilBottom = 0.05f,
            sheen = 0.14f,
            rim = 0.58f,
            base = Color(0xB80A1118),
        )

        /** 按钮、导航、设置左栏获得焦点时的统一柔和象牙白实底，配深炭字。 */
        val Bright = GlassStyle(
            veilTop = 0.96f,
            veilBottom = 0.90f,
            sheen = 0.26f,
            rim = 0.92f,
            base = Color(0xFFEBE7E0),
        )

        /** 顶栏当前页、榜单当前选中项、设置左栏当前项（未聚焦时）。 */
        val Selected = GlassStyle(
            veilTop = 0.22f,
            veilBottom = 0.12f,
            sheen = 0.12f,
            rim = 0.54f,
            base = Color(0x1E0C141E),
        )
    }
}

internal fun Modifier.glass(shape: Shape, style: GlassStyle = GlassStyle.Panel): Modifier = this.then(GlassElement(shape, style))

private data class GlassElement(val shape: Shape, val style: GlassStyle) : ModifierNodeElement<GlassNode>() {
    override fun create() = GlassNode(shape, style)

    override fun update(node: GlassNode) {
        if (node.shape != shape || node.style != style) {
            node.shape = shape
            node.style = style
            node.invalidateDraw()
        }
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "glass"
    }
}

private class GlassNode(var shape: Shape, var style: GlassStyle) :
    Modifier.Node(), DrawModifierNode, CompositionLocalConsumerModifierNode {

    private var built: BuiltGlass? = null

    override fun ContentDrawScope.draw() {
        val s = style
        val glass = built?.takeIf { it.matches(size, layoutDirection, shape, s) }
            ?: BuiltGlass.create(this, shape, s).also { built = it }
        val outline = glass.outline
        if (s.base != Color.Transparent) drawOutline(outline, s.base)
        drawOutline(outline, glass.veil)
        if (s.sheen > 0f) drawOutline(outline, glass.sheen)
        drawOutline(outline, glass.rim, style = glass.rimStroke)
        drawContent()
    }
}

private class BuiltGlass(
    val size: Size,
    val layoutDirection: LayoutDirection,
    val shape: Shape,
    val style: GlassStyle,
    val outline: Outline,
    val veil: Brush,
    val sheen: Brush,
    val rim: Brush,
    val rimStroke: Stroke,
    val calmFill: Color,
    val calmRim: Color,
) {
    fun matches(size: Size, direction: LayoutDirection, shape: Shape, style: GlassStyle) =
        this.size == size && layoutDirection == direction && this.shape == shape && this.style == style

    companion object {
        private const val RIM_WIDTH_DP = 1.0f

        fun create(scope: DrawScope, shape: Shape, style: GlassStyle): BuiltGlass {
            val size = scope.size
            val outline = shape.createOutline(size, scope.layoutDirection, scope)
            return BuiltGlass(
                size = size,
                layoutDirection = scope.layoutDirection,
                shape = shape,
                style = style,
                outline = outline,
                veil = Brush.verticalGradient(
                    listOf(Color.White.copy(alpha = style.veilTop), Color.White.copy(alpha = style.veilBottom)),
                    endY = size.height,
                ),
                sheen = Brush.linearGradient(
                    0f to Color.White.copy(alpha = style.sheen),
                    0.46f to Color.Transparent,
                    start = Offset.Zero,
                    end = Offset(size.width * 0.78f, size.height * 1.45f),
                ),
                rim = Brush.linearGradient(
                    0f to Color.White.copy(alpha = style.rim),
                    0.46f to Color.White.copy(alpha = style.rim * 0.14f),
                    1f to Color.White.copy(alpha = style.rim * 0.42f),
                    start = Offset.Zero,
                    end = Offset(size.width, size.height),
                ),
                rimStroke = Stroke(width = RIM_WIDTH_DP * scope.density),
                calmFill = Color.White.copy(alpha = (style.veilTop + style.veilBottom) / 2f),
                calmRim = Color.White.copy(alpha = style.rim * 0.42f),
            )
        }
    }
}

/**
 * 统一的表格式列表行聚焦修饰符：
 * 未聚焦完全干净（只留底部分隔线，无 AI 卡片框）；
 * 聚焦时亮起柔和光带 + 左侧 3dp 精致纯白圆头指示条 + 极细白边。
 */
internal fun Modifier.listRowFocus(focused: Boolean, shape: Shape, showDivider: Boolean = true): Modifier =
    this.then(ListRowFocusElement(focused, shape, showDivider))

private data class ListRowFocusElement(
    val focused: Boolean,
    val shape: Shape,
    val showDivider: Boolean,
) : ModifierNodeElement<ListRowFocusNode>() {
    override fun create() = ListRowFocusNode(focused, shape, showDivider)
    override fun update(node: ListRowFocusNode) {
        if (node.focused != focused || node.shape != shape || node.showDivider != showDivider) {
            node.focused = focused
            node.shape = shape
            node.showDivider = showDivider
            node.invalidateDraw()
        }
    }
    override fun InspectorInfo.inspectableProperties() { name = "listRowFocus" }
}

private class ListRowFocusNode(
    var focused: Boolean,
    var shape: Shape,
    var showDivider: Boolean,
) : Modifier.Node(), DrawModifierNode {
    private var lastSize = Size.Zero
    private var lastDir = LayoutDirection.Ltr
    private var lastShape: Shape? = null
    private var outline: Outline? = null
    private var fillBrush: Brush? = null
    private var stroke: Stroke? = null

    override fun ContentDrawScope.draw() {
        if (focused) {
            if (lastSize != size || lastDir != layoutDirection || lastShape != shape || outline == null) {
                lastSize = size
                lastDir = layoutDirection
                lastShape = shape
                outline = shape.createOutline(size, layoutDirection, this)
                fillBrush = Brush.horizontalGradient(
                    0f to Color.White.copy(alpha = 0.19f),
                    0.55f to Color.White.copy(alpha = 0.13f),
                    1f to Color.White.copy(alpha = 0.08f),
                )
                stroke = Stroke(width = 1f * density)
            }
            val o = outline!!
            drawOutline(o, fillBrush!!)
            drawOutline(o, Color.White.copy(alpha = 0.34f), style = stroke!!)
            val barW = 3f * density
            val barInsetY = (size.height * 0.22f).coerceIn(6f * density, 14f * density)
            drawRoundRect(
                color = FocusRing,
                topLeft = Offset(2f * density, barInsetY),
                size = Size(barW, (size.height - barInsetY * 2f).coerceAtLeast(8f * density)),
                cornerRadius = CornerRadius(barW / 2f, barW / 2f),
            )
        } else if (showDivider) {
            val inset = 12f * density
            val y = size.height - 0.5f * density
            drawLine(
                color = Color.White.copy(alpha = 0.07f),
                start = Offset(inset, y),
                end = Offset((size.width - inset).coerceAtLeast(inset), y),
                strokeWidth = 0.75f * density,
            )
        }
        drawContent()
    }
}

/** 利落的焦点微放大，仅在绘制阶段读取，不触发重组。 */
@Composable
internal fun rememberFocusScale(focused: Boolean, target: Float = 1.03f): State<Float> {
    val full = LocalGlassEffects.current
    return animateFloatAsState(
        targetValue = if (focused) target else 1f,
        animationSpec = if (!full) snap() else tween(durationMillis = 140, easing = FastOutSlowInEasing),
        label = "focusScale",
    )
}

internal fun Modifier.scaleBy(scale: State<Float>): Modifier = graphicsLayer {
    val s = scale.value
    scaleX = s
    scaleY = s
}

/** 封面/歌单/发现卡片统一聚焦态：克制微放大（1.04x）+ 轻薄左上反光 + 锐利 2dp 纯净白光环。 */
@Composable
internal fun Modifier.coverFocus(focused: Boolean, shape: Shape, scaleTarget: Float = 1.04f): Modifier {
    val scale = rememberFocusScale(focused, scaleTarget)
    val full = LocalGlassEffects.current
    val strength = animateFloatAsState(
        targetValue = if (focused) 1f else 0f,
        animationSpec = if (!full) snap() else tween(durationMillis = 135, easing = FastOutSlowInEasing),
        label = "coverFocus",
    )
    return this.scaleBy(scale).then(CoverFocusElement(strength, shape))
}

private class CoverFocusElement(val strength: State<Float>, val shape: Shape) : ModifierNodeElement<CoverFocusNode>() {
    override fun create() = CoverFocusNode(strength, shape)
    override fun update(node: CoverFocusNode) {
        node.strength = strength
        node.shape = shape
    }
    override fun equals(other: Any?) = other is CoverFocusElement && other.strength === strength && other.shape == shape
    override fun hashCode() = 31 * System.identityHashCode(strength) + shape.hashCode()
    override fun InspectorInfo.inspectableProperties() { name = "coverFocus" }
}

private class BuiltCoverFocus(
    val size: Size,
    val layoutDirection: LayoutDirection,
    val shape: Shape,
    val outline: Outline,
    val sheen: Brush,
    val ringStroke: Stroke,
) {
    fun matches(size: Size, direction: LayoutDirection, shape: Shape) =
        this.size == size && layoutDirection == direction && this.shape == shape

    companion object {
        fun create(scope: DrawScope, shape: Shape): BuiltCoverFocus {
            val size = scope.size
            val outline = shape.createOutline(size, scope.layoutDirection, scope)
            val sheen = Brush.linearGradient(
                0f to Color.White.copy(alpha = 0.16f),
                0.36f to Color.White.copy(alpha = 0.04f),
                0.64f to Color.Transparent,
                start = Offset.Zero,
                end = Offset(size.width * 0.7f, size.height * 1.4f),
            )
            return BuiltCoverFocus(
                size = size,
                layoutDirection = scope.layoutDirection,
                shape = shape,
                outline = outline,
                sheen = sheen,
                ringStroke = Stroke(width = 2.2f * scope.density),
            )
        }
    }
}

private class CoverFocusNode(var strength: State<Float>, var shape: Shape) :
    Modifier.Node(), DrawModifierNode, CompositionLocalConsumerModifierNode {

    private var built: BuiltCoverFocus? = null

    override fun ContentDrawScope.draw() {
        val s = strength.value
        drawContent()
        if (s <= 0.01f) return
        val full = currentValueOf(LocalGlassEffects)
        val cached = built?.takeIf { it.matches(size, layoutDirection, shape) }
            ?: BuiltCoverFocus.create(this, shape).also { built = it }
        if (full) {
            drawOutline(cached.outline, cached.sheen, alpha = s)
        }
        drawOutline(cached.outline, FocusRing, alpha = s, style = cached.ringStroke)
    }
}

/**
 * 全局轻快无过冲滚动节奏。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun SmoothScrolling(content: @Composable () -> Unit) {
    val base = LocalBringIntoViewSpec.current
    val full = LocalGlassEffects.current
    val spec = remember(base, full) {
        object : BringIntoViewSpec {
            override val scrollAnimationSpec: AnimationSpec<Float> =
                if (!full) snap() else spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = 420f)

            override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float =
                base.calculateScrollDistance(offset, size, containerSize)
        }
    }
    CompositionLocalProvider(LocalBringIntoViewSpec provides spec, content = content)
}

/**
 * TV 遥控器固定锚点滚动容器：
 * - 水平 LazyRow：把当前焦点卡平顺停在左侧固定锚点（anchorOffsetPx），往左滑自动归位；
 * - 垂直 LazyColumn：keepInViewOnly 模式下，只要焦点完整在视口内就严格返回 0，绝不抖屏。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun TvAnchorScrolling(
    anchorFraction: Float = 0f,
    anchorOffsetPx: Float = 0f,
    keepInViewOnly: Boolean = false,
    paddingPx: Float = 0f,
    content: @Composable () -> Unit,
) {
    val full = LocalGlassEffects.current
    val spec = remember(anchorFraction, anchorOffsetPx, keepInViewOnly, paddingPx, full) {
        object : BringIntoViewSpec {
            override val scrollAnimationSpec: AnimationSpec<Float> =
                if (!full) snap() else spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = 420f)

            override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float {
                if (containerSize <= 0f) return 0f
                if (keepInViewOnly) {
                    val startLimit = paddingPx
                    val endLimit = containerSize - paddingPx
                    val delta = when {
                        offset >= startLimit && offset + size <= endLimit -> 0f
                        offset < startLimit -> offset - startLimit
                        else -> (offset + size) - endLimit
                    }
                    return if (abs(delta) < 2f) 0f else delta
                }
                val target = (containerSize * anchorFraction + anchorOffsetPx)
                    .coerceIn(0f, (containerSize - size).coerceAtLeast(0f))
                val delta = offset - target
                return if (abs(delta) < 2f) 0f else delta
            }
        }
    }
    CompositionLocalProvider(LocalBringIntoViewSpec provides spec, content = content)
}

private val TopGlideEasing = CubicBezierEasing(0.18f, 1f, 0.30f, 1f)

/**
 * 真正丝滑的单曲线回顶：
 * - 距顶较远时先跳过几十行直达第 2 项并等一帧让上方布局测量完毕，避免中途反复估算高度造成抽搐；
 * - 再用单条连续 CubicBezier 减速曲线一次平滑滑到顶，零中途顿挫。
 */
internal suspend fun LazyListState.smoothScrollToTop() {
    if (firstVisibleItemIndex == 0 && firstVisibleItemScrollOffset == 0) return
    if (firstVisibleItemIndex > 2) {
        scrollToItem(2, 0)
        withFrameNanos {}
    }
    val distance = if (firstVisibleItemIndex == 0) {
        firstVisibleItemScrollOffset.toFloat()
    } else {
        val visible = layoutInfo.visibleItemsInfo
        val avg = if (visible.isNotEmpty()) visible.sumOf { it.size }.toFloat() / visible.size else 180f
        (firstVisibleItemIndex * avg + firstVisibleItemScrollOffset).coerceAtMost(layoutInfo.viewportSize.height * 1.4f)
    }
    if (distance > 4f) {
        animateScrollBy(-distance, tween(durationMillis = 280, easing = TopGlideEasing))
    }
    if (firstVisibleItemIndex > 0 || firstVisibleItemScrollOffset > 0) {
        scrollToItem(0, 0)
    }
}

internal suspend fun LazyGridState.smoothScrollToTop() {
    if (firstVisibleItemIndex == 0 && firstVisibleItemScrollOffset == 0) return
    if (firstVisibleItemIndex > 4) {
        scrollToItem(4, 0)
        withFrameNanos {}
    }
    val distance = if (firstVisibleItemIndex == 0) {
        firstVisibleItemScrollOffset.toFloat()
    } else {
        val visible = layoutInfo.visibleItemsInfo
        val avgRow = if (visible.isNotEmpty()) visible.sumOf { it.size.height }.toFloat() / visible.size else 120f
        (avgRow * 2.2f + firstVisibleItemScrollOffset).coerceAtMost(layoutInfo.viewportSize.height * 1.4f)
    }
    if (distance > 4f) {
        animateScrollBy(-distance, tween(durationMillis = 280, easing = TopGlideEasing))
    }
    if (firstVisibleItemIndex > 0 || firstVisibleItemScrollOffset > 0) {
        scrollToItem(0, 0)
    }
}

/** 加强封面主色：把饱和度夹在 [0.55, 0.90]、亮度夹在 [0.38, 0.52]，保证灰暗封面也能染色且白字始终高对比。 */
internal fun enrichStageTone(tone: Color): Color {
    val (h, s, v) = rgbToHsv(tone.red, tone.green, tone.blue)
    return hsvToColor(h, s.coerceIn(0.55f, 0.90f), v.coerceIn(0.38f, 0.52f))
}

/** 旋转色相得到同系邻近色，用于底部第二道电影光晕。 */
internal fun shiftHue(tone: Color, degrees: Float): Color {
    val (h, s, v) = rgbToHsv(tone.red, tone.green, tone.blue)
    return hsvToColor((h + degrees + 360f) % 360f, s, v)
}

private fun rgbToHsv(r: Float, g: Float, b: Float): Triple<Float, Float, Float> {
    val max = maxOf(r, g, b)
    val min = minOf(r, g, b)
    val delta = max - min
    val h = when {
        delta <= 1e-5f -> 205f
        max == r -> 60f * (((g - b) / delta) % 6f)
        max == g -> 60f * (((b - r) / delta) + 2f)
        else -> 60f * (((r - g) / delta) + 4f)
    }.let { if (it < 0f) it + 360f else it }
    val s = if (max <= 1e-5f) 0f else delta / max
    return Triple(h, s, max)
}

private fun hsvToColor(h: Float, s: Float, v: Float): Color {
    val c = v * s
    val x = c * (1f - abs((h / 60f) % 2f - 1f))
    val m = v - c
    val (r, g, b) = when {
        h < 60f -> Triple(c, x, 0f)
        h < 120f -> Triple(x, c, 0f)
        h < 180f -> Triple(0f, c, x)
        h < 240f -> Triple(0f, x, c)
        h < 300f -> Triple(x, 0f, c)
        else -> Triple(c, 0f, x)
    }
    return Color((r + m).coerceIn(0f, 1f), (g + m).coerceIn(0f, 1f), (b + m).coerceIn(0f, 1f), 1f)
}
