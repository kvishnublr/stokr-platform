#!/bin/bash
set -euo pipefail
# ci_server_research.sh: runs scripts/research.py on the server (backtests through the local API, or
# enabling strategies in PAPER). Prints no secrets (Actions logs on this repo are public).
DEPLOY_HOST="${DEPLOY_HOST:?DEPLOY_HOST not set}"
DEPLOY_USER="${DEPLOY_USER:-root}"
SSH_KEY="$HOME/.ssh/github_actions_deploy"
SSH="ssh -i $SSH_KEY -o BatchMode=yes -o IdentitiesOnly=yes -o StrictHostKeyChecking=no -o ConnectTimeout=30 -o ServerAliveInterval=60"
REMOTE_DIR=/tmp/stokr-research
$SSH "${DEPLOY_USER}@${DEPLOY_HOST}" "mkdir -p $REMOTE_DIR"
scp -i "$SSH_KEY" -o BatchMode=yes -o IdentitiesOnly=yes -o StrictHostKeyChecking=no \
  scripts/research.py scripts/research_plan.json scripts/edge_study.py scripts/settlement_study.py scripts/mispricing_study.py scripts/quant_lab.py scripts/reversal_lab.py scripts/edge_lab.py scripts/ops_check.py scripts/sec_audit.py scripts/sec_leaked.json scripts/sec_fix.sh scripts/sec_harden.sh scripts/gap_backtest.py scripts/circuit_lab.py scripts/index_changes_fetch.py scripts/index_lab.py scripts/index_events.json scripts/ipo_lab.py scripts/guts_lab.py scripts/batch1_lab.py scripts/lock_lab.py "${DEPLOY_USER}@${DEPLOY_HOST}:$REMOTE_DIR/"
ARGS="$REMOTE_DIR/research_plan.json"
if [ "${RESEARCH_MODE:-research}" = "report" ]; then
  ARGS="--report 90"
elif [ "${RESEARCH_MODE:-research}" = "zerodha-login" ]; then
  ARGS="--zerodha-login"
elif [ "${RESEARCH_MODE:-research}" = "rotation" ]; then
  ARGS="--rotation"
elif [ "${RESEARCH_MODE:-research}" = "enable" ]; then
  [ -n "${ENABLE_STRATEGIES:-}" ] || { echo "enable mode needs the strategies input (use NONE to disable all)"; exit 1; }
  [[ "$ENABLE_STRATEGIES" =~ ^[A-Za-z0-9_,:=.+]+$ ]] || { echo "bad strategy list"; exit 1; }
  ARGS="--enable $ENABLE_STRATEGIES"
