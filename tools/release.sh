#!/usr/bin/env bash
# @behavior: release
# @requires: none
# @reads: module.prop,files/dualwifi.dex,files/portal.apk,feedbooster/feedbooster.apk
# @writes: build/dualwifi-*.zip,build/.fingerprint/*
# @side-effect: yes
# @rollback: rollback-release
# @idempotent: yes
# 双WiFi 本地发版闭环（dev 通道）：指纹比对 → 增量编译 → 升版本 → 打包 → manifest
# → commit → deploy → verify。不碰 GitHub（上传由 tools/publish.sh 负责）。
# 正常 / 失败都只输出一行；完整日志留 build/.fingerprint/release.log。
# 退出码：0 成功 / 10-19 校验失败 / 20-29 环境依赖 / 30-39 设备 / 40-49 部分成功需回滚。
# --dry-run：只做指纹比对，不编译、不升版本、不推设备。
set -euo pipefail

BASE=$(cd "$(dirname "$0")/.." && pwd)
DEVKIT=${DEVKIT:-$HOME/Data/devkit}
ADB_SH=${ADB_SH:-$DEVKIT/adb/adb.sh}
REMOTE_DIR=${REMOTE_DIR:-/sdcard/download/magisk/DualWifi}
FP="$BASE/build/.fingerprint"
mkdir -p "$FP"
LOG_FILE="$FP/release.log"
ROLLBACK="$FP/module.prop.pre"
PUBLISHED="$FP/published"
MANIFEST="$FP/manifest.json"
AUDIT="$FP/audit.jsonl"
LOCK="$FP/release.lock"
: > "$LOG_FILE"

DRY_RUN=0
[ "${1:-}" = "--dry-run" ] && DRY_RUN=1

BUMPED=0
PUSHED=0
COMMITTED=0
COMMIT_STATE=skipped
PRE_HEAD=""
FAIL_CODE=10
FAIL_MSG=""
STEPS="init"
AUDIT_ON=0   # dry-run / skip 是预检，不写审计、不算一次发版

audit() {
  # 审计：版本、通道、commit、产物哈希、设备、各步结果、最终状态落盘。
  local result=$1
  printf '{"ts":"%s","behavior":"release","channel":"dev","version":"%s","code":"%s","commit":"%s","zip":"%s","zip_sha256":"%s","device":"%s","steps":"%s","result":"%s"}\n' \
    "$(date -u +%FT%TZ)" "${NEW_VER:-}" "${NEW_CODE:-}" \
    "$(git -C "$BASE" rev-parse --short HEAD 2>/dev/null || true)" \
    "${ZIP_NAME:-}" "${ZIP_SHA:-}" "${SERIAL:-}" "$STEPS" "$result" >> "$AUDIT"
}

on_exit() {
  rc=$?
  trap - EXIT
  for _pid in "${BG_PID[@]:-}"; do kill "$_pid" 2>/dev/null || true; done
  wait 2>/dev/null || true
  if [ "$rc" -ne 0 ]; then
    # commit 在 deploy 之前：deploy/verify 失败必须回滚到提交前状态（规范 §8）。
    if [ "$COMMITTED" -eq 1 ] && [ "$PRE_HEAD" != "$(git -C "$BASE" rev-parse HEAD 2>/dev/null)" ]; then
      git -C "$BASE" reset --soft "$PRE_HEAD" >/dev/null 2>&1 || true
      git -C "$BASE" reset HEAD -- . >/dev/null 2>&1 || true
      [ -f "$ROLLBACK" ] && cp -f "$ROLLBACK" "$PROP" 2>/dev/null || true
      STEPS="$STEPS,rollback-commit"
    elif [ "$BUMPED" -eq 1 ] && [ "$PUSHED" -eq 0 ] && [ -f "$ROLLBACK" ]; then
      cp -f "$ROLLBACK" "$PROP" 2>/dev/null || true
      STEPS="$STEPS,rollback-version"
    fi
    rm -f "$LOG_FILE".dex "$LOG_FILE".portal "$LOG_FILE".feedbooster
    [ "$AUDIT_ON" -eq 1 ] && audit "failed:$rc"
    printf 'release failed: %s\n' "${FAIL_MSG:-rc=$rc（详见 $LOG_FILE）}" >&2
  else
    [ "$AUDIT_ON" -eq 1 ] && audit ok
  fi
  rm -f "$ROLLBACK"
  exit "$rc"
}
trap on_exit EXIT
trap 'FAIL_MSG="命令失败($LINENO): $BASH_COMMAND"; FAIL_CODE=50' ERR

