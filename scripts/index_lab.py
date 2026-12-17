#!/usr/bin/env python3
"""Index inclusion test (mode indexlab). RESEARCH ONLY, no orders.
Events: scripts/index_events.json, parsed from NSE Indices' official semi-annual review press releases (13 reviews
2019-2026; Aug 2021, Feb 2022, Feb 2023 not readable from the site and left out). Rules fixed 17 Dec 2026 before running:
  PRIMARY  buy every stock being INCLUDED (Nifty 50 and Nifty Next 50) at the open of the first trading day after the
           announcement, sell at the close of the effective day ("close of ..." = when index funds buy).
           Rs 2 lakh per review split equally; slippage 0.1% each side; delivery costs.
  test     market-adjusted (minus NIFTYBEES over the same window): mean excess per trade > 0 with t >= 2, both halves
           of the reviews positive, worst review net >= -Rs 10,000.
  info     after the effective day (close -> 5 days later) for inclusions; exclusions before and after.
Prints no tokens/IDs.
"""
import json, math, os, statistics as st, subprocess, time, urllib.request, urllib.parse, csv, io
from datetime import date, timedelta

ENV = {}
for line in os.environ.get("SVC_ENV", "").splitlines():
    if "=" in line:
        k, v = line.split("=", 1); ENV.setdefault(k.strip(), v.strip().strip("'\""))
TOKEN = subprocess.run("psql -X -At -c \"select access_token from broker_accounts where access_token is not null order by updated_at desc limit 1\"",
                       shell=True, capture_output=True, text=True).stdout.strip()
HDR = {"X-Kite-Version": "3", "Authorization": f"token {ENV.get('ZERODHA_API_KEY', '')}:{TOKEN}"}
RENAMED = {"ZOMATO": "ETERNAL", "ADANITRANS": "ADANIENSOL", "INFRATEL": "INDUSTOWER", "L&TFH": "LTF", "IBULHSGFIN": "SAMMAANCAP",
           "LTI": "LTIM", "MOTHERSUMI": "MOTHERSON"}
SLIP = 0.001


def get(url, raw=False):
    for i in range(4):
        try:
            r = urllib.request.urlopen(urllib.request.Request(url, headers=HDR), timeout=60).read()
            return r.decode() if raw else json.loads(r)
        except Exception:
            time.sleep(1 + i)
    return None


def bars(token):
    out = []
    for a, b in ((date(2018, 10, 1), date(2023, 12, 31)), (date(2024, 1, 1), date.today())):
        q = urllib.parse.urlencode({"from": f"{a} 00:00:00", "to": f"{b} 23:59:59"})
        j = get(f"https://api.kite.trade/instruments/historical/{token}/day?{q}")
        out += (j or {"data": {"candles": []}})["data"]["candles"]
        time.sleep(0.35)
    return {date.fromisoformat(c[0][:10]): (c[1], c[4]) for c in out}


def costs(buy, sell):
    f = lambda v, b: 0.001 * v + 0.0000297 * v + 0.000001 * v + 0.18 * (0.0000307 * v) + (0.00015 * v if b else 0)
    return f(buy, True) + f(sell, False) + 15.93


def tstat(x):
    return st.mean(x) / (st.stdev(x) / math.sqrt(len(x))) if len(x) > 2 and st.stdev(x) > 0 else 0.0


ev = json.load(open(os.path.join(os.path.dirname(os.path.abspath(__file__)), "index_events.json")))
inst = {r["tradingsymbol"]: r["instrument_token"] for r in csv.DictReader(io.StringIO(get("https://api.kite.trade/instruments/NSE", raw=True)))
        if r["segment"] == "NSE"}
mkt = bars(inst["NIFTYBEES"])
days = sorted(mkt)
cache, missing = {}, set()


def series(sym):
    s = RENAMED.get(sym, sym)
    if s not in inst:
        missing.add(sym); return None
    if s not in cache:
        cache[s] = bars(inst[s])
    return cache[s]


def nxt(d):
    return next((x for x in days if x > d), None)


def onbefore(d):
    return max((x for x in days if x <= d), default=None)


def ret(b, d0, d1, open0=True):
    if d0 not in b or d1 not in b:
        return None
    p0 = b[d0][0] if open0 else b[d0][1]
    return p0, b[d1][1]