fi
$SSH "${DEPLOY_USER}@${DEPLOY_HOST}" "ARGS='$ARGS' REMOTE_DIR='$REMOTE_DIR' MODE='${RESEARCH_MODE:-research}' bash -s" <<'REMOTE'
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
if [ "$MODE" = "rotation" ]; then
  echo "== cron jobs touching zerodha tokens:"
  { crontab -l 2>/dev/null; cat /etc/crontab /etc/cron.d/* 2>/dev/null; } | grep -iE "token|zerodha|auth|kite" | sed -E 's/(PASSWORD|SECRET|TOTP)[^ ]*/\1=<hidden>/Ig' || echo "   none"
  systemctl list-timers --all --no-pager 2>/dev/null | grep -iE "token|zerodha|kite|auth" || true
  ls /etc/systemd/system 2>/dev/null | grep -iE "token|zerodha|kite|auth" || true
fi
if [ "$MODE" = "study" ]; then python3 -u "$REMOTE_DIR/edge_study.py"; exit $?; fi
if [ "$MODE" = "settle" ]; then python3 -u "$REMOTE_DIR/settlement_study.py"; exit $?; fi
if [ "$MODE" = "mstudy" ]; then python3 -u "$REMOTE_DIR/mispricing_study.py"; exit $?; fi
if [ "$MODE" = "qlab" ]; then python3 -u "$REMOTE_DIR/quant_lab.py"; exit $?; fi
if [ "$MODE" = "rlab" ]; then python3 -u "$REMOTE_DIR/reversal_lab.py"; exit $?; fi
if [ "$MODE" = "elab" ]; then python3 -u "$REMOTE_DIR/edge_lab.py"; exit $?; fi
if [ "$MODE" = "gutslab" ]; then python3 -u "$REMOTE_DIR/guts_lab.py"; exit $?; fi
if [ "$MODE" = "b1lab" ]; then python3 -u "$REMOTE_DIR/batch1_lab.py"; exit $?; fi
if [ "$MODE" = "locklab" ]; then python3 -u "$REMOTE_DIR/lock_lab.py"; exit $?; fi
if [ "$MODE" = "gaplab" ]; then SVC_ENV="$ENV" python3 -u "$REMOTE_DIR/gap_backtest.py" 2>&1 | sed -u -E 's/[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+/<email>/g'; exit 0; fi
if [ "$MODE" = "ipolab" ]; then SVC_ENV="$ENV" python3 -u "$REMOTE_DIR/ipo_lab.py" 2>&1 | sed -u -E 's/[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+/<email>/g'; exit 0; fi
if [ "$MODE" = "indexlab" ]; then SVC_ENV="$ENV" python3 -u "$REMOTE_DIR/index_lab.py" 2>&1 | sed -u -E 's/[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+/<email>/g'; exit 0; fi
if [ "$MODE" = "idxfetch" ]; then python3 -u "$REMOTE_DIR/index_changes_fetch.py" 2>&1; exit 0; fi
if [ "$MODE" = "circuitlab" ]; then SVC_ENV="$ENV" python3 -u "$REMOTE_DIR/circuit_lab.py" 2>&1 | sed -u -E 's/[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+/<email>/g'; exit 0; fi
if [ "$MODE" = "secaudit" ]; then SVC_ENV="$ENV" python3 -u "$REMOTE_DIR/sec_audit.py" 2>&1 | sed -u -E 's/[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+/<email>/g; s/\b([0-9]{1,3})\.[0-9]{1,3}\.[0-9]{1,3}\.[0-9]{1,3}\b/\1.x.x.x/g'; exit 0; fi
if [ "$MODE" = "secfix" ]; then bash "$REMOTE_DIR/sec_fix.sh" 2>&1 | sed -u -E 's/[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+/<email>/g; s/\b([0-9]{1,3})\.[0-9]{1,3}\.[0-9]{1,3}\.[0-9]{1,3}\b/\1.x.x.x/g'; exit 0; fi
if [ "$MODE" = "secharden" ]; then bash "$REMOTE_DIR/sec_harden.sh" 2>&1 | sed -u -E 's/[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+/<email>/g'; exit 0; fi
ROW=$(psql -X -At -F '|' -c "select id, email from users where role='ADMIN' and coalesce(enabled, true) order by id limit 1" 2>/dev/null \
   || psql -X -At -F '|' -c "select id, email from users where role='ADMIN' order by id limit 1")
export ADMIN_ID=${ROW%%|*} ADMIN_EMAIL=${ROW#*|}
export JWT_SECRET=$(get JWT_SECRET)
[ -n "$JWT_SECRET" ] && [ -n "$ADMIN_ID" ] || { echo "missing JWT secret or admin user"; exit 1; }
if [ "$MODE" = "pausecondor" ]; then python3 -u "$REMOTE_DIR/ops_check.py" --pause-condor 2>&1 | sed -u -E 's/[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+/<email>/g'; exit 0; fi
if [ "$MODE" = "opscheck" ]; then SVC_ENV="$ENV" python3 -u "$REMOTE_DIR/ops_check.py" 2>&1 | sed -u -E 's/[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+/<email>/g'; exit 0; fi
python3 -u "$REMOTE_DIR/research.py" $ARGS 2>&1 | sed -u -E 's/[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+/<email>/g'
REMOTE