log()  { printf '%s\n' "$*" >> "$LOG_FILE"; }
fail() { FAIL_MSG="$1"; FAIL_CODE=${2:-10}; exit "$FAIL_CODE"; }
run()  {
  _label=$1; shift
  if ! "$@" >> "$LOG_FILE" 2>&1; then
    _why=$(tail -n 2 "$LOG_FILE" | tr '\n' ' ' | cut -c1-160)
    fail "$_label 失败：${_why:-无输出}" 30
  fi
}

# 同工程同通道同一时刻只允许一个实例（规范 §7）。
exec 9>"$LOCK"
flock -n 9 || fail "release 已在运行（锁: $LOCK）" 20

# 后台任务各写独立日志：并行编译时输出不会交错；wait 后回收。
declare -A BG_PID
bg_run() {
  _label=$1 _tag=$2; shift 2
  ( "$@" >> "$LOG_FILE.$_tag" 2>&1 ) &
  BG_PID[$_tag]=$!
}
bg_wait() {
  _tag=$1 _label=$2
  if ! wait "${BG_PID[$_tag]}"; then
    for _t in "${!BG_PID[@]}"; do
      [ "$_t" = "$_tag" ] && continue
      wait "${BG_PID[$_t]}" 2>/dev/null || true
    done
    _why=$(tail -n 2 "$LOG_FILE.$_tag" 2>/dev/null | tr '\n' ' ' | cut -c1-160)
    fail "$_label 失败：${_why:-无输出}" 20
  fi
  rm -f "$LOG_FILE.$_tag"
}

# ---- resolve-version(dev)：解析当前版本，重跑复用已提交版本 ----
PROP="$BASE/module.prop"
CUR_VER=$(sed -n 's/^version=//p' "$PROP" | head -n1)
CUR_CODE=$(sed -n 's/^versionCode=//p' "$PROP" | head -n1)
case "$CUR_CODE" in ''|*[!0-9]*) fail "module.prop versionCode 非法: $CUR_CODE" ;; esac
MINOR=$(printf '%s' "$CUR_VER" | sed -n 's/^v1\.\([0-9][0-9]*\)$/\1/p')
case "$MINOR" in ''|*[!0-9]*) fail "module.prop version 格式非法（期望 v1.NN）: $CUR_VER" ;; esac

LAST_SUBJECT=$(git -C "$BASE" log -1 --pretty=%s 2>/dev/null || true)
COMMIT_DONE=0
if [ "$LAST_SUBJECT" = "release: DualWifi $CUR_VER" ]; then
  NEW_VER=$CUR_VER
  NEW_CODE=$CUR_CODE
  COMMIT_DONE=1
  PRE_HEAD=$(git -C "$BASE" rev-parse HEAD~1 2>/dev/null || true)
else
  NEW_VER=${VERSION:-"v1.$((MINOR + 1))"}
  PRE_HEAD=$(git -C "$BASE" rev-parse HEAD 2>/dev/null || true)
fi
_new_minor=$(printf '%s' "$NEW_VER" | sed -n 's/^v1\.\([0-9][0-9]*\)$/\1/p')
case "$_new_minor" in ''|*[!0-9]*) fail "VERSION 格式非法（期望 v1.NN）: $NEW_VER" ;; esac
NEW_CODE=${VERSION_CODE:-$((_new_minor + 100))}
case "$NEW_CODE" in ''|*[!0-9]*) fail "versionCode 非法: $NEW_CODE" ;; esac

