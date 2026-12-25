#!/usr/bin/env bash
# @behavior: verify-assets
# @requires: assets-upload
# @reads: release-assets,verified-record
# @writes: asset-check
# @side-effect: no
# @idempotent: yes
set -euo pipefail
. "$(dirname "$0")/../lib/context.sh"
common_need CTX_BASE CTX_CONFIG CTX_STATE_DIR CTX_LOG
common_auth
API=$(common_api)
read -r UPLOAD_URL DRAFT RID < "$(common_state release-meta.tsv)"
[ -n "$RID" ] || common_fail "无 release id" 10
curl -fsS "${AUTH[@]}" "$API/releases/$RID" > "$(common_state release-verify.json)" 2>> "$CTX_LOG" || common_fail "拉取资产清单失败" 30
python3 - "$(common_state release-verify.json)" "$(common_state manifest.json)" "$CTX_BASE/$(common_config ASSET_FILES)" <<'PY' || common_fail "资产哈希不匹配" 40
import json,sys,hashlib
d=json.load(open(sys.argv[1]))
m=json.load(open(sys.argv[2]))
want={m["sha256"],hashlib.sha256(open(sys.argv[3],"rb").read()).hexdigest()}
seen={a["digest"][7:].lower() for a in d.get("assets",[]) if (a.get("digest") or "").lower().startswith("sha256:")}
sys.exit(0 if not (want-seen) else 1)
PY
common_emit '{"result":"ok"}'
