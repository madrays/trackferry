package com.trackferry.nativeapp.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import com.trackferry.nativeapp.TrackFerryApp
import com.trackferry.nativeapp.data.NetworkRepository
import com.trackferry.nativeapp.design.spec
import com.trackferry.nativeapp.model.PlaybackNotice
import com.trackferry.nativeapp.model.Track
import com.trackferry.nativeapp.network.AdminApiException
import com.trackferry.nativeapp.network.AdminApiHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

internal val LocalTransfers = staticCompositionLocalOf<AcquireTransfers?> { null }

// 与列表会话同寿命，切页、收起弹层不会撤掉已确认的提交。
internal class AcquireTransfers(
    val app: TrackFerryApp, val session: NetworkRepository.ListSession, val settings: () -> Unit,
) {
    var busy by mutableStateOf(false)
    var revision by mutableIntStateOf(0)
    var selected by mutableStateOf<AcquireBatch?>(null)
    var recent by mutableStateOf<List<AcquireBatch>>(emptyList())
    var watching by mutableStateOf<AcquireBatch?>(null)

    fun overview(json: JSONObject) {
        if (session.current() && json.optBoolean("batch_supported")) recent = json.recentBatches()
    }

    fun show(batch: AcquireBatch, text: String) {
        app.playbackStore.showSuccess(text, PlaybackNotice.Action("看进度") {
            if (session.current()) selected = batch
        })
    }

    fun submit(name: String, source: String?, plan: AcquirePlan) {
        if (busy || !session.current()) return
        busy = true
        app.writeScope.launch {
            try {
                val post = session.acquireWriter()
                val parts = if (source == null && plan.modern) plan.songs.chunked(2000) else listOf(plan.songs)
                for (part in parts) {
                    val batch = submitAcquire(name, source, plan.copy(songs = part), post)
                    session.checkCurrent()
                    if (batch.issue != null && batch.submitted == 0) error(batch.issue)
                    recent = (listOf(batch) + recent).take(12)
                    watching = batch.takeIf { it.submitted > 0 }
                    val note = batch.issue ?: when {
                        batch.submitted == 0 -> batch.progress
                        batch.id.isEmpty() -> "已确认 ${batch.submitted} 首 ·"
                        else -> "已提交 ${batch.submitted} 首 ·"
                    }
                    show(batch, note)
                    revision++
                }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) {
                if (session.current()) app.playbackStore.setErrorMessage(e.message ?: "请核对转存队列后重试")
            } finally { busy = false }
        }
    }

    suspend fun read(batch: AcquireBatch) = withContext(Dispatchers.Default) {
        if (batch.id.isEmpty()) batch.readLegacy(parseAcquireTasksJson(session.request("GET", "/api/acquire")).orEmpty())
        else session.request("GET", "/api/acquire/batches/${batch.id}").acquireBatch()
    }
}

@Composable
internal fun RecentTransfers() {
    val transfers = LocalTransfers.current ?: return
    for (batch in transfers.recent) {
        val action = if (batch.active) "看进度" else "看结果"
        ListenOption("${batch.name} · ${batch.submitted} 首 · $action", forward = true) { transfers.selected = batch }
    }
}

@Composable
internal fun AcquireProgress(transfers: AcquireTransfers, foreground: Boolean) {
    val selected = transfers.selected
    val target = selected ?: transfers.watching ?: return
    var batch by remember(target) { mutableStateOf(target) }
    var issue by remember(target) { mutableStateOf<String?>(null) }
    var retrying by remember(target) { mutableStateOf(false) }
    var refresh by remember(target) { mutableIntStateOf(0) }
    var song by remember(target) { mutableStateOf<String?>(null) }
    LaunchedEffect(target, selected, foreground, refresh) {
        if (!foreground) return@LaunchedEffect
        if (selected == null) delay(2400)
        var snapshot = target
        do {
            playbackResult { transfers.read(snapshot) }.onSuccess { next ->
                batch = next
                snapshot = next
                issue = null
                if (next.finished && target.sameBatch(transfers.watching)) {
                    transfers.watching = null
                    transfers.revision++
                    transfers.recent = transfers.recent.map { if (target.sameBatch(it)) next else it }
                    if (selected == null && target.issue == null) transfers.show(next, next.progress)
                }
            }.onFailure {
                issue = if (it is AdminApiException && it.statusCode == 404) "进度已失效，请重新核对曲库" else it.message ?: "读取进度失败"
            }
            if (issue != null || !batch.active) break
            delay(2400)
        } while (true)
    }
    if (selected == null) return
    val scope = rememberCoroutineScope()
    AcquireQueueDialog(batch.tasks, song, retrying, issue ?: batch.issue, { song = it },
        onRetry = { id, _ ->
            if (id.isNotEmpty() && !retrying) scope.launch {
                retrying = true
                playbackResult { transfers.session.acquireWriter()("tasks/retry", JSONObject().put("id", id)) }
                    .onSuccess { transfers.revision++; refresh++ }
                    .onFailure { issue = it.message ?: "重试失败" }
                song = null
                retrying = false
            }
        }, onClearFinished = {}, onRefresh = { refresh++ }, onDismiss = { transfers.selected = null }, batch = batch)
}

internal suspend fun submitSingle(session: NetworkRepository.ListSession, song: AcquireSong): JSONObject {
    val body = JSONObject().put("songs", JSONArray().put(song.json()))
    return session.acquireWriter()("tasks", body).getJSONArray("tasks").getJSONObject(0)
}

