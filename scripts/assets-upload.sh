#!/usr/bin/env bash
# @behavior: assets-upload
# @requires: release-upsert
# @reads: release-draft,verified-record
# @writes: release-assets
# @side-effect: yes
# @rollback: unpublish
# @idempotent: yes
set -euo pipefail
. "$(dirname "$0")/../lib/context.sh"
common_need CTX_BASE CTX_CONFIG CTX_STATE_DIR CTX_LOG
common_auth
API=$(common_api)
read -r UPLOAD_URL DRAFT RID < "$(common_state release-meta.tsv)"
ZIP=$(python3 - "$(common_state manifest.json)" <<'PY'
import json,sys
print(json.load(open(sys.argv[1]))["zip"])
PY
)
COMMON="$CTX_BASE/build/$ZIP $(common_config ASSET_FILES | tr ',' ' ')"
TSV=$(common_state assets.tsv)
upload_one() {
  local src=$1 name sha size row digest id
  name=$(basename "$src"); sha=$(sha256sum "$src" | cut -d' ' -f1); size=$(stat -c %s "$src")
  row=$(awk -F'\t' -v n="$name" '$1==n {print; exit}' "$TSV")
  [ "$(printf '%s' "$row" | cut -f2)" = "$size" ] && [ "sha256:$sha" = "$(printf '%s' "$row" | cut -f4)" ] && return 0
  for id in $(awk -F'\t' -v n="$name" '$1==n {print $3}' "$TSV"); do
    curl -fsS -X DELETE "${AUTH[@]}" "$API/releases/assets/$id" >/dev/null 2>&1 || return 1
  done
  curl -fsS -X POST "${AUTH[@]}" -H "Content-Type: application/octet-stream" \
    --data-binary @"$src" "$UPLOAD_URL?name=$name" > "$CTX_LOG.$name" 2>&1 || return 1
}
declare -A PID
for src in $COMMON; do
  name=$(basename "$src")
  ( upload_one "$src" ) & PID[$name]=$!
done
FAILED=0
for name in "${!PID[@]}"; do wait "${PID[$name]}" || FAILED=1; done
[ "$FAILED" -eq 0 ] || common_fail "资产上传失败（详见 $CTX_LOG.*）" 30
common_emit "{\"assets\":\"$COMMON\"}"
