#!/usr/bin/env bash
# MiliConfig worker integration suite (curl + python3 JSON assertions).
# Usage: bash scripts/test_worker.sh [BASE_URL]
#   BASE defaults to http://127.0.0.1:8787 (wrangler dev --local).
# Requires a FRESH database for the "releases/latest -> 404 no_release" test.
set -uo pipefail

BASE="${1:-http://127.0.0.1:8787}"
BASE="${BASE%/}"

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
DEV_VARS="${DEV_VARS:-$REPO_ROOT/cloudflare/worker/.dev.vars}"

TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT
BODY_FILE="$TMP/body.json"
JAR="$TMP/cookies.txt"
: > "$JAR"

PASS=0
FAIL=0
SKIP=0

check() { # NAME EXPECTED_SUBSTRING RESPONSE
  local name="$1" expected="$2" resp="$3"
  if printf '%s' "$resp" | grep -qF -- "$expected"; then
    PASS=$((PASS+1)); echo "PASS: $name"
  else
    FAIL=$((FAIL+1))
    echo "FAIL: $name (missing: $expected)"
    printf '      response: %.400s\n' "$resp"
  fi
}

record() { # NAME 0|1 [detail]
  local name="$1" ok="$2" detail="${3:-}"
  if [ "$ok" = "1" ]; then
    PASS=$((PASS+1)); echo "PASS: $name"
  else
    FAIL=$((FAIL+1)); echo "FAIL: $name${detail:+ ($detail)}"
  fi
}

# jget RESPONSE 'py-expr-on-d' -> prints value (empty on any error)
jget() {
  printf '%s' "$1" | python3 -c '
import sys, json
try:
    d = json.load(sys.stdin)
    v = eval(sys.argv[1], {"d": d})
    print("" if v is None else v)
except Exception:
    print("")' "$2" 2>/dev/null
}

# Public request: http METHOD PATH [JSON_BODY] -> CODE, RESP
http() {
  local m="$1" p="$2" data="${3:-}"
  local args=(-s -o "$BODY_FILE" -w '%{http_code}' -X "$m" "$BASE$p")
  [ -n "$data" ] && args+=(-H 'Content-Type: application/json' --data "$data")
  CODE=$(curl "${args[@]}")
  RESP=$(cat "$BODY_FILE")
}

# Admin request: admin_http METHOD PATH [JSON_BODY] -> CODE, RESP
# Sends cookie jar + X-Requested-With + Origin (same-origin CSRF headers).
admin_http() {
  local m="$1" p="$2" data="${3:-}"
  local args=(-s -o "$BODY_FILE" -w '%{http_code}' -X "$m" "$BASE$p"
              -H 'X-Requested-With: XMLHttpRequest' -H "Origin: $BASE"
              -b "$JAR" -c "$JAR")
  [ -n "$data" ] && args+=(-H 'Content-Type: application/json' --data "$data")
  CODE=$(curl "${args[@]}")
  RESP=$(cat "$BODY_FILE")
}

uuid4() { python3 -c 'import uuid; print(uuid.uuid4())'; }

echo "MiliConfig worker integration tests -> $BASE"

# ---- 1. health --------------------------------------------------------------
http GET /api/v1/health
check "health status 200" "200" "$CODE"
check "health ok:true" '"ok":true' "$RESP"

