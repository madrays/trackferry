package com.trackferry.nativeapp.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import com.trackferry.nativeapp.TrackFerryApp
import com.trackferry.nativeapp.design.DesignTokens.Layout as L
import com.trackferry.nativeapp.design.DesignTokens.TypeSize as T
import com.trackferry.nativeapp.design.LocalPalette
import com.trackferry.nativeapp.design.TfSwitch
import com.trackferry.nativeapp.network.AdminApiHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.json.JSONArray

internal fun sourceReport(root: JSONObject?, kind: String): JSONObject? {
    val lib = root?.optJSONObject("library") ?: return null
    val raw = (if (lib.optBoolean("running")) lib.optJSONObject("progress") else null) ?: lib.optJSONObject("last") ?: return null
    if (raw.optString("source") == kind || raw.optString("source").isBlank()) return raw
    if (raw.optString("source") == "many" && kind == "files") {
        val counts = JSONObject(raw.optJSONObject("skipped_by")?.toString() ?: "{}")
        val parts = raw.optJSONArray("parts")
        for (i in 0 until (parts?.length() ?: 0)) {
            val other = parts?.optJSONObject(i)?.optJSONObject("skipped_by") ?: continue
            for (reason in other.keys()) counts.put(reason, (counts.optInt(reason) - other.optInt(reason)).coerceAtLeast(0))
        }
        return JSONObject().put("diagnosis", raw.optJSONObject("diagnosis")).put("roots", raw.optJSONArray("roots")).put("skipped_by", counts)
    }
    val parts = raw.optJSONArray("parts") ?: return null
    return (0 until parts.length()).firstNotNullOfOrNull { i -> parts.optJSONObject(i)?.takeIf { it.optString("source") == kind } }
}

internal fun rootCount(root: JSONObject?, name: String): Int? {
    val roots = sourceReport(root, "files")?.optJSONArray("roots") ?: return null
    return (0 until roots.length()).firstNotNullOfOrNull { index ->
        roots.optJSONObject(index)?.takeIf { it.optString("name") == name && it.has("tracks") }?.optInt("tracks")
    }
}

internal fun scanRootDetails(r: JSONObject): List<String> {
    val encrypted = r.optInt("encrypted_wma")
    return listOfNotNull(
        r.optInt("tracks").takeIf { r.has("tracks") }?.let { "$it 首" },
        r.optInt("unreadable").takeIf { it > 0 }?.let { "$it 个读不到" },
        encrypted.takeIf { it > 0 }?.let { "$it 个 WMA 文件已加密，无法播放" },
        (r.optInt("damaged") - encrypted).takeIf { it > 0 }?.let { "$it 个损坏" },
        r.optString("error").takeIf { it.isNotBlank() },
    )
}

@Composable
internal fun LibraryScanInfo(root: JSONObject?, kind: String) {
    val p = LocalPalette.current
    val lib = root?.optJSONObject("library") ?: return
    val row = sourceReport(root, kind)
    val running = lib.optBoolean("running")
    val roots = row?.optJSONArray("roots")
    val total = if (root.optJSONObject("use")?.optJSONArray("order")?.length()?.let { it > 1 } == true) {
        roots?.let { (0 until it.length()).sumOf { index -> it.optJSONObject(index)?.optInt("tracks") ?: 0 } }
    } else if (running) lib.optInt("seen") else lib.optInt("tracks").takeIf { lib.has("tracks") }
    val whenMs = row?.optLong("finished_ms") ?: 0L
    Text(listOfNotNull(total?.let { if (running) "$it 首已读" else "$it 首歌" },
        lib.optInt("artists").takeIf { lib.has("artists") }?.let { "$it 位歌手" },
        whenMs.takeIf { !running && it > 0 }?.let { "${com.trackferry.nativeapp.core.agoText(it)}同步" },
        row?.optInt("added")?.takeIf { !running && it > 0 }?.let { "新读到 $it 首" },
    ).joinToString(" · "), color = p.ink2, fontSize = T.caption)
    if (roots != null && kind in listOf("feiniu", "files")) for (i in 0 until roots.length()) {
        val r = roots.optJSONObject(i) ?: continue
        SettingKeyValueRow(r.optString("name").ifBlank { "根目录" }, scanRootDetails(r).joinToString(" · "))
    }
    row?.optString("error")?.takeIf(String::isNotBlank)?.let { Text(it, color = p.bad) }
    if (running) return
    DiagnosisLink(row?.optJSONObject("diagnosis")?.toString())
    val skipped = row?.optJSONObject("skipped_by") ?: return
    val reasons = skipped.keys().asSequence().filter { skipped.optInt(it) > 0 }.toList()
    if (reasons.isEmpty()) return
    var expanded by remember(kind, whenMs) { mutableStateOf(false) }
    val count = reasons.sumOf { skipped.optInt(it) }
    PwaButton(if (expanded) "收起未收录原因" else "查看未收录的 $count 首", small = true, onClick = { expanded = !expanded })
    if (!expanded) return
    for (why in reasons) {
        val examples = row.optJSONObject("skipped_some")?.optJSONArray(why)
        val reason = when (why) {
            "cue" -> "上次同步时未收录的分轨"
            "format" -> "暂时无法识别这种音频格式"
            "dts" -> "上次同步时未收录的 DTS 歌曲"
            "broken" -> "来源缺少曲目信息"
            else -> why
        }
        Text("${skipped.optInt(why)} 首 · $reason" + if (examples == null) "" else "，例如 " + (0 until examples.length()).joinToString("、") { examples.optString(it) }, color = p.ink2, fontSize = T.caption)
    }
}

