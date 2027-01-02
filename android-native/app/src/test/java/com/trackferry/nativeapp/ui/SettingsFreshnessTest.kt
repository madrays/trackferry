package com.trackferry.nativeapp.ui

import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.core.app.ActivityOptionsCompat
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.sun.net.httpserver.HttpServer
import com.trackferry.nativeapp.FeatureTerms
import com.trackferry.nativeapp.TrackFerryApp
import com.trackferry.nativeapp.data.SandboxRepository
import com.trackferry.nativeapp.design.LocalGlassBlurEnabled
import com.trackferry.nativeapp.design.LocalHazeState
import com.trackferry.nativeapp.design.ThemePreset
import com.trackferry.nativeapp.design.TrackFerryTheme
import com.trackferry.nativeapp.model.PerformanceTier
import com.trackferry.nativeapp.model.PlaybackSnapshot
import com.trackferry.nativeapp.model.QualityTier
import com.trackferry.nativeapp.model.RouteStatus
import com.trackferry.nativeapp.model.SandboxSimulationState
import com.trackferry.nativeapp.model.ServerConfig
import com.trackferry.nativeapp.model.Track
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** 设置、测试面板和运行记录显示的要跟得上服务端，结果也不能被紧接着的重读冲掉。 */
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "w412dp-h915dp-xxhdpi", sdk = [34])
class SettingsFreshnessTest {
    @get:Rule val rule = createComposeRule()
    private val app get() = ApplicationProvider.getApplicationContext<TrackFerryApp>()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val pool = Executors.newCachedThreadPool()
    private val release = CountDownLatch(1)
    private val calls = CopyOnWriteArrayList<String>()
    private val writes = CopyOnWriteArrayList<Pair<String, String>>()
    @Volatile private var followed = """{"entries":[{"state":"library","track":{"id":52,"title":"山雨"}},{"state":"online","track":{"id":55}},{"state":"missing","track":{"id":56}}]}"""
    @Volatile private var acquireReady = false

