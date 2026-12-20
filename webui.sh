#!/system/bin/sh
MODDIR=${0%/*}
DEX="$MODDIR/files/dualwifi.dex"
[ -s "$DEX" ] || { printf '%s\n' '{"ok":false,"error":"CLI unavailable"}'; exit 1; }

# 心跳新鲜度（内建 read）：守护把开机经过秒数写 hb_up，shell 用内建 read 读 /proc/uptime 比较，
# 省掉每个面板请求一次 date 子进程（实测 ~4.6ms）；旧守护没有 hb_up 时退回 date。
hb_fresh() {
  local hbup up now
  hbup=''
  read -r hbup < "$1/hb_up" 2>/dev/null
  case $hbup in ''|*[!0-9]*) hbup='' ;; esac
  if [ -n "$hbup" ]; then
    up=''
    read -r up _ < /proc/uptime 2>/dev/null
    case $up in ''|*[!0-9.]*) up='' ;; esac
    up=${up%%.*}
    if [ -n "$up" ]; then
      [ "$up" -ge "$hbup" ] && [ $((up - hbup)) -lt 90 ] && return 0
      return 1
    fi
  fi
  now=$(date +%s 2>/dev/null)
  case $now in ''|*[!0-9]*) return 0 ;; esac
  [ $((now - $2)) -lt 90 ]
}

# status 走"直读文件"的快路径，不起 JVM：开屏要的信息（主网、副链状态、服务在不在）
# 全在 /data/adb/dualwifi 下，起 JVM 的开销远大于读文件，直读能让已连链路立刻上屏。
# 这里只做"搬运"：把守护写好的 status.json 原样转发，再补两个能算出的量
# （进程在不在、心跳新不新），不碰任何 Android API；要向系统查东西才走 status-deep。
# ⚠ STATE 必须与 WebUiCli.STATE 指向同一目录，改一处就要改另一处（测试会盯）。
# status/boot 共用一条直读快路径：boot 额外带回扫描缓存，开屏只需一条 shell 命令
# （从"状态一次 exec + 缓存扫描一次 exec"降为一次），新鲜度判定仍只在面板一处。
if [ "$1" = status ] || [ "$1" = boot ]; then
  [ "$#" -eq 1 ] || exit 1
  STATE=/data/adb/dualwifi
  # 三个文件都是一行，用 shell 内建 read 读，不要 cat：每次 cat 都要起子进程，
  # fork 开销比读这几个小文件本身大得多。
  # read 读到无换行结尾的文件会返回 1，但值已拿到，不用管返回值。
  st=''
  read -r st < "$STATE/status.json" 2>/dev/null
  case $st in
    '{'*) ;;
    *) st='{}' ;;
  esac
  alive=false
  # 先算心跳，再判进程：没有 PID 文件时（老版本守护）要退化成按心跳判活。
  fresh=true
  hb=''
  read -r hb < "$STATE/hb" 2>/dev/null
  case $hb in
    ''|*[!0-9]*) ;;
    *) hb_fresh "$STATE" "$hb" || fresh=false ;;
  esac
  # 判进程只信 PID 文件 + /proc，且必须**核对 cmdline**：PID 号会被复用，
  # 只看 /proc/<pid> 在不在，重启后就会把别的进程认成守护。
  # pgrep 不可靠（toybox 把 cmdline 尾 NUL 当空格，带 `$` 锚定恒失败，去掉锚定又命中自己）；
  # 用 shell 内建 read 直接读 cmdline（实测 NUL 不影响 case 匹配），不 fork grep。
  # 与 service.sh daemon_alive、WebUiCli.daemonProcessAlive 同一口径，改一处就要改三处。
  pid=''
  read -r pid < "$STATE/pid" 2>/dev/null
  case $pid in
    ''|*[!0-9]*) alive=$fresh ;;
    *)
      if [ -d "/proc/$pid" ]; then
        cmdline=''
        IFS= read -r cmdline < "/proc/$pid/cmdline" 2>/dev/null
        case $cmdline in
          *dualwifi.DualWifiDaemon*) alive=true ;;
        esac
      fi
      ;;
  esac
  running=false
  [ "$alive" = true ] && [ "$fresh" = true ] && running=true
  stale=false
  [ "$alive" = true ] && [ "$fresh" = false ] && stale=true
  # 版本号唯一来源 module.prop（面板标题旁显示，不硬编码在页面里）：read 内建读，
  # 不 fork；值只收 v[0-9A-Za-z._-] 字符集，坏值回空串不破坏 JSON。
  ver=''
  while IFS='=' read -r vk vv; do
    if [ "$vk" = version ]; then ver=$vv; break; fi
  done < "$MODDIR/module.prop" 2>/dev/null
  case $ver in
    v[0-9A-Za-z._-]*) ;;
    *) ver='' ;;
  esac
  if [ "$1" = status ]; then
    printf '{"ok":true,"version":"%s","status":%s,"running":%s,"stale":%s}\n' "$ver" "$st" "$running" "$stale"
    exit 0
  fi
  # boot：把面板首屏要的扫描缓存一次带回（内建 read，不 fork；没有/坏文件给空占位）。
  sc=''
  [ -f "$STATE/scan.json" ] && read -r sc < "$STATE/scan.json" 2>/dev/null
  case $sc in
    '{'*) ;;
    *) sc='{"ok":true,"networks":[],"ts":0,"note":"no cache; panel will refresh"}' ;;
  esac
  printf '{"ok":true,"version":"%s","status":%s,"running":%s,"stale":%s,"scan":%s}\n' "$ver" "$st" "$running" "$stale" "$sc"
  exit 0
fi

# 常驻命令通道：守护在跑时把命令交给它执行，免去每次起 JVM（约 1 秒）。
# 协议：请求写 req/<tok>（NUL 分隔 argv + 空字段终止 + 原样 stdin），tok 写进
# request.fifo 唤醒守护，再从 resp/<tok> 读回 JSON；守护按需清空两目录。
# 不可用或超时返回 1 且不输出，调用方退回起 JVM 的老路径。
STATE=/data/adb/dualwifi
via_channel() {
  [ -p "$STATE/request.fifo" ] || return 1
  pid=''
  read -r pid < "$STATE/pid" 2>/dev/null
  case $pid in ''|*[!0-9]*) return 1 ;; esac
  [ -d "/proc/$pid" ] || return 1
  cmdline=''
  IFS= read -r cmdline < "/proc/$pid/cmdline" 2>/dev/null
  case $cmdline in *dualwifi.DualWifiDaemon*) ;; *) return 1 ;; esac
  hb=''
  read -r hb < "$STATE/hb" 2>/dev/null
  case $hb in ''|*[!0-9]*) return 1 ;; esac
  hb_fresh "$STATE" "$hb" || return 1
  tok="$$.$RANDOM"
  req="$STATE/req/$tok"
  resp="$STATE/resp/$tok"
  rm -f "$resp"
  mkfifo "$resp" 2>/dev/null || return 1
  # 读端必须在发请求前打开（O_RDWR 不自阻）：否则守护写回时还没有读者，
  # 数据随最后一个 fd 关闭被丢弃，客户端只能等到超时。
  exec 3<> "$resp" || { rm -f "$resp"; return 1; }
  { printf '%s\0' "$@"; printf '\0'; cat; } > "$req" 2>/dev/null || { exec 3<&-; rm -f "$req" "$resp"; return 1; }
  printf '%s\n' "$tok" > "$STATE/request.fifo" 2>/dev/null || { exec 3<&-; rm -f "$req" "$resp"; return 1; }
  IFS= read -r -t 20 out <&3
  rc=$?
  exec 3<&-
  rm -f "$req" "$resp"
  [ "$rc" = 0 ] && [ -n "$out" ] || return 1
  printf '%s\n' "$out"
  return 0
}

# scan 分两档：scan 吐上一次的产物（面板开屏用），scan fresh 才真扫（点「刷新」或缓存为空时）。
# 缓存的意义：WebUiCli 扫描要等系统回填，且每次扫完就扔掉结果；已连接和刚扫到的网络
# 短时间内不会变，没必要让用户为同一份数据反复等一次完整扫描。
if [ "$1" = scan ]; then
  shift
  fresh=0
  [ "$1" = fresh ] && fresh=1
  STATE=/data/adb/dualwifi
  # 有就先给，不管多旧——旧数据也比空白强，用不用由面板按文件里的 ts 决定。
  # 这里如果再卡一个年龄，就变成"两处各判一次新鲜度"，两边阈值不一致时
  # 会出现"缓存明明能用却被判过期、于是又扫了一遍"。
  if [ "$fresh" = 0 ]; then
    sc=''
    [ -f "$STATE/scan.json" ] && read -r sc < "$STATE/scan.json" 2>/dev/null
    case $sc in
      '{'*) printf '%s\n' "$sc"; exit 0 ;;
    esac
    # 没有扫描缓存：立刻回空表让面板先把界面画出来（约 30ms，快路径返回），
    # 面板见到 ts=0 会在后台发一次 scan fresh 补数据。以前这里直接走系统扫描
    # 把首屏卡 2.7 秒（骨架一直挂着）。
    printf '%s\n' '{"ok":true,"networks":[],"ts":0,"note":"no cache; panel will refresh"}'
    exit 0
  fi
  via_channel scan </dev/null && exit 0
  exec /system/bin/app_process -Djava.class.path="$DEX" /system dualwifi.WebUiCli scan
fi

# 支持开发：面板「保存收款码到相册」。纯 shell 快路径（不起 JVM、不占守护命令通道）：
# 把随包 webroot/img/donate.png 复制到 Pictures 并通知媒体库，文件名用 ASCII，
# 避免个别文件管理器中文转码异常。失败返回 ok=false，面板据此报错。
if [ "$1" = donate-save ]; then
  [ "$#" -eq 1 ] || { printf '%s\n' '{"ok":false,"error":"donate-save takes no arguments"}'; exit 1; }
  SRC="$MODDIR/webroot/img/donate.png"
  DST=/sdcard/Pictures/DualWifi-donate.png
  if [ -s "$SRC" ] && mkdir -p /sdcard/Pictures 2>/dev/null && cp -f "$SRC" "$DST" 2>/dev/null && [ -s "$DST" ]; then
    am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d "file://$DST" >/dev/null 2>&1 || true
    printf '{"ok":true,"path":"%s"}\n' "$DST"
  else
    printf '%s\n' '{"ok":false,"error":"save failed"}'
  fi
  exit 0
fi

# 面板上的「启动服务」。这条存在的理由很实际：面板是用户唯一能碰到模块的地方，
# 守护被系统杀掉（内存压力、system_server 重启）之后，没有这条路径就只能去开终端，
# 而绝大多数人不知道该跑什么。它是人工兜底，不是看门狗——模块自己不会反复拉起。
# 用 restart 不用 start：pid 文件可能留着上一轮的号，restart 会先核对身份再决定杀不杀，
# 最后一定尝试拉起。真正起来的证据是 pid 文件 + /proc 的类名核对，由面板轮询确认。
if [ "$1" = start ]; then
  [ -s "$MODDIR/service.sh" ] || { printf '%s\n' '{"ok":false,"error":"CLI unavailable"}'; exit 1; }
  sh "$MODDIR/service.sh" restart >> /data/local/tmp/dualwifi-service.log 2>&1
  printf '{"ok":true}\n'
  exit 0
fi

if [ "$1" = connect ]; then
  [ "$#" -eq 1 ] || { printf '%s\n' '{"ok":false,"error":"connect accepts NUL-delimited stdin only"}'; exit 1; }
  via_channel connect && exit 0
  exec /system/bin/app_process -Djava.class.path="$DEX" /system dualwifi.WebUiCli connect
elif [ "$1" = apply ]; then
  [ "$#" -eq 9 ] || { printf '%s\n' '{"ok":false,"error":"apply expects eight fields"}'; exit 1; }
  shift
  via_channel apply && exit 0
  printf '%s\0' "$@" | /system/bin/app_process -Djava.class.path="$DEX" /system dualwifi.WebUiCli apply
elif [ "$1" = portal ]; then
  if [ "$#" -eq 3 ] || [ "$#" -eq 6 ]; then
    case "$2-$3" in
      primary-browser|primary-system|secondary-browser|secondary-system)
        action="portal-$2-$3"
        shift 3
        via_channel "$action" "$@" </dev/null && exit 0
        exec /system/bin/app_process -Djava.class.path="$DEX" /system dualwifi.WebUiCli "$action" "$@" ;;
    esac
  fi
  printf '%s\n' '{"ok":false,"error":"invalid portal target"}'
  exit 1
else
  via_channel "$@" </dev/null && exit 0
  # 守护不在时退化为起 JVM：这些动作不需要 stdin，显式关闭避免 adb/su 的 pty 让它等不到 EOF。
  exec /system/bin/app_process -Djava.class.path="$DEX" /system dualwifi.WebUiCli "$@" </dev/null
fi
