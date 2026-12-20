#!/usr/bin/env python3
"""Fixed-payoff ("locked") option trades on recorded data (mode locklab). RESEARCH ONLY, no orders.

Data: option_quote_snapshots (NIFTY minute bid/ask for the recorded chain, from 1 Dec 2026; no depth sizes), NIFTY_50
daily closes (settlement), mispricing_events + mispricing_gap_minutes (the live monitor's WebSocket readings, with depth).
RULES FIXED 20 Dec 2026, BEFORE RUNNING:
  Charges   Rs 20/order, exchange 0.03503%, SEBI, GST 18%, stamp 0.003% buy, STT 0.15% on sold premium and 0.15% of the
            intrinsic value of exercised long legs, plus Rs 20 + GST per exercised long leg. Lot 65. Fills at the recorded
            bid/ask of the minute (no size known -> an upper bound). Cash financed at 6.5% a year until expiry.
  P  PAIRS  buy call K1 + put K2 (K1 < K2): pays >= K2-K1 at expiry whatever happens. 1 lot, floor net >= Rs 100, each
            strike pair once a day, cash <= Rs 2 lakh a day. Settled at the NIFTY official close on expiry.
            P0 = live rules (both legs >= 100 points in the money, expiry day 14:30-15:29)  [reference]
            P1 = any K1 < K2, expiry day 15:00-15:29 (settlement window)
            P2 = any K1 < K2, expiry day, all day
            P3 = any K1 < K2, bought on the days BEFORE expiry (held to expiry)
            Pair variants keep the live verdict rule: decided at >= 15 expiry days; now only evidence.
  B  BOXES  buy box (C K1 long, C K2 short, P K2 long, P K1 short) pays exactly K2-K1; sell box the reverse. Strikes within
            4% of spot, width <= 1000. First sighting per box per day taken, 1 lot. Pass-for-paper if a box with net >= Rs 500
            appears on >= 5 different days and the first-sighting total is > 0; otherwise REJECT.
  C  CONVERSIONS / REVERSALS + live boxes: from the monitor's own records (real depth): pass-for-paper if events with net
            >= Rs 500 lasting >= 3 readings occur on >= 5 different days; otherwise REJECT.
Prints no tokens or IDs.
"""
import bisect, statistics as st, subprocess
from collections import defaultdict
from datetime import date, datetime, time as dtime

LOT, CASH, MIN_NET, RATE = 65, 200_000, 100.0, 0.065


def q(sql):
    out = subprocess.run(["psql", "-X", "-At", "-F", "|", "-c", sql], capture_output=True, text=True)
    if out.returncode:
        print("SQL error:", out.stderr[:300]); return []
    return [l.split("|") for l in out.stdout.splitlines() if l]


def leg_cost(prem, buy):
    t = prem * LOT; b, ex, se = 20.0, 0.0003503 * t, 0.000001 * t
    return b + ex + se + 0.18 * (b + ex + se) + (0.00003 * t if buy else 0.0015 * t)


EXO = 20 * 1.18


def pair_net(S, k1, k2, pc, pp):
    ic, ip = max(0, S - k1), max(0, k2 - S)
    return ((ic + ip - pc - pp) * LOT - leg_cost(pc, True) - leg_cost(pp, True) - 0.0015 * (ic + ip) * LOT
            - EXO * ((ic > 0) + (ip > 0)))


def pair_floor(k1, k2, pc, pp, days):
    return pair_net((k1 + k2) / 2, k1, k2, pc, pp) - (pc + pp) * LOT * RATE * days / 365


def section(t):
    print("\n" + "=" * 100 + "\n" + t + "\n" + "=" * 100, flush=True)


closes = {date.fromisoformat(r[0]): float(r[1]) for r in q("select ts::date, close from market_bars where symbol='NIFTY_50' and timeframe='day'")}
snap = defaultdict(lambda: defaultdict(dict))   # (minute, expiry) -> type -> strike -> (bid, ask)
spot = {}
for r in q("select ts, close from market_bars where symbol='NIFTY_50' and timeframe='minute' and ts >= '2026-12-01'"):
    spot[datetime.fromisoformat(r[0][:19]).replace(second=0)] = float(r[1])
