package com.trackferry.nativeapp.data

import android.content.Context
import com.trackferry.nativeapp.TrackFerryApp
import com.trackferry.nativeapp.model.ClientMeInfo
import com.trackferry.nativeapp.model.RouteKind
import com.trackferry.nativeapp.model.Track
import com.trackferry.nativeapp.network.ClientApiService
import com.trackferry.nativeapp.player.PreloadAccess
import com.trackferry.nativeapp.player.preloadAccess
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.json.JSONObject

internal fun ClientMeInfo.localOwner(): String? =
    if (serverId.isBlank() || userId <= 0) null else "$serverId:$userId"

internal fun followedSongs(detail: JSONObject): List<Track> {
    val entries = detail.getJSONArray("entries")
    check(detail.optInt("total", entries.length()) == entries.length())
    return buildList {
        for (i in 0 until entries.length()) {
            val entry = entries.getJSONObject(i)
            if (entry.optString("state") != "library" || entry.optString("why").isNotBlank()) continue
            val track = entry.optJSONObject("track") ?: continue
            val song = ClientApiService.parseTrackObject(track, "", "", "original")
            if (song.downloadable) add(song)
        }
    }
}

/** 只在前台非计费网络补存。每轮都读所在账号的完整列表，从不据此删除下载。 */
internal class DownloadFollows(
    private val app: TrackFerryApp,
    private val access: () -> PreloadAccess = { preloadAccess(app) },
) {
    private val prefs = app.getSharedPreferences("download_follows", Context.MODE_PRIVATE)
    private val visible = MutableStateFlow(false)
    val revision = MutableStateFlow(0)
    val failed = MutableStateFlow<Set<String>>(emptySet())

    fun lists(owner: String): Map<String, String> {
        val data = JSONObject(prefs.getString(owner, null) ?: "{}")
        return data.keys().asSequence().associateWith { data.getString(it) }
    }

    @Synchronized fun set(owner: String, id: String, name: String?) {
        if (app.currentMe.value.localOwner() != owner || id.isBlank()) return
        val data = JSONObject(lists(owner)).put(id, name)
        prefs.edit().putString(owner, data.toString()).apply {
            if (data.length() == 0) remove("removed.$owner")
        }.apply()
        refresh()
    }

    // 主动移除的歌不在下一轮自动存回。停止全部跟踪后重新选择会从头核对。
    @Synchronized fun removed(owner: String, id: String) {
        if (lists(owner).isEmpty()) return
        val key = "removed.$owner"
        prefs.edit().putStringSet(key, prefs.getStringSet(key, null).orEmpty() + id).apply()
    }

    fun foreground(value: Boolean) {
        visible.value = value
        if (!value) app.networkRepository.offlineDownloads.cancelAutomatic()
    }
    fun refresh() { revision.update { it + 1 } }

    fun watch(scope: CoroutineScope) = scope.launch {
        combine(visible, app.currentMe, app.routeStatus, revision) { active, me, route, version ->
            if (active && route.kind != RouteKind.Offline && route.serverId == me.serverId)
                me.localOwner()?.let { it to version } else null
        }.distinctUntilChanged().collectLatest { key ->
            failed.value = emptySet()
            if (key == null) return@collectLatest
            val (owner, version) = key
            val ids = lists(owner).keys
            if (ids.isEmpty()) return@collectLatest
            val repo = app.networkRepository
            val session = repo.ListSession()
            fun allowed() = visible.value && revision.value == version && session.current() &&
                app.currentMe.value.localOwner() == owner && !repo.isOffline && access() == PreloadAccess.Unmetered
            try {
                while (isActive) {
                    val songs = mutableListOf<Track>()
                    val unavailable = mutableSetOf<String>()
                    for (id in ids) {
                        if (!allowed()) break
                        try {
                            val response = session.request("GET", "/api/client/v1/playlists/${android.net.Uri.encode(id)}")
                            songs += followedSongs(response)
                        } catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: Exception) { unavailable += id }
                    }
                    ensureActive()
                    failed.value = unavailable
                    val removed = prefs.getStringSet("removed.$owner", null).orEmpty()
                    if (removed.isNotEmpty()) songs.removeAll { it.id in removed }
                    if (songs.isNotEmpty() && allowed()) {
                        try {
                            repo.queueDownloads(songs, session, automatic = ::allowed)
                        } catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: Exception) { failed.value = ids }
                    }
                    delay(5 * 60_000L)
                }
            } finally {
                repo.offlineDownloads.cancelAutomatic()
            }
        }
    }
}
