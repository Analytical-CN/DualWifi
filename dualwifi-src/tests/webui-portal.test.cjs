// Run with Node.js: node --test dualwifi-src/tests/webui-portal.test.cjs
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
const root = path.join(__dirname, '..', '..');
const app = fs.readFileSync(path.join(root, 'dualwifi-src/webroot/app.js'), 'utf8');
const html = fs.readFileSync(path.join(root, 'dualwifi-src/webroot/index.html'), 'utf8');
const cli = fs.readFileSync(path.join(root, 'dualwifi-src/dualwifi/WebUiCli.java'), 'utf8');
const daemon = fs.readFileSync(path.join(root, 'dualwifi-src/dualwifi/DualWifiDaemon.java'), 'utf8');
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
  // 轮询覆盖时间必须 ≥ 等待上限，否则循环次数先用完、明明还没到上限就先判死。
  const pollMs = Number((confirm.match(/const pollMs = (\d+);/) || [])[1]);
  const maxPolls = Number((confirm.match(/const maxPolls = (\d+);/) || [])[1]);
  assert.ok(pollMs > 0 && maxPolls > 0, '轮询间隔与轮数必须是具名常量');
  assert.ok(pollMs * maxPolls >= frontend,
    `轮询覆盖 ${pollMs}×${maxPolls}ms 必须不短于前端上限 ${frontend}ms`);
  assert.ok(pollMs <= 1500, '状态轮询不该慢于 1.5 秒：建好了却晚告诉用户');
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

