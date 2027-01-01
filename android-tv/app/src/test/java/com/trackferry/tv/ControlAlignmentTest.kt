package com.trackferry.tv

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ControlAlignmentTest {
    @Test fun primaryAndSecondaryActionsShareOneCenter() {
        val host = StageHost(scale = 0f)
        try {
            host.show {
                Row(androidx.compose.ui.Modifier.horizontalScroll(rememberScrollState())) {
                    TvButton("查找", primary = true) {}
                    TvButton("取消") {}
                }
            }
            host.advance()
            val buttons = CarPageKit.nodes(host.activity.window).associateBy { it.text }
            val main = buttons.getValue("查找")
            val cancel = buttons.getValue("取消")
            assertEquals(main.clickable!!.height, cancel.clickable!!.height, 1f)
            assertEquals(main.bounds.center.y, cancel.bounds.center.y, 1f)
        } finally {
            host.close()
        }
    }

    @Test fun largeTypeCentersNotesCountsAndActionsWithTheirTitles() {
        val host = StageHost(scale = 0f)
        try {
            val nas = NasConnection(CarPageKit.link())
            host.show {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 1.3f)) {
                    Column {
                        PartTitle("歌单", "说明")
                        Row(Modifier.horizontalScroll(rememberScrollState())) {
                            TvButton("全部", trailing = "12", look = ButtonLook.Nav) {}
                        }
                        CommentsPanel(nas, "示例", "", null, TvComments.None, Modifier) {
                            TvButton("热评气泡", glyph = TvGlyph.Talk) {}
                        }
                    }
                }
            }
            host.advance()
            val nodes = CarPageKit.nodes(host.activity.window).associateBy { it.text }
            fun center(label: String) = nodes.getValue(label).bounds.center.y
            assertEquals(center("歌单"), center("说明"), 1f)
            assertEquals(center("全部"), center("12"), 1f)
            assertEquals(center("全部"), nodes.getValue("全部").clickable!!.center.y, 1f)
            assertEquals(center("热评"), center("热评气泡"), 1.5f * host.activity.resources.displayMetrics.density)
        } finally {
            host.close()
        }
    }
}
