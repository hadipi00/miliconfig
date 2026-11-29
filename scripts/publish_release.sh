#!/usr/bin/env bash
# Publish MiliConfig v1.0.0: commit+push+tag -> GitFlic release + artifact upload -> D1 sync -> e2e verify
set -uo pipefail
MC=/home/z/my-project/MiliConfig
TOKEN=$(cat /home/z/my-project/.secrets/gitflic_token)
H="Authorization: token $TOKEN"
API=https://api.gitflic.ru
PROJ=mehdisedighinasab/miliconfig
OUT=$MC/release-out
VER=1.0.0

echo "== 1) commit + push + tag =="
cd "$MC"
git add -A
git -c user.name="mehdisedighinasab" -c user.email="mehdisedighinasab@gmail.com" \
  commit -q -m "Phases 1-8: worker backend (D1/API/admin/GitFlic sync), admin SPA, landing page, Android app + APK pipeline, Windows WPF + portable; API suite 54/54" \
  || echo "(nothing to commit)"
git -c "http.extraHeader=$H" push -q origin master || git -c "http.extraHeader=$H" push origin master
git tag -f v1.0.0
git -c "http.extraHeader=$H" push -q -f origin v1.0.0 || echo "(tag push retry needed)"
echo "pushed: $(git rev-parse --short HEAD)"

echo "== 2) create GitFlic release =="
python3 - "$MC/releases/v1.0.0-notes.md" > /tmp/rel_body.json <<'PY'
import json, sys
notes = open(sys.argv[1]).read()
print(json.dumps({"title": "MiliConfig v1.0.0", "description": notes, "tagName": "v1.0.0",
                  "preRelease": False, "attachProjectArchive": False}))
PY
CODE=$(curl -sS -m 40 -o /tmp/rel_resp.json -w '%{http_code}' -H "$H" -H "Content-Type: application/json" \
  -d @/tmp/rel_body.json "$API/project/$PROJ/release")
echo "POST /release => HTTP $CODE"
RELID=$(python3 -c "import json;d=json.load(open('/tmp/rel_resp.json'));print(d.get('id') or d.get('uuid') or '')" 2>/dev/null)
if [ -z "$RELID" ]; then
  echo "create failed / maybe exists -> fetching latest release"
  curl -sS -m 30 -H "$H" "$API/project/$PROJ/release/latest" > /tmp/rel_latest.json
  RELID=$(python3 -c "import json;d=json.load(open('/tmp/rel_latest.json'));r=(d.get('_embedded') or {}).get('releaseTagModelList',[d]);r=r[0] if isinstance(r,list) else d;print(r.get('id') or '')" 2>/dev/null)
  echo "reusing release id: $RELID"
fi
[ -z "$RELID" ] && { echo "FATAL: no release id"; exit 2; }

echo "== 3) upload artifacts =="
for f in "$OUT/MiliConfig-$VER-debug.apk" "$OUT/MiliConfig-$VER-portable.zip"; do
  [ -f "$f" ] || { echo "MISSING: $f"; continue; }
  CODE=$(curl -sS -m 570 -o /tmp/up_resp.json -w '%{http_code}' -H "$H" -F "files=@$f" \
    "$API/project/$PROJ/release/$RELID/file")
  echo "upload $(basename "$f") ($(wc -c < "$f") bytes) => HTTP $CODE"
  [ "$CODE" != "200" ] && head -c 300 /tmp/up_resp.json && echo
done

echo "== 4) clear login throttle + admin sync =="
cd "$MC/cloudflare/worker"
npx wrangler d1 execute miliconfig-db --local --command "DELETE FROM login_throttle" -y >/dev/null 2>&1 || \
python3 - <<'PY2'
import sqlite3, glob
for p in glob.glob('/home/z/my-project/MiliConfig/cloudflare/worker/.wrangler/state/**/miniflare-D1DatabaseObject/*.sqlite', recursive=True):
    try:
        c = sqlite3.connect(p); c.execute("DELETE FROM login_throttle"); c.commit(); c.close()
        print("throttle cleared (python):", p)
    except Exception as e:
        print("py err:", e)
PY2
ADMIN_PASS=$(grep ADMIN_INITIAL_PASSWORD .dev.vars | cut -d= -f2)
B=http://127.0.0.1:8787/admin/api/v1
curl -sS -m 10 -c /tmp/mc_ck.txt -H "X-Requested-With: XMLHttpRequest" -H "Content-Type: application/json" \
  -H "Origin: http://127.0.0.1:8787" \
  -d "{\"username\":\"admin\",\"password\":\"$ADMIN_PASS\"}" $B/auth/login | head -c 120; echo
echo "SYNC: $(curl -sS -m 60 -b /tmp/mc_ck.txt -H "X-Requested-With: XMLHttpRequest" -X POST $B/gitflic/sync)"

echo "== 5) end-to-end verification (real data) =="
echo "-- releases/latest android/apk:"
curl -sS -m 10 "http://127.0.0.1:8787/api/v1/releases/latest?platform=android&distributionType=apk" | \
  python3 -c "import json,sys;d=json.load(sys.stdin);print('  version:',d.get('version'),'| size:',d.get('fileSize'),'| sha256:',d.get('sha256'))"
echo "-- releases/latest windows/portable:"
curl -sS -m 10 "http://127.0.0.1:8787/api/v1/releases/latest?platform=windows&distributionType=portable" | \
  python3 -c "import json,sys;d=json.load(sys.stdin);print('  version:',d.get('version'),'| size:',d.get('fileSize'),'| sha256:',d.get('sha256'))"
echo "-- releases/check android 0.9.9 (must offer update to 1.0.0):"
curl -sS -m 10 "http://127.0.0.1:8787/api/v1/releases/check?platform=android&distributionType=apk&version=0.9.9" | \
  python3 -c "import json,sys;d=json.load(sys.stdin);print('  updateAvailable:',d.get('updateAvailable'),'| latest:',d.get('version'))"
echo "-- local sha256 (must match API values above):"
sha256sum "$OUT/MiliConfig-$VER-debug.apk" "$OUT/MiliConfig-$VER-portable.zip" | awk '{print "  " $1 "  " $2}'