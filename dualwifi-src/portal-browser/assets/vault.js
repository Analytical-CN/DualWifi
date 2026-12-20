/*
 * 门户登录表单回填：注入到系统 WebView，负责把账号填进当前页面的登录表单。
 *
 * 只做两件事：把宿主加密保存的账号填进当前页面的登录表单；用户改完/提交时
 * 把表单里的账号密码交回宿主保存。判断依据一律是"这一个页面上有没有唯一的
 * 密码输入框"，不按域名猜门户、不按字段名猜语义——门户改版只要仍是单密码框
 * 的登录表单就继续可用。
 *
 * 刻意不做的事：不自动提交。门户提交后常有二次确认、验证码、在线设备数提示，
 * 代点会走错分支；填好后由用户确认再点登录。
 *
 * 通信走宿主注入的 CFPortalVault 对象（pull/save/filled 三个同步方法）。
 *
 * 排障：window.__cfPortalVaultState 记录最后一次判断的结论，宿主会在页面加载后
 * 读它打进 logcat。用户报"没自动填"时，看这一条就知道卡在哪一步：
 *   no-api     宿主没注入 CFPortalVault（APK 版本太旧）
 *   no-form    页面上没有唯一的可见密码框（还没渲染 / 多框 / 在跨域 iframe 里）
 *   user-typing 光标就在密码框里，用户正在自己打
 *   user-typed  密码框已有内容，不覆盖
 *   no-vault   保险箱里没有这个站点的账号
 *   filled     已经填好了
 */
