package com.trackferry

import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.fail

/** 只读测试目录，实际入口由各端从页面和设置目录采集。 */
internal class FeatureCatalog(private val platform: String, library: String, local: String, server: String) {
    private val data = JSONObject(File("../../design/features.json").readText())
    private val entries = data.getJSONArray("features").let { list ->
        (0 until list.length()).map { list.getJSONObject(it) }.associateBy { it.getString("id") }
    }
    private val terms = mapOf("library" to library, "local" to local, "server" to server)
    val settings = entries.filterValues { it.getString("surface") == "settings" }.keys

    init {
        terms.forEach { (key, value) -> assertEquals(key, data.getJSONObject("terms").getString(key), value) }
        val actions = setOf("song.acquire", "song.download", "queue.download", "server.cache", "player.mv")
        assertEquals("$platform 漏测入口", actions, entries.keys - settings)
    }

    fun check(id: String, count: Int, title: String? = null, oldTitle: String? = null) {
        val item = entries.getValue(id)
        val where = "$platform ${item.getString("when")} $id"
        val required = item.getJSONArray("required").let { list -> (0 until list.length()).any { list.getString(it) == platform } }
        val gap = item.optJSONObject("gap")?.has(platform) == true
        val term = terms[item.optString("term")]
        if (gap && count > 0 && title == term) fail("$where 已补齐，请移入 required")
        // 只有名称尚未统一的旧入口也不能消失或改成另一种去向。
        val legacy = gap && oldTitle != null
        assertEquals(where, if (required || legacy) 1 else 0, count)
        if (count > 0) assertEquals(where, if (legacy) oldTitle else term, title)
    }
}
