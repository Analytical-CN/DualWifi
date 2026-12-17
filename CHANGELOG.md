# 更新日志

## v1.29（2026-12-17）· 建链一轮 6.5 秒 + 立刻撤单重发，主网信道并入定向扫描，实测中位 ~5 秒、18/18 成功

### 根因（三层，逐层剥出来的）

- 旧逻辑一张单等满 **45 秒**才认输。翻系统侧日志（`dumpsys wifi` 的
  `WifiConnectivityManager` localLog）确认：请求到达时系统已经立刻做了
  `forceConnectivityScan`（一轮全频段单次扫描，2~3 秒出结果），扫到目标再 ~2 秒关联
  （总 3~4 秒）；没扫到就 `No secondary cmm candidate`，接下来只能等 20/40 秒的周期扫描。
  所以失败的主因不是"系统慢"，而是 2.4G 边缘 AP 单轮采样命中率只有四成左右，
  而旧逻辑浪费 45 秒死等一个已经不会重扫的窗口。
- **一直建不起来的直接原因**：已保存网络 `WHUT-DORM`（配置 ID 2）被写死了 `BSSID`
  `c4:69:f0:6c:61:53`（5G 主网那台）。系统多网候选工厂见配置带指定接入点，把 2.4G 上
  所有接入点直接 `Skip`，日志只有 `No secondary cmm candidate`。该绑定是一次发单测试
  命令带的 `-b` 参数留下的；已用 `cmd wifi add-network WHUT-DORM open`（不带 `-b`）
  清空，`dumpsys` 确认 `BSSID: null`，主网未受影响。
- **清掉绑定后仍只有约 1/3 成功**：系统 `WifiNetworkSelector.getCandidatesFromScan`
  要求**这一批扫描结果里必须包含当前主网 BSSID**，否则整批候选被清空
  （`Current connected BSSID ... is not in the scan results. Skip network selection.`）。
  我们的定向扫描只扫 2.4G 13 个信道，永远不含 5G 主网 → 整批被丢，只有恰好与系统
  全频段扫描同一批时才侥幸成功。
- **5 秒超时正好卡在协商中**：实测候选被选中约 3.4 秒、关联 + DHCP 完成约 5.9 秒，
  5 秒超时把快要建成的连接撤掉了。

### 改了什么

- **主网信道并入定向扫描**（`DualWifiDaemon.java`）：`readPrimary()` 记住主网当前
  频率 `primaryFreq`；每次构造定向扫描设置时，把**主网这 1 个信道**并进目标频段信道表
  （只加这 1 个，不扫整张 5G 表，避免扫出别的 5G 强信号已保存网络造成主网漂移）。
  这样每批扫描都含主网 BSSID，系统不再整批丢弃。
- **超时放宽到 6.5 秒 + L3 宽限 3 秒**：超时那一刻若第二接口已真正 up（`secondIfaceUp()`
  读每个 `wlan*` 的 `operstate == "up"`，两个才算），允许再等一次 3 秒宽限；
  只有"接口在但 down"（`wlan0` 残留）不算，避免误加 3 秒。
- **4 轮定向扫描全没扫到目标就提前撤单**：定向扫描 4 轮跑完、目标接入点一次没出现、
  且第二接口未 up → 不等满 6.5 秒，立刻撤单换下一候选（`failAttempt` 与超时共用同一
  套收尾：release、短冷却、连败计数、凭据/模式检查、通知、排下一轮）。
- **快速重试**：单张申请单等 **6.5 秒**，超时立刻 `releaseCurrent()` 再
  `scheduleCycle(700ms)` 重发——release 会清掉该 band 的请求记录，重发即触发系统
  新一轮 `forceConnectivityScan`。一轮连试 **4 次**全失败才记失败（`failStreak++`、
  凭据检查、模式检查、通知），快试期间只记 0.5 秒短冷却（`quickMiss`），不记"错过"账
  （否则 3 次会升级 90 秒硬冷却）。
- **快试期间不卡冷却**：`pick()` 在 `quickTries > 0` 且候选都在短冷却里时，直接复用
  最久没试的那台（多台接入点自动轮换），硬失败（90 秒）仍排除；`ensureTarget` 的
  6 秒扫后等待、退避等待都改成"到点自己排回来"，不再被拖到 20 秒 tick。
- **主网变化即时建链**：`checkPortal` 检测到主网 SSID/接入点变化且当前无副链时
  `scheduleCycle(250ms)`，不等 20 秒定时器。
- **压缩固定开销**：`STA_READY_MS` 1.5s → 0.3s；`systemMode()` 的 `dumpsys wifi`
  结果缓存 3 秒（原来每个周期读两次）；快试期间复用已保存网络列表（`savedSnapshot`）。
- **前端等待窗口**：`confirmConnection` 55 秒/30 轮 → 34 秒/20 轮
  （仍长于后端一整轮 4 次快试），超时文案「40 秒内」→「30 秒内」。
- 顺带清掉已保存网络配置里残留的 BSSID 绑定（见根因第 2 条）。
- 测试 `tests/webui-portal.test.cjs`：文档断言同步（主网信道并入、6.5 秒超时与宽限、
  `secondIfaceUp`、提前撤单、83/83）。

### 验证

- `node --test tests/webui-portal.test.cjs`：**83/83**；`sh build.sh` dex 编译通过；
  设备上 dex 与包内 md5 一致（`eff3d8341b88b28bdb2e11012781cd50`）。
- 真机实测（Y700 TB322FC / Android 16，最终 dex）：连续 3 批基准共 **18/18 轮全部建成**
  （100%，每轮前停守护再拉起，复现冷启动）。耗时：约一半 **4.3~5.9 秒（中位 ~5.1 秒）**，
  其余 6~12 秒，个别 14~21 秒。长尾经日志确认为 2.4G 目标 AP 多轮扫不到触发提前换候选、
  下一两轮即成功，不是流程卡死。
- 环境说明：13:35~13:36 实测观测到 2.4G 上 WHUT-DORM 全部消失（边缘覆盖波动）。
  全程主网 WHUT-DORM 5G `61:53` 保持连接未切、未断。
- 遗留：守护日志 `/data/local/tmp/dualwifi-daemon.log` 已达 15MB 仍未轮转，
  含历史 `DeadSystemRuntimeException` 刷屏（来源待查）。

## v1.28（2026-12-17）· 支持 KernelSU 热安装：装完即生效，不用重启

### 改了什么

