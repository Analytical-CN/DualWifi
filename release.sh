#!/usr/bin/env bash
# 工程侧 dev 链入口（规范 §0/§2）：转发框架目录 release.sh，stdout 仅一行 JSON。
# 空版本预检：源码指纹未变且已发布则 skip，不升版本号、不进框架。
set -euo pipefail
ROOT=$(cd "$(dirname "$0")" && pwd)
FW_DIR=$(sed -n 's/^FRAMEWORK_RUNNER=//p' "$ROOT/config/project.env" | head -n1 | xargs dirname)
FW_DIR="${FW_DIR//\$HOME/$HOME}"
[ -x "$FW_DIR/release.sh" ] || { printf '{"ok":false,"code":20,"behavior":"entry","hint":"框架入口缺失: %s"}\n' "$FW_DIR/release.sh"; exit 20; }
[ "${1:-}" = "--check" ] && exec python3 "$FW_DIR/runner.py" check --project "$ROOT"

# 空版本预检：源码指纹与上次已发布指纹一致 → skip（不进 runner，不升版本）
# 注入占位版本，避免 bootstrap 误把行为转发到 exec-one（预检只读，不用真实版本）
INFO=$(FRAMEWORK_PROJECT=$ROOT FRAMEWORK_CHANNEL=dev FRAMEWORK_VERSION=1.53-dev.0 \
  FRAMEWORK_BOOTSTRAP=$FW_DIR/bootstrap.sh CTX_DRY_RUN=1 \
  bash "$ROOT/scripts/fingerprint.sh" 2>/dev/null) || INFO=""
CUR=$(python3 - "$ROOT" <<'PY'
import json,sys,importlib.util
from pathlib import Path
root=Path(sys.argv[1])
spec=importlib.util.spec_from_file_location("v",root/"adapters/version.py")
m=importlib.util.module_from_spec(spec);spec.loader.exec_module(m)
base=json.load(open(root/"version-state/baseline.json"))["baseline"]
d=dict(json.load(open(root/"version-state/dev")))
d["baseline"]=base
print(m.Adapter().next("dev",d))
PY
)
if [ -n "$INFO" ]; then
  read -r WOULD MATCH < <(python3 - "$INFO" "$ROOT/build/.fingerprint/published" <<'PY'
import json,sys,hashlib,os
d=json.loads(sys.argv[1]); fp=d["fp"]; need=d.get("need",{})
would=",".join(k for k,v in need.items() if v=="yes") or "none"
h=hashlib.sha256("|".join(fp[k] for k in ("dex","portal","feedbooster")).encode()).hexdigest()
p=sys.argv[2]
print(would, "yes" if os.path.isfile(p) and open(p).read().strip()==h else "no")
PY
)
  if [ "${1:-}" = "--dry-run" ]; then
    printf '{"ok":true,"channel":"dev","version":"%s","would-build":"%s","ms":0}\n' "$CUR" "$WOULD"
    exit 0
  fi
  if [ "$MATCH" = yes ]; then
    printf '{"ok":true,"channel":"dev","version":"%s","tag":"skip","ms":0,"degraded":"no-source-change"}\n' "$CUR"
    exit 0
  fi
fi
[ "${1:-}" = "--dry-run" ] && { printf '{"ok":false,"code":10,"behavior":"fingerprint","hint":"指纹预检失败"}\n'; exit 10; }
exec "$FW_DIR/release.sh" --project "$ROOT" "$@"
