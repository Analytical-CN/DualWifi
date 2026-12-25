#!/usr/bin/env bash
# @behavior: publish
# @requires: verify-assets
# @reads: asset-check
# @writes: release-state
# @side-effect: yes
# @rollback: unpublish
# @idempotent: yes
set -euo pipefail
. "$(dirname "$0")/../lib/context.sh"
common_need CTX_STATE_DIR CTX_LOG
common_auth
API=$(common_api)
read -r UPLOAD_URL DRAFT RID < "$(common_state release-meta.tsv)"
if [ "$DRAFT" = true ]; then
  curl -fsS -X PATCH "${AUTH[@]}" -d '{"draft":false}' "$API/releases/$RID" >> "$CTX_LOG" 2>&1 || common_fail "发布失败" 30
  STATE=published
else
  STATE=already-published
fi
common_emit "{\"state\":\"$STATE\",\"release_id\":\"$RID\"}"
