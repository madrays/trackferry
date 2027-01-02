package com.trackferry.nativeapp

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsSelected
import com.trackferry.nativeapp.ui.SongFilter
import com.trackferry.nativeapp.ui.SongFilters
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Alignment
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.swipe
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.test.assertIsDisplayed
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.trackferry.nativeapp.data.SandboxRepository
import com.trackferry.nativeapp.model.PlaybackNotice
import com.trackferry.nativeapp.network.WriteTarget
import com.trackferry.nativeapp.ui.BottomNotice
import com.trackferry.nativeapp.ui.playlistRows
import com.trackferry.nativeapp.design.DesignTokens
import com.trackferry.nativeapp.design.LocalGlassBlurEnabled
import com.trackferry.nativeapp.design.SpecFont
import com.trackferry.nativeapp.design.SpecLineHeight
import com.trackferry.nativeapp.design.SpecPadLeft
import com.trackferry.nativeapp.design.SpecPadRight
import com.trackferry.nativeapp.design.SpecRadius
import com.trackferry.nativeapp.design.ThemePreset
import com.trackferry.nativeapp.design.TrackFerryTheme
import com.trackferry.nativeapp.model.OutputKind
import com.trackferry.nativeapp.model.OutputTarget
import com.trackferry.nativeapp.model.PerformanceTier
import com.trackferry.nativeapp.model.PlaybackSnapshot
import com.trackferry.nativeapp.model.CommentItem
import com.trackferry.nativeapp.model.LyricLine
import com.trackferry.nativeapp.model.SandboxSimulationState
import com.trackferry.nativeapp.ui.FloatingLiquidDock
import com.trackferry.nativeapp.ui.AboutDownloads
import com.trackferry.nativeapp.ui.FamilyDialog
import com.trackferry.nativeapp.ui.HomeScreen
import com.trackferry.nativeapp.ui.LibraryScreen
import com.trackferry.nativeapp.ui.MoreHomeContent
import com.trackferry.nativeapp.ui.SettingsRows
import com.trackferry.nativeapp.ui.settingsDirectory
import com.trackferry.nativeapp.ui.LocalListening
import com.trackferry.nativeapp.ui.LocalFoldersEntry
import com.trackferry.nativeapp.ui.SheetRoute
import com.trackferry.nativeapp.ui.SleepButton
import com.trackferry.nativeapp.ui.SpeakerSleepOptions
import com.trackferry.nativeapp.ui.TimerReading
import com.trackferry.nativeapp.data.SpeakerTimer
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.onNodeWithText
import com.trackferry.nativeapp.ui.RootTab
import com.trackferry.nativeapp.ui.SearchScreen
import com.trackferry.nativeapp.ui.UpdateDialog
import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import kotlin.math.abs

