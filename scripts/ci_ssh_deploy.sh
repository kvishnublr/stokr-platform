#!/bin/bash
set -euo pipefail

# ci_ssh_deploy.sh
# Builds and deploys the stokr platform to the production server via SSH.
#
# Required env vars:
#   DEPLOY_HOST  - Server hostname/IP
#   DEPLOY_USER  - SSH user (default: root)
#   DEPLOY_PATH  - Remote deploy path (default: /opt/stokr/stokr-platform)

DEPLOY_HOST="${DEPLOY_HOST:?DEPLOY_HOST not set}"
DEPLOY_USER="${DEPLOY_USER:-root}"
DEPLOY_PATH="${DEPLOY_PATH:-/opt/stokr/stokr-platform}"
DEPLOY_BRANCH="${DEPLOY_BRANCH:?DEPLOY_BRANCH not set}"
case "$DEPLOY_BRANCH" in *[!A-Za-z0-9._/-]*) echo "Refusing odd branch name: $DEPLOY_BRANCH"; exit 1;; esac
SSH_KEY="$HOME/.ssh/github_actions_deploy"
SSH_OPTS="-i $SSH_KEY -o BatchMode=yes -o IdentitiesOnly=yes -o StrictHostKeyChecking=no -o ConnectTimeout=30"
SSH_CMD="ssh $SSH_OPTS ${DEPLOY_USER}@${DEPLOY_HOST}"
SCP_CMD="scp $SSH_OPTS"

echo "=== Deploying $DEPLOY_BRANCH to ${DEPLOY_USER}@${DEPLOY_HOST}:${DEPLOY_PATH} ==="
echo ""

# Step 0: v10 refuses to start without a private JWT secret and the DB password. Check the service
# provides both before touching anything, so a missing setting cannot take the site down.
echo ">>> Step 0: Checking stokr-lite service environment..."
$SSH_CMD '
  ENV_INLINE=$(systemctl show stokr-lite -p Environment --value)
  FILES=$(systemctl show stokr-lite -p EnvironmentFiles --value | grep -o "/[^ ]*")
  ALL="$ENV_INLINE $(cat $FILES 2>/dev/null)"
  for v in JWT_SECRET SPRING_DATASOURCE_PASSWORD; do
    echo "$ALL" | grep -q "$v=" || { echo "MISSING $v in the stokr-lite service environment -- set it before deploying v10"; exit 1; }
  done
  echo "Service environment OK"
'
echo ""

# Step 1: Update code on server
echo ">>> Step 1: Pulling latest code..."
$SSH_CMD "cd $DEPLOY_PATH && git fetch origin && git checkout -B $DEPLOY_BRANCH origin/$DEPLOY_BRANCH && git reset --hard origin/$DEPLOY_BRANCH && git log -1 --oneline"
echo ""

# Step 2: Build backend
echo ">>> Step 2: Building backend (mvn package)..."
$SSH_CMD "set -o pipefail; cd $DEPLOY_PATH/stokr-lite/backend && mvn package -q -DskipTests 2>&1 | tail -20"
echo ""

