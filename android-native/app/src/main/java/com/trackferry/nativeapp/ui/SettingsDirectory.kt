package com.trackferry.nativeapp.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import com.trackferry.nativeapp.TrackFerryApp
import com.trackferry.nativeapp.design.*
import com.trackferry.nativeapp.model.ClientMeInfo
import com.trackferry.nativeapp.model.QualityTier
import com.trackferry.nativeapp.model.ServerConfig
import java.text.Normalizer

internal val settingGroups = linkedMapOf(
    "library" to "曲库", "play" to "播放", "speaker" to "小爱音箱", "find" to "找歌", "device" to "设备与安全",
)

internal data class SettingOpenTarget(
    val id: String, val group: String, val title: String, val aliases: String,
    val deckTabKey: String? = null, val page: MoreSubPage? = null, val sheet: SheetRoute? = null,
    val parent: SettingOpenTarget? = null, val heading: String? = null,
) {
    val owner get() = parent?.id ?: id
    val listItemKey = deckTabKey?.let { "deck_$it" } ?: owner
    val deckTab = if (id == "library-sources") null else owner.takeIf { deckTabKey != null }
    val expandIds = listOfNotNull(deckTabKey?.let { listItemKey }, owner)
    val path get() = listOfNotNull(settingGroups[group], heading, parent?.title, title).distinct().joinToString(" › ")
}

