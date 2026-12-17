#!/usr/bin/env python3
"""Reversal lab (read-only): is the NIFTY reversal (buy future, sell call, buy put, same strike, monthly expiry) really
profitable after every cost, on the capital it truly needs, and what happens in a crash? Plus an inventory of the data
for new ideas, and the buyback small-shareholder history. Reads through psql (PG* env). Market data only.

  R0. data inventory (what other ideas can be tested at all)
  R1. the recorded reversal gap, minute by minute: how big, how often, how long it lasts (stale-quote check)
  R2. what the paper reversals actually did (entry vs expected, unwinds, expiries)
  R3. crash test on 5 years of NIFTY: cash called by the futures leg (MTM is paid daily in cash, the put's gain is not),
      funding cost of a shortfall, exercise STT on the put after a fall
  R4. return per rupee of real capital vs simply holding the liquid ETF
  R5. buyback tender offers: what the small-shareholder category actually returned, and its worst cases
"""
import csv, datetime as dt, io, math, statistics as st, subprocess
from collections import defaultdict

LOT = 65
STT_EXERCISE = 0.00125       # statutory rate on exercised in-the-money options (Oct 2024)
DEBIT_RATE = 0.18            # broker interest on a debit balance, per year
HAIRCUT = 0.10               # liquid ETF pledged as collateral
BUFFER = 0.05                # MTM cash the book keeps per lot, share of notional


def rows(sql):
    out = subprocess.run(["psql", "-X", "-At", "-c", f"COPY ({sql}) TO STDOUT WITH CSV"], capture_output=True, text=True)
    if out.returncode != 0:
        raise RuntimeError(out.stderr.strip()[:300])
    return list(csv.reader(io.StringIO(out.stdout)))


def one(sql):
    r = rows(sql)
    return r[0] if r else None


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


# ------------------------------------------------------------------------------------------------ R0
section("R0. DATA INVENTORY")
for t in ("market_bars", "fo_bhavcopy", "option_quote_snapshots", "session_quotes", "mispricing_gap_minutes", "mispricing_events",
          "mispricing_positions", "mispricing_trades", "arb_scan_log", "buyback_offers", "buyback_paper", "nse_delivery_data",
          "candle_data", "tick_data", "swing_universe"):
    try:
        print(f"  {t:<26} rows {one(f'select count(*) from {t}')[0]}")
    except Exception as e:
        print(f"  {t:<26} unavailable ({e})")
try:
    for r in rows("select symbol, timeframe, min(ts)::date, max(ts)::date, count(*) from market_bars group by 1,2 order by 1,2"):
        print(f"    market_bars {r[0]:<14} {r[1]:<6} {r[2]} .. {r[3]} ({r[4]})")
except Exception as e:
    print("    market_bars summary failed", e)
try:
    r = one("select min(trade_date), max(trade_date), count(distinct trade_date), count(distinct symbol) from nse_delivery_data")
    print(f"    nse_delivery_data {r[0]} .. {r[1]} ({r[2]} days, {r[3]} symbols)")
    print("    by series: " + ", ".join(f"{a}:{b}" for a, b in rows("select coalesce(series,'?'), count(*) from nse_delivery_data group by 1 order by 2 desc limit 12")))
    sg = rows("select symbol, count(*), min(trade_date), max(trade_date) from nse_delivery_data where symbol like 'SGB%' group by 1 order by 1 limit 80")
    print(f"    sovereign gold bonds (SGB*) symbols: {len(sg)}" + (f", e.g. {sg[0]}" if sg else ""))
    for s_ in ("GOLDBEES", "LIQUIDBEES", "NIFTYBEES", "CPSEETF"):
        r = one(f"select count(*), min(trade_date), max(trade_date) from nse_delivery_data where symbol = '{s_}'")
        print(f"    {s_}: {r}")
except Exception as e:
    print("    nse_delivery_data summary failed", e)
try:
    r = one("select count(distinct symbol), min(timestamp)::date, max(timestamp)::date from candle_data")
    print(f"    candle_data {r[1]} .. {r[2]} ({r[0]} symbols); timeframes " + ", ".join(f"{a}:{b}" for a, b in rows("select timeframe, count(*) from candle_data group by 1")))
except Exception as e:
    print("    candle_data summary failed", e)
