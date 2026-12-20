#!/usr/bin/env python3
"""Ops check (read-only): are the scheduled jobs and recorders actually running, what are the switches set to, is MCX
reachable, and is an official 2027 holiday list available? Runs ON the server. Prints no secrets or account data
(Actions logs on this repo are public): settings whose names look secret are hidden, emails and long numbers masked.
"""
import csv, datetime as dt, io, json, os, re, subprocess, sys, urllib.request, urllib.error

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
API = "http://localhost:8081"
SECRETISH = re.compile(r"(TOKEN|SECRET|PASS|KEY|TOTP|PIN|SESSION|AUTH|CRED|JWT|PRIVATE|EMAIL|USER|CLIENT|ACCOUNT|ID$|NAME|PHONE|PAN)", re.I)


def mask(s):
    s = re.sub(r"[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+", "<email>", str(s))
    return re.sub(r"\b[A-Za-z0-9]{24,}\b", "<id>", s)


def rows(sql):
    out = subprocess.run(["psql", "-X", "-At", "-c", f"COPY ({sql}) TO STDOUT WITH CSV"], capture_output=True, text=True)
    if out.returncode != 0:
        raise RuntimeError(out.stderr.strip()[:300])
    return list(csv.reader(io.StringIO(out.stdout)))


def section(t):
    print("\n" + "=" * 100 + "\n" + t + "\n" + "=" * 100, flush=True)


def safe(fn):
    try:
        fn()
    except Exception as e:
        print("  FAILED:", mask(e))


# ------------------------------------------------------------------------------------------------ 1
def freshness():
    section("1. RECORDERS AND JOBS: last write and rows per day (last 6 days). Expected per trading day in brackets.")
    checks = [
        ("NIFTY minute bars (history loader)", "market_bars", "ts", "symbol='NIFTY_50' and timeframe='minute'", "375"),
        ("option quote snapshots", "option_quote_snapshots", "ts", "true", "~375 distinct minutes"),
        ("session-asymmetry quotes", "session_quotes", "ts", "true", "~375 distinct minutes, from 18 Dec"),
        ("session-asymmetry margins", "session_margins", "ts", "true", "2 times x 4 structures"),
        ("session-asymmetry ledger", "session_ledger", "day", "true", "rows per evaluated day"),
        ("ETF quotes", "etf_quotes", "ts", "true", "~375 minutes x 17, from 18 Dec"),
        ("ETF permission checks", "etf_checks", "day", "true", "32"),
        ("ETF NAV (AMFI)", "etf_nav", "nav_date", "true", "~640 per business day"),
        ("ETF gap events", "etf_gap_events", "day", "true", "signals, from day 2"),
        ("post-drop bars", "postdrop_bars", "day", "true", "~219"),
        ("post-drop eligibility", "postdrop_universe", "day", "true", "~219"),
        ("expiry book positions (record-only)", "expiry_positions", "entered_at", "true", "expiry days"),
        ("mispricing gap minutes", "mispricing_gap_minutes", "minute", "true", "~375"),
        ("mispricing events", "mispricing_events", "first_at", "true", "varies"),
        ("cash-futures arb scan", "arb_scan_log", "at", "true", "every 5 min"),
        ("condor decisions", "condor_decisions", "day", "true", "1 per trading day while enabled"),
    ]
    for name, table, col, where, expect in checks:
        try:
            last = rows(f"select max({col}) from {table} where {where}")[0][0]
            per = rows(f"select {col}::date, count(*) from {table} where {where} and {col} >= current_date - 6 group by 1 order by 1")
            print(f"  {name:<38} last {last or '-':<26} | " + ", ".join(f"{d[5:]}:{n}" for d, n in per) + f"   [{expect}]")
        except Exception as e:
            print(f"  {name:<38} unavailable ({mask(e)[:120]})")
    print("\n  research_health (our recorders), last 3 days:")
    for r in rows("select recorder, ts::date, count(*), count(*) filter (where not ok), max(ms), sum(missing), "
                  "max(error) filter (where not ok) from research_health where ts >= current_date - 3 group by 1,2 order by 2,1"):
        print(f"    {r[0]:<12} {r[1]} runs {r[2]:>4} failed {r[3]:>3} max ms {r[4]:>6} missing {r[5]:>4} {mask(r[6] or '')[:140]}")