// 先按身份和实际能力构造目录。搜索只看这些固定词，摘要、账号和用户填的值一律不参与。
internal fun settingsDirectory(
    me: ClientMeInfo, live: Boolean, multiple: Boolean, voiceFormat: Boolean, preload: Boolean,
    mv: Boolean = live,
): List<SettingOpenTarget> = buildList {
    val home = me.canUseHomeControl
    val admin = home && me.canSettings && me.isAdmin
    val listen = me.isLocalPlayer
    if (!home && !listen) return@buildList
    var group = "library"
    fun entry(id: String, title: String, aliases: String, deck: String? = null, page: MoreSubPage? = null, sheet: SheetRoute? = null) {
        val heading = when (deck) {
            "library_sources" -> "曲库来源".takeUnless { id == "folder" }
            "speaker_voice" -> "语音与点歌"
            "account_family" -> "账号与成员".takeIf { admin && live }
            "automation_push" -> "联动与推送"
            "ops_storage" -> "空间与维护"
            else -> null
        }
        add(SettingOpenTarget(id, group, title, aliases, deck, page, sheet, heading = heading))
    }
    fun field(id: String, title: String, aliases: String, sheet: SheetRoute? = null) {
        val row = last().parent ?: last()
        add(row.copy(id = id, title = title, aliases = aliases, sheet = sheet ?: row.sheet, parent = row))
    }
    if (admin) {
        entry("library-sources", "曲库来源", "曲库服务器 更多曲库 音乐服务器 Subsonic servers 整库接入", "library_sources")
        entry("feiniu", "飞牛音乐", "飞牛 局域网发现 访问码", "library_sources")
        for (name in listOf("Navidrome", "Jellyfin", "Emby")) entry(name.lowercase(), name, "曲库来源", "library_sources")
        entry("folder", "音乐文件夹", "folder 主文件夹 整体搬迁 安装路径 扫描明细", "library_sources")
        entry("sync", "同步与扫描", "定时扫描 自动扫描 自动同步 立即同步 立即扫描")
        if (multiple) entry("order", "来源顺序", "同一首歌几处都有时 优先顺序")
        entry("lists", "收藏和歌单", "收藏与歌单 默认位置 复制收藏")
        entry("folders-view", "文件夹视图", "按文件夹浏览")
        if (mv) entry("mv", "MV 文件夹", "mv 视频文件夹")
    }
    group = "play"
    if (me.canChangeMode) entry("experience", "使用模式", "体验模式 纯听 全功能", sheet = SheetRoute.Experience)
    entry("quality", "音质", "播放设置 播放与账号 音质与音效 本机音质 本机播放 网页播放 原文件 码率" +
        (if (home) " 在家 在外 在家音质 在外音质" else ""), sheet = SheetRoute.Sound.takeIf { listen })
    if (home) field("codec", "转码格式", "编码 转成 AAC MP3")
    if (admin) {
        field("cast-format", "投屏格式", "电视 投屏 投放 无损转MP3")
        field("online-quality", "在线音质", "省流量")
    }
    entry("eq", "均衡器", "音效 音质与音效 原声对比 响度均衡 切歌淡化 淡入淡出 前级 增益 低音 立体声场 声道平衡", sheet = SheetRoute.Eq)
    if (preload) entry("preload", "预加载与缓存", "弱网 网络状况 预加载时机 提前准备下一首 播放缓冲 临时预缓存",
        sheet = SheetRoute.Preload.takeIf { listen })
    entry("offline", "本机下载与缓存", "我的下载 下载到本机 离线缓存 缓存与下载 离线下载与缓存 已下载 下载任务", sheet = SheetRoute.Downloads)
    if (admin) {
        entry("playing", "连续播放", "单曲播完 随机音乐来源 语音与点歌 speaker-voice")
        field("hours", "音箱自动续播时长", "最长放多久")
    }
    entry("timer", "睡眠定时", "定时关闭 播完这首 倒计时", sheet = SheetRoute.Sleep)
    entry("lyrics", "歌词与画面", "歌词大小 字幕 双语 显示译文 飘在画面上 热评气泡 播放页常亮" +
        (if (home) " 水面与动画档位 播放页动态效果 画面动效" else ""), sheet = SheetRoute.PlayerSettings.takeIf { listen })

    group = "speaker"
    if (admin) {
        entry("xiaomi", "小米账号", "音箱与语音 音箱连接 小米账号与取歌地址 关联账号", "speaker_link")
        entry("address", "音箱取歌地址", "音箱连接 小米账号与取歌地址 取歌地址 音箱地址", "speaker_link")
        entry("speakers", "音箱", "音箱与接管 压制 接管模式 无损转MP3 WMA 取歌线路 带屏默认封面 接管测试", page = MoreSubPage.Speakers)
        entry("stereo", "立体声组合", "主副音箱 立体声", page = MoreSubPage.Speakers)
    }
    if (home && (admin || me.canManageAnyAlarm)) entry("alarms", "音乐闹钟", "闹钟 响铃", page = MoreSubPage.Speakers)
    if (admin) {
        entry("listen", "听歌识别", "语音与点歌 睡眠时段 读取间隔 多久读一次", "speaker_voice")
        if (voiceFormat) entry("voice-format", "点歌格式", "语音与点歌 点歌优先格式", "speaker_voice")
        entry("non-music", "非音乐放行词", "语音与点歌 非音乐放行", "speaker_voice")
        entry("ai", "AI 问答", "语音问答 大模型 回答模型", page = MoreSubPage.Speakers)
        field("ai-prompt", "说话方式", "说话风格 助手身份")
        field("ai-voice", "播报声音", "MiMo 语音模型 音色")
        field("ai-music", "找歌与点歌", "AI点歌")
        field("ai-devices", "启用音箱", "进入口令 继续收音")
        field("ai-history", "运行记录", "问答记录")
    }
    if (home) {
        entry("say", "怎么说", "AI点歌 口令", page = MoreSubPage.Say)
        if (admin) entry("flow", "流转", "听歌动态 实时点歌流转 点歌记录", page = MoreSubPage.Flow)
        entry("announce", "传声", "对讲 播报")
    }
    group = "find"
    if (admin) entry("sources", "在线音源", "外部找歌 在线音源与热评 comments 网易云登录 会员优先 VIP 补全封面和歌词", "find_sources")
    entry("members", "显示会员歌曲", "会员 VIP")
    if (admin) {
        entry("servers", "Subsonic 服务器", "音乐服务器 Subsonic 外部找歌 sources 添加服务器 服务器缓存格式 存到本机 听过的存到本机", "find_sources")
        entry("acquire", "转存到曲库", "全部补齐 转存与热评 下载转存 转存任务 转存音质", "find_extra")
        entry("comments", "歌曲热评", "转存与热评 在线音源与热评 翻唱版", "find_extra")
    }
    group = "device"
    if (home) {
        entry("connection", "连接", "在外连接 曲库连接 当前线路 在外地址" +
            (if (admin) " 在外面也想听 公网地址 服务器与成员 在家地址 检测线路" else "") +
            if (com.trackferry.nativeapp.BuildConfig.DEBUG) " 演示模式" else "")
        entry("me", "这台设备", "设备名称 清空本机播放列表")
    }
    entry("appearance", "外观", "外观与主题 外观与窗口 日间主题 夜间主题 跟随系统")
    entry("password", "我的账号", "账号与成员 播放与账号 播放设置 本机头像 管理密码 修改密码 退出登录",
        "account_family", sheet = SheetRoute.Account.takeIf { listen })
    field("sessions", "登录设备", "我的设备 踢下线 移除登录设备", SheetRoute.Sessions.takeIf { listen })
    if (admin) {
        if (live) entry("family", "家庭成员", "账号与成员 家庭成员与权限 闹钟授权" + if (me.canChangeMode) " 成员播放权限" else "", "account_family")
        entry("brand", "界面形象", "家庭形象 全家共用")
        entry("tv", "电视和投放", "电视 投屏 投放 配对 DLNA Chromecast", page = MoreSubPage.TV)
        entry("home", "Home Assistant", "联动与推送 联动与推送音频 HA 家庭联动", "automation_push")
        entry("hooks", "事件推送", "联动与推送 联动与推送音频 Webhook", "automation_push")
        entry("push", "推送音频", "联动与推送 联动与推送音频 插播音频 播报 对讲 免打扰", "automation_push")
        entry("storage", "缓存与空间", "空间与维护 服务器缓存 转码文件 清空缓存", "ops_storage")
    }
    if (home) entry("diagnostics", "本机诊断", "诊断日志 本机诊断日志 闪退", page = MoreSubPage.Diagnostics)
    if (admin) {
        entry("logs", "运行日志与诊断", "空间与维护 运行日志 日志与诊断 服务端诊断 诊断包", "ops_storage")
        entry("backup", "备份与恢复", "空间与维护 配置备份与恢复 导入恢复 导出备份", "ops_storage")
    }
    group = "about"
    entry("about", "关于", "关于TrackFerry 应用更新 版本与更新 赞赏与交流")
    if (admin) {
        field("update-proxy", "更新代理", "设置代理")
        field("update", "服务端更新", "检查更新 抢先更新")
    }
    field("downloads", "下载客户端", "所有版本 iOS内测")
    field("partners", "同路人", "登船证")
}

