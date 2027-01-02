package com.trackferry.nativeapp.player

import androidx.media3.common.Metadata
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.metadata.flac.VorbisComment
import androidx.media3.extractor.metadata.id3.InternalFrame
import androidx.media3.extractor.metadata.id3.TextInformationFrame
import java.nio.ByteBuffer
import kotlin.math.pow
import kotlin.math.roundToInt

/** 按解码器实际打开的文件取标签，转码、换版和提前解码下一首都不沿用上一首的增益。 */
@androidx.annotation.OptIn(UnstableApi::class)
@Suppress("DEPRECATION")
internal fun replayGain(metadata: Metadata?): Float {
    if (metadata == null) return 1f
    val tags = mutableMapOf<String, Float>()
    for (i in 0 until metadata.length()) {
        val (name, raw) = when (val entry = metadata[i]) {
            is VorbisComment -> entry.key to entry.value
            is TextInformationFrame -> if (entry.id == "TXXX") entry.description to entry.values.firstOrNull() else continue
            is InternalFrame -> entry.description to entry.text
            else -> continue
        }
        val key = name?.uppercase()?.removePrefix("REPLAYGAIN_") ?: continue
        if (!name.startsWith("REPLAYGAIN_", true)) continue
        val value = raw?.trim()?.lowercase()?.removeSuffix("db")?.trim()?.toFloatOrNull() ?: continue
        if (value.isFinite() && (if (key.endsWith("_PEAK")) value > 0 else kotlin.math.abs(value) <= 100)) tags[key] = value
    }
    val db = tags["TRACK_GAIN"] ?: tags["ALBUM_GAIN"] ?: return 1f
    val peak = if ("TRACK_GAIN" in tags) tags["TRACK_PEAK"] else tags["ALBUM_PEAK"] ?: tags["TRACK_PEAK"]
    val factor = 10f.pow(db / 20f).coerceIn(0.05f, 4f)
    return if (peak == null) factor else minOf(factor, 0.98f / peak)
}

internal fun applyReplayGain(pcm: ByteBuffer, gain: Float) {
    if (gain == 1f) return
    var i = pcm.position()
    while (i + 1 < pcm.limit()) {
        val sample = pcm.getShort(i) * gain
        pcm.putShort(i, sample.roundToInt().coerceIn(-32768, 32767).toShort())
        i += 2
    }
}
