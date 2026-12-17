#!/system/bin/sh
MODDIR=${0%/*}
DEX="$MODDIR/files/dualwifi.dex"
[ -s "$DEX" ] || { printf '%s\n' '{"ok":false,"error":"CLI unavailable"}'; exit 1; }

# status 走"直读文件"的快路径，不起 JVM：开屏要的信息（主网、副链状态、服务在不在）
# 全在 /data/adb/dualwifi 下，起 JVM 的开销远大于读文件，直读能让已连链路立刻上屏。
# 这里只做"搬运"：把守护写好的 status.json 原样转发，再补两个能算出的量
# （进程在不在、心跳新不新），不碰任何 Android API；要向系统查东西才走 status-deep。
# ⚠ STATE 必须与 WebUiCli.STATE 指向同一目录，改一处就要改另一处（测试会盯）。
if [ "$1" = status ] && [ "$#" -eq 1 ]; then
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
    *) [ $(( $(date +%s) - hb )) -lt 90 ] || fresh=false ;;
  esac
  # 判进程只信 PID 文件 + /proc，且必须**核对 cmdline**：PID 号会被复用，
  # 只看 /proc/<pid> 在不在，重启后就会把别的进程认成守护。
  # pgrep 不可靠（toybox 把 cmdline 尾 NUL 当空格，带 `$` 锚定恒失败，去掉锚定又命中自己）；
  # grep 直接读 NUL 分隔的 cmdline，只 fork 一次。
  # 与 service.sh daemon_alive、WebUiCli.daemonProcessAlive 同一口径，改一处就要改三处。
  pid=''
  read -r pid < "$STATE/pid" 2>/dev/null
  case $pid in
    ''|*[!0-9]*) alive=$fresh ;;
    *)
      if [ -d "/proc/$pid" ] && grep -q dualwifi.DualWifiDaemon "/proc/$pid/cmdline" 2>/dev/null; then
        alive=true
      fi
      ;;
  esac
  running=false
  [ "$alive" = true ] && [ "$fresh" = true ] && running=true
  stale=false
  [ "$alive" = true ] && [ "$fresh" = false ] && stale=true
  printf '{"ok":true,"status":%s,"running":%s,"stale":%s}\n' "$st" "$running" "$stale"
  exit 0
fi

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
  if [ "$fresh" = 0 ] && [ -f "$STATE/scan.json" ]; then
    sc=''
    read -r sc < "$STATE/scan.json" 2>/dev/null
    case $sc in
      '{'*) printf '%s\n' "$sc"; exit 0 ;;
    esac
  fi
  exec /system/bin/app_process -Djava.class.path="$DEX" /system dualwifi.WebUiCli scan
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
  exec /system/bin/app_process -Djava.class.path="$DEX" /system dualwifi.WebUiCli connect
elif [ "$1" = apply ]; then
  [ "$#" -eq 9 ] || { printf '%s\n' '{"ok":false,"error":"apply expects eight fields"}'; exit 1; }
  shift
  printf '%s\0' "$@" | /system/bin/app_process -Djava.class.path="$DEX" /system dualwifi.WebUiCli apply
elif [ "$1" = portal ]; then
  if [ "$#" -eq 3 ] || [ "$#" -eq 6 ]; then
    case "$2-$3" in
      primary-browser|primary-system|secondary-browser|secondary-system)
        action="portal-$2-$3"
        shift 3
        exec /system/bin/app_process -Djava.class.path="$DEX" /system dualwifi.WebUiCli "$action" "$@" ;;
    esac
  fi
  printf '%s\n' '{"ok":false,"error":"invalid portal target"}'
  exit 1
else
  exec /system/bin/app_process -Djava.class.path="$DEX" /system dualwifi.WebUiCli "$@"
fi