private fun String.normalized() = Normalizer.normalize(this, Normalizer.Form.NFKC).lowercase()
    .filterNot { it.isWhitespace() || it in "-_‐‑–—" }

internal fun List<SettingOpenTarget>.settingsOpenTarget(id: String): SettingOpenTarget? {
    val key = id.replace('_', '-').removePrefix("deck-")
    return firstOrNull { it.id == key } ?: firstOrNull { it.deckTabKey == key.replace('-', '_') }
}

internal fun List<SettingOpenTarget>.searchSettings(query: String): List<SettingOpenTarget> {
    val needle = query.normalized()
    if (needle.isEmpty()) return emptyList()
    val words = query.split(Regex("[\\s　]+")).map { it.normalized() }.filter { it.isNotBlank() }
    return mapNotNull { item ->
        val name = item.title.normalized()
        val aliases = (item.aliases.split(' ') + listOfNotNull(item.id, item.deckTabKey.takeIf { item.parent == null },
            "音箱与语音".takeIf { item.group == "speaker" })).map { it.normalized() }
        val terms = listOf(name) + aliases
        val path = item.path.normalized()
        val rank = when {
            name == needle -> 0
            needle in aliases -> 1
            terms.any { it.startsWith(needle) } -> 2
            terms.any { needle in it } || words.all { word -> word in path || terms.any { word in it } } -> 3
            else -> return@mapNotNull null
        }
        rank to item
    }.sortedBy { it.first }.map { it.second }
}