- **KSU 热安装协议**（新增 `customize.sh`）：安装器导出 `KSU_HAS_HOT_INSTALL=true` 时
  （KernelSU 4.2.1+ / YukiSU / SukiSU 等支持该协议的管理器），请求
  `MODULE_HOT_INSTALL_REQUEST=true` 并指定 `MODULE_HOT_RUN_SCRIPT=hot-install.sh`。
  安装器装完不落 `update` 标记，直接把 `modules_update/dualwifi` 换到
  `modules/dualwifi` 并运行 `hot-install.sh`；不支持该协议的安装器会忽略这两个变量，
  自动退回“重启后生效”，行为不变。
- **热切换收尾**（新增 `hot-install.sh`）：安装器不会替模块停旧守护，也不会执行
  `service.sh` 的开机流程。脚本先同步 `sh service.sh stop` 停掉还跑着旧 dex 的守护
  （新旧守护不能同时写 `status.json`），再后台 `sh service.sh hot`：拉起新守护并
  核对/更新门户 APK（`pm install` 慢设备上可能超过安装器 30 秒等待，放后台不受
  安装器退出影响）；`sys.boot_completed` 不是 1 时不抢跑，交给下次开机。
- **`service.sh` 新增 `hot` 分支**：不走开机那套等 `boot_completed` + 8 秒，
  直接 `start_daemon` + `ensure_portal_app`；`DUALWIFI_ENABLE=0` 时保持停用不拉起。
- **打包**：`package.sh` 把 `customize.sh`、`hot-install.sh` 收进 zip；剥离注释流程不变。

### 验证

- `node --test tests/webui-portal.test.cjs`：79/79（新增断言：热安装请求条件、
  实际 source `customize.sh` 的变量行为、`hot-install.sh` 停旧/起新顺序、`service.sh`
  `hot` 分支、打包清单）。
- 真机热安装（联想 Y700 TB322FC / `ksud 4.2.1`）：`ksud module install` 输出
  `- Hot install requested` → `- Running hot-install.sh` → `- Module installed
  successfully, no reboot required!`，全程约 1 秒。模块目录已换 v1.28、无 `update`
  标记、`modules_update/dualwifi` 不存在；旧目录进 `hot_install_trash`。日志：
  `hot-install begin → daemon 698 stopped → daemon started pid=24574 → portal app
  up to date`；新守护 cmdline 指向新 dex，主网 WHUT-DORM 5G 保持 VALIDATED，门户归属
  仍 `module`（系统解析落 `dualwifi.portal/.PortalEntry`），dex / portal.apk 与包内 md5 一致。

## v1.27（2026-12-17）· 面板增量渲染与视觉令牌；状态稳定时不再每 2 秒重写磁盘

### 改了什么

- **WebUI 性能（按行签名复用）**：列表原来每次 `render()` 都 `replaceChildren()` 整表重建；
  巡检/扫描刷新时会重建所有 `<li>`、重绑点击监听器，还会无条件关掉正在输入的密码面板。
  现在按 `ssid|band|bssid` 缓存行节点，行签名（连接/门户/验证/可用/信号档位等可见事实）
  没变就一个节点都不碰；只有变化行重建并尽量把焦点还回去。
  点击改为列表容器上的事件委托，行复用时读缓存里最新的状态。
- **WebUI 美化/可访问性**：新增字号、圆角、动效时长与缓动令牌；状态点待机呼吸
  （`prefers-reduced-motion` 下停）；数字列等宽；主卡片装饰光晕用伪元素叠；
  桌面 hover、触屏较大点击区、360px 以下小屏适配；新增 `prefers-contrast: more`、
  `forced-colors: active` 支持；`theme-color` 交给系统减少启动色闪。
  设置浮层打开时主界面整块 `inert`、Tab 焦点圈住对话框、设置按钮同步 `aria-expanded`。
- **守护写盘（性能 + 契约对齐）**：`publish()` 原来每次巡检（约每 2 秒）都重写一份
  几乎相同的 `status.json`。现在先算出不含时间戳的内容签名，内容没变就直接返回；
  每 60 秒最多补写一次主网确认时间；顶层 `ts` 只在状态变化时前进（与 `文档/状态契约.md`
  “最后一次状态变化、不是心跳”一致）。有变化仍然立刻原子替换，写盘失败不会推进签名。

### 验证

- `node --test tests/webui-portal.test.cjs`：78/78（新增两条：面板增量渲染/a11y 基线与
  publish 签名跳过写盘）。

## v1.26（2026-12-17）· 门户登录切换改用系统的“默认打开方式”，不再整包禁用系统门户

### 现场与机制

- 反编译本机 `ConnectivityService.startCaptivePortalAppInternal`：系统打开门户登录窗发的是
  **隐式 intent** `android.net.conn.CAPTIVE_PORTAL`（+ `CATEGORY_DEFAULT`），不带包名，
  由 PackageManager 解析——和“默认打开方式”是同一套机制。AOSP 默认只有
  `com.android.captiveportallogin` 声明它；部分 ROM 换成自己的门户/浏览器组件，
  第三方 app 若也声明该 action 也会成为候选，多个候选并存时系统弹选择器。
- **实测 Android 16 会把 activity intent-filter 的 `android:priority` 清零**：
  给门户入口设 `priority=1000`，`cmd package query-activities` 仍显示 priority=0，
  两个处理者并存直接弹 `ResolverActivity`。所以“靠优先级自动胜出”不成立。
- 用 root 调隐藏接口 `IPackageManager.addPreferredActivity` 写入首选 Activity
  （`set` 必须是查询到的全部候选，只带自己或 null 都不生效，已实测），
  清除用 `clearPackagePreferredActivities("dualwifi.portal")`。

### 改动（模块 v1.26 / 门户 2.9，versionCode 11）

- **门户 APK**：新增 `activity-alias` `dualwifi.portal.PortalEntry`（默认
  `enabled=false`，声明 `android.net.conn.CAPTIVE_PORTAL` + DEFAULT，DUMP 权限，
  仅系统/shell/root 可拉起）；`PortalActivity` 兼容系统 intent 的 extras：
  `android.net.extra.NETWORK`、`android.net.extra.CAPTIVE_PORTAL_URL`，
  与模块自己的 `networkHandle`/`probeUrl` 走同一套绑定与探测。
- **新增 `PortalRouting.java`**：查询当前候选（不写死包名）、写/清首选 Activity、
  读取真实解析结果 `currentHandler()`。
- **切换逻辑（CLI + 守护）**：`module` = 启用入口别名 + 写首选 Activity；
  `system` = 清首选 + 停用别名。系统 `com.android.captiveportallogin` **全程保持启用**，
  旧版本曾 `pm disable-user` 的现场由 `pm enable` 自动恢复；成败按系统真实解析路由判。
