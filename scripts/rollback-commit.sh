#!/usr/bin/env bash
# @behavior: rollback-commit
# @reads: git-commit
# @writes: none
# @side-effect: yes
# @rollback: noop
# @idempotent: yes
set -euo pipefail
. "$(dirname "$0")/../lib/context.sh"
common_need CTX_BASE CTX_CONFIG CTX_STATE_DIR
PRE=$(common_state pre-head)
[ -s "$PRE" ] || common_fail "无提交前 HEAD 记录" 10
HEAD_BEFORE=$(cat "$PRE")
git -C "$CTX_BASE" reset --soft "$HEAD_BEFORE" >/dev/null 2>&1 || common_fail "提交回滚失败" 10
git -C "$CTX_BASE" reset HEAD -- . >/dev/null 2>&1 || true
bash "$(dirname "$0")/rollback-package.sh" >/dev/null
common_emit '{"result":"ok"}'
