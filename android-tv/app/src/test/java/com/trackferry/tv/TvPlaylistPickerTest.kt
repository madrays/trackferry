package com.trackferry.tv

import android.view.KeyEvent
import android.view.View
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.ViewRootForTest
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TvPlaylistPickerTest {
    @Test fun partialFailurePreservesSelectionAndConfirmRetriesTheSameList() {
        val calls = CopyOnWriteArrayList<String>()
        val server = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val json = when {
                request.url.encodedPath.endsWith("/playlists") ->
                    """{"playlists":[{"guid":"a","name":"first"},{"guid":"b","name":"second"}]}"""
                request.url.encodedPath.endsWith("/playlist-writes/batch") -> {
                    calls.add(Buffer().also { request.body!!.writeTo(it) }.readUtf8())
                    if (calls.size == 1)
                        """{"targets":[{"id":"b","status":"failed","added":1,"message":"新增 1 首，2 首未加入：空间不足"}]}"""
                    else """{"targets":[{"id":"b","status":"changed","added":2,"unchanged":1}]}"""
                }
                else -> "{}"
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(json.toResponseBody()).build()
        }.build()
        val nas = NasConnection(CarPageKit.link(), server)
        val host = StageHost(scale = 0f)
        var result: PlaylistResult? = null
        var changes = 0
        lateinit var view: View
        lateinit var input: InputModeManager
        fun settle(done: () -> Boolean) {
            repeat(60) {
                host.advance(2)
                (view as ViewRootForTest).measureAndLayoutForTest()
                if (done()) { host.advance(); return }
                Thread.sleep(10)
            }
            throw AssertionError("选择器没有完成，已提交 ${calls.size} 次")
        }
        fun press(code: Int) {
            view.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
            view.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
            host.advance()
        }
        try {
            host.show {
                input = LocalInputModeManager.current
                view = LocalView.current
                CompositionLocalProvider(LocalGlassEffects provides false) {
                    TvPlaylistPicker(nas, PlaylistSong(SongRef(2), "tracks"), listOf(2, 5, 9),
                        changed = { changes++ }) { result = it }
                }
            }
            input.requestInputMode(InputMode.Keyboard)
            settle { "second" in CarPageKit.texts(host) }
            press(KeyEvent.KEYCODE_DPAD_DOWN)
            press(KeyEvent.KEYCODE_DPAD_CENTER)
            settle { CarPageKit.texts(host).any { it.contains("空间不足") } }
            assertNull(result)
            assertEquals(1, changes)
            press(KeyEvent.KEYCODE_DPAD_CENTER)
            settle { result != null }
            assertEquals(2, changes)
            assertEquals(2, calls.size)
            assertEquals(calls.first(), calls.last())
            val body = JSONObject(calls.first())
            assertEquals("b", body.getJSONArray("ids").getString(0))
            val songs = body.getJSONArray("songs")
            assertEquals(listOf(2, 5, 9), (0 until songs.length()).map { songs.getJSONObject(it).getInt("track_id") })
            assertEquals(2, result?.added)
            assertEquals(1, result?.unchanged)
            assertTrue(result?.canView == true)
        } finally {
            host.close()
        }
    }
}
