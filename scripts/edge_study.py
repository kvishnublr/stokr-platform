#!/usr/bin/env python3
"""Edge study on the server's stored NIFTY / India VIX history (read-only, prints a summary).

Tests well-known index edges with Indian costs, to find what could sit next to the expiry condor:
  1. Overnight vs intraday returns (NIFTYBEES / NIFTY futures BTST)
  2. Turn-of-month effect
  3. Volatility risk premium: India VIX vs the volatility that followed
  4. Expiry day vs other days: how often NIFTY stays in a range after 10:00
  5. Opening gaps: fade or follow
  6. Intraday momentum: does the morning predict the last half hour
Reads market_bars through psql (PG* environment variables).
"""
import csv, datetime as dt, io, math, statistics as st, subprocess, sys
from collections import defaultdict

ETF_COST = 0.0003   # NIFTYBEES buy + next-day sell: stamp, exchange, STT, DP charge, spread (fraction of value)
FUT_COST = 0.00025  # NIFTY futures round trip: STT 0.02% on sell, exchange, stamp, GST, 1 tick slippage


def rows(sql):
    out = subprocess.run(["psql", "-X", "-At", "-c", f"COPY ({sql}) TO STDOUT WITH CSV"], capture_output=True, text=True, check=True).stdout
    return list(csv.reader(io.StringIO(out)))


def pct(x, d=3):
    return f"{x * 100:+.{d}f}%"


def summary(name, rets, cost=0.0):
    if not rets:
        print(f"  {name}: no data")
        return
    net = [r - cost for r in rets]
    m, sd = st.mean(net), (st.pstdev(net) or 1e-9)
    t = m / sd * math.sqrt(len(net))
    print(f"  {name:<44} n={len(net):4d} avg {pct(m)} win {sum(r > 0 for r in net) / len(net):5.1%} t={t:5.2f} total {pct(sum(net), 1)}")


def equity(rets):
    eq, peak, dd = 1.0, 1.0, 0.0
    for r in rets:
        eq *= 1 + r
        peak = max(peak, eq)
        dd = min(dd, eq / peak - 1)
    return eq - 1, dd


# ---------------------------------------------------------------- data
day = [(dt.date.fromisoformat(r[0][:10]), *map(float, r[1:5])) for r in rows(
    "select ts, open, high, low, close from market_bars where symbol='NIFTY_50' and timeframe='day' order by ts")]
vix = {dt.date.fromisoformat(r[0][:10]): float(r[1]) for r in rows(
    "select ts::date, (array_agg(close order by ts desc))[1] from market_bars where symbol='INDIA_VIX' "
    "and timeframe in ('day','minute') group by ts::date order by 1")}
mins = defaultdict(dict)
for r in rows("select ts, close from market_bars where symbol='NIFTY_50' and timeframe='minute' order by ts"):
    t = dt.datetime.fromisoformat(r[0])
    mins[t.date()][t.strftime("%H:%M")] = float(r[1])
print(f"NIFTY daily {day[0][0]} -> {day[-1][0]} ({len(day)} days); minute days {len(mins)}; VIX days {len(vix)}")
years = sorted({d[0].year for d in day})

# ---------------------------------------------------------------- 1. overnight vs intraday
print("\n1) OVERNIGHT vs INTRADAY (gross, then net of costs)")
on, intra, on_by, in_by = [], [], defaultdict(list), defaultdict(list)
after_down, after_up, high_vix, low_vix = [], [], [], []
for (d0, o0, h0, l0, c0), (d1, o1, h1, l1, c1) in zip(day, day[1:]):
    r_on, r_in = o1 / c0 - 1, c1 / o1 - 1
    on.append(r_on); intra.append(r_in); on_by[d1.year].append(r_on); in_by[d1.year].append(r_in)
    (after_down if c0 < o0 else after_up).append(r_on)
    v = vix.get(d0)
    if v:
        (high_vix if v >= 16 else low_vix).append(r_on)
summary("overnight close->open (gross)", on)
summary("intraday open->close (gross)", intra)
summary("overnight, NIFTYBEES BTST net", on, ETF_COST)
summary("overnight, NIFTY futures net", on, FUT_COST)
summary("overnight after a red day (futures net)", after_down, FUT_COST)
summary("overnight after a green day (futures net)", after_up, FUT_COST)
summary("overnight when VIX >= 16 (futures net)", high_vix, FUT_COST)
summary("overnight when VIX < 16 (futures net)", low_vix, FUT_COST)
for y in years:
    summary(f"  {y} overnight", on_by[y]); summary(f"  {y} intraday", in_by[y])
g, dd = equity([r - ETF_COST for r in on]); bh, bdd = equity([c1 / c0 - 1 for (_, _, _, _, c0), (_, _, _, _, c1) in zip(day, day[1:])])
print(f"  ₹ path: overnight-only NIFTYBEES {pct(g, 1)} (max DD {pct(dd, 1)}) vs buy-and-hold {pct(bh, 1)} (max DD {pct(bdd, 1)})")

