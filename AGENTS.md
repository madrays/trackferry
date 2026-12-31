# trackferry 接手须知

小爱音箱的点歌服务：听到点歌后先查自己的曲库，再查线上，然后接管音箱播放。一个 Go 服务端带网页，外加安卓手机、电视、Windows 三个纯原生客户端和 Home Assistant 集成。

读完本页就能动手，链接的文档用到再看。任务里另有规定的，按任务说的做。

## 一、接手

- 先看 `git status` 和 `git log -5`。不认识的改动是别人正在做的：不回退、不覆盖、不混进自己的提交。
- 任务没说清背景、又有 `.private/HANDOFF.md` 时，先读它：当前进度、待办、测试机和部署方法都在里面。
- 按下表找到要改的地方。改服务端前读 `docs/architecture.md` 里对应模块的职责。

| 目录 | 内容 | 延伸 |
| --- | --- | --- |
| `cmd/trackferry`、`internal/` | 服务端 | `docs/architecture.md`、`docs/api.md` |
| `web/` | 网页，React + Vite，**各端界面和交互的基准** | |
| `android-native/` | 安卓手机，Compose | 其中的 `AGENTS.md`、`README.md` |
| `android-tv/` | 电视，Compose for TV，只用遥控器操作 | `docs/android-tv.md` |
| `windows-native/` | Windows，WinUI 3 + .NET 8 | 其中的 `README.md` |
| `native-core/` | 安卓和 Windows 共用的 Rust 核心 | 其中的 `README.md` |
| `design/` | 设计令牌、列表规则、一致性检查 | `design/parity/README.md` |
| `custom_components/`、`tests/homeassistant/` | Home Assistant 集成、卡片与测试 | `docs/homeassistant.md` |
| `fnos-app/` | 飞牛应用包 | 其中的 `README.md` |
| `cmd/demo` | 虚构数据的演示服，用于本地预览和设计基准 | |
| `scripts/`、`build/` | 验证、部署、发版 | `CONTRIBUTING.md` |

## 二、多端同步（硬要求）

用户看得见的改动，要对网页、安卓手机、电视、Windows 逐端给结论：**已做**、**不适用（写原因）**或**没做（写进交接的待办）**。只改一端、不提其他端，算没做完。

| 改了什么 | 必须一起改 |
| --- | --- |
| 客户端接口 `/api/client/v1/*` | `docs/openapi-client-v1.yaml`、`docs/api.md`、`native-core`、安卓 `network/ClientApiService.kt`、Windows `Data/HttpTrackFerryApiClient.cs` |
| 电视接口 | `docs/api.md`、`android-tv` 的 `TvClient.kt` |
| 播放列表规则（随机、接下来、每页多少首） | 只改 `design/list-rules.json`，再运行 `python3 design/generate_list_rules.py` |
| 颜色、尺寸、字号 | 只改 `design/tokens.json`，再运行 `python3 design/generate.py` |
| 音源的名字、图标、归类 | 网页 `web/src/route.ts`、安卓 `core/SourceCatalog.kt`、电视 `TvSources.kt`、Windows `Models/SourceNames.cs` |
| 选路、音质、权限、队列、歌词时间轴 | 先在 `native-core/testdata/` 加用例，再改 Rust 和各端调用 |
| 网页布局或外观 | `scripts/verify.sh --accept-ui` 一次更新全部界面基准，逐张看过；安卓跟到 `SpecParityTest` 通过 |

- 生成的文件（首行写着“自动生成”或“不要手改”）不手改。
- 客户端都是纯原生，不用网页套壳。
- 新接口要兼容旧客户端，旧服务端缺字段时客户端不能崩。

**有意的改动当批改彻底。** 改了行为、文案、入口或布局，就在同一批里把用到旧样子的测试、基准、文档和其他端一起改掉，`scripts/verify.sh` 全绿才算完。不留一句“这是预期差异”给下一个人重新查。检查失败时也一样：先判断是界面坏了还是基准过时，当场修完。

## 三、做事

- 先读要改的文件和它的来由，只改必要处，不顺手重构。
- 修好的问题和新行为要补测试。测试写行为，不写实现细节、文案和演示数据的数量。测试不对就改测试并说明原因，不靠跳过、空用例或放宽断言换通过。
- 自动测试**只连本地假服务**，不访问真实的音箱、NAS、曲库服务和在线平台。
- 开发中只验证相关项，如 `scripts/verify.sh go web`；合并或推送前跑完整的 `scripts/verify.sh`，已通过且没变的会自动跳过，`--list` 看现状。
- 用户能感觉到的改动，用大白话写进 `CHANGELOG.md` 的“未发布”；`docs/` 和 `README.md` 里讲到的行为变了，同批改掉。
- 汇报写做了什么、各端结论和真实的验证结果。真机、遥控器、听感这类测不到的，写“未验证”。
- 本地预览：`go run ./cmd/demo preview`（18561，虚构数据），另开 `cd web && npm run dev`。部署、试编安装包和发版见 [CONTRIBUTING.md](CONTRIBUTING.md)。

**推送、部署、发版、在 Issue 里发言、操作真实音箱，要用户明确说了才做**，上一次同意不算这一次。提交也要任务或用户允许。

## 四、什么能进仓库

- 源码、测试、给用户和贡献者看的现状说明可以进。密钥、账号、真实地址和机器名、真实对话和日志、方案和交接记录放 `.private/`，拿不准也放那里。完整划分见 [CONTRIBUTING.md](CONTRIBUTING.md#不进仓库的东西)。
- 要写机器或地址时，用 `<别名>`、`192.168.1.10`、`music.example.com` 这类占位。截图先脱敏，见 [CONTRIBUTING.md](CONTRIBUTING.md#文档截图)。
- 被提交钩子拦了就把内容移走，不绕过钩子。
- `VERSION` 和 `dist/` 由发版脚本维护，不手改。临时文件用完就删。

## 五、提交

- 中文 `类型：内容`，32 个汉字以内；类型只有新增、修复、优化、重构、文档、测试、构建、维护、发布。
- 空一行后写正文：改了什么、为什么、怎么验证，每行 40 个汉字以内。先写进文件再 `git commit -F`。
- 不带任何工具的协作署名。
- 只提交自己的改动，按功能分批。`main` 不重写、不强推。
