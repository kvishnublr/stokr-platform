#!/usr/bin/env python3
"""Research Batch 1 for a Rs 10 lakh multi-strategy design (mode b1lab). RESEARCH ONLY, no orders, no strategy changes.

Data already stored on the server: NIFTY_50 + INDIA_VIX daily bars (Nov 2021+), NSE F&O bhavcopy (real end-of-day
NIFTY option prices, Dec 2021+), NIFTY_50 minute bars (Dec 2023+). Lot 65 (current) for every year.
RULES FIXED 20 Dec 2026, BEFORE RUNNING. No parameter is tuned; nothing is re-run with other settings.
  Capital       Rs 10,00,000. Risk per trade <= 0.5% (Rs 5,000) contractual max loss, else the trade is not allowed.
  Split         IN = trades closed before 2024-01-01, OUT = 2024-01-01 onwards. Verdicts need BOTH positive.
  Option costs  Rs 20/order (+Rs 20 per long leg exercised), exchange 0.03503%, SEBI Rs 10/cr, GST 18%, stamp 0.003% buy,
                STT 0.15% on sold premium and 0.15% of the intrinsic value of exercised long legs; slippage 1 point per leg.
                Prices = bhavcopy close of that day (a last-trade price, not bid/ask) and strikes must have traded (volume > 0).
  Futures cost  Rs 40 brokerage, STT 0.05% sell, exchange 0.00173% x2, SEBI, stamp 0.002% buy, GST, slippage 1 pt/side.
  T1 FEATURES   Which inputs known at the close predict tomorrow. Volatility features: Spearman rho with next-day |return|;
                "predictive" if same sign IN and OUT and OUT |rho| >= 0.10 with t >= 2. Direction features: hit rate of next-day
                sign; "predictive" if OUT hit is >= 3 points away from 50% with |z| >= 2 and IN is >= 1 point
                away on the same side (a reliable reversal counts too).
  T2 SLEEVE A   Weekly NIFTY iron condor held to expiry. Entry at the close 4 trading days before each weekly expiry; short
                strikes at spot +/- 1 expected move (VIX-based), wings 50 points out (max loss <= Rs 3,250 = 0.33%).
                A0 = every week. A1 = skip if VIX > 25, VIX up > 20% that day, |day move| > 2 daily sigmas, or a Union Budget /
                general-election result date falls before expiry. Wings 100 = info only (max loss can exceed Rs 5,000).
                PASS (A1): OUT total > 0, profit factor >= 1.2, mean-trade t >= 1.5, IN total > 0, max drawdown <= Rs 30,000.
  T3 SLEEVE C   Monthly trend debit spread, real prices. At the close ~20 trading days before the monthly expiry: up if
                close > SMA50 > SMA200 and 20-day return > 0 (buy ATM call, sell ATM+100); down if the mirror (puts);
                else no trade. Held to expiry. PASS: OUT and IN total > 0, profit factor >= 1.3, >= 15 trades.
  T4 INTRADAY   NIFTY index minutes as a futures proxy, 1 lot, flat by 15:15, one trade a day each:
                ORB15 (break of 09:15-09:29 range until 13:00, stop other side), AVG-TREND (10:15 side of the session average
                price and the open, 0.5% stop), AVG-REVERT (fade a 0.6% stretch from the session average 10:00-14:30, target
                the average, 0.4% stop), GAP-FADE (|gap| > 0.5%, fade at 09:20, target previous close, 0.5% stop).
                The index has no volume, so the session average is a time-weighted proxy for VWAP.
                PASS each: total > 0, profit factor >= 1.2, t >= 2, both halves (by date) positive.
  T5 COMBINE    Weekly P&L correlation, correlation in A1's losing weeks, and how often others also lose in A1's worst 10%
                weeks. Portfolio = sleeves that PASS + 6.5% a year on Rs 10L parked in liquid funds/LIQUIDBEES as margin.
Prints no tokens, IDs or account data.
"""
import math, statistics as st, subprocess, datetime as dt
from collections import defaultdict

