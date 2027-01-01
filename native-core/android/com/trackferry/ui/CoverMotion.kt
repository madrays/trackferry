package com.trackferry.ui

import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.*
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import androidx.compose.ui.util.lerp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.atan2

/** 只登记正在播放的封面。列表缩略图和倒影不参加。 */
internal val LocalCoverMotion = compositionLocalOf<CoverMotion?> { null }

internal enum class CoverPlace { Player, Bar, Hero, Lyrics }

internal data class CoverFrame(val center: Offset, val size: Size, val radius: Float, val degrees: Float) {
    fun toward(end: CoverFrame, t: Float): CoverFrame {
        val turn = (end.degrees - degrees + 540f) % 360f - 180f
        return CoverFrame(lerp(center, end.center, t), lerp(size, end.size, t),
            lerp(radius, end.radius, t), degrees + turn * t)
    }
}

/** 画面中始终只画一份原图。换位置时把这层提到页面外，避开列表、胶囊和页面的裁切。 */
internal class CoverMotion(private val scope: CoroutineScope, val art: GraphicsLayer, private val backing: GraphicsLayer?) {
    private var decorated: CoverPlace? = null
    private var outgoing: CoverFrame? = null
    private var coords: LayoutCoordinates? = null
    private var corner = 0f
    private var place: CoverPlace? = null
    private var last: CoverFrame? = null
    private var previous: CoverFrame? = null
    private var from: CoverFrame? = null
    private var job: Job? = null
    private var shown: CoverFrame? = null
    var progress by mutableFloatStateOf(1f)
        private set

    val moving by derivedStateOf { progress < 1f }

    fun frame(): CoverFrame? {
        // 退场页保活时仍 attached，但其布局已收成零。起点必须取最后一次可见测量。
        if (!moving) return last
        val end = coords?.takeIf { it.isAttached }?.frame(corner) ?: last ?: return null
        return from?.toward(end, progress) ?: end
    }

    fun place(slot: CoverPlace, at: LayoutCoordinates, radius: Float) {
        val bounds = at.frame(radius)
        if (place != slot) {
            val start = if (moving) shown ?: frame() else last
            previous = last
            outgoing = start.takeIf { place == decorated }
            place = slot
            if (start != null) move(start)
        }
        coords = at
        corner = radius
        last = bounds
    }

    // 电视转场只保留离开前最后一帧的唱片或光晕，不留旧页面和焦点。
    fun paintBacking(scope: DrawScope, paint: DrawScope.() -> Unit) = with(scope) {
        if (backing == null || moving) paint() else {
            decorated = place
            backing.alpha = 1f
            backing.record { paint() }
            drawLayer(backing)
        }
    }

    fun drawBacking(scope: DrawScope, frame: CoverFrame) {
        shown = frame
        val start = outgoing ?: return
        val layer = backing ?: return
        val scale = frame.size.width / start.size.width
        layer.alpha = 1f - progress
        with(scope) {
            translate(frame.center.x, frame.center.y) {
                scale(scale, scale, Offset.Zero) {
                    translate(-layer.size.width / 2f, -layer.size.height / 2f) { drawLayer(layer) }
                }
            }
        }
    }

    private fun move(start: CoverFrame) {
        job?.cancel()
        from = start
        shown = start
        progress = 0f
        job = scope.launch {
            animate(0f, 1f, animationSpec = tween(300)) { value, _ -> progress = value }
        }
    }

    /** 上滑和预测返回先跟手。反向、取消或换页都从手指停下的那一帧接着走。 */
    fun preview(fraction: Float) {
        val goal = previous ?: return
        job?.cancel()
        outgoing = null
        from = goal
        progress = 1f - fraction.coerceIn(0f, 1f)
    }

    fun cancelPreview() {
        if (progress < 1f && job?.isActive != true) move(frame() ?: return)
    }
}

@Composable
internal fun rememberCoverMotion(enabled: Boolean, withBacking: Boolean = false): CoverMotion? {
    if (!enabled) return null
    val scope = rememberCoroutineScope()
    val art = rememberGraphicsLayer()
    val backing = if (withBacking) rememberGraphicsLayer() else null
    return remember(scope, art, backing) { CoverMotion(scope, art, backing) }
}

private fun LayoutCoordinates.frame(radius: Float): CoverFrame {
    val w = size.width.toFloat()
    val h = size.height.toFloat()
    val origin = positionInRoot()
    val x = localToRoot(Offset(w, 0f)) - origin
    val y = localToRoot(Offset(0f, h)) - origin
    return CoverFrame(origin + (x + y) / 2f, Size(x.getDistance(), y.getDistance()),
        radius * x.getDistance() / w, atan2(x.y, x.x) * (180f / kotlin.math.PI.toFloat()))
}

@Composable
internal fun Modifier.playingCover(slot: CoverPlace, shape: Shape, rim: Color = Color.Transparent): Modifier {
    val flight = LocalCoverMotion.current
    if (flight == null) return if (rim == Color.Transparent) clip(shape) else clip(shape).border(1.dp, rim, shape)
    val density = LocalDensity.current
    val direction = LocalLayoutDirection.current
    return onGloballyPositioned { coords ->
        if (coords.size.width > 0 && coords.size.height > 0) {
            val outline = shape.createOutline(coords.size.toSize(), direction, density)
            val corner = (outline as? Outline.Rounded)?.roundRect?.topLeftCornerRadius?.x ?: 0f
            flight.place(slot, coords, corner)
        }
    }.clip(shape).drawWithContent {
        val layer = flight.art
        layer.record { this@drawWithContent.drawContent() }
        if (!flight.moving) {
            drawLayer(layer)
            if (rim != Color.Transparent) {
                val outline = shape.createOutline(size, layoutDirection, this)
                drawOutline(outline, rim, style = Stroke(2.dp.toPx()))
            }
        }
    }
}

@Composable
internal fun CoverOverlay(flight: CoverMotion?, rim: Color = Color.Transparent) {
    if (flight == null) return
    val clip = remember { Path() }
    Canvas(Modifier.fillMaxSize()) {
        if (flight.progress == 1f) return@Canvas
        val pose = flight.frame() ?: return@Canvas
        val layer = flight.art
        val raw = layer.size
        if (raw.width == 0 || raw.height == 0) return@Canvas
        flight.drawBacking(this, pose)
        val radius = CornerRadius(pose.radius)
        val topLeft = pose.center - pose.size.center
        clip.rewind()
        clip.addRoundRect(RoundRect(Rect(topLeft, pose.size), radius))
        rotate(pose.degrees, pose.center) {
            clipPath(clip) {
                translate(topLeft.x, topLeft.y) {
                    scale(pose.size.width / raw.width, pose.size.height / raw.height, Offset.Zero) { drawLayer(layer) }
                }
                if (rim != Color.Transparent) drawRoundRect(rim, topLeft, pose.size, radius, style = Stroke(2.dp.toPx()))
            }
        }
    }
}
