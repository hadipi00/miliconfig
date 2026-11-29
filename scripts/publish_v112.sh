#!/usr/bin/env bash
# Publish MiliConfig v1.0.12: commit+push+tag -> GitFlic release + APK upload
# -> D1 row via the LIVE worker admin API (correct file uuid from the start)
# -> gitflic/sync (idempotent upsert from GitFlic truth) -> e2e verify.
set -uo pipefail

MC=/home/z/my-project/MiliConfig
TOKEN=$(sed -n 's/^GITFLIC_TOKEN=//p' "$MC/cloudflare/worker/.dev.vars" | head -1)
ADMINPASS=$(sed -n 's/^ADMIN_INITIAL_PASSWORD=//p' "$MC/cloudflare/worker/.dev.vars" | head -1)
H="Authorization: token $TOKEN"
API=https://api.gitflic.ru
PROJ=mehdisedighinasab/miliconfig
NWRK=https://mili.sacscsacscascsacsacscvfvdsvdsv.workers.dev
VER=1.0.12
APK=$MC/release-out/MiliConfig-$VER-debug.apk
DLDIR=/home/z/my-project/download/MiliConfig

[ -f "$APK" ] || { echo "FATAL: APK missing"; exit 2; }
SHA=$(sha256sum "$APK" | awk '{print $1}')
SIZE=$(wc -c < "$APK")
echo "APK: $APK ($SIZE bytes) sha256=$SHA"

echo "== 1) commit + push + tag =="
cd "$MC"
git add -A
git -c user.name="mehdisedighinasab" -c user.email="mehdisedighinasab@gmail.com" \
  commit -q -m "v1.0.12: REAL root-cause fix — WebView proxy override now applied in Application.onCreate BEFORE any WebView exists and the applied-listener is awaited before the first loadUrl (androidx.webkit contract; v1.0.5-1.0.11 WebView traffic silently rode the system resolver); worker DoH relay fully removed from app+worker (in-app engine only, per owner spec); dead-IP feedback (cooldown+evict, no more 24h-stuck baked IP); system-DNS last resort with PoisonDetector; real in-app diagnostics screen (per-provider DoH, baked-IP, routing, TCP, TLS, cert, API+HTTP code, timings, WebView errors, cache) with 5 buttons and sanitized copyable report" \
  || echo "(nothing to commit)"
git push "https://mehdisedighinasab:$TOKEN@gitflic.ru/project/mehdisedighinasab/miliconfig.git" master 2>&1 | tail -1
git tag -f "v$VER"
git push -f "https://mehdisedighinasab:$TOKEN@gitflic.ru/project/mehdisedighinasab/miliconfig.git" "v$VER" 2>&1 | tail -1
echo "pushed: $(git rev-parse --short HEAD)"
# GitFlic's git endpoint intermittently 502s / fails HTTP2 framing — verify and retry
PURL="https://mehdisedighinasab:$TOKEN@gitflic.ru/project/mehdisedighinasab/miliconfig.git"
for i in 1 2 3; do
  R=$(git -c http.version=HTTP/1.1 ls-remote "$PURL" master 2>&1 | head -1)
  case "$R" in "$(git rev-parse HEAD)"*) echo "PUSH_CONFIRMED"; break;; esac
  git -c http.version=HTTP/1.1 push "$PURL" master 2>&1 | tail -1
  sleep 5
done

echo "== 2) create GitFlic release v$VER =="
python3 - "$MC/releases/v$VER-notes.md" > /tmp/rel_body.json <<'PY'
import json, sys
notes = open(sys.argv[1]).read()
print(json.dumps({"title": "MiliConfig v1.0.12", "description": notes, "tagName": "v1.0.12",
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
echo "upload $(basename "$APK") ($SIZE bytes) => HTTP $CODE"

echo "== 4) D1 row via LIVE worker admin API =="
# NOTE: the file uuid is resolved SERVER-SIDE by /admin/api/v1/gitflic/sync
# (the worker reads GitFlic truth — attachmentFiles[0].uuid + hashSha256 —
# and upserts). Client-side /release/{id}/file listing is 405 on GitFlic.
CJ=/tmp/mc_admin_cookie.jar
XHR="X-Requested-With: XMLHttpRequest"
ORIG="Origin: $NWRK"
LOGIN=$(curl -sS -m 30 -c "$CJ" -H "$XHR" -H "$ORIG" -H "Content-Type: application/json" \
  -d "{\"username\":\"admin\",\"password\":\"$ADMINPASS\"}" \
  "$NWRK/admin/api/v1/auth/login")
echo "login: $(echo "$LOGIN" | head -c 120)"
python3 - "$VER" "$SIZE" "$SHA" "$MC/releases/v$VER-notes.md" > /tmp/row_body.json <<'PY'
import json, sys
ver, size, sha = sys.argv[1], int(sys.argv[2]), sys.argv[3]
notes = open(sys.argv[4]).read()
print(json.dumps({
    "platform": "android", "distributionType": "apk", "version": ver,
    "status": "published", "mandatory": False,
    "releaseNotes": notes, "fileName": f"MiliConfig-{ver}-debug.apk",
    "fileSize": size, "sha256": sha, "downloadUrl": None,
}))
PY
CODE=$(curl -sS -m 40 -b "$CJ" -o /tmp/row_resp.json -w '%{http_code}' \
  -H "$XHR" -H "$ORIG" -H "Content-Type: application/json" -d @/tmp/row_body.json \
  "$NWRK/admin/api/v1/releases")
echo "POST /admin/api/v1/releases => HTTP $CODE"
head -c 200 /tmp/row_resp.json; echo

echo "== 5) gitflic/sync (upsert from GitFlic truth — sets uuids + download_url) =="
CODE=$(curl -sS -m 120 -b "$CJ" -o /tmp/sync_resp.json -w '%{http_code}' \
  -H "$XHR" -H "$ORIG" -X POST "$NWRK/admin/api/v1/gitflic/sync")
echo "POST /admin/api/v1/gitflic/sync => HTTP $CODE"
head -c 240 /tmp/sync_resp.json; echo

echo "== 6) e2e verify (live) =="
curl -sS -m 20 "$NWRK/api/v1/releases/latest?platform=android&distributionType=apk" > /tmp/latest.json
python3 - "$SHA" "$SIZE" <<'PY'
import json, sys, hashlib, urllib.request
exp_sha, exp_size = sys.argv[1], int(sys.argv[2])
d = json.load(open('/tmp/latest.json'))
print("  latest version:", d.get('version'), "| size:", d.get('fileSize'), "| sha:", str(d.get('sha256'))[:16] + '…')
print("  version-match:", d.get('version') == '1.0.12',
      "| size-match:", d.get('fileSize') == exp_size,
      "| sha-match:", str(d.get('sha256')).lower() == exp_sha)
url = d.get('downloadUrl') or ''
print("  downloadUrl:", url[:100])
req = urllib.request.Request(url, headers={'User-Agent': 'MiliConfig/1.0.12 (Android)'})
data = urllib.request.urlopen(req, timeout=180).read()
real = hashlib.sha256(data).hexdigest()
print("  downloaded bytes:", len(data), "| downloaded sha-match:", real == exp_sha)
PY

echo "== deliver to download/ =="
mkdir -p "$DLDIR"
cp "$APK" "$DLDIR/"
cp "$MC/releases/v$VER-notes.md" "$DLDIR/"
ls -la "$DLDIR" | tail -4
echo "== PUBLISH v$VER DONE =="