LOT, CAP = 65, 1_000_000
RISK_TRADE = 0.005 * CAP
SPLIT = dt.date(2024, 1, 1)
EVENTS = [dt.date(*d) for d in [(2022, 2, 1), (2023, 2, 1), (2024, 2, 1), (2024, 6, 4), (2024, 7, 23), (2025, 2, 1), (2026, 2, 1)]]
BASE_YIELD = 0.065


def rows(sql):
    out = subprocess.run(["psql", "-X", "-At", "-F", "|", "-c", sql], capture_output=True, text=True)
    if out.returncode:
        print("SQL error:", out.stderr[:300]); return []
    return [l.split("|") for l in out.stdout.splitlines() if l]


def tstat(xs):
    return st.mean(xs) / (st.stdev(xs) / math.sqrt(len(xs))) if len(xs) > 2 and st.stdev(xs) > 0 else 0.0


def ranks(x):
    o = sorted(range(len(x)), key=lambda i: x[i]); r = [0.0] * len(x)
    for k, i in enumerate(o):
        r[i] = k
    return r


def pearson(a, b):
    if len(a) < 3:
        return 0.0
    ma, mb = st.mean(a), st.mean(b)
    sa = math.sqrt(sum((x - ma) ** 2 for x in a)); sb = math.sqrt(sum((y - mb) ** 2 for y in b))
    return sum((x - ma) * (y - mb) for x, y in zip(a, b)) / (sa * sb) if sa and sb else 0.0


def spearman(a, b):
    return pearson(ranks(a), ranks(b))


def section(t):
    print("\n" + "=" * 100 + "\n" + t + "\n" + "=" * 100, flush=True)


def opt_cost(legs, exercised_long_intrinsic, n_exercised_long):
    """legs: [(price_points, 'B'|'S')]; all Rs for one lot."""
    n = len(legs); turn = sum(p for p, _ in legs) * LOT
    brok = 20.0 * (n + n_exercised_long)
    exch, sebi = 0.0003503 * turn, 0.000001 * turn
    return (brok + exch + sebi + 0.18 * (brok + exch + sebi) + 0.0015 * sum(p for p, s in legs if s == "S") * LOT
            + 0.00003 * sum(p for p, s in legs if s == "B") * LOT + 0.0015 * exercised_long_intrinsic * LOT)


def fut_cost(price):
    n = price * LOT; brok = 40.0; exch = 0.0000173 * 2 * n; sebi = 0.000001 * 2 * n
    return brok + 0.0005 * n + exch + sebi + 0.00002 * n + 0.18 * (brok + exch + sebi) + 2 * LOT


def stats(name, trades, show=True):
    """trades: list of (close_date, pnl_rs, max_loss_rs)."""
    if not trades:
        print(f"  {name}: no trades"); return {}
    p = [x[1] for x in trades]
    wins = [x for x in p if x > 0]; losses = [x for x in p if x <= 0]
    pf = sum(wins) / -sum(losses) if losses and sum(losses) < 0 else float("inf")
    eq, peak, dd = 0.0, 0.0, 0.0
    for x in p:
        eq += x; peak = max(peak, eq); dd = min(dd, eq - peak)
    ins = [x[1] for x in trades if x[0] < SPLIT]; outs = [x[1] for x in trades if x[0] >= SPLIT]
    ml = st.mean(x[2] for x in trades) if trades else 0
    yrs = max(0.5, (trades[-1][0] - trades[0][0]).days / 365.25)
    r = dict(n=len(p), total=sum(p), mean=st.mean(p), t=tstat(p), win=len(wins) / len(p), avgw=st.mean(wins) if wins else 0,
             avgl=st.mean(losses) if losses else 0, pf=pf, worst=min(p), dd=dd, ins=sum(ins), outs=sum(outs), nin=len(ins),
             nout=len(outs), maxloss=ml, peryr=sum(p) / yrs, tout=tstat(outs) if len(outs) > 2 else 0)
    if show:
        print(f"  {name}: n={r['n']} (in {r['nin']} / out {r['nout']}) net Rs {r['total']:,.0f} | per trade Rs {r['mean']:,.0f} t {r['t']:.2f}"
              f" | win {r['win']:.0%} avg win {r['avgw']:,.0f} avg loss {r['avgl']:,.0f} | PF {r['pf']:.2f} | worst {r['worst']:,.0f}"
              f" | max DD {r['dd']:,.0f} | IN {r['ins']:,.0f} OUT {r['outs']:,.0f} (t {r['tout']:.2f}) | ~Rs {r['peryr']:,.0f}/yr per lot"
              f" | avg max loss/lot {r['maxloss']:,.0f} -> EV per Rs 1,000 at risk {1000 * r['mean'] / r['maxloss'] if r['maxloss'] else 0:,.1f}")
    return r


