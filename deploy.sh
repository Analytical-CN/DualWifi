#!/bin/sh
# 把本地产物同步到设备并逐个校验 md5。
#
# 部署一律走这里，逐文件 md5 校验：脚本与页面必须同步推送，只推其中一个会让
# 新脚本找不到旧页面里的元素而报错。逐个手写 adb push 单文件必然漏推。
#
# 用法：
#   sh deploy.sh              只同步 webroot（改页面/样式/前端逻辑时够用，不用重启守护）
#   sh deploy.sh --dex        连 files/dualwifi.dex 一起推（改 Java 后必须带）
#   sh deploy.sh --dex --restart  推完顺手重启守护，让新 dex 真正生效
set -eu
cd "$(dirname "$0")"

ANDROID=${ANDROID:-$HOME/Data/devkit/adb/platform-tools/adb}
[ -x "$ANDROID" ] || { echo "adb 没找到，用 ANDROID=<路径> sh deploy.sh 指定" >&2; exit 1; }

# 多设备并存时（比如同时插着手机和平板）必须指定序列号，否则 adb 会拒绝执行：
#   SERIAL=<设备地址>:5555 sh deploy.sh --dex
SERIAL=${SERIAL:-}
if [ -z "$SERIAL" ]; then
  # 统计"真的在线"的设备：devices 输出里除去表头，每行一台。
  n=$("$ANDROID" devices | grep -v '^List of devices' | grep -c 'device' || true)
  [ "$n" = 1 ] || {
    echo "接了 $n 台设备，请用 SERIAL=<序列号> 指定：$("$ANDROID" devices | grep -v '^List of devices' | cut -f1 | tr '\n' ' ')" >&2
    exit 1
  }
fi
adb_() { if [ -n "$SERIAL" ]; then "$ANDROID" -s "$SERIAL" "$@"; else "$ANDROID" "$@"; fi; }

MODID=dualwifi
MODDIR=/data/adb/modules/$MODID
TMP=/data/local/tmp/$MODID-deploy

WITH_DEX=0
RESTART=0
for arg in "$@"; do
  case $arg in
    --dex) WITH_DEX=1 ;;
    --restart) RESTART=1 ;;
    *) echo "不认识的参数：$arg" >&2; exit 2 ;;
  esac
done

# 要同步的文件清单。webui.sh 必须在内：它是面板所有命令的入口，改了不推等于没改。
# 刻意逐个列出文件而不整目录递归：config.sh 用户可改，一次日常部署不冲掉它。
# module.prop 必须在清单里：面板/管理器显示的版本号读的就是这份文件，不同步会出现
# "面板已新、管理器还显示旧版本"的困惑。它覆盖后立即生效（无需重装模块）。
set -- dualwifi-src/webroot/index.html dualwifi-src/webroot/style.css dualwifi-src/webroot/app.js dualwifi-src/webroot/img/donate.png webui.sh service.sh module.prop files/hev-socks5-tunnel
[ "$WITH_DEX" = 1 ] && set -- "$@" files/dualwifi.dex

# 每个文件落到模块里的哪个目录。
target_of() {
  case $1 in
    webui.sh|service.sh|module.prop) echo "$MODDIR" ;;
    dualwifi.dex|hev-socks5-tunnel) echo "$MODDIR/files" ;;
    donate.png) echo "$MODDIR/webroot/img" ;;
    *) echo "$MODDIR/webroot" ;;
  esac
}

# 推之前先验本地非空：空文件推送会把设备上的好文件覆盖成 0 字节。
for f in "$@"; do
  [ -s "$f" ] || { echo "本地文件为空或不存在：$f" >&2; exit 1; }
done

adb_ get-state >/dev/null 2>&1 || { echo "设备不在线" >&2; exit 1; }
# 中转目录必须由 shell 用户创建：su 建出来的目录属 root，adb push 写不进去。
adb_ shell "su -c 'rm -rf $TMP'" >/dev/null
adb_ shell "mkdir -p $TMP" >/dev/null

for f in "$@"; do
  adb_ push "$f" "$TMP/$(basename "$f")" >/dev/null
done

# 落到模块目录：webui.sh 进模块根，dex 进 files/，其余进 webroot/。
adb_ shell "su -c '
  for f in $TMP/*; do
    b=\$(basename \$f)
    case \$b in
      webui.sh|service.sh|module.prop) d=$MODDIR ;;
      dualwifi.dex|hev-socks5-tunnel) d=$MODDIR/files ;;
      donate.png) d=$MODDIR/webroot/img ;;
      *) d=$MODDIR/webroot ;;
    esac
    mkdir -p \$d
    cp -f \$f \$d/\$b
    chown root:root \$d/\$b
    case \$b in
      hev-socks5-tunnel) chmod 755 \$d/\$b ;;
      *) chmod 644 \$d/\$b ;;
    esac
    chcon u:object_r:system_file:s0 \$d/\$b
  done
  rm -rf $TMP
  rm -f $MODDIR/webroot/module.prop
'" >/dev/null

# 自证：本地与设备 md5 必须一一对上，对不上就报错退出。
echo "校验（本地 ↔ 设备）"
fail=0
for f in "$@"; do
  d=$(target_of "$(basename "$f")")
  local_md5=$(md5sum "$f" | cut -d' ' -f1)
  dev_md5=$(adb_ shell "su -c 'md5sum $d/$(basename "$f") 2>/dev/null'" | cut -d' ' -f1 | tr -d '\r')
  if [ "$local_md5" = "$dev_md5" ]; then
    printf '  ✓ %-22s %s\n' "$(basename "$f")" "$local_md5"
  else
    printf '  ✗ %-22s 本地=%s 设备=%s\n' "$(basename "$f")" "$local_md5" "${dev_md5:-缺失}"
    fail=1
  fi
done
[ "$fail" = 0 ] || { echo "部署不完整，上面打 ✗ 的文件没同步成功" >&2; exit 1; }

if [ "$RESTART" = 1 ]; then
  # 交给 service.sh 的 restart：它按 PID 文件核对身份后杀、按同一套逻辑起，
  # 不走开机那套等待。
  # 别在这里手写 pkill -f：带 `$` 锚定在 toybox 上恒失败（cmdline 尾 NUL 当空格），
  # 去掉锚定又会命中外层 su -c 自己的命令行。
  adb_ shell "su -c 'sh $MODDIR/service.sh restart'" >/dev/null
  echo "守护已重启"
fi

echo "完成。改的是页面/样式/前端逻辑的话，重开一次面板就生效（不用重启守护）。"