# ---- 2-3. register / re-register --------------------------------------------
INSTALL_ID="$(uuid4)"
USER_ID="$(uuid4)"
REG_BODY=$(python3 -c '
import json, sys
print(json.dumps({
  "installationId": sys.argv[1], "userId": sys.argv[2], "platform": "android",
  "distributionType": "apk", "appVersion": "1.0.0", "deviceLabel": "it-device",
  "notificationPermission": "granted"}))' "$INSTALL_ID" "$USER_ID")
http POST /api/v1/installations/register "$REG_BODY"
check "register status 201" "201" "$CODE"
CLIENT_KEY="$(jget "$RESP" 'd["clientKey"]')"
KEYLEN="${#CLIENT_KEY}"
record "register returns 64-hex clientKey" "$([ "$KEYLEN" = "64" ] && echo 1 || echo 0)" "len=$KEYLEN"
record "clientKey is hex" "$(printf '%s' "$CLIENT_KEY" | grep -qE '^[0-9a-f]{64}$' && echo 1 || echo 0)"

http POST /api/v1/installations/register "$REG_BODY"
check "re-register status 200" "200" "$CODE"
CLIENT_KEY2="$(jget "$RESP" 'd["clientKey"]')"
record "re-register rotates clientKey" "$([ -n "$CLIENT_KEY2" ] && [ "$CLIENT_KEY2" != "$CLIENT_KEY" ] && echo 1 || echo 0)"

# ---- 4-5. heartbeat ---------------------------------------------------------
HB_BODY=$(python3 -c '
import json, sys
print(json.dumps({"installationId": sys.argv[1], "clientKey": sys.argv[2], "appVersion": "1.0.0"}))' \
  "$INSTALL_ID" "$(printf 'a%.0s' $(seq 1 64))")
http POST /api/v1/installations/heartbeat "$HB_BODY"
check "heartbeat wrong key -> 401" "401" "$CODE"

HB_BODY_OK=$(python3 -c '
import json, sys
print(json.dumps({"installationId": sys.argv[1], "clientKey": sys.argv[2], "appVersion": "1.0.0"}))' \
  "$INSTALL_ID" "$CLIENT_KEY2")
http POST /api/v1/installations/heartbeat "$HB_BODY_OK"
check "heartbeat status 200" "200" "$CODE"
check "heartbeat maintenanceMode field" '"maintenanceMode"' "$RESP"
check "heartbeat minVersion field" '"minVersion"' "$RESP"

# ---- 6. config --------------------------------------------------------------
http GET "/api/v1/config?platform=android&version=1.0.0"
check "config websiteUrl present" 'websiteUrl' "$RESP"

# ---- 7. releases/latest on fresh DB ----------------------------------------
http GET "/api/v1/releases/latest?platform=android&distributionType=apk"
check "releases/latest fresh DB -> 404" "404" "$CODE"
check "releases/latest no_release" "no_release" "$RESP"

# ---- 8. admin login without X-Requested-With --------------------------------
LOGIN_JSON='{"username":"admin","password":"wrong-on-purpose"}'
CODE=$(curl -s -o "$BODY_FILE" -w '%{http_code}' -X POST "$BASE/admin/api/v1/auth/login" \
  -H 'Content-Type: application/json' -H "Origin: $BASE" --data "$LOGIN_JSON")
RESP=$(cat "$BODY_FILE")
check "admin login without X-Requested-With -> 403" "403" "$CODE"

# ---- 9. admin login with correct password -----------------------------------
DEV_PASSWORD=""
DEV_GITFLIC_TOKEN=""
if [ -f "$DEV_VARS" ]; then
  strip_quotes() { sed -e 's/\r$//' -e 's/^"//' -e 's/"$//' -e "s/^'//" -e "s/'\$//"; }
  DEV_PASSWORD=$(grep -E '^ADMIN_INITIAL_PASSWORD=' "$DEV_VARS" | head -n1 | cut -d= -f2- | strip_quotes)
  DEV_GITFLIC_TOKEN=$(grep -E '^GITFLIC_TOKEN=' "$DEV_VARS" | head -n1 | cut -d= -f2- | strip_quotes)
fi
if [ -z "$DEV_PASSWORD" ]; then
  echo "ERROR: ADMIN_INITIAL_PASSWORD not found in $DEV_VARS."
  echo "       Copy cloudflare/worker/.dev.vars.example to cloudflare/worker/.dev.vars,"
  echo "       fill in the password, restart 'wrangler dev', then re-run this suite."
  exit 1
fi
LOGIN_OK=$(python3 -c 'import json,sys; print(json.dumps({"username":"admin","password":sys.argv[1]}))' "$DEV_PASSWORD")
CODE=$(curl -s -o "$BODY_FILE" -w '%{http_code}' -X POST "$BASE/admin/api/v1/auth/login" \
  -H 'Content-Type: application/json' -H 'X-Requested-With: XMLHttpRequest' \
  -H "Origin: $BASE" -c "$JAR" --data "$LOGIN_OK")
RESP=$(cat "$BODY_FILE")
check "admin login status 200" "200" "$CODE"
record "admin login set session cookie" "$(grep -q 'mc_admin_session' "$JAR" && echo 1 || echo 0)"

# ---- 10. auth/me ------------------------------------------------------------
admin_http GET /admin/api/v1/auth/me
check "admin me status 200" "200" "$CODE"

# ---- 11. manual release create ---------------------------------------------
SHA_64="$(printf 'ab%.0s' $(seq 1 32))"
RELEASE_BODY=$(python3 -c '
import json, sys
print(json.dumps({
  "platform": "android", "distributionType": "apk", "version": "0.0.9",
  "releaseNotes": "integration test release", "downloadUrl": "https://example.invalid/x.apk",
  "fileName": "x.apk", "fileSize": 1234, "sha256": sys.argv[1],
  "minimumVersion": "1.0.0", "mandatory": False, "status": "published"}))' "$SHA_64")
admin_http POST /admin/api/v1/releases "$RELEASE_BODY"
record "release create status 200/201" "$([ "$CODE" = "200" ] || [ "$CODE" = "201" ] && echo 1 || echo 0)" "code=$CODE"
RELEASE_ID="$(jget "$RESP" 'd["id"]')"
RELEASE_ID="${RELEASE_ID:-1}"

# ---- 12. releases/latest now returns 0.0.9 ----------------------------------
http GET "/api/v1/releases/latest?platform=android&distributionType=apk"
check "releases/latest status 200" "200" "$CODE"
check "releases/latest version 0.0.9" '"version":"0.0.9"' "$RESP"
check "releases/latest sha256 echoed" "$SHA_64" "$RESP"

# ---- 13-14. releases/check --------------------------------------------------
http GET "/api/v1/releases/check?platform=android&distributionType=apk&version=0.0.8"
check "check 0.0.8 updateAvailable true" '"updateAvailable":true' "$RESP"
http GET "/api/v1/releases/check?platform=android&distributionType=apk&version=0.0.9"
check "check 0.0.9 updateAvailable false" '"updateAvailable":false' "$RESP"

# ---- 15. releases/report ----------------------------------------------------
REPORT_BODY=$(python3 -c '
import json, sys
print(json.dumps({"installationId": sys.argv[1], "clientKey": sys.argv[2], "releaseId": sys.argv[3],
  "platform": "android", "distributionType": "apk", "version": "0.0.8",
  "event": "download_started", "detail": "it"}))' "$INSTALL_ID" "$CLIENT_KEY2" "$RELEASE_ID")
http POST /api/v1/releases/report "$REPORT_BODY"
check "releases/report status 200" "200" "$CODE"

# ---- 16-17. events/batch (idempotency) --------------------------------------
EV1="$(uuid4)"; EV2="$(uuid4)"
EVENTS_BODY=$(python3 -c '
import json, sys
ts = int(__import__("time").time()*1000)
print(json.dumps({"installationId": sys.argv[1], "clientKey": sys.argv[2], "events": [
  {"eventId": sys.argv[3], "type": "launch", "version": "1.0.0", "ts": ts, "metadata": {}},
  {"eventId": sys.argv[4], "type": "website_load_ok", "version": "1.0.0", "ts": ts, "metadata": {}}]}))' \
  "$INSTALL_ID" "$CLIENT_KEY2" "$EV1" "$EV2")
http POST /api/v1/events/batch "$EVENTS_BODY"
check "events/batch accepted 2" '"accepted":2' "$RESP"
http POST /api/v1/events/batch "$EVENTS_BODY"
check "events/batch duplicates 2" '"duplicates":2' "$RESP"

# ---- 18. admin create notification ------------------------------------------
NOTIF_BODY='{"title":"Integration notice","message":"hello from the suite","notificationType":"general_announcement","targetPlatform":"android"}'
admin_http POST /admin/api/v1/notifications "$NOTIF_BODY"
check "notification create ok" '"ok":true' "$CODE$RESP"
NOTIF_ID="$(jget "$RESP" 'd["id"]')"
record "notification id captured" "$([ -n "$NOTIF_ID" ] && echo 1 || echo 0)"

# ---- 19. client GET notifications -------------------------------------------
http GET "/api/v1/notifications?installationId=$INSTALL_ID&clientKey=$CLIENT_KEY2&platform=android"
check "client notifications contains id" "\"id\":$NOTIF_ID" "$RESP"

# ---- 20. notifications/report delivered -------------------------------------
NREPORT_BODY=$(python3 -c '
import json, sys
print(json.dumps({"installationId": sys.argv[1], "clientKey": sys.argv[2],
  "notificationId": int(sys.argv[3]), "status": "delivered"}))' "$INSTALL_ID" "$CLIENT_KEY2" "$NOTIF_ID")
http POST /api/v1/notifications/report "$NREPORT_BODY"
check "notifications/report status 200" "200" "$CODE"

# ---- 21. stats/overview -----------------------------------------------------
admin_http GET "/admin/api/v1/stats/overview?range=7d"
check "stats status 200" "200" "$CODE"
STATS_TOTAL="$(jget "$RESP" 'd["installationsTotal"]')"
record "stats installationsTotal >= 1" "$([ "${STATS_TOTAL:-0}" -ge 1 ] 2>/dev/null && echo 1 || echo 0)" "total=${STATS_TOTAL:-}"
check "stats notificationStats present" '"notificationStats"' "$RESP"

# ---- 22. analytics/android --------------------------------------------------
admin_http GET "/admin/api/v1/analytics/android?range=7d"
check "analytics status 200" "200" "$CODE"
record "analytics dauSeries array present" \
  "$(jget "$RESP" 'int(isinstance(d.get("dauSeries"), list))' | grep -q 1 && echo 1 || echo 0)"
check "analytics dauSeries key" '"dauSeries"' "$RESP"

# ---- 23. users list ---------------------------------------------------------
admin_http GET "/admin/api/v1/users?page=1&pageSize=20"
USERS_TOTAL="$(jget "$RESP" 'd["total"]')"
record "users total >= 1" "$([ "${USERS_TOTAL:-0}" -ge 1 ] 2>/dev/null && echo 1 || echo 0)" "total=${USERS_TOTAL:-}"

# ---- 24-25. installations list + detail -------------------------------------
admin_http GET "/admin/api/v1/installations?page=1&pageSize=20"
INST_TOTAL="$(jget "$RESP" 'd["total"]')"
record "installations total >= 1" "$([ "${INST_TOTAL:-0}" -ge 1 ] 2>/dev/null && echo 1 || echo 0)" "total=${INST_TOTAL:-}"
INST_DB_ID="$(jget "$RESP" 'd["items"][0]["id"]')"
record "installation id captured from list" "$([ -n "$INST_DB_ID" ] && echo 1 || echo 0)"
admin_http GET "/admin/api/v1/installations/$INST_DB_ID"
check "installation detail status 200" "200" "$CODE"
check "installation detail has events array" '"events"' "$RESP"

# ---- 26. settings GET -------------------------------------------------------
admin_http GET /admin/api/v1/settings
check "settings GET websiteUrl present" 'websiteUrl' "$RESP"

# ---- 27. settings PUT announcement ------------------------------------------
admin_http PUT /admin/api/v1/settings/announcement '{"value":{"title":"hi","message":"m"},"note":"it"}'
check "settings PUT announcement status 200" "200" "$CODE"

# ---- 28. settings history ---------------------------------------------------
admin_http GET /admin/api/v1/settings/announcement/history
HIST_LEN="$(jget "$RESP" 'len(d)')"
record "announcement history >= 2 entries" "$([ "${HIST_LEN:-0}" -ge 2 ] 2>/dev/null && echo 1 || echo 0)" "len=${HIST_LEN:-}"

# ---- 29. settings rollback --------------------------------------------------
admin_http POST /admin/api/v1/settings/announcement/rollback '{"version":1}'
check "announcement rollback status 200" "200" "$CODE"

# ---- 30. audit-logs ---------------------------------------------------------
admin_http GET "/admin/api/v1/audit-logs?page=1&pageSize=20"
AUDIT_TOTAL="$(jget "$RESP" 'd["total"]')"
record "audit-logs total >= 1" "$([ "${AUDIT_TOTAL:-0}" -ge 1 ] 2>/dev/null && echo 1 || echo 0)" "total=${AUDIT_TOTAL:-}"

# ---- 31. system/health ------------------------------------------------------
admin_http GET /admin/api/v1/system/health
check "system/health status 200" "200" "$CODE"

# ---- 32. admin notifications list -------------------------------------------
admin_http GET "/admin/api/v1/notifications?page=1&pageSize=20"
check "admin notifications list contains id" "\"id\":$NOTIF_ID" "$RESP"

# ---- 33. gitflic/sync (SKIP without token) ----------------------------------
if [ -n "$DEV_GITFLIC_TOKEN" ]; then
  admin_http POST /admin/api/v1/gitflic/sync
  check "gitflic/sync status 200" "200" "$CODE"
  check "gitflic/sync ok:true" '"ok":true' "$RESP"
else
  SKIP=$((SKIP+1))
  echo "SKIP: gitflic/sync (GITFLIC_TOKEN not set in $DEV_VARS)"
fi

# ---- 34-35. logout ----------------------------------------------------------
admin_http POST /admin/api/v1/auth/logout
check "admin logout status 200" "200" "$CODE"
admin_http GET /admin/api/v1/auth/me
check "admin me after logout -> 401" "401" "$CODE"

# ---- 36. login throttle ------------------------------------------------------
BAD_LOGIN='{"username":"admin","password":"definitely-wrong-password"}'
LAST_CODE=""
for i in 1 2 3 4 5 6; do
  LAST_CODE=$(curl -s -o "$BODY_FILE" -w '%{http_code}' -X POST "$BASE/admin/api/v1/auth/login" \
    -H 'Content-Type: application/json' -H 'X-Requested-With: XMLHttpRequest' \
    -H "Origin: $BASE" --data "$BAD_LOGIN")
done
check "6th consecutive bad login -> 429" "429" "$LAST_CODE"

# ---- summary -----------------------------------------------------------------
TOTAL=$((PASS+FAIL))
echo "RESULT: $PASS/$TOTAL passed (skipped: $SKIP)"
[ "$FAIL" -eq 0 ]
