@file:Suppress("DEPRECATION")

package com.trackferry.nativeapp.player

import android.media.audiofx.BassBoost
import android.media.audiofx.DynamicsProcessing
import android.media.audiofx.Equalizer
import android.media.audiofx.Virtualizer
import android.media.audiofx.Visualizer
import android.os.Build
import androidx.annotation.RequiresApi
import com.trackferry.nativeapp.core.EqPresets
import com.trackferry.nativeapp.model.EqBand
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt

data class EqState(
    val enabled: Boolean = true,
    val bypassed: Boolean = false,
    val presetId: String = "flat",
    val bands: List<EqBand> = EqPresets.toBands(EqPresets.presets.first().gainsDb),
    val preampDb: Float = 0f,
    val autoPreamp: Boolean = true,
    val bassBoost: Float = 0f,
    val stereoWidth: Float = 0f,
    val balance: Float = 0f,
    val hardwareAttached: Boolean = false,
    val engineLabel: String = "待机（播放时自动挂载）",
) {
    /** 实际生效的总前级增益（手动 Preamp + 自动防削波补偿） */
    val effectivePreampDb: Float
        get() {
            val autoComp = if (autoPreamp) EqPresets.autoPreampDb(bands, stereoWidth, bassBoost) else 0f
            return (preampDb + autoComp).coerceIn(-15f, 6f)
        }
}

@RequiresApi(Build.VERSION_CODES.Q)
private object Api29DynamicsHelper {
    fun create(audioSessionId: Int, bandCount: Int): Any? = runCatching {
        val cfg = DynamicsProcessing.Config.Builder(
            DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION,
            2,
            true,
            bandCount,
            false,
            0,
            false,
            0,
            true,
        ).build()
        DynamicsProcessing(0, audioSessionId, cfg)
    }.getOrNull()

    fun apply(holder: Any?, state: EqState, active: Boolean) {
        val dp = holder as? DynamicsProcessing ?: return
        runCatching {
            dp.enabled = active
            if (active) {
                val basePreamp = state.effectivePreampDb
                val leftTrim = if (state.balance > 0f) -18f * state.balance else 0f
                val rightTrim = if (state.balance < 0f) -18f * (-state.balance) else 0f
                dp.setInputGainbyChannel(0, basePreamp + leftTrim)
                dp.setInputGainbyChannel(1, basePreamp + rightTrim)

                val eqConfig = DynamicsProcessing.Eq(true, true, state.bands.size)
                state.bands.forEachIndexed { idx, band ->
                    val cutoff = EqPresets.cutoffFrequenciesHz.getOrElse(idx) { 20000f }
                    eqConfig.setBand(idx, DynamicsProcessing.EqBand(true, cutoff, band.gainDb))
                }
                dp.setPreEqAllChannelsTo(eqConfig)

                val limiter = DynamicsProcessing.Limiter(
                    true,
                    state.autoPreamp,
                    0,
                    2f,
                    60f,
                    10f,
                    -0.5f,
                    0f,
                )
                dp.setLimiterAllChannelsTo(limiter)
            }
        }
    }

    fun release(holder: Any?) {
        val dp = holder as? DynamicsProcessing ?: return
        runCatching { dp.release() }
    }
}

/**
 * 专业级 10 段参量音频 DSP + 真实 `Visualizer` FFT 捕获控制器：
 * - 懒挂载机制：未开启或全平直时只记录 sessionId，绝不在首播强行初始化底层音频特效；
 * - API 29+ 优先启用 32-bit 浮点高精度 `DynamicsProcessing`（Android 9/API 28 保守走成熟 `Equalizer` 避开早期 HAL 崩溃）；
 * - 同步按需挂载 `BassBoost` 低音增强与 `Virtualizer` 立体声场扩展，支持一键 A/B 旁路对比；
 * - 全部操作带容错保护，无权限或模拟器不支持时静默降级绝不崩溃。
 */