# ------------------------------------------------------------------ data
D = []
for r in rows("select ts::date, open, high, low, close from market_bars where symbol='NIFTY_50' and timeframe='day' order by ts"):
    D.append((dt.date.fromisoformat(r[0]), *map(float, r[1:5])))
days = [d[0] for d in D]; pos = {d: i for i, d in enumerate(days)}
O = [d[1] for d in D]; H = [d[2] for d in D]; L = [d[3] for d in D]; C = [d[4] for d in D]
vix = {dt.date.fromisoformat(r[0]): float(r[1]) for r in rows("select ts::date, close from market_bars where symbol='INDIA_VIX' and timeframe='day' order by ts")}
bh = defaultdict(dict)
for r in rows("""select trade_date, expiry, strike, option_type, close, volume from fo_bhavcopy where symbol='NIFTY'
                 and option_type in ('CE','PE') and expiry - trade_date <= 45 and close > 0"""):
    bh[(dt.date.fromisoformat(r[0]), dt.date.fromisoformat(r[1]))][(int(float(r[2])), r[3])] = (float(r[4]), float(r[5] or 0))
expiries = sorted({e for _, e in bh if e in pos})
print(f"DATA: NIFTY days {days[0]}..{days[-1]} ({len(days)}), VIX days {len(vix)}, option expiries with a settlement close {len(expiries)}")
if len(days) < 400 or len(expiries) < 100:
    print("not enough stored data - stopping"); raise SystemExit(0)


def sma(i, n):
    return st.mean(C[i - n + 1:i + 1]) if i >= n - 1 else None


def ret(i):
    return C[i] / C[i - 1] - 1


def trend_state(i):
    s50, s200 = sma(i, 50), sma(i, 200)
    if s200 is None or i < 20:
        return None
    m = C[i] / C[i - 20] - 1
    if C[i] > s50 > s200 and m > 0:
        return "up"
    if C[i] < s50 < s200 and m < 0:
        return "down"
    return "flat"


# ------------------------------------------------------------------ T1 features
section("T1. WHICH INPUTS ACTUALLY PREDICT TOMORROW (known at today's close)")


def wilder_adx(n=14):
    adx, pdi, mdi = [None] * len(C), [None] * len(C), [None] * len(C)
    tr_s = p_s = m_s = None; dxs = []; a = None
    for i in range(1, len(C)):
        tr = max(H[i] - L[i], abs(H[i] - C[i - 1]), abs(L[i] - C[i - 1]))
        up, dn = H[i] - H[i - 1], L[i - 1] - L[i]
        p = up if up > dn and up > 0 else 0.0; m = dn if dn > up and dn > 0 else 0.0
        if tr_s is None:
            tr_s, p_s, m_s = tr * n, p * n, m * n
        else:
            tr_s, p_s, m_s = tr_s - tr_s / n + tr, p_s - p_s / n + p, m_s - m_s / n + m
        pdi[i], mdi[i] = 100 * p_s / tr_s, 100 * m_s / tr_s
        dx = 100 * abs(pdi[i] - mdi[i]) / (pdi[i] + mdi[i]) if pdi[i] + mdi[i] else 0
        dxs.append(dx)
        if len(dxs) == n:
            a = st.mean(dxs)
        elif len(dxs) > n:
            a = (a * (n - 1) + dx) / n
        adx[i] = a
    return adx, pdi, mdi


def rsi(n=14):
    out = [None] * len(C); g = l = None
    for i in range(1, len(C)):
        ch = C[i] - C[i - 1]; up, dn = max(ch, 0), max(-ch, 0)
        if i <= n:
            g = (g or 0) + up / n; l = (l or 0) + dn / n
            if i < n:
                continue
        else:
            g = (g * (n - 1) + up) / n; l = (l * (n - 1) + dn) / n
        out[i] = 100 - 100 / (1 + g / l) if l else 100
    return out


