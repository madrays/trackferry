package com.trackferry.nativeapp.design

import androidx.compose.runtime.Stable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.unit.Density
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** 外壳、透镜面和折射共用同一套局部坐标。只有图层和绘制阶段读取弹簧。 */
@Stable
class DockGlass internal constructor(
    internal val motion: JellyPhysicsState,
    private val count: Int,
    internal val opacity: Float,
) {
    internal fun frame(size: Size, density: Density): DockLensFrame {
        val padding = with(density) { DesignTokens.Layout.dockCapsulePaddingDp.roundToPx().toFloat() }
        val slot = (size.width - padding * 2f).coerceAtLeast(1f) / count
        // 与 Compose 量出的透镜面一致，格中心则保留小数，避免等分取整的累积误差。
        val halfW = slot.roundToInt().coerceAtLeast(1) * 0.5f
        val halfH = (size.height * 0.5f - padding).coerceAtLeast(0.5f)
        val radius = minOf(halfW, halfH, with(density) { DesignTokens.Layout.dockLensRadiusDp.toPx() })
        val lift = motion.lift
        // 窄格的短轴在横向，按住时把一部分增高量分给宽度。
        val narrow = (0.5f + (halfH - halfW) / (padding * 2f).coerceAtLeast(1f)).coerceIn(0f, 1f)
        val round = narrow * 0.036f * lift
        val sx = motion.lensScaleX + round
        val sy = (motion.lensScaleY - round).coerceAtMost(1f + padding * 0.43f / halfH)
        val outerRadius = size.minDimension * 0.5f
        val safeRadius = (outerRadius - padding * 0.36f).coerceAtLeast(0f)
        val roomY = (safeRadius - halfH * sy).coerceAtLeast(0f)
        val dy = (motion.lensOffsetY - lift * padding * 0.19f).coerceIn(-roomY, roomY)

        // 首尾格在窄屏可能比高度还窄。用内外圆心距求可伸展的边界，给阴影留出空间。
        val cap = radius * minOf(sx, sy)
        val reach = (safeRadius - cap).coerceAtLeast(0f)
        val rise = abs(dy) + halfH * sy - cap
        val dx = sqrt((reach * reach - rise * rise).coerceAtLeast(0f))
        val end = (outerRadius + halfW * sx - cap - dx).coerceAtMost(size.width * 0.5f)
        val cx = padding + (motion.lensOffsetX + 0.5f) * slot
        return DockLensFrame(
            cx.coerceIn(end, size.width - end), size.height * 0.5f + dy,
            halfW, halfH, radius, sx, sy, lift, motion.stretch, opacity,
        )
    }
}

internal data class DockLensFrame(
    val centerX: Float,
    val centerY: Float,
    val halfWidth: Float,
    val halfHeight: Float,
    val radius: Float,
    val scaleX: Float,
    val scaleY: Float,
    val lift: Float,
    val stretch: Float,
    val opacity: Float,
) {
    val zoom get() = 0.028f + 0.072f * lift + 0.022f * abs(stretch)
    val dispersion get() = 0.014f * lift + 0.009f * abs(stretch)
}

internal val TrackFerryPalette.dockSelectionInk: Color
    get() = if (isDark) stoneHi else stoneDeep

// 浅色纯底也需要微弱的明暗差。运动时收掉大部分底色，折射留给背景层。
internal val TrackFerryPalette.dockLensBody: Color
    get() = if (isDark) lensRest.copy(alpha = 0.09f)
    else lerp(lensRest, stoneDeep, 0.13f).copy(alpha = 0.19f)

internal val JellyPhysicsState.faceStrength: Float get() = 1f - 0.67f * lift

/** 这层只画透镜的薄面、反光和接触阴影。纯色背景、旧系统和省电档也能辨认选中项。 */
internal fun Modifier.dockLensFace(
    glass: DockGlass,
    innerSize: Size,
    palette: TrackFerryPalette,
): Modifier = graphicsLayer {
    val pad = DesignTokens.Layout.dockCapsulePaddingDp.roundToPx().toFloat()
    val frame = glass.frame(Size(innerSize.width + pad * 2f, innerSize.height + pad * 2f), this)
    translationX = frame.centerX - pad - size.width * 0.5f
    translationY = frame.centerY - pad - size.height * 0.5f
    scaleX = frame.scaleX
    scaleY = frame.scaleY
}.spec("dock.lens", radius = DesignTokens.Layout.dockLensRadiusDp).drawWithCache {
    val radius = minOf(size.minDimension * 0.5f, DesignTokens.Layout.dockLensRadiusDp.toPx())
    val edge = DesignTokens.Glass.borderWidth.toPx().coerceAtLeast(1f)
    val corner = CornerRadius(radius)
    val inset = Offset(edge * 0.5f, edge * 0.5f)
    val inside = Size((size.width - edge).coerceAtLeast(0f), (size.height - edge).coerceAtLeast(0f))
    val innerCorner = CornerRadius((radius - edge * 0.5f).coerceAtLeast(0f))
    val stroke = Stroke(edge)
    val softStroke = Stroke(edge * 1.5f)
    val shade = if (palette.isDark) palette.bg else palette.ink
    val light = palette.glassRimStart
    val rest = palette.lensRest
    val face = Brush.verticalGradient(
        0f to rest.copy(alpha = if (palette.isDark) 0.16f else 0.36f),
        0.56f to palette.dockLensBody,
        1f to if (palette.isDark) rest.copy(alpha = 0.06f) else palette.stoneDeep.copy(alpha = 0.07f),
    )
    val glint = Brush.radialGradient(
        0f to palette.glassTopHighlight.copy(alpha = if (palette.isDark) 0.25f else 0.52f),
        1f to palette.glassTopHighlight.copy(alpha = 0f),
        center = Offset(size.width * 0.39f, -size.height * 0.35f),
        radius = size.height * 0.69f,
    )
    val rim = Brush.linearGradient(
        0f to light,
        0.36f to palette.glassRimEnd,
        0.74f to palette.glassRimMid,
        1f to light,
        start = Offset(size.width * 0.22f, 0f),
        end = Offset(size.width * 0.74f, size.height),
    )
    onDrawBehind {
        val lift = glass.motion.lift
        drawRoundRect(
            color = shade, topLeft = inset + Offset(0f, edge * (0.55f + 0.36f * lift)),
            size = inside, cornerRadius = innerCorner, alpha = 0.08f + 0.09f * lift, style = softStroke,
        )
        drawRoundRect(brush = face, cornerRadius = corner, alpha = glass.motion.faceStrength)
        drawRoundRect(brush = glint, cornerRadius = corner, alpha = 0.36f + 0.64f * lift)
        drawRoundRect(brush = rim, topLeft = inset, size = inside, cornerRadius = innerCorner,
            style = stroke, alpha = 0.61f + 0.39f * lift)
    }
}
