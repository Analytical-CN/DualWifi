#!/bin/sh
set -eu
cd "$(dirname "$0")"
sh build.sh

# 门户浏览器是独立 APK，必须在包里：对方设备没有它，"网页登录"点了不会有反应。
APK=portal-browser/build/outputs/apk/debug/dualwifi-portal-debug.apk
[ -s "$APK" ] || { echo "portal apk missing: $APK" >&2; exit 1; }
mkdir -p files
cp -f "$APK" files/portal.apk

# 不要在这里 chmod +x：KernelSU 安装时会按自己的规则规范化权限，
# 实测 zip 里 755 的 service.sh 落地照样是 -rw-r--r--，zip 里的权限位它不看。
# 它用 `sh service.sh` 解释执行，所以脚本不依赖可执行位——
# 但反过来说，脚本之间互相调用也必须显式写 sh，不能 "$MODDIR/xxx.sh" 直接执行。

# ---- 发布目录：先复制一份，剥完注释再压 -------------------------------------
# 直接在源码上剥离会把维护注释一次删光，源码就废了；所以先拼到 build/release，
# 在副本上动手。KEEP_COMMENTS=1 跳过剥离，用来出一个带注释的排障包。
REL=build/release
rm -rf "$REL"
mkdir -p "$REL/files" "$REL/webroot"
cp module.prop config.sh service.sh uninstall.sh webui.sh "$REL/"
cp files/dualwifi.dex files/portal.apk "$REL/files/"
cp -R webroot/. "$REL/webroot/"
if [ "${KEEP_COMMENTS:-0}" = 1 ]; then
  echo "保留注释（排障包）"
else
  sh strip.sh "$REL"
fi

out=build/dualwifi-v1.06.zip
# Create a new archive so obsolete files cannot survive a rebuild.
tmpdir=$(mktemp -d "$PWD/build/dualwifi-package.XXXXXX")
trap 'rm -rf "$tmpdir"' EXIT
# -0（不压缩）：APK 与 dex 内部已经是压缩格式，再压一遍收益近乎为零却要多花几分钟。
# 用整个目录压（而不是逐个列文件名）：2026-11-29 面板报 null 就是因为手写清单里
# 漏了文件——新加了 index.html 的元素，却只想着推 app.js，版本就错开了。
# 列清单会让人以为"清单没变=没要改的"，目录递归不会漏。
(cd "$REL" && zip -qr0 "$tmpdir/module.zip" module.prop config.sh service.sh uninstall.sh webui.sh \
  files webroot)
unzip -tq "$tmpdir/module.zip"
mv -f "$tmpdir/module.zip" "$out"
printf '%s\n' "$out"
