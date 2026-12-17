#!/usr/bin/env python3
"""ETF vs MCX (and ETF vs ETF) gap backtest on Zerodha minute candles (mode gaplab). RESEARCH ONLY, no orders.

Rules = the recorder's rules fixed on 17 Dec 2026, adapted to candles (no bid/ask in history):
  baseline   median close ratio ETF/FUT of the previous trading day (>= 200 minutes where BOTH traded),
             rolled forward by carry exp(6.5% * calendar days / 365) for futures pairs
  signal     |ln(etf / (beta * fut))| >= round-trip charges + spread cost + 10 bps, 09:20-15:00, both traded that minute
  fill       NEXT minute's close (we cannot act inside the minute), paying half a spread per leg per order
  exit       deviation back through 0 (decided at minute u, filled at u+1 close) or forced at 15:19
  size       qa = floor(Rs 1L / fut price) lots (min 1), qb = round(qa * fut / etf); at most 3 trades/pair/day, one at a time
  spread     assumed 2 ticks wide on each leg (conservative for these liquid instruments)
Candle closes are last trades, not simultaneous quotes: results are an OPTIMISTIC upper bound. If even this fails,
the idea is rejected without waiting for the 40 recorded days. Nothing here is tuned.
Prints no tokens, IDs or e-mails (Actions logs are public).
"""
import csv, io, json, math, os, statistics as st, subprocess, sys, time, urllib.request, urllib.parse
from datetime import date, datetime, timedelta

ENV = {}
for line in os.environ.get("SVC_ENV", "").splitlines():
    if "=" in line:
        k, v = line.split("=", 1)
        ENV.setdefault(k.strip(), v.strip().strip("'\""))
API_KEY = ENV.get("ZERODHA_API_KEY", "")
TOKEN = subprocess.run("psql -X -At -c \"select access_token from broker_accounts where access_token is not null order by updated_at desc limit 1\"",
                       shell=True, capture_output=True, text=True).stdout.strip()
HDR = {"X-Kite-Version": "3", "Authorization": f"token {API_KEY}:{TOKEN}"}
CARRY, BUFFER, LEG, MAXT = 0.065, 10.0, 100_000, 3


def get(url, raw=False):
    for i in range(4):
        try:
            r = urllib.request.urlopen(urllib.request.Request(url, headers=HDR), timeout=60).read()
            return r.decode() if raw else json.loads(r)
        except Exception as e:
            if i == 3:
                raise
            time.sleep(1.5 * (i + 1))


def instruments(ex):
    return list(csv.DictReader(io.StringIO(get(f"https://api.kite.trade/instruments/{ex}", raw=True))))


def candles(token, frm, to, cont=False):
    out, d = [], frm
    while d <= to:
        e = min(to, d + timedelta(days=55))
        q = urllib.parse.urlencode({"from": f"{d} 09:00:00", "to": f"{e} 23:59:59", "continuous": 1 if cont else 0})
        try:
            out += get(f"https://api.kite.trade/instruments/historical/{token}/minute?{q}")["data"]["candles"]
        except Exception as ex:
            print(f"      chunk {d}..{e}: {type(ex).__name__} {str(ex)[:80]}")
        time.sleep(0.35)
        d = e + timedelta(days=1)
    bars = {}
    for c in out:
        ts = datetime.fromisoformat(c[0][:19])
        if c[5] and c[5] > 0:
            bars[ts] = c[4]          # close, only minutes with volume
    return bars


def etf_charges(v, buy):
    b = min(20, 0.0003 * v); ex = 0.0000297 * v; se = 0.000001 * v
    return b + ex + se + 0.18 * (b + ex + se) + (0.00003 * v if buy else 0)


def mcx_charges(v, buy):
    b = min(20, 0.0003 * v); ex = 0.000021 * v; se = 0.000001 * v
    return b + (0 if buy else 0.0001 * v) + ex + se + 0.18 * (b + ex + se) + (0.00002 * v if buy else 0)


