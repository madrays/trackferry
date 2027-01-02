package com.trackferry.nativeapp.player

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/** 只旁读解码器送给原音频链的 PCM。播放线程不做频谱计算，也不改缓冲区位置。 */
@UnstableApi
internal class SpectrumSink(
    sink: AudioSink, private val store: PlaybackStore, private val processor: TrackFerryPcmProcessor? = null,
    private val active: () -> Boolean = { true },
) : ForwardingAudioSink(sink) {
    private var format: Format? = null
    private var lastPts = C.TIME_UNSET

    override fun configure(inputFormat: Format, specifiedBufferSize: Int, outputChannels: IntArray?) {
        super.configure(inputFormat, specifiedBufferSize, outputChannels)
        format = inputFormat.takeIf { it.sampleMimeType == MimeTypes.AUDIO_RAW }
        processor?.gain = replayGain(format?.metadata)
        processor?.item = format?.customData as? AudioItem
        clear()
    }

    override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
        // 下游只能收一部分时，Media3 会用原时间戳再次送同一个缓冲区。
        if (presentationTimeUs != lastPts) {
            lastPts = presentationTimeUs
            val pcm = format
            if (pcm != null && active()) store.spectrumWindow?.append(pcm, buffer, presentationTimeUs)
        }
        return super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
    }

    override fun getCurrentPositionUs(sourceEnded: Boolean): Long {
        val at = super.getCurrentPositionUs(sourceEnded)
        if (at != AudioSink.CURRENT_POSITION_NOT_SET && active()) store.spectrumWindow?.playoutUs = at
        return at
    }

    private fun clear() {
        lastPts = C.TIME_UNSET
        if (active()) store.spectrumWindow?.clear()
    }

    override fun flush() { clear(); super.flush() }
    override fun reset() { clear(); format = null; super.reset() }
}

/** 解码会提前数百毫秒。保存最近两秒的单声道样本，按输出时钟截取已经播放的窗口。 */
internal class SpectrumWindow {
    @Volatile var playoutUs = C.TIME_UNSET
    private var samples = FloatArray(0)
    private var endUs = C.TIME_UNSET
    private var written = 0
    private var next = 0
    @Volatile private var revision = 0
    private val transform = SpectrumTransform()
    private var lastRevision = -1
    private var previous = FloatArray(AudioDspController.SPECTRUM_BANDS)

    @Synchronized fun clear() {
        endUs = C.TIME_UNSET
        playoutUs = C.TIME_UNSET
        written = 0
        next = 0
        revision++
    }

    @Synchronized fun append(format: Format, buffer: ByteBuffer, pts: Long) {
        val rate = format.sampleRate
        val channels = format.channelCount
        if (rate !in 8000..384000 || channels !in 1..32 || pts == C.TIME_UNSET) return
        val bytes = when (format.pcmEncoding) {
            C.ENCODING_PCM_16BIT -> 2
            C.ENCODING_PCM_24BIT -> 3
            C.ENCODING_PCM_32BIT, C.ENCODING_PCM_FLOAT -> 4
            else -> return
        }
        val input = buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        val frames = input.remaining() / (bytes * channels)
        if (frames == 0) return
        if (endUs != C.TIME_UNSET && (abs(pts - endUs) > 50_000 || samples.size != rate * 2)) clear()
        if (samples.size != rate * 2) samples = FloatArray(rate * 2)
        for (i in 0 until frames) {
            var sum = 0f
            repeat(channels) {
                sum += when (format.pcmEncoding) {
                    C.ENCODING_PCM_16BIT -> input.short / 32768f
                    C.ENCODING_PCM_FLOAT -> input.float
                    C.ENCODING_PCM_32BIT -> input.int / 2147483648f
                    else -> ((input.short.toInt() and 65535) or (input.get().toInt() shl 16)) / 8388608f
                }
            }
            samples[next] = sum / channels
            if (++next == samples.size) next = 0
        }
        written = minOf(written + frames, samples.size)
        endUs = pts + frames * 1_000_000L / rate
    }

    // 单个后台读者。锁内只复制样本，变换期间换歌或拖动就丢掉旧帧。
    fun levels(): FloatArray? {
        val version = synchronized(this) {
            val at = playoutUs
            if (at == C.TIME_UNSET || endUs == C.TIME_UNSET || at > endUs + 50_000) return null
            val ahead = (endUs - at).coerceAtLeast(0) * (samples.size / 2) / 1_000_000
            if (ahead + transform.size > written) return null
            val start = (samples.size + next - ahead.toInt() - transform.size) % samples.size
            val count = minOf(transform.size, samples.size - start)
            samples.copyInto(transform.mono, 0, start, start + count)
            samples.copyInto(transform.mono, count, 0, transform.size - count)
            revision
        }
        if (version != lastRevision) {
            previous = FloatArray(AudioDspController.SPECTRUM_BANDS)
            lastRevision = version
        }
        previous = AudioDspController.computeLogSpectrumBands(transform.fft(), previous)
        return previous.takeIf { version == revision }
    }
}

/** Hann 窗与基二 FFT。复用工作区和旋转因子，交给现有的对数分段与回落算法。 */
private class SpectrumTransform {
    val size = 2048
    val mono = FloatArray(size)
    private val window = FloatArray(size) { (0.5 - 0.5 * cos(2 * PI * it / (size - 1))).toFloat() }
    private val re = FloatArray(size)
    private val im = FloatArray(size)
    private val output = ByteArray(size)
    private val real = FloatArray(size / 2) { cos(-2 * PI * it / size).toFloat() }
    private val imag = FloatArray(size / 2) { sin(-2 * PI * it / size).toFloat() }

    fun fft(): ByteArray {
        im.fill(0f)
        for (i in mono.indices) re[Integer.reverse(i) ushr (32 - Integer.numberOfTrailingZeros(size))] = mono[i] * window[i]
        var half = 1
        while (half < size) {
            val step = size / (2 * half)
            for (start in 0 until size step 2 * half) {
                for (k in 0 until half) {
                    val a = start + k
                    val b = a + half
                    val c = real[k * step]
                    val s = imag[k * step]
                    val x = re[b] * c - im[b] * s
                    val y = re[b] * s + im[b] * c
                    re[b] = re[a] - x
                    im[b] = im[a] - y
                    re[a] += x
                    im[a] += y
                }
            }
            half *= 2
        }
        fun scaled(v: Float) = (v * 512f / size).toInt().coerceIn(-127, 127).toByte()
        for (i in 0 until size / 2) {
            output[2 * i] = scaled(re[i])
            output[2 * i + 1] = scaled(im[i])
        }
        return output
    }
}