ADX, PDI, MDI = wilder_adx(); RSI = rsi()
volf = defaultdict(lambda: {"IN": ([], []), "OUT": ([], [])})
dirf = defaultdict(lambda: {"IN": [0, 0], "OUT": [0, 0]})
for i in range(200, len(C) - 1):
    d = days[i]; per = "IN" if days[i + 1] < SPLIT else "OUT"
    nxt = ret(i + 1); y = abs(nxt)
    rs = [ret(k) for k in range(i - 19, i + 1)]
    feats = {"realized vol 5d": st.pstdev(rs[-5:]), "realized vol 20d": st.pstdev(rs), "today |move|": abs(rs[-1]),
             "today high-low range": (H[i] - L[i]) / C[i]}
    if d in vix:
        feats["India VIX"] = vix[d]
        feats["VIX / realized vol 20d"] = vix[d] / (st.pstdev(rs) * math.sqrt(252) * 100 + 1e-9)
    for k, v in feats.items():
        volf[k][per][0].append(v); volf[k][per][1].append(y)
    s = {"price above SMA50 -> up": 1 if C[i] > sma(i, 50) else -1, "price above SMA200 -> up": 1 if C[i] > sma(i, 200) else -1,
         "20-day momentum": 1 if C[i] > C[i - 20] else -1, "5-day reversal": -1 if C[i] > C[i - 5] else 1,
         "today's direction continues": 1 if rs[-1] > 0 else -1}
    if RSI[i] is not None and (RSI[i] < 30 or RSI[i] > 70):
        s["RSI 30/70 reversal"] = 1 if RSI[i] < 30 else -1
    if ADX[i] is not None and ADX[i] > 25:
        s["ADX>25 with +DI/-DI direction"] = 1 if PDI[i] > MDI[i] else -1
    for k, v in s.items():
        if nxt != 0:
            dirf[k][per][0] += 1; dirf[k][per][1] += (v > 0) == (nxt > 0)
# same-day: opening gap direction -> open-to-close
for i in range(200, len(C)):
    g = O[i] / C[i - 1] - 1; per = "IN" if days[i] < SPLIT else "OUT"
    if abs(g) > 0.002 and C[i] != O[i]:
        dirf["gap direction continues open->close (|gap|>0.2%)"][per][0] += 1
        dirf["gap direction continues open->close (|gap|>0.2%)"][per][1] += (g > 0) == (C[i] > O[i])
print("  Volatility (target = size of tomorrow's move):")
vol_ok = []
for k, v in volf.items():
    ri, ro = spearman(*v["IN"]), spearman(*v["OUT"]); n = len(v["OUT"][0])
    t = ro * math.sqrt(max(n - 2, 1)) / math.sqrt(max(1 - ro * ro, 1e-9))
    ok = ri * ro > 0 and abs(ro) >= 0.10 and abs(t) >= 2
    vol_ok += [k] if ok else []
    print(f"    {k:28s} rho IN {ri:+.2f} OUT {ro:+.2f} (n {n}, t {t:.1f}) -> {'PREDICTIVE' if ok else 'no'}")
print("  Direction (target = tomorrow up or down; 50% = coin flip):")
dir_ok = []
for k, v in dirf.items():
    (ni, hi), (no, ho) = v["IN"], v["OUT"]
    hin, hout = (hi / ni if ni else 0), (ho / no if no else 0)
    z = (ho - no / 2) / math.sqrt(no / 4) if no else 0
    ok = abs(hout - 0.5) >= 0.03 and abs(z) >= 2 and (hin - 0.5) * (hout - 0.5) > 0 and abs(hin - 0.5) >= 0.01
    lab = ("PREDICTIVE (works as stated)" if hout > 0.5 else "PREDICTIVE (works in REVERSE)") if ok else "no"
    dir_ok += [k + (" [reverse]" if hout < 0.5 else "")] if ok else []
    print(f"    {k:48s} hit IN {hin:.1%} (n {ni}) OUT {hout:.1%} (n {no}, z {z:+.1f}) -> {lab}")
