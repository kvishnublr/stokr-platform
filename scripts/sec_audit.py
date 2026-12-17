#!/usr/bin/env python3
"""Read-only security audit, run on the server (mode secaudit).

Actions logs on this repo are PUBLIC: this script prints only yes/no answers, counts and masked
addresses. It never prints a secret, token, password, client ID, e-mail or full IP address.

Checks:
  1. Are any credentials that appear in public git history still in use? (compared by SHA-256)
  2. SSH: leaked key still authorised? password login / root login settings, recent logins.
  3. Network exposure: which ports listen on public addresses (Postgres must not).
  4. Postgres auth rules and superuser roles.
  5. Orders: any order on the Zerodha account today (Kite only returns today's), any order
     endpoint called from the app log, the app's own order code paths.
"""
import hashlib, json, os, re, subprocess, sys, urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
LEAK = json.load(open(os.path.join(HERE, "sec_leaked.json")))
LEAKED = set(LEAK["sha256_20"])
ENV = {}
for line in os.environ.get("SVC_ENV", "").splitlines():
    if "=" in line:
        k, v = line.split("=", 1)
        ENV.setdefault(k.strip(), v.strip().strip("'\""))


def sh(cmd):
    p = subprocess.run(cmd, shell=True, capture_output=True, text=True)
    return p.stdout


def psql(sql):
    return sh("psql -X -At -F '|' -c " + json.dumps(sql) + " 2>/dev/null").strip()


def leaked(v):
    return bool(v) and hashlib.sha256(v.encode()).hexdigest()[:20] in LEAKED


def mask_ip(ip):
    if ":" in ip and ip.count(":") > 1:
        return ip.split(":")[0] + ":…"
    p = ip.split(".")
    return ".".join(p[:1] + ["x", "x", "x"]) if len(p) == 4 else "?"


def yn(b):
    return "YES" if b else "no"


print("== 1. credentials from public git history still in use?")
for k in ["ZERODHA_API_SECRET", "JWT_SECRET", "SPRING_DATASOURCE_PASSWORD"]:
    v = ENV.get(k, "")
    print(f"   {k:28s} set={yn(bool(v))}  LEAKED-AND-STILL-IN-USE={yn(leaked(v))}")
rows = psql("select coalesce(zerodha_password,''), coalesce(zerodha_totp_secret,''), "
            "access_token is not null, coalesce(auto_reconnect,false) from broker_accounts")
for i, r in enumerate(rows.splitlines()):
    pw, totp, tok, auto = (r.split("|") + ["", "", "", ""])[:4]
    print(f"   broker_accounts row {i+1}: zerodha_password set={yn(bool(pw))} LEAKED={yn(leaked(pw))}; "
          f"totp_secret set={yn(bool(totp))} LEAKED={yn(leaked(totp))}; auto_login={auto}")
key = ENV.get("ZERODHA_API_KEY", "")
print(f"   ZERODHA_API_KEY set={yn(bool(key))} (an API key is an identifier, not a secret)")
# other files on disk that may hold the old values
for f in ["/opt/stokr/stokr-platform/stokr-lite/.env", "/opt/stokr/stokr-platform/.env", "/root/.pgpass"]:
    if os.path.exists(f):
        vals = [l.split("=", 1)[1].strip().strip("'\"") for l in open(f, errors="ignore") if "=" in l]
        vals += [l.strip().split(":")[-1] for l in open(f, errors="ignore") if l.count(":") >= 4]
        print(f"   file {f}: exists, holds a leaked value={yn(any(leaked(v) for v in vals))}")

print("\n== 2. SSH")
fps = sh("for f in /root/.ssh/authorized_keys /home/*/.ssh/authorized_keys; do [ -f $f ] && ssh-keygen -lf $f; done 2>/dev/null")
fpl = [l.split()[1] for l in fps.splitlines() if len(l.split()) > 1]
print(f"   authorised keys: {len(fpl)}; leaked key (git history) authorised={yn(any(f in LEAK['ssh_fingerprints'] for f in fpl))}")
for l in fps.splitlines():
    p = l.split()
    if len(p) >= 2:
        kind = p[-1] if p[-1].startswith("(") else ""
        print(f"     {p[1][:16]}…  {kind}")
