#!/usr/bin/env bash
# release.sh 和 publish.sh 共用。默认仍由 verify.sh 调度。
set -euo pipefail
cd "$(dirname "$0")/.."
if [ "${TRACKFERRY_SERIAL_BUILDS:-}" != 1 ]; then
  exec scripts/verify.sh "$@"
fi

# 按 verify.py 的分组顺序逐项调用，复用和 --force 都交给原入口。
checks=(web design android tv windows ha go page native)
for check in "${checks[@]}"; do
  scripts/verify.sh "$@" "$check"
done

# 只复核状态，避免输入变动或新增检查时又并行开工。
scripts/verify.sh --list | awk -v count="${#checks[@]}" '
  { print }
  $1 != "✓" { bad = 1 }
  END { if (bad || NR != count) exit 1 }
' || { echo '完整验证仍有待确认项，请核对后重试' >&2; exit 1; }