- **守护**：启动时 `enforcePortalOwner()` 落一次；`checkPortal` 每轮 `refreshPortalOwner()`，
  面板切换后内存里的归属不再滞后。开户 APK 晚于守护安装时由 `service.sh` 补应用一次。
- **还原/卸载**：清首选、停用别名，并兼容恢复旧版本禁用的系统门户包。
- **面板文案**：切换提示改为“系统登录窗保留，可随时切回”。

### 设备实测

- 切到 `module`：`route=dualwifi.portal/dualwifi.portal.PortalEntry`，解析直落模块入口；
- 切回 `system`：`route=com.android.captiveportallogin/...CaptivePortalLoginActivity`，
  系统门户包未被禁用；
- 再次切回 `module` 立即生效；`portal-owner.log` 记录路由与 pm 原始输出。
- 回归 76/76（新增断言钉住别名默认关闭、首选写入与清除、动态候选、系统包不整包禁用）。

## v1.25（2026-12-17）· 登录成功后别卡在「门户认证中」，点进去别再是百度

### 现场

用户反馈：面板写「门户认证中」，点进去看到的却是百度首页。

设备上两份日志把因果钉死：

- `portal.log`：00:59 探测 `baidu → 302 → 302 → 校园登录页`，自动填表、登录成功、
  加载 `success.html`；01:05 再打开时 `baidu → 200`，已经直通。
- `status.json` + `dumpsys connectivity`：副链 `network{101}` 仍是
  `CAPTIVE_PORTAL`、没有 `VALIDATED`，守护每 2 秒照实写 `PORTAL`。

两个缺口叠在一起：

1. 守护请求系统重测（`reportNetworkConnectivity(network, false)`）的前置探针
   写死只认 `gstatic generate_204 == 204`。国内校园网拿不到这个 204，于是
   **一次重测请求都没发出去**，系统一直停在旧判定上。
2. 系统没配 `captive_portal_http_url`（`settings get` 返回 `null`），守护回落到
   `http://www.baidu.com/` 当探针起点；登录成功后百度直接 200，探针自然探不到
   登录页，旧 `showNoPortal` 把起点直接塞进 WebView —— 用户看到的就是百度。

### 改动

- **守护 `probeSaysOpen`**：与门户浏览器同判据。起点优先用系统配置的
  `captive_portal_http_url`，没配就用 baidu；跟随最多 4 跳，204 判放行、
  跨站 3xx 判被拦、200 要查 `/favicon.ico` 排除网关替换的登录 HTML。
  任何异常算「不知道」，不发请求。
- **守护 `askSystemToRecheck`**：反编译本机 `ConnectivityService` 证实
  `if (z == nai.isValidated()) return;`——未验证时传 `false` 与当前状态相同，
  系统直接 no-op（实测连发 3 次 CAPTIVE_PORTAL 纹丝不动）。改为传 `true`
  报告「探针确认网关已放行」，系统才 `forceReevaluation`；VALIDATED 仍由系统验证后给。
  15 秒节流 + 单飞不变。主网 `readPrimary` 未验证时也接上同一重测请求。
- **门户浏览器 `showNoPortal`**：起点是防呆探针（baidu）且没探到登录页时，
  不再直接展示百度，改说明页「没探到登录页」（带「仍然打开起点页面」出口）；
  系统配置的探针地址仍直接打开。

### 测试

- 回归 76/76；新增断言：`probeSaysOpen` 不许再只认 gstatic、必须查 favicon；
  `showNoPortal` 对百度起点必须走说明页，非 fallback 才直接打开；
  `reportNetworkConnectivity` 必须传 `true`。
- 真机实测（01:18）：新守护发出 `re-evaluate 102` 后 1 秒内主网变 `VALIDATED`，
  `status.json` 的 `primaryLink.portal` 变 `false`。
- 门户 2.8（versionCode 10）。

## v1.24（2026-12-07）· 不再把"已经通了"变成"闪一下"

### 现场

用户反馈：密码是对的，点登录页面闪一下就没了，面板和通知还提示需要门户登录。

设备上的两份证据把这件事钉死了：

- `data/data/dualwifi.portal/files/portal.log`（17:21 一次）：
  `probe 204 at start` → `confirm probe=0` → `closing portal: probe 204 x2`。
  窗口是**自己关的**，不是崩溃，也不是登录失败。
- `dumpsys connectivity`：两条链路都已 `IS_VALIDATED`，而
  `firstValidated` 比 `firstCaptivePortalDetected` 晚 **605 / 606 秒**。
  系统判了"要登录"之后，要等退避周期（实测 600 秒）才重验一次。

也就是说：**登录早就成功了，链路早就通了**。窗口打开时探针立刻拿到真空 204，
两次确认后按旧逻辑关窗；而系统那 10 分钟还没重验完，面板只能照实说"需要登录"。
两者一叠，用户看到的就是"闪一下 + 还让我登录"。

### 改了什么

**门户（2.7）**

- 探针不再关窗。连续两次 204 只说明"已经放行"，这里改成给一页结论
  （"这条网络已经可以上网"），可以关闭，也可以"仍然打开登录页"。
- 窗口打开时如果链路已经 VALIDATED，直接显示这页，不进探测流程——
  以前会走探测 → 204 → 800ms 收窗，这正是"闪一下"。

**守护（v1.24）**

- `openPortalBrowser()` 增加入口闸门：链路已 VALIDATED 就直接回
  "这条链路已验证可用，无需登录"，不开窗。VALIDATED 只由系统验证给出，
  不是那种模棱两可的瞬时位。
- 新增 `askSystemToRecheck()`：链路还没验证、但探针拿到真空 204 时，
  调系统的 `reportNetworkConnectivity(network, false)` 请它**立刻重测**。
  传 `false` 是"请你再测一次"，**不谎报"已可用"**；真正的 VALIDATED 仍由系统
  自己跑完验证给出。15 秒最多一次，同一时刻只跑一轮。

这条把"登录成功 → 面板变在线"从最多 10 分钟压到几秒。

### 怎么撤回

- 门户：`adb install -r` 回上一版 APK（2.6 / versionCode 8）即可，守护不依赖它。
- 守护：`sh build.sh` 之前先把 `files/dualwifi.dex` 备份，回退后重启模块。

---

## v1.23（2026-12-07）· 门户：把排障证据落到文件；放开新窗口

### 为什么先改"可观测"而不是继续猜

这台设备的 `main` 环形缓冲只有 **256 KiB**，厂商服务每秒刷几十行，
门户进程的日志几秒就被挤掉。`logcat -s PortalBrowser` 拿到的是**空的**——
不是没打日志，是打完全被冲掉了。在这种环境里继续靠 logcat 定位
"点登录闪一下没反应"，等于没有证据。

