#!/usr/bin/env python3
"""Quant lab: tests of NIFTY option-pricing hypotheses on the server's stored data (read-only, prints a summary).

Every test is fixed in advance (no parameter search except section H, which is walk-forward) and every result is
reported, wins and losses alike. Costs come from our own recorded bid/ask quotes (option_quote_snapshots).
Reads through psql (PG* environment variables). Market data only; nothing personal is printed.

  A. data coverage and quality (bhavcopy open/close vs recorded quotes)
  B. real bid-ask spreads by moneyness, time of day, days to expiry
  C. day vs night: ATM straddle seller P&L close->next open vs open->close (delta-hedged)
  D. what options pay at expiry per rupee of price, by moneyness and days to expiry (who overpays?)
  E. weekend / holiday decay: is the extra calendar time priced?
  F. expiry pinning: does the settlement drift to max pain / max open interest?
  G. where the index's variance happens in the day (3 years of minutes) + intraday straddle decay (recorded quotes)
  H. defined-risk short iron fly, walk-forward (rule picked on the first 60% of expiries, judged on the last 40%)
"""
import bisect, csv, datetime as dt, io, math, random, statistics as st, subprocess, sys
from collections import defaultdict

random.seed(7)
STEP = 50
LOT = 65
BROKER = 20.0 / LOT           # Rs 20 per order per lot, per unit
STT_SELL = 0.001              # STT on option sell premium (Oct 2024 rate, applied to all years: conservative)
EXCH = 0.0003503              # NSE option transaction charge, both sides
GST = 0.18


def rows(sql):
    out = subprocess.run(["psql", "-X", "-At", "-c", f"COPY ({sql}) TO STDOUT WITH CSV"], capture_output=True, text=True, check=True).stdout
    return list(csv.reader(io.StringIO(out)))


def ncdf(x):
    return 0.5 * (1 + math.erf(x / math.sqrt(2)))


def tstat(xs):
    if len(xs) < 3:
        return float("nan")
    sd = st.pstdev(xs)
    return st.mean(xs) / sd * math.sqrt(len(xs)) if sd > 0 else float("nan")


def boot_ratio(groups, n=2000):
    """groups: list of (num, den) per cluster; 90% CI of sum(num)/sum(den) resampling clusters."""
    if len(groups) < 5:
        return (float("nan"), float("nan"))
    vals = []
    for _ in range(n):
        s = [groups[random.randrange(len(groups))] for _ in groups]
        d = sum(x[1] for x in s)
        if d > 0:
            vals.append(sum(x[0] for x in s) / d)
    vals.sort()
    return vals[int(0.05 * len(vals))], vals[int(0.95 * len(vals)) - 1]


def leg_cost(price, half_spread, sell):
    """Per-unit cost of one option order: half the spread + brokerage + exchange + GST + STT on sells."""
    fees = BROKER + EXCH * price
    return half_spread + fees * (1 + GST) + (STT_SELL * price if sell else 0)


def section(t):
    print("\n" + "=" * 100 + "\n" + t + "\n" + "=" * 100, flush=True)


# ------------------------------------------------------------------------------------------------ data
idx = {}
for r in rows("select ts::date, open, high, low, close from market_bars where symbol='NIFTY_50' and timeframe='day' order by ts"):
    idx[dt.date.fromisoformat(r[0])] = tuple(map(float, r[1:5]))
vix = {dt.date.fromisoformat(r[0]): float(r[1]) for r in rows(
    "select ts::date, close from market_bars where symbol='INDIA_VIX' and timeframe='day' order by ts")}
days = sorted(idx)
pos = {d: i for i, d in enumerate(days)}


def tdte(t, e):
    """Trading days from t to expiry e (0 on expiry day); None if e not a stored trading day."""
    return pos[e] - pos[t] if e in pos and t in pos else None


def vix_on(d):
    return vix.get(d)


# bhavcopy, near expiries only
bh = defaultdict(dict)   # (date, expiry) -> {(strike, type): (open, close, oi, vol)}
for r in rows("""select trade_date, expiry, strike, option_type, open, close, oi, volume from fo_bhavcopy
                 where symbol='NIFTY' and option_type in ('CE','PE') and expiry - trade_date <= 45 and close > 0"""):
    d, e = dt.date.fromisoformat(r[0]), dt.date.fromisoformat(r[1])
    bh[(d, e)][(int(float(r[2])), r[3])] = (float(r[4] or 0), float(r[5]), float(r[6] or 0), float(r[7] or 0))
expiries_by_day = defaultdict(list)
for (d, e) in bh:
    expiries_by_day[d].append(e)
for d in expiries_by_day:
    expiries_by_day[d].sort()

section("A. DATA COVERAGE AND QUALITY")
print(f"  NIFTY day bars {days[0]} .. {days[-1]} ({len(days)} days); VIX days {len(vix)}")
bdays = sorted({d for d, _ in bh})
allexp = sorted({e for _, e in bh})
usable_exp = [e for e in allexp if e in idx]
print(f"  NIFTY option bhavcopy {bdays[0] if bdays else None} .. {bdays[-1] if bdays else None} ({len(bdays)} days, {len(allexp)} expiries, "
      f"{len(usable_exp)} with a stored index close on expiry day)")
by_year = defaultdict(set)
for e in usable_exp:
    by_year[e.year].add(e)
print("  usable expiries by year: " + ", ".join(f"{y}: {len(v)}" for y, v in sorted(by_year.items())))
mb = rows("select min(ts), max(ts), count(*) from market_bars where symbol='NIFTY_50' and timeframe='minute'")[0]
print(f"  NIFTY minute bars {mb[0]} .. {mb[1]} ({mb[2]} rows)")
sq = rows("select underlying, min(ts), max(ts), count(distinct ts::date), count(*) from option_quote_snapshots group by underlying")
for r in sq:
    print(f"  recorded quotes {r[0]}: {r[1]} .. {r[2]} ({r[3]} days, {r[4]} rows)")