n = 0
for r in q("""select date_trunc('minute', ts), expiry, strike, option_type, bid, ask from option_quote_snapshots
             where underlying='NIFTY' and bid > 0 and ask >= bid"""):
    t = datetime.fromisoformat(r[0][:19]); e = date.fromisoformat(r[1])
    snap[(t, e)][r[3]][int(float(r[2]))] = (float(r[4]), float(r[5])); n += 1
section("DATA")
days = sorted({t.date() for t, _ in snap})
exps = sorted({e for _, e in snap})
print(f"  NIFTY option quotes {n:,} rows, {len(days)} days {days[0] if days else None}..{days[-1] if days else None}; expiries quoted {[str(e) for e in exps]}")
print(f"  expiry days with same-day quotes: {[str(e) for e in exps if e in days]}; settlement closes known for {[str(e) for e in exps if e in closes]}")
if not snap:
    raise SystemExit(0)

# ------------------------------------------------------------------ P pairs
section("P. CALL + PUT PAIRS (payoff >= K2 - K1 whatever happens)")


def run_pairs(name, pick):
    taken, seen, cash = [], set(), defaultdict(float)
    for (t, e) in sorted(snap):
        if not pick(t, e) or e not in closes:
            continue
        s = spot.get(t)
        ch = snap[(t, e)]
        calls, puts = ch.get("CE", {}), ch.get("PE", {})
        if not calls or not puts or s is None:
            continue
        dleft = (e - t.date()).days
        # a(K1) = K1 + ask call, b(K2) = K2 - ask put; edge = b - a must exceed ~1.5 points to clear Rs 100
        A = sorted((k + v[1], k, v[1]) for k, v in calls.items())
        akeys = [x[0] for x in A]
        cands = []
        for k2, (pb, pa) in puts.items():
            b = k2 - pa
            for a, k1, ca in A[:bisect.bisect_left(akeys, b - 1.5)]:
                if k1 >= k2 or (t.date(), k1, k2) in seen:
                    continue
                if name.startswith("P0") and not (k1 <= s - 100 and k2 >= s + 100):
                    continue
                f = pair_floor(k1, k2, ca, pa, dleft)
                if f >= MIN_NET:
                    cands.append((f / ((ca + pa) * LOT), k1, k2, ca, pa, f))
        for _, k1, k2, ca, pa, f in sorted(cands, reverse=True):
            c = (ca + pa) * LOT + leg_cost(ca, True) + leg_cost(pa, True)
            if cash[t.date()] + c > CASH or (t.date(), k1, k2) in seen:
                continue
            seen.add((t.date(), k1, k2)); cash[t.date()] += c
            net = pair_net(closes[e], k1, k2, ca, pa) - (ca + pa) * LOT * RATE * dleft / 365
            taken.append((t, e, k1, k2, ca, pa, f, net, dleft))
    if not taken:
        print(f"  {name}: no pair qualified"); return taken
    nets = [x[7] for x in taken]
    byday = defaultdict(float)
    for x in taken:
        byday[x[0].date()] += x[7]
    print(f"  {name}: pairs {len(taken)} on {len(byday)} days | net Rs {sum(nets):,.0f} | per pair mean {st.mean(nets):,.0f} median {st.median(nets):,.0f}"
          f" worst {min(nets):,.0f} best {max(nets):,.0f} | days positive {sum(v > 0 for v in byday.values())}/{len(byday)}"
          f" | max cash in a day Rs {max(cash.values()):,.0f}")
    print("     by day: " + "  ".join(f"{d} {v:+,.0f}" for d, v in sorted(byday.items())))
    for x in sorted(taken, key=lambda x: -x[7])[:3]:
        print(f"     e.g. {x[0]:%m-%d %H:%M} exp {x[1]} C{x[2]}@{x[4]:.2f} + P{x[3]}@{x[5]:.2f} gap {x[3] - x[2]} paid {x[4] + x[5]:.2f}"
              f" -> net Rs {x[7]:,.0f} ({x[8]}d to expiry)")
    return taken


