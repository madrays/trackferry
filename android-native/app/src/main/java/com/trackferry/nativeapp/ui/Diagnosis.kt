package com.trackferry.nativeapp.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import com.trackferry.nativeapp.TrackFerryApp
import com.trackferry.nativeapp.design.DesignTokens.Layout as L
import com.trackferry.nativeapp.design.DesignTokens.TypeSize as T
import com.trackferry.nativeapp.design.LocalPalette
import com.trackferry.nativeapp.design.spec
import androidx.compose.ui.text.TextStyle
import com.trackferry.nativeapp.network.AdminApiHelper
import kotlinx.coroutines.launch
import org.json.JSONObject

internal val LocalDiagnosisGo = compositionLocalOf<(String) -> Unit> { {} }

@Composable
internal fun DiagnosisLink(raw: String?, device: String = "", id: Long = 0, refreshed: () -> Unit = {}) {
    if (raw == null) return
    var open by remember(id) { mutableStateOf(false) }
    val report = remember(raw) { JSONObject(raw) }
    PwaButton("查看诊断 · ${report.optString("code")} ›", small = true, onClick = { open = true })
    if (open) DiagnosisSheet(report, device, id, refreshed) { open = false }
}

@Composable
internal fun DiagnosisSheet(report: JSONObject, device: String = "", id: Long = 0, refreshed: () -> Unit = {}, close: () -> Unit) {
    val context = LocalContext.current
    val app = context.applicationContext as? TrackFerryApp
    val go = LocalDiagnosisGo.current
    val p = LocalPalette.current
    val scope = rememberCoroutineScope()
    var current by remember { mutableStateOf(report) }
    var busy by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf("") }
    SubPageGlassDialogSheet("诊断现场 · ${report.optString("code")}", onDismiss = close) {
        val check = current.optJSONObject("check")
        listOfNotNull(check, current).forEachIndexed { index, d ->
            if (check != null) Text((if (index == 0) "复测" else "原记录") + " · " + d.optString("code"), color = p.stone)
            val title = TextStyle(fontWeight = FontWeight.SemiBold, fontSize = T.bodyLarge, lineHeight = T.bodyLargeLineHeight)
            Text(d.optString("reason"), modifier = Modifier.spec("diagnosis.reason", font = title), color = p.ink, style = title)
            Text(d.optString("advice"), color = p.ink2, fontSize = T.caption)
            if (index == 0) {
                val action = d.optString("action")
                val test = action in listOf("tone", "mp3", "probe")
                Row(horizontalArrangement = Arrangement.spacedBy(L.spaceSmDp)) {
                    if (action.isNotBlank() && (!test || check == null && id > 0)) PwaButton(if (busy) "正在验证…" else d.optString("button"), small = true, kind = PwaBtnKind.Primary, enabled = !busy, onClick = {
                        val path = when (action) {
                            "cast" -> "/api/cast/scan"
                            "scan" -> "/api/library/scan"
                            else -> if (test) "/api/devices/${Uri.encode(device)}/takeover-test" else null
                        }
                        if (path == null) { close(); go(action) } else scope.launch {
                            busy = true
                            val body = if (test) JSONObject().put("source", "check").put("action", action).put("run_id", id) else null
                            AdminApiHelper.requestJson(app, "POST", path, body).onSuccess {
                                if (test) { current = it; note = ""; if (action == "mp3") refreshed() }
                                else note = if (action == "cast") "已开始搜索设备" else "已请求同步曲库"
                            }.onFailure { note = it.message.orEmpty() }
                            busy = false
                        }
                    })
                    PwaButton("复制诊断信息", small = true, onClick = {
                        (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("TrackFerry", current.optString("copy")))
                        note = "已复制脱敏现场"
                    })
                }
                if (note.isNotEmpty()) Text(note, color = p.ink2, fontSize = T.caption)
            }
            Text("判断依据  " + d.optString("evidence"), color = p.ink, fontSize = T.caption)
            d.optJSONArray("fields")?.let { a ->
                (0 until a.length()).chunked(2).forEach { pair ->
                    Row(Modifier.fillMaxWidth().padding(vertical = L.spaceXsDp), horizontalArrangement = Arrangement.spacedBy(L.spaceMdDp)) {
                        pair.forEach { i -> a.optJSONArray(i)?.let { f ->
                            Text("${f.optString(0)}  ${f.optString(1)}", Modifier.weight(1f), color = if (f.optString(0) == d.optString("related")) p.stone else p.ink2, fontSize = T.caption)
                        } }
                    }
                }
            }
            d.optJSONArray("timeline")?.let { a ->
                Text("时间线 · 与上一步的间隔", color = p.ink, fontSize = T.caption)
                val style = TextStyle(fontSize = T.micro, lineHeight = T.microLineHeight)
                Text((0 until a.length()).joinToString("\n") { a.optString(it) }, modifier = Modifier.spec("diagnosis.timeline", font = style), color = p.ink2, style = style)
            }
        }
    }
}
