package com.trackferry.audio

import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import org.json.JSONObject

/** A per-song refusal is final. Only a structured response from the audio API is user-facing. */
@androidx.annotation.OptIn(UnstableApi::class)
internal fun Throwable?.noAudioReason(): String? {
    val response = generateSequence(this) { it.cause }
        .filterIsInstance<HttpDataSource.InvalidResponseCodeException>().firstOrNull() ?: return null
    if (response.responseCode != 502 || response.responseBody.size > 8192) return null
    val body = runCatching { JSONObject(response.responseBody.decodeToString()) }.getOrNull() ?: return null
    if (body.optString("error") != "no_audio") return null
    return (body.opt("message") as? String)?.trim()
        ?.takeIf { it.isNotEmpty() && it.length <= 300 && it.none(Char::isISOControl) } ?: "这首歌暂时无法转换"
}
