#!/bin/sh
set -eu
cd "$(dirname "$0")"

# SKIP_BUILD=1：直接用仓库里现成的 files/ 打包，不重编。
# GitHub Actions 上没有 devkit（JDK17 + d8 + Gradle + Android SDK），
# 发布包由本机编好、把 files/ 提交进仓库，CI 只负责拼包与发布。
if [ "${SKIP_BUILD:-0}" = 1 ]; then
  for f in files/dualwifi.dex files/portal.apk files/hev-socks5-tunnel files/hev-socks5-tunnel.LICENSE; do
    [ -s "$f" ] || { echo "缺 $f：CI 包必须由本机先编好并提交" >&2; exit 1; }
  done
  echo "跳过编译，直接用已有 files/"
else
  sh build.sh

  # 门户浏览器是独立 APK，必须在包里：对方设备没有它，"网页登录"点了不会有反应。
  APK=dualwifi-src/portal-browser/build/outputs/apk/debug/dualwifi-portal-debug.apk
  [ -s "$APK" ] || { echo "portal apk missing: $APK" >&2; exit 1; }
  mkdir -p files
  cp -f "$APK" files/portal.apk
fi

# 不要在这里 chmod +x：KernelSU 安装时按自己的规则规范化权限，不看 zip 里的权限位，
# 而是用 `sh service.sh` 解释执行。脚本之间互相调用也必须显式写 sh，不能直接执行。

# ---- 发布目录：先复制一份，剥完注释再压 -------------------------------------
# 直接在源码上剥离会把维护注释一次删光，源码就废了；所以先拼到 build/release，
# 在副本上动手。KEEP_COMMENTS=1 跳过剥离，用来出一个带注释的排障包。
REL=build/release
rm -rf "$REL"
mkdir -p "$REL/files" "$REL/webroot"
cp module.prop config.sh service.sh uninstall.sh webui.sh LICENSE "$REL/"
cp customize.sh hot-install.sh "$REL/"
cp files/dualwifi.dex files/portal.apk files/hev-socks5-tunnel files/hev-socks5-tunnel.LICENSE "$REL/files/"
cp -R dualwifi-src/webroot/. "$REL/webroot/"
if [ "${KEEP_COMMENTS:-0}" = 1 ]; then
  echo "保留注释（排障包）"
else
  sh strip.sh "$REL"
fi

# 包名跟着 module.prop 走，不手写版本号：硬编码容易在升版时忘改，
# 导致同一个文件名装进两份不同内容。
VERSION=$(sed -n 's/^version=//p' module.prop)
VCODE=$(sed -n 's/^versionCode=//p' module.prop)
out=build/dualwifi-${VCODE}-${VERSION}.zip

# Create a new archive so obsolete files cannot survive a rebuild.
tmpdir=$(mktemp -d "$PWD/build/dualwifi-package.XXXXXX")
trap 'rm -rf "$tmpdir"' EXIT
# -0（不压缩）：APK 与 dex 内部已经是压缩格式，再压一遍收益近乎为零却要多花几分钟。
# 用整个目录压（而不是逐个列文件名）：手写清单容易漏掉新增文件，让页面和脚本版本错开；
# 列清单还会让人误以为"清单没变=没要改的"，目录递归不会漏。
(cd "$REL" && zip -qr0 "$tmpdir/module.zip" module.prop config.sh service.sh uninstall.sh webui.sh LICENSE \
  customize.sh hot-install.sh files webroot)
unzip -tq "$tmpdir/module.zip"
mv -f "$tmpdir/module.zip" "$out"
printf '%s\n' "$out"
