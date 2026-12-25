#!/usr/bin/env bash
# @behavior: commit
# @requires: package
# @reads: package
# @writes: git-commit
# @side-effect: yes
# @rollback: rollback-commit
# @idempotent: yes
set -euo pipefail
. "$(dirname "$0")/../lib/context.sh"
common_need CTX_BASE CTX_CONFIG CTX_VERSION CTX_LOG
MSG=$(common_config GIT_MSG_TPL); MSG="${MSG//\{version\}/$CTX_VERSION}"
git -C "$CTX_BASE" rev-parse HEAD > "$(common_state pre-head)" 2>/dev/null || true
HEAD_NOW=$(git -C "$CTX_BASE" log -1 --format=%s 2>/dev/null || true)
if [ "$HEAD_NOW" = "$MSG" ]; then
  common_emit "{\"state\":\"reused\",\"message\":\"$MSG\"}"; exit 0
fi
IFS=, read -r -a FILES <<< "$(common_config COMMIT_FILES)"
git -C "$CTX_BASE" add -- "${FILES[@]}" >> "$CTX_LOG" 2>&1 || common_fail "暂存失败" 10
if git -C "$CTX_BASE" diff --cached --quiet; then
  common_emit '{"state":"skipped","message":"nothing to commit"}'; exit 0
fi
git -C "$CTX_BASE" commit -m "$MSG" >> "$CTX_LOG" 2>&1 || common_fail "提交失败" 10
common_emit "{\"state\":\"committed\",\"message\":\"$MSG\"}"
