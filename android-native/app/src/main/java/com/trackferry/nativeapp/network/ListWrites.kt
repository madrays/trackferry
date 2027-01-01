package com.trackferry.nativeapp.network

import org.json.JSONObject

internal data class WriteTarget(
    val id: String, val name: String, val status: String, val message: String = "",
    val added: Int = 0, val queued: Int = 0, val unchanged: Int = 0, val failed: Int = 0,
) {
    val retryable get() = status == "failed" || status == "unconfirmed" || failed > 0
    val incomplete get() = retryable || status == "skipped"
    val detail get() = message.ifBlank {
        when (status) {
            "changed" -> "已更新"
            "queued" -> "正在转存到曲库，完成后自动同步"
            else -> "没变化"
        }
    }
}

internal data class WriteResults(val targets: List<WriteTarget>) {
    val incomplete get() = targets.any { it.incomplete }
    /** 界面已经离开时，用一句话说清哪几处没成功。 */
    val problems get() = targets.filter { it.incomplete }.joinToString("；") { "${it.name}：${it.detail}" }
    val failedIds get() = targets.filter { it.retryable }.map { it.id }

    fun withRetry(retry: WriteResults, ids: List<String> = failedIds): WriteResults {
        val byId = retry.targets.associateBy { it.id }
        check(byId.keys == ids.toSet() && ids.all { id -> targets.any { it.id == id && it.incomplete } }) { "未收到全部重试结果，请刷新后核对" }
        return WriteResults(targets.map { byId[it.id] ?: it })
    }

    companion object {
        // 歌单可以逐张重试。回包漏掉一张时，其余已确认的目标不能跟着重写。
        fun playlists(root: JSONObject, ids: List<String>): WriteResults {
            val array = root.optJSONArray("targets")
            val grouped = (0 until (array?.length() ?: 0)).mapNotNull { array?.optJSONObject(it) }.groupBy { it.optString("id") }
            return WriteResults(ids.map { id ->
                grouped[id]?.singleOrNull()?.let(::target) ?: WriteTarget(id, "", "unconfirmed", "未收到有效的写入结果")
            })
        }

        private fun target(t: JSONObject): WriteTarget? {
            val id = t.optString("id")
            val status = t.optString("status")
            if (id.isBlank() || status !in setOf("changed", "unchanged", "queued", "failed", "skipped")) return null
            return WriteTarget(id, t.optString("name").ifBlank { id }, status, t.optString("message"),
                t.optInt("added"), t.optInt("queued"), t.optInt("unchanged"), t.optInt("failed"))
        }

        fun parse(root: JSONObject, ids: List<String> = emptyList()): WriteResults {
            val array = root.optJSONArray("targets") ?: error("未收到写入结果，请刷新后核对")
            val targets = List(array.length()) { index ->
                checkNotNull(target(array.getJSONObject(index))) { "未收到有效的写入结果，请刷新后核对" }
            }
            val received = targets.map { it.id }.toSet()
            check(received.isNotEmpty() && received.size == targets.size && (ids.isEmpty() || received == ids.toSet())) {
                "未收到全部写入结果，请刷新后核对"
            }
            return WriteResults(targets)
        }
    }
}

internal data class FavoriteState(val favorite: Boolean, val locations: List<Pair<String, String>>) {
    val needsChoice get() = locations.size > 1
}

internal data class FavoriteWrite(val favorite: Boolean, val results: WriteResults)
