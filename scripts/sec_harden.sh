#!/bin/bash
# sec_harden.sh (mode secharden, root on the server). Reversible hardening; prints no secrets/IPs.
#  a) firewall: drop public "allow" rules for ports the public must not reach directly (the app on 8081 is served
#     through nginx on 443 via 127.0.0.1:8081) or where nothing listens. Keeps 22, 80, 443.
#  b) cron: comment out legacy jobs that call API endpoints removed from the app (they only fail / fail logins).
set -uo pipefail
echo "== a. firewall"
before=$(ufw status | grep -c ALLOW)
for p in 8081/tcp 8080/tcp 8083/tcp 8082/tcp 5433/tcp 5050/tcp 5051/tcp 2222/tcp; do
  ufw --force delete allow "$p" >/dev/null 2>&1 && echo "   removed public allow for $p" || echo "   no rule for $p"
done
echo "   ALLOW rules: $before -> $(ufw status | grep -c ALLOW)"
ufw status | grep ALLOW | grep -v Fail2Ban | sed -E 's/[0-9]+\.[0-9]+\.[0-9]+\.[0-9]+/IP/g; s/^/     /'
echo "   site through nginx: https://stokr.in -> HTTP $(curl -s -o /dev/null -w '%{http_code}' --max-time 10 --resolve stokr.in:443:127.0.0.1 https://stokr.in/)"
echo "   app API through nginx: HTTP $(curl -s -o /dev/null -w '%{http_code}' --max-time 10 --resolve stokr.in:443:127.0.0.1 https://stokr.in/api/zerodha/status) (401/403 = up, login required)"
echo "   note: 8082 is published by Docker (static frontend container), which bypasses ufw; left as is"
echo "== b. legacy cron jobs"
crontab -l > /root/crontab.bak-$(date +%Y%m%d%H%M%S)
crontab -l | sed -E '/^[^#].*(paper_scan\.sh|prod_ops\.sh|validate-trace\.py)/ s/^/# disabled 2026-12-17 (calls API endpoints removed from the app): /' | crontab -
crontab -l | grep -E "paper_scan|prod_ops|validate-trace|exit_monitor|backup-db|watchdog" | sed -E 's/(PASSWORD|SECRET|TOKEN)[^ ]*/\1=<hidden>/Ig' | cut -c1-120 | sed 's/^/   /'
echo done