cfg = sh("sshd -T 2>/dev/null")
for k in ["passwordauthentication", "permitrootlogin", "pubkeyauthentication", "kbdinteractiveauthentication", "port"]:
    m = re.search(rf"^{k} (\S+)", cfg, re.M)
    print(f"   sshd {k} = {m.group(1) if m else '?'}")
acc = sh("journalctl -u ssh -u sshd --since '-30 days' --no-pager 2>/dev/null | grep -E 'Accepted (password|publickey|keyboard)'")
by = {}
for l in acc.splitlines():
    m = re.search(r"Accepted (\S+) for (\S+) from (\S+)", l)
    if m:
        kk = (m.group(1), m.group(2), mask_ip(m.group(3)))
        by[kk] = by.get(kk, 0) + 1
print(f"   successful SSH logins, last 30 days: {sum(by.values())}")
for (meth, user, ip), n in sorted(by.items(), key=lambda x: -x[1])[:15]:
    print(f"     {n:5d}  {meth:10s} user={user if user in ('root','postgres','stokr') else 'other'}  from {ip}")
bykey = {}
for l in sh("journalctl -u ssh -u sshd --since '-30 days' --no-pager 2>/dev/null | grep -E 'Accepted publickey'").splitlines():
    m = re.search(r"from (\S+) .*(SHA256:\S+)", l)
    if m:
        kk = (m.group(2)[:16], mask_ip(m.group(1)))
        bykey[kk] = bykey.get(kk, 0) + 1
leak16 = {f[:16] for f in LEAK["ssh_fingerprints"]}
print("   logins by key (30 days):")
for (fp, ip), n in sorted(bykey.items()):
    print(f"     {fp}…  {'LEAKED ' if fp in leak16 else ''}{n:5d} from {ip}")
last = sh("journalctl -u ssh -u sshd --no-pager 2>/dev/null | grep -E 'Accepted publickey' | grep -F '%s' | tail -1" % LEAK["ssh_fingerprints"][0])
print("   leaked key last used: " + (" ".join(last.split()[:3]) if last.strip() else "never in the journal"))
me = os.environ.get("SSH_CONNECTION", "").split()
mine = sh("journalctl -u ssh -u sshd --since '-10 min' --no-pager 2>/dev/null | grep 'Accepted publickey' | tail -1")
m = re.search(r"(SHA256:\S+)", mine)
print(f"   this audit session's key: {m.group(1)[:16] + '…' if m else '?'}  (leaked={yn(bool(m) and m.group(1) in LEAK['ssh_fingerprints'])})")
fails = sh("journalctl -u ssh -u sshd --since '-1 day' --no-pager 2>/dev/null | grep -cE 'Failed|Invalid user'").strip()
print(f"   failed SSH attempts, last 24 h: {fails or 0}")
print("   fail2ban: " + (sh("systemctl is-active fail2ban 2>/dev/null").strip() or "not installed"))

print("\n== 3. listening ports on non-loopback addresses")
for l in sh("ss -ltnH").splitlines():
    p = l.split()
    if len(p) >= 4:
        addr = p[3]
        host, port = addr.rsplit(":", 1)
        if host.strip("[]") in ("127.0.0.1", "::1", "127.0.0.53", "127.0.0.54"):
            continue
        print(f"   port {port:6s} on {'ALL interfaces' if host.strip('[]') in ('0.0.0.0', '*', '::') else 'a specific address'}")
fw = sh("ufw status 2>/dev/null | head -1").strip()
print(f"   ufw: {fw or 'not installed'}")
ipt = sh("iptables -S INPUT 2>/dev/null | head -1").strip()
print(f"   iptables INPUT policy: {ipt or '?'}")
for l in sh("ufw status 2>/dev/null").splitlines()[3:]:
    if l.strip():
        print("     ufw " + re.sub(r"\d+\.\d+\.\d+\.\d+", "IP", l.strip())[:90])
for port in ("8081", "8082", "8090", "25"):
    who = sh(f"ss -ltnpH 'sport = :{port}' | grep -o 'users:((\\\"[^\\\"]*' | head -1").strip()
    print(f"     port {port}: process {who.replace('users:((', '').strip(chr(34)) or '?'}")
