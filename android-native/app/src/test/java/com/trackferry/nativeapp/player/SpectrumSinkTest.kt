package com.trackferry.nativeapp.player

import android.app.Application
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioSink
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], application = Application::class)
@androidx.annotation.OptIn(UnstableApi::class)
class SpectrumSinkTest {
    private val format = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_RAW)
        .setPcmEncoding(C.ENCODING_PCM_16BIT).setChannelCount(2).setSampleRate(48000).build()
    private fun tone(hz: Int) = ByteBuffer.allocateDirect(4800 * 4).order(ByteOrder.LITTLE_ENDIAN).apply {
        repeat(4800) { i ->
            val sample = (30000 * sin(2.0 * PI * hz * i / 48000)).toInt().toShort()
            putShort(sample).putShort(sample)
        }
        flip()
    }
    private fun peak(bands: FloatArray) = bands.indices.maxBy { bands[it] }

    @Test fun audibleFrameFollowsTheSinkClockAndStopsOnPageExit() = runBlocking {
        val store = PlaybackStore()
        var at = 0L
        var calls = 0
        val output = Proxy.newProxyInstance(AudioSink::class.java.classLoader, arrayOf(AudioSink::class.java)) { _, method, args ->
            when (method.name) {
                "handleBuffer" -> {
                    calls++
                    assertEquals(0, (args!![0] as ByteBuffer).position())
                    calls != 1
                }
                "getCurrentPositionUs" -> at
                else -> null
            }
        } as AudioSink
        val sink = SpectrumSink(output, store)
        sink.configure(format, 0, null)
        val job = launch(start = CoroutineStart.UNDISPATCHED) { store.watchSpectrum() }
        try {
            val low = tone(375)
            val high = tone(6000)
            assertFalse(sink.handleBuffer(low, 0L, 1))
            assertTrue(sink.handleBuffer(low, 0L, 1))
            assertTrue(sink.handleBuffer(high, 100000L, 1))
            assertEquals(tone(375), low)
            assertNull(store.spectrumWindow!!.levels())
            suspend fun heard(time: Long, band: IntRange): Int {
                at = time
                assertEquals(time, sink.getCurrentPositionUs(false))
                return withTimeout(2500) {
                    while (peak(store.spectrum.value) !in band) delay(10)
                    peak(store.spectrum.value)
                }
            }
            val bass = heard(90000, 9..16)
            assertTrue(heard(190000, 21..27) > bass)
            sink.flush()
            assertNull(store.spectrumWindow!!.levels())
            withTimeout(2500) { while (store.spectrum.value.any { it > 0 }) delay(10) }
            sink.handleBuffer(low, 5000000L, 1)
            heard(5090000, 9..16)
            sink.reset()
            assertNull(store.spectrumWindow!!.levels())
        } finally { job.cancelAndJoin() }
        assertNull(store.spectrumWindow)
        assertTrue(store.spectrum.value.all { it == 0f })
        sink.handleBuffer(tone(6000), 0, 1)
        assertEquals(5, calls)
    }

    @Test fun unsupportedEncodingOrSeekCannotShowAnOldFrame() {
        val window = SpectrumWindow()
        window.append(format.buildUpon().setPcmEncoding(C.ENCODING_INVALID).build(), tone(375), 0)
        window.playoutUs = 90000
        assertNull(window.levels())
        window.append(format, tone(375), 0)
        assertNotNull(window.levels())
        window.append(format, tone(6000), 10000000)
        assertNull(window.levels())
        window.playoutUs = 10090000
        assertTrue(peak(window.levels()!!) > 20)
    }
}