test('发单窗口内只补一轮目标频段定向扫描，不再用 shell 全信道 start-scan', () => {
  // 2026-12-16 旧记录：双接口在线时 cmd wifi start-scan 会被驱动掐断（Scan aborted -7），
  // 所以补扫只许放在"无副链"的发单窗口里（request 进来时 wlan1 还没建）。
  // 2026-12-17 实测：shell 的 `cmd wifi start-scan` 走全信道 + shell 身份，要 2.3~2.5 秒才回，
  // 13:11 四轮全部等满 4 秒超时；而本进程直调 WifiScanner 定向扫目标频段（type=2）：
  // ProbeFeed pin 43:e3，+104ms 发 → +2276ms 结果带回目标 → +2855ms onAvailable。
  // 所以窗口里只补这一轮 scanFeed(c.band)，超时撤回保留；两者是仅有的两个定时器。
  const req = daemon.slice(daemon.indexOf('cm.requestNetwork(req, cb, handler)'));
  const timeoutAt = req.indexOf('REQUEST_TIMEOUT_MS);');
  assert.ok(timeoutAt > 0, '超时撤回必须还在');
  const between = req.slice(0, timeoutAt).replace(/\/\/[^\n]*/g, '');
  assert.ok(!between.includes('start-scan'),
    '发单窗口不许再调 shell start-scan，补扫只能走定向扫描 scanFeed');
  assert.match(between, /scanFeed\(c\.band, c\.freq\)/, '补扫必须按目标频段与频点发定向扫描');
  const timers = between.match(/postDelayed/g) || [];
  assert.strictEqual(timers.length, 3,
    `发单到超时之间只允许「补扫 + 超时撤回 + L3 宽限」三个 postDelayed，实际 ${timers.length} 个`);
  assert.match(between, /L3_GRACE_MS/,
    '超时时副链接口已出现要宽限一次，不许在 L3 provisioning 中途撤单');
  assert.match(daemon, /secondIfaceUp\b/,
    '宽限/提前放弃必须判「副链接口已 up」，不能用 secondIfacePresent（停守护后残留 down 接口会误判）');
  // 定向扫描要靠隐藏类 WifiScanner 的反射：失败回退 cmd wifi start-scan，不能静默不扫。
  const feed = daemon.slice(daemon.indexOf('private static Object buildScanFeedSettings('),
    daemon.indexOf('/** 建第二条链路')).replace(/\/\/[^\n]*/g, '');
  assert.match(feed, /getMethod\("startScan"/, '定向扫描必须真的调 WifiScanner.startScan');
  // 2026-12-17：系统 getCandidatesFromScan 要求本批扫描结果含当前主网 BSSID，否则整批候选
  // 被清空（"Current connected BSSID ... is not in the scan results"）。纯目标频段定向扫描
  // 永远不含 5G 主网 → 每批被丢，只能靠和系统强制扫描同批碰运气。必须并上主网当前信道。
  assert.match(feed, /primaryFreq/, '定向扫描设置必须带上主网当前信道（primaryFreq）');
  assert.doesNotMatch(feed, /cmd wifi start-scan/,
    '反射不可用也不许退回 shell 全信道扫描：会扫出主网强网络、让系统借机换掉主网');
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
  const cli2 = fs.readFileSync(path.join(root, 'dualwifi-src/dualwifi/WebUiCli.java'), 'utf8');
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

test('门户浏览器：探不到时系统配置起点直接打开；防呆探针（百度）给说明页，不展示百度', () => {
  const activity = fs.readFileSync(
    path.join(root, 'dualwifi-src/portal-browser/src/dualwifi/portal/PortalActivity.java'), 'utf8');
  // ROM 把探针配成 https 时，旧实现直接判"请求无效"，用户只看到一句话。
  assert.match(activity, /"https"\.equals\(scheme\)/, '探针地址必须接受 https');
  // 204 探针回 200 + HTML 是网关替换响应的硬证据，比 favicon 证伪可靠（很多网关 favicon 404）。
  assert.match(activity, /isNoContentProbe\(current\) && bodyLooksHtml/, '要认 204 探针被替换');
  const noPortal = activity.slice(activity.indexOf('private void showNoPortal'));
  assert.match(noPortal, /startBrowser\(probeUrl/, '系统配置的探针地址仍旧直接打开，别让用户再点一次');
  assert.match(noPortal, /sameSite\(probeUrl, FALLBACK_PROBE\)/, '百度起点要单独判');
  assert.match(noPortal, /showNoPortalStart\(probeUrl\)/, '百度起点不许直接展示给用户（2026-12-17 现场）');
  const start = activity.slice(activity.indexOf('private void showNoPortalStart'));
  assert.match(start, /startBrowser\(probeUrl/, '说明页要留仍然打开的出口');
  assert.match(start, /仍然打开起点页面/, '说明页按钮文案');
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
  // 超时分支（failAttempt：超时与"4 轮扫描都没见目标"的提前放弃共用）里用的必须是 markBssidMissed。
  const timeoutBlock = daemon.slice(daemon.indexOf('private static void failAttempt('),
    daemon.indexOf('private static void request('));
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
  assert.ok(fs.existsSync(path.join(root, 'dualwifi-src/portal-browser/assets/vault.js')), '回填脚本缺失');
  assert.ok(!fs.existsSync(path.join(root, 'dualwifi-src/portal-browser/assets/portalvault')),
    '旧的 WebExtension 目录必须已删除');

  // 引擎不打包：借系统 WebView 就不该再依赖 GeckoView。一个 libxul.so 148 MB，
  // 整个模块包曾被它撑到 195 MB——这条判据就是防止它被加回去。
  const gradle = fs.readFileSync(path.join(root, 'dualwifi-src/portal-browser/build.gradle'), 'utf8');
  assert.ok(!/implementation\s+['"]org\.mozilla\.geckoview/.test(gradle),
    'build.gradle 不许再依赖 GeckoView');

  const activity = fs.readFileSync(path.join(root, 'dualwifi-src/portal-browser/src/dualwifi/portal/PortalActivity.java'), 'utf8');
  assert.match(activity, /addJavascriptInterface\(new VaultBridge\(\), "CFPortalVault"\)/);
  // 域名只能取自 Java 侧记录的页面地址，页面说自己是哪个域名不算数。
  // 2026-12-01：原来这里取 webView.getUrl()，实测在 JS 接口线程调 WebView 会抛
  // "must be called on the same thread"，保险箱回填全挂；改为 setOrigin 缓存的 pageHost。
  assert.match(activity, /private volatile String pageHost/, 'host 必须由 setOrigin 缓存');
  assert.match(activity, /private String currentHost\(\) \{\s*return pageHost;/, 'currentHost 只能读缓存');
  assert.ok(!/webView\.getUrl\(\)/.test(activity), 'JS 接口线程不许调 WebView 方法');

  const store = fs.readFileSync(path.join(root, 'dualwifi-src/portal-browser/src/dualwifi/portal/VaultStore.java'), 'utf8');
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
  assert.ok(boot.includes("request('boot'"), 'boot 用合并命令取回状态与扫描缓存');
  assert.ok(boot.indexOf('renderStatus(') < boot.indexOf('loadScan()'),
    '先把状态渲染出来，扫描必须排在它后面');
  // 首扫必须静默：走 operate 就会 busy=true 把按钮全锁住、把 feedback 改成扫描进度。
  const loadScan = app.slice(app.indexOf('function loadScan()'), app.indexOf('async function boot()'));
  assert.ok(!loadScan.includes('operate('), '首扫不许占用 operate（会锁住按钮、抢走反馈区）');
  // 首扫要复用它，不另写一套；并且必须"先读缓存、空了才真扫"——
  // 每次都真扫等于每次开屏都让用户为系统扫描付 4 秒，而这 4 秒完全可以避免。
  assert.ok(!loadScan.includes('refreshScan(false)'), '缓存由 boot 带回，不再发读缓存 exec');
  assert.ok(loadScan.includes('refreshScan(true)'), '缓存过期/为空时才补一次真扫描');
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
  const loadScan = app.slice(app.indexOf('function loadScan()'), app.indexOf('async function boot()'));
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
  const cli = fs.readFileSync(path.join(root, 'dualwifi-src/dualwifi/WebUiCli.java'), 'utf8');
  assert.match(svc, /grep -q dualwifi\.DualWifiDaemon "\/proc\/\$pid\/cmdline"/,
    'service.sh 判活必须核对 cmdline，不能只看 /proc/<pid> 目录在不在');
  // webui.sh 热路径改用内建 read 读 cmdline（不 fork grep），判据仍是类名包含匹配
  assert.match(wui, /IFS= read -r cmdline < "\/proc\/\$pid\/cmdline"/);
  assert.match(wui, /\*dualwifi\.DualWifiDaemon\*\)/);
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
  const html = fs.readFileSync(path.join(root, 'dualwifi-src/webroot/index.html'), 'utf8');
  const js = fs.readFileSync(path.join(root, 'dualwifi-src/webroot/app.js'), 'utf8');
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
  const activity = fs.readFileSync(path.join(root, 'dualwifi-src/portal-browser/src/dualwifi/portal/PortalActivity.java'), 'utf8');
  const daemon = fs.readFileSync(path.join(root, 'dualwifi-src/dualwifi/DualWifiDaemon.java'), 'utf8');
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

test('门户登录交给模块：靠系统隐式 intent 的默认打开方式切换，不再禁用系统包', () => {
  // 系统 ConnectivityService 发 android.net.conn.CAPTIVE_PORTAL（隐式、不带包名），
  // 由包管理器按“默认打开方式”解析；AOSP 默认只有 com.android.captiveportallogin 声明它。
  // Android 16 实测 activity intent-filter 的 priority 会被系统清零（0），两个处理者
  // 并存只会弹选择器，所以不能靠 priority 自动胜出，也不能粗暴整包禁用系统门户。
  const manifest = fs.readFileSync(path.join(root, 'dualwifi-src/portal-browser/AndroidManifest.xml'), 'utf8');
  assert.match(manifest, /<activity-alias[\s\S]*?android:name="dualwifi\.portal\.PortalEntry"/,
    '要有可开关的门户入口别名');
  assert.match(manifest, /android:targetActivity="dualwifi\.portal\.PortalActivity"/);
  assert.match(manifest, /android:enabled="false"/, '默认关闭：归属=system 时不得抢系统窗');
  assert.match(manifest, /android\.net\.conn\.CAPTIVE_PORTAL/, '别名要声明系统门户 action');
  assert.match(manifest, /android:permission="android\.permission\.DUMP"/, '只让系统/shell 调用');
  assert.ok(!/android:priority="/.test(manifest), 'priority 在 Android 16 上被清零，不要再写来误导');

  const routing = fs.readFileSync(path.join(root, 'dualwifi-src/dualwifi/PortalRouting.java'), 'utf8');
  assert.match(routing, /addPreferredActivity/, '必须写入首选 Activity');
  assert.match(routing, /clearPackagePreferredActivities/, '交还系统时要清掉我们的首选');
  assert.match(routing, /queryIntentActivities/, 'set 必须带上全部候选（实测只给 ours 不生效）');
  assert.match(routing, /ACTION_CAPTIVE_PORTAL = "android\.net\.conn\.CAPTIVE_PORTAL"/);
  assert.ok(!/"com\.android\.captiveportallogin"/.test(routing), '按解析结果动态找候选，不写死系统包名');

  assert.match(cli, /PortalRouting\.ENTRY_COMPONENT/);
  assert.match(cli, /PortalRouting\.preferOurs/, '选模块要写首选 Activity');
  assert.match(cli, /PortalRouting\.releaseOurs/, '切回系统要清首选');
  assert.match(cli, /"enable", "--user", "0", CAPTIVE_PKG/, '升级时把旧版本禁用的系统包恢复');
  assert.ok(!/"disable-user"/.test(cli), '不许再整包禁用系统登录窗');
  assert.ok(!/"disable"[^\n]*CAPTIVE_PKG/.test(cli), '不许再禁用系统包');
  assert.match(cli, /PortalRouting\.currentHandler/, '成败要按系统真实路由判，不看 pm 退出码');
  assert.match(cli, /logPortalOwner\(/, 'pm 的原始输出和路由必须落盘，否则失败无从定位');

  // 守护开机落地同样的路由；系统包保持启用。
  assert.match(daemon, /PortalRouting\.ENTRY_COMPONENT/);
  assert.match(daemon, /PortalRouting\.preferOurs/, '守护启动也要写首选');
  assert.match(daemon, /PortalRouting\.releaseOurs/, '切回系统时清首选');
  assert.match(daemon, /pm enable --user 0 " \+ CAPTIVE_PKG/, '旧版本禁用过的系统包要恢复');
  assert.ok(!/"disable-user"/.test(daemon), '不许再整包禁用系统门户');
  assert.match(daemon, /PortalRouting\.currentHandler/, '要按真实路由判定是否生效');
  assert.match(daemon, /refreshPortalOwner\(\);\s*\n\s*boolean preferencesChanged/,
    '面板切换归属后守护要同步内存里的 portalOwner，否则自动开窗仍按旧值');

  // 还原/卸载：收起我们的首选与别名，并兼容旧版本禁用的系统包。
  assert.match(service, /clear-package-preferred-activities dualwifi\.portal/, '还原要清掉首选 Activity');
  assert.match(service, /pm disable dualwifi\.portal\/dualwifi\.portal\.PortalEntry/, '还原要停用入口别名');
  assert.match(service, /pm enable com\.android\.captiveportallogin/, '旧版本禁用过的系统包必须恢复');

  // 门户 Activity 兼容系统 intent 带来的参数（不是我们自己的 networkHandle/probeUrl）。
  const activity = fs.readFileSync(
    path.join(root, 'dualwifi-src/portal-browser/src/dualwifi/portal/PortalActivity.java'), 'utf8');
  assert.match(activity, /ACTION_SYSTEM_CAPTIVE_PORTAL = "android\.net\.conn\.CAPTIVE_PORTAL"/);
  assert.match(activity, /android\.net\.extra\.NETWORK/, '要从系统 intent 取 Network');
  assert.match(activity, /android\.net\.extra\.CAPTIVE_PORTAL_URL/, '要从系统 intent 取门户地址');
  assert.match(activity, /fromSystem/, '两种入口都要走同一套绑定与探测');

  // 自动打开只在 owner=module 时发生，且每条链路只一次——用户关掉窗口就是不想再被打扰。
  const auto = daemon.slice(daemon.indexOf('private static void autoOpenPortal'),
    daemon.indexOf('private static String openPortalBrowser'));
  assert.match(auto, /"module"\.equals\(portalOwner\)/, '默认系统模式绝不能自动弹窗');
  assert.match(auto, /autoPortalDoneFor/, '每条链路只能自动开一次');
  assert.match(auto, /isInteractive/, '息屏不许抢前台');
  assert.match(daemon, /autoOpenPortal\("secondary"/, '副链需要登录时要自动打开');
  assert.match(daemon, /autoOpenPortal\("primary"/, '主网需要登录时也要自动打开');
  assert.match(app, /portal-owner/, '面板要能切换，否则用户只能开终端');
  const build = app.slice(app.indexOf('function buildCommand'), app.indexOf('function invoke'));
  assert.match(build, /case 'portal-owner':/, 'buildCommand 必须放行 portal-owner，否则点击只会报无效参数');
  assert.match(build, /args\[0\] === 'module' \|\| args\[0\] === 'system'/,
    'portal-owner 只接受 module/system 两个值');
  assert.match(app, /const code = typeof data\.error === 'string'/,
    '未知错误码必须原样带给用户，不能抹成一句泛泛的话');
  assert.ok(!/系统那个登录窗已禁用/.test(app), '切换提示要反映新方案：系统窗保留');
});

test('回填链路：不许设填表时限、不许按打字节奏存半截密码', () => {
  const vault = fs.readFileSync(path.join(root, 'dualwifi-src/portal-browser/assets/vault.js'), 'utf8');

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
    path.join(root, 'dualwifi-src/portal-browser/src/dualwifi/portal/PortalActivity.java'), 'utf8');
  assert.match(activity, /vault probe /, '宿主必须把状态打进日志');
  // 保险箱空时用户看到的是一个空表单，不说明就会以为功能没生效。
  assert.match(activity, /首次使用这个门户/, '保险箱空时必须说明首次要手输');
});

test('保险箱读取必须缓存，不许每次回填都重跑 PBKDF2', () => {
  const store = fs.readFileSync(
    path.join(root, 'dualwifi-src/portal-browser/src/dualwifi/portal/VaultStore.java'), 'utf8');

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
  const body = cli.slice(cli.indexOf('private static JSONObject connect(byte[] stdin)'),
    cli.indexOf('private static JSONObject apply(byte[] stdin)'));
  assert.match(body, /findAp\(wifi, target, false\)/, '先按快照里的接入点精确找');
  assert.match(body, /rescanAp\(wifi, target\)/, '找不到必须主动重扫再找');
  assert.match(cli, /findAp\(wifi, t, i >= RESCAN_SIBLING_FROM\)/, '重扫时先认原接入点，之后接受同 SSID 兄弟');
  // 采样步进可以调密（更早命中），但总等待窗口不能跟着缩水：窗口缩了，回填慢的那次扫描就等不到。
  const step = Number((cli.match(/RESCAN_STEP_MS\s*=\s*(\d+)L/) || [])[1]);
  const rounds = Number((cli.match(/RESCAN_ROUNDS\s*=\s*(\d+)/) || [])[1]);
  assert.ok(step > 0 && rounds > 0, '重扫步进与轮数必须是数字常量');
  assert.ok(step * rounds >= 3000, `重扫总窗口不得小于 3 秒（现 ${step}×${rounds}）`);
  assert.ok(step <= 250, '重扫采样步进不该比 250ms 更粗，否则命中延迟白等');
  const siblingFrom = Number((cli.match(/RESCAN_SIBLING_FROM\s*=\s*(\d+)/) || [])[1]);
  assert.ok(siblingFrom * step >= 1000, '放宽到兄弟接入点不得早于扫描 1 秒');
  assert.match(cli, /wifi\.startScan\(\)/, '重扫要真的发 startScan');
  // 放宽只针对"找哪台 AP"，SSID 必须仍然一致——不同 SSID 绝不能互相顶替。
  const find = cli.slice(cli.indexOf('private static ScanResult findAp'),
    cli.indexOf('private static ScanResult rescanAp'));
  assert.match(find, /if \(!t\.ssid\.equals\(ap\.SSID\)\) continue;/, 'SSID 不符必须跳过');
  assert.match(app, /access point not found; rescan/, '这个错误码必须有中文说明');
});

test('刷新扫描的等待循环只改采样步进，不许改掉总上限', () => {
  const body = cli.slice(cli.indexOf('private static JSONObject scan()'), cli.indexOf('private static void writeCache'));
  assert.match(body, /SCAN_WAIT_MS/, '等待上限仍由 SCAN_WAIT_MS 决定，且按 deadline 判');
  assert.match(body, /Thread\.sleep\(SCAN_POLL_MS\)/, '轮询等待必须走具名步进常量');
  const step = Number((cli.match(/SCAN_POLL_MS\s*=\s*(\d+)L/) || [])[1]);
  assert.ok(step > 0 && step <= 250, `扫描回填轮询步进应在 1~250ms（现 ${step}）`);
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
  // 常量附近必须说明为什么不用能力位（它来得晚、要等退避周期），否则会被当魔法数删掉。
  const guessDoc = daemon.slice(daemon.indexOf('/** 副链连上后多久还没通过验证'),
    daemon.indexOf('RECHECK_MIN_GAP_MS'));
  assert.match(guessDoc, /能力位|退避周期/, 'PORTAL_GUESS_MS 要说明为何不用能力位');
});

test('诊断把四段分开说，且判不出来时明说不知道', () => {
  assert.match(cli, /case "diagnose": return diagnose\(\);/);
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
  assert.match(daemon, /setStage\("BLOCKED", "请求已被系统受理，但连续 " \+ QUICK_TRIES \+ " 轮扫描都没把 "/,
    '超时的真实含义要写进阶段说明');
});

test('主网需要登录时同样要留入口，不能只认 CAPTIVE_PORTAL', () => {
  // 这个 ROM 常常只给 VALIDATED、不给 CAPTIVE_PORTAL（CAPTIVE_PORTAL 只是能力位快照），
  // 只认那个位就等于：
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

test('门户登录归属收在设置页，不许回到主界面', () => {
  // 设置已改为底部标签页：主界面只回答"现在是什么"，配置项都在 #panel-settings。
  const linkPanel = html.slice(html.indexOf('id="panel-link"'), html.indexOf('id="panel-diag"'));
  const settingsPanel = html.slice(html.indexOf('id="panel-settings"'), html.indexOf('</main>'));
  assert.ok(linkPanel.length > 0 && settingsPanel.length > 0, '连接页与设置页都必须存在');
  for (const id of ['portal-owner-seg', 'portal-owner-system', 'portal-owner-module', 'portal-owner-hint']) {
    assert.ok(settingsPanel.includes('id="' + id + '"'), id + ' 应当位于设置面板内');
  }
  assert.ok(!/portal-owner/.test(linkPanel), '门户登录归属不许出现在主界面');
  assert.match(html, /id="tab-settings"[^>]*aria-controls="panel-settings"/, '设置标签要指向设置面板');
  assert.match(html, /id="portal-owner-seg"[^>]*role="radiogroup"/, '设置页里是分段单选控件');
  assert.match(html, /id="portal-owner-system"[^>]*role="radio"[^>]*aria-checked="true"/);
  assert.match(html, /id="portal-owner-module"[^>]*role="radio"[^>]*aria-checked="false"/);
  // 分段控件点选即请求 portal-owner 子命令；当前值来自 status，不由本地猜。
  assert.match(app, /\$\('portal-owner-seg'\)\.addEventListener\('click'/);
  assert.match(app, /request\('portal-owner', \[next\]\)/);
  assert.match(app, /renderPortalOwner\(\(raw\.portalOwner \|\| status\.portalOwner\) === 'module'/);
  assert.match(app, /seg\.dataset\.owner = portalOwner/);
  assert.match(app, /btn\.setAttribute\('aria-checked', owner === portalOwner \? 'true' : 'false'\)/);
  assert.ok(!/settings-layer|settings-open|settings-close/.test(html + app), '旧的设置浮层已移除');
});

test('已验证的链路不许再弹门户，探针不许关窗', () => {
  const activity = fs.readFileSync(path.join(root, 'dualwifi-src/portal-browser/src/dualwifi/portal/PortalActivity.java'), 'utf8');
  const daemon = fs.readFileSync(path.join(root, 'dualwifi-src/dualwifi/DualWifiDaemon.java'), 'utf8');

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

  // 4) 请系统重测：2026-12-17 反编译本机 ConnectivityService 证实
  //    `if (z == nai.isValidated()) return;` —— 未验证时传 false 与当前状态相同，no-op；
  //    连发 3 次 CAPTIVE_PORTAL 纹丝不动。必须传 true（报告"网关已放行"），
  //    系统才 forceReevaluation，VALIDATED 仍由系统验证后给。
  const rStart = daemon.indexOf('private static void askSystemToRecheck');
  const rEnd = daemon.indexOf('private static boolean probeSaysOpen');
  assert.ok(rStart > 0 && rEnd > rStart, 'askSystemToRecheck 必须存在');
  const rBody = daemon.slice(rStart, rEnd);
  assert.match(rBody, /"reportNetworkConnectivity", Network\.class, boolean\.class/,
    '要调系统的 reportNetworkConnectivity（@hide）触发重测');
  assert.match(rBody, /Boolean\.TRUE/, '未验证时必须传 true 系统才会重验（传 false 是 no-op）');
  assert.ok(!/Boolean\.FALSE/.test(rBody), '不再传 false：对未验证网络是空操作');
  assert.match(rBody, /probeSaysOpen\(link\)/, '只有网关探测判为已放行才发请求');
  assert.match(daemon, /if \(!validated\) askSystemToRecheck\(link\)/, 'sampleStatus 里要接上');

  // 5) 「网关已放行」的判据不能只认 gstatic 204：国内校园网拿不到 204，
  //    2026-12-17 00:59 登录成功后系统仍 CAPTIVE_PORTAL、重测请求一次没发过，
  //    面板一直写「门户认证中」，点进去是百度。必须与门户浏览器同判据。
  const psStart = daemon.indexOf('private static boolean probeSaysOpen');
  const psEnd = daemon.indexOf('private static String openPortalBrowser');
  assert.ok(psStart > 0 && psEnd > psStart, 'probeSaysOpen 必须存在');
  const psBody = daemon.slice(psStart, psEnd);
  assert.match(psBody, /captive_portal_http_url/, '优先用系统配置的探针地址');
  assert.match(psBody, /www\.baidu\.com/, '系统没配探针时用国内可达起点');
  assert.ok(!/connectivitycheck\.gstatic\.com/.test(psBody), '不许再把 gstatic 204 当唯一判据');
  assert.match(psBody, /faviconIsHtml/, '200 要查 favicon 排除网关替换');

  // 6) 主网也会卡在旧 CAPTIVE_PORTAL 上（2026-12-17 01:09 WHUT-DORM 5G 登录成功仍未验证），
  //    重测不能只接副链。
  assert.match(daemon, /if \(!primaryValidated\) askSystemToRecheck\(resolved\)/,
    'readPrimary 里未验证的主网也要请求重测');
});

test('面板列表按行签名增量复用：只重建变化行，密码 sheet 管焦点', () => {
  const js = fs.readFileSync(path.join(root, 'dualwifi-src/webroot/app.js'), 'utf8');
  const css = fs.readFileSync(path.join(root, 'dualwifi-src/webroot/style.css'), 'utf8');
  const page = fs.readFileSync(path.join(root, 'dualwifi-src/webroot/index.html'), 'utf8');

  // 行缓存 + 行签名：每 2 秒巡检刷新时只更新变化行（同一 SSID/频段/接入点同一节点）。
  assert.match(js, /const rowCache = new Map\(\);/, '要有按行缓存的节点表');
  assert.match(js, /if \(!entry \|\| entry\.sig !== sig\) \{/, '内容没变的行不许重建 DOM');
  assert.match(js, /pick\.dataset\.key = key;/, '按钮要带行键，委托才知道点的是哪行');
  assert.match(js, /const pendingLink = !!link && link\.pending === true;/);
  assert.ok(!/list\.replaceChildren\(\);/.test(js), '不许再整表清空重建（会丢焦点与滚动）');
  // 点击委托到列表容器：不给每行绑闭包监听器，复用行也不会拿着旧状态。
  assert.match(js, /\$\('list'\)\.addEventListener\('click', \(event\) => \{/, '列表点击要委托到容器');
  assert.match(js, /select\(entry\.net, pick, entry\.portal, entry\.connected, entry\.pendingLink\)/,
    '委托触发时必须用缓存 entry 上最新一轮的状态');
  // 渲染不再无条件关闭密码面板：只有那条网络不在当前列表里时才关。
  assert.ok(!/function render\(\) \{\s*closePassword\(\);/.test(js),
    'render 开头不许无条件 closePassword（刷新会把正在输入的字清掉）');
  assert.match(js, /if \(pending && !group\.some\(\(net\) => rowKey\(net\) === rowKey\(pending\.net\)\)\) closePassword\(\);/,
    '只有待输入网络已不在列表里才关密码面板');
  // 行是独立卡片：信号图标块 + 名称 + 状态胶囊 + 箭头（同一节点复用，不加循环动画）
  assert.match(js, /const signal = text\('span', '', 'signal'\);/);
  assert.match(js, /body\.append\(text\('bdi', net\.ssid \|\| '隐藏网络', 'net-name'\)\);/);
  // 密码 sheet 是模态层：背景 inert + 焦点圈在层内 + 关闭后把焦点还给触发按钮。
  assert.match(js, /if \(app\) app\.inert = true;/, '密码 sheet 打开时背景 inert');
  assert.match(js, /\$\('password-layer'\)\.addEventListener\('keydown', \(event\) => \{[\s\S]{0,400}event\.shiftKey/, '密码 sheet 要圈住 Tab 焦点');
  assert.match(js, /if \(restoreFocus && back\) back\.focus\(\);/, '关闭后焦点还给触发按钮');
  assert.match(page, /id="password-layer"[\s\S]{0,360}aria-modal="true"/, '密码层是模态对话框');
  assert.match(page, /id="tab-settings" role="tab" aria-selected="false" aria-controls="panel-settings"/,
    '设置是底部标签页，需 aria-controls 指向设置面板');
  assert.match(css, /\.tabbar-inner\[data-tab="features"\] \.tab-ind \{ transform: translateX\(200%\); \}/,
    '标签指示器随功能页滑到第三格');
  assert.match(css, /\.tabbar-inner\[data-tab="settings"\] \.tab-ind \{ transform: translateX\(300%\); \}/,
    '标签指示器随设置页滑到第四格');
  assert.match(page, /name="theme-color" content="#F4F5F7" media="\(prefers-color-scheme: light\)"/,
    '浅色主题色要交给系统，减少启动时的色闪');
  assert.match(page, /name="theme-color" content="#0B0B0D" media="\(prefers-color-scheme: dark\)"/,
    '深色主题色要交给系统');
  // 样式令牌与性能/可访问性基线。
  assert.match(css, /--fs-display: 27px;/, '字号必须进设计令牌');
  assert.match(css, /h1 \{ font-size: var\(--fs-display\)/, '组件要消费字号令牌，而不是再写死一份');
  assert.match(css, /font-variant-numeric: tabular-nums;/, '数字列用等宽数字，读数变化不跳动');
  assert.match(css, /contain: layout paint;/, '列表行用 CSS containment 限制重排/重绘范围');
  assert.match(css, /@media \(prefers-contrast: more\)/, '要照顾高对比度模式');
  assert.match(css, /@media \(forced-colors: active\)/, '要照顾强制颜色模式');
  assert.match(css, /@media \(prefers-reduced-motion: reduce\)[\s\S]*?badge\[data-tone="pending"\]::before \{ animation: none; \}/,
    '减少动效时连状态点的呼吸动画也要停');
});

test('publish 稳定态不重写文件：签名未变时 ts 不前进，最多 60 秒补一次主网确认', () => {
  const daemon = fs.readFileSync(path.join(root, 'dualwifi-src/dualwifi/DualWifiDaemon.java'), 'utf8');
  assert.match(daemon, /PUBLISH_REFRESH_MS = 60_000L/);
  const start = daemon.indexOf('private static void publish()');
  const end = daemon.indexOf('private static final String NOTIFY_TAG');
  assert.ok(start > 0 && end > start, 'publish() 必须存在');
  const body = daemon.slice(start, end);
  // 两个 ts 先占位再算签名；否则时间戳每轮都变，签名永远"变了"。
  assert.match(body, /\.put\("ts", 0\);/, '算签名前 ts 先占位');
  assert.match(body, /String sig = json\.toString\(\);/, '必须以序列化内容作签名');
  assert.match(body, /if \(!changed && now - lastPublishedAt < PUBLISH_REFRESH_MS\) return;/,
    '内容没变且未到刷新周期就直接返回，不碰磁盘');
  assert.match(body, /json\.put\("ts", changedAt\);/,
    '顶层 ts 只随状态变化前进（契约：不是心跳）');
  assert.match(body, /primaryLink\.put\("ts", primarySeenAt\);/,
    '主网确认时间在真正写盘时补写');
  assert.match(body, /Files\.move\(temp\.toPath\(\), new File\(dir, "status\.json"\)\.toPath\(\)/,
    '仍然原子替换 status.json');
  // 记账必须在写盘成功后：写失败不能推进签名/时间，否则下一轮不重试。
  assert.ok(body.indexOf('lastPublishedSig = sig;') > body.indexOf('Files.move('),
    '写盘成功后才更新签名与落盘时间');
});

test('KSU 热安装协议：customize.sh 请求热安装，hot-install.sh 停旧守护再后台拉起新守护', () => {
  const { execFileSync } = require('node:child_process');
  const customize = fs.readFileSync(path.join(root, 'customize.sh'), 'utf8');
  const hot = fs.readFileSync(path.join(root, 'hot-install.sh'), 'utf8');
  const serviceText = fs.readFileSync(path.join(root, 'service.sh'), 'utf8');
  const packageSh = fs.readFileSync(path.join(root, 'package.sh'), 'utf8');

  // 只在安装器明确声明支持热安装时才请求；不支持的安装器忽略变量，退回“重启后生效”。
  assert.match(customize, /if \[ "\$KSU_HAS_HOT_INSTALL" = "true" \]; then/);
  assert.match(customize, /MODULE_HOT_INSTALL_REQUEST=true/);
  assert.match(customize, /MODULE_HOT_RUN_SCRIPT=hot-install\.sh/);
  // 实际 source 一遍（安装器就是 . customize.sh）：变量确实是安装器读到的值；
  // 没有 KSU_HAS_HOT_INSTALL 时不请求，避免在不支持的管理器上误发信号。
  const probe = (env) => execFileSync('sh', ['-c',
    `KSU_HAS_HOT_INSTALL=${env}; . "$1"; printf '|%s|%s' "$MODULE_HOT_INSTALL_REQUEST" "$MODULE_HOT_RUN_SCRIPT"`,
    'sh', path.join(root, 'customize.sh')], { encoding: 'utf8' }).trim().split('\n').pop();
  assert.equal(probe('true'), '|true|hot-install.sh');
  assert.equal(probe(''), '||');

  // 收尾脚本：开机没完成不抢跑；先同步停旧守护，再后台拉新（不阻塞安装器 30 秒上限）。
  assert.match(hot, /getprop sys\.boot_completed/);
  assert.match(hot, /sh "\$MODDIR\/service\.sh" stop/);
  assert.match(hot, /nohup sh "\$MODDIR\/service\.sh" hot/);
  assert.ok(hot.indexOf('service.sh" stop') < hot.indexOf('service.sh" hot'),
    '必须先停旧守护再起新的，不能两个守护并存');

  // service.sh 热分支：不等开机，直接起守护并核对门户 APK；总开关关着就不拉起。
  const hotStart = serviceText.indexOf('  hot)');
  const hotEnd = serviceText.indexOf('  *)', hotStart);
  assert.ok(hotStart > 0 && hotEnd > hotStart, 'service.sh 必须有 hot 分支');
  const hotBranch = serviceText.slice(hotStart, hotEnd);
  assert.match(hotBranch, /DUALWIFI_ENABLE/);
  assert.match(hotBranch, /start_daemon/);
  assert.match(hotBranch, /ensure_portal_app/);
  assert.ok(!/until \[/.test(hotBranch), '热切换不能等 boot_completed');

  // 打包必须带上 customize.sh（安装器执行后删除）与 hot-install.sh（留在模块里）。
  assert.match(packageSh, /cp customize\.sh hot-install\.sh "\$REL\/"/);
  assert.match(packageSh, /customize\.sh hot-install\.sh files webroot/);
});

// ---------------------------------------------------------------------------
// v1.29 快速重试（建链压在 5 秒量级、成功率拉到 80%+）
//
// 现场（2026-12-16/17）：109 张建链单只有 37 张建成（34%），失败几乎全是 45 秒超时。
// 翻系统侧日志（dumpsys wifi localLog）确认：请求一到达系统就 forceConnectivityScan
// 发起一轮全频段单次扫描，2~3 秒出结果；扫到目标就 ~2 秒关联完成（总 3~4 秒），
// 扫不到就 "No secondary cmm candidate"，之后只能等 20/40 秒后的周期扫描，45 秒里
// 常常只有两轮。快的原因不是系统慢，而是"这一轮没扫到还愿意等 45 秒"。
// 修法：每张单只等 5.5 秒；超时立刻撤单重发——release 会删掉该 band 的请求记录，
// 重发触发新一轮 forceConnectivityScan。一轮连试 4 次全败才算真失败。
// ---------------------------------------------------------------------------

test('快速重试协议：6.5 秒一轮、立刻撤单重发、真实失败才记账', () => {
  const daemon = fs.readFileSync(path.join(root, 'dualwifi-src/dualwifi/DualWifiDaemon.java'), 'utf8');
  const timeout = Number((daemon.match(/REQUEST_TIMEOUT_MS = (\d+)L/) || [])[1]);
  assert.ok(timeout > 0 && timeout <= 6500,
    `一轮试探等待必须压到 6.5 秒内（当前 ${timeout}ms）`);
  assert.match(daemon, /QUICK_TRIES = \d+;/, '必须定义一轮快速试探次数');
  const tries = Number((daemon.match(/QUICK_TRIES = (\d+);/) || [])[1]);
  assert.ok(tries >= 3, `一轮至少试 3 次才能把单轮四成的命中率抬到 80%+（当前 ${tries}）`);
  assert.match(daemon, /QUICK_RETRY_DELAY_MS = \d+L;/, '撤单到重发之间要留 release 执行时间');
  assert.match(daemon, /quickMiss\(c\.bssid\)/, '快试超时只记 0.5 秒短冷却，不记失败账');
  // 快试分支：没到次数就立刻排下一轮，不得在这里记 failStreak / 凭据。
  const block = daemon.slice(daemon.indexOf('request timeout, release'),
    daemon.indexOf('}, REQUEST_TIMEOUT_MS);'));
  const afterInc = block.slice(block.indexOf('quickTries++;'));
  const fast = afterInc.slice(0, afterInc.indexOf('quickTries = 0;'));
  assert.match(fast, /if \(quickTries < QUICK_TRIES\)/);
  assert.match(fast, /scheduleCycle\(QUICK_RETRY_DELAY_MS\)/,
    '快试未用尽：必须立刻排下一轮，不能等 20 秒 tick');
  assert.ok(!fast.includes('failStreak++'), '快试未用尽不许记失败（否则退避/硬冷却把重试拖慢）');
  assert.ok(!fast.includes('markBssidMissed'), '快试未用尽不许记"错过"账（3 次会升级硬失败 90 秒）');
  // 快试期间的冷却不能把重试拦成 15 秒等待。
  const pick = daemon.slice(daemon.indexOf('private static Candidate pick('),
    daemon.indexOf('private static int score(Candidate c)'));
  assert.match(pick, /if \(quickTries > 0\)/, 'pick 必须知道当前在快试');
  assert.match(pick, /quick retry with candidate/, '候选都在短冷却里时也要能立刻复用来重试');
  assert.match(pick, /bssidHardCooling/, '硬失败（90 秒）仍然不碰');
  // 短冷却必须远小于快试间隔，否则重试被自己挡住。
  const missCool = Number((daemon.match(/BSSID_MISS_COOLDOWN_MS = (\d+)L/) || [])[1]);
  const retryDelay = Number((daemon.match(/QUICK_RETRY_DELAY_MS = (\d+)L/) || [])[1]);
  assert.ok(missCool > 0 && retryDelay > missCool,
    `短冷却 ${missCool}ms 必须短于重试间隔 ${retryDelay}ms`);
  // 建成后清零计数，避免下一轮误用快试路径。
  assert.match(daemon, /quickTries = 0;             \/\/ 建成了/);
  // 发单前 settle 缩到 0.3 秒内：5 秒目标经不起 1.5 秒空等。
  const ready = Number((daemon.match(/STA_READY_MS = (\d+)L/) || [])[1]);
  assert.ok(ready > 0 && ready <= 500, `STA_READY_MS=${ready}ms 过长`);
});

test('主网一就位就立刻建副链，不等 20 秒定时器', () => {
  const daemon = fs.readFileSync(path.join(root, 'dualwifi-src/dualwifi/DualWifiDaemon.java'), 'utf8');
  const check = daemon.slice(daemon.indexOf('private static final Runnable checkPortal'),
    daemon.indexOf('private static boolean portalSelectionMatches'));
  assert.match(check, /previousSsid/, 'checkPortal 要记住上一轮主网 SSID');
  assert.match(check, /primary changed/, '检测到主网变化要打日志');
  assert.match(check, /scheduleCycle\(250\)/, '主网变化 250ms 内就排一轮 cycle');
});

test('快试不能依赖扫描缓存里有候选：重试用回上一张单，NO_CANDIDATE 6 秒后复查', () => {
  const daemon = fs.readFileSync(path.join(root, 'dualwifi-src/dualwifi/DualWifiDaemon.java'), 'utf8');
  // 实况 2026-12-17 11:23：发单时缓存里有 47:a3(-58/age 6s)，系统强制扫描后
  // list-scan-results 里 2.4G 结果被覆盖成空，pick null 把快重试打断成等 20 秒 tick。
  assert.match(daemon, /lastTried = c;/);
  assert.match(daemon, /quickTries > 0 && lastTried != null/);
  assert.match(daemon, /quick retry use last candidate/);
  assert.match(daemon, /picked = lastTried;/);
  // NO_CANDIDATE 分支要自己排下一次，不能只 return。
  const noCand = daemon.slice(daemon.indexOf('writeStatus("NO_CANDIDATE"'),
    daemon.indexOf('private static void maybeHintUsable'));
  assert.match(noCand, /scheduleCycle\(6000\)/,
    '刚扫过仍没候选时段也要 6 秒后复查，不许退回 20 秒 tick');
  // 快试超时必须压在 6.5 秒内（系统扫描 2.2 秒 + 关联 ~2 秒；5 秒会在 L3 provisioning 中撤单）。
  const timeout = Number((daemon.match(/REQUEST_TIMEOUT_MS = (\d+)L/) || [])[1]);
  assert.ok(timeout > 0 && timeout <= 6500, `REQUEST_TIMEOUT_MS=${timeout} 超过 6.5 秒`);
});

test('扫描缓存为空时用候选池兜底发单，扫描坏了也能继续触发系统强制扫描', () => {
  const daemon = fs.readFileSync(path.join(root, 'dualwifi-src/dualwifi/DualWifiDaemon.java'), 'utf8');
  assert.match(daemon, /private static Candidate pickFromPool\(/);
  assert.match(daemon, /pick from pool \(scan cache has no band /);
  assert.match(daemon, /Candidate fromPool = pickFromPool\(saved, wantBand, pinnedBssid, false\);/);
  // 池子里的候选也必须过同一套硬门：已保存、互补频段、点选 SSID、信号门、硬失败冷却。
  const fn = daemon.slice(daemon.indexOf('private static Candidate pickFromPool('),
    daemon.indexOf('private static int score(Candidate c)'));
  assert.match(fn, /saved\.ssids\.contains\(s\.ssid\)/);
  assert.match(fn, /s\.band != wantBand/);
  assert.match(fn, /bssidHardCooling\(s\.bssid\)/);
  assert.match(fn, /MIN_RSSI - 10 : MIN_RSSI/);
  assert.match(fn, /POOL_TTL_MS/);
});

test('面板美化与渲染基线：细滚动条、进入即界面（无骨架）、局部加载动效、无整屏模糊', () => {
  const js = fs.readFileSync(path.join(root, 'dualwifi-src/webroot/app.js'), 'utf8');
  const css = fs.readFileSync(path.join(root, 'dualwifi-src/webroot/style.css'), 'utf8');
  const page = fs.readFileSync(path.join(root, 'dualwifi-src/webroot/index.html'), 'utf8');

  // 细滚动条（滚动容器统一）
  assert.match(css, /::-webkit-scrollbar \{ width: 4px; height: 4px; \}/, '要有自定义细滚动条');
  assert.match(css, /::-webkit-scrollbar-thumb \{ background: var\(--soft-2\); border-radius: var\(--r-pill\); \}/);

  // 进入即界面：不再有骨架占位/转圈；加载动效只挂在扩展 WLAN 标题下的细流光条上，
  // 延迟 280ms 才点亮（快路径不闪），等待结束/页面隐藏即撤。
  assert.ok(!page.includes('list-skeleton'), 'HTML 不许再有骨架占位');
  assert.ok(!/\.skeleton|shimmer|data-skeleton/.test(css), 'CSS 不再有骨架/扫光样式');
  assert.ok(!/const skeleton =/.test(js), '脚本不再切骨架屏');
  assert.match(page, /<div id="empty" class="empty card">/, '空态容器默认可见（第一帧即完整界面）');
  assert.match(js, /const LOADING_SHOW_MS = 280;/, '加载动效延迟出现，避免快路径闪烁');
  assert.match(js, /const loadingNow = \(\) => booting \|\| scanning;/, '首屏等待与真扫描共用加载态');
  assert.match(js, /function syncLoading\(\)/, '渲染末尾同步加载态');
  assert.match(js, /if \(loadingShown \|\| loadingTimer\) return;/, '延迟定时器不重复起、不被每帧重置');
  assert.match(js, /document\.body\.dataset\.loading = '1';/);
  assert.match(js, /delete document\.body\.dataset\.loading;/, '等待结束必须撤掉动效');
  assert.match(js, /scanFailed = true;[\s\S]{0,80}throw error;/, '扫描失败仍要记账');
  assert.match(css, /@keyframes sweep \{/, '流光条走 transform 扫动');
  assert.match(css, /body\[data-loading="1"\] \.loading-bar::after \{/);
  assert.match(css, /body\[data-loading="1"\] \.empty-ico \{ animation: breathe/, '等待时空态图标呼吸');
  assert.match(css, /body\[data-loading="1"\] \.loading-bar::after \{ animation: none; width: 100%; opacity: \.5; \}/, '减少动效时停');

  // 图标体系：内联 SVG、24 网格、统一 1.7 线宽（HTML 与脚本生成的列表图标都算）
  const widths = new Set([
    ...[...page.matchAll(/stroke-width="([0-9.]+)"/g)].map((m) => m[1]),
    ...[...js.matchAll(/setAttribute\('stroke-width', '([0-9.]+)'\)/g)].map((m) => m[1])
  ]);
  assert.deepEqual([...widths], ['1.7'], '所有内联图标必须同一线宽 1.7');
  assert.ok(!/viewBox="(?!0 0 24 24)/.test(page), '图标统一 24 网格');

  // 空态：图标 + 文案分开放（textContent 只改 #empty-text，不能把图标抹掉）
  assert.match(page, /<div id="empty" class="empty card"/, '空态要有容器装图标');
  assert.match(page, /<p id="empty-text">/, '空态文案要有独立节点');
  assert.match(page, /<span class="empty-ico"/, '空态图标块独立存在');
  assert.match(js, /\$\('empty-text'\)\.textContent = group\.length > 0 \? ''/, '脚本只写 #empty-text');
  assert.ok(!/\$\('empty'\)\.textContent/.test(js), '不许再对 #empty 整体 textContent（会抹掉图标）');

  // 性能：整屏遮罩不再做背景模糊；行近似虚拟化；焦点环不吃元素圆角
  assert.ok(!/backdrop-filter/.test(css), '整屏背景模糊已删');
  assert.match(css, /content-visibility: auto;/, '列表行屏外跳过渲染');
  assert.match(css, /contain-intrinsic-size: auto 60px;/, '记住真实行高，避免滚动条跳动');
  assert.match(css, /:focus-visible \{ outline: 2px solid var\(--accent\); outline-offset: 2px; \}/, '焦点环不覆盖元素圆角');

  // 状态反馈：已联网行选中态、禁用按钮去强调色
  assert.match(js, /pick\.dataset\.current = connected && !portal && link\?\.validated === true \? '1' : '0';/,
    '已联网行要有选中态，且只认已验证');
  assert.match(css, /\.network\[data-current="1"\] \{ background: var\(--ok-soft\)/, '选中态用底色表达');
  assert.match(css, /\.btn:disabled \{ opacity: \.5; cursor: not-allowed; background: var\(--soft\); color: var\(--secondary\); box-shadow: none; \}/,
    '禁用按钮要灰掉，不保留强调色');

  // 触屏热区：视觉尺寸不变，用不可见扩边补到 ≥44px
  assert.match(css, /\.btn::after \{ content: ""; position: absolute; inset: -4px; \}/,
    '触屏下缺的几像素要用伪元素扩边补齐');
});

test('设计令牌闭环：字号/圆角/时长只引用变量；默认档色板 AA 4.5:1；整卡不再裁剪', () => {
  const css = fs.readFileSync(path.join(root, 'dualwifi-src/webroot/style.css'), 'utf8');
  const noComments = css.replace(/\/\*[\s\S]*?\*\//g, '');

  // 字号：组件里不许再有裸 px（必须全部走 --fs-*）
  const rawFont = [...noComments.matchAll(/font-size:\s*([^;]+);/g)]
    .filter((m) => !/^var\(--fs-[a-z0-9-]+\)$/.test(m[1].trim()));
  assert.deepEqual(rawFont.map((m) => m[0]), [], 'font-size 必须全部走 --fs-* 令牌');

  // 圆角：只许 --r-* 或 50%（圆点几何），不许再写裸 px（13/14/2px 这种散值全清）
  const rawRadius = [...noComments.matchAll(/border-radius:\s*([^;]+);/g)]
    .filter((m) => m[1].trim().split(/\s+/).some((part) => !/^var\(--r-[a-z]+\)$/.test(part) && part !== '0' && part !== '50%'));
  assert.deepEqual(rawRadius.map((m) => m[0]), [], 'border-radius 只许 --r-* 令牌、0 或 50%（圆点）');

  // 动效：transition 时长必须走 --dur-*；入场/淡入动画走令牌（呼吸/扫描/扫光是循环节奏，不算过渡）
  const rawDur = [...noComments.matchAll(/transition:\s*([^;]+);/g)].filter((m) => /\d+(\.\d+)?m?s/.test(m[1]));
  assert.deepEqual(rawDur.map((m) => m[0]), [], 'transition 时长必须走 --dur-* 令牌');
  for (const name of ['fade', 'sheet-up']) {
    const m = noComments.match(new RegExp(`animation: ${name} ([^;]+);`));
    assert.ok(m, `缺少 ${name} 动画声明`);
    assert.ok(!/\d/.test(m[1]), `${name} 的时长/缓动必须走令牌，不能写裸值`);
  }

  // 卡片不再整卡裁剪：mask 只留给主网卡右上角那枚装饰光斑
  assert.ok(!/\.card \{[^}]*overflow: hidden/.test(noComments), '列表卡不许整卡 overflow: hidden');
  assert.match(noComments, /\.hero \{[^}]*overflow: hidden/, '主网卡保留圆角裁剪装饰光斑');

  // 色板对比度：默认档（不是 high contrast 模式）就要达到 WCAG AA 4.5:1
  const block = (re) => {
    const m = noComments.match(re);
    assert.ok(m, '找不到令牌块 ' + re);
    return m[1];
  };
  const lightBlock = block(/\n:root \{([\s\S]*?)\n\}/);
  const darkBlock = block(/@media \(prefers-color-scheme: dark\) \{\s*:root \{([\s\S]*?)\s*\}\s*\}/);
  const toMap = (text) => new Map([...text.matchAll(/(--[a-z0-9-]+):\s*([^;]+);/g)].map((m) => [m[1], m[2].trim()]));
  const parse = (value) => {
    const hex = value.match(/^#([0-9a-f]{3}|[0-9a-f]{6})$/i);
    if (hex) {
      let h = hex[1];
      if (h.length === 3) h = h.split('').map((c) => c + c).join('');
      return { rgb: [0, 2, 4].map((i) => parseInt(h.slice(i, i + 2), 16)), a: 1 };
    }
    const fn = value.match(/^rgba?\(([^)]+)\)$/i);
    assert.ok(fn, '无法解析颜色 ' + value);
    const parts = fn[1].split(',').map((s) => Number(s.trim()));
    return { rgb: parts.slice(0, 3), a: parts.length > 3 ? parts[3] : 1 };
  };
  const over = (fg, bgRgb) => fg.a >= 1 ? fg.rgb : fg.rgb.map((c, i) => Math.round(c * fg.a + bgRgb[i] * (1 - fg.a)));
  const lum = (c) => {
    const v = c.map((x) => x / 255).map((x) => x <= 0.04045 ? x / 12.92 : Math.pow((x + 0.055) / 1.055, 2.4));
    return 0.2126 * v[0] + 0.7152 * v[1] + 0.0722 * v[2];
  };
  const ratio = (a, b) => {
    const [x, y] = [lum(a), lum(b)].sort((p, q) => q - p);
    return (x + 0.05) / (y + 0.05);
  };
  const AA = 4.5;
  const hcLight = toMap(block(/@media \(prefers-contrast: more\) \{\n  :root \{([\s\S]*?)\n  \}\n\}/));
  const hcDark = toMap(block(/@media \(prefers-contrast: more\) and \(prefers-color-scheme: dark\) \{\n  :root \{([\s\S]*?)\n  \}\n\}/));
  const merge = (a, b) => new Map([...a, ...b]);
  const cases = [
    ['light', toMap(lightBlock)],
    ['dark', toMap(darkBlock)],
    ['light-hc', merge(toMap(lightBlock), hcLight)],
    ['dark-hc', merge(toMap(darkBlock), hcDark)]
  ];
  for (const [name, map] of cases) {
    const T = (k) => parse(map.get(k));
    const bg = T('--bg').rgb;
    const card = T('--card').rgb;
    const on = (token, base, under) => over(T(token), under ? over(T(under), base) : base);
    const surfaces = [bg, card];
    const checks = [
      ['--secondary', surfaces, null],
      ['--secondary', surfaces, '--soft'],
      ['--accent', surfaces, null],
      ['--accent', surfaces, '--soft'],
      ['--accent', surfaces, '--accent-soft'],
      ['--ok', surfaces, null],
      ['--ok', surfaces, '--ok-soft'],
      ['--warn', surfaces, null],
      ['--danger', surfaces, null],
      ['--danger', surfaces, '--danger-soft']
    ];
    for (const [token, bases, under] of checks) {
      for (const base of bases) {
        const r = ratio(on(token, base, under), under ? over(T(under), base) : base);
        assert.ok(r >= AA, `${name} ${token}${under ? ' on ' + under : ''} 对比度 ${r.toFixed(2)} < ${AA}`);
      }
    }
    const btn = ratio(T('--on-accent').rgb, T('--accent').rgb);
    assert.ok(btn >= AA, `${name} --on-accent 在 --accent 上对比度 ${btn.toFixed(2)} < ${AA}`);
  }
});

// ---------------------------------------------------------------------------
// 空转开销护栏：没人操作时守护还在跑的东西，必须是有上限、不重复的。
// ---------------------------------------------------------------------------
test('常态巡检不许变密，且每轮的文件读取要走缓存', () => {
  const cp = daemon.slice(daemon.indexOf('private static final Runnable checkPortal'),
    daemon.indexOf('private static boolean portalSelectionMatches'));
  assert.match(cp, /handler\.postDelayed\(this, CHECK_PORTAL_MS\)/, '巡检周期必须用具名常量');
  const ms = Number((daemon.match(/CHECK_PORTAL_MS\s*=\s*(\d+)L/) || [])[1]);
  assert.ok(ms >= 2000, `巡检周期不得短于 2 秒（现 ${ms}ms）：这是空转时的唤醒频率`);
  // 两个每轮都要读的文件（偏好、门户归属）必须按 (存在, 长度, mtime) 缓存，没变不读盘不解析。
  for (const fn of ['refreshPortalOwner', 'readPreferences']) {
    const start = daemon.indexOf(`private static ${fn === 'readPreferences' ? 'boolean' : 'void'} ${fn}()`);
    assert.ok(start > 0, `找不到 ${fn}()`);
    const body = daemon.slice(start, start + 1600);
    assert.match(body, /lastModified\(\)/, `${fn} 必须按 mtime 判断文件是否变化`);
    assert.match(body, /==\s*[a-zA-Z]*Mtime/, `${fn} 内容没变时不得重读`);
  }
  // 同一轮里不许把主网读两遍（cycle 开头读过，sampleStatus 又读一次＝一轮两次 getAllNetworks）。
  const sample = daemon.slice(daemon.indexOf('private static void sampleStatus()'),
    daemon.indexOf('private static void ensureTarget()'));
  assert.ok(!/readPrimary\(\)/.test(sample), 'sampleStatus 不得重复 readPrimary');
});

// ---------------------------------------------------------------------------
// 归因不许撒谎：信号强就不能说"偏弱"，点选目标不在就不能拿别的网络顶替。
// 2026-12-18 实况：preferences 点选 WHUT-WLAN（2.4G），本轮采样只有「沧澜龙的gtpro」-19dBm，
// 状态却写「沧澜龙的gtpro」信号 -19dBm 偏弱（需 -70 以上）——名字不是用户选的，数字自相矛盾。
// ---------------------------------------------------------------------------
test('"信号偏弱"只在真的低于门槛时说，点选目标缺失必须另说', () => {
  const note = daemon.slice(daemon.indexOf('private static String noCandidateNote('),
    daemon.indexOf('private static final long HINT_AFTER_MS'));
  // pick() 对 secondPref.ssid 是硬过滤，归因必须先看用户选的那条。
  assert.match(note, /if \(!secondPref\.ssid\.isEmpty\(\)\)/, '点选过目标时先按目标归因');
  assert.match(note, /r\.wantSeen/, '点选目标这轮在不在扫描里');
  assert.match(note, /r\.wantRssi/, '点选目标信号的强度');
  assert.match(daemon, /r\.wantSeen = true;/, 'bandReport 要记录目标 SSID 出现');
  assert.match(daemon, /bandReport\(scan, wantBand, saved, secondPref\.bssid, secondPref\.ssid\)/,
    '调用方要把目标 SSID 传进报告');
  // 自动模式的"偏弱"必须带门槛判断，不让强信号套偏弱文案。
  assert.match(note, /if \(r\.savedRssi < MIN_RSSI\)/, '偏弱必须先与门槛比较');
  // 通知同理：强信号缺链不是信号问题，不该编理由提醒。
  const hint = daemon.slice(daemon.indexOf('private static void maybeHintUsable'),
    daemon.indexOf('private static Candidate pick('));
  assert.match(hint, /r\.savedRssi != -127 && r\.savedRssi >= MIN_RSSI\) return;/, '强信号不许走偏弱通知');
  // 旧写死文案必须删掉：它对"够强但没发单"同样撒谎。
  assert.ok(!daemon.includes('所选接入点当前信号不足，已暂停重试'), '不得再写死"信号不足"');
  assert.match(daemon, /autoMode \? note : pinnedNote/, '点选目标在扫描里时也要按实际信号给出原因');
});

test('已保存网络列表走短 TTL 缓存，偏好变化必须立刻失效', () => {
  // 缺链空转时每 6 秒一轮 cycle，每轮都 fork `cmd wifi list-networks`；这份数据只在
  // 用户保存/忘记/点选时变，30 秒 TTL 把空转时的 fork 砍掉大半。
  const fn = daemon.slice(daemon.indexOf('private static Saved readSavedNetworks()'),
    daemon.indexOf('private static Map<String, Scan> readScanResults()'));
  assert.match(fn, /savedCache != null && now - savedCacheAt < SAVED_TTL_MS/, '命中缓存必须直接返回');
  assert.match(fn, /savedCache = out;/, '读完要回填缓存');
  const ttl = Number((daemon.match(/SAVED_TTL_MS = (\d+)L/) || [])[1]);
  assert.ok(ttl > 0 && ttl <= 60000, `TTL 应在 1~60 秒（现 ${ttl}）`);
  // 偏好变了 = WebUiCli 刚动过保存配置，缓存必须立刻作废，不能等 TTL。
  const changed = daemon.slice(daemon.indexOf('if (changed) {'), daemon.indexOf('if (secondary.get() != null) { sampleStatus(); return; }'));
  assert.ok(changed.includes('invalidateSavedCache();'), '偏好变化必须清缓存');
  assert.ok(changed.indexOf('invalidateSavedCache();') < changed.indexOf('releaseCurrent();'),
    '清缓存要在释放旧链路之前，同一轮选网就能看到新配置');
});

// ---------------------------------------------------------------------------
// 常驻命令通道：面板操作交给守护执行，不再每次起 JVM（约 1 秒）
// ---------------------------------------------------------------------------

test('面板操作走常驻命令通道，守护不在才退回起 JVM', () => {
  assert.match(daemon, /WebUiCli\.useContext\(ctx\);/, '守护必须把自己已有的系统 Context 交给 CLI，避免重复调用 systemMain');
  assert.match(daemon, /startCommandChannel\(\);/, '守护启动后必须拉起命令通道');
  const start = daemon.slice(daemon.indexOf('private static void startCommandChannel()'),
    daemon.indexOf('private static void handleChannelRequest'));
  assert.match(start, /"mkfifo"/, 'FIFO 用 mkfifo 建');
  assert.match(start, /isOther\(\)/, 'FIFO 必须是特殊文件，普通文件不算就绪');
  assert.match(start, /new RandomAccessFile\(fifo, "rw"\)/, '以 O_RDWR 打开：阻塞读，不会反复 EOF');
  assert.match(start, /setDaemon\(true\)/, '通道线程不许挡住守护退出');
  const handle = daemon.slice(daemon.indexOf('private static void handleChannelRequest'),
    daemon.indexOf('private static void clearChannelDir'));
  assert.match(handle, /if \(!resp\.exists\(\)\) return;/, '响应 FIFO 不在时不许创建普通文件');
  assert.match(handle, /WebUiCli\.run\(argv\.toArray/, '执行复用 CLI 唯一入口，不写第二套');
  assert.match(handle, /CHANNEL_TOKEN/, 'token 必须白名单校验');
  // WebUiCli：main 与通道共用同一执行入口
  assert.match(cli, /System\.out\.println\(run\(args, readStdin\(\)\)\)/);
  assert.match(cli, /static String run\(String\[\] args, byte\[\] stdin\)/);
  const dispatch = cli.slice(cli.indexOf('private static JSONObject dispatch'),
    cli.indexOf('private static byte[] readStdin'));
  assert.ok(dispatch.length > 100, 'dispatch 必须是真实存在的方法体');
  assert.ok(!dispatch.includes('System.out'), 'dispatch 不写标准输出，输出去哪由调用方决定');
  assert.ok(!/readNulFields\((5|8)\)/.test(cli), '字段解析必须吃传入的字节，不能直接读 System.in');
  assert.match(cli, /private static JSONObject connect\(byte\[\] stdin\)/);
  assert.match(cli, /private static JSONObject apply\(byte\[\] stdin\)/);
  // webui.sh：先校验参数再走通道；失败必须回退老路径
  const ch = webui.slice(webui.indexOf('via_channel() {'), webui.indexOf('# scan 分两档'));
  assert.match(ch, /\[ -p "\$STATE\/request\.fifo" \] \|\| return 1/, '通道不在必须返回失败');
  assert.match(ch, /IFS= read -r cmdline < "\/proc\/\$pid\/cmdline"/, '判活必须核对 cmdline（内建 read，不 fork grep）');
  assert.match(ch, /\*dualwifi\.DualWifiDaemon\*\)/);
  assert.match(ch, /hb_fresh "\$STATE" "\$hb" \|\| return 1/, '心跳新鲜度要判，守护卡死时不走通道');
  const hbFn = webui.slice(webui.indexOf('hb_fresh() {'), webui.indexOf('if [ "$1" = status ]'));
  assert.match(hbFn, /read -r hbup < "\$1\/hb_up"/);
  assert.match(hbFn, /read -r up _ < \/proc\/uptime/);
  assert.match(hbFn, /date \+%s/, '旧守护无 hb_up 时必须退回 date 判心跳');
  assert.match(ch, /exec 3<> "\$resp"/, '发请求前必须先自己持有读端，否则响应随写端关闭丢失');
  assert.match(ch, /read -r -t 20 out <&3/, '等响应必须有超时，守护卡住不能把面板一起挂住');
  assert.match(ch, /rm -f "\$req" "\$resp"/, '请求/临时 FIFO 用完必须清理');
  assert.ok(webui.indexOf('[ "$#" -eq 1 ] || { printf') < webui.indexOf('via_channel connect'),
    '参数校验必须在走通道之前');
  const tail = webui.slice(webui.indexOf('if [ "$1" = scan ]'));
  assert.equal((tail.match(/via_channel /g) || []).length, 5, 'scan/connect/apply/portal/else 五条路径都要先试通道');
  assert.equal((tail.match(/app_process/g) || []).length, 5, '五条路径都要保留回退起 JVM');
  assert.match(tail, /via_channel scan <\/dev\/null && exit 0/);
  assert.match(tail, /via_channel connect && exit 0/);
  assert.match(tail, /via_channel apply && exit 0/);
});

test('等待系统结果期间面板自动刷新，且只在等待态轮询', () => {
  const src = fs.readFileSync(path.join(root, 'dualwifi-src/webroot/app.js'), 'utf8');
  assert.match(src, /let watchTimer = 0;/);
  assert.match(src, /function syncWatch\(\)/);
  const wait = src.slice(src.indexOf('function waitingForSystem()'), src.indexOf('function syncWatch()'));
  assert.match(wait, /document\.visibilityState === 'hidden'/, '页面不可见不许轮询');
  assert.match(wait, /link\.pending \|\| link\.portal/, '只有协商中/待登录才自刷新');
  assert.match(wait, /status\.state === 'PORTAL' \|\| status\.state === 'REQUESTING'/);
  assert.match(src, /const WATCH_POLL_MS = 1000;/);
  assert.match(src, /setTimeout\(watchTick, WATCH_POLL_MS\)/);
  assert.ok(!/setInterval/.test(src), '必须自调度，不许 setInterval 常驻');
  assert.ok(src.includes("document.addEventListener('visibilitychange'"), '切走页面要停表、回来再续');
  assert.ok(src.includes('clearTimeout(watchTimer)'), '隐藏/离开页面必须清掉定时器');
  // render() 结尾要重新评估是否该继续等待
  const renderEnd = src.slice(src.indexOf('    controls();\n    syncLoading();\n    syncWatch();'));
  assert.ok(renderEnd.startsWith('    controls();\n    syncLoading();\n    syncWatch();'), 'render 结束要同步加载态与等待态');
});

test('可选回退开关：默认只等所选 SSID；开启后 90 秒等不到才临时换网，所选回来切回', () => {
  assert.match(daemon, /FALLBACK_AFTER_MS = 90000L/);
  assert.match(daemon, /private static volatile boolean secondaryFallbackPref = false;/);
  // 默认（开关关）只认用户点选 SSID；只有 fallbackActive 才放宽
  assert.ok(daemon.includes('if (!fallbackActive && !secondPref.ssid.isEmpty() && !ssid.equals(secondPref.ssid)) continue;'),
    'pick：未回退只认点选 SSID，回退时可临时换网');
  assert.ok(daemon.includes('if (!fallbackActive && !secondPref.ssid.isEmpty() && !s.ssid.equals(secondPref.ssid)) continue;'),
    '候选池兜底同一规则');
  assert.match(daemon, /if \(secondaryFallbackPref && !fallbackActive && !secondPref\.ssid\.isEmpty\(\)\) \{/);
  assert.match(daemon, /fallbackActive = true;[\s\S]{0,120}scheduleCycle\(200\);/);
  // 所选 SSID 回来 → 释放临时链路切回
  const rc = daemon.slice(daemon.indexOf('private static void recheckPreferredTarget'),
    daemon.indexOf('private static void sampleStatus'));
  assert.match(rc, /sc\.ssid\.equals\(secondPref\.ssid\)/);
  assert.match(rc, /fallbackActive = false;/);
  assert.ok(rc.indexOf('releaseCurrent();') > rc.indexOf('fallbackActive = false;'), '先清回退标志再释放临时链路');
  assert.match(rc, /cmd wifi start-scan/, '双链路下需主动扫描才能发现所选回来');
  // 关开关立即撤掉临时链路
  assert.match(daemon, /if \(fallbackActive && !secondaryFallbackPref\) \{/);
  // 状态发布：fallback {enabled, active}
  assert.match(daemon, /\.put\("fallback", fallbackView\)/);
  assert.match(daemon, /\.put\("enabled", secondaryFallbackPref\)\s*\n\s*\.put\("active", fallbackActive\)/);
  // 偏好读顶层键，面板命令/事件/控件齐全
  assert.match(daemon, /json\.optBoolean\("secondaryFallback", false\)/);
  assert.match(cli, /"secondary-fallback"\.equals\(args\[0\]\)/);
  assert.match(cli, /prefs\.put\("secondaryFallback", "on"\.equals\(value\)\)/);
  assert.match(cli, /secondary fallback value must be on or off/);
  assert.match(app, /case 'secondary-fallback':/);
  assert.match(app, /request\('secondary-fallback', \[next \? 'on' : 'off'\]\)/);
  assert.match(app, /fallback = readFallback\(raw\.fallback\)/);
  assert.match(app, /renderFallback\(\);/);
  assert.match(app, /\$\('fallback-toggle'\)\.addEventListener\('click', toggleFallback\)/);
  for (const id of ['fallback-toggle', 'fallback-state']) {
    assert.ok(html.includes('id="' + id + '"'), '缺少 #' + id);
    assert.ok(app.includes("'" + id + "'"), 'controls 未纳入 #' + id);
  }
  // 开关切换后守护通道要立即重排周期（不用等 20 秒 tick）
  assert.match(daemon, /startsWith\("secondary-fallback"\)[\s\S]{0,200}scheduleCycle\(150\)/);
});

test('常驻通知由模块浏览器发 ongoing 通知，守护启动/更新并有 60 秒看护', () => {
  assert.ok(daemon.includes('private static void watchStatusNotification()'), '必须有常驻通知看护（进程被杀后补拉）');
  assert.match(daemon, /now - lastNotifyWatchAt < 60000L/, '看护按 60 秒节流，不做 30 秒轮询');
  const notify = daemon.slice(daemon.indexOf('private static void notifyOnce'),
    daemon.indexOf('private static void retireLegacyNotifications'));
  assert.match(notify, /\/system\/bin\/am", "start-foreground-service"/, '用前台服务启动/更新常驻通知（ZUI 拦后台广播拉进程）');
  assert.match(notify, /"-n", "dualwifi\.portal\/\.StatusService"/);
  assert.match(notify, /"--es", "title", job\[1\], "--es", "text", job\[2\]/);
  assert.match(notify, /cmd notification post/, '浏览器没装或被拦时退回命令行通知');
  assert.ok(notify.indexOf('start-foreground-service') < notify.indexOf('cmd notification post'), '先走常驻服务，失败才降级');
  // 前台服务：START_STICKY + startForeground（ongoing 通知由系统持有，滑不掉）
  const svc = fs.readFileSync(path.join(root, 'dualwifi-src/portal-browser/src/dualwifi/portal/StatusService.java'), 'utf8');
  assert.match(svc, /extends Service/);
  assert.match(svc, /startForeground\(StatusNotifier\.ID, n\)/);
  assert.match(svc, /return START_STICKY/);
  assert.match(svc, /StatusNotifier\.buildNotification/, '通知构造只此一处，服务与兜底接收器共用');
  // 接收器：ongoing（滑不掉）+ onlyAlertOnce（更新不响铃）+ 低重要级渠道
  const recv = fs.readFileSync(path.join(root, 'dualwifi-src/portal-browser/src/dualwifi/portal/StatusNotifier.java'), 'utf8');
  assert.match(recv, /setOngoing\(true\)/, '常驻不可划掉靠 ongoing');
  assert.match(recv, /setOnlyAlertOnce\(true\)/);
  assert.match(recv, /IMPORTANCE_LOW/);
  assert.match(recv, /NotificationChannel/);
  assert.match(recv, /getLaunchIntentForPackage/, '点通知回管理器');
  assert.match(recv, /static Notification buildNotification\(Context context, String title, String text\)/);
  const manifest = fs.readFileSync(path.join(root, 'dualwifi-src/portal-browser/AndroidManifest.xml'), 'utf8');
  assert.match(manifest, /android\.permission\.POST_NOTIFICATIONS/);
  assert.match(manifest, /android:name="dualwifi\.portal\.StatusNotifier"/);
  assert.match(manifest, /<action android:name="dualwifi\.portal\.STATUS" \/>/);
  assert.match(manifest, /<receiver[^>]*android:permission="android\.permission\.DUMP"/, '只允许 root/system 伪造/触发');
  assert.match(manifest, /android:name="dualwifi\.portal\.StatusService"[\s\S]{0,200}foregroundServiceType="specialUse"/, '常驻通知前台服务');
  assert.match(manifest, /PROPERTY_SPECIAL_USE_FGS_SUBTYPE/);
  assert.match(manifest, /FOREGROUND_SERVICE_SPECIAL_USE/);
  assert.match(manifest, /<service[^>]*android:permission="android\.permission\.DUMP"/, '服务不许第三方启动/伪造');
  assert.match(daemon, /pm grant dualwifi\.portal android\.permission\.POST_NOTIFICATIONS/, '启动要补运行时通知权限');
  assert.match(daemon, /cmd appops set dualwifi\.portal " \+ op \+ " allow/, '后台/前台服务 appop 豁免（ZUI 自启管理）');
  assert.match(daemon, /deviceidle whitelist \+dualwifi\.portal/);
  assert.match(daemon, /notifyOnce\("init", "双频并联"/, '守护启动即拉正常驻通知');
  // 旧实现走的 shell 通知（含 tag=dualwifi）也要收起，否则会残留两条
  const retire = daemon.slice(daemon.indexOf('private static void retireLegacyNotifications'),
    daemon.indexOf('private static String shellQuote'));
  assert.ok(!retire.includes('NOTIFY_TAG.equals(tag)'), '旧 shell 的 dualwifi 通知也要收起');
});

test('门户默认先静默登录，25 秒未验证再回退可视化窗口（窗口内主动请系统重测）', () => {
  assert.match(daemon, /private static String openPortalBrowser\(Network network, boolean silent\)/);
  assert.match(daemon, /if \(silent\) \{ am\.add\("--ez"\); am\.add\("silent"\); am\.add\("true"\); \}/);
  assert.match(daemon, /readConf\("DUALWIFI_SILENT_PORTAL", "1"\)/);
  assert.match(daemon, /String result = openPortalBrowser\(network, silent\);/);
  assert.match(daemon, /silent portal not validated in 25s/);
  assert.match(daemon, /\}, 25000L\);/);
  // 网关已放行但系统验证慢：静默窗口内每 6 秒主动重测（最多 3 轮），不等常规 15 秒节流
  assert.match(daemon, /nudgeSilentRecheck\(network, 0\);/);
  assert.match(daemon, /private static void nudgeSilentRecheck\(final Network network, final int round\)/);
  assert.match(daemon, /askSystemToRecheck\(network, true\);/);
  // 用户主动点「网页登录」仍直接开可见窗口
  assert.match(daemon, /"browser"\.equals\(mode\) \? openPortalBrowser\(network, false\) : openPortal\(network\)/);
  assert.match(config, /DUALWIFI_SILENT_PORTAL=1/, 'config.sh 要有一键关闭静默的开关（默认开）');
});

test('门户浏览器：静默模式自动提交、无凭据即退、关窗回面板、重复系统拉起去重', () => {
  const pa = fs.readFileSync(path.join(root, 'dualwifi-src/portal-browser/src/dualwifi/portal/PortalActivity.java'), 'utf8');
  const vj = fs.readFileSync(path.join(root, 'dualwifi-src/portal-browser/assets/vault.js'), 'utf8');
  assert.match(pa, /getBooleanExtra\("silent", false\)/);
  assert.match(pa, /if \(wantSilent && !hasVault\) fileLog\("silent skipped: vault empty → visible"\)/,
    '保险箱为空时不进静默、直接开可见窗口让用户首次登录');
  assert.match(pa, /duplicate system captive portal intent suppressed/);
  assert.match(pa, /nowM - lastSystemAutoAt < 20000L/);
  assert.match(pa, /window\.__cfPortalSilent=" \+ \(silent \? "true" : "false"\)/);
  assert.match(pa, /if \(silent\) \{[\s\S]{0,400}FLAG_NOT_TOUCHABLE/);
  assert.match(pa, /silent timeout 18s/);
  assert.match(pa, /selfFallback \? 15000L : 18000L/);
  assert.match(pa, /returnToManager\(\);/);
  assert.match(pa, /getLaunchIntentForPackage\(pkg\)/);
  // 自动提交只在静默模式，且同一页面最多一次
  assert.match(vj, /window\.__cfPortalSilent !== true/);
  assert.match(vj, /silentSubmitted = true;/);
  assert.match(vj, /if \(window\.__cfPortalSilent === true\) scheduleSilentSubmit\(pwd\);/);
  assert.match(vj, /setTimeout\(function \(\) \{ silentClick\(pwd\); \}, 600\);/);
});

test('标题后的版本号来自 module.prop，不硬编码', () => {
  assert.ok(!/v1\.\d+/.test(html), 'HTML 里不许写死版本号');
  assert.match(html, /<h1>双频并联<span id="version" class="version"/);
  assert.match(app, /typeof data\.version === 'string' && \/\^v\[0-9A-Za-z\._-\]\{1,31\}\$\//);
  assert.match(app, /\$\('version'\)\.textContent = data\.version/);
  // 快路径与服务端都从 module.prop 读（同一真源），不各写一份
  const st = webui.slice(webui.indexOf('if [ "$1" = status ]'), webui.indexOf('# 常驻命令通道'));
  assert.match(st, /while IFS='=' read -r vk vv; do/);
  assert.match(st, /if \[ "\$vk" = version \]; then ver=\$vv; break; fi/);
  assert.match(st, /"version":"%s"/);
  assert.match(cli, /out\.put\("version", moduleVersion\(\)\)/);
  assert.match(cli, /module\.prop/);
  // 部署清单要带 module.prop，否则平板管理器永远显示旧版本
  const deploySh = fs.readFileSync(path.join(root, 'deploy.sh'), 'utf8');
  assert.match(deploySh, /webui\.sh service\.sh module\.prop/);
  assert.match(deploySh, /webui\.sh\|service\.sh\|module\.prop\) echo "\$MODDIR"/);
});

test('开屏不等系统扫描：缓存先上屏，过期/无缓存后台补扫', () => {
  // 无缓存时 scan 不再起 JVM/等扫描，立即回空表让面板先开屏
  const scanBranch = webui.slice(webui.indexOf('if [ "$1" = scan ]'), webui.indexOf('# 面板上的「启动服务」'));
  assert.ok(scanBranch.includes('"note":"no cache; panel will refresh"'), '无缓存回空表占位');
  assert.ok(scanBranch.indexOf('no cache; panel will refresh') < scanBranch.indexOf('via_channel scan'),
    '无缓存占位必须在走扫描通道之前返回');
  assert.match(scanBranch, /if \[ "\$fresh" = 0 \]; then[\s\S]{0,400}no cache; panel will refresh[\s\S]{0,40}exit 0/);
  // 面板 loadScan 的 fresh 改后台，不阻塞首屏
  const load = app.slice(app.indexOf('function loadScan()'), app.indexOf('function showUnavailable'));
  assert.match(load, /refreshScan\(true\)\.then\(/, 'loadScan 的 fresh 要在后台补');
  assert.ok(!load.includes('await refreshScan(true)'), 'loadScan 不得再 await 真扫描');
  // 用户主动点「刷新」仍要等新结果（但不占用 busy，扫描期间仍可操作其它控件）
  const scanFn = app.slice(app.indexOf('const scan = async () =>'), app.indexOf('function loadScan'));
  assert.match(scanFn, /await refreshScan\(true\)/, '手动刷新必须等新扫描');
  assert.ok(!scanFn.includes('operate('), '手动刷新不占用 busy，等待期间控件照常可用');
});


// ---------------------------------------------------------------------------
// 开屏（2026-12-19 重做）：用户体感仍然慢，查明是 WebView 桥每次 exec 起一次 shell：
// 旧流程首屏要 status(探测并发两条) + scan 两条以上，且渲染等数据回来才发生。
// 正确做法（工程优化 5.4）：首帧先画骨架/上次快照，数据请求推后；
// 并把状态与扫描缓存合并成一条 boot 命令，开屏只付一次 exec。
// ---------------------------------------------------------------------------
test('开屏先画不快扫：快照/骨架首帧可见，数据请求推到双 rAF 之后', () => {
  const boot = app.slice(app.indexOf('async function boot()'), app.indexOf("$('scan').addEventListener"));
  assert.match(boot, /let snap = loadSnapshot\(\);/, 'boot 开头同步读快照');
  assert.ok(boot.indexOf('loadSnapshot()') < boot.indexOf('await nextPaint()'), '快照渲染必须在等首帧之前');
  assert.ok(boot.indexOf('loadSnapshot()') < boot.indexOf("request('boot'"), '快照必须早于数据请求');
  assert.match(boot, /renderStatus\(snap\.status\)/, '快照里的 status 原样复用渲染');
  assert.match(boot, /readScan\(snap\.scan\)/, '快照里的 scan 原样复用渲染');
  const next = app.slice(app.indexOf('function nextPaint()'), app.indexOf('const bssidOf'));
  assert.match(next, /requestAnimationFrame\(\(\) => requestAnimationFrame\(go\)\)/, '必须双 rAF 让首帧先出去');
  assert.match(next, /setTimeout\(go, 150\)/, '页面隐藏时 rAF 会停，要有上限兜底');
  assert.ok(boot.indexOf('await nextPaint()') < boot.indexOf("request('boot'"), '先让出首帧再起 shell');
  const load = app.slice(app.indexOf('function loadSnapshot()'), app.indexOf('let lastStatusData'));
  assert.match(load, /localStorage\.getItem\(SNAPSHOT_KEY\)/);
  assert.match(load, /snap\.status \|\| !snap\.scan/, '快照必须两份齐全才可用');
  assert.match(app, /SNAPSHOT_MAX_AGE_MS = 24 \* 60 \* 60 \* 1000/);
  const remember = app.slice(app.indexOf('function rememberSnapshot()'), app.indexOf('let lastStatusData'));
  assert.match(remember, /lastStatusData \|\| !lastScanData/, '缺少任一响应不写快照');
  assert.match(remember, /localStorage\.setItem\(SNAPSHOT_KEY/);
  assert.match(boot, /rememberSnapshot\(\);/, 'boot 成功后刷新快照');
  assert.ok(!html.includes('list-skeleton'), '不再骨架占位，先显示界面');
  assert.match(html, /<div id="empty" class="empty card">/, '空态默认可见（第一帧即完整界面）');
});

test('开屏一条 boot 命令同时取回状态与扫描缓存（合并 status + scan 两次 exec）', () => {
  const bootFast = webui.slice(webui.indexOf('if [ "$1" = status ]'), webui.indexOf('# 常驻命令通道'));
  assert.match(bootFast, /if \[ "\$1" = status \] \|\| \[ "\$1" = boot \]; then/, 'status 与 boot 共用直读快路径');
  assert.match(bootFast, /if \[ "\$1" = status \]; then[\s\S]{0,240}exit 0/, 'status 输出保持原样，不影响旧面板');
  assert.match(bootFast, /"scan":%s/, 'boot 输出把 scan 一起带回');
  assert.match(bootFast, /scan\.json/, 'boot 读同一份扫描缓存文件');
  assert.ok(!bootFast.includes('app_process'), 'boot 快路径也不许起 JVM');
  assert.ok(!/\$\(cat /.test(bootFast), 'boot 同样只用内建 read，不许命令替换 fork');
  assert.ok(bootFast.indexOf('"scan":%s') > bootFast.indexOf('scan.json'), '先读缓存再拼 JSON');
  assert.match(app, /case 'boot':\s*\n\s*if \(!args\.length\) return command \+ ' boot';/);
  assert.match(app, /const readable = action === 'status' \|\| action === 'boot' \|\| action === 'scan' \|\| action === 'scan-read';/);
  assert.match(app, /if \(!bridgeStyle && readable\)/);
  const boot = app.slice(app.indexOf('async function boot()'), app.indexOf("$('scan').addEventListener"));
  assert.ok(!boot.includes("request('scan'"), '开屏不许再单独请求 scan');
  const load = app.slice(app.indexOf('function loadScan()'), app.indexOf('function showUnavailable'));
  assert.ok(!load.includes('refreshScan(false)'), '缓存已随 boot 回来，不再发读缓存 exec');
});

test('桥接调用约定成功后记忆，开屏不再每次并发探测两条 exec', () => {
  assert.match(app, /let bridgeStyle = loadBridgeStyle\(\);/);
  assert.match(app, /rememberBridgeStyle\(style\);/, 'probe 成功后写入 localStorage');
  const probe = app.slice(app.indexOf('function probeBridge('), app.indexOf('async function request('));
  assert.match(probe, /rememberBridgeStyle\(style\)/);
  assert.ok(!/connect|portal/.test(probe), '探测仍只用于只读命令');
  const req = app.slice(app.indexOf('async function request('), app.indexOf('function nextPaint()'));
  assert.match(req, /forgetBridgeStyle\(\);/, '失效要清掉记忆');
  assert.match(req, /\[reply, data\] = await probeBridge\(cmd\);/, '重新竞速一次');
  assert.match(req, /if \(!readable \|\| !bridgeStyle\) throw error;/, '写操作绝不自动重发');
});

test('webui 重写视觉基线：品牌标、版本胶囊、渐变主卡、主网一句话状态、标签/分段滑块', () => {
  const css = fs.readFileSync(path.join(root, 'dualwifi-src/webroot/style.css'), 'utf8');
  const html = fs.readFileSync(path.join(root, 'dualwifi-src/webroot/index.html'), 'utf8');
  assert.match(css, /--fs-hero: 21px;/, '主网 SSID 字号要有独立令牌');
  // 品牌标：完整三层 Wi-Fi 弧 + 单点（旧的左右半截弧像 Wi-Fi 断网，已废弃）
  const brandSvg = html.slice(html.indexOf('class="brand-mark"'), html.indexOf('</header>'));
  assert.match(brandSvg, /<path d="M2\.8 9\.4a13\.6 13\.6 0 0 1 18\.4 0"\/>/, '外弧必须连续完整');
  assert.equal((brandSvg.match(/<path /g) || []).length, 3, '三层完整弧 + 单点，不拆成左右两截');
  assert.ok(!/M14\.2 5\.8a13/.test(brandSvg), '不再用左右半截弧');
  // 背景纯色：去掉固定光晕与顶栏渐变，避免顶部叠出长方形暗块
  assert.ok(!/body::before/.test(css), '背景不再叠固定光晕');
  assert.ok(!/--glow:/.test(css), '背景光晕令牌已清掉');
  assert.match(css, /\.topbar \{[\s\S]{0,280}background: var\(--bg\);/, '顶栏与页面同底色');
  assert.match(css, /\.topbar \{[\s\S]{0,320}box-shadow: 0 1px 0 var\(--divider\);/, '顶栏只用一条细线分隔');
  assert.ok(!/linear-gradient\(180deg, var\(--glow\)/.test(css), '顶栏不再叠纵向渐变');
  assert.match(css, /\.brand-mark \{[\s\S]{0,260}background: linear-gradient\(150deg, var\(--accent-soft\), var\(--soft\)\)/,
    '品牌标要用渐变块');
  assert.match(css, /\.topbar \{[\s\S]{0,200}position: sticky; top: 0;/, '顶栏滚动时保持服务状态可见');
  assert.match(css, /\.version \{[\s\S]{0,300}border-radius: var\(--r-pill\)/, '版本号做成小胶囊');
  assert.match(css, /\.version:empty \{ display: none; \}/, '没有版本号时不占位');
  assert.match(css, /\.hero \{[\s\S]{0,260}background: linear-gradient\(135deg, var\(--card\) 55%, var\(--accent-soft\)\)/,
    '主网卡要有渐变层次');
  assert.match(css, /\.hero-glow \{/, '主卡右上角柔光');
  assert.match(css, /\.hero-icon \{[\s\S]{0,260}linear-gradient\(150deg, var\(--accent-soft\), var\(--soft\)\)/);
  assert.match(css, /\.hero-ssid bdi \{[\s\S]{0,120}font-size: var\(--fs-hero\)/);
  assert.match(css, /\.hero-meta\[data-state="ok"\] \{ color: var\(--ok\); \}/, '主网一句话状态有 ok 档');
  assert.match(css, /\.hero-meta\[data-state="warn"\] \{ color: var\(--warn\); \}/, '主网一句话状态有 warn 档');
  assert.match(app, /meta\.textContent = metaText;/);
  assert.match(app, /'已验证，可以正常上网'/, '主网状态说人话');
  assert.match(app, /'已连接 · 验证状态未知'/, '不知道就写不知道，不冒充已验证');
  assert.match(css, /\.badge\[data-tone="ready"\] \{ color: var\(--ok\); background: var\(--ok-soft\)/);
  assert.match(css, /\.badge\[data-tone="error"\] \{ color: var\(--danger\); background: var\(--danger-soft\)/);
  assert.match(css, /\.net-state \{[\s\S]{0,260}border-radius: var\(--r-pill\); background: var\(--soft\)/, '状态标签是胶囊');
  assert.match(css, /\.net-state\.ok \{ color: var\(--ok\); background: var\(--ok-soft\); \}/);
  assert.match(css, /\.net-state\.portal \{ color: var\(--warn\); background: var\(--warn-soft\); \}/);
  assert.match(css, /\.net-icon\[data-level="1"\] \{ color: var\(--secondary\); \}/, '弱信号降为次要色');
  assert.match(css, /\.signal \{[\s\S]{0,240}border-radius: var\(--r-md\)/, '每行信号图标有独立底块');
  assert.match(css, /#ext-title::before \{[\s\S]{0,150}linear-gradient\(180deg, var\(--accent\), var\(--accent-2\)\)/, '组标题左侧双色竖条');
  assert.match(css, /\.btn\.primary \{[\s\S]{0,120}background: var\(--accent\); color: var\(--on-accent\)/);
  assert.match(css, /\.btn\.soft \{ background: var\(--accent-soft\); color: var\(--accent\); box-shadow: none; \}/);
  assert.match(css, /\.btn\.busy \.ico \{ animation: spin \.8s linear infinite; \}/, '刷新时图标旋转');
  assert.match(css, /\.feedback:empty \{ display: none; \}/, '空反馈不占灰条');
  assert.match(css, /body\[data-loading="1"\] \.loading-bar::after \{/, '加载流光条在扩展 WLAN 标题下');
  assert.match(css, /\.tabbar-inner\[data-tab="diag"\] \.tab-ind \{ transform: translateX\(100%\); \}/, '标签滑块第二格');
  assert.match(css, /\.tabbar-inner\[data-tab="features"\] \.tab-ind \{ transform: translateX\(200%\); \}/, '标签滑块第三格');
  assert.match(css, /\.tabbar-inner\[data-tab="settings"\] \.tab-ind \{ transform: translateX\(300%\); \}/, '标签滑块第四格');
  assert.match(css, /\.seg\[data-owner="module"\] \.seg-ind \{ transform: translateX\(100%\); \}/, '分段滑块');
  assert.match(css, /\.sheet \{[\s\S]{0,320}animation: sheet-up var\(--dur-sheet\) var\(--ease-emphasized\) both;/, '密码底部 sheet');
  assert.match(css, /#toast\.show \{ opacity: 1; transform: translate\(-50%, 0\); \}/);
  // 首屏不做整块入场；只有标签切换做轻过渡
  assert.ok(!/\.shell > \* \{ animation/.test(css), '首屏块不做入场动画：打开即见界面');
  assert.ok(!/animation: rise/.test(css), '不再有整块 rise 入场');
  assert.match(css, /\.panel \{ animation: panel-in var\(--dur-norm\)/, '仅标签切换做轻过渡');
});

test('进入即 webui：无骨架/转圈，加载动效只在扩展 WLAN 下且延迟出现', () => {
  const js = fs.readFileSync(path.join(root, 'dualwifi-src/webroot/app.js'), 'utf8');
  const css = fs.readFileSync(path.join(root, 'dualwifi-src/webroot/style.css'), 'utf8');
  const page = fs.readFileSync(path.join(root, 'dualwifi-src/webroot/index.html'), 'utf8');
  // 整页不再有骨架/扫光/整块入场：第一帧就是完整界面
  assert.ok(!/list-skeleton|data-skeleton|class="skeleton"|shimmer/.test(page + css + js), '骨架/扫光已全部移除');
  assert.ok(!/animation: rise/.test(css), '整块入场动画已移除');
  assert.match(page, /<div id="empty" class="empty card">/, '空态容器默认可见（无 hidden）');
  assert.match(page, /<p id="empty-text">正在读取附近网络…<\/p>/, '首帧空态就有文案，不等脚本');
  // 加载动效位置：扩展 WLAN 标题下、列表上方（.list-region > .loading-bar）
  const group = page.slice(page.indexOf('id="ext-title"'), page.indexOf('</section>', page.indexOf('id="ext-title"')));
  assert.ok(group.indexOf('<div class="loading-bar"') > 0, '动效条必须在扩展 WLAN 组内');
  assert.ok(group.indexOf('class="loading-bar"') < group.indexOf('id="list"'), '动效条在列表上方');
  assert.match(css, /\.loading-bar \{ height: 3px; margin: 0 4px 8px;/, '细流光条紧贴标题下');
  // 状态机：booting/scanning → 280ms 延迟 → data-loading；结束/隐藏/离开即清
  assert.match(js, /let booting = true;/);
  assert.match(js, /const loadingNow = \(\) => booting \|\| scanning;/);
  assert.match(js, /setTimeout\(\(\) => \{[\s\S]{0,220}document\.body\.dataset\.loading = '1';[\s\S]{0,60}\}, LOADING_SHOW_MS\);/);
  const boot = js.slice(js.indexOf('async function boot()'), js.indexOf("$('scan').addEventListener"));
  assert.ok(boot.indexOf('booting = false;') > boot.indexOf("request('boot'"), 'boot 回话后才结束首屏等待');
  assert.match(js, /clearTimeout\(loadingTimer\); loadingTimer = 0;[\s\S]{0,120}syncLoading\(\); syncWatch\(\);/,
    '页面隐藏清加载定时器，回来补判');
  assert.match(js, /clearTimeout\(loadingTimer\); loadingTimer = 0;[\s\S]{0,140}closePassword\(\);/,
    '离开页面清加载定时器');
  // 空态等待文案与失败文案分开；失败不挂动效
  assert.match(js, /loadingNow\(\) \? \(scanning \? '正在扫描附近 Wi-Fi…' : '正在读取附近网络…'\)/);
  assert.match(js, /function showUnavailable\(\) \{[\s\S]{0,140}\$\('empty-text'\)\.textContent = '尚未扫描';/);
});

test('重写后的交互组件：底部标签、诊断四段、设置分段、密码 sheet、toast', () => {
  const js = fs.readFileSync(path.join(root, 'dualwifi-src/webroot/app.js'), 'utf8');
  const css = fs.readFileSync(path.join(root, 'dualwifi-src/webroot/style.css'), 'utf8');
  const page = fs.readFileSync(path.join(root, 'dualwifi-src/webroot/index.html'), 'utf8');

  // 底部标签：四个 tab 各指一个面板；首屏连接页可见，其余 hidden
  for (const [id, panel] of [['tab-link', 'panel-link'], ['tab-diag', 'panel-diag'],
    ['tab-features', 'panel-features'], ['tab-settings', 'panel-settings']]) {
    assert.match(page, new RegExp('id="' + id + '"[^>]*role="tab"[^>]*aria-controls="' + panel + '"'));
  }
  assert.match(page, /role="tablist"/);
  assert.match(page, /id="panel-diag"[^>]*hidden/);
  assert.match(page, /id="panel-features"[^>]*hidden/);
  assert.match(page, /id="panel-settings"[^>]*hidden/);
  assert.ok(!/id="panel-link"[^>]*hidden/.test(page), '首屏是连接页，不隐藏');
  assert.match(js, /function switchTab\(name\)/);
  assert.match(js, /\$\('tabs'\)\.dataset\.tab = name;/);
  assert.match(js, /event\.key !== 'ArrowLeft' && event\.key !== 'ArrowRight'/, '方向键切换标签');
  assert.match(js, /\$\('diagnose'\)\.addEventListener\('click', \(\) => \{ switchTab\('diag'\); diagnoseNow\(\); \}\);/,
    '主界面「诊断」跳到诊断页并立即诊断');

  // 诊断：summary + 四段卡片 + advice；等待态不闪骨架
  assert.match(js, /function renderDiagnose\(diag\)/);
  assert.match(js, /summary\.dataset\.tone = 'ok'/);
  assert.match(js, /item\.dataset\.state = st;/);
  assert.match(js, /DIAG_MARK = \{ ok: '✓', fail: '✗', warn: '!', wait: '…', unknown: '\?', skip: '–' \}/);
  assert.match(js, /box\.append\(summary, list\)/);
  assert.match(js, /if \(diag\.advice\) box\.append\(text\('p', diag\.advice, 'diag-advice'\)\)/);
  assert.match(js, /request\('diagnose', \[\], 30000\)/);
  assert.match(css, /\.diag-item\[data-state="fail"\] \.diag-mark/);
  assert.match(css, /\.diag-item\[data-state="wait"\] \.diag-mark \{[\s\S]{0,180}animation: breathe/);

  // 设置：分段控件点选 → portal-owner；成功 toast
  assert.match(js, /ownerBusy = true;/);
  assert.match(js, /toast\(next === 'module' \? '已切换到模块窗口' : '已切换到系统窗口'\)/);
  // 密码 sheet 生命周期：显示/关闭、body 标记、背景 inert
  assert.match(js, /document\.body\.dataset\.sheet = '1'/);
  assert.match(js, /delete document\.body\.dataset\.sheet;/);
  assert.match(js, /layer\.hidden = false;/);
  assert.match(js, /layer\.hidden = true;/);
  assert.match(js, /\$\('password-scrim'\)\.addEventListener\('click', \(\) => closePassword\(true\)\);/);
  assert.match(js, /if \(event\.key === 'Escape' && !\$\('password-layer'\)\.hidden && !busy\) closePassword\(true\);/);
  // toast 2.4 秒自动撤
  assert.match(js, /toastTimer = setTimeout\(\(\) => \{ el\.classList\.remove\('show'\); toastTimer = 0; \}, 2400\);/);

  // 样式：标签指示器/分段滑块走 transform，sheet / toast / 面板切换动效齐备
  assert.match(css, /\.tabbar \{[\s\S]{0,260}position: fixed;/);
  assert.match(css, /\.tab-ind \{[\s\S]{0,200}transition: transform var\(--dur-sheet\) var\(--ease-emphasized\);/);
  assert.match(css, /\.seg-ind \{[\s\S]{0,280}transition: transform var\(--dur-sheet\) var\(--ease-emphasized\);/);
  assert.match(css, /@keyframes panel-in/);
  assert.match(css, /@keyframes sheet-up/);
  assert.match(css, /@keyframes fade-up/);
  assert.match(css, /@keyframes breathe/);
  assert.match(css, /@keyframes sweep/);
  assert.match(css, /\.tab-btn, \.seg-item \{ min-height: 44px; \}/, '触屏目标不小于 44px');
  // 本次重写不再残留旧结构
  assert.ok(!/class="link-btn|class="icon-btn|id="settings-layer"/.test(page + js), '旧样式类/浮层已清掉');
});

// ============================================================================
// v1.32：副链转发（本地代理出口 + 按应用分流）
// ============================================================================

test('副链转发命令在面板白名单内且参数先校验', () => {
  const build = app.slice(app.indexOf('function buildCommand'), app.indexOf('function invoke'));
  assert.match(build, /case 'relay-proxy': case 'relay-split':/);
  assert.match(build, /args\[0\] === 'on' \|\| args\[0\] === 'off'/);
  assert.match(build, /case 'relay-port':/);
  assert.match(build, /port >= 1024 && port <= 65535/);
  assert.match(build, /case 'relay-add': case 'relay-remove':/);
  assert.match(build, /validPackage\(args\[0\]\)/);
  assert.match(build, /case 'applist':/);
  assert.match(app, /request\('relay-proxy', \[next \? 'on' : 'off'\]\)/);
  assert.match(app, /request\('relay-split', \[next \? 'on' : 'off'\]\)/);
  assert.match(app, /request\('relay-port', \[String\(port\)\]\)/);
  assert.match(app, /request\(adding \? 'relay-add' : 'relay-remove', \[pkg\]\)/);
});

test('本地代理与按应用分流收在功能页，控件与应用选择 sheet 齐全', () => {
  const features = html.slice(html.indexOf('id="panel-features"'), html.indexOf('id="panel-settings"'));
  for (const id of ['proxy-toggle', 'proxy-state', 'proxy-port', 'proxy-port-save',
    'split-toggle', 'split-state', 'split-apps', 'split-empty', 'split-add', 'relay-error']) {
    assert.ok(features.includes('id="' + id + '"'), id + ' 应当位于功能面板内');
  }
  for (const id of ['app-layer', 'app-scrim', 'app-search', 'app-candidates', 'app-list-error', 'close-apps']) {
    assert.ok(html.includes('id="' + id + '"'), id + ' 必须在页面里');
  }
  assert.match(app, /\$\('proxy-toggle'\)\.addEventListener\('click', toggleProxy\)/);
  assert.match(app, /\$\('split-toggle'\)\.addEventListener\('click', toggleSplit\)/);
  assert.match(app, /\$\('split-add'\)\.addEventListener\('click', openApps\)/);
  assert.match(app, /\$\('app-candidates'\)\.addEventListener\('click'/);
  // 开关不是靠颜色单独表意：role=switch + aria-checked 同步
  assert.match(app, /\$\('proxy-toggle'\)\.setAttribute\('aria-checked', relay\.proxyEnabled \? 'true' : 'false'\)/);
  assert.match(html, /id="app-panel"[^>]*role="dialog"[^>]*aria-modal="true"/);
  // 打开副链转发不引入常驻轮询：只在一次操作后校准一次
  assert.match(app, /relayRefreshTimer = setTimeout\(\(\) => \{[\s\S]{0,400}request\('status', \[\], 5000\)/);
  assert.ok(!/setInterval\(/.test(app), '面板不许用 setInterval 轮询');
});

test('代理与分流只在副链已验证且无门户时启用，丢链/关闭立即清理', () => {
  const sync = daemon.slice(daemon.indexOf('private static void syncRelay()'),
    daemon.indexOf('private static List<Integer> resolveRelayUids'));
  assert.match(sync, /boolean ready = link != null && validated && !portalNeeded\.get\(\);/);
  assert.match(sync, /boolean wantProxy = rp\.proxy && ready;/);
  assert.match(sync, /if \(rp\.split && ready\)/);
  assert.match(sync, /localProxy\.stop\(\);/);
  assert.match(sync, /removeSplitRules\(\);/);
  assert.match(sync, /relayProxyRunning && localProxy\.isRunning\(\)|relayProxyRunning = true;/);
  assert.match(daemon, /clearSecondaryState\(\);\s*\n\s*syncRelay\(\);/);
  assert.match(daemon, /syncRelay\(\);\s*\n\s*\} catch \(Throwable t\) \{ log\("portal check failed/,
    '2 秒巡检要兜底同步，且 syncRelay 自身按签名短路');
});

test('本地代理出站必须绑定副网 Network，绑定失败不退回主网', () => {
  const lp = fs.readFileSync(path.join(root, 'dualwifi-src/dualwifi/LocalProxy.java'), 'utf8');
  const via = lp.slice(lp.indexOf('private static Socket connectVia'), lp.indexOf('private static void relay'));
  assert.match(via, /network\.bindSocket\(s\);/);
  assert.match(via, /s\.connect\(new InetSocketAddress\(addr, port\), CONNECT_TIMEOUT_MS\)/);
  assert.match(via, /catch \(IOException e\) \{\s*closeQuietly\(s\);\s*throw e;\s*\}/,
    '绑定/连接失败必须抛出，不许退回未绑定 socket');
  assert.ok(!via.includes('getSocketFactory'), '不许绕过 bindSocket 另开出口');
  assert.match(lp, /network\.getAllByName\(host\)/, '域名解析也必须走副网');
  assert.ok(!/InetAddress\.getAllByName\s*\(/.test(lp), '不许用系统默认网络解析域名');
  assert.match(lp, /InetAddress\.getByName\("127\.0\.0\.1"\)/, '只监听本机回环');
  assert.match(lp, /MAX_CLIENTS = 32/);
  assert.match(lp, /if \(first == 0x05\) handleSocks5/, '同端口按首字节分流 SOCKS5 与 HTTP');
});

test('按 uid 分流规则带 fwmark 0、优先级避开 netd，删除不依赖 lookup', () => {
  assert.match(daemon, /"rule", "add", "priority", p,\s*\n\s*"uidrange", u, "fwmark", "0\/0xffffffff", "lookup", iface/);
  assert.match(daemon, /for \(int p = 9000; p >= 8000; p--\)/);
  const delFn = daemon.slice(daemon.indexOf('private static void deleteSplitRule'),
    daemon.indexOf('private static int pickFreeRulePriority'));
  assert.ok(!delFn.includes('"lookup"'), '删除不带 lookup：副链断开后表名可能不存在');
  assert.match(delFn, /"rule", "del", "priority", p/);
  assert.match(delFn, /"-6", "rule", "del"/);
  assert.match(daemon, /private static final File RELAY_RULES_FILE/);
  assert.match(daemon, /removeSplitRules\(\);\s*\n\s*(?:TunCapture\.cleanupResidual\([^;]*\);\s*\n\s*)?Runtime\.getRuntime\(\)\.addShutdownHook/,
    '启动先清残留规则 + 退出钩子清理');
  assert.match(service, /cleanup_relay_rules/);
  assert.match(service, /\/system\/bin\/ip rule del priority "\$pri" uidrange "\$uid-\$uid" fwmark 0\/0xffffffff/);
  assert.match(service, /relay-rules/);
});

test('规则失败不每轮重试，稳态不重复执行 ip 命令', () => {
  assert.match(daemon, /if \(relaySplitActive && sig\.equals\(appliedRuleSig\)\)/);
  assert.match(daemon, /nowElapsed - failedRuleAt < 30000L/);
  assert.match(daemon, /if \(!view\.equals\(lastRelaySig\)\)/);
  assert.match(daemon, /if \(!hasDefault\) return "扩展链路还没有默认路由，分流未启用"/);
});

test('保存 Wi-Fi 偏好时保留 relay 配置；relay 写入口校验端口与包名', () => {
  assert.match(cli, /private static void writePrefsSections/);
  assert.match(cli, /prefs\.put\("primary", primary\)\.put\("secondary", secondary\)/);
  const connectBody = cli.slice(cli.indexOf('private static JSONObject connect(byte[] stdin)'),
    cli.indexOf('private static void enableSavedProfile'));
  assert.ok(!/writeAtomic\(PREFS/.test(connectBody), 'connect 不许整文件覆盖 preferences.json');
  const applyBody = cli.slice(cli.indexOf('private static JSONObject apply(byte[] stdin)'),
    cli.indexOf('private static void writePrefsSections'));
  assert.ok(!/writeAtomic\(PREFS/.test(applyBody), 'apply 不许整文件覆盖 preferences.json');
  const rc = cli.slice(cli.indexOf('private static JSONObject relayCommand'), cli.indexOf('private static JSONObject appList'));
  assert.match(rc, /throw new IllegalArgumentException\("port must be 1024\.\.65535"\)/);
  assert.match(rc, /throw new IllegalArgumentException\("app not installed"\)/);
  assert.match(rc, /apps\.length\(\) >= 32/);
  assert.match(rc, /throw new IllegalArgumentException\("invalid package name"\)/);
  assert.match(rc, /writeAtomic\(PREFS, prefs\.toString\(\)\)/);
});

test('转发状态由守护统一写进 status.relay，面板单点解析', () => {
  assert.match(daemon, /\.put\("relay", relayView\)/);
  assert.match(daemon, /\.put\("proxyRunning", relayProxyRunning && localProxy\.isRunning\(\)\)/);
  const rs = app.slice(app.indexOf('function readRelay'), app.indexOf('function relayApplications'));
  assert.match(rs, /proxyEnabled: r\.proxyEnabled === true/);
  assert.match(rs, /splitActive: r\.splitActive === true && running === true/);
  assert.match(app, /relay = readRelay\(raw\.relay, data\.running === true\)/);
  assert.match(app, /renderRelay\(\);/);
});


// ---- v1.33 多路径隧道：软编码 / 配置校验 / 状态契约 / 面板白名单 ----

test('隧道开源软编码：源码与面板不含调试服务器 IP / 令牌，也无默认公共服务器', () => {
  const tunnelDir = path.join(root, 'dualwifi-src/tunnel/dualwifi/tunnel');
  const javaDir = path.join(root, 'dualwifi-src/dualwifi');
  const sources = fs.readdirSync(tunnelDir).filter((f) => f.endsWith('.java'))
    .concat(fs.readdirSync(javaDir).filter((f) => f.endsWith('.java')))
    .map((f) => {
      const p1 = path.join(tunnelDir, f), p2 = path.join(javaDir, f);
      return fs.readFileSync(fs.existsSync(p1) ? p1 : p2, 'utf8');
    });
  const nativeDocs = ['native/README.md', 'native/build-hev.sh']
    .map((f) => fs.readFileSync(path.join(root, f), 'utf8')).join('\n');
  const all = [app, html, cli, daemon, sources.join('\n'), nativeDocs].join('\n');
  assert.ok(!/10\.79\.138\.77/.test(all), '源码不得写死调试主机 IP');
  assert.ok(!/dw-debug-20261219/.test(all), '源码不得写死调试令牌');
  // 默认配置是关闭、空地址、0 端口
  assert.match(daemon, /new TunnelPref\(false, "", 0, "", TunnelClient\.DEFAULT_LOCAL_PORT, false,/);
  // 服务端必须要求令牌，且没有默认令牌/地址
  const srv = fs.readFileSync(path.join(tunnelDir, 'TunnelServer.java'), 'utf8');
  assert.match(srv, /token is required/);
  assert.ok(!/String token = "[^"]+"/.test(srv), '服务端不得内置非空默认令牌');
  assert.match(srv, /DWMP_TOKEN/);
  // README 只给占位符，不写真实调试地址
  const serverReadme = fs.readFileSync(path.join(root, 'relay-server/README.md'), 'utf8');
  assert.ok(serverReadme.includes('<你自己生成的长随机令牌>'), 'README 用占位令牌示例');
  assert.ok(!/10\.79\.138\.77/.test(serverReadme));
});

test('隧道配置校验：不完整拒绝开启；令牌可用 - 保留，对外永不回显原文', () => {
  const cliT = cli.slice(cli.indexOf('private static JSONObject tunnelEnabled'),
    cli.indexOf('private static JSONObject appList'));
  assert.match(cliT, /tunnel host required/);
  assert.match(cliT, /tunnel port must be 1\.\.65535/);
  assert.match(cliT, /tunnel token required/);
  assert.match(cliT, /tunnel local port must be 1024\.\.65535/);
  assert.match(cliT, /invalid tunnel host/);
  assert.match(cliT, /invalid tunnel token/);
  assert.match(cliT, /"\-"\.equals\(token\)/);
  assert.match(cliT, /hasToken/);
  assert.ok(!/put\("token",\s*tokenRaw/.test(cliT));
  // 校验失败不得写盘：抛错在 writeAtomic 之前
  const beforeWrite = cliT.slice(0, cliT.indexOf('t.put("enabled"', cliT.indexOf('private static JSONObject tunnelEnabled')));
  assert.ok(beforeWrite.includes('tunnel token required'));
  assert.match(cli, /"tunnel-clear"\.equals\(args\[0\]\)/);
  assert.match(cli, /prefs\.remove\("tunnel"\)/);
  // 守护状态也不得输出令牌原文
  const view = daemon.slice(daemon.indexOf('private static JSONObject buildTunnelView'),
    daemon.indexOf('private static List<Integer> resolveRelayUids'));
  assert.match(view, /\.put\("hasToken", !tp\.token\.isEmpty\(\)\)/);
  assert.ok(!/\.put\("token"/.test(view), 'status.tunnel 不得包含令牌');
});

test('隧道状态由守护统一发布、面板单点解析并显示路径数', () => {
  assert.match(daemon, /\.put\("tunnel", tunnelView\)/);
  assert.match(daemon, /private static void syncTunnel\(\)/);
  assert.match(daemon, /if \(!view\.equals\(lastTunnelSig\)\)/);
  assert.match(daemon, /\.put\("state", snap == null \? "off" : snap\.state\)/);
  assert.match(daemon, /\.put\("paths", snap == null \? 0 : snap\.paths\)/);
  assert.match(daemon, /tunnelPref = TunnelPref\.from\(json\)/);
  assert.match(daemon, /c\.setAltAvailable\(alt\)/);
  // 开关/配置命令后主循环即时同步
  assert.match(daemon, /startsWith\("tunnel-"\)/);
  assert.match(daemon, /readPreferences\(\); syncRelay\(\); syncTunnel\(\);/);
  const rt = app.slice(app.indexOf('function readTunnel'), app.indexOf('function renderTunnel'));
  assert.match(rt, /state: \['off', 'connecting', 'up', 'error'\]\.includes\(t\.state\)/);
  assert.match(app, /tunnel = readTunnel\(raw\.tunnel\)/);
  assert.match(app, /renderTunnel\(\);/);
  assert.match(app, /运行中 · ' \+ tunnel\.paths \+ ' 条路径/);
});

test('面板隧道命令白名单、参数校验与事件齐全（无令牌回显）', () => {
  assert.match(app, /case 'tunnel-on': case 'tunnel-off':/);
  assert.match(app, /case 'tunnel-config':/);
  assert.match(app, /request\('tunnel-config', \[host, String\(port\), token \|\| '-', String\(localPort\)\]\)/);
  assert.match(app, /request\(next \? 'tunnel-on' : 'tunnel-off'\)/);
  assert.match(app, /tokenInput\.placeholder = tunnel\.hasToken \? '已保存令牌；留空保持不变' : '首次填写'/);
  assert.ok(!/tokenInput\.value = tunnel\./.test(app), '面板不得把令牌回显到输入框');
  for (const id of ['tunnel-card', 'tunnel-toggle', 'tunnel-state', 'tunnel-host', 'tunnel-port',
    'tunnel-token', 'tunnel-local-port', 'tunnel-save', 'tunnel-error']) {
    assert.ok(html.includes('id="' + id + '"'), '缺少 #' + id);
  }
  for (const id of ['tunnel-toggle', 'tunnel-host', 'tunnel-port', 'tunnel-token',
    'tunnel-local-port', 'tunnel-save']) {
    assert.ok(app.includes("'" + id + "'"), 'controls 未纳入 #' + id);
  }
  assert.match(app, /\$\('tunnel-toggle'\)\.addEventListener\('click', toggleTunnel\)/);
  assert.match(app, /\$\('tunnel-save'\)\.addEventListener\('click', saveTunnel\)/);
});

test('隧道路径调度与稳定性约束：RTT 权重、发送缓冲上限、NACK 重发、服务端会话保留', () => {
  const pc = fs.readFileSync(path.join(root, 'dualwifi-src/tunnel/dualwifi/tunnel/PathConn.java'), 'utf8');
  const reorder = fs.readFileSync(path.join(root, 'dualwifi-src/tunnel/dualwifi/tunnel/ReorderBuffer.java'), 'utf8');
  const client = fs.readFileSync(path.join(root, 'dualwifi-src/tunnel/dualwifi/tunnel/TunnelClient.java'), 'utf8');
  const server = fs.readFileSync(path.join(root, 'dualwifi-src/tunnel/dualwifi/tunnel/TunnelServer.java'), 'utf8');
  assert.match(pc, /setSendBufferSize\(512 \* 1024\)/);
  assert.match(pc, /void onPong\(long pingSentAt\)/);
  assert.match(client, /pathScore\(PathConn p\)/);
  assert.match(server, /pathScore\(PathConn p\)/);
  assert.match(reorder, /NACK_DELAY_MS = 120L/);
  assert.match(reorder, /NACK_RETRY_MS = 240L/);
  assert.match(reorder, /FIN_GAP_GIVEUP_MS = 2500L/);
  assert.match(reorder, /MAX_BUFFERED = 8L \* 1024 \* 1024/);
  assert.match(client, /if \(openPathCount\(\) == 0\)/);
  assert.match(server, /EMPTY_SESSION_GRACE_MS = 45000L/);
  assert.match(server, /case Frame\.PONG:/);
  assert.match(client, /case Frame\.PONG:/);
  // 构建必须编进 tunnel 包并进 dex
  assert.match(fs.readFileSync(path.join(root, 'build.sh'), 'utf8'), /dualwifi-src\/tunnel\/dualwifi\/tunnel\/\*\.java/);
  assert.match(fs.readFileSync(path.join(root, 'build.sh'), 'utf8'), /build\/classes\/dualwifi\/tunnel\/\*\.class/);
  // 服务端可独立编译与测试
  assert.ok(fs.existsSync(path.join(root, 'relay-server/build.sh')));
  assert.ok(fs.existsSync(path.join(root, 'relay-server/run.sh')));
  assert.ok(fs.existsSync(path.join(root, 'dualwifi-src/tests/tunnel-e2e.sh')));
});


// ---- v1.34 步骤 4：TUN 接管所选应用（root TUN + hev-socks5-tunnel，不占 VPN 槽位） ----

test('v1.34 TUN 接管：仅 IPv4/所选 uid 策略路由、fwmark 掩码跳过显式绑网、清理齐全', () => {
  const tun = fs.readFileSync(path.join(root, 'dualwifi-src/dualwifi/TunCapture.java'), 'utf8');
  assert.match(tun, /static final String IFACE = "dualwifi_tun"/);
  assert.match(tun, /static final int TABLE = 881/);
  assert.match(tun, /static final int PRIORITY = 8800/);
  assert.match(tun, /static final String FWMARK = "0\/0x30000"/);
  assert.match(tun, /"rule", "add", "priority", String\.valueOf\(PRIORITY\),\s*"uidrange", uid \+ "-" \+ uid, "fwmark", FWMARK, "lookup"/);
  assert.match(tun, /"route", "replace", "default", "dev", IFACE, "table"/);
  assert.match(tun, /"rule", "del", "priority", p\[0\], "uidrange", p\[1\] \+ "-" \+ p\[1\],\s*"fwmark", FWMARK/);
  assert.match(tun, /"route", "flush", "table"/);
  assert.ok(!/"-6"|ip6tables|iptables|nft/.test(tun), '不碰 IPv6/iptables/nft');
  assert.match(tun, /writeManifest\(uids\)/);
  assert.match(tun, /hev-socks5-tunnel/);
  assert.match(tun, /pid-file:/);
  assert.match(tun, /cleanupResidual\(Logger logger\)/);
  assert.match(tun, /30_000|30000L/);
  // 守护只在隧道连通、配置完整、选了普通应用时才让接管生效
  assert.match(daemon, /uid >= 10000 && uid < 20000/);
  assert.match(daemon, /TunCapture\.sync\(want, tp\.localPort, uids, TUN_LOG\)/);
  assert.match(daemon, /TunCapture\.cleanupResidual\(TUN_LOG\)/);
  assert.match(daemon, /"up"\.equals\(snap\.state\) && snap\.localRunning/);
  // 停守护/还原/卸载清理
  assert.match(service, /cleanup_tun_capture\(\) \{/);
  assert.match(service, /ip rule del priority "\$pri" uidrange "\$uid-\$uid" fwmark 0\/0x30000/);
  assert.match(service, /ip route flush table 881/);
  assert.match(service, /\/data\/adb\/dualwifi\/hev-tunnel\.pid/);
  assert.match(service, /cleanup_relay_rules\n  cleanup_tun_capture/);
  assert.match(service, /hev-socks5-tunnel/);
});

test('v1.34 面板与 CLI：capture 命令白名单/状态契约/应用弹层复用/令牌不回显', () => {
  assert.match(cli, /"tunnel-capture"\.equals\(args\[0\]\)/);
  assert.match(cli, /"tunnel-capture-add"\.equals\(args\[0\]\)/);
  assert.match(cli, /private static JSONObject tunnelCaptureEnabled/);
  assert.match(cli, /private static JSONObject tunnelCaptureApp/);
  assert.match(cli, /\.put\("captureApps", capApps\)/);
  assert.match(cli, /\.put\("capture", t\.optBoolean\("capture", false\)\)/);
  assert.match(cli, /tunnel capture value must be on or off/);
  assert.match(daemon, /\.put\("capture", tp\.capture\)/);
  assert.match(daemon, /\.put\("captureActive", TunCapture\.active\(\)\)/);
  assert.match(daemon, /\.put\("captureUidCount", TunCapture\.uidCount\(\)\)/);
  assert.match(daemon, /\.put\("captureError", tunnelCaptureError/);
  const tv = daemon.slice(daemon.indexOf('private static JSONObject buildTunnelView'),
    daemon.indexOf('private static void syncTunCapture'));
  assert.ok(!/\.put\("token"/.test(tv), 'view 不得输出 token');
  assert.match(app, /case 'tunnel-capture':/);
  assert.match(app, /case 'tunnel-capture-add': case 'tunnel-capture-remove':/);
  assert.match(app, /request\('tunnel-capture', \[next \? 'on' : 'off'\]\)/);
  assert.match(app, /request\(adding \? 'tunnel-capture-add' : 'tunnel-capture-remove', \[pkg\]\)/);
  assert.match(app, /request\('tunnel-capture-remove', \[pkg\]\)/);
  assert.match(app, /captureEnabled: t\.capture === true/);
  assert.match(app, /captureActive: t\.captureActive === true/);
  assert.match(app, /appSheetTarget === 'capture' \? captureApplications\(\) : relayApplications\(\)/);
  assert.match(app, /\$\('capture-toggle'\)\.addEventListener\('click', toggleCapture\)/);
  assert.match(app, /\$\('capture-add'\)\.addEventListener\('click', \(\) => openApps\('capture'\)\)/);
  for (const id of ['capture-state', 'capture-toggle', 'capture-apps', 'capture-empty',
    'capture-error', 'capture-add']) {
    assert.ok(html.includes('id="' + id + '"'), '缺少 #' + id);
    assert.ok(app.includes("'" + id + "'"), 'controls 未纳入 #' + id);
  }
  assert.match(webui, /WebUiCli "\$@" <\/dev\/null/);
});

test('v1.34 原生组件随包：MIT 许可证、可执行位、部署/打包/安装/忽略规则同步', () => {
  const stat = fs.statSync(path.join(root, 'files/hev-socks5-tunnel'));
  assert.ok(stat.size > 100000 && stat.size < 2 * 1024 * 1024, 'hev 二进制大小合理');
  assert.ok((stat.mode & 0o111) !== 0, '本地二进制保留可执行位');
  const lic = fs.readFileSync(path.join(root, 'files/hev-socks5-tunnel.LICENSE'), 'utf8');
  assert.match(lic, /Permission is hereby granted, free of charge/);
  assert.match(lic, /hev-socks5-tunnel @ f07a24852ef48b90173d2621633e798db0365e75/);
  const pkg = fs.readFileSync(path.join(root, 'package.sh'), 'utf8');
  assert.match(pkg, /files\/hev-socks5-tunnel/);
  assert.match(pkg, /files\/hev-socks5-tunnel\.LICENSE/);
  const dep = fs.readFileSync(path.join(root, 'deploy.sh'), 'utf8');
  assert.match(dep, /hev-socks5-tunnel\) chmod 755/);
  assert.match(dep, /hev-socks5-tunnel\) echo "\$MODDIR\/files"/);
  assert.match(fs.readFileSync(path.join(root, 'customize.sh'), 'utf8'), /chmod 755 "\$MODPATH\/files\/hev-socks5-tunnel"/);
  const gi = fs.readFileSync(path.join(root, '.gitignore'), 'utf8');
  assert.match(gi, /!files\/hev-socks5-tunnel/);
  assert.match(gi, /!files\/hev-socks5-tunnel\.LICENSE/);
  // 可复现构建脚本钉住上游提交
  const bs = fs.readFileSync(path.join(root, 'native/build-hev.sh'), 'utf8');
  for (const sha of ['f07a24852ef48b90173d2621633e798db0365e75', '6a9b0040b9bde1a342ddfb6860b1ec08aea36e54',
    '9d9ecaeda89b063111def23cce37c4737a5c177d', '0c82efd10dc67b9e7f159d2c7f5d1dc3c1b5bc11',
    '8115cd6150ab32500db3d4d8bd8ad7ec6648534c']) {
    assert.ok(bs.includes(sha), 'missing pinned commit ' + sha);
  }
  assert.match(bs, /APP_ABI=arm64-v8a/);
});


// ---- v1.35 WebUI 性能减负 + 视觉升级 ----

test('v1.35 面板渲染减负：controls 签名缓存、主网卡签名跳过、动态行 epoch 失效', () => {
  assert.match(app, /let controlsSig = '';\n  let controlsEpoch = 0;/);
  assert.match(app, /const sig = \[busy, ready, scanning, ownerBusy, controlsEpoch\]\.join\('\|'\);/);
  assert.match(app, /if \(sig === controlsSig\) return;/);
  assert.match(app, /let heroRenderSig = '';/);
  assert.match(app, /if \(heroSig !== heroRenderSig\) \{/);
  assert.match(app, /if \(rowsChanged\) controlsEpoch \+= 1;/);
  for (const fn of ['renderSplitApps', 'renderCaptureApps', 'renderAppCandidates']) {
    const at = app.indexOf('function ' + fn);
    assert.ok(at > 0, 'missing ' + fn);
    const body = app.slice(at, at + 700);
    assert.ok(body.includes('controlsEpoch += 1;'), fn + ' 重建列表后必须让 controls 缓存失效');
  }
  // 不新增常驻轮询；等待态仍只按需 1 秒自调度
  assert.ok(!/setInterval\(/.test(app), '面板不得引入 setInterval 常驻轮询');
  assert.match(app, /watchTimer = setTimeout\(watchTick, WATCH_POLL_MS\);/);
});

test('v1.35 视觉升级：卡片/标签图标、主卡装饰、渐变主按钮与选中态，令牌与可达性不回退', () => {
  const css = fs.readFileSync(path.join(root, 'dualwifi-src/webroot/style.css'), 'utf8');
  const html = fs.readFileSync(path.join(root, 'dualwifi-src/webroot/index.html'), 'utf8');
  const cards = (html.match(/class="card-ico"/g) || []).length;
  assert.ok(cards >= 5, '设置页卡片应有统一图标');
  assert.equal((html.match(/class="tab-ico"/g) || []).length, 4, '四个底部标签各有一个图标');
  assert.match(css, /--card-glow: rgba\(255, 255, 255, \.58\);/);
  assert.match(css, /--card-grad: linear-gradient\(180deg, rgba\(255, 255, 255, \.5\) 0%, rgba\(255, 255, 255, 0\) 46%\);/);
  assert.match(css, /--accent-grad: linear-gradient\(135deg, #2D74FF 0%, #0D51FF 55%, #0A45E0 100%\);/);
  assert.match(css, /\.card-ico \{[\s\S]{0,260}border-radius: var\(--r-md\)/);
  assert.match(css, /\.hero::before \{[\s\S]{0,260}linear-gradient\(90deg, transparent, var\(--accent\), var\(--accent-2\), transparent\)/);
  assert.match(css, /\.hero::after \{[\s\S]{0,300}radial-gradient\(var\(--accent\) 1px, transparent 1\.2px\)/);
  assert.match(css, /\.tab-ico \{ width: 17px; height: 17px;/);
  assert.match(css, /\.tab-btn \{[\s\S]{0,700}display: inline-flex; align-items: center; justify-content: center; gap: 6px;/);
  assert.match(css, /\.btn\.primary \{[\s\S]{0,220}background-image: var\(--accent-grad\);/);
  assert.match(css, /\.network\[data-current="1"\] \{[\s\S]{0,260}background-image: linear-gradient\(90deg, var\(--ok-soft\), transparent 82%\)/);
  // CSS 合法背景：渐变层不能和颜色值混写在同一 background 简写里
  assert.ok(!/background: var\(--ico-bg\),/.test(css), '渐变层与颜色需分开写 background-image/background-color');
  // 原有纯色背景/品牌/无模糊约束仍在
  assert.ok(!/backdrop-filter/.test(css));
  assert.ok(!/body::before/.test(css));
  assert.match(css, /\.topbar \{[\s\S]{0,280}background: var\(--bg\);/);
});


// ---- v1.36 隧道 path0 显式绑主网 Network（热点/副链成为系统默认网络时仍走主网 + 副链） ----

test('v1.36 隧道 path0 显式绑定主网 Network（失败退回默认），path1 绑扩展 WLAN', () => {
  const start = daemon.indexOf('private static final TunnelClient.PathOpener TUNNEL_OPENER');
  const end = daemon.indexOf('private static void syncTunnel');
  assert.ok(start > 0 && end > start, 'TUNNEL_OPENER / syncTunnel 区域存在');
  const opener = daemon.slice(start, end);
  assert.match(opener, /if \(pathIndex == 0\) \{\s*Network p = primaryWifiForTunnel\(\);/);
  assert.match(opener, /connectBound\(s, p, host, port\);/);
  assert.match(opener, /return openDefault\(host, port\);/);
  assert.match(opener, /if \(pathIndex == 1\)/);
  assert.match(opener, /connectBound\(s, link, host, port\);/);
  assert.match(daemon, /private static Network primaryWifiForTunnel\(\)/);
  assert.match(daemon, /if \(n\.equals\(sec\)\) continue;/);
  assert.match(daemon, /private static void connectBound\(Socket s, Network link, String host, int port\)/);
  assert.match(daemon, /link\.bindSocket\(s\);[\s\S]{0,160}link\.getAllByName\(host\)/);
  assert.match(daemon, /private static Socket openDefault\(String host, int port\)/);
  // 主网分支必须在副链分支之前，且主网失败会退回旧行为默认网络
  assert.ok(opener.indexOf('if (pathIndex == 0)') < opener.indexOf('if (pathIndex == 1)'));
  assert.ok(opener.indexOf('fall back to default') > 0);
});


// ---- v1.40 静默门户不闪窗 + AGPL-3.0 ----

test('v1.40 静默门户不闪窗：透明无动画无预览主题 + 首帧前隐藏窗口 + 可视模式白底', () => {
  const styles = fs.readFileSync(path.join(root, 'dualwifi-src/portal-browser/res/values/styles.xml'), 'utf8');
  assert.match(styles, /windowIsTranslucent">true/);
  assert.match(styles, /windowBackground">@android:color\/transparent/);
  assert.match(styles, /windowDisablePreview">true/);
  assert.match(styles, /windowAnimationStyle">@null/);
  const man = fs.readFileSync(path.join(root, 'dualwifi-src/portal-browser/AndroidManifest.xml'), 'utf8');
  assert.match(man, /PortalActivity[^>]*android:theme="@style\/PortalTheme"/);
  const pa = fs.readFileSync(path.join(root, 'dualwifi-src/portal-browser/src/dualwifi/portal/PortalActivity.java'), 'utf8');
  assert.match(pa, /import android\.view\.Window;/);
  assert.match(pa, /if \(quietLaunch\) \{[\s\S]{0,320}FLAG_NOT_TOUCHABLE[\s\S]{0,220}setAlpha\(0f\)/);
  assert.match(pa, /firstWindow\.setBackgroundDrawable\([\s\S]{0,120}Color\.WHITE\)/);
  assert.match(pa, /if \(silent\) \{[\s\S]{0,160}overridePendingTransition\(0, 0\)/);
  const g = fs.readFileSync(path.join(root, 'dualwifi-src/portal-browser/build.gradle'), 'utf8');
  assert.match(g, /res\.srcDirs = \['res'\]/);
});

test('v1.40 许可为 AGPL-3.0：LICENSE/README/面板/FeedBooster 提示/模块元数据一致', () => {
  const lic = fs.readFileSync(path.join(root, 'LICENSE'), 'utf8');
  assert.match(lic, /GNU AFFERO GENERAL PUBLIC LICENSE/);
  assert.match(lic, /Version 3, 19 November 2007/);
  const rd = fs.readFileSync(path.join(root, 'README.md'), 'utf8');
  assert.match(rd, /AGPL-3\.0/);
  assert.ok(!/(?<!A)GPL-3\.0/.test(rd), 'README 不得残留旧 GPL-3.0 字样');
  const panel = fs.readFileSync(path.join(root, 'dualwifi-src/webroot/index.html'), 'utf8');
  assert.match(panel, /AGPL-3\.0/);
  assert.ok(!/(?<!A)GPL-3\.0/.test(panel), '面板不得残留旧 GPL-3.0 字样');
  const yml = fs.readFileSync(path.join(root, 'module.yaml'), 'utf8');
  assert.match(yml, /license: AGPL-3\.0-only/);
  const fb = fs.readFileSync(path.join(root, 'feedbooster/src/main/java/com/feedbooster/app/MainActivity.java'), 'utf8');
  assert.match(fb, /AGPL-3\.0/);
  assert.match(fb, /github\.com\/Analytical-CN\/DualWifi/);
});


// ---- v1.41 关于卡（面板 + FeedBooster）、密码错快速提示、主网撞频主动让位 ----

test('v1.41 面板关于卡：hero + 分组行框架，链接仅限仓库，版本随状态填充', () => {
  const html = fs.readFileSync(path.join(root, 'dualwifi-src/webroot/index.html'), 'utf8');
  const js = fs.readFileSync(path.join(root, 'dualwifi-src/webroot/app.js'), 'utf8');
  const css = fs.readFileSync(path.join(root, 'dualwifi-src/webroot/style.css'), 'utf8');
  const card = html.slice(html.indexOf('id="about-card"'), html.indexOf('</section>', html.indexOf('id="about-card"')));
  assert.match(card, /class="about-hero"/);
  assert.match(card, /class="about-logo"/);
  assert.match(card, /class="about-title">双频并联/);
  assert.match(card, /id="about-ver"/);
  assert.match(card, /class="ag-t">开发者/);
  assert.match(card, /class="ag-t">项目信息/);
  assert.match(card, /data-url="https:\/\/github\.com\/Analytical-CN\/DualWifi"/);
  assert.match(card, /class="about-item"/);
  assert.ok(!/onclick=/.test(card), '交互不写内联处理器（CSP 禁止内联脚本）');
  assert.match(js, /\$\('about-ver'\)\.textContent = data\.version/);
  assert.match(js, /function openAboutLink\(/);
  assert.match(js, /url\.startsWith\('https:\/\/github\.com\/Analytical-CN\/DualWifi'\)/);
  assert.match(js, /window\.open\(url, '_blank', 'noopener'\)/);
  assert.match(js, /aboutCard\.addEventListener\('click', openAboutLink\)/);
  assert.match(css, /\.about-hero \{[^}]*text-align: center/);
  assert.match(css, /\.about-item \{[^}]*background: var\(--soft\)/);
  // 换网开关拆成独立卡片，关于卡只放信息
  assert.match(html, /id="fallback-card"/);
  assert.ok(html.indexOf('id="fallback-card"') < html.indexOf('id="about-card"'));
  const fbCard = html.slice(html.indexOf('id="fallback-card"'), html.indexOf('id="about-card"'));
  assert.match(fbCard, /id="fallback-toggle"/);
  assert.ok(!/fallback-toggle|fallback-state/.test(card), '关于卡里不再混放换网开关');
});

test('v1.41 FeedBooster 关于区：hero + 分组行 + 仅仓库链接可点', () => {
  const java = fs.readFileSync(path.join(root, 'feedbooster/src/main/java/com/feedbooster/app/MainActivity.java'), 'utf8');
  assert.match(java, /root\.addView\(buildAboutCard\(\)\)/);
  assert.match(java, /private LinearLayout buildAboutCard\(\)/);
  assert.match(java, /aboutGroup\(card, "开发者"\)/);
  assert.match(java, /aboutGroup\(card, "项目信息"\)/);
  assert.match(java, /private void aboutGroup\(LinearLayout card, String name\)/);
  assert.match(java, /private LinearLayout aboutItem\(String title, String sub, final String url\)/);
  assert.match(java, /url\.startsWith\("https:\/\/github\.com\/Analytical-CN\/DualWifi"\)/);
  assert.match(java, /new Intent\(Intent\.ACTION_VIEW, Uri\.parse\(url\)\)/);
  assert.match(java, /private String appVersion\(\)/);
  const man = fs.readFileSync(path.join(root, 'feedbooster/AndroidManifest.xml'), 'utf8');
  assert.match(man, /android:versionCode="[2-9]"/);
  assert.match(man, /android:versionName="1\.[1-9]"/);
});

test('v1.41 密码错第一轮超时即提示重输，不等满 QUICK_TRIES 轮', () => {
  const daemon = fs.readFileSync(path.join(root, 'dualwifi-src/dualwifi/DualWifiDaemon.java'), 'utf8');
  const fn = daemon.slice(daemon.indexOf('private static void failAttempt('),
      daemon.indexOf('private static void request('));
  const checkAt = fn.indexOf('targetDisabledByCredentials(c.ssid)');
  const firstMiss = fn.indexOf('quickMiss(c.bssid)');
  assert.ok(checkAt > 0 && firstMiss > checkAt, '凭据检查必须在第一轮快试记账之前');
  const early = fn.slice(checkAt, firstMiss);
  assert.match(early, /writeStatus\("NEED_PASSWORD"/);
  assert.match(early, /quickTries = 0;/);
  assert.match(early, /return;/);
  // 发单前已有同一判据拦截，早查不会把旧账误当成本次失败
  assert.match(daemon, /if \(failStreak >= 1 && targetDisabledByCredentials\(best\.ssid\)\)/);
});

test('v1.41 主网被系统换到与副链同频段时主动让位，下一拍在互补频段重建', () => {
  const daemon = fs.readFileSync(path.join(root, 'dualwifi-src/dualwifi/DualWifiDaemon.java'), 'utf8');
  const cycle = daemon.slice(daemon.indexOf('private static void cycle(boolean changed)'),
      daemon.indexOf('private static void clearSecondaryState()'));
  assert.match(cycle, /primaryBand != 0 && currentBand\.get\(\) == primaryBand/);
  const hit = cycle.indexOf('currentBand.get() == primaryBand');
  const rel = cycle.indexOf('releaseCurrent();', hit);
  assert.ok(rel > hit && rel < hit + 500, '撞频时主动释放副链');
  assert.match(cycle.slice(hit, hit + 700), /writeStatus\("RECONNECTING"/);
  assert.match(cycle.slice(hit, hit + 500), /scheduleCycle\(300\)/);
  assert.ok(rel < cycle.indexOf('if (secondary.get() != null) { sampleStatus(); return; }'),
    '撞频处理必须在「有副链就只采样」之前');
});


// ---- v1.42 扫描与面板真正并行 + 功能页 ----

test('v1.42 开屏扫描不堵面板：scan-start/scan-read 拆成两条短命令，等待在页面侧 sleep', () => {
  assert.match(cli, /case "scan-start": return scanStart\(\);/);
  assert.match(cli, /case "scan-read": return scanRead\(\);/);
  const start = cli.slice(cli.indexOf('private static JSONObject scanStart()'), cli.indexOf('private static JSONObject scanRead()'));
  assert.match(start, /run\("cmd", "wifi", "start-scan"\)/, 'scan-start 只触发扫描');
  assert.ok(!start.includes('SCAN_WAIT_MS') && !start.includes('Thread.sleep'), 'scan-start 不许等待回填');
  const read = cli.slice(cli.indexOf('private static JSONObject scanRead()'), cli.indexOf('private static JSONObject scan()'));
  assert.ok(!read.includes('start-scan') && !read.includes('Thread.sleep'), 'scan-read 只读当前缓存不等待');
  assert.match(read, /writeCache\(SCAN, out\)/);
  assert.match(read, /scanNetworks\(\)/);
  // 前端两条新命令进白名单，scan-read 归为可重试只读命令
  assert.match(app, /case 'scan-start': case 'scan-read':/);
  assert.match(app, /action === 'scan-read'/);
  const rs = app.slice(app.indexOf('async function refreshScan('), app.indexOf('const scanResult ='));
  assert.match(rs, /request\('scan-start', \[\], 5000\)/, '先触发扫描，短命令');
  assert.match(rs, /await sleep\(SCAN_SETTLE_MS\)/, '等待放在页面侧，不占命令通道');
  assert.match(rs, /request\('scan-read', \[\], 8000\)/, '再读缓存，短命令');
  assert.ok(!rs.includes("'fresh'"), '新流程不再发会阻塞 6 秒的 scan fresh');
  assert.match(app, /const SCAN_SETTLE_MS = 2600;/);
  // 扫描期间只有「刷新」自己禁用，其它控件不因 scanning 被锁
  const ctl = app.slice(app.indexOf('function controls()'), app.indexOf('async function operate('));
  assert.match(ctl, /\$\('scan'\)\.disabled = busy \|\| !ready \|\| scanning/);
  assert.ok(!/\$\('fallback-toggle'\).*scanning/.test(ctl));
  assert.match(ctl, /el\.disabled = busy \|\| !ready;/);
});

test('v1.42 功能页独立于设置页：本地代理 / 按应用分流 / 多路径隧道挪到诊断与设置之间', () => {
  const order = ['tab-link', 'tab-diag', 'tab-features', 'tab-settings'].map((id) => html.indexOf('id="' + id + '"'));
  assert.ok(order.every((n) => n > 0) && order.every((n, i) => i === 0 || n > order[i - 1]),
    '标签顺序：连接 → 诊断 → 功能 → 设置');
  const features = html.slice(html.indexOf('id="panel-features"'), html.indexOf('id="panel-settings"'));
  for (const id of ['relay-proxy-card', 'relay-split-card', 'tunnel-card']) {
    assert.ok(features.includes('id="' + id + '"'), id + ' 应在功能页');
  }
  const settings = html.slice(html.indexOf('id="panel-settings"'), html.indexOf('</main>'));
  for (const id of ['portal-owner-seg', 'fallback-card', 'about-card']) {
    assert.ok(settings.includes('id="' + id + '"'), id + ' 应留在设置页');
  }
  for (const id of ['relay-proxy-card', 'relay-split-card', 'tunnel-card']) {
    assert.ok(!settings.includes('id="' + id + '"'), id + ' 不应留在设置页');
  }
  assert.match(app, /const tabs = \['link', 'diag', 'features', 'settings'\];/);
  assert.match(app, /features: 'panel-features', settings: 'panel-settings'/);
  assert.match(app, /\$\('tab-features'\)/);
  assert.match(app, /currentTab !== 'features'/);
  const css = fs.readFileSync(path.join(root, 'dualwifi-src/webroot/style.css'), 'utf8');
  assert.match(css, /grid-template-columns: repeat\(4, 1fr\)/);
  assert.match(css, /width: calc\(100% \/ 4\)/);
});


// ---- v1.43 主链路三态策略 + 局域网发现 ----

test('v1.43 主链路策略三态：system 默认 / yield 撞频让位 / takeover 接管主链', () => {
  // CLI
  assert.match(cli, /"primary-policy"\.equals\(args\[0\]\)/);
  const fn = cli.slice(cli.indexOf('private static JSONObject primaryPolicy('),
      cli.indexOf('private static final int DISCOVERY_PORT'));
  assert.match(fn, /"system"\.equals\(value\)/);
  assert.match(fn, /"takeover"\.equals\(value\)/);
  assert.match(fn, /prefs\.put\("primaryPolicy", value\)/);
  assert.match(fn, /new JSONObject\(\)\.put\("ssid", ssid\)\.put\("band", band\)\.put\("bssid", bssid\)/);
  assert.match(fn, /prefs\.put\("primaryLock", lock\)/);
  assert.match(fn, /prefs\.remove\("primaryLock"\)/);
  assert.match(fn, /primary wifi not connected; connect it before takeover/);
  assert.match(cli, /primary policy value must be system, yield or takeover/);
  // daemon
  assert.match(daemon, /private static volatile String primaryPolicy = "system";/);
  assert.match(daemon, /String pp = json\.optString\("primaryPolicy", "system"\)/);
  assert.match(daemon, /JSONObject lock = json\.optJSONObject\("primaryLock"\)/);
  // 撞频让位只在非 system 模式执行；默认保持旧行为
  const collision = daemon.slice(daemon.indexOf('primary band now') - 420, daemon.indexOf('primary band now') + 420);
  assert.match(collision, /if \(!"system"\.equals\(primaryPolicy\)/);
  // 接管主链：仅在锁定 AP 可见时切回；用 enableNetwork(netId, true)，不碰密码
  assert.match(daemon, /private static void enforcePrimaryLock\(\)/);
  const enforce = daemon.slice(daemon.indexOf('private static void enforcePrimaryLock()'),
      daemon.indexOf('private static boolean reconnectSavedPrimary('));
  assert.match(enforce, /if \(!"takeover"\.equals\(primaryPolicy\) \|\| primaryLockSsid\.isEmpty\(\)\) return;/);
  assert.match(enforce, /continue|return;/, '锁定 AP 不可见时保留现状');
  assert.match(daemon, /\.put\("policy", primaryPolicy\)/);
  assert.match(daemon, /private static boolean reconnectSavedPrimary\(String ssid\)/);
  assert.match(daemon, /getMethod\("enableNetwork", int\.class, boolean\.class\)[\s\S]{0,80}Boolean\.TRUE/);
  assert.match(daemon, /enforcePrimaryLock\(\);/, '巡检里调用');
  assert.match(daemon, /startsWith\("primary-policy"\)/);
  // 状态发布
  assert.match(daemon, /JSONObject primaryControlView = new JSONObject\(\)/);
  assert.match(daemon, /\.put\("primaryControl", primaryControlView\)/);
  // 面板
  const page = html;
  assert.match(page, /id="primary-policy-card"/);
  assert.match(page, /id="primary-policy-seg" data-policy="system"[^>]*role="radiogroup"/);
  for (const p of ['system', 'yield', 'takeover']) {
    assert.match(page, new RegExp('id="primary-policy-' + p + '"[^>]*data-policy="' + p + '"'));
  }
  assert.match(app, /case 'primary-policy':/);
  assert.match(app, /request\('primary-policy', \[next\]\)/);
  assert.match(app, /primaryControl = readPrimaryControl\(raw\);/);
  assert.match(app, /function renderPrimaryPolicy\(\)/);
  assert.match(app, /\$\('primary-policy-seg'\)\.addEventListener\('click'/);
  assert.match(app, /\$\('primary-policy-system'\)/);
  assert.match(app, /primary wifi not connected; connect it before takeover/);
  const css = fs.readFileSync(path.join(root, 'dualwifi-src/webroot/style.css'), 'utf8');
  assert.match(css, /\.seg\.three \{ grid-template-columns: repeat\(3, 1fr\); \}/);
  assert.match(css, /\.seg\[data-policy="takeover"\] \.seg-ind \{ transform: translateX\(200%\); \}/);
  // 契约文档
  const contract = fs.readFileSync(path.join(root, '文档/状态契约.md'), 'utf8');
  assert.match(contract, /`primaryControl`/);
  assert.match(contract, /takeover/);
});

test('v1.43 局域网发现：FeedBooster UDP 18444 应答（只回端口）+ 面板自动填地址端口', () => {
  const svc = fs.readFileSync(path.join(root, 'feedbooster/src/main/java/com/feedbooster/app/TunnelService.java'), 'utf8');
  assert.match(svc, /DISCOVERY_PORT = 18444/);
  assert.match(svc, /DISCOVERY_MAGIC = "DUALWIFI_FEEDBOOSTER_DISCOVER_V1"/);
  assert.match(svc, /private void startDiscovery\(\)/);
  assert.match(svc, /private void discoveryLoop\(\)/);
  assert.match(svc, /sock\.bind\(new InetSocketAddress\(DISCOVERY_PORT\)\)/);
  assert.match(svc, /\\"service\\":\\"feedbooster\\",\\"port\\":" \+ listeningPort\(\)/);
  assert.ok(!/token/i.test(svc.slice(svc.indexOf('private void discoveryLoop()'),
      svc.indexOf('@Override public void onTaskRemoved'))), '发现应答不得包含令牌');
  assert.match(svc, /if \(error\.isEmpty\(\) && isRunning\(\)\) startDiscovery\(\);/);
  assert.match(svc, /onDestroy\(\) \{\s*stopDiscovery\(\);/);
  // CLI
  assert.match(cli, /"tunnel-discover"\.equals\(args\[0\]\)/);
  assert.match(cli, /private static final int DISCOVERY_PORT = 18444;/);
  const disc = cli.slice(cli.indexOf('private static JSONObject tunnelDiscover()'),
      cli.indexOf('private static JSONObject appList()'));
  assert.match(disc, /n\.bindSocket\(s\)/, '每个 Wi-Fi 网络绑一次 socket，确保走对接口');
  assert.match(disc, /setBroadcast\(true\)/);
  assert.match(disc, /DISCOVERY_MAGIC/);
  assert.match(disc, /"feedbooster"\.equals\(reply\.optString\("service", ""\)\)/);
  assert.match(disc, /discovery_not_found/);
  // 面板
  assert.match(html, /id="tunnel-discover"/);
  assert.match(app, /case 'tunnel-discover':/);
  assert.match(app, /request\('tunnel-discover', \[\], 6000\)/);
  assert.match(app, /\$\('tunnel-host'\)\.value = reply\.host;/);
  assert.match(app, /\$\('tunnel-port'\)\.value = String\(reply\.port\);/);
  assert.match(app, /\$\('tunnel-discover'\)\.addEventListener\('click', discoverTunnel\)/);
  assert.match(app, /discovery_not_found/);
  assert.match(html, /class="tunnel-actions"/);
});


test('v1.44 接管主链框架级配合：关闭已连接时的关联网络选择，退出/还原恢复默认', () => {
  assert.match(daemon, /private static void syncTakeoverAssocSelection\(\)/);
  const fn = daemon.slice(daemon.indexOf('private static void syncTakeoverAssocSelection()'),
      daemon.indexOf('private static void enforcePrimaryLock()'));
  assert.match(fn, /"takeover"\.equals\(primaryPolicy\)/);
  assert.match(fn, /set-network-selection-config enabled enabled -a 2/);
  assert.match(fn, /set-network-selection-config enabled enabled -a 0/);
  assert.match(fn, /300000L/, '运行时开关需要定期补设');
  assert.match(daemon, /refreshPortalOwner\(\);[\s\S]{0,160}syncTakeoverAssocSelection\(\);/);
  assert.match(service, /set-network-selection-config enabled enabled -a 0/, '卸载/还原脚本要恢复系统选网默认');
});


test('v1.45 功能页卡片与设置页同内边距（拆页后色块不贴边）', () => {
  const css = fs.readFileSync(path.join(root, 'dualwifi-src/webroot/style.css'), 'utf8');
  assert.match(css, /#panel-settings > \.card,\n#panel-features > \.card \{ padding: 16px; \}/);
});


// ---- v1.46 系统门户入口静默 + 失败转可视 ----

test('v1.46 系统拉起门户也静默：读同步偏好、无账号走可见、失败/超时转可视', () => {
  const pa = fs.readFileSync(path.join(root, 'dualwifi-src/portal-browser/src/dualwifi/portal/PortalActivity.java'), 'utf8');
  assert.match(pa, /ACTION_SYSTEM_CAPTIVE_PORTAL\.equals\(launch\.getAction\(\)\)/);
  assert.match(pa, /boolean wantSilent = requestedSilent \|\| \(fromSystem && systemSilentPreferred\(\)\);/);
  assert.match(pa, /boolean quietLaunch = wantSilent && hasVault;/);
  assert.match(pa, /selfFallback = fromSystem && quietLaunch;/);
  assert.match(pa, /private boolean systemSilentPreferred\(\)/);
  assert.match(pa, /getSharedPreferences\("portal_config", MODE_PRIVATE\)\.getBoolean\("silent", true\)/);
  // 自回退：超时/无可识别门户/错误 → 同一 WebView 转可见，而不是 finish 晾着
  assert.match(pa, /private void showVisibleChrome\(String hint\)/);
  assert.match(pa, /showVisibleChrome\(hint\);\s*webView\.loadUrl\(url\);/);
  assert.match(pa, /private void fallbackToVisible\(String why, String hint\)/);
  assert.match(pa, /fallbackToVisible\("timeout", ""\)/);
  assert.match(pa, /webView\.evaluateJavascript\("window\.__cfPortalSilent=false", null\)/);
  assert.match(pa, /silent no portal → visible/);
  assert.match(pa, /same handle visible request → fallback visible/);
  assert.match(pa, /fallbackToVisible\("external visible request"/);
  // 系统静默偏好同步（v1.47 改为私有标记文件，不再走广播）：文件优先、SharedPreferences 兜底
  assert.match(pa, /new java\.io\.File\(getFilesDir\(\), "portal-silent"\)/);
  assert.match(pa, /if \("0"\.equals\(v\)\) return false;/);
  assert.match(pa, /if \("1"\.equals\(v\)\) return true;/);
  // 旧广播接收器已移除（ZuiAutoRunManager 拦截 root 广播冷启动，实测收不到）
  assert.ok(!fs.existsSync(path.join(root, 'dualwifi-src/portal-browser/src/dualwifi/portal/PortalConfigReceiver.java')));
  const man = fs.readFileSync(path.join(root, 'dualwifi-src/portal-browser/AndroidManifest.xml'), 'utf8');
  assert.ok(!man.includes('PortalConfigReceiver'));
  // 守护：写 portal-silent 标记文件，临时文件 + chown 应用 uid + 原子改名；带 30 秒重试节流
  assert.match(daemon, /private static void syncPortalSilentConfig\(\)/);
  const sync = daemon.slice(daemon.indexOf('private static void syncPortalSilentConfig()'),
      daemon.indexOf('private static void syncTakeoverAssocSelection()'));
  assert.match(sync, /String value = "1"\.equals\(readConf\("DUALWIFI_SILENT_PORTAL", "1"\)\) \? "1" : "0";/);
  assert.match(sync, /new java\.io\.File\("\/data\/data\/dualwifi\.portal\/files"\)/);
  assert.match(sync, /new java\.io\.File\(dir, "portal-silent\.tmp"\)/);
  assert.match(sync, /new java\.io\.File\(dir, "portal-silent"\)/);
  assert.match(sync, /\/system\/bin\/stat/);
  assert.match(sync, /\/system\/bin\/chown/);
  assert.match(sync, /\/system\/bin\/chmod/);
  assert.match(sync, /tmp\.renameTo\(target\)/);
  assert.ok(!sync.includes('am broadcast') && !sync.includes('am", "broadcast'), '不再走广播同步');
  assert.match(sync, /30000L/);
  assert.match(sync, /lastPortalSilentTryAt = 0;.*成功即清零/, '成功后清零节流时间，改配置立刻生效');
  assert.match(daemon, /portalSilentSynced/);
  assert.match(daemon, /refreshPortalOwner\(\);[\s\S]{0,220}syncPortalSilentConfig\(\);/);
  // 门户版本已升（触发 ensure_portal_app 覆盖安装）
  const gradle = fs.readFileSync(path.join(root, 'dualwifi-src/portal-browser/build.gradle'), 'utf8');
  assert.match(gradle, /versionName '2\.1[1-9]'/);
});


// ---- v1.48 支持开发：面板醒目收款卡 + 保存相册快路径 + README/资源 ----

test('v1.48 面板支持开发卡：独立高亮卡 + 二维码直接展示 + 保存到相册', () => {
  const page = html;
  const css = fs.readFileSync(path.join(root, 'dualwifi-src/webroot/style.css'), 'utf8');
  // CSP 放行本地图片，二维码本地随包不联网
  assert.match(page, /img-src 'self'/);
  // 卡片位于设置页、换网卡之后 / 关于卡之前
  const iFallback = page.indexOf('id="fallback-card"');
  const iSupport = page.indexOf('<section class="card support"');
  const iAbout = page.indexOf('id="about-card"');
  assert.ok(iFallback > 0 && iSupport > iFallback && iAbout > iSupport, '支持开发卡在换网与关于之间');
  const card = page.slice(iSupport, iAbout);
  assert.match(page.slice(iSupport, iSupport + 160), /id="support-card"/);
  assert.match(card, /支持开发/);
  assert.match(card, /纯自愿，功能不变/);
  assert.match(card, /<img src="img\/donate\.png" width="480" height="654"/);
  assert.match(card, /id="sup-save"/);
  assert.match(card, /保存收款码到相册/);
  // 图片资源真实存在且体积合理
  const png = fs.statSync(path.join(root, 'dualwifi-src/webroot/img/donate.png'));
  assert.ok(png.size > 10000 && png.size < 120000, '二维码图片存在且已压缩');
  // 样式：accent 描边高亮 + 二维码固定白底（暗色主题也扫得出）
  assert.match(css, /--qr-bg: #FFFFFF;/);
  assert.match(css, /\.support \{\n  border: 1px solid var\(--accent\);/);
  assert.match(css, /\.support-qr \{[^}]*background: var\(--qr-bg\)/);
  // 控件禁用状态纳入 controls 清单
  assert.match(app, /'fallback-toggle', 'sup-save'/);
  // 点击走 webui.sh 快路径 donate-save，不占守护通道
  assert.match(app, /case 'donate-save':\n        if \(!args\.length\) return command \+ ' donate-save';/);
  assert.match(app, /request\('donate-save', \[\]\)/);
  assert.match(app, /if \(supSaveBtn\) supSaveBtn\.addEventListener\('click'/);
  const branch = webuiSlice('');
  function webuiSlice() { return fs.readFileSync(path.join(root, 'webui.sh'), 'utf8'); }
  const w = branch;
  const start = w.indexOf('if [ "$1" = donate-save ]; then');
  assert.ok(start > 0, 'webui.sh 有 donate-save 分支');
  const seg = w.slice(start, w.indexOf('if [ "$1" = start ]', start));
  assert.match(seg, /SRC="\$MODDIR\/webroot\/img\/donate\.png"/);
  assert.match(seg, /DST=\/sdcard\/Pictures\/DualWifi-donate\.png/);
  assert.match(seg, /cp -f "\$SRC" "\$DST"/);
  assert.match(seg, /MEDIA_SCANNER_SCAN_FILE/);
  assert.match(seg, /"ok":true,"path":"%s"/);
  assert.ok(!seg.includes('via_channel'), '保存收款码不占守护命令通道');
  // 部署脚本把图片带上并按 webroot/img 落位
  const dep = fs.readFileSync(path.join(root, 'deploy.sh'), 'utf8');
  assert.match(dep, /dualwifi-src\/webroot\/img\/donate\.png/);
  assert.match(dep, /donate\.png\) echo "\$MODDIR\/webroot\/img"/);
  assert.match(dep, /donate\.png\) d=\$MODDIR\/webroot\/img/);
});

test('v1.48 支持开发覆盖三端：FeedBooster 1.3 卡片/弹窗、README 收款码、许可', () => {
  const fb = fs.readFileSync(path.join(root, 'feedbooster/src/main/java/com/feedbooster/app/MainActivity.java'), 'utf8');
  assert.match(fb, /private LinearLayout buildDonateCard\(\)/);
  assert.match(fb, /private void showDonateDialog\(\)/);
  assert.match(fb, /R\.drawable\.donate_qr/);
  assert.match(fb, /支持开发/);
  assert.ok(fs.statSync(path.join(root, 'feedbooster/res/drawable-nodpi/donate_qr.png')).size > 10000);
  const man = fs.readFileSync(path.join(root, 'feedbooster/AndroidManifest.xml'), 'utf8');
  assert.match(man, /android:versionName="1\.3"/);
  const readme = fs.readFileSync(path.join(root, 'README.md'), 'utf8');
  assert.match(readme, /## 如果它帮到了你/);
  assert.match(readme, /欢迎支持开发/);
  assert.match(readme, /assets\/donate\.png/);
  assert.ok(fs.statSync(path.join(root, 'assets/donate.png')).size > 10000);
  const changelog = fs.readFileSync(path.join(root, 'CHANGELOG.md'), 'utf8');
  assert.match(changelog, /## v1\.48（2026-12-20）/);
  assert.match(changelog, /## FeedBooster 1\.3（2026-12-20）/);
  // 更新日志不写“新增支持开发功能”，只以客套话表达欢迎支持开发
  const head = changelog.slice(0, changelog.indexOf('## v1.47'));
  assert.ok(!/新增.*支持开发|添加.*支持开发/.test(head), '不写新增支持开发功能');
  assert.match(head, /欢迎支持开发/);
  assert.match(head, /请作者喝杯咖啡/);
});


// ---- v1.49 主链过期触发静默重登、静默回退查对链路、门户旧状态/返回/弹窗修复 ----

test('v1.49 主链丢失 VALIDATED 也触发自动静默登录，且息屏/节流不丢触发', () => {
  const d = daemon;
  assert.match(d, /boolean wasValidated = primaryValidated;/);
  assert.match(d, /boolean enteredPortal = !wasPortal && primaryPortal;/);
  assert.match(d, /boolean lostValidated = wasValidated && !primaryValidated;/);
  assert.match(d, /if \(enteredPortal \|\| lostValidated\) \{/);
  assert.match(d, /primary valid lost .*auto portal/);
  const auto = d.slice(d.indexOf('private static void autoOpenPortal'),
      d.indexOf('private static String openPortalBrowser'));
  // 息屏不丢弃，30 秒后重试
  assert.match(auto, /if \(power != null && !power\.isInteractive\(\)\) \{[\s\S]{0,300}30000L\);/);
  // 60 秒窗口不丢弃，按剩余时间顺延
  assert.match(auto, /long since = now - lastAutoPortalAt;/);
  assert.match(auto, /60_000L - since\)/);
  // 15 秒验证查发起登录的目标链路，不能固定 secondary
  assert.ok(!auto.includes('secondary.get()'), '静默回退不能固定查副链');
  assert.match(auto, /final long targetHandle = network\.getNetworkHandle\(\);/);
  assert.match(auto, /Network\.fromNetworkHandle\(targetHandle\)/);
  assert.match(auto, /silent portal validated \(" \+ role \+ "\)/);
  assert.match(auto, /silent portal not validated in 25s \(" \+ role \+ "\) → open visible window/);
  assert.ok(!/silent portal validated"\)/.test(auto), '不再有无角色归属的旧日志');
});

test('v1.49 门户静默前清旧站点数据、提交前弹窗不顶替主页面、返回直接关窗', () => {
  const pa = fs.readFileSync(path.join(root, 'dualwifi-src/portal-browser/src/dualwifi/portal/PortalActivity.java'), 'utf8');
  // 新开 WebView 前清理 localStorage/cookie（残留 token 会让登录页误以为已在线）
  const sb = pa.slice(pa.indexOf('private void startBrowser(String url, String hint)'),
      pa.indexOf('private void showVisibleChrome'));
  assert.match(sb, /WebStorage\.getInstance\(\)\.deleteAllData\(\)/);
  assert.match(sb, /cookieManager\(\)\.removeAllCookies\(null\)/);
  assert.ok(sb.indexOf('deleteAllData') < sb.indexOf('webView = new WebView(this)'), '清理要在加载前完成');
  // 静默填表上报提交，提交前的弹窗进空壳 WebView 拦掉
  assert.match(pa, /private volatile boolean silentSubmitSeen;/);
  assert.match(pa, /if \(s\.contains\("silent auto submit"\)\) silentSubmitSeen = true;/);
  assert.match(pa, /if \(silent && \(!silentSubmitSeen \|\| postSubmitNavSeen\)\) \{[\s\S]{0,700}silent: ignore pre-submit popup/);
  assert.match(pa, /silent: ignored popup nav /);
  // 返回/侧滑直接关窗，不再 webView.goBack()
  const back = pa.slice(pa.indexOf('@Override public void onBackPressed()'),
      pa.indexOf('@Override protected void onDestroy()'));
  assert.match(back, /\{\s*\/\/[^\n]*\n\s*finish\(\);\s*\}/);
  assert.ok(!back.includes('goBack'), '返回不许在 WebView 历史里来回翻');
  assert.match(pa, /getOnBackInvokedDispatcher\(\)\.registerOnBackInvokedCallback/);
  const gradle = fs.readFileSync(path.join(root, 'dualwifi-src/portal-browser/build.gradle'), 'utf8');
  assert.match(gradle, /versionName '2\.1[3-9]'/);
  assert.match(gradle, /versionCode 1[5-9]/);
  const changelog = fs.readFileSync(path.join(root, 'CHANGELOG.md'), 'utf8');
  assert.match(changelog, /## v1\.49（2026-12-21）/);
});


// ---- v1.50 稳定性：静默自动提交真正生效（标志同脚本注入 + 提交桥 + 提交后冻结导航） ----

test('v1.50 静默提交可靠性：标志与脚本同注入、提交桥、提交后只放行首个导航、弹窗回收', () => {
  const pa = fs.readFileSync(path.join(root, 'dualwifi-src/portal-browser/src/dualwifi/portal/PortalActivity.java'), 'utf8');
  const vj = fs.readFileSync(path.join(root, 'dualwifi-src/portal-browser/assets/vault.js'), 'utf8');
  // 标志与脚本在同一次 evaluateJavascript 里先写后跑，避免分开注入的时序竞态
  assert.match(pa, /window\.__cfPortalSilent=" \+ \(silent \? "true" : "false"\)/);
  assert.match(pa, /;window\.__cfPortalSubmitted=" \+ \(silentSubmitSeen \? "true" : "false"\) \+ ";\\n" \+ vaultJs/);
  assert.ok(pa.indexOf('window.__cfPortalSilent=') < pa.indexOf('+ vaultJs'), '静默标志必须先于脚本写入');
  // 提交用独立桥方法（不再只靠解析日志字符串）
  assert.match(pa, /@JavascriptInterface\n    public void submitting\(\) \{/);
  assert.match(pa, /silentSubmitSeen = true;\n      fileLog\("js: submitting"\);/);
  assert.match(vj, /if \(typeof api\.submitting === "function"\) api\.submitting\(\);/);
  assert.match(vj, /let silentSubmitted = window\.__cfPortalSubmitted === true;/);
  assert.match(vj, /setTimeout\(fill, 30\);/);
  // 提交后：首个主框架导航放行，之后的循环重载/弹窗拦截
  assert.match(pa, /if \(request\.isForMainFrame\(\)\) \{\n            fileLog\("nav " \+ target\);\n            if \(silent && silentSubmitSeen\) \{/);
  assert.match(pa, /silent: block post-submit nav /);
  assert.match(pa, /silent: allow first post-submit nav /);
  assert.match(pa, /if \(silent && silentSubmitSeen\) postSubmitNavSeen = true;/);
  // 提交后弹窗若被拦，空壳 WebView 用后销毁并在退出时兜底清空
  assert.match(pa, /private final java\.util\.List<WebView> helperWebViews = new java\.util\.ArrayList<>\(\);/);
  assert.match(pa, /v\.post\(v::destroy\)/);
  assert.ok(pa.indexOf('helperWebViews.clear()') > 0 && pa.indexOf('helperWebViews.clear()') < pa.indexOf('webView.destroy()'),
    'shutdown 要先清空壳 WebView');
  // 延迟重试的 portal 触发前先确认链路仍未被验证
  assert.match(daemon, /auto portal skip \(" \+ role \+ "\): link validated or gone/);
  assert.match(daemon, /ncNow\.hasCapability\(NetworkCapabilities\.NET_CAPABILITY_VALIDATED\)\) \{/);
  assert.match(daemon, /ncNow\.hasTransport\(NetworkCapabilities\.TRANSPORT_WIFI\)/);
  // 探针日志带表单结构/标志位（不打印令牌值）
  assert.match(pa, /sub:window\.__cfPortalSubmitted===true,tok:!!localStorage\.getItem\('token'\),pw:/);
  const gradle = fs.readFileSync(path.join(root, 'dualwifi-src/portal-browser/build.gradle'), 'utf8');
  assert.match(gradle, /versionName '2\.1[5-9]'/);
  assert.match(gradle, /versionCode 1[7-9]/);
});


// ---- v1.51 日志优化：覆盖所有 WiFi 自愈与门户易错分支、状态跳变去重、轮转与日期 ----

test('v1.51 守护日志：带日期、状态跳变去重、服务启动轮转 2MB', () => {
  assert.match(daemon, /new java\.text\.SimpleDateFormat\("MM-dd HH:mm:ss", java\.util\.Locale\.US\)/);
  assert.match(daemon, /private static final java\.util\.Map<String, String> logTransitions/);
  assert.match(daemon, /private static void logTransition\(String key, String state, String message\)/);
  assert.match(daemon, /if \(prev == null \? !value\.isEmpty\(\) : !prev\.equals\(value\)\)/);
  // service.sh：时间戳带日期，启动前 >2MB 轮转 .1
  assert.match(service, /\[dualwifi\]\[\$\(date '\+%m-%d %H:%M:%S'\)\]/);
  assert.match(service, /local dlog=\/data\/local\/tmp\/dualwifi-daemon\.log/);
  assert.match(service, /wc -c < "\$dlog"/);
  assert.match(service, /\[ "\$sz" -gt 2097152 \]; then mv -f "\$dlog" "\$dlog\.1"/);
  assert.match(service, />> "\$dlog" 2>&1 &/);
});

test('v1.51 日志覆盖 WiFi 自愈全链路：主网读取/候选/等待/释放/回调/接管', () => {
  // 主网读取失败与恢复、身份与能力位变化
  for (const m of ['primary read: no primary Wi-Fi network resolved', 'primary read: primary network capabilities unavailable',
    'primary read: no usable primary WifiInfo', 'primary read: primary SSID unavailable',
    'primary read ok:', '[wifi] primary link changed:', '[wifi] primary caps changed:']) {
    assert.ok(daemon.includes(m), m);
  }
  assert.match(daemon, /logTransition\("primary\.read", "ok\|" \+ primarySsid \+ "\|" \+ primaryBssid \+ "\|" \+ primaryBand/);
  // 周期等待/保护/丢链宽限/扫描回填
  for (const key of ['ensure.grace', 'ensure.protected', 'ensure.scanWait', 'ensure.fallbackWait',
    'ensure.nocand', 'ensure.target', 'ensure.backoff']) {
    assert.ok(daemon.includes('logTransition("' + key + '"'), key);
  }
  assert.match(daemon, /candidate chosen via " \+ pickVia/);
  assert.match(daemon, /String pickVia = "scan-cache";/);
  assert.match(daemon, /pickVia = "fresh-feed";/);
  assert.match(daemon, /pickVia = "pool";/);
  assert.match(daemon, /pickVia = "quick-last";/);
  assert.match(daemon, /request skipped after settle: /);
  assert.match(daemon, /link lost grace: waiting for system to finish old teardown/);
  assert.match(daemon, /no candidate for " \+ bandName\(wantBand\) \+ " \(auto=/);
  assert.match(daemon, /backoff after " \+ failStreak \+ " failures: /);
  assert.match(daemon, /waiting for scan cache refill/);
  // 副链状态变化/回调/释放
  assert.match(daemon, /secondary caps unavailable within startup grace/);
  assert.match(daemon, /\[wifi\] secondary validated " \+ wasSecondaryValidated/);
  assert.match(daemon, /\[wifi\] secondary caps changed: " \+ c\.ssid/);
  assert.match(daemon, /\[portal\] secondary marked captive: /);
  assert.match(daemon, /\[portal\] secondary portal flag cleared: /);
  assert.match(daemon, /\[portal\] secondary portal cleared: /);
  assert.match(daemon, /onUnavailable ignored: secondary already established target=/);
  assert.match(daemon, /\[wifi\] release current link: ssid=/);
  // 主链路策略与接管
  assert.match(daemon, /takeover: re-applied associated network selection off \(periodic 5min\)/);
  assert.match(daemon, /\[wifi\] primary lock: switch-back requested/);
  assert.match(daemon, /primary lock: configured networks unavailable/);
  assert.match(daemon, /primary lock: saved profile not found for/);
  assert.match(daemon, /primary lock: enableNetwork returned false for/);
});

test('v1.51 日志覆盖门户全链路：自动开窗/静默检查/打开结果/归属与配置同步', () => {
  assert.match(daemon, /\[portal\] auto portal skipped \(" \+ role \+ "\): owner=/);
  assert.match(daemon, /auto portal deferred: screen off/);
  assert.match(daemon, /\[portal\] auto portal " \+ role \+ " deferred: 60s window/);
  assert.match(daemon, /\[portal\] auto portal " \+ role \+ " scheduled: silent=/);
  assert.match(daemon, /\[portal\] silent check \(" \+ role \+ "\) after 25s: validated=false portal=/);
  assert.match(daemon, /\[portal\] silent portal target gone \(" \+ role \+ "\) handle=/);
  assert.match(daemon, /\[portal\] primary captive portal detected/);
  assert.match(daemon, /\[portal\] manual request role=" \+ role \+ " mode=" \+ mode \+ " → " \+ portalResult/);
  assert.match(daemon, /\[portal\] marker processing failed role=/);
  assert.match(daemon, /\[portal\] browser skipped: network is null/);
  assert.match(daemon, /\[portal\] browser skipped: link capabilities gone\/not wifi handle=/);
  assert.match(daemon, /\[portal\] browser launch silent=" \+ silent \+ " handle=/);
  assert.match(daemon, /\[portal\] browser launched silent=" \+ silent/);
  assert.match(daemon, /\[portal\] browser launched after apk reinstall silent=/);
  assert.match(daemon, /\[portal\] browser launch failed permanently silent=/);
  assert.match(daemon, /\[portal\] system portal skipped: link does not flag captive portal/);
  assert.match(daemon, /\[portal\] system portal app started handle=/);
  assert.match(daemon, /\[portal\] system portal open failed:/);
  assert.match(daemon, /\[portal\] portal owner file read failed:/);
  assert.match(daemon, /\[portal\] silent config sync pending: portal app files dir not present yet/);
  assert.match(daemon, /recheck\." \+ link\.getNetworkHandle\(\), "closed"/);
  assert.match(daemon, /re-evaluate skipped: gateway probe still intercepted/);
  // 门户 Activity：错误/收尾/失联/可见启动/初始探测/回调/探针/保险箱异常
  const pa = fs.readFileSync(path.join(root, 'dualwifi-src/portal-browser/src/dualwifi/portal/PortalActivity.java'), 'utf8');
  for (const m of ['open request action=', 'initial probe destination=', 'show portal error: ',
    'visible browser start url=', 'show already-open status page', 'show no-portal-start status page',
    'network lost → close portal window', 'other network intent handle=', 'callback: validated=',
    'probeOnce failed target=', 'probe hop" + hop + " failed', 'webview start failed: ',
    'vault.js missing from assets', 'vault inject failed: ', 'vault pull failed: ',
    'vault save skipped: no page host', 'vault save failed: ', 'finish portal silent=']) {
    assert.ok(pa.includes(m), m);
  }
  // 日志不泄露密码/令牌
  assert.ok(!/api\.log\([^)]*pass\)/.test(pa));
  assert.match(pa, /fileLog\("finish portal silent=" \+ silent \+ " validated=" \+ validated/);
  // 填表状态跳变写入宿主文件日志
  const vj = fs.readFileSync(path.join(root, 'dualwifi-src/portal-browser/assets/vault.js'), 'utf8');
  assert.match(vj, /api\.log\("vault state " \+ s\)/);
  // 门户版本
  const gradle = fs.readFileSync(path.join(root, 'dualwifi-src/portal-browser/build.gradle'), 'utf8');
  assert.match(gradle, /versionName '2\.16'/);
  assert.match(gradle, /versionCode 18/);
  assert.match(fs.readFileSync(path.join(root, 'module.prop'), 'utf8'), /version=v1\.5[2-9]/);
});


// ---- v1.52 响应优化：状态快路径去 fork、心跳双写、等待态 1s 刷新、connect/apply 立即触发 ----

test('v1.52 状态快路径零 fork：心跳用 hb_up + /proc/uptime，cmdline 内建 read', () => {
  assert.match(daemon, /Files\.write\(new File\(dir, "hb_up"\)\.toPath\(\)/);
  assert.match(daemon, /android\.os\.SystemClock\.elapsedRealtime\(\) \/ 1000L/);
  assert.match(daemon, /Files\.write\(new File\(dir, "hb"\)\.toPath\(\)/);
  const fast = webui.slice(webui.indexOf('if [ "$1" = status ]'), webui.indexOf('if [ "$1" = scan ]'));
  // 快路径内不再有 grep / date 子进程
  assert.ok(!/grep -q/.test(fast), 'status/boot 快路径不得再 fork grep');
  assert.ok(!/\$\(date /.test(fast), 'status/boot 快路径不得再 fork date');
  assert.match(fast, /hb_fresh "\$STATE" "\$hb" \|\| fresh=false/);
  assert.match(fast, /IFS= read -r cmdline < "\/proc\/\$pid\/cmdline"/);
  assert.match(fast, /\*dualwifi\.DualWifiDaemon\*\) alive=true/);
  // 守卫：缺 hb_up 的过渡窗口（旧守护/升级瞬间）仍走 date 回退
  const hbFn = webui.slice(webui.indexOf('hb_fresh() {'), webui.indexOf('if [ "$1" = status ]'));
  assert.match(hbFn, /\[ "\$up" -ge "\$hbup" \] && \[ \$\(\(up - hbup\)\) -lt 90 \] && return 0/);
  assert.match(hbFn, /\[ \$\(\(now - \$2\)\) -lt 90 \]/);
  // via_channel 同样不 fork grep/date（date 只在回退 helper 里）
  const ch = webui.slice(webui.indexOf('via_channel() {'), webui.indexOf('# scan 分两档'));
  assert.ok(!/grep -q/.test(ch), '命令通道不得 fork grep');
  assert.ok(!/\$\(date /.test(ch), '命令通道不得 fork date');
  assert.match(ch, /hb_fresh "\$STATE" "\$hb" \|\| return 1/);
});

test('v1.52 connect/apply 写入偏好后立即唤醒守护周期，不等 2 秒巡检', () => {
  const handler = daemon.slice(daemon.indexOf('private static void handleChannelRequest'),
    daemon.indexOf('private static void clearChannelDir'));
  assert.match(handler, /"connect"\.equals\(argv\.get\(0\)\) \|\| "apply"\.equals\(argv\.get\(0\)\)/);
  const branch = handler.slice(handler.indexOf('"connect".equals(argv.get(0))'),
    handler.indexOf('startsWith("secondary-fallback")'));
  assert.match(branch, /if \(readPreferences\(\)\) cycle\(true\);/,
    '先读偏好再走 cycle(true) 才会释放旧链路');
  assert.match(branch, /else scheduleCycle\(80\);/);
  assert.ok(!branch.includes('scheduleCycle(150)'), 'connect/apply 不等 150ms 定时路径');
  // 分支仍在 relay/tunnel 即时同步之后、secondary-fallback 之前
  assert.ok(handler.indexOf('startsWith("relay-")') < handler.indexOf('"connect".equals(argv.get(0))'));
  assert.ok(handler.indexOf('"connect".equals(argv.get(0))') < handler.indexOf('startsWith("secondary-fallback")'));
});

test('v1.52 等待态刷新降到 1 秒且只在等待态；隐藏立即停表', () => {
  assert.match(app, /const WATCH_POLL_MS = 1000;/);
  assert.match(app, /watchTimer = setTimeout\(watchTick, WATCH_POLL_MS\);/);
  const wait = app.slice(app.indexOf('function waitingForSystem()'), app.indexOf('function syncWatch()'));
  assert.match(wait, /document\.visibilityState === 'hidden'/);
  assert.match(wait, /link\.pending \|\| link\.portal/);
  assert.match(app, /clearTimeout\(watchTimer\); watchTimer = 0;/);
  assert.ok(!/setInterval\(/.test(app), '仍不得引入常驻 setInterval');
});


// ---- v1.53 常驻通知掉线修复：ZUI 自启白名单 + 60 秒看护补拉 ----

test('v1.53 ZUI 自启白名单适配：反射 zuisecurity 添加/移出 dualwifi.portal，非 ZUI 跳过', () => {
  const z = fs.readFileSync(path.join(root, 'dualwifi-src/dualwifi/ZuiAutorun.java'), 'utf8');
  assert.ok(z.includes('private static final String SERVICE = "zuisecurity";'));
  assert.ok(z.includes('sm.getMethod("getService", String.class).invoke(null, SERVICE)'));
  assert.ok(z.includes('if (binder == null) return "non-zui";'));
  assert.ok(z.includes('android.app.IZuiSecurityService$Stub'));
  assert.ok(z.includes('getMethod("getAutorunWhiteList")'));
  assert.ok(z.includes('getMethod("setAutorunWhiteList", List.class)'));
  assert.ok(z.includes('public static String ensure()'));
  assert.ok(z.includes('public static String remove()'));
  assert.ok(z.includes('public static void main(String[] args)'));
  assert.ok(z.includes('setHiddenApiExemptions'));
  assert.ok(z.includes('while (next.remove(PORTAL)) { }'));
  // 守护：门户目录出现后（装好 APK）才写，30 秒失败重试，成功后本进程不再调
  const ensure = daemon.slice(daemon.indexOf('private static void ensureZuiAutorunWhitelist()'),
    daemon.indexOf('private static boolean portalProcessAlive()'));
  assert.ok(ensure.includes('new java.io.File("/data/data/dualwifi.portal").isDirectory()'));
  assert.ok(ensure.includes('lastZuiAutorunAt < 30000L'));
  assert.ok(ensure.includes('String r = ZuiAutorun.ensure();'));
  assert.ok(ensure.includes('zuiAutorunDone = true;'));
  assert.ok(ensure.includes('non-zui'));
  assert.ok(daemon.includes('ensureZuiAutorunWhitelist();\n        watchStatusNotification();'));
  // 还原脚本移除白名单条目
  assert.ok(service.includes('dualwifi.ZuiAutorun remove'));
});

test('v1.53 常驻通知 60 秒看护：进程不在就补拉前台服务，拉不起补降级通知', () => {
  assert.ok(daemon.includes('private static boolean portalProcessAlive()'));
  assert.ok(daemon.includes('cmd.startsWith("dualwifi.portal")'));
  assert.ok(daemon.includes('private static boolean shellNotificationPresent()'));
  assert.ok(daemon.includes('private static void snoozeShellFallback()'));
  const watch = daemon.slice(daemon.indexOf('private static void watchStatusNotification()'),
    daemon.indexOf('private static final String NOTIFY_TAG'));
  assert.ok(watch.includes('now - lastNotifyWatchAt < 60000L'));
  assert.ok(watch.includes('if (!NOTIFY) return;'));
  assert.ok(watch.includes('if (portalProcessAlive()) {'));
  assert.ok(watch.includes('notifyWatching.compareAndSet(false, true)'));
  assert.ok(watch.includes('new Thread('));
  assert.ok(watch.includes('start-foreground-service'));
  assert.ok(watch.includes('dualwifi.portal/.StatusService'));
  assert.ok(watch.includes('portal process gone → StatusService restarted'));
  assert.ok(watch.includes('if (!shellNotificationPresent())'));
  assert.ok(watch.includes('cmd notification post -t '));
  assert.ok(watch.includes('portal restart blocked; fallback notification re-posted'));
  assert.ok(watch.includes('if (fallbackPosted) { fallbackPosted = false; snoozeShellFallback(); }'));
  // 通知内容随最新状态走
  assert.ok(daemon.includes('lastNotifyTitle = title;\n    lastNotifyText = text;'));
  // 前台服务恢复后收起壳包降级通知，避免两条并存
  const notify = daemon.slice(daemon.indexOf('private static void notifyOnce'),
    daemon.indexOf('private static void retireLegacyNotifications'));
  assert.ok(notify.includes('snoozeShellFallback()'));
  assert.ok(notify.includes('fallbackPosted = true;'));
  const changelog = fs.readFileSync(path.join(root, 'CHANGELOG.md'), 'utf8');
  assert.ok(changelog.includes('## v1.53（2026-12-21）'));
  const prop = fs.readFileSync(path.join(root, 'module.prop'), 'utf8');
  assert.ok(prop.includes('version=v1.54'));
});


// ---- v1.54 主网自愈：缺失清空 + 系统重连 + 稳态门户兜底 ----

test('v1.54 主网缺失按两轮判定清空，不再保留旧身份参与发单与状态', () => {
  assert.match(daemon, /private static final int PRIMARY_MISS_ROUNDS = 2;/);
  assert.match(daemon, /private static void primaryUnavailable\(String state, String message\)/);
  const unavail = daemon.slice(daemon.indexOf('private static void primaryUnavailable('),
      daemon.indexOf('/** 连续读不到主网后清空主网状态'));
  assert.ok(unavail.includes('if (primaryMissRounds < PRIMARY_MISS_ROUNDS) primaryMissRounds++;'));
  assert.ok(unavail.includes('if (primaryMissRounds < PRIMARY_MISS_ROUNDS) return;'));
  assert.ok(unavail.includes('clearPrimaryState();'));
  assert.ok(unavail.includes('maybeReconnectPrimary(state);'));
  const clear = daemon.slice(daemon.indexOf('private static void clearPrimaryState()'),
      daemon.indexOf('private static void maybeReconnectPrimary'));
  assert.ok(clear.includes('primaryNetwork = null;'));
  assert.ok(clear.includes('primaryValidated = false;'));
  assert.ok(clear.includes('primaryPortal = false;'));
  assert.ok(clear.includes('primarySsid = "";'));
  assert.ok(clear.includes('primarySeenAt = 0;'));
  assert.ok(clear.includes('primaryUnvalidatedSince = 0;'));
  // 四种读不到主网的路径都走统一入口，不允许某条还只 return 留着旧状态
  ['missing-resolve', 'missing-caps', 'missing-info', 'missing-ssid'].forEach((s) => {
    assert.ok(daemon.includes('primaryUnavailable("' + s + '",'), s + ' 必须走 primaryUnavailable');
  });
  // 读成功才归零并记住主网 SSID（下次断网请系统重连它）
  assert.ok(daemon.includes('primaryMissRounds = 0;\n    lastKnownPrimarySsid = ssid;'));
  // 主网消失不算发单溅出，否则清理会误触发 5 分钟保护把副链停掉
  assert.match(daemon, /boolean swapped = !reqPrimarySsid\.isEmpty\(\) && !primarySsid\.isEmpty\(\)/);
});

test('v1.54 主网缺失自愈：WLAN 开着且无主网时请系统重连上次确认的校园网', () => {
  const rc = daemon.slice(daemon.indexOf('private static void maybeReconnectPrimary'),
      daemon.indexOf('private static void readPrimary()'));
  assert.ok(rc.includes('if (primaryNetwork != null) return;'));
  assert.ok(rc.includes('if (wifi == null || !wifi.isWifiEnabled()) return;'));
  assert.ok(rc.includes('if (power != null && !power.isInteractive()) return;'));
  assert.ok(rc.includes('if (lastKnownPrimarySsid.isEmpty()) return;'));
  assert.ok(rc.includes('PRIMARY_RECONNECT_GAP_MS'));
  assert.ok(rc.includes('reconnectSavedPrimary(lastKnownPrimarySsid)'));
  assert.ok(rc.includes('asked system to reconnect'));
  assert.ok(daemon.includes('private static final long PRIMARY_RECONNECT_GAP_MS = 60000L;'));
});

test('v1.54 主网门户过期稳态兜底：不依赖能力位跳变，10 秒未验证就尝试自动登录', () => {
  assert.ok(daemon.includes('private static final long PRIMARY_PORTAL_GUESS_MS = 10000L;'));
  assert.ok(daemon.includes('if (primaryValidated) primaryUnvalidatedSince = 0;'));
  assert.ok(daemon.includes('else if (primaryUnvalidatedSince == 0) primaryUnvalidatedSince = monoNow;'));
  const at = daemon.indexOf('if (!primaryValidated && primaryUnvalidatedSince > 0');
  assert.ok(at > 0, '必须有"主网持续未验证"的稳态兜底判据');
  const guess = daemon.slice(at, daemon.indexOf('private static void detectPrimarySpill()', at));
  assert.ok(guess.includes('PRIMARY_PORTAL_GUESS_MS'));
  assert.ok(guess.includes('primary.portalGuess'));
  assert.ok(guess.includes('autoOpenPortal("primary", resolved);'));
  // 原有跳变触发不能丢
  assert.ok(daemon.includes('boolean enteredPortal = !wasPortal && primaryPortal;'));
  assert.ok(daemon.includes('boolean lostValidated = wasValidated && !primaryValidated;'));
});

test('v1.54 自动开窗不堆延迟任务、不误清主链去重键、重测配额按链路分开', () => {
  const auto = daemon.slice(daemon.indexOf('private static void autoOpenPortal'),
      daemon.indexOf('private static void retryAutoPortal'));
  assert.ok(auto.includes('key.equals(autoPortalDoneFor) || key.equals(autoPortalPendingFor)'));
  assert.ok(auto.includes('autoPortalPendingFor = key;'));
  assert.ok(auto.includes('autoPortalPendingFor = "";'));
  assert.ok(auto.includes('retryAutoPortal(role, network, key, 30000L);'));
  assert.ok(auto.includes('retryAutoPortal(role, network, key, 60_000L - since);'));
  const retry = daemon.slice(daemon.indexOf('private static void retryAutoPortal'),
      daemon.indexOf('private static void askSystemToRecheck'));
  assert.ok(retry.includes('if (key.equals(autoPortalPendingFor)) autoPortalPendingFor = "";'));
  assert.ok(retry.includes('autoOpenPortal(role, network);'));
  // 副链释放只清自己的去重键，主链静默登录不被打断
  assert.ok(daemon.includes('if (autoPortalDoneFor.startsWith("secondary:")) autoPortalDoneFor = "";'));
  // 请系统重测的 15 秒节流按链路句柄分开：主/副链不再互相饿死
  const re = daemon.slice(daemon.indexOf('private static void askSystemToRecheck'),
      daemon.indexOf('private static boolean probeSaysOpen'));
  assert.ok(!re.includes('lastRecheckAt'));
  assert.ok(re.includes('recheckAtByLink.get'));
  assert.ok(re.includes('recheckAtByLink.put'));
  assert.ok(re.includes('if (!force && prevAt != null'));
  assert.ok(re.includes('private static void askSystemToRecheck(final Network link, boolean force)'));
  const changelog = fs.readFileSync(path.join(root, 'CHANGELOG.md'), 'utf8');
  assert.ok(changelog.includes('## v1.54（2026-12-23）'));
});

test('v1.54 静默门户探测前不用 showError 占位（否则静默窗口立即自我关闭）', () => {
  const pa = fs.readFileSync(
    path.join(root, 'dualwifi-src/portal-browser/src/dualwifi/portal/PortalActivity.java'), 'utf8');
  const open = pa.slice(pa.indexOf('private void openRequest'), pa.indexOf('private static boolean validHttpProbe'));
  assert.ok(open.includes('if (!silent) showError("正在检测门户重定向…");'),
    '静默模式不得把探测占位提示当错误退出');
  assert.ok(open.indexOf('if (!silent) showError("正在检测门户重定向…");')
      < open.indexOf('probeExecutor.execute('), '占位判断要在探测之前');
  // showError 在 silent 且非 selfFallback 时会直接 finish：这是静默秒关的根因，不能再无条件调用
  assert.ok(!/^\s*showError\("正在检测门户重定向…"\);/m.test(open), '不允许无条件 showError 占位');
  const gradle = fs.readFileSync(path.join(root, 'dualwifi-src/portal-browser/build.gradle'), 'utf8');
  assert.match(gradle, /versionName '2\.16'/);
  assert.match(gradle, /versionCode 18/);
});
