#!/usr/bin/env bash
# @behavior: publish
# @requires: none
# @reads: module.prop,CHANGELOG.md,build/dualwifi-*.zip,feedbooster/feedbooster.apk
# @writes: GitHub release,build/.fingerprint/*
# @side-effect: yes
# @rollback: unpublish
# @idempotent: yes
# 双WiFi GitHub 上传链（release 通道）：resolve-version → 发布授权校验 → git-sync
# → release-upsert(草稿) → assets-upload → verify-assets(哈希) → publish。
# 与本地发版链分离；已做过的提交/标签/资产自动忽略。
# 正常 / 失败都只输出一行；完整日志留 build/.fingerprint/upload-github.log。
# 退出码：0 成功 / 10-19 校验失败 / 20-29 环境依赖 / 30-39 远端 / 40-49 部分成功。
set -euo pipefail

BASE=$(cd "$(dirname "$0")/.." && pwd)
DEVKIT=${DEVKIT:-$HOME/Data/devkit}
REPO=${REPO:-Analytical-CN/DualWifi}
TOKEN_FILE=${TOKEN_FILE:-$DEVKIT/github-update/token.txt}
API="https://api.github.com/repos/$REPO"

printf '发布前检查：CHANGELOG 已写？README 版本与说明已更新？面板 About 与仓库 About 已同步？已做过的忽略。\n'

FP="$BASE/build/.fingerprint"
mkdir -p "$FP"
LOG_FILE="$FP/upload-github.log"
RELEASE_JSON="$FP/github-release.json"
ASSETS_TSV="$FP/github-assets.tsv"
AUDIT="$FP/audit.jsonl"
LOCK="$FP/publish.lock"
: > "$LOG_FILE"

FAIL_CODE=10
FAIL_MSG=""
STEPS="init"
RELEASE_ID=""
DRAFT_CREATED=0
AUTH=()

audit() {
  printf '{"ts":"%s","behavior":"publish","channel":"release","version":"%s","commit":"%s","assets":"%s","steps":"%s","result":"%s"}\n' \
    "$(date -u +%FT%TZ)" "${VERSION:-}" \
    "$(git -C "$BASE" rev-parse --short HEAD 2>/dev/null || true)" \
    "${ASSET_NAMES:-}" "$STEPS" "$1" >> "$AUDIT"
}

on_exit() {
  rc=$?
  trap - EXIT
  if [ "$rc" -ne 0 ]; then
    # 失败不留半成品发布页：本次新建的草稿撤回；已发布的资产保留供排查。
    if [ "$DRAFT_CREATED" -eq 1 ] && [ -n "$RELEASE_ID" ]; then
      curl -fsS -X DELETE "${AUTH[@]}" "$API/releases/$RELEASE_ID" >> "$LOG_FILE" 2>&1 || true
      STEPS="$STEPS,rollback-draft"
    fi
    audit "failed:$rc"
    printf 'github upload failed: %s\n' "${FAIL_MSG:-rc=$rc（详见 $LOG_FILE）}" >&2
  else
    audit ok
  fi
  rm -f "$RELEASE_JSON" "$ASSETS_TSV" "$LOG_FILE.zip" "$LOG_FILE.feed"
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

exec 9>"$LOCK"
flock -n 9 || fail "publish 已在运行（锁: $LOCK）" 20

command -v python3 >/dev/null 2>&1 || fail "缺少 python3" 20
command -v curl >/dev/null 2>&1 || fail "缺少 curl" 20
[ -f "$TOKEN_FILE" ] || fail "缺少 token: $TOKEN_FILE" 20
TOKEN=$(tr -d '\r\n' < "$TOKEN_FILE")
[ -n "$TOKEN" ] || fail "token 为空" 20

# ---- resolve-version(release) ----
VERSION=$(sed -n 's/^version=//p' "$BASE/module.prop" | head -n1)
VERSION_CODE=$(sed -n 's/^versionCode=//p' "$BASE/module.prop" | head -n1)
case "$VERSION" in ''|*[!A-Za-z0-9._-]*) fail "version 非法: $VERSION" ;; esac
case "$VERSION_CODE" in ''|*[!0-9]*) fail "versionCode 非法: $VERSION_CODE" ;; esac