    @Before fun setUp() {
        server.executor = pool
        server.createContext("/") { ex ->
            val path = ex.requestURI.path
            val request = ex.requestBody.bufferedReader().readText()
            if (request.isNotEmpty()) writes += path to request
            calls += "${ex.requestMethod} ${ex.requestURI}"
            var code = 200
            val body = when {
                path == "/api/client/v1/ping" -> """{"server_id":"fake"}"""
                path == "/api/client/v1/me" -> """{"user":{"id":1,"name":"管理员","role":"admin"},"can":{"settings":true},"server_id":"fake"}"""
                path.startsWith("/api/client/v1/playlists/") -> followed
                path == "/api/client/v1/download/64" -> { release.await(15, TimeUnit.SECONDS); "fLaC0123456789" }
                path == "/api/playing" -> """{"single":true,"pool":"library","hours":3}"""
                path == "/api/config/import" -> """{"applied_settings":3}"""
                path == "/api/takeover/runs" -> """{"stream_ready":true,"runs":[]}"""
                path.endsWith("/takeover-test") -> { code = 502; """{"message":"音箱没有响应"}""" }
                path == "/api/acquire" && acquireReady -> """{"status":{"ready":true},"tasks":[]}"""
                path == "/api/acquire/batches/current" -> """{"batch_id":"current","name":"春游","submitted":2,"imported":2,"finished":true}"""
                path == "/api/acquire/tasks" -> { release.await(20, TimeUnit.SECONDS); """{"tasks":[{"status":"queued"}]}""" }
                path == "/api/ai-mode/history" || path.endsWith("/history") -> """{"items":[],"anchor":7,"page":1,"pages":2,"total":7}"""
                "ai" in path -> """{"config":{"enabled":true,"phrase":"进入问答"},"stream_ready":true}"""
                else -> "{}"
            }.toByteArray()
            runCatching {
                ex.sendResponseHeaders(code, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
        }
        server.start()
        app.updateServerConfig(ServerConfig(lanUrl = "http://127.0.0.1:${server.address.port}", serverId = "fake", deviceToken = "test"))
        app.refreshCurrentMe()
        until { app.currentMe.value.canSettings }
    }

    @After fun tearDown() {
        release.countDown()
        server.stop(0)
        pool.shutdownNow()
    }

    private fun until(done: () -> Boolean) = rule.waitUntil(15_000) { rule.waitForIdle(); done() }
    private fun shown(text: String) = rule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
    private fun count(call: String) = calls.count { it.substringBefore('?') == call }

    private fun show(content: @androidx.compose.runtime.Composable () -> Unit) = rule.setContent {
        TrackFerryTheme(ThemePreset.Mist) {
            val session = remember { app.networkRepository.ListSession() }
            CompositionLocalProvider(LocalHazeState provides null, LocalGlassBlurEnabled provides false,
                LocalTabActive provides true, LocalListSession provides session) { content() }
        }
    }

    @Test fun restoringABackupRereadsEverythingItCarries() {
        val uri = android.net.Uri.parse("content://test/backup.json")
        shadowOf(app.contentResolver).registerInputStream(uri, "{}".byteInputStream())
        val files = object : ActivityResultRegistryOwner {
            override val activityResultRegistry = object : ActivityResultRegistry() {
                override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
                    dispatchResult(requestCode, uri)
                }
            }
        }
        val config = app.serverConfig.value
        show {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides files) {
                SettingsSubPage(PerformanceTier.Low, config, RouteStatus(), emptyList(),
                    SandboxSimulationState(), 0, {}, {}, {}, {}, {}, {}, {}, startGroup = "device", onBack = {})
            }
        }
        val carried = listOf("/api/playing", "/api/acquire", "/api/sources/subsonic", "/api/storage", "/api/devices", "/api/library").map { "GET $it" }
        until { carried.all { count(it) > 0 } }
        rule.onNodeWithText("空间与维护").performScrollTo().performClick()
        until { shown("备份与恢复") }
        rule.onAllNodesWithText("备份与恢复")[0].performClick()
        until { rule.onAllNodesWithText("备份与恢复").fetchSemanticsNodes().size > 1 }
        rule.onNodeWithTag("settings.backup.open").performScrollTo().performClick()
        until { shown("导入恢复") }
        rule.onNodeWithText("导入恢复").performClick()
        rule.onNodeWithText("选择备份文件预检").performClick()
        until { shown("确认覆盖并恢复") }
        val before = carried.associateWith(::count)
        rule.onNodeWithText("确认覆盖并恢复").performClick()
        until { carried.all { count(it) > before.getValue(it) } }
    }

    @Test fun failedSpeakerTestKeepsItsReason() {
        val speaker = SpeakerDeviceState("s1", "客厅", "", "", true, "takeover", "normal", false, false, "", "listening")
        show { androidx.compose.foundation.layout.Column { SpeakerTestPanel(speaker) } }
        until { count("GET /api/takeover/runs") > 0 }
        rule.onNodeWithText("开始测试").performClick()
        until { shown("音箱没有响应") }
        val before = count("GET /api/takeover/runs")
        until { count("GET /api/takeover/runs") >= before + 2 }
        assertTrue(shown("音箱没有响应"))
    }

    @Test fun acquiringOneSongDoesNotBlockAnother() {
        lateinit var acquire: (Track) -> Unit
        show { acquire = rememberEntryAcquire(app, LocalListSession.current!!) }
        rule.waitForIdle()
        val song = SandboxRepository().library.value.tracks.first().copy(sourceKey = "wyy")
        rule.runOnIdle {
            acquire(song.copy(id = "online:wyy:1", title = "甲"))
            acquire(song.copy(id = "online:wyy:1", title = "甲"))
            acquire(song.copy(id = "online:wyy:2", title = "乙"))
        }
        until { count("POST /api/acquire/tasks") == 2 }
        release.countDown()
        until { app.playbackStore.state.value.notice != null }
        assertEquals(2, count("POST /api/acquire/tasks"))
    }

    @Test fun rereadingHooksKeepsTheTestResult() {
        val hooks = JSONArray().put(JSONObject().put("id", "a").put("name", "群")).put(JSONObject().put("id", "b"))
        val tested = hookTargetsOf(hooks, emptyList()).map { if (it.id == "a") it.copy(statusText = "测试发送成功", statusOk = true) else it }
        val again = hookTargetsOf(hooks, tested)
        assertEquals("测试发送成功" to true, again[0].statusText to again[0].statusOk)
        assertEquals("待测试" to null, again[1].statusText to again[1].statusOk)
    }

