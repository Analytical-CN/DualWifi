#!/system/bin/sh
# 双WiFi 守护生命周期：启动 / 卸载还原。
# 还原原则：进程退出 → binder 死亡 → 系统自动 releaseNetworkFor 拆第二条链路；
# 本脚本只把多网络模式位设回 0，不碰保存网络、密码或系统设置。

MODDIR=${0%/*}
# 用相对文件名调用时（cd 目录后 sh service.sh），${0%/*} 会原样返回文件名而不是目录，
# 结果 config.sh 读不到、dex 也找不到，守护静默起不来。这里把它归一成绝对目录。
[ "$MODDIR" = "$0" ] && MODDIR=.
MODDIR=$(cd "$MODDIR" && pwd)
[ -f "$MODDIR/config.sh" ] && . "$MODDIR/config.sh"
DUALWIFI_ENABLE=${DUALWIFI_ENABLE:-1}

log() { echo "[dualwifi][$(date '+%m-%d %H:%M:%S')] $*" >> /data/local/tmp/dualwifi-service.log; }

# 判"守护在不在"：以 PID 文件为准（守护启动时写），/proc 确认它还活着；
# 没有 PID 文件（老版本守护）才退回 pgrep 兜底。
# 不用 pkill/pgrep -f 匹配命令行：toybox 把 cmdline 末尾 NUL 当空格，带 `$` 锚定恒失败。
daemon_alive() {
  pid=$(cat /data/adb/dualwifi/pid 2>/dev/null)
  case $pid in
    ''|*[!0-9]*) pgrep -f dualwifi.DualWifiDaemon >/dev/null 2>&1 ;;
    *)
      [ -d "/proc/$pid" ] || return 1
      # 只认号码会认错人：重启后 PID 空间重置，同一个号会被别的进程占住。
      # 必须核对 cmdline 里的类名，否则会把别的进程当成守护、误判"已在跑"。
      # grep 直接读 NUL 分隔的 cmdline，不用 tr 再 fork 一次。
      # 匹配类名而不是目录名：service.sh 自己的命令行里也有 "dualwifi"。
      grep -q dualwifi.DualWifiDaemon "/proc/$pid/cmdline" 2>/dev/null
      ;;
  esac
}

# 副链分流的 ip 规则清单：守护成功加规则后写到 /data/adb/dualwifi/relay-rules
# （每行 "v4|v6 优先级 uid"）。停守护/还原/卸载必须删掉，否则副链拆了规则还在。
# 删除按「优先级 + uidrange + fwmark」精确匹配，不依赖 lookup 表名（副链断开后表名可能已不存在）。
cleanup_relay_rules() {
  f=/data/adb/dualwifi/relay-rules
  [ -f "$f" ] || return 0
  while read -r fam pri uid; do
    case "$fam" in
      v4) /system/bin/ip rule del priority "$pri" uidrange "$uid-$uid" fwmark 0/0xffffffff 2>/dev/null ;;
      v6) /system/bin/ip -6 rule del priority "$pri" uidrange "$uid-$uid" fwmark 0/0xffffffff 2>/dev/null ;;
    esac
  done < "$f"
  rm -f "$f"
  log "relay rules cleaned"
}

# TUN 接管（root TUN + hev-socks5-tunnel）留下的策略路由/接口/进程：
# 规则清单 /data/adb/dualwifi/tun-rules 每行 "优先级 uid"；删除按 priority+uidrange+fwmark 精确匹配。
# 路由表 881 是本模块专用；hev pid 文件先核对 cmdline 再杀，避免 pid 复用误杀。
cleanup_tun_capture() {
  f=/data/adb/dualwifi/tun-rules
  p=/data/adb/dualwifi/hev-tunnel.pid
  [ -f "$f" ] || [ -f "$p" ] || [ -d /sys/class/net/dualwifi_tun ] || return 0
  if [ -f "$f" ]; then
    while read -r pri uid; do
      /system/bin/ip rule del priority "$pri" uidrange "$uid-$uid" fwmark 0/0x30000 2>/dev/null
    done < "$f"
    rm -f "$f"
  fi
  /system/bin/ip route flush table 881 2>/dev/null
  if [ -f "$p" ]; then
    pid=$(cat "$p" 2>/dev/null)
    case "$pid" in
      ''|*[!0-9]*) ;;
      *)
        if [ -d "/proc/$pid" ] && grep -q hev-socks5-tunnel "/proc/$pid/cmdline" 2>/dev/null; then
          kill "$pid" 2>/dev/null
          sleep 0.3
          [ -d "/proc/$pid" ] && kill -9 "$pid" 2>/dev/null
        fi
        ;;
    esac
    rm -f "$p"
  fi
  /system/bin/ip link del dualwifi_tun 2>/dev/null
  log "tun capture cleaned"
}

stop_daemon() {
  log "stop daemon"
  pid=$(cat /data/adb/dualwifi/pid 2>/dev/null)
  case $pid in
    ''|*[!0-9]*) ;;
    *)
      # 杀之前先验明正身。PID 会被复用，照着旧号码 kill 等于朝无关进程开枪——
      # 重启后点一次"重启服务"就可能杀掉系统里的别的服务。
      if [ -d "/proc/$pid" ] && grep -q dualwifi.DualWifiDaemon "/proc/$pid/cmdline" 2>/dev/null; then
        kill "$pid" 2>/dev/null
        n=0
        while [ "$n" -lt 10 ] && [ -d "/proc/$pid" ]; do sleep 0.3; n=$((n + 1)); done
        if [ -d "/proc/$pid" ]; then kill -9 "$pid" 2>/dev/null; fi
        log "daemon $pid stopped"
      else
        log "pid $pid is not our daemon, nothing to kill"
      fi
      ;;
  esac
  # 刻意**不删** pid 文件：它是"这个守护曾经是谁"的唯一凭据。
  # 删掉后判活只能退回"心跳新鲜＝大概活着"，刚杀完的面板还会说"服务运行中"。
  # 留着它，读的一方看到 pid 却 /proc 里没有，就能干脆地说"已经没了"。
  # 守护下次启动会覆盖，卸载时由 restore 负责清。
  # PID 文件缺失时的兜底。这里可以用 pgrep：调用方命令行（sh .../service.sh）不含类名，
  # pgrep 自身也会被它排除。
  for p in $(pgrep -f dualwifi.DualWifiDaemon 2>/dev/null); do
    kill "$p" 2>/dev/null
  done
  cleanup_relay_rules
  cleanup_tun_capture
}

# 卸载还原：KSU 卸载时 pre-fs 数据阶段仍可执行；moduleroot 存在 remove 标记即还原。
restore() {
  cmd wifi set-multi-internet-mode 0 >> /data/local/tmp/dualwifi-service.log 2>&1
  # 接管主链时临时关闭的「已连接网络选择」还原为系统默认（0=不覆盖）
  cmd wifi set-network-selection-config enabled enabled -a 0 >> /data/local/tmp/dualwifi-service.log 2>&1 || true
  # 没有 get-multi-internet-mode 子命令（写了只会往日志里塞 "Unknown command"），
  # 要核对就从 dumpsys 读运行时那位。
  log "restore: multi-internet-mode → 0"
  stop_daemon
  # 解除 ZUI 自启白名单里给模块门户加的条目（只有带 zuisecurity 的 ROM 会动作，失败忽略）。
  [ -s "$MODDIR/files/dualwifi.dex" ] && CLASSPATH="$MODDIR/files/dualwifi.dex" \
    /system/bin/app_process /system/bin dualwifi.ZuiAutorun remove >> /data/local/tmp/dualwifi-service.log 2>&1
  # 只有卸载/还原才清 PID 文件：模块都不要了，别在状态目录里留凭据。
  rm -f /data/adb/dualwifi/pid
  # 门户归属不动系统包（靠入口别名 + 首选 Activity 切换），这里收起模块写入的首选并停用别名。
  # 系统登录窗也一并恢复，否则卸载/还原后系统永远弹不出门户登录页。
  cmd package clear-package-preferred-activities dualwifi.portal >/dev/null 2>&1
  pm disable dualwifi.portal/dualwifi.portal.PortalEntry >/dev/null 2>&1
  if pm list packages -d 2>/dev/null | grep -qx 'package:com.android.captiveportallogin'; then
    pm enable com.android.captiveportallogin >> /data/local/tmp/dualwifi-service.log 2>&1 \
      && log "system captive portal app enabled"
  fi
  # 解除通知常驻/后台跑给模块浏览器加的豁免（改过的系统状态必须写进还原路径）。
  cmd deviceidle whitelist -dualwifi.portal >/dev/null 2>&1
  # 模块自带的门户浏览器也一并卸掉：留着它没人能用（入口只在面板里），
  # 而且里面存着门户账号，模块都不要了就该清干净。
  if pm list packages 2>/dev/null | grep -qx 'package:dualwifi.portal'; then
    pm uninstall dualwifi.portal >> /data/local/tmp/dualwifi-service.log 2>&1 \
      && log "portal app uninstalled"
  fi
  exit 0
}

# 门户浏览器是独立 APK（渲染交给系统 WebView），不装它，面板上"网页登录"点了不会有任何反应。
# 模块自带一份，开机比对"设备上已装的那份"与"包内这份"的内容，不一致就覆盖安装。
# 不能只判包名是否存在：旧版浏览器同样占着这个包名，会被当成"已装"跳过。
# pm install -r 保留应用数据，门户账号不会被清掉。
# 开机早期 PackageManager 可能还没就绪，所以要重试，不能一次失败就放弃。
ensure_portal_app() {
  # Android 13+ 发通知要运行时权限：模块浏览器负责常驻状态通知，装好就授予，
  # 否则守护发的通知会静默消失（root 的 pm grant 可授）。
  grant_notify_permission() {
    pm grant dualwifi.portal android.permission.POST_NOTIFICATIONS >/dev/null 2>&1
  }
  apk="$MODDIR/files/portal.apk"
  if [ ! -s "$apk" ]; then log "portal apk missing, skip"; return 0; fi
  want=$(md5sum "$apk" 2>/dev/null | cut -d' ' -f1)
  p=$(pm path dualwifi.portal 2>/dev/null | head -1)
  p=${p#package:}
  cur=""
  [ -n "$p" ] && cur=$(md5sum "$p" 2>/dev/null | cut -d' ' -f1)
  if [ -n "$want" ] && [ "$cur" = "$want" ]; then
    log "portal app up to date"
    grant_notify_permission
    return 0
  fi
  n=0
  while [ "$n" -lt 6 ]; do
    if pm install -r "$apk" >> /data/local/tmp/dualwifi-service.log 2>&1; then
      # 返回码成功不等于落地内容就是这一份，装完再核一次
      p=$(pm path dualwifi.portal 2>/dev/null | head -1)
      p=${p#package:}
      cur=""
      [ -n "$p" ] && cur=$(md5sum "$p" 2>/dev/null | cut -d' ' -f1)
      if [ "$cur" = "$want" ]; then
        log "portal app installed"
        grant_notify_permission
        # 守护先于装包启动：它启动时新 APK 还没装、入口别名不存在。装完后按当前
        # 归属补应用一次，让系统门户 intent 立刻能路由到模块浏览器。
        if [ "$(cat /data/adb/dualwifi/portal-owner 2>/dev/null)" = "module" ]; then
          /system/bin/app_process -Djava.class.path="$MODDIR/files/dualwifi.dex" /system \
            dualwifi.WebUiCli portal-owner module >> /data/local/tmp/dualwifi-service.log 2>&1
        fi
        return 0
      fi
      log "portal app md5 mismatch after install"
    fi
    n=$((n + 1))
    log "portal app install retry $n"
    sleep 5
  done
  log "portal app install FAILED after retries"
}

start_daemon() {
  # 已在跑则不重复拉起（禁"死了再拉"，这里只是防开机脚本执行两次）
  if daemon_alive; then
    log "daemon already running, skip"
    return 0
  fi
  local dex="$MODDIR/files/dualwifi.dex"
  if [ ! -s "$dex" ]; then log "dex missing/empty: $dex"; return 1; fi
  local dlog=/data/local/tmp/dualwifi-daemon.log
  # 启动前轮转超过 2MB 的旧日志，只留一份备份，避免无限增长。
  if [ -f "$dlog" ]; then
    sz=$(wc -c < "$dlog" 2>/dev/null | tr -d ' ')
    case "$sz" in ''|*[!0-9]*) sz=0 ;; esac
    if [ "$sz" -gt 2097152 ]; then mv -f "$dlog" "$dlog.1"; fi
  fi
  # 推任何文件前先验非空（已在上面 -s 校验）；app_process 常驻持有 NetworkCallback
  nohup /system/bin/app_process -Djava.class.path="$dex" /system dualwifi.DualWifiDaemon \
    >> "$dlog" 2>&1 &
  log "daemon started pid=$!"
}

case "$1" in
  restore|uninstall) restore ;;
  stop) stop_daemon ;;
  # 部署用：只换了 dex，不需要走开机那套"等 boot_completed + 8 秒"。
  restart) stop_daemon; start_daemon ;;
  # 热安装（hot-install.sh 停旧守护后后台调用）：模块目录已是新版本，不等待开机，
  # 直接起新守护并核对门户 APK。DUALWIFI_ENABLE=0 时保持停用。
  hot)
    [ "$DUALWIFI_ENABLE" = "1" ] || { log "hot: disabled, keep daemon stopped"; exit 0; }
    start_daemon
    ensure_portal_app
    ;;
  *)
    log "service enter enable=$DUALWIFI_ENABLE"
    [ "$DUALWIFI_ENABLE" = "1" ] || { log "disabled, nothing to do"; exit 0; }
    # 等系统启动完成再建链，避免早期 WiFi 栈未就绪
    until [ "$(getprop sys.boot_completed 2>/dev/null)" = "1" ]; do sleep 5; done
    sleep 8
    start_daemon
    # 先起守护（双链先建成），再装浏览器 APK——装包会占住 PackageManager 一小会儿，
    # 反过来会让建链白等一个开机周期。
    ensure_portal_app
    ;;
esac