### 文件日志

`PortalActivity` 新增 `fileLog()`，写 `/data/data/dualwifi.portal/files/portal.log`
（追加，64KB 轮转成 `.1`），单线程异步、不阻塞 UI 与 JS 桥接。

记录点：主框架导航（`nav <url>`）、页面加载完成（`loaded <url> | <正文前300字>`）、
SSL 错误、加载失败、探针结果、`window.open` 尝试、`network validated`、收窗原因、
保险箱读写，以及页面侧上报（`js: ...`）。

### 页面侧上报

`vault.js` 接上 `CFPortalVault.log()`，在 **submit / click** 时上报：
`action`、`method`、`target`、是否在 iframe 里；页面加载 0.9 秒后再报一次
`location / frames 数量 / 是否顶层 / 填表状态`。

这一条能直接回答：点击到底有没有触发提交、表单要提交到哪里、是不是被新窗口吃掉。

### 放开新窗口

`setSupportMultipleWindows(true)` + `onCreateWindow`：页面要开新窗口时，
用临时 WebView 接住目标地址再让主 WebView 加载，**不开真窗口**。
校园门户的登录按钮常是 `target="_blank"` / `window.open`，关着的时候
这类提交不会报错也不会导航——点下去页面一闪，然后什么都不发生。

### 另修一处

`onNewIntent` 原本拿 `network.getNetworkHandle()` 和请求句柄比，
但绕 Private DNS 时返回的是 copy、句柄不同，会误判成"另一个网络"并关窗。

门户 APK 2.4 → 2.5（versionCode 7）。dex 与面板未改动。

## v1.22（2026-12-07）· 门户窗口不再被系统重建（随 v1.23 同包发布）

### 现象

点登录按钮，窗口闪一下、表单被清空；再点再闪。

### 定性：不是崩溃，也不是页面刷新，是 Activity 被重建

`logcat -b events`（设备实测）：

```
17:12:28.323 wm_relaunch_resume_activity [0,155778810,39,dualwifi.portal/.PortalActivity,900]
17:12:28.343 wm_on_destroy_called       [155778810,dualwifi.portal.PortalActivity,handleRelaunchActivity]
17:12:28.392 wm_on_create_called        [155778810,dualwifi.portal.PortalActivity,performCreate]
17:12:28.366 wm_relaunch_resume_activity [0,155778810,39,dualwifi.portal/.PortalActivity,1900]
```

同一个 taskId、同一个组件，390ms 内 destroy→create 两轮。守护日志同一时段只有
一次 `auto portal secondary → 已请求打开内置门户浏览器`，**不是模块反复拉起**。

### 根因

`AndroidManifest.xml` 的 `configChanges` 只声明了 `orientation|screenSize|
keyboardHidden|uiMode`。这台设备的 display 被 override 成 `3179x5075 @735dpi`，
全局配置序列号在 `s.5127 ↔ s.5335` 之间跳动，任何未声明的配置位变化都会让系统
relaunch 这个 Activity。重建后 `onCreate` 从头走 `openRequest`：重新探测门户、
重新加载登录页 —— 用户看到的就是闪一下、表单没了、登录请求没发完。

### 改动

1. `configChanges` 写全（14 项，编译后 `0x40003fff`）+ `windowSoftInputMode="adjustResize"`。
   WebView 容器必须这么做，Chrome 与系统 CaptivePortalLogin 同理。
2. 兜底：`onSaveInstanceState` 保存当前页面地址，重建后直接 `startBrowser(lastUrl)`
   回到原页面，不再重新探测。ROM 若仍强制重建，至少不丢表单。
3. 顺带修一个潜伏 bug：`onNewIntent` 原本拿 `network.getNetworkHandle()` 和请求句柄比，
   但绕 Private DNS 时返回的是 copy，句柄不同 → 每次都会误判"是别的网络"并关窗。
   改为保存 `requestedHandle` 比较。

门户 APK 2.3 → 2.4（versionCode 6）。dex 与面板未改动。


## v1.21（2026-12-07）· 修掉 v1.20 引入的"输完密码窗口自己消失"

v1.20 加的第二条兜底判据（连续两次探针"已放行"就关窗）会误判，已删除。
现在关窗只剩一条路：系统说 `NET_CAPABILITY_VALIDATED`。

### 1. 探针只写日志，不再参与关窗

`probeOnce` 对非 204 型地址只要拿到 HTTP 200 就返回"已放行"，而校园网关
对任意 HTTP 都可能回 200。于是登录页一加载完就被连判两次"放行"，
600ms 后 `finish()` —— 用户看到的是"刚输完密码窗口闪退"，而链路其实还是
`CAPTIVE_PORTAL`、根本没通。登录请求还在提交中被中断，自然登不上。

现在 `schedulePostNavProbe` 只打 `post-nav probe=N`，不调任何 finish。

### 2. 回调注册瞬间的回放不再当成功

`registerNetworkCallback` 一注册就回放一次当前能力。若那一瞬间已是 VALIDATED
（守护判断滞后、网络本来就通），旧代码会立刻收窗。现在记基线，
只有从 false 翻成 true 才认——"刚通的"才算本次登录的功劳。

### 3. 版本

门户 APK 2.2 → 2.3（versionCode 4 → 5）。`files/portal.apk` 与已装 base.apk
md5 一致，开机不会回装旧版。dex、面板、service.sh 均未改。

## v1.20（2026-12-07）· 门户浏览器：照系统登录窗补齐三处判定

拆了本机系统的 `CaptivePortalLogin`（Android 16）对照后改的。**没有加多窗口**——
系统那个登录窗同样没有 `onCreateWindow`，之前"成功页被新窗口吞掉"的猜测不成立。

### 1. 成功判据改成系统能力位

`NET_CAPABILITY_VALIDATED` 为真才算登录成功，通过后让页面再显示 2 秒关窗。
不看 URL、不看页面文字、不弹模块自造的"登录成功"提示——成功页长什么样由网关决定。

顺带：连续两次探针都判"已放行"也会关窗，作为系统复检较慢时的兜底。

### 2. 每次导航后复检一次

`onPageFinished` 后用绑定的链路重打一次探针（4 秒超时），对应系统登录窗里的
`CaptivePortal.reevaluateNetwork()`。那个方法是系统签名对象上的，普通 app 拿不到，
只能自己复检；结论只用于关窗，不改系统状态。

### 3. 清缓存 + 尝试绕开 Private DNS