rows = []
for e in ev:
    if not e["eff_close"]:
        continue
    a, r = date.fromisoformat(e["ann"]), onbefore(date.fromisoformat(e["eff_close"]))
    entry = nxt(a)
    post = days[days.index(r) + 5] if r in days and days.index(r) + 5 < len(days) else None
    b = series(e["sym"])
    if not b or not entry or not r or entry >= r:
        continue
    pre = ret(b, entry, r); m_pre = ret(mkt, entry, r)
    aft = ret(b, r, post, open0=False) if post else None; m_aft = ret(mkt, r, post, open0=False) if post else None
    if not pre or not m_pre:
        continue
    rows.append({**e, "entry": entry, "r": r, "pre": pre[1] / pre[0] - 1, "m_pre": m_pre[1] / m_pre[0] - 1, "p0": pre[0], "p1": pre[1],
                 "aft": (aft[1] / aft[0] - 1) if aft else None, "m_aft": (m_aft[1] / m_aft[0] - 1) if m_aft and aft else None})

print(f"events with prices: {len(rows)} of {len(ev)}; symbols not found at Zerodha (delisted/merged): {sorted(missing)}")
ins = [x for x in rows if x["kind"] == "IN"]
reviews = sorted({x["ann"] for x in ins})
trades = []
for rv in reviews:
    grp = [x for x in ins if x["ann"] == rv]
    per = 200_000 / len(grp)
    for x in grp:
        q = max(1, int(per // (x["p0"] * (1 + SLIP))))
        buy, sell = q * x["p0"] * (1 + SLIP), q * x["p1"] * (1 - SLIP)
        net = sell - buy - costs(buy, sell)
        trades.append({**x, "net": net, "excess_rs": net - x["m_pre"] * buy, "buy": buy})
print(f"\n== PRIMARY: buy inclusions day after announcement, sell at effective close ({len(trades)} trades, {len(reviews)} reviews)")
ex = [t["pre"] - t["m_pre"] for t in trades]
print(f"   avg hold {st.mean((t['r'] - t['entry']).days for t in trades):.0f} calendar days | raw return mean {st.mean(t['pre'] for t in trades) * 100:.2f}%"
      f" | excess over NIFTYBEES mean {st.mean(ex) * 100:.2f}% median {st.median(ex) * 100:.2f}% t {tstat(ex):.2f} | win(excess) {sum(x > 0 for x in ex) / len(ex):.0%}")
byrev = {}
for t in trades:
    byrev.setdefault(t["ann"], []).append(t)
nets = []
for rv in reviews:
    g = byrev[rv]
    n, x = sum(t["net"] for t in g), sum(t["excess_rs"] for t in g)
    nets.append((n, x))
    print(f"   {rv} n={len(g):2d} net Rs {n:>9,.0f}  market-adjusted Rs {x:>9,.0f}  | " +
          " ".join(f"{t['sym']}({t['index']}) {(t['pre'] - t['m_pre']) * 100:+.1f}%" for t in g)[:170])
h = len(nets) // 2
print(f"   total net Rs {sum(n for n, _ in nets):,.0f} | market-adjusted Rs {sum(x for _, x in nets):,.0f} | halves (adj) {sum(x for _, x in nets[:h]):,.0f} / "
      f"{sum(x for _, x in nets[h:]):,.0f} | worst review net {min(n for n, _ in nets):,.0f}")
for idx in ("N50", "NN50"):
    s = [t["pre"] - t["m_pre"] for t in trades if t["index"] == idx]
    if s:
        print(f"   {idx}: n={len(s)} excess mean {st.mean(s) * 100:.2f}% t {tstat(s):.2f}")
ok = st.mean(ex) > 0 and tstat(ex) >= 2 and sum(x for _, x in nets[:h]) > 0 and sum(x for _, x in nets[h:]) > 0 and min(n for n, _ in nets) >= -10_000
print(f"   VERDICT: {'PASS (paper only next; real money needs your approval)' if ok else 'REJECT'}")
for kind, label in (("IN", "inclusions AFTER the effective day (close -> +5 days)"), ("OUT", "exclusions AFTER the effective day (close -> +5 days)")):
    s = [x["aft"] - x["m_aft"] for x in rows if x["kind"] == kind and x["aft"] is not None]
    if s:
        print(f"\n   info: {label}: n={len(s)} excess mean {st.mean(s) * 100:.2f}% t {tstat(s):.2f}")
s = [x["pre"] - x["m_pre"] for x in rows if x["kind"] == "OUT"]
print(f"   info: exclusions announcement -> effective: n={len(s)} excess mean {st.mean(s) * 100:.2f}% t {tstat(s):.2f}")
print("\ndone")
