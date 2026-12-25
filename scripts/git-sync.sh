#!/usr/bin/env bash
# @behavior: git-sync
# @requires: verify-provenance
# @reads: provenance
# @writes: git-commit
# @side-effect: yes
# @rollback: noop
# @idempotent: yes
# 远端推送不可逆；失败需人工处置，不自动 force push。tag 由框架成功结束后生成（规范 §2）。
set -euo pipefail
. "$(dirname "$0")/../lib/context.sh"
common_need CTX_BASE CTX_CONFIG CTX_VERSION CTX_LOG
MSG=$(common_config GIT_MSG_TPL); MSG="${MSG//\{version\}/$CTX_VERSION}"
git -C "$CTX_BASE" add -A >> "$CTX_LOG" 2>&1 || common_fail "暂存失败" 10
if git -C "$CTX_BASE" diff --cached --quiet; then
  STATE=skipped
elif [ "$(git -C "$CTX_BASE" log -1 --format=%s 2>/dev/null || true)" = "$MSG" ]; then
  git -C "$CTX_BASE" commit --amend --no-edit >> "$CTX_LOG" 2>&1 || common_fail "并入提交失败" 10
  STATE=amended
else
  git -C "$CTX_BASE" commit -m "$MSG" >> "$CTX_LOG" 2>&1 || common_fail "提交失败" 10
  STATE=committed
fi
git -C "$CTX_BASE" push origin HEAD:main >> "$CTX_LOG" 2>&1 || common_fail "推送 main 失败" 30
common_emit "{\"state\":\"$STATE\",\"message\":\"$MSG\",\"tag\":\"framework-managed\"}"