# ---- 指纹：三个源码树各扫描一次，need_build / mark_built / pub_fingerprint 共用 ----
declare -A FP_CACHE
fingerprint() {
  _key=$1; shift
  if [ -z "${FP_CACHE[$_key]:-}" ]; then
    FP_CACHE[$_key]=$(find "$@" -type f 2>/dev/null | LC_ALL=C sort | xargs -r sha256sum 2>/dev/null | sha256sum | cut -d' ' -f1)
  fi
  printf '%s' "${FP_CACHE[$_key]}"
}
need_build() {
  _key=$1; _out=$2; shift 2
  _cur=$(fingerprint "$_key" "$@")
  _old=$(cat "$FP/$_key" 2>/dev/null || true)
  if [ "$_cur" = "$_old" ] && [ -s "$_out" ]; then return 1; fi
  return 0
}
mark_built() { _key=$1; shift; printf '%s\n' "$(fingerprint "$_key" "$@")" > "$FP/$_key"; }

PORTAL_SRC="$BASE/dualwifi-src/portal-browser"
DEX_SRCS=("$BASE/dualwifi-src/dualwifi" "$BASE/dualwifi-src/tunnel" "$BASE/build.sh")
PORTAL_SRCS=("$PORTAL_SRC/src" "$PORTAL_SRC/assets" "$PORTAL_SRC/res" \
  "$PORTAL_SRC/AndroidManifest.xml" "$PORTAL_SRC/build.gradle" \
  "$PORTAL_SRC/settings.gradle" "$PORTAL_SRC/gradle.properties" "$PORTAL_SRC/build.sh")
FB_SRCS=("$BASE/feedbooster/src" "$BASE/feedbooster/res" \
  "$BASE/feedbooster/AndroidManifest.xml" "$BASE/feedbooster/build.sh" \
  "$BASE/feedbooster/debug.keystore" "$BASE/LICENSE")

# 预先建立三份源码指纹缓存：原来 pub_fingerprint 与 need_build 各扫一遍，
# 现在每棵树只 find+sha256 一次（合并重复步骤）。
fingerprint dex "${DEX_SRCS[@]}" >/dev/null
fingerprint portal "${PORTAL_SRCS[@]}" >/dev/null
fingerprint feedbooster "${FB_SRCS[@]}" >/dev/null

pub_fingerprint() {
  {
    grep -v -e '^version=' -e '^versionCode=' "$PROP" || true
    for f in config.sh service.sh uninstall.sh webui.sh LICENSE customize.sh hot-install.sh strip.sh package.sh; do
      printf '%s\n' "$f"; sha256sum "$BASE/$f" 2>/dev/null || true
    done
    printf 'dex=%s\nportal=%s\nfeedbooster=%s\n' "${FP_CACHE[dex]}" "${FP_CACHE[portal]}" "${FP_CACHE[feedbooster]}"
    find "$BASE/dualwifi-src/webroot" "$BASE/files/hev-socks5-tunnel" \
      "$BASE/files/hev-socks5-tunnel.LICENSE" -type f 2>/dev/null \
      | LC_ALL=C sort | xargs -r sha256sum
  } | sha256sum | cut -d' ' -f1
}

PUB_FP=$(pub_fingerprint)
if [ -f "$PUBLISHED" ] && [ "$(cat "$PUBLISHED")" = "$PUB_FP" ]; then
  printf 'release skip version=%s reason=no-source-change\n' "$CUR_VER"
  exit 0
