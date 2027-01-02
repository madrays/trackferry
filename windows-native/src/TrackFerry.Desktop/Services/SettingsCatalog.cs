using System.Text;

namespace TrackFerry.Desktop.Services;

internal sealed record Setting(string Key, string Title, string Aliases = "", string Hint = "",
    Setting[]? Tabs = null, Setting[]? Fields = null)
{
    // 共用项与网页设置使用相同的 24 × 24 线稿。Windows 专有项沿用同一画布和线宽。
    public string IconPath() => Key switch
    {
        "library-sources" => "M4 5 v14 m4 -14 v14 m4 -14 v14 m3 -13 l5 12 M3 20 h18",
        "folders-view" => "M3 5 H10 L12 7 H21 V20 H3 Z M7 10 V17 M7 12 H11 M7 16 H11 M13 12 H17 M13 16 H17",
        "folder" => "M3 7 a2 2 0 0 1 2 -2 h4 l2 2 h8 a2 2 0 0 1 2 2 v9 a2 2 0 0 1 -2 2 H5 a2 2 0 0 1 -2 -2 z M15 14.5 V10 l3 1 m-3 3.5 a2.2 1.8 0 1 1 -4.4 0 a2.2 1.8 0 1 1 4.4 0 Z",
        "sync" => "M4 10 a8 8 0 0 1 14 -4 l2 2 m0 -5 v5 h-5 M20 14 a8 8 0 0 1 -14 4 l-2 -2 m0 5 v-5 h5",
        "order" => "M7 20 V4 m-4 4 l4 -4 l4 4 m6 -4 v16 m-4 -4 l4 4 l4 -4",
        "lists" => "M3 6 h16 M3 11 h8 M3 16 h6 m7 4 l-4 -4.5 c-2.5 -3.5 2 -6 4 -3 c2 -3 6.5 -0.5 4 3 Z",
        "mv" => "M3 6 h18 v13 H3 z M3 10 h18 M7 6 l2 4 m3 -4 l2 4 m3 -4 l2 4 m-9 2 v5 l4 -2.5 z",
        "experience" => "M4 7 h16 l-4 -4 m4 14 H4 l4 4",
        "quality" => "M3 10 v4 m4 -8 v12 m5 -15 v18 m5 -15 v12 m4 -8 v4",
        "eq" => "M5 3 v9 m0 5 v4 m7 -18 v4 m0 5 v9 m7 -18 v10 m0 5 v3 M2.5 12 h5 v5 h-5 z M9.5 7 h5 v5 h-5 z M16.5 13 h5 v5 h-5 z",
        "preload" => "M4 12 V6.5 a8 3 0 0 1 16 0 v4 M4 6.5 a8 3 0 0 0 16 0 M4 12 a8 3 0 0 0 7 3 M4 12 v5.5 a8 3 0 0 0 7 3 M17 12 v9 m-3 -3 l3 3 l3 -3",
        "playing" => "M4 12 V9 a3 3 0 0 1 3 -3 h12 l-3 -3 m4 9 v3 a3 3 0 0 1 -3 3 H5 l3 3 m2 -12 v6 l5 -3 z",
        "timer" => "M20.5 14 A9 9 0 0 1 10 3.5 A9 9 0 1 0 20.5 14 Z M15 5 h4 l-4 4 h4",
        "lyrics" => "M5 4 h14 a2 2 0 0 1 2 2 v12 a2 2 0 0 1 -2 2 H5 a2 2 0 0 1 -2 -2 V6 a2 2 0 0 1 2 -2 Z M6 12 h4 m3 0 h5 M6 16 h7 m3 0 h2",
        "xiaomi" => "M12 21 a9 9 0 1 0 0 -18 a9 9 0 0 0 0 18 Z M12 13 a3 3 0 1 0 0 -6 a3 3 0 0 0 0 6 Z m-6 5 a6.5 6.5 0 0 1 12 0",
        "address" => "M10 14 a4.5 4.5 0 0 0 6.4 0 l3 -3 a4.5 4.5 0 0 0 -6.4 -6.4 l-1.2 1.2 M14 10 a4.5 4.5 0 0 0 -6.4 0 l-3 3 a4.5 4.5 0 0 0 6.4 6.4 l1.2 -1.2",
        "speakers" => "M7 3 h10 a2 2 0 0 1 2 2 v14 a2 2 0 0 1 -2 2 H7 a2 2 0 0 1 -2 -2 V5 a2 2 0 0 1 2 -2 Z M12 7 h0.01 M12 17.5 a3.5 3.5 0 1 0 0 -7 a3.5 3.5 0 0 0 0 7 Z",
        "stereo" => "M3 5 h7 v14 H3 z M14 5 h7 v14 h-7 z M6.5 9 h0.01 M17.5 9 h0.01 M8 14 a1.5 1.5 0 1 1 -3 0 a1.5 1.5 0 1 1 3 0 Z M19 14 a1.5 1.5 0 1 1 -3 0 a1.5 1.5 0 1 1 3 0 Z",
        "alarms" => "M12 20 a7.5 7.5 0 1 0 0 -15 a7.5 7.5 0 1 0 0 15 Z M12 9 v4 l2.5 1.5 M3 7 l4 -4 m10 0 l4 4 M7 19 l-1 2 m11 -2 l1 2",
        "speaker-voice" => "M9 6 a3 3 0 0 1 6 0 v6 a3 3 0 0 1 -6 0 Z M5 11 a7 7 0 0 0 14 0 m-7 7 v3 m-3 0 h6",
        "ai" => "M10 5 c0.5 5 2.5 7 8 8 c-5.5 1 -7.5 3 -8 8 c-1 -5 -3 -7 -8 -8 c5 -1 7 -3 8 -8 Z M18 2 v6 m-3 -3 h6 m-2 12 v4 m-2 -2 h4",
        "say" => "M5 4 h14 a2 2 0 0 1 2 2 v9 a2 2 0 0 1 -2 2 h-8 l-5 4 v-4 H5 a2 2 0 0 1 -2 -2 V6 a2 2 0 0 1 2 -2 Z M7 10 h0.1 m4.9 0 h0.1 m4.9 0 h0.1",
        "flow" => "M6 8 a2 2 0 1 0 0 -4 a2 2 0 0 0 0 4 Z M8 6 h9 a3 3 0 0 1 0 6 H7 a3 3 0 0 0 0 6 h12 m-3 -3 l3 3 l-3 3",
        "announce" => "M3 10 h5 l10 -6 v16 L8 14 H3 z M8 10 v4 l2 6 H7 l-2 -6 m16 -4 v4",
        "sources" => "M12 21 a9 9 0 1 0 0 -18 a9 9 0 0 0 0 18 Z M3 12 h18 M12 3 c-5 5 -5 13 0 18 c5 -5 5 -13 0 -18 Z",
        "members" => "M3 7 l5 4 l4 -7 l4 7 l5 -4 l-2 10 H5 z M6 20 h12",
        "servers" => "M4 4 h16 v6 H4 z M4 14 h16 v6 H4 z M7 7 h0.1 M7 17 h0.1 M11 7 h6 m-6 10 h6",
        "acquire" => "M12 3 v12 m-5 -5 l5 5 l5 -5 M4 15 v3 a2 2 0 0 0 2 2 h12 a2 2 0 0 0 2 -2 v-3",
        "comments" => "M5 4 h14 a2 2 0 0 1 2 2 v10 a2 2 0 0 1 -2 2 h-4 l-3 3 l-3 -3 H5 a2 2 0 0 1 -2 -2 V6 a2 2 0 0 1 2 -2 Z m7 11 l-4 -4 c-2 -3 2 -5 4 -2 c2 -3 6 -1 4 2 z",
        "connection" => "M2 9 a16 16 0 0 1 20 0 M5 12.5 a11.5 11.5 0 0 1 14 0 M8 16 a6.5 6.5 0 0 1 8 0 m-4 3 h0.1",
        "me" => "M8 3 h8 a2 2 0 0 1 2 2 v14 a2 2 0 0 1 -2 2 H8 a2 2 0 0 1 -2 -2 V5 a2 2 0 0 1 2 -2 Z M11 17.5 h2",
        "appearance" => "M12 21 a9 9 0 1 0 0 -18 a9 9 0 0 0 0 18 Z M12 3 v18 m3 -15 v12 m3 -10 v8",
        "password" => "M5 10 h14 v10 H5 z M8 10 V7 a4 4 0 0 1 8 0 v3 M12 14 v2",
        "account-family" => "M9 12 a4 4 0 1 0 0 -8 a4 4 0 0 0 0 8 Z m-7 8 a7 6 0 0 1 14 0 M16 5 a3.5 3.5 0 0 1 0 7 m1 3 a5 5 0 0 1 5 5",
        "brand" => "M3 7 l5 3 c4 -6 10 -5 14 2 c-4 7 -10 8 -14 2 l-5 3 l1 -5 z m13 0 c-3 3 -3 7 0 10 m1 -6 h0.1",
        "tv" => "M4 5 h16 a1 1 0 0 1 1 1 v10 a1 1 0 0 1 -1 1 H4 a1 1 0 0 1 -1 -1 V6 a1 1 0 0 1 1 -1 Z M12 17 v3 m-4 0 h8",
        "automation-push" => "M8 5 h8 v6 a4 4 0 0 1 -8 0 Z M10 5 V2 m4 3 V2 m-2 13 v2 a4 4 0 0 0 8 0 v-3 M6 8 h12",
        "ops-storage" => "M20 5 a5 5 0 0 1 -6 7 l-7.5 7.5 a2 2 0 0 1 -3 -3 L11 9 a5 5 0 0 1 7 -6 l-3 3 l3 2 z",
        "about" => "M12 21 a9 9 0 1 0 0 -18 a9 9 0 0 0 0 18 Z M12 7.5 h0.1 M11 11 h1 v5 m-1 0 h2",
        "output" => "M4 14 v-3 a8 8 0 0 1 16 0 v3 M4 12 h4 v8 H5 a1 1 0 0 1 -1 -1 z M20 12 h-4 v8 h3 a1 1 0 0 0 1 -1 z",
        "local-cache" => "M3 7 a2 2 0 0 1 2 -2 h5 l2 2 h7 a2 2 0 0 1 2 2 v10 H3 z M12 10 v6 m-3 -3 l3 3 l3 -3",
        "desktop-lyrics" => "M3 4 h18 v13 H3 z M6 13 h5 m3 0 h4 M9 20 h6 M12 17 v3",
        "diagnostics" => "M2 12 h5 l3 -8 l4 16 l3 -8 h5",
        "partners" => "M5 13 v7 H2 v-7 z M5 14 l4 -2 l6 2 v2 h-5 m5 0 l5 -3 l2 2 l-7 5 H5 M12 10 l-4 -4 c-2 -3 2 -5 4 -2 c2 -3 6 -1 4 2 z",
        "settings" => "M3 7 h6 m4 0 h8 M3 17 h10 m4 0 h4 M9 7 a2 2 0 1 0 4 0 a2 2 0 1 0 -4 0 M13 17 a2 2 0 1 0 4 0 a2 2 0 1 0 -4 0",
        _ => throw new ArgumentOutOfRangeException(nameof(Key), Key, "设置行缺少图标")
    };
}