exp_day = lambda t, e: t.date() == e
P0 = run_pairs("P0 live rules (>=100 ITM, expiry day 14:30-15:29)", lambda t, e: exp_day(t, e) and dtime(14, 30) <= t.time() <= dtime(15, 29))
P1 = run_pairs("P1 any strikes, settlement window 15:00-15:29", lambda t, e: exp_day(t, e) and dtime(15, 0) <= t.time() <= dtime(15, 29))
P2 = run_pairs("P2 any strikes, expiry day all day", lambda t, e: exp_day(t, e))
P3 = run_pairs("P3 any strikes, bought BEFORE expiry day", lambda t, e: t.date() < e)

# ------------------------------------------------------------------ B boxes
section("B. BOX SPREADS on recorded bid/ask (pays exactly K2 - K1)")
first = {}
best_by_day = defaultdict(lambda: -1e9)
for (t, e) in sorted(snap):
    s = spot.get(t)
    if s is None:
        continue
    ch = snap[(t, e)]
    calls, puts = ch.get("CE", {}), ch.get("PE", {})
    ks = sorted(k for k in calls if k in puts and abs(k / s - 1) <= 0.04)
    dleft = max(0, (e - t.date()).days)
    # A(K) = K + askC - bidP (cost to own the forward at K), B(K) = K + bidC - askP (what selling it pays)
    A = {k: k + calls[k][1] - puts[k][0] for k in ks}
    B = {k: k + calls[k][0] - puts[k][1] for k in ks}
    for i, k1 in enumerate(ks):
        for k2 in ks[i + 1:]:
            w = k2 - k1
            if w > 1000:
                break
            for side, edge in (("BUY", B[k2] - A[k1]), ("SELL", B[k1] - A[k2])):
                if edge < 1.0:
                    continue
                if side == "BUY":   # long C1 (ask), short C2 (bid), long P2 (ask), short P1 (bid)
                    legs = [(calls[k1][1], True), (calls[k2][0], False), (puts[k2][1], True), (puts[k1][0], False)]
                    debit = w - edge
                    net = edge * LOT - sum(leg_cost(p, b) for p, b in legs) - 0.0015 * w * LOT - 2 * EXO - debit * LOT * RATE * dleft / 365
                else:               # short C1 (bid), long C2 (ask), short P2 (bid), long P1 (ask)
                    legs = [(calls[k1][0], False), (calls[k2][1], True), (puts[k2][0], False), (puts[k1][1], True)]
                    net = edge * LOT - sum(leg_cost(p, b) for p, b in legs)
                key = (t.date(), e, k1, k2, side)
                best_by_day[t.date()] = max(best_by_day[t.date()], net)
                if net >= 500 and key not in first:
                    first[key] = (t, net, edge, w)
if first:
    nets = [v[1] for v in first.values()]
    dd = defaultdict(list)
    for k, v in first.items():
        dd[k[0]].append(v[1])
    print(f"  boxes with net >= Rs 500 at first sighting: {len(first)} on {len(dd)} days, total Rs {sum(nets):,.0f}, median Rs {st.median(nets):,.0f}")
    print("     by day: " + "  ".join(f"{d} n={len(v)} Rs {sum(v):,.0f}" for d, v in sorted(dd.items())))
    for k, v in sorted(first.items(), key=lambda kv: -kv[1][1])[:3]:
        print(f"     e.g. {v[0]:%m-%d %H:%M} {k[4]} box {k[2]}/{k[3]} exp {k[1]} edge {v[2]:.2f} pts width {v[3]} -> net Rs {v[1]:,.0f}")
else:
    print("  no box with net >= Rs 500 in any recorded minute")
print("  best box net per day (any size): " + "  ".join(f"{d} {v:,.0f}" for d, v in sorted(best_by_day.items())))
okB = len({k[0] for k in first}) >= 5 and sum(v[1] for v in first.values()) > 0
print(f"  VERDICT boxes: {'PASS for paper (fills unverified: no sizes in this data)' if okB else 'REJECT'}")

