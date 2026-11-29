#!/usr/bin/env bash
# MiliConfig — Cloudflare deployment (D1 + KV + Worker + migration).
# Requires: CLOUDFLARE_API_TOKEN and CLOUDFLARE_ACCOUNT_ID in the environment.
# Secrets (GITFLIC_TOKEN, ADMIN_INITIAL_PASSWORD) are set INTERACTIVELY
# afterwards with `wrangler secret put` — this script never passes secret
# values on a command line or writes them anywhere.
set -euo pipefail

if [ -z "${CLOUDFLARE_API_TOKEN:-}" ] || [ -z "${CLOUDFLARE_ACCOUNT_ID:-}" ]; then
  echo "ERROR: CLOUDFLARE_API_TOKEN and CLOUDFLARE_ACCOUNT_ID must be exported first." >&2
  echo "  export CLOUDFLARE_API_TOKEN=...   # Workers Scripts:Edit, D1:Edit, KV Storage:Edit" >&2
  echo "  export CLOUDFLARE_ACCOUNT_ID=...  # 32-hex account id" >&2
  exit 1
fi

WORKER_DIR="$(cd "$(dirname "$0")/../worker" && pwd)"
cd "$WORKER_DIR"

if [ ! -d node_modules ]; then
  echo "==> Installing wrangler (npm install)"
  npm install
fi
WRANG=(npx wrangler)

D1_NAME="miliconfig-db"
KV_NAME="RATE_LIMIT"
D1_PLACEHOLDER="00000000-0000-0000-0000-000000000000"
KV_PLACEHOLDER="0000000000000000000000000000local"
UUID_RE='[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}'
HEX32_RE='[0-9a-fA-F]{32}'

# ---- D1 database -----------------------------------------------------------
echo "==> Creating D1 database '$D1_NAME' (tolerates already-exists)"
set +e
D1_OUT=$("${WRANG[@]}" d1 create "$D1_NAME" 2>&1)
D1_STATUS=$?
set -e
if [ "$D1_STATUS" -ne 0 ] && echo "$D1_OUT" | grep -qi "already exist"; then
  echo "    database already exists; looking up its id"
  D1_OUT=$("${WRANG[@]}" d1 info "$D1_NAME" 2>&1) || D1_OUT=$("${WRANG[@]}" d1 list 2>&1)
fi
D1_ID=$(printf '%s' "$D1_OUT" | grep -oE "$UUID_RE" | head -n1 || true)
if [ -z "$D1_ID" ] && grep -q "$D1_PLACEHOLDER" wrangler.toml; then
  echo "ERROR: could not determine the D1 database id." >&2
  printf '%s\n' "$D1_OUT" >&2
  exit 1
fi
[ -n "$D1_ID" ] && echo "    D1 id: $D1_ID"

# ---- KV namespace ----------------------------------------------------------
echo "==> Creating KV namespace '$KV_NAME' (tolerates already-exists)"
set +e
KV_OUT=$("${WRANG[@]}" kv namespace create "$KV_NAME" 2>&1)
KV_STATUS=$?
set -e
KV_ID=$(printf '%s' "$KV_OUT" | grep -oE "\"id\"[[:space:]]*:[[:space:]]*\"$HEX32_RE\"|id = \"$HEX32_RE\"" | grep -oE "$HEX32_RE" | head -n1 || true)
if [ -z "$KV_ID" ]; then
  # Fall back to listing namespaces and matching the title.
  KV_ID=$("${WRANG[@]}" kv namespace list 2>/dev/null \
    | tr ',' '\n' | grep -i 'RATE_LIMIT' -A2 -B2 \
    | grep -oE "\"id\"[[:space:]]*:[[:space:]]*\"$HEX32_RE\"" \
    | grep -oE "$HEX32_RE" | head -n1 || true)
fi
if [ -z "$KV_ID" ] && grep -q "$KV_PLACEHOLDER" wrangler.toml; then
  echo "ERROR: could not determine the KV namespace id." >&2
  printf '%s\n' "$KV_OUT" >&2
  exit 1
fi
[ -n "$KV_ID" ] && echo "    KV id: $KV_ID"

# ---- Inject real ids into wrangler.toml ------------------------------------
sed_tmp="$(mktemp)"
if [ -n "$D1_ID" ] && grep -q "$D1_PLACEHOLDER" wrangler.toml; then
  sed "s/$D1_PLACEHOLDER/$D1_ID/" wrangler.toml > "$sed_tmp" && mv "$sed_tmp" wrangler.toml
  sed_tmp="$(mktemp)"
  echo "    wrote D1 id into wrangler.toml"
fi
if [ -n "$KV_ID" ] && grep -q "$KV_PLACEHOLDER" wrangler.toml; then
  sed "s/$KV_PLACEHOLDER/$KV_ID/" wrangler.toml > "$sed_tmp" && mv "$sed_tmp" wrangler.toml
  rm -f "$sed_tmp"
  echo "    wrote KV id into wrangler.toml"
else
  rm -f "$sed_tmp"
fi

# ---- Schema migration ------------------------------------------------------
echo "==> Applying migration 0001_init.sql to $D1_NAME (remote)"
"${WRANG[@]}" d1 execute "$D1_NAME" --remote --file ../migrations/0001_init.sql -y

# ---- Deploy ----------------------------------------------------------------
echo "==> Deploying worker"
"${WRANG[@]}" deploy

echo
echo "Deployment done. Now set the two secrets (interactive prompts; the values"
echo "are never passed as command-line arguments or stored in any file):"
echo "  cd $WORKER_DIR"
echo "  npx wrangler secret put GITFLIC_TOKEN"
echo "  npx wrangler secret put ADMIN_INITIAL_PASSWORD"
echo
echo "Worker URL (this is the API_BASE for the clients):"
"${WRANG[@]}" deployments list 2>/dev/null | head -n 5 || true
