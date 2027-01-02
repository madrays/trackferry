package com.trackferry.nativeapp.ui

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.trackferry.nativeapp.core.ListRules
import com.trackferry.nativeapp.data.SandboxRepository
import com.trackferry.nativeapp.design.DesignTokens
import com.trackferry.nativeapp.design.GlassBottomSheet
import com.trackferry.nativeapp.design.LocalGlassBlurEnabled
import com.trackferry.nativeapp.design.LocalHazeState
import com.trackferry.nativeapp.design.LocalSheetHazeState
import com.trackferry.nativeapp.design.TfSlider
import com.trackferry.nativeapp.design.TfSwitch
import com.trackferry.nativeapp.design.ThemePreset
import com.trackferry.nativeapp.design.TrackFerryTheme
import com.trackferry.nativeapp.model.OutputKind
import com.trackferry.nativeapp.model.OutputTarget
import com.trackferry.nativeapp.model.PlaybackSnapshot
import com.trackferry.nativeapp.model.Track
import com.trackferry.nativeapp.player.PlaybackClock
import com.trackferry.nativeapp.stage.FishProgressBar
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "w360dp-h740dp-xhdpi", sdk = [35], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PlaybackInteractionsTest {
    @get:Rule val rule = createComposeRule()

    @Composable
    private fun TimeReadout(position: State<SongPosition>) {
        androidx.compose.material3.Text(position.value.now().toString())
    }

    @Test fun positionChangesReachTheTimelineWithoutRecomposingPageContent() {
        val source = mutableStateOf(PlaybackSnapshot(durationMs = 120_000))
        var pages = 0
        rule.setContent {
            val page = rememberPagePlayback(source).value
            val position = rememberSongPosition(source)
            SideEffect { pages++ }
            androidx.compose.material3.Text(if (page.isPlaying) "playing" else "paused")
            TimeReadout(position)
        }
        rule.waitForIdle()
        val initial = pages
        for (ms in listOf(1_250L, 2_500L, 3_750L)) {
            rule.runOnIdle { source.value = source.value.copy(positionMs = ms) }
            rule.onNodeWithText(ms.toString()).assertExists()
        }
        rule.runOnIdle {
            assertEquals(initial, pages)
            source.value = source.value.copy(isScrubbing = true, scrubPreviewMs = 5_000, pendingSeekTargetMs = 4_000)
        }
        rule.onNodeWithText("5000").assertExists()
        val dragging = pages
        rule.runOnIdle { source.value = source.value.copy(scrubPreviewMs = 7_000) }
        rule.onNodeWithText("7000").assertExists()
        rule.runOnIdle {
            assertEquals(dragging, pages)
            source.value = source.value.copy(isScrubbing = false, isPlaying = true)
        }
        rule.onNodeWithText("playing").assertExists()
        rule.onNodeWithText("4000").assertExists()
    }

    @Test fun pausedQueueKeepsTheSameTimelineButPlaybackAndOtherSheetsStillFreezeIt() {
        val track = SandboxRepository().library.value.tracks.first()
        val idle = PlaybackSnapshot(queue = listOf(track))
        val source = mutableStateOf(idle)
        val sheet = mutableStateOf<SheetRoute?>(null)
        val clock = MutableStateFlow(PlaybackClock(anchorPosMs = 1_000L))
        val controlClock = MutableStateFlow(PlaybackClock(anchorPosMs = 2_000L))
        var compositions = 0
        var previous = 0
        lateinit var timeline: State<SongPosition>
        // 固定两组内容回调，排除捕获可变计数器的 lambda 自身在父层刷新时被重建。
        val stage: @Composable () -> Unit = {
            val position = rememberSongPosition(source)
            SideEffect { timeline = position; compositions++ }
            TimeReadout(position)
        }
        val control: @Composable () -> Unit = {
            val position = rememberSongPosition(source)
            SideEffect { previous++ }
            TimeReadout(position)
        }
        rule.setContent {
            val route = sheet.value
            val active = route == null || source.value.keepPausedStage(route, clock.value)
            // 原策略只看弹层开关，不区分静止和正在播放。对照组使用独立时钟。
            CompositionLocalProvider(LocalPlaybackClock provides controlClock) {
                KeepAliveTabSlot(active = true, animateInitialMount = false, contentActive = route == null, content = control)
            }
            CompositionLocalProvider(LocalPlaybackClock provides clock) {
                KeepAliveTabSlot(active = true, animateInitialMount = false, contentActive = active, content = stage)
            }
        }
        rule.onNodeWithText("1000").assertExists()
        val initial = timeline
        val count = compositions
        repeat(3) {
            rule.runOnIdle { sheet.value = SheetRoute.Queue }
            rule.runOnIdle {
                assertTrue(timeline === initial)
                assertEquals(1, clock.subscriptionCount.value)
                assertEquals(0, controlClock.subscriptionCount.value)
                sheet.value = null
            }
        }
        rule.runOnIdle {
            assertEquals(count, compositions)
            assertTrue(previous >= count + 6)
            sheet.value = SheetRoute.Queue
            source.value = idle.copy(isPlaying = true)
        }
        rule.runOnIdle {
            assertEquals(0, clock.subscriptionCount.value)
            clock.value = PlaybackClock(anchorPosMs = 9_000L)
        }
        rule.onNodeWithText("1000").assertExists()
        rule.runOnIdle { sheet.value = null }
        rule.onNodeWithText("9000").assertExists()
        for (case in listOf(idle.copy(isBuffering = true), idle.copy(isScrubbing = true), idle.copy(outputTargetId = "speaker"))) {
            assertTrue(!case.keepPausedStage(SheetRoute.Queue, clock.value))
        }
        assertTrue(!idle.keepPausedStage(SheetRoute.Queue, clock.value.copy(isPlaying = true)))
        assertTrue(!idle.keepPausedStage(SheetRoute.PlayerSettings, clock.value))
    }

    @Test fun coveringThePlayerFreezesItsClockAndReturningUsesTheLatestAnchor() {
        val active = mutableStateOf(true)
        val clock = MutableStateFlow(PlaybackClock(anchorPosMs = 1_000L))
        val source = mutableStateOf(PlaybackSnapshot(durationMs = 30_000L))
        rule.setContent {
            CompositionLocalProvider(LocalPlaybackClock provides clock, LocalTabActive provides active.value) {
                TimeReadout(rememberSongPosition(source))
            }
        }
        rule.onNodeWithText("1000").assertExists()
        rule.runOnIdle { active.value = false }
        rule.runOnIdle {
            clock.value = PlaybackClock(anchorPosMs = 9_000L)
            source.value = source.value.copy(positionMs = 8_500L)
        }
        rule.onNodeWithText("1000").assertExists()
        rule.runOnIdle { active.value = true }
        rule.onNodeWithText("9000").assertExists()
    }

    @Test fun tappingTheSearchGlyphFocusesTheInputWithoutStartingAnOnlineSearch() {
        val library = SandboxRepository().library.value
        var requested = false
        rule.setContent {
            TrackFerryTheme(ThemePreset.Paper) {
                SearchScreen(library, null, OutputTarget("local", "本机", "", OutputKind.Local),
                    { requested = true; emptyList() }, {}, {}, {})
            }
        }
        rule.onNodeWithContentDescription("输入搜索内容").performTouchInput { click() }
        rule.onNode(hasSetTextAction()).assertIsFocused()
        rule.runOnIdle { assertTrue(!requested) }
    }

    @Test fun movingAwayFromTheTrackOnlySlowsNewHorizontalMotion() {
        val previews = mutableListOf<Long>()
        val commits = mutableListOf<Long>()
        rule.setContent {
            TrackFerryTheme(ThemePreset.Night) {
                FishProgressBar(0L, 100_000L, false, false, { previews += it }, { previews += it },
                    { commits += it }, progressLabel = "进度")
            }
        }
        val bar = rule.onNodeWithContentDescription("进度")
        bar.performTouchInput { down(Offset(width * 0.3f, centerY)) }
        rule.runOnIdle { assertTrue(previews.isEmpty() && commits.isEmpty()) }
        bar.performTouchInput { moveTo(center) }
        val start = rule.runOnIdle { previews.last() }
        bar.performTouchInput {
            moveTo(Offset(centerX, centerY - height * 3))
            moveTo(Offset(width * 0.6f, centerY - height * 3))
            moveTo(Offset(width * 0.6f, centerY))
        }
        val fine = rule.runOnIdle {
            assertTrue(commits.isEmpty())
            (previews.last() - start).also { assertTrue(it in 1L..4_000L) }
        }
        bar.performTouchInput { moveTo(Offset(width * 0.7f, centerY)); up() }
        rule.runOnIdle {
            assertTrue(commits.single() - start - fine > fine * 4)
            assertEquals(previews.last(), commits.single())
        }
    }

    @Test fun dragUsesFingerPositionAndCommitsOnlyOnRelease() {
        val commits = mutableListOf<Long>()
        var cancelled = 0
        var preview = 0L
        val blocked = mutableStateOf<String?>(null)
        rule.setContent {
            TrackFerryTheme(ThemePreset.Mist) {
                FishProgressBar(0L, 80_000L, false, false, { preview = it }, { preview = it }, { commits += it },
                    progressLabel = "进度", blockedReason = blocked.value, onCancelScrub = { cancelled++ })
            }
        }
        val bar = rule.onNodeWithContentDescription("进度")
        bar.performTouchInput {
            down(Offset(width * 0.25f, centerY))
            moveTo(center)
            cancel()
        }
        rule.runOnIdle {
            assertTrue(preview in 39_500L..40_500L)
            assertEquals(1, cancelled)
            assertTrue(commits.isEmpty())
        }
        bar.performTouchInput {
            down(Offset(width * 0.25f, centerY))
            moveTo(center)
            up()
        }
        rule.runOnIdle {
            assertEquals(listOf(preview), commits)
            assertTrue(preview in 39_500L..40_500L)
        }
        bar.performSemanticsAction(SemanticsActions.SetProgress) { it(0.75f) }
        rule.runOnIdle {
            assertEquals(60_000L, commits.last())
            blocked.value = "稍候"
        }
        bar.assertIsNotEnabled().performTouchInput { click() }
        rule.runOnIdle { assertEquals(2, commits.size) }
    }

    @Test fun screenLightIsOptInAndCommentPreferenceSurvivesRecreation() {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<Application>()
        val preferences = com.trackferry.nativeapp.data.AppPreferences(context)
        assertEquals(false, preferences.keepPlayerAwake.value)
        preferences.saveKeepPlayerAwake(true)
        preferences.saveCommentBubbles(false)
        val reopened = com.trackferry.nativeapp.data.AppPreferences(context)
        assertEquals(true, reopened.keepPlayerAwake.value)
        assertEquals(false, reopened.loadCommentBubbles())
        val active = mutableStateOf(true)
        rule.setContent { if (active.value && reopened.keepPlayerAwake.value) PlayerLightView() }
        rule.onNodeWithTag("player.awake.attached", useUnmergedTree = true).assertExists()
        rule.runOnIdle { active.value = false }
        rule.onNodeWithTag("player.awake.attached", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test fun verticalAndCancelledDragsDoNotChangeSongPage() {
        lateinit var pager: PlayerPagerState
        val active = mutableStateOf(true)
        rule.setContent {
            pager = rememberPlayerPager()
            PlayerPager(pager, active.value, Modifier.fillMaxWidth().height(DesignTokens.Layout.raftDp).testTag("pages")) {}
        }
        val stage = rule.onNodeWithTag("pages")
        stage.performTouchInput { swipeUp() }
        stage.performTouchInput { down(center); moveTo(centerLeft); cancel() }
        rule.runOnIdle { assertEquals(PlayerPage.Lyrics, pager.page); assertEquals(1f, pager.position) }
        stage.performTouchInput { swipeLeft() }
        rule.runOnIdle { assertEquals(PlayerPage.Details, pager.page); active.value = false }
        stage.performTouchInput { swipeRight() }
        rule.runOnIdle { assertEquals(PlayerPage.Details, pager.page) }
    }

    @Test fun heldDragMovesTheStageBeforeReleaseAndReversesWithoutRecomposingThePage() {
        lateinit var pager: PlayerPagerState
        var pages = 0
        rule.setContent {
            pager = rememberPlayerPager()
            SideEffect { pages++ }
            PlayerPager(pager, true, Modifier.fillMaxWidth().height(DesignTokens.Layout.raftDp).testTag("pages")) { page ->
                Box(Modifier.fillMaxWidth().height(DesignTokens.Layout.raftDp).testTag(page.name))
            }
        }
        val stage = rule.onNodeWithTag("pages")
        val lyrics = rule.onNodeWithTag(PlayerPage.Lyrics.name, useUnmergedTree = true)
        val width = stage.fetchSemanticsNode().boundsInRoot.width
        val initial = pages
        stage.performTouchInput { down(center); moveBy(Offset(-width * 0.30f, 0f)) }
        val first = lyrics.fetchSemanticsNode().boundsInRoot.width
        assertTrue(first < width * 0.85f)
        stage.performTouchInput { moveBy(Offset(-width * 0.12f, 0f)) }
        assertTrue(lyrics.fetchSemanticsNode().boundsInRoot.width < first)
        stage.performTouchInput { moveBy(Offset(width * 0.75f, 0f)) }
        assertTrue(lyrics.fetchSemanticsNode().boundsInRoot.left > width * 0.2f)
        rule.runOnIdle { assertEquals(initial, pages); assertEquals(PlayerPage.Lyrics, pager.page) }
        stage.performTouchInput { up() }
        rule.runOnIdle { assertEquals(PlayerPage.Cover, pager.page); assertEquals(0f, pager.position) }
        stage.performTouchInput { swipeRight() }
        rule.runOnIdle { assertEquals(0f, pager.position); pager.select(PlayerPage.Details) }
        rule.runOnIdle { assertEquals(2f, pager.position) }
        lyrics.assertDoesNotExist()
        stage.performTouchInput { swipeLeft() }
        rule.runOnIdle { assertEquals(2f, pager.position) }
        stage.performTouchInput { down(center); moveBy(Offset(width * 0.25f, -width * 0.32f)); up() }
        rule.runOnIdle { assertEquals(PlayerPage.Details, pager.page); assertEquals(2f, pager.position) }
        stage.performTouchInput { down(center); moveBy(Offset(width * 0.4f, 0f)); cancel() }
        rule.runOnIdle { assertEquals(2f, pager.position) }
    }
    @Test fun miniBarSkipsOnceAndKeepsSingleSongReplay() {
        val track = SandboxRepository().library.value.tracks.first().copy(coverUrl = null)
        val output = OutputTarget("local", "本机", "", OutputKind.Local)
        val state = mutableStateOf(PlaybackSnapshot(queue = listOf(track)))
        val actions = mutableListOf<String>()
        rule.setContent {
            TrackFerryTheme(ThemePreset.Night) {
                MiniNowBar(state.value, output, { actions += "expand" }, false, {}, { actions += "prev" },
                    { actions += "play" }, { actions += "next" }, modifier = Modifier.testTag("bar"))
            }
        }
        val bar = rule.onNodeWithTag("bar")
        bar.performTouchInput { swipeLeft() }
        bar.performTouchInput { swipeRight() }
        rule.runOnIdle {
            assertEquals(listOf("prev"), actions)
            state.value = state.value.copy(queue = listOf(track, track.copy(id = "second")))
        }
        bar.performTouchInput { down(center); moveTo(centerLeft); cancel() }
        bar.performTouchInput { swipeLeft() }
        bar.performTouchInput { down(center); moveBy(Offset(0f, -height.toFloat())); up() }
        rule.runOnIdle { assertEquals(listOf("prev", "next", "expand"), actions) }
    }

    @Test fun dockCancelsVerticalAndInterruptedDragsAndCanBeUsedByAccessibility() {
        val choices = mutableListOf<RootTab>()
        rule.setContent {
            TrackFerryTheme(ThemePreset.Paper) {
                FloatingLiquidDock(RootTab.Home, {}, { choices += it })
            }
        }
        val dock = rule.onNodeWithTag("dock.capsule", useUnmergedTree = true)
        dock.performTouchInput {
            down(Offset(width * 0.1f, centerY))
            moveTo(Offset(width * 0.9f, centerY))
            cancel()
        }
        dock.performTouchInput { down(center); moveBy(Offset(0f, height.toFloat())); up() }
        rule.runOnIdle { assertTrue(choices.isEmpty()) }
        dock.performTouchInput {
            down(Offset(width * 0.1f, centerY))
            moveTo(Offset(width * 0.9f, centerY))
            up()
        }
        rule.onNodeWithText(RootTab.Library.label).performClick()
        rule.onNodeWithContentDescription(RootTab.Search.label).performClick()
        rule.runOnIdle { assertEquals(listOf(RootTab.More, RootTab.Library, RootTab.Search), choices) }
    }

    @Test fun draggingSheetAndReleasingInTheSameFrameKeepsTheWholeDistance() {
        var closed = 0
        rule.setContent {
            TrackFerryTheme(ThemePreset.Mist) {
                GlassBottomSheet(visible = true, title = "测试", onDismiss = { closed++ }) {
                    Box(Modifier.fillMaxWidth().height(DesignTokens.Layout.listCoverDp).testTag("body"))
                }
            }
        }
        val body = rule.onNodeWithTag("body", useUnmergedTree = true)
        body.performTouchInput { down(topCenter); moveBy(Offset(0f, height * 0.7f)); cancel() }
        body.performTouchInput { down(topCenter); moveBy(Offset(0f, height * 0.15f)); up() }
        body.performTouchInput {
            down(topCenter)
            moveBy(Offset(0f, height * 0.75f))
            moveBy(Offset(0f, -height * 0.60f))
            up()
        }
        rule.runOnIdle { assertEquals(0, closed) }
        body.performTouchInput {
            down(topCenter)
            repeat(4) { moveBy(Offset(0f, height * 0.16f)) }
            up()
        }
        rule.runOnIdle { assertEquals(1, closed) }
    }

    @Test fun sheetControlsShareTheBackgroundAndCancelledTouchesNeverSubmit() {
        val enabled = mutableStateOf(true)
        val checked = mutableStateOf(false)
        var clicks = 0
        var shared = false
        rule.setContent {
            TrackFerryTheme(ThemePreset.Paper) {
                GlassBottomSheet(visible = true, title = "选项", onDismiss = {}) {
                    val isolated = !LocalGlassBlurEnabled.current && LocalHazeState.current == null &&
                        LocalSheetHazeState.current == null
                    SideEffect { shared = isolated }
                    PwaButton("执行", onClick = { clicks++ }, kind = PwaBtnKind.Primary, enabled = enabled.value)
                    TfSwitch(checked.value, { checked.value = it }, Modifier.testTag("toggle"), enabled.value)
                }
            }
        }
        val action = rule.onNodeWithText("执行")
        val toggle = rule.onNodeWithTag("toggle")
        action.performTouchInput { down(center); cancel() }
        toggle.performTouchInput { down(center); cancel() }
        rule.runOnIdle {
            assertTrue(shared)
            assertEquals(0, clicks)
        }
        toggle.assertIsOff().performClick().assertIsOn()
        action.performTouchInput { click() }
        rule.runOnIdle {
            assertEquals(1, clicks)
            enabled.value = false
        }
        action.assertIsNotEnabled().performTouchInput { click() }
        toggle.assertIsNotEnabled().performTouchInput { click() }
        rule.runOnIdle {
            assertTrue(checked.value)
            assertEquals(1, clicks)
        }
    }

    @Test fun sliderUsesLatestCallbackAndHonorsDisabledState() {
        var old = 0
        var fresh = 0
        val current = mutableStateOf(false)
        val enabled = mutableStateOf(true)
        rule.setContent {
            TrackFerryTheme(ThemePreset.Mist) {
                val second = current.value
                TfSlider(0.5f, { if (second) fresh++ else old++ }, label = "调节", enabled = enabled.value)
            }
        }
        val slider = rule.onNodeWithContentDescription("调节")
        slider.performTouchInput { click() }
        rule.runOnIdle { current.value = true }
        slider.performTouchInput { click() }
        slider.performSemanticsAction(SemanticsActions.SetProgress) { it(0.25f) }
        rule.runOnIdle { enabled.value = false }
        slider.assertIsNotEnabled().performTouchInput { click() }
        rule.runOnIdle {
            assertEquals(1, old)
            assertEquals(2, fresh)
        }
    }

    @Test fun queueOnlyReadsShownSongsAndKeepsIndicesForRepeatedIds() {
        val track = SandboxRepository().library.value.tracks.first().copy(coverUrl = null)
        val read = mutableSetOf<Int>()
        val tracks = object : AbstractList<Track>() {
            override val size = ListRules.MAX_QUEUE
            override fun get(index: Int): Track {
                read += index
                return track.copy(title = "测试曲$index")
            }
        }
        val playback = PlaybackSnapshot(queue = tracks, currentIndex = 3)
        val actions = mutableListOf<Int>()
        rule.setContent {
            TrackFerryTheme(ThemePreset.Night) {
                QueueSheetContent(null, playback, onDismiss = {}, onSelectIndex = { actions += it },
                    onMoveItem = { _, _ -> }, onRemoveItem = { actions += it }, onKeepCurrentOnly = {}, onStopPlayback = {})
            }
        }
        rule.onNodeWithText("测试曲4").performClick()
        rule.onNodeWithContentDescription("移出测试曲5").performClick()
        rule.runOnIdle {
            assertTrue(read.all { it <= playback.currentIndex + ListRules.PAGE })
            assertEquals(listOf(4, 5), actions)
        }
        val list = rule.onNode(hasScrollToIndexAction())
        list.performScrollToIndex(ListRules.PAGE + 1)
        rule.waitForIdle()
        list.performScrollToIndex(ListRules.PAGE + 2)
        rule.onNodeWithText("测试曲${playback.currentIndex + ListRules.PAGE + 1}").performClick()
        rule.runOnIdle { assertEquals(playback.currentIndex + ListRules.PAGE + 1, actions.last()) }
    }
}
