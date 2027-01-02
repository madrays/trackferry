package com.trackferry.tv

import android.os.Looper
import android.view.KeyEvent
import android.view.View
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.ViewRootForTest
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaController
import androidx.media3.session.MediaSession
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TvFavoriteTest {
    private val app get() = RuntimeEnvironment.getApplication()

    @After fun cleanup() {
        NasPlayback.connection = null
        CarMode.choose(app, false)
    }

    private fun fakeServer(reply: (method: String, path: String, query: String, body: String) -> Pair<Int, String>): OkHttpClient =
        OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val body = request.body?.let { Buffer().also(it::writeTo).readUtf8() }.orEmpty()
            val (code, json) = reply(request.method, request.url.encodedPath, request.url.encodedQuery.orEmpty(), body)
            Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message(if (code in 200..299) "OK" else "ERR")
                .body(json.toResponseBody())
                .build()
        }.build()

    private fun settle(host: StageHost, view: View, done: () -> Boolean, label: String) {
        repeat(80) {
            shadowOf(Looper.getMainLooper()).idle()
            host.advance(2)
            (view as ViewRootForTest).measureAndLayoutForTest()
            if (done()) {
                host.advance()
                return
            }
            Thread.sleep(10)
        }
        throw AssertionError("$label，当前文字：${CarPageKit.texts(host)}")
    }

    private fun press(host: StageHost, code: Int) {
        val target = CarPageKit.window(host).decorView
        target.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
        target.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
        host.advance()
    }

    private fun openController(host: StageHost, items: List<NasTrack>): Triple<ExoPlayer, MediaSession, com.google.common.util.concurrent.ListenableFuture<MediaController>> {
        val player = ExoPlayer.Builder(host.activity).build()
        player.setMediaItems(items.map { it.mediaItem(withUri = true) })
        val session = MediaSession.Builder(host.activity, player).setId("fav-test-${System.nanoTime()}").build()
        val future = MediaController.Builder(host.activity, session.token).buildAsync()
        val main = shadowOf(Looper.getMainLooper())
        for (i in 1..100) {
            main.idle()
            if (future.isDone) break
            Thread.sleep(5)
        }
        return Triple(player, session, future)
    }

    @Test fun parsesLocationsTargetsLegacyResponsesAndTotalStateValidation() {
        val multi = parseFavoriteState(JSONObject("""{"favorite":true,"locations":[{"id":"local","name":"TrackFerry 本地"},{"id":"feiniu","name":"飞牛音乐"}]}"""))
        assertTrue(multi.favorite)
        assertTrue(multi.needsConfirm)
        assertEquals(listOf("local", "feiniu"), multi.locations.map { it.id })

        val single = parseFavoriteState(JSONObject("""{"favorite":true,"locations":[{"id":"local","name":"TrackFerry 本地"}]}"""))
        assertEquals("local", single.locations.single().id)
        assertFalse(single.needsConfirm)

        val legacy = parseFavoriteState(JSONObject("""{"favorite":true}"""))
        assertTrue(legacy.favorite)
        assertTrue(legacy.locations.isEmpty())
        assertTrue(legacy.needsConfirm)

        val kept = parseFavoriteWrite(
            JSONObject("""{"favorite":true,"targets":[{"id":"local","name":"TrackFerry 本地","status":"changed"}]}"""),
            desired = false,
            requestedTargets = listOf("local"),
        )
        assertTrue(kept.favorite)
        assertFalse(kept.incomplete)
        assertEquals("", kept.targets.single().failureDetail)
        assertEquals("已从「TrackFerry 本地」移除收藏", favoriteSuccessMessage(false, kept, "TrackFerry 本地", null))

        val legacyWrite = parseFavoriteWrite(JSONObject("""{"favorite":false}"""), desired = false, requestedTargets = emptyList())
        assertFalse(legacyWrite.favorite)
        assertTrue(legacyWrite.targets.isEmpty())
        assertEquals("已从所有收藏位置移除", favoriteSuccessMessage(false, legacyWrite, null, null))

        // 定向缺 targets、添加回执 favorite:false、全撤回执 favorite:true 都必须拒收。
        for (bad in listOf(
            Triple("""{"favorite":false}""", false, listOf("local")),
            Triple("""{"favorite":false,"targets":[{"id":"local","name":"TrackFerry 本地","status":"changed"}]}""", true, emptyList()),
            Triple("""{"favorite":true,"targets":[{"id":"local","name":"TrackFerry 本地","status":"changed"}]}""", false, emptyList()),
        )) {
            try {
                parseFavoriteWrite(JSONObject(bad.first), desired = bad.second, requestedTargets = bad.third)
                fail("应拒收矛盾或未确认回执：${bad.first}")
            } catch (_: IOException) {
            }
        }

        val merged = mergeFavoriteTargets(
            listOf(
                WriteTarget("local", "TrackFerry 本地", "changed", ""),
                WriteTarget("feiniu", "飞牛音乐", "failed", "连接超时"),
            ),
            listOf(WriteTarget("feiniu", "飞牛音乐", "changed", "")),
        )
        assertTrue(merged.all { it.ok })
    }

    @Test fun queuedOnlyAndRemainingFavoritesAreNotReportedAsComplete() {
        val queued = parseFavoriteWrite(
            JSONObject("""{"favorite":false,"targets":[{"id":"emby","status":"queued"}]}"""), true, emptyList()
        )
        assertFalse(queued.favorite)
        assertTrue(queued.queued)
        for (scan in listOf(true, false, null)) {
            val message = favoriteSuccessMessage(true, queued, null, scan)
            assertFalse(message.contains("已收藏"))
            assertTrue(message.contains("转存"))
        }
        val retry = parseFavoriteWrite(
            JSONObject("""{"favorite":true,"targets":[{"id":"emby","status":"changed"}]}"""), false, listOf("emby")
        )
        assertTrue(retry.favorite)
        assertFalse(favoriteSuccessMessage(false, retry, null, null).contains("移除"))
    }

    @Test fun songActionsSingleLocationCancelsDirectlyWithTarget() {
        val puts = CopyOnWriteArrayList<String>()
        var favorited = true
        val nas = NasConnection(CarPageKit.link(), fakeServer { method, path, _, body ->
            when {
                method == "GET" && path.endsWith("/tracks/7/favorite") ->
                    200 to if (favorited) """{"favorite":true,"locations":[{"id":"local","name":"TrackFerry 本地"}]}"""
                    else """{"favorite":false,"locations":null}"""
                method == "PUT" && path.endsWith("/tracks/7/favorite") -> {
                    puts += body
                    favorited = false
                    200 to """{"favorite":false,"targets":[{"id":"local","name":"TrackFerry 本地","status":"changed"}]}"""
                }
                else -> 200 to "{}"
            }
        })
        val host = StageHost(scale = 0f)
        var changes = 0
        lateinit var view: View
        lateinit var input: InputModeManager
        try {
            host.show {
                input = LocalInputModeManager.current
                view = LocalView.current
                CompositionLocalProvider(LocalGlassEffects provides false) {
                    TvSongActions(nas, CarPageKit.song(7), onDismiss = {}, changed = { changes++ })
                }
            }
            input.requestInputMode(InputMode.Keyboard)
            settle(host, view, { "取消收藏" in CarPageKit.texts(host) }, "等待读取初始收藏状态")
            press(host, KeyEvent.KEYCODE_DPAD_CENTER)
            settle(host, view, { "收藏" in CarPageKit.texts(host) && puts.size == 1 }, "单处收藏应一键取消")
            assertFalse("单处不应弹出位置选择", CarPageKit.texts(host).any { it.contains("从哪里移除收藏") })
            val sent = JSONObject(puts.single())
            assertFalse(sent.getBoolean("on"))
            assertEquals(listOf("local"), (0 until sent.getJSONArray("targets").length()).map { sent.getJSONArray("targets").getString(it) })
            assertEquals(1, changes)
        } finally {
            host.close()
        }
    }

    @Test fun songActionsMultiLocationTvRemoteRemovesSelectedAndKeepsHeart() {
        val puts = CopyOnWriteArrayList<String>()
        val locations = mutableListOf("local" to "TrackFerry 本地", "feiniu" to "飞牛音乐")
        val nas = NasConnection(CarPageKit.link(), fakeServer { method, path, _, body ->
            when {
                method == "GET" && path.endsWith("/tracks/7/favorite") -> {
                    val locs = locations.joinToString(",") { """{"id":"${it.first}","name":"${it.second}"}""" }
                    200 to """{"favorite":${locations.isNotEmpty()},"locations":[$locs]}"""
                }
                method == "PUT" && path.endsWith("/tracks/7/favorite") -> {
                    puts += body
                    val targets = JSONObject(body).optJSONArray("targets")
                    val ids = if (targets == null) locations.map { it.first } else List(targets.length()) { targets.getString(it) }
                    locations.removeAll { it.first in ids }
                    val replyTargets = ids.joinToString(",") { id ->
                        val name = if (id == "local") "TrackFerry 本地" else "飞牛音乐"
                        """{"id":"$id","name":"$name","status":"changed"}"""
                    }
                    200 to """{"favorite":${locations.isNotEmpty()},"targets":[$replyTargets]}"""
                }
                else -> 200 to "{}"
            }
        })
        val host = StageHost(scale = 0f)
        lateinit var view: View
        lateinit var input: InputModeManager
        try {
            host.show {
                input = LocalInputModeManager.current
                view = LocalView.current
                CompositionLocalProvider(LocalGlassEffects provides false) {
                    TvSongActions(nas, CarPageKit.song(7), onDismiss = {})
                }
            }
            input.requestInputMode(InputMode.Keyboard)
            settle(host, view, { "取消收藏" in CarPageKit.texts(host) }, "等待多处收藏状态")
            press(host, KeyEvent.KEYCODE_DPAD_CENTER)
            settle(host, view, { "从哪里移除收藏" in CarPageKit.texts(host) && "TrackFerry 本地" in CarPageKit.texts(host) }, "应打开位置选择")
            assertTrue("未选择前不能发出取消请求", puts.isEmpty())
            press(host, KeyEvent.KEYCODE_DPAD_DOWN)
            press(host, KeyEvent.KEYCODE_DPAD_CENTER)
            settle(host, view, { puts.size == 1 && "从哪里移除收藏" !in CarPageKit.texts(host) }, "等待仅移除选中的位置")
            val sent = JSONObject(puts.single())
            assertFalse(sent.getBoolean("on"))
            assertEquals(listOf("local"), List(sent.getJSONArray("targets").length()) { sent.getJSONArray("targets").getString(it) })
            assertTrue("另一处仍收藏时红心应保持已收藏", "取消收藏" in CarPageKit.texts(host))
            assertTrue(CarPageKit.texts(host).any { it == "已从「TrackFerry 本地」移除收藏" })
            assertFalse(CarPageKit.texts(host).any { it.contains("保留") })
        } finally {
            host.close()
        }
    }

    @Test fun songActionsOnlineCarTouchRetriesOnlyFailedTargets() = retryFromCar(remains = false)

    @Test fun carRetryCannotClaimFullRemovalWhileStillFavorited() = retryFromCar(remains = true)

    private fun retryFromCar(remains: Boolean) {
        CarMode.choose(app, true)
        val puts = CopyOnWriteArrayList<String>()
        val song = NasTrack(0, "晚风", "渡客", "", "", 180_000, online = "kuwo:99", source = "kuwo")
        val nas = NasConnection(CarPageKit.link(), fakeServer { method, path, _, body ->
            when {
                method == "GET" && path.endsWith("/online/favorite") ->
                    200 to """{"favorite":true,"locations":[{"id":"local","name":"TrackFerry 本地"},{"id":"feiniu","name":"飞牛音乐"}]}"""
                method == "PUT" && path.endsWith("/online/favorite") -> {
                    puts += body
                    if (puts.size == 1) {
                        200 to """{"favorite":true,"targets":[{"id":"local","name":"TrackFerry 本地","status":"changed"},{"id":"feiniu","name":"飞牛音乐","status":"failed","message":"连不上飞牛"}]}"""
                    } else {
                        200 to """{"favorite":$remains,"targets":[{"id":"feiniu","name":"飞牛音乐","status":"changed"}]}"""
                    }
                }
                method == "GET" && path.endsWith("/acquire") ->
                    200 to """{"on":false,"ready":false,"auto_playlist":false,"tasks":[]}"""
                else -> 200 to "{}"
            }
        })
        val host = StageHost(scale = 0f)
        lateinit var view: View
        try {
            host.show {
                view = LocalView.current
                CompositionLocalProvider(LocalGlassEffects provides false) {
                    CarScreen { TvSongActions(nas, song, onDismiss = {}) }
                }
            }
            settle(host, view, { "取消收藏" in CarPageKit.texts(host) }, "等待在线歌初始状态")
            CarPageKit.tap(host, "取消收藏")
            settle(host, view, { "从所有收藏位置移除" in CarPageKit.texts(host) }, "车机应打开位置选择")
            CarPageKit.tap(host, "从所有收藏位置移除")
            settle(host, view, { "重试失败的位置" in CarPageKit.texts(host) && "连不上飞牛" in CarPageKit.texts(host) }, "部分失败应显示重试按钮")
            assertFalse("结果页不应出现已更新等废话小字", CarPageKit.texts(host).any { it == "已更新" || it == "没变化" })
            assertFalse("首次全撤不应带 targets", JSONObject(puts[0]).has("targets"))

            CarPageKit.tap(host, "重试失败的位置")
            val action = if (remains) "取消收藏" else "收藏"
            settle(host, view, { puts.size == 2 && action in CarPageKit.texts(host) }, "重试后红心跟随最终状态")
            if (remains) assertFalse(CarPageKit.texts(host).any { it.contains("所有收藏位置") })
            val retry = JSONObject(puts[1])
            assertEquals("kuwo:99", retry.getString("key"))
            assertFalse(retry.getBoolean("on"))
            assertEquals(listOf("feiniu"), List(retry.getJSONArray("targets").length()) { retry.getJSONArray("targets").getString(it) })
        } finally {
            host.close()
        }
    }

    @Test fun songActionsLegacyServerConfirmsBeforeRemovingAll() {
        val puts = CopyOnWriteArrayList<String>()
        var favorited = true
        val nas = NasConnection(CarPageKit.link(), fakeServer { method, path, _, body ->
            when {
                method == "GET" && path.endsWith("/tracks/7/favorite") -> 200 to """{"favorite":$favorited}"""
                method == "PUT" && path.endsWith("/tracks/7/favorite") -> {
                    puts += body
                    favorited = false
                    200 to """{"favorite":false}"""
                }
                else -> 200 to "{}"
            }
        })
        withSongMenu(nas) { host, view ->
            settle(host, view, { "取消收藏" in CarPageKit.texts(host) }, "等待旧服务端初始状态")
            CarPageKit.tap(host, "取消收藏")
            settle(host, view, { "保留" in CarPageKit.texts(host) }, "等待旧服全撤确认")
            assertTrue("确认前不能发取消请求", puts.isEmpty())
            press(host, KeyEvent.KEYCODE_DPAD_CENTER)
            settle(host, view, { "取消收藏" in CarPageKit.texts(host) }, "遥控默认应保留")
            assertTrue(puts.isEmpty())
            CarPageKit.tap(host, "取消收藏")
            settle(host, view, { "全部移除" in CarPageKit.texts(host) }, "等待再次确认")
            CarPageKit.tap(host, "全部移除")
            settle(host, view, { puts.size == 1 && "收藏" in CarPageKit.texts(host) }, "确认后应照旧取消")
            assertFalse("旧服务端不能发送 targets 字段", JSONObject(puts.single()).has("targets"))
        }
    }

    @Test fun songActionsFirstAddOnNewServerNeverShowsLegacyWarning() {
        var favorited = false
        val nas = NasConnection(CarPageKit.link(), fakeServer { method, path, _, _ ->
            when {
                method == "GET" && path.endsWith("/tracks/7/favorite") ->
                    200 to if (favorited) """{"favorite":true,"locations":[{"id":"local","name":"TrackFerry 本地"}]}"""
                    else """{"favorite":false,"locations":null}"""
                method == "PUT" && path.endsWith("/tracks/7/favorite") -> {
                    favorited = true
                    200 to """{"favorite":true,"targets":[{"id":"local","name":"TrackFerry 本地","status":"changed"}]}"""
                }
                else -> 200 to "{}"
            }
        })
        withSongMenu(nas) { host, view ->
            settle(host, view, { "收藏" in CarPageKit.texts(host) }, "等待未收藏初始状态")
            CarPageKit.tap(host, "收藏")
            settle(host, view, { "取消收藏" in CarPageKit.texts(host) && "已收藏" in CarPageKit.texts(host) }, "等待首次收藏完成")
            assertFalse("新版服务端首次收藏后不应误显会撤掉全部", CarPageKit.texts(host).any { it.contains("撤掉全部") })
        }
    }

    @Test fun playerScreenMultiLocationPicksAndRetriesPreservingPickedName() {
        val puts = CopyOnWriteArrayList<String>()
        val nas = NasConnection(CarPageKit.link(), fakeServer { method, path, _, body ->
            when {
                method == "GET" && path.endsWith("/tracks/7/favorite") ->
                    200 to """{"favorite":true,"locations":[{"id":"local","name":"TrackFerry 本地"},{"id":"feiniu","name":"飞牛音乐"}]}"""
                method == "PUT" && path.endsWith("/tracks/7/favorite") -> {
                    puts += body
                    if (puts.size == 1) {
                        200 to """{"favorite":true,"targets":[{"id":"feiniu","name":"飞牛音乐","status":"failed","message":"飞牛离线"}]}"""
                    } else {
                        200 to """{"favorite":true,"targets":[{"id":"feiniu","name":"飞牛音乐","status":"changed"}]}"""
                    }
                }
                method == "GET" && path.endsWith("/lyrics/7") -> 200 to """{"lyrics":"","offset_ms":0}"""
                method == "GET" && path.endsWith("/comments") -> 200 to """{"on":false,"items":[],"total":0}"""
                method == "GET" && path.endsWith("/tech") -> 200 to """{"known":false}"""
                else -> 200 to "{}"
            }
        })
        NasPlayback.connection = nas
        val host = StageHost(scale = 0f)
        val (player, session, future) = openController(host, listOf(CarPageKit.song(7)))
        try {
            val controller = future.get(1, TimeUnit.SECONDS)
            lateinit var view: View
            host.show {
                view = LocalView.current
                CompositionLocalProvider(LocalGlassEffects provides false) {
                    PlayerScreen(controller, back = {}, libraryChanged = {})
                }
            }
            settle(host, view, { "取消收藏" in CarPageKit.texts(host) }, "等待播放页读到已收藏状态")

            CarPageKit.tap(host, "取消收藏")
            settle(host, view, { "从哪里移除收藏" in CarPageKit.texts(host) && "飞牛音乐" in CarPageKit.texts(host) }, "播放页应进入位置选择")
            assertTrue("进入位置选择时尚未删除", puts.isEmpty())

            CarPageKit.tap(host, "飞牛音乐")
            settle(host, view, { "重试失败的位置" in CarPageKit.texts(host) && "飞牛离线" in CarPageKit.texts(host) }, "飞牛失败应展示重试界面")
            assertEquals(listOf("feiniu"), List(JSONObject(puts[0]).getJSONArray("targets").length()) { JSONObject(puts[0]).getJSONArray("targets").getString(it) })

            CarPageKit.tap(host, "重试失败的位置")
            settle(host, view, { puts.size == 2 && "已从「飞牛音乐」移除收藏" in CarPageKit.texts(host) }, "重试成功应保留原位置名并提示")
            assertFalse("红心仍亮时绝不能提示已全部移除", CarPageKit.texts(host).any { it.contains("所有收藏位置") })
            assertEquals(listOf("feiniu"), List(JSONObject(puts[1]).getJSONArray("targets").length()) { JSONObject(puts[1]).getJSONArray("targets").getString(it) })
            assertTrue("本地仍收藏时播放页红心应继续保持取消收藏状态", "取消收藏" in CarPageKit.texts(host))
        } finally {
            host.close()
            MediaController.releaseFuture(future)
            session.release()
            player.release()
        }
    }

    @Test fun playerScreenLegacyServerConfirmsBeforeRemovingAll() {
        val puts = CopyOnWriteArrayList<String>()
        var favorited = true
        val nas = NasConnection(CarPageKit.link(), fakeServer { method, path, _, body ->
            when {
                method == "GET" && path.endsWith("/tracks/7/favorite") -> 200 to """{"favorite":$favorited}"""
                method == "PUT" && path.endsWith("/tracks/7/favorite") -> {
                    puts += body
                    favorited = false
                    200 to """{"favorite":false}"""
                }
                method == "GET" && path.endsWith("/lyrics/7") -> 200 to """{"lyrics":"","offset_ms":0}"""
                method == "GET" && path.endsWith("/comments") -> 200 to """{"on":false,"items":[],"total":0}"""
                method == "GET" && path.endsWith("/tech") -> 200 to """{"known":false}"""
                else -> 200 to "{}"
            }
        })
        NasPlayback.connection = nas
        val host = StageHost(scale = 0f)
        val (player, session, future) = openController(host, listOf(CarPageKit.song(7)))
        try {
            val controller = future.get(1, TimeUnit.SECONDS)
            lateinit var view: View
            host.show {
                view = LocalView.current
                CompositionLocalProvider(LocalGlassEffects provides false) {
                    PlayerScreen(controller, back = {}, libraryChanged = {})
                }
            }
            settle(host, view, { "取消收藏" in CarPageKit.texts(host) }, "等待播放页读取旧服收藏状态")

            CarPageKit.tap(host, "取消收藏")
            settle(host, view, { "保留" in CarPageKit.texts(host) }, "播放页对缺位置的旧服应在操作前确认")
            assertTrue("确认前不能发删除请求", puts.isEmpty())
            CarPageKit.tap(host, "保留")
            settle(host, view, { "取消收藏" in CarPageKit.texts(host) }, "点保留应维持原收藏")
            assertTrue("点保留不能发请求", puts.isEmpty())
            CarPageKit.tap(host, "取消收藏")
            settle(host, view, { "全部移除" in CarPageKit.texts(host) }, "再次打开确认")
            CarPageKit.tap(host, "全部移除")
            settle(host, view, { puts.size == 1 && "收藏" in CarPageKit.texts(host) }, "确认后完成取消")
        } finally {
            host.close()
            MediaController.releaseFuture(future)
            session.release()
            player.release()
        }
    }

    @Test fun playerScreenFlipsHeartImmediatelyAndRollsBackOnError() {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val nas = NasConnection(CarPageKit.link(), fakeServer { method, path, _, _ ->
            when {
                method == "GET" && path.endsWith("/tracks/7/favorite") -> 200 to """{"favorite":false,"locations":null}"""
                method == "PUT" && path.endsWith("/tracks/7/favorite") -> {
                    started.countDown()
                    release.await(10, TimeUnit.SECONDS)
                    500 to """{"message":"写入失败"}"""
                }
                method == "GET" && path.endsWith("/lyrics/7") -> 200 to """{"lyrics":"","offset_ms":0}"""
                method == "GET" && path.endsWith("/comments") -> 200 to """{"on":false,"items":[],"total":0}"""
                method == "GET" && path.endsWith("/tech") -> 200 to """{"known":false}"""
                else -> 200 to "{}"
            }
        })
        NasPlayback.connection = nas
        val host = StageHost(scale = 0f)
        val (player, session, future) = openController(host, listOf(CarPageKit.song(7)))
        try {
            val controller = future.get(1, TimeUnit.SECONDS)
            lateinit var view: View
            host.show {
                view = LocalView.current
                CompositionLocalProvider(LocalGlassEffects provides false) {
                    PlayerScreen(controller, back = {}, libraryChanged = {})
                }
            }
            settle(host, view, { "收藏" in CarPageKit.texts(host) }, "等待未收藏初始状态")
            CarPageKit.tap(host, "收藏")
            assertTrue("写入应已发出", started.await(5, TimeUnit.SECONDS))
            settle(host, view, { "取消收藏" in CarPageKit.texts(host) }, "弱网回执前应立即翻心")

            release.countDown()
            settle(host, view, { "收藏" in CarPageKit.texts(host) && "写入失败" in CarPageKit.texts(host) }, "失败后应回滚为空心并提示")
        } finally {
            release.countDown()
            host.close()
            MediaController.releaseFuture(future)
            session.release()
            player.release()
        }
    }

    @Test fun unscannedFavoriteSurvivesContradictoryReplyAndRecheck() {
        val calls = CopyOnWriteArrayList<String>()
        val nas = NasConnection(CarPageKit.link(), fakeServer { method, _, _, _ ->
            calls += method
            when {
                method == "PUT" -> 200 to """{"favorite":false,"targets":[{"id":"local","status":"changed"}]}"""
                calls.size <= 2 -> 200 to """{"favorite":true,"locations":[{"id":"local"},{"id":"emby"}]}"""
                else -> 200 to """{"favorite":false,"locations":null}"""
            }
        })
        withSongMenu(nas) { host, view ->
            settle(host, view, { "取消收藏" in CarPageKit.texts(host) }, "等待读取收藏")
            CarPageKit.tap(host, "取消收藏")
            settle(host, view, { "local" in CarPageKit.texts(host) }, "等待选择位置")
            CarPageKit.tap(host, "local")
            settle(host, view, { calls.size > 3 && "取消收藏" in CarPageKit.texts(host) }, "未选远端仍在时保留红心")
            assertEquals(listOf("GET", "GET", "PUT", "GET"), calls)
        }
    }

    private fun withSongMenu(nas: NasConnection, changed: () -> Unit = {}, work: (StageHost, View) -> Unit) {
        val host = StageHost(scale = 0f)
        lateinit var view: View
        try {
            host.show {
                view = LocalView.current
                CompositionLocalProvider(LocalGlassEffects provides false) {
                    TvSongActions(nas, CarPageKit.song(7), onDismiss = {}, changed = changed)
                }
            }
            work(host, view)
        } finally { host.close() }
    }

    @Test fun emptyHeartAfterReadFailureOnlyRefreshesAndEmptyRecheckNeverDeletes() {
        val calls = CopyOnWriteArrayList<String>()
        val nas = NasConnection(CarPageKit.link(), fakeServer { method, _, _, _ ->
            calls += method
            when (calls.size) {
                1 -> 503 to "{}"
                2 -> 200 to """{"favorite":true,"locations":[{"id":"local"}]}"""
                else -> 200 to """{"favorite":false,"locations":null}"""
            }
        })
        var changes = 0
        withSongMenu(nas, { changes++ }) { host, view ->
            settle(host, view, { calls.isNotEmpty() && "收藏" in CarPageKit.texts(host) }, "初次读取失败应为空心")
            CarPageKit.tap(host, "收藏")
            settle(host, view, { "取消收藏" in CarPageKit.texts(host) }, "空心重查发现已收藏只点亮")
            assertEquals(listOf("GET", "GET"), calls)
            CarPageKit.tap(host, "取消收藏")
            settle(host, view, { calls.size >= 3 && "取消收藏" in CarPageKit.texts(host) }, "查询为空要保留原红心")
            assertEquals(listOf("GET", "GET", "GET"), calls)
            assertEquals(0, changes)
        }
    }

    @Test fun songActionsStateReadErrorDoesNotFallBackToDeletingAll() {
        val puts = CopyOnWriteArrayList<String>()
        var getCalls = 0
        val nas = NasConnection(CarPageKit.link(), fakeServer { method, path, _, body ->
            when {
                method == "GET" && path.endsWith("/tracks/7/favorite") -> {
                    getCalls++
                    if (getCalls == 1) 200 to """{"favorite":true,"locations":[{"id":"local","name":"TrackFerry 本地"},{"id":"feiniu","name":"飞牛音乐"}]}"""
                    else 500 to """{"message":"曲库暂时不可用"}"""
                }
                method == "PUT" -> {
                    puts += body
                    200 to """{"favorite":false}"""
                }
                else -> 200 to "{}"
            }
        })
        withSongMenu(nas) { host, view ->
            settle(host, view, { "取消收藏" in CarPageKit.texts(host) }, "等待读取初始状态")
            CarPageKit.tap(host, "取消收藏")
            settle(host, view, { CarPageKit.texts(host).any { it.contains("曲库暂时不可用") } }, "读位置失败应提示错误")
            assertTrue("读位置报错时绝不能默认发取消请求", puts.isEmpty())
            assertTrue("红心状态应保持已收藏", "取消收藏" in CarPageKit.texts(host))
        }
    }

    @Test fun playerScreenTrackChangeDuringInFlightWriteDoesNotOverwriteNextTrack() {
        val release = CountDownLatch(1)
        val started = CountDownLatch(1)
        val nas = NasConnection(CarPageKit.link(), fakeServer { method, path, _, _ ->
            when {
                method == "GET" && path.endsWith("/tracks/7/favorite") -> 200 to """{"favorite":false,"locations":null}"""
                method == "GET" && path.endsWith("/tracks/8/favorite") -> 200 to """{"favorite":false,"locations":null}"""
                method == "PUT" && path.endsWith("/tracks/7/favorite") -> {
                    started.countDown()
                    release.await(10, TimeUnit.SECONDS)
                    200 to """{"favorite":true,"targets":[{"id":"local","name":"TrackFerry 本地","status":"changed"}]}"""
                }
                method == "GET" && path.contains("/lyrics/") -> 200 to """{"lyrics":"","offset_ms":0}"""
                method == "GET" && path.endsWith("/comments") -> 200 to """{"on":false,"items":[],"total":0}"""
                method == "GET" && path.endsWith("/tech") -> 200 to """{"known":false}"""
                else -> 200 to "{}"
            }
        })
        NasPlayback.connection = nas
        val host = StageHost(scale = 0f)
        val (player, session, future) = openController(host, listOf(CarPageKit.song(7), CarPageKit.song(8)))
        var changes = 0
        try {
            val controller = future.get(1, TimeUnit.SECONDS)
            lateinit var view: View
            host.show {
                view = LocalView.current
                CompositionLocalProvider(LocalGlassEffects provides false) {
                    PlayerScreen(controller, back = {}, libraryChanged = { changes++ })
                }
            }
            settle(host, view, { "收藏" in CarPageKit.texts(host) }, "等待首曲收藏状态")
            CarPageKit.tap(host, "收藏")
            assertTrue("写入应已发出", started.await(5, TimeUnit.SECONDS))
            controller.seekToDefaultPosition(1)
            settle(host, view, { "歌 8" in CarPageKit.texts(host) }, "应切到下一首")
            release.countDown()
            settle(host, view, { changes == 1 }, "上一首写入完成后仍应通知曲库变化")
            assertTrue("切歌后上一首的红心不能落到下一首头上", "收藏" in CarPageKit.texts(host))
            assertFalse("下一首未收藏，不应显示取消收藏", "取消收藏" in CarPageKit.texts(host))
        } finally {
            release.countDown()
            host.close()
            MediaController.releaseFuture(future)
            session.release()
            player.release()
        }
    }
}