# ------------------------------------------------------------------------------------------------ 2
def switches():
    section("2. SWITCHES: core settings (secret-looking keys hidden) and service flags")
    for k, en, v, at in rows("select setting_key, enabled, coalesce(value,''), updated_at from core_settings order by 1"):
        val = "<hidden>" if SECRETISH.search(k) else mask(v)[:300]
        print(f"  {k:<40} enabled={en:<5} updated {at[:16]} value={val}")
    env = os.environ.get("SVC_ENV", "")
    flags = sorted({l for l in env.splitlines() if "=" in l and re.search(r"(ENABLED|PAUSE|HOLIDAY|MODE|LIVE|PAPER|RELOOK|BOOK)", l.split("=")[0], re.I)})
    print("  service environment flags:")
    for l in flags:
        k, v = l.split("=", 1)
        print(f"    {k}={'<hidden>' if SECRETISH.search(k) else mask(v)[:200]}")
    if not flags:
        print("    (none set: code defaults apply)")


# ------------------------------------------------------------------------------------------------ 3
def logs():
    section("3. APPLICATION LOG, last 24 h: warnings/errors by source (messages masked)")
    out = subprocess.run(["journalctl", "-u", "stokr-lite", "--since", "24 hours ago", "--no-pager", "-o", "cat"],
                         capture_output=True, text=True).stdout
    counts, sample = {}, {}
    for line in out.splitlines():
        m = re.search(r"\b(WARN|ERROR)\b.*?\]\s+([\w.$]+)\s*:\s*(.*)", line)
        if not m:
            continue
        key = (m.group(1), m.group(2).split(".")[-1])
        counts[key] = counts.get(key, 0) + 1
        sample.setdefault(key, mask(m.group(3))[:160])
    if not counts:
        f = subprocess.run("systemctl cat stokr-lite 2>/dev/null | sed -n 's/^StandardOutput=append://p' | head -1",
                           shell=True, capture_output=True, text=True).stdout.strip()
        if f:
            print(f"  journal has no app output; reading the most recent log file instead: {f.split('/')[-1]}")
            out = subprocess.run(["tail", "-n", "200000", f], capture_output=True, text=True).stdout
            cutoff = (dt.datetime.now() - dt.timedelta(hours=24)).strftime("%Y-%m-%d %H:%M")
            for line in out.splitlines():
                if line[:16] < cutoff and line[:2] == "20":
                    continue
                m = re.search(r"\b(WARN|ERROR)\b.*?\]\s+([\w.$]+)\s*:\s*(.*)", line)
                if not m:
                    continue
                key = (m.group(1), m.group(2).split(".")[-1])
                counts[key] = counts.get(key, 0) + 1
                sample.setdefault(key, mask(m.group(3))[:160])
    for (lvl, src), n in sorted(counts.items(), key=lambda x: -x[1])[:25]:
        print(f"  {lvl:<5} {src:<32} x{n:<5} e.g. {sample[(lvl, src)]}")
    if not counts:
        print(f"  no WARN/ERROR lines in the journal ({len(out.splitlines())} journal lines in 24 h)")
        print("  " + subprocess.run(["systemctl", "show", "stokr-lite", "-p", "StandardOutput", "-p", "StandardError", "-p", "ActiveEnterTimestamp"],
                                    capture_output=True, text=True).stdout.replace("\n", " | "))
        found = subprocess.run("ls -la --time-style=+%F_%T /var/log/stokr* /opt/stokr*/logs /opt/stokr*/*.log /root/stokr*/logs 2>/dev/null | head -20",
                               shell=True, capture_output=True, text=True).stdout
        print("  log files: " + (found.strip().replace("\n", " | ") or "none found in the usual places"))
    starts = [l for l in out.splitlines() if "Started StokrLiteApplication" in l]
    print(f"  application starts in 24 h: {len(starts)}")


