#!/bin/sh
# 发布包的注释剥离。
#
# 源码里的注释是维护资产：为什么这么写、踩过什么坑、实测多少毫秒。
# 这些留在用户下载的包里只会显得杂乱，所以打包时剥掉——源码不动，
# 剥离只发生在 build/release 这个临时目录上。
#
# 一个例外：config.sh 一个注释都不删。它的注释是给用户改开关时看的说明，
# 属于"最必要的那一批"；删了用户就不知道 DUALWIFI_NOTIFY 是干什么的。
#
# 只删整行注释，绝不碰行内注释：`catch (_) { return; /* 失败不弹错 */ }`
# 这种注释跟代码在同一行，删掉会把代码一起带走。
set -eu
DIR=${1:?用法: sh strip.sh <发布目录>}
NODE=${NODE:-node}

strip_sh() {
  awk '
    NR == 1 && /^#!/ { print; prev = 0; next }
    /^[[:space:]]*#/ { next }
    /^[[:space:]]*$/ { if (prev) next; prev = 1; print; next }
    { prev = 0; print }
  ' "$1"
}

strip_js() {
  awk '
    blk { if ($0 ~ /\*\//) blk = 0; next }
    /^[[:space:]]*\/\*/ { if ($0 !~ /\*\//) blk = 1; next }
    /^[[:space:]]*\/\// { next }
    { print }
  ' "$1"
}

strip_css() {
  awk '
    blk { if ($0 ~ /\*\//) blk = 0; next }
    /^[[:space:]]*\/\*/ { if ($0 !~ /\*\//) blk = 1; next }
    { print }
  ' "$1"
}

strip_html() {
  awk '
    blk { if ($0 ~ /-->/) blk = 0; next }
    /^[[:space:]]*<!--/ { if ($0 !~ /-->/) blk = 1; next }
    { print }
  ' "$1"
}

apply() {
  file=$1; style=$2
  tmp="$file.strip.tmp"
  case $style in
    sh) strip_sh "$file" > "$tmp" ;;
    js) strip_js "$file" > "$tmp" ;;
    css) strip_css "$file" > "$tmp" ;;
    html) strip_html "$file" > "$tmp" ;;
  esac
  cat "$tmp" > "$file"      # 就地写回，保留原 inode 权限
  rm -f "$tmp"
}

for f in "$DIR"/*.sh; do
  [ -f "$f" ] || continue
  case $(basename "$f") in
    config.sh) continue ;;
  esac
  apply "$f" sh
done

[ -f "$DIR/webroot/app.js" ] && apply "$DIR/webroot/app.js" js
[ -f "$DIR/webroot/style.css" ] && apply "$DIR/webroot/style.css" css
[ -f "$DIR/webroot/index.html" ] && apply "$DIR/webroot/index.html" html

# 剥完必须还是合法脚本 / 合法 JS。语法检查失败就当场退出，
# 不把坏包打出去——删错一行能让模块直接变成砖。
fail=0
for f in "$DIR"/*.sh; do
  [ -f "$f" ] || continue
  sh -n "$f" || { echo "语法错误: $f" >&2; fail=1; }
done
if [ -f "$DIR/webroot/app.js" ]; then
  if command -v "$NODE" >/dev/null 2>&1; then
    "$NODE" --check "$DIR/webroot/app.js" || fail=1
  else
    echo "跳过 app.js 语法检查：找不到 $NODE（用 NODE=/绝对路径/node 指定）" >&2
    fail=1
  fi
fi
[ "$fail" = 0 ] || exit 1