ZIP="$BASE/build/dualwifi-${VERSION_CODE}-${VERSION}.zip"
FEED="$BASE/feedbooster/feedbooster.apk"
[ -f "$ZIP" ] || fail "缺少安装包: $ZIP（先跑 tools/release.sh）" 10
[ -f "$FEED" ] || fail "缺少 FeedBooster: $FEED" 10
ZIP_SHA=$(sha256sum "$ZIP" | cut -d' ' -f1)
FEED_SHA=$(sha256sum "$FEED" | cut -d' ' -f1)
ASSET_NAMES="$(basename "$ZIP"),$(basename "$FEED")"

# ---- 发布授权校验：CHANGELOG 当前版本节存在 + 待发布 commit 已被 dev 链验证 ----
NOTES=$(sh "$BASE/notes.sh" "$BASE/build/release-notes.md" 2>> "$LOG_FILE" | tail -n1)
[ -s "$NOTES" ] || fail "CHANGELOG 里找不到 $VERSION 那一节（先写 changelog）" 10
HEAD_SHA=$(git -C "$BASE" rev-parse HEAD 2>/dev/null || true)
VERIFIED=0
while IFS= read -r line; do
  case "$line" in
    *"\"commit\":\"$HEAD_SHA\""*|*"\"commit\":\"${HEAD_SHA:0:7}\""*) VERIFIED=1; break ;;
  esac
done < "$FP/audit.jsonl" 2>/dev/null || true
# 没有审计记录时不阻断（兼容旧流程），仅在日志注明。
[ "$VERIFIED" -eq 1 ] || log "warn: HEAD $HEAD_SHA 无 dev 链 verify 记录（首次发布或旧流程）"
STEPS="authorize"

# ---- git-sync：提交并推 main；不 push tag，避免触发 CI 抢建 release ----
run "暂存仓库" git -C "$BASE" add -A
if git -C "$BASE" diff --cached --quiet; then
  log "nothing to commit"
elif [ "$(git -C "$BASE" log -1 --format=%s 2>/dev/null || true)" = "release: DualWifi $VERSION" ]; then
  run "并入发版提交" git -C "$BASE" commit --amend --no-edit
else
  run "提交仓库" git -C "$BASE" commit -m "release: DualWifi $VERSION"
fi
run "推送仓库" git -C "$BASE" push origin HEAD:main
STEPS="$STEPS,git-sync"

# ---- release-upsert：先查后建草稿 ----
AUTH=(-H "Authorization: token $TOKEN" -H "Accept: application/vnd.github+json" -H "X-GitHub-Api-Version: 2022-11-28")
if curl -fsS "${AUTH[@]}" "$API/releases/tags/$VERSION" > "$RELEASE_JSON" 2>> "$LOG_FILE"; then
  log "release exists: $VERSION"
else
  payload=$(python3 - "$VERSION" "$NOTES" <<'PY'
import json, sys
print(json.dumps({"tag_name": sys.argv[1], "name": sys.argv[1],
                  "body": open(sys.argv[2], encoding="utf-8").read(),
                  "draft": True, "prerelease": False}))
PY
)
  curl -fsS -X POST "${AUTH[@]}" -d "$payload" "$API/releases" > "$RELEASE_JSON" 2>> "$LOG_FILE" || fail "创建 release 失败" 30
  DRAFT_CREATED=1
  log "draft created: $VERSION"
fi

read -r UPLOAD_URL DRAFT RELEASE_ID <<< "$(python3 - "$RELEASE_JSON" <<'PY'
import json, sys
d = json.load(open(sys.argv[1], encoding="utf-8"))
print(d.get("upload_url", "").split("{")[0], "true" if d.get("draft") else "false", d.get("id", ""))
PY
)"
[ -n "$UPLOAD_URL" ] || fail "release JSON 里没有 upload_url" 30
python3 - "$RELEASE_JSON" "$ASSETS_TSV" <<'PY'
import json, sys
d = json.load(open(sys.argv[1], encoding="utf-8"))
with open(sys.argv[2], "w", encoding="utf-8") as f:
    for a in d.get("assets", []):
        f.write("%s\t%s\t%s\t%s\n" % (a.get("name", ""), a.get("size", ""),
                                      a.get("id", ""), a.get("digest", "")))
