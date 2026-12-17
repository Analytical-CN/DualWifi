#!/system/bin/sh
# KernelSU 热安装收尾：由安装器在 /data/adb/modules/dualwifi 已切换到新版本后运行
# （路径相对模块目录，最多等待 30 秒；安装器不会替模块停旧进程，也不会执行 service.sh）。
#
# 本模块没有 system 文件挂载、sepolicy、system.prop 之类的开机专属动作，热切换后只剩
# 两件事：
#   1) 同步停掉旧守护（旧进程跑着旧 dex、持有旧 NetworkCallback，不能和新版并存）；
#   2) 拉起新版本：起新守护 + 核对/更新门户 APK。
# 第 2 步放后台：pm install 在慢设备上可能超过安装器 30 秒等待，而安装器不杀后台进程
# （stdin=/dev/null、忽略 SIGPIPE、关掉安装页也不会停）。
MODDIR=${0%/*}
[ "$MODDIR" = "$0" ] && MODDIR=.
MODDIR=$(cd "$MODDIR" && pwd)
# 安装器环境 PATH 可能不全；service.sh 要用 /system/bin 下的 pm / md5sum / nohup。
PATH="/system/bin:/system/xbin:/data/adb/ksu/bin:$PATH"
export PATH
LOG=/data/local/tmp/dualwifi-service.log
log() { echo "[dualwifi][$(date '+%H:%M:%S')] $*" >> "$LOG"; }

# 开机尚未完成（例如重启中途安装）不抢跑：交给下次开机的 service.sh 正常起
case "$(getprop sys.boot_completed 2>/dev/null)" in
  1) ;;
  *) log "hot-install: boot not completed, leave startup to service.sh"; exit 0 ;;
esac

log "hot-install begin"
# 先停旧守护：新旧两个守护不能同时写 /data/adb/dualwifi/status.json
sh "$MODDIR/service.sh" stop >> "$LOG" 2>&1
# 后台完成收尾（DUALWIFI_ENABLE=0 时 hot 分支保持停用，不会重新拉起守护）
nohup sh "$MODDIR/service.sh" hot >> "$LOG" 2>&1 &
echo "- 双WiFi 已热切换到新版本：守护停旧起新，门户浏览器核对中"
exit 0