fi
if [ "$DRY_RUN" -eq 1 ]; then
  _would=""
  need_build dex "$BASE/files/dualwifi.dex" "${DEX_SRCS[@]}" && _would="$_would dex"
  need_build portal "$BASE/files/portal.apk" "${PORTAL_SRCS[@]}" && _would="$_would portal"
  need_build feedbooster "$BASE/feedbooster/feedbooster.apk" "${FB_SRCS[@]}" && _would="$_would feedbooster"
  printf 'release dry-run version=%s would-build=%s\n' "$NEW_VER" "${_would:-none}"
  exit 0
fi

AUDIT_ON=1   # 从这里开始才是真发版，计入审计

# ---- build：三个独立编译并行；各自按需跳过 ----
build_portal() {
  sh "$PORTAL_SRC/build.sh"
  local apk="$PORTAL_SRC/build/outputs/apk/debug/dualwifi-portal-debug.apk"
  [ -s "$apk" ] || { echo "portal apk 未生成: $apk" >&2; return 1; }
  cp -f "$apk" "$BASE/files/portal.apk"
}
build_feedbooster() {
  sh "$BASE/feedbooster/build.sh"
  local out="$BASE/build/feedbooster/feedbooster.apk"
  [ -s "$out" ] || { echo "feedbooster apk 未生成: $out" >&2; return 1; }
  cp -f "$out" "$BASE/feedbooster/feedbooster.apk"
}

BUILT=""
NEED_DEX=0 NEED_PORTAL=0 NEED_FB=0
if need_build dex "$BASE/files/dualwifi.dex" "${DEX_SRCS[@]}"; then NEED_DEX=1; fi
if need_build portal "$BASE/files/portal.apk" "${PORTAL_SRCS[@]}"; then NEED_PORTAL=1; fi
if need_build feedbooster "$BASE/feedbooster/feedbooster.apk" "${FB_SRCS[@]}"; then NEED_FB=1; fi

if [ "$NEED_DEX" -eq 1 ]; then bg_run "编译守护" dex sh "$BASE/build.sh"; fi
if [ "$NEED_PORTAL" -eq 1 ]; then bg_run "编译门户" portal build_portal; fi
if [ "$NEED_FB" -eq 1 ]; then bg_run "编译 FeedBooster" feedbooster build_feedbooster; fi
if [ "$NEED_DEX" -eq 1 ]; then
  bg_wait dex "编译守护"; mark_built dex "${DEX_SRCS[@]}"; BUILT="$BUILT dex"
fi
if [ "$NEED_PORTAL" -eq 1 ]; then
  bg_wait portal "编译门户"; mark_built portal "${PORTAL_SRCS[@]}"; BUILT="$BUILT portal"
fi
if [ "$NEED_FB" -eq 1 ]; then
  bg_wait feedbooster "编译 FeedBooster"; mark_built feedbooster "${FB_SRCS[@]}"; BUILT="$BUILT feedbooster"
fi
STEPS="build"

# ---- 升版本号：编译全部成功后才写 ----
cp -f "$PROP" "$ROLLBACK"
sed -i "s/^version=.*/version=$NEW_VER/; s/^versionCode=.*/versionCode=$NEW_CODE/" "$PROP"
BUMPED=1
log "version=$NEW_VER code=$NEW_CODE"

# ---- package：拼包 + 写 manifest（产物清单与哈希）----
run "打包" env SKIP_BUILD=1 sh "$BASE/package.sh"
ZIP="$BASE/build/dualwifi-${NEW_CODE}-${NEW_VER}.zip"
[ -s "$ZIP" ] || fail "构建产物不存在: $ZIP" 10
ZIP_NAME=$(basename "$ZIP")
ZIP_SHA=$(sha256sum "$ZIP" | cut -d' ' -f1)
printf '{"version":"%s","code":"%s","zip":"%s","sha256":"%s","built":"%s","pub_fp":"%s"}\n' \
  "$NEW_VER" "$NEW_CODE" "$ZIP_NAME" "$ZIP_SHA" "${BUILT:-none}" "$PUB_FP" > "$MANIFEST"
STEPS="$STEPS,package"

