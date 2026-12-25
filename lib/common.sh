#!/usr/bin/env bash
# 工程内公共库：只放配置读取、产物路径、GitHub 凭据。
# 日志/退出/结果输出委托框架 bootstrap；git/锁/审计/版本解析/tag 由框架提供，不在此复制（规范 §4）。
set -euo pipefail

COMMON_ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)

common_config() {
  local key=$1 raw
  : "${CTX_CONFIG:=$COMMON_ROOT/config/project.env}"
  raw=$(sed -n "s/^${key}=//p" "$CTX_CONFIG" | head -n1)
  printf '%s' "${raw//\$HOME/$HOME}"
}
common_state() { printf '%s/%s\n' "${CTX_STATE_DIR:-$COMMON_ROOT/build/.fingerprint}" "$1"; }
common_emit()  { emit "$1"; }
common_log()   { log "$*"; }
common_fail()  { die "$1" "${2:-10}"; }
common_need()  { local n=$1; [ -n "${!n:-}" ] || die "缺少上下文 $n" 10; }
common_api()   { printf 'https://api.github.com/repos/%s' "$(common_config GITHUB_REPO)"; }
AUTH=()
common_auth() {
  local token
  common_need CTX_TOKEN_FILE
  token=$(tr -d '\r\n' < "$CTX_TOKEN_FILE")
  [ -n "$token" ] || die "token 为空" 20
  AUTH=(-H "Authorization: token $token" -H "Accept: application/vnd.github+json" -H "X-GitHub-Api-Version: 2022-11-28")
}