# intraday: first 15 minutes range vs rest of day range
M = defaultdict(list)
for r in rows("select ts, open, high, low, close from market_bars where symbol='NIFTY_50' and timeframe='minute' order by ts"):
    t = dt.datetime.fromisoformat(r[0][:19])
    M[t.date()].append((t.time(), *map(float, r[1:5])))
mdays = sorted(d for d in M if len(M[d]) >= 300 and d in pos and pos[d] > 0)
a, b = [], []
for d in mdays:
    f = [x for x in M[d] if x[0] < dt.time(9, 30)]; rest = [x for x in M[d] if x[0] >= dt.time(9, 30)]
    if f and rest:
        a.append((max(x[2] for x in f) - min(x[3] for x in f)) / f[0][1]); b.append((max(x[2] for x in rest) - min(x[3] for x in rest)) / f[0][1])
h = len(a) // 2
print(f"  Intraday: first-15-minute range vs rest-of-day range, rho first half {spearman(a[:h], b[:h]):+.2f} second half "
      f"{spearman(a[h:], b[h:]):+.2f} (n {len(a)}, minute data {mdays[0] if mdays else None}..{mdays[-1] if mdays else None})")
print(f"  => volatility inputs that predict: {vol_ok or 'none'}")
print(f"  => direction inputs that predict:  {dir_ok or 'none'}")


# ------------------------------------------------------------------ T2 sleeve A
section("T2. SLEEVE A - WEEKLY IRON CONDOR ON REAL END-OF-DAY OPTION PRICES (1 lot)")


def pick(chain, k, typ):
    v = chain.get((k, typ))
    return v[0] if v and v[1] > 0 else None


def condor(e, wing, controls):
    ie = pos[e]
    if ie < 5:
        return None, "early"
    i = ie - 4; t = days[i]; chain = bh.get((t, e))
    if not chain or t not in vix:
        return None, "no chain"
    S, V = C[i], vix[t]
    if controls:
        if V > 25:
            return None, "VIX>25"
        if days[i - 1] in vix and V / vix[days[i - 1]] - 1 > 0.20:
            return None, "VIX jump"
        if abs(ret(i)) > 2 * V / 100 / math.sqrt(252):
            return None, "big day"
        if any(t < ev <= e for ev in EVENTS):
            return None, "event"
    em = S * V / 100 * math.sqrt(4 / 252)
    ks = sorted({k for k, _ in chain})
    kc = next((k for k in ks if k >= S + em and k % 50 == 0), None)
    kp = next((k for k in reversed(ks) if k <= S - em and k % 50 == 0), None)
    if kc is None or kp is None:
        return None, "strikes"
    sc, lc, sp, lp = pick(chain, kc, "CE"), pick(chain, kc + wing, "CE"), pick(chain, kp, "PE"), pick(chain, kp - wing, "PE")
    if None in (sc, lc, sp, lp):
        return None, "untraded strike"
    credit = sc + sp - lc - lp - 4 * 1.0
    if credit <= 0:
        return None, "no credit"
    ST = C[ie]
    loss = max(0, ST - kc) - max(0, ST - kc - wing) + max(0, kp - ST) - max(0, kp - wing - ST)
    lint = max(0, ST - kc - wing) + max(0, kp - wing - ST)
    cost = opt_cost([(sc, "S"), (sp, "S"), (lc, "B"), (lp, "B")], lint, int(ST > kc + wing) + int(ST < kp - wing))
    maxloss = (wing - credit) * LOT + cost
    pnl = (credit - loss) * LOT - cost
    return dict(d=e, pnl=pnl, maxloss=maxloss, vix=V, trend=trend_state(i), credit=credit, cost=cost, entry=t), None


