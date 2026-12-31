#!/usr/bin/env bash
# Prints the text of a GitHub Release: a download guide first (one button per device, the
# common choice on the left), then what changed (scripts/release-notes.sh).
#
#   scripts/release-body.sh 1.2.3
set -euo pipefail
cd "$(dirname "$0")/.."
v="${1:?用法：scripts/release-body.sh x.y.z}"
repo=madrays/trackferry
dl="https://github.com/$repo/releases/download/v$v"
raw="https://raw.githubusercontent.com/$repo/v$v"

# A shields.io button. Its text goes into the URL: "-" and "_" are doubled, the rest escaped.
badge() { # label message colour logo
  python3 - "$@" <<'PY'
import sys, urllib.parse as u
def part(s): return u.quote(s.replace("-", "--").replace("_", "__"), safe="")
label, msg, colour, logo = sys.argv[1:5]
print(f"https://img.shields.io/badge/{part(label)}-{part(msg)}-{colour}?style=for-the-badge&logo={logo}&logoColor=white&labelColor=142c38")
PY
}
# The size of a built file, when this machine has it (" · 13 MB").
size() {
  local f="dist/$1"
  [ -f "$f" ] || return 0
  awk -v b="$(wc -c < "$f")" 'BEGIN { if (b < 1048576) printf " · %.0f KB", b / 1024; else printf " · %.0f MB", b / 1048576 }'
}
button() { # label message colour logo asset
  printf '<a href="%s/%s"><img alt="%s %s" src="%s"></a>' "$dl" "$5" "$1" "$2" "$(badge "$1" "$2$(size "$5")" "$3" "$4")"
}

cat <<EOF
<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="$raw/docs/images/logo-dark.png">
    <img src="$raw/docs/images/logo.png" width="280" alt="TrackFerry">
  </picture>
</p>
<p align="center">小爱点歌，飞牛曲库优先。选你的设备，点一下就下载。<br>网页无需安装包，建议用近期版本的 Chrome、Edge、Firefox 或 Safari。</p>

<table>
<tr>
<th width="22%">设备</th><th>下载</th><th width="34%">怎么选</th>
</tr>
<tr>
<td>🐳 <b>Docker</b><br><sub>推荐，绝大多数 NAS</sub></td>
<td><a href="https://hub.docker.com/r/$repo"><img alt="Docker 镜像" src="$(badge Docker "$repo:$v" 2496ED docker)"></a><br>
<a href="$dl/compose.yaml"><img alt="compose.yaml" src="$(badge compose.yaml "下载" 384D54 docker)"></a></td>
<td>Linux 主机按此教程使用 Docker Compose v2。镜像支持 amd64、arm64，另有 arm/v7（项目未实机验证）。在 compose.yaml 所在目录执行 <code>docker compose up -d</code>。</td>
</tr>
<tr>
<td>🟦 <b>飞牛 fnOS</b><br><sub>应用中心手动安装</sub></td>
<td>$(button "飞牛 x86-64" "下载" 1F6FEB linux "trackferry-$v-fnos-x86.fpk")<br>
$(button "飞牛 ARM64" "下载" 1F6FEB linux "trackferry-$v-fnos-arm.fpk")</td>
<td>fnOS 1.2.0401 起。x86-64（Intel / AMD）选文件名带 <code>fnos-x86</code> 的包，ARM64 选 <code>fnos-arm</code>。</td>
</tr>
<tr>
<td>📱 <b>安卓手机</b></td>
<td>$(button "安卓原生版" "下载 APK" 3DDC84 android "trackferry-android-$v.apk")</td>
<td>Android 8.0（API 26）起，ARM 32 位和 64 位共用一个 APK。覆盖安装旧版可保留服务端地址。iPhone 可在 Safari 中添加网页到主屏幕。</td>
</tr>
<tr>
<td>🖥️ <b>Windows</b></td>
<td>$(button "Windows x64" "下载安装包" 2678C9 windows "trackferry-windows-$v-x64-setup.exe")</td>
<td>Windows 10 2004（内部版本 19041）起，含 Windows 11。x64 安装包，按当前用户安装。首次安装若出现「已保护你的电脑」，核对来源后点「更多信息」→「仍要运行」。</td>
</tr>
<tr>
<td>📺 <b>电视 / 盒子 / 安卓车机</b></td>
<td>$(button "电视 64 位" "下载 APK" 3DDC84 android "trackferry-tv-$v-android-arm64-v8a.apk")<br>
$(button "电视 32 位" "下载 APK" 6E7681 android "trackferry-tv-$v-android-armeabi-v7a.apk")</td>
<td>Android 6.0（API 23）起，设备需允许安装 APK。按已装系统的位数选 ARM 包。即使处理器是 64 位，装了 32 位系统也选 <b>32 位</b>。</td>
</tr>
<tr>
<td>🏠 <b>Home Assistant</b></td>
<td>$(button "Home Assistant" "集成" 18BCF2 homeassistant "trackferry-homeassistant.zip")</td>
<td>需要 Home Assistant Core 2026.11.1 或更新。解压到 HA 配置目录，重启后在“集成”里添加 TrackFerry。</td>
</tr>
</table>

<details>
<summary>直接运行程序（不用 Docker）、校验签名</summary>

| 系统 | 下载 |
| --- | --- |
| Linux x86_64 | [trackferry-$v-linux-amd64]($dl/trackferry-$v-linux-amd64) |
| Linux ARM64 | [trackferry-$v-linux-arm64]($dl/trackferry-$v-linux-arm64) |
| Linux ARMv7 | [trackferry-$v-linux-armv7]($dl/trackferry-$v-linux-armv7) |

每个安装包旁边的 \`.sig\` 是发布签名。服务端和原生客户端在线更新时会核对签名。

</details>

---

## 这一版改了什么

EOF
scripts/release-notes.sh "$v"
