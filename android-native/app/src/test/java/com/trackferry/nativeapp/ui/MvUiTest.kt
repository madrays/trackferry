package com.trackferry.nativeapp.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowInsetsControllerCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.trackferry.nativeapp.design.ThemePreset
import com.trackferry.nativeapp.design.TrackFerryTheme
import com.trackferry.nativeapp.player.FakeMvHost
import com.trackferry.nativeapp.player.MvController
import com.trackferry.nativeapp.player.MvPhase
import com.trackferry.nativeapp.player.MvTrouble
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "w412dp-h915dp-xxhdpi", sdk = [34], application = android.app.Application::class)
class MvUiTest {
    @get:Rule
    val rule = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    private val host = FakeMvHost()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mv = MvController(host, scope, Dispatchers.Main.immediate)

    @After
    fun stop() = scope.cancel()

    private fun page(preset: ThemePreset = ThemePreset.Mist) {
        rule.setContent { TrackFerryTheme(preset) { Box(Modifier.fillMaxSize()) { MvHostLayer(mv) } } }
        rule.runOnIdle { mv.open(FakeMvHost.track(), 7) }
        rule.waitForIdle()
    }

    @Test
    fun songsWithoutMvLookExactlyAsBefore() {
        val track = FakeMvHost.track()
        var opened = 0
        rule.setContent {
            Column {
                Box(Modifier.testTag("plain")) { Text("雾港乐队") }
                Box(Modifier.testTag("none")) { MvLine(track) { Text("雾港乐队") } }
                CompositionLocalProvider(LocalMv provides MvEntry(setOf(7L)) { _, _ -> opened++ }) {
                    Box(Modifier.testTag("online")) { MvLine(FakeMvHost.track(source = "netease")) { Text("雾港乐队") } }
                    Box(Modifier.testTag("has")) { MvLine(track) { Text("雾港乐队") } }
                }
            }
        }
        fun size(tag: String) = rule.onNodeWithTag(tag).fetchSemanticsNode().size
        assertEquals(size("plain"), size("none"))
        assertEquals("在线的歌编号碰巧一样也不算", size("plain"), size("online"))
        rule.onNodeWithContentDescription("看《灯塔》的 MV").performClick()
        assertEquals(1, opened)
    }

    @Test
    fun smallTagCanBeHitWithin48Dp() {
        var opened = 0
        var row = 0
        rule.setContent {
            CompositionLocalProvider(LocalMv provides MvEntry(setOf(7L)) { _, _ -> opened++ }) {
                Box(Modifier.fillMaxWidth().height(80.dp).testTag("row").clickable { row++ }.padding(start = 60.dp, top = 31.dp)) {
                    MvTag(FakeMvHost.track())
                }
            }
        }
        // 小标 34×18，从 (60, 31) 开始；上下各再多 14dp、左边多 6dp 也要点得到
        for ((x, y) in listOf(77f to 18f, 77f to 62f, 55f to 40f)) {
            rule.onNodeWithTag("row").performTouchInput { click(Offset(x * density, y * density)) }
        }
        assertEquals(3, opened)
        assertEquals(0, row)
        rule.onNodeWithTag("row").performTouchInput { click(Offset(200 * density, 40 * density)) }
        assertEquals("别处还是点歌", 1, row)
    }

