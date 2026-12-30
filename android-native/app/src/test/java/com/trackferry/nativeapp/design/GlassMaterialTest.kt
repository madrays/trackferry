package com.trackferry.nativeapp.design

import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class GlassMaterialTest {
    private val themes = ThemePreset.entries.map(DesignTokens::paletteFor)

    private fun readable(ink: Color, surface: Color) {
        val a = ink.compositeOver(surface).luminance()
        val b = surface.luminance()
        val contrast = (maxOf(a, b) + 0.05f) / (minOf(a, b) + 0.05f)
        assertTrue("$ink on $surface = $contrast", contrast >= 4.5f)
    }

    @Test fun foregroundAndActionsKeepContrastOnBothEndsOfTheGradient() {
        for (p in themes) {
            for (canvas in listOf(p.waterTop, p.bg)) {
                val card = p.glassColors(GlassLayer.Card).top.compositeOver(canvas)
                val inset = p.glassColors(GlassLayer.Inset).bottom.compositeOver(card)
                readable(p.ink2, inset)
                for ((layer, ink) in listOf(
                    GlassLayer.Primary to p.inkOnStone,
                    GlassLayer.Inverse to p.inkInv,
                    GlassLayer.Control to p.ink,
                    GlassLayer.Selected to p.inkBright,
                    GlassLayer.Field to p.ink,
                    GlassLayer.Warning to p.errorInk(),
                    GlassLayer.Danger to Color.White,
                )) {
                    val fill = p.glassColors(layer)
                    for (tint in listOf(fill.top, fill.bottom)) {
                        assertTrue(tint.alpha > 0f && tint.alpha < 1f)
                        readable(ink, tint.compositeOver(inset))
                    }
                }
            }
        }
    }

    @Test fun textIsIsolatedFromAnUnblurredListAndTintedOverABlurredCover() {
        for (p in themes) {
            for (layer in listOf(GlassLayer.Sheet, GlassLayer.Notice, GlassLayer.Error)) {
                val live = p.glassColors(layer, blurred = true)
                val fallback = p.glassColors(layer)
                for ((clear, dense) in listOf(live.top to fallback.top, live.bottom to fallback.bottom)) {
                    assertTrue(clear.alpha < dense.alpha && dense.alpha < 1f)
                    val white = dense.compositeOver(Color.White)
                    val black = dense.compositeOver(Color.Black)
                    assertTrue(white.red - black.red < 0.16f)
                    for (image in listOf(Color.White, Color.Black, Color.Red, Color.Blue)) {
                        readable(p.ink, clear.compositeOver(image))
                        readable(p.ink, dense.compositeOver(image))
                    }
                }
            }
            val card = p.glassColors(GlassLayer.Card)
            val inner = p.glassColors(GlassLayer.Inset)
            assertTrue(inner.top.alpha < card.top.alpha)
            assertTrue(card.top.alpha < p.glassColors(GlassLayer.Sheet, true).top.alpha)
            assertTrue(p.glassColors(GlassLayer.Control).top.alpha < p.glassColors(GlassLayer.Selected).top.alpha)
            assertEquals(Color.Transparent, p.glassColors(GlassLayer.Quiet).top)
        }
    }

    @Test fun sheetWithoutBlurKeepsTheGradientButObscuresUnderlyingText() {
        for (p in themes) {
            val fallback = p.glassColors(GlassLayer.Sheet)
            assertTrue(fallback.top.copy(alpha = 1f) != fallback.bottom.copy(alpha = 1f))
            for (tint in listOf(fallback.top, fallback.bottom)) {
                val light = tint.compositeOver(Color.White)
                val dark = tint.compositeOver(Color.Black)
                assertTrue(maxOf(light.red - dark.red, light.green - dark.green, light.blue - dark.blue) < 0.03f)
                readable(p.ink2, light)
                readable(p.ink2, dark)
            }
        }
    }

    @Test fun windowSheetAndPageNeverSampleEachOther() {
        assertFalse(canSampleGlass(30, true, true, false))
        assertFalse(canSampleGlass(35, false, true, false))
        assertFalse(canSampleGlass(35, true, false, false))
        assertFalse(canSampleGlass(35, true, true, true))
        assertTrue(canSampleGlass(31, true, true, false))
        assertEquals(BackdropTarget.Page, visibleBackdrop(true, 0, false, false))
        assertEquals(BackdropTarget.Sheet, visibleBackdrop(true, 0, true, false))
        for (depth in 1..2) {
            assertEquals(BackdropTarget.Window, visibleBackdrop(true, depth, true, false))
            assertEquals(BackdropTarget.None, visibleBackdrop(false, depth, true, false))
        }
        assertEquals(BackdropTarget.None, visibleBackdrop(true, 0, true, true))
    }

    @Test fun overlappingPressesCancelIndependentlyAndRecycledRowsForgetOldTouches() {
        val feedback = PressFeedback()
        val first = PressInteraction.Press(Offset.Zero)
        val second = PressInteraction.Press(Offset.Zero)
        assertSame(first, feedback.accept(first))
        assertNull(feedback.accept(second))
        assertNull(feedback.accept(PressInteraction.Cancel(first)))
        val release = PressInteraction.Release(second)
        assertSame(release, feedback.accept(release))
        assertNull(feedback.accept(release))
        assertSame(first, feedback.accept(first))
        feedback.reset()
        assertNull(feedback.accept(PressInteraction.Release(first)))
        assertSame(second, feedback.accept(second))
        val cancel = PressInteraction.Cancel(second)
        assertSame(cancel, feedback.accept(cancel))
        assertEquals(1f, pressScaleFor(48f, 1.5f, 0f), 0f)
        assertEquals(pressScaleFor(48f, 1.5f, 1f), pressScaleFor(144f, 4.5f, 1f), 0f)
        assertTrue(pressScaleFor(320f, 1.5f, 1f) > pressScaleFor(48f, 1.5f, 1f))
    }

    @Test fun reversingAPullInterruptsTheReturnAndReducedMotionNeedsNoFrames() {
        val clock = BroadcastFrameClock()
        val scope = CoroutineScope(Dispatchers.Unconfined + clock)
        try {
            val drag = DragOffset(scope) { true }
            drag.pullBy(90f)
            drag.pullBy(-140f)
            drag.pullBy(8f)
            assertEquals(8f, drag.px, 0f)
            drag.release()
            clock.sendFrame(1L)
            clock.sendFrame(32_000_001L)
            val current = drag.px
            assertTrue(current > 0f && current < 8f)
            drag.pullBy(12f)
            clock.sendFrame(64_000_001L)
            assertEquals(current + 12f, drag.px, 0.001f)
            drag.release()
            repeat(100) { clock.sendFrame(80_000_001L + it * 16_000_000L) }
            assertEquals(0f, drag.px, 0.001f)
            assertFalse(clock.hasAwaiters)
            val still = DragOffset(scope) { false }
            still.move(50f)
            still.release()
            assertEquals(0f, still.px, 0f)
            assertFalse(clock.hasAwaiters)
        } finally {
            scope.cancel()
        }
    }
}
