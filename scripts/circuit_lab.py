#!/usr/bin/env python3
"""Upper-circuit (price band) continuation test on Zerodha daily candles (mode circuitlab). RESEARCH ONLY, no orders.

Hypothesis (fixed 17 Dec 2026, before running): a stock that closes LOCKED at its upper price band (5/10/20%) leaves
buyers unfilled; if that demand carries over, buying at the NEXT day's open still earns more than costs.

Rules (not tuned):
  signal day d   close == high, close/prev_close - 1 within 0.15 pts of +5%, +10% or +20%, close >= Rs 20,
                 turnover (close*volume) >= Rs 1 crore, NSE EQ series stocks listed today (survivorship: optimistic)
  entry          open of d+1 + 0.10% slippage; skipped if d+1 is itself locked (open == high == low: cannot buy)
  PRIMARY exit   close of d+2 (2-day hold) - 0.10% slippage
  also shown     exit d+1 close, d+5 close (not used for the verdict)
  costs          delivery: STT 0.1% each side, stamp 0.015% buy, exchange 0.00297% + SEBI + GST, DP Rs 15.93 on sell
  size           Rs 40,000 per position, at most 5 new positions a day (Rs 2 lakh); if more signals, highest turnover first
  market         same-period NIFTYBEES return subtracted for the market-adjusted view
Pass (all): mean net > 0 with t >= 2 on daily-portfolio P&L; both halves positive; market-adjusted mean > 0;
            worst day >= -Rs 6,000; >= 100 trades. Otherwise REJECT.
Prints no tokens, IDs or e-mails.
"""
import csv, io, json, math, os, statistics as st, subprocess, time, urllib.request, urllib.parse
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
POS, MAXNEW, SLIP = 40_000, 5, 0.001
BANDS = (5, 10, 20)


def get(url, raw=False):
    for i in range(5):
        try:
            r = urllib.request.urlopen(urllib.request.Request(url, headers=HDR), timeout=60).read()
            return r.decode() if raw else json.loads(r)
        except Exception:
            if i == 4:
                return None
            time.sleep(1.0 * (i + 1))


def day_candles(token, frm, to):
    out, d = [], frm
    while d <= to:
        e = min(to, d + timedelta(days=1900))
        q = urllib.parse.urlencode({"from": f"{d} 00:00:00", "to": f"{e} 23:59:59"})
        j = get(f"https://api.kite.trade/instruments/historical/{token}/day?{q}")
        if j:
            out += j["data"]["candles"]
        time.sleep(0.34)
        d = e + timedelta(days=1)
    return [(date.fromisoformat(c[0][:10]), c[1], c[2], c[3], c[4], c[5]) for c in out]


def costs(buy_val, sell_val):
    def side(v, buy):
        b = 0.0  # Zerodha equity delivery brokerage is zero
        ex = 0.0000297 * v; se = 0.000001 * v
        return b + 0.001 * v + ex + se + 0.18 * (b + ex + se) + (0.00015 * v if buy else 0)
    return side(buy_val, True) + side(sell_val, False) + 15.93


def tstat(x):
    return st.mean(x) / (st.stdev(x) / math.sqrt(len(x))) if len(x) > 2 and st.stdev(x) > 0 else 0.0


