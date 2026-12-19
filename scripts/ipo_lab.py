#!/usr/bin/env python3
"""IPO lock-in expiry test on Zerodha daily candles (mode ipolab). RESEARCH ONLY, no orders.

Mechanism: SEBI lock-ins end on known dates (anchor investors 30 and 90 days after allotment, pre-IPO shareholders
6 months), releasing supply. Rules fixed 19 Dec 2026, before running:
  IPOs      NSE EQ stocks listed today whose first daily candle is after 2021-03-01 and whose first-day turnover is
            >= Rs 50 crore (main-board IPOs; screens out SME migrations / relistings). Survivorship: delisted names missing.
  allotment listing date - 3 calendar days (T+3; older IPOs listed later, so this is approximate)
  unlock U  first trading day on/after allotment + 30, + 90, + 180 calendar days
  PRIMARY (tradeable long-only, Rs 2L): buy at the close of U (+0.1%), sell at the close 10 trading days later (-0.1%),
            Rs 40,000 per event, delivery costs. Market-adjusted with NIFTYBEES.
  Pass      mean market-adjusted net per trade > 0 with t >= 2, both halves (by date) positive, worst trade >= -Rs 6,000,
            >= 100 trades. Otherwise REJECT.
  info      excess return over the 10 trading days BEFORE U (the supply-overhang effect; shorting it is not possible
            for most IPO stocks with Rs 2L, so it is shown as a risk, not a trade).
Prints no tokens/IDs.
"""
import csv, gzip, io, json, math, os, statistics as st, subprocess, time, urllib.request, urllib.parse
from datetime import date, timedelta

ENV = {}
for line in os.environ.get("SVC_ENV", "").splitlines():
    if "=" in line:
        k, v = line.split("=", 1); ENV.setdefault(k.strip(), v.strip().strip("'\""))
TOKEN = subprocess.run("psql -X -At -c \"select access_token from broker_accounts where access_token is not null order by updated_at desc limit 1\"",
                       shell=True, capture_output=True, text=True).stdout.strip()
HDR = {"X-Kite-Version": "3", "Authorization": f"token {ENV.get('ZERODHA_API_KEY', '')}:{TOKEN}"}
SLIP, POS, HOLD = 0.001, 40_000, 10


def get(url, raw=False):
    for i in range(5):
        try:
            r = urllib.request.urlopen(urllib.request.Request(url, headers=HDR), timeout=60).read()
            return r.decode() if raw else json.loads(r)
        except Exception as e:
            global LAST_ERR
            LAST_ERR = f"{type(e).__name__} {getattr(e, 'code', '')} {str(e)[:80]}"
            if getattr(e, "code", None) in (400, 403):
                return None
            time.sleep(1 + i)
    return None


LAST_ERR = ""


def day_candles(token, frm, to):
    out, d = [], frm
    while d <= to:
        e = min(to, d + timedelta(days=1900))
        q = urllib.parse.urlencode({"from": f"{d} 00:00:00", "to": f"{e} 23:59:59"})
        j = get(f"https://api.kite.trade/instruments/historical/{token}/day?{q}")
        out += (j or {"data": {"candles": []}})["data"]["candles"]
        time.sleep(0.34)
        d = e + timedelta(days=1)
    return [[c[0][:10], c[1], c[2], c[3], c[4], c[5]] for c in out]


def costs(buy, sell):
    f = lambda v, b: 0.001 * v + 0.0000297 * v + 0.000001 * v + 0.18 * (0.0000307 * v) + (0.00015 * v if b else 0)
    return f(buy, True) + f(sell, False) + 15.93


def tstat(x):
    return st.mean(x) / (st.stdev(x) / math.sqrt(len(x))) if len(x) > 2 and st.stdev(x) > 0 else 0.0


inst = list(csv.DictReader(io.StringIO(get("https://api.kite.trade/instruments/NSE", raw=True))))
tok = {r["tradingsymbol"]: r["instrument_token"] for r in inst if r["segment"] == "NSE"}
eq = [r["tradingsymbol"] for r in inst if r["segment"] == "NSE" and r["instrument_type"] == "EQ" and r["tradingsymbol"].isalnum()
      and not r["tradingsymbol"].endswith(("BEES", "ETF", "IETF"))]
to = date.today() - timedelta(days=1)
frm = date(2021, 1, 1)
data = {"NIFTYBEES": day_candles(tok["NIFTYBEES"], frm, to)}
if len(data["NIFTYBEES"]) < 100:
    print("Zerodha data not available - stopping instead of retrying every symbol; last error:", LAST_ERR); raise SystemExit(0)
