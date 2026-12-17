# 双频并联（KernelSU 模块）· v1.29

让设备同时连两个 WiFi（一个 5G、一个 2.4G），自动建链、断线自愈，自带门户浏览器解决校园网网页认证。不改系统分区，卸载即还原。

**下载**：[最新版本](https://github.com/Analytical-CN/DualWifi/releases/latest)

## 能不能装

root shell 里跑三条命令，全过再装：

```sh
getprop ro.build.version.sdk                                           # ≥ 33（Android 13+）
cmd wifi -h | grep set-multi-internet-mode                             # 有输出
dumpsys wifi | grep config_wifiMultiStaMultiInternetConcurrencyEnabled  # value: true
```

不过就是系统或厂商没开这个能力，模块补不了。另需 **KernelSU**（Magisk 下建链能用、面板打不开）和 **arm64** 设备。系统设置里本来就有「双 WiFi」开关的机型用的是厂商私有实现，用自带的就行，别装这个。

## 怎么用

KernelSU 里装 zip，新管理器装完即生效、旧管理器重启一次。打开模块面板，点另一频段的网络、输密码就连上；要网页认证的再点「网页登录」，浏览器自动填好账号，你点登录。升级直接重装 zip，选过的网络和账号都不丢。卸载在 KSU 里移除，链路、账号、状态一起清干净。

## 几条边界

- 只连主网的互补频段；建链要几秒，信号弱时连不上。
- 未保存的网络不会自动连；两条链路各要登一次门户（独立 IP）。
- 息屏后已建的链路照常用，但不会新建，亮屏自动补；通知只留一条。
- 只在联想 Y700 / Android 16 / KernelSU 上实测过，其他机型看上面三条自检。

设计判据和状态字段见 `文档/`，编译打包见 `build.sh` / `package.sh`，排障看守护日志 `/data/local/tmp/dualwifi-daemon.log`。
