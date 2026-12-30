package com.trackferry.nativeapp.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.isOff
import androidx.compose.ui.test.isOn
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.sun.net.httpserver.HttpServer
import com.trackferry.nativeapp.TrackFerryApp
import com.trackferry.nativeapp.design.LocalGlassBlurEnabled
import com.trackferry.nativeapp.design.LocalHazeState
import com.trackferry.nativeapp.design.ThemePreset
import com.trackferry.nativeapp.design.TrackFerryTheme
import com.trackferry.nativeapp.model.ServerConfig
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.test.StandardTestDispatcher
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "w412dp-h915dp-xxhdpi", sdk = [34])
class AlarmSaveFlowTest {
    // 设备和闹钟会并发返回，列表的更新和测量都交给测试主时钟。
    @get:Rule val rule = createComposeRule(effectContext = StandardTestDispatcher())
    private val app get() = ApplicationProvider.getApplicationContext<TrackFerryApp>()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val pool = Executors.newCachedThreadPool()
    private val refreshStarted = CountDownLatch(1)
    private val refreshGate = CountDownLatch(1)
    @Volatile private var holdingRefresh = false
    @Volatile private var refreshBody = alarmJson("服端改名")
    @Volatile private var devices = """{"devices":[{"device_id":"spk1","alias":"客厅音箱","hardware":"LX06","presence":"online","in_account":true,"mode":"takeover"}]}"""
    @Volatile private var confirmWma = true
    private val patches = CopyOnWriteArrayList<Pair<String, JSONObject>>()

    private fun alarmJson(name: String) = """
        {"alarms":[{"id":1,"name":"$name","enabled":true,"device_id":"spk1","device_name":"客厅音箱",
        "hour":7,"minute":30,"repeat_kind":"cn_workday","weekdays_mask":62,"source_kind":"favorites",
        "source_ref":"{}","source_label":"我的收藏","shuffle":true,"end_mode":"once","end_value":1,
        "volume":35,"restore_volume":true,"conflict_mode":"interrupt","fallback_tone":true,"can_edit":true}],
        "years":[2025,2026],"calendar":{"checked_at":"2026-01-01T00:00:00Z"}}
    """.trimIndent()