(() => {
  "use strict";
  if (window.__cfPortalVault) return;
  window.__cfPortalVault = true;

  let lastState = "";
  function state(s) {
    if (s === lastState) return;
    lastState = s;
    try { window.__cfPortalVaultState = s; } catch (e) { }
    // 状态跳变写进宿主文件日志：no-form / user-typed / no-vault / filled / submitting
    // 逐步留痕，排查"为什么没自动化"时不用只靠 1.2 秒后的单次探针快照。
    try { if (api && typeof api.log === "function") api.log("vault state " + s); } catch (e) { }
  }

  const api = window.CFPortalVault;
  if (!api || typeof api.pull !== "function") { state("no-api"); return; }

  // 填过的表单最少隔这么久才会再填一次。页面校验失败后常把 value 清空但留下同一个
  // DOM 节点，间隔太短会跟页面自己抢；太长又让用户的第二次尝试等太久。
  const REFILL_AFTER_MS = 5000;
  // 输入停止多久才落盘。要等用户打完再存，避免把半截密码当成"已记住"。
  const SAVE_IDLE_MS = 1500;

  let cachedCreds;
  let saveTimer = 0;
  let lastAttempt = 0;

  function visible(el) {
    if (!el || el.disabled || el.readOnly) return false;
    if (el.type === "hidden") return false;
    const r = el.getBoundingClientRect();
    if (r.width < 2 || r.height < 2) return false;
    const s = getComputedStyle(el);
    return s.visibility !== "hidden" && s.display !== "none";
  }

  /** 主文档 + 能访问到的同源 iframe。跨域 iframe 拿 contentDocument 会抛异常，
   *  这里直接跳过——填不了就是填不了，但至少不会把整段脚本弄崩。
   *  不少校园网关把登录框放在同源 iframe 里，只查主文档会永远 no-form。 */
  function documents() {
    const docs = [document];
    let frames;
    try { frames = document.querySelectorAll("iframe, frame"); } catch (e) { frames = []; }
    for (let i = 0; i < frames.length && docs.length < 6; i++) {
      try {
        const d = frames[i].contentDocument;
        if (d && d.documentElement) docs.push(d);
      } catch (e) { /* 跨域 */ }
    }
    return docs;
  }

  // 唯一密码框才算登录表单：出现两个及以上多半是注册 / 改密页，不去猜哪个是登录。
  function passwordField() {
    const docs = documents();
    let found = null;
    let count = 0;
    for (let d = 0; d < docs.length; d++) {
      let list;
      try { list = docs[d].querySelectorAll('input[type="password"]'); } catch (e) { continue; }
      for (let i = 0; i < list.length; i++) {
        if (!visible(list[i])) continue;
        count++;
        found = list[i];
      }
    }
    return count === 1 ? found : null;
  }

  function userField(pwd) {
    const scope = pwd.form || pwd.closest("form") || pwd.ownerDocument || document;
    const inputs = Array.prototype.filter.call(scope.querySelectorAll("input"), visible);
    let picked = null;
    for (let i = 0; i < inputs.length; i++) {
      const el = inputs[i];
      if (el === pwd) break;
      if (/^(password|hidden|checkbox|radio|submit|button|file|image|reset|search)$/i.test(el.type)) continue;
      if (/search|query|keyword|captcha|vcode|verify|code/i.test((el.name || "") + " " + (el.id || ""))) continue;
      picked = el;
    }
    return picked;
  }

  // React / Vue 的表单值不认 el.value 赋值，必须走原型上的 setter 再派发事件。
  // 事件构造器用字段自己那个 window 的，iframe 里的字段不能拿顶层 Event 派发。
  function setValue(el, value) {
    const desc = Object.getOwnPropertyDescriptor(Object.getPrototypeOf(el), "value");
    if (desc && desc.set) desc.set.call(el, value); else el.value = value;
    const win = (el.ownerDocument && el.ownerDocument.defaultView) || window;
    el.dispatchEvent(new win.Event("input", { bubbles: true }));
    el.dispatchEvent(new win.Event("change", { bubbles: true }));
  }

  function currentForm() {
    const pwd = passwordField();
    if (!pwd || pwd.value.length < 4) return null;
    const userEl = userField(pwd);
    return { user: userEl && userEl.value ? userEl.value : "", pass: pwd.value };
  }

  /** 保险箱里这个站点的账号。首次读之后就地缓存——宿主侧虽然也已经缓存了解密结果，
   *  但跨进程的同步 JS→Java 调用本身就有成本，没必要每次都问。 */
  function credentials() {
    if (cachedCreds !== undefined) return cachedCreds;
    try {
      const raw = api.pull();
      cachedCreds = raw ? JSON.parse(raw) : null;
    } catch (e) {
      cachedCreds = null;
    }
    return cachedCreds;
  }

  function save() {
    const form = currentForm();
    if (!form) return;
    try {
      api.save(form.user, form.pass);
      cachedCreds = { user: form.user, pass: form.pass };
    } catch (e) {
      /* 宿主没接住就退回手动输入，不影响门户本身 */
    }
  }

  // ---- 静默模式：宿主以 silent 打开时，填完自己点登录，用户不必进浏览器 ----
  // 宿主把"本轮静默是否已经提交过"带进来（页面重载后仍然认得），避免登录↔成功循环
  // 时每次重载都再 POST 一遍；新开一轮门户登录时宿主会把它重置为 false。
  let silentSubmitted = window.__cfPortalSubmitted === true;
  function markSubmitting() {
    state("submitting");
    try {
      if (typeof api.submitting === "function") api.submitting();
      api.log("silent auto submit");
    } catch (e) { }
  }
  function silentClick(pwd) {
    if (silentSubmitted || window.__cfPortalSilent !== true) return;
    silentSubmitted = true;
    try {
      const form = pwd.form || pwd.closest("form");
      const scope = form || pwd.ownerDocument || document;
      const cands = Array.prototype.filter.call(
        scope.querySelectorAll('button, input[type="submit"], input[type="image"], a'), visible);
      let btn = null;
      for (let i = 0; i < cands.length; i++) {
        const el = cands[i];
        const label = ((el.innerText || el.value || el.getAttribute("aria-label") || "") + " "
          + (el.name || "") + " " + (el.id || "") + " " + (el.type || "")).toLowerCase();
        if (/登录|登陆|login|sign\s*in|submit|确定|连接/.test(label)) { btn = el; break; }
        if (!btn && /^submit$/i.test(el.type || "")) btn = el;
      }
      if (btn && typeof btn.click === "function") {
        markSubmitting();
        btn.click();
        state("submitted-button");
      } else if (form && typeof form.requestSubmit === "function") {
        markSubmitting();
        form.requestSubmit();
        state("submitted-form");
      } else if (form) {
        markSubmitting();
        form.submit();
        state("submitted-native");
      } else {
        silentSubmitted = false;
        state("no-submit");
      }
    } catch (e) {
      silentSubmitted = false;
      state("submit-failed");
    }
  }
  function scheduleSilentSubmit(pwd) {
    if (silentSubmitted) return;
    setTimeout(function () { silentClick(pwd); }, 600);
  }

  function fill() {
    const now = Date.now();
    if (now - lastAttempt < 500) return;
    lastAttempt = now;

    const pwd = passwordField();
    if (!pwd) { state("no-form"); return; }
    // 光标在框里说明用户正在自己打，绝不跟他抢。
    if (pwd.ownerDocument.activeElement === pwd) { state("user-typing"); return; }
    if (pwd.value) { state("user-typed"); return; }
    if (pwd.__cfFilledAt && now - pwd.__cfFilledAt < REFILL_AFTER_MS) { state("filled"); return; }

    const res = credentials();
    if (!res || !res.pass) { state("no-vault"); return; }

    const userEl = userField(pwd);
    if (res.user && userEl && !userEl.value && userEl.ownerDocument.activeElement !== userEl) {
      setValue(userEl, res.user);
    }
    setValue(pwd, res.pass);
    pwd.__cfFilledAt = now;
    state("filled");
    try { api.filled(); } catch (e) { }
    if (window.__cfPortalSilent === true) scheduleSilentSubmit(pwd);
  }

  // 只认用户真正动过的输入框：账号框、密码框、邮箱/手机号框。
  function isCredentialInput(t) {
    if (!t || t.tagName !== "INPUT") return false;
    return t.type === "password" || t.type === "text" || t.type === "email" || t.type === "tel";
  }

  document.addEventListener("input", (e) => {
    if (!isCredentialInput(e.target)) return;
    clearTimeout(saveTimer);
    saveTimer = setTimeout(save, SAVE_IDLE_MS);
  }, true);

  // 排障上报：用户点登录时，把"submit 有没有发生、提交到哪里"写进宿主文件日志。
  // logcat 缓冲容易被厂商日志冲掉，只有文件留得住；没有这条只能靠猜。
  function report(what) {
    try { api.log(what); } catch (e) { }
  }

  document.addEventListener("submit", (e) => {
    const f = e.target;
    let d = "submit";
    try {
      d += " action=" + (f.action || "") + " method=" + (f.method || "")
        + " target=" + (f.target || "") + " inFrame=" + (window !== window.top);
    } catch (err) { }
    report(d);
    save();
  }, true);
  document.addEventListener("click", (e) => {
    const t = e.target;
    if (!t) return;
    if (t.tagName === "BUTTON" || (t.tagName === "INPUT" && /submit|button/i.test(t.type))) {
      report("click " + t.tagName + " inFrame=" + (window !== window.top));
      save();
    }
  }, true);

  function watch(doc) {
    if (!doc || !doc.documentElement) return;
    try {
      new MutationObserver(fill).observe(doc.documentElement, { childList: true, subtree: true });
    } catch (e) { }
  }

  // 门户页常见"表单晚于 document_idle 渲染"、"用户点了才展开登录框"，所以持续观察，
  // 靠 500ms 节流 + 凭据缓存压住开销，不设提前结束的窗口。
  watch(document);
  const frames = documents();
  for (let i = 1; i < frames.length; i++) watch(frames[i]);

  setTimeout(fill, 30);
  setTimeout(fill, 150);
  setTimeout(fill, 600);
  setTimeout(fill, 1500);
  setTimeout(fill, 3500);

  // 页面结构摘要：登录框是否在 iframe 里、页面有几个 frame。
  // 「点了没反应」有一半是这种结构问题，先看这一行再谈别的。
  setTimeout(() => {
    let frames = 0;
    try { frames = document.querySelectorAll("iframe, frame").length; } catch (e) { }
    report("page " + location.href + " frames=" + frames
      + " top=" + (window === window.top) + " state=" + lastState);
  }, 900);
})();
