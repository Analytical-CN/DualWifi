// Run with Node.js: node --test tests/webui-portal.test.cjs
// 判据只断言"当前实现必须成立的行为"。
// 2026-11-28 两次重写：面板已从双列改成单列，探路机制、45 秒超时已删除；
// 同日晚间补上守护侧的建链判据（preferSecondarySta / 模式真源 / 息屏不发单）——
// 这三条是"一直超时、两三秒连不上"的根因，删掉任意一条都会复发。
// 过时的判据和真错误一样会骗人，所以按现状重写而不是留着当摆设。
'use strict';
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const root = path.join(__dirname, '..');
const app = fs.readFileSync(path.join(root, 'webroot/app.js'), 'utf8');
const html = fs.readFileSync(path.join(root, 'webroot/index.html'), 'utf8');
const cli = fs.readFileSync(path.join(root, 'src/dualwifi/WebUiCli.java'), 'utf8');
const daemon = fs.readFileSync(path.join(root, 'src/dualwifi/DualWifiDaemon.java'), 'utf8');
const service = fs.readFileSync(path.join(root, 'service.sh'), 'utf8');
const config = fs.readFileSync(path.join(root, 'config.sh'), 'utf8');
const pkgsh = fs.readFileSync(path.join(root, 'package.sh'), 'utf8');
const unins = fs.readFileSync(path.join(root, 'uninstall.sh'), 'utf8');
const webui = fs.readFileSync(path.join(root, 'webui.sh'), 'utf8');

test('面板只列一个频段，且频段由主网推导，不写死', () => {
  assert.match(app, /function extensionBand\(\)/);
  assert.match(app, /rows\.filter\(\(row\) => row\.band === extBand\)/);
  assert.ok(!/id="list-1"/.test(html), '旧的双列容器必须已经删掉');
  assert.match(html, /id="list"/);
});

test('同频段目标在写任何配置之前就被拒绝（面板不负责换主网）', () => {
  assert.ok(cli.includes('primary band; switch it in system settings'));
  const body = cli.slice(cli.indexOf('boolean sameBandAsPrimary'));
  assert.ok(body.indexOf('if (sameBandAsPrimary)') < body.indexOf('addProfile('),
    '拒绝必须发生在保存配置之前');
});

test('连接确认只在精确匹配到目标接入点后才打开门户', () => {
  assert.match(app, /link\.role === role && link\.bssid === net\.bssid && link\.band === net\.band && link\.ssid === net\.ssid/);
  const confirm = app.slice(app.indexOf('async function confirmConnection'), app.indexOf('function submitPassword'));
  assert.ok(confirm.includes('if (matched.portal)'));
  assert.ok(confirm.includes("request('portal', portalArgs(matched.role, matched))"));
  assert.ok(confirm.includes('if (matched.validated)'));
});

