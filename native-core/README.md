# native-core

[文档首页](../docs/README.md) · [上一篇 · 架构](../docs/architecture.md) · [下一篇 · 接口](../docs/api.md)

安卓和 Windows 原生客户端共用的 Rust 核心，一处实现、两端调用。

| crate | 做什么 | 谁在用 |
| --- | --- | --- |
| `tf-core` | 原生客户端接口 `/api/client/v1/*`、设备令牌、增量曲库同步（SQLite 镜像）、播放队列与策略、发布签名校验 | 安卓（JNI）、Windows（P/Invoke） |
| `tf-audio-desktop` | WASAPI 音频引擎：Symphonia 解码、缓冲、按 Range 续传 | Windows |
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
