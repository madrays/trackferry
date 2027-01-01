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
import com.trackferry.nativeapp.model.ChartBoard
import com.trackferry.nativeapp.model.SyncedPlaylistSummary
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

    @Test fun queueHeaderFiltersAndWrappedFooterStayAligned() {
        val tasks = listOf(AcquireTaskItem("a", title = "a", status = "failed"),
            AcquireTaskItem("b", title = "b", status = "done"))
        rule.setContent {
            TrackFerryTheme(ThemePreset.Night) {
                AcquireQueueDialog(tasks, null, false, null, {}, { _, _ -> }, {}, {}, {})
            }
        }
        fun bounds(label: String, text: Boolean = false) =
            rule.onNodeWithText(label, substring = true, useUnmergedTree = text).fetchSemanticsNode().boundsInRoot
        val header = bounds("转存队列", text = true)
        val first = bounds("全部")
        val retry = bounds("重试")
        assertEquals(header.left, first.left, 1f)
        assertEquals(header.left, retry.left, 1f)
        assertEquals(first.center.y, bounds("全部", text = true).center.y, 1f)
        assertEquals(retry.center.y, bounds("清理").center.y, 1f)
        assertEquals(retry.center.y, bounds("刷新").center.y, 1f)
    }

    @Test fun chartNameAndHitCountAreCenteredInTheSameTab() {
        val board = ChartBoard("demo", "榜名", "", emptyList(), summary = SyncedPlaylistSummary(total = 50, library = 17))
        rule.setContent {
            TrackFerryTheme(ThemePreset.Night) {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 1.3f)) {
                    ChartsScreen(null, { listOf(board) }, {}, {})
                }
            }
        }
        val tab = rule.onNode(hasClickAction() and hasText(board.boardName)).fetchSemanticsNode().boundsInRoot
        for (label in listOf(board.boardName, "17")) {
            val item = rule.onNode(hasText(label) and hasAnyAncestor(hasClickAction()), useUnmergedTree = true)
                .fetchSemanticsNode().boundsInRoot
            assertEquals(tab.center.y, item.center.y, 1f)
        }
    }
}
