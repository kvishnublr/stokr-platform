#!/usr/bin/env python3
"""Expiry-day "both sides deep in the money" pair test (mode gutslab). RESEARCH ONLY, no orders.

Idea (from the user, 20 Dec 2026): on expiry day buy a deep-ITM call (strike K1 < spot) and a deep-ITM put (strike
K2 > spot). If the index settles between the strikes the pair pays exactly K2 - K1 (more outside), whatever the direction.
It only earns if the pair can be BOUGHT below K2 - K1 plus all costs. Rules fixed before running:
  data      option_quote_snapshots (minute bid/ask, NIFTY), NIFTY minute bars for spot, settlement = NIFTY official close
            (daily bar; minute-close average 15:00-15:29 if missing)
  window    expiry day 14:30-15:29 (also the whole day, info only)
  pair      call K1 and put K2 both at least 100 points in the money at that minute, both with bid > 0 and ask > 0
  fill      at the minute's ASK of both legs, 1 lot (65), no queue/size information -> an upper bound on fills
  costs     brokerage Rs 20/order, exchange 0.03503%, SEBI, GST 18%, stamp 0.003% (buy), STT 0.15% of the intrinsic
            value paid at settlement (conservative; current rate is 0.125%)
  take      a pair only if expected net at settlement (if the index stays between the strikes) >= Rs 100; each strike
            pair at most once per day; cash used <= Rs 2 lakh per day (premium is paid in cash, pledge cannot pay it)
  verdict   needs >= 15 recorded expiry days; PASS if total net > 0, >= 2/3 of trading expiry days positive,
            worst pair >= -Rs 500, and a qualifying pair on >= 50% of expiry days. Fewer days -> COLLECTING.
"""
import subprocess, statistics as st
from datetime import date, datetime, time as dtime
from collections import defaultdict

LOT, MIN_ITM, MIN_NET, CASH = 65, 100, 100.0, 200_000


def q(sql):
    out = subprocess.run(["psql", "-X", "-At", "-F", "|", "-c", sql], capture_output=True, text=True)
    if out.returncode:
        print("SQL error:", out.stderr[:300]); return []
    return [l.split("|") for l in out.stdout.splitlines() if l]


def buy_cost(prem):
    t = prem * LOT
    b, ex, se = 20.0, 0.0003503 * t, 0.000001 * t
    return b + ex + se + 0.18 * (b + ex + se) + 0.00003 * t


print("underlyings in option_quote_snapshots:", q("select underlying, count(*), min(ts)::date, max(ts)::date from option_quote_snapshots group by 1"))
exp_days = [date.fromisoformat(r[0]) for r in q("select distinct expiry from option_quote_snapshots where underlying='NIFTY' "
                                                 "and expiry in (select distinct ts::date from option_quote_snapshots where underlying='NIFTY') order by 1")]
print(f"expiry days with same-day quotes: {len(exp_days)} {[str(d) for d in exp_days]}")
all_trades, day_rows = [], []
for E in exp_days:
    spot = {datetime.fromisoformat(r[0]).replace(second=0): float(r[1]) for r in
            q(f"select ts, close from market_bars where symbol='NIFTY_50' and timeframe='minute' and ts >= '{E}' and ts < '{E}'::date + 1")}
    d = q(f"select close from market_bars where symbol='NIFTY_50' and timeframe in ('day','daily','1d') and ts::date='{E}' limit 1")
    late = [v for t, v in spot.items() if dtime(15, 0) <= t.time() <= dtime(15, 29)]
    proxy = st.mean(late) if late else None
    S = float(d[0][0]) if d and proxy and abs(float(d[0][0]) - proxy) <= proxy * 0.01 else proxy
    if S is None:
        print(f"   {E}: no settlement price, skipped"); continue
    quotes = defaultdict(dict)
    for ts, k, ot, bid, ask in q(f"select ts, strike, option_type, bid, ask from option_quote_snapshots where underlying='NIFTY' "
                                 f"and expiry='{E}' and ts >= '{E}' and ts < '{E}'::date + 1 and bid > 0 and ask > 0"):
        quotes[datetime.fromisoformat(ts).replace(second=0)][(int(k), ot)] = (float(bid), float(ask))
    best_edge_late, taken, cash, seen, qualifying = [], [], 0.0, set(), 0
    for t in sorted(quotes):
        s = spot.get(t)
        if s is None:
            continue
        calls = {k: v for (k, ot), v in quotes[t].items() if ot == "CE" and k <= s - MIN_ITM}
        puts = {k: v for (k, ot), v in quotes[t].items() if ot == "PE" and k >= s + MIN_ITM}
        if not calls or not puts:
            continue
        in_window = dtime(14, 30) <= t.time() <= dtime(15, 29)
        # best raw edge this minute (points): (K2-K1) - askC - askP
        be = max(((k2 - k1) - calls[k1][1] - puts[k2][1]) for k1 in calls for k2 in puts)
        if t.time() >= dtime(15, 0):
            best_edge_late.append(be)
        if not in_window:
            continue
        for k1 in sorted(calls):
            for k2 in sorted(puts):
                if (k1, k2) in seen:
                    continue
                ac, ap = calls[k1][1], puts[k2][1]
                gap = k2 - k1
                costs = buy_cost(ac) + buy_cost(ap) + 0.0015 * gap * LOT
                exp_net = (gap - ac - ap) * LOT - costs
                if exp_net < MIN_NET:
                    continue
                qualifying += 1
                need = (ac + ap) * LOT
                if cash + need > CASH:
                    continue
                seen.add((k1, k2)); cash += need
                pay = max(S - k1, 0) + max(k2 - S, 0)
                stt = 0.0015 * (max(S - k1, 0) + max(k2 - S, 0)) * LOT
                net = (pay - ac - ap) * LOT - buy_cost(ac) - buy_cost(ap) - stt
                taken.append({"day": E, "t": t.strftime("%H:%M"), "k1": k1, "k2": k2, "ask": ac + ap, "gap": gap, "exp": exp_net, "net": net, "cash": need})
    tot = sum(x["net"] for x in taken)
    day_rows.append((E, len(taken), tot, qualifying))
    all_trades += taken
    be_s = f"best edge 15:00-15:29 (points, after nothing): max {max(best_edge_late):.1f} median {st.median(best_edge_late):.1f}" if best_edge_late else "no deep-ITM pairs quoted 15:00-15:29"
    print(f"\n   {E}: settlement {S:.2f} | {be_s} | qualifying sightings {qualifying} | pairs taken {len(taken)} net Rs {tot:,.0f}")
    for x in taken[:6]:
        print(f"      {x['t']} C{x['k1']}+P{x['k2']} gap {x['gap']} paid {x['ask']:.2f} -> expected Rs {x['exp']:,.0f}, actual Rs {x['net']:,.0f}, cash Rs {x['cash']:,.0f}")