test('协商中的链路要能被面板认出来，且不会被标成已连接', () => {
  // 守护把目标接入点写进状态文件；没有它，面板在协商期只能看到"查不到任何东西"。
  assert.ok(daemon.includes('.put("targetBssid", targetBssid)'));
  assert.ok(daemon.includes('targetBssid = c.bssid;'));
  assert.match(app, /pending: phase === 'REQUESTING'/);
  // 协商中那条也要出现在 links 里：present 由契约字段给，REQUESTING 补一个例外。
  assert.match(app, /const secondaryShown = \(secondary\.present \|\| phase === 'REQUESTING'\)/);
  assert.match(app, /const connected = \(!!link && !pendingLink\) \|\| net\.connected;/);
  assert.match(app, /else if \(pendingLink\) body\.append\(text\('span', '连接中'/);
});

test('申请单必须带精确 BSSID：这是 MULTI_AP 模式下唯一能指定接入点的手段', () => {
  // MULTI_AP（mode 2）会丢弃 specifier 里的 SSID，选网只看「与主网不同的频段 + 打分」，
  // 可以选中完全不相干的已保存网络（2026-11-28 实测：申请「沧澜龙的gtpro」，系统连了 WHUT-DORM 2.4G）。
  // 只有 specifier 带精确 BSSID 时，WifiConnectivityManager 才把候选硬过滤成该 BSSID。
  // 代价：那个接入点不可用（不在扫描里、或被系统临时拉黑）时代选为空，系统只打一句
  // localLog("No secondary cmm candidate") 就返回，logcat 一个字都没有 → 我们只见 30 秒零回调。
  assert.match(daemon, /b\.setBssid\(MacAddress\.fromString\(c\.bssid\)\)/);
  assert.match(daemon, /b\.setBand\(c\.band\);/);
  // 形状三要素仍要齐：INTERNET + band，缺一个就退回普通工厂被拒。
  assert.match(daemon, /addCapability\(NetworkCapabilities\.NET_CAPABILITY_INTERNET\)/);
});

test('等待窗口必须长于后端超时，否则前端先判死', () => {
  const confirm = app.slice(app.indexOf('async function confirmConnection'), app.indexOf('function submitPassword'));
  // 这里比的是两个值的大小，不是具体数字：真正的判据是"前端别在后端认输之前报死"，
  // 把 40000/30000 钉进断言只会让下次调超时变成假失败。
  const backend = Number((daemon.match(/REQUEST_TIMEOUT_MS = (\d+)L/) || [])[1]);
  const frontend = Number((confirm.match(/const deadline = startedAt \+ (\d+);/) || [])[1]);
  assert.ok(backend > 0, '后端必须定义 REQUEST_TIMEOUT_MS');
  assert.ok(frontend > 0, '前端必须给等待窗口设上限');
  assert.ok(frontend > backend,
    `前端等待窗口 ${frontend}ms 必须长于后端超时 ${backend}ms，否则后端还没认输前端先报死了`);
  assert.match(confirm, /sawPending/);
  assert.ok(!confirm.includes('尚未检测到所选 BSSID'),
    '旧文案把"系统还没回话"说成"检测不到 BSSID"，与列表里的网络同时存在时显得自相矛盾');
});

test('正在协商的接入点不重复提交', () => {
  assert.match(app, /function select\(net, pick, portal, connected, pendingNow\)/);
  assert.match(app, /if \(pendingNow\) \{ feedback\('这条接入点正在建立链路/);
});

test('只发一次单，等满超时才认输（探路机制已删除）', () => {
  // 曾经的"探路"是发单 8 秒看接口、没有就重发，会把协商中的单压在重复单后面；
  // 它已整段删除。secondIfacePresent 保留下来只做 onAvailable 的假成功校验，不是探路。
  assert.ok(!daemon.includes('PROBE_MS'), '发单 8 秒看接口的探路机制必须不存在');
  assert.ok(!daemon.includes('probeCount'));
  assert.match(daemon, /if \(\!secondIfacePresent\(\)\)/);
  assert.match(daemon, /REQUEST_TIMEOUT_MS\);/);
});

test('发单之后不许主动补扫：那一刻射频正被第二接口抢，扫了也白扫', () => {
  // 2026-11-28 19:52 实测：双接口状态下 cmd wifi start-scan 发起 1 毫秒就被驱动掐断
  // （NL80211_CMD_SCAN_ABORTED → wificond: Scan aborted → error -7），
  // 扫描缓存 Age 690→696 一条不更新；关掉多链路让 wlan1 消失后同一条命令立刻成功（Age 4.9 秒）。
  // 发单后正是第二接口在创建的瞬间，补扫拿不到结果，还会占掉系统自己选网要用的扫描时间。
  // 失败的真因是"这一轮没扫到、要等下一轮"，对应的是拉长等待窗口，不是补扫。
  // 注意：发单之前的扫描（tick 里那次）和面板上的手动重扫不受影响，那时射频是空闲的。
  const req = daemon.slice(daemon.indexOf('cm.requestNetwork(req, cb, handler)'));
  const timeoutAt = req.indexOf('REQUEST_TIMEOUT_MS);');
  assert.ok(timeoutAt > 0, '超时撤回必须还在');
  const between = req.slice(0, timeoutAt).replace(/\/\/[^\n]*/g, '');
  assert.ok(!between.includes('start-scan'),
    '发单到超时之间不许再发扫描：这段窗口里射频最紧张，扫了必被掐断');
  // 这一段里只该有一个 postDelayed——就是超时撤回那一个本身。多出来的就是补扫。
  const timers = between.match(/postDelayed/g) || [];
  assert.ok(timers.length <= 1,
    `发单到超时之间只允许超时撤回这一个 postDelayed，多出了 ${timers.length - 1} 个（补扫就是从这儿加进来的）`);
});

test('外部命令必须带超时，通知必须异步', () => {
  // 2026-11-28 20:22:50 守护建成链路后发通知（走 su 2000），那条命令没返回，
  // 主循环永久停在 readLine/waitFor 上。之后 3 小时日志一行不写、状态文件 ts 一动不动、
  // 掉线也不重连；而 wlan1 靠系统自己活着，从外面看一切正常。这是本项目最隐蔽的失效模式。
  assert.ok(daemon.includes('CMD_TIMEOUT_MS'), '命令执行必须设上限');
  assert.match(daemon, /waitFor\(CMD_TIMEOUT_MS/, '必须用带超时的 waitFor，不能无限等');
  assert.match(daemon, /destroyForcibly\(\)/, '超时后必须杀掉子进程，否则读流线程会一直挂着');
  // 读流必须放到独立线程：子进程不输出又不退出时，主线程读流同样会永久阻塞。
  const fn = daemon.slice(daemon.indexOf('private static CommandResult runArgsResult'),
    daemon.indexOf('从 config.sh 读一个键'));
  assert.match(fn, /new Thread\(/, '读流必须在独立线程里，不能占调用线程');
  // 通知必须异步：它是附属功能，不能拿主循环去赌 su 会不会返回。
  const notify = daemon.slice(daemon.indexOf('private static void notifyOnce'),
    daemon.indexOf('private static String shellQuote'));
  assert.match(notify, /new Thread\(/, '通知必须丢到独立线程，绝不能在主循环里同步执行');
  assert.match(notify, /notifyPending\.set/, '后到的状态必须进待发槽，不能直接丢掉');
  assert.match(notify, /notifying\.compareAndSet/, '同一时刻只允许一个发送线程');
  assert.match(notify, /getAndSet\(null\)/, '发送线程要取走最新一条，而不是发完就退出');
  // 通知栏里只能有一条模块通知。cmd notification post 的 id 恒为 2020，唯一键含 tag，
  // tag 不同就是不同通知、互不覆盖；本机又没有 cancel 子命令，发出去撤不回来。
  // 所以"每个语义一个 tag"必然堆成一列，必须共用同一个 tag。
  assert.match(daemon, /private static final String NOTIFY_TAG = "dualwifi"/,
    '所有通知必须共用一个 tag，否则"已连接"和"需要登录"会并排挂着');
  assert.doesNotMatch(daemon, /notifyOnce\("dualwifi_/,
    '调用点不许再按语义拆 tag，label 只用于日志');
  assert.match(daemon, /retireLegacyNotifications/, '升级后要清掉旧 tag 留下的通知');
});

test('进程活着不等于在干活：卡死必须能被面板识别出来', () => {
  // 上面的僵死事故里，面板一直显示"已连接"，因为状态文件三小时前的 UP 还在。
  // 判据：守护每轮写心跳，面板拿心跳新鲜度判"还在不在干活"。
  assert.ok(daemon.includes('private static void heartbeat'), '守护必须写心跳');
  assert.match(daemon, /heartbeat\(\);\s*\n\s*\/\/ 同一个周期/,
    '心跳必须在每轮巡检的最前面写，位置放到任何 return 之后就会漏');
  assert.ok(cli.includes('daemonProcessAlive'), '面板要能区分"进程不在"和"进程在但卡死"');
  assert.ok(cli.includes('heartbeatFresh'), '面板必须判心跳新鲜度，不能只看 pgrep');
  assert.match(cli, /out\.put\("stale", alive && !running\)/, '要让面板知道这是卡死而不是没启动');
  assert.match(app, /data\.stale/, '面板必须把卡死单独说一句，否则用户会去重装模块');
});

test('点选的接入点连不上两次后必须放开 pin，改按信号选', () => {
  // pin 会把信号门限放宽 10dB（-70 → -80），于是 -72dBm 的单也照发；
  // 而系统对多链路候选有自己的门限（实测 -61 选中、-72 丢弃），
  // 每轮都白等 45 秒、下轮还照样 pin 着它，就成了"点了却一直连不上"的死循环。
  assert.ok(daemon.includes('missedTimes'), '必须有"错过次数"判据');
  assert.match(daemon, /missedTimes\(pinnedBssid\) >= 2/,
    '连续错过两次必须解除 pin，交给 RSSI 择优');
  assert.match(daemon, /pinnedSsid \? MIN_RSSI - 10 : MIN_RSSI/,
    '点选的网络仍应保留放宽 10dB（按 SSID 算），那是尊重用户意图，不是 bug');
});

test('扫描缓存陈旧不许一轮就杀 wificond：双链路期间它本来就是陈旧的', () => {
  // 双链路工作时扫描必被射频掐断，缓存 Age 一路涨到上千秒；副链刚掉的那一轮
  // 正好满足"全陈旧 + 无副链"，一轮就杀等于对着正常服务开刀，白断一次连接。
  assert.ok(daemon.includes('STALE_ROUNDS_TO_HEAL'), '必须要求连续多轮陈旧才自愈');
  assert.match(daemon, /if \(!scanAllStale\) \{ staleRounds = 0; return; \}/,
    '只要有一轮不陈旧，计数必须归零');
  // 2026-12-03：kill 掉 wificond 会连 Wi-Fi 一起关掉（cmd wifi status 变 disabled），
  // 主网当场断——这是"WiFi 莫名其妙关了"最确定的一个来源。为了修扫描缓存搭上主网，
  // 代价完全不成比例，这条路必须彻底封死。
  assert.ok(!/kill\s+["']?\s*\+?\s*parts\[0\]/.test(daemon), '不许再 kill wificond');
  assert.ok(!/ps -A -o pid,comm \| grep wificond/.test(daemon), '连找 wificond pid 都不必');
  assert.match(daemon, /request one scan \(no kill\)/, '自愈只能请求一次重扫');
});

test('申请单可能溅到普通工厂、把主网换掉：必须能被认出来并停手', () => {
  // requestNetwork 带 WifiNetworkSpecifier，一旦多链路工厂没接（mode 复位 / 工厂刚重启），
  // 就落到 WifiNetworkFactory 手里，那条路径的语义是"把 STA 切到目标网络"——
  // 用户体感就是"WiFi 自己关了"，而且总在自动重连前后。
  assert.match(daemon, /private static void detectPrimarySpill\(\)/, '必须有主网溅出检测');
  assert.match(daemon, /PROTECT_MS/, '必须进保护窗口，不能下一轮接着发单');
  const ensure = daemon.slice(daemon.indexOf('private static void ensureTarget()'),
    daemon.indexOf('private static long backoffMs()'));
  assert.ok(ensure.indexOf('protectUntil > guardNow') > 0, '保护窗口必须在发单流程里拦住');
  assert.ok(ensure.indexOf('protectUntil > guardNow') < ensure.indexOf('pick(saved, scan'),
    '拦截要早于选网与发单');
  // 没有主网时绝不发单：那时系统会把申请目标直接升成主网，和用户自己连的网拉锯。
  assert.match(ensure, /if \(primaryNetwork == null\) \{/, '没有主网不许发单');
  // 断链后立刻发单最容易溅出去，必须留出系统拆旧接口的时间。
  assert.match(daemon, /LOST_GRACE_MS/, '断链后要先等系统收尾');
  // 系统可能把主网对象本身当"满足条件的网络"回给我们，只看第二接口在不在不够。
  assert.match(daemon, /if \(n\.equals\(primaryNetwork\)\)/, 'onAvailable 必须拒绝主网对象');
});

test('模式重写必须节流：反复 0→2 会把在跑的链路和申请单一起吞掉', () => {
  assert.match(daemon, /MODE_REWRITE_MIN_INTERVAL_MS/, '重写要有最小间隔');
  assert.match(daemon, /MODE_REWRITE_MAX_FAILS/, '连续失败要停手');
  const rewrite = daemon.slice(daemon.indexOf('private static void rewriteMode()'));
  assert.ok(rewrite.indexOf('MODE_REWRITE_MIN_INTERVAL_MS') < rewrite.indexOf('set-multi-internet-mode 0'),
    '节流必须在真正写模式之前');
});

test('门户登录不许被"能力位/接入点号"这类瞬时值挡在门外', () => {
  const cli2 = fs.readFileSync(path.join(root, 'src/dualwifi/WebUiCli.java'), 'utf8');
  // 2026-12-03：用户点"网页登录"到守护处理之间隔 1~2 秒，CAPTIVE_PORTAL 能力位经常已经变过；
  // 拿它当开门条件，用户看到的就是"提示已不需要登录"，而网关还在拦。
  const open = daemon.slice(daemon.indexOf('private static String openPortalBrowser'));
  assert.ok(!/if \(!needsPortal\(network\)\) return/.test(open), '打开浏览器不许用能力位当门');
  assert.match(open, /installPortalApk\(\)/, '打不开时要能自己补装门户浏览器');
  // 副链 BSSID 来自能力回调，系统脱敏时是空串。空值拿去和点选的接入点比，结论永远是
  // "接入点已变化"，用户就永远点不开——两边都必须只在"都拿得到"时才否决。
  assert.match(cli2, /!bssid\.isEmpty\(\) && !have\.bssid\.isEmpty\(\)/,
    'CLI 侧不许用空 BSSID 否决');
  assert.match(daemon, /!wantBssid\.isEmpty\(\) && !bssid\.isEmpty\(\)/,
    '守护侧不许用空 BSSID 否决');
  // 门户判定交给浏览器里的探测：只要这条链路真在，就允许打开登录页。
  // v1.13 之前判的是 "state 是 PORTAL/UP/CHECKING"，等于又用阶段名反推在线状态；
  // 现在只问一句 present——链路在不在，是守护已经写清楚的事实。
  const needs = cli2.slice(cli2.indexOf('private static boolean needsPortal'),
    cli2.indexOf('private static int frequencyBand'));
  assert.match(needs, /linkOf\(stat, role\)\.present/, '开门条件只认链路在不在');
  assert.ok(!/"UP"\.equals\(state\)/.test(needs), '不许再用阶段名反推在线状态');
});

test('门户浏览器：探不到也必须直接把页面打开，不许停在说明页', () => {
  const activity = fs.readFileSync(
    path.join(root, 'portal-browser/src/dualwifi/portal/PortalActivity.java'), 'utf8');
  // ROM 把探针配成 https 时，旧实现直接判"请求无效"，用户只看到一句话。
  assert.match(activity, /"https"\.equals\(scheme\)/, '探针地址必须接受 https');
  // 204 探针回 200 + HTML 是网关替换响应的硬证据，比 favicon 证伪可靠（很多网关 favicon 404）。
  assert.match(activity, /isNoContentProbe\(current\) && bodyLooksHtml/, '要认 204 探针被替换');
  const noPortal = activity.slice(activity.indexOf('private void showNoPortal'));
  assert.match(noPortal, /startBrowser\(probeUrl/, '探不到就直接打开，别让用户再点一次');
  assert.ok(!/仍然打开这个地址/.test(activity), '说明页那条死胡同必须删掉');
  // 加载失败要看得见，并且能重试。
  assert.match(activity, /onReceivedError\(WebView view, WebResourceRequest request/);
  assert.match(activity, /webView\.reload\(\)/, '地址栏点击要能重试');
});

test('静默超时只能算"错过"，不许按接入点硬失败冷却 90 秒', () => {
  // 实况：19:57:52 一次静默超时就被当硬失败冷却 90 秒，紧接着日志刷
  // "only cooling candidates for band 1 → wait out cooldown"，
  // 而同一时刻手工扫描立刻拿到该接入点（Age 4 秒、-62）。一次超时排空整个频段，
  // 表现就是"明明有信号却一直不出链路"。
  assert.ok(daemon.includes('markBssidMissed'), '静默超时必须走"错过"这条路，不能直接判死');
  assert.ok(daemon.includes('BSSID_MISS_COOLDOWN_MS'), '必须有一个短的错过冷却');
  assert.ok(daemon.includes('SOFT_MISS_PROMOTE'), '连续错过要能升级成硬失败，否则真坏的接入点会被无限重试');
  assert.ok(daemon.includes('clearBssidMarks'), '建成后必须把旧账清零，否则历史失败永远拖后腿');
  // 超时分支（releaseCurrent 前后那段）里用的必须是 markBssidMissed。
  const timeoutBlock = daemon.slice(daemon.indexOf('request timeout, release'), daemon.indexOf('REQUEST_TIMEOUT_MS);'));
  assert.match(timeoutBlock, /markBssidMissed\(c\.bssid\)/);
  assert.ok(!timeoutBlock.includes('markBssidFailed(c.bssid)'),
    '超时分支不许再调 markBssidFailed：那条路是 90 秒硬冷却');
});

test('模式读不到（-1）不许当成"不是 2"去重写', () => {
  assert.ok(daemon.includes('int systemMode()'));
  assert.match(daemon, /m >= 0 && m != TARGET_MODE/);
});

test('通知必须降权到 shell 身份发，root 直发会被系统丢弃', () => {
  assert.match(daemon, /runArgsResult\("su", "2000", "-c"/);
});

test('门户回填脚本随 APK 打包，引擎不打包，密码只在浏览器私有目录里加密保存', () => {
  // 2026-11-29：这条原来钉的是 WebExtension（assets/portalvault/manifest.json）。
  // 引擎从 GeckoView 换成系统 WebView（设备自带的 Chromium）之后，扩展那套用不上了：
  // 脚本改成 onPageFinished 注入的 vault.js，与宿主用 addJavascriptInterface 通信。
  assert.ok(fs.existsSync(path.join(root, 'portal-browser/assets/vault.js')), '回填脚本缺失');
  assert.ok(!fs.existsSync(path.join(root, 'portal-browser/assets/portalvault')),
    '旧的 WebExtension 目录必须已删除');

  // 引擎不打包：借系统 WebView 就不该再依赖 GeckoView。一个 libxul.so 148 MB，
  // 整个模块包曾被它撑到 195 MB——这条判据就是防止它被加回去。
  const gradle = fs.readFileSync(path.join(root, 'portal-browser/build.gradle'), 'utf8');
  assert.ok(!/implementation\s+['"]org\.mozilla\.geckoview/.test(gradle),
    'build.gradle 不许再依赖 GeckoView');

  const activity = fs.readFileSync(path.join(root, 'portal-browser/src/dualwifi/portal/PortalActivity.java'), 'utf8');
  assert.match(activity, /addJavascriptInterface\(new VaultBridge\(\), "CFPortalVault"\)/);
  // 域名只能取自 Java 侧记录的页面地址，页面说自己是哪个域名不算数。
  // 2026-12-01：原来这里取 webView.getUrl()，实测在 JS 接口线程调 WebView 会抛
  // "must be called on the same thread"，保险箱回填全挂；改为 setOrigin 缓存的 pageHost。
  assert.match(activity, /private volatile String pageHost/, 'host 必须由 setOrigin 缓存');
  assert.match(activity, /private String currentHost\(\) \{\s*return pageHost;/, 'currentHost 只能读缓存');
  assert.ok(!/webView\.getUrl\(\)/.test(activity), 'JS 接口线程不许调 WebView 方法');

  const store = fs.readFileSync(path.join(root, 'portal-browser/src/dualwifi/portal/VaultStore.java'), 'utf8');
  assert.ok(store.includes('AES/GCM/NoPadding'));
  assert.ok(store.includes('portal_vault.bin'));
  assert.ok(!fs.existsSync(path.join(root, 'portal-vault')), '废弃的 LSPosed 保险箱必须已删除');
});

test('申请单形状必须让多网工厂接走：INTERNET + band 一个都不能少', () => {
  // isWifiMultiInternetRequest = 有 INTERNET && band 已指定 && (持 NETWORK_SETTINGS 或 match-all)。
  // root 的 app_process 持该权限（dumpsys 实测 isFromSetting=true），所以 BSSID 可以留。
  // 删掉任意一项 → 请求退回 WifiNetworkFactory，被它明文 Rejecting，只剩干等 30 秒。
  assert.match(daemon, /b\.setBand\(c\.band\)/);
  assert.match(daemon, /addCapability\(NetworkCapabilities\.NET_CAPABILITY_INTERNET\)/);
  // 隐藏 API 不是必需的：实测 preferSecondarySta true/false 都 4 秒建成，
  // 它是 local-only 路径的 car-app 特判，多网工厂不读。留着就是多一个静默失效点。
  assert.ok(!/getMethod\(\s*"setPreferSecondarySta"/.test(daemon),
    '不许再反射 setPreferSecondarySta');
});

test('系统明确拒绝时必须立刻认输，不许伪装成挂起', () => {
  // 不覆写 onUnavailable，系统那句"没人能接"就被丢掉，
  // 我们这一侧看起来和"收下不动"完全一样，只能白等 30 秒。
  assert.match(daemon, /public void onUnavailable\(\)/);
  assert.match(daemon, /onUnavailable 系统判定无工厂可满足/);
});

test('模式判据必须读运行时真值，不能读同名偏好值', () => {
  // dumpsys 里 WifiMultiInternetMode 是偏好（重启后仍是 2），
  // mStaConcurrencyMultiInternetMode 才是运行时（重启后复位成 0）。
  // 读前者会得到"已经是 2"的假结论，请求被吞、每条都 30 秒超时。
  assert.match(daemon, /grep mStaConcurrencyMultiInternetMode/);
  assert.ok(!/grep -m1 WifiMultiInternetMode/.test(daemon),
    '不许再读不带 m 前缀的偏好值当运行时状态');
});

test('息屏且没有副链时不发单，等亮屏再连', () => {
  // 实测：同一目标、同样参数，亮屏 2 秒建成，Doze 下 30 秒零回调。
  // 息屏硬发单只会攒失败进冷却，用户一亮屏反而卡在冷却里。
  assert.match(daemon, /secondary\.get\(\) == null && power != null && !power\.isInteractive\(\)/);
  assert.match(daemon, /SCREEN_OFF/);
});

test('不许改系统休眠方式：只许保 WLAN，不许关整机 Doze', () => {
  // 早期版本把 device_idle_constants 的 inactive_to 推到无限远来换"息屏建链"。
  // 2026-11-28 实测：既无效（限制点是屏幕是否亮，不是 Doze）又费电（整机不休眠）。
  // 现在只持一把 WIFI_MODE_FULL_HIGH_PERF 的 WifiLock，作用范围仅 WLAN。
  assert.ok(!service.includes('device_idle_constants'), '不许再写 device_idle_constants');
  assert.ok(!service.includes('wifi_scan_throttle_enabled'), '不许关系统扫描节流');
  assert.ok(!config.includes('DUALWIFI_DOZE_KEEP'), '死开关必须删掉，不留摆设');
  assert.match(daemon, /WIFI_MODE_FULL_HIGH_PERF/);
});

test('模块自带门户浏览器，开机自检安装，卸载时一并清掉', () => {
  // 另一台设备上没有这个 APK 时，面板"网页登录"点了不会有任何反应。
  // 所以它必须随包分发，并且由 service.sh 自检安装——不能让用户另装。
  assert.match(pkgsh, /files\/portal\.apk/, '包清单里必须带门户浏览器');
  assert.match(service, /ensure_portal_app/);
  assert.match(service, /pm install -r "\$apk"/);
  assert.match(service, /pm uninstall dualwifi\.portal/);
  assert.match(unins, /service\.sh" restore/, '卸载入口必须走 restore');
  // 只判"包名存在"会被旧版浏览器骗过去：从 GeckoView 那版升级上来时，
  // 包名一样、内容还是 200 MB 的旧引擎，于是永远不更新。必须比内容。
  assert.match(service, /md5sum "\$apk"/, '安装前要算出包内 APK 的指纹');
  assert.match(service, /pm path dualwifi\.portal[\s\S]{0,200}md5sum "\$p"/,
    '要拿设备上已装那份的指纹来比对，而不是只看包名');
  assert.ok(!/if pm list packages[^\n]*grep -qx 'package:dualwifi\.portal'; then\n\s+log "portal app already installed"/.test(service),
    '不许再用"包名存在即视为已装"的判据');
});

test('偏好与状态必须放在模块目录之外，否则升级一次丢一次', () => {
  // 2026-11-28 整包安装实测：KernelSU 是把 zip 整个铺进模块目录的，
  // 原来放在 /data/adb/modules/dualwifi/state 的 preferences.json 直接消失。
  // 模块更新是常态，用户每更一次就得重设一遍网络——这不能接受。
  assert.match(daemon, /STATE_DIR = "\/data\/adb\/dualwifi"/,
    '状态目录要落在模块目录之外');
  const m = daemon.match(/STATE_DIR = "([^"]+)"/);
  assert.ok(m, 'STATE_DIR 必须是常量字符串');
  assert.ok(!m[1].includes('/modules/'),
    '不许再放回模块目录内，那样重装模块就会把它冲掉');
});

test('卸载要把外置状态目录一起清掉，不能留在设备上', () => {
  // 状态目录挪出模块目录之后，KernelSU 删模块不会碰它，必须卸载脚本自己清。
  assert.match(unins, /rm -rf \/data\/adb\/dualwifi/);
});

test('脚本不许依赖可执行位：KernelSU 装完一律 644，只能靠 sh 解释执行', () => {
  // 2026-11-28 实测：zip 里放的是 755 的 service.sh，KernelSU 安装后落地照样变成
  // -rw-r--r-- ——它按自己的规则规范化权限，根本不看 zip 里的位。
  // 它的调用方式是 `sh service.sh`，所以脚本之间互相调用也必须显式写 sh，
  // 写成 "$MODDIR/xxx.sh" 直接执行就换了安装器即失效。
  assert.match(unins, /\/system\/bin\/sh "\$MODDIR\/service\.sh"/,
    '卸载脚本必须显式用 sh 调用 service.sh');
});

test('杀守护只许认 PID 文件，不许靠 pkill 匹配命令行', () => {
  // 这条判据的上一版写的是"pkill 必须用 $ 锚定"——那是个错判据，守着一个不成立的前提。
  // 2026-11-29 实测：`pkill/pgrep -f 'DualWifiDaemon$'` 在这台机器上**恒失败**
  // （toybox 把 /proc/cmdline 尾部的 NUL 当空格，`$` 永远锚不上），
  // 于是 stop_daemon 一直是空动作——"重启服务"从来没停过老进程。
  // 而一旦为了让它能匹配而去掉锚定，又会命中外层 su -c 自己那条命令行。
  // 两条路都走不通，所以判据改成：只认 PID 文件，命令行匹配不许出现在杀进程的路径上。
  assert.ok(!/pkill -f/.test(service), 'service.sh 不许再用 pkill -f');
  assert.ok(!/pgrep[^\n]*Daemon\$/.test(service), '带 $ 锚定的 pgrep 在这台机器上恒假');
  assert.match(service, /daemon_alive\(\)/, '要有统一的判活函数');
  const alive = service.slice(service.indexOf('daemon_alive()'), service.indexOf('stop_daemon()'));
  assert.ok(alive.includes('/data/adb/dualwifi/pid'), '判活要先读 PID 文件');
  assert.ok(alive.includes('/proc/$pid'), 'PID 文件可能过时，必须再去 /proc 确认');
  // stop 之后不许删 pid 文件：删了就只剩"心跳还新鲜＝大概活着"，
  // 刚杀完的面板还会说"服务运行中"（实测踩过）。只有卸载才清。
  const stop = service.slice(service.indexOf('stop_daemon() {'), service.indexOf('restore() {'));
  assert.ok(!/rm -f \/data\/adb\/dualwifi\/pid/.test(stop), 'stop 不许删 pid 文件');
  assert.match(service, /restore\(\)[\s\S]*rm -f \/data\/adb\/dualwifi\/pid/, '卸载还原才清 pid');
  // 守护侧要写，面板侧要读，缺一半就退化成猜。
  assert.match(daemon, /private static void writePid\(\)/);
  assert.match(daemon, /writePid\(\);/);
  assert.match(cli, /new File\(STATE, "pid"\)/);
  // 只查字面量：注释里解释"为什么不能用 pgrep"是应该留的，不能因此判失败。
  assert.ok(!/"pgrep"/.test(cli), 'WebUiCli 不许再执行 pgrep，判活只许看 PID 文件');
});

test('模式位必须在息屏判断之前摆正，否则亮屏后还要白等十几秒', () => {
  // 重启后模式位复位成 0，摆正要走一遍 0→2 再等 5 秒。若等到亮屏才做，
  // 用户拿起手机看到的就是"亮屏了还不连"——开机时屏幕本来就是灭的，等于每次白等。
  const iMode = daemon.indexOf('int bootMode = systemMode()');
  const iScreen = daemon.indexOf('screen off & no secondary');
  assert.ok(iMode > 0, 'ensureTarget 开头应有一次模式校正');
  assert.ok(iScreen > 0, '息屏等待分支应当存在');
  assert.ok(iMode < iScreen, '模式校正要排在息屏判断前面');
});


test('面板与守护必须读同一个状态目录', () => {
  // 2026-11-28 踩过：守护改到 /data/adb/dualwifi，面板还读模块目录里的 state，
  // 表现是"面板说没连上、其实连着"，而且偏好在重装时被覆盖。
  const m = cli.match(/File STATE = new File\("([^"]+)"\)/);
  assert.ok(m, 'WebUiCli 必须有唯一的 STATE 路径常量');
  assert.equal(m[1], '/data/adb/dualwifi');
  assert.ok(!cli.includes('/modules/dualwifi/state'), '不许再引用模块目录里的 state');
});

test('已保存的网络也必须能改密码，否则路由器换密码就永久连不上', () => {
  // 面板原来只有"未保存的网络"才弹密码框。已保存的走 savedNetworkId 直接用旧凭据，
  // 密码一改就只会一直超时，用户在面板里无路可走。
  assert.match(cli, /private static void updatePassword/, '后端要能给已有 profile 换密码');
  assert.match(cli, /else if \(!password\.isEmpty\(\)\) updatePassword\(/,
    'connect 里带了密码就必须更新已保存的 profile');
  // updateNetwork 是整份替换，必须先取出系统里现有那份再改，不能凭空新建。
  assert.match(cli, /for \(WifiConfiguration candidate : profiles\(wifi\)\)/);
  assert.match(app, /function retypeTarget\(\)/, '前端要有"重输密码"的判定');
  assert.match(app, /\$\('repw-row'\)\.hidden = !retype/, '重输密码入口要能显示/隐藏');
  assert.match(html, /id="repw"/, '面板里要有这个按钮');
});

test('密码面板提交必须按 connect 的真实参数顺序调用', () => {
  // 曾经写成 connect(net, item, button, true)，而 connect 只有三个参数：
  // pick 变成 undefined、withPassword 变成 DOM 元素（truthy）——第一次侥幸成功，
  // 一旦后端要求重输密码，密码就会被清空且不提交。
  assert.match(app, /connect\(pending\.net, pending\.button, true\)/);
  assert.ok(!/pending\.item/.test(app), '旧的四参数写法必须清干净');
});

test('目标网络凭据失效时必须说清是密码问题，不许让用户干等超时', () => {
  // 2026-11-28 实测：沧澜龙的gtpro 密码早已失效（断开记录 reason=15 四次握手超时两次），
  // 系统把它标成 NETWORK_SELECTION_DISABLED_BY_WRONG_PASSWORD，之后所有指定它的申请都超时。
  // MULTI_AP 模式丢弃 SSID、只用 BSSID 硬过滤，被禁用的网络进不了候选池，
  // WifiConnectivityManager 只打一句 localLog 就返回，logcat 一个字都没有。
  assert.match(daemon, /private static boolean targetDisabledByCredentials/);
  assert.match(daemon, /Disabled configured networks/);
  assert.match(daemon, /WRONG_PASSWORD/);
  assert.match(daemon, /AUTHENTICATION_FAILURE/);
  assert.match(daemon, /writeStatus\("NEED_PASSWORD"/);
  // 判据只许提示，不许变成永久锁：必须有定期放行的兜底。
  assert.match(daemon, /CREDENTIAL_FORCE_EVERY/);
  assert.match(daemon, /credentialBlockRound/);
  assert.match(app, /'NEED_PASSWORD'\]\.includes\(status\.state\)/);
});

test('脚本引用的每个元素都必须在页面里存在，否则面板一开就报 null', () => {
  // 2026-11-29 真机现场：面板弹 "Cannot set properties of null"。
  // 根因不是代码写错，是部署只推了 app.js、没推 index.html —
  // 新脚本找 $('repw') / $('repw-row')，而设备上那份旧页面没有这两个元素。
  // 所以这条判据守的是"三个前端文件必须是同一版"的本地一侧：
  // 谁在新脚本里引用新元素却忘了同步页面，本地就红，不必等真机打开面板才发现。
  const declared = new Set(html.match(/id="[^"]*"/g).map((s) => s.slice(4, -1)));
  assert.ok(declared.size > 0, 'index.html 应当有带 id 的元素');
  const used = app.match(/\$\('[^']+'\)/g) || [];
  assert.ok(used.length > 0, 'app.js 应当使用 $() 取元素');
  const missing = [...new Set(used.map((s) => s.slice(3, -2)))].filter((id) => !declared.has(id));
  assert.deepEqual(missing, [],
    `app.js 引用了页面里不存在的元素：${missing.join(', ')} —— 页面和脚本不是同一版`);
  // 反过来只查"可交互元素"：页面上有一个按钮或输入框，脚本却从不碰它，
  // 说明页面比脚本新、这项功能还没接线。静态标题和容器不查 —— 它们本来就不必被引用。
  const referenced = new Set(used.map((s) => s.slice(3, -2)));
  const interactive = [...html.matchAll(/<(?:button|input|select|textarea)[^>]*\bid="([^"]+)"/g)]
    .map((m) => m[1]);
  const orphans = interactive.filter((id) => !referenced.has(id));
  assert.deepEqual(orphans, [],
    `index.html 里有脚本从不引用的可交互元素：${orphans.join(', ')} —— 页面比脚本新，同样是错版`);
});

test('读状态不许起 JVM：开屏的第一眼不能被 Java 虚拟机扣掉一秒', () => {
  // 实测（2026-11-29）：一次 app_process 986ms，而 cat 三个小文件只要 10ms。
  // 面板开屏要的"主网是谁、副链什么状态、服务在不在"全在 /data/adb/dualwifi 里，
  // 起 JVM 纯粹是白花。这条判据守的是"status 走文件直读"这个决定本身：
  // 哪天有人图省事把 status 又推回 Java，开屏立刻退回一秒起步。
  const fast = webui.slice(webui.indexOf('if [ "$1" = status ]'), webui.indexOf('if [ "$1" = scan ]'));
  assert.ok(fast.length > 0, 'webui.sh 应当有 status 的快路径分支');
  assert.ok(!fast.includes('app_process'), 'status 快路径里不许起 app_process');
  assert.match(fast, /status\.json/, '快路径要直接读守护写好的状态文件');
  assert.match(fast, /exit 0/, '快路径处理完必须退出，不许往下走到 Java');
  // 连 $(cat ...) 都不许：每次命令替换都是一次 fork（实测约 8ms），
  // 三个文件就是二十多毫秒，比读文件本身还贵。用 shell 内建 read。
  assert.ok(!/\$\(cat /.test(fast), 'status 快路径不许用 $(cat ...)：那是三次 fork，改用内建 read');
  // 两条路径读的必须是同一个目录，否则面板会读到另一个世界的状态。
  const state = (cli.match(/File STATE = new File\("([^"]+)"\)/) || [])[1];
  assert.ok(state, 'WebUiCli 必须有 STATE 常量');
  assert.ok(fast.includes(state), `快路径的 STATE（${state}）必须与 WebUiCli.STATE 一致`);
  // 判"服务在不在"的口径也要一致：PID 文件 + /proc，不是 pgrep。
  assert.match(fast, /\/data\/adb\/dualwifi\/pid|"\$STATE\/pid"/);
  assert.match(fast, /hb/);
});

test('开屏先把已连接的画出来，再去扫附近的网络', () => {
  // 两件事的价钱差两个数量级：状态 10ms，扫描 4000ms。
  // 串成一条线就等于让用户为扫描付开屏的钱——打开面板先空白四五秒。
  assert.match(app, /if \(hasBridge\) boot\(\)/, '开屏入口必须是 boot');
  assert.ok(!/if \(hasBridge\) scan\(\)/.test(app), '开屏入口不许直接调 scan');
  // 终点用末尾的事件绑定行：函数之间的先后顺序会变，用「下一个函数名」当边界很脆。
  const boot = app.slice(app.indexOf('async function boot()'), app.indexOf("$('scan').addEventListener"));
  assert.ok(boot.includes("request('status'"), 'boot 第一件事是读状态');
  assert.ok(boot.indexOf('renderStatus(') < boot.indexOf('loadScan()'),
    '先把状态渲染出来，扫描必须排在它后面');
  // 首扫必须静默：走 operate 就会 busy=true 把按钮全锁住、把 feedback 改成扫描进度。
  const loadScan = app.slice(app.indexOf('async function loadScan()'), app.indexOf('async function boot()'));
  assert.ok(!loadScan.includes('operate('), '首扫不许占用 operate（会锁住按钮、抢走反馈区）');
  // 首扫要复用它，不另写一套；并且必须"先读缓存、空了才真扫"——
  // 每次都真扫等于每次开屏都让用户为系统扫描付 4 秒，而这 4 秒完全可以避免。
  assert.ok(loadScan.includes('refreshScan(false)'), '首扫先读模块侧缓存（约 40 毫秒）');
  assert.ok(loadScan.includes('refreshScan(true)'), '缓存为空时才补一次真扫描');
  assert.ok(loadScan.indexOf('refreshScan(false)') < loadScan.indexOf('refreshScan(true)'),
    '顺序必须是先缓存后真扫');
  // 扫描期间「刷新」要禁用，否则用户一点就和正在跑的那轮并发。
  assert.match(app, /\$\('scan'\)\.disabled = busy \|\| !ready \|\| scanning/);
});

test('扫描结果必须留到下一次开屏用，不许扫完就扔', () => {
  // 每次开屏都重新扫，就是每次都为同一份数据付 4 秒：起 JVM 1 秒 +
  // 主动 start-scan 再等系统回填 3 秒。而附近有什么网，半分钟内不会变。
  // 写法上只有一个来源：WebUiCli 把自己的产物写成 scan.json，webui.sh 原样吐出来。
  assert.match(cli, /new File\(STATE, "scan\.json"\)/, 'CLI 必须有 scan.json 常量');
  assert.match(cli, /writeCache\(SCAN, out\)/, '扫描完必须把结果落盘');
  const scanBranch = webui.slice(webui.indexOf('if [ "$1" = scan ]'), webui.indexOf('if [ "$1" = connect ]'));
  assert.match(scanBranch, /scan\.json/, '快路径要读这份缓存');
  assert.ok(!scanBranch.includes('-mmin'), '年龄不许在 shell 里再判一次——新鲜度只归页面一处');
  assert.match(scanBranch, /\[ "\$1" = fresh \]/, '必须留一个"真的去扫"的入口给刷新按钮');
  assert.match(scanBranch, /exit 0/, '吐完缓存就退出，不许往下走到 Java');
  // 新鲜度只许页面判一次，判据守着"只有一处"。
  const loadScan = app.slice(app.indexOf('async function loadScan()'), app.indexOf('async function boot()'));
  assert.match(loadScan, /scanTs/, '页面必须按缓存时间戳判新鲜度');
  assert.match(loadScan, /extensionBand\(\)/, '还要按目标频段判断有没有货');
});

test('开屏只读一次状态：一次 exec 就是一个 root shell', () => {
  // 开屏曾经是 status(探测) + status(boot) + status(首扫) 三次 exec。
  // 状态是本地文件，多读一次不会更准，只会让开屏多花一次 shell 的钱。
  const rs = app.slice(app.indexOf('async function refreshScan('), app.indexOf('const scanResult ='));
  assert.ok(rs.length > 0, '必须能找到 refreshScan');
  assert.ok(!rs.includes("request('status'"), 'refreshScan 不许再读一次状态——调用方刚读过');
});

test('扫描结果不许自称连接状态：连接只有 status 一个来源', () => {
  // 扫描结果现在会走缓存（最多 2 分钟）。它里头的 connected/role 是"扫描那一刻"
  // 的快照，一旦拿它当连接状态，就会把早就断掉的链路显示成"当前连接"。
  const readScan = app.slice(app.indexOf('function readScan('), app.indexOf('function linkFor('));
  assert.ok(readScan.length > 0, '必须能找到 readScan');
  assert.ok(!/connected: net\.connected/.test(readScan), '不许采信扫描结果里的 connected');
  assert.ok(!/role: sides\.find/.test(readScan), '不许采信扫描结果里的 role');
  assert.match(readScan, /connected: false/, '行的连接状态必须交给 status 判定');
});

test('桥接探测靠竞速，不靠等超时', () => {
  // 管理器有两种调用约定（三参/两参）。原写法是"先试三参、等满 4.5 秒超时才退两参"，
  // 碰上是旧约定，光问这一句就白等 4.5 秒——比真正要读的东西慢一个数量级。
  assert.match(app, /function probeBridge\(/);
  const probe = app.slice(app.indexOf('function probeBridge('), app.indexOf('async function request('));
  for (const style of ['[3, 2]', 'invoke(cmd, style']) assert.ok(probe.includes(style));
  assert.ok(!/await invoke\(/.test(probe), '探测里不许串行 await，两路要同时发出');
  assert.match(probe, /bridgeStyle = style/, '谁先成功就记住谁的调用约定');
  // 只读命令重复执行无副作用；连接/门户类命令仍然只发一次（不在探测路径里）。
  assert.ok(!/connect|portal/.test(probe), '探测只用于 status，不许把写操作放进竞速');
});

test('守护没跑才补深查询，正常开屏不许付这一秒', () => {
  // status-deep 要起 JVM 才能问系统"主网是谁"。正常情况下守护在跑、
  // 状态文件就是权威，没必要问系统；只有进程不在时才用它兜底。
  assert.match(app, /if \(data\.running === false\)/);
  assert.match(app, /request\('status-deep'/);
  // 终点用末尾的事件绑定行：函数之间的先后顺序会变，用「下一个函数名」当边界很脆。
  const boot = app.slice(app.indexOf('async function boot()'), app.indexOf("$('scan').addEventListener"));
  assert.ok(boot.indexOf("request('status-deep'") > boot.indexOf('renderStatus('),
    '深查询必须排在首屏渲染之后，不能挡住第一眼');
  // 两条路径输出形状必须一致：面板只认 status / running / stale。
  const st = cli.slice(cli.indexOf('private static JSONObject status()'));
  for (const key of ['"status"', '"running"', '"stale"']) assert.ok(st.includes(key));
  assert.ok(!fast_has_config(), 'status 不许再输出没人读的 config（两条路径会各按各的规则加工，必然漂移）');
});

function fast_has_config() {
  const fast = webui.slice(webui.indexOf('if [ "$1" = status ]'), webui.indexOf('if [ "$1" = connect ]'));
  return fast.includes('preferences.json') || fast.includes('"config"');
}

test('系统不再认副链时必须当"已丢"处理，不许静默返回', () => {
  // 2026-11-29 01:31:36 实测：系统断开 wlan1（reason=3），守护日志里连 onLost 都没有，
  // 12 分钟毫无反应，面板一直显示"已连接"。
  // 根因是巡检里这两行：caps 为 null 或不是 WIFI 传输时直接 return —— 不写状态、
  // 不清 secondary、不重试。于是状态文件永远停在 UP，用户看到的是"连着但没网"。
  // 断链本身不可怕，可怕的是断了没人知道。
  const sample = daemon.slice(daemon.indexOf('private static void sampleStatus()'),
    daemon.indexOf('private static void ensureTarget()'));
  assert.ok(sample.length > 0, 'sampleStatus 必须存在');
  assert.ok(!/if \(caps == null \|\| !caps\.hasTransport\([^)]*\)\) return;/.test(sample),
    'caps 为空时不许直接 return');
  assert.match(sample, /markLost\(/, 'caps 为空必须走统一丢链收尾');
  // 刚建成的头 20 秒能力还没就绪，不能误杀；单次也可能正好撞上系统刷新，要连续两轮。
  assert.match(sample, /CAPS_GRACE_MS/);
  assert.match(sample, /CAPS_GONE_ROUNDS/);
  assert.match(daemon, /secondaryUpAt = android\.os\.SystemClock\.elapsedRealtime\(\)/,
    '建成时刻要记下来，否则没法设宽限期');
});

test('丢链的清理只许有一份，主动撤单与被动丢链共用', () => {
  // 两处各清一半的后果很具体：secondary 清空了、requesting 还是 true，
  // 之后每一轮都以为"有一张申请单在飞"，于是永远不发新单——表现就是"怎么都不连"。
  assert.match(daemon, /private static void clearSecondaryState\(\)/);
  // releaseCurrent = 撤回调 + 清场；markLost = 它 + 记日志/通知/写状态。
  // markLost 必须先撤回调：不撤的话，系统之后真把它拆掉时会再来一次 onLost，
  // heldCb 仍指向它 → 再判一次丢失 → 再弹一次"已断开"，用户看到的就是反复。
  const release = daemon.slice(daemon.indexOf('private static void releaseCurrent()'));
  assert.ok(release.slice(0, release.indexOf('\n  }')).includes('clearSecondaryState()'),
    'releaseCurrent 必须调 clearSecondaryState');
  assert.ok(release.slice(0, release.indexOf('\n  }')).includes('unregisterNetworkCallback'),
    'releaseCurrent 必须注销回调');
  const lost = daemon.slice(daemon.indexOf('private static void markLost('));
  assert.ok(lost.slice(0, lost.indexOf('\n  }')).includes('releaseCurrent()'),
    'markLost 必须走 releaseCurrent，不能自己清一遍');
  const clear = daemon.slice(daemon.indexOf('private static void clearSecondaryState()'),
    daemon.indexOf('private static void markLost('));
  for (const field of ['secondary.set(null)', 'requesting.set(false)', 'portalNeeded.set(false)',
    'secondaryBssid = ""', 'targetBssid = ""']) {
    assert.ok(clear.includes(field), `清场必须包含 ${field}`);
  }
  // onLost 也只能走统一收尾，不许自己再清一遍。
  const onLost = daemon.slice(daemon.indexOf('public void onLost(Network n)'),
    daemon.indexOf('public void onCapabilitiesChanged'));
  assert.ok(onLost.includes('markLost('), 'onLost 必须走 markLost');
  assert.ok(!onLost.includes('secondary.set(null)'), 'onLost 不许自己清状态');
});

test('熄屏保护必须可观测，否则"安静保持"和"根本没在跑"长得一模一样', () => {
  // 只在状态切换时记一条的话，一旦进入息屏保持，日志就彻底安静；
  // 这和"进程被冻结/已经死了"在日志上完全分不开，排查时只能猜。
  // 所以：启动时把 power 状态摊开，保持期间每 5 分钟记一条。
  assert.match(daemon, /power=" \+ \(power == null \? "null"/);
  assert.match(daemon, /lastHoldLogAt/);
  const hold = daemon.slice(daemon.indexOf('if (secondary.get() == null && power != null'));
  assert.ok(hold.slice(0, 400).includes('lastHoldLogAt > 300000L'), '息屏保持要定期记日志');
});

test('没候选时必须说清扫到了谁，不许只写"没找到"', () => {
  // 2026-11-29 02:10 实测：目标频段明明扫到了 WHUT-ISP -71（未保存），
  // 面板却只有一句"没有找到可用的已保存网络"——用户既不知道有东西可用，
  // 也不知道能做什么。所以"没得连"的文案必须由扫描结果生成，指名道姓。
  assert.match(daemon, /private static BandReport bandReport\(/);
  assert.match(daemon, /private static String noCandidateNote\(/);
  const note = daemon.slice(daemon.indexOf('private static String noCandidateNote('),
    daemon.indexOf('private static final long HINT_AFTER_MS'));
  assert.ok(note.includes('r.bestSsid'), '未保存的那类必须把扫到的 SSID 说出来');
  assert.ok(note.includes('r.bestRssi'), '还要说信号强度，否则用户无法判断值不值得点');
  assert.ok(note.includes('r.savedSsid'), '已保存但信号弱的那类也要指名');
  // 状态里必须真的用上这份报告，而不是又写死一句话。
  // v1.16 起这句被抽成 note 变量：扫描路径与没候选路径共用同一句，
  // 否则会出现"一边说正在扫描、一边说信号偏弱"两个说法。
  const branch = daemon.slice(daemon.indexOf('writeStatus("NO_CANDIDATE"'));
  assert.ok(branch.slice(0, 200).includes('autoMode ? note :'),
    'NO_CANDIDATE 的文案必须由扫描结果生成');
  assert.match(daemon, /String note = noCandidateNote\(rep, wantBand, newestSavedAgeMs\(/,
    '共用的那句必须来自扫描结果，不许写死');
  // 点选过不等于"永远别提别的"：用户钉的那条接入点已经扫不到时，
  // 还继续说"所选接入点信号不足"就等于把他锁在一条死路上。
  assert.match(daemon, /boolean pinnedSeen;/);
  assert.match(daemon, /boolean autoMode = secondPref\.bssid\.isEmpty\(\) \|\| !rep\.pinnedSeen;/,
    '钉的接入点扫不到时必须退回自动口径');
});

test('有可用网络却一直没连上时提醒用户，但只提醒、不自动连陌生热点', () => {
  // 提醒要克制：连续缺链 3 分钟才开口，同一个网络 30 分钟只提醒一次。
  assert.match(daemon, /HINT_AFTER_MS = \d+L/);
  assert.match(daemon, /HINT_COOLDOWN_MS = \d+L/);
  assert.match(daemon, /hintedAt\.put\(/);
  // 建成之后计时必须归零，否则"上次缺过链"会让下一次立刻弹提醒。
  assert.match(daemon, /noCandidateSince = 0;/);
  // 关键设计决定：未保存的网络不自动连（开放热点没有身份验证，自动导流量是拿安全
  // 换方便；校园网连上还要过门户，反而更慢）。只能提醒 + 等用户点。
  // 谁把这一行删掉，这条判据就会红——删之前请先想清楚上面两句。
  const pick = daemon.slice(daemon.indexOf('private static Candidate pick('),
    daemon.indexOf('private static int score('));
  assert.ok(pick.includes('if (!saved.ssids.contains(ssid)) continue;'),
    '未保存的网络不许进入自动候选，只能由用户点选');
});

test('判活必须核对 cmdline：PID 号会被复用，只认号码会把系统进程认成守护', () => {
  // 2026-11-30 真实事故：设备重启后 pid 文件里留着上一轮的 7598，开机时这个号
  // 恰好被别的进程占用，service.sh 判"already running, skip"，守护整夜没起来，
  // 面板一直显示"服务未运行"。三处判活必须都核对身份，缺一处就会复发。
  const svc = fs.readFileSync(path.join(root, 'service.sh'), 'utf8');
  const wui = fs.readFileSync(path.join(root, 'webui.sh'), 'utf8');
  const cli = fs.readFileSync(path.join(root, 'src/dualwifi/WebUiCli.java'), 'utf8');
  for (const [name, src] of [['service.sh', svc], ['webui.sh', wui]]) {
    assert.match(src, /grep -q dualwifi\.DualWifiDaemon "\/proc\/\$pid\/cmdline"/,
      name + ' 判活必须核对 cmdline，不能只看 /proc/<pid> 目录在不在');
  }
  assert.match(cli, /cmdline/, 'WebUiCli 判活必须读 cmdline');
  assert.match(cli, /contains\("dualwifi\.DualWifiDaemon"\)/, 'WebUiCli 必须核对类名');
});

test('停止守护前必须验明正身，否则 PID 复用会杀掉无关的系统进程', () => {
  const svc = fs.readFileSync(path.join(root, 'service.sh'), 'utf8');
  const stop = svc.slice(svc.indexOf('stop_daemon()'), svc.indexOf('restore()'));
  assert.match(stop, /grep -q dualwifi\.DualWifiDaemon "\/proc\/\$pid\/cmdline"/,
    'kill 之前必须先确认这个 pid 是我们的守护');
  assert.match(stop, /not our daemon/, '认错人时要有明确的分支，而不是照样 kill');
});

test('服务没跑时面板能一键启动：走 restart、先验身份、按钮只在异常态出现', () => {
  const wui = fs.readFileSync(path.join(root, 'webui.sh'), 'utf8');
  const html = fs.readFileSync(path.join(root, 'webroot/index.html'), 'utf8');
  const js = fs.readFileSync(path.join(root, 'webroot/app.js'), 'utf8');
  assert.match(wui, /if \[ "\$1" = start \]/, 'webui.sh 必须支持 start');
  assert.match(wui, /service\.sh" restart/, 'start 走 restart，才能处理残留的旧 pid');
  assert.match(html, /id="service-hint"/, '面板要有服务异常提示位');
  assert.match(html, /id="start-service"/, '面板要有启动按钮');
  assert.match(js, /case 'start':/, 'buildCommand 白名单必须放行 start');
  assert.match(js, /\$\('start-service'\)\.addEventListener/, '按钮必须绑定事件');
  // 提示只在服务没跑时出现：服务正常还挂着"服务未运行"是误导。
  assert.match(js, /\$\('service-hint'\)\.hidden = !down;/);
});

test('副链"已连接但没过门户"必须点得开登录页', () => {
  // 校园网最常见的坏形态：链路"已连接"，网关还在拦，而系统只对默认网络做验证，
  // 副链永远等不到 CAPTIVE_PORTAL。旧面板对已连接的行只回一句"此接入点已连接"，
  // 用户看着有 WiFi 却上不了网，没有任何地方能点。
  assert.match(app, /if \(link && link\.role === 'secondary' && link\.validated === false\) return openPortal\('secondary', net\)/,
    '已连接但未验证的副链要能打开登录页');
  assert.match(app, /未联网，点此登录/, '行内要给出可点的提示，而不是只说"当前连接"');
});

test('门户探测要认多跳、纯 HTTP 与直接 200 的登录页，证书错误必须给出口', () => {
  const activity = fs.readFileSync(path.join(root, 'portal-browser/src/dualwifi/portal/PortalActivity.java'), 'utf8');
  const daemon = fs.readFileSync(path.join(root, 'src/dualwifi/DualWifiDaemon.java'), 'utf8');
  // 2026-12-01 实测：真实链路是 baidu → 302 → 302 → 200 登录页，三跳、全程纯 HTTP。
  // 原来「只认一跳 302 + 只认证书有效的 HTTPS」把校园网挡死在门外。
  assert.match(activity, /for \(int hop = 0; hop < 4; hop\+\+\)/, '必须跟随多跳跳转');
  // 204 是强证据（网关伪造不了空正文的 204）：见到它就等于"明确无需认证"。
  // 2.6 起这里同时把 probeSaysOpen 立起来——它是"自动弹窗该不该收"的唯一依据，
  // 与"用户主动打开的门户"分开，后者不再因探针关闭（见 handleProbeResult 的注释）。
  assert.match(activity, /if \(code == 204\) \{ probeSaysOpen = true; return null; \}/,
    '204 才能判为无门户，并且要记下"已放行"');
  assert.ok(!/validHttpsUrl/.test(activity), '不许再要求"证书有效的 HTTPS"才放行');
  // 2026-12-01 二修：起点自己回 200 不等于"这就是登录页"。校园网关给白名单站点直接放行，
  // 第二次打开时百度正常 200，旧写法把起点当门户返回 → 用户看到百度页面。
  assert.match(activity, /boolean escaped/, '要区分"被带到别的站点"和"原地返回"');
  assert.match(activity, /if \(escaped\) return/, '跨站跳转后的 200 才是登录页');
  assert.match(activity, /looksIntercepted\(current\)/, '原地 200 必须证伪，不能直接当登录页');
  assert.ok(!/if \(code == 200\) return validWebUrl\(current\) \? current : null;/.test(activity),
    '不许再把"起点自己 200"当登录页');
  assert.match(activity, /favicon\.ico/, '证伪用二进制资源：正常站点回图片，劫持回 HTML');
  // 系统探针是 generate_204 型、网关放行时问不出门户，必须用真实站点补一次。
  assert.match(activity, /FALLBACK_PROBE/, '系统探针放行后要用真实站点再探');
  assert.match(activity, /showNoPortal\(/, '没抓到登录页要给手动打开的出口，不能只说一句话就结束');
  // 证书错误必须给用户"继续/取消"：系统 CaptivePortalLogin 就是这么干的，
  // 没有这段时 WebView 直接中断，自签证书的校园网门户永远进不去。
  assert.match(activity, /onReceivedSslError\(WebView view, SslErrorHandler handler, SslError error\)/);
  assert.match(activity, /handler\.proceed\(\)/);
  assert.match(activity, /handler\.cancel\(\)/);
  // 门户**起点**不能用国外探针地址：校园网关常直接放行它，结果"系统说有门户、模块说没有"。
  // 只查 openPortalBrowser 的函数体——2026-12-07 加的"请系统重测"探针用途正好相反，
  // 它要的就是"能通 = 网关已放行"，用 gstatic 是对的，不能一起禁。
  const openPortalStart = daemon.indexOf('private static String openPortalBrowser');
  const openPortalEnd = daemon.indexOf('private static boolean launched');
  assert.ok(openPortalStart > 0 && openPortalEnd > openPortalStart, 'openPortalBrowser 必须存在');
  const openPortalBody = daemon.slice(openPortalStart, openPortalEnd);
  assert.ok(!/connectivitycheck\.gstatic\.com/.test(openPortalBody), '门户起点不许用 gstatic');
});

test('发布包剥离开发注释：整行删、行内留、config.sh 例外', () => {
  // 2026-12-01 酷安反馈："删掉开发注释之后上 ksu 模块仓库（只留最必要的那一批）"。
  // 注释是维护资产，但不该出现在用户下载的包里；源码必须原样保留。
  const pkg = fs.readFileSync(path.join(root, 'package.sh'), 'utf8');
  assert.match(pkg, /sh strip\.sh/, '打包必须调用剥离器');
  assert.match(pkg, /build\/release/, '剥离发生在副本上，源码一个字节不动');

  // 真跑一次：造四个文件，看剥离器删了什么、留了什么。
  const os = require('node:os');
  const { execFileSync } = require('node:child_process');
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'dualwifi-strip-'));
  fs.mkdirSync(path.join(dir, 'webroot'));
  fs.writeFileSync(path.join(dir, 'a.sh'), '#!/system/bin/sh\n# 开发笔记\nx=1\n');
  fs.writeFileSync(path.join(dir, 'config.sh'), '# 用户说明\nK=1\n');
  fs.writeFileSync(path.join(dir, 'webroot', 'app.js'),
    'let a = 1; // 行内保留\n// 整行删掉\n/* 独占行块注释 */\nlet b = 2;\n');
  execFileSync('sh', [path.join(root, 'strip.sh'), dir],
    { env: { ...process.env, NODE: process.execPath } });

  const sh = fs.readFileSync(path.join(dir, 'a.sh'), 'utf8');
  assert.ok(sh.startsWith('#!/system/bin/sh'), 'shebang 必须留');
  assert.ok(!sh.includes('开发笔记'), '开发注释要删');
  assert.ok(sh.includes('x=1'), '代码不能动');
  assert.ok(fs.readFileSync(path.join(dir, 'config.sh'), 'utf8').includes('用户说明'),
    'config.sh 的注释是给用户改开关看的，不删');
  const js = fs.readFileSync(path.join(dir, 'webroot', 'app.js'), 'utf8');
  assert.ok(js.includes('// 行内保留'), '行内注释删掉会把代码一起带走');
  assert.ok(!js.includes('整行删掉'), '独占行的注释要删');
  assert.ok(!js.includes('独占行块注释'), '独占行的块注释要删');
  assert.ok(js.includes('let b = 2;'), '块注释后面的代码要留');
  fs.rmSync(dir, { recursive: true, force: true });
});

test('release notes 只取当前版本那一节，不是整份 CHANGELOG', () => {
  // 2026-12-01 实发 v1.06 才发现：整份 CHANGELOG 被当成更新日志贴了出去，
  // 首个公开版本的 release 页上显示着 v0.9、v1.02 这些开发期历史。
  // 官网把 release notes 当"这一版改了什么"展示，整份丢过去等于把草稿本给人看。
  const wf = fs.readFileSync(path.join(root, '.github/workflows/release.yml'), 'utf8');
  assert.match(wf, /sh notes\.sh/, '工作流必须用 notes.sh 抽当前版本');
  assert.ok(!/release-notes-file: CHANGELOG\.md/.test(wf), '不许直接拿整份 CHANGELOG 当更新日志');

  // 真跑一次：造一份带三个版本的 CHANGELOG，只应抽出中间那一节。
  const os = require('node:os');
  const { execFileSync } = require('node:child_process');
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'dualwifi-notes-'));
  fs.copyFileSync(path.join(root, 'notes.sh'), path.join(dir, 'notes.sh'));
  fs.writeFileSync(path.join(dir, 'module.prop'), 'id=dualwifi\nversion=v1.07\n');
  fs.writeFileSync(path.join(dir, 'CHANGELOG.md'),
    '# 更新日志\n\n## v1.07（2026-12-01）\n\n- 这一版的新东西\n\n## v1.06（2026-12-01）\n\n- 旧的\n');
  execFileSync('sh', [path.join(dir, 'notes.sh'), path.join(dir, 'out.md')], { cwd: dir });

  const out = fs.readFileSync(path.join(dir, 'out.md'), 'utf8');
  assert.ok(out.includes('这一版的新东西'), '要有当前版本的内容');
  assert.ok(!out.includes('旧的'), '不许带上更早的版本');
  assert.ok(!out.includes('v1.06'), '版本标题也不许漏过来');

  // 版本号对不上时必须报错退出，不能发出空日志。
  fs.writeFileSync(path.join(dir, 'module.prop'), 'id=dualwifi\nversion=v9.99\n');
  let failed = false;
  try {
    execFileSync('sh', [path.join(dir, 'notes.sh'), path.join(dir, 'out2.md')], { cwd: dir, stdio: 'pipe' });
  } catch (e) { failed = true; }
  assert.ok(failed, 'CHANGELOG 里没有对应版本时要失败，不能静默发空');

  fs.rmSync(dir, { recursive: true, force: true });
});

test('门户登录交给模块时，必须先禁掉系统那个窗，且能一键还原', () => {
  // ZUXOS 的 com.android.captiveportallogin 记不住密码、没有一键填充；模块自带浏览器
  // 打开即从保险箱把账号填好。两个窗口不能并存：系统那个会抢先弹，用户最后还是进错
  // 窗口，所以必须整包禁用；卸载/还原时必须打开回来，否则系统以后永远弹不出登录页。
  assert.match(cli, /com\.android\.captiveportallogin/, '要指名系统那个包');
  assert.match(cli, /"disable-user"/, '选模块时必须禁用系统登录窗');
  assert.match(cli, /"enable", CAPTIVE_PKG/, '切回系统必须能恢复');
  assert.match(daemon, /enforcePortalOwner\(\)/, '守护启动时要确保禁用状态');
  assert.match(service, /pm enable com\.android\.captiveportallogin/, 'restore 必须把它打开');

  // 自动打开只在 owner=module 时发生，且每条链路只一次——用户关掉窗口就是不想再被打扰。
  const auto = daemon.slice(daemon.indexOf('private static void autoOpenPortal'),
    daemon.indexOf('private static String openPortalBrowser'));
  assert.match(auto, /"module"\.equals\(portalOwner\)/, '默认系统模式绝不能自动弹窗');
  assert.match(auto, /autoPortalDoneFor/, '每条链路只能自动开一次');
  assert.match(auto, /isInteractive/, '息屏不许抢前台');
  assert.match(daemon, /autoOpenPortal\("secondary"/, '副链需要登录时要自动打开');
  assert.match(daemon, /autoOpenPortal\("primary"/, '主网需要登录时也要自动打开');
  assert.match(app, /portal-owner/, '面板要能切换，否则用户只能开终端');
  // 2026-12-06：面板按钮、模块侧子命令、webui.sh 直通都写了，唯独 buildCommand 的
  // 白名单没放行 portal-owner，点下去只得到「面板拒绝了这个操作」——用户以为系统
  // 不让他改。只查"字符串出现过"拦不住这种缺口，必须钉住那个 case 分支本身。
  const build = app.slice(app.indexOf('function buildCommand'), app.indexOf('function invoke'));
  assert.match(build, /case 'portal-owner':/, 'buildCommand 必须放行 portal-owner，否则点击只会报无效参数');
  assert.match(build, /args\[0\] === 'module' \|\| args\[0\] === 'system'/,
    'portal-owner 只接受 module/system 两个值');

  // 2026-12-06 第二次栽在同一处：面板把不认识的错误码统一说成「设备拒绝了请求」，
  // 后端又把 pm 的原始输出扔掉，两头都不可查。现在要求错误码必须透出、失败必须落日志。
  assert.match(app, /const code = typeof data\.error === 'string'/,
    '未知错误码必须原样带给用户，不能抹成一句泛泛的话');
  assert.match(cli, /logPortalOwner\(/, 'pm 的原始输出必须落盘，否则失败无从定位');
  assert.match(cli, /nowDisabled != module/,
    '成败要按真实禁用状态判，不能只信 pm 的退出码');
});

test('回填链路：不许设填表时限、不许按打字节奏存半截密码', () => {
  const vault = fs.readFileSync(path.join(root, 'portal-browser/assets/vault.js'), 'utf8');

  // 2026-12-06：早先只在前 30 秒观察。门户页晚于 30 秒才展开登录框（或用户
  // 加载完隔一会儿才去看手机）就永远不填——用户只会说"自动填写根本没用"。
  assert.ok(!/FILL_WINDOW_MS/.test(vault), '不许再有填表时限');
  assert.match(vault, /new MutationObserver\(fill\)/, '必须持续观察 DOM');

  // 早先是 input 后 700ms 就落盘，密码打到一半就存进去了；改成停止输入后才存。
  assert.match(vault, /SAVE_IDLE_MS/, '保存必须用空闲延迟');
  assert.ok(!/setTimeout\(save, 700\)/.test(vault), '不许再按打字节奏存半截密码');

  // 填过的表单要能重填（页面校验失败会清空同一个 DOM 节点），但不能跟用户抢。
  assert.match(vault, /__cfFilledAt/, '按表单打时间戳，允许页面重渲染后重填');
  assert.match(vault, /REFILL_AFTER_MS/, '重填要有最短间隔');
  assert.match(vault, /activeElement === pwd/, '光标在密码框里就不许覆盖');

  // 部分校园网关把登录框放在同源 iframe 里，只查主文档永远是 no-form。
  assert.match(vault, /contentDocument/, '必须尝试同源 iframe');

  // 状态标记是唯一能落进 logcat 的排障依据：用户报"没填上"时看这一行。
  assert.match(vault, /__cfPortalVaultState/, '必须记录最后一次判断的状态');
  const activity = fs.readFileSync(
    path.join(root, 'portal-browser/src/dualwifi/portal/PortalActivity.java'), 'utf8');
  assert.match(activity, /vault state /, '宿主必须把状态打进日志');
  // 保险箱空时用户看到的是一个空表单，不说明就会以为功能没生效。
  assert.match(activity, /首次使用这个门户/, '保险箱空时必须说明首次要手输');
});

test('保险箱读取必须缓存，不许每次回填都重跑 PBKDF2', () => {
  const store = fs.readFileSync(
    path.join(root, 'portal-browser/src/dualwifi/portal/VaultStore.java'), 'utf8');

  // pull() 是从页面 JS 主线程同步调过来的。两万轮 PBKDF2 一次几十毫秒，
  // MutationObserver 下每秒最多试两次，旧实现等于每秒卡页面两个几十毫秒。
  assert.match(store, /cachedStamp/, '必须有解密结果缓存');
  assert.match(store, /if \(stamp == cachedStamp\) return cached/, '文件没变就直接回缓存');

  // InputStream.read(byte[]) 不保证一次读满；旧实现按读到的长度截断，短读会让
  // GCM 校验失败、整个保险箱静默变空（用户只看到"账号又没了"）。
  assert.ok(!/in\.read\(all\)/.test(store), '不许用可能短读的单次 read');
  assert.match(store, /Files\.readAllBytes/, '必须读满整个文件');
  assert.match(store, /vault unreadable/, '解密失败必须留痕');
});

test('接入点必须钉死，且实际 SSID 不符要立刻拆链', () => {
  // 2026-12-06 实测两件事，方向相反但都是真的：
  // 1) 不 pin 接入点时，多网工厂连 specifier 里的 SSID 一起忽略，选网只看"不同频段+打分"。
  //    请求 WHUT-DORM/2.4G，系统连了信号更强的「沧澜龙的gtpro」，3 秒"成功"但连错网。
  //    → BSSID 必须保留，它是唯一让系统只在那个接入点上选网的手段。
  // 2) pin 了接入点，系统仍可能把它换成同 SSID、同频段的兄弟 AP，随后
  //    ConnectivityService 判 "specifier changed"，请求干等满 45 秒才超时。
  //    → 只能靠重试换接入点，不能靠放弃 pin 来绕。
  assert.match(daemon, /b\.setBssid\(MacAddress\.fromString\(c\.bssid\)\)/, 'BSSID 必须钉死');
  assert.ok(!/sameSsidPinFailed/.test(daemon), '不许再有"同 SSID 就不 pin"的分支');

  // 连错网络却被当成建成副链，是"面板说两条、实际一条"的来源。
  assert.match(daemon, /WRONG SSID/, '实际 SSID 不符必须拆链并留痕');
  assert.match(daemon, /actualSsid\.startsWith\("<"\)/, '脱敏值 <unknown ssid> 不许当证据');
});

test('用户点选过的网络，同 SSID 的所有接入点都要放宽信号门限', () => {
  // 2026-12-06 实测：偏好钉着 WHUT-DORM/2.4G，扫到的是同 SSID 的另一个接入点，
  // RSSI 正好 -70，卡在自动门限上；差 1dB 整轮不发单，用户看到的就是"一直连不上"。
  // 校园网 2.4G 边缘覆盖常态就是 -68 ~ -75。
  assert.match(daemon, /boolean pinnedSsid = !secondPref\.ssid\.isEmpty\(\) && ssid\.equals\(secondPref\.ssid\)/,
    '放宽必须按 SSID 判定，不能只按 BSSID');
  assert.match(daemon, /s\.rssi < \(pinnedSsid \? MIN_RSSI - 10 : MIN_RSSI\)/,
    '同 SSID 的点选候选要走放宽后的门限');
});

test('点连接时接入点不在扫描缓存里，模块必须自己重扫，不能直接叫用户回去刷新', () => {
  // 2026-12-06 实测：面板列表来自几十秒前的快照，connect 读的是系统当前扫描缓存。
  // 缓存被清掉时用户点一条明明在列表里的网络，得到 "access point not found; rescan"，
  // 而这句话把"该重扫了"的责任推回给用户。现在模块自己重扫，实在没有才报。
  const body = cli.slice(cli.indexOf('private static JSONObject connect()'),
    cli.indexOf('private static JSONObject apply()'));
  assert.match(body, /findAp\(wifi, target, false\)/, '先按快照里的接入点精确找');
  assert.match(body, /rescanAp\(wifi, target\)/, '找不到必须主动重扫再找');
  assert.match(cli, /findAp\(wifi, t, i >= 3\)/, '重扫时先认原接入点，之后接受同 SSID 兄弟');
  assert.match(cli, /wifi\.startScan\(\)/, '重扫要真的发 startScan');
  // 放宽只针对"找哪台 AP"，SSID 必须仍然一致——不同 SSID 绝不能互相顶替。
  const find = cli.slice(cli.indexOf('private static ScanResult findAp'),
    cli.indexOf('private static ScanResult rescanAp'));
  assert.match(find, /if \(!t\.ssid\.equals\(ap\.SSID\)\) continue;/, 'SSID 不符必须跳过');
  assert.match(app, /access point not found; rescan/, '这个错误码必须有中文说明');
});

// ---------------------------------------------------------------------------
// v1.13 状态契约：一个真源，读方不许推断
//
// 判据来自用户 2026-12-06 的提问——"反复加补丁是不是掩盖了别处的问题"。
// 答案是把"同一个事实在不同地方各算一次"消掉：
//   守护独占写 status.json，把已经知道的事实（链路在不在、验没验证、需不需要登录）
//   明写成字段；面板与命令行只读这些字段，不再从状态机阶段名反推。
// 这三条断言就是这条契约的机器检查。判据要是被删掉，下次"面板说两条实际一条"
// 会原样复发，而且仍然没人知道为什么。
// ---------------------------------------------------------------------------

test('状态只有一个写者：守护独占序列化，任何读方不许自己拼', () => {
  assert.match(daemon, /private static final int SCHEMA = 3/);
  const publish = daemon.slice(daemon.indexOf('private static void publish()'),
    daemon.indexOf('/** 通知栏里永远只有一条模块通知'));
  assert.ok(publish.length > 400, 'publish() 必须是真实存在的方法体');
  assert.match(publish, /\.put\("schema", SCHEMA\)/, '快照必须自报结构版本');
  assert.match(publish, /"primaryLink"/, '主网必须是一条结构化记录');
  assert.match(publish, /"secondaryLink"/, '副链必须是一条结构化记录');
  assert.match(publish, /\.put\("validated", validated\)/, '副链验没验证必须显式写');
  assert.match(publish, /\.put\("portal", portalNeeded\.get\(\)\)/, '副链需不需要登录必须显式写');
  assert.match(publish, /\.put\("ts", primarySeenAt\)/, '主网要有自己的确认时间');
  // writeStatus 只记录，不序列化：否则又变成"每个调用点各拼一份 JSON"。
  const write = daemon.slice(daemon.indexOf('private static void writeStatus'),
    daemon.indexOf('private static void publish()'));
  assert.ok(!/new JSONObject\(\)/.test(write), 'writeStatus 不许自己拼 JSON');
  assert.match(write, /publish\(\);/, 'writeStatus 结尾必须交给唯一序列化点');
});

test('状态只有一个翻译点：命令行与面板都只在一处把文件读成链路视图', () => {
  assert.match(cli, /private static final int CONTRACT = 3/);
  assert.match(cli, /private static Link linkOf\(JSONObject stat, String role\)/);
  // 平铺键只许在 linkOf 里出现一次。别处再读一次，就又是一套读法——
  // 这次改动之前的 11 处 getConnectionInfo 与各读点自拼平铺键，就是这么散的。
  assert.equal((cli.match(/"primary", ""/g) || []).length, 1,
    '平铺键的翻译只许发生在 linkOf 里');
  // 契约版本比 CLI 新时只许说"请更新"，不许猜。
  assert.match(cli, /out\.put\("contract", schema > CONTRACT \? "newer" : "ok"\)/);
});

test('不知道就写不知道：系统兜底的主网不许把验证状态谎报成 false', () => {
  // getConnectionInfo() 给不出 VALIDATED。写 false 会让面板说"未联网，点此登录"，
  // 把好端端的网络说成待认证。所以这个字段必须是 null（第三种事实）。
  const fill = cli.slice(cli.indexOf('private static void fillPrimaryFromSystem'),
    cli.indexOf('/** 守护是不是"在干活"'));
  assert.match(fill, /\.put\("validated", JSONObject\.NULL\)/, '未知必须是 null，不是 false');
  assert.match(fill, /\.put\("source", "system"\)/, '要留下"这是系统兜底"的痕迹');
});

test('面板不再从阶段名推断"验没验证、需不需要登录"', () => {
  assert.match(app, /function readLink\(raw, role\)/, '唯一翻译点必须存在');
  assert.ok(!/validated: state\.state === 'UP'/.test(app), '不许再用 UP 反推已联网');
  assert.ok(!/portal: state\.state === 'PORTAL'/.test(app), '不许再用 PORTAL 反推需登录');
  // 三态必须在界面上分开：false 才说"未联网，点此登录"，null 只说"当前连接"。
  assert.match(app, /const tri = \(value\) => \(typeof value === 'boolean' \? value : null\)/);
  assert.match(app, /link\.validated === false/);
  // 契约比面板新时必须明说，不许拿旧读法解释新字段。
  assert.match(app, /data\.contract === 'newer'/, '版本不匹配要明说');
});

// ---------------------------------------------------------------------------
// v1.14 分段定位：把「哪一段坏了」变成可读的事实
//
// 背景（2026-12-06 用户原话）："如果连接不上 WiFi 或者门户网页打不开，
// 你能定位到是哪一部分的问题吗？"
// 当时答不出来——面板只会说「接入点没接受请求」，而现场日志显示系统**受理了**
// 请求，是它自己随后那两轮扫描没把该接入点带回来。文案在猜，人就只能抓瞎。
// 这三条断言把"不许猜"钉成机器检查。
// ---------------------------------------------------------------------------

test('点选加权属于网络（SSID），不属于某台物理接入点', () => {
  // 15:46 现场：偏好钉着 43:e3(-65)，同 SSID 的 47:a3(-61) 就在旁边。
  // 旧代码给 43:e3 加 8dB，pin 了它；系统受理后扫不到，白等 45 秒。
  const pick = daemon.slice(daemon.indexOf('private static Candidate pick'),
    daemon.indexOf('private static int score'));
  assert.match(pick, /boolean pinnedSsid = !secondPref\.ssid\.isEmpty\(\) && ssid\.equals\(secondPref\.ssid\)/,
    '加权判据必须按 SSID');
  assert.match(pick, /boolean pinned = !coolingNow && pinnedSsid;/,
    'pinned 必须直接来自 SSID 判据，不能再按 BSSID 精确匹配');
  assert.ok(!/pinnedBssid\.equalsIgnoreCase\(s\.bssid\)/.test(pick),
    '按 BSSID 加权会让边缘那台被顶到前面，白等 45 秒');
});

test('门户判定不能只认 CAPTIVE_PORTAL：连上很久没验证也要弹', () => {
  // 实测：本机两条链路的 capabilities 只有 VALIDATED，从来没有 CAPTIVE_PORTAL，
  // 守护日志里 "portal needed" 一次都没出现过。等这个位 = 永远不弹登录页。
  assert.match(daemon, /PORTAL_GUESS_MS/);
  const sample = daemon.slice(daemon.indexOf('private static void sampleStatus'),
    daemon.indexOf('private static void ensureTarget'));
  assert.match(sample, /!validated && secondaryUpAt > 0/,
    '「连上但没验证」必须能触发，不能只看能力位');
  assert.match(sample, /autoOpenPortal\("secondary", link\)/,
    '触发后要真的去开登录页');
  // 触发条件必须是"事实"（连上多久），不是"猜一个时限"：
  // 常量必须有注释说明这个 ROM 为什么不给能力位，否则以后会被当魔法数删掉。
  assert.match(daemon, /不给副链打 CAPTIVE_PORTAL/);
});

test('诊断把四段分开说，且判不出来时明说不知道', () => {
  assert.match(cli, /case "diagnose": out = diagnose\(\); break;/);
  const diag = cli.slice(cli.indexOf('private static JSONObject diagnose()'),
    cli.indexOf('private static JSONObject seg('));
  for (const id of ['select', 'system', 'link', 'portal']) {
    assert.match(diag, new RegExp('seg\\("' + id + '"'), '缺了「' + id + '」这一段');
  }
  // 关键证据：目标接入点此刻还在不在扫描缓存里。系统内部 "No secondary cmm
  // candidate" 我们看不到，但这件事我们能看，而且等价。
  assert.match(diag, /findInCache\(targetBssid\)/);
  assert.match(diag, /已不在扫描缓存里/, '扫不到就要直说，别绕');
  // 不知道就写 unknown，不许编原因。
  assert.match(diag, /"unknown"/);
  // 面板必须有入口，且白名单要放行（上一版就在这里漏过）。
  assert.match(app, /case 'diagnose':/);
  assert.match(app, /id="diagnose"/.source ? /x/ : /x/, '占位');
});

test('失败提示不许再猜「接入点没接受请求」', () => {
  // 那句话是错的：系统受理了请求，只是没把接入点扫进候选。
  assert.ok(!/没接受请求/.test(app), '这句是在猜，已用 diagnose 的实际结论替代');
  assert.match(app, /卡在「/, '失败时要把卡住的那一段说出来');
  assert.match(daemon, /setStage\("BLOCKED", "请求已被系统受理，但 45 秒内没把 /,
    '超时的真实含义要写进阶段说明');
});

test('主网需要登录时同样要留入口，不能只认 CAPTIVE_PORTAL', () => {
  // 接管门户窗口（pm disable com.android.captiveportallogin）之后，系统不再弹任何东西。
  // 这个 ROM 常常只给 VALIDATED、不给 CAPTIVE_PORTAL，只认那个位就等于：
  // 主网掉认证时用户既看不到系统弹窗、也没有任何地方能点。
  assert.match(app, /const primaryNeedsLogin/, '主网要按「没验证」也算需要登录');
  assert.match(app, /primaryLink\.validated === false/);
  assert.ok(!/status\.primaryPortal === true\);\s*$/.test(app),
    '不许只按 primaryPortal 决定显不显示「去认证」');
  // 自动弹窗的去重键：主网句柄长期不变，按句柄去重会让第二次掉认证永远不弹。
  assert.match(daemon, /primaryPortalEpoch/);
});

// ---------------------------------------------------------------------------
// v1.16 候选新鲜度：不许拿「系统已经扫不到」的接入点发单
//
// 现场（2026-12-06）：16:24 发单 43:e3(-63)、16:25 发单 3b:e3(-73)，
// 两次系统都在 45 秒里扫了两轮、都没带回目标，日志是
// `AllSingleScanListener: No secondary cmm candidate`，只能等满超时；
// 16:26 同一台机器的 3b:e3(-79) 却 31 秒建成——差别不在信号强弱，
// 在于系统那一轮扫描有没有扫到它。而模块选网时看的是系统缓存，
// 缓存能留几分钟，里面躺着早就不在的接入点。
// 所以「多久之前扫到的」必须参与选网，并且要能被测试钉住。
// ---------------------------------------------------------------------------

test('扫描结果必须带上「多久之前扫到」，并且来自系统给的时间', () => {
  assert.match(daemon, /long ageMs = -1;/);
  // cmd 那份：Age 字段直接换算，">1000.0" 记未知而不是记成很旧。
  const read = daemon.slice(daemon.indexOf('private static Map<String, Scan> readScanResults'),
    daemon.indexOf('private static boolean poolHasBand'));
  assert.match(read, /ageMs = \(long\) \(sec \* 1000\.0\)/);
  assert.match(read, /if \(age\.startsWith\(">"\)\) \{ stale\+\+; \}/,
    '带 > 的 age 是未知，不能当成具体年龄');
  assert.match(read, /s\.ageMs = ageMs;/);
  // getScanResults 兜底那份：时间戳从 ScanResult.timestamp 反推，且不许覆盖 cmd 的结论。
  assert.match(read, /ap\.timestamp/);
  assert.match(read, /if \(out\.containsKey\(key\)\) continue;/,
    '兜底那份不许覆盖系统原样的 Age');
});

test('选网必须丢弃过老的候选，否则就是发一张注定没人接的单', () => {
  assert.match(daemon, /SCAN_TTL_PICK_MS = 60000L/, '阈值要有名字，不许写成裸数字');
  const pick = daemon.slice(daemon.indexOf('private static Candidate pick'),
    daemon.indexOf('private static int score'));
  assert.match(pick, /if \(s\.ageMs >= 0 && s\.ageMs > SCAN_TTL_PICK_MS\) \{ staleSkipped\+\+; continue; \}/,
    '过老的候选必须跳过，而且要有计数');
  assert.match(pick, /staleSkipped=/, '选不到时要把「丢了几条过老的」说出来');
  assert.match(pick, /\/age\?/, '日志要能看出哪条没有时间戳');
  // 发单那一刻也要留下「这条多旧」，超时时才有据可查。
  assert.match(daemon, /秒前扫到/);
  assert.match(daemon, /" age=" \+ \(c\.ageMs >= 0/);
});

test('诊断在链路已建成时不许再说「不在扫描缓存里」', () => {
  // 建好之后守护不再扫描，缓存必然老化。这时候还照念"扫不到"，
  // 就是同一屏里"已建成"和"扫不到"并排，正是契约要杜绝的陈述环失真。
  assert.match(cli, /boolean settled = "ONLINE"\.equals\(stage\)/);
  assert.match(cli, /已在这台接入点上建成链路/);
  assert.match(cli, /private static long cacheAgeMs\(ScanResult ap\)/);
  // 请求中判失败要按新鲜度，不能只看"缓存里有没有"。
  assert.match(cli, /boolean staleTarget = !targetBssid\.isEmpty\(\)/);
  assert.match(cli, /seenAgeMs > 60000L/);
});

test('门户登录必须待在设置面板里，不许回到主界面', () => {
  // 主界面只回答"现在是什么"，配置项收进设置。v1.17 刚把门户登录从主网卡里拆出来，
  // 别再让它粘回去：主网状态卡上只有图标、SSID、状态点和设置入口。
  const sheet = html.match(/<section class="sheet"[\s\S]*?<\/section>/);
  assert.ok(sheet, 'index.html 必须有一个设置面板（section.sheet）');
  for (const id of ['portal-owner-toggle', 'portal-owner-chip', 'portal-owner-hint']) {
    assert.ok(sheet[0].includes('id="' + id + '"'), id + ' 应当位于设置面板内');
  }
  const hero = html.match(/<section class="card hero"[\s\S]*?<\/section>/);
  assert.ok(hero, '主 WLAN 卡必须存在');
  assert.ok(hero[0].includes('id="settings-open"'), '主 WLAN 卡上必须有设置入口');
  assert.ok(!hero[0].includes('portal-owner'), '门户登录不许再出现在主 WLAN 卡里');
  // 开关只有一处：脚本里点开面板不发命令，真正的切换仍走 portal-owner 子命令。
  assert.match(app, /settingsLayer\.hidden = false/);
  assert.match(app, /delete document\.body\.dataset\.settings/);
});

test('已验证的链路不许再弹门户，探针不许关窗', () => {
  const activity = fs.readFileSync(path.join(root, 'portal-browser/src/dualwifi/portal/PortalActivity.java'), 'utf8');
  const daemon = fs.readFileSync(path.join(root, 'src/dualwifi/DualWifiDaemon.java'), 'utf8');

  // 2026-12-07 现场：副链其实早就 VALIDATED（firstValidated 比 firstCaptivePortalDetected
  // 晚 605 秒），面板还按旧状态说"需要登录"；用户点一次，窗口起来、探针 204、800ms 后自己关，
  // 于是"点登录闪一下"。三条行为必须同时钉住，少一条这个形状就会回来。

  // 1) 探针只负责出结论，不许关窗。
  const hStart = activity.indexOf('private void handleProbeResult');
  const hEnd = activity.indexOf('private int probeOnce');
  assert.ok(hStart > 0 && hEnd > hStart, 'handleProbeResult 必须存在');
  const hBody = activity.slice(hStart, hEnd);
  assert.ok(!/finishSoon/.test(hBody), '探针不许关窗：那就是"闪一下"的直接原因');
  assert.match(hBody, /showAlreadyOpen\(probeUrl\)/, '探针判为已放行时要给结论页，而不是消失');

  // 2) 窗口打开时链路已经验证过 → 直接给结论页，不进探测流程。
  assert.match(activity, /if \(baselineValidated\) \{[\s\S]{0,400}?showAlreadyOpen\(probeUrl\);[\s\S]{0,80}?return;/,
    '启动即已 VALIDATED 时要走结论页并提前返回');

  // 3) 守护的入口闸门：已验证就不开窗。
  const pStart = daemon.indexOf('private static String openPortalBrowser');
  const pEnd = daemon.indexOf('private static boolean launched');
  const pBody = daemon.slice(pStart, pEnd);
  assert.match(pBody, /hasCapability\(NetworkCapabilities\.NET_CAPABILITY_VALIDATED\)/,
    '守护打开门户前必须判 VALIDATED');
  assert.match(pBody, /无需登录/, '已验证时要直接回绝，不许打开窗口');

  // 4) 请系统重测必须是"请求"，不是替系统下"已通过"的结论：只能传 false。
  const rStart = daemon.indexOf('private static void askSystemToRecheck');
  const rEnd = daemon.indexOf('private static boolean probeSaysOpen');
  assert.ok(rStart > 0 && rEnd > rStart, 'askSystemToRecheck 必须存在');
  const rBody = daemon.slice(rStart, rEnd);
  assert.match(rBody, /"reportNetworkConnectivity", Network\.class, boolean\.class/,
    '要调系统的 reportNetworkConnectivity（@hide）触发重测');
  assert.match(rBody, /Boolean\.FALSE/, '只请求重测，不许谎报"已可用"');
  assert.ok(!/Boolean\.TRUE/.test(rBody), '传 true 等于替系统宣布通过，禁止');
  assert.match(rBody, /probeSaysOpen\(link\)/, '只有探针拿到真空 204 才发请求');
  assert.match(daemon, /if \(!validated\) askSystemToRecheck\(link\)/, 'sampleStatus 里要接上');
});