# ------------------------------------------------------------------ C live monitor
section("C. LIVE MONITOR RECORDS (WebSocket with depth): conversions, reversals, boxes, others")
rng = q("select min(day), max(day), count(distinct day) from mispricing_events")
print(f"  events recorded {rng[0] if rng else None}")
rows = q("""select split_part(event_key, ' ', 1) || case when event_key like 'BOX %' then ' ' || split_part(event_key, ' ', 2) else '' end k,
                   count(*), count(distinct day), round(percentile_cont(0.5) within group (order by best_net)::numeric, 0),
                   round(max(best_net)::numeric, 0),
                   count(*) filter (where best_net >= 500 and snapshots >= 3), count(distinct day) filter (where best_net >= 500 and snapshots >= 3),
                   round(percentile_cont(0.5) within group (order by extract(epoch from last_at - first_at))::numeric, 1)
            from mispricing_events group by 1 order by 2 desc""")
okC = False
for k, n, d, med, mx, n5, d5, dur in rows:
    print(f"  {k:16s} events {n:>6} on {d:>3} days | median best net Rs {med:>8} max Rs {mx:>8} | net>=500 & >=3 readings: {n5} on {d5} days"
          f" | median lasted {dur}s")
    if k.startswith(("CONVERSION", "REVERSAL", "BOX")) and int(d5) >= 5:
        okC = True
g = q("""select day, count(*), round(avg(gap_mid)::numeric, 2), round(max(best_exec)::numeric, 2),
                count(*) filter (where best_exec >= 15) from mispricing_gap_minutes where day >= current_date - 30 group by 1 order by 1""")
if g:
    print("  reversal gap (points, executable before charges; ~15 points covers a reversal's charges):")
    print("     " + "  ".join(f"{d} max {mx} min>=15:{n15}" for d, n, avg, mx, n15 in g))
print(f"  VERDICT conversions/reversals/live boxes: {'PASS for paper' if okC else 'REJECT'}")

# ------------------------------------------------------------------ D realistic fills
section("D. CAN THEY ACTUALLY BE CAUGHT? The monitor's own paper executions (rule fixed 20 Dec before looking)")
print("  rule: realistic only if the LEG-BY-LEG fill (each leg at its own live price and size, a delay apart) nets > 0 in total,")
print("        is positive on >= 5 different days, and its median per trade is > 0; otherwise the signal is not capturable.")
okD = {}
for det, n, days, st_, exp_, real, seqn, seqpos, seqdays, seqmed, leg in q("""
        select detector, count(*), count(distinct day), string_agg(distinct status, ','),
               round(sum(expected_net)::numeric), round(sum(realized_net)::numeric),
               round(coalesce(sum(seq_net), 0)::numeric), count(*) filter (where seq_net > 0),
               count(distinct day) filter (where seq_net > 0),
               round(coalesce(percentile_cont(0.5) within group (order by seq_net), 0)::numeric),
               round(coalesce(sum(seq_legging), 0)::numeric)
        from mispricing_trades group by 1 order by 2 desc"""):
    print(f"  {det:12s} executions {n:>6} on {days:>3} days | expected at detection Rs {exp_:>10} | after the delay Rs {real:>10}"
          f" | LEG-BY-LEG Rs {seqn:>10} (positive {seqpos}, on {seqdays} days, median Rs {seqmed}, legging loss Rs {leg})")
    okD[det] = float(seqn) > 0 and int(seqdays) >= 5 and float(seqmed) > 0
for det, kind, st_, n, entry, ex, margin in q("""
        select detector, kind, status, count(*), round(sum(entry_net)::numeric), round(coalesce(sum(exit_net), 0)::numeric),
               round(max(margin)::numeric) from mispricing_positions group by 1, 2, 3 order by 1, 2, 3"""):
    print(f"  positions {det:10s} {kind:12s} {st_:9s} n={n:>4} locked at entry Rs {entry:>9} realized Rs {ex:>9} max margin Rs {margin}")
for det, ok in okD.items():
    print(f"  VERDICT {det}: {'CAPTURABLE on paper' if ok else 'NOT CAPTURABLE (edge disappears when legs are filled for real)'}")

# ------------------------------------------------------------------ E diagnostic: why so few reversal positions
section("E. REVERSAL PAPER BOOK DIAGNOSTIC (why only a few positions)")
for r in q("""select day, status, coalesce(seq_status,'-'), count(*), round(sum(realized_net)::numeric), round(coalesce(sum(seq_net),0)::numeric),
                     count(*) filter (where seq_net >= 800), count(distinct split_part(description, ' ', 2))
              from mispricing_trades where detector='CONVERSION' group by 1,2,3 order by 1,2,3"""):
    print("  " + " | ".join(r))
