package com.trackferry.nativeapp.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.trackferry.nativeapp.design.ThemePreset
import com.trackferry.nativeapp.design.TrackFerryTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], application = android.app.Application::class, qualifiers = "w360dp-h890dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ControlAlignmentTest {
    @get:Rule val rule = createComposeRule()

    @Test fun actionsShareTheSameCenterAndPageNumberRemainsEditable() {
        var page = 0
        rule.setContent {
            TrackFerryTheme(ThemePreset.Night) {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 1.6f)) {
                    Column(Modifier.width(300.dp)) {
                        Row {
                            PwaButton("播放", {}, small = true)
                            QueueTool("下载") {}
                        }
                        SettingConfirmBox("删除所选", "确定", onConfirm = {}, onCancel = {})
                        AllSongsPager(1, 12345) { page = it }
                    }
                }
            }
        }
        fun center(label: String) = rule.onNodeWithText(label).fetchSemanticsNode().boundsInRoot.center.y
        assertEquals(center("播放"), center("下载"), 1f)
        assertEquals(center("确定"), center("取消"), 1f)
        rule.onNodeWithText("下载").assertHeightIsAtLeast(48.dp)
        rule.onNode(hasSetTextAction()).assertWidthIsAtLeast(48.dp).performTextReplacement("12")
        rule.onNodeWithText("跳转").performClick()
        assertEquals(12, page)
    }
}