internal fun TrackFerryApp.singleReceipt(title: String, task: JSONObject, transfers: AcquireTransfers?): Boolean {
    val (ok, message) = acquireSubmission(title, task)
    val receipt = parseAcquireTasksJson(JSONObject().put("tasks", JSONArray().put(task))).orEmpty()
    if (!ok) playbackStore.setErrorMessage(message)
    else if (transfers != null && task.optString("id").isNotBlank() && receipt.first().isActive) {
        transfers.show(AcquireBatch("", title, 1, message, false, receipt), "$message ·")
    } else playbackStore.showSuccess(message)
    return ok
}

@Composable
internal fun CollectionMore(id: String, name: String, all: List<AcquireSong>, filtered: List<AcquireSong>? = null, complete: Boolean = true) {
    val app = LocalContext.current.applicationContext as? TrackFerryApp ?: return
    val session = LocalListSession.current ?: return
    val transfers = LocalTransfers.current
    if (all.isEmpty() || !AdminApiHelper.rememberIsLive(app)) return
    fun range(entire: Boolean) = when {
        filtered != null && !entire -> if (complete) "筛选结果" else "本页筛选结果"
        !complete -> "本页"
        id.startsWith("chart:") -> "全榜"
        else -> ""
    }
    if (transfers == null) {
        DownloadCollection(remember(all, filtered) { collectionDownloads(filtered ?: all) }, range = range(false))
        return
    }
    var open by remember(session, id) { mutableStateOf(false) }
    var download by remember(session, id) { mutableStateOf<Pair<String, List<Track>>?>(null) }
    PwaButton("更多", { open = true }, PwaBtnKind.Quiet, small = true)
    if (open) {
        var entire by remember { mutableStateOf(false) }
        val rows = if (entire) all else filtered ?: all
        val source = if (complete && (filtered == null || entire)) id else null
        var overview by remember { mutableStateOf<JSONObject?>(null) }
        var error by remember { mutableStateOf<String?>(null) }
        var attempt by remember { mutableIntStateOf(0) }
        LaunchedEffect(transfers, attempt) {
            playbackResult { session.request("GET", "/api/acquire") }
                .onSuccess { overview = it; error = null }.onFailure { error = it.message ?: "读取失败" }
        }
        val plan = key(rows, overview) {
            produceState<AcquirePlan?>(null) {
                value = withContext(Dispatchers.Default) { planAcquire(rows, overview ?: JSONObject()) }
            }.value
        }
        UpdateDialog(name, { open = false }) {
            if (filtered != null) {
                val scope = if (!complete) "本页" else when (id.substringBefore(':')) {
                    "chart" -> "全榜"
                    "album" -> "整张专辑"
                    "artist" -> "全部歌曲"
                    else -> "整张歌单"
                }
                val options = listOf("筛选结果 · ${filtered.size}", "$scope · ${all.size}")
                SegmentedRow(options, options[if (entire) 1 else 0]) { entire = it == options.last() }
            }
            if (plan == null) PlaybackSpinner() else {
                val allowed = overview != null
                if (!allowed) {
                    if (error == null) PlaybackSpinner() else ListenOption("$error · 重试") { attempt++ }
                }
                CollectionActions(plan, allowed, transfers.busy, complete = complete,
                    onAcquire = { open = false; transfers.submit(name, source, plan) },
                    onSettings = { open = false; transfers.settings() },
                    onDownload = { open = false; download = range(entire) to plan.downloads })
            }
        }
    }
    download?.let { (label, songs) ->
        DownloadConfirmation(songs.size, { download = null }, { songs }, range = label) { app.saveOffline(it, session) }
    }
}

@Composable
internal fun CollectionActions(plan: AcquirePlan, allow: Boolean, busy: Boolean,
    onAcquire: () -> Unit, onSettings: () -> Unit, onDownload: () -> Unit, complete: Boolean = true) {
    var confirm by remember(plan) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().spec("acquire.actions")) {
        if (allow) when {
            plan.songs.isEmpty() -> QueueNote(if (complete) plan.skipped.ifBlank { "没有可提交的歌曲" } else "本页没有可提交的歌曲")
            !plan.ready -> ListenOption("设置转存", forward = true, action = onSettings)
            else -> ListenOption(if (busy) "提交中…" else acquireLabel(plan), enabled = !busy, tag = "acquire.library",
                forward = true) { confirm = true }
        }
        ListenOption("下载到本机（${plan.downloads.size} 首）", enabled = plan.downloads.isNotEmpty(),
            tag = "acquire.device", forward = plan.downloads.isNotEmpty(), action = onDownload)
    }
    if (confirm) AcquireConfirmation(plan, { confirm = false }, onAcquire)
}

private fun acquireLabel(plan: AcquirePlan) = "转存到曲库（${plan.songs.size} 首）"

@Composable
internal fun AcquireConfirmation(plan: AcquirePlan, close: () -> Unit, submit: () -> Unit) {
    UpdateDialog("转存到曲库", close) {
        val n = plan.songs.size
        QueueNote(if (plan.upgrade) "$n 首存进家庭曲库，可能升级无损" else "$n 首将存进家庭曲库，全家都能听")
        PwaButton(acquireLabel(plan), { close(); submit() }, PwaBtnKind.Primary)
    }
}
