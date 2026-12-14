#!/bin/bash
set -euo pipefail
# ci_ui_audit.sh: mints a 1-hour admin token on the server (never printed: masked in the log), then loads every page of the
# live site in a headless browser and prints only problems. Actions logs on this repo are public.
DEPLOY_HOST="${DEPLOY_HOST:?DEPLOY_HOST not set}"
DEPLOY_USER="${DEPLOY_USER:-root}"
SSH_KEY="$HOME/.ssh/github_actions_deploy"
SSH="ssh -i $SSH_KEY -o BatchMode=yes -o IdentitiesOnly=yes -o StrictHostKeyChecking=no -o ConnectTimeout=30"
TOKEN=$($SSH "${DEPLOY_USER}@${DEPLOY_HOST}" 'bash -s' <<'REMOTE'
set -euo pipefail
PID=$(systemctl show stokr-lite -p MainPID --value)
ENV=$( [ -r /proc/$PID/environ ] && tr '\0' '\n' < /proc/$PID/environ || true)
FILES=$(systemctl show stokr-lite -p EnvironmentFiles --value | grep -o "/[^ ]*" || true)
ENV="$ENV
$(cat $FILES 2>/dev/null || true)"
get() { echo "$ENV" | sed -n "s/^$1=//p" | head -1 | sed -E "s/^['\"]//; s/['\"]$//"; }
URL=$(get SPRING_DATASOURCE_URL); URL=${URL:-jdbc:postgresql://localhost:5432/stokr_lite}
HP=$(echo "$URL" | sed -E 's#jdbc:postgresql://([^/]+)/.*#\1#'); DB=$(echo "$URL" | sed -E 's#.*/([^/?]+).*#\1#')
export PGHOST=${HP%%:*} PGPORT=${HP##*:} PGDATABASE=$DB PGUSER=$(get SPRING_DATASOURCE_USERNAME) PGPASSWORD=$(get SPRING_DATASOURCE_PASSWORD)
export PGUSER=${PGUSER:-stokr}
ROW=$(psql -X -At -F '|' -c "select id, email from users where role='ADMIN' order by id limit 1")
ADMIN_ID=${ROW%%|*} ADMIN_EMAIL=${ROW#*|} JWT_SECRET=$(get JWT_SECRET) python3 - <<'PY'
import base64, hashlib, hmac, json, os, time
b64 = lambda b: base64.urlsafe_b64encode(b).rstrip(b"=").decode()
now = int(time.time())
body = {"sub": os.environ["ADMIN_EMAIL"], "userId": int(os.environ["ADMIN_ID"]), "role": "ADMIN", "typ": "access", "iat": now, "exp": now + 3600}
msg = b64(json.dumps({"alg": "HS256", "typ": "JWT"}).encode()) + "." + b64(json.dumps(body).encode())
print(msg + "." + b64(hmac.new(os.environ["JWT_SECRET"].encode(), msg.encode(), hashlib.sha256).digest()))
PY
REMOTE
)
echo "::add-mask::$TOKEN"
[ -n "$TOKEN" ] || { echo "no token"; exit 1; }
WORK=$(mktemp -d)
cp scripts/ui_audit.cjs "$WORK/"
cd "$WORK"
npm init -y >/dev/null
npm install --silent playwright@1.49.1 >/dev/null
npx playwright install --with-deps chromium >/dev/null 2>&1
UI_TOKEN="$TOKEN" node ui_audit.cjs 2>&1 | sed -u -E 's/[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[a-z]{2,}/<email>/g'
