package com.trackferry.tv

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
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
}
