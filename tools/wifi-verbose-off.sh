#!/system/bin/sh
# 关掉系统的「WiFi 详细日志」。
#
# 为什么需要它：
#   本机 ROM 的 framework 资源 config_wifiVerboseLoggingAlwaysOnLevel = 1，
#   也就是详细日志开机就强制打开。打开之后，系统设置页（ZuiSettings）会把
#   每个网络的摘要渲染成一长串调试文本：
#     WHUT-DORM,已连接 / f = 5260 c4:69:f0:6c:61:53 standard = WLAN 6 rssi = -49
#     score = 60  tx=0.8, 0.1, 0.0  rx=0.3 hasInternet:true, isDefaultNetwork:true,
#     isLowQuality:false [(1) {c4:69:f0:6c:43:e3=2462,-66,WLAN 6,3s}; …]
#   这段文本来自 AOSP WifiEntry.getSummary(concise=false)，concise 的官方注释
#   就是「e.g., verbose logging」。
#
# 为什么不做进模块：
#   这是 ROM 的特性，不是模块造成的——模块不写 settings、不碰 verbose，
#   只有用户装了这个模块才会出现的东西才该固化进模块生命周期。
#   所以这里给一个独立脚本，用不用、什么时候用，由你自己决定。
#
# 用法（需要 root）：
#   sh wifi-verbose-off.sh          # 关掉（默认动作）
#   sh wifi-verbose-off.sh status   # 只看当前级别
#   sh wifi-verbose-off.sh 1        # 恢复 ROM 原样（重新打开）
#
# 注意：`cmd wifi set-verbose-logging` 只改运行态，不落 settings，
# 所以重启后 ROM 会重新读成 1。要每次开机都生效，请把它挂到你自己的开机脚本，
# 别指望这个模块替你做。

cur_level() {
  dumpsys wifi 2>/dev/null | grep -m1 'mVerboseLoggingLevel' | tr -dc '0-9'
}

show() {
  lv=$(cur_level)
  case "$lv" in
    '') echo "读不到 mVerboseLoggingLevel（WiFi 服务可能还没起来）" ;;
    0)  echo "详细日志：已关闭（设置页摘要显示「已连接 / 已保存」）" ;;
    *)  echo "详细日志：开启（级别 $lv；设置页会把网络摘要显示成调试文本）" ;;
  esac
}

case "$1" in
  status|-s|--status)
    show
    ;;
  1|on|enable)
    cmd wifi set-verbose-logging enabled
    show
    ;;
  ''|0|off|disable)
    cmd wifi set-verbose-logging disabled
    show
    ;;
  *)
    echo "用法：sh wifi-verbose-off.sh [status|0|1]"
    exit 2
    ;;
esac
