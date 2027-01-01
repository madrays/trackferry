package com.trackferry.tv

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.unit.dp
import com.trackferry.ui.CoverFrame
import com.trackferry.ui.CoverMotion
import com.trackferry.ui.CoverOverlay
import com.trackferry.ui.CoverPlace
import com.trackferry.ui.LocalCoverMotion
import com.trackferry.ui.rememberCoverMotion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CoverMotionTest {
    @Test fun crossingZeroDoesNotSpinTheRecordBackwards() {
        val start = CoverFrame(Offset.Zero, Size(100f, 100f), 50f, 359f)
        val half = start.toward(start.copy(degrees = 1f), .5f)
        assertEquals(360f, half.degrees, .01f)
    }

    @Test fun vinylStaysRoundOnTheWayToTheBarAndBack() {
        val host = StageHost()
        val bar = mutableStateOf(false)
        val record = StageMotion().apply { repeat(20) { advance(null, true, .08f) } }
        lateinit var motion: CoverMotion
        try {
            host.show {
                motion = checkNotNull(rememberCoverMotion(true, withBacking = true))
                CompositionLocalProvider(LocalCoverMotion provides motion, LocalGlassEffects provides true) {
                    Box(Modifier.fillMaxSize()) {
                        if (bar.value) NowCover("海边", null, Modifier.align(Alignment.BottomCenter).size(38.dp),
                            CoverPlace.Bar, CircleShape)
                        else PlayerCover("海边", null, Teal, Modifier.size(300.dp), 20, 22.dp, StageCover.Vinyl, record)
                        CoverOverlay(motion, coverRim)
                    }
                }
            }
            fun step(): CoverFrame {
                host.advance(1)
                CarPageKit.texts(host)
                return checkNotNull(motion.frame()).also { assertEquals(it.size.width / 2f, it.radius, .01f) }
            }
            val stage = step()
            assertTrue(stage.degrees > 0f)
            bar.value = true
            repeat(4) { step() }
            val part = step()
            assertTrue(part.size.width in 38.1f..(stage.size.width - 1f))
            bar.value = false
            repeat(12) { step() }
            assertEquals(stage, step())
        } finally {
            host.close()
        }
    }
}