internal sealed record SettingTarget(Setting Row, Setting Entry, Setting Item, string Path, string[] Words);

internal sealed class SettingsCatalog
{
    public IReadOnlyList<(string Title, Setting[] Rows)> Groups { get; }
    private readonly List<SettingTarget> _targets = [];

    public SettingsCatalog(SettingsAccess access, bool order, bool mv, bool early)
    {
        var diagnostics = new Setting("diagnostics", "本机诊断", "诊断日志|本机诊断日志", "这台电脑的报错和日志");
        var account = new Setting("password", "我的账号", "管理密码|修改密码|退出登录|个人资料|播放与账号|播放设置|账号与成员|account-family",
            "个人资料与登录设备", Fields: [new("sessions", "登录设备", "我的设备|踢下线|移除登录设备")]);
        (string Title, Setting[] Rows)[] groups =
        [
            ("曲库", [
                new("library-sources", "曲库来源", "曲库服务器|更多曲库|音乐服务器|Subsonic|servers|整库接入", "接入音乐服务器", Tabs: [
                    new("feiniu", "飞牛音乐", "飞牛|局域网发现|访问码"), new("navidrome", "Navidrome"),
                    new("jellyfin", "Jellyfin", "API 密钥"), new("emby", "Emby", "API 密钥")]),
                new("folder", "音乐文件夹", "主文件夹|添加文件夹|未收录文件", "管理扫描目录"),
                new("folders-view", "文件夹视图", "按目录浏览|显示文件夹|目录树", "按目录浏览歌曲和 MV"),
                new("sync", "同步与扫描", "定时扫描|自动扫描频率|自动同步|立即扫描|立即同步|同步周期", "自动同步与手动扫描"),
                new("order", "来源顺序", "同一首歌几处都有时|重复|优先顺序", "同一首歌先用哪个来源"),
                new("lists", "收藏和歌单", "收藏与歌单|新歌单默认位置|复制收藏", "选择默认位置"),
                new("mv", "MV 文件夹", "视频文件夹", "管理视频目录")
            ]),
            ("播放", [
                new("experience", "使用模式", "体验模式|纯听|全功能", "切换使用模式"),
                new("quality", "音质", "音质与音效|本机音质|网页播放|在家音质|在外音质|原文件|码率|播放设置|播放与账号|编码|转成|MP3", "本机音质",
                    Fields: access.Manage ? [new("cast-format", "投屏格式", "电视|投屏|投放|无损转 MP3"), new("online-quality", "在线音质", "省流量")] : []),
                new("output", "音频输出", "声卡|本机输出设备", "本机输出设备", Fields: [
                    new("exclusive", "WASAPI 独占", "独占输出|采样率"), new("gain", "响度均衡", "ReplayGain"), new("fade", "切歌淡化")]),
                new("eq", "均衡器", "音效|音质与音效|音效预设|原声对比|前级增益|立体声场", "调整音效"),
                new("preload", "预加载与缓存", "提前准备下一首|临时缓存上限|清理预缓存|清理临时预缓存", "下一首与临时预缓存",
                    Fields: [new("preload-time", "播放缓冲", "网络状况|弱网|常规|预加载时机")]),
                new("local-cache", "本机下载与缓存", "我的下载|缓存与下载|离线下载与缓存|播放缓存上限|下载保存位置|下载原件", "下载任务与保存位置"),
                new("playing", "连续播放", "语音与点歌|speaker-voice|单曲播完|随机音乐来源|按列表播放", "单曲播完后",
                    Fields: [new("hours", "音箱自动续播时长", "最长放多久")]),
                new("timer", "睡眠定时", "定时关闭|播完这首|倒计时|取消定时", "为当前输出定时暂停"),
                new("lyrics", "歌词与画面", "歌词大小|字号|字幕|双语|显示译文|舞台背景|舞台封面|舞台音波|舞台歌词样式", "播放页的文字和舞台",
                    Fields: [new("bubbles", "热评气泡", "飘在画面上"), new("motion", "画面动效", "水面与动画档位|播放页动态效果|常亮")]),
                new("desktop-lyrics", "桌面歌词", "桌面悬浮歌词|歌词穿透|锁定桌面歌词|桌面歌词配色", "悬浮歌词窗口")
            ]),
            ("小爱音箱", [
                new("xiaomi", "小米账号", "音箱连接|小米账号与取歌地址|speaker-link|关联账号|扫码登录", "登录和关联"),
                new("address", "音箱取歌地址", "取歌地址|音箱地址|音箱连接|小米账号与取歌地址|speaker-link|回连检测", "音箱访问这台服务器的地址"),
                new("speakers", "音箱", "音箱与接管|更多音箱|音箱与闹钟|压制|接管模式|接入模式|压住小爱的回答|WMA 转 MP3|无损转 MP3|接管测试", "同步、接管与按台转码"),
                new("stereo", "立体声组合", "主副音箱|立体声|配对音箱", "组合两台音箱并试听"),
                new("alarms", "音乐闹钟", "闹钟|音箱与闹钟|响铃|工作日|调休|法定节假日", "设置时间和响铃歌曲"),
                new("speaker-voice", "语音与点歌", "", "听歌识别与非音乐放行词", Tabs: [
                    new("listen", "听歌识别", "睡眠时段|读取间隔|多久读一次|限流"),
                    new("non-music", "非音乐放行词", "非音乐放行|放行关键词|内置放行词")]),
                new("ai", "AI 问答", "语音问答|大模型|MiMo|回答模型", "模型、声音与启用音箱", Fields: [
                    new("ai-prompt", "说话方式", "说话风格|助手身份"), new("ai-voice", "播报声音", "语音模型|音色"),
                    new("ai-music", "找歌与点歌", "AI 点歌"), new("ai-devices", "启用音箱", "进入口令|继续收音"), new("ai-history", "运行记录")]),
                new("say", "怎么说", "AI 点歌|口令|点歌示例", "示例和口令测试"),
                new("flow", "流转", "听歌动态|实时点歌流转|点歌记录|试一句", "查看点歌经过"),
                new("announce", "传声", "对讲|播报|提示音|传声音量", "在家里的音箱上播一句话")
            ]),
            ("找歌", [
                new("sources", "在线音源", "外部找歌|find-sources|在线音源与热评|comments|会员|VIP|会员优先|网易云音乐|补全封面和歌词", "在线平台和网易云登录"),
                new("members", "显示会员歌曲", "会员|VIP", "在线搜索和闹钟选歌"),
                new("servers", "Subsonic 服务器", "音乐服务器|Subsonic|外部找歌|find-sources|sources|添加服务器|自定义角标|缓存格式", "按需搜索音乐服务器"),
                new("acquire", "转存", "下载转存|转存与热评|find-extra|转存任务", "转存任务与保存规则",
                    Fields: [new("acquire-rules", "转存设置", "存到哪里|内嵌封面|内嵌歌词"), new("acquire-quality", "转存音质")]),
                new("comments", "歌曲热评", "转存与热评|find-extra|在线音源与热评|翻唱版", "全家的歌曲热评")
            ]),
            ("设备与安全", [
                new("connection", "连接", "连接服务器|当前线路|切换服务器|重新登录", "服务器与当前线路",
                    Fields: access.Manage ? [new("away", "在外地址", "在外连接|在外面也想听|公网地址|服务器与成员|曲库连接")] : []),
                new("me", "这台设备", "设备名称", "设备名称"),
                new("appearance", "外观", "外观与窗口|外观与主题|窗口材质|日间主题|夜间主题|跟随系统", "主题与窗口",
                    Fields: [new("close", "关闭主窗口时", "托盘"), new("mini", "迷你播放器", "迷你播放器置顶"), new("queue", "独立播放队列", "队列窗口置顶"), new("shortcuts", "快捷键", "全局快捷键|窗口内快捷键|恢复默认快捷键")]),
                access.Family ? new("account-family", "账号与成员", "", "个人资料与家庭成员", Tabs: [
                    account, new("family", "家庭成员", "家庭成员与权限|闹钟授权|添加成员|重设密码" + (access.User.CanChangeMode ? "|成员播放权限" : ""))]) : account,
                new("brand", "界面形象", "家庭形象|自定义图片", "全家共用"),
                new("tv", "电视和投放", "电视|投屏|投放|配对码|DLNA|Chromecast", "配对电视和发现设备"),
                new("automation-push", "联动与推送", "联动与推送音频", "家庭联动、事件和音频", Tabs: [
                    new("home", "Home Assistant", "HA|家庭联动"), new("hooks", "事件推送", "Webhook|推送目标|消息模板"),
                    new("push", "推送音频", "插播音频|对讲|播报|免打扰")]),
                new("ops-storage", "空间与维护", "storage", "服务器缓存、日志和备份", Tabs: [
                    new("storage", "缓存与空间", "服务器缓存上限|线上听过的歌留一份|转码文件|清空缓存"),
                    diagnostics,
                    new("logs", "运行日志与诊断", "运行日志|日志与诊断|服务端诊断|日志级别|诊断包"),
                    new("backup", "备份与恢复", "配置备份与恢复|导出备份|导入恢复")]),
                .. access.Manage ? Array.Empty<Setting>() : [diagnostics]
            ]),
            ("", [new("about", "关于", "关于 TrackFerry|版本与更新|当前版本|应用更新|检查更新", "版本与更新", Fields: [
                .. access.Manage ? new Setting[] { new("update", "服务端更新", early ? "抢先更新" : ""), new("update-proxy", "更新代理", "设置代理") } : [],
                new("downloads", "下载客户端", "所有版本|iOS 内测"), new("community", "赞赏与交流", "微信群|QQ群"), new("partners", "同路人", "登船证", "心意榜和登船证")])])
        ];

        Groups = groups.Select(g => (g.Title, Rows: g.Rows.Where(r => access.Allows(r.Key) &&
            (r.Key != "mv" || mv) && (r.Key != "order" || order)).ToArray())).Where(g => g.Rows.Length > 0).ToArray();
        foreach (var (group, rows) in Groups)
        foreach (var row in rows)
        {
            if (row.Key == "library-sources") Add(row, row);
            foreach (var entry in row.Tabs ?? [row])
            {
                Add(entry, entry);
                foreach (var field in entry.Fields ?? []) Add(entry, field);
            }

            void Add(Setting entry, Setting item)
            {
                var path = string.Join(" › ", new[] { group, row.Title, entry != row ? entry.Title : "", item != entry ? item.Title : "" }.Where(t => t != ""));
                var deck = row.Tabs != null && row.Key != "library-sources";
                var words = new[] { item.Key, item.Aliases, deck ? row.Key : "", deck ? row.Aliases : "",
                    group == "小爱音箱" ? "音箱与语音" : "" };
                _targets.Add(new(row, entry, item, path, string.Join('|', words).Split('|', StringSplitOptions.RemoveEmptyEntries)));
            }
        }
    }