/**
 * 机器布局比对测试：严格读取仓库根目录 `design/parity/spec.json`（412×915 视口实测基准），
 * 在 JVM Robolectric 环境下逐元素断言位置、宽高、圆角、字号、字重、行高与内边距。
 */
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "w412dp-h915dp-xhdpi", sdk = [35])
class SpecParityTest {
    @get:Rule
    val rule = createComposeRule()

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun cameraDenialLeavesTheAddressEditableAndDoesNotConnect() {
        val app = androidx.test.core.app.ApplicationProvider.getApplicationContext<TrackFerryApp>()
        var requested = false
        val permissions = object : androidx.activity.result.ActivityResultRegistryOwner {
            override val activityResultRegistry = object : androidx.activity.result.ActivityResultRegistry() {
                override fun <I, O> onLaunch(requestCode: Int, contract: androidx.activity.result.contract.ActivityResultContract<I, O>,
                    input: I, options: androidx.core.app.ActivityOptionsCompat?) {
                    requested = input == android.Manifest.permission.CAMERA
                    dispatchResult(requestCode, false)
                }
            }
        }
        rule.setContent {
            TrackFerryTheme(ThemePreset.Mist) {
                CompositionLocalProvider(androidx.activity.compose.LocalActivityResultRegistryOwner provides permissions) {
                    com.trackferry.nativeapp.ui.ConnectScreen(app)
                }
            }
        }
        val field = rule.onNodeWithContentDescription("服务端地址").performScrollTo()
        field.performTextInput("127.0.0.1")
        val scan = rule.onNodeWithTag("connect.scan", true)
        assertTrue(scan.fetchSemanticsNode().boundsInRoot.bottom <= field.fetchSemanticsNode().boundsInRoot.top)
        rule.onNodeWithText("扫码填入").performScrollTo().performClick()
        assertTrue(requested)
        field.performTextInput(":18561")
        rule.onNodeWithText("127.0.0.1:18561").assertExists()
        assertTrue(app.serverConfig.value.deviceToken.isEmpty())
        assertTrue(app.serverConfig.value.lanUrl.isEmpty())
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun localAudioControlsAreIndependentAlignedAndReachable() {
        val app = androidx.test.core.app.ApplicationProvider.getApplicationContext<TrackFerryApp>()
        val controller = app.playbackController
        rule.setContent {
            TrackFerryTheme(ThemePreset.Night) {
                com.trackferry.nativeapp.ui.EqSheetContent(app.audioDsp.eqState.value, {}, { _, _ -> })
            }
        }
        assertEquals(0, controller.fadeMillis.value)
        assertFalse(controller.normalizeVolume.value)
        val gain = rule.onNodeWithTag("eq.normalize").assertIsDisplayed()
        val fade = rule.onNodeWithTag("eq.fade", true).assertIsDisplayed()
        assertTrue(gain.fetchSemanticsNode().boundsInRoot.bottom <= fade.fetchSemanticsNode().boundsInRoot.top)
        gain.performClick()
        assertTrue(controller.normalizeVolume.value)
        val slider = rule.onNodeWithContentDescription("切歌淡化")
        slider.performSemanticsAction(SemanticsActions.SetProgress) { it(3251f) }
        assertEquals(3500, controller.fadeMillis.value)
        gain.performClick()
        assertFalse(controller.normalizeVolume.value)
        assertEquals(3500, controller.fadeMillis.value)
        slider.performSemanticsAction(SemanticsActions.SetProgress) { it(0f) }
        assertEquals(0, controller.fadeMillis.value)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun nonMusicTagsShareTheSameHeightAndAlignTheirText() {
        val words = listOf("故事", "睡前", "海浪声", "小鹿")
        var selected = ""
        rule.setContent {
            TrackFerryTheme(ThemePreset.Mist) {
                Column {
                    com.trackferry.nativeapp.ui.NonMusicChips(words.take(3), listOf("故事"), true) { selected = it }
                    com.trackferry.nativeapp.ui.NonMusicChips(words.takeLast(1), emptyList(), true) { selected = it }
                }
            }
        }
        val first = rule.onNodeWithTag("non-music.故事").fetchSemanticsNode().boundsInRoot
        for (word in words) {
            val button = rule.onNodeWithTag("non-music.$word").assertHasClickAction()
            val bounds = button.fetchSemanticsNode().boundsInRoot
            val text = rule.onNodeWithText(word, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
            assertTrue(bounds.height == first.height && abs(text.center.y - bounds.center.y) <= 1f)
            if (word == words.last()) assertTrue(bounds.left == first.left)
            button.performClick()
            rule.runOnIdle { assertTrue(selected == word) }
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun collectionActionsKeepBothDestinationsAlignedAndConfirmSeparately() {
        val song = SandboxRepository().library.value.tracks.first().copy(id = "1", sourceKey = "library")
        val plan = com.trackferry.nativeapp.ui.planAcquire(listOf(
            com.trackferry.nativeapp.ui.AcquireSong(song, "library"),
            com.trackferry.nativeapp.ui.AcquireSong(null, "missing", "晚风"),
        ), JSONObject("""{"status":{"ready":true}}"""))
        var local = false
        var library = false
        rule.setContent {
            TrackFerryTheme(ThemePreset.Mist) {
                com.trackferry.nativeapp.ui.CollectionActions(plan, true, false, { library = true }, {}, { local = true })
            }
        }
        val device = rule.onNodeWithTag("acquire.device").assertIsEnabled()
        val shared = rule.onNodeWithTag("acquire.library").assertIsEnabled()
        val top = shared.fetchSemanticsNode().boundsInRoot
        val bottom = device.fetchSemanticsNode().boundsInRoot
        assertTrue(top.left == bottom.left && top.right == bottom.right && top.bottom == bottom.top)
        device.performClick()
        rule.runOnIdle { assertTrue(local && !library) }
        shared.performClick()
        rule.onNodeWithTag("appUpdate.dialog", useUnmergedTree = true).assertIsDisplayed()
        rule.runOnIdle { assertTrue(!library) }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun songFiltersShareABaselineAndKeepTheActiveSelection() {
        val filter = androidx.compose.runtime.mutableStateOf(SongFilter.All)
        rule.setContent {
            TrackFerryTheme(ThemePreset.Night) {
                Box(Modifier.width(320.dp)) { SongFilters(filter.value, 18, "全部") { filter.value = it } }
            }
        }
        val row = rule.onNodeWithTag("songs.filter.All").fetchSemanticsNode().boundsInRoot
        for (option in SongFilter.entries) {
            val tab = rule.onNodeWithTag("songs.filter.${option.name}")
            tab.performScrollTo().assertIsDisplayed().performClick()
            tab.assertIsSelected()
            assertTrue(tab.fetchSemanticsNode().boundsInRoot.center.y == row.center.y)
            rule.runOnIdle { assertTrue(filter.value == option) }
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun homeSpectrumTracksPlaybackVisibilityAndOutput() {
        val songs = SandboxRepository().library.value.tracks.take(2)
        val state = androidx.compose.runtime.mutableStateOf(PlaybackSnapshot(queue = songs, isPlaying = true, currentIndex = 0))
        val active = androidx.compose.runtime.mutableStateOf(true)
        rule.mainClock.autoAdvance = false
        rule.setContent {
            CompositionLocalProvider(com.trackferry.nativeapp.ui.LocalTabActive provides active.value) {
                HomeFixture(false, state.value, listOf(LyricLine(0, 30_000, "港湾")))
            }
        }
        fun checkVisible(expected: Boolean) {
            rule.mainClock.advanceTimeBy(100)
            val node = rule.onNodeWithTag("home.spectrum", useUnmergedTree = true)
            if (expected) {
                val right = node.assertIsDisplayed().fetchSemanticsNode().boundsInRoot.right
                val tools = rule.onNodeWithContentDescription("选择歌词来源").fetchSemanticsNode().boundsInRoot
                assertTrue(right < tools.left)
            } else node.assertDoesNotExist()
        }
        checkVisible(true)
        state.value = state.value.copy(isPlaying = false)
        checkVisible(false)
        state.value = state.value.copy(isPlaying = true, isScrubbing = true)
        checkVisible(false)
        state.value = state.value.copy(isScrubbing = false, currentIndex = 1)
        checkVisible(true)
        active.value = false
        checkVisible(false)
        active.value = true
        state.value = state.value.copy(outputTargetId = "speaker")
        checkVisible(false)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun relatedGroupAddsTheWholeSetFromTheCollapsedView() {
        val songs = SandboxRepository().library.value.tracks.take(5)
        val group = com.trackferry.nativeapp.ui.RelatedGroup("同张专辑", songs)
        var selected = emptyList<com.trackferry.nativeapp.model.Track>()
        rule.setContent {
            TrackFerryTheme(ThemePreset.Mist) {
                Box(Modifier.width(320.dp)) {
                    com.trackferry.nativeapp.ui.RelatedList(listOf(group), false, null, {}) { selected = it }
                }
            }
        }
        rule.onNodeWithTag("related.groups", useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithText("加入队尾", substring = true).assertIsDisplayed().performClick()
        rule.runOnIdle { assertTrue(selected === songs) }
        rule.onNodeWithText(songs.first().title).performClick()
        rule.runOnIdle { assertTrue(selected == songs.take(1)) }
    }

    private val spec: JSONObject by lazy {
        val candidates = listOf(
            File("../../design/parity/spec.json"),
            File("../design/parity/spec.json"),
            File("design/parity/spec.json"),
        )
        val file = candidates.firstOrNull { it.exists() }
            ?: error("找不到 design/parity/spec.json（cwd=${File(".").absolutePath}）")
        JSONObject(file.readText())
    }

    // 与 design/parity/parity.mjs 的 TOL 一致
    private val tol = mapOf(
        "x" to 1f,
        "y" to 1f,
        "w" to 1f,
        "h" to 1f,
        "radius" to 0.5f,
        "fontSize" to 0.5f,
        "fontWeight" to 20f,
        "lineHeight" to 1f,
        "padLeft" to 1f,
        "padRight" to 1f,
    )

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun betaOpensOnlyOnRequestAndDoesNotUseTheServerVersion() {
        val opened = mutableListOf<String>()
        rule.setContent {
            TrackFerryTheme(ThemePreset.Mist) {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 1.4f)) {
                    Column(Modifier.width(DesignTokens.Layout.dockCapsuleMaxWidthDp).verticalScroll(rememberScrollState())) {
                        AboutDownloads("1.2.3") { opened.add(it) }
                    }
                }
            }
        }
        val fold = rule.onNodeWithTag("about.downloads")
        fold.assertIsDisplayed().assertHasClickAction()
        rule.onNodeWithText("iOS", substring = true).assertIsDisplayed()
        rule.onNodeWithTag("about.beta").assertDoesNotExist()
        fold.performClick()
        for (requirement in listOf("Android 8.0", "19041", "老祖", "Android 6.0", "1.2.0401")) {
            val note = rule.onNodeWithText(requirement, substring = true)
            val lines = mutableListOf<TextLayoutResult>()
            note.performScrollTo().assertIsDisplayed().performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(lines) }
            assertTrue(requirement, !lines.single().hasVisualOverflow)
        }
        assertTrue(opened.isEmpty())
        rule.onNodeWithTag("about.beta").performScrollTo().assertIsDisplayed().performClick()
        rule.onNodeWithText("↓ APK").performScrollTo().performClick()
        rule.onNodeWithText("↓ 64 位").performScrollTo().performClick()
        rule.onNodeWithText("↓ 32 位").performScrollTo().performClick()
        rule.onNodeWithText("↓ x86-64").performScrollTo().performClick()
        rule.onNodeWithText("↓ ARM64").performScrollTo().performClick()
        assertTrue(opened == listOf(
            "https://github.com/madrays/trackferry/releases/tag/apple-beta",
            "https://github.com/madrays/trackferry/releases/download/v1.2.3/trackferry-android-1.2.3.apk",
            "https://github.com/madrays/trackferry/releases/download/v1.2.3/trackferry-tv-1.2.3-android-arm64-v8a.apk",
            "https://github.com/madrays/trackferry/releases/download/v1.2.3/trackferry-tv-1.2.3-android-armeabi-v7a.apk",
            "https://github.com/madrays/trackferry/releases/download/v1.2.3/trackferry-1.2.3-fnos-x86.fpk",
            "https://github.com/madrays/trackferry/releases/download/v1.2.3/trackferry-1.2.3-fnos-arm.fpk",
        ))
    }

    @Test fun queueSearchAcceptsSongAndArtist() {
        var query = ""
        rule.setContent {
            TrackFerryTheme(preset = ThemePreset.Night) {
                com.trackferry.nativeapp.ui.QueueQuery(query) { query = it }
            }
        }
        rule.onNodeWithTag("queue.find").assertIsDisplayed()
        rule.onNode(androidx.compose.ui.test.hasSetTextAction()).performTextInput("虚构歌手")
        rule.runOnIdle { assertTrue(query == "虚构歌手") }
    }

    @Test
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    fun libraryBatchBarFitsPhoneAndSelectsPage() {
        val selection = com.trackferry.nativeapp.ui.TrackSelection()
        val song = SandboxRepository().library.value.tracks.first()
        selection.enter((1..2001).map { song.copy(id = it.toString(), sourceKey = "library") }, paged = true)
        val layout = DesignTokens.Layout
        rule.setContent {
            TrackFerryTheme(preset = ThemePreset.Night) {
                Box(Modifier.width(360.dp).padding(horizontal = layout.dockHorizontalMarginDp)) {
                    if (selection.active) com.trackferry.nativeapp.ui.BatchActionBar(selection)
                }
            }
        }
        val bar = rule.onNodeWithTag("library.batch").assertIsDisplayed()
        bar.assertHeightIsEqualTo(layout.nowBarHeightDp).assertWidthIsEqualTo(360.dp - layout.dockHorizontalMarginDp * 2)
        val attributes = bar.fetchSemanticsNode().config
        assertTrue(attributes.getOrNull(SpecRadius) == layout.nowBarRadiusDp.value)
        assertTrue(attributes.getOrNull(SpecPadLeft) == layout.space3xlDp.value)
        assertTrue(attributes.getOrNull(SpecPadRight) == layout.spaceSmDp.value)
        assertTrue(attributes.getOrNull(SpecFont) == (14f to 520))
        rule.onNodeWithText("加入歌单").assertIsNotEnabled()
        rule.onNodeWithText("全选本页").assertHeightIsEqualTo(layout.chipHeightDp).performClick()
        // 跨批写入后，全选本页必须包括第 2001 首，原来的单批上限只约束请求。
        rule.runOnIdle { assertTrue(selection.count == 2001 && selection.ordered().last().id == "2001") }
        rule.onNodeWithText("已选 2001 首").assertIsDisplayed()
        rule.onNodeWithText("加入歌单").assertIsEnabled().assertIsDisplayed()
        for (label in listOf("已选 2001 首", "取消全选", "取消", "加入歌单")) {
            val results = mutableListOf<TextLayoutResult>()
            rule.onNodeWithText(label, useUnmergedTree = true).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(results) }
            val result = results.single()
            assertTrue("$label / $result / 文字宽高 ${result.multiParagraph.width} × ${result.multiParagraph.height}",
                result.lineCount == 1 && !result.hasVisualOverflow && result.getLineEnd(0) == label.length)
        }
        rule.onNodeWithText("取消全选").performClick()
        rule.onNodeWithText("已选 0 首").assertIsDisplayed()
        rule.onNodeWithText("取消").performClick()
        bar.assertDoesNotExist()
    }

    @Test
    fun missingEntryOffersSearchAndRemovalWithoutPlayback() {
        val song = SandboxRepository().library.value.tracks.first().copy(sourceKey = "missing", streamUrl = null)
        var removed = false
        rule.setContent {
            TrackFerryTheme(preset = ThemePreset.Night) {
                com.trackferry.nativeapp.ui.TrackMenuSheetContent(
                    song, targets = emptyList(), playback = PlaybackSnapshot(), entryMenu = true,
                    onDismiss = {}, onSelectTarget = {}, onPlayNow = {}, onPlayNext = {}, onAddToTail = {},
                    onAddToPlaylist = {}, onToggleFavorite = {}, onViewAlbum = {}, onViewArtist = {}, onSearchTrack = {},
                    fromPlaylistName = "甲", onRemoveFromPlaylist = { removed = true },
                )
            }
        }
        for (action in listOf("从这首开始", "下一首放", "放到队尾", "加入歌单", "看歌手", "看专辑")) {
            rule.onNodeWithText(action).assertDoesNotExist()
        }
        rule.onNodeWithText("去搜一下").assertIsDisplayed()
        rule.onNodeWithText("从这个歌单移除").performClick()
        rule.runOnIdle { assertTrue(removed) }
    }

    @Test
    fun renameKeepsErrorInSheetAndBlocksDuplicateSubmission() = checkPlaylistFailure(com.trackferry.nativeapp.ui.PlaylistEdit.Rename)

    @Test
    fun deleteKeepsErrorInSheetAndBlocksDuplicateSubmission() = checkPlaylistFailure(com.trackferry.nativeapp.ui.PlaylistEdit.Delete)

    private fun checkPlaylistFailure(mode: com.trackferry.nativeapp.ui.PlaylistEdit) {
        val playlist = SandboxRepository().library.value.playlists.first()
        val reply = kotlinx.coroutines.CompletableDeferred<Unit>()
        var submissions = 0
        var closed = false
        rule.setContent {
            TrackFerryTheme(preset = ThemePreset.Night) {
                com.trackferry.nativeapp.ui.PlaylistEditDialog(mode, playlist, emptySet(), onClose = { closed = true }) { _, _ ->
                    submissions++
                    reply.await()
                    error("模拟服务器拒绝")
                }
            }
        }
        rule.onNodeWithText(mode.confirm).performClick()
        rule.onNodeWithText("正在处理").assertIsNotEnabled()
        rule.onNodeWithText("取消").assertIsNotEnabled()
        rule.runOnIdle { reply.complete(Unit) }
        rule.onNodeWithText("模拟服务器拒绝").assertIsDisplayed()
        rule.onNodeWithText(mode.confirm).assertIsEnabled()
        rule.runOnIdle { assertTrue(!closed && submissions == 1) }
    }

    @Test
    fun playlistNameKeepsItsValueAcrossDestinationLimits() {
        val sources = listOf(com.trackferry.nativeapp.model.PlaylistSource.Local,
            com.trackferry.nativeapp.model.PlaylistSource("feiniu", "乙", true),
            com.trackferry.nativeapp.model.PlaylistSource("other", "丙", false))
        rule.setContent {
            TrackFerryTheme(preset = ThemePreset.Night) {
                com.trackferry.nativeapp.ui.NewPlaylistForm(sources, isOpen = { true }, onCancel = {}, onCreated = {})
            }
        }
        rule.onNodeWithText("丙").assertDoesNotExist()
        rule.onNodeWithTag("lists.name").performTextInput("歌".repeat(40))
        rule.onNodeWithText("创建歌单").assertIsEnabled()
        rule.onNodeWithText("乙").performClick()
        rule.onNodeWithText("创建歌单").assertIsNotEnabled()
        rule.onNodeWithText(sources.first().name).performClick()
        rule.onNodeWithText("创建歌单").assertIsEnabled()
    }

    @Test
    fun playlistNoticeKeepsEachActionOnItsOwnRow() {
        val track = SandboxRepository().library.value.tracks.first()
        var opened = ""
        var progress = false
        var retried = ""
        val rows = listOf(
            WriteTarget("a", "甲", "changed"),
            WriteTarget("b", "乙", "queued"),
            WriteTarget("c", "丙", "failed", "没有写入权限"),
        ).flatMap { it.playlistRows("通勤", null, true, true) }
        val notice = PlaybackNotice("通勤", true, playlist = PlaybackNotice.PlaylistResult(track, rows, { true }) { retried = it })
        rule.setContent {
            TrackFerryTheme(preset = ThemePreset.Night) {
                Box(Modifier.width(360.dp)) {
                    BottomNotice(notice, {}, onOpenPlaylist = { opened = it }, onProgress = { progress = true })
                }
            }
        }
        rule.onNodeWithTag("lists.notice").assertIsDisplayed()
        rule.onNodeWithText("看歌单").performClick()
        rule.onNodeWithText("看进度").performClick()
        rule.onNodeWithText("重试").performScrollTo().performClick()
        rule.runOnIdle { assertTrue(opened == "a" && progress && retried == "c") }
    }

    @Test
    fun listWriteResultsShowOnlyFailedRetryTargets() {
        val report = com.trackferry.nativeapp.network.WriteResults(listOf(
            com.trackferry.nativeapp.network.WriteTarget("a", "甲", "queued"),
            com.trackferry.nativeapp.network.WriteTarget("b", "乙", "failed", "未连接"),
            com.trackferry.nativeapp.network.WriteTarget("c", "丙", "skipped"),
        ))
        var retried = emptyList<String>()
        rule.setContent {
            TrackFerryTheme(preset = ThemePreset.Night) {
                Box(Modifier.width(360.dp)) {
                    com.trackferry.nativeapp.ui.WriteResultsPanel(report, false, null) { retried = it }
                }
            }
        }
        report.targets.forEach { rule.onNodeWithText(it.name).assertIsDisplayed() }
        rule.onNodeWithText(report.targets[1].detail).assertIsDisplayed()
        rule.onNodeWithText("重试失败的位置").performClick()
        rule.runOnIdle { assertTrue(retried == listOf("b")) }
    }

    @Test
    fun folderVideoUsesTheFolderSpacingAndKeepsTheWholeRowClickable() {
        val layout = DesignTokens.Layout
        val item = com.trackferry.nativeapp.player.MvItem(71, "清晨的湖面", width = 1920, height = 1080)
        var opened = false
        rule.setContent {
            TrackFerryTheme(preset = ThemePreset.Mist) {
                com.trackferry.nativeapp.ui.FolderVideoRow(item, Modifier.width(layout.dockCapsuleMaxWidthDp)) { opened = true }
            }
        }
        val row = rule.onNodeWithTag("folder.video.71").assertIsDisplayed().assertHasClickAction()
        val attributes = row.fetchSemanticsNode().config
        assertTrue(attributes.getOrNull(SpecRadius) == layout.folderGlyphDp.value)
        assertTrue(attributes.getOrNull(SpecPadLeft) == layout.spaceMdDp.value)
        assertTrue(attributes.getOrNull(SpecPadRight) == layout.spaceMdDp.value)
        assertTrue(attributes.getOrNull(SpecFont)?.first == DesignTokens.TypeSize.folderNote.value)
        row.performClick()
        rule.runOnIdle { assertTrue(opened) }
    }

    @Test
    fun familyPanelUsesSharedSpacingAndRadius() {
        rule.setContent {
            TrackFerryTheme(preset = ThemePreset.Night) {
                FamilyDialog({}) { androidx.compose.material3.Text("家庭成员") }
            }
        }
        val panel = rule.onNodeWithTag("family.manager", useUnmergedTree = true).assertIsDisplayed()
        val attributes = panel.fetchSemanticsNode().config
        assertTrue(attributes.getOrNull(SpecRadius) == DesignTokens.Layout.nowBarRadiusDp.value)
        assertTrue(attributes.getOrNull(SpecPadLeft) == DesignTokens.Layout.gutterDp.value)
        assertTrue(attributes.getOrNull(SpecPadRight) == DesignTokens.Layout.gutterDp.value)
    }

    @Test
    fun updateDialogUsesTheSharedPanelRadius() {
        rule.setContent {
            TrackFerryTheme(preset = ThemePreset.Night) {
                UpdateDialog("更新这台设备", {}) {}
            }
        }
        val panel = rule.onNodeWithTag("appUpdate.dialog", useUnmergedTree = true)
        panel.assertIsDisplayed()
        val radius = panel.fetchSemanticsNode().config.getOrNull(SpecRadius)
        assertTrue("更新面板应沿用弹窗圆角", radius == DesignTokens.Layout.nowBarRadiusDp.value)
    }

    @Test
    fun homePageMatchesSpec() = renderHome(false)

    @Test
    fun modeRowAndRecentSongsAreCompactAndActionable() {
        val track = SandboxRepository().library.value.tracks.first()
        var opened = false
        var played = false
        var library = false
        val entries = androidx.compose.runtime.mutableStateOf(listOf(com.trackferry.nativeapp.player.HeardTrack(track, 1L)))
        rule.setContent {
            TrackFerryTheme(preset = ThemePreset.Mist) {
                androidx.compose.foundation.layout.Column {
                    com.trackferry.nativeapp.ui.ModeRow(false) { opened = true }
                    com.trackferry.nativeapp.ui.RecentSongs(entries.value, track.id, false,
                        library = { library = true }, clear = { entries.value = emptyList() }) { played = it == track }
                }
            }
        }
        val row = rule.onNodeWithTag("listen.mode.row", useUnmergedTree = true)
        assertTrue(row.fetchSemanticsNode().boundsInRoot.height <= with(rule.density) { DesignTokens.Layout.nowBarHeightDp.toPx() + 1 })
        row.performClick()
        rule.onNodeWithText(track.title).performClick()
        rule.onNodeWithText("清空记录").performClick()
        rule.onNodeWithText("确认清空").performClick()
        rule.onNodeWithText("去曲库选歌").performClick()
        rule.runOnIdle { assertTrue(opened && played && library) }
        assertTrue(com.trackferry.nativeapp.ui.platformDrawableRes("library") == R.drawable.fish_mark)
    }

    @Test
    fun listeningAboutIncludesDownloadsAndCredits() {
        rule.setContent {
            TrackFerryTheme(preset = ThemePreset.Night) {
                com.trackferry.nativeapp.ui.ListeningAbout {}
            }
        }
        rule.onNodeWithTag("listen.about", useUnmergedTree = true).assertIsDisplayed()
        fun statusLinks(): List<String> {
            val status = rule.onNodeWithText("iOS 与 Mac", substring = true, useUnmergedTree = true)
                .fetchSemanticsNode().config[SemanticsProperties.Text].single()
            return status.getLinkAnnotations(0, status.length).mapNotNull { (it.item as? LinkAnnotation.Url)?.url }
        }
        assertTrue(statusLinks() == listOf("https://github.com/madrays/trackferry/releases/tag/apple-beta"))
        rule.onNodeWithText("下载客户端").performClick()
        rule.onNodeWithText("安卓手机").assertExists()
        assertTrue(statusLinks().isEmpty())
        rule.onNodeWithTag("about.beta").assertHasClickAction()
        rule.onNodeWithText("madrays ↗").assertExists()
    }

    @Test
    @Config(qualifiers = "w360dp-h780dp-xhdpi")
    fun updateReminderStaysClearOfTheBrandAndTheSong() {
        var opened = false
        var dismissed = false
        val track = SandboxRepository().library.value.tracks.first()
        rule.setContent {
            HomeFixture(false, PlaybackSnapshot(queue = listOf(track)), emptyList()) {
                com.trackferry.nativeapp.ui.UpdatePill("服务端可升到 1.100.10", androidx.compose.ui.graphics.Color.Green,
                    onOpen = { opened = true }, onDismiss = { dismissed = true })
            }
        }
        fun bounds(tag: String) = rule.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val pill = bounds("home.updateReminder")
        assertTrue("压住品牌字 $pill", pill.left >= bounds("topbar.wordmark").right)
        assertTrue("伸出顶栏 $pill", pill.top >= bounds("topbar.fish").top && pill.bottom <= bounds("topbar.fish").bottom)
        assertTrue("伸出屏幕 $pill", pill.right <= rule.onRoot().fetchSemanticsNode().boundsInRoot.right)
        rule.onNodeWithText("服务端可升到 1.100.10").performClick()
        rule.onNode(androidx.compose.ui.test.SemanticsMatcher("收起") {
            it.config.getOrNull(androidx.compose.ui.semantics.SemanticsActions.OnClick)?.label == "收起更新提醒"
        }).performClick()
        rule.runOnIdle { assertTrue(opened && dismissed) }
    }


    @Test @Config(application = android.app.Application::class, qualifiers = "w412dp-h915dp-xhdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun pausedCommentSharesThePhoneStageDrag() = dragFromComment()

    @Test @Config(application = android.app.Application::class, qualifiers = "w720dp-h424dp-land-xhdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun pausedCommentSharesTheLandscapeStageDrag() = dragFromComment()

    @Test @Config(application = android.app.Application::class, qualifiers = "w1024dp-h768dp-land-xhdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun pausedCommentOnTabletCoverMovesTheLyricsPane() = dragFromComment()

    private fun dragFromComment() {
        val track = SandboxRepository().library.value.tracks.first().copy(coverUrl = null)
        val lines = List(24) { LyricLine(it * 3000L, (it + 1) * 3000L, "测试歌词 $it") }
        val comment = CommentItem("sample", "虚构听众", "刚亮起的灯", 1, "")
        val playing = androidx.compose.runtime.mutableStateOf(true)
        val opened = mutableListOf<String?>()
        val seeks = mutableListOf<Long>()
        // 气泡在播放中逐帧上浮，先手动推进时钟，暂停后再等待界面空闲。
        rule.mainClock.autoAdvance = false
        rule.setContent {
            HomeFixture(false, PlaybackSnapshot(queue = listOf(track), isPlaying = playing.value,
                durationMs = track.durationMs), lines, comments = listOf(comment),
                openComments = { opened += it }, seek = { seeks += it })
        }
        // 让真实气泡升进舞台，再暂停。触点从气泡节点取，不依赖固定屏幕坐标。
        rule.mainClock.advanceTimeBy(3_000)
        rule.runOnUiThread { playing.value = false }
        rule.mainClock.advanceTimeByFrame()
        rule.mainClock.autoAdvance = true
        val bubble = rule.onNodeWithText(comment.content).assertIsDisplayed().assertHasClickAction()
        val start = bubble.fetchSemanticsNode().boundsInRoot.center
        val lyrics = rule.onNodeWithTag("home.lyrics", useUnmergedTree = true)
        val original = lyrics.fetchSemanticsNode().boundsInRoot
        val end = start - Offset(original.width * 0.40f, -original.height * 0.02f)
        val root = rule.onRoot()
        root.performTouchInput { down(start); moveTo(end) }
        rule.waitForIdle()
        assertTrue(lyrics.fetchSemanticsNode().boundsInRoot.width < original.width * 0.8f)
        root.performTouchInput { cancel() }
        rule.waitForIdle()
        assertTrue(abs(lyrics.fetchSemanticsNode().boundsInRoot.width - original.width) < 1f)
        rule.onNodeWithText("全部热评").assertDoesNotExist()
        assertTrue((bubble.fetchSemanticsNode().boundsInRoot.center - start).getDistance() < 1f)
        root.performTouchInput { click(start) }
        rule.onNodeWithText("全部热评").assertIsDisplayed().performTouchInput { click() }
        rule.runOnIdle { assertTrue(opened == listOf(comment.id) && seeks.isEmpty()) }
        root.performTouchInput { swipe(start, end) }
        rule.onNodeWithTag("home.songDetails", useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithText("歌词").performClick()
        lyrics.assertIsDisplayed()
        rule.onNodeWithTag("home.lyrics.active", useUnmergedTree = true)
            .performTouchInput { click(Offset(width * 0.08f, centerY)) }
        rule.runOnIdle { assertTrue(seeks == listOf(0L) && opened == listOf(comment.id)) }
        val axis = rule.onNode(hasScrollToIndexAction()).fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
        val before = axis.value()
        lyrics.performTouchInput { swipe(Offset(width * 0.1f, height * 0.8f), Offset(width * 0.1f, height * 0.2f)) }
        rule.runOnIdle { assertTrue(axis.value() > before) }
        rule.onNodeWithTag("home.progress", useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithTag("home.songDetails", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test fun swipeBetweenArtworkLyricsAndDetailsKeepsControlsReachable() {
        val song = SandboxRepository().library.value.tracks.first().copy(coverUrl = null)
        rule.setContent {
            HomeFixture(false, PlaybackSnapshot(queue = listOf(song)), emptyList())
        }
        val stage = rule.onNodeWithTag("home.pages", useUnmergedTree = true)
        stage.performTouchInput { swipeRight() }
        rule.onNodeWithTag("home.largeCover", useUnmergedTree = true).assertIsDisplayed().performClick()
        stage.performTouchInput { swipeLeft() }
        rule.onNodeWithTag("home.songDetails", useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithText("沉浸播放").performClick()
        rule.onNodeWithTag("home.progress", useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithText("退出沉浸").performClick()
        rule.onNodeWithTag("topbar.fish", useUnmergedTree = true).assertIsDisplayed()
    }

    @Test
    fun activeLyricCentersAndControlsClearNavigation() {
        val lines = List(15) { index -> LyricLine(index * 3000L, (index + 1) * 3000L, "示例歌词 $index", "译文") }
        val current = androidx.compose.runtime.mutableIntStateOf(0)
        val track = SandboxRepository().library.value.tracks.first()
        rule.setContent {
            val playback = PlaybackSnapshot(queue = listOf(track), pendingSeekTargetMs = current.intValue * 3000L + 500)
            HomeFixture(false, playback, lines)
        }
        fun bounds(tag: String) = rule.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        for (index in listOf(0, 7, 14)) {
            rule.runOnIdle { current.intValue = index }
            rule.mainClock.advanceTimeBy(900)
            rule.onNodeWithText("示例歌词 $index").assertIsDisplayed()
            assertTrue("第 $index 行未居中", abs(bounds("home.lyrics.active").center.y - bounds("home.lyrics").center.y) <= 2f)
        }
        val clearance = with(rule.density) { (DesignTokens.Layout.dockBottomMarginDp + DesignTokens.Layout.dockHeightDp).toPx() }
        assertTrue(bounds("home.outputChip").bottom <= rule.onRoot().fetchSemanticsNode().boundsInRoot.bottom - clearance)
    }


    @Test
    @Config(qualifiers = "w360dp-h800dp-xhdpi")
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    fun homePillOn360() = checkHomePill(mvMin = 68, acquireMin = 72)

    @Test
    @Config(qualifiers = "w320dp-h720dp-xhdpi")
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    fun homePillOn320() = checkHomePill(mvMin = 28, acquireMin = 32)

    private fun checkWholeQuality(source: String, quality: String) {
        val pill = rule.onNodeWithTag("home.quality", useUnmergedTree = true)
            .assertIsDisplayed().assertHasClickAction().fetchSemanticsNode().boundsInRoot
        val actions = rule.onNodeWithTag("home.trackActions", useUnmergedTree = true)
            .assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue("按钮挡住音质 $pill $actions", !pill.overlaps(actions))
        val inPill = hasAnyAncestor(hasTestTag("home.quality"))
        if (source.isBlank()) {
            rule.onNodeWithTag("home.quality").assert(SemanticsMatcher.expectValue(
                SemanticsProperties.Text, listOf(androidx.compose.ui.text.AnnotatedString(quality))))
        }
        for (text in listOf(source, quality).filter { it.isNotBlank() }) {
            val layouts = mutableListOf<TextLayoutResult>()
            val node = rule.onNode(hasText(text) and inPill, useUnmergedTree = true)
                .assertIsDisplayed().performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            val result = layouts.single()
            // 语义树按父布局的最大宽度重建段落，逐行核对实际绘制的字和可见边界。
            assertTrue("$text 被截断", !result.didOverflowHeight && result.getLineEnd(result.lineCount - 1) == text.length)
            for (line in 0 until result.lineCount) {
                assertTrue("$text 第 $line 行显示不全", !result.isLineEllipsized(line) &&
                    result.getLineLeft(line) >= 0 && result.getLineRight(line) <= result.size.width)
            }
            val bounds = node.fetchSemanticsNode().boundsInRoot
            assertTrue("$text 超出胶囊 $bounds $pill", pill.intersect(bounds) == bounds &&
                bounds.width >= result.size.width && bounds.height >= result.size.height)
        }
    }

    @Test @Config(qualifiers = "w320dp-h640dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun homePillOnListeningPhone() = checkPlayingPill("320")

    @Test @Config(qualifiers = "w390dp-h844dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun homePillOnPhone() = checkPlayingPill("390")

    @Test @Config(qualifiers = "w640dp-h360dp-land-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun homePillOnLandscapePhone() = checkPlayingPill("640")

    @Test @Config(qualifiers = "w1024dp-h768dp-land-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun homePillOnTablet() = checkPlayingPill("1024")

    private fun checkPlayingPill(width: String) {
        val track = SandboxRepository().library.value.tracks.first().copy(
            id = "42", title = "午后的渡口", artist = "林间", album = "风吹麦田", sourceKey = "library",
            qualityLabel = "FLAC · 24bit/192kHz", isOfflineCached = false, coverUrl = null,
        )
        val song = androidx.compose.runtime.mutableStateOf(track)
        val preset = androidx.compose.runtime.mutableStateOf(ThemePreset.Night)
        val listen = androidx.compose.runtime.mutableStateOf(false)
        lateinit var view: android.view.View
        rule.setContent {
            view = androidx.compose.ui.platform.LocalView.current
            Box(Modifier.fillMaxSize().background(DesignTokens.paletteFor(preset.value).bg)) {
                HomeFixture(listen.value, PlaybackSnapshot(queue = listOf(song.value), durationMs = track.durationMs),
                    listOf(LyricLine(0, 30_000, "此刻风平浪静")), preset = preset.value)
            }
        }
        val cases = listOf(
            track.copy(sourceKey = "folder", qualityLabel = "MP3") to "音乐文件夹",
            track to "曲库",
            track.copy(sourceKey = "feiniu", qualityLabel = "DTS-WAV") to "飞牛音乐",
            track.copy(id = "subsonic-demo:42", sourceKey = "subsonic-demo", origin = "ytm") to "YouTube Music",
            track.copy(id = "name:42", sourceKey = "online", qualityLabel = "MP3 320k") to "",
        )
        for (theme in listOf(ThemePreset.Night, ThemePreset.Mist)) for (local in listOf(true, false)) {
            for ((item, source) in cases) {
                rule.runOnIdle { preset.value = theme; listen.value = local; song.value = item }
                rule.mainClock.advanceTimeBy(500)
                checkWholeQuality(source, item.qualityLabel)
                rule.onNodeWithContentDescription("加入歌单", substring = true).assertIsDisplayed()
                rule.onNodeWithTag("home.progress", useUnmergedTree = true).assertIsDisplayed()
                System.getenv("TRACKFERRY_UI_PREVIEW")?.let { dir ->
                    val mode = if (local) "纯听" else "全功能"
                    val tone = if (theme == ThemePreset.Night) "深" else "浅"
                    val sample = when (source) {
                        "曲库" -> "FLAC"
                        "YouTube Music" -> "长来源"
                        "" -> "仅音质"
                        else -> item.qualityLabel
                    }
                    val image = android.graphics.Bitmap.createBitmap(view.width, view.height, android.graphics.Bitmap.Config.ARGB_8888)
                    rule.runOnUiThread { view.draw(android.graphics.Canvas(image)) }
                    java.io.File(dir, "安卓-$mode-$tone-$width-$sample.png").outputStream().use {
                        image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
                    }
                }
            }
        }
    }

    @Test fun featurePlayerMvOpensTheCurrentTrackOnly() {
        val track = SandboxRepository().library.value.tracks.first().copy(id = "42", sourceKey = "library")
        val song = androidx.compose.runtime.mutableStateOf(track)
        var opened: Long? = null
        val mv = com.trackferry.nativeapp.ui.MvEntry(setOf(42L)) { _, id -> opened = id }
        rule.setContent {
            CompositionLocalProvider(com.trackferry.nativeapp.ui.LocalMv provides mv) {
                HomeFixture(false, PlaybackSnapshot(queue = listOf(song.value)), emptyList())
            }
        }
        val tag = "看《${track.title}》的 MV"
        com.trackferry.nativeapp.ui.phoneFeatures().check("player.mv", rule.onAllNodesWithContentDescription(tag).fetchSemanticsNodes().size)
        rule.onNodeWithContentDescription(tag).assertIsDisplayed().performClick()
        rule.runOnIdle { assertEquals(42L, opened); song.value = track.copy(id = "43") }
        rule.onNodeWithContentDescription("MV", substring = true).assertDoesNotExist()
    }

    private fun checkHomePill(mvMin: Int, acquireMin: Int) {
        val quality = "FLAC 24bit 96kHz"
        val local = SandboxRepository().library.value.tracks.first().copy(
            id = "42", sourceKey = "library", qualityLabel = quality, isOfflineCached = false,
        )
        val online = local.copy(id = "kugou:1", sourceKey = "kugou")
        val song = androidx.compose.runtime.mutableStateOf(local)
        val mv = com.trackferry.nativeapp.ui.MvEntry(setOf(42L)) { _, _ -> }
        rule.setContent {
            CompositionLocalProvider(com.trackferry.nativeapp.ui.LocalMv provides mv) {
                HomeFixture(false, PlaybackSnapshot(queue = listOf(song.value)), emptyList())
            }
        }
        // 无歌词时多一个查找键，仍要给来源和音质留下原来的宽度。
        rule.onNodeWithContentDescription("MV", substring = true).assertIsDisplayed()
        val pill = rule.onNodeWithText(quality)
        pill.assertWidthIsAtLeast(mvMin.dp)
        checkWholeQuality("曲库", quality)
        song.value = online
        pill.assertWidthIsAtLeast(acquireMin.dp)
        checkWholeQuality("酷狗", quality)
        rule.onNodeWithContentDescription("转存", substring = true)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
            .assertHasClickAction()
    }

    @Test
    @Config(application = android.app.Application::class)
    fun lyricToolsKeepCloseVisibleWhileScrollingAndRespondToBack() {
        val track = SandboxRepository().library.value.tracks.first().copy(coverUrl = null)
        val lines = listOf(LyricLine(0, 20_000, "示例", "译文"))
        lateinit var back: androidx.activity.OnBackPressedDispatcher
        rule.setContent {
            back = androidx.activity.compose.LocalOnBackPressedDispatcherOwner.current!!.onBackPressedDispatcher
            HomeFixture(false, PlaybackSnapshot(queue = listOf(track), durationMs = track.durationMs), lines)
        }
        rule.onNodeWithTag("home.progress", useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithContentDescription("调整歌词").performClick()
        rule.onNodeWithText("源").performScrollTo().assertIsDisplayed()
        rule.onNodeWithContentDescription("收起歌词调整").assertWidthIsAtLeast(DesignTokens.Layout.chipHeightDp)
        rule.runOnIdle { back.onBackPressed() }
        rule.onNodeWithContentDescription("调整歌词").assertIsDisplayed()
    }

    @Test
    @Config(application = android.app.Application::class)
    fun trackActionsAreAlignedAndDispatchOnce() {
        val track = SandboxRepository().library.value.tracks.first().copy(coverUrl = null)
        val calls = mutableListOf<String>()
        rule.setContent {
            TrackFerryTheme(ThemePreset.Mist) {
                com.trackferry.nativeapp.ui.TrackMenuSheetContent(
                    track, emptyList(), PlaybackSnapshot(), onDismiss = { calls.add("close") },
                    onSelectTarget = {}, onPlayNow = { calls.add("play") }, onPlayNext = { calls.add("next") },
                    onAddToTail = {}, onAddToPlaylist = {}, onViewAlbum = {}, onViewArtist = {},
                )
            }
        }
        val now = rule.onNodeWithTag("track.play")
        val next = rule.onNodeWithTag("track.next")
        val first = now.fetchSemanticsNode()
        val second = next.fetchSemanticsNode()
        assertTrue(first.boundsInRoot.height == second.boundsInRoot.height)
        assertTrue(first.boundsInRoot.height >= with(rule.density) { DesignTokens.Layout.chipHeightDp.toPx() })
        assertTrue(first.config.getOrNull(SpecRadius) == DesignTokens.Layout.space2xlDp.value)
        now.performClick()
        next.performClick()
        assertTrue(calls == listOf("play", "close", "next", "close"))
    }

    @Test
    @Config(application = android.app.Application::class)
    fun albumArtworkStaysSquareAndLongBackLabelLeavesTheOutputReachable() {
        val library = SandboxRepository().library.value
        val album = library.albums.first().copy(coverUrl = null)
        val output = OutputTarget("local", "本机", "", OutputKind.Local)
        var opened = false
        rule.setContent {
            TrackFerryTheme(ThemePreset.Paper) {
                CompositionLocalProvider(com.trackferry.nativeapp.ui.LocalLibraryBackLabel provides "示例歌手".repeat(20)) {
                    com.trackferry.nativeapp.ui.AlbumDetailScreen(album, emptyList(), null, output,
                        onOpenOutputSheet = { opened = true }, onBack = {}, onPlayFromIndex = { _, _ -> },
                        onToggleFavorite = {}, onOpenTrackMenu = {})
                }
            }
        }
        val cover = rule.onNodeWithTag("album.cover").assertIsDisplayed().fetchSemanticsNode()
        assertTrue(cover.boundsInRoot.width == cover.boundsInRoot.height)
        assertTrue(cover.config.getOrNull(SpecRadius) == DesignTokens.Layout.folderPanelRadiusDp.value)
        rule.onNodeWithContentDescription("播放到：${output.name}").assertIsDisplayed().performClick()
        rule.runOnIdle { assertTrue(opened) }
    }

    private fun renderHome(listen: Boolean) {
        // 基准截图里网页顶上有一条“还没有关联小米账号”，这里也摆上
        val notices = com.trackferry.nativeapp.ui.homeNotices(com.trackferry.nativeapp.ui.VoiceStatus(paused = "unlinked"), hidden = false)
        check("home") {
            HomeFixture(listen, PlaybackSnapshot(), emptyList(), notices = { com.trackferry.nativeapp.ui.HomeNotices(notices, {}, {}) })
        }
    }

    @Composable
    private fun HomeFixture(
        listen: Boolean, playback: PlaybackSnapshot, lyrics: List<LyricLine>,
        comments: List<CommentItem> = emptyList(), openComments: (String?) -> Unit = {}, seek: (Long) -> Unit = {},
        preset: ThemePreset = ThemePreset.Night,
        notices: @Composable () -> Unit = {}, topBarEnd: @Composable () -> Unit = {},
    ) {
        val output = OutputTarget(
            id = "local",
            name = "本机",
            kind = OutputKind.Local,
            subtitle = "",
            isOnline = true,
        )
            TrackFerryTheme(preset = preset) {
                CompositionLocalProvider(
                    LocalGlassBlurEnabled provides false,
                    LocalListening provides listen,
                ) {
                    Box(modifier = Modifier.fillMaxSize()) {
                        HomeScreen(
                            playback = playback,
                            lyrics = lyrics,
                            comments = comments,
                            activeOutput = output,
                            simulation = SandboxSimulationState(),
                            performanceTier = PerformanceTier.High,
                            onToggleFavorite = {},
                            onOpenAddToPlaylist = {},
                            onOpenQualitySheet = {},
                            onAdjustLyricOffset = {},
                            onResetLyricOffset = {},
                            onOpenQueueSheet = {},
                            onOpenEqSheet = {},
                            onOpenOutputSheet = {},
                            onOpenCommentsSheet = openComments,
                            onToggleCommentBubbles = {},
                            onOpenHistorySheet = {},
                            onCyclePlayMode = {},
                            onPrev = {},
                            onTogglePlayPause = {},
                            onNext = {},
                            onBeginScrub = {},
                            onUpdateScrub = {},
                            onCommitScrub = {},
                            onSeekToLyric = seek,
                            notices = notices,
                            topBarEnd = topBarEnd,
                        )
                        Box(
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .padding(
                                    start = DesignTokens.Layout.dockHorizontalMarginDp,
                                    end = DesignTokens.Layout.dockHorizontalMarginDp,
                                    bottom = DesignTokens.Layout.dockBottomMarginDp,
                                ),
                        ) {
                            FloatingLiquidDock(
                                activeTab = RootTab.Home,
                                onHoverHaptic = {},
                                onSelectTab = {},
                            )
                        }
                    }
                }
            }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun testAndFlowCarryTheSameExpandableEvidence() {
        val source = JSONObject("""{"id":123,"kind":"test","device_id":"d","outcome":"fetched","steps":[],"diagnosis":{"code":"T01","reason":"case","timeline":["reading"]}}""")
        val run = com.trackferry.nativeapp.ui.parseStereoTestRunJson(source)
        val flow = com.trackferry.nativeapp.ui.flowOfRun(source, { null }, { "" })
        assertTrue(run.diagnosis != null && run.diagnosis == flow.diagnosis && run.id == flow.runId)
        source.remove("diagnosis")
        assertTrue(com.trackferry.nativeapp.ui.parseStereoTestRunJson(source).diagnosis == null)
        rule.setContent { TrackFerryTheme(preset = ThemePreset.Night) {
            com.trackferry.nativeapp.ui.DiagnosisSheet(JSONObject(run.diagnosis!!)) {}
        } }
        rule.mainClock.advanceTimeBy(900)
        rule.onNodeWithTag("diagnosis.reason", useUnmergedTree = true).assertIsDisplayed()
        val time = rule.onNodeWithTag("diagnosis.timeline", useUnmergedTree = true).assertIsDisplayed().fetchSemanticsNode()
        assertTrue(time.config.getOrNull(SpecFont)?.first == DesignTokens.TypeSize.micro.value)
    }

    @Test
    fun wmaPreferenceUsesTheSpeakerSwitchAndDisablesDuringSave() {
        val checked = androidx.compose.runtime.mutableStateOf(false)
        val layout = DesignTokens.Layout
        rule.setContent {
            TrackFerryTheme(preset = ThemePreset.Night) {
                com.trackferry.nativeapp.ui.SpeakerWmaSwitch(checked.value, busy = checked.value) { checked.value = it }
            }
        }
        val height = layout.controlSecondaryIconDp + layout.dockCapsulePaddingDp
        val toggle = rule.onNodeWithTag("speaker.wmaMp3")
        toggle.assertIsDisplayed().assertWidthIsEqualTo(layout.searchBoxHeightDp).assertHeightIsEqualTo(height)
        toggle.assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch))
        assertTrue(toggle.fetchSemanticsNode().config.getOrNull(SpecRadius) == height.value / 2)
        toggle.assertIsEnabled().performClick().assertIsNotEnabled()
        rule.runOnIdle { assertTrue(checked.value) }
    }

    @Test
    fun preloadOptionsSwitchPolicyAndKeepThePlayingFileOutOfClear() {
        val options = androidx.compose.runtime.mutableStateOf(com.trackferry.nativeapp.data.PreloadSettings())
        val usage = androidx.compose.runtime.mutableStateOf(com.trackferry.nativeapp.data.PreloadUsage(1024L, 2048L))
        rule.setContent {
            TrackFerryTheme(preset = ThemePreset.Mist) {
                com.trackferry.nativeapp.ui.PreloadOptions(options.value, usage.value, true,
                    update = { options.value = it }, clear = { usage.value = usage.value.copy(waitingBytes = 0L) })
            }
        }
        val default = rule.onNodeWithTag("preload.Unmetered", useUnmergedTree = true)
        default.assertIsDisplayed().assert(SemanticsMatcher.expectValue(SemanticsProperties.Selected, true))
        assertTrue(default.fetchSemanticsNode().config.getOrNull(SpecRadius) == DesignTokens.Layout.chipRadiusDp.value)
        rule.onNodeWithTag("preload.All", useUnmergedTree = true).performClick()
        rule.onNodeWithText("弱网").performClick()
        rule.onNodeWithText("32 MB").performClick()
        rule.onNodeWithTag("preload.clear", useUnmergedTree = true).performClick().assertIsNotEnabled()
        rule.runOnIdle {
            assertTrue(options.value.network == com.trackferry.nativeapp.data.PreloadNetwork.All)
            assertTrue(options.value.weakNetwork && options.value.limitMb == 32 && usage.value.usedBytes == 2048L)
        }
    }

    @Test
    fun homeControlMoreOpensPlayerSettingsForMembers() {
        var chosen: SheetRoute? = null
        rule.setContent {
            TrackFerryTheme(preset = ThemePreset.Mist) {
                MoreHomeContent(ThemePreset.Mist, canSettings = false, canManageAnyAlarm = false,
                    onOpenThemeSheet = {}, onOpenSubPage = { error("误入管理页") }, onPlayerPanel = { chosen = it })
            }
        }
        rule.onNodeWithTag("listen.more.settings").performScrollTo().assertIsDisplayed().performClick()
        rule.runOnIdle { assertTrue(chosen == SheetRoute.PlayerSettings) }
    }

    @Test
    fun speakerTimerOpensAndOnlyOffersActionsForTheShownState() {
        val name = "虚构的客厅音箱".repeat(5)
        val opened = androidx.compose.runtime.mutableStateOf(false)
        val timer = SpeakerTimer("active", 200_000L, 1_100_000L, "one")
        val reading = androidx.compose.runtime.mutableStateOf(TimerReading(timer.copy(sampledAt = android.os.SystemClock.elapsedRealtime())))
        val writes = mutableListOf<Int>()
        val phone = mutableListOf<Int>()
        var refreshed = false
        rule.setContent {
            TrackFerryTheme(preset = ThemePreset.Night) {
                Column(Modifier.width(DesignTokens.Layout.folderListMinDp).verticalScroll(rememberScrollState())) {
                    SleepButton(name, active = true, failed = false) { opened.value = true }
                    if (opened.value) SpeakerSleepOptions(name, reading.value, null, true,
                        refresh = { refreshed = true }, write = { writes.add(it) }, onPhone = { phone.add(it) })
                }
            }
        }
        rule.onNodeWithTag("speaker.sleep-timer.open").assertHeightIsEqualTo(DesignTokens.Layout.chipHeightDp)
            .assertIsDisplayed().performClick()
        fun option(key: String) = rule.onNodeWithTag("player.sleep.$key").performScrollTo().assertIsDisplayed()
        option("song").assertIsNotEnabled()
        listOf(15, 30, 45, 60).forEach { option(it.toString()).performClick() }
        option("cancel").performClick()
        rule.runOnIdle {
            assertTrue(writes == listOf(15, 30, 45, 60, 0) && phone.isEmpty())
            reading.value = TimerReading(timer.copy(state = "stopping"))
        }
        option("15").assertIsNotEnabled()
        option("cancel").assertIsNotEnabled()
        rule.runOnIdle { reading.value = TimerReading(error = "未确认") }
        rule.onNodeWithTag("player.sleep.cancel").assertDoesNotExist()
        option("refresh").performClick()
        rule.runOnIdle {
            assertTrue(refreshed)
            reading.value = TimerReading(legacy = true)
        }
        option("30").performClick()
        option("song").performClick()
        rule.runOnIdle { assertTrue(phone == listOf(30, -1) && writes.size == 5) }
    }

    @Test
    fun listeningMoreOpensPlayerSettingsFromPlaySettings() {
        var chosen: SheetRoute? = null
        rule.setContent {
            TrackFerryTheme(preset = ThemePreset.Night) {
                CompositionLocalProvider(LocalGlassBlurEnabled provides false, LocalListening provides true) {
                    MoreHomeContent(ThemePreset.Night, onOpenThemeSheet = {}, onOpenSubPage = { error("家庭路由") },
                        onListen = { chosen = it })
                }
            }
        }
        rule.onNodeWithText("音箱").assertDoesNotExist()
        rule.onNodeWithText("播放设置").performClick()
        rule.runOnIdle { assertTrue(chosen == SheetRoute.PlayerSettings) }
    }

    @Test fun settingRowsAlignAcrossSwitchesAndLinks() {
        val items = settingsDirectory(com.trackferry.nativeapp.model.ClientMeInfo(), true, true, true, true)
            .filter { it.group == "find" && it.parent == null }
        rule.setContent {
            TrackFerryTheme(ThemePreset.Mist) {
                SettingsRows(items, null, com.trackferry.nativeapp.model.ServerConfig(), { null }, {})
            }
        }
        val left = items.map { row ->
            rule.onNodeWithTag("settings.${row.id}").assertHeightIsEqualTo(DesignTokens.Layout.nowBarHeightDp).assertHasClickAction()
            rule.onNodeWithText(row.title, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.left
        }
        assertTrue(left.distinct().size == 1)
    }

    @Test
    fun morePageMatchesSpec() {
        // more.row 在 targets.json 中 selector 命中了 button.theme-pill，与 more.themePill 重合，此处跳过该重复项
        check("more", skipIds = setOf("more.row")) {
            TrackFerryTheme(preset = ThemePreset.Night) {
                CompositionLocalProvider(
                    LocalGlassBlurEnabled provides false,
                ) {
                    Box(modifier = Modifier.fillMaxSize()) {
                        MoreHomeContent(
                            themePreset = ThemePreset.Night,
                            onOpenThemeSheet = {},
                            onOpenSubPage = {},
                        )
                    }
                }
            }
        }
    }

    @Test
    fun searchPageMatchesSpec() = renderSearch(false)

    private fun renderSearch(listen: Boolean) {
        val repo = SandboxRepository()
        val library = repo.library.value
        val output = OutputTarget(
            id = "local",
            name = "本机",
            kind = OutputKind.Local,
            subtitle = "",
            isOnline = true,
        )
        check("search") {
            TrackFerryTheme(preset = ThemePreset.Night) {
                CompositionLocalProvider(
                    LocalGlassBlurEnabled provides false,
                    LocalListening provides listen,
                ) {
                    Box(modifier = Modifier.fillMaxSize()) {
                        SearchScreen(
                            library = library,
                            currentTrackId = null,
                            activeOutput = output,
                            onlineSearchProvider = { emptyList() },
                            onOpenOutputSheet = {},
                            onPlayTrack = {},
                            onEnqueueNext = {},
                        )
                    }
                }
            }
        }
    }

    @Test
    fun libraryPageMatchesSpec() = renderLibrary(false)

    private fun renderLibrary(listen: Boolean) {
        val repo = SandboxRepository()
        val raw = repo.library.value
        val library = raw.copy(
            tracks = raw.tracks.map { it.copy(isFavorite = false) },
        )
        val output = OutputTarget(
            id = "local",
            name = "本机",
            kind = OutputKind.Local,
            subtitle = "",
            isOnline = true,
        )
        check("library") {
            TrackFerryTheme(preset = ThemePreset.Night) {
                CompositionLocalProvider(
                    LocalGlassBlurEnabled provides false,
                    LocalListening provides listen,
                    LocalFoldersEntry provides true, // 网页演示曲库有文件夹，入口在搜索框下
                ) {
                    Box(modifier = Modifier.fillMaxSize()) {
                        LibraryScreen(
                            library = library,
                            currentTrackId = null,
                            activeOutput = output,
                            onOpenOutputSheet = {},
                            onOpenSearch = {},
                            onPlayTrack = {},
                            onPlayQueue = { _, _ -> },
                            onToggleFavorite = {},
                            onToggleDownload = {},
                        )
                    }
                }
            }
        }
    }

    private fun check(
        page: String,
        skipIds: Set<String> = emptySet(),
        content: @Composable () -> Unit,
    ) {
        rule.setContent { content() }
        val wrong = mutableListOf<String>()
        val els = spec.getJSONObject("elements")
        assertTrue(els.keys().asSequence().any { els.getJSONObject(it).getString("page") == page })
        val keys = els.keys()
        while (keys.hasNext()) {
            val id = keys.next()
            if (id in skipIds) continue
            val want = els.getJSONObject(id)
            if (want.getString("page") != page) continue
            val node = runCatching {
                rule.onNodeWithTag(id, useUnmergedTree = true).fetchSemanticsNode()
            }.getOrElse {
                wrong += "$id：原生端没有这个 testTag"
                continue
            }
            val bounds = with(rule.density) {
                val r = node.boundsInRoot
                mapOf(
                    "x" to r.left.toDp().value,
                    "y" to r.top.toDp().value,
                    "w" to r.width.toDp().value,
                    "h" to r.height.toDp().value,
                )
            }
            val got = bounds + listOfNotNull(
                node.config.getOrNull(SpecRadius)?.let { "radius" to it },
                node.config.getOrNull(SpecFont)?.let { "fontSize" to it.first },
                node.config.getOrNull(SpecFont)?.let { "fontWeight" to it.second.toFloat() },
                node.config.getOrNull(SpecLineHeight)?.let { "lineHeight" to it },
                node.config.getOrNull(SpecPadLeft)?.let { "padLeft" to it },
                node.config.getOrNull(SpecPadRight)?.let { "padRight" to it },
            )
            val attrKeys = want.keys()
            while (attrKeys.hasNext()) {
                val k = attrKeys.next()
                if (k == "page" || want.isNull(k)) continue
                val v = got[k]
                if (v == null) {
                    wrong += "$id.$k：原生端没带出这个值"
                    continue
                }
                val w = want.getDouble(k).toFloat()
                val allow = tol[k] ?: 0f
                if (abs(v - w) > allow) {
                    wrong += "$id.$k：网页 $w，原生 $v（差 ${"%.1f".format(v - w)}，容差 ±$allow）"
                }
            }
        }
        assertTrue(
            "[$page] 和网页 spec.json 对不上（${wrong.size} 处）：\n" + wrong.joinToString("\n"),
            wrong.isEmpty(),
        )
    }
}