- 打开前 `clearCache(true)`：门户页基本不设缓存头，登录后很容易继续拿到旧登录页。
- 尝试 `Network.getPrivateDnsBypassingCopy()`（反射，@hide）。取不到就退回原网络，
  行为与旧版一致；日志里会留 `private dns bypass unavailable`。

门户 APK 版本 2.1 → 2.2（versionCode 4）。`pm install -r` 保留保险箱，账号不丢。

## v1.19（2026-12-06）· 设置收进面板；详细日志那刀交还给用户

两块改动，一件是界面，一件是**撤销上一版的越界**。

### 1. 主 WLAN 加设置入口，门户登录搬进去

主界面只回答「现在是什么」：图标、SSID、状态点、去认证。门户登录是
「定一次就不动」的配置项，不该和主网状态挤在一起。

- 主 WLAN 卡右侧新增齿轮按钮（36px 圆形，`#settings-open`）。
- 点开是底部升起的设置面板：标题栏 + 关闭按钮，内容复用 `.card` / `.row`，
  深浅色都走同一套变量；点遮罩、按 Esc、点关闭都能收起，收起后焦点回到齿轮。
- 门户登录整块（`portal-owner-chip` / `portal-owner-toggle` / `portal-owner-hint`）
  从主界面移进设置面板，选择逻辑与命令白名单一行没改。
- 新增回归「门户登录必须待在设置面板里」：以后谁把它搬回主界面，本地就红。
- 预览生成器改为输出两份：`ui-preview.html`、`ui-preview-settings.html`。
- 只动 webroot 三件；回归 75/75。

### 2. 撤销 v1.18 里「开机自动关 WiFi 详细日志」

v1.18 把 `cmd wifi set-verbose-logging disabled` 塞进了 `service.sh`。这个判断是错的：

- 详细日志来自 ROM 的 `config_wifiVerboseLoggingAlwaysOnLevel = 1`，
  **不是模块造成的**。模块不写 settings、不碰 verbose，日志级别与建链无关。
- 既然没有「装了模块就必然出问题」的因果，就不该把它写进模块的开机生命周期：
  这会让模块在别的机型上做一件它不该负责的事，也让卸载后行为不一致。

改为独立脚本 `tools/wifi-verbose-off.sh`（**不进包**）：

```
sh tools/wifi-verbose-off.sh          # 关掉（当前动作）
sh tools/wifi-verbose-off.sh status   # 只看级别
sh tools/wifi-verbose-off.sh 1        # 恢复 ROM 原样
```

脚本里写清了原理与副作用：`set-verbose-logging` 只改运行态、不落 settings，
重启后 ROM 会重新读成 1；要每次开机生效，得把它挂到你自己的开机脚本。

`service.sh` 的 `quiet_wifi_log()`、`config.sh` 的 `DUALWIFI_QUIET_WIFI_LOG`
已整段删除，开机流程回到「起守护 + 比对门户 APK」两件事。

## v1.18（2026-12-06）· 系统设置页的 WiFi 摘要不再被调试串淹没

> 本版的自动执行在 v1.19 已撤销（改独立脚本），下面保留原始取证过程。

现场（设置 → WLAN，每个网络名下面）：

```
WHUT-DORM,已连接 / f = 5260 c4:69:f0:6c:61:53 standard = WLAN 6 rssi = -49
score = 60  tx=0.8, 0.1, 0.0  rx=0.3 hasInternet:true, isDefaultNetwork:true,
isLowQuality:false [(1) {c4:69:f0:6c:43:e3=2462,-66,WLAN 6,3s}; …]
```

**这不是模块写的，也不是开发者选项。** 定位过程有三步证据：

1. 这段文本是 AOSP `WifiEntry.getSummary(concise)` 的非简洁分支——
   `concise=false` 的官方注释就是「e.g., verbose logging」。
2. `dumpsys wifi` 里 `mVerboseLoggingLevel 1`、`Verbose logging is on`，
   而 `settings get global wifi_verbose_logging` 是 `null`（从没被写过）。
   级别来自 framework 资源 `config_wifiVerboseLoggingAlwaysOnLevel = 1`，
   本机 ROM 把它写死成常开。`ro.debuggable=0`、user 版、release-keys，
   排除了「可调试系统」的默认值。
3. 实验：`cmd wifi set-verbose-logging disabled` →
   `mVerboseLoggingLevel 0`，设置页立刻恢复成「已连接 / 已保存 / 2.4G」。
   开发者选项没动，所以「关开发者选项」那条路本来就走不通。

`set-verbose-logging` 只改运行态、不落 settings，所以重启必然复位。
模块在开机时补一刀：

- `service.sh` 新增 `quiet_wifi_log()`，起守护后执行
  `cmd wifi set-verbose-logging disabled`，结果写进 `dualwifi-service.log`；
  失败无害（最多是设置页继续显示那串文本），不影响建链。
- `config.sh` 新增 `DUALWIFI_QUIET_WIFI_LOG=1`，置 0 则保持系统原样。
- dex、门户 APK、面板资源均未改动。

## v1.17（2026-12-06）· 面板：把「门户登录」从主网卡里拆出来

上一版的主 WLAN 卡和门户登录卡之间**间距是 0**：`.hero` 只有上边距，
`.card` 没有垂直边距，两个 18px 圆角直接贴在一起，看起来是一整块色块里
塞了两件事。说明文字又留在卡片内部、左右只有 6px，比卡片正文的 16px 还靠左，
像从边框里漏出来的一行。

- **门户登录独立成组**：带自己的小标题，和「扩展 WLAN」同级，不再挂在主网卡下面；
  行内文案改为「由谁打开」，与组标题不重复。
- **说明移出卡片**：放在卡片外、与组标题同一条左基线，长句不再把行高撑得忽高忽低。
- **卡片间距兜底**：`.card + .card` 补 10px，以后同组出现第二张卡也不会粘成连体块。
- **新增离线预览**：`python3 build/make-preview.py` 把 index.html + style.css
  拼成 `build/ui-preview.html`（假数据、不连设备、不进包），改版式先看它。
- 只动 webroot 的 index.html / style.css，dex 与门户 APK 未变；回归 74/74。

## v1.16（2026-12-06）· 候选新鲜度：不再拿「系统已经扫不到」的接入点发单

现场（同一台机器、同一个 SSID、26 分钟内三次）：

```
16:24:20  发单 43:e3 -63dBm  → 45 秒超时
16:25:16  发单 3b:e3 -73dBm  → 45 秒超时
16:26:22  发单 3b:e3 -79dBm  → 31 秒建成
```

