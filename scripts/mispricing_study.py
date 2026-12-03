#!/usr/bin/env python3
"""Is the NIFTY reversal gap real or a stale-quote artefact, and what does it earn? (read-only, psql via PG* env)

1. Live events (mispricing_events, CONVERSION detector): rebuild from each event's leg prices the gap
       synthetic forward - future = K + (C - P) / df - F
   and check whether it is one level shared by every strike at the same moment (a future-vs-options price
   relationship) or a scatter of single strikes (stale quotes).
2. Paper executions: slippage per leg (future vs options) between "seen" and 700 ms later, and quote ages.
3. History: the same gap from end-of-day closes (fo_bhavcopy) for monthly expiries - does it exist on most days?
"""
import csv, io, json, math, re, statistics as st, subprocess, datetime as dt
from collections import defaultdict

RATE = 0.065


def rows(sql):
    out = subprocess.run(["psql", "-X", "-At", "-c", f"COPY ({sql}) TO STDOUT WITH CSV"], capture_output=True, text=True, check=True).stdout
    return list(csv.reader(io.StringIO(out)))


def pct(xs, q):
    xs = sorted(xs)
    return xs[min(len(xs) - 1, int(q * len(xs)))] if xs else float("nan")


def show(label, xs, unit="pt"):
    if not xs:
        print(f"   {label}: no data")
        return
    print(f"   {label}: n {len(xs)}  median {st.median(xs):+.2f}  10% {pct(xs, .1):+.2f}  90% {pct(xs, .9):+.2f}  min {min(xs):+.2f}  max {max(xs):+.2f} {unit}")


LEG = re.compile(r"(buy|sell) (\S+) @([0-9.]+)")

# ---------------------------------------------------------------- 1. live events
print("== 1. live conversion/reversal events since the streaming version (3 Dec 13:44 IST)")
ev = rows("select event_key, first_at, last_at, best_net, best_edge_pts, lots, details from mispricing_events "
          "where detector='CONVERSION' and first_at >= '2026-12-03 13:44' order by first_at")
print(f"   events: {len(ev)}  (all of these cleared the Rs 1,000 bar at some moment)")
gaps, by_min, durs = [], defaultdict(list), []
for key, f_at, l_at, net, edge, lots, det in ev:
    d = json.loads(det)
    legs = {m.group(2): (m.group(1), float(m.group(3))) for m in map(LEG.match, d.get("legs", [])) if m}
    fut = next((p for s, (side, p) in legs.items() if s.endswith("FUT")), None)
    ce = next((p for s, (side, p) in legs.items() if s.endswith("CE")), None)
    pe = next((p for s, (side, p) in legs.items() if s.endswith("PE")), None)
    if None in (fut, ce, pe):
        continue
    K = float(d["strike"])
    T = max((dt.date.fromisoformat(d["expiry"]) - dt.datetime.fromisoformat(f_at).date()).days, 1) / 365
    g = K + (ce - pe) * math.exp(RATE * T) - fut
    gaps.append(g)
    by_min[f_at[:16]].append((K, g, key.split()[0]))
    durs.append((dt.datetime.fromisoformat(l_at) - dt.datetime.fromisoformat(f_at)).total_seconds())
show("synthetic - future gap at detection", gaps)
show("how long each lasted", durs, "s")
spread = [max(x[1] for x in v) - min(x[1] for x in v) for v in by_min.values() if len(v) >= 3]
show("same minute, 3+ strikes: spread of the gap across strikes", spread)
print("   sample minutes (strike: gap):")
for m in sorted(by_min, key=lambda m: -len(by_min[m]))[:6]:
    print(f"     {m}  " + "  ".join(f"{int(k)}:{g:+.1f}" for k, g, _ in sorted(by_min[m])[:8]))
kinds = defaultdict(int)
for v in by_min.values():
    for _, _, kind in v:
        kinds[kind] += 1
print(f"   direction: {dict(kinds)}  (REVERSAL = future cheap vs options, CONVERSION = future rich)")