try:
    r = one("select min(at)::date, max(at)::date, count(*), count(distinct symbol), percentile_cont(0.5) within group (order by lot_capital), "
            "min(lot_capital), percentile_cont(0.5) within group (order by annual_pct) from arb_scan_log")
    print(f"    arb_scan_log (stock cash-futures) {r[0]} .. {r[1]} rows {r[2]} symbols {r[3]} | capital per lot median {float(r[4]):,.0f} min {float(r[5]):,.0f} "
          f"| annual % median {float(r[6]):.2f}")
except Exception as e:
    print("    arb_scan_log summary failed", e)

# ------------------------------------------------------------------------------------------------ NIFTY history
idx = {}
for r in rows("select ts::date, open, high, low, close from market_bars where symbol='NIFTY_50' and timeframe='day' order by ts"):
    idx[dt.date.fromisoformat(r[0])] = tuple(map(float, r[1:5]))
days = sorted(idx)
pos = {d: i for i, d in enumerate(days)}
exps = sorted({dt.date.fromisoformat(r[0]) for r in rows("select distinct expiry from fo_bhavcopy where symbol='NIFTY'")})
monthly = sorted({max(e for e in exps if (e.year, e.month) == ym) for ym in {(e.year, e.month) for e in exps}})
monthly = [e for e in monthly if e in pos]

# ------------------------------------------------------------------------------------------------ R1
section("R1. THE RECORDED REVERSAL GAP (points per unit: K + (C_bid - P_ask) e^rT - F_ask, best strike within the band)")
gm = []
for r in rows("select minute, day, days_left, gap_mid, best_exec from mispricing_gap_minutes where best_exec is not null order by minute"):
    gm.append((dt.datetime.fromisoformat(r[0]), dt.date.fromisoformat(r[1]), int(r[2] or 0), float(r[3]), float(r[4])))
