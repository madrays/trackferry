package com.trackferry.nativeapp.data

import com.trackferry.nativeapp.model.Track
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType

// 同步和换版本的规格以格式开头。已切成单曲的 CUE、DTS 仍按服务端给的 MP3 播放。
internal val Track.isLibraryWma: Boolean
    get() = qualityLabel.trim().substringBefore(' ').equals("wma", ignoreCase = true) && libraryNumber() != null

/** 本机播放、下一首和离线副本共用的请求。原件导出不经过这里。 */
internal data class LibraryAudio(val quality: String, val codec: String = "", val wmaMp3: Boolean = false) {
    val cacheQuality get() = if (wmaMp3) WMA_MP3_CACHE else quality

    fun url(raw: String): HttpUrl = raw.toHttpUrl().newBuilder().apply {
        setQueryParameter("quality", quality)
        if (codec.isNotEmpty()) setQueryParameter("codec", codec)
        if (wmaMp3) setQueryParameter("wma", "mp3")
        // Media3 has an Ogg Opus extractor. Offline and preload use this same URL.
        if (quality == "original" && !wmaMp3) setQueryParameter("originals", "opus")
    }.build()

    companion object {
        // Media3 默认提取器不解封装 ASF，系统能解 WMA 也不代表这条播放链能读原件。
        val WmaMp3 = LibraryAudio("320", "mp3", wmaMp3 = true)
        const val WMA_MP3_CACHE = "wma-mp3"
    }
}

internal fun MediaType?.acceptsPlaybackCopy(wmaMp3: Boolean): Boolean {
    if (wmaMp3) return this != null && type == "audio" && (subtype == "mpeg" || subtype == "mp3")
    // 旧歌单可能没有规格。即使没认出 WMA，也不能把原件登记成可播下载。
    return this == null || subtype != "x-ms-wma" && subtype != "wma" && subtype != "x-ms-asf"
}
