#!/usr/bin/env bash
# Also the retry entry point. Only the local hook handles the already published version.
set +x
set -euo pipefail
cd "$(dirname "$0")/.."
if [[ $# -ne 1 || ! $1 =~ ^(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)$ ]]; then
  echo '用法：scripts/after-publish.sh x.y.z' >&2
  exit 2
fi
v=$1
fail() {
  echo "正式版已发布，下载镜像同步未完成（$1）。" >&2
  echo "仅重试同步请运行 scripts/after-publish.sh $v" >&2
  exit "${2:-1}"
}

# Keep trailing newlines so duplicate keys and multiline paths cannot look like one path.
if hook="$(git config --local --get-all trackferry.afterPublish 2>/dev/null && printf .)"; then
  hook=${hook%$'\n.'}
elif [[ $? == 1 ]]; then
  exit 0
else
  fail '无法读取本机配置'
fi
[[ $hook == /* && $hook != *[[:cntrl:]]* && -f $hook && -x $hook ]] ||
  fail 'trackferry.afterPublish 须为单个可执行文件的绝对路径'

# Keep the publisher's environment and the hook's private output out of each other's logs.
env -i HOME="${HOME:-}" PATH="$PATH" "$hook" "$v" </dev/null >/dev/null 2>&1 || {
  status=$?
  fail "同步脚本退出码 $status" "$status"
}
echo "下载镜像同步完成（$v）"