# ---------------------------------------------------------------- 2. turn of month
print("\n2) TURN OF MONTH (close of 4th-last trading day -> close of 3rd trading day of next month)")
by_month = defaultdict(list)
for i, d in enumerate(day):
    by_month[(d[0].year, d[0].month)].append(i)
tom, rest = [], []
keys = sorted(by_month)
for k0, k1 in zip(keys, keys[1:]):
    a, b = by_month[k0], by_month[k1]
    if len(a) < 6 or len(b) < 4:
        continue
    i0, i1 = a[-5], b[2]
    tom.append(day[i1][4] / day[i0][4] - 1)
    rest.append(day[a[-5]][4] / day[a[2]][4] - 1)  # the middle of the month, for comparison
summary("turn-of-month window (7 days), ETF net", tom, ETF_COST)
summary("mid-month window, ETF net", rest, ETF_COST)

# ---------------------------------------------------------------- 3. volatility risk premium
print("\n3) VOLATILITY RISK PREMIUM: India VIX vs realised volatility of the next 21 trading days")
closes = [d[4] for d in day]
lr = [math.log(b / a) for a, b in zip(closes, closes[1:])]
gaps = []
by_y = defaultdict(list)
for i, d in enumerate(day[:-22]):
    v = vix.get(d[0])
    if not v:
        continue
    rv = st.pstdev(lr[i:i + 21]) * math.sqrt(252) * 100
    gaps.append(v - rv); by_y[d[0].year].append(v - rv)
if gaps:
    print(f"  VIX above realised: {sum(g > 0 for g in gaps) / len(gaps):.0%} of days, average premium {st.mean(gaps):+.2f} vol points (median {st.median(gaps):+.2f})")
    for y in sorted(by_y):
        print(f"    {y}: {st.mean(by_y[y]):+.2f} points, VIX above realised {sum(g > 0 for g in by_y[y]) / len(by_y[y]):.0%}")


# ---------------------------------------------------------------- 4. expiry vs other days
def expiry_of(d):
    wd = 3 if d < dt.date(2025, 9, 1) else 1  # Thursday, Tuesday from Sep 2025
    e = d + dt.timedelta(days=(wd - d.weekday()) % 7)
    while e not in mins and e > d:
        e -= dt.timedelta(days=1)  # holiday: previous trading day
    return e


print("\n4) EXPIRY DAY vs OTHER DAYS: largest move from the 10:00 price until 14:15")
groups = defaultdict(list)
tdays = sorted(mins)
expiries = {expiry_of(d) for d in tdays}
before = {tdays[i - 1] for i, d in enumerate(tdays) if d in expiries and i > 0}
for d, m in mins.items():
    if "10:00" not in m:
        continue
    p0 = m["10:00"]
    exc = max(abs(v / p0 - 1) for k, v in m.items() if "10:00" <= k <= "14:15")
    tag = "expiry day" if d in expiries else "day before expiry" if d in before else "other days"
    groups[tag].append(exc)
for tag in ("expiry day", "day before expiry", "other days"):
    g = groups[tag]
    if g:
        print(f"  {tag:<18} n={len(g):4d} median {st.median(g):.2%}  stays within 0.5%: {sum(x < .005 for x in g) / len(g):.0%}  within 0.75%: {sum(x < .0075 for x in g) / len(g):.0%}  within 1%: {sum(x < .01 for x in g) / len(g):.0%}")

# ---------------------------------------------------------------- 5. opening gaps
print("\n5) OPENING GAPS > 0.4%: does the rest of the day fade or follow the gap? (09:20 -> 15:20)")
fade, follow = [], []
for (d0, o0, h0, l0, c0), (d1, *_r) in zip(day, day[1:]):
    m = mins.get(d1)
    if not m or "09:20" not in m or "15:20" not in m:
        continue
    gap = m["09:20"] / c0 - 1
    if abs(gap) < 0.004:
        continue
    move = m["15:20"] / m["09:20"] - 1
    fade.append(-move if gap > 0 else move)
summary("trade AGAINST the gap (futures net)", fade, FUT_COST)

# ---------------------------------------------------------------- 6. intraday momentum
print("\n6) INTRADAY MOMENTUM: previous close -> 10:00 direction, traded 15:00 -> 15:28")
mom = []
for (d0, o0, h0, l0, c0), (d1, *_r) in zip(day, day[1:]):
    m = mins.get(d1)
    if not m or "10:00" not in m or "15:00" not in m or "15:28" not in m:
        continue
    s = 1 if m["10:00"] > c0 else -1
    mom.append(s * (m["15:28"] / m["15:00"] - 1))
summary("follow the morning in the last half hour (net)", mom, FUT_COST)
first_half, last = [], []
for d, m in mins.items():
    if all(k in m for k in ("09:15", "09:45", "15:00", "15:28")):
        first_half.append(m["09:45"] / m["09:15"] - 1); last.append(m["15:28"] / m["15:00"] - 1)
