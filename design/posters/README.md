# TrackFerry 海报

在仓库根目录运行。脚本复用 `web/node_modules` 里的 Playwright 和本机已安装的 Chromium，用 Homebrew 的 `cwebp` 和 `img2webp` 压缩。字体取自 Windows 客户端的 Noto Sans SC，形象取自网页。渲染时浏览器离线，不用启动服务。

## 先处理截图

只用演示口令，去掉真实对话、点歌记录、账号、地址、设备标识和目录名。原图和中间文件都不要提交。静图和动图的每一帧按同一套规则处理。

- 封面和歌手照先加长虹玻璃效果，列表缩略图、倒影和播放条里的小图也要检查。
- 歌词只保留正在唱的一句，其他行模糊处理。
- 音乐平台图标换成同色的模糊玻璃块。小爱、飞牛和 Subsonic 图标保留原样。

## 换图和出图

把处理好的 PNG 和三段 WebP 动图放在同一目录。每张海报对应一个同名 HTML，模板的 `data-shot` 对应截图文件名，不含扩展名。装框图沿用截图名称，加上 `frame-` 前缀。客户端装框图由 `render.mjs` 的 `clientFrames` 选取。

| 画面 | 截图名（不含扩展名） | 截图尺寸和用途 |
| --- | --- | --- |
| 手机网页 | `m-*` | 780 × 1688，跳过 `m-tv` 和 `m-versions` |
| 电脑网页 | `d-*` | 3200 × 2000，跳过 `d-flow-online` |
| 安卓手机 | `a-now`、`a-library`、`a-charts` | 1440 × 2560，保留完整的 9∶16 画面和上下两栏 |
| Android TV | `t-play`、`t-home`、`t-charts` | 2560 × 1440，只遮住左上角和右上角的系统状态栏 |
| Windows | `w-stage`、`w-library`、`w-now` | 1962 × 1251，按窗口原比例装框，保留标题栏 |

主题墙按夜渡深青、玄墨纯黑、晨雾青、暖宣纸的顺序读取 `themes-1.png` 到 `themes-4.png`。动图只读 `flow.webp`、`lyrics.webp` 和 `library.webp`，宽高比为 16∶10。脚本在 Chromium 中逐帧解码，沿用每帧时长，套上平板框，输出 1200 × 780 的 `motion-*.webp`。

第一项参数是截图目录，第二项是可选的输出目录，后面可以指定要重出的文件名，不带扩展名。

```sh
# 先在临时目录检查整套
node design/posters/render.mjs "$SHOTS" "$OUT"

# 只看改过的几张
node design/posters/render.mjs "$SHOTS" "$OUT" poster-hero poster-android frame-a-now

# 重出三段装框动图
node design/posters/render.mjs "$SHOTS" "$OUT" motion-flow motion-lyrics motion-library

# 检查后写入 docs/images/
node design/posters/render.mjs "$SHOTS"
```

## 出图后复查

- 确认日志里没有缺图提示。脚本会跳过缺少的动图，也不会删除旧文件。逐一比对输出目录和 `docs/images/`，防止留下旧截图。
- `print.js` 按电脑网页 1600 × 1000、手机网页 390 × 844 的逻辑坐标遮盖连接地址和署名。放大核对这几处和客户端的状态栏、底栏，再查有没有漏掉的小图标和歌词。
- `poster-library.html` 按 1280 像素宽的预览取三行封面。换图后对齐每行第一张的中心，再检查首屏歌词是否完整、封面和水面是否相接、音箱名称是否可见、流转金线是否沿着曲库命中路径。
- 缩到 360 像素宽看标题，再打开原图看小字、边框和裁切。静图以 350 KB 为目标，最多 600 KB。每段动图最多 3 MB。本次出图合计超过 8 MB 会在写入前停止。