# recorded quotes (NIFTY), minute spot
snap = defaultdict(dict)   # ts -> {(expiry, strike, type): (bid, ask, ltp)}
for r in rows("""select ts, expiry, strike, option_type, bid, ask, ltp from option_quote_snapshots
                 where underlying='NIFTY' and bid > 0 and ask > 0 and ask >= bid"""):
    snap[dt.datetime.fromisoformat(r[0])][(dt.date.fromisoformat(r[1]), int(r[2]), r[3])] = (float(r[4]), float(r[5]), float(r[6] or 0))
spot_min = {}
if snap:
    lo = min(snap).strftime("%Y-%m-%d")
    for r in rows(f"select ts, close from market_bars where symbol='NIFTY_50' and timeframe='minute' and ts >= '{lo}' order by ts"):
        spot_min[dt.datetime.fromisoformat(r[0])] = float(r[1])
print(f"  recorded NIFTY quote minutes {len(snap)}, with spot {sum(1 for t in snap if t.replace(second=0) in spot_min)}")

# quality: bhavcopy open vs first recorded mid, bhavcopy close vs last recorded mid
qo, qc = [], []
for d in sorted({t.date() for t in snap}):
    ts_d = sorted(t for t in snap if t.date() == d)
    first = [t for t in ts_d if t.time() <= dt.time(9, 20)]
    last = [t for t in ts_d if t.time() >= dt.time(15, 25)]
    for e in expiries_by_day.get(d, [])[:2]:
        b = bh[(d, e)]
        for (k, ty), (o, c, oi, v) in b.items():
            if v <= 0:
                continue
            if first:
                q = snap[first[0]].get((e, k, ty))
                if q and o > 5:
                    qo.append(o / ((q[0] + q[1]) / 2) - 1)
            if last:
                q = snap[last[-1]].get((e, k, ty))
                if q and c > 5:
                    qc.append(c / ((q[0] + q[1]) / 2) - 1)
if qo:
    print(f"  bhavcopy OPEN vs first recorded mid (<=09:20): n={len(qo)} median {st.median(qo):+.2%} mean {st.mean(qo):+.2%} "
          f"|diff|>5%: {sum(abs(x) > 0.05 for x in qo) / len(qo):.0%}")
if qc:
    print(f"  bhavcopy CLOSE vs last recorded mid (>=15:25): n={len(qc)} median {st.median(qc):+.2%} mean {st.mean(qc):+.2%} "
          f"|diff|>5%: {sum(abs(x) > 0.05 for x in qc) / len(qc):.0%}")

# ------------------------------------------------------------------------------------------------ B. spreads
section("B. REAL BID-ASK SPREADS (recorded NIFTY quotes): median spread as % of mid")
mbk = [(0, 0.005), (0.005, 0.01), (0.01, 0.02), (0.02, 0.03), (0.03, 0.06)]
slots = [("09:15-09:30", dt.time(9, 15), dt.time(9, 30)), ("09:30-11:30", dt.time(9, 30), dt.time(11, 30)),
         ("11:30-14:00", dt.time(11, 30), dt.time(14, 0)), ("14:00-15:00", dt.time(14, 0), dt.time(15, 0)),
         ("15:00-15:30", dt.time(15, 0), dt.time(15, 31))]
sp = defaultdict(list)
spabs = defaultdict(list)
for t, qs in snap.items():
    s = spot_min.get(t.replace(second=0))
    if not s:
        continue
    sl = next((n for n, a, b in slots if a <= t.time() < b), None)
    for (e, k, ty), (bid, ask, ltp) in qs.items():
        mid = (bid + ask) / 2
        if mid < 2:
            continue
        m = abs(k / s - 1)
        mb_ = next((i for i, (a, b) in enumerate(mbk) if a <= m < b), None)
        if mb_ is None or sl is None:
            continue
        dte = "expiry day" if e == t.date() else "1+ days"
        sp[(dte, mb_, sl)].append((ask - bid) / mid)
        spabs[(dte, mb_)].append(ask - bid)
SPREAD = {}
for dte in ("1+ days", "expiry day"):
    print(f"  {dte}:")
    for i, (a, b) in enumerate(mbk):
        cells = []
        for n, _, _ in slots:
            v = sp.get((dte, i, n))
            cells.append(f"{n} {st.median(v):6.2%} (n={len(v)})" if v and len(v) >= 20 else f"{n}    -   ")
            if v and len(v) >= 20:
                SPREAD[(dte, i, n)] = st.median(v)
        print(f"    |K/S-1| {a:.1%}-{b:.1%}: " + " | ".join(cells))


def half_spread(price, m, slot="09:30-11:30", dte="1+ days"):
    """Half the median recorded spread for this moneyness / time; fallback 1% of price; at least half a tick."""
    i = next((j for j, (a, b) in enumerate(mbk) if a <= abs(m) < b), len(mbk) - 1)
    f = SPREAD.get((dte, i, slot)) or SPREAD.get(("1+ days", i, slot)) or SPREAD.get(("1+ days", i, "09:30-11:30")) or 0.02
    return max(0.05, f * price / 2)   # at least one tick (0.05) on each side of the spread