    @Test fun firstHistoryPageKeepsFollowingTheLatest() {
        show { AiModeConfigSheet(emptyList(), onDismiss = {}, onSaved = { _, _, _ -> }) }
        fun reads() = calls.filter { "/history?" in it }.map { it.substringAfter('?') }
        until { shown("运行记录") }
        rule.onNodeWithText("运行记录").performClick()
        until { reads().size >= 3 }
        assertEquals("第一页一直看最新的", setOf("page=1&anchor=0"), reads().toSet())
        until { rule.onAllNodesWithText("下一页").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("下一页").performScrollTo().performClick()
        until { "page=2&anchor=7" in reads() }
    }

    private val librarySong get() = SandboxRepository().library.value.tracks.first()
        .copy(id = "42", title = "河岸", sourceKey = "library", coverUrl = null, isOfflineCached = false)

    private fun checkAction(id: String): SemanticsNodeInteraction {
        val actions = rule.onAllNodes(hasClickAction() and
            (hasText("下载", substring = true) or hasText("转存", substring = true) or hasText(FeatureTerms.SERVER)))
        val nodes = actions.fetchSemanticsNodes()
        val title = nodes.singleOrNull()?.config?.get(SemanticsProperties.Text)?.first()?.text
        phoneFeatures().check(id, nodes.size, title)
        return actions[0].performScrollTo().assertIsDisplayed().assertIsEnabled()
    }

    @Test fun localAvatarSelectionDoesNotChangeFamilyBrandAndIsForgottenOnSignOut() {
        val brand = com.trackferry.nativeapp.core.BrandCatalog.state.value
        show { AccountAvatar(app, app.currentMe.value) { androidx.compose.material3.Text("管理员") } }
        rule.onNodeWithTag("account.avatar").performClick()
        rule.onNodeWithContentDescription("听歌小猫", useUnmergedTree = true).performClick()
        until { app.avatars.read("fake:1")?.preset == "kitten" }
        assertEquals(brand, com.trackferry.nativeapp.core.BrandCatalog.state.value)
        assertEquals(0, count("PUT /api/brand"))
        rule.runOnIdle { app.signOut() }
        assertEquals(null, app.avatars.read("fake:1"))
    }

    @Test fun followChecksOnlyInForegroundAndPreservesOldCopiesWhenMembershipChanges() {
        val follows = com.trackferry.nativeapp.data.DownloadFollows(app) { com.trackferry.nativeapp.player.PreloadAccess.Unmetered }
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO)
        val job = follows.watch(scope)
        try {
            app.updateServerConfig(app.serverConfig.value.copy(lanQuality = QualityTier.High320))
            follows.set("fake:1", "favorites", "收藏")
            assertTrue(follows.lists("fake:2").isEmpty() && follows.lists("other:1").isEmpty())
            assertTrue(follows.lists("fake:1").containsKey("favorites"))
            assertEquals(0, count("GET /api/client/v1/playlists/favorites"))
            follows.foreground(true)
            until { "52" in app.audioCacheManager.getPinnedTrackIds() }
            followed = """{"entries":[{"state":"library","track":{"id":53,"title":"雨后"}}]}"""
            follows.refresh()
            until { "53" in app.audioCacheManager.getPinnedTrackIds() }
            follows.removed("fake:1", "53")
            app.audioCacheManager.removePinned("53", "320")
            val before = count("GET /api/client/v1/playlists/favorites")
            followed = """{"entries":[{"state":"library","track":{"id":53}},{"state":"library","track":{"id":54}}]}"""
            follows.refresh()
            until { count("GET /api/client/v1/playlists/favorites") > before && "54" in app.audioCacheManager.getPinnedTrackIds() }
            follows.set("fake:1", "favorites", null)
            assertTrue(follows.lists("fake:1").isEmpty())
            assertEquals(setOf("52", "54"), app.audioCacheManager.getPinnedTrackIds())
        } finally { job.cancel() }
    }