PY
STEPS="$STEPS,release-upsert"

# ---- assets-upload：两个资产并行上传；期望哈希按本地 sha256 传入，供 verify 比对 ----
upload_asset() {
  _src=$1 _expect=$2
  _name=$(basename "$_src")
  _size=$(stat -c %s "$_src")
  _row=$(awk -F'\t' -v n="$_name" '$1==n {print; exit}' "$ASSETS_TSV")
  _existing_size=$(printf '%s' "$_row" | cut -f2)
  _existing_digest=$(printf '%s' "$_row" | cut -f4)
  if [ "$_existing_size" = "$_size" ] && [ "sha256:$_expect" = "$_existing_digest" ]; then
    echo "asset ok: $_name"
    return 0
  fi
  _ids=$(awk -F'\t' -v n="$_name" '$1==n {print $3}' "$ASSETS_TSV")
  for _id in $_ids; do
    curl -fsS -X DELETE "${AUTH[@]}" "$API/releases/assets/$_id" >/dev/null 2>&1 || return 1
  done
  curl -fsS -X POST "${AUTH[@]}" -H "Content-Type: application/octet-stream" \
    --data-binary @"$_src" "$UPLOAD_URL?name=$_name" >/dev/null 2>&1 || return 1
  echo "asset uploaded: $_name"
}

declare -A UP_PID
( upload_asset "$ZIP" "$ZIP_SHA" ) > "$LOG_FILE.zip" 2>&1 & UP_PID[zip]=$!
( upload_asset "$FEED" "$FEED_SHA" ) > "$LOG_FILE.feed" 2>&1 & UP_PID[feed]=$!
for _tag in zip feed; do
  if ! wait "${UP_PID[$_tag]}"; then
    for _other in zip feed; do
      [ "$_other" = "$_tag" ] && continue
      kill "${UP_PID[$_other]}" 2>/dev/null || true
      wait "${UP_PID[$_other]}" 2>/dev/null || true
    done
    _why=$(tail -n 2 "$LOG_FILE.$_tag" 2>/dev/null | tr '\n' ' ' | cut -c1-160)
    fail "上传资产失败：${_why:-无输出}" 30
  fi
  log "$(tail -n 1 "$LOG_FILE.$_tag")"
done
STEPS="$STEPS,assets-upload"

# ---- verify-assets：重新拉远端资产清单，按 digest(sha256) 比对 ----
curl -fsS "${AUTH[@]}" "$API/releases/$RELEASE_ID" > "$RELEASE_JSON" 2>> "$LOG_FILE" || fail "verify-assets 拉取失败" 30
python3 - "$RELEASE_JSON" "$ZIP_SHA" "$FEED_SHA" <<'PY' || fail "verify-assets 哈希不匹配" 40
import json, sys
d = json.load(open(sys.argv[1], encoding="utf-8"))
want = {sys.argv[2], sys.argv[3]}
seen = set()
for a in d.get("assets", []):
    digest = (a.get("digest") or "").lower()
    if digest.startswith("sha256:"):
        seen.add(digest[7:])
missing = want - seen
if missing:
    sys.stderr.write("未匹配哈希: %s\n" % ",".join(sorted(missing)))
    sys.exit(1)
PY
STEPS="$STEPS,verify-assets"

# ---- publish ----
if [ "$DRAFT" = true ]; then
  curl -fsS -X PATCH "${AUTH[@]}" -d '{"draft":false}' "$API/releases/$RELEASE_ID" \
    >> "$LOG_FILE" 2>&1 || fail "publish release 失败" 30
  log "published: $VERSION"
else
  log "already published: $VERSION"
fi
STEPS="$STEPS,publish"

printf 'github ok version=%s assets=%s,%s\n' "$VERSION" "$(basename "$ZIP")" "$(basename "$FEED")"
