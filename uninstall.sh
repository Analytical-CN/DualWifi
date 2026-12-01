#!/system/bin/sh
# 卸载：先把设备还原（模式位归零、守护退出、门户浏览器卸掉），再清掉模块自己留下的目录。
MODDIR=${0%/*}
/system/bin/sh "$MODDIR/service.sh" restore

# 偏好与运行状态放在模块目录之外（否则重装模块会把它们一并覆盖掉），
# KernelSU 删模块时不会碰这里，必须自己清。
rm -rf /data/adb/dualwifi
