package com.trackferry.nativeapp.design

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * 1:1 移植自 `web/src/components/jelly.ts` 的二阶弹簧模型。
 *
 * @param k 弹簧刚度系数
 * @param ring 阻尼比（< 1 会产生欠阻尼回弹，越小余震越持久）
 * @param initial 初始位置
 */
class SecondOrderSpring(
    private val k: Float,
    ring: Float,
    initial: Float = 0f,
) {
    private val c: Float = 2f * sqrt(k) * ring

    var x: Float = initial
        private set
    var to: Float = initial
    var v: Float = 0f
        private set

    fun step(dt: Float) {
        v += (-k * (x - to) - c * v) * dt
        x += v * dt
    }

    fun set(value: Float) {
        x = value
        to = value
        v = 0f
    }

    /** 同向叠加位移时保留回落速度，避免高频触点每次都重置阻尼。 */
    fun displace(delta: Float, limit: Float) {
        if ((x - to) * delta < 0f) set(to)
        x = (x + delta).coerceIn(to - limit, to + limit)
    }

    val calm: Boolean
        get() = abs(x - to) < 0.002f && abs(v) < 0.02f
}

/**
 * 横向以从左数的格为单位。折叠和改宽只改变一格有多宽，不再逐帧追赶旧的像素位置。
 * 手指直接接管中心，拖动的伸展量独立回落；松手后才由位置弹簧吸到目标格。
 */
@Stable
internal class JellyPhysicsState(
    private val scope: CoroutineScope,
    initialSlot: Int,
    private val animationsEnabled: () -> Boolean = { android.animation.ValueAnimator.areAnimatorsEnabled() },
) {
    private val xSpring = SecondOrderSpring(DesignTokens.Motion.springSnapStiffness, 0.78f, initialSlot.coerceAtLeast(0).toFloat())
    private val stretchSpring = SecondOrderSpring(440f, 0.91f)
    private val tallSpring = SecondOrderSpring(300f, 0.42f, 1f)
    private val liftSpring = SecondOrderSpring(380f, 0.8f)
    private val pxSpring = SecondOrderSpring(320f, 0.6f)
    private val pySpring = SecondOrderSpring(260f, 0.46f)
    private val springs = arrayOf(xSpring, stretchSpring, tallSpring, liftSpring, pxSpring, pySpring)
    private var frameJob: Job? = null
    private var placed = initialSlot >= 0
    private var held = false

    var lensOffsetX by mutableFloatStateOf(xSpring.x)
        private set
    var lensOffsetY by mutableFloatStateOf(0f)
        private set
    var lensScaleX by mutableFloatStateOf(1f)
        private set
    var lensScaleY by mutableFloatStateOf(1f)
        private set
    var lift by mutableFloatStateOf(0f)
        private set
    var stretch by mutableFloatStateOf(0f)
        private set

    var boxOffsetX by mutableFloatStateOf(0f)
        private set
    var boxOffsetY by mutableFloatStateOf(0f)
        private set
    var boxScaleX by mutableFloatStateOf(1f)
        private set
    var boxScaleY by mutableFloatStateOf(1f)
        private set

    fun select(slot: Int) {
        if (held) return
        if (slot < 0) {
            // 搜索在胶囊外。下次按下时直接出现在指下。
            placed = false
            settle()
        } else if (!placed || xSpring.to != slot.toFloat()) {
            aim(slot)
            wake()
        }
    }

    private fun aim(slot: Int) {
        if (!placed) {
            placed = true
            xSpring.set(slot.toFloat())
            publish()
        } else {
            if (xSpring.v * (slot - xSpring.x) < 0f) xSpring.set(xSpring.x)
            xSpring.to = slot.toFloat()
        }
    }

    fun press(slot: Int) {
        held = true
        aim(slot)
        wake()
    }

    fun drag(slot: Float, overX: Float, dy: Float) {
        // 直接定位会清除 x 的速度。单独积累指尖走过的距离，反向时丢掉上次的拉力。
        stretchSpring.displace((slot - xSpring.to) * 1.6f, limit = 1f)
        xSpring.set(slot)
        pxSpring.to = softClamp(overX, 7f)
        pySpring.to = softClamp(dy, 9f)
        wake(followFinger = true)
    }

    fun release(slot: Int) {
        held = false
        pxSpring.to = 0f
        pySpring.to = 0f
        if (slot < 0) {
            select(slot)
            return
        }
        aim(slot)
        wake()
    }

    fun stop() {
        frameJob?.cancel()
        frameJob = null
    }

    fun iconProximity(slot: Int): Float = max(0f, 1f - abs(slot - lensOffsetX) / 0.9f) * lift

    private fun softClamp(v: Float, most: Float): Float =
        most * tanh(v / (most * 9f))

    private val pull: Float
        get() = (stretchSpring.x + xSpring.v / 12f).coerceIn(-1f, 1f)

    private val raisedHeight get() = 1f + 0.055f * liftSpring.to

    private fun settle() {
        stop()
        xSpring.set(xSpring.to)
        stretchSpring.set(0f)
        tallSpring.set(1f)
        liftSpring.set(0f)
        pxSpring.set(0f)
        pySpring.set(0f)
        publish()
    }

    private fun wake(followFinger: Boolean = false) {
        if (!animationsEnabled()) {
            settle()
            return
        }
        if (followFinger) publish()
        if (frameJob?.isActive == true) return
        frameJob = scope.launch {
            var last = 0L
            do {
                val calm = withFrameNanos { now ->
                    // 从静止接手的第一帧就开始响应，之后按实际帧间隔积分。
                    var dt = if (last == 0L) 1f / 120f else min(0.034f, (now - last) / 1_000_000_000f)
                    last = now
                    while (dt > 0f) {
                        val step = min(dt, 0.004f)
                        liftSpring.to = when {
                            held -> 1f
                            abs(xSpring.x - xSpring.to) > 0.1f -> 0.66f
                            else -> 0f
                        }
                        tallSpring.to = raisedHeight - 0.075f * abs(pull)
                        for (s in springs) s.step(step)
                        dt -= step
                    }
                    // 长按不动也能停帧。松开、继续拖或换向时才重新唤醒。
                    val done = springs.all { it.calm }
                    if (done) {
                        for (s in springs) s.set(s.to)
                        // 目标高度也受上一子步的速度影响，停帧时去掉残余伸展。
                        tallSpring.set(raisedHeight)
                    }
                    publish()
                    done
                }
            } while (!calm)
            frameJob = null
        }
    }

    private fun publish() {
        val l = liftSpring.x.coerceIn(0f, 1f)
        val y = pySpring.x
        val p = pxSpring.x
        val grow = 1f + 0.014f * l

        lift = l
        stretch = pull
        lensOffsetX = xSpring.x
        lensOffsetY = y * 0.55f
        lensScaleX = 1f + 0.024f * l + 0.15f * abs(stretch)
        lensScaleY = tallSpring.x
        boxOffsetX = p
        boxOffsetY = y * 0.4f
        boxScaleX = grow + abs(p) * 0.003f - abs(y) * 0.002f
        boxScaleY = grow - abs(p) * 0.004f + abs(y) * 0.006f
    }
}

@Composable
internal fun rememberJellyPhysicsState(initialSlot: Int, rtl: Boolean): JellyPhysicsState {
    val scope = rememberCoroutineScope()
    val state = remember(scope, rtl) { JellyPhysicsState(scope, initialSlot) }
    DisposableEffect(state) {
        onDispose { state.stop() }
    }
    return state
}