# ------------------------------------------------------------------------------------------------ C. day vs night
section("C. DAY vs NIGHT: short ATM straddle (nearest weekly), delta-hedged with the index, per Rs of straddle")
print("  Hypothesis (Muravyev & Ni 2020, US): option holders lose overnight, not intraday -> sellers earn at night.")
print("  night = sell at close t, buy at open t+1; day = sell at open t+1, buy at close t+1. Same strike both legs.")
night, dayr, nightn, dayn = [], [], [], []
rec_c = []
for i, d in enumerate(days[:-1]):
    d1 = days[i + 1]
    for e in expiries_by_day.get(d, []):
        if tdte(d1, e) is None or tdte(d1, e) < 1:
            continue
        S0 = idx[d][3]
        o1, c1 = idx[d1][0], idx[d1][3]
        K = int(round(S0 / STEP) * STEP)
        a, b = bh[(d, e)].get((K, "CE")), bh[(d, e)].get((K, "PE"))
        a1, b1 = bh.get((d1, e), {}).get((K, "CE")), bh.get((d1, e), {}).get((K, "PE"))
        if not (a and b and a1 and b1) or min(a[3], b[3], a1[3], b1[3]) <= 0 or min(a1[0], b1[0]) <= 0:
            break
        v = (vix_on(d) or 15) / 100
        T = max(1, (e - d).days) / 365
        d1v = (math.log(S0 / K) + 0.5 * v * v * T) / (v * math.sqrt(T))
        delta = 2 * ncdf(d1v) - 1          # straddle delta
        st0 = a[1] + b[1]
        so1 = a1[0] + b1[0]
        sc1 = a1[1] + b1[1]
        # seller P&L, hedged: short straddle has -delta; hold +delta of index
        pn = (st0 - so1) + delta * (o1 - S0)
        pdy = (so1 - sc1) + delta * (c1 - o1)
        # costs: entering and leaving both legs; night exits at the open (09:15-09:30 spreads), day enters there
        cn = sum(leg_cost(p, half_spread(p, K / S0 - 1, "15:00-15:30"), True) for p in (a[1], b[1])) + \
             sum(leg_cost(p, half_spread(p, K / S0 - 1, "09:15-09:30"), False) for p in (a1[0], b1[0]))
        cd = sum(leg_cost(p, half_spread(p, K / S0 - 1, "09:15-09:30"), True) for p in (a1[0], b1[0])) + \
             sum(leg_cost(p, half_spread(p, K / S0 - 1, "15:00-15:30"), False) for p in (a1[1], b1[1]))
        night.append(pn / st0)
        dayr.append(pdy / st0)
        nightn.append((pn - cn) / st0)
        dayn.append((pdy - cd) / st0)
        rec_c.append((d, (d1 - d).days, tdte(d1, e), pn / st0, (pn - cn) / st0, pdy / st0, st0))
        break


def line(name, xs):
    if not xs:
        print(f"  {name:<52} no data")
        return
    print(f"  {name:<52} n={len(xs):4d} mean {st.mean(xs):+.3%} median {st.median(xs):+.3%} win {sum(x > 0 for x in xs) / len(xs):5.1%} "
          f"t={tstat(xs):5.2f} worst {min(xs):+.2%}")