    @Test fun chartDownloadWithoutTransferRightsHonorsFilterAndBlockedEntries() {
        app.updateServerConfig(app.serverConfig.value.copy(lanQuality = QualityTier.High320))
        val song = librarySong
        val selection = listOf(AcquireSong(song, "library"), AcquireSong(song, "library"),
            AcquireSong(song.copy(id = "44"), "library", blocked = true), AcquireSong(song.copy(id = "45"), "missing"))
        show { CollectionMore("chart:demo:hot", "示例榜", selection + AcquireSong(song.copy(id = "43"), "library"), selection) }
        rule.onNodeWithText(FeatureTerms.LOCAL).performClick()
        rule.onNodeWithTag("downloads.confirm", true).assertExists()
        rule.onNodeWithText("开始下载", useUnmergedTree = true).performClick()
        until { count("GET /api/client/v1/download/42") == 1 && app.networkRepository.offlineDownloads.state.value.active == null }
        assertEquals(1, calls.count { "/download/" in it })
        assertEquals(0, count("GET /api/acquire"))
    }

    @Test fun removingTheOldBitrateDoesNotCancelAnOriginalInFlight() {
        app.updateServerConfig(app.serverConfig.value.copy(lanQuality = QualityTier.High320, wifiOnlyLosslessDownload = false))
        val repo = app.networkRepository
        val song = librarySong.copy(id = "64", qualityLabel = "FLAC")
        val cache = app.audioCacheManager
        val old = cache.putLocalFile(song.id, ByteArray(16), "192", isPinned = true)
        kotlinx.coroutines.runBlocking {
            repo.queueDownloads(listOf(song), repo.ListSession(), setOf(song.id))
        }
        until { count("GET /api/client/v1/download/64") == 1 }
        repo.removeDownload(song.id, "192")
        until { !old.exists() }
        assertTrue(repo.offlineDownloads.contains(song.id))
        release.countDown()
        until { repo.offlineDownloads.state.value.active == null }
        assertEquals(mapOf("original" to true), cache.pinnedVersions(song.id, "flac"))
    }

    @Test fun choosingTheOriginalOnlyOverridesThisDownload() {
        app.updateServerConfig(app.serverConfig.value.copy(lanQuality = QualityTier.High320, wifiOnlyLosslessDownload = false))
        show {
            TrackMenuSheetContent(librarySong, emptyList(), PlaybackSnapshot(), onDismiss = {},
                onSelectTarget = {}, onPlayNow = {}, onPlayNext = {}, onAddToTail = {}, onAddToPlaylist = {},
                onViewAlbum = {}, onViewArtist = {})
        }
        rule.onNodeWithText("原文件").performScrollTo().performClick()
        until { calls.any { "/download/42?" in it && "quality=original" in it } }
        assertEquals(QualityTier.High320, app.serverConfig.value.lanQuality)
        until { app.networkRepository.offlineDownloads.state.value.failed.singleOrNull()?.original == true }
        assertTrue("42" !in app.audioCacheManager.getPinnedTrackIds())
    }

    @Test fun featureSongActionsSendToDistinctDestinations() {
        app.updateServerConfig(app.serverConfig.value.copy(lanQuality = QualityTier.High320))
        val song = librarySong
        acquireReady = true
        val current = androidx.compose.runtime.mutableStateOf(song.copy(restricted = true))
        show {
            TrackMenuSheetContent(current.value, emptyList(), PlaybackSnapshot(), onDismiss = {},
                onSelectTarget = {}, onPlayNow = {}, onPlayNext = {}, onAddToTail = {}, onAddToPlaylist = {},
                onViewAlbum = {}, onViewArtist = {})
        }
        rule.onNodeWithText(FeatureTerms.LOCAL).assertDoesNotExist()
        rule.runOnIdle { current.value = song }
        checkAction("song.download").performClick()
        until { count("GET /api/client/v1/download/42") == 1 }
        assertEquals(0, count("POST /api/acquire/tasks"))
        rule.runOnIdle { current.value = song.copy(id = "online:demo:7", sourceKey = "demo") }
        until { shown(FeatureTerms.LIBRARY) || shown(FeatureTerms.LOCAL) || shown(FeatureTerms.SERVER) }
        release.countDown()
        checkAction("song.acquire").performClick()
        until { count("POST /api/acquire/tasks") == 1 }
        val body = JSONObject(writes.single { it.first == "/api/acquire/tasks" }.second)
        assertEquals("demo:7", body.getJSONArray("songs").getJSONObject(0).getString("key"))
    }

