package com.trackferry.nativeapp.player

import com.trackferry.nativeapp.data.NetworkRepository
import com.trackferry.nativeapp.model.OutputKind
import com.trackferry.nativeapp.model.OutputTarget
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

internal data class SleepTarget(
    val id: String, val name: String, val deadline: Long, val occurrence: Long, val trackId: String?,
) {
    val local get() = id == "local"
    val afterSong get() = deadline == 0L
    fun matchesEnd(output: String, song: Long) = local && afterSong && id == output && occurrence == song
}

internal data class RemoteMoment(
    val run: Long, val revision: String, val entry: String, val song: String, val left: Long,
    val paused: Boolean, val pause: suspend () -> Unit,
) {
    fun same(other: RemoteMoment) = run == other.run && revision == other.revision &&
        entry == other.entry && song == other.song
}

private suspend fun NetworkRepository.moment(target: OutputTarget): RemoteMoment {
    if (target.kind == OutputKind.XiaoAi) {
        val snapshot = takeSpeakerSnapshot(target.id).getOrThrow()
        val track = checkNotNull(snapshot.tracks.getOrNull(snapshot.index)) { "音箱没有在播放" }
        check(snapshot.runId > 0) { "无法确认音箱正在播放的歌曲" }
        val control = fetchSpeakerControlState(target.id).getOrThrow()
        check(control.state in listOf("playing", "paused")) { "无法确认音箱状态" }
        return RemoteMoment(snapshot.runId, "", "", track.id,
            if (track.durationMs > 0) track.durationMs - snapshot.positionMs else Long.MIN_VALUE, control.state != "playing") {
            pauseSpeakerHandoff(target.id, snapshot.runId).getOrThrow()
        }
    }
    val snapshot = takeTvSnapshot(target.id).getOrThrow()
    val track = checkNotNull(snapshot.tracks.getOrNull(snapshot.index)) { "设备没有在播放" }
    check(snapshot.revision.isNotBlank() && snapshot.entry.isNotBlank()) { "设备不能确认当前歌曲，请在本机设置" }
    return RemoteMoment(0, snapshot.revision, snapshot.entry, track.id,
        if (track.durationMs > 0) track.durationMs - snapshot.position else Long.MIN_VALUE, snapshot.phase != "playing") {
        tvQueueCommand(snapshot, "pause", snapshot.index).getOrThrow()
    }
}

/** 设备没有曲终事件。进度只用来安排回读，暂停本身必须带原播放标识，让设备拒绝迟到的请求。 */
internal suspend fun NetworkRepository.waitToPause(target: OutputTarget, plan: SleepTarget) {
    check(plan.id == target.id && !plan.local && canUseHomeControl) { "播放设备已变化" }
    val owner = ListSession()
    if (!plan.afterSong) delay((plan.deadline - System.currentTimeMillis()).coerceAtLeast(0))
    owner.checkCurrent()
    val first = moment(target)
    var now = first
    if (plan.afterSong) {
        check(plan.trackId?.removePrefix("online:") == first.song.removePrefix("online:")) { "设备已换歌，未暂停" }
        while (true) {
            check(first.same(now)) { "设备已换歌，未暂停" }
            check(now.left != Long.MIN_VALUE) { "设备没有回报歌曲时长，请改用分钟定时" }
            if (!now.paused && now.left <= 500L) {
                delay(now.left.coerceAtLeast(0))
                break
            }
            delay(if (now.paused) 5_000L else (now.left - 350L).coerceIn(200L, 20_000L))
            owner.checkCurrent()
            now = moment(target)
        }
    }
    currentCoroutineContext().ensureActive()
    owner.checkCurrent()
    if (!now.paused) now.pause()
}
