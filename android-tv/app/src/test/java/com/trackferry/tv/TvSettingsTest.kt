package com.trackferry.tv

import android.view.KeyEvent
import android.view.View
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.media3.exoplayer.ExoPlayer
import androidx.tv.material3.LocalTextStyle
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w1280dp-h720dp-land-television-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TvSettingsTest {
    @Test fun searchMatchesVisibleRoutesAndCarActionsOnly() {
        fun find(text: String, both: Boolean = false, offered: Boolean = false, active: Boolean = false) =
            searchSettings(settingItems(both, offered), both, active, text)
        assertTrue(find("在外").isEmpty())
        assertTrue(find("车机").isEmpty())
        assertTrue(find("存歌", offered = true).isEmpty())
        assertTrue(find("存歌", offered = true, active = true).single() == SettingItem.Car)
        assertTrue(find("在外", both = true).single() == SettingItem.AwayQuality)
        assertTrue(find("eq 淡化").single() == SettingItem.Sound)
        assertTrue(find("浅色").single() == SettingItem.Screen)
    }

    @Test fun bothRoutesThenEqualizerAndBack() {
        val host = StageHost(scale = 0f)
        val player = ExoPlayer.Builder(host.activity).build()
        val link = CarPageKit.link()
        val nas = NasConnection(link.copy(alternate = link.server.copy(address = "https://127.0.0.1:1/".toHttpUrl(), web = true)))
        val state = TvBrowseState().apply { section = TvSection.Mine; shelf = Shelf(emptyList(), emptyList()); shelfBatch = batch }
        val face = File("/System/Library/Fonts/STHeiti Medium.ttc").takeIf { it.exists() }?.let { FontFamily(Font(it)) }
        lateinit var view: View
        lateinit var input: InputModeManager
        CarMode.takeReturn()
        host.show {
            view = LocalView.current
            input = LocalInputModeManager.current
            CompositionLocalProvider(LocalTextStyle provides LocalTextStyle.current.copy(fontFamily = face)) {
                TvLibraryScreen(nas, state, { _, _, _, _, _, _ -> true }, player, {}, {}, {})
            }
        }
        fun press(key: Int) {
            (view as ViewRootForTest).measureAndLayoutForTest()
            view.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, key))
            view.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, key))
            host.advance()
        }
        fun pane(title: String) = assertTrue(CarPageKit.texts(host).count { it == title } == 2)
        try {
            host.advance()
            input.requestInputMode(InputMode.Keyboard)
            pane("在家音质")
            CarPageKit.shoot(host.activity.window, "tv-quality")
            press(KeyEvent.KEYCODE_DPAD_DOWN)
            pane("在外音质")
            press(KeyEvent.KEYCODE_DPAD_RIGHT)
            host.activity.onBackPressedDispatcher.onBackPressed()
            host.advance()
            press(KeyEvent.KEYCODE_DPAD_DOWN)
            pane("均衡器")
            CarPageKit.shoot(host.activity.window, "tv-equalizer")
        } finally {
            host.close()
            player.release()
        }
    }
}
