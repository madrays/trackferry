package com.trackferry.tv

import android.app.Application
import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import com.trackferry.audio.ApeRanges
import com.trackferry.audio.LocalFormats
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@androidx.annotation.OptIn(UnstableApi::class)
class CarApeTest {
    @Test fun savingDuringPlayback() = play()
    @Test fun onlyTheBeginningIsCached() = play(head = true)
    @Test fun holeBetweenCachedBeginningAndEnd() = play(head = true, tail = true)
    @Test fun entireOriginalIsOffline() = play(offline = true)

    private fun play(head: Boolean = false, tail: Boolean = false, offline: Boolean = false) {
        val folder = System.getProperty("trackferry.test.samples")?.let(::File) ?: return
        val api = ApeRanges(folder)
        val app = RuntimeEnvironment.getApplication()
        val link = TvLink(Server("https://music.example.com/".toHttpUrl(), "家", "a", web = true), "test")
        NasPlayback.connection = NasConnection(link, api.http)
        val scope = CoroutineScope(Dispatchers.Main)
        val ahead = NextAudio(app, scope)
        val spec = DataSpec(Uri.parse(MEDIA_ORIGIN + "?track=1&kbps=0"))
        CarMode.choose(app, CarKeep.Half)
        CarMode.choose(app, true)
        CarStore.open(app)
        try {
            fun seed(offset: Int, length: Int) {
                val from = ahead.source()
                val bytes = ByteArray(length)
                try {
                    from.open(spec.subrange(offset.toLong(), length.toLong()))
                    var pos = 0
                    while (pos < length) {
                        val n = from.read(bytes, pos, length - pos)
                        assertTrue(n > 0)
                        pos += n
                    }
                } finally { from.close() }
                assertArrayEquals(api.audio.copyOfRange(offset, offset + length), bytes)
            }
            if (head) seed(0, 512 * 1024)
            if (tail) seed(api.audio.size - 65536, 65536)
            if (!offline) assertEquals((if (head) 512L * 1024 else 0L) + (if (tail) 65536 else 0), CarStore.used.value)
            if (offline) {
                CarStore.writer(1, 0)!!.cache()
                assertEquals(setOf(0), CarStore.stored(1))
                CarNet.lost()
                api.offline = true
            }
            api.requests.clear()
            val source = LocalFormats.wrap(ahead.source())
            api.play(source, spec, 0)
            val before = api.requests.size
            api.play(source, spec, 20)
            if (!offline) assertTrue(api.requests.drop(before).any { it > 512 * 1024 })
            val fetched = api.requests.size
            api.play(source, spec, 1)
            assertEquals(fetched, api.requests.size)
            if (offline) assertTrue(api.requests.isEmpty())
            else {
                // The same key must still reject a different file in the next hole.
                api.modified = "Sun, 02 Jan 2022 00:00:00 GMT"
                assertThrows(SongChanged::class.java) { api.play(source, spec, 30) }
            }
        } finally {
            ahead.close()
            scope.cancel()
            CarStore.wipe()
            CarStore.release()
            CarMode.choose(app, false)
            CarNet.reset()
            NasPlayback.connection = null
        }
    }
}
