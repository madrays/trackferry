package com.trackferry.nativeapp.data

import org.json.JSONObject

internal data class SpeakerTimer(
    val state: String, val serverNow: Long, val deadline: Long, val revision: String, val message: String = "",
    val sampledAt: Long = 0,
) {
    val running get() = state == "active" || state == "stopping"

    fun remaining(now: Long): Long = if (state == "active") {
        ((deadline - serverNow).coerceAtLeast(0) - (now - sampledAt).coerceAtLeast(0)).coerceAtLeast(0)
    } else 0

    fun writable(now: Long) = state != "stopping" && (state != "active" || remaining(now) > 0)

    companion object {
        fun parse(json: JSONObject): SpeakerTimer {
            fun millis(key: String) = when (val value = json.opt(key)) {
                is Long -> value
                is Int -> value.toLong()
                else -> error("缺少定时时间")
            }
            val state = json.opt("state") as? String ?: error("缺少定时状态")
            val revision = json.opt("revision") as? String ?: error("缺少定时版本")
            val now = millis("server_now_ms")
            val end = millis("deadline_ms")
            check(state in listOf("idle", "active", "stopping", "failed") && revision.isNotBlank())
            check(now > 0 && (if (state == "idle") end == 0L && revision == "0" else end > 0 && revision != "0"))
            check(!json.has("message") || json.opt("message") is String)
            return SpeakerTimer(state, now, end, revision, (json.opt("message") as? String).orEmpty().take(120))
        }
    }
}

internal class SpeakerTimerWriteFailed : IllegalStateException("服务端报告定时写入失败")
