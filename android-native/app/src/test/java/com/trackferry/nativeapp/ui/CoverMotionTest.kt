package com.trackferry.nativeapp.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.trackferry.nativeapp.data.SandboxRepository
import com.trackferry.nativeapp.design.DesignTokens
import com.trackferry.nativeapp.design.ThemePreset
import com.trackferry.nativeapp.design.TrackFerryTheme
import com.trackferry.nativeapp.model.OutputKind
import com.trackferry.nativeapp.model.OutputTarget
import com.trackferry.nativeapp.model.PlaybackSnapshot
import com.trackferry.nativeapp.stage.ReflectedPlayerCover
import com.trackferry.ui.CoverMotion
import com.trackferry.ui.CoverOverlay
import com.trackferry.ui.LocalCoverMotion
import com.trackferry.ui.rememberCoverMotion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], application = android.app.Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CoverMotionTest {
    @get:Rule val rule = createComposeRule()

    @Test fun foldedBarIsRoundAndCancellingReturnsToTheSameSpot() {
        val track = SandboxRepository().library.value.tracks.first().copy(coverUrl = null)
        val output = OutputTarget("local", "本机", "", OutputKind.Local)
        val home = mutableStateOf(true)
        val layout = DesignTokens.Layout
        lateinit var motion: CoverMotion
        var pages = 0
        rule.mainClock.autoAdvance = false
        rule.setContent {
            TrackFerryTheme(ThemePreset.Night) {
                motion = checkNotNull(rememberCoverMotion(true))
                CompositionLocalProvider(LocalCoverMotion provides motion) {
                    Box(Modifier.fillMaxSize()) {
                        KeepAliveTabSlot(home.value, animateInitialMount = false) {
                            ReflectedPlayerCover(track.artwork, layout.playerCoverDp, layout.playerCoverRadiusDp, false,
                                Modifier.padding(layout.gutterDp), animateReflection = false)
                        }
                        if (!home.value) {
                            pages++
                            MiniNowBar(PlaybackSnapshot(queue = listOf(track)), output, {}, true, {}, {}, {}, {},
                                folded = true, foldProgress = 1f, modifier = Modifier.align(Alignment.BottomCenter))
                        }
                        CoverOverlay(motion)
                    }
                }
            }
        }
        fun step(ms: Long) {
            Snapshot.sendApplyNotifications()
            rule.mainClock.advanceTimeBy(ms)
            rule.waitForIdle()
        }
        fun frame() = rule.runOnIdle { checkNotNull(motion.frame()) }
        step(32)
        val start = frame()
        home.value = false
        step(32)
        val count = pages
        step(96)
        val middle = frame()
        step(320)
        val end = frame()
        assertTrue(start.center.y < middle.center.y && middle.center.y < end.center.y)
        assertEquals(end.size.width / 2f, end.radius, .01f)
        assertEquals(count, pages)
        rule.runOnIdle { motion.preview(.5f) }
        assertEquals((start.center.y + end.center.y) / 2f, frame().center.y, 1f)
        rule.runOnIdle { motion.cancelPreview() }
        step(400)
        assertEquals(end, frame())
    }
}
