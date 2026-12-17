#!/usr/bin/env python3
"""Edge lab (read-only, market data only): a fresh search for sources of edge outside options/expiry/arbitrage.
Every test states its mechanism and its pass rule BEFORE looking at the data. Reads through psql (PG* env).

  E0. inventory: which ETFs / stocks / minute data actually exist, and how liquid they are
  E1. NIFTYBEES vs the NIFTY 50 index: does the ETF's premium/discount revert by more than costs?
  E2. same-index ETF pairs (two Nifty ETFs, two gold ETFs, ...): relative mispricing between ETFs holding the same thing
  E3. turn-of-month (salary/SIP/institutional month-start inflows) on NIFTYBEES, 10 years
  E4. liquidity-driven reversal: large idiosyncratic one-day drops in F&O stocks, quiet vs high volume
  E5. intraday: first-half-hour vs last-half-hour (late-day rebalancing), and opening-gap fade, NIFTY minute bars
  E6. delivery spikes (institutional order splitting): does heavy delivery buying continue?

Pass rule for every test (fixed in advance): net of costs, mean > 0 in BOTH halves of the sample (train/test by date),
t >= 2 on the whole sample, and the worst case fits a Rs 2L account. Anything else is rejected.
"""
import csv, datetime as dt, io, math, statistics as st, subprocess, traceback, re
from collections import defaultdict


def rows(sql):
    out = subprocess.run(["psql", "-X", "-At", "-c", f"COPY ({sql}) TO STDOUT WITH CSV"], capture_output=True, text=True)
    if out.returncode != 0:
        raise RuntimeError(out.stderr.strip()[:300])
    return list(csv.reader(io.StringIO(out.stdout)))


def section(t):
    print("\n" + "=" * 100 + "\n" + t + "\n" + "=" * 100, flush=True)


def pct(xs, q):
    s = sorted(xs)
    return s[min(len(s) - 1, int(q * len(s)))] if s else float("nan")


def tstat(xs):
    if len(xs) < 3:
        return float("nan")
    sd = st.pstdev(xs)
    return st.mean(xs) / sd * math.sqrt(len(xs)) if sd > 0 else float("nan")


def summ(xs, unit=1e4, lab="bps"):
    """n, mean, t, win, worst, best in `lab` units"""
    if not xs:
        return "n 0"
    return (f"n {len(xs):4d} mean {st.mean(xs)*unit:+7.1f} {lab} t {tstat(xs):+5.2f} win {sum(x > 0 for x in xs)/len(xs):4.0%} "
            f"worst {min(xs)*unit:+7.1f} best {max(xs)*unit:+7.1f}")


