package com.trackferry.tv

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ComposeShader
import android.graphics.Paint
import android.graphics.RadialGradient
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.roundToIntSize
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaController
import androidx.media3.session.MediaSession
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowVMRuntime
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AmbientDrawingTest {
    // 两种画法在软件画布上看起来一样。记录实际提交的整屏光晕，排除封面和按钮的小光圈。
    private fun View.checkGlows(page: String, layered: Boolean): Bitmap {
        (this as ViewRootForTest).measureAndLayoutForTest()
        val glows = mutableListOf<Class<*>>()
        val image = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        draw(object : Canvas(image) {
            override fun drawRect(left: Float, top: Float, right: Float, bottom: Float, paint: Paint) {
                if (left == 0f && top == 0f && right == width.toFloat() && bottom == height.toFloat()) {
                    val shader = paint.shader
                    if (shader is RadialGradient || shader is ComposeShader) glows.add(shader.javaClass)
                }
                super.drawRect(left, top, right, bottom, paint)
            }
        })
        val expected = if (layered) listOf(RadialGradient::class.java, RadialGradient::class.java)
            else listOf(ComposeShader::class.java)
        assertEquals(page, expected, glows)
        return image
    }

    @Test fun pagesDrawSeparateGlowsIn32BitProcess() = checkPages(is64Bit = false)
    @Test @Config(sdk = [28, 34]) fun pagesCombineGlowsIn64BitProcess() = checkPages(is64Bit = true)

    private fun library(): NasConnection {
        val cover = ByteArrayOutputStream().apply {
            Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.White.toArgb()) }
                .compress(Bitmap.CompressFormat.PNG, 100, this)
        }.toByteArray()
        return NasConnection(CarPageKit.link(), OkHttpClient.Builder().addInterceptor { chain ->
            val body = if (chain.request().url.encodedPath.endsWith("/cover/white")) cover.toResponseBody()
                else """{"version":"0.0.0"}""".toResponseBody()
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body).build()
        }.build())
    }

    private fun checkPages(is64Bit: Boolean) {
        ShadowVMRuntime.setIs64Bit(is64Bit)
        val host = StageHost()
        val song = CarPageKit.song(1).copy(cover = "white")
        val nas = library()
        val player = ExoPlayer.Builder(host.activity).build()
        player.setMediaItem(song.mediaItem(withUri = true))
        val session = MediaSession.Builder(host.activity, player).build()
        val future = MediaController.Builder(host.activity, session.token).buildAsync()
        try {
            val main = shadowOf(Looper.getMainLooper())
            for (i in 1..100) { main.idle(); if (future.isDone) break; Thread.sleep(5) }
            val controller = future.get(1, TimeUnit.SECONDS)
            val state = TvBrowseState().apply {
                shelf = Shelf(emptyList(), emptyList())
                shelfBatch = batch
            }
            val page = mutableStateOf<@Composable () -> Unit>({
                TvLibraryScreen(nas, state, { _, _, _, _, _, _ -> true }, controller, {}, {}, {})
            })
            lateinit var view: View
            host.show { view = LocalView.current; page.value() }
            fun check(name: String): Bitmap {
                host.advance(32)
                return view.checkGlows(name, layered = !is64Bit)
            }
            check("首页")
            state.collection = Collection("歌单", "playlist", "1")
            state.tracks = listOf(song)
            val library = check("曲库详情")
            state.closeCollection()
            state.section = TvSection.Mine
            host.advance()
            CarPageKit.tap(host, "版本与更新")
            assertTrue(CarPageKit.texts(host).any { it.contains(TvUpdate.abi) })
            val settings = check("设置里的版本与更新")
            // 同一张白封面，只在设置页多压暗一层。取右侧留白，避开文字和焦点。
            fun Bitmap.light() = Color(getPixel(width - 1, height / 3)).luminance()
            assertTrue("亮封面的设置页应比曲库暗", settings.light() < library.light())
            page.value = { PlayerScreen(controller, back = {}, libraryChanged = {}) }
            check("流光舞台")
            page.value = { TvFollowScreen(nas, FollowTarget("1", "客厅", "tv"), {}, {}) }
            check("跟随")
            ScreenSettings.choose(host.activity, if (is64Bit) GlowMode.Compatible else GlowMode.Full)
            host.advance()
            view.checkGlows("手动覆盖自动判断", layered = is64Bit)
        } finally {
            ScreenSettings.choose(host.activity, GlowMode.Auto)
            host.close()
            MediaController.releaseFuture(future)
            session.release()
            player.release()
        }
    }

    private fun View.glowButton(mode: GlowMode): SemanticsNode {
        (this as ViewRootForTest).measureAndLayoutForTest()
        fun find(node: SemanticsNode): SemanticsNode? {
            if (node.config.getOrNull(SemanticsProperties.Text)?.singleOrNull()?.text == mode.label) return node
            return node.children.firstNotNullOfOrNull(::find)
        }
        return checkNotNull(find(semanticsOwner.rootSemanticsNode)) { "找不到背景光影按钮：${mode.label}" }
    }

    @Test fun remoteSwitchesBackgroundWithoutLeavingSettingsAndRestoresChoice() {
        ShadowVMRuntime.setIs64Bit(true)
        val host = StageHost()
        val player = ExoPlayer.Builder(host.activity).build()
        val nas = library()
        val state = TvBrowseState().apply {
            section = TvSection.Mine
            shelf = Shelf(emptyList(), emptyList())
            shelfBatch = batch
        }
        lateinit var view: View
        lateinit var input: InputModeManager
        ScreenSettings.load(host.activity)
        assertEquals(GlowMode.Auto, ScreenSettings.glow.value)
        // 从设置首项开始。其他用例显露的车机入口会保留在同一进程的菜单里。
        CarMode.takeReturn()
        host.show {
            view = LocalView.current
            input = LocalInputModeManager.current
            TvLibraryScreen(nas, state, { _, _, _, _, _, _ -> true }, player, {}, {}, {})
        }
        fun press(key: Int) {
            (view as ViewRootForTest).measureAndLayoutForTest()
            view.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, key))
            view.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, key))
            host.advance()
        }
        fun confirm(mode: GlowMode) {
            press(KeyEvent.KEYCODE_DPAD_CENTER)
            assertEquals(mode, ScreenSettings.glow.value)
            view.checkGlows(mode.label, layered = mode == GlowMode.Compatible)
            // 从另一份偏好改掉内存值，再读回这台电视的选择。
            val other = host.activity.createDeviceProtectedStorageContext()
            ScreenSettings.choose(other, if (mode == GlowMode.Auto) GlowMode.Full else GlowMode.Auto)
            ScreenSettings.load(host.activity)
            assertEquals(mode, ScreenSettings.glow.value)
            assertEquals(MotionMode.Auto, ScreenSettings.motion.value)
        }
        try {
            host.advance()
            input.requestInputMode(InputMode.Keyboard)
            val items = settingItems(nas.link.hasBothRoutes, CarMode.offered.value)
            repeat(items.indexOf(SettingItem.Screen)) { press(KeyEvent.KEYCODE_DPAD_DOWN) }
            press(KeyEvent.KEYCODE_DPAD_RIGHT)
            // 播放常亮 → 按系统设置 → 画面动效 → 背景光影
            repeat(2 + MotionMode.entries.size) { press(KeyEvent.KEYCODE_DPAD_DOWN) }
            press(KeyEvent.KEYCODE_DPAD_RIGHT)
            val button = view.glowButton(GlowMode.Compatible)
            assertEquals(true, button.config.getOrNull(SemanticsProperties.Focused))
            val bounds = button.boundsInRoot
            assertTrue("兼容按钮应在视口内：$bounds", !bounds.isEmpty && bounds.left >= 0 && bounds.top >= 0 &&
                bounds.right <= view.width && bounds.bottom <= view.height)
            assertEquals("按钮不能被滚动容器裁掉", button.size, bounds.size.roundToIntSize())
            assertEquals(GlowMode.Auto, ScreenSettings.glow.value)
            confirm(GlowMode.Compatible)
            press(KeyEvent.KEYCODE_DPAD_UP)
            press(KeyEvent.KEYCODE_DPAD_DOWN)
            press(KeyEvent.KEYCODE_DPAD_RIGHT)
            confirm(GlowMode.Full)
            repeat(2) { press(KeyEvent.KEYCODE_DPAD_LEFT) }
            confirm(GlowMode.Auto)
            // 从右栏回到屏保，下一项是连接，再往下是版本与更新。
            press(KeyEvent.KEYCODE_DPAD_LEFT)
            press(KeyEvent.KEYCODE_DPAD_DOWN)
            assertTrue(CarPageKit.texts(host).contains("打开连接设置"))
            press(KeyEvent.KEYCODE_DPAD_DOWN)
            assertTrue(CarPageKit.texts(host).any { it.contains(TvUpdate.abi) })
        } finally {
            ScreenSettings.choose(host.activity, GlowMode.Auto)
            host.close()
            player.release()
        }
    }

    @Test @Config(sdk = [23], qualifiers = "w1920dp-h1080dp-land-television-mdpi")
    @GraphicsMode(GraphicsMode.Mode.LEGACY)
    fun olderSettingsExplainAutomaticGlowsAndDisableFull() {
        val host = StageHost()
        lateinit var view: View
        try {
            host.show {
                view = LocalView.current
                Column { ScreenPane(true, false, remember { FocusRequester() }) {} }
            }
            host.advance()
            assertTrue("系统版本较旧，自动即为兼容画法" in CarPageKit.texts(host))
            val full = view.glowButton(GlowMode.Full)
            assertTrue(!full.boundsInRoot.isEmpty)
            assertTrue(SemanticsProperties.Disabled in full.config)
        } finally {
            host.close()
        }
    }

    @Test @Config(sdk = [23]) @GraphicsMode(GraphicsMode.Mode.LEGACY)
    fun oldHardwareAccelerationNeedsSeparateGlowsEvenIn64BitProcess() {
        ShadowVMRuntime.setIs64Bit(true)
        val host = StageHost()
        try {
            lateinit var view: View
            host.show { view = LocalView.current; PlayerScene(StageScene.Aurora, null, Teal, false) }
            host.advance()
            view.checkGlows("Android 6", layered = true)
            ScreenSettings.choose(host.activity, GlowMode.Full)
            host.advance()
            assertEquals(GlowMode.Auto, ScreenSettings.glow.value)
            view.checkGlows("不支持同类渐变合并的系统", layered = true)
        } finally {
            host.close()
        }
    }
}
