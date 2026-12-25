#!/usr/bin/env bash
# @behavior: package
# @requires: build
# @reads: build-output
# @writes: package,manifest
# @side-effect: yes
# @rollback: rollback-package
# @idempotent: yes
set -euo pipefail
. "$(dirname "$0")/../lib/context.sh"
common_need CTX_BASE CTX_CONFIG CTX_STATE_DIR CTX_VERSION CTX_VERSION_CODE CTX_LOG
PROP=$(common_config PROP_FILE)
VT=$(common_config VERSION_TPL); VVERSION="${VT//\{version\}/$CTX_VERSION}"
cp -f "$CTX_BASE/$PROP" "$(common_state module.prop.pre)"
sed -i "s/^version=.*/version=$VVERSION/; s/^versionCode=.*/versionCode=$CTX_VERSION_CODE/" "$CTX_BASE/$PROP"
env SKIP_BUILD=1 sh "$CTX_BASE/package.sh" >> "$CTX_LOG" 2>&1 || common_fail "打包失败（详见 $CTX_LOG）" 20
ZIP_TPL=$(common_config ZIP_TPL)
ZIP="$CTX_BASE/${ZIP_TPL//\{code\}/$CTX_VERSION_CODE}"
ZIP="${ZIP//\{version\}/$VVERSION}"
[ -s "$ZIP" ] || common_fail "构建产物不存在: $ZIP" 10
SHA=$(sha256sum "$ZIP" | cut -d' ' -f1)
MANIFEST=$(common_state manifest.json)
printf '{"version":"%s","code":"%s","channel":"%s","zip":"%s","sha256":"%s"}\n' \
  "$VVERSION" "$CTX_VERSION_CODE" "${CTX_CHANNEL:-dev}" "$(basename "$ZIP")" "$SHA" > "$MANIFEST"
python3 - "$(common_state fingerprint.json)" > "$(common_state published)" <<'PY'
import json,sys,hashlib
d=json.load(open(sys.argv[1]))["fp"]
print(hashlib.sha256("|".join(d[k] for k in ("dex","portal","feedbooster")).encode()).hexdigest())
PY
ZIP_REL=${ZIP#"$CTX_BASE"/}
# artifacts：产物路径→哈希（相对工程根），供框架聚合进 dev 验证记录（规范 §2）
common_emit "{\"zip\":\"$(basename "$ZIP")\",\"sha256\":\"$SHA\",\"manifest\":\"$MANIFEST\",\"artifacts\":{\"$ZIP_REL\":\"$SHA\"},\"target\":\"$VVERSION\"}"