print(f"NSE EQ symbols {len(eq)}; scanning 2021-01-01 .. {to}, keeping only new listings. RESEARCH ONLY.", flush=True)
for i, s in enumerate(eq):
    b = day_candles(tok[s], frm, to)
    if len(b) >= 200 and b[0][0] >= "2021-03-01" and b[0][4] * b[0][5] >= 5e8:
        data[s] = [[c[0], c[4]] + [0, 0, c[4], 0] for c in b]   # only date and close are used below
        data[s][0][5] = b[0][5]
    if i % 500 == 499:
        print(f"   scanned {i + 1}/{len(eq)}, IPOs kept {len(data) - 1}", flush=True)

mkt = {c[0]: c[4] for c in data["NIFTYBEES"]}
mdays = sorted(mkt)
ipos = []
for s in eq:
    b = data.get(s) or []
    if b:
        ipos.append(s)
print(f"\nIPOs found (first candle after 2021-03-01, day-1 turnover >= Rs 50 cr): {len(ipos)}")

rows = []
for s in ipos:
    b = data[s]
    idx = {c[0]: i for i, c in enumerate(b)}
    listing = date.fromisoformat(b[0][0])
    allot = listing - timedelta(days=3)
    for lock in (30, 90, 180):
        u = allot + timedelta(days=lock)
        ui = next((i for i, c in enumerate(b) if c[0] >= u.isoformat()), None)
        if ui is None or ui < HOLD + 1 or ui + HOLD >= len(b):
            continue
        d0, dU, dX = b[ui - HOLD][0], b[ui][0], b[ui + HOLD][0]
        if d0 not in mkt or dU not in mkt or dX not in mkt:
            continue
        pre = b[ui][4] / b[ui - HOLD][4] - 1 - (mkt[dU] / mkt[d0] - 1)
        p0, p1 = b[ui][4] * (1 + SLIP), b[ui + HOLD][4] * (1 - SLIP)
        q = max(1, int(POS // p0))
        net = q * (p1 - p0) - costs(q * p0, q * p1)
        mret = mkt[dX] / mkt[dU] - 1
        rows.append({"sym": s, "lock": lock, "u": dU, "pre": pre, "net": net, "adj": net - mret * q * p0,
                     "post": b[ui + HOLD][4] / b[ui][4] - 1 - mret})
rows.sort(key=lambda r: r["u"])
print(f"unlock events with prices: {len(rows)}")
for lock in (30, 90, 180, None):
    rs = [r for r in rows if lock is None or r["lock"] == lock]
    if not rs:
        continue
    lab = "ALL" if lock is None else f"{lock}-day"
    pre = [r["pre"] for r in rs]; post = [r["post"] for r in rs]
    print(f"\n== {lab} unlocks: n={len(rs)}")
    print(f"   info  10 days BEFORE unlock, excess vs market: mean {st.mean(pre) * 100:+.2f}% median {st.median(pre) * 100:+.2f}% t {tstat(pre):.2f}")
    print(f"   trade buy at unlock close, sell 10 days later: excess mean {st.mean(post) * 100:+.2f}% median {st.median(post) * 100:+.2f}% t {tstat(post):.2f}")
    nets = [r["net"] for r in rs]; adj = [r["adj"] for r in rs]
    h = len(rs) // 2
    print(f"   Rs 40k each: net total Rs {sum(nets):,.0f} mean {st.mean(nets):,.0f} | market-adjusted mean {st.mean(adj):,.0f} t {tstat(adj):.2f}"
          f" | win {sum(n > 0 for n in nets) / len(nets):.0%} | worst {min(nets):,.0f} | halves (adj) {sum(adj[:h]):,.0f} / {sum(adj[h:]):,.0f}")
    yrs = {}
    for r in rs:
        yrs.setdefault(r["u"][:4], []).append(r["adj"])
    print("   by year (adj): " + "  ".join(f"{y} n={len(v)} {sum(v):,.0f}" for y, v in sorted(yrs.items())))
    if lock is None:
        ok = st.mean(adj) > 0 and tstat(adj) >= 2 and sum(adj[:h]) > 0 and sum(adj[h:]) > 0 and min(nets) >= -6000 and len(rs) >= 100
        print(f"   VERDICT (primary, all unlocks): {'PASS (paper only next; real money needs your approval)' if ok else 'REJECT'}")
print("\ndone")