@Composable
internal fun rememberSettingsNavigation(config: ServerConfig, me: ClientMeInfo): SettingsNavigation =
    remember(config.serverId.ifBlank { config.lanUrl.ifBlank { config.wanUrl } }, config.deviceToken, config.isSandboxMode,
        me.userId, me.experienceMode, me.canSettings, me.canManageAnyAlarm) { SettingsNavigation() }

internal class SettingsNavigation {
    var group by mutableStateOf("all")
    var query by mutableStateOf("")
    var detail by mutableStateOf<String?>(null)
    val expanded = mutableStateMapOf<String, Boolean>()
    val index = LazyListState()
    val results = LazyListState()
}

@Composable
internal fun SettingsSearch(nav: SettingsNavigation, modifier: Modifier = Modifier) {
    TokenTextField(nav.query, {
        nav.query = it
        nav.results.requestScrollToItem(0)
    }, "搜索设置", modifier.fillMaxWidth().spec("settings.search"), trailing = {
        if (nav.query.isNotEmpty()) Box(
            Modifier.size(controlHeight - DesignTokens.Layout.spaceXsDp * 2)
                .iconButton("清空搜索") { nav.query = "" },
            contentAlignment = Alignment.Center,
        ) {
            TfVectorIcon(TfIcon.Close, LocalPalette.current.ink2, size = DesignTokens.Layout.space3xlDp)
        }
    })
}

@Composable
internal fun SettingsIndex(
    nav: SettingsNavigation, directory: List<SettingOpenTarget>, lights: Map<String, SettingLight?>,
    app: TrackFerryApp?, config: ServerConfig, summary: (String) -> String?, open: (String) -> Unit,
) {
    val palette = LocalPalette.current
    val layout = DesignTokens.Layout
    val searching = nav.query.isNotBlank()
    val visible = directory.filter { it.parent == null }.groupBy { it.group }
    val group = nav.group.takeIf { it in visible } ?: "all"
    Column(Modifier.fillMaxSize().statusBarsPadding().padding(top = layout.updateBadgeDp + layout.spaceMdDp)
        .padding(horizontal = layout.gutterDp), verticalArrangement = Arrangement.spacedBy(layout.playerCoverRadiusDp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(layout.gutterDp)) {
            Text("设置", color = palette.inkBright, fontSize = DesignTokens.TypeSize.displayLarge,
                lineHeight = DesignTokens.TypeSize.displayLargeLineHeight, fontWeight = FontWeight.SemiBold)
            SettingsSearch(nav, Modifier.weight(1f))
        }
        if (!searching) SettingsGroupFilterBar(
            tabs = listOf(SettingGroupTabSpec("all", "全部")) + visible.keys.mapNotNull { id ->
                settingGroups[id]?.let { SettingGroupTabSpec(id, it, lights[id]) }
            },
            selectedKey = group,
            onSelect = {
                nav.group = if (group == it) "all" else it
                nav.index.requestScrollToItem(0)
            },
        )
        val hits = remember(directory, nav.query) { directory.searchSettings(nav.query) }
        LazyColumn(state = if (searching) nav.results else nav.index, flingBehavior = rememberIosFlingBehavior(),
            contentPadding = PaddingValues(bottom = contentBottomClearance(hasNowBar = true)),
            verticalArrangement = Arrangement.spacedBy(layout.playerCoverRadiusDp), modifier = Modifier.fillMaxSize()) {
            if (searching) {
                item {
                    if (hits.isEmpty()) Text("没有找到相关设置", color = palette.ink2, fontSize = DesignTokens.TypeSize.body)
                    else SettingsRows(hits, app, config, summary, open, searching = true)
                }
            } else for ((id, entries) in visible) {
                if (group != "all" && group != id && id != "about") continue
                item(key = id) {
                    Column {
                        if (group == "all") settingGroups[id]?.let {
                            Text(it, color = palette.ink2, fontSize = DesignTokens.TypeSize.folderBody, fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(start = layout.spaceSmDp, bottom = layout.spaceMdDp))
                        }
                        SettingsRows(entries, app, config, summary, open)
                    }
                }
            }
        }
    }
}

