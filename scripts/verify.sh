#!/usr/bin/env bash
# 唯一的验证入口：按内容判断哪些检查还没对现在的代码跑过，只跑那些。
# 开发完、推送前（钩子）、准备发版、发版都走这里，同样的内容不会测第二遍。
#
#   scripts/verify.sh            跑还没验证过的
#   scripts/verify.sh --list     只看每项的状态，不跑
#   scripts/verify.sh --force    全部重跑（换了工具链时）
#   scripts/verify.sh go web     只管这几项
#   scripts/verify.sh --accept-ui  界面是有意改的：把所有界面基准一次更新到现在的样子
set -uo pipefail
cd "$(dirname "$0")/.."
force=0 list=0 accept=0 only=()
for a in "$@"; do
  case "$a" in --force) force=1 ;; --list) list=1 ;; --accept-ui) accept=1 ;; -*) echo "用法：scripts/verify.sh [--list | --force | --accept-ui] [检查名…]" >&2; exit 2 ;; *) only+=("$a") ;; esac
done

if [ -z "${JAVA_HOME:-}" ] || [ ! -x "$JAVA_HOME/bin/java" ]; then
  for j in /opt/homebrew/opt/openjdk@17 /usr/local/opt/openjdk@17; do [ ! -x "$j/bin/java" ] || { export JAVA_HOME="$j"; break; }; done
fi
[ -n "${ANDROID_HOME:-}" ] || [ ! -d "$HOME/Library/Android/sdk" ] || export ANDROID_HOME="$HOME/Library/Android/sdk"
export DOTNET_ROLL_FORWARD="${DOTNET_ROLL_FORWARD:-Major}" # 工程面向 .NET 8，只装了更新的也能测

# 每项检查：名字、说明、看哪些路径。路径里的内容没变，上次的结果就还算数。
checks=(go web page design native android tv windows ha)
about() {
  case $1 in
    go) echo "后端：gofmt、go vet、go test -race" ;;
    web) echo "网页：单元测试、类型检查、构建" ;;
    page) echo "网页实测：设计基准、纯听模式、流转连线、文件夹" ;;
    design) echo "各端一致：令牌、列表规则、写死数值" ;;
    native) echo "跨端契约：Go、Rust、JNI、P/Invoke" ;;
    android) echo "安卓手机单元测试" ;;
    tv) echo "电视单元测试" ;;
    windows) echo "Windows 单元测试" ;;
    ha) echo "Home Assistant 集成" ;;
    *) return 1 ;;
  esac
}
inputs() {
  case $1 in
    go) echo go.mod go.sum cmd internal funding scripts/sign docs/openapi-client-v1.yaml native-core/testdata ;;
    web) echo web native-core/testdata ;;
    page) echo web design cmd/demo ;;
    design) echo design web/src internal android-native/app/src android-tv/app/src windows-native/src native-core/crates ;;
    native) echo native-core internal web/src web/tests docs/openapi-client-v1.yaml android-native android-tv windows-native scripts/check-native.py scripts/check-native.sh ;;
    android) echo android-native native-core design ;;
    tv) echo android-tv native-core/testdata design ;;
    windows) echo windows-native native-core/testdata ;;
    ha) echo custom_components tests/homeassistant scripts/check-homeassistant.sh ;;
  esac
}
npm_ready() { [ web/node_modules/.package-lock.json -nt web/package-lock.json ] || (cd web && npm ci --no-audit --no-fund); }
run() {
  case $1 in
    go) bad="$(gofmt -l cmd internal funding scripts)" && [ -z "$bad" ] || { echo "没有 gofmt：$bad"; return 1; }
      go vet ./... && go test -race ./... ;;
    web) npm_ready && (cd web && npm test && npm run build) ;;
    page) npm_ready && node design/parity/parity.mjs all && node design/parity/local-player/check.mjs && (cd web && npm run test:browser) ;;
    design) python3 design/parity/check_generated.py && python3 design/parity/check_list_rules.py && node design/parity/literals.mjs ;;
    native) bash scripts/check-native.sh ;;
    android) (cd android-native && ./gradlew -q testDebugUnitTest) ;;
    tv) (cd android-tv && ./gradlew -q testDebugUnitTest) ;;
    windows) dotnet test windows-native/tests/TrackFerry.Desktop.Tests -p:NuGetAudit=false --nologo ;;
    ha) bash scripts/check-homeassistant.sh ;;
  esac
}

# 工作区现在的样子，含没提交和没跟踪的文件；用临时索引算，不动真正的暂存区。
state="$(git rev-parse --absolute-git-dir)/trackferry-verify"
mkdir -p "$state"
index="$(mktemp)"
trap 'rm -f "$index"' EXIT
snapshot() { cp "$(git rev-parse --git-path index)" "$index" && GIT_INDEX_FILE="$index" git add -A; }
key() { (GIT_INDEX_FILE="$index" git ls-files -s -- $(inputs "$1"); declare -f run) | shasum -a 256 | cut -d' ' -f1; }

if [ $accept = 1 ]; then
  { npm_ready && node design/parity/parity.mjs all --write && python3 design/generate.py && node design/parity/local-player/check.mjs shots --write; } || exit 1
  echo "变了的基准（逐张看过，确认是这次想要的样子）："
  git status --short -- design android-native/app/src/main/java/com/trackferry/nativeapp/design windows-native/src/TrackFerry.Desktop/Design
  echo "接着跑 scripts/verify.sh；安卓的 SpecParityTest 会指出原生端要跟的地方"
  exit
fi

snapshot || exit 1
failed=()
for c in ${only[@]+"${only[@]}"}; do about "$c" >/dev/null || { echo "没有这项检查：$c（有 ${checks[*]}）" >&2; exit 2; }; done
for c in $([ ${#only[@]} = 0 ] && echo "${checks[@]}" || echo "${only[@]}"); do
  k="$(key "$c")"
  if [ $force = 0 ] && [ "$(cat "$state/$c.ok" 2>/dev/null)" = "$k" ]; then echo "  ✓ $c  $(about "$c")（内容没变，已测过）"; continue; fi
  if [ $list = 1 ]; then echo "  · $c  $(about "$c")（要跑）"; continue; fi
  started=$SECONDS
  if (run "$c") > "$state/$c.log" 2>&1 < /dev/null; then
    snapshot
    # 测试期间内容又变了（别的 Agent 在改），这次的结果不算数。
    if [ "$(key "$c")" = "$k" ]; then echo "$k" > "$state/$c.ok"; echo "  ✓ $c  $(about "$c")（$((SECONDS - started)) 秒）"
    else failed+=("$c"); echo "  ! $c  通过，但测试期间文件又变了，需要再跑"; fi
  else
    failed+=("$c")
    echo "  ✗ $c  $(about "$c")，日志末尾："
    tail -40 "$state/$c.log" | sed 's/^/    /'
    echo "    完整日志：$state/$c.log"
  fi
done
[ ${#failed[@]} = 0 ] || { echo "没有通过：${failed[*]}" >&2; exit 1; }