class AudioDspController {
    private var dynamicsProcessingHolder: Any? = null
    private var equalizer: Equalizer? = null
    private var bassBoostFx: BassBoost? = null
    private var virtualizerFx: Virtualizer? = null
    private var visualizer: Visualizer? = null

    private var currentSessionId: Int = 0
    private var pendingSessionId: Int = 0
    private var visualizerDesired: Boolean = false
    private var peakHoldBands: FloatArray = FloatArray(SPECTRUM_BANDS) { 0.06f }

    private val _eqState = MutableStateFlow(EqState())
    val eqState: StateFlow<EqState> = _eqState.asStateFlow()

    private val _visualizerSpectrum = MutableStateFlow(FloatArray(SPECTRUM_BANDS) { 0.06f })
    val visualizerSpectrum: StateFlow<FloatArray> = _visualizerSpectrum.asStateFlow()

    private val _visualizerActive = MutableStateFlow(false)
    val visualizerActive: StateFlow<Boolean> = _visualizerActive.asStateFlow()

    fun restoreState(
        enabled: Boolean,
        presetId: String,
        bandGains: List<Float>?,
        preampDb: Float,
        autoPreamp: Boolean,
        bassBoost: Float,
        stereoWidth: Float,
        balance: Float,
    ) {
        val resolvedBands = if (bandGains != null && bandGains.size == EqPresets.frequenciesHz.size) {
            EqPresets.toBands(bandGains)
        } else {
            val preset = EqPresets.presets.firstOrNull { it.id == presetId } ?: EqPresets.presets.first()
            EqPresets.toBands(preset.gainsDb)
        }
        _eqState.update {
            it.copy(
                enabled = enabled,
                bypassed = false,
                presetId = presetId,
                bands = resolvedBands,
                preampDb = preampDb.coerceIn(-12f, 6f),
                autoPreamp = autoPreamp,
                bassBoost = bassBoost.coerceIn(0f, 1f),
                stereoWidth = stereoWidth.coerceIn(0f, 1f),
                balance = balance.coerceIn(-1f, 1f),
            )
        }
        applyCurrentGainsToHardware()
    }

    private fun needsHardwareProcessing(state: EqState): Boolean {
        if (!state.enabled || state.bypassed) return false
        return state.bands.any { abs(it.gainDb) > 0.05f } ||
            abs(state.preampDb) > 0.05f ||
            state.bassBoost > 0.01f ||
            state.stereoWidth > 0.01f ||
            abs(state.balance) > 0.01f
    }

    fun attachToSession(audioSessionId: Int) {
        if (audioSessionId <= 0) return
        pendingSessionId = audioSessionId
        if (audioSessionId == currentSessionId) return

        // 默认平直未启用特效时不提前初始化硬件 AudioEffect，避免 Android 9 及老机型首播崩溃与音频混音开销
        if (!needsHardwareProcessing(_eqState.value) && !visualizerDesired) {
            releaseEffectsOnly()
            _eqState.update { it.copy(hardwareAttached = false, engineLabel = "直出模式（调音时自动挂载）") }
            return
        }
        bindHardwareSession(audioSessionId)
    }

    private fun bindHardwareSession(audioSessionId: Int) {
        if (audioSessionId <= 0 || audioSessionId == currentSessionId) return
        releaseEffectsOnly()
        currentSessionId = audioSessionId

        var label = "软件待机"
        var attached = false

        // API 29+ 使用 32-bit 浮点 DynamicsProcessing；Android 9 (API 28) 保守走成熟 Equalizer 规避早期 ROM HAL 闪退
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val dp = Api29DynamicsHelper.create(audioSessionId, EqPresets.frequenciesHz.size)
            if (dp != null) {
                dynamicsProcessingHolder = dp
                attached = true
                label = "32-bit 浮点 · 10 段参量引擎"
            }
        }