@Composable
internal fun SettingsRows(
    entries: List<SettingOpenTarget>, app: TrackFerryApp?, config: ServerConfig,
    summary: (String) -> String?, open: (String) -> Unit, searching: Boolean = false,
) {
    val palette = LocalPalette.current
    val layout = DesignTokens.Layout
    val wideText = LocalDensity.current.fontScale > 1.2f || LocalConfiguration.current.screenWidthDp <= layout.controlPlayMaxWidthDp.value
    val rows = if (searching) entries else entries.distinctBy { if (it.heading == null) it.id else it.deckTabKey }
    Column(Modifier.fillMaxWidth().glass(palette, GlassLayer.Card, RoundedCornerShape(layout.chipRadiusDp))) {
        for ((index, row) in rows.withIndex()) {
            val heading = row.heading.takeUnless { searching }
            val id = if (heading != null && row.deckTabKey == "account_family") "account-family" else row.id
            val label = heading ?: row.title

            if (index != 0) Box(Modifier.fillMaxWidth().padding(start = layout.gutterDp).height(layout.folderDividerDp).background(palette.lineSoft))
            val modifier = Modifier.fillMaxWidth().heightIn(min = layout.nowBarHeightDp).spec("settings.$id")
            val restricted = if (id == "members") rememberSearchRestrictedPreference(app) else null
            val value = when (id) {
                "quality" -> {
                    fun rate(t: QualityTier) = if (t == QualityTier.Original) "原文件" else "${t.bitrateKbps}k"
                    if (config.lanUrl.isNotBlank() && config.wanUrl.isNotBlank() && config.lanUrl != config.wanUrl)
                        "在家 ${rate(config.lanQuality)} · 在外 ${rate(config.wanQuality)}"
                    else rate(if (app?.isAwayQualityContext() == true) config.wanQuality else config.lanQuality)
                }
                "eq" -> app?.audioDsp?.eqState?.collectAsState()?.value?.let { if (it.active) "已开启" else "原声" }
                "preload" -> app?.playbackController?.nextAudio?.settings?.collectAsState()?.value?.let { "${it.network.label} · ${it.limitMb} MB" }
                "offline" -> app?.audioCacheManager?.cacheStats?.collectAsState()?.value?.let { "已下载 ${it.pinnedTrackCount} 首" }
                "timer" -> app?.playbackController?.listening?.sleepPlan?.collectAsState()?.value
                    ?.takeIf { it.id == app.playbackStore.state.value.outputTargetId }
                    ?.let { if (it.afterSong) "播完这首暂停" else it.description().substringAfter(" · ") }
                "about" -> summary(id) ?: "v${com.trackferry.nativeapp.BuildConfig.VERSION_NAME}"
                else -> summary(id)
            } ?: settingSymbols.getValue(id).first
            val action = if (restricted == null) modifier.clickable(role = Role.Button) { open(id) }
                else modifier.toggleable(restricted.first, role = Role.Switch, onValueChange = restricted.second)
            Row(action.padding(horizontal = layout.gutterDp, vertical = layout.spaceMdDp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(layout.spaceMdDp)) {
                SettingIcon(id)
                Column(Modifier.weight(1f)) {
                    Text(label, color = palette.inkBright, fontSize = DesignTokens.TypeSize.bodyLarge, lineHeight = DesignTokens.TypeSize.bodyLargeLineHeight, fontWeight = FontWeight.Medium)
                    val note = if (searching) row.path else null
                    if (!note.isNullOrBlank()) Text(note, color = palette.ink2, fontSize = DesignTokens.TypeSize.caption)
                    if (wideText && restricted == null) Text(value, color = palette.ink2, fontSize = DesignTokens.TypeSize.caption, lineHeight = DesignTokens.TypeSize.captionLineHeight)
                }
                if (restricted != null) TfSwitch(restricted.first, onCheckedChange = null)
                else {
                    if (!wideText) Text(value, color = palette.ink2, fontSize = DesignTokens.TypeSize.caption,
                        modifier = Modifier.widthIn(max = layout.folderSortWidthDp))
                    TfVectorIcon(TfIcon.ChevronRight, palette.ink3, size = layout.gutterDp)
                }
            }
        }
    }
}

// 左侧线图统一用 24 格坐标。没有可读状态的入口在右侧简述用途。
private val settingSymbols = mapOf(
    "library-sources" to ("接入曲库" to "M3 6l9-4 9 4-9 4zM3 12l9 4 9-4M3 17l9 4 9-4"),
    "feiniu" to ("连接飞牛" to "M4 3h16v18H4zM8 17V7h8m-8 5h6"),
    "navidrome" to ("连接曲库" to "M5 20V4l14 16V4"),
    "jellyfin" to ("连接曲库" to "M12 3 2 20h20zM12 11l-3 5h6z"),
    "emby" to ("连接曲库" to "M12 2 2 12l10 10 10-10zM10 9l5 3-5 3z"),
    "folder" to ("管理目录" to "M3 6a2 2 0 0 1 2-2h5l2 3h8a1 1 0 0 1 1 1v10a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2zM3 10h18"),
    "sync" to ("更新曲库" to "M3 10a9 9 0 0 1 16-3l2 2m0-6v6h-6M21 14a9 9 0 0 1-16 3l-2-2m0 6v-6h6"),
    "order" to ("优先来源" to "M7 21V3L3 7m4-4 4 4m6-4v18l-4-4m4 4 4-4"),
    "lists" to ("默认位置" to "M12 20C-6 9 6-1 12 7 18-1 30 9 12 20z"),
    "folders-view" to ("按目录浏览" to "M3 3h8v6H3zM6 9v9h7m0-3h8v6h-8z"),
    "mv" to ("管理视频" to "M3 4h18v16H3zM3 9h18M7 4l3 5m4-5 3 5m-6 3 4 2-4 2z"),
    "experience" to ("切换模式" to "M7 3h10a5 5 0 0 1 0 10H7A5 5 0 0 1 7 3zM17 7v2M4 19h16"),
    "quality" to ("播放格式" to "M3 12h3l3-8 5 16 3-8h4"),
    "eq" to ("调整音效" to "M5 3v10m0 4v4M12 3v4m0 4v10M19 3v9m0 4v5M3 13h4v4H3zm7-6h4v4h-4zm7 5h4v4h-4z"),
    "preload" to ("提前准备" to "M3 6l8 6-8 6zM12 6l8 6-8 6z"),
    "offline" to ("离线歌曲" to "M12 3v12m-5-5 5 5 5-5M3 16v4h18v-4"),
    "playing" to ("单曲播完" to "M3 6h13l-3-3m3 3-3 3M21 18H8l3-3m-3 3 3 3M3 12h18"),
    "timer" to ("定时暂停" to "M20 15A9 9 0 0 1 9 3a9 9 0 1 0 11 12zM17 3v6m-3-3h6"),
    "lyrics" to ("字号与动效" to "M3 4h18v16H3zM7 9h10M7 13h6m-6 3h8"),
    "xiaomi" to ("关联账号" to "M4 4h16v16H4zM7 15V9h5v6M9.5 12v3M16 9v6"),
    "address" to ("检测回连" to "M10 13a5 5 0 0 0 7 0l3-3a5 5 0 0 0-7-7l-2 2M14 11a5 5 0 0 0-7 0l-3 3a5 5 0 0 0 7 7l2-2"),
    "speakers" to ("接入与接管" to "M5 3h14v18H5zM12 7v.2M12 11a3.4 3.4 0 1 0 0 6.8 3.4 3.4 0 1 0 0-6.8"),
    "stereo" to ("配对与试听" to "M3 4h7v16H3zM14 4h7v16h-7zM6.5 8v.1M6.5 14v2M17.5 8v.1M17.5 14v2"),
    "alarms" to ("响铃计划" to "M12 5a8 8 0 1 0 0 16 8 8 0 1 0 0-16M12 9v4l3 2M3 6l3-3m12 0 3 3M7 19l-2 2m12-2 2 2"),
    "listen" to ("识别与放行" to "M9 17c-2-4-5-4-5-9a7 7 0 0 1 14 0c0 6-4 6-4 10a3 3 0 0 1-6 0M8 9a3 3 0 1 1 6 0c0 2-2 2-2 4"),
    "voice-format" to ("优先格式" to "M4 7h16M4 12h11M4 17h6M18 12v9m-3-3 3 3 3-3"),
    "non-music" to ("交给小爱" to "M12 2 4 5v6q0 6 8 11 8-5 8-11V5zM8 11l3 3 5-5"),
    "ai" to ("模型与声音" to "M10 4q1 8 8 9-7 1-8 9-1-8-8-9 7-1 8-9zM18 2v6m-3-3h6"),
    "say" to ("口令示例" to "M3 4h18v13H9l-6 4zM7 9h10m-10 4h6"),
    "flow" to ("点歌记录" to "M3 5h6l6 14h6m-3-3 3 3-3 3M3 19h6l2-5m2-4 2-5h6m-3-3 3 3-3 3"),
    "announce" to ("说给家人听" to "M3 9h6l11-5v15L9 14H3zM6 14l1 6h4l-2-6"),
    "sources" to ("平台与登录" to "M12 3a9 9 0 1 0 0 18 9 9 0 1 0 0-18M3 12h18M12 3q-8 9 0 18 8-9 0-18z"),
    "members" to ("搜索结果" to "M4 17 2 6l6 5 4-8 4 8 6-5-2 11zM5 21h14"),
    "servers" to ("按需搜索" to "M3 4h18v6H3zM3 14h18v6H3zM7 7h.1M7 17h.1M12 7h5m-5 10h5"),
    "acquire" to ("存入曲库" to "M4 13V4h9m1 0 6 6v3M3 14h5l2 3h4l2-3h5v7H3zM12 6v7m-3-3 3 3 3-3"),
    "comments" to ("全家共用" to "M3 5h18v12H9l-5 4V5M8 9v3H6m10-3v3h-2"),
    "connection" to ("服务器线路" to "M2 8q10-9 20 0M5 12q7-6 14 0M8 16q4-4 8 0m-4 4v.1"),
    "me" to ("名称与列表" to "M6 3h12v18H6zM11 18h2"),
    "appearance" to ("主题与配色" to "M12 3a9 9 0 1 1 0 18 9 9 0 1 1 0-18M12 3v18m0-5 7-7m-7 2 5-5m-5 14 8-8"),
    "password" to ("登录设备" to "M12 3a4 4 0 1 0 0 8 4 4 0 1 0 0-8M4 21q0-7 8-7t8 7"),
    "account-family" to ("密码与权限" to "M9 12a4 4 0 1 0 0-8 4 4 0 0 0 0 8ZM2 20a7 6 0 0 1 14 0M16 5a3.5 3.5 0 0 1 0 7m1 3a5 5 0 0 1 5 5"),
    "family" to ("成员与权限" to "M9 4a4 4 0 1 0 0 8 4 4 0 1 0 0-8M2 21q0-6 7-6t7 6M16 4q6 4 0 8m2 3q4 2 4 6"),
    "brand" to ("全家共用" to "M3 12q7-12 15 0l4-5v10l-4-5q-8 12-15 0zM8 11h.2"),
    "tv" to ("配对与投放" to "M3 4h18v14H3zM8 21h8M12 18v3"),
    "home" to ("家庭联动" to "M3 11l9-8 9 8v10H3zM12 21v-9m0 4-4-4m4 6 4-5"),
    "hooks" to ("通知目标" to "M5 17v-6a7 7 0 1 1 14 0v6l2 1H3zM10 21h4"),
    "push" to ("插播音频" to "M3 9v6m4-9v12m4-9v6m3-3h7m-3-3 3 3-3 3"),
    "storage" to ("缓存与备份" to "M3 15 6 4h12l3 11v5H3zM3 15h18m-5 2.5h1"),
    "diagnostics" to ("导出记录" to "M3 3h18v18H3zM5 12h3l2-4 4 8 2-4h3"),
    "logs" to ("服务端记录" to "M5 3h14v18H5zM9 8h6m-6 4h6m-6 4h4"),
    "backup" to ("导入与导出" to "M3 11a9 9 0 1 1 2 7m-2-7V5m0 6h6m3-4v6l4 2"),
    "codec" to ("本机转码" to "M8 6l-6 6 6 6m8-12 6 6-6 6m-3-14-2 16"),
    "cast-format" to ("投放设备" to "M3 8V4h18v14h-7M3 12a9 9 0 0 1 9 9M3 16a5 5 0 0 1 5 5m-5-1v1"),
    "online-quality" to ("在线音源" to "M6 18A5 5 0 0 1 6 8a6 6 0 0 1 12 1 4.5 4.5 0 0 1 0 9M10 14v7m4-9v9"),
    "hours" to ("只管音箱" to "M5 3h14m-14 18h14M7 3v4l10 10v4m0-18v4L7 17v4"),
    "ai-prompt" to ("自定义要求" to "M3 5h12m-12 5h9m-9 5h4m3 5 1-4 8-8 3 3-8 8z"),
    "ai-voice" to ("选择音色" to "M9 6a3 3 0 0 1 6 0v5a3 3 0 0 1-6 0zM5 10a7 7 0 0 0 14 0m-7 7v4m-3 0h6"),
    "ai-music" to ("试找歌曲" to "M10 3a7 7 0 1 0 0 14 7 7 0 0 0 0-14m5 12 6 6M9 12V7l4 1"),
    "ai-devices" to ("指定音箱" to "M4 3h12v18H4zM8 7h4M11 14l3 3 7-8"),
    "ai-history" to ("会话详情" to "M4 9a9 9 0 1 1 1 9M3 4v6h6m3-3v5l4 2"),
    "sessions" to ("管理登录" to "M3 4h16v8H3zM9 12v5m-4 0h8m2-7h6v11h-6z"),
    "update-proxy" to ("检查与下载" to "M4 4h6v6H4zM14 14h6v6h-6zM7 10v7h7m-4-10h7v7"),
    "update" to ("检查版本" to "M12 21V4m-6 6 6-6 6 6M3 3h18"),
    "downloads" to ("所有版本" to "M3 3h8v8H3zm11 0h7v8h-7zM3 14h8v7H3zm14 0v7m-3-3 3 3 3-3"),
    "partners" to ("登船证" to "M3 16l9-12 9 12zM12 4v12M3 19q4 3 9 0 5 3 9 0"),
    "about" to ("版本与更新" to "M12 3a9 9 0 1 0 0 18 9 9 0 1 0 0-18M12 11v5m0-9v.1"),
)

@Composable
internal fun SettingIcon(id: String) {
    SvgPathIcon(settingSymbols.getValue(id).second, LocalPalette.current.ink2, size = DesignTokens.Layout.chipRadiusDp)
}

/** 在对应的控件实际进入布局后才定位，包括晚到的数据和横滚页签。 */
@Composable
internal fun Modifier.settingLanding(active: Boolean): Modifier {
    if (!active) return this
    val request = remember { BringIntoViewRequester() }
    LaunchedEffect(request) {
        withFrameNanos {}
        request.bringIntoView()
    }
    return bringIntoViewRequester(request)
}
