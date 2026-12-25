#!/usr/bin/env bash
# @behavior: build
# @requires: fingerprint
# @reads: fingerprint
# @writes: build-output
# @side-effect: no
# @idempotent: yes
set -euo pipefail
. "$(dirname "$0")/../lib/context.sh"
common_need CTX_BASE CTX_STATE_DIR CTX_LOG
FP=$(common_state fingerprint.json)
[ -f "$FP" ] || common_fail "缺少指纹清单: $FP" 10
read -r DEX PORTAL FB < <(python3 - "$FP" <<'PY'
import json,sys
n=json.load(open(sys.argv[1]))["need"]
print(n["dex"],n["portal"],n["feedbooster"])
PY
)
declare -A PID
run_bg() { local tag=$1; shift; ( "$@" >> "$CTX_LOG" 2>&1 ) & PID[$tag]=$!; }
build_feed() {
  sh "$CTX_BASE/feedbooster/build.sh"
  local out="$CTX_BASE/build/feedbooster/feedbooster.apk"
  [ -s "$out" ] || return 1
  cp -f "$out" "$CTX_BASE/feedbooster/feedbooster.apk"
}
[ "$DEX" = yes ] && run_bg dex sh "$CTX_BASE/build.sh"
[ "$PORTAL" = yes ] && run_bg portal sh "$CTX_BASE/dualwifi-src/portal-browser/build.sh"
[ "$FB" = yes ] && run_bg feedbooster build_feed
wait_failed=0
for tag in dex portal feedbooster; do
  [ -n "${PID[$tag]:-}" ] || continue
  if ! wait "${PID[$tag]}"; then wait_failed=1; fi
done
[ "$wait_failed" -eq 0 ] || common_fail "组件编译失败（详见 $CTX_LOG）" 20
if [ "$PORTAL" = yes ]; then
  apk="$CTX_BASE/dualwifi-src/portal-browser/build/outputs/apk/debug/dualwifi-portal-debug.apk"
  [ -s "$apk" ] || common_fail "portal apk 未生成" 20
  cp -f "$apk" "$CTX_BASE/files/portal.apk"
fi
# 产物哈希供框架聚合进 dev 验证记录（规范 §2）；跳过重编的组件也声明当前哈希
arts=""
for rel in files/dualwifi.dex files/portal.apk feedbooster/feedbooster.apk; do
  [ -s "$CTX_BASE/$rel" ] || continue
  h=$(sha256sum "$CTX_BASE/$rel" | cut -d' ' -f1)
  [ -z "$arts" ] || arts="$arts,"
  arts="$arts\"$rel\":\"$h\""
done
common_emit "{\"built\":\"dex=$DEX portal=$PORTAL feedbooster=$FB\",\"artifacts\":{$arts}}"
