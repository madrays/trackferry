package com.trackferry.nativeapp.ui

import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.trackferry.nativeapp.TrackFerryApp
import com.trackferry.nativeapp.data.NetworkRepository
import com.trackferry.nativeapp.data.SpeakerTimer
import com.trackferry.nativeapp.data.SpeakerTimerWriteFailed
import com.trackferry.nativeapp.model.OutputTarget
import com.trackferry.nativeapp.network.AdminApiException
import com.trackferry.nativeapp.player.SleepTarget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal val LocalSpeakerSleep = compositionLocalOf<SpeakerSleep?> { null }

internal class TimerReading(
    val timer: SpeakerTimer? = null, val legacy: Boolean = false,
    val error: String? = null, val saving: Boolean = false, val conflict: Boolean = false,
    val writeError: String? = null,
) {
    fun remaining(now: Long) = timer?.remaining(now) ?: 0L

    fun writable(now: Long) = !saving && error == null && (legacy || timer?.writable(now) == true)
}

/** 同一目标的播放页、详情和弹层共享读数。每次写只采纳按下按钮时看到的版本。 */
internal class SpeakerSleep(
    val id: String, private val scope: CoroutineScope, private val current: () -> Boolean,
    private val request: suspend (Int?, SpeakerTimer?) -> SpeakerTimer?,
    private val reconcilePhone: (SpeakerTimer) -> Unit, private val clock: () -> Long = SystemClock::elapsedRealtime,
) {
    private val gate = LatestWriteGate()
    private var disposed = false
    private var checkedDeadline: String? = null
    var reading by mutableStateOf(TimerReading())
        private set

    // 同一台音箱切走又切回来时，上一轮回包也不能再影响新一轮的手机任务。
    fun dispose() { disposed = true }

    suspend fun read(reopen: Boolean = false) {
        if (disposed || !current() || reading.saving) return
        val previous = reading
        if (reopen) reading = TimerReading()
        exchange(null, null, previous.conflict, previous.writeError.takeUnless { reopen })
    }

    fun write(shown: TimerReading, minutes: Int) {
        val expected = shown.timer ?: return
        if (!canUse(shown) || minutes == 0 && !expected.running) return
        gate.begin() // 已排队的读即使早于写协程返回，也不能覆盖提交中状态。
        reading = TimerReading(expected, saving = true)
        scope.launch { exchange(minutes, expected, false) }
    }

    fun canUse(shown: TimerReading) = !disposed && shown === reading && current() && shown.writable(clock())

    /** 每个到点版本仅提前唤醒一次。服务端还在执行时，回到正常同步间隔。 */
    suspend fun syncNext(shown: TimerReading) {
        if (shown.saving || shown.legacy || shown.timer == null && shown.error == null) return
        val timer = shown.timer
        val left = shown.remaining(clock())
        val due = timer?.state == "active" && timer.revision != checkedDeadline && left <= 12_000L
        delay(if (due) left else 12_000L)
        if (disposed || reading !== shown || !current()) return
        if (due) checkedDeadline = timer?.revision
        read()
    }

    private suspend fun exchange(minutes: Int?, expected: SpeakerTimer?, conflict: Boolean, writeError: String? = null) {
        val stamp = gate.begin()
        fun valid() = !disposed && gate.isCurrent(stamp) && current()
        if (!valid()) return
        try {
            val timer = request(minutes, expected)
            if (!valid()) return
            val sampled = timer?.let { if (it.sampledAt == 0L) it.copy(sampledAt = clock()) else it }
            if (sampled != null) reconcilePhone(sampled)
            reading = TimerReading(sampled, legacy = timer == null, conflict = conflict, writeError = writeError)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!valid()) return
            val http = e as? AdminApiException
            if (minutes != null) {
                val changed = http?.statusCode == 409 && http.errorCode == "revision_conflict"
                val message = when {
                    changed -> null
                    e is SpeakerTimerWriteFailed -> "服务端报告定时写入失败，请核对定时状态"
                    else -> "写入结果未确认，请核对定时状态"
                }
                exchange(null, null, changed, message)
                return
            }
            val message = when (http?.errorCode) {
                "no_device" -> "没有这台音箱"
                "device_off" -> "音箱未接管或未放行"
                "local_only" -> "纯听模式不能控制音箱"
                else -> when {
                    http?.statusCode == 401 || http?.statusCode == 403 -> "当前账号不能控制音箱"
                    e is java.io.IOException -> "读取失败，请检查连接"
                    else -> "无法读取定时，请检查连接和服务端版本"
                }
            }
            reading = TimerReading(error = message, conflict = conflict, writeError = writeError)
        }
    }
}