    @Before
    fun setUp() {
        server.executor = pool
        server.createContext("/") { ex ->
            val path = ex.requestURI.path
            var code = 200
            val body = when {
                path == "/api/client/v1/ping" -> """{"server_id":"fake"}"""
                path == "/api/client/v1/me" ->
                    """{"user":{"id":1,"name":"管理员","role":"admin"},"can":{"settings":true,"alarm_devices":"*"},"server_id":"fake"}"""
                path == "/api/devices" -> devices
                path.startsWith("/api/devices/") && ex.requestMethod == "PATCH" -> {
                    val patch = JSONObject(ex.requestBody.bufferedReader().readText())
                    patches.add(path to patch)
                    val saved = JSONObject().put("device_id", path.substringAfterLast('/'))
                    if (confirmWma) saved.put("wma_mp3", patch.opt("wma_mp3"))
                    saved.toString()
                }
                path == "/api/alarms" && ex.requestMethod == "GET" -> {
                    if (holdingRefresh) {
                        refreshStarted.countDown()
                        refreshGate.await(15, TimeUnit.SECONDS)
                        refreshBody
                    } else alarmJson("晨间音乐")
                }
                path == "/api/alarms/1" && ex.requestMethod == "PUT" -> {
                    holdingRefresh = true
                    "{}"
                }
                path == "/api/alarms/1" && ex.requestMethod == "DELETE" -> {
                    holdingRefresh = true
                    "{}"
                }
                path == "/api/alarms/preview" -> """{"items":[]}"""
                path == "/api/library/search" -> """{"tracks":[{"id":7,"title":"曲库单曲","restricted":true}]}"""
                path == "/api/library/online" -> """{"songs":[
                    {"key":"a:1","title":"会员单曲","restricted":true},
                    {"key":"a:2","title":"失效单曲","dead":"过期"},
                    {"key":"a:3","title":"旧版受限","restricted":"true"},
                    {"key":"a:4","title":"在线单曲"}
                ]}"""
                else -> "{}"
            }.toByteArray()
            ex.sendResponseHeaders(code, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.start()
        app.updateServerConfig(
            ServerConfig(lanUrl = "http://127.0.0.1:" + server.address.port, serverId = "fake", deviceToken = "test"),
        )
        app.refreshCurrentMe()
        rule.waitUntil(10_000) {
            rule.waitForIdle()
            app.currentMe.value.canSettings && app.currentMe.value.canManageAnyAlarm
        }
    }

    @After
    fun tearDown() {
        refreshGate.countDown()
        server.stop(0)
        pool.shutdownNow()
    }

    private fun showSpeakers() {
        rule.setContent {
            TrackFerryTheme(preset = ThemePreset.Night) {
                CompositionLocalProvider(LocalHazeState provides null, LocalGlassBlurEnabled provides false) {
                    SpeakersAlarmsPage(onBack = {})
                }
            }
        }
        rule.waitUntil(10_000) {
            rule.onAllNodesWithText("音乐闹钟", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun showAlarmEditor() {
        showSpeakers()
        rule.onAllNodesWithText("音乐闹钟", substring = true)[0].performClick()
        rule.waitUntil(10_000) {
            rule.onAllNodesWithText("编辑").fetchSemanticsNodes().isNotEmpty()
        }
        rule.onAllNodesWithText("编辑")[0].performClick()
        rule.waitUntil(10_000) {
            rule.onAllNodesWithText("编辑音乐闹钟").fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun openSpeaker(name: String) {
        showSpeakers()
        rule.waitUntil(10_000) { rule.onAllNodesWithText(name).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText(name).performClick()
        rule.waitUntil(10_000) { rule.onAllNodesWithText("不接入").fetchSemanticsNodes().isNotEmpty() }
    }

    @Test
    fun onlySelectedSpeakerReceivesWmaChangesEvenWhenLosslessConversionIsUnavailable() {
        devices = """{"devices":[
            {"device_id":"first","alias":"第一台","mode":"observe","mp3":true,"wma_mp3":true},
            {"device_id":"second","alias":"第二台","mode":"observe","can_mp3":false,"server_mp3":false,"mp3":false,"wma_mp3":false}
        ]}"""
        openSpeaker("第二台")
        val toggle = hasTestTag("speaker.wmaMp3")
        rule.onNode(toggle).assertIsOff().performScrollTo().performClick()
        rule.waitUntil(10_000) { rule.onAllNodes(toggle and isOn() and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        rule.onNode(toggle).performClick()
        rule.waitUntil(10_000) { rule.onAllNodes(toggle and isOff() and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        assertEquals(listOf(true, false), patches.map { (path, patch) ->
            assertEquals("/api/devices/second", path)
            assertEquals(1, patch.length())
            patch.get("wma_mp3")
        })
    }

    @Test
    fun legacyDeviceHasNoWmaControl() {
        openSpeaker("客厅音箱")
        rule.onNode(hasTestTag("speaker.wmaMp3")).assertDoesNotExist()
        assertTrue(patches.isEmpty())
    }

    @Test
    fun ignoredWmaWriteDoesNotChangeTheConfirmedPreference() {
        devices = """{"devices":[{"device_id":"spk1","alias":"甲音箱","mode":"observe","mp3":false,"wma_mp3":true}]}"""
        confirmWma = false
        openSpeaker("甲音箱")
        val toggle = hasTestTag("speaker.wmaMp3")
        rule.onNode(toggle).assertIsOn().performScrollTo().performClick()
        rule.waitUntil(10_000) {
            patches.isNotEmpty() && rule.onAllNodes(toggle and isEnabled()).fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNode(toggle).assertIsOn()
        assertEquals(false, patches.single().second.get("wma_mp3"))
    }

    @Test
    fun singleSongPickerSharesSearchPreferenceAndOnlyPicksPlayableOnlineSongs() {
        val owner = searchPreferenceOwner("fake", "", 1L, false)
        val picked = mutableListOf<String>()
        rule.setContent {
            TrackFerryTheme(preset = ThemePreset.Night) {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    AlarmSongPicker(app, "原选曲", false, "", null, retry = {}) { kind, _, _ -> picked.add(kind) }
                }
            }
        }
        val toggle = rule.onNodeWithContentDescription("显示会员歌曲")
        toggle.assertIsOff()
        rule.onNode(hasSetTextAction()).performTextInput("单曲")
        rule.onNodeWithText("搜索").performClick()
        rule.waitUntil(10_000) {
            rule.onAllNodesWithText("在线单曲").fetchSemanticsNodes().isNotEmpty() &&
                rule.onAllNodesWithText("曲库单曲").fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithText("会员单曲").assertDoesNotExist()
        rule.onNodeWithText("失效单曲").assertIsNotEnabled()
        rule.onNodeWithText("旧版受限").assertIsNotEnabled()
        rule.onNodeWithText("曲库单曲").assertIsEnabled()
        toggle.performClick().assertIsOn()
        assertTrue(app.preferences.loadSearchShowRestricted(owner))
        for (title in listOf("会员单曲", "失效单曲", "旧版受限")) {
            rule.onNodeWithText(title).performScrollTo().assertIsNotEnabled().performTouchInput { click() }
        }
        rule.onNodeWithText("原选曲", substring = true).assertExists()
        assertTrue(picked.isEmpty())
        rule.onNodeWithText("在线单曲").performScrollTo().performClick()
        rule.onNodeWithText("曲库单曲").performScrollTo().performClick()
        assertEquals(listOf("online", "track"), picked)
        toggle.performScrollTo().performClick().assertIsOff()
        assertFalse(app.preferences.loadSearchShowRestricted(owner))
        rule.onNodeWithText("会员单曲").assertDoesNotExist()
    }

    @Test
    fun saveClosesImmediatelyAndLateRefreshKeepsNextEditor() {
        showAlarmEditor()
        rule.onNodeWithText("保存闹钟").performScrollTo().performClick()
        rule.waitUntil(10_000) { refreshStarted.count == 0L }
        rule.waitUntil(10_000) {
            rule.onAllNodesWithText("编辑音乐闹钟").fetchSemanticsNodes().isEmpty()
        }
        assertTrue(rule.onAllNodesWithText("已保存闹钟修改").fetchSemanticsNodes().isNotEmpty())

        rule.onAllNodesWithText("编辑")[0].performClick()
        rule.waitUntil(10_000) {
            rule.onAllNodesWithText("编辑音乐闹钟").fetchSemanticsNodes().isNotEmpty()
        }
        assertTrue(rule.onAllNodesWithText("保存闹钟").fetchSemanticsNodes().isNotEmpty())
        assertFalse(rule.onAllNodesWithText("正在保存…").fetchSemanticsNodes().isNotEmpty())

        refreshGate.countDown()
        Thread.sleep(200)
        rule.waitForIdle()
        assertTrue("刷新晚回来不能关掉后来打开的编辑窗口", rule.onAllNodesWithText("编辑音乐闹钟").fetchSemanticsNodes().isNotEmpty())
        assertTrue("刷新不能改掉新窗口里的内容", rule.onAllNodesWithText("晨间音乐").fetchSemanticsNodes().isNotEmpty())
    }

    @Test
    fun deleteClosesImmediatelyBeforeRefresh() {
        showAlarmEditor()
        rule.onNodeWithText("删除").performScrollTo().performClick()
        rule.waitUntil(10_000) { refreshStarted.count == 0L }
        rule.waitUntil(10_000) {
            rule.onAllNodesWithText("编辑音乐闹钟").fetchSemanticsNodes().isEmpty()
        }
        assertTrue(rule.onAllNodesWithText("已删除闹钟").fetchSemanticsNodes().isNotEmpty())
        refreshBody = """{"alarms":[],"years":[2025,2026],"calendar":{}}"""
        refreshGate.countDown()
        rule.waitUntil(10_000) {
            rule.waitForIdle()
            rule.onAllNodesWithText("还没有音乐闹钟", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
    }
}
