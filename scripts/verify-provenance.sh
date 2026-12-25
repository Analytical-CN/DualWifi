#!/usr/bin/env bash
# @behavior: verify-provenance
# @requires: verify-authorization
# @reads: verified-record,release-notes
# @writes: provenance
# @side-effect: no
# @idempotent: yes
set -euo pipefail
. "$(dirname "$0")/../lib/context.sh"
common_need CTX_BASE CTX_STATE_DIR FRAMEWORK_VERIFIED
# 框架注入当前稳定基线上最新未发布的 dev 验证记录（规范 §2）。
# 校验：①记录含产物清单 ②本地产物哈希与记录一致 ③HEAD 与验证提交一致（框架已前置校验，这里再确认）。
if ! python3 - "$FRAMEWORK_VERIFIED" "$CTX_BASE" <<'PY'
import json,sys,hashlib,os,subprocess
raw, root = sys.argv[1], sys.argv[2]
try:
    rec = json.loads(raw)
except Exception as e:
    print("验证记录解析失败: %s" % e, file=sys.stderr); sys.exit(10)
if not rec or not isinstance(rec.get("artifacts"), dict) or not rec["artifacts"]:
    print("dev 验证记录无产物清单，拒绝发布", file=sys.stderr); sys.exit(10)
bad = []
for rel, want in rec["artifacts"].items():
    p = os.path.join(root, rel)
    if not os.path.isfile(p):
        bad.append("%s 缺失" % rel); continue
    got = hashlib.sha256(open(p, "rb").read()).hexdigest()
    if got != str(want).lower():
        bad.append("%s 哈希不符" % rel)
if bad:
    print("产物溯源失败: " + "; ".join(bad), file=sys.stderr); sys.exit(10)
head = subprocess.run(["git","rev-parse","HEAD"], cwd=root, capture_output=True, text=True)
if head.returncode == 0 and rec.get("commit") and head.stdout.strip() != rec["commit"]:
    print("HEAD %s != 验证提交 %s，拒绝发布" % (head.stdout.strip(), rec["commit"]), file=sys.stderr)
    sys.exit(10)
print("provenance ok: %d 产物哈希一致" % len(rec["artifacts"]), file=sys.stderr)
PY
then
  common_fail "产物溯源校验失败" 10
fi
common_emit "{\"provenance\":\"verified\",\"artifacts\":$(python3 -c 'import json,sys;print(json.dumps(list(json.loads(sys.argv[1]).get("artifacts",{}))))' "$FRAMEWORK_VERIFIED")}"