# Step 3: Deploy JAR (sanity-check size first -- a truncated/empty jar must never overwrite
# the running one, since that crash-loops the service with no automatic recovery)
echo ">>> Step 3: Deploying JAR..."
$SSH_CMD "
  set -e
  SRC=$DEPLOY_PATH/stokr-lite/backend/target/stokr-lite-1.0.0-SNAPSHOT.jar
  SIZE=\$(stat -c%s \"\$SRC\")
  if [ \"\$SIZE\" -lt 10000000 ]; then
    echo \"REFUSING TO DEPLOY: built jar is only \$SIZE bytes (expected 60MB+) -- build likely failed or produced a truncated artifact\"
    exit 1
  fi
  # Stop the service before replacing the fat jar so the shutting-down JVM never hits
  # NoClassDefFoundError when reading classes from the overwritten archive.
  systemctl stop stokr-lite || true
  cp /opt/stokr/stokr-lite.jar /opt/stokr/stokr-lite.jar.prev 2>/dev/null || true
  cp \"\$SRC\" /opt/stokr/stokr-lite.jar && echo \"JAR copied OK (\$SIZE bytes); previous kept as stokr-lite.jar.prev\"
"
echo ""

# Step 4: Build frontend
echo ">>> Step 4: Building frontend..."
$SSH_CMD "cd $DEPLOY_PATH/stokr-lite/frontend && npm ci --prefer-offline --no-audit --no-fund 2>&1 | tail -5 && npm run build 2>&1 | tail -10"
echo ""

# Step 5: Deploy frontend (verify the build actually produced an index.html + assets before
# wiping the currently-live directory -- rm -rf on an empty/failed build would take the site
# down with no frontend at all)
echo ">>> Step 5: Deploying frontend..."
$SSH_CMD "
  set -e
  SRC=$DEPLOY_PATH/stokr-lite/frontend/dist
  if [ ! -f \"\$SRC/index.html\" ] || [ -z \"\$(ls -A \"\$SRC/assets\" 2>/dev/null)\" ]; then
    echo \"REFUSING TO DEPLOY: \$SRC is missing index.html or has no assets -- build likely failed\"
    exit 1
  fi
  # Keep the previous build's hashed assets for a few days: tabs opened before this deploy still
  # request them, and deleting them blanks those tabs ('Failed to fetch dynamically imported module').
  find /opt/stokr/ui -maxdepth 1 -type f -delete
  mkdir -p /opt/stokr/ui/assets
  cp -r \"\$SRC\"/* /opt/stokr/ui/ && chmod -R 755 /opt/stokr/ui/assets/
  find /opt/stokr/ui/assets -type f -mtime +3 -delete
  echo 'Frontend deployed OK'
"
echo ""

# Step 6: Run Flyway migrations (if any pending)
echo ">>> Step 6: Checking for pending DB migrations..."
$SSH_CMD "cd $DEPLOY_PATH/stokr-lite/backend && ls src/main/resources/db/migration/ | sort | tail -5"
echo ""

# Step 6b: the app logs in to Zerodha itself (08:30 + 10-minute watchdog). The old V8 cron script also logged in
# and stored its token with "now + 1 day" as expiry, so a dead token looked valid until mid-morning: disable it.
echo ">>> Step 6b: Disabling the old V8 Zerodha token cron (the app handles login)..."
$SSH_CMD 'if crontab -l 2>/dev/null | grep -q "^[^#].*zerodha_token_refresh.py"; then crontab -l > /root/crontab.backup.$(date +%Y%m%d%H%M) && crontab -l | sed -E "s|^([^#].*zerodha_token_refresh.py.*)$|# disabled by stokr v10 (app auto-login): \1|" | crontab - && echo "old token cron disabled (backup in /root)"; else echo "no active old token cron"; fi'
echo ""

# Step 7: Restart backend service
echo ">>> Step 7: Restarting stokr-lite service..."
$SSH_CMD "systemctl restart stokr-lite && sleep 3 && systemctl is-active stokr-lite"
echo ""

# Step 8: Health check (Spring Boot + Flyway needs ~45s to start)
echo ">>> Step 8: Health check (waiting up to 120s for app startup)..."
# The new jar must come up within 120s, otherwise the previous jar is restored and the deploy fails.
if ! $SSH_CMD "for i in \$(seq 1 24); do sleep 5; CODE=\$(curl -s -o /dev/null -w '%{http_code}' http://localhost:8081/actuator/health --max-time 5 2>/dev/null); echo \"  attempt \$i: HTTP \$CODE\"; if [ \"\$CODE\" = '200' ]; then echo 'Health check PASSED'; exit 0; fi; done; echo 'Health check FAILED after 120s'; exit 1"; then
  echo ">>> ROLLING BACK to the previous jar"
  $SSH_CMD "journalctl -u stokr-lite -n 40 --no-pager | grep -E 'ERROR|Caused by|APPLICATION FAILED' | tail -10; cp /opt/stokr/stokr-lite.jar.prev /opt/stokr/stokr-lite.jar && systemctl restart stokr-lite && echo 'previous jar restored and restarted'"
  exit 1
fi
echo ""

# Step 9: Verify frontend
echo ">>> Step 9: Verifying frontend..."
$SSH_CMD "curl -s -o /dev/null -w 'Frontend HTTP %{http_code}' https://stokr.in/ --max-time 10 || curl -s -o /dev/null -w 'Frontend HTTP %{http_code}' http://localhost:80/ --max-time 10"
echo ""

echo "=== Deploy complete ==="
