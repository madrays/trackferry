# TrackFerry Windows 原生端

[文档首页](../docs/README.md) · [上一篇 · 安卓](../android-native/README.md) · [下一篇 · 电视](../android-tv/README.md)

在网页「设置 → 关于 → 下载客户端」下载 Windows 安装包。[连接与更新](../docs/usage.md#安装与更新原生客户端)

<img src="../docs/images/poster-windows.webp" alt="Windows 的沉浸舞台显示《葡萄成熟时》的封面和歌词，后面是曲库窗口" width="100%">

排查这台电脑的播放或连接问题时，用「本机诊断日志」。排查服务器问题时，导出[服务端诊断包](../docs/usage.md#备份和诊断)。检查并去掉个人信息后，再到 [Issues](https://github.com/madrays/trackferry/issues) 反馈。

Windows 10（2004）及以上的桌面客户端，按当前用户安装，不需要管理员权限。发版提供 x64 安装包 `trackferry-windows-<版本>-x64-setup.exe`。首次安装若看到「已保护你的电脑」，核对文件来源后点「更多信息」→「仍要运行」。

## 能做什么

- 「此刻」首页、曲库、榜单、歌单、收藏、热评、沉浸舞台，和网页同一套数据。
- 搜索页的「在线聚合」和闹钟单曲搜索共用「显示会员歌曲」开关，默认关闭。这台电脑按服务器和用户分别记住选择。打开后能看到标为会员或付费的歌曲，仍不能播放或选作闹钟。曲库、歌手和专辑不受影响。
- 本机通过 WASAPI 出声，或推到音箱、电视、DLNA、Chromecast，并双向接力。
- 在「设置 → 播放 → 音质」选择「原文件」后，如果系统有 WMA 解码器，且能用当前声卡共享播放，曲库里的[普通 WMA 歌曲](../docs/configuration.md#普通-wma-歌曲)就先放原件。遇到明确的格式或解码错误，这首歌会尝试一次兼容 MP3。独占输出、缺少解码器或选择较低音质时直接请求兼容 MP3 320k。预加载和播放用同一选择。
- 右键歌曲选「离线缓存」，或在歌单、专辑里批量缓存时，按当前输出和音质保存可播放的 WMA 原件或兼容 MP3。离线播放原件仍需要解码器。换到独占输出后，如果只存了原件，联网再缓存一次就能另存 MP3。
- 指定下载原件会保留 `.wma` 文件，按码率下载则保存对应码率的 MP3。「导出歌单」只保存 M3U8 或 JSON 清单。
- 全功能模式的管理员可以在「音箱 → 设备」或「设置 → 播放 → 音质」为放不了 WMA 的音箱单独勾选「WMA 转 MP3」。默认直接放原件，和「无损转 MP3」分开设置。旧服务端没有这项设置时不显示。
- 在「设置 → 播放 → 预加载与缓存」选择是否提前准备下一首。默认仅用非计费网络，网络费用不明时也会等待。选择「允许移动数据」仍遵守系统省流量和本机无损下载限制。
- 本首缓冲完整且播放稳定后，常规在还剩 60 秒内开始准备，弱网提前到 120 秒。只取确定会播的下一首。服务端不支持预取、歌曲太大或文件没取全时，切歌照常取流。
- 下一首已准备好且仍有效时，直接在原列表点它也能用这份文件。同一首歌连续排了两次，来源、版本和音质一致时，第二次播放可以复用这份文件。
- 临时预缓存可选 32、64 或 128 MB，默认 64 MB。异常退出后，重启时留下的临时文件计入已用空间，稍后自动清理。手动清理会停止本次预取，正在使用的文件留到换歌或停播时再释放。关闭预加载不影响正常缓冲和永久下载。
- 有 MV 的歌可以在播放页里看，用系统自带的解码器；缺解码器时先说明，歌不断。管理员还能在设置里管理 MV 文件夹，在歌曲菜单和看 MV 页里更换或取消 MV。
- 「曲库 → 文件夹」可直接看本层 MV，没配到歌曲的视频也能播放。筛选同时查找歌曲和 MV，播放器里的「选集」跟随筛选结果。看文件夹视频只会暂停本机音乐，音箱等设备继续播放。视频不会加入歌曲列表或听歌记录。
- 局域网自动发现服务端；先显示本机曲库快照，再在后台同步。
- 家庭成员各自登录；「设置 → 版本与更新」里更新这台电脑，管理员还能更新服务端。安装包先核对发布签名再运行。

<p align="center">
  <img src="../docs/images/frame-w-now.webp" alt="「此刻」里的本机播放、家中设备和随手翻到的歌" width="49%">
  <img src="../docs/images/frame-w-library.webp" alt="曲库的专辑墙和底部播放条" width="49%">
</p>

<p align="center"><img src="../docs/images/frame-w-stage.webp" alt="沉浸舞台左侧的圆形封面和右侧高亮的当前歌词" width="680"></p>

## 技术栈

| 部分 | 用的是 |
| --- | --- |
| 界面 | WinUI 3（Windows App SDK 1.6，免打包、自包含），.NET 8，Win2D |
| 核心 | Rust [`tf-core`](../native-core)（网络、曲库同步、播放策略，与安卓共用）和 `tf-audio-desktop`（WASAPI 音频引擎），经 P/Invoke 调用 |
| 安装器 | Inno Setup 6，见 `installer/` |

目录：`src/TrackFerry.CoreBridge` 是与界面无关的数据和状态层，`src/TrackFerry.Desktop` 是界面，`tests/` 是单元测试。

## 构建与测试

在 Windows 上需要 .NET 8 SDK、Rust（MSVC）和 Inno Setup 6：

```powershell
dotnet test tests\TrackFerry.Desktop.Tests
installer\build.ps1 -ToolchainRoot D:\toolchain   # 编 Rust 核心、发布应用、打安装包
```

界面颜色来自 `design/tokens.json` 生成的 `Design/DesignTokens.cs` 与 `Design/ThemeResources.xaml`，不手改。测试只连本地假服务。

### 图标与动效

窗口默认使用 WinUI 3 的透明磨砂。主题面板可切换为云母或纯净实色，重启后保留选择。窗口材质和内容面板的着色强度在 `Services/WindowMaterial.cs` 中分别设置。

`icons/pairs.mjs` 为每个操作定义同一语义的静止态和动作态。播放、收藏、静音等跟随实际状态，一次性操作响应悬停、键盘聚焦和按下。系统关闭动画时直接切到目标图形。

修改路径时在 `windows-native/icons` 下执行 `npm ci`、`npm run generate` 和 `npm test`。生成器使用 `morphicons/react` v2 的 `MorphIcon` 采样路径并验证插值结果，把矢量坐标和弹簧参数写入 `Controls/IconPaths.g.cs`。提交时一并保留生成文件。WinUI 在本机绘制，日常编译和运行无需 Node 或 WebView。
