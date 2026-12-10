#!/bin/bash
set -euo pipefail
# ci_server_diagnose.sh: READ-ONLY health report of the production server for the v10 core.
# Prints no secrets, balances or account numbers (Actions logs on this repo are public).
DEPLOY_HOST="${DEPLOY_HOST:?DEPLOY_HOST not set}"
DEPLOY_USER="${DEPLOY_USER:-root}"
DEPLOY_PATH="${DEPLOY_PATH:-/opt/stokr/stokr-platform}"
SSH_KEY="$HOME/.ssh/github_actions_deploy"
ssh -i "$SSH_KEY" -o BatchMode=yes -o IdentitiesOnly=yes -o StrictHostKeyChecking=no -o ConnectTimeout=30 \
  "${DEPLOY_USER}@${DEPLOY_HOST}" "DEPLOY_PATH='$DEPLOY_PATH' bash -s" <<'REMOTE'
set -u
mask() { sed -E 's/(token|secret|password|apikey|api_key|totp|authorization)([=:" ]+)[^ ",]+/\1\2***/Ig; s/[0-9]{10,}/N/g'; }
echo "== service"; systemctl show stokr-lite -p ActiveState -p ActiveEnterTimestamp --value | tr '\n' ' '; echo
echo "== code"; git -C "$DEPLOY_PATH" log -1 --format='%h %s' 2>/dev/null
echo "== health"; curl -s -m 5 localhost:8081/actuator/health; echo
PID=$(systemctl show stokr-lite -p MainPID --value)
ENV=$( [ -r /proc/$PID/environ ] && tr '\0' '\n' < /proc/$PID/environ)
FILES=$(systemctl show stokr-lite -p EnvironmentFiles --value | grep -o "/[^ ]*")
ENV="$ENV
$(cat $FILES 2>/dev/null)"
get() { echo "$ENV" | sed -n "s/^$1=//p" | head -1; }
URL=$(get SPRING_DATASOURCE_URL); URL=${URL:-jdbc:postgresql://localhost:5432/stokr_lite}
HP=$(echo "$URL" | sed -E 's#jdbc:postgresql://([^/]+)/.*#\1#'); DB=$(echo "$URL" | sed -E 's#.*/([^/?]+).*#\1#')
export PGHOST=${HP%%:*} PGPORT=${HP##*:} PGDATABASE=$DB PGUSER=$(get SPRING_DATASOURCE_USERNAME) PGPASSWORD=$(get SPRING_DATASOURCE_PASSWORD)
PGUSER=${PGUSER:-stokr}
q() { psql -X -q -P pager=off -c "$1" 2>&1 | mask; }
echo "== zerodha accounts"; q "select broker_name, status, token_expiry, token_expiry > now() as token_valid, (zerodha_password is not null and zerodha_totp_secret is not null) as auto_login_ready from broker_accounts where broker_name ilike 'zerodha%';"
echo "== history stored"; q "select symbol, timeframe, min(ts)::date, max(ts)::date, count(*) from market_bars group by 1,2 order by 1,2;"
echo "== recorded option quotes today"; q "select underlying, count(distinct ts) minutes, count(*) rows from option_quote_snapshots where ts >= current_date group by 1;"
echo "== core settings"; q "select setting_key, enabled, updated_at from core_settings order by 1;"
echo "== backtests"; q "select status, count(*) from backtest_runs group by 1;"
echo "== open positions"; q "select 'options' kind, strategy_type, (engine_trade_id is not null) v10, count(*) from live_positions where status='OPEN' group by 1,2,3 union all select 'cash', strategy_type, (engine_trade_id is not null), count(*) from cash_positions where status='OPEN' group by 1,2,3;"
LOG=$(systemctl cat stokr-lite 2>/dev/null | sed -n "s/^StandardOutput=append://p" | tail -1)
echo "== app log ($LOG): v10 core lines, last 60"
if [ -n "$LOG" ] && [ -f "$LOG" ]; then
  tail -n 20000 "$LOG" | grep -E "com\.stokr\.core|c\.s\.core|CORE_|Started Stokr|Exception|expiry book|ExpiryBook" | grep -vi "password" | cut -c1-260 | mask | tail -60
else
  journalctl -u stokr-lite -n 2000 --no-pager | grep -E "CORE_|core live|history|Started Stokr|ERROR" | cut -c1-220 | mask | tail -40
fi
REMOTE
