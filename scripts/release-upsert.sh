#!/usr/bin/env bash
# @behavior: release-upsert
# @requires: git-sync
# @reads: release-notes,git-commit
# @writes: release-draft
# @side-effect: yes
# @rollback: unpublish
# @idempotent: yes
set -euo pipefail
. "$(dirname "$0")/../lib/context.sh"
common_need CTX_BASE CTX_STATE_DIR CTX_VERSION CTX_LOG
command -v curl >/dev/null 2>&1 || common_fail "缺少 curl" 20
command -v python3 >/dev/null 2>&1 || common_fail "缺少 python3" 20
common_auth
API=$(common_api)
REL=$(common_state release.json); NOTES=$(common_state release-notes.md)
VT=$(common_config VERSION_TPL); VVERSION="${VT//\{version\}/$CTX_VERSION}"
if curl -fsS "${AUTH[@]}" "$API/releases/tags/$VVERSION" > "$REL" 2>> "$CTX_LOG"; then
  STATE=exists
else
  payload=$(python3 - "$VVERSION" "$NOTES" <<'PY'
import json,sys
print(json.dumps({"tag_name":sys.argv[1],"name":sys.argv[1],
                  "body":open(sys.argv[2],encoding="utf-8").read(),
                  "draft":True,"prerelease":False}))
PY
)
  curl -fsS -X POST "${AUTH[@]}" -d "$payload" "$API/releases" > "$REL" 2>> "$CTX_LOG" || common_fail "建草稿失败" 30
  STATE=created
fi
read -r UPLOAD_URL DRAFT RID < <(python3 - "$REL" <<'PY'
import json,sys
d=json.load(open(sys.argv[1]))
print(d.get("upload_url","").split("{")[0],"true" if d.get("draft") else "false",d.get("id",""))
PY
)
[ -n "$UPLOAD_URL" ] || common_fail "release JSON 缺 upload_url" 30
python3 - "$REL" "$(common_state assets.tsv)" <<'PY'
import json,sys
d=json.load(open(sys.argv[1]))
with open(sys.argv[2],"w",encoding="utf-8") as f:
    for a in d.get("assets",[]):
        f.write("%s\t%s\t%s\t%s\n"%(a.get("name",""),a.get("size",""),a.get("id",""),a.get("digest","")))
PY
printf '%s\t%s\t%s\n' "$UPLOAD_URL" "$DRAFT" "$RID" > "$(common_state release-meta.tsv)"
common_emit "{\"state\":\"$STATE\",\"release_id\":\"$RID\",\"draft\":\"$DRAFT\"}"