def main():
    if not (API_KEY and TOKEN):
        print("Zerodha not connected"); return
    to = date.today() - timedelta(days=1)
    frm = date(2021, 1, 1)
    inst = list(csv.DictReader(io.StringIO(get("https://api.kite.trade/instruments/NSE", raw=True))))
    eq = [r for r in inst if r["segment"] == "NSE" and r["instrument_type"] == "EQ" and r["tradingsymbol"].isalnum()
          and not r["tradingsymbol"].endswith(("BEES", "ETF", "IETF")) and "-" not in r["tradingsymbol"]]
    print(f"period {frm} .. {to}; NSE EQ symbols listed today: {len(eq)} (delisted stocks missing -> optimistic). RESEARCH ONLY.", flush=True)
    nb = {r["tradingsymbol"]: r["instrument_token"] for r in inst}.get("NIFTYBEES")
    mkt = {c[0]: c for c in day_candles(nb, frm, to)}
    signals, done = [], 0
    for r in eq:
        bars = day_candles(r["instrument_token"], frm, to)
        done += 1
        if done % 300 == 0:
            print(f"   fetched {done}/{len(eq)}, signals so far {len(signals)}", flush=True)
        for i in range(1, len(bars) - 5):
            d, o, h, l, c, v = bars[i]
            pc = bars[i - 1][4]
            if pc <= 0 or c < 20 or c * v < 1e7 or c != h:
                continue
            ch = (c / pc - 1) * 100
            band = next((b for b in BANDS if abs(ch - b) <= 0.15), None)
            if band is None:
                continue
            n1, n2, n5 = bars[i + 1], bars[i + 2], bars[i + 5]
            locked_next = n1[1] == n1[2] == n1[3]
            signals.append({"d": d, "sym": r["tradingsymbol"], "band": band, "turn": c * v, "locked_next": locked_next,
                            "gap": n1[1] / c - 1, "o1": n1[1], "c1": n1[4], "c2": n2[4], "c5": n5[4], "d2": n2[0], "d5": n5[0], "d1": n1[0]})
    print(f"\nsignals {len(signals)}; next day also locked (not buyable at open): {sum(s['locked_next'] for s in signals)}")
    if not signals:
        return
    print(f"overnight gap after a locked close (cannot be captured): mean {st.mean(s['gap'] for s in signals) * 100:.2f}% "
          f"median {st.median(s['gap'] for s in signals) * 100:.2f}%")
    byday = {}
    for s in signals:
        if not s["locked_next"]:
            byday.setdefault(s["d"], []).append(s)
    trades = []
    for d, ss in byday.items():
        for s in sorted(ss, key=lambda x: -x["turn"])[:MAXNEW]:
            qty = max(1, int(POS // (s["o1"] * (1 + SLIP))))
            buy = qty * s["o1"] * (1 + SLIP)
            res = {}
            for k, px, dd in (("x1", s["c1"], s["d1"]), ("x2", s["c2"], s["d2"]), ("x5", s["c5"], s["d5"])):
                sell = qty * px * (1 - SLIP)
                net = sell - buy - costs(buy, sell)
                m0, m1 = mkt.get(s["d1"]), mkt.get(dd)
                mret = (m1[4] / m0[1] - 1) if m0 and m1 else 0.0
                res[k] = (net, net - mret * buy)
            trades.append({**s, **res, "buy": buy})
    trades.sort(key=lambda t: t["d"])
    for k, label in (("x2", "PRIMARY: buy d+1 open, sell d+2 close"), ("x1", "buy d+1 open, sell d+1 close"), ("x5", "buy d+1 open, sell d+5 close")):
        nets = [t[k][0] for t in trades]
        adj = [t[k][1] for t in trades]
        pday = {}
        for t in trades:
            pday[t["d"]] = pday.get(t["d"], 0) + t[k][0]
        dv = [pday[d] for d in sorted(pday)]
        h = len(dv) // 2
        print(f"\n== {label}")
        print(f"   trades {len(nets)} on {len(dv)} days | total Rs {sum(nets):,.0f} | mean/trade {st.mean(nets):,.0f} median {st.median(nets):,.0f}"
              f" | win {sum(n > 0 for n in nets) / len(nets):.0%} | t(daily) {tstat(dv):.2f}")
        print(f"   market-adjusted mean/trade {st.mean(adj):,.0f} | worst trade {min(nets):,.0f} | worst day {min(dv):,.0f} | halves {sum(dv[:h]):,.0f} / {sum(dv[h:]):,.0f}")
        yrs = {}
        for t in trades:
            yrs.setdefault(t["d"].year, []).append(t[k][0])
        print("   by year: " + "  ".join(f"{y} n={len(v)} {sum(v):,.0f}" for y, v in sorted(yrs.items())))
        bands = {}
        for t in trades:
            bands.setdefault(t["band"], []).append(t[k][0])
        print("   by band: " + "  ".join(f"{b}% n={len(v)} mean {st.mean(v):,.0f}" for b, v in sorted(bands.items())))
        if k == "x2":
            ok = st.mean(nets) > 0 and tstat(dv) >= 2 and sum(dv[:h]) > 0 and sum(dv[h:]) > 0 and st.mean(adj) > 0 \
                 and min(dv) >= -6000 and len(nets) >= 100
            print(f"   VERDICT: {'PASS (paper only next; real money needs your approval)' if ok else 'REJECT'}")
    print("\ndone")


main()