    @Test fun featureQueueDownloadOpensLocalConfirmationOnlyOnThisPhone() {
        app.updateServerConfig(app.serverConfig.value.copy(lanQuality = QualityTier.High320))
        val song = librarySong
        val output = androidx.compose.runtime.mutableStateOf("remote")
        show {
            val queue = listOf(song, song.copy(id = "43"), song, song.copy(id = "44", restricted = true),
                song.copy(id = "45", dead = "失效"), song.copy(id = "online:demo:7", sourceKey = "demo"))
            QueueManager(app, PlaybackSnapshot(queue = queue, outputTargetId = output.value), {}, {})
        }
        rule.onNodeWithTag("queue.manage").assertExists()
        rule.onNodeWithText("下载", substring = true).assertDoesNotExist()
        rule.runOnIdle { output.value = "local" }
        checkAction("queue.download").assert(hasText("（2 首）")).performClick()
        rule.onNodeWithTag("downloads.confirm", useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithText("共 2 首", substring = true).assertIsDisplayed()
        // 入口和确认框现在同名，单独核对弹窗标题，避免命中底页的按钮。
        rule.onNode(hasText(FeatureTerms.LOCAL) and hasAnyAncestor(isDialog()), useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithText("开始下载").performClick()
        until { count("GET /api/client/v1/download/42") == 1 && count("GET /api/client/v1/download/43") == 1 }
        assertEquals(2, calls.count { it.startsWith("GET /api/client/v1/download/") })
        assertEquals(0, count("POST /api/acquire/tasks") + count("POST /api/acquire/batches"))
    }

    @Test fun finishingFromRecentBatchesDoesNotNotifyAgainAfterClosing() {
        val transfers = AcquireTransfers(app, app.networkRepository.ListSession()) {}
        val original = AcquireBatch("current", "春游", 2, "0 / 2", false)
        transfers.watching = original
        transfers.recent = listOf(original.copy(progress = "1 / 2"), original.copy(id = "other", name = "秋游"))
        val foreground = androidx.compose.runtime.mutableStateOf(false)
        show {
            CompositionLocalProvider(LocalTransfers provides transfers) {
                androidx.compose.foundation.layout.Column { RecentTransfers() }
            }
            AcquireProgress(transfers, foreground.value)
        }
        rule.onNodeWithText("春游", substring = true).performClick()
        rule.runOnIdle { assertEquals("current", transfers.selected?.id) }
        rule.runOnIdle { foreground.value = true }
        until { rule.onAllNodesWithText("已入库 2", substring = true, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        rule.runOnIdle {
            transfers.selected = null
            assertTrue(transfers.recent.first().finished)
            assertTrue(transfers.recent.last().active)
        }
        rule.mainClock.advanceTimeBy(3000)
        rule.runOnIdle {
            assertEquals(null, transfers.watching)
            assertEquals(1, count("GET /api/acquire/batches/current"))
            assertEquals(null, app.playbackStore.state.value.notice)
        }
    }

    @Test fun featureServerSwitchChangesOnlyTheSelectedServer() {
        val rows = mutableListOf<SubsonicServerItem>()
        rows.replaceServers(JSONObject("""{"servers":[{"id":"one","name":"演示","keep":false}]}"""))
        show { MusicServerRows(app, rows, null, null, {}, {}) }
        val old = "听过的存到本机"
        val titles = rule.onAllNodes(hasText(old) or hasText(FeatureTerms.SERVER)).fetchSemanticsNodes()
        phoneFeatures().check("server.cache", titles.size, titles.singleOrNull()?.config?.get(SemanticsProperties.Text)?.first()?.text)
        rule.onNode(isOff() and isToggleable()).assertIsDisplayed().performClick()
        val path = "/api/sources/subsonic/one/keep"
        until { count("PUT $path") == 1 }
        assertTrue(JSONObject(writes.single { it.first == path }.second).getBoolean("keep"))
    }
}