差别不在信号强弱（-79 比 -73 更弱却成了）。系统日志两轮扫描都是
`AllSingleScanListener: No secondary cmm candidate`——它受理了请求，
只是自己那两轮扫描没把目标接入点带回来。所以能不能成，取决于
**发单那一刻目标还在不在系统能扫到的那批结果里**。

- **根因**：`readScanResults()` 把系统缓存里的条目全当候选。系统缓存能留几分钟，
  里面躺着早就不在的接入点；`ScanResult` 自带时间戳、`cmd wifi list-scan-results`
  自带 `Age`，两样都解析了却都没被用来判断。代码注释写着"选新鲜且最强的 BSSID"，
  实现里没有"新鲜"——这一版把它补上。
- **修**：`Scan` / `Candidate` 带上 `ageMs`；`pick()` 丢弃超过
  `SCAN_TTL_PICK_MS`（60 秒＝系统扫描周期 20s × 3）的候选，并把"丢了几条过老的"
  写进日志；`getScanResults()` 只兜底、不覆盖命令行那份更可信的 `Age`。
  `Age` 读成 `>1000.0` 时记 -1（未知），不当陈旧——否则从"选错"变成"完全不选"。
- **实证**（两次，同一台机器、同一个网络）：
  `16:32:09 发单 age=8s → 16:32:17 建成（8 秒）`；
  `16:36:12 发单 age=6s → 16:36:16 建成（4 秒）`。
  同一目标在网络里的旧做法是拿几分钟前的条目发单，白等满 45 秒。
- **诊断不说自相矛盾的话**：链路建成后不再念"这台接入点已不在扫描缓存里"
  （建好之后守护就不扫了，缓存必然老化）；请求中判"系统扫不到"改按新鲜度，
  不再只看"缓存里有没有"。
- **无候选时的文案分清两件事**：信号弱 ≠ 这轮没扫到。缓存里那条可能已是
  269 秒前的，说"信号偏弱"会让人跑去挪位置。
- **这台设备的扫描能力是硬约束**：一轮全信道扫描只回 1~7 个 BSS（周围实际 7 个以上），
  2.4G 校园网 -72dBm 被漏是常态，命中率约一半。所以"扫到就发单"比"先发单再等"快得多，
  代价是没扫到时要多等十几秒才开始试。这个取舍写进代码注释，不再靠猜。
- 回归 74/74（新增 3 条：时间戳必须来自系统、过老候选必须丢、诊断不许矛盾）。

## v1.15（2026-12-06）· 面板视觉改版

**只动观感，不动判定。** dex、门户 APK、webui.sh、状态契约全部未改，
所以这一版不需要重启守护，替换 webroot 三个文件后重开面板即生效。

- 主 WLAN 单独成块：图标块 + 大字 SSID，右侧一枚状态点
  （绿=已验证 / 橙=需要认证 / 灰=没有主网 / 不显示=不知道）。
  原来"连着但上不了网"这件事只能从文字里体会，现在一眼能看出。
- 信号图标按强度分三档（≥-60 满格，≥-72 中，其余弱；脱敏或不在扫描缓存里的
  置灰）。**分档只影响观感，不参与任何连接判定**，注释里写死了这一条。
- 列表状态加了颜色语义：已联网=绿，门户认证中/未联网=橙，其余灰。
  每行带一枚小圆点，扫一眼能分清"连着"和"能用"。
- 门户登录归属的标签按归属变色，按钮做成胶囊；服务异常提示整块用告警底色托起。
- 扫描时列表卡顶部跑一条 2 像素进度条，把"点了没反应"变成"正在扫"。
- 浅色/深色两套色板重写，卡片改为描边 + 大阴影；补 `prefers-reduced-motion`。
- **列表项一律没有入场动画**：状态每 2 秒轮询重绘一次，加动画就是持续闪烁。
  这条写进了样式表顶部注释，免得以后有人"顺手加个动效"。

## v1.14（2026-12-06）· 分段定位：把「哪一段坏了」变成可读的事实

用户问：**连接不上 WiFi 或门户网页打不开时，你能定位到是哪一部分的问题吗？**
当时的答案是"不能"——面板只会说「接入点没接受请求」，而现场日志显示系统
**受理了**请求（`Accepted network request`），是它自己随后那两轮扫描没把该
接入点带回来（`AllSingleScanListener: No secondary cmm candidate`），只能干等
45 秒超时。文案在猜，人就只能抓瞎。

同一时段 15:46–15:48 的完整现场（104 秒才建成）：
- 偏好里 pin 着 `43:e3`(-65)，同 SSID 的 `47:a3`(-61) 就在旁边；
- 旧代码按 **BSSID** 给 `43:e3` 加 8dB，于是发单 pin 了它；
- 系统受理 → 两轮扫描都没带回 `43:e3` → 45 秒超时；
- 换台重试前还等了 40 秒扫描，最后 `47:a3` 4 秒建成。

- **点选加权从 BSSID 改为 SSID**：用户点的是"这个网络"，不是"这台路由器"。
  同 SSID 的兄弟接入点在同一子网、同一网关，连哪台都无感；给某一台加权重，
  只会把边缘那台顶到前面，发出去的单系统扫不到。「不连错 SSID」这条边界
  仍由发单后的 `WRONG SSID` 校验兜住。实测：改完后 12 秒建成（旧行为要先白等 45 秒）。
- **状态增加 `stage` / `stageSince` / `stageWhy`**：四段——选网 / 系统受理 /
  链路 / 门户。由产生事实的那一步直接写入，不从别的字段反推。
- **新增 `webui.sh diagnose`**：一次输出四段结论 + 一句该干什么。判不出来的
  段位写 `unknown`，不编原因。面板加了「诊断」按钮，连接失败时也会自动跑一次，
  把「卡在哪一段」直接说出来。
- **门户判定不再只认 `CAPTIVE_PORTAL`**：实测这个 ROM 的两条链路 capabilities
  里只有 `VALIDATED`，从来没有 `CAPTIVE_PORTAL`（守护日志里 `portal needed`
  一次都没出现过）。等那个位 = 永远不弹登录页。改为：连上 10 秒还没验证通过，
  就当成网关在拦，打开登录页由浏览器里的探测回答"是哪一页"。
- **主网也留入口**：选了「模块窗口」后系统登录 app 是禁用的。原来主网的
  「去认证」只看 `primaryPortal`，这个位不来就等于没有任何入口——这正是
  「门户网页都不弹出」的来源之一。现在「连上但没验证」也显示，判据与副链一致。
  自动弹窗的去重键按"掉认证事件"计，不再按 Network 句柄（句柄长期不变，
  第二次掉认证会永远不弹）。
