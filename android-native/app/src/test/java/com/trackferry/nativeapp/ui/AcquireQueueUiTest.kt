package com.trackferry.nativeapp.ui

import android.app.Application
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.trackferry.nativeapp.design.ThemePreset
import com.trackferry.nativeapp.design.TrackFerryTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.json.JSONObject
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "w360dp-h740dp-xhdpi", sdk = [35], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AcquireQueueUiTest {
    @get:Rule val rule = createComposeRule()

    @Test fun filteredListKeepsItsPositionAfterOpeningAndRetryingADetail() {
        val tasks = List(600) {
            AcquireTaskItem(id = "id$it", title = "示例曲目$it", status = if (it % 2 == 0) "failed" else "done")
        }
        val selected = mutableStateOf<String?>(null)
        val retried = mutableListOf<String>()
        var closed = false
        rule.setContent {
            TrackFerryTheme(ThemePreset.Paper) {
                AcquireQueueDialog(tasks, selected.value, busy = false, message = null,
                    onSelectTask = { selected.value = it },
                    onRetry = { id, close -> retried += id; if (close) selected.value = null },
                    onClearFinished = {}, onRefresh = {}, onDismiss = { closed = true })
            }
        }
        val list = rule.onNodeWithTag("acquire.tasks", useUnmergedTree = true)
        val pending = rule.onNodeWithText("待处理", substring = true)
        pending.performClick()
        list.performScrollToIndex(120)
        val song = rule.onNodeWithText(tasks[240].title)
        song.assertIsDisplayed().performClick()
        rule.runOnIdle { assertEquals(tasks[240].id, selected.value) }
        rule.onNodeWithContentDescription("返回").performClick()
        pending.assertIsSelected()
        song.assertIsDisplayed().performClick()
        rule.onNodeWithText("重试这首").performClick()
        rule.runOnIdle {
            assertEquals(listOf(tasks[240].id), retried)
            assertNull(selected.value)
            assertFalse(closed)
        }
        song.assertIsDisplayed()
        rule.onNodeWithText("全部", substring = true).performClick()
        rule.onNodeWithText(tasks.first().title).assertIsDisplayed()
    }
}

class AcquireOutcomeTest {
    @Test fun latestResultOverridesAStaleIdOrPathWithoutLosingRetryEligibility() {
        val task = AcquireTaskItem("item", title = "示例", status = "failed", trackId = 11L, savedPath = "demo")
        assertEquals(AcquireOutcome.DownloadFailed, task.copy(message = "下载失败。超时").outcome())
        assertEquals(AcquireOutcome.Unindexed, task.copy(message = "已存好，曲库还没扫到").outcome())
        assertEquals(AcquireOutcome.Unsynced, task.outcome())
        assertTrue(task.isFailed)
        assertEquals(AcquireOutcome.Saved, task.copy(status = "done", message = "已存好，自动扫描已关闭").outcome())
        assertEquals(AcquireOutcome.Indexed, task.copy(status = "done").outcome())
        assertNull(task.copy(status = "scanning").outcome())
    }

    @Test fun failedOrMissingAcknowledgmentCannotShowSuccess() {
        assertFalse(acquireSubmission("示例", null).first)
        val failed = JSONObject().put("status", "failed").put("message", "示例错误")
        val (ok, reason) = acquireSubmission("示例", failed)
        assertFalse(ok)
        assertEquals(failed.getString("message"), reason)
        assertTrue(acquireSubmission("示例", JSONObject().put("status", "queued")).first)
    }
}
