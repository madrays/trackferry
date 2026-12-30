package com.trackferry.nativeapp.design

import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.Density
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

class LiquidGlassMotionTest {
    private val clock = BroadcastFrameClock()
    private val scope = CoroutineScope(Dispatchers.Unconfined + clock)
    private var now = 0L
    private val motion = JellyPhysicsState(scope, 0) { true }
    private val glass = DockGlass(motion, 4, 1f)

    @After fun close() = scope.cancel()

    private fun tick() {
        now += 16_666_667L
        clock.sendFrame(now)
    }

    private fun settle() {
        repeat(120) {
            if (!clock.hasAwaiters) return
            tick()
        }
        assertFalse("收敛后仍持续请求帧", clock.hasAwaiters)
    }

    private fun lens(width: Float = 290f, height: Float = 62f) =
        glass.frame(Size(width, height), Density(1f))

    @Test fun liftRoundsThePadAndDraggingStretchesItInEitherDirection() {
        val rest = lens()
        assertEquals(0f, rest.dispersion, 0f)
        motion.press(0)
        settle()
        val held = lens()
        assertTrue(held.centerY < rest.centerY)
        assertTrue(held.scaleY > held.scaleX && held.scaleX > 1f)
        assertTrue(held.zoom > rest.zoom && held.dispersion > 0f)
        motion.drag(2.25f, 0f, 0f)
        val right = lens()
        assertEquals(4f + 2.75f * 70.5f, right.centerX, 0.01f)
        assertTrue(right.scaleX > held.scaleX && right.stretch > 0f)
        assertTrue(right.dispersion > held.dispersion)
        motion.drag(1.25f, 0f, 0f)
        assertTrue(lens().stretch < 0f)
        motion.release(0)
        settle()
        assertEquals(rest, lens())
    }

    @Test fun newPressImmediatelyReversesAnUnfinishedSnap() {
        motion.press(3)
        motion.release(3)
        repeat(6) { tick() }
        val moving = lens()
        assertTrue(moving.stretch > 0f)
        motion.press(0)
        tick()
        assertTrue(lens().centerX < moving.centerX)
        motion.drag(0.5f, 0f, 0f)
        motion.release(1)
        settle()
        assertEquals(4f + 1.5f * 70.5f, lens().centerX, 0.01f)
        assertEquals(0f, motion.lift, 0f)
    }

    @Test fun disabledMotionFollowsTheFingerWithoutSchedulingFrames() {
        val still = JellyPhysicsState(scope, -1) { false }
        still.press(3)
        assertEquals(3f, still.lensOffsetX, 0f)
        still.drag(1.25f, 12f, 30f)
        assertEquals(1.25f, still.lensOffsetX, 0f)
        assertEquals(0f, still.lift, 0f)
        assertEquals(0f, still.stretch, 0f)
        still.release(-1)
        still.select(2)
        assertEquals(2f, still.lensOffsetX, 0f)
        assertFalse(clock.hasAwaiters)
    }

    @Test fun capsuleEndsContainTheWholeCurveDuringResizingAndOverdrag() {
        for (end in listOf(0, 3)) {
            motion.press(end)
            settle()
            for (direction in listOf(-1f, 1f)) {
                motion.drag(1.5f, 0f, 0f)
                motion.drag(end.toFloat(), if (end == 0) -120f else 120f, direction * 90f)
                repeat(12) {
                    tick()
                    for ((width, height) in listOf(290f to 62f, 200f to 62f, 128f to 55f)) {
                        val f = lens(width, height)
                        val outer = height / 2f
                        for (degrees in 0 until 360 step 10) {
                            val a = Math.toRadians(degrees.toDouble())
                            fun extent(n: Double, half: Float) =
                                (if (n < 0) -1 else 1) * (half - f.radius) + f.radius * n.toFloat()
                            val x = f.centerX + extent(cos(a), f.halfWidth) * f.scaleX
                            val y = f.centerY + extent(sin(a), f.halfHeight) * f.scaleY
                            val distance = hypot(x - x.coerceIn(outer, width - outer), y - outer)
                            assertTrue("端部超出胶囊 $f", distance < outer)
                        }
                    }
                }
            }
            motion.release(end)
            settle()
        }
    }

    @Test fun movingFaceKeepsTheBackdropVisibleAndSolidThemesKeepReadableLabels() {
        motion.press(0)
        settle()
        for (preset in ThemePreset.entries) {
            val p = DesignTokens.paletteFor(preset)
            val rest = p.dockLensBody
            val moving = rest.copy(alpha = rest.alpha * motion.faceStrength)
            // 两块相邻色带，按住后仍保留足够的色差。
            val red = moving.compositeOver(Color.Red)
            val blue = moving.compositeOver(Color.Blue)
            assertTrue(abs(red.red - blue.red) > 0.85f && abs(red.blue - blue.blue) > 0.85f)
            val fallback = p.glassColors(GlassLayer.Floating)
            val bases = listOf(
                p.glassFill.compositeOver(p.sheetSolid),
                fallback.top.compositeOver(p.waterBot),
                fallback.bottom.compositeOver(p.waterBot),
            )
            for (base in bases) for (face in listOf(rest, moving)) {
                val bg = face.compositeOver(base).luminance()
                val fg = p.dockSelectionInk.luminance()
                val contrast = (maxOf(bg, fg) + 0.05f) / (minOf(bg, fg) + 0.05f)
                assertTrue("$preset $contrast", contrast >= 4.5f)
            }
        }
    }
}
