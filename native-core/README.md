# native-core

[文档首页](../docs/README.md) · [上一篇 · 架构](../docs/architecture.md) · [下一篇 · 接口](../docs/api.md)

安卓和 Windows 原生客户端共用的 Rust 核心，一处实现、两端调用。

| crate | 做什么 | 谁在用 |
| --- | --- | --- |
| `tf-core` | 原生客户端接口 `/api/client/v1/*`、设备令牌、增量曲库同步（SQLite 镜像）、播放队列与策略、发布签名校验 | 安卓（JNI）、Windows（P/Invoke） |
| `tf-audio-desktop` | WASAPI 音频引擎，使用 Symphonia 和可替换的 FFmpeg 解码库，支持缓冲和按 Range 续传 | Windows |
| `tf-dsp` | 浮点均衡、低音、声场、平衡、切换过渡和软限幅 | 安卓经 `tf-core` 的 JNI 处理 Media3 PCM，Windows 经 `tf-audio-desktop` 处理 |
| `tf-cli` | 命令行验证工具，调试核心库和音频引擎用 | 开发 |

用[虚构大曲库计时](../docs/library-perf.md)可以逐页回放同步，测首次写入、离线翻页、搜索和文件夹浏览。每页写入按 32 首分批，仍由原来的事务整页回滚，整轮同步完成后才发布。

C 头文件在 `include/`。共享规则、状态变化和跨端时间轴用例位于 `testdata/`。修改接口后从仓库根目录运行 `scripts/verify.sh native`。新增命令和发布兼容性要求见 [跨端契约检查](../CONTRIBUTING.md#跨端契约检查)。

```sh
cargo test --workspace --locked
```

## 连播测试

`testdata/seam` 是 48 kHz 的连续正弦波，按第 12,137 帧分成两次编码，第二段 9,667 帧。测试直接使用仓库里的短样本，不需要声卡或网络。用本机 ffmpeg 运行 `python3 testdata/seam/generate.py` 可重新生成。

- `tf-audio-desktop` 比对 FLAC、MP3、AAC 解码的总帧数、接缝相位和输出采样。淡化还核对首尾增益、重叠帧数和分块读取。Windows 在后台用 `prepare_next` 验证首包，队列仍有效才用唯一编号交给 `queue_next`。撤销和接管共用 `transitioned`，避免重复推进。
- `android/` 的 Media3 音频提取器由手机和电视共同编译。手机的 `AudioSeamTest` 以同一批文件核对解包信息，再将补白已知的 PCM 交给 Media3 的裁剪器。传入宿主 JNI 库时还会核对音效前视窗口排空后的每一帧。设备上的 MediaCodec 和实际出声需另行验证。

## 扩展音频解码

手机和电视用 NDK 27.2.12479018（可用 ANDROID_NDK_HOME 指定），Windows 安装包在发送源码前用 Zig 0.14.1 交叉编译 x64 DLL。构建主机需要 Bash、Python 3、curl、shasum、支持 xz 的 tar、make 和 C 编译器。首次从 FFmpeg 官方下载源码并校验 SHA-256，缓存放在仓库的 build/run/decode。只启用指定的音频解封装、解码和重采样，禁用网络、协议、GPL、非自由组件和外部库自动探测。见[许可](../docs/credits.md)。

单独使用 Media3 的解码扩展还要为 APE 等文件补解封装和定位，逐个接 Rust 解码器也要分别维护这些逻辑。三端共用的库只处理新增容器，Android 的 Opus 等已支持格式仍交给 Media3。每个解码器只用一个工作线程，允许下一首和当前曲同时打开。高采样率会增加解码负担，Android 输出 16 位 PCM，最高 96 kHz，桌面输出浮点 PCM，最高 192 kHz。桌面原有的均衡、频谱和 WASAPI 输出在解码后继续处理。

从仓库根目录运行以下命令。Gradle 的 buildDecoder 和 scripts/build-windows-client.sh 会自动做相应的交叉编译。单独从 Windows 构建时先把交叉编译好的 tfdecode.dll 放在仓库根目录。替换兼容库时，Windows 换安装目录里的 DLL，Android 换对应 ABI 的 libtfdecode.so 后重新打包签名。

```sh
scripts/build-decode.sh android
python3 native-core/decode/check_parallel.py  # 并行编两个安卓应用，检查共享目录互斥及两份产物
# 未安装 Zig 的构建机可在项目内准备，再设置一次 ZIG
# python3 -m pip install --target build/run/zig ziglang==0.14.1
# export ZIG="$PWD/build/run/zig/ziglang/zig"
scripts/build-decode.sh windows
scripts/build-decode.sh host           # 设置 JAVA_HOME 时同时构建宿主 JNI
# 以下样本生成命令用到开发机上的 ffmpeg、Monkey’s Audio 的 mac 和 Musepack 的 mpcenc
python3 native-core/decode/fixtures.py build/run/samples
python3 native-core/decode/check.py build/run/decode/out/libtfdecode.dylib build/run/samples
# Linux 上宿主库后缀用 .so
```

单测 DTS 可单独运行 `python3 native-core/decode/dts.py build/run/samples`。只需 ffmpeg，生成同一段测试音的裸 DTS、14 位小端 DTS-CD、带对齐和尾部补零的 DTS-CD，以及只碰巧含有同步字的普通 WAV。下方桌面测试可用 `TF_DTS_SAMPLES` 代替 `TF_DECODE_SAMPLES` 单测这些样本，安卓的测试筛选改为 `--tests '*.OriginalAudioTest.packedDts*'`。两端逐个采样比较解码结果和定位后的片段。普通 WAV 继续走原有播放器。

用同一批文件检查 Range 拖动、衔接、Media3 解包和 JNI 回调时，先设置 JDK 17 的 `JAVA_HOME`，再从仓库根目录执行。常规 JVM 单测不加载这个解码库，也会验证没有动态库时的兼容逻辑。

```sh
scripts/build-decode.sh host
export TF_DECODE_SAMPLES="$PWD/build/run/samples"
export TF_DECODE_LIBRARY="$PWD/build/run/decode/out/libtfdecode.dylib"  # Linux 用 .so
(cd native-core && cargo test --workspace --locked)
for app in android-native android-tv; do
    case "$app" in
        android-native) cache='*.NextAudioTest.aLocalDownloadDisappearing*' ;;
        android-tv) cache='*.CarApeTest' ;;
    esac
    (cd "$app" && ./gradlew :app:testDebugUnitTest --tests '*.OriginalAudioTest' --tests "$cache" \
        "-PtrackferryDecoder=$TF_DECODE_LIBRARY" "-PtrackferrySamples=$TF_DECODE_SAMPLES")
done
```

`check.py` 分别检查浮点和 16 位 PCM。每种格式先顺放，再跳到几个不同的位置，核对输出采样。坏文件保留开头的格式标记，模拟断线从三分之一处停止返回字节。桌面另用本机假 HTTP 服务验证 APE 定位和 APE、FLAC 断流重开。桌面与安卓用 44.1 kHz 的 APE、WavPack 双向切换核对接缝，桌面另核对 50 毫秒交叉淡化时的 2,205 帧重叠和暂停装入时的零输出。

Windows 从 FFmpeg 的元数据字典提取单曲、专辑的增益与峰值，经 `tags.rs` 的同一入口校验。读取文件末尾的 APEv2 需要本地文件或可按字节定位且长度已知的来源。旧的解码库缺少可选的 `tf_tag` 时仍可播放。更新过测试生成器后要重新生成样本，包括带标签的 `gain.ape` 和 `gain.wv`。生成器只在测试机使用，客户端包里不含编码器或测试音频。
