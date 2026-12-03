#!/usr/bin/env python3
"""Runs backtests on the server through its own API and prints a compact table.

Runs ON the server (called by ci_server_research.sh). Mints a short-lived admin access token with the
server's JWT_SECRET (from the environment, never printed). Output has no secrets or account data:
Actions logs on this repo are public.

usage: research.py PLAN.json            run the plan
       research.py --enable ID[,ID...]  enable these strategies (PAPER) and disable every other one
"""
import base64, datetime as dt, hashlib, hmac, json, os, sys, time, urllib.request, urllib.error

API = "http://localhost:8081"


def b64(b):
    return base64.urlsafe_b64encode(b).rstrip(b"=").decode()


def token():
    secret = os.environ["JWT_SECRET"].encode()
    now = int(time.time())
    head = {"alg": "HS256", "typ": "JWT"}
    body = {"sub": os.environ["ADMIN_EMAIL"], "userId": int(os.environ["ADMIN_ID"]), "role": "ADMIN",
            "typ": "access", "iat": now, "exp": now + 6 * 3600}
    msg = b64(json.dumps(head).encode()) + "." + b64(json.dumps(body).encode())
    return msg + "." + b64(hmac.new(secret, msg.encode(), hashlib.sha256).digest())


TOKEN = None


def call(method, path, data=None, timeout=60):
    req = urllib.request.Request(API + path, method=method,
                                 data=None if data is None else json.dumps(data).encode(),
                                 headers={"Authorization": "Bearer " + TOKEN, "Content-Type": "application/json"})
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            raw = r.read()
            return json.loads(raw) if raw else None
    except urllib.error.HTTPError as e:
        raise RuntimeError(f"{method} {path} -> {e.code} {e.read()[:300]!r}")


def date_of(s):
    today = dt.date.today()
    if s == "today":
        return today.isoformat()
    if s.startswith("-") and s.endswith("y"):
        return (today - dt.timedelta(days=int(round(365.25 * int(s[1:-1]))))).isoformat()
    if s.startswith("-") and s.endswith("d"):
        return (today - dt.timedelta(days=int(s[1:-1]))).isoformat()
    return s


def load_index_minutes(years):
    today = dt.date.today()
    frm = (today - dt.timedelta(days=int(365.25 * years))).isoformat()
    r = call("POST", "/api/admin/core/data/load", {"from": frm, "to": today.isoformat()})
    print("== index minute+daily load from", frm, "started:", r.get("started") if isinstance(r, dict) else r)
    status = {}
    for _ in range(360):
        status = call("GET", "/api/core/data/status")["history"]
        if status.get("state") != "RUNNING":
            break
        time.sleep(10)
    print("== index load:", status.get("state"), "jobs", status.get("done"), "/", status.get("jobs"),
          "bars", status.get("bars"), "errors", len(status.get("errors") or []))
    for e in (status.get("errors") or [])[:5]:
        print("   ", str(e)[:160])
    for c in call("GET", "/api/core/data/coverage") or []:
        if c.get("symbol") in ("NIFTY_50", "INDIA_VIX"):
            print("  ", c.get("symbol"), c.get("timeframe"), c.get("from") or c.get("min"), c.get("to") or c.get("max"), c.get("bars") or c.get("count"))


