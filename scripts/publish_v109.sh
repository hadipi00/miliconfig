#!/usr/bin/env bash
# Publish MiliConfig v1.0.9: commit+push+tag -> GitFlic release + APK upload -> remote D1 row (new worker) -> e2e verify
set -uo pipefail
MC=/home/z/my-project/MiliConfig
TOKEN=$(sed -n 's/^GITFLIC_TOKEN=//p' "$MC/cloudflare/worker/.dev.vars" | head -1)
H="Authorization: token $TOKEN"
API=https://api.gitflic.ru
PROJ=mehdisedighinasab/miliconfig
OUT=$MC/release-out
VER=1.0.9
APK=$OUT/MiliConfig-$VER-debug.apk
NWRK=https://mili.sacscsacscascsacsacscvfvdsvdsv.workers.dev

echo "== 1) commit + push + tag =="
cd "$MC"
git add -A
git -c user.name="mehdisedighinasab" -c user.email="mehdisedighinasab@gmail.com" \
  commit -q -m "v1.0.9: resilient DoH chain (AdGuard -> Cloudflare/Google direct-IP -> system last resort, 5min cooldown) + DoH-backed API transport (DohHttp) + new-worker defaults; fixes connection-lost on entry" \
  || echo "(nothing to commit)"
git -c "http.extraHeader=$H" -c http.version=HTTP/1.1 push origin master 2>&1 | tail -1
git tag -f "v$VER"
git -c "http.extraHeader=$H" -c http.version=HTTP/1.1 push -f origin "v$VER" 2>&1 | tail -1
echo "pushed: $(git rev-parse --short HEAD)"

echo "== 2) create GitFlic release v$VER =="
python3 - "$MC/releases/v$VER-notes.md" > /tmp/rel_body.json <<'PY'
import json, sys
notes = open(sys.argv[1]).read()
print(json.dumps({"title": "MiliConfig v1.0.9", "description": notes, "tagName": "v1.0.9",
                  "preRelease": False, "attachProjectArchive": False}))
PY
CODE=$(curl -sS -m 40 -o /tmp/rel_resp.json -w '%{http_code}' -H "$H" -H "Content-Type: application/json" \
  -d @/tmp/rel_body.json "$API/project/$PROJ/release")
echo "POST /release => HTTP $CODE"
RELID=$(python3 -c "import json;d=json.load(open('/tmp/rel_resp.json'));print(d.get('id') or d.get('uuid') or '')" 2>/dev/null)
if [ -z "$RELID" ]; then
  echo "create failed / maybe exists -> looking up existing release"
  curl -sS -m 30 -H "$H" "$API/project/$PROJ/release/tag/v$VER" > /tmp/rel_tag.json
  RELID=$(python3 -c "import json;d=json.load(open('/tmp/rel_tag.json'));print(d.get('id') or d.get('uuid') or '')" 2>/dev/null)
  echo "reusing release id: $RELID"
fi
[ -z "$RELID" ] && { echo "FATAL: no release id"; exit 2; }
echo "RELID=$RELID"

echo "== 3) upload APK =="
CODE=$(curl -sS -m 570 -o /tmp/up_resp.json -w '%{http_code}' -H "$H" -F "files=@$APK" \
  "$API/project/$PROJ/release/$RELID/file")
echo "upload $(basename "$APK") ($(wc -c < "$APK") bytes) => HTTP $CODE"
[ "$CODE" != "200" ] && { head -c 400 /tmp/up_resp.json; echo; }
echo "-- upload response:"; head -c 400 /tmp/up_resp.json; echo

echo "== 4) resolve file uuid =="
FILEUUID=$(python3 - <<PY
import json
try:
    d = json.load(open('/tmp/up_resp.json'))
    models = d if isinstance(d, list) else (d.get('_embedded') or {}).get('fileModelList') or [d]
    for m in models:
        u = m.get('uuid') or m.get('id') or ''
        if u:
            print(u); break
except Exception as e:
    print('')
PY
)
if [ -z "$FILEUUID" ]; then
  curl -sS -m 30 -H "$H" "$API/project/$PROJ/release/$RELID/file" > /tmp/flist.json
  FILEUUID=$(python3 - <<PY
import json
d = json.load(open('/tmp/flist.json'))
models = d if isinstance(d, list) else (d.get('_embedded') or {}).get('fileModelList') or [d]
for m in models:
    name = (m.get('name') or m.get('fileName') or '')
    if '1.0.9-debug.apk' in name:
        print(m.get('uuid') or m.get('id') or ''); break
PY
)
fi
echo "FILEUUID=$FILEUUID"
[ -z "$FILEUUID" ] && { echo "WARN: no file uuid — D1 row will keep the web URL as download_url only"; }

echo "== 5) insert releases row into NEW worker D1 (remote) =="
cd "$MC/cloudflare/worker"
export CLOUDFLARE_API_TOKEN='CF_TOKEN_REDACTED'
export CLOUDFLARE_ACCOUNT_ID=f37126ad49d3a029666ffe65a421b89c
SHA=$(sha256sum "$APK" | awk '{print $1}')
TS=$(python3 -c "import time;print(int(time.time()*1000))")
python3 - "$VER" "$RELID" "$FILEUUID" "$SHA" "$TS" > /tmp/row.sql <<'PY'
import sys
ver, rel, fuuid, sha, ts = sys.argv[1], sys.argv[2], sys.argv[3], sys.argv[4], sys.argv[5]
base = f"https://gitflic.ru/project/mehdisedighinasab/miliconfig/release/{rel}/file/{fuuid}" if fuuid else ''
def q(v): return "'" + str(v).replace("'", "''") + "'" if v else 'NULL'
notes = open('/home/z/my-project/MiliConfig/releases/v1.0.9-notes.md').read()
print(f"INSERT INTO releases (product, platform, distribution_type, version, release_notes, "
      f"download_url, file_name, file_size, sha256, signature, minimum_version, mandatory, "
      f"status, gitflic_release_id, gitflic_file_uuid, published_at, created_at, updated_at) VALUES ("
      f"'miliconfig', 'android', 'apk', {q(ver)}, {q(notes)}, {q(base)}, "
      f"'MiliConfig-{ver}-debug.apk', 390277, {q(sha)}, 'unsigned', NULL, 0, 'published', "
      f"{q(rel)}, {q(fuuid)}, {ts}, {ts}, {ts});")
PY
npx wrangler d1 execute miliconfig-db --remote --file /tmp/row.sql -y 2>&1 | tail -3

echo "== 6) e2e verify (real, through the live worker) =="
echo "-- releases/check for installed 1.0.8 users:"
curl -sS -m 20 "$NWRK/api/v1/releases/check?platform=android&distributionType=apk&version=1.0.8" | head -c 320; echo
echo "-- releases/latest apk:"
curl -sS -m 20 "$NWRK/api/v1/releases/latest?platform=android&distributionType=apk" | \
  python3 -c "import json,sys;d=json.load(sys.stdin);print('  version:',d.get('version'),'| size:',d.get('fileSize'),'| sha256:',str(d.get('sha256'))[:16]+'…','| dl:',d.get('downloadUrl')[:80])"
echo "== PUBLISH v$VER DONE =="