# ---------------------------------------------------------------- 2. paper executions
print("\n== 2. paper executions (re-priced 700 ms after seen): slippage against us, points per unit")
tr = rows("select detector, rule, status, expected_net, realized_net, legs from mispricing_trades where detector='CONVERSION' order by executed_at")
fut_slip, opt_slip, ages_seen, ages_fill = [], [], [], []
for det, rule, status, exp, real, legs in tr:
    for l in json.loads(legs):
        if not l.get("filled"):
            continue
        adverse = (l["filled"] - l["seen"]) if l["side"] == "BUY" else (l["seen"] - l["filled"])
        (fut_slip if l["symbol"].endswith("FUT") else opt_slip).append(adverse)
        if l.get("ageSeenMs", -1) >= 0:
            ages_seen.append(l["ageSeenMs"])
        if l.get("ageFilledMs", -1) >= 0:
            ages_fill.append(l["ageFilledMs"])
print(f"   trades: {len(tr)}  expected Rs {sum(float(t[3]) for t in tr):,.0f}  got Rs {sum(float(t[4]) for t in tr):,.0f}")
show("future leg slippage", fut_slip)
show("option leg slippage", opt_slip)
show("quote age when seen", ages_seen, "ms")
show("quote age when filled", ages_fill, "ms")

# ---------------------------------------------------------------- 3. history from end-of-day closes
print("\n== 3. history: synthetic - future gap from end-of-day closes, monthly expiry, 3 strikes nearest the future")
types = rows("select option_type, count(*) from fo_bhavcopy where symbol='NIFTY' group by option_type")
print(f"   fo_bhavcopy NIFTY rows by type: {dict((t, int(n)) for t, n in types)}")
futs = rows("select trade_date, expiry, close from fo_bhavcopy where symbol='NIFTY' and option_type not in ('CE','PE') and close > 0")
if not futs:
    print("   no NIFTY futures rows stored - history check not possible from this table")
else:
    fut = {(r[0], r[1]): float(r[2]) for r in futs}
    opts = rows("select trade_date, expiry, strike, option_type, close from fo_bhavcopy where symbol='NIFTY' and option_type in ('CE','PE') "
                "and close > 0 and (trade_date, expiry) in (select trade_date, expiry from fo_bhavcopy where symbol='NIFTY' and option_type not in ('CE','PE'))")
    chain = defaultdict(dict)
    for d, e, k, t, c in opts:
        chain[(d, e)].setdefault(float(k), {})[t] = float(c)
    daily = []
    for (d, e), strikes in chain.items():
        F = fut.get((d, e))
        days = (dt.date.fromisoformat(e) - dt.date.fromisoformat(d)).days
        if not F or not 3 <= days <= 40:
            continue
        T = days / 365
        near = sorted((k for k, v in strikes.items() if "CE" in v and "PE" in v), key=lambda k: abs(k - F))[:3]
        if len(near) < 3:
            continue
        g = st.median(k + (strikes[k]["CE"] - strikes[k]["PE"]) * math.exp(RATE * T) - F for k in near)
        daily.append((d, e, days, g))
    daily.sort()
    gs = [x[3] for x in daily]
    print(f"   days: {len(daily)} ({daily[0][0] if daily else '-'} -> {daily[-1][0] if daily else '-'}); closes are last trades, so a few points of noise")
    show("daily gap (synthetic - future)", gs)
    for lo, hi in ((3, 10), (10, 20), (20, 40)):
        show(f"   {lo}-{hi} days to expiry", [x[3] for x in daily if lo <= x[2] < hi])
    big = [x for x in daily if x[3] >= 6]
    print(f"   days with gap >= 6 pt (about the size seen live): {len(big)} of {len(daily)}")
    by_month = defaultdict(list)
    for d, e, days, g in daily:
        by_month[d[:7]].append(g)
    print("   by month (median gap): " + "  ".join(f"{m}:{st.median(v):+.1f}" for m, v in sorted(by_month.items())[-12:]))
