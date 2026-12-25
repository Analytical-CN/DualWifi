#!/usr/bin/env bash
# @behavior: rollback-package
# @reads: package
# @writes: none
# @side-effect: no
# @rollback: noop
# @idempotent: yes
set -euo pipefail
. "$(dirname "$0")/../lib/context.sh"
common_need CTX_BASE CTX_CONFIG CTX_STATE_DIR
PRE=$(common_state module.prop.pre)
PROP=$(common_config PROP_FILE)
[ -f "$PRE" ] || common_fail "无可恢复的版本备份" 10
cp -f "$PRE" "$CTX_BASE/$PROP"
common_emit '{"result":"ok"}'