if len(first_half) > 30:
    mx, my = st.mean(first_half), st.mean(last)
    cov = sum((a - mx) * (b - my) for a, b in zip(first_half, last)) / len(last)
    print(f"  correlation first 30 min vs last 28 min: {cov / (st.pstdev(first_half) * st.pstdev(last)):+.3f} (n={len(last)})")

# ---------------------------------------------------------------- 7. robustness with tradeable prices
print("\n7) ROBUSTNESS with prices you can trade (minute bars)")
md = sorted(mins)
def px(d, *keys):
    m = mins.get(d, {})
    for k in keys:
        if k in m:
            return m[k]
    return None
on_t, on_green, on_green_by = [], [], defaultdict(list)
nxt = {a[0]: b[0] for a, b in zip(day, day[1:])}
for d0, d1 in zip(md, md[1:]):
    if nxt.get(d0) != d1:
        continue  # a missing minute day: not a single night
    a, b = px(d0, "15:25", "15:24"), px(d1, "09:20", "09:21")
    o0 = px(d0, "09:15")
    if not a or not b or not o0:
        continue
    r = b / a - 1
    on_t.append(r)
    if a > o0:
        on_green.append(r); on_green_by[d1.year].append(r)
summary("overnight 15:25 -> 09:20 next day (futures net)", on_t, FUT_COST)
summary("same, only after a green day (futures net)", on_green, FUT_COST)
for y in sorted(on_green_by):
    summary(f"  {y} after green", on_green_by[y], FUT_COST)
if on_t:
    print(f"  worst single night {pct(min(on_t), 2)}; nights worse than -1%: {sum(r < -.01 for r in on_t)}")

print("\n8) TURN OF MONTH: window variants, years, worst cases (daily closes, ETF net)")
def tom_rets(before, after):
    out = []
    for k0, k1 in zip(keys, keys[1:]):
        a, b = by_month[k0], by_month[k1]
        if len(a) <= before or len(b) <= after:
            continue
        out.append((k1, day[b[after - 1] if after > 0 else a[-1]][4] / day[a[-1 - before]][4] - 1))
    return out
for before, after in ((2, 2), (3, 3), (4, 3), (5, 3), (4, 5), (1, 1)):
    rs = [r for _, r in tom_rets(before, after)]
    summary(f"buy close of day -{before + 1}, sell close of day +{after}", rs, ETF_COST)
base = tom_rets(4, 3)
by_y = defaultdict(list)
for (y, m), r in base:
    by_y[y].append(r - ETF_COST)
for y in sorted(by_y):
    v = by_y[y]
    print(f"    {y}: {len(v)} windows, total {pct(sum(v), 1)}, won {sum(x > 0 for x in v)}/{len(v)}, worst {pct(min(v), 2)}")
w = sorted(r for _, r in base)
print(f"  worst 3 windows {[pct(x, 2) for x in w[:3]]}; best 3 {[pct(x, 2) for x in w[-3:]]}")

print("\n9) COLLATERAL ROTATION on ₹5,00,000: NIFTYBEES in the turn-of-month window, liquid ETF (6.5%/yr) otherwise")
LIQ = 0.065 / 252
inwin = set()
for k0, k1 in zip(keys, keys[1:]):
    a, b = by_month[k0], by_month[k1]
    if len(a) > 5 and len(b) > 3:
        for i in range(a[-5] + 1, b[2] + 1):
            inwin.add(i)
eq = {"rotation": 1.0, "liquid only": 1.0, "NIFTYBEES always": 1.0}
peak = dict(eq); dd = {k: 0.0 for k in eq}
yearly = defaultdict(lambda: defaultdict(float))
start = dict(eq)
prev_year = day[1][0].year
for i in range(1, len(day)):
    r = day[i][4] / day[i - 1][4] - 1
    y = day[i][0].year
    if y != prev_year:
        for k in eq:
            yearly[prev_year][k] = eq[k] / start[k] - 1
            start[k] = eq[k]
        prev_year = y
    step = {"rotation": r if i in inwin else LIQ, "liquid only": LIQ, "NIFTYBEES always": r}
    if i in inwin and (i - 1) not in inwin:
        step["rotation"] -= ETF_COST  # switch in and out once per window
    for k in eq:
        eq[k] *= 1 + step[k]
        peak[k] = max(peak[k], eq[k]); dd[k] = min(dd[k], eq[k] / peak[k] - 1)
for k in eq:
    yearly[prev_year][k] = eq[k] / start[k] - 1
yrs = (day[-1][0] - day[0][0]).days / 365.25
for k in eq:
    print(f"  {k:<17} total {pct(eq[k] - 1, 1)}  per year {pct(eq[k] ** (1 / yrs) - 1, 1)}  max DD {pct(dd[k], 1)}")
for y in sorted(yearly):
    print(f"    {y}: " + "  ".join(f"{k} {pct(v, 1)}" for k, v in yearly[y].items()))
print("\nDone.")
