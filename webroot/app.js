(() => {
  'use strict';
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
  const command = '/system/bin/sh /data/adb/modules/dualwifi/webui.sh';
  const host = window.ksu;
  const hasBridge = !!host && typeof host.exec === 'function';
  // 兜底诊断：没被 catch 住的脚本错误也显示到页面上，并带上文件和行号。
  // 平板上的 WebView 没有控制台，报错只留一句"cannot set properties of null"，
  // 没有位置就只能靠猜。这里把位置一起摊开，定位完再决定要不要留。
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
  let bridgeStyle;
  let sequence = 0;
  let busy = false;
  let ready = false;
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
  let scanTs = 0;
  let scanning = false;
  let pending = null;
  let portalMinTs = 0;
  let lastPortalTs = 0;

  const errorMessages = new Map([
    ['CLI unavailable', '模块执行组件不可用，请重新安装或更新模块。'],
    ['band must be 1 or 2', '请选择支持的 2.4 GHz 或 5 GHz 接入点。'],
    ['password required', '请输入对应网络的 Wi-Fi 密码。'],
    ['unsupported security', '暂不支持该 Wi-Fi 的安全类型。'],
    ['Android scan cache unavailable', 'Android 无法读取扫描结果，请确认已开启 Wi-Fi。'],
    ['unknown action', '模块版本不支持点选连接，请更新模块。'],
    ['access point or security changed; rescan', '接入点或安全类型已变化，请重新扫描。'],
    ['portal access point changed; rescan', '接入点已变化，请刷新连接状态。'],
    ['invalid Wi-Fi password length', 'Wi-Fi 密码长度无效，请检查后重试。'],
    ['Android rejected network profile', 'Android 拒绝了网络配置，请检查 Wi-Fi 名称、安全类型和密码。'],
    ['Android rejected the primary connection request', 'Android 拒绝了主网连接请求，请在系统 Wi-Fi 设置中尝试。'],
    ['Android saved networks unavailable', 'Android 无法读取已保存的网络，请确认 Wi-Fi 已开启，或在系统 Wi-Fi 设置中尝试。'],
    ['daemon status unavailable', '服务状态不可用，请稍候刷新面板。'],
    ['daemon is not running', '模块服务未运行，请检查模块状态。'],
    ['primary band; switch it in system settings', '这是主网络的频段，面板不负责切换主网；请在系统 Wi-Fi 设置里更换主网络。'],
    ['portal login is not currently required', '当前连接未检测到需要网页登录。'],
    ['primary portal login is not currently required', '主 Wi-Fi 当前未检测到需要网页登录。'],
    ['secondary portal login is not currently required', '副 Wi-Fi 当前未检测到需要网页登录。']
  ]);

  const quote = (value) => "'" + value.replace(/'/g, "'\\''") + "'";
  function buildCommand(action, args) {
    switch (action) {
      case 'status': case 'status-deep':
        if (!args.length) return command + ' ' + action;
        break;
      // 只给"服务没跑"这一个场景用。模块侧会先核对 pid 身份再决定杀不杀，最后一定尝试拉起。
      case 'start':
        if (!args.length) return command + ' start';
        break;
      // fresh 才真的去扫（约 4 秒）；不带就走模块侧的缓存文件（约 40 毫秒）。
      case 'scan':
        if (!args.length) return command + ' scan';
        if (args.length === 1 && args[0] === 'fresh') return command + ' scan fresh';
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
        // 不许 delete：开屏的桥接探测是两路并发，另一路晚几十毫秒还会来调这个
        // 回调名。删掉之后管理器那边拿到的就是 "window[xxx] is not a function"，
        // 它自己的执行流程会跟着断。留一个空函数接住就行——
        // 一次开屏只会留下一个，面板活几秒，算不上泄漏。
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
   *  原来写的是"先试 style 3、等满 4.5 秒超时才退 style 2"——
   *  碰上是旧版约定，光问这一句就白等 4.5 秒，比真正要读的东西还慢。 */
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
          finish([reply, parsed]);
        }, failed);
      }
    });
  }

  async function request(action, args = [], timeout) {
    const cmd = buildCommand(action, args);
    let reply, data;
    if (!bridgeStyle && action === 'status') {
      [reply, data] = await probeBridge(cmd);
    } else {
      reply = await invoke(cmd, bridgeStyle, timeout ?? (action === 'connect' ? 45000 : 22000));
      data = parseReply(reply);
    }
    const passwordRequired = (args[4] === '' && data.error === 'invalid Wi-Fi password length')
      || data.error === 'password_required' || data.code === 'password_required'
      || data.status === 'password_required' || data.password_required === true;
    if (action === 'connect' && passwordRequired) return { passwordRequired: true };
    // Never display raw module errors, shell arguments or stderr.
    if (!data.ok) throw new Error(errorMessages.get(data.error) || '设备拒绝了请求。请刷新连接状态或重新扫描后重试。');
    if (Number(reply.code) !== 0) throw new Error('模块命令异常结束，请刷新状态确认。');
    return data;
  }

  const bssidOf = (value) => typeof value === 'string' && mac.test(value) ? value.toLowerCase() : '';
  function feedback(text, error = false) {
    $('feedback').textContent = text;
    $('feedback').dataset.tone = error ? 'error' : '';
  }
  function badge(text, tone) {
    $('device-state').textContent = text;
    $('device-state').dataset.tone = tone;
  }
  function controls() {
    // 扫描期间也禁用「刷新」：开屏首扫是静默跑的，不禁用的话用户点一下就会
    // 和正在跑的那一轮并发，设备上同时起两个扫描，谁的结果先回来都不一定。
    $('scan').disabled = busy || !ready || scanning;
    for (const el of document.querySelectorAll('[data-network-action]')) {
      el.disabled = busy || !ready || el.dataset.networkAction === 'unavailable';
    }
    $('primary-portal').disabled = busy || !ready;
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
      // 诊断用：把出错位置一并显示。面板报"cannot set properties of null"这类话时，
      // 没有位置就只能靠猜；带上文件行号才能一眼定位。定位后可以去掉这段括号。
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
    '未能打开门户浏览器，请确认已安装独立 APK，或改用系统登录', '未能处理门户登录请求，请重试', '所选 Wi-Fi 已切换或断开，请刷新后重试']);
  function renderStatus(data) {
    if (typeof data.running !== 'boolean' || !(data.status === null || (data.status && typeof data.status === 'object'))) {
      throw new Error('设备状态不完整，请更新模块后重试。');
    }
    ready = true;
    // A fresh status snapshot supersedes connected/portal flags from an older scan.
    rows.forEach((row) => { row.connected = false; row.portal = false; row.role = ''; });
    const raw = data.status && typeof data.status === 'object' ? data.status : {};
    // 守护没跑时只信主网那几项：旧状态文件里的副链记录不能继续当真。
    status = data.running ? raw : {
      primary: raw.primary, primaryBand: raw.primaryBand, primaryBssid: raw.primaryBssid,
      primaryPortal: raw.primaryPortal, primaryValidated: raw.primaryValidated
    };
    const state = status;
    // "卡死"和"没启动"必须分开说：进程活着但心跳停了，重启一下就好；
    // 进程根本不在，才要去查模块有没有装上。两者都显示"服务未运行"会把人引向错的方向。
    // 两种情况下都给出「启动服务」按钮——这是用户唯一不用开终端就能恢复的路径。
    const down = !data.running;
    $('service-hint').hidden = !down;
    if (down) {
      badge(data.stale ? '服务无响应' : '服务未运行', 'error');
      if (data.stale) feedback('扩展连接服务没有响应（进程还在但已停止工作），点「启动服务」即可。');
    } else {
      badge('服务运行中', 'ready');
    }
    links = [
      { role: 'primary', ssid: state.primary, band: String(state.primaryBand),
        bssid: bssidOf(state.primaryBssid), portal: state.primaryPortal === true, validated: state.primaryValidated === true },
      // REQUESTING 时链路还不存在，但目标接入点已定：把这一条当"协商中"放进来，
      // 面板才分得清"我点的那条正在建"和"根本没发出去"。
      { role: 'secondary', ssid: state.ssid, band: String(state.band),
        bssid: bssidOf(state.secondaryBssid || state.targetBssid || state.bssid),
        pending: state.state === 'REQUESTING',
        portal: state.state === 'PORTAL' || state.secondaryPortal === true, validated: state.state === 'UP' }
    ].filter((link) => typeof link.ssid === 'string' && link.ssid && bands.includes(link.band) &&
      (link.role === 'primary' || ['UP', 'CHECKING', 'PORTAL', 'REQUESTING'].includes(state.state)));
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
  }

  function linkFor(net) {
    // 同一 SSID 常有多个接入点，只按 SSID+频段匹配会把别的 AP 也标成"当前连接"。
    return links.find((link) => link.band === net.band && link.ssid === net.ssid
      && (!link.bssid || !net.bssid || link.bssid === net.bssid)) || null;
  }
  // 已保存却连不上，才需要"重输密码"：路由器改了密码，或者换成了同名的新网络。
  // NEED_PASSWORD 是守护直接判定"系统已把这个网络的凭据标为失效"，比超时更确定。
  // 其余情况不显示这个入口——没保存过的网络点一下就弹框，正在协商和已连上的不该被打扰。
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
  function button(label, action, handler) {
    const node = text('button', label);
    node.type = 'button';
    node.dataset.networkAction = action;
    node.addEventListener('click', handler);
    return node;
  }
  const SVG_NS = 'http://www.w3.org/2000/svg';
  function wifiIcon() {
    const svg = document.createElementNS(SVG_NS, 'svg');
    svg.setAttribute('viewBox', '0 0 24 24');
    svg.setAttribute('class', 'net-icon');
    svg.setAttribute('aria-hidden', 'true');
    for (const d of ['M3 9A13.4 13.4 0 0 1 21 9',
      'M6.4 12.6A8.5 8.5 0 0 1 17.6 12.6',
      'M9.4 15.6A4.3 4.3 0 0 1 14.6 15.6']) {
      const path = document.createElementNS(SVG_NS, 'path');
      path.setAttribute('d', d);
      path.setAttribute('fill', 'none');
      path.setAttribute('stroke', 'currentColor');
      path.setAttribute('stroke-width', '1.8');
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
  function render() {
    closePassword();
    const hasPrimary = typeof status.primary === 'string' && status.primary !== ''
      && bands.includes(String(status.primaryBand || ''));
    const extBand = extensionBand();

    $('primary-ssid').textContent = hasPrimary ? status.primary : '未连接';
    $('primary-ssid').dataset.state = hasPrimary ? 'on' : 'off';
    const primaryChip = $('primary-chip');
    primaryChip.hidden = !hasPrimary;
    if (hasPrimary) primaryChip.textContent = bandShort[String(status.primaryBand)];
    $('primary-portal').hidden = !(hasPrimary && status.primaryPortal === true);
    $('ext-title').textContent = '扩展 WLAN（' + bandNames[extBand] + '）';

    const list = $('list');
    list.replaceChildren();
    // 只列一个频段：主网占了 5 GHz 就只列 2.4 GHz，反之亦然。
    // 同频段的网络不再出现在面板里——那些点击只会换掉主网，不属于本面板的职责。
    const found = rows.filter((row) => row.band === extBand);
    // 扫描缓存可能被系统清空（息屏/省电），但连接是既成事实，补一条只读行避免"空列表 + 已连接"打脸。
    const ghosts = links.filter((link) => link.role === 'secondary' && !link.pending && link.band === extBand && link.ssid
      && !found.some((row) => row.ssid === link.ssid && (!link.bssid || !row.bssid || row.bssid === link.bssid)))
      .map((link) => ({ ssid: link.ssid, bssid: link.bssid || '', band: link.band, rssi: null,
        security: 'saved', saved: true, connected: true, portal: link.portal, role: 'secondary', ghost: true }));
    const group = found.concat(ghosts).sort((a, b) => (b.rssi ?? -1000) - (a.rssi ?? -1000));

    $('empty').hidden = group.length > 0;
    $('empty').textContent = scanning ? '正在扫描附近 Wi-Fi…'
      : !scanned ? '尚未扫描'
        : hasPrimary ? '这一频段暂时没扫到网络，点右上角“刷新”再试。'
          : '请先在系统 Wi-Fi 设置里连上主网络。';
    const hint = $('hint');
    const note = typeof status.note === 'string' ? status.note : '';
    if (!hasPrimary && scanned) {
      hint.hidden = false;
      hint.textContent = '未检测到主 WLAN。请先在系统 Wi-Fi 设置里连上主网络，再回到这里选择扩展网络。';
    } else if (note && ['SCANNING', 'REQUESTING', 'CHECKING', 'BACKOFF', 'NO_CANDIDATE',
      'TIMEOUT', 'FAILED', 'PORTAL', 'SCREEN_OFF', 'NEED_PASSWORD'].includes(status.state)) {
      // 守护自己知道"第几次失败、正在重试"，把这些话透出来，
      // 否则用户只看到列表不动，体感是卡死。
      hint.hidden = false;
      hint.textContent = note;
    } else {
      hint.hidden = true;
    }

    for (const net of group) {
      const link = linkFor(net);
      // 名字避开全局的 pending（那是密码面板的待处理网络）。
      const pendingLink = !!link && link.pending === true;
      const portal = link ? link.portal : net.portal;
      // 协商中的链路还没建立，不能标成"当前连接"，否则面板会说谎。
      const connected = (!!link && !pendingLink) || net.connected;
      const available = hasPrimary && !net.ghost && ((validSsid(net.ssid) && net.ssid && net.bssid
        && net.security !== 'unsupported') || portal || connected);
      const pick = button('', available ? 'select' : 'unavailable',
        () => select(net, pick, portal, connected, pendingLink));
      pick.className = 'network';
      const body = text('div', '');
      body.className = 'net-body';
      body.append(text('bdi', net.ssid || '隐藏网络'));
      if (bands.includes(net.band)) body.append(chip(bandShort[net.band]));
      if (portal) body.append(text('span', '门户认证中', 'net-state portal'));
      else if (connected) body.append(text('span', link?.validated ? '已联网' : '当前连接', 'net-state'));
      // pending 是"这一条 BSSID 已发单、系统还没回话"，比拿 status 的 ssid 猜更准。
      else if (pendingLink) body.append(text('span', '连接中', 'net-state'));
      else if (net.saved) body.append(text('span', '已保存', 'net-state'));
      pick.append(wifiIcon(), body);
      if (!net.ghost) pick.append(text('span', '', 'chevron'));
      const item = text('li', '');
      item.append(pick);
      list.append(item);
    }
    // 「重输密码」只在"已保存但这次没连上"时出现，并且指名道姓是哪一条，
    // 免得用户对着一个不知道针对谁的按钮猜。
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
  }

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
  function closePassword(restoreFocus = false) {
    const panel = $('password-panel');
    if (restoreFocus) pending?.button.focus();
    pending = null;
    panel.hidden = true;
    $('password').value = '';
    $('password-error').hidden = true;
  }
  function passwordPrompt(net, pick, prompt = '') {
    closePassword();
    pending = { net, button: pick };
    const panel = $('password-panel');
    $('password-network').textContent = net.ssid + ' · ' + bandNames[net.band];
    $('password-home').append(panel);
    panel.hidden = false;
    if (prompt) passwordError(prompt);
  }
  function passwordError(message) {
    $('password-error').textContent = message;
    $('password-error').hidden = false;
  }
  function select(net, pick, portal, connected, pendingNow) {
    if (busy) return;
    closePassword();
    if (portal) return openPortal('secondary', net);
    if (connected) { feedback('此接入点已连接。'); return; }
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
    // 后端发单后要等满 45 秒才认输：正常建链 2–4 秒，要等系统第 2 轮扫描的 23 秒
    // （2026-11-28 19:38:56 发单 → 19:39:19 建成）。这里必须比后端长，
    // 否则会在后端还没认输时就先报"超时"，制造出与后端相反的结论。
    const deadline = startedAt + 55000;
    for (let i = 0; i < 30 && Date.now() < deadline; i += 1) {
      if (i) await new Promise((resolve) => setTimeout(resolve, 1800));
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
    // 三种"没等到"要分开说：读不到状态、链路起来了但没验证、系统压根没回话。
    feedback(!reads ? '暂时无法读取连接状态，请刷新后确认结果。'
      : matched ? '已连接到所选接入点；在等待时间内未检测到网页认证提示。请刷新状态。'
        : sawPending ? '请求已交给系统，但 40 秒内没有建成第二条链路。多半是这个接入点没接受请求，换同频段的另一个接入点通常几秒就成。'
          : '请求已提交，但状态里一直没出现这条链路。请先刷新状态；若仍没有，说明扩展连接服务没在跑。', true);
  }
  function submitPassword() {
    if (busy || !pending) return;
    if (!validPassword($('password').value, pending.net.security)) {
      passwordError(pending.net.security === 'wpa3' ? '请输入 1–63 字节的 WPA3 密码。'
        : '请输入 8–63 字节的 WPA2 密码，或 64 位十六进制密钥。');
      return;
    }
    // connect 是 (net, pick, withPassword) 三个参数。这里曾经按旧的四参数写法传
    // (net, item, button, true)，结果 pick=undefined、withPassword=button 元素（truthy）：
    // 第一次侥幸成功，一旦后端要求重输（密码错）就变成 withPassword=false、密码被清空不提交。
    return connect(pending.net, pending.button, true);
  }

  /** 读一轮扫描结果。fresh=false 走模块侧缓存（约 40 毫秒），true 才真扫（约 4 秒）。
   *  状态不在这里读：调用方刚读过就别再读一遍——一次 exec 就是一次 root shell，
   *  开屏本来就紧，没有余量重复取同一份数据。 */
  async function refreshScan(fresh) {
    scanning = true;
    render();
    try {
      readScan(await request('scan', fresh ? ['fresh'] : []));
      ready = true;
    } finally {
      scanning = false;
      render();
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

  const scan = () => operate('正在扫描附近 Wi-Fi…', async () => {
    // 点「刷新」才真的去扫。状态顺手更新一次——用户点刷新时页面可能已经放了很久。
    try { renderStatus(await request('status', [], 5000)); } catch (_) {}
    await refreshScan(true);
    feedback(scanResult());
  });

  /** 开屏读扫描：先读模块里的缓存（约 40 毫秒），列表立刻有东西；
   *  缓存太旧、或目标频段里没货，才在后台补一次真扫描。 */
  async function loadScan() {
    try { await refreshScan(false); }
    catch (_) { return; /* 读缓存失败不弹错；用户点「刷新」时会把真正的原因摊开 */ }
    // 新鲜度只在这里判一次：模块侧只负责"有就给"，不再卡年龄——两处各判一次，
    // 阈值不一致时就会出现"缓存明明能用却被判过期、于是又白扫一遍"。
    // 10 分钟是折中：再久，邻居的网、刚开的热点都不会在里面了。
    const aged = !scanTs || Date.now() - scanTs > 600000;
    // 判"够不够"还要看目标频段有没有货，不是看列表整体有没有货：主网在 5G 时，
    // 缓存里常常只剩 5G 的条目（双接口下 2.4G 那一轮扫描会被驱动掐断），
    // 只判"列表非空"就会把扩展频段一片空白当成"已经扫好了"。
    if (!aged && rows.some((row) => row.band === extensionBand())) {
      if (!busy) feedback(scanResult());
      return;
    }
    try { await refreshScan(true); } catch (_) { return; }
    if (!busy) feedback(scanResult());
  }

  /** 开屏分两段：先把"已经在连的"画出来，再去扫附近的网络。
   *  两者的价钱完全不同——状态在本地文件里（10 毫秒），扫描要等系统（约 4 秒）。
   *  原来把两段串在一条线上，等于让用户为扫描付开屏的钱：
   *  打开面板先空白四五秒，然后所有东西一起蹦出来。 */
  async function boot() {
    let data;
    try {
      data = await request('status', [], 5000);
      renderStatus(data);
      render();
    } catch (error) {
      badge('未连接设备', 'error');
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

  $('scan').addEventListener('click', scan);
  $('start-service').addEventListener('click', startService);
  $('primary-portal').addEventListener('click', () => {
    const link = links.find((item) => item.role === 'primary');
    if (link) openPortal('primary', link);
  });
  $('connect-password').addEventListener('click', submitPassword);
  $('cancel-password').addEventListener('click', () => closePassword(true));
  $('password').addEventListener('keydown', (event) => {
    if (event.key === 'Enter' && !event.isComposing) { event.preventDefault(); submitPassword(); }
    if (event.key === 'Escape' && !busy) closePassword(true);
  });
  window.addEventListener('pagehide', () => closePassword());
  if (hasBridge) boot();
  else {
    badge('未连接设备', 'error');
    feedback('未检测到 KernelSU 桥接。请从管理器的模块页面打开本面板。');
  }
})();