# ---- commit：打包成功后、deploy 前，只提交一次 ----
GIT_MSG="release: DualWifi $NEW_VER"
if [ "$COMMIT_DONE" -eq 1 ]; then
  COMMITTED=1
  COMMIT_STATE=reused
  log "git commit 已存在: $GIT_MSG"
else
  run "暂存发版变更" git -C "$BASE" add -- module.prop files/dualwifi.dex files/portal.apk feedbooster/feedbooster.apk
  if git -C "$BASE" diff --cached --quiet; then
    COMMIT_STATE=skipped
    log "无待提交变更，跳过 commit"
  else
    run "提交发版变更" git -C "$BASE" commit -m "$GIT_MSG"
    COMMITTED=1
    COMMIT_STATE=committed
  fi
fi
STEPS="$STEPS,commit:$COMMIT_STATE"

# ---- deploy：设备选择与热安装 ----
[ -x "$ADB_SH" ] || fail "adb 入口不可用: $ADB_SH" 20
PICK_LOG="$FP/pick.$$"
"$ADB_SH" ip > "$PICK_LOG" 2>&1 || true
cat "$PICK_LOG" >> "$LOG_FILE"
SERIAL=$(sed -n 's/^目标: \([^（]*\).*/\1/p' "$PICK_LOG" | head -n1 | tr -d ' ')
rm -f "$PICK_LOG"
[ -n "$SERIAL" ] || fail "adb.sh 没选出目标设备（Y700 / TB322FC），详见 $LOG_FILE" 30
ADB=${ADB:-$DEVKIT/bin/adb}
[ -x "$ADB" ] || fail "adb 不可用: $ADB" 20
log "device -> $SERIAL"

run "创建设备目录" "$ADB" -s "$SERIAL" shell "mkdir -p '$REMOTE_DIR'"
run "推送安装包" "$ADB" -s "$SERIAL" push "$ZIP" "$REMOTE_DIR/"
run "热安装" "$ADB" -s "$SERIAL" shell "su -c 'ksud module install \"$REMOTE_DIR/$ZIP_NAME\"'"
PUSHED=1
STEPS="$STEPS,deploy"

# 门户 APK 交给 hot-install.sh → service.sh hot 的 ensure_portal_app 处理，
# 这里不再 pm install -r：避免与后台并发撞车、跳过 portal-owner 补设。
LOCAL_APK_MD5=$(md5sum "$BASE/files/portal.apk" | cut -d' ' -f1)
PREV_APK_MD5=$(cat "$FP/portal-apk.md5" 2>/dev/null || true)
APK=unchanged
if [ "$LOCAL_APK_MD5" != "$PREV_APK_MD5" ]; then APK=changed; fi
printf '%s\n' "$LOCAL_APK_MD5" > "$FP/portal-apk.md5"

# ---- verify：独立行为，只读断言模块已切到新版本（热装异步，最多 3 次）----
VERIFY=ok
for _i in 1 2 3; do
  DEV_VER=$("$ADB" -s "$SERIAL" shell \
    "su -c 'grep ^version= /data/adb/modules/dualwifi/module.prop 2>/dev/null | cut -d= -f2'" \
    2>> "$LOG_FILE" | tr -d '\r' | tail -n1 || true)
  [ "$DEV_VER" = "$NEW_VER" ] && break
  [ "$_i" -lt 3 ] && sleep 1
done
[ "$DEV_VER" = "$NEW_VER" ] || { VERIFY=failed; fail "verify 失败：设备版本 $DEV_VER != $NEW_VER" 40; }
STEPS="$STEPS,verify:$VERIFY"

printf '%s\n' "$PUB_FP" > "$PUBLISHED"
printf 'release ok version=%s zip=%s built=%s apk=%s commit=%s verify=%s\n' \
  "$NEW_VER" "$ZIP_NAME" "${BUILT:-none}" "$APK" "$COMMIT_STATE" "$VERIFY"
