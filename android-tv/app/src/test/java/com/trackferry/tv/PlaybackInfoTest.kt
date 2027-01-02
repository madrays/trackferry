package com.trackferry.tv

import android.os.Looper
import android.view.View
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaController
import androidx.media3.session.MediaSession
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w480dp-h320dp-land-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PlaybackInfoTest {
    @Test fun lowCarKeepsTheFullServerNameAndResolutionOnBothScreens() {
        val host = StageHost(scale = 0f)
        val nas = NasConnection(CarPageKit.link(), OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body("{}".toResponseBody()).build()
        }.build())
        val tech = TvTech("FLAC 24bit 192kHz", "hires", true, origin = "server",
            originName = "家庭音乐服务器 Navidrome", brand = "navidrome")
        val song = CarPageKit.song(7, "午后的渡口").copy(artist = "林间", album = "风吹麦田")
        nas.techCache.put(song.identity, tech)
        val player = ExoPlayer.Builder(host.activity).build()
        player.setMediaItem(song.mediaItem(withUri = true))
        val session = MediaSession.Builder(host.activity, player).setId("info-${System.nanoTime()}").build()
        val future = MediaController.Builder(host.activity, session.token).buildAsync()
        val previous = NasPlayback.connection
        try {
            NasPlayback.connection = nas
            shadowOf(Looper.getMainLooper()).idle()
            val controller = future.get(2, TimeUnit.SECONDS)
            lateinit var view: View
            val home = mutableStateOf(false)
            val state = TvBrowseState().apply { shelf = Shelf(listOf(song), emptyList()); shelfBatch = batch }
            host.show {
                view = LocalView.current
                val frame = CarFrame(480.dp, 320.dp, LocalDensity.current)
                CompositionLocalProvider(LocalGlassEffects provides false, LocalCarFrame provides frame) {
                    if (home.value) TvLibraryScreen(nas, state, { _, _, _, _, _, _ -> true }, controller, {}, {}, {})
                    else PlayerScreen(controller, back = {}, libraryChanged = {})
                }
            }
            for (library in listOf(false, true)) {
                home.value = library
                host.advance(18)
                val root = view as ViewRootForTest
                root.measureAndLayoutForTest()
                val tree = root.semanticsOwner.unmergedRootSemanticsNode
                val source = wholeText(tree, tech.originName)
                val quality = wholeText(tree, tech.shown)
                assertTrue(!source.overlaps(quality))
                val title = wholeText(tree, song.title)
                assertTrue(!title.overlaps(source) && !title.overlaps(quality))
            }
        } finally {
            NasPlayback.connection = previous
            host.close()
            MediaController.releaseFuture(future)
            session.release()
            player.release()
        }
    }

    private fun wholeText(root: SemanticsNode, text: String): Rect {
        fun find(node: SemanticsNode): SemanticsNode? {
            if (node.config.getOrNull(SemanticsProperties.Text)?.singleOrNull()?.text == text) return node
            return node.children.firstNotNullOfOrNull(::find)
        }
        val node = checkNotNull(find(root)) { "没有显示 $text" }
        val layouts = mutableListOf<TextLayoutResult>()
        node.config[SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts)
        val layout = layouts.single()
        val box = node.boundsInRoot
        assertTrue(text, !layout.didOverflowHeight && box.height >= layout.size.height)
        assertTrue(text, layout.getLineEnd(layout.lineCount - 1) == text.length)
        for (line in 0 until layout.lineCount) {
            assertTrue(text, !layout.isLineEllipsized(line) && layout.getLineRight(line) - layout.getLineLeft(line) <= box.width)
        }
        return box
    }
}
