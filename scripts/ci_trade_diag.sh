#!/bin/bash
set -euo pipefail

# ci_trade_diag.sh
# Read-only summary of today's closed trades on the production server (paper + live), to diagnose
# why they lost: counts / P&L by strategy and exit reason, plus sample rows with leg prices.
# Selects no user, account or broker-credential columns.

DEPLOY_HOST="${DEPLOY_HOST:?DEPLOY_HOST not set}"
DEPLOY_USER="${DEPLOY_USER:-root}"
SSH_KEY="$HOME/.ssh/github_actions_deploy"
SSH_OPTS="-i $SSH_KEY -o BatchMode=yes -o IdentitiesOnly=yes -o StrictHostKeyChecking=no -o ConnectTimeout=30"

ssh $SSH_OPTS "${DEPLOY_USER}@${DEPLOY_HOST}" 'bash -s' <<'REMOTE'
set -u
# Use the running app's own datasource settings (its process environment, then the unit's
# Environment=), else the application.yml defaults. Nothing here is printed.
PID=$(systemctl show stokr-lite -p MainPID --value 2>/dev/null)
ENV=""
[ -n "$PID" ] && [ "$PID" != "0" ] && [ -r /proc/$PID/environ ] && ENV=$(tr '\0' '\n' < /proc/$PID/environ)
ENV="$ENV
$(systemctl show stokr-lite -p Environment --value 2>/dev/null | tr ' ' '\n')"
CMD=$([ -n "$PID" ] && tr '\0' '\n' < /proc/$PID/cmdline 2>/dev/null)
get() { { echo "$ENV" | sed -n "s/^$1=//p"; echo "$CMD" | sed -n "s/^--spring\.datasource\.$2=//p"; } | head -1; }
URL=$(get SPRING_DATASOURCE_URL url); USER_=$(get SPRING_DATASOURCE_USERNAME username); PASS=$(get SPRING_DATASOURCE_PASSWORD password)
URL=${URL:-jdbc:postgresql://localhost:5432/stokr_lite}
HOSTPORT=$(echo "$URL" | sed -E 's#jdbc:postgresql://([^/]+)/.*#\1#'); DB=$(echo "$URL" | sed -E 's#.*/([^/?]+).*#\1#')
export PGHOST=${HOSTPORT%%:*} PGPORT=${HOSTPORT##*:} PGDATABASE=$DB PGUSER=${USER_:-stokr} PGPASSWORD=${PASS:-stokr_pass}
q() { psql -X -q -P pager=off -c "$1" 2>&1; }

# Kite Connect check: does Kite accept the API key the running app uses? (key masked)
KK=$(get ZERODHA_API_KEY zerodha_api_key); [ -z "$KK" ] && KK=$(echo "$ENV" | sed -n 's/^BROKER_ZERODHA_API_KEY=//p' | head -1)
if [ -n "$KK" ]; then
  R=$(curl -s -m 15 -o /tmp/kc.html -w '%{http_code}' "https://kite.zerodha.com/connect/login?v=3&api_key=$KK")
  if grep -q "Invalid .api_key" /tmp/kc.html 2>/dev/null; then V="REJECTED (Invalid api_key)"; else V="accepted (HTTP $R, login page served)"; fi
  echo "Kite API key ...${KK: -4} (len ${#KK}): $V"; rm -f /tmp/kc.html
else
  echo "Kite API key: NOT SET in the running app's environment"
fi
KLOG=$(systemctl cat stokr-lite 2>/dev/null | sed -n "s/^StandardOutput=append://p" | tail -1)
if [ -n "$KLOG" ] && [ -f "$KLOG" ]; then
  echo "Kite in today's log: $(grep "^$(date +%F)" "$KLOG" | grep -ciE 'No valid Zerodha access token|TokenException|token unavailable|Invalid .api_key') token/key errors; last Kite auth lines:"
  grep -iE "zerodha|kite" "$KLOG" | grep -iE "token|login|auth|api_key" | tail -5 | sed -E 's/(token|key|secret)[=:][^ ,]+/\1=***/Ig' | cut -c1-200
fi
echo "server time: $(date)   db now(): $(psql -X -tA -c 'select now()' 2>&1 | head -1)"
echo "datasource from: $([ -n "$URL$USER_$PASS" ] && echo 'running app' || echo 'defaults')"

# Exit reasons straight from today's service log (works even without DB access).
LOGFILE=$(systemctl cat stokr-lite 2>/dev/null | sed -n "s/^StandardOutput=append://p" | tail -1)
if [ -n "$LOGFILE" ] && [ -f "$LOGFILE" ]; then
  TODAY=$(date +%F)
  echo
  echo "=== Service log $TODAY: exit events by type ==="
  grep "^$TODAY" "$LOGFILE" | grep -oE "(STOP_LOSS|AUTO_EXIT|PER_POS_SL|PER_POS_TARGET|TRAILING_SL_HIT|TIME_EXIT|EOD_320_SQUAREOFF|AUTO_LOSS_REENTRY|AUTO_PROFIT_EXIT|TARGET_HIT|MAX_HOLD_[0-9]+D|EXPIRED)[: ]" | sort | uniq -c | sort -rn
  echo
  echo "=== Service log $TODAY: first 40 exit lines ==="
  grep "^$TODAY" "$LOGFILE" | grep -E "STOP_LOSS:|AUTO_EXIT:|PER_POS_SL:|PER_POS_TARGET:|TRAILING_SL_HIT:|TIME_EXIT:|squared off|AUTO_LOSS_REENTRY" | sed -E 's/^([0-9T:.-]+)[^ ]* .*(STOP_LOSS|AUTO_EXIT|PER_POS|TRAILING|TIME_EXIT|squared off|AUTO_LOSS)/\1 \2/' | cut -c1-220 | head -40
fi
echo
echo "=== F&O positions closed today: by strategy / exit reason ==="
q "select strategy_type, exit_reason, count(*) n,
          round(sum(current_pnl)) total_pnl, round(avg(current_pnl)) avg_pnl,
          round(min(current_pnl)) worst, round(max(current_pnl)) best,
          round(avg(lots),1) avg_lots,
          round(avg(extract(epoch from (exited_at - entered_at))/60)) avg_hold_min
     from live_positions
    where exited_at >= current_date
    group by 1,2 order by 1, n desc;"
echo
echo "=== F&O: 12 worst trades today (legs with entry/exit prices) ==="
q "select id, strategy_type, underlying, lots, lot_size, round(current_pnl) pnl, exit_reason,
          to_char(entered_at,'HH24:MI:SS') entry_t, to_char(exited_at,'HH24:MI:SS') exit_t,
          left(legs_json, 700) legs
     from live_positions where exited_at >= current_date
    order by current_pnl asc limit 12;"
echo
echo "=== F&O: entries per hour today (re-entry loops show as bursts) ==="
q "select to_char(entered_at,'HH24') hr, strategy_type, count(*) from live_positions
    where entered_at >= current_date group by 1,2 order by 1,2;"
echo
echo "=== Cash positions closed today: by strategy / exit reason ==="
q "select strategy_type, error_message exit_reason, side, count(*) n,
          round(sum(current_pnl)) total_pnl, round(avg(current_pnl)) avg_pnl,
          round(avg(extract(epoch from (exited_at - entered_at))/60)) avg_hold_min
     from cash_positions where exited_at >= current_date
    group by 1,2,3 order by 1, n desc;"
echo
echo "=== Cash: all trades today ==="
q "select id, symbol, strategy_type, side, quantity qty, entry_price, exit_price, target_price, stop_loss_price,
          round(current_pnl) pnl, error_message exit_reason,
          to_char(entered_at,'HH24:MI:SS') entry_t, to_char(exited_at,'HH24:MI:SS') exit_t
     from cash_positions where exited_at >= current_date order by exited_at limit 40;"

# ---------------- Previous trading day (why were there no trades?) ----------------
PREV=$(psql -X -tA -c "select (current_date - case extract(isodow from current_date) when 1 then 3 when 7 then 2 else 1 end)::date" 2>/dev/null | head -1)
echo
echo "################ Previous trading day: ${PREV:-unknown} ################"
echo "=== Service uptime / restarts ==="
systemctl show stokr-lite -p ActiveEnterTimestamp -p NRestarts 2>/dev/null
journalctl -u stokr-lite --since "${PREV} 00:00" --until "$(date +%F) 00:00" --no-pager 2>/dev/null | grep -E "Started|Stopped|Failed|Main process exited" | tail -10
echo
echo "=== Opportunities detected ${PREV} by strategy / status ==="
q "select strategy_type, status, count(*) n, round(max(edge_after_costs)) best_edge, round(avg(edge_after_costs)) avg_edge,
          to_char(min(scan_time),'HH24:MI') first, to_char(max(scan_time),'HH24:MI') last
     from option_arb_opportunities
    where scan_time >= date '${PREV}' and scan_time < date '${PREV}' + 1
    group by 1,2 order by 1, n desc;"
echo
echo "=== Positions entered ${PREV} ==="
q "select broker, strategy_type, status, exit_reason, count(*) n, round(sum(current_pnl)) pnl
     from live_positions where entered_at >= date '${PREV}' and entered_at < date '${PREV}' + 1
    group by 1,2,3,4 order by 1,2;"
echo
echo "=== F&O trades on ${PREV}, one row each (IST times as stored) ==="
q "select id, broker, strategy_type, underlying, strike, expiry_date, lots, status, exit_reason,
          to_char(entered_at,'HH24:MI:SS') entry_t, to_char(exited_at,'YYYY-MM-DD HH24:MI') exited,
          round(current_pnl) pnl, opportunity_id
     from live_positions where entered_at >= date '${PREV}' and entered_at < date '${PREV}' + 1
    order by entered_at;"
echo
echo "=== F&O entries per day, last 10 days (broker split) ==="
q "select entered_at::date d, broker, count(*) n, round(sum(current_pnl)) pnl
     from live_positions where entered_at >= current_date - 10 group by 1,2 order by 1 desc,2;"
echo
echo "=== History page APIs as the UI calls them (status / time / size; no data printed) ==="
PORT=$(echo "$ENV" | sed -n 's/^SERVER_PORT=//p' | head -1); PORT=${PORT:-8081}
for path in /api/option-arbitrage/paper-trades /api/option-arbitrage/cash-history; do
  curl -s -o /tmp/diag_api.json -m 60 -w "$path -> HTTP %{http_code}, %{time_total}s, %{size_download} bytes\n" "http://127.0.0.1:${PORT}${path}"
  [ -s /tmp/diag_api.json ] && python3 - "$PREV" <<'PY' 2>&1 | head -12
import json,sys,collections
prev=sys.argv[1]
try:
    d=json.load(open('/tmp/diag_api.json'))
except Exception as e:
    print('  not JSON:', open('/tmp/diag_api.json',errors='replace').read(300)); sys.exit()
rows=d if isinstance(d,list) else (d.get('positions') or d.get('trades') or [])
print('  rows:',len(rows),' keys:',list(d.keys())[:8] if isinstance(d,dict) else 'list')
c=collections.Counter((r.get('status'),str(r.get('enteredAt'))[:10]==prev) for r in rows)
print('  status/prev-day counts:',dict(c))
print('  strategies:',sorted({r.get('strategyType') for r in rows if r.get('strategyType')}))
PY
done
rm -f /tmp/diag_api.json
echo
echo "=== nginx: what browsers got from the history APIs today (no IPs) ==="
for f in /var/log/nginx/access.log /var/log/nginx/access.log.1; do
  [ -r "$f" ] && grep -E "option-arbitrage/(paper-trades|cash-history)" "$f" | awk '{print $7, $9, $10" bytes"}' | sed -E 's/\?.*? / /' | sort | uniq -c | sort -rn | head -10
done
grep -E "paper-trades" /var/log/nginx/error.log 2>/dev/null | tail -5 | sed -E 's/client: [0-9.]+/client: x/; s/server: [^,]+/server: x/'
if [ -n "$LOGFILE" ] && [ -f "$LOGFILE" ]; then
  echo
  echo "=== Last servlet exception in service log (class/line only) ==="
  tail -n 200000 "$LOGFILE" | grep -nE "threw exception|Request processing failed|Exception: " | tail -3 | cut -c1-300
  L=$(tail -n 200000 "$LOGFILE" | grep -nE "threw exception|Request processing failed" | tail -1 | cut -d: -f1)
  [ -n "$L" ] && tail -n 200000 "$LOGFILE" | sed -n "${L},$((L+40))p" | grep -E "Exception|Caused by|at com\.stokr" | head -15 | cut -c1-250
fi
echo
echo "################ Recent period since 2026-10-21 ################"
echo "=== F&O per day: broker / strategy / trades / P&L ==="
q "select entered_at::date d, broker, strategy_type, count(*) n,
          sum(case when current_pnl>0 then 1 else 0 end) wins, round(sum(current_pnl)) pnl
     from live_positions where entered_at >= date '2026-10-21' and status <> 'VOID'
    group by 1,2,3 order by 1,2,3;"
echo
echo "=== F&O since 21-Oct: by strategy / exit reason ==="
q "select broker, strategy_type, exit_reason, count(*) n, round(sum(current_pnl)) pnl, round(avg(current_pnl)) avg,
          round(min(current_pnl)) worst, round(avg(extract(epoch from (exited_at-entered_at))/60)) hold_m
     from live_positions where entered_at >= date '2026-10-21' and status in ('CLOSED','EXITED')
    group by 1,2,3 order by 1, 5;"
echo
echo "=== F&O: 15 worst trades since 21-Oct ==="
q "select id, broker, strategy_type, underlying, to_char(entered_at,'DD-Mon HH24:MI') ent, to_char(exited_at,'DD-Mon HH24:MI') ex,
          exit_reason, round(current_pnl) pnl, round(max_loss_amount) max_loss, hold_type
     from live_positions where entered_at >= date '2026-10-21' and status in ('CLOSED','EXITED')
    order by current_pnl asc nulls last limit 15;"
echo
echo "=== F&O: last trading day with any entry ==="
q "select max(entered_at) last_entry, max(exited_at) last_exit, count(*) filter (where status='OPEN') open_now from live_positions;"
echo
echo "=== Cash per day since 21-Oct ==="
q "select coalesce(exited_at, entered_at)::date d, broker, strategy_type, status, error_message reason, count(*) n, round(sum(current_pnl)) pnl
     from cash_positions where entered_at >= date '2026-10-21' or exited_at >= date '2026-10-21'
    group by 1,2,3,4,5 order by 1,2,3;"
echo
echo "=== Any NON-PAPER (live broker) activity since 21-Oct ==="
q "select 'fno' t, broker, status, count(*) from live_positions where entered_at >= date '2026-10-21' and coalesce(broker,'PAPER') <> 'PAPER' group by 1,2,3
   union all
   select 'cash', broker, status, count(*) from cash_positions where entered_at >= date '2026-10-21' and coalesce(broker,'PAPER') <> 'PAPER' group by 1,2,3;"
if [ -n "$LOGFILE" ] && [ -f "$LOGFILE" ]; then
  echo
  echo "=== Service log: market-data health per day (counts only, last 12 log days) ==="
  for D in $(grep -oE "^20[0-9]{2}-[0-9]{2}-[0-9]{2}" "$LOGFILE" | sort -u | tail -12); do
    c() { grep "^$D" "$LOGFILE" | grep -ciE "$1"; }
    echo "$D  invalid_api_key=$(c 'Invalid .?api_key|InputException')  token_err=$(c 'TokenException|No valid Zerodha access token|token unavailable')  yahoo_fallback=$(c 'Live fallback spot')  quote_fetch_fail=$(c 'Failed to fetch quotes|Failed batch fetch')  entries=$(c 'SMART_AUTO_ENTRY|Auto-executed PAPER|SNIPER.*ENTR')  exits=$(c 'PER_POS_SL:|TIME_EXIT:|AUTO_EXIT:|TRAILING_SL_HIT|EOD_320')"
  done
fi
echo
echo "=== Open positions right now ==="
q "select broker, strategy_type, count(*) n, min(expiry_date) nearest_expiry from live_positions where status='OPEN' group by 1,2 order by 1,2;"
echo
echo "=== Strategy / auto-exec settings (non-secret keys) ==="
q "select setting_key, left(setting_value, 160) val, to_char(updated_at,'YYYY-MM-DD HH24:MI') updated
     from option_arb_auto_exec_settings
    where setting_key !~* '(token|secret|pass|totp|api|key_|client|pin)'
    order by setting_key;"
if [ -n "$LOGFILE" ] && [ -f "$LOGFILE" ]; then
  echo
  echo "=== Service log ${PREV}: log lines per hour (gaps = app down / not scanning) ==="
  grep "^${PREV}" "$LOGFILE" | cut -c12-13 | sort | uniq -c
  echo
  echo "=== Service log ${PREV}: skip / reject reasons (top 30) ==="
  grep "^${PREV}" "$LOGFILE" | grep -oE "(PRE-EXEC REJECT|EXEC_REJECT|REJECTED_[A-Z]+|COOLDOWN_SKIP|Daily loss limit hit|Blocked by risk|Skipped [^:-]{0,60}|skipped [^:]{0,60}|rejected non-allowed symbol|needs ₹|margin check failed|broker setup failed|Not a trading day|holiday)" | sed -E 's/[0-9]{3,}/N/g' | sort | uniq -c | sort -rn | head -30
  echo
  echo "=== Service log ${PREV}: signal / entry / auto-exec samples (amounts masked) ==="
  grep "^${PREV}" "$LOGFILE" | grep -E "FIRING|SMART_AUTO_ENTRY|Auto-exec|SMART_AUTO scan error|closeExpired" \
    | grep -viE "margin|balance|client|token|password" \
    | sed -E 's/(₹|Rs\.?) ?-?[0-9][0-9,.]*/\1X/g' | cut -c1-200 | head -40
fi
REMOTE

# F&O concurrency / streak / capital report. Rows go to a runner-local temp file and only the
# aggregates computed by fno_capital_report.py are printed.
echo
echo "################ F&O capital report (all history) ################"
ROWS=$(mktemp)
ssh $SSH_OPTS "${DEPLOY_USER}@${DEPLOY_HOST}" 'bash -s' > "$ROWS" <<'REMOTE'
set -u
PID=$(systemctl show stokr-lite -p MainPID --value 2>/dev/null)
ENV=""
[ -n "$PID" ] && [ "$PID" != "0" ] && [ -r /proc/$PID/environ ] && ENV=$(tr '\0' '\n' < /proc/$PID/environ)
ENV="$ENV
$(systemctl show stokr-lite -p Environment --value 2>/dev/null | tr ' ' '\n')"
CMD=$([ -n "$PID" ] && tr '\0' '\n' < /proc/$PID/cmdline 2>/dev/null)
get() { { echo "$ENV" | sed -n "s/^$1=//p"; echo "$CMD" | sed -n "s/^--spring\.datasource\.$2=//p"; } | head -1; }
URL=$(get SPRING_DATASOURCE_URL url); USER_=$(get SPRING_DATASOURCE_USERNAME username); PASS=$(get SPRING_DATASOURCE_PASSWORD password)
URL=${URL:-jdbc:postgresql://localhost:5432/stokr_lite}
HOSTPORT=$(echo "$URL" | sed -E 's#jdbc:postgresql://([^/]+)/.*#\1#'); DB=$(echo "$URL" | sed -E 's#.*/([^/?]+).*#\1#')
export PGHOST=${HOSTPORT%%:*} PGPORT=${HOSTPORT##*:} PGDATABASE=$DB PGUSER=${USER_:-stokr} PGPASSWORD=${PASS:-stokr_pass}
psql -X -tA -c "select coalesce(json_agg(t),'[]') from (select strategy_type, underlying, lots, lot_size, status, broker,
  entered_at, exited_at, current_pnl, max_loss_amount, legs_json from live_positions
  where status in ('CLOSED','EXITED') and entered_at is not null) t"
REMOTE
python3 "$(dirname "$0")/fno_capital_report.py" < "$ROWS" || echo "report failed"
rm -f "$ROWS"

echo
echo "################ Box Spread / Bid Parity fill reality check ################"
ROWS=$(mktemp)
ssh $SSH_OPTS "${DEPLOY_USER}@${DEPLOY_HOST}" 'bash -s' > "$ROWS" <<'REMOTE'
set -u
PID=$(systemctl show stokr-lite -p MainPID --value 2>/dev/null)
ENV=""
[ -n "$PID" ] && [ "$PID" != "0" ] && [ -r /proc/$PID/environ ] && ENV=$(tr '\0' '\n' < /proc/$PID/environ)
ENV="$ENV
$(systemctl show stokr-lite -p Environment --value 2>/dev/null | tr ' ' '\n')"
CMD=$([ -n "$PID" ] && tr '\0' '\n' < /proc/$PID/cmdline 2>/dev/null)
get() { { echo "$ENV" | sed -n "s/^$1=//p"; echo "$CMD" | sed -n "s/^--spring\.datasource\.$2=//p"; } | head -1; }
URL=$(get SPRING_DATASOURCE_URL url); USER_=$(get SPRING_DATASOURCE_USERNAME username); PASS=$(get SPRING_DATASOURCE_PASSWORD password)
URL=${URL:-jdbc:postgresql://localhost:5432/stokr_lite}
HOSTPORT=$(echo "$URL" | sed -E 's#jdbc:postgresql://([^/]+)/.*#\1#'); DB=$(echo "$URL" | sed -E 's#.*/([^/?]+).*#\1#')
export PGHOST=${HOSTPORT%%:*} PGPORT=${HOSTPORT##*:} PGDATABASE=$DB PGUSER=${USER_:-stokr} PGPASSWORD=${PASS:-stokr_pass}
psql -X -tA -c "select coalesce(json_agg(t order by t.id),'[]') from (select id, strategy_type, underlying, strike, action, expiry_date,
  lots, lot_size, entered_at, exited_at, current_pnl, exit_reason, legs_json,
  ce_entry_price, pe_entry_price, fut_entry_price, ce_exit_price, pe_exit_price, fut_exit_price
  from live_positions where status in ('CLOSED','EXITED') and (strategy_type like 'BOX%' or strategy_type like 'BID_PARITY%')) t"
REMOTE
python3 "$(dirname "$0")/arb_reality_check.py" < "$ROWS" || echo "check failed"
rm -f "$ROWS"