    @Test
    fun buttonsAreLargeEnoughAndSpoken() {
        page()
        for (name in listOf("关闭 MV", "后退 10 秒", "暂停", "前进 10 秒", "全屏", "MV 进度")) {
            rule.onNodeWithContentDescription(name).assertIsDisplayed().assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp)
        }
        rule.onNodeWithText("雾港乐队 · MV 1080p").assertIsDisplayed()
        rule.onNodeWithContentDescription("前进 10 秒").performClick()
        assertEquals(10_000, host.player.clock.atMs)
        rule.onNodeWithContentDescription("暂停").performClick()
        rule.onNodeWithContentDescription("播放").assertIsDisplayed()
        rule.onNodeWithContentDescription("关闭 MV").performClick()
        rule.waitForIdle()
        assertNull(mv.show.value)
    }

    @Test
    fun blockedMvExplainsAndReturns() {
        host.videos = listOf(FakeMvHost.video(1, video = "hevc"))
        page(ThemePreset.Night)
        rule.onNodeWithText("这里放不了这个 MV").assertIsDisplayed()
        rule.onNodeWithText("HEVC", substring = true).assertIsDisplayed()
        rule.onNodeWithText("回到歌曲").performClick()
        rule.waitForIdle()
        assertNull(mv.show.value)
    }

    @Test
    fun awayShowsTheSizeFirst() {
        host.away = true
        page()
        rule.onNodeWithText("约 52 MB", substring = true).assertIsDisplayed()
        rule.onNodeWithText("看 MV").performClick()
        rule.waitForIdle()
        assertEquals(MvPhase.ON, mv.show.value?.phase)
    }

    @Test
    fun anotherVideoCanBeChosenButNotOneThatCannotPlay() {
        host.videos = listOf(FakeMvHost.video(1), FakeMvHost.video(2, width = 640, height = 360), FakeMvHost.video(3, audio = "dts"))
        page()
        rule.onNodeWithText("换一个").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("这台手机放不了", substring = true).assertIsDisplayed()
        rule.onNodeWithText("灯塔 2").performClick()
        rule.waitForIdle()
        assertEquals("http://demo.invalid/7/2", host.player.url)
    }

    @Test
    fun keysControlTheSongWhenItBreaksWithTheChoicesOpen() {
        host.videos = listOf(FakeMvHost.video(1), FakeMvHost.video(2))
        page()
        rule.onNodeWithText("换一个").performClick()
        rule.onNodeWithText("换一个 MV").assertIsDisplayed()
        rule.runOnIdle { host.player.listener.onTrouble(MvTrouble.CUT) }
        rule.waitForIdle()
        rule.runOnIdle { assertEquals(false, mv.takeKey(android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, true)) }
        rule.onNodeWithText("灯塔 2").performClick()
        rule.waitForIdle()
        assertEquals(MvPhase.ON, mv.show.value?.phase)
        assertEquals(2L, mv.show.value?.item?.id)
    }

    @Test
    fun mvStopsWhenItsPageIsGone() {
        var here by mutableStateOf(true)
        rule.setContent { TrackFerryTheme(ThemePreset.Mist) { if (here) MvHostLayer(mv) } }
        rule.runOnIdle { mv.open(FakeMvHost.track(), 7) }
        rule.waitForIdle()
        here = false
        rule.waitForIdle()
        assertNull(mv.show.value)
        assertEquals("放开", host.log.last())
    }

    @Test
    fun backLeavesFullScreenBeforeClosing() {
        page()
        rule.onNodeWithContentDescription("全屏").performClick()
        rule.waitForIdle()
        rule.onNodeWithContentDescription("退出全屏").assertIsDisplayed()
        rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }
        rule.waitForIdle()
        rule.onNodeWithContentDescription("全屏").assertIsDisplayed()
        rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }
        rule.waitForIdle()
        assertNull(mv.show.value)
    }

    @Test
    fun configurationChangeKeepsMvAlive() {
        page()
        assertEquals(MvPhase.ON, mv.show.value?.phase)
        assertTrue(host.player.playing)
        rule.activityRule.scenario.recreate()
        assertEquals("配置变更重建不应把 MV 关掉", MvPhase.ON, mv.show.value?.phase)
        assertFalse("配置变更重建不应释放播放器", host.player.gone)
        assertTrue(host.player.playing)
    }

    @Test
    fun swipeDownClosesInPortraitButNotInFullScreenOrLandscape() {
        page()
        rule.onNodeWithContentDescription("全屏").performClick()
        rule.waitForIdle()
        rule.onRoot().performTouchInput { swipeDown(startY = 20f, endY = 600f) }
        rule.waitForIdle()
        assertNotNull("全屏时下滑不应误关 MV", mv.show.value)

        rule.onNodeWithContentDescription("退出全屏").performClick()
        rule.waitForIdle()
        rule.onRoot().performTouchInput { swipeDown(startY = 100f, endY = 700f) }
        rule.waitForIdle()
        assertNull("竖屏下滑关闭保持不变", mv.show.value)
    }

    @Test
    @Config(qualifiers = "w915dp-h412dp-xxhdpi", sdk = [34], application = android.app.Application::class)
    fun swipeDownDoesNotCloseInLandscape() {
        page()
        rule.onRoot().performTouchInput { swipeDown(startY = 20f, endY = 900f) }
        rule.waitForIdle()
        assertNotNull("横屏全屏下滑不应误关 MV", mv.show.value)
    }
}