print(f"   iptables rules mentioning 5432: {sh('iptables -S 2>/dev/null | grep -c 5432').strip() or 0}")

print("\n== 4. Postgres")
print(f"   listen_addresses = {psql('show listen_addresses') or '?'}")
print(f"   password_encryption = {psql('show password_encryption') or '?'}")
hba = psql("select type, coalesce(array_to_string(database,','),''), coalesce(array_to_string(user_name,','),''), "
           "coalesce(address,''), auth_method from pg_hba_file_rules where error is null")
for r in hba.splitlines():
    t, db, u, a, m = (r.split("|") + [""] * 5)[:5]
    wide = a in ("0.0.0.0", "::", "all", "0.0.0.0/0", "::/0") or (a and not a.startswith(("127.", "::1")))
    print(f"   hba {t:8s} db={db:10s} user={u:10s} addr={'ANY/REMOTE' if wide else (a or 'local socket')} auth={m}")
print("   superuser roles: " + (psql("select count(*) from pg_roles where rolsuper") or "?")
      + "; app role is superuser: " + (psql("select rolsuper from pg_roles where rolname=current_user") or "?"))

print("\n== 5. orders")
api_key = ENV.get("ZERODHA_API_KEY", "")
tok = psql("select access_token from broker_accounts where access_token is not null order by updated_at desc limit 1")
if api_key and tok:
    for ep in ["orders", "trades"]:
        try:
            req = urllib.request.Request("https://api.kite.trade/" + ep,
                                         headers={"X-Kite-Version": "3", "Authorization": f"token {api_key}:{tok}"})
            d = json.load(urllib.request.urlopen(req, timeout=20)).get("data", [])
            agg = {}
            for o in d:
                kk = (o.get("transaction_type"), o.get("product"), o.get("status", "TRADE"), o.get("exchange"))
                agg[kk] = agg.get(kk, 0) + 1
            print(f"   Kite /{ep} today: {len(d)}" + ("" if not agg else "  " + "; ".join(f"{n}x {' '.join(map(str, k))}" for k, n in agg.items())))
        except Exception as e:
            print(f"   Kite /{ep}: could not read ({type(e).__name__}; the token may have expired)")
else:
    print("   Kite: no session token stored, cannot list today's orders")
log = ""
m = re.search(r"StandardOutput=append:(\S+)", sh("systemctl cat stokr-lite 2>/dev/null"))
if m and os.path.exists(m.group(1)):
    log = m.group(1)
if log:
    n = sh(f"grep -cE 'api.kite.trade/orders|/orders/(regular|amo|co|iceberg)|place_?order' {log}").strip()
    print(f"   app log ({os.path.getsize(log)//1024} KB): lines calling a Kite order endpoint = {n or 0}")
jar = sh("ls -t /opt/stokr/stokr-platform/stokr-lite/backend/target/*.jar 2>/dev/null | head -1").strip()
if jar:
    n = sh(f"unzip -p {jar} 'BOOT-INF/classes/**/*.class' 2>/dev/null | grep -ac 'kite.trade/orders'").strip()
    print(f"   deployed jar: classes containing 'kite.trade/orders' = {n or 0} (the margin calculator uses /margins/orders, not this)")
nginx = sh("ls /var/log/nginx/access.log* 2>/dev/null | head -3").split()
if nginx:
    cnt = {}
    for f in nginx:
        cat = "zcat" if f.endswith(".gz") else "cat"
        for l in sh(f"{cat} {f} | grep -E '\"(POST|PUT|DELETE) /api/(admin|core|zerodha)'").splitlines():
            mm = re.match(r"(\S+) .*\"(POST|PUT|DELETE) (\S+)[^\"]*\" (\d{3})", l)
            if mm:
                ip, meth, path, code = mm.groups()
                path = re.sub(r"\d+", "N", path.split("?")[0])
                kk = (mask_ip(ip), meth, path, code)
                cnt[kk] = cnt.get(kk, 0) + 1
    print(f"   nginx: state-changing admin/core/zerodha API calls in recent logs: {sum(cnt.values())}")
    for (ip, meth, path, code), n in sorted(cnt.items(), key=lambda x: -x[1])[:25]:
        print(f"     {n:5d} {meth:6s} {path[:60]:60s} {code} from {ip}")
print("\ndone")