sleeves = {}
for name, wing, ctl in [("A0 every week, wings 50", 50, False), ("A1 with safety rules, wings 50", 50, True),
                        ("info: A1 rules, wings 100", 100, True)]:
    tr, skips = [], defaultdict(int)
    for e in expiries:
        x, why = condor(e, wing, ctl)
        if x is None:
            skips[why] += 1; continue
        if x["maxloss"] > RISK_TRADE and wing == 50:
            skips["over risk budget"] += 1; continue
        tr.append(x)
    print(f"  skipped: {dict(skips)}")
    if tr:
        print(f"  avg credit {st.mean(x['credit'] for x in tr):.1f} pts after slippage, avg costs Rs {st.mean(x['cost'] for x in tr):,.0f}/trade,"
              f" trades over Rs 5,000 max loss {sum(x['maxloss'] > RISK_TRADE for x in tr)}")
    sleeves[name] = tr
    stats(name, [(x["d"], x["pnl"], x["maxloss"]) for x in tr])
A1 = sleeves["A1 with safety rules, wings 50"]
ra = stats("A1", [(x["d"], x["pnl"], x["maxloss"]) for x in A1], show=False)
passA = bool(ra) and ra["outs"] > 0 and ra["pf"] >= 1.2 and ra["t"] >= 1.5 and ra["ins"] > 0 and ra["dd"] >= -30_000
print(f"  VERDICT sleeve A (A1): {'PASS' if passA else 'REJECT'}")
# regime-conditional (thresholds from IN trades only)
vin = sorted(x["vix"] for x in A1 if x["d"] < SPLIT)
if len(vin) >= 9:
    t1, t2 = vin[len(vin) // 3], vin[2 * len(vin) // 3]
    print(f"  Does the regime change A1's results? (VIX terciles from IN: <{t1:.1f}, {t1:.1f}-{t2:.1f}, >{t2:.1f}; OUT trades)")
    groups = defaultdict(list)
    for x in A1:
        if x["d"] >= SPLIT:
            groups["VIX low" if x["vix"] < t1 else "VIX mid" if x["vix"] < t2 else "VIX high"].append(x["pnl"])
            groups[f"trend {x['trend']}"].append(x["pnl"])
    for k in sorted(groups):
        g = groups[k]
        print(f"    {k:12s} n {len(g):3d} mean Rs {st.mean(g):7,.0f} t {tstat(g):5.2f} win {sum(p > 0 for p in g) / len(g):.0%}")


# ------------------------------------------------------------------ T3 sleeve C
section("T3. SLEEVE C - MONTHLY TREND DEBIT SPREAD ON REAL PRICES (1 lot, 100 wide)")
monthly = []
bymonth = defaultdict(list)
for e in expiries:
    bymonth[(e.year, e.month)].append(e)
for k in sorted(bymonth):
    monthly.append(max(bymonth[k]))
C_tr, cskip = [], defaultdict(int)
for e in monthly:
    ie = pos[e]
    cand = [i for i in range(ie - 25, ie - 14) if i > 0 and (days[i], e) in bh]
    if not cand:
        cskip["no chain"] += 1; continue
    i = min(cand, key=lambda j: abs((ie - j) - 20)); t = days[i]
    s = trend_state(i)
    if s is None:
        cskip["warm-up"] += 1; continue
    if s == "flat":
        cskip["no trend"] += 1; continue
    chain = bh[(t, e)]; S = C[i]
    atm = min((k for k, _ in chain if k % 100 == 0), key=lambda k: abs(k - S))
    if s == "up":
        lb, sh, typ, k2 = atm, atm + 100, "CE", atm + 100
    else:
        lb, sh, typ, k2 = atm, atm - 100, "PE", atm - 100
    pl, ps = pick(chain, lb, typ), pick(chain, sh, typ)
    if pl is None or ps is None:
        cskip["untraded strike"] += 1; continue
    debit = pl - ps + 2 * 1.0
    ST = C[ie]
    intr_l = max(0, ST - lb) if typ == "CE" else max(0, lb - ST)
    intr_s = max(0, ST - sh) if typ == "CE" else max(0, sh - ST)
    cost = opt_cost([(pl, "B"), (ps, "S")], intr_l, int(intr_l > 0))
    pnl = (intr_l - intr_s - debit) * LOT - cost
    C_tr.append(dict(d=e, pnl=pnl, maxloss=debit * LOT + cost, side=s))
print(f"  skipped months: {dict(cskip)}; ups {sum(x['side'] == 'up' for x in C_tr)} downs {sum(x['side'] == 'down' for x in C_tr)}")
rc = stats("C trend debit spread", [(x["d"], x["pnl"], x["maxloss"]) for x in C_tr])
passC = bool(rc) and rc["outs"] > 0 and rc["ins"] > 0 and rc["pf"] >= 1.3 and rc["n"] >= 15
print(f"  VERDICT sleeve C: {'PASS' if passC else 'REJECT'}")


# ------------------------------------------------------------------ T4 intraday
section("T4. INTRADAY FUTURES-STYLE RULES ON NIFTY MINUTES (1 lot, ~22 points round-trip cost)")


def run_day(bars, entry_idx, side, stop, target):
    px = bars[entry_idx][4]
    for tm, o, h, l, c in bars[entry_idx + 1:]:
        if tm >= dt.time(15, 15):
            return c
        if side > 0 and l <= stop or side < 0 and h >= stop:
            return stop
        if target is not None and (side > 0 and h >= target or side < 0 and l <= target):
            return target
    return bars[-1][4]


intr = defaultdict(list)
for d in mdays:
    bars = [x for x in M[d] if x[0] <= dt.time(15, 29)]
    pc = C[pos[d] - 1]
    # ORB15
    f = [x for x in bars if x[0] < dt.time(9, 30)]
    if f:
        hi, lo = max(x[2] for x in f), min(x[3] for x in f)
        for j, x in enumerate(bars):
            if x[0] < dt.time(9, 30) or x[0] > dt.time(13, 0):
                continue
            if x[4] > hi or x[4] < lo:
                side = 1 if x[4] > hi else -1
                ex = run_day(bars, j, side, lo if side > 0 else hi, None)
                intr["ORB15"].append((d, side * (ex - x[4]) * LOT - fut_cost(x[4]), abs(x[4] - (lo if side > 0 else hi)) * LOT)); break
    # running session average (time-weighted typical price)
    avg, n = [], 0.0; s = 0.0
    for x in bars:
        s += (x[2] + x[3] + x[4]) / 3; n += 1; avg.append(s / n)
    j = next((k for k, x in enumerate(bars) if x[0] >= dt.time(10, 15)), None)
    if j is not None:
        p = bars[j][4]; op = bars[0][1]
        side = 1 if p > avg[j] and p > op else -1 if p < avg[j] and p < op else 0
        if side:
            ex = run_day(bars, j, side, p * (1 - 0.005 * side), None)
            intr["AVG-TREND"].append((d, side * (ex - p) * LOT - fut_cost(p), 0.005 * p * LOT))
    for k, x in enumerate(bars):
        if dt.time(10, 0) <= x[0] <= dt.time(14, 30) and abs(x[4] / avg[k] - 1) > 0.006:
            side = -1 if x[4] > avg[k] else 1
            ex = run_day(bars, k, side, x[4] * (1 - 0.004 * side), avg[k])
            intr["AVG-REVERT"].append((d, side * (ex - x[4]) * LOT - fut_cost(x[4]), 0.004 * x[4] * LOT)); break
    g = bars[0][1] / pc - 1
    j = next((k for k, x in enumerate(bars) if x[0] >= dt.time(9, 20)), None)
    if abs(g) > 0.005 and j is not None:
        side = -1 if g > 0 else 1; p = bars[j][4]
        ex = run_day(bars, j, side, p * (1 - 0.005 * side), pc)
        intr["GAP-FADE"].append((d, side * (ex - p) * LOT - fut_cost(p), 0.005 * p * LOT))
passI = {}
for k, tr in intr.items():
    r = stats(k, tr)
    h = len(tr) // 2
    a1, a2 = sum(x[1] for x in tr[:h]), sum(x[1] for x in tr[h:])
    passI[k] = r["total"] > 0 and r["pf"] >= 1.2 and r["t"] >= 2 and a1 > 0 and a2 > 0
    gross = sum(x[1] + fut_cost(25000) for x in tr) / len(tr)
    print(f"     halves Rs {a1:,.0f} / {a2:,.0f}; average BEFORE costs Rs {gross:,.0f}/trade; typical stop risk Rs {st.mean(x[2] for x in tr):,.0f}"
          f" -> capital for 0.5% risk Rs {st.mean(x[2] for x in tr) / 0.005:,.0f}; VERDICT {'PASS' if passI[k] else 'REJECT'}")


# ------------------------------------------------------------------ T5 combine
section("T5. DO THE SLEEVES LOSE ON DIFFERENT WEEKS? + PORTFOLIO")


def weekly(tr):
    w = defaultdict(float)
    for d, p in tr:
        y, wk, _ = d.isocalendar(); w[(y, wk)] += p
    return w


series = {"A1 condor": [(x["d"], x["pnl"]) for x in A1], "A0 condor": [(x["d"], x["pnl"]) for x in sleeves["A0 every week, wings 50"]],
          "C trend": [(x["d"], x["pnl"]) for x in C_tr]}
for k, tr in intr.items():
    series[k] = [(d, p) for d, p, _ in tr]
W = {k: weekly(v) for k, v in series.items() if v}
span = {k: (min(d for d, _ in v), max(d for d, _ in v)) for k, v in series.items() if v}


def weeks_between(a, b):
    out, d = [], a
    while d <= b:
        y, wk, _ = d.isocalendar(); out.append((y, wk)); d += dt.timedelta(days=7)
    return out


names = list(W)
if "A1 condor" in W:
    for k in names:
        if k == "A1 condor":
            continue
        a, b = max(span[k][0], span["A1 condor"][0]), min(span[k][1], span["A1 condor"][1])
        wk = weeks_between(a, b)
        xa = [W["A1 condor"].get(w, 0.0) for w in wk]; xb = [W[k].get(w, 0.0) for w in wk]
        bad = [i for i, v in enumerate(xa) if v < 0]
        worst = sorted(range(len(xa)), key=lambda i: xa[i])[:max(1, len(xa) // 10)]
        both = sum(xb[i] < 0 for i in worst) / len(worst)
        print(f"  A1 vs {k:12s}: weeks {len(wk)} corr {pearson(xa, xb):+.2f} | corr in A1 losing weeks {pearson([xa[i] for i in bad], [xb[i] for i in bad]):+.2f}"
              f" | in A1's worst 10% weeks the other also lost {both:.0%} | other's P&L in those weeks Rs {sum(xb[i] for i in worst):,.0f}")
passing = (["A1 condor"] if passA else []) + (["C trend"] if passC else []) + [k for k, v in passI.items() if v]
print(f"\n  Sleeves that PASSED their fixed rules: {passing or 'none'}")


def portfolio(keys, label):
    keys = [k for k in keys if k in span]
    if not keys:
        return
    a = max(span[k][0] for k in keys); b = min(span[k][1] for k in keys)
    m = defaultdict(float)
    for k in keys:
        for d, p in series[k]:
            if a <= d <= b:
                m[(d.year, d.month)] += p
    months = sorted({(d.year, d.month) for d in (a + dt.timedelta(days=i) for i in range((b - a).days + 1))})
    base = CAP * BASE_YIELD / 12
    vals = [m.get(x, 0.0) + base for x in months]
    eq, peak, dd = 0.0, 0.0, 0.0
    for v in vals:
        eq += v; peak = max(peak, eq); dd = min(dd, eq - peak)
    yrs = len(months) / 12
    print(f"  {label}: {months[0]}..{months[-1]} | trading Rs {sum(m.get(x, 0) for x in months):,.0f} + base yield Rs {base * len(months):,.0f}"
          f" = Rs {sum(vals):,.0f} (~{sum(vals) / yrs / CAP:.1%} a year on Rs 10L) | months positive {sum(v > 0 for v in vals)}/{len(vals)}"
          f" | worst month Rs {min(vals):,.0f} | max drawdown Rs {dd:,.0f} ({dd / CAP:.1%})")


print("  Portfolio = 1 lot per sleeve + 6.5%/yr on Rs 10L parked as margin:")
portfolio(passing, "PASSING sleeves")
portfolio(["A1 condor"], "info: A1 alone")
portfolio(["A1 condor", "C trend"], "info: A1 + C")
print("  base only (no trading): ~6.5% a year, no drawdown beyond the fund's own")
print("\ndone")