def run_pair(name, fut, etf, fut_tick, etf_tick, fut_is_mcx, mult=1.0):
    """fut/etf: {minute: close}. mult: rupees per price point per lot of the 'fut' leg."""
    days = sorted({t.date() for t in fut} & {t.date() for t in etf})
    trades, skipped_roll, prev_beta_day, gapdist = [], 0, None, []
    by_day = {}
    for t in set(fut) & set(etf):
        by_day.setdefault(t.date(), []).append(t)
    prev = None
    for d in days:
        mins = sorted(by_day.get(d, []))
        if prev is not None and len(by_day.get(prev, [])) >= 200:
            r = sorted(etf[t] / fut[t] for t in by_day[prev])
            beta = r[len(r) // 2]
            if fut_is_mcx:
                beta *= math.exp(CARRY * (d - prev).days / 365)
            # contract roll inside a continuous series: today's median ratio jumps vs baseline -> skip the day
            today_med = sorted(etf[t] / fut[t] for t in mins)[len(mins) // 2] if mins else beta
            if fut_is_mcx and abs(math.log(today_med / beta)) * 1e4 > 40:
                skipped_roll += 1
                prev = d
                continue
            n_today, i = 0, 0
            while i < len(mins) - 1:
                t = mins[i]
                if not (t.time() >= datetime.strptime("09:20", "%H:%M").time() and t.time() <= datetime.strptime("15:00", "%H:%M").time()):
                    i += 1; continue
                dev = math.log(etf[t] / (beta * fut[t])) * 1e4
                gapdist.append(abs(dev))
                fp, ep = fut[t], etf[t]
                qa = max(1, math.floor(LEG / (fp * mult)))
                qb = max(1, round(qa * fp * mult / ep))
                va, vb = qa * fp * mult, qb * ep
                chg = (mcx_charges(va, True) + mcx_charges(va, False) if fut_is_mcx else etf_charges(va, True) + etf_charges(va, False)) \
                      + etf_charges(vb, True) + etf_charges(vb, False)
                spread_bps = (fut_tick / fp + etf_tick / ep) * 2 * 1e4     # half of a 2-tick spread, 4 orders
                need = chg / vb * 1e4 + spread_bps + BUFFER
                if n_today >= MAXT or abs(dev) < need:
                    i += 1; continue
                side = -1 if dev > 0 else 1          # dev>0: ETF rich -> short ETF, long future
                e = mins[i + 1]
                if e.time() > datetime.strptime("15:19", "%H:%M").time():
                    break
                entry_f, entry_e = fut[e], etf[e]
                j, x = i + 1, None
                while j < len(mins) - 1:
                    u = mins[j]
                    du = math.log(etf[u] / (beta * fut[u])) * 1e4
                    if u.time() >= datetime.strptime("15:19", "%H:%M").time() or (du <= 0 if dev > 0 else du >= 0):
                        x = mins[j + 1] if u.time() < datetime.strptime("15:19", "%H:%M").time() else u
                        break
                    j += 1
                if x is None:
                    x = mins[-1]
                pnl_e = side * qb * (etf[x] - entry_e)
                pnl_f = -side * qa * mult * (fut[x] - entry_f)
                spread_cost = qb * etf_tick * 2 + qa * mult * fut_tick * 2      # half-spread on 4 orders, 2-tick spread
                net = pnl_e + pnl_f - chg - spread_cost
                trades.append((d, net, dev, (x - e).seconds // 60, va + vb))
                n_today += 1
                i = mins.index(x) + 1
        prev = d
    return report(name, days, trades, skipped_roll, gapdist)


def report(name, days, trades, skipped, gapdist):
    print(f"\n== {name}: {len(days)} days with both legs ({days[0] if days else '-'} .. {days[-1] if days else '-'}), roll days skipped {skipped}")
    if gapdist:
        g = sorted(gapdist)
        q = lambda p: g[min(len(g) - 1, int(p * len(g)))]
        print(f"   |gap| from baseline (bps, all minutes): median {q(.5):.1f}  p90 {q(.9):.1f}  p99 {q(.99):.1f}  max {g[-1]:.1f}")
    if not trades:
        print("   trades 0 -> no executable gap after costs, even on optimistic candle prices")
        return
    nets = [t[1] for t in trades]
    m, sd = st.mean(nets), (st.stdev(nets) if len(nets) > 1 else 0)
    tstat = m / (sd / math.sqrt(len(nets))) if sd else 0
    per_day = {}
    for t in trades:
        per_day[t[0]] = per_day.get(t[0], 0) + t[1]
    months = {}
    for d, v in per_day.items():
        months[d.strftime("%Y-%m")] = months.get(d.strftime("%Y-%m"), 0) + v
    h = len(nets) // 2
    cum, peak, dd = 0, 0, 0
    for d in sorted(per_day):
        cum += per_day[d]; peak = max(peak, cum); dd = min(dd, cum - peak)
    print(f"   trades {len(nets)} on {len(per_day)} days | net total Rs {sum(nets):,.0f} | mean {m:,.0f} median {st.median(nets):,.0f} t {tstat:.2f}"
          f" | win {sum(n > 0 for n in nets) / len(nets):.0%}")
    print(f"   worst trade {min(nets):,.0f} | worst day {min(per_day.values()):,.0f} | max drawdown {dd:,.0f} | avg hold {st.mean(t[3] for t in trades):.0f} min"
          f" | gross position ~Rs {st.mean(t[4] for t in trades):,.0f}")
    print(f"   halves: first {sum(nets[:h]):,.0f}  second {sum(nets[h:]):,.0f} | months positive {sum(v > 0 for v in months.values())}/{len(months)}")
    print("   by month: " + "  ".join(f"{k} {v:,.0f}" for k, v in sorted(months.items())))
    p1 = m > 0 and tstat >= 2; p2 = sum(nets[:h]) > 0 and sum(nets[h:]) > 0
    p3 = min(nets) >= -1000 and min(per_day.values()) >= -2000; p6 = st.median(nets) >= 100
    print(f"   rules: P1 mean>0,t>=2 {p1} | P2 halves {p2} | P3 worst trade/day {p3} | P6 median>=100 {p6} | (n>=20: {len(nets) >= 20})"
          f" -> {'PASSES ON CANDLES (still needs the bid/ask recording)' if p1 and p2 and p3 and p6 and len(nets) >= 20 else 'FAILS'}")


def main():
    if not (API_KEY and TOKEN):
        print("Zerodha not connected (no key or session token)"); return
    to = date.today() - timedelta(days=1)
    frm = to - timedelta(days=730)
    print(f"period requested {frm} .. {to} (2 years). RESEARCH ONLY.")
    nse = {r["tradingsymbol"]: r["instrument_token"] for r in instruments("NSE") if r["segment"] == "NSE"}
    mcx = [r for r in instruments("MCX") if r["instrument_type"] == "FUT" and r["name"] in ("GOLDPETAL", "SILVERMIC")]
    data = {}
    for s in ("GOLDBEES", "HDFCGOLD", "SILVERBEES", "HDFCSILVER"):
        data[s] = candles(nse[s], frm, to)
        ds = sorted({t.date() for t in data[s]})
        print(f"   {s}: {len(data[s])} minutes, {len(ds)} days, from {ds[0] if ds else '-'}")
    for base, tick in (("GOLDPETAL", 1.0), ("SILVERMIC", 1.0)):
        near = sorted((r for r in mcx if r["name"] == base), key=lambda r: r["expiry"])
        if not near:
            print(f"   {base}: no contracts listed"); continue
        c = near[0]
        lot_mult = float(c.get("multiplier") or 1) or 1
        tick = float(c.get("tick_size") or tick) or tick
        cont = candles(c["instrument_token"], frm, to, cont=True)
        ds = sorted({t.date() for t in cont})
        print(f"   {base} continuous (nearest contract, multiplier {lot_mult:g}): {len(cont)} minutes, {len(ds)} days, from {ds[0] if ds else '-'}")
        if len(ds) < 30:
            # Kite may not stitch minute data: fall back to every listed contract's own history (recent months only)
            own = {}
            for r in near:
                b = candles(r["instrument_token"], frm, to)
                ex = date.fromisoformat(r["expiry"])
                for t, v in b.items():
                    if (ex - t.date()).days >= 10 and t not in own:   # same roll rule as the recorder
                        own[t] = v
            ds = sorted({t.date() for t in own})
            print(f"   {base} from listed contracts only: {len(own)} minutes, {len(ds)} days, from {ds[0] if ds else '-'}")
            cont = own
        data[base] = (cont, lot_mult, tick)
    for base, etf, etick in (("GOLDPETAL", "GOLDBEES", 0.01), ("SILVERMIC", "SILVERBEES", 0.01)):
        if base in data and data[base][0]:
            f, mult, ft = data[base]
            run_pair(f"{base} vs {etf}", f, data[etf], ft, etick, True, mult)
    for a, b in (("HDFCGOLD", "GOLDBEES"), ("HDFCSILVER", "SILVERBEES")):
        run_pair(f"{a} vs {b} (ETF vs ETF)", data[a], data[b], 0.01, 0.01, False)
    print("\ndone (candle closes are trades, not quotes: real results can only be worse)")


main()
