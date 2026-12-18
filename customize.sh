#!/system/bin/sh
# KernelSU 热安装协议：安装器导出 KSU_HAS_HOT_INSTALL=true 时可用
# （KernelSU 4.2.1+ / YukiSU / SukiSU Ultra 等支持该协议的安装器）。
#
# 默认安装只把新文件放进 /data/adb/modules_update/，重启后才替换生效。
# 本模块不写 system/、没有 sepolicy.rule / system.prop，唯一开机动作就是 service.sh
# 起守护和核对门户 APK —— 这两件事都可以在热切换后现场补做（见 hot-install.sh），
# 所以这里直接向安装器请求热安装：安装结束即把 modules_update 换到 modules/，
# 并运行 hot-install.sh，用户不用重启设备。
#
# 不支持该协议的安装器会忽略这两个变量，自动退回“重启后生效”，不会更糟。
if [ "$KSU_HAS_HOT_INSTALL" = "true" ]; then
  export MODULE_HOT_INSTALL_REQUEST=true
  export MODULE_HOT_RUN_SCRIPT=hot-install.sh
  if command -v ui_print >/dev/null 2>&1; then
    ui_print "- 请求热安装：装完立即切换并重启守护，无需重启设备"
  else
    echo "- 请求热安装：装完立即切换并重启守护，无需重启设备"
  fi
fi
# TUN 接管用的原生组件需要可执行位（模块解包不一定保留权限）。
chmod 755 "$MODPATH/files/hev-socks5-tunnel" 2>/dev/null || true