def wait_for_history(years):
    status = call("GET", "/api/core/data/status")["history"]
    today = dt.date.today()
    frm = (today - dt.timedelta(days=int(365.25 * years) + 30)).isoformat()
    cov = call("GET", "/api/core/data/coverage")
    print("== data coverage before run")
    for c in cov if isinstance(cov, list) else []:
        if c.get("symbol") in ("NIFTY_50", "NIFTY_BANK", "INDIA_VIX", "RELIANCE"):
            print("  ", c.get("symbol"), c.get("timeframe"), c.get("from") or c.get("min"), c.get("to") or c.get("max"), c.get("bars") or c.get("count"))
    if status.get("state") != "RUNNING":
        r = call("POST", "/api/admin/core/data/load", {"from": frm, "to": today.isoformat()})
        print("== daily history load from", frm, "started:", r.get("started") if isinstance(r, dict) else r)
    for _ in range(240):
        status = call("GET", "/api/core/data/status")["history"]
        if status.get("state") != "RUNNING":
            break
        time.sleep(10)
    print("== history load:", status.get("state"), "jobs", status.get("done"), "/", status.get("jobs"),
          "bars", status.get("bars"), "errors", len(status.get("errors") or []))
    for e in (status.get("errors") or [])[:5]:
        print("   ", str(e)[:160])


def wait_for_bhavcopy(years):
    today = dt.date.today()
    frm = (today - dt.timedelta(days=int(365.25 * years))).isoformat()
    r = call("POST", "/api/admin/core/data/bhavcopy", {"from": frm, "to": today.isoformat()})
    print("== option bhavcopy load from", frm, "started:", r.get("started") if isinstance(r, dict) else r)
    status = {}
    for i in range(1080):  # up to 3 hours
        status = call("GET", "/api/core/data/status")
        b = status["bhavcopy"]
        if i % 60 == 0:
            print("   bhavcopy:", {k: b.get(k) for k in ("state", "at", "days", "rows")}, flush=True)
        if b.get("state") not in ("RUNNING",):
            break
        time.sleep(10)
    b = status["bhavcopy"]
    errs = b.get("errors") or []
    print("== bhavcopy:", b.get("state"), "days", b.get("days"), "rows", b.get("rows"), "errors", len(errs))
    for e in errs[:8]:
        print("   ", str(e)[:160])


def fmt(v, nd=0):
    if v is None:
        return "-"
    try:
        return f"{float(v):,.{nd}f}"
    except (TypeError, ValueError):
        return str(v)