line("night seller, gross", night)
line("day seller, gross", dayr)
line("night seller, after spreads+charges", nightn)
line("day seller, after spreads+charges", dayn)
if rec_c:
    half = len(rec_c) // 2
    line("night seller net, first half of dates", [r[4] for r in rec_c[:half]])
    line("night seller net, second half of dates", [r[4] for r in rec_c[half:]])
    for y in sorted({r[0].year for r in rec_c}):
        line(f"night seller net {y}", [r[4] for r in rec_c if r[0].year == y])
    line("night seller net, weekday nights (1 calendar day)", [r[4] for r in rec_c if r[1] == 1])
    line("night seller net, weekends/holidays (2+ days)", [r[4] for r in rec_c if r[1] >= 2])
    for k in (1, 2, 3):
        line(f"night seller net, {k} trading day(s) left after the night", [r[4] for r in rec_c if r[2] == k])
    line("night seller net, 4+ trading days left", [r[4] for r in rec_c if r[2] >= 4])
    xs = sorted(r[4] for r in rec_c)
    k5 = max(1, len(xs) // 20)
    print(f"  tail: worst 5% of nights average {st.mean(xs[:k5]):+.2%}; they take back "
          f"{-sum(xs[:k5]) / max(1e-9, sum(x for x in xs if x > 0)):.0%} of all winning nights")

# ------------------------------------------------------------------------------------------------ D. payoff per rupee
section("D. WHAT OPTIONS PAY AT EXPIRY PER RUPEE OF PRICE (bhavcopy close, held to settlement)")
print("  moneyness in expected moves: z = ln(K/S) / (VIX * sqrt(calendar days/365)); OTM side only; one cluster per expiry")
zb = [(0, 0.25), (0.25, 0.5), (0.5, 1.0), (1.0, 1.5), (1.5, 2.0), (2.0, 3.0)]
db = [(1, 1), (2, 2), (3, 4), (5, 9), (10, 25)]
cells = defaultdict(lambda: defaultdict(lambda: [0.0, 0.0, 0.0, 0]))   # (type, zb, db) -> expiry -> [payoff, price, seller_net, n]
for (d, e), book in bh.items():
    n = tdte(d, e)
    if n is None or n < 1 or e not in idx or d not in idx:
        continue
    S, SE = idx[d][3], idx[e][3]
    v = vix_on(d)
    if not v:
        continue
    em = v / 100 * math.sqrt(max(1, (e - d).days) / 365)
    di = next((j for j, (a, b) in enumerate(db) if a <= n <= b), None)
    if di is None:
        continue
    for (k, ty), (o, c, oi, vol) in book.items():
        if vol <= 0 or c < 0.5:
            continue
        z = math.log(k / S) / em
        if (ty == "CE" and z < 0) or (ty == "PE" and z > 0):
            continue
        zi = next((j for j, (a, b) in enumerate(zb) if a <= abs(z) < b), None)
        if zi is None:
            continue
        pay = max(0.0, SE - k) if ty == "CE" else max(0.0, k - SE)
        hs = half_spread(c, k / S - 1, "15:00-15:30")
        sell_net = (c - leg_cost(c, hs, True)) - pay
        cell = cells[(ty, zi, di)][e]
        cell[0] += pay
        cell[1] += c
        cell[2] += sell_net
        cell[3] += 1
exp_sorted = sorted({e for c in cells.values() for e in c})
cut = exp_sorted[len(exp_sorted) // 2] if exp_sorted else None
print(f"  buyer gets back Rs X per Rs 1 (90% CI by expiry); seller margin after spread+charges; halves split at expiry {cut}")
for ty in ("PE", "CE"):
    print(f"  {ty} (OTM {'below' if ty == 'PE' else 'above'} spot)")
    for zi, (za, zb_) in enumerate(zb):
        for di, (da, dbb) in enumerate(db):
            c = cells.get((ty, zi, di))
            if not c or len(c) < 8:
                continue
            g = [(x[0], x[1]) for x in c.values()]
            pay, price = sum(x[0] for x in g), sum(x[1] for x in g)
            lo, hi = boot_ratio(g)
            net = sum(x[2] for x in c.values()) / price
            h1 = [(x[0], x[1]) for e, x in c.items() if e < cut]
            h2 = [(x[0], x[1]) for e, x in c.items() if e >= cut]
            r1 = sum(a for a, _ in h1) / max(1e-9, sum(b for _, b in h1))
            r2 = sum(a for a, _ in h2) / max(1e-9, sum(b for _, b in h2))
            worst = max((x[0] - x[1]) / max(1e-9, x[1]) for x in c.values())
            print(f"    z {za:.2f}-{zb_:.2f} dte {da}-{dbb}: expiries {len(c):3d} options {sum(x[3] for x in c.values()):6d} "
                  f"pays {pay / price:5.2f} [{lo:4.2f},{hi:4.2f}] halves {r1:4.2f}/{r2:4.2f} seller net {net:+6.1%} "
                  f"worst expiry (buyer) {worst:+6.0%}")

# ------------------------------------------------------------------------------------------------ E. weekend
section("E. WEEKEND / HOLIDAY: ATM straddle close->close, same strike, delta-hedged, seller view (gross, % of straddle)")
gaps = defaultdict(list)
for i, d in enumerate(days[:-1]):
    d1 = days[i + 1]
    for e in expiries_by_day.get(d, []):
        if tdte(d1, e) is None or tdte(d1, e) < 1:
            continue
        S0, S1 = idx[d][3], idx[d1][3]
        K = int(round(S0 / STEP) * STEP)
        a, b = bh[(d, e)].get((K, "CE")), bh[(d, e)].get((K, "PE"))
        a1, b1 = bh.get((d1, e), {}).get((K, "CE")), bh.get((d1, e), {}).get((K, "PE"))
        if not (a and b and a1 and b1) or min(a[3], b[3], a1[3], b1[3]) <= 0:
            break
        v = (vix_on(d) or 15) / 100
        T = max(1, (e - d).days) / 365
        delta = 2 * ncdf((math.log(S0 / K) + 0.5 * v * v * T) / (v * math.sqrt(T))) - 1
        p = ((a[1] + b[1]) - (a1[1] + b1[1]) + delta * (S1 - S0)) / (a[1] + b[1])
        cal = (d1 - d).days
        gaps["1 calendar day" if cal == 1 else ("3 (weekend)" if cal == 3 else f"{cal} days")].append(p)
        gaps[f"{tdte(d1, e)} trading day(s) left, cal gap {'1' if cal == 1 else '2+'}"].append(p)
        break
for k in sorted(gaps):
    line(k, gaps[k])

# ------------------------------------------------------------------------------------------------ F. pinning
section("F. EXPIRY PINNING: does settlement drift toward max pain / max open interest?")
pin = defaultdict(list)
for e in usable_exp:
    for back in (1, 2):
        if e not in pos or pos[e] - back < 0:
            continue
        d = days[pos[e] - back]
        book = bh.get((d, e))
        if not book or d not in idx:
            continue
        S, SE = idx[d][3], idx[e][3]
        ks = sorted({k for (k, _) in book if abs(k / S - 1) < 0.05})
        if len(ks) < 10:
            continue
        oi = {(k, t): book[(k, t)][2] for (k, t) in book if k in ks}
        if sum(oi.values()) <= 0:
            continue
        mp = min(ks, key=lambda x: sum(o * (max(0, x - k) if t == "CE" else max(0, k - x)) for (k, t), o in oi.items()))
        moi = max(ks, key=lambda k: oi.get((k, "CE"), 0) + oi.get((k, "PE"), 0))
        for name, tgt in (("max pain", mp), ("max total OI strike", moi)):
            pin[(back, name, "closer")].append(abs(SE - tgt) - abs(SE - S))
            if abs(tgt - S) >= 50:
                pin[(back, name, "dir")].append(1.0 if (tgt - S) * (SE - S) > 0 else 0.0)
            pin[(back, name, "gap")].append(abs(tgt - S))
for back in (1, 2):
    for name in ("max pain", "max total OI strike"):
        c, dr, gp = pin[(back, name, "closer")], pin[(back, name, "dir")], pin[(back, name, "gap")]
        if not c:
            continue
        hit = st.mean(dr) if dr else float("nan")
        zt = (hit - 0.5) / math.sqrt(0.25 / len(dr)) if dr else float("nan")
        print(f"  {back} day(s) before, {name:<20} expiries {len(c):3d} median distance from spot {st.median(gp):5.0f} pts | "
              f"settles closer to it than to spot by {st.mean(c):+6.1f} pts avg (t={tstat(c):5.2f}; negative = pinning) | "
              f"direction right {hit:5.1%} of {len(dr)} (z={zt:4.2f})")

# ------------------------------------------------------------------------------------------------ G. intraday variance
section("G. WHERE THE VARIANCE HAPPENS: share of NIFTY daily variance by session window (minute bars)")
mins = defaultdict(list)
mopen = {}
for r in rows("select ts, close, open from market_bars where symbol='NIFTY_50' and timeframe='minute' order by ts"):
    t = dt.datetime.fromisoformat(r[0])
    mins[t.date()].append((t.time(), float(r[1])))
    if t.time() == dt.time(9, 15):
        mopen[t.date()] = float(r[2])
wins = [("overnight (close->09:15 first price)", None, None), ("09:15-09:45", dt.time(9, 15), dt.time(9, 45)),
        ("09:45-11:30", dt.time(9, 45), dt.time(11, 30)), ("11:30-13:30", dt.time(11, 30), dt.time(13, 30)),
        ("13:30-14:30", dt.time(13, 30), dt.time(14, 30)), ("14:30-15:30", dt.time(14, 30), dt.time(15, 31))]
var = defaultdict(lambda: defaultdict(float))
prev_close = None
for d in sorted(mins):
    seq = sorted(mins[d])
    if len(seq) < 300:
        prev_close = None
        continue
    y = d.year
    if prev_close:
        var[y]["overnight (close->09:15 first price)"] += math.log(seq[0][1] / prev_close) ** 2
    for j in range(1, len(seq)):
        r2 = math.log(seq[j][1] / seq[j - 1][1]) ** 2
        w = next((n for n, a, b in wins[1:] if a <= seq[j][0] < b), None)
        if w:
            var[y][w] += r2
    var[y]["days"] += 1
    prev_close = seq[-1][1]
for y in sorted(var):
    tot = sum(v for k, v in var[y].items() if k != "days")
    print(f"  {y} ({int(var[y]['days'])} days): " + " | ".join(f"{n} {var[y][n] / tot:5.1%}" for n, _, _ in wins))
print("  trading-time shares for reference: 09:15-09:45 8%, 09:45-11:30 28%, 11:30-13:30 32%, 13:30-14:30 16%, 14:30-15:30 16%")

# intraday straddle decay on recorded quotes (descriptive only: few days)
print("\n  recorded quotes: ATM straddle (nearest expiry, 1+ days left) seller P&L per window, delta-hedged, % of straddle")
marks = [dt.time(9, 20), dt.time(9, 45), dt.time(11, 30), dt.time(13, 30), dt.time(14, 30), dt.time(15, 25)]
segs = defaultdict(list)
for d in sorted({t.date() for t in snap}):
    tsd = sorted(t for t in snap if t.date() == d)
    pick = []
    for m in marks:
        c = [t for t in tsd if t.time() >= m]
        pick.append(c[0] if c else None)
    if None in pick or pick[0].time() > dt.time(9, 30):
        continue
    S0 = spot_min.get(pick[0].replace(second=0))
    if not S0:
        continue
    ex = sorted({e for (e, _, _) in snap[pick[0]] if e > d})
    if not ex:
        continue
    e = ex[0]
    K = int(round(S0 / STEP) * STEP)
    vals = []
    for t in pick:
        a, b = snap[t].get((e, K, "CE")), snap[t].get((e, K, "PE"))
        s = spot_min.get(t.replace(second=0))
        vals.append(((a[0] + a[1]) / 2 + (b[0] + b[1]) / 2, s) if a and b and s else None)
    if None in vals:
        continue
    for j in range(len(marks) - 1):
        (p0, s0), (p1, s1) = vals[j], vals[j + 1]
        v = 0.15
        T = max(0.5, (e - d).days) / 365
        delta = 2 * ncdf((math.log(s0 / K) + 0.5 * v * v * T) / (v * math.sqrt(T))) - 1
        segs[f"{marks[j]:%H:%M}-{marks[j + 1]:%H:%M}"].append((p0 - p1 + delta * (s1 - s0)) / vals[0][0])
for k in sorted(segs):
    line(k, segs[k])

# ------------------------------------------------------------------------------------------------ H. iron fly walk-forward
section("H. SHORT IRON FLY HELD TO EXPIRY (defined risk), WALK-FORWARD: rule chosen on first 60% of expiries, judged on last 40%")
trades = []   # (expiry, entry_dte, wing_mult, filter flags..., pnl per unit, max loss per unit)
rv10 = {}
for i, d in enumerate(days):
    if i >= 10:
        rs = [math.log(idx[days[j]][3] / idx[days[j - 1]][3]) for j in range(i - 9, i + 1)]
        rv10[d] = math.sqrt(sum(x * x for x in rs) / len(rs) * 252) * 100
vix_hist = sorted(vix.items())


def vix_pct(d):
    past = [v for x, v in vix_hist if d - dt.timedelta(days=365) <= x < d]
    v = vix.get(d)
    return sum(p < v for p in past) / len(past) if past and v else None


for e in usable_exp:
    for n in (1, 2, 3, 5):
        if pos[e] - n < 0:
            continue
        d = days[pos[e] - n]
        book = bh.get((d, e))
        v = vix_on(d)
        if not book or not v or d not in idx:
            continue
        S, SE = idx[d][3], idx[e][3]
        K = int(round(S / STEP) * STEP)
        a, b = book.get((K, "CE")), book.get((K, "PE"))
        if not a or not b or min(a[3], b[3]) <= 0:
            continue
        em = S * v / 100 * math.sqrt(max(1, (e - d).days) / 365)
        for wm in (1.0, 1.5, 2.0):
            w = max(STEP, int(round(wm * em / STEP)) * STEP)
            wc, wp = book.get((K + w, "CE")), book.get((K - w, "PE"))
            if not wc or not wp or min(wc[3], wp[3]) <= 0:
                continue
            credit = a[1] + b[1] - wc[1] - wp[1]
            cost = sum(leg_cost(p, half_spread(p, kk / S - 1, "15:00-15:30"), sell)
                       for p, kk, sell in ((a[1], K, True), (b[1], K, True), (wc[1], K + w, False), (wp[1], K - w, False)))
            payout = max(0, SE - K) - max(0, SE - K - w) + max(0, K - SE) - max(0, K - w - SE)
            stt_ex = 0.00125 * (max(0, SE - K - w) + max(0, K - w - SE))   # STT on exercised long wings
            pnl = credit - cost - payout - stt_ex
            maxloss = w - credit + cost
            if maxloss <= 0:
                continue
            pct = vix_pct(d)
            trades.append(dict(e=e, n=n, wm=wm, ret=pnl / maxloss, pnl=pnl, ml=maxloss,
                               f_all=True, f_vixhi=pct is not None and pct >= 0.5, f_vixlo=pct is not None and pct < 0.5,
                               f_vrp=d in rv10 and v - rv10[d] >= 2, f_calm=d in rv10 and rv10[d] < v * 0.8))
if trades:
    ex_all = sorted({t["e"] for t in trades})
    split = ex_all[int(len(ex_all) * 0.6)]
    print(f"  {len(ex_all)} expiries; train < {split} <= test. Return = P&L / max loss (capital at risk). Filters decided before looking.")
    grid = []
    for n in (1, 2, 3, 5):
        for wm in (1.0, 1.5, 2.0):
            for f in ("f_all", "f_vixhi", "f_vixlo", "f_vrp", "f_calm"):
                tr = [t["ret"] for t in trades if t["n"] == n and t["wm"] == wm and t[f] and t["e"] < split]
                te = [t["ret"] for t in trades if t["n"] == n and t["wm"] == wm and t[f] and t["e"] >= split]
                if len(tr) >= 15:
                    grid.append((tstat(tr), n, wm, f, tr, te))
    grid.sort(key=lambda g: -g[0] if not math.isnan(g[0]) else 9)
    print(f"  {'entry dte':>9} {'wing':>5} {'filter':>8} | train n  mean  t   | test n  mean   t    win   worst")
    for g in grid:
        tt, n, wm, f, tr, te = g
        print(f"  {n:9d} {wm:5.1f} {f:>8} | {len(tr):4d} {st.mean(tr):+6.1%} {tt:5.2f} | "
              + (f"{len(te):4d} {st.mean(te):+6.1%} {tstat(te):5.2f} {sum(x > 0 for x in te) / len(te):5.0%} {min(te):+6.0%}" if te else "no test data"))
    if grid:
        best = grid[0]
        print(f"  PICKED ON TRAIN: entry {best[1]} day(s) before expiry, wings {best[2]} expected moves, filter {best[3]} -> "
              f"TEST mean {st.mean(best[5]) if best[5] else float('nan'):+.1%} per trade on capital at risk, t={tstat(best[5]):.2f}, n={len(best[5])}")
        print(f"  (with {len(grid)} rules tried, the best train t-stat is expected to look good by chance; only the test column counts)")
# ------------------------------------------------------------------------------------------------ I. credit spreads
section("I. OTM CREDIT SPREADS HELD TO EXPIRY (defined risk): does the OTM-put premium survive as a tradeable spread?")
print("  short leg at z_s expected moves OTM, long leg at z_s + gap; entry at close n trading days before expiry; held to settlement.")
print("  return = P&L / max loss. Train < split <= test (same split as H). Grid fixed in advance: 2 sides x 3 dte x 2 z_s x 2 gaps = 24.")
ivol = defaultdict(dict)    # (d, e) -> {(k,t): volume rank pct within that day/expiry}
for key, book in bh.items():
    vs = sorted(v[3] for v in book.values())
    if vs:
        med = vs[len(vs) // 2]
        ivol[key] = {kk: v[3] >= med for kk, v in book.items()}


def pick(book, S, z, em, ty):
    k = int(round(S * math.exp((-z if ty == "PE" else z) * em) / STEP) * STEP)
    return k, book.get((k, ty))


sp_tr = []
ret_by = lambda: None
for e in usable_exp:
    for n in (2, 3, 5):
        if pos[e] - n < 0:
            continue
        d = days[pos[e] - n]
        book = bh.get((d, e))
        v = vix_on(d)
        if not book or not v or d not in idx:
            continue
        S, SE = idx[d][3], idx[e][3]
        em = v / 100 * math.sqrt(max(1, (e - d).days) / 365)
        trail = idx[d][3] / idx[days[max(0, pos[d] - 63)]][3] - 1
        for ty in ("PE", "CE"):
            for zs in (1.0, 1.5):
                for gap in (1.0, 2.0):
                    ks, a = pick(book, S, zs, em, ty)
                    kl, b = pick(book, S, zs + gap, em, ty)
                    if not a or not b or ks == kl or min(a[3], b[3]) <= 0:
                        continue
                    w = abs(ks - kl)
                    credit = a[1] - b[1]
                    cost = leg_cost(a[1], half_spread(a[1], ks / S - 1, "15:00-15:30"), True) + \
                           leg_cost(b[1], half_spread(b[1], kl / S - 1, "15:00-15:30"), False)
                    if ty == "PE":
                        pay = max(0, ks - SE) - max(0, kl - SE)
                        stt = 0.00125 * max(0, kl - SE)
                    else:
                        pay = max(0, SE - ks) - max(0, SE - kl)
                        stt = 0.00125 * max(0, SE - kl)
                    ml = w - credit + cost
                    if ml <= 0 or credit <= cost:
                        continue
                    pnl = credit - cost - pay - stt
                    sp_tr.append(dict(e=e, d=d, n=n, ty=ty, zs=zs, gap=gap, ret=pnl / ml, pnl=pnl, ml=ml, credit=credit,
                                      liquid=ivol[(d, e)].get((ks, ty), False) and ivol[(d, e)].get((kl, ty), False),
                                      down=trail < 0, vixhi=(vix_pct(d) or 0) >= 0.5, move=SE / S - 1))
if sp_tr:
    ex_all = sorted({t["e"] for t in sp_tr})
    split = ex_all[int(len(ex_all) * 0.6)]
    print(f"  {len(ex_all)} expiries, split at {split}")
    print(f"  {'side':>4} {'dte':>3} {'z_s':>4} {'gap':>4} | train n  mean    t   | test n  mean    t   win  worst | liquid-only test mean t | "
          f"bear-regime (3m return<0) mean t n")
    grid = []
    for ty in ("PE", "CE"):
        for n in (2, 3, 5):
            for zs in (1.0, 1.5):
                for gap in (1.0, 2.0):
                    sel = [t for t in sp_tr if t["ty"] == ty and t["n"] == n and t["zs"] == zs and t["gap"] == gap]
                    tr = [t["ret"] for t in sel if t["e"] < split]
                    te = [t["ret"] for t in sel if t["e"] >= split]
                    lq = [t["ret"] for t in sel if t["e"] >= split and t["liquid"]]
                    bear = [t["ret"] for t in sel if t["down"]]
                    if len(tr) < 15 or len(te) < 10:
                        continue
                    grid.append((tstat(tr), ty, n, zs, gap, sel))
                    print(f"  {ty:>4} {n:3d} {zs:4.1f} {gap:4.1f} | {len(tr):4d} {st.mean(tr):+6.2%} {tstat(tr):5.2f} | {len(te):4d} {st.mean(te):+6.2%} "
                          f"{tstat(te):5.2f} {sum(x > 0 for x in te) / len(te):4.0%} {min(te):+5.0%} | "
                          + (f"{st.mean(lq):+6.2%} {tstat(lq):5.2f}" if len(lq) >= 10 else "   -   ") + " | "
                          + (f"{st.mean(bear):+6.2%} {tstat(bear):5.2f} {len(bear)}" if len(bear) >= 10 else "-"))
    if grid:
        grid.sort(key=lambda g: -g[0])
        best = grid[0]
        sel = best[5]
        te = [t for t in sel if t["e"] >= split]
        print(f"\n  PICKED ON TRAIN: {best[1]} dte {best[2]} z_s {best[3]} gap {best[4]} (train t {best[0]:.2f}) -> TEST n {len(te)} "
              f"mean {st.mean([t['ret'] for t in te]):+.2%} t {tstat([t['ret'] for t in te]):.2f}")
        print("  by year (all expiries, this rule):")
        for y in sorted({t["e"].year for t in sel}):
            r = [t["ret"] for t in sel if t["e"].year == y]
            print(f"    {y}: n {len(r):3d} mean {st.mean(r):+6.2%} win {sum(x > 0 for x in r) / len(r):4.0%} worst {min(r):+5.0%} t {tstat(r):5.2f}")
        # Rs 2 lakh account, risk at most 5% of capital per trade (whole lots), 65 units a lot
        cap = 200000.0
        eq, peak, dd, worst_t = cap, cap, 0.0, 0.0
        for t in sorted(sel, key=lambda t: t["e"]):
            p = LOT * t["pnl"]          # one lot every expiry
            eq += p
            worst_t = min(worst_t, p)
            peak = max(peak, eq)
            dd = min(dd, eq - peak)
        yrs = (sel[-1]["e"] - sel[0]["e"]).days / 365 if sel else 1
        mls = sorted(t["ml"] * LOT for t in sel)
        print(f"  ONE LOT every expiry on a Rs 2L account (max loss per lot median Rs {mls[len(mls) // 2]:,.0f}, largest Rs {mls[-1]:,.0f}): "
              f"end {eq:,.0f} ({(eq / cap - 1) / max(yrs, 0.1):+.1%}/yr on 2L), max drawdown {dd:,.0f}, worst trade {worst_t:,.0f}")
        lossy = sorted(sel, key=lambda t: t["ret"])[:5]
        print("  five worst trades: " + "; ".join(f"{t['e']} entry {t['d']} index move {t['move']:+.1%} ret {t['ret']:+.0%}" for t in lossy))

# ------------------------------------------------------------------------------------------------ J. night vs day on recorded quotes
section("J. NIGHT vs DAY on RECORDED quotes (real bid/ask): short ATM straddle, sell at bid, buy back at ask")
dates = sorted({t.date() for t in snap})
for i in range(len(dates) - 1):
    d, d1 = dates[i], dates[i + 1]
    t0 = max((t for t in snap if t.date() == d and t.time() <= dt.time(15, 25)), default=None)
    t1 = min((t for t in snap if t.date() == d1 and t.time() >= dt.time(9, 20)), default=None)
    t2 = max((t for t in snap if t.date() == d1 and t.time() <= dt.time(15, 25)), default=None)
    if not (t0 and t1 and t2) or t0.time() < dt.time(15, 0):
        continue
    s0, s1, s2 = spot_min.get(t0.replace(second=0)), spot_min.get(t1.replace(second=0)), spot_min.get(t2.replace(second=0))
    if not (s0 and s1 and s2):
        continue
    ex = sorted({e for (e, _, _) in snap[t0] if e > d1})
    if not ex:
        continue
    e = ex[0]
    K = int(round(s0 / STEP) * STEP)
    q = [snap[t].get((e, K, ty)) for t in (t0, t1, t2) for ty in ("CE", "PE")]
    if None in q:
        continue
    mid0 = (q[0][0] + q[0][1] + q[1][0] + q[1][1]) / 2
    night_exec = (q[0][0] + q[1][0]) - (q[2][1] + q[3][1])           # sold at bid 15:25, bought at ask 09:20
    day_exec = (q[2][0] + q[3][0]) - (q[4][1] + q[5][1])
    night_mid = mid0 - (q[2][0] + q[2][1] + q[3][0] + q[3][1]) / 2
    print(f"  {d} -> {d1} exp {e} K {K}: straddle {mid0:7.2f} | index {s0:.0f}->{s1:.0f}->{s2:.0f} | night mid {night_mid / mid0:+6.1%} "
          f"exec {night_exec / mid0:+6.1%} | day exec {day_exec / mid0:+6.1%}")


# ------------------------------------------------------------------------------------------------ K. why overnight variance rose
section("K. WHY DID OVERNIGHT VARIANCE RISE? (absolute levels, data artifacts, robustness, longer history)")
mdays = sorted(d for d in mins if len(mins[d]) >= 300)
yr = defaultdict(lambda: defaultdict(list))
for i in range(1, len(mdays)):
    d, p = mdays[i], mdays[i - 1]
    if (d - p).days > 5:
        continue
    pc = sorted(mins[p])[-1][1]
    seq = sorted(mins[d])
    o = mopen.get(d, seq[0][1])
    on = math.log(o / pc)
    intra = sum(math.log(seq[j][1] / seq[j - 1][1]) ** 2 for j in range(1, len(seq))) + math.log(seq[0][1] / o) ** 2
    y = d.year
    yr[y]["on"].append(on * on)
    yr[y]["in"].append(intra)
    yr[y]["onr"].append(on)
    yr[y]["oc"].append(math.log(seq[-1][1] / o))
    yr[y]["mon"].append(d.weekday() == 0)
    yr[y]["stale"].append(abs(o / pc - 1) < 1e-6)
    yr[y]["firstmin"].append(math.log(seq[0][1] / o) ** 2)
for y in sorted(yr):
    a = yr[y]
    n = len(a["on"])
    if n < 20:
        continue
    on_v, in_v = sum(a["on"]) * 252 / n, sum(a["in"]) * 252 / n
    srt = sorted(a["on"], reverse=True)
    share_x5 = sum(srt[5:]) / (sum(srt[5:]) + sum(a["in"]))
    med_share = st.median(a["on"]) / (st.median(a["on"]) + st.median(a["in"]))
    mon = [x for x, m in zip(a["on"], a["mon"]) if m]
    oth = [x for x, m in zip(a["on"], a["mon"]) if not m]
    corr = (sum((x - st.mean(a["onr"])) * (z - st.mean(a["oc"])) for x, z in zip(a["onr"], a["oc"])) /
            (n * (st.pstdev(a["onr"]) or 1e-9) * (st.pstdev(a["oc"]) or 1e-9)))
    print(f"  {y} n={n}: annualized vol overnight {math.sqrt(on_v):6.2%} intraday {math.sqrt(in_v):6.2%} | overnight share {on_v / (on_v + in_v):5.1%} "
          f"(without 5 biggest gaps {share_x5:5.1%}, medians {med_share:5.1%}) | Monday gap var x{(st.mean(mon) / st.mean(oth)) if mon and oth else float('nan'):4.2f} "
          f"| open==prev close {sum(a['stale']) / n:5.1%} | first-minute share of intraday {sum(a['firstmin']) / sum(a['in']):5.1%} | gap vs day corr {corr:+.2f}")
print("  cross-check from DAILY bars (independent source, back to 2021): overnight = open/prev close, day = close/open")
dy = defaultdict(lambda: [0.0, 0.0, 0, 0])
for i in range(1, len(days)):
    d, p = days[i], days[i - 1]
    o, c, pc = idx[d][0], idx[d][3], idx[p][3]
    if o <= 0 or pc <= 0:
        continue
    a = dy[d.year]
    a[0] += math.log(o / pc) ** 2
    a[1] += math.log(c / o) ** 2
    a[2] += 1
    a[3] += abs(o / pc - 1) < 1e-6
for y in sorted(dy):
    a = dy[y]
    if a[2] < 20:
        continue
    print(f"    {y} n={a[2]}: overnight share of (gap^2 + open-close^2) {a[0] / (a[0] + a[1]):5.1%} | vol overnight {math.sqrt(a[0] * 252 / a[2]):6.2%} "
          f"day {math.sqrt(a[1] * 252 / a[2]):6.2%} | open==prev close {a[3] / a[2]:5.1%}")

# ------------------------------------------------------------------------------------------------ L. weekly term structure
section("L. WEEKLY TERM STRUCTURE: short front-week ATM straddle vs long next-week (same strike), close t -> close t+1")
print("  idea: the front week's implied vol rich vs the next week's (expiry-week demand) -> the calendar earns next day.")
print("  buckets of the front/back IV ratio are cut on the TRAIN half only; one entry per day; % of the debit paid.")
cal = []
for i, d in enumerate(days[:-1]):
    d1 = days[i + 1]
    ex = [e for e in expiries_by_day.get(d, []) if tdte(d, e) is not None and tdte(d, e) >= 2]
    if len(ex) < 2:
        continue
    f, b = ex[0], ex[1]
    if (b - f).days > 10:
        continue
    S, S1 = idx[d][3], idx[d1][3]
    K_ = int(round(S / STEP) * STEP)
    q = [bh.get((d, f), {}).get((K_, "CE")), bh.get((d, f), {}).get((K_, "PE")), bh.get((d, b), {}).get((K_, "CE")), bh.get((d, b), {}).get((K_, "PE"))]
    q1 = [bh.get((d1, f), {}).get((K_, "CE")), bh.get((d1, f), {}).get((K_, "PE")), bh.get((d1, b), {}).get((K_, "CE")), bh.get((d1, b), {}).get((K_, "PE"))]
    if None in q or None in q1 or min(x[3] for x in q + q1) <= 0:
        continue

    def iv(price, T):
        lo, hi = 0.01, 2.0
        for _ in range(60):
            m = (lo + hi) / 2
            d1v = (math.log(S / K_) + 0.5 * m * m * T) / (m * math.sqrt(T))
            c = S * ncdf(d1v) - K_ * ncdf(d1v - m * math.sqrt(T))
            p_ = c - S + K_
            if c + p_ > price:
                hi = m
            else:
                lo = m
        return (lo + hi) / 2
    Tf, Tb = max(1, (f - d).days) / 365, max(1, (b - d).days) / 365
    ivf, ivb = iv(q[0][1] + q[1][1], Tf), iv(q[2][1] + q[3][1], Tb)
    debit = (q[2][1] + q[3][1]) - (q[0][1] + q[1][1])
    if debit <= 0:
        continue
    val1 = (q1[2][1] + q1[3][1]) - (q1[0][1] + q1[1][1])
    cost = sum(leg_cost(x[1], half_spread(x[1], 0, "15:00-15:30"), sell) for x, sell in ((q[0], True), (q[1], True), (q[2], False), (q[3], False)))
    cost += sum(leg_cost(x[1], half_spread(x[1], 0, "15:00-15:30"), sell) for x, sell in ((q1[0], False), (q1[1], False), (q1[2], True), (q1[3], True)))
    cal.append((d, ivf / ivb, (val1 - debit) / debit, (val1 - debit - cost) / debit, tdte(d, f), abs(S1 / S - 1)))
if cal:
    half = len(cal) // 2
    rs = sorted(c[1] for c in cal[:half])
    c1, c2 = rs[len(rs) // 3], rs[2 * len(rs) // 3]
    print(f"  {len(cal)} days; ratio terciles from train: {c1:.3f} / {c2:.3f}")
    for name, lo, hi in (("ratio low (front cheap)", 0, c1), ("ratio mid", c1, c2), ("ratio high (front rich)", c2, 99)):
        tr = [c[3] for c in cal[:half] if lo <= c[1] < hi]
        te = [c[3] for c in cal[half:] if lo <= c[1] < hi]
        line(f"{name} TRAIN net", tr)
        line(f"{name} TEST net", te)
    line("all days net", [c[3] for c in cal])
    line("all days gross", [c[2] for c in cal])
    big = [c[3] for c in cal if c[5] > 0.01]
    line("days the index moved > 1% (tail check)", big)

print("\nDONE")
