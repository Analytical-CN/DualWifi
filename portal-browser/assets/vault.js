/*
 * 门户登录表单回填（注入到系统 WebView 的脚本，替代原来的 WebExtension）。
 *
 * 只做两件事：把宿主加密保存的账号填进当前页面的登录表单；用户改动/提交时
 * 把表单里的账号密码交回宿主保存。判断依据一律是"这一个页面上有没有唯一的
 * 密码输入框"，不按域名猜门户、不按字段名猜语义——门户改版只要仍是单密码框
 * 的登录表单就继续可用。
 *
 * 刻意不做的事：不自动提交。门户提交后常有二次确认、验证码、在线设备数提示，
 * 代点会走错分支；填好后由用户确认再点登录。
 *
 * 与 WebExtension 版的唯一差别是通信层：sendNativeMessage 换成宿主注入的
 * CFPortalVault 对象（pull/save/filled 三个同步方法），其余判断一字未改。
 */
(() => {
  "use strict";
  if (window.__cfPortalVault) return;
  window.__cfPortalVault = true;

  const api = window.CFPortalVault;
  if (!api || typeof api.pull !== "function") return;

  const FILL_WINDOW_MS = 30000;
  const startedAt = Date.now();
  let filled = false;
  let saveTimer = 0;
  let saving = false;
  let lastFillAt = 0;

  function visible(el) {
    if (!el || el.disabled || el.readOnly) return false;
    if (el.type === "hidden") return false;
    const r = el.getBoundingClientRect();
    if (r.width < 2 || r.height < 2) return false;
    const s = getComputedStyle(el);
    return s.visibility !== "hidden" && s.display !== "none";
  }

  // 唯一密码框才算登录表单：出现两个及以上多半是注册 / 改密页，不去猜哪个是登录。
  function passwordField() {
    const list = Array.prototype.filter.call(
      document.querySelectorAll('input[type="password"]'), visible);
    return list.length === 1 ? list[0] : null;
  }

  function userField(pwd) {
    const scope = pwd.form || pwd.closest("form") || document;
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
  function setValue(el, value) {
    const desc = Object.getOwnPropertyDescriptor(Object.getPrototypeOf(el), "value");
    if (desc && desc.set) desc.set.call(el, value); else el.value = value;
    el.dispatchEvent(new Event("input", { bubbles: true }));
    el.dispatchEvent(new Event("change", { bubbles: true }));
  }

  function currentForm() {
    const pwd = passwordField();
    if (!pwd || pwd.value.length < 4) return null;
    const userEl = userField(pwd);
    return { user: userEl && userEl.value ? userEl.value : "", pass: pwd.value };
  }

  function save() {
    if (saving) return;
    const form = currentForm();
    if (!form) return;
    saving = true;
    try {
      api.save(form.user, form.pass);
    } catch (e) {
      /* 宿主没接住就退回手动输入，不影响门户本身 */
    }
    saving = false;
  }

  function scheduleSave() {
    clearTimeout(saveTimer);
    saveTimer = setTimeout(save, 700);
  }

  function fill() {
    if (filled) return;
    const now = Date.now();
    // 门户页的表单可能晚十几秒才渲染：30 秒窗口内持续观察，之后不再打扰页面。
    if (now - startedAt > FILL_WINDOW_MS) return;
    if (now - lastFillAt < 700) return;
    lastFillAt = now;
    const pwd = passwordField();
    if (!pwd) return;
    let res = null;
    try {
      const raw = api.pull();
      res = raw ? JSON.parse(raw) : null;
    } catch (e) {
      res = null;
    }
    if (!res || !res.pass || filled) return;
    const target = passwordField();
    if (!target || target.value) return; // 用户已经自己打了，不覆盖
    const userEl = userField(target);
    if (res.user && userEl && !userEl.value) setValue(userEl, res.user);
    setValue(target, res.pass);
    filled = true;
    try { api.filled(); } catch (e) { }
  }

  document.addEventListener("input", (e) => {
    const t = e.target;
    if (!t || t.tagName !== "INPUT") return;
    if (t.type === "password" || t.type === "text" || t.type === "email" || t.type === "tel") scheduleSave();
  }, true);
  document.addEventListener("submit", save, true);
  document.addEventListener("click", (e) => {
    const t = e.target;
    if (!t) return;
    if (t.tagName === "BUTTON" || (t.tagName === "INPUT" && /submit|button/i.test(t.type))) save();
  }, true);

  // 门户页常见"表单晚于 document_idle 渲染"，先按时间点试几次，再用观察器兜住。
  setTimeout(fill, 200);
  setTimeout(fill, 1200);
  setTimeout(fill, 3000);
  if (document.documentElement) {
    new MutationObserver(() => fill())
      .observe(document.documentElement, { childList: true, subtree: true });
  }
})();