print("\n== SUMMARY")
n = len(exp_days)
traded = [r for r in day_rows if r[1] > 0]
print(f"   expiry days {n} | days with a qualifying pair {len(traded)} | pairs {len(all_trades)} | total net Rs {sum(x['net'] for x in all_trades):,.0f}")
if all_trades:
    nets = [x["net"] for x in all_trades]
    print(f"   per pair: mean Rs {st.mean(nets):,.0f} median {st.median(nets):,.0f} worst {min(nets):,.0f} best {max(nets):,.0f} | days positive "
          f"{sum(r[2] > 0 for r in traded)}/{len(traded)} | max cash in a day Rs {max(sum(x['cash'] for x in all_trades if x['day'] == r[0]) for r in traded):,.0f}")
if n < 15:
    print(f"   VERDICT: COLLECTING ({n}/15 expiry days) - preliminary only")
else:
    ok = all_trades and sum(x["net"] for x in all_trades) > 0 and sum(r[2] > 0 for r in traded) >= 2 * len(traded) / 3 \
         and min(x["net"] for x in all_trades) >= -500 and len(traded) >= n / 2
    print(f"   VERDICT: {'PASS (paper only next; real money needs your approval)' if ok else 'REJECT'}")
print("\ndone")

# ---------------------------------------------------------------- live paper record (NIFTY Tuesdays + SENSEX Thursdays)
print("\nLIVE PAPER RECORD (expiry_pair_trades, real ask depth, from 21 Dec 2026):")
for u in ("NIFTY", "SENSEX", "BANKNIFTY", "FINNIFTY", "MIDCPNIFTY"):
    days = q(f"""select x.d, x.ok, x.bad, x.best, x.qual,
                   (select count(*) from expiry_pair_trades t where t.underlying='{u}' and t.day=x.d),
                   (select coalesce(sum(net),0) from expiry_pair_trades t where t.underlying='{u}' and t.day=x.d),
                   (select count(*) from expiry_pair_trades t where t.underlying='{u}' and t.day=x.d and status='OPEN')
                 from (select ts::date d, count(*) filter (where error is null) ok, count(*) filter (where error is not null) bad,
                              max(best_edge) best, count(*) filter (where qualifying > 0) qual
                       from expiry_pair_scans where underlying='{u}' group by 1) x order by 1""")
    if not days:
        print(f"   {u}: no expiry day scanned yet"); continue
    tot = 0.0
    for d, ok, bad, best, qual, n, net, op in days:
        tot += float(net)
        flag = "" if int(ok) >= 54 else f"  <-- ONLY {ok}/60 MINUTES SCANNED ({bad} errors)"
        print(f"   {u} {d}: minutes {ok}/60, best edge {best} pts, minutes with a qualifying pair {qual}, pairs {n}, net Rs {float(net):,.0f}"
              f"{' (' + str(op) + ' not settled yet)' if int(op) else ''}{flag}")
    print(f"   {u}: {len(days)} expiry days, running total Rs {tot:,.0f} (verdict at 15 expiry days)")
    for e in q(f"select ts, error from expiry_pair_scans where underlying='{u}' and error is not null order by ts desc limit 3"):
        print(f"      last error {e[0]}: {e[1][:150]}")
