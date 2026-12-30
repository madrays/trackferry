# TrackFerry 安卓原生端

[文档首页](../docs/README.md) · [上一篇 · 使用](../docs/usage.md) · [下一篇 · Windows](../windows-native/README.md)

在网页「设置 → 关于 → 下载客户端」下载 `trackferry-android-<版本>.apk`。[连接与更新](../docs/usage.md#安装与更新原生客户端)

<img src="../docs/images/poster-android.webp" alt="安卓手机的「此刻」播放《葡萄成熟时》，后面是曲库专辑墙" width="100%">

手机播放或连接出错时，到「更多 → 诊断日志」导出本机记录。检查并去掉个人信息后，再到 [Issues](https://github.com/madrays/trackferry/issues) 反馈。

安卓原生客户端使用 Jetpack Compose。支持 Android 8.0（API 26）及以上，一个安装包同时带 64 位和 32 位 ARM 原生库。包名沿用旧的手机应用 `com.trackferry.app`，覆盖安装后保留原来填的服务器地址，重新登录一次即可。

## 能做什么

- 曲库、搜索、榜单、歌单、收藏、热评，和网页同一套数据。
- 在线搜索和闹钟的「指定单曲」共用「显示会员歌曲」开关，默认关闭，按账号、服务器和沙盒模式分别记住。曲库不受影响。打开后可以看到会员歌曲，受限或失效的在线歌曲仍不能播放或选作闹钟。
- 在「曲库 → 按文件夹浏览」里可以一起筛选本层歌曲和 MV。没配到歌曲的视频也能直接看，选集跟着筛选结果走。文件夹里的视频只在手机上播放，不控制音箱或电视。
- 本机播放：Media3 后台播放，通知栏、锁屏和耳机都能控制；也能推到音箱、电视、DLNA、Chromecast，并双向接力。
- 在「设置 → 播放 → 音质」选择 320k、192k 或 128k 后，可以在「转成」里选 AAC 或 MP3。曲库歌曲需要省流转码时，本机播放和下一首预加载都用这个偏好，实际格式取决于服务端能否转码。
- [普通 WMA](../docs/configuration.md#普通-wma-歌曲) 的本机播放、下一首预加载和离线保存都用 MP3 320k。下载原件仍是 `.wma`，不能拿它替代手机离线副本。飞牛 CUE 分轨和独立 DTS 用核对过的 MP3 单曲。
- 全功能模式的管理员可在「音箱」里点开已启用的音箱，单独打开「WMA 转 MP3」。默认关，与「无损转 MP3」互不影响。旧服务端没有这项时不显示。
- 离线播放时，如果手机上没有当前音质的文件，会找同一首歌已下载完整、能播放的其他音质。正在使用的预缓存读不了时也会这样找。联网后再点歌，仍按选好的音质播放。
- 在「设置 → 播放 → 预加载与缓存」调整本机缓冲。纯听模式从「更多 → 播放设置」进入。弱网档会给正在播放的网络音频多留一些缓冲。
- 默认只在非计费网络上提前准备下一首曲库歌曲，网络计费情况未知时也会等。可关闭或允许移动数据。系统省流量和已有的无损下载限制优先。在线歌曲、随机顺序尚未确定、文件过大或长度未知时，等切歌再取流。
- 手动下载优先。下一首还没开始取流时，会等下载结束，当前歌曲的剩余时间和缓冲都足够才尝试预加载。
- 临时预缓存默认上限 64 MB，可选 32 或 128 MB。断网后从「最近播放」重选当前曲，可以继续用正在播放的预缓存。清理会取消待播预取，保留离线下载，当前播放项使用的文件到下次选歌时释放。
- 局域网自动发现服务端（`_trackferry._tcp`），断网时本机曲库照样能翻。
- 家庭成员各自登录，管理员能看到的设置更多。
- 「设置 → 版本与更新」里更新这台手机，管理员还能顺手更新服务端。安装包先核对发布签名，再交给系统安装。

<p align="center">
  <img src="../docs/images/frame-a-now.webp" alt="「此刻」里的《葡萄成熟时》歌词和播放控制" width="32%">
  <img src="../docs/images/frame-a-library.webp" alt="曲库的搜索框、按文件夹浏览入口和专辑墙" width="32%">
  <img src="../docs/images/frame-a-charts.webp" alt="热歌榜首是《葡萄成熟时》，可选「只看曲库有的」" width="32%">
</p>

## 技术栈

| 部分 | 用的是 |
| --- | --- |
| 界面 | Kotlin、Jetpack Compose，液态玻璃用 Haze 模糊 |
| 播放 | AndroidX Media3（ExoPlayer、MediaSession） |
| 网络、曲库同步、播放策略 | Rust [`tf-core`](../native-core)，经 JNI 调用，与 Windows 端共用 |
| 设计令牌 | `design/tokens.json` 生成的 `DesignTokens.kt`，不手改 |

## 构建与测试

需要 JDK 17、Android SDK 36、Rust 与 `cargo-ndk`。版本号读自仓库根目录的 `VERSION`，versionCode 取 `(主×10000 + 次×100 + 修订)×10`，比旧的网页壳应用大，可以直接覆盖。

```sh
./gradlew testDebugUnitTest      # 单元测试、布局与设计一致性
./gradlew assembleRelease        # 自动编译两种 ARM 架构的 tf-core
```

在仓库根目录执行 `scripts/verify.sh native android` 验证 JNI 与桌面端的共享行为和单元测试。安卓的 `buildReleaseCore` 任务依赖 Rust 源码、锁文件、字表和验签公钥。更换 SDK 或 NDK 后可用 `./gradlew buildReleaseCore --rerun-tasks` 强制重编。

分发和实测一律用 Release 包，Debug 包没开 R8，帧率和启动耗时不代表正式版。正式包用 `../.private/trackferry-app.properties` 指向的密钥签名，密钥不进 Git；发版由 `scripts/publish.sh` 构建、核对签名并上传。

改界面前先读 [AGENTS.md](AGENTS.md)：颜色、尺寸、字号一律引用设计令牌，提交时 `design/parity/literals.mjs` 会拦新增的写死数值。测试只连本地假服务。