def halves(pairs):
    """pairs = [(date, x)] -> (first half xs, second half xs) split at the median date"""
    if not pairs:
        return [], []
    ds = sorted(d for d, _ in pairs)
    mid = ds[len(ds) // 2]
    return [x for d, x in pairs if d < mid], [x for d, x in pairs if d >= mid]


def verdict(pairs, cost):
    """apply the fixed pass rule to net returns"""
    net = [x - cost for _, x in pairs]
    a, b = halves([(d, x - cost) for d, x in pairs])
    ok = len(net) >= 20 and a and b and st.mean(a) > 0 and st.mean(b) > 0 and tstat(net) >= 2
    return ("PASS" if ok else "REJECT"), net, a, b


def report(name, pairs, cost, unit=1e4, lab="bps"):
    v, net, a, b = verdict(pairs, cost)
    print(f"  {name}")
    print(f"     gross {summ([x for _, x in pairs], unit, lab)}")
    print(f"     net   {summ(net, unit, lab)}   (cost {cost*unit:.1f} {lab} per trade)")
    print(f"     halves net: first {st.mean(a)*unit if a else float('nan'):+.1f} (t {tstat(a):+.2f}, n {len(a)}) | "
          f"second {st.mean(b)*unit if b else float('nan'):+.1f} (t {tstat(b):+.2f}, n {len(b)})  -> {v}")
    return v


def run(fn):
    try:
        fn()
    except Exception:
        print("  SECTION FAILED:\n" + traceback.format_exc()[-1500:])


def dayb(symbol):
    return [(dt.date.fromisoformat(r[0]), float(r[1]), float(r[2]), float(r[3]), float(r[4]), int(float(r[5])))
            for r in rows(f"select ts::date, open, high, low, close, volume from market_bars "
                          f"where symbol='{symbol}' and timeframe='day' order by ts")]


# costs (Zerodha, Dec 2026 schedule), as a share of value
ETF_LEG = 0.00003 + 0.00002            # exchange + SEBI + GST, each leg
ETF_BUY_STAMP = 0.00015
ETF_SELL_STT = 0.00001                 # equity ETFs: 0.001% on sale; gold/silver ETFs: none (ignored, conservative)
ETF_ROUND = 2 * ETF_LEG + ETF_BUY_STAMP + ETF_SELL_STT          # ~0.026% before spread
EQ_DELIVERY_ROUND = 0.001 * 2 + 0.00015 + 2 * 0.00004 + 0.0004  # STT both sides, stamp, fees, DP 15.34 on ~40k
MIS_ETF_ROUND = 0.0003 * 2 + 0.00001 + 0.00003 * 2              # 0.03% brokerage cap each side, STT, fees

DELIV = {}   # symbol -> list of (date, close, prev_close, qty, deliv_qty, deliv_pct)


def load_delivery():
    if DELIV:
        return
    for r in rows("select symbol, trade_date, close_price, prev_close, total_qty, deliv_qty, deliv_pct from nse_delivery_data "
                  "where close_price > 0 and prev_close > 0 order by symbol, trade_date"):
        try:
            DELIV.setdefault(r[0], []).append((dt.date.fromisoformat(r[1]), float(r[2]), float(r[3]),
                                               int(r[4] or 0), int(r[5] or 0), float(r[6] or 0)))
        except ValueError:
            pass


# ------------------------------------------------------------------------------------------------ E0
def e0():
    section("E0. INVENTORY: ETFs and liquidity (nse_delivery_data, 2025-2026), minute data")
    load_delivery()
    pat = re.compile(r"(BEES|ETF|IETF|^NIF|NIFTY|SENSEX|GOLD|SILVER|LIQUID|^MON|MAFANG|NASDAQ|HNGSNG|^SETF|^MAS|BSE)")
    etfs = []
    for s, L in DELIV.items():
        if pat.search(s) and len(L) >= 100:
            tv = [c * q for _, c, _, q, _, _ in L]
            etfs.append((st.median(tv), s, len(L), L[-1][1]))
    etfs.sort(reverse=True)
    print(f"  {len(DELIV)} symbols; ETF-like names with >=100 days: {len(etfs)}; top 40 by median traded value:")
    for tv, s, n, px in etfs[:40]:
        print(f"    {s:<14} days {n:3d} last {px:9.2f} median traded Rs {tv/1e7:8.2f} cr/day")
    for r in rows("select symbol, timeframe, count(*), min(ts)::date, max(ts)::date from candle_data "
                  "where symbol in ('NIFTYBEES','NSE:NIFTYBEES','GOLDBEES','BANKBEES','LIQUIDBEES') group by 1,2 order by 1,2"):
        print("    candle_data", r)
    r = rows("select count(distinct symbol), min(ts)::date, max(ts)::date from candle_data where timeframe='1min'")
    print("    candle_data 1min:", r[0] if r else None)


# ------------------------------------------------------------------------------------------------ helpers for ratio tests
def deviation(L, i):
    """deviation of a cumulative log-ratio L at i from its recent level (median of the 10 prior days, drift-adjusted)"""
    if i < 70:
        return None
    base = st.median(L[i - 10:i])
    old = st.median(L[i - 70:i - 60])
    return L[i] - (base + (base - old) / 60 * 5.5)


def ratio_trades(dates, L, k, hold, delay, ok=None):
    """mean-reversion of a log ratio: if deviation <= -k go long the ratio, >= +k short it; enter `delay` days after the
    signal, exit `hold` days later; non-overlapping. Returns [(date, gain)] gross."""
    out, i, n = [], 70, len(L)
    while i < n - delay - hold:
        d = deviation(L, i)
        if d is not None and abs(d) >= k and (ok is None or (ok(i + delay) and ok(i + delay + hold))):
            e = i + delay
            g = (L[e + hold] - L[e]) * (1 if d < 0 else -1)
            out.append((dates[i], g))
            i = e + hold
        else:
            i += 1
    return out


def devstats(L):
    ds = [deviation(L, i) for i in range(70, len(L))]
    ds = [d for d in ds if d is not None]
    if len(ds) < 30:
        return None
    a = ds[:-1]
    b = ds[1:]
    ma, mb = st.mean(a), st.mean(b)
    cov = sum((x - ma) * (y - mb) for x, y in zip(a, b)) / len(a)
    rho = cov / (st.pstdev(a) * st.pstdev(b)) if st.pstdev(a) > 0 and st.pstdev(b) > 0 else float("nan")
    hl = -math.log(2) / math.log(rho) if 0 < rho < 1 else float("nan")
    return st.pstdev(ds), rho, hl, pct([abs(d) for d in ds], 0.95)


# ------------------------------------------------------------------------------------------------ E1
def e1():
    section("E1. NIFTYBEES vs NIFTY 50 INDEX (daily closes)\n"
            "  mechanism: authorised participants arbitrage the ETF to NAV; a retail-heavy ETF can drift to a premium/discount\n"
            "  that closes within days. Executable only as 'buy the ETF when it is cheap' (no cheap short of the index at Rs 2L).")
    e = {d: c for d, _, _, _, c, _ in dayb("NSE:NIFTYBEES")}
    x = {d: c for d, _, _, _, c, _ in dayb("NIFTY_50")}
    common = sorted(set(e) & set(x))
    print(f"  common days {len(common)} {common[0] if common else ''} .. {common[-1] if common else ''}")
    dates, L, acc, dropped = [], [], 0.0, 0
    for p, d in zip(common, common[1:]):
        g = math.log(e[d] / e[p]) - math.log(x[d] / x[p])
        if abs(g) > 0.05:        # unit change / split / bad print
            dropped += 1
            continue
        acc += g
        dates.append(d)
        L.append(acc)
    s = devstats(L)
    if s:
        print(f"  deviation sd {s[0]*1e4:.1f} bps, day-to-day autocorrelation {s[1]:+.2f} (half-life {s[2]:.1f} days), "
              f"95% of |deviation| below {s[3]*1e4:.1f} bps; dropped {dropped} jump days")
    cost = ETF_ROUND + 2 * 0.0001     # plus ~1 bp half-spread each side
    for k in (0.0010, 0.0020, 0.0030):
        for delay in (0, 1):
            tr = ratio_trades(dates, L, k, 1, delay)
            # only the cheap side is executable (buy the ETF); the ratio gain is what the mispricing pays
            cheap = tr
            report(f"|dev| >= {k*1e4:.0f} bps, enter {'same close (optimistic)' if delay == 0 else 'next close'}, hold 1 day: "
                   f"ratio gain", cheap, cost)


# ------------------------------------------------------------------------------------------------ E2
def e2():
    section("E2. SAME-INDEX ETF PAIRS (nse_delivery_data closes, 2025-2026)\n"
            "  mechanism: two ETFs holding the same basket can only diverge if one AMC's creation/redemption is slow or capped\n"
            "  (e.g. the RBI overseas-investment cap on Nasdaq/Hang Seng ETFs). An investor who holds one can swap into the\n"
            "  cheaper one and back. Pairs are found by return correlation >= 0.97 with an anchor; closes are NSE closing\n"
            "  prices (VWAP of the last 30 min), both legs must trade >= Rs 10 lakh that day.")
    load_delivery()
    anchors = [a for a in ("NIFTYBEES", "BANKBEES", "JUNIORBEES", "GOLDBEES", "SILVERBEES", "ITBEES", "PSUBNKBEES",
                           "MON100", "MAFANG", "HNGSNGBEES", "CPSEETF", "SETFNIF50") if a in DELIV]
    rets = {}
    for s, L in DELIV.items():
        if len(L) >= 200:
            rets[s] = {d: math.log(c / pc) for d, c, pc, *_ in L if abs(math.log(c / pc)) < 0.2}
    tval = {s: {d: c * q for d, c, _, q, _, _ in L} for s, L in DELIV.items()}
    seen, results = set(), []
    for a in anchors:
        ra = rets.get(a)
        if not ra:
            continue
        for b, rb in rets.items():
            if b == a or (b, a) in seen:
                continue
            com = sorted(set(ra) & set(rb))
            if len(com) < 200:
                continue
            xa = [ra[d] for d in com]
            xb = [rb[d] for d in com]
            sa, sb = st.pstdev(xa), st.pstdev(xb)
            if sa == 0 or sb == 0:
                continue
            ma, mb = st.mean(xa), st.mean(xb)
            c = sum((p - ma) * (q - mb) for p, q in zip(xa, xb)) / len(xa) / sa / sb
            if c < 0.97 or not (0.8 < sb / sa < 1.25):
                continue
            seen.add((a, b))
            L, acc = [], 0.0
            for d in com:
                acc += rb[d] - ra[d]
                L.append(acc)
            ok = lambda i, com=com, a=a, b=b: tval[a].get(com[i], 0) >= 1e6 and tval[b].get(com[i], 0) >= 1e6
            s = devstats(L)
            if not s:
                continue
            med_b = st.median(tval[b].values())
            # threshold fixed from the FIRST half only: 2 x sd of deviation there
            half = len(L) // 2
            dfirst = [deviation(L, i) for i in range(70, half)]
            dfirst = [d for d in dfirst if d is not None]
            k = 2 * st.pstdev(dfirst) if len(dfirst) > 20 else 2 * s[0]
            tr0 = ratio_trades(com, L, k, 3, 0, ok)
            tr1 = ratio_trades(com, L, k, 3, 1, ok)
            results.append((a, b, c, s, k, med_b, tr0, tr1))
    print(f"  {len(results)} pairs with correlation >= 0.97")
    # cost of a swap there and back: 4 legs, fees + stamp, plus an assumed half-spread of 5 bps per leg on the less liquid one
    for a, b, c, s, k, med_b, tr0, tr1 in sorted(results, key=lambda r: -r[5])[:25]:
        liquid = med_b >= 1e8
        cost = 2 * ETF_ROUND + 4 * (0.0001 if liquid else 0.0005)
        print(f"\n  {b} vs {a}: corr {c:.3f}, deviation sd {s[0]*1e4:.1f} bps, autocorr {s[1]:+.2f}, half-life {s[2]:.1f} d, "
              f"{b} median traded Rs {med_b/1e7:.2f} cr/day, threshold {k*1e4:.0f} bps")
        report("enter same close (optimistic), hold 3 days", tr0, cost)
        report("enter next close (realistic), hold 3 days", tr1, cost)


# ------------------------------------------------------------------------------------------------ E3
def e3():
    section("E3. TURN OF MONTH on NIFTYBEES (2016-2026)\n"
            "  mechanism: salaries, SIP debits (concentrated in the first ~10 days) and month-start institutional allocations\n"
            "  buy at month start; window dressing at month end. Pre-registered window: last trading day + first 3 trading days.")
    b = dayb("NSE:NIFTYBEES")
    r = []
    for p, q in zip(b, b[1:]):
        g = math.log(q[4] / p[4])
        if abs(g) > 0.15:
            continue
        r.append((q[0], g))
    days = [d for d, _ in r]
    pos = {}
    for i, d in enumerate(days):
        # position relative to month start: 1 = first trading day of month; -1 = last trading day of month
        first = i == 0 or days[i - 1].month != d.month
        if first:
            j, n = i, 1
            while j < len(days) and days[j].month == d.month:
                pos.setdefault(days[j], n)
                j += 1
                n += 1
            k = j - 1
            n = -1
            while k >= i:
                pos[days[k]] = (pos[days[k]], n)
                k -= 1
                n -= 1
    inwin = lambda d: pos[d][0] <= 3 or pos[d][1] == -1
    win = [(d, g) for d, g in r if inwin(d)]
    rest = [(d, g) for d, g in r if not inwin(d)]
    print(f"  {len(r)} days {days[0]} .. {days[-1]}")
    print(f"  window days: mean {st.mean([g for _, g in win])*1e4:+.1f} bps/day (n {len(win)}) | other days "
          f"{st.mean([g for _, g in rest])*1e4:+.1f} bps/day (n {len(rest)})")
    for lo in range(-3, 0):
        xs = [g for d, g in r if pos[d][1] == lo]
        print(f"    day {lo:+d}: {summ(xs)}")
    for hi in range(1, 7):
        xs = [g for d, g in r if pos[d][0] == hi]
        print(f"    day +{hi}: {summ(xs)}")
    # one trade per month: hold through the window
    trades, cur, curd = [], 0.0, None
    for d, g in r:
        if inwin(d):
            cur += g
            curd = curd or d
        elif curd:
            trades.append((curd, cur))
            cur, curd = 0.0, None
    cost = ETF_ROUND + 2 * 0.0001
    report("hold NIFTYBEES over the window (one trade a month)", trades, cost)
    # versus simply being in the market on 4 random days: excess over the unconditional mean
    mu = st.mean([g for _, g in r])
    report("same, minus 4 x the average daily return (the market's own drift)", [(d, x - 4 * mu) for d, x in trades], cost)
    print(f"  worst window {min(x for _, x in trades)*100:+.2f}% -> on Rs 2L {min(x for _, x in trades)*2e5:+,.0f}")
    by = defaultdict(list)
    for d, x in trades:
        by[d.year].append(x - cost)
    print("  by year (net, % per window): " + "; ".join(f"{y} {st.mean(v)*100:+.2f} ({len(v)})" for y, v in sorted(by.items())))
    sip = [g for d, g in r if pos[d][0] <= 10]
    oth = [g for d, g in r if pos[d][0] > 10]
    print(f"  days 1-10 of the month {st.mean(sip)*1e4:+.1f} bps/day vs rest {st.mean(oth)*1e4:+.1f} (exploratory, not a test)")


# ------------------------------------------------------------------------------------------------ E4
def e4():
    section("E4. LIQUIDITY-DRIVEN REVERSAL in F&O stocks (daily bars 2016-2026)\n"
            "  mechanism: when a stock is dumped for non-information reasons (fund redemptions, margin calls), whoever absorbs\n"
            "  the selling is paid by a rebound. Without news data, volume is the proxy: a big drop on ordinary volume is more\n"
            "  likely liquidity, a drop on huge volume more likely news (which tends to continue).\n"
            "  CAVEAT: the universe is today's F&O list, so stocks that collapsed and left it are missing -> results are an UPPER bound.")
    mb = dayb("NSE:NIFTYBEES")
    mkt = {d: c for d, _, _, _, c, _ in mb}
    mop = {d: o for d, o, _, _, _, _ in mb}
    md = sorted(mkt)
    mret = {q: math.log(mkt[q] / mkt[p]) for p, q in zip(md, md[1:]) if abs(math.log(mkt[q] / mkt[p])) < 0.15}
    data = defaultdict(list)
    for r in rows("select symbol, ts::date, open, close, volume from market_bars where timeframe='day' and symbol like 'NSE:%' "
                  "and symbol <> 'NSE:NIFTYBEES' order by symbol, ts"):
        data[r[0]].append((dt.date.fromisoformat(r[1]), float(r[2]), float(r[3]), float(r[4])))
    print(f"  {len(data)} stocks")
    sig = defaultdict(list)          # variant -> [(date, gross)]
    worst = []
    for s, B in data.items():
        for i in range(21, len(B) - 6):
            d, o, c, v = B[i]
            pc = B[i - 1][2]
            if pc <= 0 or c <= 0 or d not in mret:
                continue
            r1 = math.log(c / pc)
            if abs(r1) > 0.25:
                continue
            ex = r1 - mret[d]
            if ex > -0.05:
                continue
            av = st.mean(x[3] for x in B[i - 20:i])
            vr = v / av if av > 0 else float("nan")
            kind = "quiet (vol < 2x avg)" if vr < 2 else ("loud (vol >= 4x avg)" if vr >= 4 else "mid (2-4x)")
            for h in (1, 3, 5):
                ex_c = B[i + h][2]
                # realistic: enter at next open
                en = B[i + 1][1]
                if en <= 0:
                    continue
                g_close = math.log(ex_c / c)
                g_open = math.log(ex_c / en) if h > 0 else 0
                m_close = sum(mret.get(B[i + j][0], 0) for j in range(1, h + 1))
                sig[(kind, h, "close")].append((d, g_close - m_close))
                d1, dh = B[i + 1][0], B[i + h][0]
                if d1 in mop and dh in mkt and mop[d1] > 0:
                    sig[(kind, h, "open")].append((d, g_open - math.log(mkt[dh] / mop[d1])))
                if h == 5 and kind.startswith("quiet"):
                    worst.append(g_open)
    cost = EQ_DELIVERY_ROUND + 2 * 0.0005
    print(f"  signal: one-day return at least 5% below NIFTYBEES; returns are market-adjusted (minus NIFTYBEES over the hold)")
    for kind in ("quiet (vol < 2x avg)", "mid (2-4x)", "loud (vol >= 4x avg)"):
        for h in (1, 3, 5):
            for ent in ("close", "open"):
                xs = sig[(kind, h, ent)]
                # collapse same-day signals to one equal-weight basket per day (crash days would otherwise dominate)
                byd = defaultdict(list)
                for d, g in xs:
                    byd[d].append(g)
                basket = [(d, st.mean(v)) for d, v in sorted(byd.items())]
                report(f"{kind}, enter {'same close (optimistic)' if ent == 'close' else 'next open (realistic)'}, hold {h}d "
                       f"[{len(xs)} trades on {len(basket)} days, per-day baskets]", basket, cost)
    if worst:
        print(f"  quiet drops, raw 5-day return from next open: p1 {pct(worst, 0.01)*100:+.1f}% p5 {pct(worst, 0.05)*100:+.1f}% "
              f"worst {min(worst)*100:+.1f}% (one stock, Rs 40k position -> {min(worst)*4e4:+,.0f})")


# ------------------------------------------------------------------------------------------------ E5
def e5():
    section("E5. INTRADAY NIFTY (minute bars since 2023-12): late-day rebalancing and opening-gap fade\n"
            "  mechanism (a): funds/hedgers who must trade before the close push the last half hour in the direction of the\n"
            "  day's first half hour (documented on US index ETFs). (b): overnight gaps overshoot on thin opening liquidity.\n"
            "  Executable with NIFTYBEES intraday (MIS) on Rs 2L; index used as its proxy.")
    day = defaultdict(dict)
    for r in rows("select ts, open, close from market_bars where symbol='NIFTY_50' and timeframe='minute' order by ts"):
        t = dt.datetime.fromisoformat(r[0])
        day[t.date()][t.strftime("%H:%M")] = (float(r[1]), float(r[2]))
    ds = sorted(day)
    print(f"  {len(ds)} days {ds[0]} .. {ds[-1]}")
    a_tr, a_all, b_tr = [], [], defaultdict(list)
    prev_close = None
    for d in ds:
        m = day[d]
        need = ("09:15", "09:44", "14:59", "15:29")
        if all(k in m for k in need) and prev_close:
            p0, p945, p1500, p1529 = m["09:15"][0], m["09:44"][1], m["14:59"][1], m["15:29"][1]
            r1 = math.log(p945 / prev_close)
            rl = math.log(p1529 / p1500)
            a_tr.append((d, rl if r1 > 0 else -rl))
            r1x = math.log(p945 / p0)
            a_all.append((d, rl if r1x > 0 else -rl))
            gap = math.log(p0 / prev_close)
            if abs(gap) >= 0.004 and "09:19" in m:
                e = m["09:19"][1]
                for lab, key in (("10:15", "10:14"), ("12:00", "11:59"), ("15:20", "15:19")):
                    if key in m:
                        g = math.log(m[key][1] / e)
                        b_tr[lab].append((d, -g if gap > 0 else g))
        if "15:29" in day[d]:
            prev_close = day[d]["15:29"][1]
    cost = MIS_ETF_ROUND + 2 * 0.0001
    report("(a) last 30 min in the direction of (prev close -> 09:45)", a_tr, cost)
    report("(a') last 30 min in the direction of (09:15 -> 09:45), gap excluded", a_all, cost)
    for lab in ("10:15", "12:00", "15:20"):
        report(f"(b) fade an opening gap >= 0.4%, enter 09:20, exit {lab}", b_tr[lab], cost)


# ------------------------------------------------------------------------------------------------ E6
def e6():
    section("E6. DELIVERY SPIKES (nse_delivery_data 2025-2026)\n"
            "  mechanism: an institution building a position splits it over days; a day with delivery volume far above normal on\n"
            "  a rising price may mark the start of buying that continues. Entry the NEXT close (delivery data is published after\n"
            "  the close). Universe: median traded value >= Rs 10 cr/day. Returns minus the universe's average that day.")
    load_delivery()
    univ = {}
    for s, L in DELIV.items():
        if len(L) >= 120 and st.median(c * q for _, c, _, q, _, _ in L) >= 1e8:
            univ[s] = L
    avg = defaultdict(list)
    for s, L in univ.items():
        for d, c, pc, *_ in L:
            g = math.log(c / pc)
            if abs(g) < 0.2:
                avg[d].append(g)
    mk = {d: st.mean(v) for d, v in avg.items() if len(v) >= 20}
    print(f"  universe {len(univ)} stocks")
    res = defaultdict(list)
    for s, L in univ.items():
        lr = [math.log(c / pc) if abs(math.log(c / pc)) < 0.2 else 0.0 for _, c, pc, *_ in L]
        for i in range(20, len(L) - 11):
            d, c, pc, q, dq, dp = L[i]
            base = st.median(x[4] for x in L[i - 20:i])
            if base <= 0 or dq < 3 * base:
                continue
            up = lr[i] > 0.01
            dn = lr[i] < -0.01
            if not (up or dn):
                continue
            for h in (5, 10):
                g = sum(lr[i + 2:i + 2 + h]) - sum(mk.get(L[j][0], 0) for j in range(i + 2, i + 2 + h))
                res[("up" if up else "down", h)].append((d, g))
    cost = EQ_DELIVERY_ROUND + 2 * 0.0005
    for k in (("up", 5), ("up", 10), ("down", 5), ("down", 10)):
        xs = res[k]
        byd = defaultdict(list)
        for d, g in xs:
            byd[d].append(g)
        report(f"delivery >= 3x its 20-day median, price {k[0]} > 1%, buy next close, hold {k[1]}d "
               f"[{len(xs)} trades on {len(byd)} days]", [(d, st.mean(v)) for d, v in sorted(byd.items())], cost)


# ------------------------------------------------------------------------------------------------ E7
def e7():
    section("E7. POST-DROP: SURVIVORSHIP CHECK (nse_delivery_data 2025-2026, which still holds stocks that later shrank)\n"
            "  The forward paper test uses the F&O list as it stands each day. Here: the same fixed rule (drop >= 5% below\n"
            "  NIFTYBEES, volume 2-4x its 20-day mean, buy next open, sell 3rd day close) on (a) today's F&O names only and\n"
            "  (b) a point-in-time universe: every stock whose median traded value over the previous 60 days was >= Rs 25 cr.\n"
            "  If (b) is clearly worse than (a), the 2016-2026 backtest was flattered by survivorship. Investigation, not tuning.")
    load_delivery()
    today_fo = {r[0][4:] for r in rows("select distinct symbol from market_bars where timeframe='day' and symbol like 'NSE:%'")}
    nb = {d: (c, pc) for d, c, pc, *_ in DELIV.get("NIFTYBEES", [])}
    opens = defaultdict(dict)
    for r in rows("select symbol, trade_date, open_price from nse_delivery_data where open_price > 0"):
        opens[r[0]][dt.date.fromisoformat(r[1])] = float(r[2])
    res = defaultdict(list)
    for s, L in DELIV.items():
        if s == "NIFTYBEES" or len(L) < 80:
            continue
        for i in range(60, len(L) - 3):
            d, c, pc, q, *_ = L[i]
            if d not in nb:
                continue
            r1 = math.log(c / pc)
            if abs(r1) > 0.25:
                continue
            ex = r1 - math.log(nb[d][0] / nb[d][1])
            if ex > -0.05:
                continue
            avg = st.mean(x[3] for x in L[i - 20:i])
            vr = q / avg if avg > 0 else 0
            if not (2 <= vr < 4):
                continue
            pit = st.median(x[1] * x[3] for x in L[i - 60:i]) >= 2.5e8
            d1, d3 = L[i + 1][0], L[i + 3][0]
            o = opens[s].get(d1)
            if not o:
                continue
            g = math.log(L[i + 3][1] / o)
            # market over the same hold: NIFTYBEES open of d1 is not in this table, so use close(d) -> close(d3)
            m = sum(math.log(nb[x][0] / nb[x][1]) for x in (L[i + 1][0], L[i + 2][0], d3) if x in nb)
            if s in today_fo:
                res["a: today's F&O names"].append((d, g - m))
            if pit:
                res["b: point-in-time liquid universe"].append((d, g - m))
                if s not in today_fo:
                    res["c: in (b) but NOT on today's list (what survivorship hides)"].append((d, g - m))
    cost = EQ_DELIVERY_ROUND + 2 * 0.0005
    for k in sorted(res):
        byd = defaultdict(list)
        for d, g in res[k]:
            byd[d].append(g)
        report(f"{k} [{len(res[k])} trades on {len(byd)} days]", [(d, st.mean(v)) for d, v in sorted(byd.items())], cost)
        xs = [g for _, g in res[k]]
        print(f"     single trades: p5 {pct(xs, 0.05)*100:+.1f}% worst {min(xs)*100:+.1f}%" if xs else "")


# ------------------------------------------------------------------------------------------------ E8
def e8():
    section("E8. POST-DROP IN MARKET CRASHES (daily bars 2016-2026, same fixed rule, market-adjusted and RAW)\n"
            "  stress = NIFTYBEES more than 8% below its 60-day high on the signal day; also named crash windows.")
    mb = dayb("NSE:NIFTYBEES")
    mkt = {d: c for d, _, _, _, c, _ in mb}
    mop = {d: o for d, o, _, _, _, _ in mb}
    md = sorted(mkt)
    dd = {}
    for i, d in enumerate(md):
        hi = max(mkt[x] for x in md[max(0, i - 60):i + 1])
        dd[d] = mkt[d] / hi - 1
    mret = {q: math.log(mkt[q] / mkt[p]) for p, q in zip(md, md[1:])}
    data = defaultdict(list)
    for r in rows("select symbol, ts::date, open, close, volume from market_bars where timeframe='day' and symbol like 'NSE:%' "
                  "and symbol <> 'NSE:NIFTYBEES' order by symbol, ts"):
        data[r[0]].append((dt.date.fromisoformat(r[1]), float(r[2]), float(r[3]), float(r[4])))
    windows = {"covid 2020-02-20..2020-04-30": (dt.date(2020, 2, 20), dt.date(2020, 4, 30)),
               "2022-01-15..2022-06-30": (dt.date(2022, 1, 15), dt.date(2022, 6, 30)),
               "2024-09-27..2025-03-31": (dt.date(2024, 9, 27), dt.date(2025, 3, 31))}
    out = defaultdict(list)
    for s, B in data.items():
        for i in range(21, len(B) - 3):
            d, o, c, v = B[i]
            pc = B[i - 1][2]
            if pc <= 0 or c <= 0 or d not in mret:
                continue
            r1 = math.log(c / pc)
            if abs(r1) > 0.25 or r1 - mret[d] > -0.05:
                continue
            av = st.mean(x[3] for x in B[i - 20:i])
            if not av or not (2 <= v / av < 4):
                continue
            en = B[i + 1][1]
            d1, d3 = B[i + 1][0], B[i + 3][0]
            if en <= 0 or d1 not in mop or d3 not in mkt:
                continue
            raw = math.log(B[i + 3][2] / en)
            adj = raw - math.log(mkt[d3] / mop[d1])
            tags = ["all"]
            if dd.get(d, 0) <= -0.08:
                tags.append("stress (market >8% off 60d high)")
            for w, (a, b) in windows.items():
                if a <= d <= b:
                    tags.append(w)
            for t in tags:
                out[(t, "raw")].append((d, raw))
                out[(t, "adj")].append((d, adj))
    cost = EQ_DELIVERY_ROUND + 2 * 0.0005
    for t in ["all", "stress (market >8% off 60d high)"] + list(windows):
        for kind in ("raw", "adj"):
            xs = out[(t, kind)]
            if not xs:
                print(f"  {t} {kind}: no trades")
                continue
            net = [x - cost for _, x in xs]
            print(f"  {t:<36} {kind}: {summ(net)} | p5 {pct(net, 0.05)*100:+.1f}% -> on Rs 40k {pct(net, 0.05)*4e4:+,.0f}")


for f in (e7, e8):
    run(f)
print("\nTESTS: count every 'PASS/REJECT' line above; with ~40 tests, one PASS at t ~2 is expected by chance alone.")
print("DONE")
