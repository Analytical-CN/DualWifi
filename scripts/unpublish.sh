#!/usr/bin/env bash
# @behavior: unpublish
# @reads: release-state
# @writes: none
# @side-effect: yes
# @rollback: noop
# @idempotent: yes
set -euo pipefail
. "$(dirname "$0")/../lib/context.sh"
common_need CTX_STATE_DIR CTX_LOG
common_auth
API=$(common_api)
read -r UPLOAD_URL DRAFT RID < "$(common_state release-meta.tsv)" 2>/dev/null || { common_emit '{"result":"skipped"}'; exit 0; }
[ -n "$RID" ] || { common_emit '{"result":"skipped"}'; exit 0; }
if [ "$DRAFT" = true ]; then
  curl -fsS -X DELETE "${AUTH[@]}" "$API/releases/$RID" >> "$CTX_LOG" 2>&1 || true
else
  curl -fsS -X PATCH "${AUTH[@]}" -d '{"draft":true}' "$API/releases/$RID" >> "$CTX_LOG" 2>&1 || true
fi
common_emit '{"result":"ok"}'