- 回归 71/71（新增 5 条钉住上面这些判据）。

## v1.13（2026-12-06）· 状态只留一个真源

这一版不改功能，改的是"链路状态存在哪里"。起因是用户问了一句很准的话：
**反复加补丁，是必要，还是掩盖了别处的问题？** 复盘发现当天四个症状
（面板说两条实际一条、点连接报找不到、门户归属显示错、连错网报成功）
没有一个共同的代码行——共同点是同一个事实在三个地方各算了一次：
`status.json`（守护写）、`getConnectionInfo()`（系统，全仓 11 处）、
`scan.json`（几十秒前的快照）。三个源都没错，但会在时间上分叉。

- **契约**：新增 `文档/状态契约.md`，写清谁写、谁读、每个字段的含义、
  三态规则、以及允许绕过真源的四处例外。改状态先改它。
- **守护**：`publish()` 成为唯一序列化点，`writeStatus()` 只记录不拼 JSON。
  `status.json` 升到 `schema=3`，新增 `primaryLink` / `secondaryLink` 两条
  结构化记录，显式写出 `present` / `validated` / `portal`。
  以前这三件事要么没写、要么得从状态机阶段名反推。
- **主网新鲜度单独算**：`primaryLink.ts` 记"最后一次确认主网身份"的时刻。
  原来整个文件只有一个 `ts`，副链每轮都在写，会把"主网十分钟没核对"说成"三秒前"。
  面板在服务未运行时显示"主网信息是 X 前的记录"。
- **三态**：`validated` / `portal` 现在有 true / false / **null**。null 表示不知道
  （守护没跑，只能向系统问到 SSID，问不到验证能力位）。以前这种情况被写成 false，
  面板于是把好端端的网络说成"未联网，点此登录"。
- **读方收敛**：命令行所有读状态的地方都走 `linkOf()`，面板所有读状态的地方都走
  `readLink()`。别处再拼一次平铺键就是第二套读法，测试会拦。
- **契约版本检查**：状态结构比面板新时，面板明说"请重新安装模块"，不许拿旧读法
  解释新字段——猜出来的结果比空白更坏。
- 回归 66/66。新增 4 条断言钉住上面这些契约，其中"平铺键只许在 linkOf 里翻译一次"
  是可执行的结构约束，不是文字说明。
- 旧字段名（`state` / `ssid` / `primary` …）暂时保留，只给 v1.12 的读方用，v1.14 删除。
  本版必须整包更新或同时热更 dex 与 app.js；只换其中一个会导致面板显示旧值。

## v1.12（2026-12-06）

- **修「点『改用模块』提示面板拒绝了这个操作」。** 面板发命令前有一道白名单，
  只放行了状态、扫描、连接、门户登录几条，`portal-owner` 这条当初忘了加。
  模块本身一直支持（v1.09 就有），所以是「按钮在、后端在、中间那道门没开」——
  点下去连设备都没碰到。现在补上，并且只接受 `module` / `system` 两个值。
- 回归测试加一条：白名单里必须有这个分支。原来只检查「面板里出现过 portal-owner
  这个词」，字符串在、分支不在，照样漏。
- **面板不再把不认识的错误说成「设备拒绝了请求」。** 后端每个失败码现在都有对应说明；
  万一真碰上没见过的，直接把码带出来（例如「设备拒绝了请求（internal:IOException）」），
  不用再靠"它不让我点"这种话互相猜。
- **门户开关的成败改按真实禁用状态判**，不再只看 `pm` 的退出码：pm 说成功、
  系统其实没变（或反过来），面板显示就会和真实状态对不上，用户找不到登录页。
  每次切换的原始结果写进 `/data/adb/dualwifi/portal-owner.log`，只在排障时看。
- **修「点了一条明明在列表里的网络，却提示接入点找不到」。** 面板列表是几十秒前的
  扫描快照，模块点连接时要重新读系统当前缓存；缓存被系统清掉或刚好刷新过，那条
  就不在表里了。原来的做法是把「请重扫」推回给用户——现在模块自己重扫（最多等 3 秒），
  重扫里先认原来那台接入点，1.4 秒后同 SSID 的兄弟接入点也接受（多 AP 环境本来
  就会换，用户无感），全都没有才报错。不同 SSID 绝不互相顶替。
- 只改了面板脚本与命令行组件，门户 APK 未变；已在设备上热替换，重开面板即生效。

## v1.11（2026-12-06）

- **修「副链明明连上却报超时」和「连错网络却报成功」两件事。**
  实测发现两条相反的坑，都跟「指定接入点」有关：
  1. 指定了接入点，系统仍可能换成同 SSID、同频段的兄弟 AP（同一个子网，用户无感），
     随后系统自己判「specifier changed」，这张申请单再也得不到满足，只能干等满 45 秒。
     实测同一接入点发三次单，前两次全是这样白等。这是「建不起来」的主因。
  2. 反过来去掉接入点，系统会把 SSID 一起忽略，只按「与主网不同频段 + 打分」选网。
     实测请求校园网 2.4G，系统连了信号更强的手机热点，3 秒报「成功」，实际连错网。
  结论：接入点必须钉死，第 2 种绝不能用来绕第 1 种。
- **新增实际网络校验**：副链建起来后核对真实 SSID，不符立刻拆链并重试，
  不再出现「面板说两条、实际只连了一条别的网」。
- 同 SSID 下主网被系统挪到另一个接入点（甚至正好挪到副链申请的那个）是正常调度，
  不再误判成「主网被抢」而白暂停 5 分钟。
- **点选过的网络，信号门限按 SSID 放宽。** 原来只有"点选的那个接入点"本身放宽 10dB，
  扫到同 SSID 的兄弟接入点仍按自动门限（-70）卡。校园网 2.4G 边缘覆盖常态就是
  -68～-75，实测正好 -70 那一档，差 1dB 整轮不发单，表现就是"一直连不上"。
  现在只要是你选过的那个网络，同 SSID 的任何接入点都放宽到 -80。

## v1.10（2026-12-06）

- **修「自动填写根本没生效」。** 四个问题叠在一起，任何一个都足以让它看起来像没做：
  1. 填表只在前 30 秒观察，门户页晚一点展开登录框、或者你加载完隔一会儿才看手机，
     就永远不填了。现在页面活着就一直观察。
  2. 填过一次就永久放弃。页面校验失败后清空同一个输入框，它不再填第二次。
     现在按表单记时间，5 秒后可重填；光标在框里时不抢。
  3. 每敲一个字 700ms 后就把表单存盘，密码打到一半就落盘了。现在停止输入 1.5 秒
     或提交时才存，存的一定是完整的。
  4. 每次尝试填表都要重解一遍保险箱（PBKDF2 两万轮，几十毫秒），而且这是从页面 JS
     主线程同步调的——门户页会明显卡。现在解密结果有缓存，文件没变直接回内存。
