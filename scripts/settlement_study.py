#!/usr/bin/env python3
"""Expiry settlement-gap study on the server's stored NIFTY minute bars (read-only).

NIFTY's official close (the index options' final settlement price) is a weighted average of the last
30 minutes (15:00-15:30), not the last trade. Late in the session the live index can be far from where
settlement will land. This measures, for every day with minute data:
  - how far the live index at 15:10 / 15:15 / 15:20 / 15:25 is from the official close, and
  - how far a simple estimate is: running average of 15:00..now, the current price for the rest.
If the estimate is much closer than the live price, options still priced off the live index near the
close are mispriced against what they will settle at.
Reads market_bars through psql (PG* environment variables).
"""
import csv, datetime as dt, io, statistics as st, subprocess
from collections import defaultdict


def rows(sql):
    out = subprocess.run(["psql", "-X", "-At", "-c", f"COPY ({sql}) TO STDOUT WITH CSV"], capture_output=True, text=True, check=True).stdout
    return list(csv.reader(io.StringIO(out)))


close = {dt.date.fromisoformat(r[0][:10]): float(r[1]) for r in rows(
    "select ts, close from market_bars where symbol='NIFTY_50' and timeframe='day' order by ts")}
mins = defaultdict(dict)
for r in rows("select ts, close from market_bars where symbol='NIFTY_50' and timeframe='minute' "
              "and ts::time >= '14:55' order by ts"):
    t = dt.datetime.fromisoformat(r[0])
    mins[t.date()][t.hour * 60 + t.minute] = float(r[1])

START = 15 * 60  # 15:00
days = [d for d in sorted(mins) if d in close and all(m in mins[d] for m in range(START, START + 30))]
print(f"days with full 15:00-15:29 minute data and an official close: {len(days)} ({days[0] if days else '-'} -> {days[-1] if days else '-'})")


def expiry_day(d):
    """NIFTY weekly expiry weekday: Thursday until Aug 2025, Tuesday from Sep 2025 (holiday shifts ignored)."""
    return d.weekday() == (1 if d >= dt.date(2025, 9, 1) else 3)


def pctl(xs, q):
    xs = sorted(xs)
    return xs[min(len(xs) - 1, int(q * len(xs)))] if xs else float("nan")


# check the 30-minute average itself first: how close is a plain time-average of minute closes to the official close?
avg_err = [abs(st.mean(mins[d][m] for m in range(START, START + 30)) - close[d]) for d in days]
last_err = [abs(mins[d][START + 29] - close[d]) for d in days]
print(f"\n== does the official close = average of 15:00-15:29 minute closes? (points)")
print(f"   |time-average - close|: median {st.median(avg_err):.2f}  90% {pctl(avg_err, .9):.2f}  max {max(avg_err):.2f}")
print(f"   |15:29 last  - close|: median {st.median(last_err):.2f}  90% {pctl(last_err, .9):.2f}  max {max(last_err):.2f}")

for label, subset in (("all days", days), ("expiry days", [d for d in days if expiry_day(d)])):
    print(f"\n== {label} ({len(subset)}): distance to the official close, NIFTY points")
    print("   time  | live index: median  75%   90%   max  | estimate: median  75%   90%   max | live>=20pt & est<=5pt")
    for at in (10, 15, 20, 25):
        m = START + at
        live, est, both = [], [], 0
        for d in subset:
            seen = [mins[d][k] for k in range(START, m + 1)]
            f = (m + 1 - START) / 30
            e = st.mean(seen) * f + mins[d][m] * (1 - f)
            li, es = abs(mins[d][m] - close[d]), abs(e - close[d])
            live.append(li)
            est.append(es)
            both += li >= 20 and es <= 5
        print(f"   15:{at:02d} |  {st.median(live):6.1f} {pctl(live, .75):5.1f} {pctl(live, .9):5.1f} {max(live):5.1f}  |"
              f"  {st.median(est):6.1f} {pctl(est, .75):5.1f} {pctl(est, .9):5.1f} {max(est):5.1f} | {both} days ({both / max(1, len(subset)):.0%})")

# what an at-the-money option priced off the live index would be off by: about delta 0.5 x (live - settlement)
print("\n== expiry days: at 15:20, the live-vs-estimate gap (an ATM option priced off the live index is off by ~half of it)")
gaps = []
for d in (x for x in days if expiry_day(x)):
    m = START + 20
    seen = [mins[d][k] for k in range(START, m + 1)]
    f = (m + 1 - START) / 30
    e = st.mean(seen) * f + mins[d][m] * (1 - f)
    gaps.append((abs(mins[d][m] - e), d, mins[d][m] - e, close[d] - e))
gaps.sort(reverse=True)
for g, d, signed, err in gaps[:12]:
    print(f"   {d}  live - estimate {signed:+7.1f} pt   close - estimate {err:+6.1f} pt")
if gaps:
    print(f"   days with |live - estimate| >= 10 pt: {sum(g[0] >= 10 for g in gaps)} of {len(gaps)}; >= 20 pt: {sum(g[0] >= 20 for g in gaps)}")
