package com.trackferry.nativeapp.player

import androidx.media3.common.Metadata
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.metadata.flac.VorbisComment
import androidx.media3.extractor.metadata.id3.InternalFrame
import androidx.media3.extractor.metadata.id3.TextInformationFrame
import com.trackferry.nativeapp.network.SongTech
import java.nio.ByteBuffer
import kotlin.math.pow
import kotlin.math.roundToInt

/** 按解码器实际打开的文件取标签，转码、换版和提前解码下一首都不沿用上一首的增益。 */
@androidx.annotation.OptIn(UnstableApi::class)
@Suppress("DEPRECATION")
internal fun replayGain(metadata: Metadata?): Float? {
    if (metadata == null) return null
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
    return SongTech(replayGainDb = tags["TRACK_GAIN"], replayPeak = tags["TRACK_PEAK"],
        replayAlbumGainDb = tags["ALBUM_GAIN"], replayAlbumPeak = tags["ALBUM_PEAK"]).replayLevel()
}

internal fun SongTech.replayLevel(): Float? {
    val db = replayGainDb ?: replayAlbumGainDb ?: return null
    val peak = (if (replayGainDb == null) replayAlbumPeak else replayPeak) ?: return null
    if (!db.isFinite() || kotlin.math.abs(db) > 100f || !peak.isFinite() || peak <= 0f) return null
    return minOf(4f, 10f.pow(db / 20f), 0.98f / peak)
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
