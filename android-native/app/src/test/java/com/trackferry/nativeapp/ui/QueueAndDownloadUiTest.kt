package com.trackferry.nativeapp.ui

import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.trackferry.nativeapp.TrackFerryApp
import com.trackferry.nativeapp.data.SandboxRepository
import com.trackferry.nativeapp.design.DesignTokens
import com.trackferry.nativeapp.design.ThemePreset
import com.trackferry.nativeapp.design.TrackFerryTheme
import com.trackferry.nativeapp.model.Track
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "w360dp-h640dp-xhdpi", sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class QueueAndDownloadUiTest {
    @get:Rule val rule = createComposeRule()

    @Test fun selectAllDuringSearchCannotRemoveUnmatchedSongsOrTheCurrentOccurrence() {
        val app = ApplicationProvider.getApplicationContext<TrackFerryApp>()
        val song = SandboxRepository().library.value.tracks.first().copy(title = "匹配项", coverUrl = null)
        val other = song.copy(id = "other", title = "另一首")
        val queue = listOf(song, other, song, other)
        rule.runOnUiThread { app.playbackStore.setQueue(queue, 2, autoPlay = false) }
        rule.setContent {
            TrackFerryTheme(ThemePreset.Night) {
                val state by app.playbackStore.state.collectAsState()
                QueueManager(app, state, close = {}, select = { error("多选不能切歌") })
            }
        }
        rule.onNodeWithText("多选移除").performClick()
        val all = rule.onNodeWithText("全选结果")
        all.assertHeightIsAtLeast(DesignTokens.Layout.folderTouchDp)
        val query = rule.onNode(hasSetTextAction())
        rule.mainClock.autoAdvance = false
        query.performTextInput("另一首")
        rule.mainClock.advanceTimeByFrame()
        query.performTextReplacement(song.title)
        rule.mainClock.advanceTimeBy(48)
        all.assertIsNotEnabled().performTouchInput { click() }
        rule.onNodeWithText("移除所选（0）").assertIsNotEnabled()
        rule.mainClock.autoAdvance = true
        rule.waitUntil(5_000) { rule.onAllNodesWithText(song.title).fetchSemanticsNodes().size == 2 }
        all.assertIsEnabled().performClick()
        val remove = rule.onNodeWithText("移除所选（1）")
        rule.waitUntil(5_000) { rule.onAllNodesWithText("移除所选（1）").fetchSemanticsNodes().isNotEmpty() }
        rule.onAllNodesWithText(song.title)[0].assertIsOn()
        rule.onAllNodesWithText(song.title)[1].assertIsNotEnabled().assertIsOff()
        remove.performClick()
        rule.waitUntil(5_000) { app.playbackStore.state.value.queue.size == 3 }
        assertEquals(listOf(other, song, other), app.playbackStore.state.value.queue)
        assertEquals(1, app.playbackStore.state.value.currentIndex)
    }

    @Test
    @Config(qualifiers = "w640dp-h320dp-land-xhdpi")
    fun shortConfirmationCanCancelAReadAndReopenWithoutSubmittingTwice() {
        val songs = SandboxRepository().library.value.tracks
        val visible = mutableStateOf(true)
        val first = CompletableDeferred<List<Track>>()
        val saved = mutableListOf<List<Track>>()
        var reads = 0
        var cancelled = false
        rule.setContent {
            TrackFerryTheme(ThemePreset.Paper) {
                if (visible.value) DownloadConfirmation(songs.size, { visible.value = false }, read = {
                    reads++
                    if (reads == 1) try { first.await() } finally { cancelled = true }
                    else songs
                }) { saved += it }
            }
        }
        val start = rule.onNodeWithText("开始下载")
        start.performScrollTo().assertIsDisplayed().assertHeightIsAtLeast(DesignTokens.Layout.chipHeightDp)
            .performTouchInput { down(center); cancel() }
        rule.runOnIdle { assertEquals(0, reads) }
        start.performClick()
        rule.onNodeWithText("正在读取列表…").assertIsNotEnabled().performTouchInput { click() }
        rule.onNodeWithText("取消").performScrollTo().assertIsDisplayed().performClick()
        rule.runOnIdle {
            assertTrue(cancelled)
            first.complete(songs)
            assertTrue(saved.isEmpty())
            visible.value = true
        }
        start.performScrollTo().performClick()
        rule.runOnIdle {
            assertEquals(2, reads)
            assertEquals(listOf(songs), saved)
            assertTrue(!visible.value)
        }
    }
}
