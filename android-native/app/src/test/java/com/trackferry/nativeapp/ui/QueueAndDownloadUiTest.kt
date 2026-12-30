package com.trackferry.nativeapp.ui

import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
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
import com.trackferry.nativeapp.model.ServerConfig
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

    @Test fun openingQueueIncludesTheManagerAndUpcomingSongOnTheFirstFrame() {
        val app = ApplicationProvider.getApplicationContext<TrackFerryApp>()
        rule.runOnUiThread {
            app.updateServerConfig(ServerConfig(isSandboxMode = true))
            app.setThemePreset(ThemePreset.Mist)
        }
        val next = app.playbackStore.state.value.queue[1]
        lateinit var back: androidx.activity.OnBackPressedDispatcher
        rule.setContent {
            back = androidx.activity.compose.LocalOnBackPressedDispatcherOwner.current!!.onBackPressedDispatcher
            TrackFerryRoot(app, isForeground = true)
        }
        repeat(3) {
            val launch = rule.onNodeWithContentDescription("播放列表，", substring = true)
            launch.assertIsDisplayed()
            rule.mainClock.autoAdvance = false
            launch.performClick()
            rule.mainClock.advanceTimeByFrame()
            rule.onNodeWithText("查找、管理与存档", useUnmergedTree = true).assertExists()
            rule.onNodeWithText(next.title, useUnmergedTree = true).assertExists()
            rule.mainClock.autoAdvance = true
            rule.onNodeWithText(next.title).assertIsDisplayed().assertHasClickAction()
            rule.runOnIdle { back.onBackPressed() }
            rule.onNodeWithText(next.title).assertDoesNotExist()
        }
    }

    @Test fun playbackSettingsKeepThreeIndependentSwitchesAndEqualFontSizeTargets() {
        val app = ApplicationProvider.getApplicationContext<TrackFerryApp>()
        val before = app.playbackStore.state.value
        rule.setContent {
            TrackFerryTheme(ThemePreset.Mist) {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                    PlayerPanel(app, SheetRoute.PlayerSettings, {}, {})
                }
            }
        }
        val segment = listOf("小", "中", "大").map { rule.onNodeWithText(it) }
        val widths = segment.map { button ->
            button.performScrollTo().assertHeightIsAtLeast(DesignTokens.Layout.chipHeightDp)
            button.getUnclippedBoundsInRoot().let { it.right.value - it.left.value }
        }
        assertTrue(widths.max() - widths.min() <= 1f)
        segment.last().performClick().assertIsSelected()
        rule.runOnIdle { assertEquals("Large", app.preferences.loadLyricFontSize()) }
        val switchRole = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch)
        rule.onAllNodes(switchRole).assertCountEquals(3)
        val light = rule.onNodeWithTag("player.awake")
        light.performScrollTo().assertIsOff().performTouchInput { click() }
        light.assertIsOn()
        rule.runOnIdle {
            assertTrue(app.preferences.keepPlayerAwake.value)
            assertEquals(before.showCommentBubbles, app.playbackStore.state.value.showCommentBubbles)
            assertEquals(before.showTranslation, app.playbackStore.state.value.showTranslation)
        }
        rule.onNode(hasText("热评气泡") and switchRole).performScrollTo().performClick()
        rule.onNode(hasText("显示译文") and switchRole).performScrollTo().performClick()
        rule.runOnIdle {
            assertEquals(!before.showCommentBubbles, app.playbackStore.state.value.showCommentBubbles)
            assertEquals(!before.showTranslation, app.playbackStore.state.value.showTranslation)
            assertTrue(app.preferences.keepPlayerAwake.value)
        }
    }

    @Test fun sandboxTimerCanBeReadReplacedCancelledAndConsumedWithoutAnAccount() {
        val app = ApplicationProvider.getApplicationContext<TrackFerryApp>()
        val timer = app.playbackController.listening
        val open = mutableStateOf(true)
        rule.runOnUiThread { app.updateServerConfig(ServerConfig(isSandboxMode = true)) }
        rule.setContent {
            TrackFerryTheme(ThemePreset.Mist) {
                if (open.value) PlayerPanel(app, SheetRoute.Sleep, {}) { open.value = false }
            }
        }
        fun choose(tag: String) = rule.onNodeWithTag("player.sleep.$tag").performScrollTo().performClick()
        choose("song")
        rule.runOnIdle {
            assertTrue(timer.partition.isEmpty() && !timer.active)
            assertTrue(timer.sleepPlan.value?.afterSong == true)
            assertTrue(!open.value && app.playbackStore.state.value.notice?.failed == false)
            open.value = true
        }
        rule.onNodeWithTag("player.sleep.cancel").assertIsDisplayed()
        choose("15")
        rule.runOnIdle {
            assertTrue(timer.until.value > System.currentTimeMillis())
            assertTrue(timer.sleepPlan.value?.afterSong == false)
            assertTrue(!open.value)
            open.value = true
        }
        choose("cancel")
        rule.runOnIdle {
            assertEquals(null, timer.sleepPlan.value)
            assertEquals(0L, timer.until.value)
            assertTrue(timer.sleep(-1))
            assertTrue(timer.takeEnd())
            assertTrue(!timer.takeEnd())
            app.playbackStore.setOutputTarget("speaker")
            assertTrue(!timer.sleep(15))
            assertTrue(app.playbackStore.state.value.notice?.failed == true)
            assertEquals(null, timer.sleepPlan.value)
        }
    }

    @Test fun hiddenQueueSelectionRequiresConfirmationAndCanBeReplacedByVisibleResults() {
        val app = ApplicationProvider.getApplicationContext<TrackFerryApp>()
        val song = SandboxRepository().library.value.tracks.first().copy(artist = "", album = "", coverUrl = null)
        val songs = listOf("潮声", "青灯", "灯影").mapIndexed { index, title -> song.copy(id = "t$index", title = title) }
        rule.runOnUiThread { app.playbackStore.setQueue(songs, autoPlay = false) }
        rule.setContent {
            TrackFerryTheme(ThemePreset.Paper) {
                val state by app.playbackStore.state.collectAsState()
                QueueManager(app, state, close = {}, select = { error("多选不能切歌") })
            }
        }
        rule.onNodeWithText("多选移除").performClick()
        val all = rule.onNodeWithText("全选结果")
        val query = rule.onNode(hasSetTextAction())
        assertTrue(all.getUnclippedBoundsInRoot().bottom <
            rule.onNodeWithTag("queue.find", useUnmergedTree = true).getUnclippedBoundsInRoot().top)
        fun filter(value: String, count: Int) {
            query.performTextReplacement(value)
            rule.waitUntil(5_000) { rule.onAllNodes(isToggleable()).fetchSemanticsNodes().size == count }
        }
        filter("灯", 2)
        all.performClick()
        rule.waitUntil(5_000) { rule.onAllNodes(isOn()).fetchSemanticsNodes().size == 2 }
        filter("青灯", 1)
        rule.onNodeWithText("移除所选（2）").performClick()
        rule.onNodeWithText("确认移除 2 首").assertIsEnabled()
        assertEquals(songs, app.playbackStore.state.value.queue)
        all.performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithText("移除所选（1）").fetchSemanticsNodes().size == 1 }
        rule.onNodeWithText("移除所选（1）").performClick()
        rule.waitUntil(5_000) { app.playbackStore.state.value.queue.size == 2 }
        assertEquals(listOf(songs.first(), songs.last()), app.playbackStore.state.value.queue)
    }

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
        // 搜索框里也有相同文字，只数可勾选的歌曲行。
        val results = rule.onAllNodes(hasText(song.title) and isToggleable())
        rule.waitUntil(5_000) { results.fetchSemanticsNodes().size == 2 }
        all.assertIsEnabled().performClick()
        val remove = rule.onNodeWithText("移除所选（1）")
        rule.waitUntil(5_000) { rule.onAllNodesWithText("移除所选（1）").fetchSemanticsNodes().isNotEmpty() }
        results[0].assertIsOn()
        results[1].assertIsNotEnabled().assertIsOff()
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