# ------------------------------------------------------------------------------------------------ 4
def token():
    import base64, hashlib, hmac, time
    b64 = lambda b: base64.urlsafe_b64encode(b).rstrip(b"=").decode()
    now = int(time.time())
    body = {"sub": os.environ["ADMIN_EMAIL"], "userId": int(os.environ["ADMIN_ID"]), "role": "ADMIN", "typ": "access",
            "iat": now, "exp": now + 3600}
    msg = b64(json.dumps({"alg": "HS256", "typ": "JWT"}).encode()) + "." + b64(json.dumps(body).encode())
    return msg + "." + b64(hmac.new(os.environ["JWT_SECRET"].encode(), msg.encode(), hashlib.sha256).digest())


def api(path, method="GET", data=None):
    req = urllib.request.Request(API + path, method=method, data=None if data is None else json.dumps(data).encode(),
                                 headers={"Authorization": "Bearer " + token(), "Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=120) as r:
        return json.loads(r.read() or b"null")


def mcx():
    section("4. MCX through our Zerodha connection (read-only: profile exchanges, instrument list, quotes)")
    d = api("/api/admin/research/mcx-check")
    for k, v in (d or {}).items():
        if isinstance(v, list):
            print(f"  {k}:")
            for x in v:
                print("     " + mask(json.dumps(x, default=str))[:300])
        else:
            print(f"  {k}: {mask(json.dumps(v, default=str))[:300]}")


def zerodha_status():
    section("5. ZERODHA STATUS AND CALENDAR WARNING")
    for p in ("/api/zerodha/status",):
        try:
            d = api(p)
            keep = {k: (d or {}).get(k) for k in ("connected", "calendarWarning", "autoLoginReady", "lastAutoLogin")}
            print("  " + mask(json.dumps(keep, default=str))[:1500])
        except Exception as e:
            print("  ", p, "unavailable", mask(e)[:200])


# ------------------------------------------------------------------------------------------------ 6
def holidays():
    section("6. 2027 HOLIDAY LIST FROM OFFICIAL SOURCES (one plain request each; no cookies or anti-bot workarounds)")
    srcs = [("NSE holiday API", "https://www.nseindia.com/api/holiday-master?type=trading"),
            ("NSE holidays page", "https://www.nseindia.com/resources/exchange-communication-holidays"),
            ("BSE holidays page", "https://www.bseindia.com/static/markets/marketinfo/listholi.aspx")]
    for name, url in srcs:
        try:
            req = urllib.request.Request(url, headers={"User-Agent": "stokr-research/1.0", "Accept": "*/*"})
            with urllib.request.urlopen(req, timeout=30) as r:
                body = r.read().decode("utf-8", "replace")
            dates = sorted(set(re.findall(r"\b\d{1,2}[- ](?:Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Oct|Nov|Dec)[a-z]*[- ,]+2027\b", body)))
            n26 = len(set(re.findall(r"\b\d{1,2}[- ](?:Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Oct|Nov|Dec)[a-z]*[- ,]+2026\b", body)))
            print(f"  {name}: HTTP 200, {len(body)} chars, 2027 dates found: {len(dates)} (2026 dates found: {n26}, to show the source is readable)")
            for d in dates[:40]:
                i = body.find(d)
                ctx = re.sub(r"\s+", " ", re.sub(r"<[^>]+>", " ", body[max(0, i - 160):i + 40]))
                print(f"     {d:<20} | {ctx[-120:]}")
            if name.startswith("NSE holiday API"):
                try:
                    j = json.loads(body)
                    for seg, lst in j.items():
                        ys = [x for x in lst if "2027" in str(x.get("tradingDate", ""))]
                        if ys:
                            print(f"     {seg}: " + "; ".join(f"{x.get('tradingDate')} {x.get('description')}" for x in ys))
                except Exception:
                    pass
        except urllib.error.HTTPError as e:
            print(f"  {name}: HTTP {e.code} (refused; not worked around)")
        except Exception as e:
            print(f"  {name}: {mask(e)[:160]}")


def pause_condor():
    section("PAUSE RANGE_EXPIRY_CONDOR (owner's instruction 17 Dec 2026: keep paused until evidence supports reconsidering)")
    st = api("/api/core/settings")
    print(f"  engine mode: {st.get('mode')}")
    cur = next((x for x in st.get("strategies") or [] if x.get("strategyId") == "RANGE_EXPIRY_CONDOR"), None)
    if not cur:
        print("  RANGE_EXPIRY_CONDOR not found; nothing changed")
        return
    print(f"  before: enabled={cur.get('enabled')} params={cur.get('params')}")
    params = dict(cur.get("params") or {})
    params["pausedUntil"] = "2099-12-31"
    after = api("/api/admin/core/strategies/RANGE_EXPIRY_CONDOR", "PUT", {"enabled": bool(cur.get("enabled")), "params": params})
    print(f"  after:  enabled={after.get('enabled')} params={after.get('params')}")
    try:
        pos = api("/api/core/positions")
        items = pos if isinstance(pos, list) else (pos or {}).get("positions") or []
        print(f"  open paper positions now: {len(items)}")
        for x in items[:10]:
            print("     " + mask(json.dumps({k: x.get(k) for k in ('strategyId', 'status', 'enteredAt', 'legs')}, default=str))[:300])
    except Exception as e:
        print("  positions unavailable", mask(e)[:200])


def expiry_pairs():
    section("7. EXPIRY-DAY CALL+PUT PAIR PAPER RECORDER (NIFTY Tue, SENSEX Thu, BANKNIFTY/FINNIFTY/MIDCPNIFTY monthly)")
    d = api("/api/research/expiry-pairs/status")
    for k, v in (d or {}).items():
        print(f"  {k}: {mask(json.dumps(v, default=str))[:300]}")
    for r in rows("select ts, recorder, ok, items, missing, coalesce(error,'') from research_health where recorder like 'pairs-%' order by ts desc limit 6"):
        print("  health " + " | ".join(r)[:300])
    for u in ("NIFTY", "SENSEX", "BANKNIFTY", "FINNIFTY", "MIDCPNIFTY"):
        try:
            d = api(f"/api/admin/research/expiry-pairs/dry-run?index={u}", "POST")
            print(f"  DRY RUN {u} (read-only, next expiry, nothing stored):")
            for k, v in (d or {}).items():
                print(f"     {k}: {mask(json.dumps(v, default=str))[:400]}")
        except Exception as e:
            print(f"  DRY RUN {u} failed: {mask(e)[:200]}")
    try:
        b = (api("/api/mispricing/positions") or {}).get("book") or {}
        print(f"  REVERSAL paper book: capital Rs {b.get('capital')} used Rs {b.get('capitalUsed')} margin/lot Rs {b.get('marginPerLot')}"
              f" ({b.get('marginSource')}), open positions {len(b.get('positions') or [])}")
    except Exception as e:
        print(f"  REVERSAL paper book unavailable: {mask(e)[:150]}")
    rep = api("/api/research/expiry-pairs")
    for u in ("NIFTY", "SENSEX", "BANKNIFTY", "FINNIFTY", "MIDCPNIFTY"):
        m = (rep or {}).get(u) or {}
        print(f"  {u}: expiry days {m.get('expiryDays')} pairs {m.get('pairs')} net Rs {m.get('totalNet')} worst {m.get('worstPair')} -> {m.get('verdict')}")


if "--pause-condor" in sys.argv:
    safe(pause_condor)
    print("\nDONE")
    sys.exit(0)

for f in (freshness, switches, logs, mcx, zerodha_status, holidays, expiry_pairs):
    safe(f)
print("\nDONE")
