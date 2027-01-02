package com.trackferry.nativeapp.ui

import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.semantics.Role
import com.trackferry.nativeapp.R
import com.trackferry.nativeapp.design.glass
import com.trackferry.nativeapp.design.GlassLayer
import com.trackferry.nativeapp.design.TfIcon
import com.trackferry.nativeapp.design.TfVectorIcon
import com.trackferry.nativeapp.player.HeardTrack
import com.trackferry.nativeapp.player.SleepTarget
import com.trackferry.nativeapp.stage.CoverArtwork
import androidx.compose.ui.text.font.FontWeight
import com.trackferry.nativeapp.TrackFerryApp
import com.trackferry.nativeapp.design.DesignTokens
import com.trackferry.nativeapp.design.LiquidGlassSurface
import com.trackferry.nativeapp.design.LocalPalette
import com.trackferry.nativeapp.design.SvgPathIcon
import com.trackferry.nativeapp.design.spec
import com.trackferry.nativeapp.model.Playlist
import com.trackferry.nativeapp.model.OutputKind
import com.trackferry.nativeapp.model.QualityTier
import com.trackferry.nativeapp.model.Track
import com.trackferry.nativeapp.network.AdminApiHelper
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.net.URLEncoder

@Composable
internal fun ListenPill(label: String, path: String, tag: String, click: () -> Unit) {
    val layout = DesignTokens.Layout
    val palette = LocalPalette.current
    LiquidGlassSurface(shape = RoundedCornerShape(layout.chipRadiusDp), layer = GlassLayer.Control,
        elevation = layout.hairlineDp * 0,
        modifier = Modifier.spec(tag, layout.chipRadiusDp).height(layout.chipHeightDp)
            .widthIn(min = layout.listenActionWidthDp).clickable(onClick = click)) {
        Row(Modifier.height(layout.chipHeightDp).padding(horizontal = layout.space3xlDp),
            horizontalArrangement = Arrangement.spacedBy(layout.spaceSmDp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically) {
            SvgPathIcon(pathData = path, tint = palette.ink2, size = layout.gutterDp)
            Text(label, color = palette.inkBright, fontSize = DesignTokens.TypeSize.caption, fontWeight = FontWeight.SemiBold)
        }
    }
}

internal const val LISTEN_ICON_SOURCE = "M4 5v14M9 5v14M14 6l3-1 4 13-3 1z"
internal const val LISTEN_ICON_SHUFFLE = "M3 6h3c5 0 6 12 11 12h4m-3-3 3 3-3 3M3 18h3c2 0 3-1 4-3m4-6c1-2 2-3 4-3h3m-3-3 3 3-3 3"
internal const val LISTEN_ICON_ALBUM = "M12 3.5a8.5 8.5 0 1 1 0 17 8.5 8.5 0 0 1 0-17zM12 9.6a2.4 2.4 0 1 1 0 4.8 2.4 2.4 0 0 1 0-4.8z"
internal const val LISTEN_ICON_ARTIST = "M12 12a4 4 0 1 0 0-8 4 4 0 0 0 0 8zM5 20a7 7 0 0 1 14 0"

internal sealed interface ListenContextAction {
    val label: String
    val iconPath: String

    data class Route(val route: LibraryRoute, override val label: String, override val iconPath: String) : ListenContextAction
    data class Search(val query: String, override val label: String, override val iconPath: String) : ListenContextAction
    data object Random : ListenContextAction {
        override val label: String = "随机听听"
        override val iconPath: String = LISTEN_ICON_SHUFFLE
    }
}

/** 纯听左下角智能上下文解析：明确来源列表 → 本地专辑/歌手或在线搜索 → 空态「随机听听」。 */
internal fun resolveListenContext(
    track: Track?,
    playlist: String?,
    playlists: List<Playlist>,
): ListenContextAction {
    if (track != null && !playlist.isNullOrBlank()) {
        if (playlist == "favorites") {
            return ListenContextAction.Route(LibraryRoute.Favorites, "我的收藏", LISTEN_ICON_SOURCE)
        }
        val matched = playlists.firstOrNull { it.id == playlist || it.guid == playlist }
        if (matched != null) {
            return ListenContextAction.Route(LibraryRoute.PlaylistDetail(playlist), matched.name, LISTEN_ICON_SOURCE)
        }
    }
    if (track != null) {
        val album = track.album.trim()
        val artist = track.artist.trim()
        val isLocal = track.sourceKey == "library"
        if (isLocal) {
            if (track.albumId.isNotBlank() && album.isNotBlank()) {
                return ListenContextAction.Route(LibraryRoute.AlbumDetail(track.albumId), album, LISTEN_ICON_ALBUM)
            }
            if (track.artistId.isNotBlank() && artist.isNotBlank()) {
                return ListenContextAction.Route(LibraryRoute.ArtistDetail(track.artistId), artist, LISTEN_ICON_ARTIST)
            }
            if (artist.isNotBlank()) {
                return ListenContextAction.Search(artist, artist, LISTEN_ICON_ARTIST)
            }
            if (album.isNotBlank()) {
                return ListenContextAction.Search(album, album, LISTEN_ICON_ALBUM)
            }
        } else {
            if (artist.isNotBlank()) {
                return ListenContextAction.Search(artist, artist, LISTEN_ICON_ARTIST)
            }
            if (album.isNotBlank()) {
                return ListenContextAction.Search(album, album, LISTEN_ICON_ALBUM)
            }
        }
    }
    return ListenContextAction.Random
}

internal suspend fun playRandomLibraryTracks(app: TrackFerryApp) {
    val config = app.serverConfig.value
    if (config.isSandboxMode) {
        val tracks = app.repository.library.value.tracks.shuffled()
        if (tracks.isNotEmpty()) app.playbackController.playQueue(tracks, shuffled = true)
        else app.playbackStore.setErrorMessage("曲库里还没有歌")
        return
    }
    if (app.currentMe.value.isLocalPlayer) app.playbackController.randomLibrary()
}

@Composable
internal fun RandomPlay(app: TrackFerryApp?, available: Boolean, idle: Boolean = false) {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    if (!available) return
    val click = {
        if (!busy && app != null) {
            busy = true
            scope.launch {
                playRandomLibraryTracks(app)
                busy = false
            }
        }
    }
    val label = if (busy) "正在准备…" else "随机播放"
    if (idle) Text(label, color = LocalPalette.current.ink2, fontSize = DesignTokens.TypeSize.bodyLarge,
        modifier = Modifier.clickable(onClick = click).padding(DesignTokens.Layout.spaceMdDp))
    else ListenPill(label, LISTEN_ICON_SHUFFLE, "listen.library.random", click)
}

@Composable
internal fun ModeRow(listening: Boolean, enabled: Boolean = true, open: () -> Unit) {
    val palette = LocalPalette.current
    val layout = DesignTokens.Layout
    Row(Modifier.fillMaxWidth().heightIn(min = layout.nowBarHeightDp).spec("listen.mode.row")
        .clickable(role = Role.Button, enabled = enabled, onClick = open).padding(horizontal = layout.gutterDp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(layout.spaceXlDp)) {
        if (!listening) Box(Modifier.width(layout.nowBarCoverSizeDp), contentAlignment = Alignment.Center) {
            SvgPathIcon("M3 8.5c3-2.4 6-2.4 9 0s6 2.4 9 0M3 15.5c3-2.4 6-2.4 9 0s6 2.4 9 0",
                palette.ink2, size = layout.chipRadiusDp)
        }
        Text("使用模式", modifier = Modifier.weight(1f), color = palette.inkBright, fontSize = DesignTokens.TypeSize.bodyLarge,
            fontWeight = FontWeight.SemiBold)
        Text(if (listening) "纯听模式" else "全功能模式", color = palette.ink2, fontSize = DesignTokens.TypeSize.body)
        TfVectorIcon(TfIcon.ChevronRight, palette.ink3, size = layout.space2xlDp)
    }
}

@Composable
internal fun RecentSongRow(entry: HeardTrack, current: Boolean, playing: Boolean, first: Boolean, preview: Boolean = false, play: () -> Unit) {
    val palette = LocalPalette.current
    val layout = DesignTokens.Layout
    val track = entry.track
    Row(Modifier.fillMaxWidth().heightIn(min = layout.listenOptionHeightDp)
        .then(if (first) Modifier.spec("listen.history.first") else Modifier)
        .clip(RoundedCornerShape(layout.space3xlDp)).clickable(role = Role.Button, onClick = play)
        .glass(palette, if (current) GlassLayer.Selected else GlassLayer.Quiet)
        .padding(horizontal = if (preview) layout.spaceSmDp * 0 else layout.space2xlDp, vertical = layout.spaceMdDp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(layout.spaceXlDp)) {
        CoverArtwork(track.artwork, layout.chipHeightDp, layout.playerCoverRadiusDp, coverUrl = track.coverUrl)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(layout.space2xsDp)) {
            Text(track.title, color = if (current) palette.stone else palette.inkBright, fontSize = DesignTokens.TypeSize.bodyLarge,
                fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(listOf(track.artist, track.album).filter { it.isNotBlank() }.joinToString(" · ").ifBlank { if (track.durationMs > 0) com.trackferry.nativeapp.stage.formatDuration(track.durationMs) else "" },
                color = palette.ink2, fontSize = DesignTokens.TypeSize.caption, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (current && playing) MiniWaveBars(true, palette.stone)
        Text(formatHistoryMoment(entry.time).substringAfter(' '), color = palette.ink2, fontSize = DesignTokens.TypeSize.caption)
    }
}

@Composable
internal fun ListeningHistory(app: TrackFerryApp, close: () -> Unit, library: () -> Unit) {
    val listening = app.playbackController.listening
    val recent by listening.recent.collectAsState()
    val playback by rememberPagePlayback(app.playbackStore.state.collectAsState())
    RecentSongs(recent, playback.currentTrack?.id, playback.isPlaying, library, listening::clearHistory) { track ->
        app.playbackController.playTrack(track)
        close()
    }
}

@Composable
internal fun RecentSongs(recent: List<HeardTrack>, current: String?, playing: Boolean,
    library: () -> Unit, clear: () -> Unit, play: (Track) -> Unit) {
    var confirm by remember { mutableStateOf(false) }
    val palette = LocalPalette.current
    val layout = DesignTokens.Layout
    val active = remember(recent, current) { recent.indexOfFirst { it.track.id == current } }
    if (recent.isEmpty()) {
        Column(Modifier.fillMaxWidth().spec("listen.history.empty").verticalScroll(rememberScrollState())
            .padding(vertical = layout.space5xlDp), horizontalAlignment = Alignment.CenterHorizontally) {
            Image(com.trackferry.nativeapp.core.rememberBrandHeroPainter(), null, Modifier.size(layout.trackCoverSizeDp * 2))
            Spacer(Modifier.height(layout.space2xlDp))
            Text("还没有播放记录", color = palette.inkBright, fontSize = DesignTokens.TypeSize.bodyLarge, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(layout.spaceSmDp))
            Text("在这台设备上听过的歌会留在这里", color = palette.ink2, fontSize = DesignTokens.TypeSize.caption)
            Spacer(Modifier.height(layout.gutterDp))
            SubActionPill("去曲库选歌", onClick = library)
        }
        return
    }
    LazyColumn(Modifier.fillMaxWidth()) {
        itemsIndexed(recent) { index, entry ->
            val day = formatHistoryMoment(entry.time).substringBefore(' ')
            if (index == 0 || day != formatHistoryMoment(recent[index - 1].time).substringBefore(' ')) {
                Row(Modifier.fillMaxWidth().heightIn(min = layout.chipHeightDp).padding(horizontal = layout.space2xlDp),
                    horizontalArrangement = Arrangement.spacedBy(layout.spaceXlDp), verticalAlignment = Alignment.CenterVertically) {
                    Text(day, color = palette.ink2, fontSize = DesignTokens.TypeSize.caption, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.weight(1f).height(layout.hairlineDp).background(palette.lineSoft))
                    if (index == 0) {
                        if (confirm) Text("取消", color = palette.ink2, fontSize = DesignTokens.TypeSize.caption,
                            modifier = Modifier.clickable { confirm = false }.padding(vertical = layout.space2xlDp))
                        Text(if (confirm) "确认清空" else "清空记录", color = if (confirm) palette.bad else palette.ink2,
                            fontSize = DesignTokens.TypeSize.caption, modifier = Modifier.clickable {
                                if (confirm) clear()
                                confirm = !confirm
                            }.padding(vertical = layout.space2xlDp))
                    }
                }
            }
            RecentSongRow(entry, index == active, playing, index == 0) { play(entry.track) }
        }
    }
}

internal fun SleepTarget.description(): String = if (afterSong) "$name · 播完这首暂停"
    else "$name · ${java.time.Instant.ofEpochMilli(deadline).atZone(java.time.ZoneId.systemDefault())
        .format(java.time.format.DateTimeFormatter.ofPattern("HH:mm"))} 暂停"

@Composable
internal fun PlayerPanel(app: TrackFerryApp, route: SheetRoute, push: (SheetRoute) -> Unit, pop: () -> Unit) {
    val listening = app.playbackController.listening
    val playback by rememberPagePlayback(app.playbackStore.state.collectAsState())
    val output = playback.outputTargetId
    val sleep = listening.sleepPlan.collectAsState().value?.takeIf { it.id == output }
    val speaker = LocalSpeakerSleep.current?.takeIf { it.id == output }
    val until = sleep?.deadline ?: 0L
    if (route == SheetRoute.Downloads) {
        OfflinePanel(app, pop)
        return
    }
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(DesignTokens.Layout.spaceMdDp)) {
        when (route) {
            SheetRoute.Sleep -> {
                val targets by app.repository.outputTargets.collectAsState()
                val target = targets.firstOrNull { it.id == output }
                val scope = rememberCoroutineScope()
                fun setTimer(minutes: Int) {
                    if (app.playbackStore.state.value.outputTargetId != output) return
                    if (minutes == 0) {
                        if (sleep == null || listening.sleepPlan.value !== sleep) return
                        listening.clearPhoneTimer()
                    } else if (!listening.sleep(minutes, output, legacySpeaker = speaker?.reading?.legacy == true)) return
                    val plan = listening.sleepPlan.value
                    app.playbackStore.showSuccess(plan?.description() ?: "已取消定时")
                    pop()
                }
                if (speaker != null && target != null) {
                    val shown = speaker.reading
                    SpeakerSleepOptions(target.name, shown, sleep, playback.currentTrack != null,
                        refresh = { scope.launch { speaker.read(reopen = true) } },
                        write = { speaker.write(shown, it) },
                        onPhone = { if (it == 0 || speaker.canUse(shown)) setTimer(it) })
                    return@Column
                }
                if (output != "local" && (target == null || target.kind == OutputKind.XiaoAi || app.playbackController.isSandboxMode())) {
                    QueueNote(when {
                        app.playbackController.isSandboxMode() -> "演示模式只能给本机设置定时"
                        target?.kind == OutputKind.XiaoAi -> "${target.name} · 请确认已接管、放行并允许家庭控制"
                        else -> "设备不可用，请重新选择"
                    }, failed = true)
                    sleep?.let { ListenOption("取消手机定时", it.description(), tag = "player.sleep.phone.cancel") { setTimer(0) } }
                    return@Column
                }
                var now by remember { mutableStateOf(System.currentTimeMillis()) }
                LaunchedEffect(until) { while (until > now) { delay(1_000); now = System.currentTimeMillis() } }
                val name = target?.name ?: "本机"
                sleep?.let { plan ->
                    val remaining = if (plan.afterSong) "播完这首暂停" else "还剩 ${((until - now + 59_999) / 60_000).coerceAtLeast(1)} 分钟"
                    ListenOption("取消定时", "${plan.name} · $remaining", tag = "player.sleep.cancel") { setTimer(0) }
                }
                ListenOption("播完这首暂停", name, enabled = playback.currentTrack != null, tag = "player.sleep.song") {
                    setTimer(-1)
                }
                if (playback.outputTargetId != "local") QueueNote("手机需保持连接。设备按回报的进度暂停，已换歌或无法确认时会取消本首定时。")
                listOf(15, 30, 45, 60).forEach { minutes ->
                    ListenOption("$minutes 分钟后暂停", name, tag = "player.sleep.$minutes") { setTimer(minutes) }
                }
            }
            SheetRoute.PlayerSettings, SheetRoute.Preload -> {
                val me by app.currentMe.collectAsState()
                if (me.canChangeMode) ModeRow(listening = me.isLocalPlayer) { push(SheetRoute.Experience) }
                var showPreload by remember(route) { mutableStateOf(route == SheetRoute.Preload) }
                PreloadSettingsCard(app, showPreload) { showPreload = !showPreload }
                ListenOption("睡眠定时", sleep?.description().orEmpty(), tag = "player.sleep.open", forward = true) { push(SheetRoute.Sleep) }
                if (speaker != null && sleep == null) SpeakerSleepSummary(app.playbackController.sleepOutput()?.name.orEmpty(), speaker.reading)
                LyricDisplayOptions(app)
            }
            SheetRoute.Sound -> {
                QualityTier.entries.forEach { tier ->
                    ListenOption(if (tier == QualityTier.Original) tier.label else "${tier.bitrateKbps} kbps",
                        chosen = playback.qualityTier == tier) { app.setCurrentRouteQuality(tier, applyImmediately = true) }
                }
                ListenOption("均衡器", forward = true) { push(SheetRoute.Eq) }
            }
            SheetRoute.Account, SheetRoute.Sessions -> ListeningAccount(app, route == SheetRoute.Sessions)
            else -> Unit
        }
    }
}

@Composable
private fun ListeningAccount(app: TrackFerryApp, sessions: Boolean) {
    val me by app.currentMe.collectAsState()
    val scope = rememberCoroutineScope()
    val palette = LocalPalette.current
    var devices by remember { mutableStateOf<List<JSONObject>>(emptyList()) }
    var name by remember { mutableStateOf("") }
    var draft by remember { mutableStateOf<String?>(null) }
    var showDevices by remember(sessions) { mutableStateOf(sessions) }
    var removing by remember { mutableStateOf<JSONObject?>(null) }
    var current by remember { mutableStateOf("") }
    var next by remember { mutableStateOf("") }
    var editing by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    fun runAction(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                action()
                val results = AdminApiHelper.requestJson(app, "GET", "/api/me/devices").getOrThrow().getJSONArray("devices")
                devices = List(results.length()) { results.getJSONObject(it) }
            } catch (error: Exception) { message = error.message ?: "操作失败" }
            finally { busy = false }
        }
    }
    LaunchedEffect(Unit) { runAction { name = AdminApiHelper.requestJson(app, "GET", "/api/me").getOrThrow().getString("name") } }
    Column(Modifier.fillMaxWidth().padding(DesignTokens.Layout.spaceXlDp).spec("listen.account.identity")) {
        AccountAvatar(app, me) {
            Column {
                Text(me.displayName, color = palette.inkBright, fontSize = DesignTokens.TypeSize.sheetTitle, fontWeight = FontWeight.SemiBold)
                Text(listOf(if (me.isAdmin) "管理员" else "家庭成员", me.username).filter { it.isNotBlank() }.joinToString(" · "),
                    color = palette.ink2, fontSize = DesignTokens.TypeSize.caption)
            }
        }
    }
    SettingThinDivider()
    if (me.canChangeMode) ModeRow(listening = true, enabled = !busy) { app.openExperience() }
    if (draft == null) ListenOption("设备名称", name, enabled = !busy) { draft = name; message = "" }
    else {
        SubAddressField("设备名称", draft.orEmpty()) { draft = it.take(20) }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(DesignTokens.Layout.spaceMdDp)) {
            SubActionPill("取消", enabled = !busy) { draft = null }
            SubActionPill("保存", enabled = !busy && !draft.isNullOrBlank() && draft?.trim() != name) {
                runAction {
                    name = AdminApiHelper.requestJson(app, "PUT", "/api/me", JSONObject().put("name", draft.orEmpty().trim())).getOrThrow().getString("name")
                    draft = null
                    message = "设备名称已保存"
                }
            }
        }
    }
    if (message.isNotBlank()) Text(message, color = palette.ink2, fontSize = DesignTokens.TypeSize.caption)
    if (!editing) ListenOption("修改密码", enabled = !busy) { editing = true; showDevices = false }
    else {
        SubPasswordField("当前密码", current) { current = it }
        SubPasswordField("新密码（至少 8 位）", next) { next = it }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(DesignTokens.Layout.spaceMdDp)) {
            SubActionPill("取消", enabled = !busy) { editing = false; next = ""; current = "" }
            SubActionPill("保存新密码", enabled = !busy && next.length >= 8 && current.isNotBlank()) {
                runAction {
                    AdminApiHelper.requestJson(app, "PUT", "/api/me/password",
                        JSONObject().put("current", current).put("new", next)).getOrThrow()
                    next = ""
                    current = ""
                    editing = false
                    message = "密码已修改，你的其他设备已退出登录"
                }
            }
        }
    }
    ListenOption("登录设备", if (showDevices) "收起" else "${devices.size} 台", enabled = !busy) { showDevices = !showDevices; removing = null }
    if (showDevices) devices.forEach { device ->
        if (device.optBoolean("current")) Text("${device.optString("name")} · 当前设备", color = palette.ink,
            fontSize = DesignTokens.TypeSize.body)
        else ListenOption(device.optString("name"), if (removing === device) "再次点击确认移除" else "移除登录设备", enabled = !busy) {
            if (removing !== device) { removing = device; return@ListenOption }
            removing = null
            runAction {
                val id = URLEncoder.encode(device.getString("id"), "UTF-8").replace("+", "%20")
                AdminApiHelper.requestJson(app, "DELETE", "/api/me/devices/${device.getString("kind")}/$id").getOrThrow()
                message = "设备已移除"
            }
        }
    }
    SettingThinDivider()
    SubActionPill("退出登录", enabled = !busy, modifier = Modifier.fillMaxWidth()) { app.signOut() }
}

