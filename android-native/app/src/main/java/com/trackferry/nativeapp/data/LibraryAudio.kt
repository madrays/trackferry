package com.trackferry.nativeapp.data

import com.trackferry.audio.LocalFormats
import com.trackferry.nativeapp.model.Track
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType
import okhttp3.Response

// 同步和换版本的规格以格式开头。飞牛 CUE 分轨仍按服务端给的 MP3 播放。
internal val Track.isLibraryWma: Boolean
    get() = qualityLabel.trim().substringBefore(' ').equals("wma", ignoreCase = true) && libraryNumber() != null

/** 本机播放、下一首和离线副本共用的请求。原件导出不经过这里。 */
internal data class LibraryAudio(
    val quality: String, val codec: String = "", val wmaMp3: Boolean = false, val originals: String = "",
    val wmaOriginal: Boolean = false,
) {
    val cacheQuality get() = when {
        this == Compatible -> COMPATIBLE
        wmaMp3 -> WMA_MP3_CACHE
        originals.isNotEmpty() -> "$quality-$originals"
        else -> quality
    }

    fun url(raw: String): HttpUrl = raw.toHttpUrl().newBuilder().apply {
        setQueryParameter("quality", quality)
        if (codec.isNotEmpty()) setQueryParameter("codec", codec)
        if (wmaMp3) setQueryParameter("wma", "mp3")
        if (wmaOriginal) setQueryParameter("wma", "original")
        removeAllQueryParameters("originals")
        if (originals.isNotEmpty()) addQueryParameter("originals", originals)
    }.build()

    companion object {
        // Only the declared format of this track participates in its URL and cache key.
        // TV has no per-item format, so it sends the full list from the same capabilities.
        private val variants by lazy {
            LocalFormats.supported.associateWith { LibraryAudio("original", originals = it) }
        }
        val originalKeys by lazy { variants.values.mapTo(linkedSetOf()) { it.cacheQuality } }

        fun select(quality: String, format: String, wma: Boolean): LibraryAudio {
            if (wma) return if (quality == "original" && LocalFormats.available)
                LibraryAudio(quality, wmaOriginal = true) else WmaMp3
            if (quality == "original") variants[format.lowercase()]?.let { return it }
            return LibraryAudio(quality)
        }

        // 无扩展库的设备以及指定低码率时仍沿用兼容副本。
        val Compatible = LibraryAudio("original", wmaMp3 = true)
        val WmaMp3 = LibraryAudio("320", "mp3", wmaMp3 = true)
        const val WMA_MP3_CACHE = "wma-mp3"
        const val COMPATIBLE = "compatible"

        fun playbackVariant(parts: List<String>): String? = when {
            "wma=mp3" in parts -> WMA_MP3_CACHE
            "quality=original" in parts -> parts.firstNotNullOfOrNull { part ->
                if (part.startsWith("originals=")) variants[part.substringAfter('=')]?.cacheQuality else null
            }
            else -> null
        }

        fun tier(key: String) = if (key in originalKeys) "original" else key
    }
}

// 断线后的重开仍用音质档位，不能把缓存键当作服务端的 quality。
internal fun LibraryAudio?.playbackQuality(requested: String, entry: AudioCacheEntry?): String =
    if (entry == null || this?.wmaMp3 == true || entry.quality == LibraryAudio.WMA_MP3_CACHE) requested else LibraryAudio.tier(entry.quality)

internal fun MediaType?.acceptsPlaybackCopy(wmaMp3: Boolean, original: Boolean = false): Boolean {
    if (wmaMp3) return this != null && type == "audio" && (subtype == "mpeg" || subtype == "mp3")
    if (original && LocalFormats.available && this?.type == "audio" && subtype == "x-ms-wma") return true
    return this == null || subtype != "x-ms-wma" && subtype != "wma" && subtype != "x-ms-asf"
}


// A fallback can finish this playback, but cannot satisfy an original
// download or preload. Older servers may only identify it by Content-Type.
internal fun Response.dtsFallback(): Boolean {
    if (header("X-TrackFerry-DTS-Fallback") == "1") return true
    val format = request.url.queryParameter("originals")
    if (format != "dts" && format != "dts-wav") return false
    val type = body?.contentType()
    return type?.type == "audio" && (type.subtype == "mpeg" || type.subtype == "mp3")
}

// 旧服务端可能以成功状态交回兼容 MP3。断点拼接完再验文件头，不能只看扩展名或 MIME。
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal fun java.io.File.verifyOriginal(format: String) {
    val header = ByteArray(65536)
    val count = java.io.RandomAccessFile(this, "r").use { input ->
        val length = input.length()
        val tag = ByteArray(10)
        if (length >= tag.size) input.readFully(tag)
        val offset = if (String(tag, 0, 3) == "ID3") {
            var size = 0L
            for (i in 6..9) size = size * 128 + (tag[i].toInt() and 127)
            if (tag[3].toInt() == 4 && tag[5].toInt() and 0x10 != 0) size += 10
            tag.size + size
        } else 0L
        if (offset > length) throw java.io.IOException("原文件标签不完整")
        input.seek(offset)
        val bytes = minOf(length - offset, header.size.toLong()).toInt()
        input.readFully(header, 0, bytes)
        bytes
    }
    val magic = String(header, 0, 4, Charsets.ISO_8859_1)
    val bits = java.nio.ByteBuffer.wrap(header).int
    val mp4 = String(header, 4, 4) == "ftyp"
    val match = count >= 4 && when (format) {
        "flac" -> magic == "fLaC"
        "mp3" -> androidx.media3.extractor.MpegAudioUtil.getFrameSize(bits) > 0
        "wav", "wave" -> LocalFormats.wave(header)
        "ogg", "opus", "oga" -> magic == "OggS"
        "m4a", "mp4", "alac" -> mp4
        "aac" -> mp4 || bits ushr 20 == 0xfff && (bits ushr 17 and 3) == 0
        "wma" -> bits == 0x3026b275 && LocalFormats.accepts(header, count)
        "dts-wav" -> LocalFormats.wave(header) && LocalFormats.accepts(header, count)
        in LocalFormats.supported -> LocalFormats.accepts(header, count)
        else -> false
    }
    if (!match) throw java.io.IOException("未能确认原文件格式，请按当前音质下载")
}
