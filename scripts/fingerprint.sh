#!/usr/bin/env bash
# @behavior: fingerprint
# @requires: resolve-version
# @reads: none
# @writes: fingerprint
# @side-effect: no
# @idempotent: yes
set -euo pipefail
. "$(dirname "$0")/../lib/context.sh"
common_need CTX_BASE CTX_CONFIG CTX_STATE_DIR CTX_ADAPTER
OUT=$(common_state fingerprint.json)
fp() { { find "$@" -type f 2>/dev/null || true; } | LC_ALL=C sort | xargs -r sha256sum 2>/dev/null | sha256sum | cut -d' ' -f1; }
srcs() { local IFS=,; for p in $1; do printf '%s/%s\n' "$CTX_BASE" "$p"; done; }
DEX=$(fp $(srcs "$(common_config DEX_SRCS)"))
PORTAL=$(fp $(srcs "$(common_config PORTAL_SRCS)"))
FB=$(fp $(srcs "$(common_config FB_SRCS)"))
need() { local cur=$1 old=$2 artifact=$3; [ "$cur" = "$old" ] && [ -s "$CTX_BASE/$artifact" ] && printf no || printf yes; }
read -r OLD_DEX OLD_PORTAL OLD_FB <<< "$(python3 - "$OUT" <<'PY'
import json,sys,os
p=sys.argv[1]
d=json.load(open(p)) if os.path.exists(p) else {}
print(d.get("dex",""),d.get("portal",""),d.get("feedbooster",""))
PY
)"
N_DEX=$(need "$DEX" "$OLD_DEX" files/dualwifi.dex)
N_PORTAL=$(need "$PORTAL" "$OLD_PORTAL" files/portal.apk)
N_FB=$(need "$FB" "$OLD_FB" feedbooster/feedbooster.apk)
JSON=$(printf '{"fp":{"dex":"%s","portal":"%s","feedbooster":"%s"},"need":{"dex":"%s","portal":"%s","feedbooster":"%s"}}\n' \
  "$DEX" "$PORTAL" "$FB" "$N_DEX" "$N_PORTAL" "$N_FB")
[ "${CTX_DRY_RUN:-0}" = 1 ] || printf '%s' "$JSON" > "$OUT"
common_emit "$JSON"
