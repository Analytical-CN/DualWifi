#!/usr/bin/env bash
# @behavior: deploy
# @requires: commit
# @reads: manifest,git-commit
# @writes: device
# @side-effect: yes
# @rollback: rollback-deploy
# @idempotent: no
set -euo pipefail
. "$(dirname "$0")/../lib/context.sh"
common_need CTX_BASE CTX_CONFIG CTX_STATE_DIR CTX_LOG
ZIP=$(python3 - "$(common_state manifest.json)" <<'PY'
import json,sys
print(json.load(open(sys.argv[1]))["zip"])
PY
)
ADB_SH=$(common_config ADB_SH)
PICK=$("$ADB_SH" ip 2>> "$CTX_LOG" || true)
SERIAL=$(printf '%s\n' "$PICK" | sed -n 's/^目标: \([^（]*\).*/\1/p' | head -n1 | tr -d ' ')
[ -n "$SERIAL" ] || common_fail "adb.sh 未选出目标设备" 30
ADB=$(common_config ADB_BIN); REMOTE=$(common_config REMOTE_DIR)
[ -x "$ADB" ] || common_fail "adb 不可用: $ADB" 20
"$ADB" -s "$SERIAL" shell "mkdir -p '$REMOTE'" >> "$CTX_LOG" 2>&1 || common_fail "设备目录创建失败" 30
"$ADB" -s "$SERIAL" push "$CTX_BASE/build/$ZIP" "$REMOTE/" >> "$CTX_LOG" 2>&1 || common_fail "推送失败" 30
"$ADB" -s "$SERIAL" shell "su -c 'ksud module install \"$REMOTE/$ZIP\"'" >> "$CTX_LOG" 2>&1 || common_fail "热安装失败" 30
printf '{"device":"%s","zip":"%s"}\n' "$SERIAL" "$ZIP" > "$(common_state deploy.json)"
common_emit "{\"device\":\"$SERIAL\",\"zip\":\"$ZIP\"}"
