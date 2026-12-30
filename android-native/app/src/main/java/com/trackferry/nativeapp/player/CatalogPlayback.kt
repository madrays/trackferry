package com.trackferry.nativeapp.player

import com.trackferry.nativeapp.TrackFerryApp
import com.trackferry.nativeapp.data.catalogSlice
import com.trackferry.nativeapp.data.libraryNumber
import com.trackferry.nativeapp.model.Track
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal fun mediaRange(page: Int, size: Int, total: Int): IntRange {
    if (page < 0 || size <= 0 || total <= 0) return IntRange.EMPTY
    val start = page.toLong() * size
    if (start >= total) return IntRange.EMPTY
    return start.toInt() until minOf(total.toLong(), start + size).toInt()
}

internal fun Track.canStart() = dead.isBlank() && !restricted && sourceKey != "missing"

internal fun List<Track>.songMatch(query: String): Track? {
    val playable = filter { it.libraryNumber() != null && it.canStart() }
    return playable.firstOrNull { it.title.equals(query, ignoreCase = true) } ?: playable.firstOrNull()
}

internal fun TrackFerryApp.hasMediaLibrary() = !serverConfig.value.isSandboxMode &&
    currentMe.value.userId > 0 && playbackController.listening.partition.isNotBlank() && !nativeUpdates.required.value

/** 系统入口只按已登录曲库的编号或关键词查找，不采用外部传来的播放地址，也不向家庭设备送歌。 */
internal fun TrackFerryApp.playMediaSearch(query: String) {
    val config = serverConfig.value
    if (config.isSandboxMode || config.deviceToken.isBlank()) return
    val origin = playbackStore.playOrigin.takeIf { hasMediaLibrary() }
    val words = query.trim().take(100)
    writeScope.launch {
        withTimeoutOrNull(8_000) { currentMe.first { it.userId > 0 } }
        if (serverConfig.value.deviceToken != config.deviceToken || serverConfig.value.serverId != config.serverId) return@launch
        if (!hasMediaLibrary() || origin != null && playbackStore.playOrigin !== origin) return@launch
        val ready = playbackStore.playOrigin
        val session = networkRepository.ListSession()
        try {
            val track = withContext(Dispatchers.IO) {
                networkRepository.awaitMirror()
                session.checkCurrent()
                val matches = if (words.isBlank()) networkRepository.catalogSlice(limit = 100)
                    else networkRepository.searchLocalTracks(words)
                matches.songMatch(words)
            }
            if (!session.current() || !hasMediaLibrary() || playbackStore.playOrigin !== ready) return@launch
            if (track == null) playbackStore.setErrorMessage("本机曲库里没找到能播放的歌曲，请先同步曲库")
            else playbackController.playLibrary(track, "added", online = false, onPhone = true)
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            if (session.current()) playbackStore.setErrorMessage(e.message ?: "曲库读取失败，请重试")
        }
    }
}