- 顺带：能填同源 iframe 里的登录框（部分校园网关把表单放在 iframe 里）；
  保险箱为空时明确写「首次使用，输入一次后自动记住」，不再让人对着空表单猜。
- **排障入口**：`logcat -s PortalBrowser` 里新增 `vault state xxx`，
  直接说明这一页为什么没填：`no-form`（没找到唯一密码框）/ `no-vault`（保险箱没这个站点的账号）/
  `user-typed`（已经有内容）/ `filled`（填好了）。以前这条链路全程静默，只能靠猜。
- 门户 APK 升到 2.1（versionCode 3）。

## v1.09（2026-12-04）

- **门户登录可以交给模块了。** 面板新增「门户登录」开关。开启后：
  系统那个登录窗（`com.android.captiveportallogin`）被禁用，需要登录时自动打开模块自带
  浏览器，它从密码保险箱里把账号密码填进表单——**不用再每次手打**，点一下登录就行。
  那条链路过期后重连，也是同样的流程。
- 为什么必须禁掉系统那个：它会自己弹窗，两个窗口抢前台，用户最后还是进错窗口。
  禁用是单包、可逆的，面板切回「系统」或卸载模块时自动 `pm enable` 恢复，
  系统门户检测（CAPTIVE_PORTAL 标记、智能网络切换）全都不动。
- 自动打开有节制：每条链路只自动开一次（关掉窗口就不再弹）、息屏不抢前台、
  两条链路同时要登录时只开一个。
- 主网遇到门户同样由模块接管：不再依赖系统那个窗。

## v1.08（2026-12-04）

- **通知栏只留一条。** 修「已连接」和「链路断开」同时挂着。根因是模块自己：`cmd notification post`
  的通知 id 恒为 2020，唯一键含 tag，早先每个语义各用一个 tag，于是互不覆盖、谁都不退场；
  而这台 ROM 的 `cmd notification` 没有 `cancel`、`post` 也没有超时，发出去撤不回来。
  现在所有状态共用一个 tag，后一条就地覆盖前一条；升级时把旧 tag 残留一次性 snooze 清场。
  另外修掉"上一条通知没发完就丢弃这一条"——它会丢掉「已断开」，让通知栏继续说「已连接」。
- **门户自动弹窗是系统的，不是模块的。** 系统对第二链路做门户检测后自己拉起
  CaptivePortalLogin，模块只在面板点「网页登录」时才开自己的浏览器。这条链路现在被系统
  标为已联网（VALIDATED），说明登录确实生效了。顺带记一条排查用的日志：系统可能把申请单
  连到同 SSID、同频段的另一个接入点（同一子网，用户无感），会打 `bssid differs`。

## v1.07（2026-12-03）

- **主网络优先。** 修「WiFi 有时自己关了、尤其自动重连前后」。根因有两个：
  一是扫描自愈会 `kill wificond`，那条命令会连 Wi-Fi 一起关掉（主网当场断）；
  二是建链申请单偶尔被普通 Wi-Fi 工厂接走，那条路径会先拆主网再去连目标。
  现在自愈只请求重扫、绝不杀进程；申请单若影响了主网，会被立刻认出来并暂停 5 分钟，
  宁可不建副链。
- **门户登录不再被瞬时状态挡在门外。** 打开登录页不再要求系统此刻就把链路标成
  「需要登录」（那个标记 1～2 秒就会变），接入点号对不上也不再直接拒绝（系统脱敏时
  它本来就是空的）。副链「已连接但没过门户」时，点那一条就能打开登录页。
- **探不到登录页时直接把页面打开**，不再停在一屏说明上让用户再点一次。
  网关靠 meta refresh、只认 HTTPS、favicon 直接 404 这几种情况，现在都能进去。
  加载失败会在地址栏显示「加载失败，点这里重试」。
- 扫描节奏放缓（无候选时 30 秒一次）、模式重写 90 秒最多一次且连失 3 次停手。

## v1.06（2026-12-01）

首个公开版本。

- **5G 与 2.4G 同时在线。** 自动建链、断链自愈；不改系统分区，卸载后完全还原。
- **自带门户浏览器**（0.9 MB，用系统 WebView 渲染）。记住校园网账号，下次自动填好，你点登录即可。
  支持连跳多道的网关、纯 HTTP 与直接返回 200 的登录页；自签证书会问一次「仍然继续 / 取消」。
- **装之前可以先自查。** README 顶部有三条命令，不用装模块就能判断这台机型支不支持
  （系统版本、AOSP 双链路开关、厂商 overlay 有没有打开），省得装完才发现用不了。
- 面板 150 毫秒出完整画面，不等扫描；副链没连上时会说清原因（哪个频段扫到了谁、差多少 dB）。

## v1.05（2026-12-01）

- 修：第二次进「网页登录」会打开百度页面。门户判据从「这个地址打得开」改成两条硬证据——跨站跳转，或原地 200 但被网关替换了响应（向同站要 `/favicon.ico`，正常站点回图片，网关回 HTML）
- 系统探针返回 204/原地 200 时，用国内大站补探一次（系统探针是 `generate_204` 型，网关对它一律放行，问不出门户）
- 没抓到登录页时给「仍然打开这个地址」按钮，通没通交给用户判断

## v1.04（2026-12-01）

- 修：门户探测只跟一跳、只认证书有效的 HTTPS、起点用 `connectivitycheck.gstatic.com` 三道限制，把校园网登录页挡在门外
- 新增 `onReceivedSslError`：自签证书的门户给「仍然继续 / 取消」出口，同域只问一次
- 修：账号保险箱在 JavaBridge 线程调 `webView.getUrl()` 崩溃（`must be called on the same thread`），改为读缓存的主机名

## v1.03（2026-11-30）

- 修：开机不自启。判活只看 `/proc/<pid>` 存在，PID 被别的进程复用时会误判为「服务已在运行」
- 改为 PID + `/proc/<pid>/cmdline` 验身份，三处口径统一；停止前同样验身份，避免误杀无关进程
- 面板新增「启动服务」按钮

## v1.02（2026-11-29）

- 模块定名「双频并联」
- 门户浏览器引擎从 GeckoView 换成系统 WebView：APK 195 MB → 882 KB
- 账号保险箱改用 `addJavascriptInterface` 同步桥

## v0.9 及更早

- 建链、断链自愈、面板、扫描等基础功能