        if (!attached) {
            val eq = runCatching {
                Equalizer(0, audioSessionId)
            }.getOrNull()
            if (eq != null) {
                equalizer = eq
                attached = true
                val hwBands = runCatching { eq.numberOfBands.toInt() }.getOrDefault(5)
                label = "硬件 $hwBands 段均衡器"
            }
        }

        bassBoostFx = runCatching { BassBoost(0, audioSessionId) }.getOrNull()
        virtualizerFx = runCatching {
            @Suppress("DEPRECATION")
            Virtualizer(0, audioSessionId)
        }.getOrNull()

        _eqState.update {
            it.copy(
                hardwareAttached = attached,
                engineLabel = label,
            )
        }
        applyCurrentGainsToHardware()

        if (visualizerDesired) {
            attachVisualizerSafe(audioSessionId)
        }
    }

    /**
     * 控制是否启用真实硬件 FFT 捕获（前后台或频谱开关联动省电）。
     */
    fun setVisualizerEnabled(enabled: Boolean) {
        visualizerDesired = enabled
        if (!enabled) {
            releaseVisualizerOnly()
            return
        }
        val existing = visualizer
        if (existing != null) {
            val ok = runCatching {
                if (!existing.enabled) existing.enabled = true
                true
            }.getOrDefault(false)
            _visualizerActive.value = ok
            if (!ok) releaseVisualizerOnly()
        } else if (currentSessionId > 0) {
            attachVisualizerSafe(currentSessionId)
        }
    }

    private fun attachVisualizerSafe(audioSessionId: Int) {
        releaseVisualizerOnly()
        val created = runCatching {
            val range = Visualizer.getCaptureSizeRange()
            val captureSize = range[1].coerceIn(range[0], 1024)
            val rate = (Visualizer.getMaxCaptureRate() / 2).coerceAtLeast(1000)
            Visualizer(audioSessionId).apply {
                this.captureSize = captureSize
                setDataCaptureListener(
                    object : Visualizer.OnDataCaptureListener {
                        override fun onWaveFormDataCapture(
                            v: Visualizer?,
                            waveform: ByteArray?,
                            samplingRate: Int,
                        ) = Unit

                        override fun onFftDataCapture(
                            v: Visualizer?,
                            fft: ByteArray?,
                            samplingRate: Int,
                        ) {
                            if (fft == null || fft.size < 4) return
                            val next = computeLogSpectrumBands(fft, peakHoldBands)
                            peakHoldBands = next
                            _visualizerSpectrum.value = next
                        }
                    },
                    rate,
                    false,
                    true,
                )
                enabled = true
            }
        }.getOrNull()

        visualizer = created
        _visualizerActive.value = created != null
    }

    private fun releaseVisualizerOnly() {
        runCatching { visualizer?.enabled = false }
        runCatching { visualizer?.release() }
        visualizer = null
        _visualizerActive.value = false
    }

    fun setEnabled(enabled: Boolean) {
        _eqState.update { it.copy(enabled = enabled, bypassed = false) }
        applyCurrentGainsToHardware()
    }

    /** 一键 A/B 旁路对比：临时切回纯原声，再次点击恢复当前全部 DSP 调校 */
    fun setBypassed(bypassed: Boolean) {
        _eqState.update { it.copy(bypassed = bypassed) }
        applyCurrentGainsToHardware()
    }

    fun toggleBypass() {
        setBypassed(!_eqState.value.bypassed)
    }

    fun selectPreset(presetId: String) {
        val preset = EqPresets.presets.firstOrNull { it.id == presetId } ?: return
        _eqState.update {
            it.copy(
                presetId = preset.id,
                bypassed = false,
                bands = EqPresets.toBands(preset.gainsDb),
                stereoWidth = EqPresets.presetStereoWidth(preset.id),
                bassBoost = EqPresets.presetBassBoost(preset.id),
            )
        }
        applyCurrentGainsToHardware()
    }

    fun updateBandGain(bandIndex: Int, gainDb: Float) {
        val clamped = (gainDb.coerceIn(-12f, 12f) * 2f).roundToInt() / 2f
        _eqState.update { state ->
            val updated = state.bands.mapIndexed { idx, b ->
                if (idx == bandIndex) b.copy(gainDb = clamped) else b
            }
            state.copy(presetId = "custom", bypassed = false, bands = updated)
        }
        applyCurrentGainsToHardware()
    }

    fun setPreampDb(db: Float) {
        val clamped = (db.coerceIn(-12f, 6f) * 2f).roundToInt() / 2f
        _eqState.update { it.copy(preampDb = clamped, bypassed = false) }
        applyCurrentGainsToHardware()
    }

    fun setAutoPreamp(enabled: Boolean) {
        _eqState.update { it.copy(autoPreamp = enabled, bypassed = false) }
        applyCurrentGainsToHardware()
    }

    fun setBassBoost(strength: Float) {
        _eqState.update { it.copy(bassBoost = strength.coerceIn(0f, 1f), bypassed = false) }
        applyCurrentGainsToHardware()
    }

    fun setStereoWidth(width: Float) {
        _eqState.update { it.copy(stereoWidth = width.coerceIn(0f, 1f), bypassed = false) }
        applyCurrentGainsToHardware()
    }

    fun setBalance(balance: Float) {
        val snapped = if (abs(balance) < 0.04f) 0f else balance.coerceIn(-1f, 1f)
        _eqState.update { it.copy(balance = snapped, bypassed = false) }
        applyCurrentGainsToHardware()
    }

    fun resetFlat() {
        _eqState.update {
            it.copy(
                presetId = "flat",
                bypassed = false,
                bands = EqPresets.toBands(EqPresets.presets.first().gainsDb),
                preampDb = 0f,
                autoPreamp = true,
                bassBoost = 0f,
                stereoWidth = 0f,
                balance = 0f,
            )
        }
        applyCurrentGainsToHardware()
    }

    private fun applyCurrentGainsToHardware() {
        val state = _eqState.value
        val active = state.enabled && !state.bypassed

        // 若此前处于直出懒挂载态，一旦用户开启并调音则立刻绑定真实音频会话
        if (currentSessionId <= 0 && pendingSessionId > 0 && needsHardwareProcessing(state)) {
            bindHardwareSession(pendingSessionId)
            return
        }

        // 1. API 29+ 专业 10 段参量 DynamicsProcessing 引擎
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && dynamicsProcessingHolder != null) {
            Api29DynamicsHelper.apply(dynamicsProcessingHolder, state, active)
        }

        // 2. 低版本回退硬件 Equalizer
        val eq = equalizer
        if (eq != null) {
            runCatching {
                eq.enabled = active
                if (active) {
                    val hwBands = eq.numberOfBands.toInt()
                    if (hwBands > 0) {
                        val range = eq.bandLevelRange
                        val minMb = range[0].toInt()
                        val maxMb = range[1].toInt()
                        val virtualBands = state.bands
                        val preampOffset = state.effectivePreampDb * 0.5f

                        for (hwIdx in 0 until hwBands) {
                            val ratio = hwIdx.toFloat() / (hwBands - 1).coerceAtLeast(1)
                            val vIdx = (ratio * virtualBands.lastIndex).roundToInt().coerceIn(0, virtualBands.lastIndex)
                            val targetMb = ((virtualBands[vIdx].gainDb + preampOffset) * 100f)
                                .roundToInt()
                                .coerceIn(minOf(minMb, maxMb), maxOf(minMb, maxMb))
                            eq.setBandLevel(hwIdx.toShort(), targetMb.toShort())
                        }
                    }
                }
            }
        }

        // 3. 低音增强 BassBoost
        bassBoostFx?.let { bb ->
            runCatching {
                val strength = (state.bassBoost * 1000f).roundToInt().coerceIn(0, 1000).toShort()
                bb.enabled = active && strength > 0
                if (bb.enabled && bb.strengthSupported) {
                    bb.setStrength(strength)
                }
            }
        }

        // 4. 立体声场扩展 Virtualizer
        virtualizerFx?.let { vz ->
            runCatching {
                @Suppress("DEPRECATION")
                val strength = (state.stereoWidth * 1000f).roundToInt().coerceIn(0, 1000).toShort()
                vz.enabled = active && strength > 0
                @Suppress("DEPRECATION")
                if (vz.enabled && vz.strengthSupported) {
                    vz.setStrength(strength)
                }
            }
        }
    }

    private fun releaseEffectsOnly() {
        releaseVisualizerOnly()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            Api29DynamicsHelper.release(dynamicsProcessingHolder)
            dynamicsProcessingHolder = null
        }
        runCatching { equalizer?.release() }
        equalizer = null
        runCatching { bassBoostFx?.release() }
        bassBoostFx = null
        runCatching { virtualizerFx?.release() }
        virtualizerFx = null
        currentSessionId = 0
    }

    fun release() {
        releaseEffectsOnly()
        pendingSessionId = 0
        _eqState.update { it.copy(hardwareAttached = false, engineLabel = "待机（播放时自动挂载）") }
    }

    companion object {
        const val SPECTRUM_BANDS = 32

        /**
         * 将 Android `Visualizer.onFftDataCapture` 返回的复数 FFT 字节数组
         * 映射为 32 段对数频率能量 + 峰值保持重力回落。
         */
        fun computeLogSpectrumBands(
            fft: ByteArray,
            previous: FloatArray = FloatArray(SPECTRUM_BANDS) { 0.06f },
            gravityDecay: Float = 0.065f,
        ): FloatArray {
            val binCount = (fft.size / 2).coerceAtLeast(2)
            val magnitudes = FloatArray(binCount)
            magnitudes[0] = abs(fft[0].toInt()).toFloat()
            for (k in 1 until binCount) {
                val real = fft[2 * k].toFloat()
                val imag = if (2 * k + 1 < fft.size) fft[2 * k + 1].toFloat() else 0f
                magnitudes[k] = hypot(real.toDouble(), imag.toDouble()).toFloat()
            }

            val out = FloatArray(SPECTRUM_BANDS)
            val minBin = 1.0
            val maxBin = (binCount - 1).coerceAtLeast(2).toDouble()

            for (band in 0 until SPECTRUM_BANDS) {
                val startRatio = band.toDouble() / SPECTRUM_BANDS
                val endRatio = (band + 1).toDouble() / SPECTRUM_BANDS
                val startIdx = (minBin * (maxBin / minBin).pow(startRatio)).toInt().coerceIn(1, binCount - 1)
                val endIdx = (minBin * (maxBin / minBin).pow(endRatio)).toInt().coerceIn(startIdx, binCount - 1)

                var peakMag = 0f
                for (i in startIdx..endIdx) {
                    if (magnitudes[i] > peakMag) peakMag = magnitudes[i]
                }

                val dbLike = (ln(1.0 + peakMag.toDouble()) / ln(1.0 + 128.0)).toFloat()
                val tilt = 0.85f + 0.30f * (band.toFloat() / (SPECTRUM_BANDS - 1))
                val rawLevel = (dbLike * tilt).coerceIn(0.05f, 1.0f)

                val prev = previous.getOrElse(band) { 0.06f }
                out[band] = if (rawLevel >= prev) {
                    (prev * 0.25f + rawLevel * 0.75f).coerceIn(0.05f, 1.0f)
                } else {
                    (prev - gravityDecay).coerceAtLeast(rawLevel).coerceIn(0.05f, 1.0f)
                }
            }
            return out
        }
    }
}