for r in q("select id, kind, strike, expiry, lots, entry_at, round(entry_net::numeric), round(hold_cash::numeric), round(margin::numeric), status, source from mispricing_positions order by id"):
    print("  position " + " | ".join(r))
for r in q("select description, detected_at, status, coalesce(seq_status,'-'), round(seq_net::numeric), lots_filled from mispricing_trades where detector='CONVERSION' order by detected_at desc limit 8"):
    print("  recent " + " | ".join(r)[:200])

# ------------------------------------------------------------------ F reversal backtest with capital
section("F. REVERSAL BACKTEST: every recorded live signal, filled LEG BY LEG, through a Rs 10 lakh paper account")
print("  rules (same as the live paper book): one position per kind/strike/expiry, net after all charges >= Rs 800,")
print("  capital per lot = Zerodha margin Rs 75,111 / 0.9 (liquid-ETF haircut) + 5% of notional as futures MTM cash,")
print("  held to expiry (payoff locked at entry), capital freed after expiry. Only fills on recorded days 3-18 Dec 2026.")
CAPR, MARGIN = 1_000_000, 75_111
rows = q("""select detected_at, description, seq_status, coalesce(seq_lots, 0), coalesce(seq_net, 0), lots_filled, realized_net, status
            from mispricing_trades where detector='CONVERSION' order by detected_at""")
for label, use_seq in (("LEG-BY-LEG fills (realistic)", True), ("simultaneous fills after the delay (optimistic)", False)):
    held, taken, skipped = {}, [], defaultdict(int)
    for at, desc, sst, slots, snet, lf, rnet, stt in rows:
        t = datetime.fromisoformat(at[:19]); p_ = desc.split()
        if len(p_) < 3:
            skipped["unreadable"] += 1; continue
        kind, k, e = p_[0], int(float(p_[1])), date.fromisoformat(p_[2])
        lots, net = (int(slots), float(snet)) if use_seq else (int(lf or 0), float(rnet or 0))
        ok = (sst if use_seq else stt) in ("FILLED", "PARTIAL")
        for key in [x for x, v in held.items() if t.date() > v[0]]:
            del held[key]
        if not ok or lots < 1:
            skipped["not filled"] += 1; continue
        if net < 800:
            skipped["below Rs 800"] += 1; continue
        key = (kind, k, e)
        if key in held:
            skipped["already held"] += 1; continue
        per = MARGIN / 0.9 + 0.05 * k * LOT
        free = CAPR - sum(v[1] for v in held.values())
        fit = min(lots, int(free // per))
        if fit < 1:
            skipped["no capital"] += 1; continue
        held[key] = (e, fit * per)
        taken.append((t, kind, k, e, fit, net * fit / lots, fit * per))
    if not taken:
        print(f"  {label}: nothing taken {dict(skipped)}"); continue
    tot = sum(x[5] for x in taken)
    capdays = sum(x[6] * max(1, (x[3] - x[0].date()).days) for x in taken)
    span = max(1, (max(x[3] for x in taken) - min(x[0].date() for x in taken)).days)
    print(f"\n  {label}: positions {len(taken)} | locked Rs {tot:,.0f} | per position mean Rs {tot / len(taken):,.0f}"
          f" min Rs {min(x[5] for x in taken):,.0f} | on capital actually tied {tot / capdays * 365 * 100:.1f}%/yr"
          f" | on the whole Rs 10L over {span} days {tot / CAPR / span * 365 * 100:.1f}%/yr (+ ~6.5% if the Rs 10L sits in liquid ETF)")
    print(f"     skipped: {dict(skipped)}")
    byd = defaultdict(lambda: [0, 0.0])
    for x in taken:
        byd[x[0].date()][0] += 1; byd[x[0].date()][1] += x[5]
    print("     by day: " + "  ".join(f"{d} n={v[0]} Rs {v[1]:,.0f}" for d, v in sorted(byd.items())))
    for x in taken[:12]:
        print(f"     {x[0]:%m-%d %H:%M} {x[1]} {x[2]} exp {x[3]} lots {x[4]} locked Rs {x[5]:,.0f} capital Rs {x[6]:,.0f}")
print("\ndone")
