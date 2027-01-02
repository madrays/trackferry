package com.trackferry.tv

import android.view.KeyEvent
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.*
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.getOrNull
import androidx.lifecycle.lifecycleScope
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaController
import androidx.media3.session.MediaSession
import com.trackferry.FeatureCatalog
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w1280dp-h720dp-land-television-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FeatureCatalogTest {
    @Test fun television() = checkPaired(false)
    @Test fun car() = checkPaired(true)

    private val host = StageHost(scale = 0f)
    private lateinit var input: InputModeManager
    private fun buttons() = CarPageKit.nodes(CarPageKit.window(host)).filter { it.clickable != null }

    private fun await(where: String, ready: () -> Boolean) {
        repeat(150) {
            host.advance(2)
            if (ready()) return
            Thread.sleep(10)
        }
        fail("$where：${CarPageKit.texts(host)}")
    }

    private fun activate(label: String, car: Boolean) {
        if (car) return CarPageKit.tap(host, label)
        input.requestInputMode(InputMode.Keyboard)
        val button = buttons().filter { it.text == label }.distinctBy { it.clickable }.single()
        fun focus(node: SemanticsNode): Boolean {
            if (node.boundsInRoot == button.clickable &&
                node.config.getOrNull(SemanticsActions.RequestFocus)?.action?.invoke() == true) return true
            return node.children.any(::focus)
        }
        val view = button.view
        assertTrue("tv $label 无法取得焦点", focus((view as ViewRootForTest).semanticsOwner.unmergedRootSemanticsNode))
        host.advance()
        for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP))
            view.dispatchKeyEvent(KeyEvent(action, KeyEvent.KEYCODE_DPAD_CENTER))
        host.advance()
    }

    @Test fun seekDragIsRelativeOnlyInCar() {
        try {
            var car by mutableStateOf(false)
            val seeks = mutableListOf<Long>()
            val bar: @Composable () -> Unit = {
                FishSeekBar(remember { mutableLongStateOf(50000) }, 100000, true, androidx.compose.ui.Modifier.fillMaxWidth(),
                    { 50000L }, { seeks += it }, playing = false)
            }
            host.show { if (car) CarScreen(bar) else bar() }
            for (touch in listOf(false, true)) {
                car = touch
                host.advance()
                val node = CarPageKit.nodes(CarPageKit.window(host)).first { it.text == "播放进度" }
                val box = node.bounds
                val start = android.os.SystemClock.uptimeMillis()
                fun send(action: Int, part: Float, y: Float) {
                    val event = android.view.MotionEvent.obtain(start, android.os.SystemClock.uptimeMillis(), action,
                        box.left + part * box.width, box.center.y + y, 0)
                    node.view.dispatchTouchEvent(event)
                    event.recycle()
                    host.advance(2)
                }
                send(0, .2f, 0f)
                send(2, .3f, 0f)
                send(2, .3f, 240f)
                send(2, .5f, 240f)
                assertTrue(seeks.isEmpty())
                send(1, .5f, 240f)
                if (touch) assertTrue("$box $seeks", seeks.single() in 61990L..62010L) else assertTrue(seeks.isEmpty())
                assertFalse(NasPlayback.dragging.value)
            }
        } finally { host.close() }
    }

    @Test fun searchOnTelevision() = checkSettings(false)
    @Test @Config(qualifiers = "w800dp-h480dp-land-mdpi") fun searchInCar() = checkSettings(true)

    private fun checkSettings(car: Boolean) {
        val app = host.activity
        val player = ExoPlayer.Builder(app).build()
        val nas = NasConnection(CarPageKit.link(), OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body("{}".toResponseBody()).build()
        }.build())
        val state = TvBrowseState().apply {
            shelf = Shelf(emptyList(), emptyList())
            shelfBatch = batch
            section = TvSection.Mine
        }
        val face = testFace()
        val platform = if (car) "car" else "tv"
        try {
            CarMode.choose(app, car)
            CarMode.takeReturn()
            val content: @Composable () -> Unit = {
                input = LocalInputModeManager.current
                TvLibraryScreen(nas, state, { _, _, _, _, _, _ -> true }, player, {}, {}, {})
            }
            host.show {
                CompositionLocalProvider(LocalGlassEffects provides false, androidx.tv.material3.LocalTextStyle provides
                    androidx.tv.material3.LocalTextStyle.current.copy(fontFamily = face)) {
                    if (car) CarScreen(content) else content()
                }
            }
            host.advance()
            fun find(text: String, item: String) {
                activate("搜索设置", car)
                await("输入") { "名称或关键词" in CarPageKit.texts(host) }
                fun type(node: SemanticsNode): Boolean = node.config.getOrNull(SemanticsActions.SetText)?.action
                    ?.invoke(androidx.compose.ui.text.AnnotatedString(text)) == true || node.children.any(::type)
                await("设置输入") {
                    val view = buttons().firstOrNull()?.view as? ViewRootForTest
                    view != null && type(view.semanticsOwner.unmergedRootSemanticsNode)
                }
                host.advance()
                assertEquals(1, buttons().count { it.text == item })
                if (text == "淡化") CarPageKit.shoot(CarPageKit.window(host), "$platform-search")
                activate(item, car)
                await("进入$item") { CarPageKit.texts(host).count { it == item } >= 2 }
            }
            find("浅色", "屏保")
            if (car) activate("浅色", true) else {
                val view = buttons().first().view
                for (key in listOf(KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_UP,
                    KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_CENTER)) {
                    view.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, key))
                    view.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, key))
                    host.advance()
                }
                app.onBackPressedDispatcher.onBackPressed()
                host.advance()
            }
            assertTrue(ScreenSettings.day)
            CarPageKit.shoot(host.activity.window, "$platform-day")
            find("淡化", "均衡器")
            host.advance()
            CarPageKit.shoot(host.activity.window, "$platform-sound")
        } finally {
            // 在窗口帧钟关闭前发出外观回写，避免下一例继承尚未投递的快照通知。
            ScreenSettings.chooseLight(app, false)
            CarMode.choose(app, false)
            host.advance(2)
            host.close()
            player.release()
        }
    }

    private fun testFace() = java.io.File("/System/Library/Fonts/STHeiti Medium.ttc").takeIf { it.exists() }?.let {
        androidx.compose.ui.text.font.FontFamily(androidx.compose.ui.text.font.Font(it))
    }

    @Test fun listsOnTelevision() = checkList(false)
    @Test @Config(qualifiers = "w800dp-h480dp-land-mdpi") fun listsInCar() = checkList(true)

    private fun checkList(car: Boolean) {
        val app = host.activity
        val player = ExoPlayer.Builder(app).build()
        val nas = NasConnection(CarPageKit.link(), OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val body = if (request.url.encodedPath.endsWith("/queue")) {
                assertEquals("1", request.url.queryParameter("entries"))
                """{"entries":true,"total":4,"tracks":[
                   {"id":1,"title":"溪畔","artist":"清和","state":"library"},
                   {"id":0,"title":"归帆","artist":"清和","state":"online","online":"demo:7"},
                   {"id":0,"title":"午后","artist":"清和","state":"missing"},
                   {"id":0,"title":"山谷","artist":"清和","state":"online","online":"demo:9","restricted":true}
                ]}"""
            } else "{}"
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(body.toResponseBody()).build()
        }.build())
        val state = TvBrowseState().apply { collection = Collection("湖上来信", "playlist", "mirror:7", readOnly = true) }
        val played = mutableListOf<List<String>>()
        val face = testFace()
        try {
            CarMode.choose(app, car)
            NasPlayback.connection = nas
            val content: @Composable () -> Unit = {
                input = LocalInputModeManager.current
                TvLibraryScreen(nas, state, { songs, _, _, _, _, _ -> played += songs.map { it.identity }; true }, player, {}, {}, {})
            }
            host.show {
                CompositionLocalProvider(LocalGlassEffects provides false, androidx.tv.material3.LocalTextStyle provides
                    androidx.tv.material3.LocalTextStyle.current.copy(fontFamily = face)) {
                    if (car) CarScreen(content) else content()
                }
            }
            await("列表") { "归帆" in CarPageKit.texts(host) }
            activate("全部", car)
            activate("只看曲库", car)
            val visible = CarPageKit.texts(host)
            assertTrue(visible.toString(), "溪畔" !in visible && visible.containsAll(listOf("归帆", "午后", "山谷")))
            CarPageKit.shoot(host.activity.window, if (car) "car-filter" else "tv-filter")
            activate("播放所示", car)
            assertEquals(listOf("demo:7"), played.single())
            activate("只看缺歌", car)
            activate("播放所示", car)
            assertEquals(listOf("1", "demo:7"), played.last())
        } finally {
            host.close()
            CarMode.choose(app, false)
            NasPlayback.connection = null
            player.release()
        }
    }

    private fun checkPaired(car: Boolean) {
        val platform = if (car) "car" else "tv"
        val catalog = FeatureCatalog(platform, FeatureTerms.LIBRARY, FeatureTerms.LOCAL, FeatureTerms.SERVER)
        val settings = settingItems(both = true, car = car)
        assertEquals(car, SettingItem.Car in settings)
        for (id in catalog.settings + "server.cache") {
            val key = id.replace("-", "").replace(".", "")
            catalog.check(id, settings.count { it.name.equals(key, ignoreCase = true) })
        }

        val posts = CopyOnWriteArrayList<JSONObject>()
        val nas = NasConnection(CarPageKit.link(), OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val body = when {
                request.url.encodedPath.endsWith("/resolve") ->
                    """{"tracks":[{"id":7,"title":"歌 7","duration_ms":90000},{"id":8,"title":"歌 8","duration_ms":150000}]}"""
                request.url.encodedPath.endsWith("/acquire") -> """{"on":true,"ready":true,"tasks":[]}"""
                request.method == "POST" && request.url.encodedPath.endsWith("/acquire/tasks") -> {
                    posts += JSONObject(Buffer().apply { request.body!!.writeTo(this) }.readUtf8())
                    """{"tasks":[{"id":"1","key":"demo:7","status":"queued"}]}"""
                }
                else -> "{}"
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(body.toResponseBody()).build()
        }.build())
        val app = host.activity
        val player = ExoPlayer.Builder(app).build()
        val song = CarPageKit.song(7)
        player.setMediaItems(listOf(song.mediaItem(true), CarPageKit.song(8).mediaItem(true)))
        val session = MediaSession.Builder(app, player).build()
        val future = MediaController.Builder(app, session.token).buildAsync()
        val mv = MvHost(app, app.lifecycleScope, MvTest.Deck(7)) { nas }
        val freeSpace = CarStore.freeSpace
        try {
            CarMode.choose(app, car)
            CarNet.reset()
            CarPageKit.reset()
            NasPlayback.connection = nas
            await("$platform 配对") { future.isDone }
            val controller = future.get()
            var menu by mutableStateOf<NasTrack?>(null)
            var keep by mutableStateOf(false)
            val face = testFace()
            val library = TvBrowseState().apply {
                shelf = Shelf(emptyList(), listOf(Collection("周末出发", "playlist", "drive", count = 18)))
                shelfBatch = batch
                if (car) carPages = listOf(CarPage.Keep) else section = TvSection.Mine
            }
            val screen: @Composable () -> Unit = {
                input = LocalInputModeManager.current
                if (keep) TvLibraryScreen(nas, library, { _, _, _, _, _, _ -> true }, controller, {}, {}, {})
                else PlayerScreen(controller, {}, {})
                menu?.let { key(it.id) { TvSongActions(nas, it, { menu = null }) } }
            }
            host.show {
                CompositionLocalProvider(LocalMvHost provides mv, LocalGlassEffects provides false,
                    androidx.tv.material3.LocalTextStyle provides androidx.tv.material3.LocalTextStyle.current.copy(fontFamily = face)) {
                    if (car) CarScreen(screen) else screen()
                }
            }
            host.advance()
            fun movies() = buttons().count { it.text == "MV" }
            assertEquals("$platform 无 MV", 0, movies())
            CarPageKit.movies(7)
            host.advance()
            catalog.check("player.mv", movies())
            if (car) {
                CarNet.lost()
                host.advance()
                assertEquals("car offline player.mv", 0, movies())
                CarNet.back()
                host.advance()
                catalog.check("player.mv", movies())
            }
            activate("MV", car)
            assertEquals("$platform player.mv", 7L, mv.show?.song?.id)
            assertTrue(mv.fromPlayer)
            mv.show!!.close()
            host.advance()
            activate("播放队列", car)
            await("$platform localEligible queue.download") { "歌 8" in CarPageKit.texts(host) }
            fun downloads() = buttons().map { it.text }.filter { "下载" in it || "存到车里" in it || "存歌" in it }
            assertTrue(downloads().isEmpty())
            CarPageKit.shoot(host.activity.window, "$platform-queue")
            activate("多选", car)
            activate("全选所示", car)
            assertTrue(buttons().any { it.text == "移出 1 首" })
            CarPageKit.shoot(host.activity.window, "$platform-select")
            activate("移出 1 首", car)
            await("移出确认") { "确认移出" in CarPageKit.texts(host) }
            activate("取消", car)
            assertEquals(2, controller.mediaItemCount)
            activate("取消", car)
            activate("返回", car)
            app.onBackPressedDispatcher.onBackPressed()
            host.advance()
            if (car) CarPageKit.show(CarPageKit.progress(KeepStatus.Idle, emptyList()))
            keep = true
            host.advance()
            val queueActions = downloads().filterNot { it == "存歌上车" }
            catalog.check("queue.download", queueActions.size, queueActions.singleOrNull())
            if (car) {
                CarPageKit.shoot(host.activity.window, "$platform-download")
                activate(FeatureTerms.LOCAL, true)
                await("car queue.download") { CarPicks.ask.value is CarAsk.Batch }
                assertEquals(2, (CarPicks.ask.value as CarAsk.Batch).eligible)
                await("存歌确认") { "确认下载" in CarPageKit.texts(host) }
                CarPageKit.shoot(CarPageKit.window(host), "$platform-download-confirm")
                CarPicks.dismiss()
                await("取消下载") { CarPicks.busy.value.isEmpty() }
            }
            keep = false
            host.advance()

            menu = song.copy(id = 0, online = "demo:7")
            await("$platform onlineReady song.acquire") { buttons().any { "转存" in it.text } }
            val actions = buttons().map { it.text }.filter { "转存" in it }
            catalog.check("song.acquire", actions.size, actions.singleOrNull())
            activate(FeatureTerms.LIBRARY, car)
            await("$platform song.acquire 提交") { posts.isNotEmpty() }
            assertEquals("demo:7", posts.single().getJSONArray("songs").getJSONObject(0).getString("key"))

            menu = song
            await("$platform 曲库菜单") { "加入歌单" in CarPageKit.texts(host) && "看 MV" in CarPageKit.texts(host) }
            CarPageKit.shoot(CarPageKit.window(host), "$platform-menu")
            if (car) assertTrue(buttons().any { it.text == "关闭" })
            assertTrue("下一首放" in CarPageKit.texts(host) && "放到队尾" in CarPageKit.texts(host))
            val titles = downloads()
            catalog.check("song.download", titles.size, titles.singleOrNull())
            if (car) {
                // 用空间不足的确认框核对单曲目标，不启动下载。
                CarStore.freeSpace = { 0L }
                activate(titles.single(), true)
                await("car song.download 预计空间") { CarPicks.ask.value != null }
                assertEquals(KeepKey.song(7), (CarPicks.ask.value as CarAsk.NoRoom).pick.key)
            }
        } finally {
            CarPicks.dismiss()
            CarStore.freeSpace = freeSpace
            host.advance()
            host.close()
            MediaController.releaseFuture(future)
            session.release()
            player.release()
            CarStore.release()
            NasPlayback.connection = null
            NasPlayback.pauseMv = null
            CarPageKit.reset()
            CarNet.reset()
            CarMode.choose(app, false)
        }
    }
}