    public SettingTarget? Find(string key) =>
        _targets.FirstOrDefault(t => t.Item.Key == key.Replace('_', '-')) ??
        _targets.FirstOrDefault(t => t.Row.Key == key.Replace('_', '-')) ??
        _targets.FirstOrDefault(t => t.Words.Contains(key, StringComparer.OrdinalIgnoreCase));

    private static string Normalize(string s) => new(s.Normalize(NormalizationForm.FormKC).ToLowerInvariant()
        .Where(c => !char.IsWhiteSpace(c) && !"-_‐‑–—".Contains(c)).ToArray());

    public IEnumerable<SettingTarget> Search(string query)
    {
        var keys = query.Split((char[]?)null, StringSplitOptions.RemoveEmptyEntries).Select(Normalize).Where(k => k.Length != 0).ToArray();
        if (keys.Length == 0) return [];
        var exact = string.Concat(keys);
        return _targets.Select(t =>
        {
            var title = Normalize(t.Item.Title);
            var words = t.Words.Select(Normalize).ToArray();
            var path = Normalize(t.Path);
            var score = !keys.All(k => path.Contains(k) || words.Any(w => w.Contains(k))) ? -1
                : title == exact ? 0 : words.Contains(exact) ? 1
                : words.Append(title).Any(w => w.StartsWith(exact, StringComparison.Ordinal)) ? 2 : 3;
            return (t, score);
        }).Where(m => m.score >= 0).OrderBy(m => m.score).Select(m => m.t);
    }
}
