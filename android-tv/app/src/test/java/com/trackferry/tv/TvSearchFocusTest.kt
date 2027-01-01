package com.trackferry.tv

import android.view.KeyEvent
import android.view.View
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.unit.dp
import androidx.media3.exoplayer.ExoPlayer
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TvSearchFocusTest {
    private val host = StageHost(scale = 0f)
    private val player = ExoPlayer.Builder(host.activity).build()
    private val state = TvBrowseState().apply {
        section = TvSection.Search
        shelf = Shelf(emptyList(), emptyList())
        shelfBatch = batch
    }
    private val search = state.search
    private val songs = (1L..40L).map { CarPageKit.song(it, "track-$it") }
    private val release = CountDownLatch(1)
    private val shown = mutableStateOf(true)
    private lateinit var view: View
    private lateinit var input: InputModeManager
    private var played: Long? = null

    @Before fun prepare() {
        CarMode.choose(host.activity, false)
        player.setMediaItem(CarPageKit.song(90, "now-playing").mediaItem(true))
    }

    @After fun close() {
        release.countDown()
        host.close()
        player.release()
    }

    private fun open(slim: Boolean = false) {
        val nas = NasConnection(CarPageKit.link(), OkHttpClient.Builder().addInterceptor { chain ->
            val body = when {
                chain.request().url.encodedPath.endsWith("/search") -> {
                    check(release.await(10, TimeUnit.SECONDS))
                    """{"tracks":[{"id":11,"title":"arrival"},{"id":12,"title":"second"}]}"""
                }
                chain.request().url.encodedPath.endsWith("/charts/netease/top") -> {
                    check(release.await(10, TimeUnit.SECONDS))
                    """{"entries":[{"state":"library","title":"top","track":{"id":21,"title":"top"}}]}"""
                }
                else -> "{}"
            }
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(body.toResponseBody()).build()
        }.build())
        host.show {
            input = LocalInputModeManager.current
            view = LocalView.current
            val frame = if (slim) CarFrame(560.dp, 380.dp, LocalDensity.current) else null
            CompositionLocalProvider(LocalGlassEffects provides false, LocalCarFrame provides frame) {
                if (shown.value) TvLibraryScreen(nas, state, { list, i, _, _, _, _ ->
                    played = list[i].id
                    true
                }, player, {}, {}, {})
            }
        }
        host.advance()
        input.requestInputMode(InputMode.Keyboard)
        host.advance()
    }

    private fun press(key: Int) {
        (view as ViewRootForTest).measureAndLayoutForTest()
        view.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, key))
        view.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, key))
        host.advance()
    }

    private fun finishLoading(ready: () -> Boolean = { search.loaded == search.request }) {
        release.countDown()
        for (i in 0..50) {
            host.advance(2)
            if (ready()) break
            Thread.sleep(10)
        }
        assertTrue(ready())
        repeat(6) {
            host.advance(2)
            (view as ViewRootForTest).measureAndLayoutForTest()
        }
    }

    @Test fun downWhileLoadingStillEntersResultsWithMediaInThePlayer() {
        search.submit("a", TvSearchSource.Library, false)
        open()
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        finishLoading()
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(11L, played)
        assertFalse(CarPageKit.texts(host).contains("now-playing"))
        assertTrue(player.currentMediaItem != null)
    }

    @Test fun leavingForInputWhileLoadingCancelsAutomaticFocus() {
        search.submit("a", TvSearchSource.Library, false)
        open()
        press(KeyEvent.KEYCODE_DPAD_UP)
        finishLoading()
        assertEquals(-1, search.focused)
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(11L, played)
    }

    @Test fun comingBackToAnEmptyOnlineSearchCanStillChangeSource() {
        search.submit("a", TvSearchSource.Online, false)
        search.loaded = search.request
        open()
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(TvSearchSource.Library, search.source)
        finishLoading()
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(11L, played)
    }

    @Test fun slimReturnsToAnOffscreenSongAndMovesOneRowAtATime() {
        search.submit("a", TvSearchSource.Library, false)
        search.results = SearchResults(songs)
        search.loaded = search.request
        search.focused = 34
        open(slim = true)
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(36L, played)
        shown.value = false
        host.advance()
        shown.value = true
        host.advance()
        played = null
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(36L, played)
    }

    @Test fun chartLoadingDoesNotSendDownToTheCapsuleButLastRowStillCan() {
        state.section = TvSection.Charts
        state.charts.platforms = listOf(ChartPlatform("netease", "music", true, listOf(ChartRef("top", "top"))))
        open()
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        finishLoading { state.charts.page != null }
        assertTrue(CarPageKit.texts(host).contains("now-playing"))
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(21L, played)
        played = null
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        press(KeyEvent.KEYCODE_DPAD_UP)
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(21L, played)
    }

    @Test fun firstSongIsDistinctFromFirstArtistWhenReturningFromPlayback() {
        search.submit("歌手", TvSearchSource.Library, false)
        search.results = SearchResults(songs)
        search.loaded = search.request
        search.focused = 0
        open()
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(1L, played)
        assertEquals(null, state.collection)
    }
}
