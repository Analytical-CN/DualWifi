(() => {
  'use strict';
  /* =========================================================================
   * 双频并联 · 面板脚本（2026-12-19 重写）
   *
   * 结构：
   *   1) 协议层：buildCommand 白名单 + 安全校验 + request/probeBridge（管理器桥接）——
   *      与旧版等价：命令名、参数顺序、错误翻译、调用约定记忆、只读重探全部保留。
   *   2) 数据层：readLink / renderStatus / readScan（唯一翻译点）、boot 单条命令 +
   *      localStorage 快照 + 双 rAF 首帧、加载动效延迟状态机、等待态自刷新。
   *   3) 视图层：底部标签（连接 / 诊断 / 设置）、主网卡、网络卡片列表（按签名复用）、
   *      诊断四段渲染、设置分段控件、密码底部 sheet、toast。
   * ========================================================================= */
  const $ = (id) => document.getElementById(id);
  const sides = ['primary', 'secondary'];
  const bandNames = { '1': '2.4 GHz', '2': '5 GHz' };
  const bandShort = { '1': '2.4G', '2': '5G' };
  const securityNames = new Map([
    ['saved', '已保存'], ['open', '开放'], ['wpa2', 'WPA2'], ['wpa3', 'WPA3'],
    ['owe', 'OWE'], ['unsupported', '暂不支持']
  ]);
  const secure = (value) => value === 'wpa2' || value === 'wpa3';
  const control = /[\u0000-\u001f\u007f-\u009f\u2028\u2029]/u;
  const loneSurrogate = /[\uD800-\uDFFF]/u;
  const validString = (value) => typeof value === 'string' && !control.test(value) && !loneSurrogate.test(value);
  const validSsid = (value) => validString(value) && new TextEncoder().encode(value).length <= 32;
  const validPackage = (value) => typeof value === 'string' && value.length <= 128
    && /^[A-Za-z0-9_]+(\.[A-Za-z0-9_]+)+$/.test(value);
  const command = '/system/bin/sh /data/adb/modules/dualwifi/webui.sh';
  const host = window.ksu;
  const hasBridge = !!host && typeof host.exec === 'function';

  // 兜底诊断：没被 catch 住的脚本错误也显示到页面上，并带上文件和行号。
  // 平板 WebView 没有控制台，报错只剩一句空话，没有位置就只能靠猜。
  const reportScriptError = (message, where) => {
    try {
      const el = document.getElementById('feedback');
      if (!el) return;
      el.textContent = '面板脚本出错：' + (message || '未知错误') + (where ? ' 〔' + where + '〕' : '');
      el.dataset.tone = 'error';
    } catch (_) {}
  };
  window.addEventListener('error', (event) => {
    reportScriptError(event.message, (event.filename || '').split('/').pop() + ':' + (event.lineno || 0));
  });
  window.addEventListener('unhandledrejection', (event) => {
    const r = event && event.reason;
    reportScriptError(r && r.message ? r.message : String(r), 'Promise');
  });

  /* ---------------------------------------------------------------------
   * 本地缓存（localStorage；读写失败一律吞掉，隐私模式/存储被禁时退化为现查）
   *   STYLE_KEY    : 管理器桥接调用约定（2/3 参）成功过一次就记住，开屏第一条命令
   *                  直接用，不再每次并发探测两条；约定失效时 request 清掉重探。
   *   SNAPSHOT_KEY : 上次成功的 status + scan 原始响应；开屏同步画出来，不等任何 exec，
   *                  随后再用 boot 命令刷新（技能：状态缓存先画缓存再刷新）。
   * --------------------------------------------------------------------- */
  const STYLE_KEY = 'dualwifi.bridgeStyle';
  const SNAPSHOT_KEY = 'dualwifi.snapshot.v1';
  const SNAPSHOT_MAX_AGE_MS = 24 * 60 * 60 * 1000;
  function loadBridgeStyle() {
    try {
      const v = Number(localStorage.getItem(STYLE_KEY));
      return v === 2 || v === 3 ? v : 0;
    } catch (_) { return 0; }
  }
  function rememberBridgeStyle(style) {
    try { localStorage.setItem(STYLE_KEY, String(style)); } catch (_) {}
  }
  function forgetBridgeStyle() {
    try { localStorage.removeItem(STYLE_KEY); } catch (_) {}
  }
  function loadSnapshot() {
    try {
      const raw = localStorage.getItem(SNAPSHOT_KEY);
      if (!raw) return null;
      const snap = JSON.parse(raw);
      if (!snap || typeof snap !== 'object' || !snap.status || !snap.scan) return null;
      if (Number(snap.ts) && Date.now() - Number(snap.ts) > SNAPSHOT_MAX_AGE_MS) return null;
      return snap;
    } catch (_) { return null; }
  }
  function rememberSnapshot() {
    if (!lastStatusData || !lastScanData) return;
    try {
      localStorage.setItem(SNAPSHOT_KEY, JSON.stringify({
        ts: Date.now(), status: lastStatusData, scan: lastScanData
      }));
    } catch (_) {}
  }
  let lastStatusData = null;
  let lastScanData = null;
  let bridgeStyle = loadBridgeStyle();

  /* ---------------------------------------------------------------------
   * 运行状态
   * --------------------------------------------------------------------- */
  let sequence = 0;
  let busy = false;
  let ready = false;
  let ownerBusy = false;
  const tabs = ['link', 'diag', 'features', 'settings'];
  const panelOf = { link: 'panel-link', diag: 'panel-diag', features: 'panel-features', settings: 'panel-settings' };
  // 显式持有标签/分段按钮引用：元素 id 都在页面里，脚本每个可交互控件都有引用。
  const tabEls = { link: $('tab-link'), diag: $('tab-diag'), features: $('tab-features'), settings: $('tab-settings') };
  const policyButtons = {
    system: $('primary-policy-system'), yield: $('primary-policy-yield'), takeover: $('primary-policy-takeover')
  };
  const ownerButtons = { system: $('portal-owner-system'), module: $('portal-owner-module') };
  let currentTab = 'link';
  const bands = ['1', '2'];
  const mac = /^([0-9a-f]{2}:){5}[0-9a-f]{2}$/i;
  const validPassword = (p, mode) => {
    if (!validString(p)) return false;
    const bytes = new TextEncoder().encode(p).length;
    return (bytes >= (mode === 'wpa3' ? 1 : 8) && bytes <= 63)
      || (mode === 'wpa2' && /^[a-f0-9]{64}$/i.test(p));
  };
  let links = [];
  let status = {};
  let rows = [];
  let scanned = false;
  let scanFailed = false;
  let scanTs = 0;
  let scanning = false;
  /** 首屏 boot 尚未回话（初始 true）。加载态 = booting || scanning。 */
  let booting = true;
  /** 加载动效只在等待超过 LOADING_SHOW_MS 才点亮（快路径不闪），结束/离开即撤。 */
  const LOADING_SHOW_MS = 280;
  let loadingTimer = 0;
  let loadingShown = false;
  const loadingNow = () => booting || scanning;
  /** 在「扩展 WLAN」标题下的细流光条上反映等待状态：只改 body 的一个标记，
   *  样式由表决定；定时器只在等待期间存在，结束就清，不是常驻轮询。 */
  function syncLoading() {
    if (!loadingNow()) {
      if (loadingTimer) { clearTimeout(loadingTimer); loadingTimer = 0; }
      if (loadingShown) {
        loadingShown = false;
        delete document.body.dataset.loading;
      }
      return;
    }
    if (loadingShown || loadingTimer) return;
    loadingTimer = setTimeout(() => {
      loadingTimer = 0;
      if (!loadingNow()) return;
      loadingShown = true;
      document.body.dataset.loading = '1';
    }, LOADING_SHOW_MS);
  }
  let pending = null;
  let portalMinTs = 0;
  let lastPortalTs = 0;
  /** 等待系统结果期间的自刷新定时器（见 syncWatch）。 */
  let watchTimer = 0;
  let portalOwner = 'system';
  /** 列表增量渲染：key（ssid|band|bssid）→ 已建好的行节点与上次行签名。
   *  面板没有定时轮询，刷新来自扫描返回 / 用户操作后的 render；同一套复用照样生效：
   *  没有变化的行不重建 DOM，滚动位置、焦点、读屏焦点都保住。 */
  const rowCache = new Map();
  /** 主网卡再按可见内容签名跳过 DOM 写入：等待/翻页刷新时主网信息通常没变。 */
  let heroRenderSig = '';

  /* ---------------------------------------------------------------------
   * 错误翻译表（后端每个已知错误码都要说人话；未知码原样带出来，不统一糊成一句）
   * --------------------------------------------------------------------- */
  const errorMessages = new Map([
    ['CLI unavailable', '模块执行组件不可用，请重新安装或更新模块。'],
    ['portal_owner_change_failed', '系统拒绝了这个操作。请重启模块后再试；仍不行就先用「系统窗口」。'],
    ['owner must be module or system', '门户登录窗口只有「系统」和「模块」两种，请刷新面板后重试。'],
    ['invalid portal target', '这个网络不支持从面板登录，请刷新后重试。'],
    ['expected one action', '面板与模块版本不匹配，请重新安装模块。'],
    ['band must be 1 or 2', '请选择支持的 2.4 GHz 或 5 GHz 接入点。'],
    ['password required', '请输入对应网络的 Wi-Fi 密码。'],
    ['unsupported security', '暂不支持该 Wi-Fi 的安全类型。'],
    ['Android scan cache unavailable', 'Android 无法读取扫描结果，请确认已开启 Wi-Fi。'],
    ['unknown action', '模块版本不支持点选连接，请更新模块。'],
    ['access point or security changed; rescan', '接入点或安全类型已变化，请重新扫描。'],
    ['access point not found; rescan', '这个网络现在扫不到了。模块已经自己重扫过一遍，请刷新列表后再点一次。'],
    ['portal access point changed; rescan', '接入点已变化，请刷新连接状态。'],
    ['invalid Wi-Fi password length', 'Wi-Fi 密码长度无效，请检查后重试。'],
    ['Android rejected network profile', 'Android 拒绝了网络配置，请检查 Wi-Fi 名称、安全类型和密码。'],
    ['Android rejected the primary connection request', 'Android 拒绝了主网连接请求，请在系统 Wi-Fi 设置中尝试。'],
    ['Android saved networks unavailable', 'Android 无法读取已保存的网络，请确认 Wi-Fi 已开启，或在系统 Wi-Fi 设置中尝试。'],
    ['daemon status unavailable', '服务状态不可用，请稍候刷新面板。'],
    ['daemon is not running', '模块服务未运行，请检查模块状态。'],
    ['primary band; switch it in system settings', '这是主网络的频段，面板不负责切换主网；请在系统 Wi-Fi 设置里更换主网络。'],
    ['portal login is not currently required', '这条链路当前不在线，请刷新后重试。'],
    ['primary portal login is not currently required', '主 Wi-Fi 当前不在线，请刷新后重试。'],
    ['secondary portal login is not currently required', '副 Wi-Fi 当前不在线，请刷新后重试。'],
    ['relay value must be on or off', '开关参数无效，请刷新面板后重试。'],
    ['primary policy value must be system, yield or takeover', '主链路策略参数无效，请刷新面板后重试。'],
    ['primary wifi not connected; connect it before takeover', '尚未连接主 WLAN，先在系统 Wi-Fi 设置里连上主网再选择「接管主链」。'],
    ['discovery_not_found', '没有发现局域网里的 FeedBooster：请确认服务端已启动，并与本机连在同一局域网。'],
    ['port must be 1024..65535', '端口需在 1024–65535 之间。'],
    ['invalid package name', '应用包名无效。'],
    ['app not installed', '设备上没有这个应用。'],
    ['too many apps', '最多选择 32 个应用。'],
    ['invalid tunnel host', '服务器地址无效：填域名或 IP，不带空格或端口。'],
    ['tunnel host required', '请先填写服务器地址并保存。'],
    ['tunnel port must be 1..65535', '服务器端口需在 1–65535 之间。'],
    ['tunnel local port must be 1024..65535', '本地代理端口需在 1024–65535 之间。'],
    ['tunnel token required', '请先填写访问令牌并保存。'],
    ['invalid tunnel token', '令牌只能包含字母、数字和 . _ ~ + / = -，最多 128 个字符。'],
    ['secondary fallback value must be on or off', '开关参数无效，请刷新面板后重试。'],
    ['tunnel capture value must be on or off', '开关参数无效，请刷新面板后重试。']
  ]);

  /* ---------------------------------------------------------------------
   * 协议层：命令白名单 + 安全校验（参数不放行就绝不进 shell）
   * --------------------------------------------------------------------- */
  const quote = (value) => "'" + value.replace(/'/g, "'\\''") + "'";
  function buildCommand(action, args) {
    switch (action) {
      case 'status': case 'status-deep':
        if (!args.length) return command + ' ' + action;
        break;
      // 开屏唯一一条命令：同时带回状态与扫描缓存（webui.sh 的 boot 快路径）。
      case 'boot':
        if (!args.length) return command + ' boot';
        break;
      // 只给"服务没跑"这一个场景用。模块侧会先核对 pid 身份再决定杀不杀，最后一定尝试拉起。
      case 'start':
        if (!args.length) return command + ' start';
        break;
      // fresh 才真的去扫，不带就走模块侧的缓存文件。
      // scan-start 只触发系统扫描（立刻返回），scan-read 只读当前缓存：
      // 拆成两条短命令，扫描等待期间面板命令通道不会被堵住。
      case 'scan':
        if (!args.length) return command + ' scan';
        if (args.length === 1 && args[0] === 'fresh') return command + ' scan fresh';
        break;
      case 'scan-start': case 'scan-read':
        if (!args.length) return command + ' ' + action;
        break;
      // 门户登录窗口归属。module / system 两值都必须在白名单内放行，
      // 否则面板先拒绝，用户会误以为是系统拒绝了他。
      case 'portal-owner':
        if (args.length === 1 && (args[0] === 'module' || args[0] === 'system')) {
          return command + ' portal-owner ' + args[0];
        }
        break;
      // 诊断：只读，把「选网 / 系统受理 / 链路 / 门户」四段分开说。
      case 'diagnose':
        if (!args.length) return command + ' diagnose';
        break;
      // 副链转发：本地代理出口 + 按 uid 分流。参数全部先校验再进 shell。
      case 'relay-proxy': case 'relay-split':
        if (args.length === 1 && (args[0] === 'on' || args[0] === 'off')) {
          return command + ' ' + action + ' ' + args[0];
        }
        break;
      case 'relay-port':
        if (args.length === 1 && /^[0-9]{4,5}$/.test(args[0])) {
          const port = Number(args[0]);
          if (port >= 1024 && port <= 65535) return command + ' relay-port ' + port;
        }
        break;
      case 'relay-add': case 'relay-remove':
        if (args.length === 1 && validPackage(args[0])) {
          return command + ' ' + action + " '" + args[0] + "'";
        }
        break;
      case 'applist':
        if (!args.length) return command + ' applist';
        break;
      // 多路径隧道：服务器地址/端口/令牌/本地端口全部由用户配置，先校验再进 shell。
      case 'tunnel-on': case 'tunnel-off':
        if (!args.length) return command + ' ' + action;
        break;
      case 'tunnel-config':
        if (args.length === 4) {
          const [host, port, token, localPort] = args;
          const hostOk = typeof host === 'string' && host.length <= 253
            && /^[A-Za-z0-9_:]([A-Za-z0-9._:-]{0,251}[A-Za-z0-9_:])?$/.test(host);
          const tokOk = token === '-' || (typeof token === 'string'
            && /^[A-Za-z0-9._~+/=-]{1,128}$/.test(token));
          const p = Number(port), lp = Number(localPort);
          if (hostOk && tokOk && /^[0-9]{1,5}$/.test(String(port)) && p >= 1 && p <= 65535
              && /^[0-9]{4,5}$/.test(String(localPort)) && lp >= 1024 && lp <= 65535) {
            return command + ' tunnel-config ' + quote(host) + ' ' + p + ' ' + quote(token) + ' ' + lp;
          }
        }
        break;
      case 'tunnel-capture':
        if (args.length === 1 && (args[0] === 'on' || args[0] === 'off')) {
          return command + ' tunnel-capture ' + args[0];
        }
        break;
      case 'tunnel-capture-add': case 'tunnel-capture-remove':
        if (args.length === 1 && validPackage(args[0])) {
          return command + ' ' + action + " '" + args[0] + "'";
        }
        break;
      case 'secondary-fallback':
        if (args.length === 1 && (args[0] === 'on' || args[0] === 'off')) {
          return command + ' secondary-fallback ' + args[0];
        }
        break;
      case 'primary-policy':
        if (args.length === 1 && ['system', 'yield', 'takeover'].includes(args[0])) {
          return command + ' primary-policy ' + args[0];
        }
        break;
      case 'tunnel-discover':
        if (!args.length) return command + ' tunnel-discover';
        break;
      // 支持开发：把随包二维码复制到相册（webui.sh 快路径，不起 JVM、不占守护通道）。
      case 'donate-save':
        if (!args.length) return command + ' donate-save';
        break;
      case 'portal':
        if (args.length === 5 && sides.includes(args[0]) && args[1] === 'browser'
            && validSsid(args[2]) && args[2] !== '' && mac.test(args[3]) && bands.includes(args[4])) {
          return command + ' portal ' + args.map(quote).join(' ');
        }
        break;
      case 'connect': {
        const [ssid, bssid, band, mode, password] = args;
        if (args.length === 5 && validSsid(ssid) && ssid !== '' && mac.test(bssid)
            && bands.includes(band) && ['open', 'wpa2', 'wpa3', 'owe'].includes(mode)
            && (password === '' || (secure(mode) && validPassword(password, mode)))) {
          return "printf '%s\\000' " + args.map(quote).join(' ') + ' | ' + command + ' connect';
        }
        break;
      }
    }
    throw new Error('面板拒绝了无效参数。');
  }

  function invoke(cmd, style, timeout) {
    return new Promise((resolve, reject) => {
      const callback = '__dualwifi_exec_' + (++sequence);
      let settled = false;
      const timer = setTimeout(() => finish(null, new Error('设备未及时回复。请刷新状态确认后再试，避免重复提交。')), timeout);
      function finish(result, error) {
        if (settled) return;
        settled = true;
        clearTimeout(timer);
        // 不许 delete：开屏的桥接探测是两路并发，另一路晚到还会调这个回调名；
        // 删掉会让管理器拿到 "not a function"、执行流程中断。留空函数接住即可，
        // 一次开屏只留一个，算不上泄漏。
        window[callback] = () => {};
        if (error) reject(error);
        else resolve(result);
      }
      window[callback] = (code, stdout) => finish({ code, stdout });
      const done = (value) => {
        if (typeof value === 'string') finish({ code: 0, stdout: value });
        else if (value && typeof value.stdout === 'string') finish({ code: value.errno ?? value.code ?? 0, stdout: value.stdout });
        else finish(null, new Error('管理器返回了无法识别的结果。'));
      };
      try {
        const result = style === 3 ? host.exec(cmd, '{}', callback) : host.exec(cmd, callback);
        if (result && typeof result.then === 'function') {
          result.then(done, () => finish(null, new Error('管理器无法执行模块命令。')));
        } else if (typeof result === 'string' && result !== '') {
          done(result);
        }
      } catch (_) {
        finish(null, new Error('管理器无法执行模块命令。'));
      }
    });
  }

  function parseReply(reply) {
    let data;
    try { data = JSON.parse(reply.stdout); } catch (_) {
      throw new Error('模块未返回有效结果，请检查模块是否已更新并启用。');
    }
    if (!data || typeof data.ok !== 'boolean') throw new Error('模块返回格式不兼容，请更新模块。');
    return data;
  }

  /** 两路并发问一次"管理器是哪种调用约定"，谁先回来用谁的。
   *  只用于开屏第一条只读命令，连接/门户类命令绝不重复发。
   *  并发而不是串行试探：碰上旧版约定时，串行要白等满一个超时才换约定。 */
  function probeBridge(cmd) {
    return new Promise((resolve, reject) => {
      let settled = false;
      let failures = 0;
      const finish = (value, error) => {
        if (settled) return;
        settled = true;
        if (error) reject(error); else resolve(value);
      };
      const failed = (error) => { if (++failures >= 2) finish(null, error); };
      for (const style of [3, 2]) {
        invoke(cmd, style, 4500).then((reply) => {
          let parsed;
          try { parsed = parseReply(reply); } catch (error) { failed(error); return; }
          bridgeStyle = style;
          rememberBridgeStyle(style);
          finish([reply, parsed]);
        }, failed);
      }
    });
  }

  async function request(action, args = [], timeout) {
    const cmd = buildCommand(action, args);
    let reply, data;
    const readable = action === 'status' || action === 'boot' || action === 'scan' || action === 'scan-read';
    if (!bridgeStyle && readable) {
      [reply, data] = await probeBridge(cmd);
    } else {
      try {
        reply = await invoke(cmd, bridgeStyle, timeout ?? (action === 'connect' ? 45000 : 22000));
        data = parseReply(reply);
      } catch (error) {
        // 记住的调用约定失效（典型：管理器升级换了约定）：清掉记忆、重新竞速一次。
        // 只对只读命令重试；连接/门户这类写操作绝不自动重发，避免重复提交。
        if (!readable || !bridgeStyle) throw error;
        bridgeStyle = 0;
        forgetBridgeStyle();
        [reply, data] = await probeBridge(cmd);
      }
    }
    const passwordRequired = (args[4] === '' && data.error === 'invalid Wi-Fi password length')
      || data.error === 'password_required' || data.code === 'password_required'
      || data.status === 'password_required' || data.password_required === true;
    if (action === 'connect' && passwordRequired) return { passwordRequired: true };
    // Never display raw module errors, shell arguments or stderr.
    if (!data.ok) {
      // 后端每个 ok:false 都要能说清楚：已知码翻译成人话，未知码原样带出来，
      // 别统一成「设备拒绝了请求」，否则用户和开发者都无从下手。
      const code = typeof data.error === 'string' ? data.error : '';
      if (code.indexOf('internal:') === 0) {
        throw new Error('模块内部出错（' + code + '），请重启模块后再试。');
      }
      throw new Error(errorMessages.get(code)
        || ('设备拒绝了请求（' + (code || '无错误码') + '）。请把括号里这段告诉开发者。'));
    }
    if (Number(reply.code) !== 0) throw new Error('模块命令异常结束，请刷新状态确认。');
    return data;
  }

  /** 把数据请求推到首帧之后：双 rAF 让浏览器先把当前画面（快照/静态空态）真正画出去，
   *  再发起需要起 shell 的 exec。最多等 150ms 兜底（页面隐藏时 rAF 会停）。 */
  function nextPaint() {
    return new Promise((resolve) => {
      let done = false;
      const go = () => { if (!done) { done = true; resolve(); } };
      try { requestAnimationFrame(() => requestAnimationFrame(go)); } catch (_) { go(); }
      setTimeout(go, 150);
    });
  }

  const bssidOf = (value) => typeof value === 'string' && mac.test(value) ? value.toLowerCase() : '';
  /** 把毫秒差说成人话。只用于"这份记录多久以前"这类说明，不参与任何判断。 */
  function humanAge(ms) {
    const sec = Math.round(ms / 1000);
    if (sec < 90) return sec + ' 秒';
    const min = Math.round(sec / 60);
    if (min < 90) return min + ' 分钟';
    return Math.round(min / 60) + ' 小时';
  }

  /* ---------------------------------------------------------------------
   * 通用视图辅助：feedback / toast / badge / 标签页 / 控件禁用
   * --------------------------------------------------------------------- */
  function feedback(text, error = false) {
    $('feedback').textContent = text;
    $('feedback').dataset.tone = error ? 'error' : '';
  }
  function badge(text, tone) {
    $('device-state').textContent = text;
    $('device-state').dataset.tone = tone;
  }
  /** 轻量局部确认（成功切换 / 刷新完成）；错误仍走 feedback 条，避免两处重复。 */
  let toastTimer = 0;
  function toast(message) {
    const el = $('toast');
    if (!el) return;
    el.textContent = message;
    el.classList.add('show');
    clearTimeout(toastTimer);
    toastTimer = setTimeout(() => { el.classList.remove('show'); toastTimer = 0; }, 2400);
  }
  function switchTab(name) {
    if (!tabs.includes(name) || name === currentTab) return;
    currentTab = name;
    $('tabs').dataset.tab = name;
    // 已经选过分流应用时，顺手补一次应用名称（有 5 分钟缓存；不选应用的用户零开销）。
    if ((name === 'features' || name === 'settings') && (relayApplications().length || captureApplications().length)) ensureAppCatalog().catch(() => {});
    for (const item of tabs) {
      const on = item === name;
      tabEls[item].setAttribute('aria-selected', on ? 'true' : 'false');
      tabEls[item].tabIndex = on ? 0 : -1;
      $(panelOf[item]).hidden = !on;
    }
  }
  /** controls 写入的都是 busy/ready/scanning/ownerBusy + 动态行重建后的状态；
   *  同一签名重复调用（每次 status 刷新都会走 render→controls）直接返回，省掉
   *  querySelectorAll 与二十多次 DOM 属性写入。动态列表变动会递增 controlsEpoch。 */
  let controlsSig = '';
  let controlsEpoch = 0;
  function controls() {
    const sig = [busy, ready, scanning, ownerBusy, controlsEpoch].join('|');
    if (sig === controlsSig) return;
    controlsSig = sig;
    // 扫描状态只做视觉/禁用；加载流光条看 body[data-loading]（延迟 280ms 才亮）。
    document.body.dataset.scanning = scanning ? '1' : '0';
    // 扫描期间也禁用「刷新」：开屏首扫是静默跑的，不禁用的话用户点一下就会
    // 和正在跑的那一轮并发，设备上同时起两个扫描，谁的结果先回来都不一定。
    $('scan').disabled = busy || !ready || scanning;
    $('scan').classList.toggle('busy', scanning);
    // 诊断只读，扫描时也能问：它看的是阶段与扫描缓存，不会打断任何流程。
    $('diagnose').disabled = busy || !ready;
    $('diagnose-run').disabled = busy || !ready;
    for (const el of document.querySelectorAll('[data-network-action]')) {
      el.disabled = busy || !ready || el.dataset.networkAction === 'unavailable';
    }
    $('primary-portal').disabled = busy || !ready;
    for (const el of [ownerButtons.system, ownerButtons.module]) {
      if (el) el.disabled = busy || !ready || ownerBusy;
    }
    for (const id of ['proxy-toggle', 'split-toggle', 'proxy-port', 'proxy-port-save', 'split-add',
      'tunnel-toggle', 'tunnel-host', 'tunnel-port', 'tunnel-token', 'tunnel-local-port', 'tunnel-save',
      'tunnel-discover', 'capture-toggle', 'capture-add', 'fallback-toggle', 'sup-save',
      'primary-policy-system', 'primary-policy-yield', 'primary-policy-takeover']) {
      const el = $(id);
      if (el) el.disabled = busy || !ready;
    }
    for (const el of document.querySelectorAll('[data-split-remove], [data-capture-remove], .app-row')) {
      el.disabled = busy || !ready;
    }
    $('connect-password').disabled = busy || !ready;
    $('password').disabled = busy || !ready;
    $('cancel-password').disabled = busy;
  }
  async function operate(start, work) {
    if (busy || !hasBridge) return;
    busy = true;
    controls();
    feedback(start);
    try { await work(); } catch (error) {
      // 诊断用：把出错位置一并显示。没有位置就只能靠猜，带上文件行号才能一眼定位。
      let at = '';
      try {
        const lines = String(error && error.stack || '').split('\n');
        if (lines[1]) at = lines[1].trim().replace(/^at\s+/, '').replace(/https?:\/\/[^/]+\//, '');
      } catch (_) {}
      feedback(error && error.message ? error.message + (at ? ' 〔' + at + '〕' : '') : String(error), true);
    }
    finally { busy = false; controls(); }
  }

  const portalOutcomes = new Set(['该链路已断开或已不需要登录', '已请求打开系统登录页',
    '系统未能打开登录页，请在 Android Wi-Fi 设置中尝试', '已请求打开内置门户浏览器',
    '已更新门户浏览器并打开', '该链路已断开，请刷新后重试',
    '系统此时没有把这条链路标为待登录，请改用网页登录（内置浏览器）',
    '未能打开门户浏览器，请确认已安装独立 APK，或改用系统登录',
    '未能打开门户浏览器，请重启模块后再试，或改用系统登录',
    '未能处理门户登录请求，请重试', '所选 Wi-Fi 已切换或断开，请刷新后重试']);

  /** 门户登录交给谁。只改本地显示，真正的开关在守护+CLI 那侧（系统门户 intent 的默认处理者）。 */
  function renderPortalOwner(value) {
    const mine = value === 'module';
    portalOwner = mine ? 'module' : 'system';
    const seg = $('portal-owner-seg');
    if (seg) seg.dataset.owner = portalOwner;
    for (const [btn, owner] of [[ownerButtons.system, 'system'], [ownerButtons.module, 'module']]) {
      if (btn) btn.setAttribute('aria-checked', owner === portalOwner ? 'true' : 'false');
    }
    const hint = $('portal-owner-hint');
    if (hint) {
      hint.hidden = !mine;
      hint.textContent = mine
        ? '需要登录时自动打开模块自带浏览器：它从密码保险箱里把账号填好，点一下即可登录。系统登录窗保留，可随时切回。'
        : '';
    }
    controls();
  }

  /* ---------------------------------------------------------------------
   * 副链转发：本地代理开关/端口、按应用分流列表、应用选择 sheet
   *  状态真源 = status.relay（守护写入）；命令返回值只用于立刻回显配置，随后单次 status 校准。
   *  空闲时没有额外轮询：只有用户操作后才排一次 1 秒后的校准请求。
   * --------------------------------------------------------------------- */
  let relay = { proxyEnabled: false, port: 1080, proxyRunning: false,
    splitEnabled: false, splitActive: false, splitUidCount: 0, apps: [], error: '' };
  let relaySig = '';
  let splitAppsSig = '';
  let appCatalog = null;
  let appCatalogAt = 0;
  let appCatalogLoading = null;
  let appQuery = '';
  let appSheetOpen = false;
  let appReturnFocus = null;
  let relayRefreshTimer = 0;
  const APP_CATALOG_TTL_MS = 5 * 60 * 1000;
  let tunnel = { enabled: false, host: '', port: 0, localPort: 1081, hasToken: false,
    state: 'off', paths: 0, localRunning: false, error: '',
    captureEnabled: false, captureApps: [], captureActive: false, captureUidCount: 0, captureError: '' };
  let tunnelSig = '';
  let fallback = { enabled: false, active: false };
  let fallbackSig = '';
  let primaryControl = { policy: 'system', lockSsid: '', lockBand: 0 };
  let primaryControlSig = '';
  let captureAppsSig = '';
  let appSheetTarget = 'relay';
  function readTunnel(value) {
    const t = value && typeof value === 'object' ? value : {};
    const hostOk = (h) => typeof h === 'string' && h.length <= 253
      && (h === '' || /^[A-Za-z0-9_:]([A-Za-z0-9._:-]{0,251}[A-Za-z0-9_:])?$/.test(h));
    const portOk = Number.isSafeInteger(t.port) && t.port >= 1 && t.port <= 65535;
    const localOk = Number.isSafeInteger(t.localPort) && t.localPort >= 1024 && t.localPort <= 65535;
    return {
      enabled: t.enabled === true,
      host: hostOk(t.host) ? t.host : '',
      port: portOk ? t.port : 0,
      localPort: localOk ? t.localPort : 1081,
      hasToken: t.hasToken === true,
      state: ['off', 'connecting', 'up', 'error'].includes(t.state) ? t.state : 'off',
      paths: Number.isSafeInteger(t.paths) && t.paths >= 0 ? t.paths : 0,
      localRunning: t.localRunning === true,
      error: typeof t.error === 'string' ? t.error : '',
      captureEnabled: t.capture === true,
      captureApps: Array.isArray(t.captureApps)
        ? t.captureApps.filter((p) => validPackage(p)) : [],
      captureActive: t.captureActive === true,
      captureUidCount: Number.isSafeInteger(t.captureUidCount) ? t.captureUidCount : 0,
      captureError: typeof t.captureError === 'string' ? t.captureError : ''
    };
  }
  function captureApplications() { return Array.isArray(tunnel.captureApps) ? tunnel.captureApps : []; }
  function renderCaptureApps() {
    const apps = captureApplications();
    const sig = apps.join('\n') + '|' + (appCatalog ? '1' : '0');
    $('capture-empty').hidden = apps.length > 0;
    if (sig === captureAppsSig) return;
    captureAppsSig = sig;
    controlsEpoch += 1;
    const list = $('capture-apps');
    list.textContent = '';
    for (const pkg of apps) {
      const entry = appEntry(pkg);
      const li = document.createElement('li');
      const info = text('div', '', 'split-app-info');
      info.append(text('span', entry.label || pkg, 'split-app-name'), text('span', pkg, 'split-app-pkg'));
      const remove = text('button', '移除', 'btn ghost sm');
      remove.type = 'button';
      remove.dataset.captureRemove = pkg;
      remove.setAttribute('aria-label', '移除接管 ' + (entry.label || pkg));
      li.append(info, remove);
      list.append(li);
    }
  }
  function renderTunnel() {
    const sig = [tunnel.enabled, tunnel.host, tunnel.port, tunnel.localPort, tunnel.hasToken,
      tunnel.state, tunnel.paths, tunnel.localRunning, tunnel.error,
      tunnel.captureEnabled, tunnel.captureActive, tunnel.captureUidCount, tunnel.captureError,
      captureApplications().join('\u0001')].join('|');
    if (sig === tunnelSig) { renderCaptureApps(); return; }
    tunnelSig = sig;
    $('tunnel-toggle').setAttribute('aria-checked', tunnel.enabled ? 'true' : 'false');
    const hostInput = $('tunnel-host');
    const portInput = $('tunnel-port');
    const localInput = $('tunnel-local-port');
    const tokenInput = $('tunnel-token');
    if (document.activeElement !== hostInput) hostInput.value = tunnel.host;
    if (document.activeElement !== portInput) portInput.value = tunnel.port ? String(tunnel.port) : '';
    if (document.activeElement !== localInput) localInput.value = String(tunnel.localPort);
    tokenInput.placeholder = tunnel.hasToken ? '已保存令牌；留空保持不变' : '首次填写';
    let text;
    if (!tunnel.enabled) text = '已关闭';
    else if (tunnel.state === 'up') text = '运行中 · ' + tunnel.paths + ' 条路径 · 127.0.0.1:' + tunnel.localPort;
    else if (tunnel.state === 'error') text = '已开启，启动失败';
    else if (tunnel.state === 'connecting') text = '已开启，正在连接服务器…';
    else text = '已开启，等待守护进程启动';
    $('tunnel-state').textContent = text;
    const err = tunnel.error || '';
    $('tunnel-error').hidden = !err;
    $('tunnel-error').textContent = err;
    $('capture-toggle').setAttribute('aria-checked', tunnel.captureEnabled ? 'true' : 'false');
    let ctext;
    if (!tunnel.captureEnabled) ctext = '已关闭';
    else if (tunnel.captureError) ctext = '已开启，未生效（见下方原因）';
    else if (tunnel.captureActive) ctext = '已生效 · ' + tunnel.captureUidCount + ' 个应用经 TUN';
    else if (!tunnel.enabled) ctext = '已开启，等待多路径隧道开启';
    else ctext = '已开启，等待隧道连通所选应用';
    $('capture-state').textContent = ctext;
    const cerr = tunnel.captureError || '';
    $('capture-error').hidden = !cerr;
    $('capture-error').textContent = cerr;
    renderCaptureApps();
  }
  function applyTunnelReply(reply) {
    const next = readTunnel(reply && reply.tunnel);
    tunnel = Object.assign({}, tunnel, {
      enabled: next.enabled, host: next.host, port: next.port, localPort: next.localPort,
      hasToken: next.hasToken, error: '',
      captureEnabled: next.captureEnabled, captureApps: next.captureApps
    });
    tunnelSig = '';
    renderTunnel();
    scheduleRelayRefresh();
  }
  function tunnelFormError(message, input) {
    tunnel = Object.assign({}, tunnel, { error: message });
    tunnelSig = '';
    renderTunnel();
    if (input && typeof input.focus === 'function') input.focus();
  }
  function saveTunnel() {
    if (busy || !hasBridge || !ready) return;
    const host = String($('tunnel-host').value || '').trim();
    const portRaw = String($('tunnel-port').value || '').trim();
    const localRaw = String($('tunnel-local-port').value || '').trim();
    const token = String($('tunnel-token').value || '');
    if (!/^[A-Za-z0-9_:]([A-Za-z0-9._:-]{0,251}[A-Za-z0-9_:])?$/.test(host)) {
      return tunnelFormError('服务器地址无效：填域名或 IP（不带端口/空格）。', $('tunnel-host'));
    }
    const port = Number(portRaw);
    if (!/^[0-9]{1,5}$/.test(portRaw) || port < 1 || port > 65535) {
      return tunnelFormError('服务器端口需在 1–65535 之间。', $('tunnel-port'));
    }
    const localPort = Number(localRaw);
    if (!/^[0-9]{4,5}$/.test(localRaw) || localPort < 1024 || localPort > 65535) {
      return tunnelFormError('本地代理端口需在 1024–65535 之间。', $('tunnel-local-port'));
    }
    if (token !== '' && !/^[A-Za-z0-9._~+/=-]{1,128}$/.test(token)) {
      return tunnelFormError('令牌只能包含字母、数字和 . _ ~ + / = -，最多 128 个字符。', $('tunnel-token'));
    }
    if (token === '' && !tunnel.hasToken) {
      return tunnelFormError('首次配置需要填写访问令牌（与服务端启动时一致）。', $('tunnel-token'));
    }
    return operate('正在保存隧道配置…', async () => {
      const reply = await request('tunnel-config', [host, String(port), token || '-', String(localPort)]);
      applyTunnelReply(reply);
      $('tunnel-token').value = '';
      toast('隧道配置已保存');
    });
  }
  function toggleTunnel() {
    if (busy || !hasBridge || !ready) return;
    const next = !tunnel.enabled;
    if (next && (!tunnel.host || !tunnel.port || !tunnel.hasToken)) {
      return tunnelFormError('请先填写服务器地址、端口和令牌并保存，再开启隧道。', $('tunnel-host'));
    }
    operate(next ? '正在开启多路径隧道…' : '正在关闭多路径隧道…', async () => {
      const reply = await request(next ? 'tunnel-on' : 'tunnel-off');
      applyTunnelReply(reply);
      toast(next ? '多路径隧道已开启' : '多路径隧道已关闭');
    });
  }

  function discoverTunnel() {
    if (busy || !hasBridge || !ready) return;
    return operate('正在搜索局域网里的 FeedBooster…', async () => {
      const reply = await request('tunnel-discover', [], 6000);
      if (!reply || !reply.host || !reply.port) {
        throw new Error('没有发现局域网里的 FeedBooster：请确认服务端已启动，并与本机连在同一局域网。');
      }
      $('tunnel-host').value = reply.host;
      $('tunnel-port').value = String(reply.port);
      feedback('已发现 ' + reply.host + ':' + reply.port + '，请填写访问令牌后保存配置。');
      toast('已发现服务器 ' + reply.host + ':' + reply.port);
    });
  }

  function readFallback(value) {
    const f = value && typeof value === 'object' ? value : {};
    return { enabled: f.enabled === true, active: f.active === true };
  }
  function renderFallback() {
    const sig = fallback.enabled + '|' + fallback.active;
    if (sig === fallbackSig) return;
    fallbackSig = sig;
    $('fallback-toggle').setAttribute('aria-checked', fallback.enabled ? 'true' : 'false');
    $('fallback-state').textContent = !fallback.enabled ? '已关闭（只等所选网络）'
      : fallback.active ? '已开启 · 正在用临时网络顶着，所选回来即切回' : '已开启 · 等不到所选时会临时换网';
  }
  function toggleFallback() {
    if (busy || !hasBridge || !ready) return;
    const next = !fallback.enabled;
    operate(next ? '正在开启临时换网…' : '正在关闭临时换网…', async () => {
      const reply = await request('secondary-fallback', [next ? 'on' : 'off']);
      fallback = { enabled: reply && reply.secondaryFallback === true, active: next ? fallback.active : false };
      fallbackSig = '';
      renderFallback();
      toast(next ? '已开启：等不到所选网络时先连其它网络' : '已关闭：只等所选网络');
      scheduleRelayRefresh();
    });
  }

  const PRIMARY_POLICY_LABEL = { system: '跟随系统', yield: '撞频让位', takeover: '接管主链' };
  function readPrimaryControl(raw) {
    const pc = raw && typeof raw.primaryControl === 'object' ? raw.primaryControl : {};
    const policy = ['system', 'yield', 'takeover'].includes(pc.policy)
      ? pc.policy : 'system';
    return {
      policy,
      lockSsid: typeof pc.lockSsid === 'string' ? pc.lockSsid : '',
      lockBand: Number.isSafeInteger(pc.lockBand) ? pc.lockBand : 0
    };
  }
  function renderPrimaryPolicy() {
    const sig = [primaryControl.policy, primaryControl.lockSsid, primaryControl.lockBand].join('|');
    if (sig === primaryControlSig) return;
    primaryControlSig = sig;
    const seg = $('primary-policy-seg');
    if (seg) seg.dataset.policy = primaryControl.policy;
    for (const policy of ['system', 'yield', 'takeover']) {
      const btn = policyButtons[policy];
      if (btn) btn.setAttribute('aria-checked', policy === primaryControl.policy ? 'true' : 'false');
    }
    const lockName = $('primary-lock-name');
    if (lockName) {
      lockName.textContent = primaryControl.lockSsid
        ? primaryControl.lockSsid + (bandShort[String(primaryControl.lockBand)] ? '（' + bandShort[String(primaryControl.lockBand)] + '）' : '')
        : '尚未锁定';
    }
    const hint = $('primary-policy-hint');
    if (hint) {
      const msg = primaryControl.policy === 'takeover'
        ? (primaryControl.lockSsid
          ? '已接管主链：固定连接 ' + primaryControl.lockSsid + '；系统换到别的 Wi-Fi 时模块会切回（锁定网络当前扫不到时先保留现状）。'
          : '尚未锁定主链：请先连上主 WLAN，再切到「接管主链」。')
        : primaryControl.policy === 'yield'
          ? '撞频让位：主网换到与副链同频段时，模块先释放副链并在互补频段重建，主网仍由系统自由选择。'
          : '跟随系统：不主动干预主网，副链被系统拆掉后自动重建（旧行为）。';
      hint.hidden = false;
      hint.textContent = msg;
    }
  }
  function setPrimaryPolicy(next) {
    if (busy || !hasBridge || !ready) return;
    if (!['system', 'yield', 'takeover'].includes(next) || next === primaryControl.policy) return;
    return operate('正在切换主链路策略…', async () => {
      const reply = await request('primary-policy', [next]);
      primaryControl = readPrimaryControl({ primaryControl: reply.primaryControl });
      primaryControlSig = '';
      renderPrimaryPolicy();
      toast('主链路策略已切换为「' + PRIMARY_POLICY_LABEL[next] + '」');
      scheduleRelayRefresh();
    });
  }

  function toggleCapture() {
    if (busy || !hasBridge || !ready) return;
    const next = !tunnel.captureEnabled;
    operate(next ? '正在开启 TUN 接管…' : '正在关闭 TUN 接管…', async () => {
      const reply = await request('tunnel-capture', [next ? 'on' : 'off']);
      applyTunnelReply(reply);
      toast(next ? '已开启 TUN 接管' : '已关闭 TUN 接管');
    });
  }

  function readRelay(value, running) {
    const r = value && typeof value === 'object' ? value : {};
    const portOk = Number.isSafeInteger(r.port) && r.port >= 1024 && r.port <= 65535;
    return {
      proxyEnabled: r.proxyEnabled === true,
      port: portOk ? r.port : 1080,
      proxyRunning: r.proxyRunning === true && running === true,
      splitEnabled: r.splitEnabled === true,
      splitActive: r.splitActive === true && running === true,
      splitUidCount: Number.isSafeInteger(r.splitUidCount) ? r.splitUidCount : 0,
      apps: Array.isArray(r.apps) ? r.apps.filter((p) => validPackage(p)) : [],
      error: typeof r.error === 'string' ? r.error : ''
    };
  }
  function relayApplications() { return Array.isArray(relay.apps) ? relay.apps : []; }
  function appEntry(pkg) {
    if (appCatalog) {
      const hit = appCatalog.find((app) => app.package === pkg);
      if (hit) return hit;
    }
    return { package: pkg, label: pkg };
  }
  function renderSplitApps() {
    const apps = relayApplications();
    const sig = apps.join('\n') + '|' + (appCatalog ? '1' : '0');
    $('split-empty').hidden = apps.length > 0;
    if (sig === splitAppsSig) return;
    splitAppsSig = sig;
    controlsEpoch += 1;
    const list = $('split-apps');
    list.textContent = '';
    for (const pkg of apps) {
      const entry = appEntry(pkg);
      const li = document.createElement('li');
      const info = text('div', '', 'split-app-info');
      info.append(text('span', entry.label || pkg, 'split-app-name'), text('span', pkg, 'split-app-pkg'));
      const remove = text('button', '移除', 'btn ghost sm');
      remove.type = 'button';
      remove.dataset.splitRemove = pkg;
      remove.setAttribute('aria-label', '移除 ' + (entry.label || pkg));
      li.append(info, remove);
      list.append(li);
    }
  }
  function renderRelay() {
    const apps = relayApplications();
    const sig = [relay.proxyEnabled, relay.port, relay.proxyRunning, relay.splitEnabled,
      relay.splitActive, relay.error, apps.join('\u0001')].join('|');
    if (sig !== relaySig) {
      relaySig = sig;
      $('proxy-toggle').setAttribute('aria-checked', relay.proxyEnabled ? 'true' : 'false');
      $('split-toggle').setAttribute('aria-checked', relay.splitEnabled ? 'true' : 'false');
      const portInput = $('proxy-port');
      if (document.activeElement !== portInput) portInput.value = String(relay.port);
      $('proxy-state').textContent = !relay.proxyEnabled ? '已关闭'
        : relay.proxyRunning ? '运行中 · 127.0.0.1:' + relay.port
          : '已开启，等待扩展 WLAN 通过验证后启用';
      $('split-state').textContent = !relay.splitEnabled ? '已关闭'
        : !apps.length ? '已开启，尚未选择应用'
          : relay.splitActive ? '已生效 · ' + apps.length + ' 个应用'
            : '已开启，等待扩展 WLAN 通过验证后生效';
      const err = relay.error || '';
      $('relay-error').hidden = !err;
      $('relay-error').textContent = err;
    }
    renderSplitApps();
  }
  function scheduleRelayRefresh() {
    if (relayRefreshTimer) return;
    relayRefreshTimer = setTimeout(() => {
      relayRefreshTimer = 0;
      if (busy || document.visibilityState !== 'visible'
        || (currentTab !== 'features' && currentTab !== 'settings')) return;
      request('status', [], 5000).then((data) => {
        try { renderStatus(data); render(); } catch (_) {}
      }, () => {});
    }, 1000);
  }
  /** 命令返回的是配置；先本地回显（保留运行态），再由一次 status 校准真实运行态。 */
  function applyRelayReply(reply) {
    const next = readRelay(reply && reply.relay, false);
    relay = Object.assign({}, relay, {
      proxyEnabled: next.proxyEnabled, port: next.port,
      splitEnabled: next.splitEnabled, apps: next.apps, error: ''
    });
    relaySig = '';
    renderRelay();
    scheduleRelayRefresh();
  }
  function ensureAppCatalog(force = false) {
    if (!force && appCatalog && Date.now() - appCatalogAt < APP_CATALOG_TTL_MS) return Promise.resolve(appCatalog);
    if (appCatalogLoading) return appCatalogLoading;
    appCatalogLoading = request('applist', [], 12000).then((data) => {
      const list = Array.isArray(data.apps) ? data.apps.filter((a) => a && validPackage(a.package)) : [];
      appCatalog = list.map((a) => ({
        package: a.package,
        label: typeof a.label === 'string' && a.label ? a.label : a.package,
        uid: Number.isSafeInteger(a.uid) ? a.uid : null
      }));
      appCatalogAt = Date.now();
      appCatalogLoading = null;
      splitAppsSig = '';
      captureAppsSig = '';
      renderSplitApps();
      renderCaptureApps();
      if (appSheetOpen) renderAppCandidates();
      return appCatalog;
    }, (error) => { appCatalogLoading = null; throw error; });
    return appCatalogLoading;
  }
  function renderAppCandidates() {
    const list = $('app-candidates');
    list.textContent = '';
    controlsEpoch += 1;
    if (!appCatalog) {
      list.append(text('li', '正在读取应用列表…', 'app-empty'));
      return;
    }
    const q = appQuery.trim().toLowerCase();
    const items = appCatalog.filter((a) => !q
      || a.label.toLowerCase().includes(q) || a.package.toLowerCase().includes(q));
    if (!items.length) {
      list.append(text('li', '没有匹配的应用。', 'app-empty'));
      return;
    }
    const selected = new Set(appSheetTarget === 'capture' ? captureApplications() : relayApplications());
    for (const app of items) {
      const li = document.createElement('li');
      const row = document.createElement('button');
      row.type = 'button';
      row.className = 'app-row';
      row.setAttribute('role', 'checkbox');
      row.setAttribute('aria-checked', selected.has(app.package) ? 'true' : 'false');
      row.dataset.appToggle = app.package;
      row.disabled = busy || !ready;
      const check = text('span', '✓', 'app-check');
      check.setAttribute('aria-hidden', 'true');
      const wrap = text('span', '', 'app-label');
      wrap.append(text('b', app.label), text('span', app.package));
      row.append(check, wrap);
      li.append(row);
      list.append(li);
    }
  }
  function openApps(target) {
    if (busy || !hasBridge || !ready) return;
    appSheetTarget = target === 'capture' ? 'capture' : 'relay';
    $('app-title').textContent = appSheetTarget === 'capture' ? '选择要接管的应用' : '选择应用';
    $('app-desc').textContent = appSheetTarget === 'capture'
      ? '列出已授予网络权限的应用；点选即加/移除接管名单（普通应用生效，系统应用会被忽略）。'
      : '列出已授予网络权限的应用；点选即保存，再点一次移除。';
    appSheetOpen = true;
    appReturnFocus = document.activeElement;
    appQuery = '';
    $('app-search').value = '';
    $('app-list-error').hidden = true;
    $('app-layer').hidden = false;
    document.body.dataset.sheet = '1';
    $('app').inert = true;
    renderAppCandidates();
    $('app-search').focus();
    ensureAppCatalog().catch((error) => {
      if (!appSheetOpen) return;
      $('app-list-error').textContent = error && error.message ? error.message : '应用列表读取失败。';
      $('app-list-error').hidden = false;
      $('app-candidates').textContent = '';
      $('app-candidates').append(text('li', '应用列表不可用，请关闭后重试。', 'app-empty'));
    });
  }
  function closeApps(restoreFocus = true) {
    if (!appSheetOpen) return;
    appSheetOpen = false;
    $('app-layer').hidden = true;
    delete document.body.dataset.sheet;
    $('app').inert = false;
    $('app-candidates').textContent = '';
    if (restoreFocus && appReturnFocus && typeof appReturnFocus.focus === 'function') appReturnFocus.focus();
    appReturnFocus = null;
  }
  async function toggleSplitApp(pkg) {
    if (busy || !hasBridge || !ready || !validPackage(pkg)) return;
    const capture = appSheetTarget === 'capture';
    const adding = !(capture ? captureApplications() : relayApplications()).includes(pkg);
    busy = true;
    controls();
    try {
      if (capture) {
        const reply = await request(adding ? 'tunnel-capture-add' : 'tunnel-capture-remove', [pkg]);
        applyTunnelReply(reply);
      } else {
        const reply = await request(adding ? 'relay-add' : 'relay-remove', [pkg]);
        applyRelayReply(reply);
      }
      $('app-list-error').hidden = true;
      toast((adding ? '已添加：' : '已移除：') + (appEntry(pkg).label || pkg));
    } catch (error) {
      $('app-list-error').textContent = error && error.message ? error.message : String(error);
      $('app-list-error').hidden = false;
    } finally {
      busy = false;
      controls();
      renderAppCandidates();
    }
  }
  function toggleProxy() {
    if (busy || !hasBridge || !ready) return;
    const next = !relay.proxyEnabled;
    operate(next ? '正在开启本地代理…' : '正在关闭本地代理…', async () => {
      const reply = await request('relay-proxy', [next ? 'on' : 'off']);
      applyRelayReply(reply);
      toast(next ? '本地代理已开启' : '本地代理已关闭');
    });
  }
  function toggleSplit() {
    if (busy || !hasBridge || !ready) return;
    const next = !relay.splitEnabled;
    operate(next ? '正在开启按应用分流…' : '正在关闭按应用分流…', async () => {
      const reply = await request('relay-split', [next ? 'on' : 'off']);
      applyRelayReply(reply);
      toast(next ? '按应用分流已开启' : '按应用分流已关闭');
    });
  }
  function saveProxyPort() {
    if (busy || !hasBridge || !ready) return;
    const input = $('proxy-port');
    const raw = String(input.value || '').trim();
    const port = Number(raw);
    if (!/^[0-9]{4,5}$/.test(raw) || !Number.isSafeInteger(port) || port < 1024 || port > 65535) {
      relay = Object.assign({}, relay, { error: '端口需在 1024–65535 之间。' });
      relaySig = '';
      renderRelay();
      input.focus();
      return;
    }
    return operate('正在保存代理端口…', async () => {
      const reply = await request('relay-port', [String(port)]);
      applyRelayReply(reply);
      toast('代理端口已设为 ' + port);
    });
  }

  /* ---------------------------------------------------------------------
   * 数据翻译：status.json → 面板链路视图（整个面板只有这一处翻译）
   *   schema>=3 自带 primaryLink / secondaryLink 原样用；旧平铺文件没有这些字段才按阶段推。
   *   validated / portal 是 true / false / null 三态，null 表示"不知道"，绝不能当 false。
   * --------------------------------------------------------------------- */
  function readLink(raw, role) {
    const nested = raw && raw[role === 'primary' ? 'primaryLink' : 'secondaryLink'];
    const tri = (value) => (typeof value === 'boolean' ? value : null);
    if (nested && typeof nested === 'object') {
      return {
        present: nested.present === true,
        ssid: typeof nested.ssid === 'string' ? nested.ssid : '',
        band: String(Number.isSafeInteger(nested.band) ? nested.band : 0),
        bssid: bssidOf(nested.bssid),
        targetBssid: bssidOf(nested.targetBssid),
        validated: tri(nested.validated),
        portal: tri(nested.portal),
        ts: Number.isSafeInteger(nested.ts) ? nested.ts : 0,
        source: typeof nested.source === 'string' ? nested.source : 'daemon'
      };
    }
    const empty = { present: false, ssid: '', band: '0', bssid: '', targetBssid: '',
      validated: null, portal: null, ts: 0, source: 'none' };
    if (!raw) return empty;
    if (role === 'primary') {
      const ssid = typeof raw.primary === 'string' ? raw.primary : '';
      const band = Number.isSafeInteger(raw.primaryBand) ? raw.primaryBand : 0;
      return { present: !!ssid && !!band, ssid, band: String(band),
        bssid: bssidOf(raw.primaryBssid), targetBssid: '', ts: 0, source: 'legacy',
        validated: raw.primaryValidated === true, portal: raw.primaryPortal === true };
    }
    // 旧文件里副链的 ssid/band 无论建没建成都写着，只有 state 能区分。
    const ssid = typeof raw.ssid === 'string' ? raw.ssid : '';
    const band = Number.isSafeInteger(raw.band) ? raw.band : 0;
    const phase = typeof raw.state === 'string' ? raw.state : '';
    const present = !!ssid && !!band && ['UP', 'CHECKING', 'PORTAL'].includes(phase);
    return { present, ssid, band: String(band),
      bssid: bssidOf(raw.secondaryBssid), targetBssid: bssidOf(raw.targetBssid), ts: 0, source: 'legacy',
      validated: phase === 'UP' ? true : (present ? false : null),
      portal: phase === 'PORTAL' ? true : (present ? false : null) };
  }

  function renderStatus(data) {
    if (typeof data.running !== 'boolean' || !(data.status === null || (data.status && typeof data.status === 'object'))) {
      throw new Error('设备状态不完整，请更新模块后重试。');
    }
    const raw = data.status && typeof data.status === 'object' ? data.status : {};
    // 契约版本比面板新：字段含义可能已经变了，旧读法会把新字段解释错。
    // 这种情况只许明说"请更新"，不许猜——猜出来的结果比空白更坏。
    if (data.contract === 'newer') {
      throw new Error('面板与模块版本不一致（状态结构 v' + (data.schema || '?') + '），请重新安装模块后再打开面板。');
    }
    ready = true;
    lastStatusData = data;
    // 副链转发是可选加法字段：旧状态文件没有它时按全部关闭处理，不猜运行态。
    relay = readRelay(raw.relay, data.running === true);
    tunnel = readTunnel(raw.tunnel);
    fallback = readFallback(raw.fallback);
    primaryControl = readPrimaryControl(raw);
    renderPrimaryPolicy();
    // 版本号来自 status 的 version（守护/CLI 从 module.prop 读），页面不写死版本。
    if (typeof data.version === 'string' && /^v[0-9A-Za-z._-]{1,31}$/.test(data.version)) {
      $('version').textContent = data.version;
      if ($('about-ver')) $('about-ver').textContent = data.version;
    }
    // A fresh status snapshot supersedes connected/portal flags from an older scan.
    rows.forEach((row) => { row.connected = false; row.portal = false; row.role = ''; });
    const primary = readLink(raw, 'primary');
    const secondary = readLink(raw, 'secondary');
    const phase = typeof raw.phase === 'string' ? raw.phase : (typeof raw.state === 'string' ? raw.state : '');
    // 保留快照里的其余键（note / portalResult / portalTs / portalOwner），只覆盖
    // 归一化过的那几项，换形状时别把它们弄丢。
    status = Object.assign({}, raw, {
      primary: primary.present ? primary.ssid : '',
      primaryBand: primary.present ? primary.band : '',
      primaryBssid: primary.bssid,
      primaryPortal: primary.portal === true, primaryValidated: primary.validated === true,
      state: phase, ssid: secondary.ssid, band: secondary.band
    });
    // 守护没跑时只信主网：旧状态文件里的副链记录不能继续当真（它可能几小时前就断了）。
    if (!data.running) { status.state = ''; status.ssid = ''; status.band = ''; }
    const state = status;
    // "卡死"和"没启动"必须分开说：进程活着但心跳停了，重启一下就好；
    // 进程根本不在，才要去查模块有没有装上。
    const down = !data.running;
    // 关闭态下 status 被裁成只剩主网几项，开关状态要从原始快照读，
    // 否则"服务停了"会把用户刚选的模块窗口显示回系统窗口。
    renderPortalOwner((raw.portalOwner || status.portalOwner) === 'module' ? 'module' : 'system');
    renderRelay();
    renderTunnel();
    renderFallback();
    $('service-hint').hidden = !down;
    if (down) {
      badge(data.stale ? '服务无响应' : '服务未运行', 'error');
      // 守护不在时主网那几项是"最后一次记录"，必须把多久以前说出来，
      // 否则用户会把它当成现在的事实。
      const age = data.primaryAge;
      $('service-age').textContent = Number.isSafeInteger(age) && age >= 0
        ? '主网信息是 ' + humanAge(age) + '前的记录。' : '';
      if (data.stale) feedback('扩展连接服务没有响应（进程还在但已停止工作），点「启动服务」即可。');
    } else {
      $('service-age').textContent = '';
      badge('服务运行中', 'ready');
    }
    // 链路列表直接由契约字段构造，不从阶段名反推"验没验证"。
    // REQUESTING 时链路还不存在，但目标接入点已定：把这一条当"协商中"放进来。
    const primaryShown = primary.present && bands.includes(primary.band);
    const secondaryShown = (secondary.present || phase === 'REQUESTING') && bands.includes(secondary.band);
    links = [
      primaryShown ? {
        role: 'primary', ssid: primary.ssid, band: primary.band, bssid: primary.bssid,
        pending: false, portal: primary.portal === true, validated: primary.validated
      } : null,
      secondaryShown ? {
        role: 'secondary', ssid: secondary.ssid, band: secondary.band,
        bssid: secondary.bssid || secondary.targetBssid,
        pending: phase === 'REQUESTING',
        portal: secondary.portal === true, validated: secondary.validated
      } : null
    ].filter(Boolean);
    const ts = state.portalTs;
    const outcome = state.portalResult;
    lastPortalTs = Number.isSafeInteger(ts) ? ts : 0;
    const show = Number.isSafeInteger(ts) && ts > portalMinTs && ts < 8.64e15 && portalOutcomes.has(outcome);
    $('portal-result').hidden = !show;
    $('portal-result').textContent = show ? '最近一次登录页请求（' + new Date(ts).toLocaleString('zh-CN') + '）：' + outcome : '';
  }

  function readScan(data) {
    if (!Array.isArray(data.networks)) throw new Error('扫描结果格式不正确，请更新模块。');
    rows = data.networks.filter((net) => net && typeof net.ssid === 'string' && bands.includes(String(net.band)))
      .map((net) => ({
        ssid: net.ssid, bssid: bssidOf(net.bssid), band: String(net.band), rssi: Number.isFinite(net.rssi) ? net.rssi : null,
        security: securityNames.has(net.security) && net.security !== 'saved' ? net.security : 'unsupported',
        saved: net.saved === true,
        // 连接状态只认刚读到的 status（render 里用 linkFor 对）。扫描结果可能是两分钟
        // 前的缓存，它里头的 connected/role 会把"早就断了"说成"正在连接"。
        connected: false, portal: false, role: ''
      }));
    scanTs = Number(data.ts) || 0;
    scanned = true;
    lastScanData = data;
  }

  function linkFor(net) {
    // 同一 SSID 常有多个接入点，只按 SSID+频段匹配会把别的 AP 也标成"当前连接"。
    return links.find((link) => link.band === net.band && link.ssid === net.ssid
      && (!link.bssid || !net.bssid || link.bssid === net.bssid)) || null;
  }
  // 已保存却连不上，才需要"重输密码"：路由器改了密码，或者换成了同名的新网络。
  // NEED_PASSWORD 是守护直接判定"系统已把这个网络的凭据标为失效"，比超时更确定。
  function retypeTarget() {
    if (!['TIMEOUT', 'FAILED', 'BACKOFF', 'NEED_PASSWORD'].includes(status.state)) return null;
    return rows.find((row) => row.saved && secure(row.security) && row.ssid === status.ssid
      && row.band === String(status.band || '')) || null;
  }
  function text(tag, value, className) {
    const node = document.createElement(tag);
    node.textContent = value;
    if (className) node.className = className;
    return node;
  }
  function button(label, action) {
    const node = text('button', label);
    node.type = 'button';
    node.dataset.networkAction = action;
    return node;
  }
  const SVG_NS = 'http://www.w3.org/2000/svg';
  /** 信号强度分档，只用于画图标：3 满格 / 2 中 / 1 弱 / 0 未知（脱敏或不在扫描缓存里）。
   *  分档阈值只影响观感，不参与任何连接判定——别拿它当门限用。 */
  function signalLevel(rssi, ghost) {
    if (ghost || !Number.isFinite(rssi)) return '0';
    if (rssi >= -60) return '3';
    if (rssi >= -72) return '2';
    return '1';
  }
  function wifiIcon(level) {
    const svg = document.createElementNS(SVG_NS, 'svg');
    svg.setAttribute('viewBox', '0 0 24 24');
    svg.setAttribute('class', 'net-icon');
    svg.setAttribute('aria-hidden', 'true');
    svg.dataset.level = level || '3';
    for (const d of ['M3 9A13.4 13.4 0 0 1 21 9',
      'M6.4 12.6A8.5 8.5 0 0 1 17.6 12.6',
      'M9.4 15.6A4.3 4.3 0 0 1 14.6 15.6']) {
      const path = document.createElementNS(SVG_NS, 'path');
      path.setAttribute('d', d);
      path.setAttribute('fill', 'none');
      path.setAttribute('stroke', 'currentColor');
      path.setAttribute('stroke-width', '1.7');
      path.setAttribute('stroke-linecap', 'round');
      svg.append(path);
    }
    const dot = document.createElementNS(SVG_NS, 'circle');
    dot.setAttribute('cx', '12');
    dot.setAttribute('cy', '19');
    dot.setAttribute('r', '1.5');
    dot.setAttribute('fill', 'currentColor');
    svg.append(dot);
    return svg;
  }
  function chip(label) {
    return text('span', label, 'chip');
  }
  /** 扩展频段 = 主网的互补频段；主网未知时按 2.4 GHz（与守护的缺省一致）。 */
  function extensionBand() {
    const band = String(status.primaryBand || '');
    if (status.primary && bands.includes(band)) return band === '2' ? '1' : '2';
    return '1';
  }
  /** 一行的稳定标识：同 SSID 不同接入点是两条，不能共用节点。 */
  const rowKey = (net) => [(net.ssid || ''), (net.band || ''), (net.bssid || '')].join('\u001f');

  /* ---------------------------------------------------------------------
   * 主渲染：主网卡（含一句话状态）+ 扩展列表（独立卡片行，按签名复用）
   * --------------------------------------------------------------------- */
  function render() {
    const hasPrimary = typeof status.primary === 'string' && status.primary !== ''
      && bands.includes(String(status.primaryBand || ''));
    const extBand = extensionBand();

    // 主网需要登录时也必须留一个入口：这个 ROM 常常不给 CAPTIVE_PORTAL 位（只有
    // VALIDATED），只认那个位的话，主网掉认证时用户看不到入口、也没有任何地方能点。
    // 放宽到「连上但没验证」，与副链的判据一致。
    const primaryLink = links.find((item) => item.role === 'primary');
    const primaryNeedsLogin = !!primaryLink
      && (primaryLink.portal === true || primaryLink.validated === false);
    // 状态点只画"确定的事实"：不知道就整个不画（删掉属性，样式表因此隐藏它），
    // 不许把"不知道"画成"正常"。
    const dotState = !hasPrimary ? 'off'
      : primaryNeedsLogin ? 'warn'
        : primaryLink && primaryLink.validated === true ? 'ok' : '';
    const heroSig = [hasPrimary, hasPrimary ? status.primary : '', hasPrimary ? status.primaryBand : '',
      primaryNeedsLogin, dotState, primaryLink ? primaryLink.validated : null, extBand].join('\u001f');
    if (heroSig !== heroRenderSig) {
      heroRenderSig = heroSig;
      $('primary-ssid').textContent = hasPrimary ? status.primary : '未连接';
      $('primary-ssid').dataset.state = hasPrimary ? 'on' : 'off';
      const primaryChip = $('primary-chip');
      primaryChip.hidden = !hasPrimary;
      if (hasPrimary) primaryChip.textContent = bandShort[String(status.primaryBand)];
      $('primary-portal').hidden = !(hasPrimary && primaryNeedsLogin);
      if (dotState) $('primary-dot').dataset.state = dotState;
      else delete $('primary-dot').dataset.state;
      // 主网一句话状态（只复用契约字段；同样不把"不知道"写成"已验证"）。
      const meta = $('primary-meta');
      const metaText = !hasPrimary ? '未连接主网络 · 先在系统 Wi-Fi 设置里连上'
        : primaryNeedsLogin ? '已连接，需要网页认证才能上网'
          : primaryLink && primaryLink.validated === true ? '已验证，可以正常上网'
            : '已连接 · 验证状态未知';
      meta.textContent = metaText;
      if (dotState) meta.dataset.state = dotState;
      else delete meta.dataset.state;
      $('ext-title').textContent = '扩展 WLAN（' + bandNames[extBand] + '）';
    }

    const list = $('list');
    // 只列一个频段：主网占了 5 GHz 就只列 2.4 GHz，反之亦然。
    // 同频段的网络不再出现在面板里——那些点击只会换掉主网，不属于本面板的职责。
    const found = rows.filter((row) => row.band === extBand);
    // 扫描缓存可能被系统清空（息屏/省电），但连接是既成事实，补一条只读行避免"空列表 + 已连接"打脸。
    const ghosts = links.filter((link) => link.role === 'secondary' && !link.pending && link.band === extBand && link.ssid
      && !found.some((row) => row.ssid === link.ssid && (!link.bssid || !row.bssid || row.bssid === link.bssid)))
      .map((link) => ({ ssid: link.ssid, bssid: link.bssid || '', band: link.band, rssi: null,
        security: 'saved', saved: true, connected: true, portal: link.portal, role: 'secondary', ghost: true }));
    const group = found.concat(ghosts).sort((a, b) => (b.rssi ?? -1000) - (a.rssi ?? -1000));

    // 密码面板只在该网络已经不在列表里时关：扫描/刷新若在输入时返回，
    // 不能把用户刚敲的字清掉——渲染不该抢用户正在做的事。
    if (pending && !group.some((net) => rowKey(net) === rowKey(pending.net))) closePassword();

    // 不再有骨架占位/转圈：空态容器第一帧就可见（HTML 默认显示），有列表就藏起来。
    // 等待数据时只在「扩展 WLAN」标题下的细流光条上做动效（见 syncLoading）。
    $('empty').hidden = group.length > 0;
    $('empty-text').textContent = group.length > 0 ? ''
      : loadingNow() ? (scanning ? '正在扫描附近 Wi-Fi…' : '正在读取附近网络…')
        : !scanned ? (scanFailed ? '暂时读不到附近的网络，点右上角“刷新”重试。' : '尚未扫描')
          : hasPrimary ? '这一频段暂时没扫到网络，点右上角“刷新”再试。'
            : '请先在系统 Wi-Fi 设置里连上主网络。';
    const hint = $('hint');
    const note = typeof status.note === 'string' ? status.note : '';
    if (!hasPrimary && scanned) {
      hint.hidden = false;
      hint.textContent = '未检测到主 WLAN。请先在系统 Wi-Fi 设置里连上主网络，再回到这里选择扩展网络。';
    } else if (note && ['SCANNING', 'REQUESTING', 'CHECKING', 'BACKOFF', 'NO_CANDIDATE',
      'TIMEOUT', 'FAILED', 'PORTAL', 'SCREEN_OFF', 'NEED_PASSWORD',
      // 保护主网、等主网、模式被拒、断链收尾也是"守护在做事但没连上"，不把 note 透出来。
      'PROTECTED', 'WAIT_PRIMARY', 'MODE_BLOCKED', 'RECONNECTING'].includes(status.state)) {
      // 守护自己知道"第几次失败、正在重试"，把这些话透出来，否则用户只看到列表不动。
      hint.hidden = false;
      hint.textContent = note;
    } else {
      hint.hidden = true;
    }

    const existing = Array.from(list.children);
    const wanted = [];
    let refocusKey = '';
    let rowsChanged = false;
    for (const net of group) {
      const link = linkFor(net);
      // 名字避开全局的 pending（那是密码面板的待处理网络）。
      const pendingLink = !!link && link.pending === true;
      const portal = link ? link.portal : net.portal;
      // 协商中的链路还没建立，不能标成"当前连接"，否则面板会说谎。
      const connected = (!!link && !pendingLink) || net.connected;
      const available = hasPrimary && !net.ghost && ((validSsid(net.ssid) && net.ssid && net.bssid
        && net.security !== 'unsupported') || portal || connected);
      const key = rowKey(net);
      const level = signalLevel(net.rssi, net.ghost);
      // 行签名只含用户看得见的事实：同一行内容没变，就一个节点都不重建。
      const sig = [net.ssid, net.band, net.bssid, net.ghost === true, net.saved === true,
        net.security, level, portal === true, connected === true, pendingLink,
        available, link ? link.validated : null].join('\u001f');
      let entry = rowCache.get(key);
      const hadFocus = !!entry && document.activeElement === entry.pick;
      if (!entry || entry.sig !== sig) {
        const oldItem = entry ? entry.item : null;
        const pick = button('', available ? 'select' : 'unavailable');
        pick.className = 'network';
        pick.dataset.key = key;
        // 选中态（绿底 + 左竖条）只给"已联网"的那一行：已连接但待登录的行配的是橙色提示，
        // 给它铺绿底会把两种语义搅在一起。verified 依赖的三个量都在 sig 里，变了就重建。
        pick.dataset.current = connected && !portal && link?.validated === true ? '1' : '0';
        const signal = text('span', '', 'signal');
        signal.append(wifiIcon(level));
        const body = text('div', '');
        body.className = 'net-body';
        body.append(text('bdi', net.ssid || '隐藏网络', 'net-name'));
        if (bands.includes(net.band)) body.append(chip(bandShort[net.band]));
        if (portal) body.append(text('span', '门户认证中', 'net-state portal'));
        else if (connected) {
          // validated 三态：true=已联网，false=未联网（该去登录），null=不知道。
          // null 不能当 false，否则守护没跑时的好网络会被说成待认证。
          const needsLogin = !!link && link.role === 'secondary' && link.validated === false;
          body.append(text('span', needsLogin ? '未联网，点此登录' : (link?.validated === true ? '已联网' : '当前连接'),
            needsLogin ? 'net-state portal' : (link?.validated === true ? 'net-state ok' : 'net-state')));
        }
        // pending 是"这一条 BSSID 已发单、系统还没回话"，比拿 status 的 ssid 猜更准。
        else if (pendingLink) body.append(text('span', '连接中', 'net-state'));
        else if (net.saved) body.append(text('span', '已保存', 'net-state'));
        pick.append(signal, body);
        if (!net.ghost) pick.append(text('span', '', 'chevron'));
        const item = text('li', '');
        item.append(pick);
        if (oldItem) oldItem.remove();
        entry = { sig, item, pick };
        rowCache.set(key, entry);
        rowsChanged = true;
        if (hadFocus) refocusKey = key;
      }
      // 点击委托在触发时读这些当前值：复用行不会拿着上一轮的闭包状态。
      entry.net = net;
      entry.portal = portal;
      entry.connected = connected;
      entry.pendingLink = pendingLink;
      if (pending && rowKey(pending.net) === key) pending.button = entry.pick;
      wanted.push(entry.item);
    }
    const wantedKeys = new Set(group.map((net) => rowKey(net)));
    for (const [key, entry] of rowCache) {
      if (!wantedKeys.has(key)) { entry.item.remove(); rowCache.delete(key); rowsChanged = true; }
    }
    const sameOrder = existing.length === wanted.length && wanted.every((node, i) => node === existing[i]);
    if (!sameOrder) {
      for (const node of wanted) list.append(node);
      rowsChanged = true;
    }
    if (rowsChanged) controlsEpoch += 1;
    if (refocusKey && rowCache.has(refocusKey)) rowCache.get(refocusKey).pick.focus({ preventScroll: true });
    // 「重输密码」只在"已保存但这次没连上"时出现，并且指名道姓是哪一条。
    const retype = retypeTarget();
    $('repw-row').hidden = !retype;
    if (retype) {
      $('repw').textContent = '重输密码（' + retype.ssid + '）';
      $('repw').onclick = () => {
        passwordPrompt(retype, $('repw'),
          '这个网络已保存，但这次没连上。如果路由器密码换过，请在这里重新输入；直接取消则用已保存的密码继续重试。');
        $('password').focus();
      };
    }
    controls();
    syncLoading();
    syncWatch();
  }

  /* ---------------------------------------------------------------------
   * 等待态自刷新：链路协商中 / 需要网页登录时，系统给结果的那一刻面板就能看到。
   * 只在等待态自调度 1 秒定时器，状态一落定、页面隐藏或离开就立刻停表——
   * 不留常驻轮询，正常状态零额外请求。状态快路径实测约 20ms，等待期 1 秒一次不会堆请求。
   * --------------------------------------------------------------------- */
  const WATCH_POLL_MS = 1000;
  function waitingForSystem() {
    if (document.visibilityState === 'hidden') return false;
    if (links.some((link) => link.pending || link.portal)) return true;
    return status.state === 'PORTAL' || status.state === 'REQUESTING';
  }
  function syncWatch() {
    if (watchTimer || !waitingForSystem()) return;
    watchTimer = setTimeout(watchTick, WATCH_POLL_MS);
  }
  async function watchTick() {
    watchTimer = 0;
    if (!waitingForSystem()) return;
    if (busy) { syncWatch(); return; }
    try { renderStatus(await request('status', [], 5000)); render(); } catch (_) {}
    if (!waitingForSystem()) return;
    syncWatch();
  }
  document.addEventListener('visibilitychange', () => {
    if (document.visibilityState === 'hidden') {
      clearTimeout(watchTimer); watchTimer = 0;
      clearTimeout(loadingTimer); loadingTimer = 0;
    } else { syncLoading(); syncWatch(); }
  });

  /* ---------------------------------------------------------------------
   * 业务动作：门户登录、密码 / 连接确认、扫描、诊断、启动服务、门户归属切换
   * --------------------------------------------------------------------- */
  const portalArgs = (role, target) => [role, 'browser', target.ssid, target.bssid, target.band];
  function openPortal(role, target) {
    if (!sides.includes(role) || !target.bssid || !target.ssid || !validSsid(target.ssid)) { feedback('尚未确认此网络的连接状态，请刷新后重试。', true); return; }
    return operate('正在请求打开门户浏览器…', async () => {
      await request('portal', portalArgs(role, target));
      portalMinTs = lastPortalTs;
      $('portal-result').hidden = true;
      feedback('已提交门户浏览器请求，请在打开的独立界面手动认证。');
    });
  }

  /* ---- 密码 sheet（从底部升起，背景整块 inert，焦点圈在 sheet 内） ---- */
  const inertTarget = () => $('app');
  function closePassword(restoreFocus = false) {
    const layer = $('password-layer');
    if (!layer || layer.hidden) { pending = null; return; }
    const back = pending && pending.button;
    pending = null;
    layer.hidden = true;
    delete document.body.dataset.sheet;
    const app = inertTarget();
    if (app) app.inert = false;
    $('password').value = '';
    $('password-error').hidden = true;
    if (restoreFocus && back) back.focus();
  }
  function passwordPrompt(net, pick, prompt = '') {
    closePassword();
    pending = { net, button: pick };
    const layer = $('password-layer');
    layer.hidden = false;
    document.body.dataset.sheet = '1';
    const app = inertTarget();
    if (app) app.inert = true;
    $('password-network').textContent = net.ssid + ' · ' + bandNames[net.band];
    $('password-error').hidden = true;
    $('password-error').textContent = '';
    if (prompt) passwordError(prompt);
  }
  function passwordError(message) {
    $('password-error').textContent = message;
    $('password-error').hidden = false;
  }
  function select(net, pick, portal, connected, pendingNow) {
    if (busy) return;
    closePassword();
    const link = linkFor(net);
    if (portal) return openPortal(link && link.role === 'primary' ? 'primary' : 'secondary', net);
    if (connected) {
      // 连上 ≠ 能上网。校园网这条链路常常"已连接"但网关还在拦，而系统不一定把它标成
      // 需要登录（验证只对默认网络做）。面板必须永远留一个主动打开登录页的出口，
      // 否则用户看着"已连接"却上不了网，没有任何地方能点。
      // 只在"明确知道没联网"时自动弹登录页；不知道就老实说"已连接"，别抢用户。
      if (link && link.role === 'secondary' && link.validated === false) return openPortal('secondary', net);
      feedback('此接入点已连接。');
      return;
    }
    if (pendingNow) { feedback('这条接入点正在建立链路，请稍候，别重复提交。'); return; }
    if (!net.saved && secure(net.security)) {
      passwordPrompt(net, pick);
      $('password').focus();
      return;
    }
    return connect(net, pick, false);
  }
  function connect(net, pick, withPassword) {
    const mode = net.security;
    return operate('正在提交连接请求…', async () => {
      const password = withPassword ? $('password').value : '';
      $('password').value = '';
      if (withPassword) $('password-error').hidden = true;
      const reply = await request('connect', [net.ssid, net.bssid, net.band, mode, password]);
      if (reply.passwordRequired) {
        if (!secure(net.security)) throw new Error('此网络要求凭据，请在 Android Wi-Fi 设置中连接。');
        passwordPrompt(net, pick, withPassword ? '设备仍需要密码，请检查输入后重试。' : '已保存凭据不可用，请输入 Wi-Fi 密码。');
        feedback('请输入该网络的 Wi-Fi 密码。');
        return;
      }
      closePassword();
      await confirmConnection(net, sides.includes(reply.role) ? reply.role : 'secondary');
    }).finally(() => { if (pending?.button === pick) $('password').focus(); });
  }
  async function confirmConnection(net, role) {
    feedback(role === 'primary' ? '连接请求已提交给 Android；系统可能选择同名网络的其他接入点。' : '连接请求已提交，正在等待设备确认…');
    let matched;
    let reads = 0;
    let sawPending = false;
    const startedAt = Date.now();
    // 等待必须长于后端的一轮试探，并留足一轮快速重试，
    // 否则会在后端还没认输时就先报"超时"。
    const deadline = startedAt + 34000;
    // 轮询间隔就是"建好了却还没告诉你"的时长；每次 status 只读本地文件（~35ms 快路径），
    // 调密到 1 秒不会堆请求。轮数必须让覆盖总时长 ≥ deadline，否则会先于上限自己退出。
    const pollMs = 1000;
    const maxPolls = 36;
    for (let i = 0; i < maxPolls && Date.now() < deadline; i += 1) {
      if (i) await new Promise((resolve) => setTimeout(resolve, pollMs));
      if (document.visibilityState === 'hidden') return;
      try { renderStatus(await request('status', [], 4000)); }
      catch (_) { continue; }
      reads += 1;
      matched = links.find((link) => link.role === role && link.bssid === net.bssid && link.band === net.band && link.ssid === net.ssid);
      if (!matched) continue;
      if (matched.pending) {
        sawPending = true;
        render();
        feedback('请求已交给系统，正在建立第二条链路…（已等 '
          + Math.round((Date.now() - startedAt) / 1000) + ' 秒）');
        continue;
      }
      if (matched.portal) {
        render();
        if (document.visibilityState === 'hidden') return;
        try { await request('portal', portalArgs(matched.role, matched)); }
        catch (error) { feedback('已连接，需要网页认证，但未能提交门户浏览器请求。' + error.message, true); return; }
        portalMinTs = lastPortalTs;
        $('portal-result').hidden = true;
        feedback('已连接并提交门户浏览器请求。若未打开，请刷新状态后点选该网络。');
        return;
      }
      if (matched.validated) {
        render();
        feedback('已连接到选中的接入点；未检测到网页认证。');
        return;
      }
    }
    if (reads > 0) render();
    // 几种"没等到"要分开说：读不到状态、链路起来了但没验证、系统压根没回话、
    // 单子发出去但系统没扫到那台接入点。最后一种模块自己有记录，
    // 不猜原因：问一次 diagnose，把「卡在哪一段」原话说出来。
    let where = '';
    if (reads && !matched) {
      try {
        const diag = await request('diagnose');
        const seg = (diag.segments || []).find((s) => s.state === 'fail')
          || (diag.segments || []).find((s) => s.state === 'wait');
        if (seg) where = '卡在「' + seg.label + '」：' + seg.detail + '。';
        else if (diag.advice) where = diag.advice + '。';
      } catch (_) { /* 诊断本身失败不该盖住主提示 */ }
    }
    feedback(!reads ? '暂时无法读取连接状态，请刷新后确认结果。'
      : matched ? '已连接到所选接入点；在等待时间内未检测到网页认证提示。请刷新状态。'
        : sawPending ? '请求已交给系统，但 30 秒内没有建成第二条链路。'
            + (where || '多半是发单时那台接入点系统扫不到；换同频段的另一台，通常几秒就成。')
          : '请求已提交，但状态里一直没出现这条链路。'
            + (where || '请先刷新状态；若仍没有，说明扩展连接服务没在跑。'), true);
  }
  function submitPassword() {
    if (busy || !pending) return;
    if (!validPassword($('password').value, pending.net.security)) {
      passwordError(pending.net.security === 'wpa3' ? '请输入 1–63 字节的 WPA3 密码。'
        : '请输入 8–63 字节的 WPA2 密码，或 64 位十六进制密钥。');
      return;
    }
    // connect 固定是 (net, pick, withPassword) 三个参数，按这个签名传。
    return connect(pending.net, pending.button, true);
  }

  /** 真扫描等待：系统回填通常 1~3 秒，这里只等一次固定时长且不发任何 exec，
   *  推导/连接/设置等命令都能在这段时间里照常执行——面板与扫描真正并行。 */
  const SCAN_SETTLE_MS = 2600;
  let scanSeq = 0;
  const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));
  /** 读一轮扫描结果。fresh=false 走模块侧缓存；true 先发 scan-start 触发系统扫描（立刻返回），
   *  等系统回填后再发 scan-read 读缓存——两条都是短命令，不堵通道。
   *  状态不在这里读：调用方刚读过就别再读一遍——一次 exec 就是一次 root shell。 */
  async function refreshScan(fresh) {
    const seq = ++scanSeq;
    scanning = true;
    render();
    try {
      if (fresh) {
        await request('scan-start', [], 5000);
        if (seq !== scanSeq) return;
        await sleep(SCAN_SETTLE_MS);
        if (seq !== scanSeq) return;
        readScan(await request('scan-read', [], 8000));
        // 目标频段还没结果：再给系统一次回填时间，只补读一次，不把扫描拖长。
        if (seq === scanSeq && !rows.some((row) => row.band === extensionBand())) {
          await sleep(1200);
          if (seq === scanSeq) readScan(await request('scan-read', [], 8000));
        }
      } else {
        readScan(await request('scan', []));
      }
      if (seq !== scanSeq) return;
      ready = true;
      scanFailed = false;
      rememberSnapshot();
    } catch (error) {
      // 记下"读失败过"：否则空态会一直说"正在读取附近网络"。
      if (seq === scanSeq) scanFailed = true;
      throw error;
    } finally {
      if (seq === scanSeq) { scanning = false; render(); }
    }
  }

  const scanResult = () => {
    const ext = extensionBand();
    const count = rows.filter((row) => row.band === ext).length;
    return count ? '已读取 ' + bandNames[ext] + ' 的扫描结果。'
      : links.some((link) => link.role === 'secondary')
        ? '这一频段的扫描缓存暂时为空，当前扩展连接不受影响，请稍后再刷新。'
        : '这一频段暂时没扫到网络，请确认 Wi-Fi 已开启后重试。';
  };

  // 手动刷新同样不占用 busy：扫描等待期间用户还能切页签、开开关、连网络。
  const scan = async () => {
    if (busy || !hasBridge || !ready || scanning) return;
    feedback('正在扫描附近 Wi-Fi…');
    try {
      // 点「刷新」才真的去扫。状态顺手更新一次——用户点刷新时页面可能已经放了很久。
      try { renderStatus(await request('status', [], 5000)); } catch (_) {}
      render();
      await refreshScan(true);
      feedback(scanResult());
      toast('扫描结果已刷新');
    } catch (error) {
      feedback(error && error.message ? error.message : '扫描失败，请稍后重试。', true);
    }
  };

  /** 开屏扫描缓存已由 boot 那一条命令带回（和状态同一次 exec）；这里只判新鲜度：
   *  太旧或目标频段里没货，才在后台补一次真扫描。不再额外发一条读缓存命令。 */
  function loadScan() {
    // 新鲜度只在这里判一次：模块侧只负责"有就给"。两处各判一次，
    // 阈值不一致就会把能用的缓存判过期、白扫一遍。
    // 10 分钟是折中：再久，邻居的网、刚开的热点都不会在里面了。
    const aged = !scanTs || Date.now() - scanTs > 600000;
    // 判"够不够"还要看目标频段有没有货，不是看列表整体有没有货：主网在 5G 时，
    // 缓存里常常只剩 5G 的条目（双接口下 2.4G 那一轮扫描会被驱动掐断），
    // 只判"列表非空"就会把扩展频段一片空白当成"已经扫好了"。
    if (!aged && rows.some((row) => row.band === extensionBand())) {
      if (!busy) feedback(scanResult());
      return;
    }
    // 缓存已经上屏（旧表/空表）。真扫描（系统回填实测 ~2.7 秒）放后台补，不阻塞首屏；
    // 到了就靠签名复用只更新变化的行，progress 条照常转。
    refreshScan(true).then(() => { if (!busy) feedback(scanResult()); }).catch(() => {});
  }

  /** 真读不到扫描数据（没桥接 / 状态都取不到）时落在普通空态上：没有骨架要撤，
   *  也不留加载动效——不能让人以为还在等结果。 */
  function showUnavailable() {
    $('empty').hidden = false;
    $('empty-text').textContent = '尚未扫描';
  }

  /** 开屏分三段（先把画面给出来，再谈数据）：
   *  ① 同步画上次快照（localStorage）：0 等待，打开第一帧就是上次的完整面板；
   *     没有快照时也是完整的静态界面 + 空态文案（不再有骨架/转圈占位）。
   *  ② 双 rAF 之后才发命令：首帧先上屏，不让 exec 阻塞进入。
   *  ③ 一条 `boot` 命令同时取回状态与扫描缓存（原来 status + scan 两次 exec 串行），
   *     再按需在后台补一次真扫描。 */
  async function boot() {
    // 等待计时从进入 boot 就开始：无快照且 boot 超过 280ms 时，扩展 WLAN 下的流光条才会亮。
    syncLoading();
    let snap = loadSnapshot();
    if (snap) {
      try {
        renderStatus(snap.status);
        readScan(snap.scan);
        render();
        if (!busy) feedback(scanResult());
      } catch (_) { snap = null; }
    }
    await nextPaint();
    let data;
    try {
      data = await request('boot', [], 5000);
      booting = false;
      renderStatus({
        ok: true, version: data.version, status: data.status,
        running: data.running, stale: data.stale
      });
      if (data.scan && Array.isArray(data.scan.networks)) readScan(data.scan);
      rememberSnapshot();
      render();
    } catch (error) {
      booting = false;
      render();
      if (!snap) {
        showUnavailable();
        badge('未连接设备', 'error');
      }
      feedback(error.message, true);
      return;
    }
    if ($('feedback').dataset.tone !== 'error') feedback('');
    // 守护没跑时，快路径拿不到系统侧的主网（那只能问系统）。补一次深查询，
    // 代价是起一次 JVM（约 1 秒）——只有异常态才付，正常开屏不会走到这里。
    if (data.running === false) {
      request('status-deep', [], 6000).then((deep) => {
        try { renderStatus(deep); render(); } catch (_) {}
      }, () => {});
    }
    loadScan();
  }

  /* ---------------------------------------------------------------------
   * 诊断页：把四段结论按「选网 / 系统受理 / 链路 / 门户」渲染成分段卡片。
   * 内容全部来自模块自己记下的阶段（stage/stageWhy）与此刻扫描缓存，
   * 不做推断；判不出来的段位会明说「不知道」，不会编一个原因。
   * --------------------------------------------------------------------- */
  const DIAG_MARK = { ok: '✓', fail: '✗', warn: '!', wait: '…', unknown: '?', skip: '–' };
  const VERDICT_TEXT = {
    online: '主网与扩展链路都已就绪',
    needs_portal: '已连上，需要网页认证',
    not_validated: '已连上，但系统没有通过验证',
    no_candidate: '这一轮没有可用的候选接入点',
    system_no_candidate: '系统还没扫到目标接入点',
    system_rejected: '系统拒绝了这次请求',
    bad_credentials: '凭据可能失效了',
    no_second_link: '还没有第二条链路'
  };
  function showDiagMessage(message) {
    const box = $('diag-result');
    box.textContent = '';
    const wrap = text('div', '', 'empty card');
    wrap.append(text('p', message, 'empty-text'));
    box.append(wrap);
  }
  function renderDiagnose(diag) {
    const segs = Array.isArray(diag.segments) ? diag.segments : [];
    if (!segs.length) { showDiagMessage('诊断没有返回内容，请更新模块后再试。'); return; }
    const box = $('diag-result');
    box.textContent = '';
    const online = diag.verdict === 'online';
    const unknown = diag.verdict === 'unknown';
    const summary = text('div', '', 'diag-summary');
    if (online) summary.dataset.tone = 'ok';
    else if (!unknown) summary.dataset.tone = 'warn';
    summary.append(
      text('span', online ? '✓' : (unknown ? '?' : '!'), 'diag-mark'),
      text('span', VERDICT_TEXT[diag.verdict] || '暂时无法判定卡在哪一段', 'diag-summary-text')
    );
    const list = text('div', '', 'diag-list');
    for (const seg of segs) {
      const item = text('div', '', 'diag-item');
      const st = ['ok', 'fail', 'warn', 'wait'].includes(seg.state) ? seg.state : 'unknown';
      item.dataset.state = st;
      item.append(text('span', DIAG_MARK[seg.state] || '?', 'diag-mark'));
      const body = text('div', '', 'diag-body');
      body.append(text('div', seg.label || '', 'diag-label'), text('div', seg.detail || '', 'diag-detail'));
      item.append(body);
      list.append(item);
    }
    box.append(summary, list);
    if (diag.advice) box.append(text('p', diag.advice, 'diag-advice'));
  }
  function diagnoseNow() {
    if (busy || !ready) return;
    return operate('正在诊断…', async () => {
      const run = $('diagnose-run');
      const label = run.textContent;
      run.classList.add('busy');
      run.textContent = '诊断中…';
      $('diag-result').textContent = '';
      const wait = text('div', '', 'card diag-wait');
      wait.append(text('span', '', 'dot'), text('span', '正在读取四段状态…'));
      $('diag-result').append(wait);
      try {
        const diag = await request('diagnose', [], 30000);
        renderDiagnose(diag);
        feedback(diag.verdict === 'online' ? '诊断完成：链路就绪。'
          : '诊断完成：' + (diag.advice || (VERDICT_TEXT[diag.verdict] || '结论见「诊断」页。')), diag.verdict !== 'online');
      } catch (error) {
        showDiagMessage(error && error.message ? error.message : '诊断失败，请稍后重试。');
        throw error;
      } finally {
        run.classList.remove('busy');
        run.textContent = label;
      }
    });
  }

  /** 「启动服务」。只在守护确实没跑时才出现，是一次人工修复动作，不是看门狗。
   *  接口回 ok 只代表"重启动作已提交"，app_process 起来还要一两秒，所以必须自己轮询；
   *  轮询期间不重绘，成功后才整体刷新一次，避免列表被反复清空。 */
  async function startService() {
    const btn = $('start-service');
    if (btn.disabled) return;
    const label = btn.textContent;
    btn.disabled = true;
    btn.textContent = '启动中…';
    feedback('正在启动服务…');
    try {
      await request('start', [], 20000);
      let data = null;
      for (let i = 0; i < 8; i++) {
        await new Promise((resolve) => setTimeout(resolve, 1500));
        data = await request('status');
        if (data.running) break;
      }
      if (data && data.running) {
        renderStatus(data);
        render();
        feedback('服务已启动。');
        toast('服务已启动');
      } else {
        feedback('服务没有起来。请重启设备后再打开面板。', true);
      }
    } catch (error) {
      feedback(error.message, true);
    } finally {
      btn.disabled = false;
      btn.textContent = label;
    }
  }

  /* ---------------------------------------------------------------------
   * 事件绑定
   * --------------------------------------------------------------------- */
  // 列表事件委托：行节点复用后不重复绑监听器，点击时读 entry 上最新一轮的状态。
  $('list').addEventListener('click', (event) => {
    const pick = event.target && event.target.closest ? event.target.closest('button[data-network-action]') : null;
    if (!pick || pick.disabled) return;
    const entry = rowCache.get(pick.dataset.key);
    if (entry) select(entry.net, pick, entry.portal, entry.connected, entry.pendingLink);
  });
  $('scan').addEventListener('click', scan);
  $('diagnose').addEventListener('click', () => { switchTab('diag'); diagnoseNow(); });
  $('diagnose-run').addEventListener('click', diagnoseNow);
  $('start-service').addEventListener('click', startService);

  // 底部标签：点击切换 + 左右方向键在 tablist 内移动并选中。
  for (const name of tabs) {
    const btn = tabEls[name];
    btn.tabIndex = name === currentTab ? 0 : -1;
    btn.addEventListener('click', () => switchTab(name));
  }
  $('tabs').addEventListener('keydown', (event) => {
    if (event.key !== 'ArrowLeft' && event.key !== 'ArrowRight') return;
    event.preventDefault();
    const idx = tabs.indexOf(currentTab);
    const next = tabs[(idx + (event.key === 'ArrowRight' ? 1 : tabs.length - 1)) % tabs.length];
    switchTab(next);
    tabEls[next].focus();
  });

  /** 切换门户登录窗口：改的是系统门户 intent 的“默认打开方式”（模块入口 vs 系统登录窗）。
   *  分段控件点选即生效；当前值来自 status.portalOwner，不由本地猜。 */
  $('portal-owner-seg').addEventListener('click', (event) => {
    const btn = event.target && event.target.closest ? event.target.closest('.seg-item[data-owner]') : null;
    if (!btn || btn.disabled) return;
    const next = btn.dataset.owner === 'module' ? 'module' : 'system';
    if (next === portalOwner) return;
    operate('正在切换门户登录窗口…', async () => {
      ownerBusy = true;
      controls();
      try {
        const data = await request('portal-owner', [next]);
        renderPortalOwner(data.owner === 'module' ? 'module' : 'system');
        feedback(next === 'module'
          ? '已改用模块登录窗：需要登录时会交给模块浏览器，账号会预先填好；系统登录窗保留，可随时切回。'
          : '已改回系统登录窗。');
        toast(next === 'module' ? '已切换到模块窗口' : '已切换到系统窗口');
      } finally {
        ownerBusy = false;
        controls();
      }
    });
  });

  /* ---- 多路径隧道：开关 / 保存配置 / TUN 接管所选应用 ---- */
  $('tunnel-toggle').addEventListener('click', toggleTunnel);
  $('fallback-toggle').addEventListener('click', toggleFallback);
  $('tunnel-save').addEventListener('click', saveTunnel);
  $('tunnel-discover').addEventListener('click', discoverTunnel);
  $('primary-policy-seg').addEventListener('click', (event) => {
    const btn = event.target && event.target.closest ? event.target.closest('[data-policy]') : null;
    if (!btn || btn.disabled) return;
    setPrimaryPolicy(btn.dataset.policy);
  });
  $('capture-toggle').addEventListener('click', toggleCapture);
  $('capture-add').addEventListener('click', () => openApps('capture'));
  $('capture-apps').addEventListener('click', (event) => {
    const btn = event.target && event.target.closest ? event.target.closest('[data-capture-remove]') : null;
    if (!btn || btn.disabled || busy || !ready) return;
    const pkg = btn.dataset.captureRemove;
    if (!validPackage(pkg)) return;
    operate('正在移除接管应用…', async () => {
      const reply = await request('tunnel-capture-remove', [pkg]);
      applyTunnelReply(reply);
      toast('已移除接管：' + (appEntry(pkg).label || pkg));
    });
  });
  for (const id of ['tunnel-host', 'tunnel-port', 'tunnel-token', 'tunnel-local-port']) {
    $(id).addEventListener('keydown', (event) => {
      if (event.key === 'Enter' && !event.isComposing) { event.preventDefault(); saveTunnel(); }
    });
  }

  /* ---- 副链转发：开关 / 端口 / 应用列表事件（委托；控件禁用交给 controls） ---- */
  $('proxy-toggle').addEventListener('click', toggleProxy);
  $('split-toggle').addEventListener('click', toggleSplit);
  $('proxy-port-save').addEventListener('click', saveProxyPort);
  $('proxy-port').addEventListener('keydown', (event) => {
    if (event.key === 'Enter' && !event.isComposing) { event.preventDefault(); saveProxyPort(); }
  });
  $('split-apps').addEventListener('click', (event) => {
    const btn = event.target && event.target.closest ? event.target.closest('[data-split-remove]') : null;
    if (!btn || btn.disabled || busy || !ready) return;
    const pkg = btn.dataset.splitRemove;
    if (!validPackage(pkg)) return;
    operate('正在移除应用…', async () => {
      const reply = await request('relay-remove', [pkg]);
      applyRelayReply(reply);
      toast('已移除：' + (appEntry(pkg).label || pkg));
    });
  });
  $('split-add').addEventListener('click', openApps);
  $('close-apps').addEventListener('click', () => closeApps(true));
  $('app-scrim').addEventListener('click', () => closeApps(true));
  $('app-search').addEventListener('input', () => {
    appQuery = $('app-search').value || '';
    renderAppCandidates();
  });
  $('app-candidates').addEventListener('click', (event) => {
    const row = event.target && event.target.closest ? event.target.closest('[data-app-toggle]') : null;
    if (!row || row.disabled) return;
    toggleSplitApp(row.dataset.appToggle);
  });
  $('app-layer').addEventListener('keydown', (event) => {
    if (event.key !== 'Tab') return;
    const stops = Array.from($('app-layer').querySelectorAll('button:not([disabled]), input:not([disabled])'))
      .filter((node) => !node.hidden);
    if (!stops.length) return;
    const first = stops[0];
    const last = stops[stops.length - 1];
    if (event.shiftKey && document.activeElement === first) { event.preventDefault(); last.focus(); }
    else if (!event.shiftKey && document.activeElement === last) { event.preventDefault(); first.focus(); }
  });

  $('primary-portal').addEventListener('click', () => {
    const link = links.find((item) => item.role === 'primary');
    if (link) openPortal('primary', link);
  });
  $('connect-password').addEventListener('click', submitPassword);
  $('cancel-password').addEventListener('click', () => closePassword(true));
  $('password-scrim').addEventListener('click', () => closePassword(true));
  // 焦点圈在密码 sheet 内：Tab 到最后一个回到第一个，Shift+Tab 反向。
  $('password-layer').addEventListener('keydown', (event) => {
    if (event.key !== 'Tab') return;
    const stops = Array.from($('password-layer').querySelectorAll('button:not([disabled]), input:not([disabled])'))
      .filter((node) => !node.hidden);
    if (!stops.length) return;
    const first = stops[0];
    const last = stops[stops.length - 1];
    if (event.shiftKey && document.activeElement === first) { event.preventDefault(); last.focus(); }
    else if (!event.shiftKey && document.activeElement === last) { event.preventDefault(); first.focus(); }
  });
  $('password').addEventListener('keydown', (event) => {
    if (event.key === 'Enter' && !event.isComposing) { event.preventDefault(); submitPassword(); }
  });
  document.addEventListener('keydown', (event) => {
    if (event.key === 'Escape' && !$('password-layer').hidden && !busy) closePassword(true);
  });
  // 应用选择 sheet 的 Esc：与密码 sheet 分开监听，互不影响各自的生命周期。
  document.addEventListener('keydown', (event) => {
    if (event.key === 'Escape' && appSheetOpen && !busy) { event.preventDefault(); closeApps(true); }
  });
  window.addEventListener('pagehide', () => {
    clearTimeout(watchTimer); watchTimer = 0;
    clearTimeout(loadingTimer); loadingTimer = 0;
    clearTimeout(toastTimer); toastTimer = 0;
    clearTimeout(relayRefreshTimer); relayRefreshTimer = 0;
    closeApps(false);
    closePassword();
  });

  /* ---- 关于卡：外链能开新窗口就开，被 WebView 拦截就复制链接并原地闪一下副标题 ---- */
  function copyPlainText(text) {
    let ta = null;
    try {
      ta = document.createElement('textarea');
      ta.value = String(text == null ? '' : text);
      ta.setAttribute('readonly', '');
      ta.style.position = 'fixed'; ta.style.opacity = '0'; ta.style.left = '-9999px';
      document.body.appendChild(ta);
      ta.select();
      return !!document.execCommand('copy');
    } catch (_) { return false; }
    finally { try { if (ta && ta.parentNode) ta.parentNode.removeChild(ta); } catch (_) {} }
  }
  let aboutFlashTimer = 0;
  function flashAboutSub(item, text) {
    const sub = item ? item.querySelector('.t > span') : null;
    if (!sub) return;
    if (sub.dataset.base == null) sub.dataset.base = sub.textContent;
    sub.textContent = text;
    clearTimeout(aboutFlashTimer);
    aboutFlashTimer = setTimeout(() => {
      if (sub.dataset.base != null) sub.textContent = sub.dataset.base;
      delete sub.dataset.base;
    }, 1400);
  }
  function openAboutLink(event) {
    const item = event.target && event.target.closest ? event.target.closest('.about-item[data-url]') : null;
    if (!item) return;
    const url = item.getAttribute('data-url') || '';
    // 只允许仓库链接，防止标记被改后变成任意跳转。
    if (!url.startsWith('https://github.com/Analytical-CN/DualWifi')) return;
    let opened = null;
    try { opened = window.open(url, '_blank', 'noopener'); } catch (_) { opened = null; }
    if (!opened) {
      if (copyPlainText(url)) flashAboutSub(item, '链接已复制');
      else toast('请手动访问 ' + url);
    }
  }
  const aboutCard = $('about-card');
  if (aboutCard) aboutCard.addEventListener('click', openAboutLink);

  // 支持开发：收款码已在 webroot/img/donate.png，这里只负责「存到相册」——
  // 同机微信「扫一扫 → 相册」要认得出来，靠服务端快路径把图拷进 Pictures 并通知媒体库。
  const supSaveBtn = $('sup-save');
  if (supSaveBtn) supSaveBtn.addEventListener('click', () => {
    if (supSaveBtn.disabled || busy || !hasBridge || !ready) return;
    operate('正在保存收款码…', async () => {
      const reply = await request('donate-save', []);
      if (!reply || reply.ok !== true) throw new Error('保存失败：请确认设备有可用的内部存储。');
      toast('已保存到 ' + (typeof reply.path === 'string' && reply.path
        ? reply.path : '/sdcard/Pictures/DualWifi-donate.png'));
    });
  });

  if (hasBridge) boot();
  else {
    booting = false;
    render();
    showUnavailable();
    badge('未连接设备', 'error');
    feedback('未检测到 KernelSU 桥接。请从管理器的模块页面打开本面板。');
  }
})();
