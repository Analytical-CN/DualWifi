#!/usr/bin/env bash
# @behavior: verify
# @requires: deploy
# @reads: device
# @writes: verification
# @side-effect: no
# @idempotent: yes
set -euo pipefail
. "$(dirname "$0")/../lib/context.sh"
common_need CTX_BASE CTX_CONFIG CTX_STATE_DIR CTX_VERSION CTX_LOG
SERIAL=$(python3 - "$(common_state deploy.json)" <<'PY'
import json,sys
print(json.load(open(sys.argv[1]))["device"])
PY
)
ADB=$(common_config ADB_BIN)
MODDIR=$(common_config DEVICE_MODULE_DIR); MODDIR="${MODDIR//\{id\}/$(common_config MODULE_ID)}"
VT=$(common_config VERSION_TPL); VVERSION="${VT//\{version\}/$CTX_VERSION}"
DEV_VER=""
for i in 1 2 3; do
  DEV_VER=$("$ADB" -s "$SERIAL" shell \
    "su -c 'grep ^version= $MODDIR/module.prop 2>/dev/null | cut -d= -f2'" \
    2>> "$CTX_LOG" | tr -d '\r' | tail -n1 || true)
  [ "$DEV_VER" = "$VVERSION" ] && break
  [ "$i" -lt 3 ] && sleep 1
done
[ "$DEV_VER" = "$VVERSION" ] || common_fail "设备版本 $DEV_VER != $VVERSION" 40
common_emit "{\"result\":\"ok\",\"device_version\":\"$DEV_VER\"}"
