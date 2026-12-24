<div align="center">

<img src="docs/images/poster-hero.webp" alt="TrackFerry · 家里的喇叭，都听你的。手机翻曲库，电脑同步显示《Mojito》的歌词" width="100%">

**家里会出声的东西，从今天起听同一个人的。**

[快速开始](#快速开始)　·　[文档](docs/README.md)　·　[下载](https://github.com/madrays/trackferry/releases/latest)　·　[交流群](https://qm.qq.com/q/BiVvUNeUiA)

<p align="center"><a href="https://github.com/madrays/trackferry/releases"><img src="https://img.shields.io/github/v/release/madrays/trackferry?style=flat-square&amp;logo=github&amp;label=TrackFerry&amp;labelColor=142c38&amp;color=f8c27e" height="18" alt="最新版本"></a>&nbsp;<a href="https://hub.docker.com/r/madrays/trackferry"><img src="https://img.shields.io/docker/pulls/madrays/trackferry?style=flat-square&amp;logo=docker&amp;logoColor=white&amp;label=Docker&amp;labelColor=142c38&amp;color=8fd3d6" height="18" alt="Docker 拉取次数"></a>&nbsp;<a href="LICENSE"><img src="https://img.shields.io/badge/License-MIT-b7e4c7?style=flat-square&amp;labelColor=142c38" height="18" alt="MIT 许可"></a></p>

<p align="center"><sub>飞牛应用中心搜 TrackFerry · Docker <a href="#快速开始">三条命令快速开始</a></sub></p>

</div>

TrackFerry 是住在 NAS 里的家庭点歌服务。<br>对小爱点歌，或直接用手机、电脑、电视听。<br>有现成的曲库就接上，一个音乐文件夹也行。

<a name="一句话三秒钟"></a>

<img src="docs/images/poster-flow.webp" alt="试说「播放陈奕迅的你的背包」，金线标出曲库命中的路径" width="100%">

**「播放陈奕迅的你的背包。」** 打开[流转](docs/usage.md#一首歌怎么选出来)，看它怎么分出歌手和歌名，最后选了哪一版。

<img src="docs/images/poster-library.webp" alt="作者家里的 34,023 首歌合在一面专辑墙上" width="100%">

飞牛音乐、Navidrome、Jellyfin、Emby 和音乐文件夹可以一起开。同一录音只列一行，你来定[先放哪一份](docs/usage.md#曲库从哪来)。

<img src="docs/images/motion-lyrics.webp" alt="网页播放《Mojito》，封面旁的歌词随歌声滚动、高亮" width="100%">

**想再听刚才那句？** 点那行歌词。自带每个字的时间就逐字点亮，只有行时间就逐句走。[换歌词或校准时间](docs/usage.md#歌词格式和选用顺序)

<img src="docs/images/poster-speakers.webp" alt="电脑和手机上的小爱音箱列表，显示在线状态和接管模式" width="100%">

厨房听歌，卧室讲故事，各放各的。先选[观察](docs/usage.md#音箱的三种模式)，看看它打算放哪首，满意了再让它接管。

<img src="docs/images/poster-everywhere.webp" alt="Windows 电脑、Android TV 和安卓手机都在显示《葡萄成熟时》，旁边是小爱音箱" width="100%">

从厨房走到沙发，点[切换输出](docs/usage.md#切换输出)，把这首歌和后面排的歌一起交给电视。小爱能接到哪一秒，要看音箱和音频是否支持定位。

<img src="docs/images/poster-charts.webp" alt="热歌榜的曲库匹配结果，电脑截图中排第一的是《两难》，手机截图中是《葡萄成熟时》" width="100%">

把今天的热歌榜存成歌单，明天换榜也能接着听。想补齐收藏，就导出[缺歌清单](docs/usage.md#榜单和网易云歌单)。

<img src="docs/images/poster-themes.webp" alt="同一首《Mojito》在夜渡深青、玄墨纯黑、晨雾青和暖宣纸四种主题下的播放页" width="100%">

白天用暖宣纸，熄灯后换玄墨纯黑。给网页[挑好日间和夜间主题](docs/usage.md#日间和夜间主题)，它就能跟着系统换。

<img src="docs/images/poster-brand.webp" alt="八种界面形象，包括纸船、唱盘、锦鲤、卡带、音符、小猫、耳机和声波" width="100%">

进度条上的锦鲤可以换成听歌小猫。也可以上传自家猫的照片，[让它陪全家听歌](docs/usage.md#界面形象)。

<img src="docs/images/poster-home.webp" alt="Home Assistant、开放接口和事件推送把音箱接入家庭自动化" width="100%">

门铃响了，音箱插播一声提醒，再接着唱。用 [Home Assistant](docs/homeassistant.md#打开) 编排自动化，或直接[推送一段音频](docs/usage.md#推送音频)。

## 功能

### 找到想听的

- <a name="&#xfe0f;-开口点歌"></a>[语音点歌](docs/usage.md#能听懂的说法)　点歌手、专辑、收藏、歌单、文件夹或榜单，也能换版本、纠正听错的字。
- <a name="-几家曲库一个曲库"></a>[合并曲库](docs/usage.md#曲库从哪来)　自定来源顺序，首选连不上就换另一家的同一录音。
- <a name="-在线补歌"></a>[在线补歌](docs/usage.md#在线补歌)　Subsonic、酷我、酷狗、咪咕、网易云分别开关。登录自己的网易云，会员能听的也能放。
- <a name="-榜单"></a><a name="&#xfe0f;-网易云歌单"></a>[榜单与网易云歌单](docs/usage.md#榜单和网易云歌单)　四家平台各四张榜，可只听曲库已有的歌。网易云歌单每天同步。
- <a name="&#xfe0f;-收藏和歌单"></a>[收藏和歌单](docs/usage.md#收藏和歌单)　合并收藏，指定写入位置，批量加歌、改名、换封面。
- <a name="-歌单搬家"></a>[歌单搬家](docs/usage.md#导入和导出歌单)　导入前先看匹配结果，自建歌单和收藏可以一起打包。

### 放到想听的地方

- <a name="-压住小爱"></a><a name="-多台音箱"></a>[小爱音箱](docs/usage.md#压住小爱的回答)　逐台选模式，三种办法压住回答，聊完接着唱。
- <a name="-电视端"></a><a name="-投放"></a>[电视](android-tv/README.md#用法)与[投放](docs/configuration.md#投放到-dlna--chromecast)　遥控器搜歌看词，DLNA、Chromecast 交给服务器控制，掉线重连，不抢别的应用。
- <a name="-接力"></a><a name="-从手机继续到电视"></a>[接力](docs/usage.md#切换输出)　把歌曲、进度、队列和播放方式带到下一台设备。
- <a name="&#xfe0f;-真实音质"></a>[实际音质](docs/usage.md#音质和版本)　看格式和码率，原地换版本，音箱放不了无损可[转 MP3](docs/configuration.md#无损转-mp3)。
- <a name="-连续播放"></a>[连续播放](docs/usage.md#连续播放)　插到下一首、整单连播、随机接歌，故事按集数[记住进度](docs/usage.md#睡前故事从昨天那一集接着听)。
- <a name="-原生客户端"></a><a name="-在家在外都能听"></a>[安卓和 Windows](docs/usage.md#安装与更新原生客户端)　自动发现服务器，后台播放，锁屏和耳机控制。[在外面听](docs/usage.md#在外面也想听)可自动换地址、分开选音质。

### 一家人一起用

- <a name="-家庭成员"></a>[家庭成员](docs/usage.md#家庭成员与权限)　各自登录，共用收藏和歌单，分配歌单管理者和闹钟权限。
- <a name="-音乐闹钟"></a>[音乐闹钟](docs/usage.md#音乐闹钟)　用单曲、收藏、歌单或榜单叫醒你，认工作日和调休。
- <a name="&#xfe0f;-传声"></a><a name="-ai-问答实验性"></a>[传声](docs/usage.md#传声)　按住说「吃饭了」，让几台音箱都播一遍。[AI 问答](docs/usage.md#ai-问答实验性)可接自己的模型，聊天或凭歌词猜歌。
- <a name="-home-assistant"></a><a name="-事件推送"></a>[智能家居](docs/homeassistant.md#能做什么)　翻曲库、点歌、播报，给 Music Assistant 当播放器。[事件推送](docs/usage.md#事件推送)把播放、缺歌等消息发到群里或 Webhook。
- <a name="-缓存与空间"></a>[缓存与空间](docs/usage.md#缓存与空间)　线上歌、转码和封面共用上限，默认 4 GB，可分类清空。
- <a name="&#xfe0f;-一键更新"></a>[更新与退回](docs/deployment.md#更新与退回)　支持页面更新的版本会验签，新程序起不来会自动退回。

<a name="几个常用例子"></a>

**试试这两句**　「收藏这首」→「加到通勤歌单」。只想写到一家，就说「加到飞牛的通勤歌单」。[看看还能怎么说](docs/usage.md#能听懂的说法)

## 整体结构

你用小爱、手机、电脑或电视点歌，NAS 上的 [TrackFerry](docs/architecture.md#点歌流程) 先查自家曲库，再按需找线上版本，把歌送到你选的设备。

<details>
<summary>展开看完整结构图</summary>

<p align="center">
  <img src="docs/images/topology.webp" width="510" alt="歌从哪里来：飞牛音乐、Navidrome、Jellyfin、Emby 曲库服务器，可同时挂载的音乐文件夹，四家榜单和网易云歌单，四家在线平台与 Subsonic 服务器。谁来发号施令：对小爱说‘播放潮汐’，手机或电脑（第 2 端）的网页、安卓或 Windows 原生应用，点歌看歌词的电视应用（第 3 端），接入自动化的 Home Assistant 媒体播放器。中间是 NAS 上一个 Docker 容器里的 TrackFerry 服务端（第 1 端），负责听懂口令、层层找歌、压住小爱、断点续播、下一首排队、连播与随机、换版本、接力换设备、多曲库合一、收藏与歌单、缺歌清单、缓存与空间、事件推送、AI 问答和验签自更新。声音落在各放各的小爱音箱、装了 TrackFerry 的电视、DLNA 功放音响或电视盒子、用 Google 投放协议的 Chromecast，也能从手机或电脑本机直出，或经 AirPlay、Cast 播放。">
</p>

[服务端](docs/architecture.md)用 Go 和 SQLite，内置 React 网页。安卓和 Windows 共用 [Rust 核心](native-core/README.md)，[电视端](docs/android-tv.md)用 Compose for TV 和 Media3。

</details>

## 界面

网页和安卓手机、电视、Windows 客户端的截图均为实拍，已脱敏。封面、歌手照、音乐平台图标和歌词都做了模糊处理，歌词只保留正在唱的一句。版权归各自权利人。点图可放大。

<a name="-手机口袋里的总控台"></a>

### 手机网页

<p align="center">
  <img src="docs/images/frame-m-now-dark.webp" alt="深色播放页《Mojito》" width="32%">
  <img src="docs/images/frame-m-library.webp" alt="曲库专辑封面墙" width="32%">
  <img src="docs/images/frame-m-now-light.webp" alt="浅色播放页《稻香》" width="32%">
</p>

<p align="center">
  <img src="docs/images/frame-m-flow.webp" alt="试一句的流转路径" width="32%">
  <img src="docs/images/frame-m-queue.webp" alt="《七里香》专辑的播放列表，正在播放《我的地盘》" width="32%">
  <img src="docs/images/frame-m-output.webp" alt="切换输出的设备列表" width="32%">
</p>

<details>
<summary>展开看更多手机网页（5 张）</summary>

<p align="center">
  <img src="docs/images/frame-m-lyrics.webp" alt="当前歌词与进度" width="32%">
  <img src="docs/images/frame-m-speakers.webp" alt="音箱列表与立体声组合" width="32%">
  <img src="docs/images/frame-m-search.webp" alt="按歌手、专辑、歌曲搜索" width="32%">
</p>

<p align="center">
  <img src="docs/images/frame-m-charts.webp" alt="手机热歌榜首是《葡萄成熟时》，歌曲旁标有来源" width="32%">
  <img src="docs/images/frame-m-settings.webp" alt="按类别查看设置" width="32%">
</p>

</details>

<a name="&#xfe0f;-电脑同一套更宽"></a>

### 电脑网页

<p align="center">
  <img src="docs/images/frame-d-now-dark.webp" alt="深色播放页《Mojito》" width="49%">
  <img src="docs/images/frame-d-library.webp" alt="曲库专辑墙" width="49%">
</p>

<p align="center">
  <img src="docs/images/frame-d-flow.webp" alt="试一句的流转与耗时" width="49%">
  <img src="docs/images/frame-d-album.webp" alt="《七里香》专辑曲目" width="49%">
</p>

<details>
<summary>展开看更多电脑网页（8 张）</summary>

<p align="center">
  <img src="docs/images/frame-d-now-light.webp" alt="浅色播放页《稻香》" width="49%">
  <img src="docs/images/frame-d-search.webp" alt="搜索周杰伦的结果" width="49%">
</p>

<p align="center">
  <img src="docs/images/frame-d-artist.webp" alt="陈奕迅的专辑" width="49%">
  <img src="docs/images/frame-d-charts.webp" alt="电脑热歌榜首是《两难》，曲库已有 31 首" width="49%">
</p>

<p align="center">
  <img src="docs/images/frame-d-say.webp" alt="「怎么说」把「我想听原野是我家」分成口令和歌名" width="49%">
  <img src="docs/images/frame-d-speakers.webp" alt="音箱和立体声组合" width="49%">
</p>

<p align="center">
  <img src="docs/images/frame-d-speaker.webp" alt="单台音箱的接管和转码选项" width="49%">
  <img src="docs/images/frame-d-settings.webp" alt="各类设置和曲库来源" width="49%">
</p>

</details>

<a name="-电视大屏也归它管"></a>

### 原生客户端

[安卓手机](android-native/README.md) · [Windows](windows-native/README.md) · [Android TV](android-tv/README.md)

<p align="center">
  <img src="docs/images/poster-android.webp" alt="安卓手机的「此刻」播放《葡萄成熟时》，后面是曲库专辑墙" width="32%">
  <img src="docs/images/poster-windows.webp" alt="Windows 的沉浸舞台显示《葡萄成熟时》的封面和歌词，后面是曲库窗口" width="32%">
  <img src="docs/images/poster-tv.webp" alt="Android TV 播放《葡萄成熟时》，左侧是封面和频谱，右侧是同步歌词" width="32%">
</p>

## 快速开始

**飞牛 fnOS**　在应用中心安装 TrackFerry，点桌面图标就能看到初始化码。也可以[手动安装 FPK](fnos-app/README.md#安装和首次打开)。

**Docker**　在 NAS 上下载部署文件、启动服务，从日志里取初始化码。

```sh
mkdir -p trackferry && cd trackferry && curl -fLO https://raw.githubusercontent.com/madrays/trackferry/main/compose.yaml
docker compose up -d
docker compose logs trackferry
```

打开 `http://<NAS 地址>:18561`，填初始化码，设置管理密码。没有小爱就在下一步跳过关联小米账号。在「设置 → 曲库」连上一家曲库，进「搜索」点一首歌，先在本机听。网页打不开，先看 NAS 防火墙有没有放行 TCP 18561。

<details>
<summary><b>用音乐文件夹，或改端口、缓存盘</b></summary>

Docker 需要 Linux NAS 和 Compose v2。支持 amd64、arm64，另有未经实机验证的 armv7 镜像。没找到初始化码可执行 `docker exec trackferry /trackferry setup-code`。

网页默认用 TCP 18561，电视直连用 TCP 18562。要改端口，请看[配置](docs/configuration.md)。线上歌默认存进 `data/cache`，也可以[换到别的盘](docs/deployment.md#把听过的线上歌放到机械盘)。

用音乐文件夹时，编辑 `compose.yaml`，去掉 `volumes` 下音乐文件夹那一行开头的 `#`。把左边换成 NAS 上的实际路径，保留右边的 `:ro` 只读挂载。

```yaml
- /vol1/1000/Music:/music:ro
```

有好几个文件夹就一行挂一个，冒号右边各起一个不同的名字：

```yaml
- /vol1/1000/Music:/music:ro
- /vol2/1000/Live:/music-live:ro
- /vol3/1000/儿歌:/music-kids:ro
```

在文件所在目录再执行 `docker compose up -d`。到「设置 → 曲库 → 音乐文件夹」打开开关，主文件夹 `/music` 就能用了。再点「添加文件夹」，分别选 `/music-live` 和 `/music-kids`。

</details>

<details>
<summary><b>接管小爱音箱，或排查没声音的原因</b></summary>

登录小米账号，在「设置 → 小爱音箱 → 音箱取歌地址」填音箱能访问的 NAS 地址，点「保存并试一下」。老配置的 `TRACKFERRY_URL` 只提供初始值，网页保存的地址优先。

把音箱设为「观察」，说「播放晴天」，去「流转」看它找得对不对。先让其他程序退出对这台音箱的控制，再改成「接管」。**一只喇叭只能有一个神。**

**MP3 能放，FLAC 没声音？** 点开那台音箱，检查「无损转 MP3」。L05B、L05C、LX05、L16A 默认开启，能放无损的音箱可以关掉。

- 飞牛音乐、Navidrome、Jellyfin 和 Emby 可以在各自的服务器转码，用默认镜像即可。
- 音乐文件夹需要 ffmpeg。把 `compose.yaml` 的 `image` 改成 `madrays/trackferry:ffmpeg`，再执行 `docker compose up -d`。这个镜像要用命令更新。

[查看转码耗时、音质和限制](docs/configuration.md#无损转-mp3)

管理页打不开或音箱取不到歌，先查 TCP 18561。[按症状排查](docs/troubleshooting.md#接管了没出声)

</details>

<details>
<summary><b>装到手机、电脑和电视，接上功放</b></summary>

iPhone 用 Safari 打开，点「分享 → 添加到主屏幕」。安卓、Windows 和电视在网页「设置 → 关于 → 下载客户端」找对应版本。[安装与更新](docs/usage.md#安装与更新原生客户端) · [给家人开账号](docs/usage.md#给家人开账号)

电视打开应用选 NAS，再在「更多 → 电视和投放」里输入电视上的配对码。DLNA 和 Chromecast 也在这里打开。电视直连用 TCP 18562，HTTPS 反代走网页端口。自动发现用 UDP 5353，DLNA 搜索用 UDP 1900。[放行端口](docs/deployment.md#第四步放行端口)

</details>

<details>
<summary><b>更新</b></summary>

两种装法，更新方式不一样。

**Docker 部署**

“设置 → 关于”会提示新版本，点“更新”即可——它把新程序下载到 `data/update`，下次启动时接管，
镜像本身不动，起不来会自动退回旧版本。用的是 `ffmpeg` 镜像时没有这个按钮，用下面的命令更新。

也可以用命令：先备份 `data`，再在 `compose.yaml` 所在目录执行：

```sh
docker compose pull && docker compose up -d
```

**飞牛应用包（fnOS）**

在应用中心里更新，和别的应用一样：有新版时应用中心会提示，点更新即可。

不想等应用中心审核，就在「设置 → 关于」打开「抢先更新」，新版本一发布就能在页面里直接装；应用中心更新到同一版后自动换回去。

- 升级走应用中心，或抢先更新；
- 数据（管理密码、曲库索引、音箱设置、缓存）都保留，位置不变；
- 缓存目录如果放在你自己授权的目录里，升级也不会动它。

</details>

<details>
<summary><b>从源码构建</b></summary>

```sh
git clone https://github.com/madrays/trackferry.git && cd trackferry
```

修改 `compose.yaml` 后执行：

```sh
docker compose -f compose.yaml -f compose.build.yaml up -d --build
```

</details>

## 文档

| 使用 | 了解与参与 |
| --- | --- |
| 🚀 [部署教程](docs/deployment.md) | 🧭 [架构](docs/architecture.md) |
| 🗣️ [使用说明](docs/usage.md) | 🔌 [接口](docs/api.md) |
| 📱 [装到手机](docs/usage.md#装到手机或电脑桌面) | 🎧 [音箱的三种模式](docs/usage.md#音箱的三种模式) |
| 📺 [电视端](docs/android-tv.md) | 🔁 [连续播放](docs/usage.md#连续播放) |
| 📲 [原生客户端](docs/usage.md#安装与更新原生客户端) | 🐟 [飞牛应用包](fnos-app/README.md) |
| 🏠 [接入 Home Assistant](docs/homeassistant.md) | 🤝 [参与贡献](CONTRIBUTING.md) |
| ⚙️ [配置](docs/configuration.md) | 📝 [更新记录](CHANGELOG.md) |
| 🩺 [问题排查](docs/troubleshooting.md) | 💛 [致谢](docs/credits.md) |
| 🔐 [隐私与安全](docs/security.md) | 🔔 [事件推送](docs/api.md#事件推送) |
| 🚗 [在外面也想听](docs/usage.md#在外面也想听) | ⏰ [音乐闹钟](docs/usage.md#音乐闹钟) |
| 📦 [导入和导出歌单](docs/usage.md#导入和导出歌单) | 🧰 [备份和诊断](docs/usage.md#备份和诊断) |
| 🎵 [曲库从哪来](docs/usage.md#曲库从哪来) | 🤖 [AI 问答（实验性）](docs/usage.md#ai-问答实验性) |
| 🏆 [榜单和网易云歌单](docs/usage.md#榜单和网易云歌单) | ❤️ [收藏和歌单](docs/usage.md#收藏和歌单) |
| 📚 [故事歌单与跨设备进度](docs/usage.md#睡前故事从昨天那一集接着听) | 🔄 [更新与退回](docs/deployment.md#更新与退回) |

## 参与

<img src="https://tfapi.iuio.de/add55890/card.svg" alt="下一程 · 原生客户端：第一档 ¥500 已攒满，安卓 + Windows 原生端已经可以用了；下一档 iOS + Mac 原生端从 ¥1000 改成了 ¥3000；底下一栏是已经上船的同路人" width="100%">

第一档 ¥500 攒满了，谢谢每一位同路人：安卓和 Windows 原生端已经做出来，可以用了。下一档是 iOS + Mac，原定 ~~¥1000~~，现在是 **¥3000**——¥1000 是做安卓前拍脑袋定的，真做起来才知道：苹果年费、测试真机、四端一起维护，咖啡和头发都在超支。只好厚着脸皮改一改，见谅。已经攒下的每一分都算数。进度是实时的，收到赞赏那一刻就变，设置页“关于”里看到的是同一份数字。

问题和建议请提 [Issue](https://github.com/madrays/trackferry/issues)，改代码前看一下[贡献说明](CONTRIBUTING.md)。

<img src="docs/images/community.webp" alt="掌控喇叭的神：QQ 交流群 126231567，WX 支持码" width="100%">

<p align="center">
  <a href="https://qm.qq.com/q/BiVvUNeUiA"><img src="https://img.shields.io/badge/QQ_%E4%BA%A4%E6%B5%81%E7%BE%A4-126231567_%E4%B8%80%E9%94%AE%E5%8A%A0%E7%BE%A4-8fd3d6?style=for-the-badge&logo=tencentqq&logoColor=8fd3d6&labelColor=142c38" alt="QQ 交流群 126231567 一键加群"></a>
  <a href="https://tfapi.iuio.de/claim"><img src="https://img.shields.io/badge/%E8%80%81%E7%A5%96%E7%BE%A4-%E8%87%AA%E5%8A%A9%E5%85%A5%E7%BE%A4%20%2F%20%E6%94%B9%E5%90%8D%E7%89%87-f4c95d?style=for-the-badge&logo=wechat&logoColor=f4c95d&labelColor=142c38" alt="老祖群 自助入群 / 修改名片"></a>
</p>

想聊用法、交流折腾心得，扫左边进 QQ 交流群（群号 126231567），手机上也可以直接点上方徽章一键加群；觉得好用想请作者喝一杯，扫右边微信赞赏码，V50 随缘，音量随你。赞赏记录会登上[同路人](https://tfapi.iuio.de/claim)页，**累计满 20 元可凭微信单号自助领取 7 天微信「老祖群」二维码**（和同好深聊音箱玩法，群友需求优先琢磨），也可自助修改一次头像、留名与留言。设置页“关于”与“同路人”里也有对应入口。

<div align="center">

喜欢 TrackFerry 的话，点个 ⭐ 吧。

<a href="https://star-history.com/#madrays/trackferry&Date">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="https://api.star-history.com/svg?repos=madrays/trackferry&type=Date&theme=dark">
    <img src="https://api.star-history.com/svg?repos=madrays/trackferry&type=Date" alt="星标趋势" width="720">
  </picture>
</a>

</div>

## 同路人

TrackFerry 最早就是用了 [xiaomusic](https://github.com/hanxi/xiaomusic) 之后才想做的。现在 xiaomusic 停更了，作者 hanxi 转去做 Songloft，停更公告里还顺手推荐了 TrackFerry，感谢大佬抬一手 🙏

TrackFerry 不合用的话，这两个也值得看看：

<table>
<tr>
<td width="50%" align="center" valign="top">
<a href="https://github.com/songloft-org/songloft"><img src="https://raw.githubusercontent.com/songloft-org/songloft/main/docs/public/social-preview.png" alt="Songloft" width="100%"></a>
<h3>🎵 Songloft</h3>
<sub>xiaomusic 作者的新项目 · 插件化、无广告的音乐服务器</sub>
<br><br>
<a href="https://github.com/songloft-org/songloft"><img src="https://img.shields.io/github/stars/songloft-org/songloft?style=flat-square&logo=github&label=Stars&labelColor=142c38&color=8fd3d6" alt="Songloft 星标"></a>
<a href="https://songloft.hanxi.cc/"><img src="https://img.shields.io/badge/%E6%96%87%E6%A1%A3-songloft.hanxi.cc-b7e4c7?style=flat-square&labelColor=142c38" alt="Songloft 文档"></a>
</td>
<td width="50%" align="center" valign="top">
<a href="https://github.com/ziyang89/xiaoai-jukebox"><img src="https://raw.githubusercontent.com/ziyang89/xiaoai-jukebox/main/docs/screenshots/overview.png" alt="小爱点歌台" width="100%"></a>
<h3>🎤 小爱点歌台</h3>
<sub>XiaoAI Jukebox · 一只小爱，一屋子人一起点歌</sub>
<br><br>
<a href="https://github.com/ziyang89/xiaoai-jukebox"><img src="https://img.shields.io/github/stars/ziyang89/xiaoai-jukebox?style=flat-square&logo=github&label=Stars&labelColor=142c38&color=f8c27e" alt="小爱点歌台星标"></a>
<img src="https://img.shields.io/badge/%E4%BE%9D%E8%B5%96-0-f2a98f?style=flat-square&labelColor=142c38" alt="零依赖">
</td>
</tr>
<tr>
<td valign="top">

- 📚 自己就是曲库，管本地音乐，也能放视频
- 🧩 插件随便装，功能比我们多得多
- 📱 安卓、iOS、Windows、macOS、鸿蒙都有原生客户端
- 📺 还有 Kodi 插件，Xbox、Apple TV 上也能听
- 🎒 手机上不用服务器也能直接放

</td>
<td valign="top">

- 📲 手机扫码就能点，不用装 App
- 🗳️ 切歌要投票过半，谁也别想一人霸屏
- 👍 三个人点赞，这首就往前挪一位
- ⏰ 到点自动停，队列留着明天接着听
- 💬 带聊天室和点歌打榜，办公室里很热闹

</td>
</tr>
</table>

怎么选？

| | ⛴️ TrackFerry | 🎵 Songloft | 🎤 小爱点歌台 |
| --- | --- | --- | --- |
| 主要管 | 家里的喇叭谁来放 | 一整套音乐服务器 | 一只音箱大家一起点 |
| 歌从哪来 | 接现成的飞牛、Navidrome、Jellyfin、Emby、文件夹，没有再去网上找 | 自己管本地曲库，插件扩展 | 在线搜，播过的存到本地 |
| 在哪用 | 网页 + Android TV，安卓 / Windows 原生端 | 全平台原生客户端 + Kodi | 网页，扫码就进 |
| 适合 | 想让小爱、电视、功放乖乖听话 | 想要功能多、客户端全 | 办公室，或一家人抢一只音箱 |

## 版权与使用说明

TrackFerry 是面向个人与家庭的自托管本地音乐播放与管理工具，使用前请留意以下约定：

- **不提供音频内容**：TrackFerry 不内置、不托管、不分发任何音频或受版权保护的资源。
- **仅限合法自建与非商业自用**：仅用于管理个人合法获得的音乐文件、用户自行授权的账号，以及用户自行架设的标准 Subsonic / 媒体服务器（例如跨住处 NAS 之间的自建曲库同步）。缓存或同步到本地的文件仅限个人与家庭非商业自用，请勿公开传播或搭建对外公共服务。
- **第三方服务与责任自担**：用户自行接入的第三方服务器、公开接口及音频、封面、歌词内容的版权均归词曲作者、唱片公司与原平台所有。使用相关功能请遵守所在国家/地区的法律法规，因不当使用引发的法律责任由使用者自行承担，项目作者与贡献者不承担相关责任。
- **商标声明**：项目与文档中提及的品牌、平台与协议名称（如小米、小爱音箱、飞牛、Navidrome、Jellyfin、Emby、Subsonic、Home Assistant 等）均归各自权利人所有，仅用于兼容与互操作说明，与 TrackFerry 无关联、授权或背书关系。
- **隐私与数据**：所有账号凭据、曲库索引与播放记录均保存在你自己的设备上，详见[隐私与安全](docs/security.md)。
- **权利人反馈**：如版权或商标权利人认为本项目代码或文档存在不妥之处，请通过 [GitHub Issues](https://github.com/madrays/trackferry/issues) 联系，核实后会及时处理。

请尊重知识产权，支持正版音乐。

## 致谢与许可

感谢 [xiaomusic](https://github.com/hanxi/xiaomusic)、[fnmusic-miot](https://github.com/le5inioo/fnmusic-miot)、[songloft-plugin-miot](https://github.com/songloft-org/songloft-plugin-miot)、[fnos_music_ext](https://github.com/javycoder/fnos_music_ext) 和 [musicdl](https://github.com/CharlesPikachu/musicdl)。

TrackFerry 以 [MIT](LICENSE) 许可开源。其中的 MP3 编码库 shine-mp3 以 LGPL 授权，见[致谢](docs/credits.md)。
