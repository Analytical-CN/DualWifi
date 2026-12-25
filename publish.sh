#!/usr/bin/env bash
# 工程侧 release 链入口（规范 §0/§2）：转发框架目录 publish.sh，stdout 仅一行 JSON。
# tag 由框架在 publish 成功后生成并推送，工程不插手。
set -euo pipefail
ROOT=$(cd "$(dirname "$0")" && pwd)
FW_DIR=$(sed -n 's/^FRAMEWORK_RUNNER=//p' "$ROOT/config/project.env" | head -n1 | xargs dirname)
FW_DIR="${FW_DIR//\$HOME/$HOME}"
[ -x "$FW_DIR/publish.sh" ] || { printf '{"ok":false,"code":20,"behavior":"entry","hint":"框架入口缺失: %s"}\n' "$FW_DIR/publish.sh"; exit 20; }
[ "${1:-}" = "--check" ] && exec python3 "$FW_DIR/runner.py" check --project "$ROOT"
printf '发布前检查：CHANGELOG 已写？README 版本与说明已更新？面板 About 与仓库 About 已同步？已做过的忽略。\n' >&2
exec "$FW_DIR/publish.sh" --project "$ROOT" "$@"