def run_plan(path):
    plan = json.load(open(path))
    if plan.get("loadIndexMinuteYears"):
        load_index_minutes(plan["loadIndexMinuteYears"])
    if plan.get("loadDailyYears"):
        wait_for_history(plan["loadDailyYears"])
    if plan.get("loadBhavcopyYears"):
        wait_for_bhavcopy(plan["loadBhavcopyYears"])
    for cal in plan.get("calibration", []):
        q = f"/api/core/data/calibration?underlying={cal['underlying']}&from={date_of(cal['from'])}&to={date_of(cal['to'])}"
        rep = call("GET", q)
        print(f"== pricing model vs market: {cal['underlying']} {date_of(cal['from'])}..{date_of(cal['to'])}")
        for key in ("closes", "intraday"):
            src = rep.get(key) or {}
            print(f"  [{key}] days={src.get('days')}")
            for k, v in (src.get("cells") or {}).items():
                print(f"    {k:32} n={v['n']:>7}  avgErr={v['meanAbsErrorPct']:>6}%  bias={v['biasPct']:>6}%")
    ids = []
    for item in plan["runs"]:
        req = dict(item["req"])
        req["from"], req["to"] = date_of(req["from"]), date_of(req["to"])
        try:
            r = call("POST", "/api/backtest/runs", req)
            ids.append((item["label"], r["id"]))
        except Exception as e:
            print("SUBMIT FAILED", item["label"], e)
    rows = []
    for label, rid in ids:
        for _ in range(1440):
            r = call("GET", f"/api/backtest/runs/{rid}")
            if r["status"] not in ("QUEUED", "RUNNING"):
                break
            time.sleep(5)
        s = r.get("summary") or {}
        m = s.get("metrics") or {}
        g = s.get("gate") or {}
        failed = [c["name"] for c in g.get("checks", []) if not c.get("pass")]
        oos = (s.get("outOfSample") or {}).get("netPnl")
        rows.append([label, r["status"], m.get("trades"), fmt(m.get("netPnl")), fmt(m.get("profitFactor"), 2),
                     fmt(m.get("maxDrawdownPct"), 1), fmt(m.get("returnPct"), 1), fmt(m.get("winRatePct"), 0),
                     fmt(m.get("tradesPerMonth"), 1), s.get("dataQuality"), fmt(s.get("profitableSharePct"), 0),
                     fmt(oos), "PASS" if g.get("pass") else "fail", ", ".join(failed)[:90]])
        if r.get("error"):
            rows[-1][-1] = "ERROR " + str(r["error"])[:80]
        if s.get("pricingCorrection"):
            pc = s["pricingCorrection"]
            keys = [k for k in pc if k.startswith(("expiry day", "1 day"))]
            print(f"   [{label}] model price multipliers: " + ", ".join(f"{k}={pc[k]:.2f}" for k in keys))
        if s.get("bestParams"):
            print(f"   [{label}] best params: {json.dumps(s['bestParams'])[:300]}")
        for n in (s.get("notes") or [])[:3]:
            if str(n).startswith("Benchmark"):
                print(f"   [{label}] {n}")
        mc = s.get("monteCarlo") or {}
        print(f"   [{label}] id={rid} charges={fmt(m.get('charges'))} gross={fmt(m.get('grossPnl'))} "
              f"maxDD={fmt(m.get('maxDrawdown'))} worstWeek={fmt(m.get('worstWeek'))} mcP95DD={fmt(mc.get('p95MaxDrawdown'))} "
              f"avgHoldMin={fmt(m.get('avgHoldMinutes'))} sharpe={fmt(m.get('sharpe'), 2)}")
    if plan.get("printTrades"):
        for label, rid in ids:
            r = call("GET", f"/api/backtest/runs/{rid}")
            res = r.get("result") or {}
            print(f"== TRADES-JSON-BEGIN {label}")
            for t in res.get("trades") or []:
                print("TRADE " + json.dumps(t, separators=(",", ":")))
            print(f"== TRADES-JSON-END {label}")
    if plan.get("monthly"):
        print()
        print("== month by month (trading P&L only; collateral yield adds ~0.54%/month on top)")
        print("run | months | avg %/mo | median | months >=2% | >=2.5% | losing | worst mo % | best mo % | max lots")
        for label, rid in ids:
            r = call("GET", f"/api/backtest/runs/{rid}")
            res = r.get("result") or {}
            cap = ((r.get("summary") or {}).get("capital")) or 500000
            by = {}
            for e in res.get("equity") or []:
                by[str(e["date"])[:7]] = by.get(str(e["date"])[:7], 0) + float(e.get("dayPnl") or 0)
            months = [v / cap * 100 for _, v in sorted(by.items())]
            lots = [int((t.get("meta") or {}).get("lots") or 0) for t in res.get("trades") or []]
            if not months:
                continue
            srt = sorted(months)
            med = srt[len(srt) // 2]
            print(f"{label} | {len(months)} | {sum(months)/len(months):.2f} | {med:.2f} | {sum(m >= 2 for m in months)} | "
                  f"{sum(m >= 2.5 for m in months)} | {sum(m < 0 for m in months)} | {min(months):.2f} | {max(months):.2f} | {max(lots or [0])}")
            print("    " + " ".join(f"{k}:{v / cap * 100:+.1f}%" for k, v in sorted(by.items())))
    head = ["run", "status", "trades", "net", "PF", "DD%", "ret%", "win%", "tr/mo", "data", "sweep%", "WF-OOS", "gate", "failed checks"]
    print()
    print(" | ".join(head))
    for r in rows:
        print(" | ".join(str(x) for x in r))


def enable(ids):
    """ids: ID[:key=value+key=value],ID2 ... (NONE disables everything)."""
    want, overrides = set(), {}
    for item in ids.split(","):
        item = item.strip()
        if not item or item == "NONE":
            continue
        sid, _, kv = item.partition(":")
        want.add(sid)
        for pair in filter(None, kv.split("+")):
            k, _, v = pair.partition("=")
            overrides.setdefault(sid, {})[k] = float(v) if v.replace(".", "", 1).isdigit() else v
    cur = call("GET", "/api/core/settings")
    if "_RISK_" in want:
        want.discard("_RISK_")
        risk = dict(cur["risk"])
        risk.update(overrides.get("_RISK_", {}))
        saved = call("PUT", "/api/admin/core/risk", risk)
        print("risk settings:", json.dumps(saved))
        if not want:
            return
    known = {s["strategyId"]: s for s in cur["strategies"]}
    for sid in sorted(set(known) | want):
        params = dict((known.get(sid) or {}).get("params") or {})
        params.update(overrides.get(sid, {}))
        on = sid in want
        call("PUT", f"/api/admin/core/strategies/{sid}", {"enabled": on, "params": params})
        print(f"{sid}: {'ENABLED (paper)' if on else 'disabled'} {json.dumps(overrides.get(sid, {}))}")
    print("mode:", call("GET", "/api/core/settings").get("mode"))


def report(days=60):
    """Everything the paper engine did: status, settings, open positions, closed trades with risk, events."""
    today = dt.date.today()
    st = call("GET", "/api/core/status")
    cfg = call("GET", "/api/core/settings")
    risk = cfg["risk"]
    cap = risk["capital"]
    print(f"== status: {st.get('state')} | last step {st.get('lastStepAt')} | {st.get('problem') or 'no problem'}")
    m = st.get("month") or {}
    if m:
        print(f"== {m.get('month')}: trading P&L {m.get('tradingPnl')} + collateral yield {m.get('collateralYield')} "
              f"= {m.get('total')} | monthly loss limit used {m.get('limitUsedPct')}% of {m.get('monthlyLossLimit')}")
    print(f"== risk: capital {cap:,.0f} | per trade {risk['riskPerTradePct']*100:.2f}% | daily {risk['maxDailyLossPct']*100:.2f}% "
          f"| weekly {risk['maxWeeklyLossPct']*100:.2f}% | monthly {risk.get('maxMonthlyLossPct', 0)*100:.2f}% | max open {risk.get('maxOpenTrades')}")
    for s_ in cfg["strategies"]:
        if s_["enabled"]:
            print(f"== enabled (paper): {s_['strategyId']} {json.dumps(s_['params'])}")
    pos = call("GET", "/api/core/positions") or []
    print(f"\n== open positions: {len(pos)}")
    for p_ in pos:
        print(f"   {p_['strategy']} {p_['instrument']} since {p_['entryTime']} pnl {p_['pnl']} (best {p_['peakPnl']}) legs {p_['legs']}")
    trades = call("GET", f"/api/core/trades?from={(today - dt.timedelta(days=days)).isoformat()}&to={today.isoformat()}&coreOnly=true") or []
    print(f"\n== closed paper trades, last {days} days: {len(trades)}")
    print("exit time | strategy | instr | entry | lots | credit | planned risk | worst mark | best mark | net | exit reason")
    rows = []
    for t in sorted(trades, key=lambda x: str(x.get("exited_at"))):
        state = {}
        try:
            state = json.loads(t.get("state") or "{}")
        except (TypeError, ValueError):
            pass
        meta = state.get("meta") or {}
        risk_r = state.get("riskRupees")
        worst = state.get("troughPnl")
        best = state.get("peakPnl")
        net = float(t.get("pnl") or 0)
        rows.append((net, risk_r, worst))
        print(f"{str(t.get('exited_at'))[:16]} | {t.get('strategy')} | {t.get('instrument')} | {str(t.get('entered_at'))[:16]} | "
              f"{meta.get('lots', '-')} | {meta.get('credit', '-')} | {fmt(risk_r)} | {fmt(worst)} | {fmt(best)} | {fmt(net)} | {t.get('exit_reason')}")
    if rows:
        nets = [r[0] for r in rows]
        risks = [r[1] for r in rows if r[1] is not None]
        worsts = [r[2] for r in rows if r[2] is not None]
        wins = sum(n > 0 for n in nets)
        print(f"\n== summary: {len(nets)} trades, {wins} won ({wins * 100 // len(nets)}%), net {sum(nets):,.0f} "
              f"({sum(nets) / cap * 100:+.2f}% of capital)")
        print(f"   largest loss {min(nets):,.0f} ({min(nets) / cap * 100:.2f}%), largest win {max(nets):,.0f}")
        if risks:
            print(f"   max planned risk on one trade {max(risks):,.0f} ({max(risks) / cap * 100:.2f}% of capital)")
        if worsts:
            print(f"   deepest open loss reached {min(worsts):,.0f} ({min(worsts) / cap * 100:.2f}% of capital)")
    try:
        arb = call("GET", "/api/arbitrage/status")
        sc, tt = arb.get("scan") or {}, arb.get("totals") or {}
        print(f"\n== arbitrage (paper): scan {sc.get('state')} {sc.get('at')} | priced {sc.get('priced')} | above threshold "
              f"{sc.get('aboveThreshold')} (fit capital {sc.get('affordableAboveThreshold')}) | open {len(arb.get('open') or [])} "
              f"| closed {tt.get('closed')} realized {tt.get('realized')} | capital in use {tt.get('capital_in_use')}")
        for o in (sc.get("top") or [])[:10]:
            print(f"   {o['symbol']:12} {o['futSymbol']:22} {o['daysToExpiry']:>3}d basis {o['basisPct']:>5}% net {o['netPct']:>5}% "
                  f"= {o['annualPct']:>6}%/yr lots {o['lots']} capital {o['capital']:,.0f}{'' if o['affordable'] else ' (over capital)'}")
        for p in arb.get("closed") or []:
            print(f"   closed {p['symbol']} {p['entered_at']} -> {p['exited_at']} net {p['net_pnl']} {p['exit_reason']}")
    except Exception as e:
        print("== arbitrage: unavailable", e)
    ev = st.get("recentEvents") or []
    print(f"\n== recent engine events ({len(ev)}):")
    for e in ev[:40]:
        print("   " + " | ".join(str(e.get(k, "")) for k in ("at", "created_at", "type", "event_type", "strategy", "message") if e.get(k) is not None)[:220])


def swing(years=10):
    """Loads stock day bars, runs the Triple Screen + month-end rotation backtest and the first paper step."""
    st = call("GET", "/api/swing/status")["data"]
    print(f"== swing data before: {json.dumps({k: st.get(k) for k in ('universe', 'state', 'symbols', 'earliest', 'latest')})}")
    t_all = time.time()
    while True:  # a Kite login is needed; wait for it (tokens expire every morning) for up to ~5 hours
        r = call("POST", f"/api/swing/data/load?years={years}")
        print("== data load started:", r.get("started"))
        t0 = time.time()
        while True:
            time.sleep(15)
            try:
                st = call("GET", "/api/swing/status")["data"]
            except RuntimeError as e:
                print("   status error:", str(e)[:200])
                continue
            print(f"   {int(time.time() - t0)}s {st.get('state')} {st.get('done')}/{st.get('total')} bars {st.get('bars')} "
                  f"errors {st.get('errorCount')} {(st.get('errors') or [''])[0][:120]}")
            if st.get("state") != "RUNNING" or time.time() - t0 > 3000:
                break
        if (st.get("bars") or 0) > 0 or time.time() - t_all > 5 * 3600:
            break
        z = call("GET", "/api/zerodha/status")
        print(f"== no bars loaded (Zerodha connected={z.get('connected')} token expiry {z.get('tokenExpiry')}, "
              f"last auto-login {z.get('lastAutoLogin')}); waiting for a new Zerodha login on stokr.in")
        while time.time() - t_all < 5 * 3600:  # retry once the stored token changes (a new login)
            time.sleep(60)
            z2 = call("GET", "/api/zerodha/status")
            if z2.get("connected") and (z2.get("tokenExpiry") != z.get("tokenExpiry") or z2.get("lastAutoLogin") != z.get("lastAutoLogin")):
                print(f"== new login seen (expiry {z2.get('tokenExpiry')}), loading again")
                break
    if not (st.get("bars") or 0):
        print("== no data loaded, stopping")
        sys.exit(1)
    print(f"== data: {json.dumps({k: st.get(k) for k in ('state', 'universe', 'total', 'bars', 'errorCount', 'errors', 'earliest', 'latest', 'symbols')})[:1500]}")
    print("\n== running backtest (10y, 5L, + variants + rotation)...")
    bt = call("POST", "/api/swing/backtest", {}, timeout=1800)
    m = bt["main"]
    print(f"   period {m.get('from')} -> {m.get('to')} | stocks {m.get('stocks')} | {bt.get('elapsedMs')} ms")
    for k in ("startCapital", "finalEquity", "netPnl", "cagrPct", "maxDrawdownPct", "maxDrawdownDay", "trades", "winRatePct",
              "avgWinR", "avgLossR", "expectancyR", "profitFactor", "longestLosingStreak", "avgHoldDays", "tradesPerYear",
              "top10PctTradesShareOfProfit", "avgPositions"):
        print(f"   {k:28} {m.get(k)}")
    print("   nifty buy & hold:", bt.get("niftyBuyHold"))
    print("   yearly: " + " | ".join(f"{y['year']} {y['returnPct']:+}% ({y['trades']})" for y in m.get("yearly", [])))
    for t in (m.get("bestTrades") or [])[:5]:
        print(f"   best  {t['symbol']} {t['entryDate']}->{t['exitDate']} R {t['rMultiple']} net {t['netPnl']:,.0f}")
    for t in (m.get("worstTrades") or [])[:5]:
        print(f"   worst {t['symbol']} {t['entryDate']}->{t['exitDate']} R {t['rMultiple']} net {t['netPnl']:,.0f} {t['exitReason']}")
    print("\n== variants: name | cagr | maxDD | PF | win | trades | expectancyR")
    for v in bt.get("variants") or []:
        print(f"   {v.get('name'):24} {v.get('cagrPct')}% {v.get('maxDrawdownPct')}% {v.get('profitFactor')} {v.get('winRatePct')}% {v.get('trades')} {v.get('expectancyR')}")
    ro = bt.get("rotation") or {}
    print(f"\n== rotation NIFTYBEES 3L: windows {ro.get('windows')} beat liquid {ro.get('beatLiquid')} total net {ro.get('totalNet')} worst {ro.get('worstWindow')}")
    for y in ro.get("yearly") or []:
        print(f"   {y['year']} windows {y['windows']} net {y['net']:,} liquid alt {y['liquidAlternative']:,} extra {y['extraOverLiquid']:,}")
    print("\n== paper run:")
    pr = call("POST", "/api/swing/paper/run", timeout=900)
    print("   " + json.dumps(pr, default=str)[:3000])


if __name__ == "__main__":
    TOKEN = token()
    if len(sys.argv) >= 2 and sys.argv[1] == "--report":
        report(int(sys.argv[2]) if len(sys.argv) >= 3 else 60)
    elif len(sys.argv) >= 2 and sys.argv[1] == "--swing":
        swing(int(sys.argv[2]) if len(sys.argv) >= 3 else 10)
    elif len(sys.argv) >= 3 and sys.argv[1] == "--enable":
        enable(sys.argv[2])
    else:
        run_plan(sys.argv[1])
