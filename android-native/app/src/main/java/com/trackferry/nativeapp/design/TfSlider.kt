package com.trackferry.nativeapp.design

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput

/**
 * 1:1 复刻 PWA `app.css:973` 的精致纤细滑块：
 * 4dp 圆角细轨 + 16dp 精致纯圆滑块带柔和阴影，彻底取代厚重丑陋的 Material 3 默认大粗块 Slider。
 */
@Composable
fun TfSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    valueRange: ClosedFloatingPointRange<Float> = 0f..1f,
    activeColor: Color? = null,
    trackColor: Color? = null,
    thumbColor: Color? = null,
    onValueChangeFinished: (() -> Unit)? = null,
    enabled: Boolean = true,
    label: String? = null,
) {
    val p = LocalPalette.current
    val resolvedActive = if (enabled) activeColor ?: p.ink.copy(alpha = 0.85f) else p.ink3
    val resolvedTrack = trackColor ?: p.ink.copy(alpha = 0.20f)
    val resolvedThumb = if (enabled) thumbColor ?: p.inkBright else p.ink3
    val changeValue by rememberUpdatedState(onValueChange)
    val finished by rememberUpdatedState(onValueChangeFinished)
    val thumb = DesignTokens.Layout.trackCoverRadiusDp
    var touching by remember(valueRange, enabled) { mutableStateOf(false) }
    var dragging by remember(valueRange, enabled) { mutableStateOf(false) }
    val lift by animateFloatAsState(
        targetValue = if (touching || dragging) 1f else 0f,
        animationSpec = tween(100),
        label = "SliderTouch",
    )

    val span = (valueRange.endInclusive - valueRange.start).coerceAtLeast(0.0001f)
    val fraction = ((value - valueRange.start) / span).coerceIn(0f, 1f)

    fun dispatchAt(x: Float, width: Int, radius: Float) {
        val fraction = ((x - radius) / (width - 2f * radius).coerceAtLeast(1f)).coerceIn(0f, 1f)
        changeValue(valueRange.start + fraction * span)
    }

    Canvas(
        modifier = modifier
            .fillMaxWidth()
            .height(DesignTokens.Layout.folderRowIconDp)
            .semantics {
                if (label != null) contentDescription = label
                progressBarRangeInfo = ProgressBarRangeInfo(value.coerceIn(valueRange), valueRange)
                if (!enabled) disabled() else setProgress {
                    changeValue(it.coerceIn(valueRange))
                    finished?.invoke()
                    true
                }
            }
            .pointerInput(valueRange, enabled) {
                if (!enabled) return@pointerInput
                detectTapGestures(onPress = {
                    touching = true
                    try {
                        tryAwaitRelease()
                    } finally {
                        touching = false
                    }
                }) { offset ->
                    dispatchAt(offset.x, size.width, thumb.toPx())
                    finished?.invoke()
                }
            }
            .pointerInput(valueRange, enabled) {
                if (!enabled) return@pointerInput
                detectHorizontalDragGestures(
                    onDragStart = { dragging = true },
                    onDragCancel = { dragging = false },
                    onDragEnd = {
                        dragging = false
                        finished?.invoke()
                    },
                    onHorizontalDrag = { change, _ ->
                        change.consume()
                        dispatchAt(change.position.x, size.width, thumb.toPx())
                    },
                )
            },
    ) {
        val thumbRadius = thumb.toPx()
        val trackHeight = DesignTokens.Layout.dockCapsulePaddingDp.toPx()
        val trackY = size.height / 2f - trackHeight / 2f
        val startX = thumbRadius
        val endX = (size.width - thumbRadius).coerceAtLeast(startX + 1f)
        val usableWidth = endX - startX
        val thumbX = startX + usableWidth * fraction
        val centerY = size.height / 2f
        val corner = CornerRadius(trackHeight / 2f, trackHeight / 2f)

        // 底轨
        drawRoundRect(
            color = resolvedTrack,
            topLeft = Offset(startX, trackY),
            size = Size(usableWidth, trackHeight),
            cornerRadius = corner,
        )
        // 已选轨道
        if (fraction > 0.001f) {
            drawRoundRect(
                color = resolvedActive,
                topLeft = Offset(startX, trackY),
                size = Size(usableWidth * fraction, trackHeight),
                cornerRadius = corner,
            )
        }
        // 只放大滑块的视觉范围，触点和数值映射仍用原来的半径。
        val visualRadius = thumbRadius * (1f + 0.15f * lift)
        if (lift > 0f) drawCircle(
            color = p.stone.copy(alpha = 0.14f * lift),
            radius = thumbRadius * (1f + 0.85f * lift),
            center = Offset(thumbX, centerY),
        )
        drawCircle(
            color = Color.Black.copy(alpha = if (p.isDark) 0.36f else 0.18f),
            radius = visualRadius + DesignTokens.Layout.space2xsDp.toPx(),
            center = Offset(thumbX, centerY + DesignTokens.Layout.hairlineDp.toPx()),
        )
        // 16dp 纯圆精致滑块
        drawCircle(
            color = resolvedThumb,
            radius = visualRadius,
            center = Offset(thumbX, centerY),
        )
    }
}