if gm:
    print(f"  {len(gm)} minutes, {len({g[1] for g in gm})} days, {gm[0][0]} .. {gm[-1][0]}")
    ex = [g[4] for g in gm]
    print(f"  executable gap: median {st.median(ex):+.2f} p90 {pct(ex, .9):+.2f} p99 {pct(ex, .99):+.2f} max {max(ex):+.2f} | mid gap median {st.median([g[3] for g in gm]):+.2f}")
    # charges of one lot held to expiry, in points (3 orders in, nothing out; exercise STT handled in R3)
    charge_pts = (3 * 20 * 1.18 + 0.001 * 300 * LOT + 0.0004 * 26000 * LOT * 0.0) / LOT + 0.5
    print(f"  charges for one lot held to expiry ~ {charge_pts:.1f} pts (3 orders, STT on the call sold); the book enters at a net >= its own threshold")
    for th in (2, 4, 6, 8, 10):
        runs, cur = [], 0
        prev = None
        for g in gm:
            contiguous = prev is not None and (g[0] - prev).total_seconds() <= 90
            if g[4] >= th:
                cur = cur + 1 if contiguous or cur == 0 else 1
            else:
                if cur:
                    runs.append(cur)
                cur = 0
            prev = g[0]
        if cur:
            runs.append(cur)
        days_hit = len({g[1] for g in gm if g[4] >= th})
        print(f"  gap >= {th:2d} pts: {sum(g[4] >= th for g in gm) / len(gm):6.1%} of minutes, on {days_hit} of {len({g[1] for g in gm})} days | "
              f"episodes {len(runs)}, lasting 1 minute only: {sum(r_ == 1 for r_ in runs) / max(1, len(runs)):.0%}, median {st.median(runs) if runs else 0} min, "
              f"longest {max(runs) if runs else 0} min")
    byd = defaultdict(list)
    for g in gm:
        byd[(g[2] // 5) * 5].append(g[4])
    print("  by days to expiry: " + "; ".join(f"{k}-{k + 4}d median {st.median(v):+.2f} p90 {pct(v, .9):+.2f} (n={len(v)})" for k, v in sorted(byd.items())))
    byh = defaultdict(list)
    for g in gm:
        byh[g[0].hour].append(g[4])
    print("  by hour: " + "; ".join(f"{h}h {st.median(v):+.2f}/{pct(v, .9):+.2f}" for h, v in sorted(byh.items())))
else:
    print("  no gap minutes recorded")

# ------------------------------------------------------------------------------------------------ R2
section("R2. WHAT THE PAPER REVERSALS DID")
try:
    ps = rows("""select id, kind, strike, expiry, lots, lot, entry_at, entry_net, hold_cash, margin, status, exit_at, exit_net, source,
                 coalesce(exit_reason,'') from mispricing_positions order by entry_at""")
    print(f"  {len(ps)} positions")
    for p in ps:
        ent = dt.datetime.fromisoformat(p[6])
        exp = dt.date.fromisoformat(p[3])
        held = ((dt.datetime.fromisoformat(p[11]) if p[11] else dt.datetime.now()) - ent).days or 1
        lots, lot = int(p[4]), int(p[5])
        strike = float(p[2])
        margin = float(p[9])
        cap = margin / (1 - HAIRCUT) + BUFFER * strike * lot * lots
        res = float(p[12]) if p[12] else None
        print(f"  #{p[0]} {p[13]:<6} {p[1]:<10} {int(strike)} x{lots} exp {exp} entry {ent:%Y-%m-%d %H:%M} hold {float(p[8]):8.2f} margin {margin:9.0f} "
              f"capital {cap:9.0f} | {p[10]:<8} " + (f"realised {res:8.2f} in {held}d = {res / cap * 365 / held:+.1%}/yr on capital" if res is not None else
                                                     f"expected {float(p[8]) / cap * 365 / max(1, (exp - ent.date()).days):+.1%}/yr if held") + f" {p[14][:60]}")
except Exception as e:
    print("  positions unavailable", e)
try:
    ev = rows("""select day, count(*), max(best_net), percentile_cont(0.5) within group (order by extract(epoch from last_at - first_at))
                 from mispricing_events where detector = 'CONVERSION' group by day order by day""")
    print("  conversion/reversal detections per day (count, best net Rs, median seconds alive): " +
          "; ".join(f"{a} {b} {float(c):.0f} {float(d):.0f}s" for a, b, c, d in ev[-25:]))
except Exception as e:
    print("  events unavailable", e)

# ------------------------------------------------------------------------------------------------ R3
section("R3. CRASH TEST: cash the futures leg calls, and exercise STT, entering N trading days before each monthly expiry")
print(f"  per lot of {LOT}; MTM buffer {BUFFER:.0%} of notional in a liquid ETF (sold T+1, so a shortfall costs debit interest "
      f"{DEBIT_RATE:.0%}/yr until covered, assumed 2 days); strike = index at entry")
for n in (5, 10, 15, 20):
    worst_dd, fund_cost, stt_cost, calls = [], [], [], 0
    for e in monthly:
        if pos[e] - n < 0:
            continue
        d0 = days[pos[e] - n]
        s0 = idx[d0][3]
        path = [idx[days[j]][3] for j in range(pos[d0], pos[e] + 1)]
        lows = [idx[days[j]][2] for j in range(pos[d0] + 1, pos[e] + 1)]
        dd = max(0.0, max((s0 - x) / s0 for x in lows)) if lows else 0
        worst_dd.append(dd)
        # each day the close-to-close MTM is debited; the buffer absorbs it; beyond the buffer -> 2 days of debit interest per top-up
        cash = BUFFER * s0 * LOT
        cost = 0.0
        for j in range(1, len(path)):
            cash += (path[j] - path[j - 1]) * LOT
            if cash < 0:
                cost += -cash * DEBIT_RATE * 2 / 365
                calls += 1
                cash = 0.0       # topped up from the ETF
        fund_cost.append(cost)
        sT = path[-1]
        stt_cost.append(STT_EXERCISE * max(0.0, s0 - sT) * LOT)
    if not worst_dd:
        continue
    print(f"  {n:2d} days: {len(worst_dd)} expiries | worst intra-period fall median {st.median(worst_dd):5.1%} p90 {pct(worst_dd, .9):5.1%} "
          f"max {max(worst_dd):5.1%} -> cash called at max {max(worst_dd) * 26000 * LOT:,.0f} per lot at NIFTY 26,000 | falls beyond the "
          f"{BUFFER:.0%} buffer: {sum(x > BUFFER for x in worst_dd) / len(worst_dd):.0%} of periods | funding cost per lot mean {st.mean(fund_cost):6.1f} "
          f"max {max(fund_cost):6.1f} | exercise STT per lot mean {st.mean(stt_cost):6.1f} p95 {pct(stt_cost, .95):6.1f} max {max(stt_cost):6.1f}")
print("  note: a broker can square off a position whose margin call is not met the same day; that forced exit is not modelled.")

# ------------------------------------------------------------------------------------------------ R4
section("R4. RETURN PER RUPEE OF REAL CAPITAL (extra over the liquid ETF the capital would sit in anyway)")
print("  capital per lot = broker margin / (1 - ETF haircut) + MTM buffer; all of it can sit in the liquid ETF and keep its yield,")
print("  so the reversal's profit is EXTRA on top of the ETF - minus funding cost and exercise STT from R3.")
margin_lot = 77567.0
for s_ in (24000, 26000):
    cap = margin_lot / (1 - HAIRCUT) + BUFFER * s_ * LOT
    for gap in (3, 5, 8, 12):
        for dleft in (10, 20):
            net = gap * LOT - (3 * 20 * 1.18 + 0.001 * 300 * LOT) - 15 - 10   # charges, mean exercise STT, mean funding (R3 order of size)
            print(f"  NIFTY {s_}: gap {gap:2d} pts held {dleft:2d} days -> net Rs {net:7.0f} per lot on capital {cap:,.0f} = {net / cap * 365 / dleft:+6.2%}/yr extra")
print("  the paper book's own figure (scoreboard): +4.1%/yr over the ETF on 25800 x2.")

# ------------------------------------------------------------------------------------------------ R5
section("R5. BUYBACK TENDER OFFERS: small-shareholder category (holding <= Rs 2L on the record date), history")
print("  structural reason: 15% of every tender buyback is reserved for small shareholders; institutions cannot use it,")
print("  so its acceptance ratio is often far above the general category. Return = accepted x (buyback - cost) + rest x (later price - cost).")
try:
    offs = rows("""select id, symbol, buyback_price, record_date, close_date, payout_date, coalesce(actual_acceptance, -1), status, verified
                   from buyback_offers order by record_date nulls last""")
    print(f"  {len(offs)} offers; with actual acceptance: {sum(1 for o in offs if float(o[6]) >= 0)}")
    px = defaultdict(dict)
    try:
        for r in rows("""select symbol, trade_date, close_price from nse_delivery_data where symbol in (select symbol from buyback_offers)
                         and coalesce(series,'EQ') = 'EQ'"""):
            px[r[0]][dt.date.fromisoformat(r[1])] = float(r[2])
    except Exception as e:
        print("  delivery prices unavailable", e)
    if not any(px.values()):
        try:
            for r in rows("""select symbol, timestamp::date, close from candle_data where timeframe in ('1d','day','DAY','1D')
                             and symbol in (select symbol from buyback_offers)"""):
                px[r[0]][dt.date.fromisoformat(r[1])] = float(r[2])
        except Exception as e:
            print("  candle prices unavailable", e)
    res = []
    for o in offs:
        sym, bb, rd = o[1], float(o[2]), o[3]
        acc = float(o[6])
        if not rd or acc < 0:
            continue
        rd = dt.date.fromisoformat(rd)
        series = px.get(sym, {})
        before = [d for d in series if d < rd]
        if not before:
            print(f"    {sym} record {rd}: no price history stored")
            continue
        d0 = max(before)          # T+1 settlement: buy at least one trading day before the record date
        p0 = series[d0]
        pd = o[5] or o[4]
        later = [d for d in series if pd and d >= dt.date.fromisoformat(pd)]
        if not later:
            print(f"    {sym} record {rd}: no price after the payout")
            continue
        p1 = series[min(later)]
        acc = min(1.0, acc)
        cost = 0.002 * p0 + 0.001 * p1           # delivery STT both sides + charges, approx
        r_ = (acc * (bb - p0) + (1 - acc) * (p1 - p0) - cost) / p0
        days_ = (min(later) - d0).days
        res.append((rd, sym, r_, acc, (bb - p0) / p0, (p1 - p0) / p0, days_))
        print(f"    {sym:<12} record {rd} buy {p0:9.2f} on {d0} | buyback {bb:9.2f} accepted {acc:5.1%} | later {p1:9.2f} | "
              f"return {r_:+6.2%} in {days_} days (premium {(bb - p0) / p0:+.1%}, rest moved {(p1 - p0) / p0:+.1%})")
    if res:
        rs = [x[2] for x in res]
        print(f"  {len(rs)} offers: mean {st.mean(rs):+.2%} median {st.median(rs):+.2%} win {sum(x > 0 for x in rs) / len(rs):.0%} worst {min(rs):+.2%} "
              f"t={tstat(rs):.2f} | on Rs 2L: mean Rs {st.mean(rs) * 200000:,.0f}, worst Rs {min(rs) * 200000:,.0f}")
        print(f"  the unaccepted part's move explains {st.mean([x[5] * (1 - x[3]) for x in res]) / st.mean(rs) if st.mean(rs) else float('nan'):.0%} of the mean "
              f"(market exposure, not edge)")
except Exception as e:
    print("  buybacks unavailable", e)

print("\nDONE")
