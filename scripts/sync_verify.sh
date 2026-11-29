#!/usr/bin/env bash
# Admin login (with Origin header) -> GitFlic sync -> end-to-end verification of real release data
set -uo pipefail
BASE="${BASE:-http://127.0.0.1:8787}"
B="$BASE/admin/api/v1"
cd /home/z/my-project/MiliConfig/cloudflare/worker
ADMIN_PASS=$(grep ADMIN_INITIAL_PASSWORD .dev.vars | cut -d= -f2)
O="Origin: $BASE"
X="X-Requested-With: XMLHttpRequest"

case "$BASE" in
  http://127.0.0.1:*|http://localhost:*)
    npx wrangler d1 execute miliconfig-db --local --command "DELETE FROM login_throttle" -y >/dev/null 2>&1 || true
    ;;
esac
echo "LOGIN: $(curl -sS -m 10 -c /tmp/mc_ck.txt -H "$X" -H "$O" -H 'Content-Type: application/json' \
  -d "{\"username\":\"admin\",\"password\":\"$ADMIN_PASS\"}" $B/auth/login)"
echo "SYNC : $(curl -sS -m 90 -b /tmp/mc_ck.txt -H "$X" -H "$O" -X POST $B/gitflic/sync)"

echo "--- releases/latest android/apk (from D1 after sync):"
curl -sS -m 10 "$BASE/api/v1/releases/latest?platform=android&distributionType=apk" | \
  python3 -c "import json,sys;d=json.load(sys.stdin);print('  version:',d.get('version'),'| size:',d.get('fileSize'),'| sha256:',d.get('sha256'))"
echo "--- releases/latest windows/portable:"
curl -sS -m 10 "$BASE/api/v1/releases/latest?platform=windows&distributionType=portable" | \
  python3 -c "import json,sys;d=json.load(sys.stdin);print('  version:',d.get('version'),'| size:',d.get('fileSize'),'| sha256:',d.get('sha256'))"
echo "--- releases/check android 0.9.9 (expect updateAvailable=true, latest=1.0.0):"
curl -sS -m 10 "$BASE/api/v1/releases/check?platform=android&distributionType=apk&version=0.9.9" | \
  python3 -c "import json,sys;d=json.load(sys.stdin);print('  updateAvailable:',d.get('updateAvailable'),'| latest:',d.get('version'))"
echo "--- local sha256 (must equal the API values above):"
sha256sum /home/z/my-project/MiliConfig/release-out/MiliConfig-1.0.0-debug.apk \
          /home/z/my-project/MiliConfig/release-out/MiliConfig-1.0.0-portable.zip | awk '{print "  " $1}'