@Composable
internal fun MusicMainFolder(root: JSONObject?, state: MusicFolderState,
    request: suspend (String, String, JSONObject?) -> JSONObject, saved: (JSONObject) -> Unit) {
    val p = LocalPalette.current
    val scope = rememberCoroutineScope()
    var edit by remember { mutableStateOf(false) }
    var path by remember(state.main) { mutableStateOf(state.main) }
    var move by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val folder = root?.optJSONObject("folder")
    if (folder?.optBoolean("readable") == true && !folder.optBoolean("read_only", true)) {
        Text(if (state.packaged) "当前为可写权限，不需要转存时建议在飞牛授权目录改为只读。" else "挂载成了可写，建议在挂载路径末尾加上 :ro。", color = p.ink2)
    }
    LibraryScanInfo(root, "files")
    fun save(dir: String) {
        if (busy) return
        busy = true
        scope.launch {
            playbackResult {
                val res = request("PUT", "/api/library/folder/dir", JSONObject().put("dir", dir).put("move", move && dir.isNotBlank()))
                val loaded = request("GET", "/api/library", null)
                saved(loaded)
                move = false
                val checked = res.optJSONObject("folder")
                note = when {
                    dir.isEmpty() -> if (state.packaged) "已恢复应用设置路径" else "已清空自定义路径"
                    checked?.optBoolean("readable") == true -> "路径检测通过"
                    else -> "目录不可用，请检查挂载和读取权限"
                }
            }.onFailure { note = it.message ?: "保存失败" }
            busy = false
        }
    }
    PwaButton("更换主文件夹", small = true, onClick = { edit = !edit })
    if (edit) {
        SubAddressField("主文件夹路径", path) { if (!busy) { path = it; note = "" } }
        if (state.main.isNotBlank()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("原曲库整体搬迁，沿用收藏、文件夹规则和进度。仅在歌曲与相对路径都没变时勾选。", color = p.ink2, fontSize = T.caption, modifier = Modifier.weight(1f))
                TfSwitch(move, { move = it }, enabled = !busy)
            }
        }
        PwaButton(if (busy) "正在检测…" else "保存并检测", enabled = !busy && path.isNotBlank(), onClick = { save(path.trim()) })
        if (root?.optString("folder_configured_dir")?.isNotBlank() == true) PwaButton(if (state.packaged) "恢复应用设置路径" else "清空", enabled = !busy, onClick = { save("") })
        Text(if (state.packaged) "在飞牛应用中心的应用设置里添加授权目录，设为只读，再选择音乐文件夹。" else "在 compose.yaml 的 volumes 添加 /你的路径:/music:ro，执行 docker compose up -d。网盘目录用 :ro,rslave。", color = p.ink2, fontSize = T.caption)
        if (note.isNotEmpty()) Text(note, color = p.ink)
    }
}
