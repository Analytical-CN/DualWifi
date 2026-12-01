#!/bin/sh
# 从 CHANGELOG.md 里抽出「当前版本」那一节，作为这次 release 的更新日志。
#
# 为什么不能整份丢给 release：官网把 release notes 当作"这一版改了什么"展示。
# 整份 CHANGELOG 会把开发期的所有历史（v0.9 建链、v1.02 定名……）都摊在用户面前，
# 而 v1.06 是首个公开版本——用户看到"v0.9"只会困惑：说好的首发，怎么有更早的版本？
#
# 用法：sh notes.sh [输出路径]    默认 build/release-notes.md
set -eu
cd "$(dirname "$0")"

VERSION=$(sed -n 's/^version=//p' module.prop)
[ -n "$VERSION" ] || { echo "module.prop 里没有 version=" >&2; exit 1; }

OUT=${1:-build/release-notes.md}
mkdir -p "$(dirname "$OUT")"

# 匹配 "## v1.06" 或 "## v1.06（2026-12-01）"，但 "## v1.060" 不算。
# 用 awk 而不是 sed：需要"从命中行开始，遇到下一个 ## 就停"，且要看下一行的内容才能判断。
awk -v want="## $VERSION" '
  BEGIN { on = 0; n = length(want) }
  {
    if (!on && index($0, want) == 1) {
      nxt = substr($0, n + 1, 1)
      if (nxt == "" || nxt !~ /[0-9]/) { on = 1; print; next }
    }
    if (on) {
      if ($0 ~ /^## /) exit
      print
    }
  }
' CHANGELOG.md > "$OUT"

# 空文件会被当成"这一版没有说明"，发布出去就是一片空白——宁可在这里失败。
[ -s "$OUT" ] || { echo "CHANGELOG.md 里找不到 $VERSION 那一节" >&2; exit 1; }

printf '%s\n' "$OUT"