@Composable
internal fun LyricDisplayOptions(app: TrackFerryApp) {
    val playback by rememberPagePlayback(app.playbackStore.state.collectAsState())
    var size by remember(LocalTabActive.current) { mutableStateOf(app.preferences.loadLyricFontSize()) }
    val sizes = remember { mapOf("小" to "Small", "中" to "Medium", "大" to "Large") }
    Column(Modifier.fillMaxWidth().padding(horizontal = DesignTokens.Layout.space2xlDp),
        verticalArrangement = Arrangement.spacedBy(DesignTokens.Layout.spaceMdDp)) {
        Text("歌词大小", color = LocalPalette.current.ink, fontSize = DesignTokens.TypeSize.body)
        val selected = sizes.entries.firstOrNull { it.value == size }?.key ?: "中"
        SegmentedRow(sizes.keys.toList(), selected, minTouchHeight = DesignTokens.Layout.chipHeightDp) {
            size = sizes.getValue(it)
            app.preferences.saveLyricFontSize(size)
        }
    }
    ListenSwitch("显示译文", playback.showTranslation) { app.playbackStore.toggleTranslation() }
    ListenSwitch("热评气泡", playback.showCommentBubbles) { app.playbackStore.toggleCommentBubbles() }
    PlayerLightSetting(app)
}