@Composable
internal fun rememberSpeakerSleep(
    app: TrackFerryApp, output: OutputTarget, owner: NetworkRepository.ListSession, base: String?, allowed: Boolean,
): SpeakerSleep? {
    if (!allowed || !output.speakerTimerAllowed || !app.networkRepository.timerAllowed(output.id)) return null
    val scope = rememberCoroutineScope()
    val listening = app.playbackController.listening
    val sleep = remember(owner, base, output.id) {
        val session = app.networkRepository.SpeakerTimerSession(output.id)
        val partition = listening.partition
        SpeakerSleep(output.id, scope, current = {
            session.current() && owner.current() && listening.partition == partition &&
                app.playbackStore.state.value.outputTargetId == output.id
        }, request = session::request, reconcilePhone = { timer ->
            val phone = listening.sleepPlan.value
            if (phone?.id == output.id && (!phone.afterSong || timer.running)) listening.clearPhoneTimer()
        })
    }
    DisposableEffect(sleep) { onDispose { sleep.dispose() } }
    return sleep
}

@Composable
internal fun SyncSpeakerSleep(sleep: SpeakerSleep?, visible: Boolean, sheet: SheetRoute?, connected: Boolean) {
    if (!visible || sleep == null) return
    LaunchedEffect(sleep, sheet, connected) { sleep.read(reopen = true) }
    val reading = sleep.reading
    LaunchedEffect(sleep, reading) { sleep.syncNext(reading) }
}

@Composable
internal fun SpeakerSleepSummary(name: String, reading: TimerReading) {
    val timer = reading.timer
    val text = when {
        reading.saving -> "正在提交…"
        reading.error != null -> reading.error
        reading.legacy -> "旧版服务端，由手机计时，需保持连接。升级后可由服务端计时。"
        timer == null -> "正在读取…"
        timer.state == "failed" -> timer.message.ifBlank { "定时停止失败" }
        timer.state == "stopping" -> "正在停止…"
        timer.state == "active" -> {
            var left by remember(reading) { mutableStateOf(reading.remaining(SystemClock.elapsedRealtime())) }
            val owner = LocalLifecycleOwner.current
            val active = LocalTabActive.current
            LaunchedEffect(owner, reading, active) {
                if (active) owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                    left = reading.remaining(SystemClock.elapsedRealtime())
                    while (left > 0) {
                        delay(minOf(left, 1_000L))
                        left = reading.remaining(SystemClock.elapsedRealtime())
                    }
                }
            }
            val seconds = left / 1_000L + if (left % 1_000L == 0L) 0 else 1
            if (seconds == 0L) "正在确认停止结果…" else "还剩 ${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')}"
        }
        else -> "未设置定时"
    }
    QueueNote("$name · $text", failed = reading.error != null || timer?.state == "failed")
}

@Composable
internal fun SpeakerSleepOptions(
    name: String, reading: TimerReading, phone: SleepTarget?, hasTrack: Boolean,
    refresh: () -> Unit, write: (Int) -> Unit, onPhone: (Int) -> Unit,
) {
    SpeakerSleepSummary(name, reading)
    if (reading.conflict) QueueNote("定时已变化，请核对后再操作", failed = true)
    reading.writeError?.let { QueueNote(it, failed = true) }
    if (reading.error != null) ListenOption("重新读取", tag = "player.sleep.refresh", action = refresh)
    val timer = reading.timer
    if (timer != null) QueueNote("分钟定时由 TrackFerry 服务端执行，手机关机也有效。")
    if (phone != null) PhoneTimerCancel(phone) { onPhone(0) }
    if (timer == null && !reading.legacy) return
    var enabled by remember(reading) { mutableStateOf(reading.writable(SystemClock.elapsedRealtime())) }
    if (timer?.state == "active" && enabled) LaunchedEffect(reading) {
        delay(reading.remaining(SystemClock.elapsedRealtime()))
        enabled = false
    }
    if (timer?.running == true) {
        ListenOption("取消定时", enabled = enabled, tag = "player.sleep.cancel") { write(0) }
    }
    val songHint = if (timer?.running == true) "请先取消服务端定时" else "由手机执行，需保持连接。换歌或无法确认时失效。"
    ListenOption("播完这首暂停", songHint, enabled = enabled && hasTrack && timer?.running != true,
        tag = "player.sleep.song") { onPhone(-1) }
    if (phone != null && !reading.legacy) QueueNote("改为分钟定时前，请先取消手机定时。")
    listOf(15, 30, 45, 60).forEach { minutes ->
        ListenOption(if (reading.legacy) "$minutes 分钟后暂停" else "$minutes 分钟后停止",
            enabled = enabled && (phone == null || reading.legacy), tag = "player.sleep.$minutes") {
            if (reading.legacy) onPhone(minutes) else write(minutes)
        }
    }
}

@Composable
private fun PhoneTimerCancel(plan: SleepTarget, cancel: () -> Unit) {
    var now by remember(plan) { mutableStateOf(System.currentTimeMillis()) }
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(owner, plan) {
        if (!plan.afterSong) owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            now = System.currentTimeMillis()
            while (now < plan.deadline) {
                delay(1_000L)
                now = System.currentTimeMillis()
            }
        }
    }
    val left = (plan.deadline - now + 999L).coerceAtLeast(0L) / 1_000L
    val hint = when {
        plan.afterSong -> plan.description()
        left == 0L -> "正在确认暂停结果…"
        else -> "还剩 ${left / 60}:${(left % 60).toString().padStart(2, '0')}"
    }
    ListenOption("取消手机定时", hint, tag = "player.sleep.phone.cancel", action = cancel)
}
