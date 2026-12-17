#!/bin/bash
# sec_fix.sh (mode secfix, runs on the server as root). Actions logs are public: prints no secrets, IPs or IDs.
#  1. removes the SSH key that was committed to the public repo from every authorized_keys (backup kept)
#  2. describes (does not stop) the processes listening publicly on 8081/8082/8090 and the cron jobs
set -uo pipefail
LEAKED_FP="SHA256:3HeDoGSEg155GYUeuGM/WobbjIcYv9JeiahbHEzQQgU"
echo "== 1. leaked SSH key"
for f in /root/.ssh/authorized_keys /home/*/.ssh/authorized_keys; do
  [ -f "$f" ] || continue
  tmp=$(mktemp); removed=0; kept=0
  while IFS= read -r line || [ -n "$line" ]; do
    fp=$(printf '%s\n' "$line" | ssh-keygen -lf - 2>/dev/null | awk '{print $2}')
    if [ "$fp" = "$LEAKED_FP" ]; then removed=$((removed+1)); else printf '%s\n' "$line" >> "$tmp"; kept=$((kept+1)); fi
  done < "$f"
  if [ "$removed" -gt 0 ]; then
    cp -p "$f" "$f.bak-$(date +%Y%m%d%H%M%S)"
    cat "$tmp" > "$f"; chmod 600 "$f"
  fi
  rm -f "$tmp"
  echo "   $f: removed $removed line(s) with the leaked key, kept $kept"
done
left=$(for f in /root/.ssh/authorized_keys /home/*/.ssh/authorized_keys; do [ -f $f ] && ssh-keygen -lf $f; done 2>/dev/null | grep -c "$LEAKED_FP")
echo "   leaked key still authorised anywhere: $left"
# a backup still holds it; keep backups root-only
chmod 600 /root/.ssh/authorized_keys.bak-* 2>/dev/null || true

echo "== 2. public listeners (not changed)"
for port in 8081 8082 8090; do
  pid=$(ss -ltnpH "sport = :$port" | grep -o 'pid=[0-9]*' | head -1 | cut -d= -f2)
  [ -n "$pid" ] || { echo "   port $port: nothing"; continue; }
  unit=$(ps -o unit= -p "$pid" 2>/dev/null | head -1)
  cmd=$(tr '\0' ' ' < /proc/$pid/cmdline | sed -E 's/(password|secret|token|key)[=:][^ ]*/\1=<hidden>/Ig' | cut -c1-160)
  started=$(ps -o lstart= -p "$pid")
  echo "   port $port: pid unit=${unit:-?} started=$started"
  echo "      cmd: $cmd"
done
if command -v docker >/dev/null; then
  echo "   docker containers:"
  docker ps --format '      {{.Names}}  image={{.Image}}  ports={{.Ports}}  up={{.RunningFor}}' 2>/dev/null | sed -E 's/[0-9]+\.[0-9]+\.[0-9]+\.[0-9]+/IP/g'
fi
for port in 8081 8082; do
  code=$(curl -s -o /dev/null -w '%{http_code}' --max-time 5 "http://127.0.0.1:$port/" || true)
  echo "   http://127.0.0.1:$port/ -> HTTP $code"
done
echo "== 3. cron jobs (commands shortened, secrets hidden)"
{ crontab -l 2>/dev/null; cat /etc/crontab /etc/cron.d/* 2>/dev/null; } | grep -vE '^\s*(#|$|SHELL|PATH|MAILTO)' \
  | sed -E 's/(PASSWORD|SECRET|TOTP|TOKEN|KEY)[^ ]*/\1=<hidden>/Ig' | cut -c1-150 | sed 's/^/   /'
echo "== 4. systemd services that are running"
systemctl list-units --type=service --state=running --no-pager --no-legend 2>/dev/null | awk '{print "   "$1}' | grep -vE 'systemd-|dbus|getty|cron|rsyslog|ssh|polkit|unattended|networkd|resolved|udev|user@|serial|multipathd|irqbalance|ModemManager|snapd|packagekit|chrony|qemu'
echo done
echo "== 5. can any cron script place broker orders? (read-only grep)"
for f in /opt/stokr/scripts/exit_monitor.py /opt/stokr/scripts/paper_scan.sh /opt/stokr/scripts/prod_ops.sh /opt/stokr/scripts/validate-trace.py; do
  [ -f "$f" ] || { echo "   $f: missing (cron job fails harmlessly)"; continue; }
  n=$(grep -cE "kite.trade/orders|/orders/(regular|amo|co)|place_?order|placeOrder|orders\.place|/api/.*(order|execute|live)" "$f")
  urls=$(grep -oE "https?://[a-zA-Z0-9.:/_-]+|/api/[a-zA-Z0-9/_-]+" "$f" | sed -E 's/[0-9]+\.[0-9]+\.[0-9]+\.[0-9]+/IP/' | sort -u | head -8 | tr '\n' ' ')
  echo "   $f: $(wc -l < "$f") lines, modified $(date -r "$f" +%F), order-like calls: $n"
  echo "      calls: ${urls:-none}"
done
for f in /var/log/stokr-exit-monitor.cron.log /var/log/stokr-paper-scan.log /var/log/stokr/ops.log /var/log/stokr-validation.log; do
  [ -f "$f" ] && echo "   $f: last line: $(tail -1 "$f" | sed -E 's/[0-9]+\.[0-9]+\.[0-9]+\.[0-9]+/IP/g; s/(token|secret|password|key)[=: ][^ ]*/\1=<hidden>/Ig' | cut -c1-140)"
done
echo "== 6. nginx upstreams"
grep -rhoE "proxy_pass\s+[^;]+" /etc/nginx/sites-enabled/ /etc/nginx/conf.d/ 2>/dev/null | sort | uniq -c | sed 's/^/   /'
grep -rhoE "server_name\s+[^;]+" /etc/nginx/sites-enabled/ 2>/dev/null | sort -u | sed 's/^/   /'
