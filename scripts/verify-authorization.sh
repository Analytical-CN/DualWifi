#!/usr/bin/env bash
# @behavior: verify-authorization
# @requires: resolve-version
# @reads: version
# @writes: release-notes
# @side-effect: no
# @idempotent: yes
set -euo pipefail
. "$(dirname "$0")/../lib/context.sh"
common_need CTX_BASE CTX_CONFIG CTX_STATE_DIR CTX_VERSION CTX_LOG
NOTES=$(common_state release-notes.md)
VT=$(common_config VERSION_TPL); VVERSION="${VT//\{version\}/$CTX_VERSION}"
sh "$CTX_BASE/$(common_config NOTES_SCRIPT)" "$NOTES" "$VVERSION" >> "$CTX_LOG" 2>&1 || common_fail "CHANGELOG 缺少 $VVERSION 版本节" 10
[ -s "$NOTES" ] || common_fail "CHANGELOG 缺少 $VVERSION 版本节" 10
common_emit "{\"authorized\":\"yes\",\"notes\":\"$NOTES\"}"
