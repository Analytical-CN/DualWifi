#!/system/bin/sh
# FeedBooster 开机自启脚本。安装到 root 设备：/data/adb/service.d/feedbooster.sh（755）。
# 端口与访问令牌保存在应用私有配置 /data/data/com.feedbooster.app/shared_prefs/feedbooster.xml；
# 本脚本不包含任何服务器地址或令牌。仅在已配置令牌时拉起前台服务。
PKG=com.feedbooster.app
PREF=/data/data/$PKG/shared_prefs/feedbooster.xml

i=0
while [ "$(getprop sys.boot_completed 2>/dev/null)" != "1" ] && [ $i -lt 90 ]; do
  sleep 2
  i=$((i+1))
done
sleep 15

# 可选：本机开热点给客户端当第二链路时，回包需走热点接口；
# 在 /data/adb/feedbooster/hotspot-cidr 写热点网段（如 10.190.79.0/24），
# 此规则优先于应用按主网 fwmark 的路由查找，用 main 表的热点直连路由送回热点。
HOTSPOT_CIDR_FILE=/data/adb/feedbooster/hotspot-cidr
if [ -f "$HOTSPOT_CIDR_FILE" ]; then
  CIDR=$(head -n 1 "$HOTSPOT_CIDR_FILE" 2>/dev/null | tr -d ' \r\n')
  case "$CIDR" in
    [0-9]*/*)
      /system/bin/ip rule del priority 15900 to "$CIDR" lookup main 2>/dev/null
      /system/bin/ip rule add priority 15900 to "$CIDR" lookup main 2>/dev/null
      ;;
  esac
fi

if [ ! -f "$PREF" ] || ! grep -q 'name="token"' "$PREF" 2>/dev/null; then
  exit 0
fi

n=0
while [ $n -lt 3 ]; do
  if pidof "$PKG" >/dev/null 2>&1; then
    exit 0
  fi
  /system/bin/am start-foreground-service --user 0 -n $PKG/.TunnelService >/dev/null 2>&1
  sleep 8
  n=$((n+1))
done
