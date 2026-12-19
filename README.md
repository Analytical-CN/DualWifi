# DualWifi · 双频并联

[![Release](https://img.shields.io/github/v/release/Analytical-CN/DualWifi?style=flat-square&color=2D74FF)](https://github.com/Analytical-CN/DualWifi/releases/latest)
[![License](https://img.shields.io/badge/license-GPL--3.0-blue?style=flat-square)](LICENSE)
[![Platform](https://img.shields.io/badge/Android%2013%2B-KernelSU-3ddc84?style=flat-square)](#装之前三条自检)
[![Server](https://img.shields.io/badge/server-Android%20APK%20%7C%20Java%2017-orange?style=flat-square)](#两个工程一个仓库)

**让一台 Android 设备同时用两条网络**：主 WiFi 照常上网，再在另一个频段（5G ↔ 2.4G）或另一台手机的热点上建一条扩展链路；再用**多路径隧道**把两条路合起来，给一次下载、一个代理会话或一个应用使用。

> 先说清楚：**它不是“网速翻倍”工具，也不是 VPN。** 两条链路要真正同时出力，需要你自己一侧有隧道服务端；普通 App 不配代理也不会自动变快。它解决的是「只有一条链路时没办法」的问题，附带做到不占系统 VPN 槽位。

---

## 目录

- [两个工程，一个仓库](#两个工程一个仓库)
- [它到底怎么用：三个真实例子](#它到底怎么用三个真实例子)
- [一张图看懂数据怎么走](#一张图看懂数据怎么走)
- [功能一览](#功能一览)
- [下载与安装](#下载与安装)
- [怎么用（模块面板）](#怎么用模块面板)
- [多路径隧道：服务端怎么搭](#多路径隧道服务端怎么搭)
- [装之前：三条自检](#装之前三条自检)
- [实测与性能](#实测与性能)
- [边界与常见问题](#边界与常见问题)
- [从源码构建](#从源码构建)
- [目录结构](#目录结构)
- [许可与致谢](#许可与致谢)

---

## 两个工程，一个仓库

| 工程 | 位置 | 形态 | 解决什么 |
|---|---|---|---|
| **DualWifi 模块** | 仓库根目录 | KernelSU 模块（zip） | 在手机 / 平板上同时连两条 WLAN，托盘管理：自动建链、断线重连、门户自动填表、本地代理分流、TUN 接管、多路径隧道客户端 |
| **FeedBooster 服务端** | [`feedbooster/`](feedbooster/) | Android APK（arm64，预编译在 [`feedbooster/feedbooster.apk`](feedbooster/feedbooster.apk)） | 把一台闲置 Android 手机变成**常驻多路径隧道服务端**，自带热点时可原地组成「热点 + 蜂窝」双链路方案 |
| （参考实现）relay-server | [`relay-server/`](relay-server/) | 纯 Java 17 可执行包 | 同一协议的电脑 / NAS / VPS 版服务端 |

三个部分共用同一套隧道协议；服务端地址、端口、访问令牌**全部由你自己填写**，仓库不内置任何公共服务器或默认令牌。

---

## 它到底怎么用：三个真实例子

### 例 1｜校园网 / 公司网：一台设备两个 IP

平板连校园网 5G，模块再把同网 2.4G（或另一个 SSID）连上，两条链路各有独立 IP、各自通过网页认证。

- **普通使用**：什么都不用动，主网照常；掉线、被踢时扩展链路能兜住。
- **要两条一起用**：在面板里开一个本地代理，把下载器 / 加速器 / `curl` 的代理设为 `127.0.0.1:1080` 或 `1081`，指定流量就只走扩展链路或两条隧道并行。
- 校园网按 IP 认证，所以**两条各要登一次**；模块自带浏览器会记住账号并自动填表。

### 例 2｜两张卡的自由：校园网 + 另一台手机热点

这是我们在真机上验证过的组合：

```
平板（客户端）                         荣耀手机（服务端 = FeedBooster）
├─ wlan1: 校园网 WHUT-DORM 5G  ──┐      ├─ wlan0: 同一校园网 5G
└─ wlan0: 手机热点 2.4G       ──┼──▶   ├─ wlan2: 个人热点（给平板当第二链路）
                                   └────▶ └─ 装了 FeedBooster 的 APK，监听端口
```

- 两台设备**通过手机热点天然在同一网段**，平板的第二条链路就是这台手机的热点；
- 服务端（荣耀手机）既在校园网里、又开热点，所以平板的两条链路都能访问到它；
- 只要在平板「多路径隧道」里填 **热点网段的手机 IP**（不是校园网 IP），就完全不依赖校园网内网地址；
- 热点开在手机上、平板主动去连它，**不需要公网 IP、不需要端口映射、不用碰路由器 NAT**。

### 例 3｜电脑 / VPS 当服务端

把仓库里的 `relay-server/` 跑在电脑、办公室 NAS 或 VPS 上，模块面板填它的地址和令牌，手机 / 平板两条链路都指向它。

- **同一局域网 / 校园网**：填内网 IP 即可（例如 `192.168.1.20`），NAT 不拦内网互访。
- **从外面访问家里的服务端**：家庭宽带通常在运营商 NAT 后面，公网主动连不进内网 —— 这时需要公网 IP / 端口映射，或者用 WireGuard / Tailscale 等隧道打洞或中继；也可以直接让服务端跑在公网 VPS 上。
- **NAT 到底影响谁？** 本方案里**永远是客户端主动发起连接**：

| 角色 | 谁主动连谁 | NAT 影响 |
|---|---|---|
| 平板 → 热点上的服务端手机 | 平板连手机热点 IP | 无（同一热点局域网） |
| 平板 → 校园网内电脑 | 平板经校园网连电脑内网 IP | 无（可路由即可） |
| 平板 → 家里宽带后的电脑 | 平板主动连回家 | 有（需公网 IP / 端口映射 / 打洞） |
| 平板 → 公网 VPS | 平板直连 VPS 公网 IP | 无（放行端口即可） |

---

## 一张图看懂数据怎么走

```mermaid
flowchart LR
    A["应用 / 下载器 / 游戏"] -->|"本地代理 127.0.0.1:1081<br/>或 TUN 接管所选应用"| B["多路径隧道客户端<br/>（DualWifi 模块）"]
    B -->|"路径 1 · 主 WiFi"| C["服务端<br/>FeedBooster APK / relay-server"]
    B -->|"路径 2 · 扩展 WiFi<br/>或手机热点"| C
    C -->|"重排 / 去重 / 转发"| D["互联网"]
```

- **主链路**保持系统原本的连接，不抢默认网络；
- **扩展链路**是第二块 STA 接口 / 第二个 WLAN 网络，由模块申请并保持；
- **多路径隧道**把两条链路各连一条 TCP 到服务端：同一条 TCP 会话按 16 KB 分片轮转两条路，对端按偏移重排补发；UDP 同一包双发、对端按序号去重取先到。任一路断开自动重连，只剩一条也能继续跑；
- **TUN 接管（无需 VPN）**：不想逐个 App 配代理时，在面板里勾选要接管的应用，root TUN + MIT 许可的 `hev-socks5-tunnel` 会在用户态把 IPv4 流量转进隧道，不弹 VPN 授权、不占系统 VPN 槽位。

---

## 功能一览

| 功能 | 默认 | 说明 |
|---|---|---|
| 双频并联建链 | 开 | 主网在 5G 就补 2.4G，反之亦然；点一下网络即连 |
| 自动重连 / 自愈 | 开 | 掉线自动重试，信号变化时同 SSID 换更强接入点 |
| 门户浏览器 | 随包 | 记住账号、自动填表，支持系统窗口 / 模块窗口切换 |
| 本地代理出口 | 关 | `127.0.0.1:1080`（可改）SOCKS5 / HTTP，只走扩展链路 |
| 按应用分流 | 关 | 面板勾选应用，未自行绑网的连接走扩展链路 |
| 多路径隧道 | 关 | 需自建服务端；TCP 单流双路 + UDP 双发去重；本地入口默认 `127.0.0.1:1081` |
| TUN 接管所选应用 | 关 | 无需 VPN；只接管所选普通应用的 IPv4；DNS 与 IPv6 仍走原网络 |
| 第二 WiFi 回退开关 | 默认关 | 开：所选网络约 90 秒扫不到时先连其它已保存网络，所选回来即切回；关：只等所选 |

---

## 下载与安装

- **DualWifi 模块**：到 [Releases](https://github.com/Analytical-CN/DualWifi/releases/latest) 下载最新的 `dualwifi-*-v*.zip`，在 KernelSU 管理器里安装（zip 不用解压）。升级直接覆盖安装，记住的账号和设置不会丢。
- **FeedBooster 服务端 APK**：可在同页 Release 附件下载，或直接取仓库里的 [`feedbooster/feedbooster.apk`](feedbooster/feedbooster.apk)。

安装后重开模块 WebUI 即可；卸载模块会在 `/data/adb/dualwifi` 的清理钩子里撤销所有临时规则、TUN 接口与转发进程，并还原系统门户设置。

---

## 怎么用模块面板

打开模块的 WebUI，底部有三个标签：

1. **连接**：上方是主 WLAN（只读），下方列表只列出**另一个频段**可用的网络，点一个就建第二链路；主网没认证时点「去认证」。
2. **诊断**：四段定位「选网 / 系统受理 / 链路 / 门户」卡在哪一段。
3. **设置**：
   - 门户登录窗口（系统 / 模块）
   - 本地代理出口（端口 + 开关）
   - 按应用分流（应用列表 + 开关）
   - 多路径隧道（服务器地址 / 端口 / 令牌 / 本地端口 / 开关 / 接管所选应用）
   - 双频并联（「等不到所选网络时临时换网」开关）

---

## 多路径隧道：服务端怎么搭

### 方案 A：闲置 Android 手机 —— FeedBooster APK（推荐热点搭档）

1. 从 [Releases](https://github.com/Analytical-CN/DualWifi/releases/latest) 下载 `feedbooster.apk`（或自己构建，见下）并安装到服务端手机。
2. 打开 FeedBooster：填监听端口（默认 18443）和长随机**访问令牌**，点保存并启动。通知栏常驻通知表示正在运行。
3. 模块设置 →「多路径隧道」：服务器地址填**服务端手机在两条链路上都可访问的 IP**（例 2 里就是热点网段 IP），端口 / 令牌一致 → 打开开关。
4. 可选（root + 热点场景）：把 `feedbooster/service.sh` 复制为 `/data/adb/service.d/feedbooster.sh`（755），并在 `/data/adb/feedbooster/hotspot-cidr` 写入热点网段（如 `10.190.79.0/24`）；开机自动拉起服务并保证经热点入口的回包从热点口回去。没有 root 时可只靠 App 前台服务，由系统电池白名单保证常驻。

### 方案 B：电脑 / NAS / VPS —— relay-server

需要 Java 17+，普通进程，不需要 root：

```sh
sh relay-server/build.sh
sh relay-server/run.sh --port 18443 --token '<你自己生成的长随机令牌>'
```

令牌建议 `openssl rand -base64 24` 生成；公网 VPS 记得放行对应 TCP 端口。

### 客户端接上

打开隧道开关后，把支持代理的工具指向 `127.0.0.1:<本地端口>`（默认 1081）：

```sh
curl -x http://127.0.0.1:1081 https://example.com
curl -x socks5h://127.0.0.1:1081 https://example.com
```

面板显示「运行中 · 2 条路径」即两条链路都在承载；只有一条可达会自动退回单路径。需要无感覆盖普通 App 时，用同卡片的「接管所选应用（TUN）」。

> 协议当前做**令牌认证但不加密**。只在可信网络用；走公网请放在 WireGuard / SSH / TLS 反代之后，不要把令牌写进公开配置。

---

## 装之前：三条自检

在 root shell 里运行，全过再装：

```sh
getprop ro.build.version.sdk                                           # ≥ 33（Android 13+）
cmd wifi -h | grep set-multi-internet-mode                             # 有输出
dumpsys wifi | grep config_wifiMultiStaMultiInternetConcurrencyEnabled  # value: true
```

还需要：**KernelSU** 与 **arm64**。其他 root 方案下建链可能仍可用，但 WebUI 需要 KernelSU 的管理器入口；系统设置里自带厂商「双 WLAN 加速」的机型可以先用自带功能。

---

## 实测与性能

测试环境：联想 Y700 平板（Android 16 + KernelSU）+ 荣耀 GT Pro 作为服务端，平板两条链路分别是校园网 5G 和 荣耀热点 2.4G，8 MB HTTP 下载：

| 路径 | 速度（会随校园网波动） |
|---|---|
| 主网直连 | 约 5–16 MB/s |
| 只走扩展 WLAN | 约 2–5.5 MB/s |
| 多路径隧道（双路径） | 约 8.7–16 MB/s；服务端统计两条路径各自分担约 4 MB |

要点：两条链路**共享一套射频**，慢的那条会分走时间片，结果通常是**与单链路相当或略快**，不是翻倍；UDP 双发主要用于抗抖动与丢包。TUN 接管受用户态协议栈限制约 4 MB/s，大流量下载建议直接指本地代理。

---

## 边界与常见问题

**它能让所有 App 变快吗？**
不能。普通 App 不配代理、没被 TUN 接管时仍只走系统默认网络；「按应用分流」只改变出口，不做带宽叠加。

**它和 VPN 有什么区别？**
模块不创建系统 VPN，不影响系统 VPN 槽位；TUN 接管只覆盖所选普通应用的 IPv4，**系统 DNS 与 IPv6 仍走原网络**，所以不算全局 VPN，也不防 DNS 泄露，ICMP（ping）不走。

**会顶掉主网吗？**
不会。模块只请求扩展链路，不修改默认网络；面板的主 WLAN 是只读展示。

**为什么两条链路要各登录一次？**
校园网按 IP 认证，两条链路是两个独立 IP。

**两机必须在同一个 Wi-Fi 或很近吗？**
不需要离得近，也不需要同一 SSID；只要求平板的**两条链路都能路由到服务端地址**。同热点 / 同校园网最省事；公网 VPS 也行。见[上面 NAT 表](#例-3电脑--vps-当服务端)。

**哪些会失败或自动撤销？**
扩展 WLAN 未通过验证、需要门户、隧道断开、关开关、停守护、卸载时，所有转发/TUN 规则、接口与进程都会自动撤销并恢复原网络；不会留死路由。

**支持哪些机型？**
目前只在 Y700（Android 16 + KernelSU）与荣耀 GT Pro（服务端 APK）上完整实测；其他机型请先过三条自检。

**服务端手机费电 / 掉后台？**
FeedBooster 是前台服务（常驻通知 + WakeLock + WifiLock），建议插电、在系统电池管理里允许自启动并关闭电池优化；有 root 时用 `service.sh` 兜底。

---

## 从源码构建

模块（需要 JDK 17 + Android SDK + devkit 路径，详见 `build.sh`）：

```sh
sh build.sh          # 编译 dex
sh package.sh        # 产出 build/dualwifi-*.zip
node --test dualwifi-src/tests/webui-portal.test.cjs   # 面板与守护静态回归
sh dualwifi-src/tests/tunnel-e2e.sh                    # 隧道本机回环 E2E
```

FeedBooster APK：

```sh
sh feedbooster/build.sh     # 产出 build/feedbooster/feedbooster.apk
```

`hev-socks5-tunnel`（TUN 组件，MIT）预编译在 `files/hev-socks5-tunnel`，需要重建时跑 `sh native/build-hev.sh`（Android NDK，钉住上游提交）。portal 浏览器 APK 源码在 `dualwifi-src/portal-browser/`，构建脚本 `dualwifi-src/portal-browser/build.sh`。

---

## 目录结构

```
.
├── module.prop / customize.sh / service.sh / uninstall.sh    # KernelSU 模块入口
├── dualwifi-src/
│   ├── dualwifi/         # 守护、TUN 接管、本地代理、WebUI 命令
│   ├── tunnel/           # 多路径隧道协议（客户端 + 服务端共用）
│   ├── webroot/          # 模块 WebUI（index.html / app.js / style.css）
│   ├── portal-browser/   # 自带门户浏览器 APK 源码
│   └── tests/            # Node 回归 + 隧道 E2E
├── feedbooster/          # Android 服务端 APK 工程（含预编译 feedbooster.apk）
├── relay-server/         # 纯 Java 服务端（电脑 / NAS / VPS）
├── native/               # hev-socks5-tunnel 重建脚本与上游版本记录
├── files/                # 随模块分发的预编译产物（dex / portal.apk / hev）
└── CHANGELOG.md          # 只写用户可感知的功能变化
```

---

## 许可与致谢

- 本项目代码：[GNU General Public License v3.0](LICENSE)。
- 随包分发的 `hev-socks5-tunnel`（MIT）及其子模块（hev-socks5-core、hev-task-system、yaml、lwIP）许可证见 [`files/hev-socks5-tunnel.LICENSE`](files/hev-socks5-tunnel.LICENSE)，构建方式见 [`native/README.md`](native/README.md)。
- 感谢 [hev-socks5-tunnel](https://github.com/heiher/hev-socks5-tunnel) 提供的用户态 tun2socks 组件。
