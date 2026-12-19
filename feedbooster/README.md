# FeedBooster

双频并联模块的配套**多路径隧道服务端** Android 产品：把一台闲置 Android 手机变成常驻服务端，供装了双 Wi-Fi 模块的设备（客户端）通过两条链路同时连接。

- 纯 Java 协议实现，无 native 依赖、无需 root 即可运行（root 只用于可选的开机自启脚本）。
- 网关/电脑版服务端仍在仓库 `relay-server/`（同一协议的纯 Java 独立进程）；本目录是面向手机的 APK 封装。
- 预编译 APK 在本目录 [`feedbooster.apk`](feedbooster.apk)，也可从仓库 Releases 同页下载。
- **不内置任何服务器地址或访问令牌**：端口与令牌只保存在设备上的应用私有配置里；仓库只提供空模板与说明。

## 组成

| 文件 | 作用 |
|---|---|
| `src/main/java/dualwifi/tunnel/` | 服务端协议类（从 `dualwifi-src/tunnel/dualwifi/tunnel/` 同步的 7 个类，`TunnelServer` 增加了可嵌入的 `start()/close()/isRunning()/sessionCount()` 与日志环） |
| `src/main/java/com/feedbooster/app/TunnelService.java` | 前台服务（`specialUse`），持有 WakeLock / WifiLock，拉起 `TunnelServer`，`START_STICKY`，令牌校验 |
| `src/main/java/com/feedbooster/app/BootReceiver.java` | `BOOT_COMPLETED` / `MY_PACKAGE_REPLACED` 自启（未配置令牌时跳过） |
| `src/main/java/com/feedbooster/app/MainActivity.java` | 原生 View 状态页：运行状态、本机 IPv4、会话数、状态卡下方的「支持开发」卡片（微信收款码缩略图，点按放大）、端口/令牌配置（令牌不回显）、最近日志、启动/停止、关于（开发者 / 仓库与许可 / 支持开发入口 / 致谢） |
| `res/` / `AndroidManifest.xml` | 图标、通知小图标、支持开发收款二维码（`res/drawable-nodpi/donate_qr.png`，600×817 PNG8）、权限与组件声明（`targetSdk 35`、`minSdk 26`） |
| `service.sh` | 可选 root 开机兜底脚本，复制到 `/data/adb/service.d/feedbooster.sh`；读可选 `/data/adb/feedbooster/hotspot-cidr` 添加热点回程规则 |
| `build.sh` | 手工构建 APK（aapt2 + javac + d8 + zipalign + apksigner），不依赖 Gradle/网络 |
| `debug.keystore` | 固定 debug 签名（非机密，仅用于稳定覆盖安装） |

## 构建

```sh
sh feedbooster/build.sh          # 产物：build/feedbooster/feedbooster.apk
```

依赖 devkit：JDK 17、Android SDK（`platforms/android-35`、`build-tools/35.0.0`）、`python3`。可通过 `ANDROID_SDK_ROOT`、`JAVA_HOME`、`DEVKIT` 覆盖路径。

## 使用

1. 安装 APK 到服务端手机（`adb install -r build/feedbooster/feedbooster.apk`）。
2. 打开 FeedBooster，填写监听端口（默认 18443）与访问令牌，点「保存并启动」；通知栏出现常驻通知即表示在运行。
3. 在客户端（双 WiFi 模块）的「功能 → 多路径隧道」里点「发现局域网服务器」：服务端运行中时会在局域网 UDP 18444 应答，面板自动填入服务器地址与端口；访问令牌仍需按服务端设置手动填写并保存。也可以手动填写服务端手机在两条链路上都可访问到的 IP、端口与令牌。
   - 局域网发现只回答固定询问串，回包只有服务名与监听端口，不包含令牌；发现线程随服务启停。
4. 可选：root 设备把 `service.sh` 放到 `/data/adb/service.d/feedbooster.sh`（`chmod 755`），开机自动拉起前台服务。未装该脚本时由 `BootReceiver` 或用户打开应用启动。

### 调试参数（仅设备，不写入仓库）

```sh
# 由 root shell 启动/重启服务并直接写入配置（不经过界面）
adb shell su -c "am start-foreground-service --user 0 -n com.feedbooster.app/.TunnelService --ei port 18443 --es token '<令牌>'"
```

## 权限与电量

- 需要的权限：`INTERNET`、`ACCESS_NETWORK_STATE`、`ACCESS_WIFI_STATE`、`WAKE_LOCK`、`RECEIVE_BOOT_COMPLETED`、`POST_NOTIFICATIONS`、`FOREGROUND_SERVICE`、`FOREGROUND_SERVICE_SPECIAL_USE`。
- 服务运行在前台且持 WakeLock + WifiLock，锁屏后仍保持监听与 Wi-Fi 链路；部分厂商（如荣耀 MagicOS）会拦截后台自启，可在系统电池/启动管理里允许本应用自启、关闭电池优化，或使用 root 的 `service.d` 脚本。
- 协议当前只做令牌认证、**不加密**；公网暴露请自行套 WireGuard / SSH / TLS 反代。服务端监听 `0.0.0.0:端口`，同网段可达即可被客户端连接；校园网门户未认证时服务端出入站取决于设备默认网络。
- **服务端同时开着个人热点，给客户端当第二链路**：热点网段直连路由在 `main` 表，但应用 socket 按主网 fwmark 查主网表会把回包从主网发走。在 `/data/adb/feedbooster/hotspot-cidr` 写热点网段（一行，如 `10.190.79.0/24`），root 的 `service.sh` 会加 `ip rule priority 15900 to <热点网段> lookup main`；需要 root（荣耀 GT Pro 实测用此方式让热点入口的第二条隧道路径连通）。

## 与模块协议同步

`src/main/java/dualwifi/tunnel/` 的 7 个类（`Frame`、`PathConn`、`ReorderBuffer`、`SendCache`、`SeqWindow`、`StreamRelay`、`TunnelServer`）复制自模块 `dualwifi-src/tunnel/dualwifi/tunnel/`（v1.35）。修改隧道帧格式/重排/NACK/缓存参数时需同时更新两处并重打包 APK。
