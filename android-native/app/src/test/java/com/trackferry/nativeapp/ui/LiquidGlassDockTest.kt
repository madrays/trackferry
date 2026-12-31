package com.trackferry.nativeapp.ui

import android.app.Application
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.trackferry.nativeapp.design.DesignTokens
import com.trackferry.nativeapp.design.GlassColors
import com.trackferry.nativeapp.design.LocalGlassBlurEnabled
import com.trackferry.nativeapp.design.LocalHazeState
import com.trackferry.nativeapp.design.ThemePreset
import com.trackferry.nativeapp.design.TrackFerryTheme
import com.trackferry.nativeapp.design.floatingFill
import com.trackferry.nativeapp.model.PerformanceTier
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.hazeSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LiquidGlassDockTest {
    @get:Rule val rule = createComposeRule()
    private val capsule get() = rule.onNodeWithTag("dock.capsule", useUnmergedTree = true)
    private val lens get() = rule.onNodeWithTag("dock.lens", useUnmergedTree = true)
    private val search get() = rule.onNodeWithContentDescription(RootTab.Search.label)

    @Test @Config(sdk = [28])
    fun narrowRtlDockKeepsItsTargetsAndCancellingRestoresTheSelection() {
        val selected = mutableStateOf(RootTab.Home)
        val choices = mutableListOf<RootTab>()
        rule.setContent {
            TrackFerryTheme(ThemePreset.Paper) {
                CompositionLocalProvider(
                    LocalLayoutDirection provides LayoutDirection.Rtl,
                    LocalDensity provides Density(LocalDensity.current.density, 1.35f),
                    LocalGlassBlurEnabled provides false,
                ) {
                    Box(Modifier.width(320.dp - DesignTokens.Layout.dockHorizontalMarginDp * 2)) {
                        FloatingLiquidDock(selected.value, {}, { choices += it; selected.value = it })
                    }
                }
            }
        }
        for (tab in RootTab.entries.filter { it != RootTab.Search }) {
            rule.onNodeWithText(tab.label).assertHasClickAction().assertWidthIsAtLeast(DesignTokens.Layout.trackCoverSizeDp)
            val lines = mutableListOf<TextLayoutResult>()
            rule.onNodeWithText(tab.label, useUnmergedTree = true)
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(lines) }
            val text = lines.single()
            assertTrue("$tab ${text.size} paragraph=${text.multiParagraph.width}×${text.multiParagraph.height} " +
                "line=${text.getLineRight(0) - text.getLineLeft(0)}", !text.hasVisualOverflow)
        }
        val home = lens.fetchSemanticsNode().boundsInRoot.center.x
        assertTrue(home > capsule.fetchSemanticsNode().boundsInRoot.center.x)
        capsule.performTouchInput {
            down(Offset(width * 0.85f, centerY))
            moveTo(Offset(width * 0.12f, centerY))
            cancel()
        }
        rule.mainClock.advanceTimeBy(1_200L)
        rule.onNodeWithText(RootTab.Home.label).assertIsSelected()
        assertEquals(home, lens.fetchSemanticsNode().boundsInRoot.center.x, 1f)
        capsule.performTouchInput { click(Offset(width * 0.12f, centerY)) }
        rule.mainClock.advanceTimeBy(1_200L)
        rule.onNodeWithText(RootTab.More.label).assertIsSelected()
        assertTrue(lens.fetchSemanticsNode().boundsInRoot.center.x < capsule.fetchSemanticsNode().boundsInRoot.center.x)
        capsule.performTouchInput {
            down(Offset(width * 0.12f, centerY))
            moveTo(Offset(width * 0.62f, centerY))
            up()
        }
        rule.onNodeWithText(RootTab.Library.label).assertIsSelected()
        search.performClick()
        search.assertIsSelected()
        lens.assertDoesNotExist()
        capsule.performTouchInput { down(center); moveTo(centerRight); cancel() }
        lens.assertDoesNotExist()
        rule.runOnIdle { assertEquals(listOf(RootTab.More, RootTab.Library, RootTab.Search), choices) }
    }

    @Test @Config(sdk = [31, 35])
    fun patternedBackgroundAndLightweightFallbackKeepTheSameDragAndFoldActions() {
        val tier = mutableStateOf(PerformanceTier.Balanced)
        val selected = mutableStateOf(RootTab.Library)
        val folded = mutableStateOf(false)
        val choices = mutableListOf<RootTab>()
        var fill = GlassColors(Color.Transparent, Color.Transparent)
        rule.setContent {
            TrackFerryTheme(ThemePreset.Night) {
                val enabled = tier.value.enableGlassBlur
                val source = remember(enabled) { if (enabled) HazeState() else null }
                CompositionLocalProvider(LocalGlassBlurEnabled provides enabled, LocalHazeState provides source) {
                    fill = floatingFill()
                    Box(Modifier.width(320.dp).height(DesignTokens.Layout.dockHeightDp)) {
                        if (source != null) {
                            Box(Modifier.matchParentSize().hazeSource(state = source)
                                .background(Brush.horizontalGradient(listOf(Color.Red, Color.Blue, Color.Green))))
                        }
                        FloatingLiquidDock(
                            selected.value, {}, { choices += it; selected.value = it },
                            folded = folded.value,
                            foldProgress = if (folded.value) 1f else 0f,
                            onExpandDock = { folded.value = false },
                        )
                    }
                }
            }
        }
        val sampled = rule.runOnIdle {
            assertTrue(fill.top.alpha < 1f && fill.bottom.alpha < 1f)
            fill
        }
        capsule.performTouchInput {
            down(Offset(width * 0.35f, centerY))
            moveTo(Offset(width * 0.85f, centerY))
            moveTo(Offset(width * 0.62f, centerY))
            up()
        }
        rule.onNodeWithText(RootTab.Charts.label).assertIsSelected()
        rule.runOnIdle { folded.value = true }
        lens.assertDoesNotExist()
        search.assertHasClickAction()
        capsule.performTouchInput { click() }
        lens.assertIsDisplayed()
        rule.onNodeWithText(RootTab.Charts.label).assertIsSelected()
        rule.runOnIdle { tier.value = PerformanceTier.Low }
        rule.runOnIdle {
            assertTrue(fill.top.alpha > sampled.top.alpha && fill.top.alpha < 1f)
            assertTrue(fill.bottom.alpha > sampled.bottom.alpha && fill.bottom.alpha < 1f)
            assertTrue(fill.top != fill.bottom)
        }
        capsule.performTouchInput { down(center); moveBy(Offset(0f, height.toFloat())); up() }
        rule.onNodeWithText(RootTab.Home.label).performClick()
        rule.runOnIdle {
            assertEquals(listOf(RootTab.Charts, RootTab.Home), choices)
            tier.value = PerformanceTier.High
        }
        rule.runOnIdle { assertEquals(sampled, fill) }
        rule.onNodeWithText(RootTab.Home.label).assertIsSelected()
        lens.assertIsDisplayed()
    }
}
