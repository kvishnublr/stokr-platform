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
        notes_ = (r.get("result") or {}).get("notes") or s.get("notes") or []
        for n in notes_:
            if str(n).startswith("Option prices"):
                print(f"   [{label}] {n}")
        if plan.get("printNotes"):
            seen_ = {}
            for n in notes_:
                k_ = str(n).split(":")[0][:60] + ":" + str(n).split(":")[1][:40] if ":" in str(n) else str(n)[:80]
                seen_[k_] = seen_.get(k_, 0) + 1
            for k_, c_ in list(seen_.items())[:12]:
                print(f"   [{label}] note x{c_}: {k_}")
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
    if plan.get("breakdown", True):
        for label, rid in ids:
            r = call("GET", f"/api/backtest/runs/{rid}")
            tr = (r.get("result") or {}).get("trades") or []
            by_exit, by_dte = {}, {}
            for t in tr:
                e = by_exit.setdefault(t.get("exitReason"), [0, 0.0, 0])
                e[0] += 1; e[1] += float(t.get("netPnl") or 0); e[2] += 1 if float(t.get("netPnl") or 0) > 0 else 0
                k = (t.get("meta") or {}).get("daysToExpiry")
                d = by_dte.setdefault(k, [0, 0.0, 0.0])
                d[0] += 1; d[1] += float(t.get("netPnl") or 0); d[2] += float(t.get("charges") or 0)
            if tr:
                nets = sorted(float(t.get("netPnl") or 0) for t in tr)
                print(f"   [{label}] worst trades {[round(x) for x in nets[:5]]} best {[round(x) for x in nets[-3:]]}")
                print(f"   [{label}] by exit: " + "; ".join(f"{k} n={v[0]} net={v[1]:,.0f} won={v[2]}" for k, v in sorted(by_exit.items(), key=lambda x: str(x[0]))))
                print(f"   [{label}] by days-to-expiry: " + "; ".join(f"{k}d n={v[0]} net={v[1]:,.0f} charges={v[2]:,.0f}" for k, v in sorted(by_dte.items(), key=lambda x: str(x[0]))))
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
    z = call("GET", "/api/zerodha/status")
    print("== zerodha:", {k: z.get(k) for k in ("connected", "tokenExpiry", "autoLogin", "autoLoginReady", "lastAutoLogin", "lastAutoLoginResult")})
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
        bf_, ch_ = sc.get("bestFit") or {}, sc.get("cheapestAboveThreshold") or {}
        print(f"   per-position cap {sc.get('capitalPerPosition')} | best that fits: {bf_.get('symbol')} {bf_.get('annualPct')}%/yr capital {bf_.get('capital')} "
              f"| cheapest above threshold: {ch_.get('symbol')} {ch_.get('annualPct')}%/yr one lot ~{(ch_.get('capital') or 0) / max(1, ch_.get('lots') or 1):,.0f}")
        try:
            ah_ = call("GET", "/api/arbitrage/history?days=30")
            print(f"   ARB HISTORY threshold {ah_.get('threshold')} capital {ah_.get('capital')} per position {ah_.get('maxPositionCapital')}")
            for d_ in ah_.get("days") or []:
                print(f"     {d_.get('day')} scans {d_.get('scans')} best {d_.get('best')} bestFit {d_.get('best_fit')} median best {d_.get('median_best')} "
                      f"median fit {d_.get('median_best_fit')} fit>ETF {d_.get('scans_fit_above_etf')} fit>thr {d_.get('scans_fit_above_threshold')} "
                      f"any>thr {d_.get('scans_any_above_threshold')} min capital@thr {d_.get('min_capital_at_threshold')}")
            for l_ in ah_.get("leaders") or []:
                print(f"     leader {l_.get('symbol')} seen {l_.get('seen')} best {l_.get('best')} avg {l_.get('avg')} lot capital {l_.get('lot_capital')} fit {l_.get('ever_fit')}")
        except Exception as e15:
            print("   arb history unavailable", e15)
        for p in arb.get("closed") or []:
            print(f"   closed {p['symbol']} {p['entered_at']} -> {p['exited_at']} net {p['net_pnl']} {p['exit_reason']}")
    except Exception as e:
        print("== arbitrage: unavailable", e)
    try:
        ro = call("GET", "/api/rotation/status")
        b_ = ro.get("book") or {}
        tr = b_.get("trades") or []
        print(f"\n== month-end rotation (paper): holding {b_.get('qty') or 0} NIFTYBEES (bought {b_.get('buyDate')}, sell {b_.get('sellDate')}) | "
              f"closed {len(tr)} net {sum(t['netPnl'] for t in tr):,.0f} vs liquid {sum(t['liquidAlternative'] for t in tr):,.0f} | "
              f"next {(ro.get('upcoming') or [{}])[0]} | last run {ro.get('lastRun')}")
    except Exception as e:
        print("== rotation: unavailable", e)
    try:
        mp = call("GET", "/api/mispricing/summary?days=7")
        print(f"\n== mispricing monitor (paper, since {mp.get('from')}; catchable = open {mp.get('catchableSeconds')}+ s):")
        for d_ in mp.get("days") or []:
            print(f"   {d_['day']}: {d_['snapshots']} snapshots, {d_['errors']} errors {d_.get('last_error') or ''}"[:200])
        for d_ in mp.get("detectors") or []:
            print(f"   {d_['detector']:11} gaps {d_['events']:>6} catchable {d_['catchable']:>5} catchable net {d_['catchable_net']:>9} "
                  f"positive {d_['positive']:>5} avg {d_['avg_net']} best {d_['best_net']} median {d_['median_seconds']}s max {d_['max_seconds']}s")
        for e_ in call("GET", "/api/mispricing/events?days=7&catchableOnly=true")[:15]:
            print(f"   {str(e_['first_at'])[:19]} {e_['detector']:10} {e_['description'][:60]:60} {float(e_['seconds']):5.1f}s net {e_['best_net']:.0f} lots {e_['lots']}")
        pp = call("GET", "/api/mispricing/paper?days=7")
        # raw signals assume every gap filled with unlimited margin: counts only, never their rupee totals
        def _cnt(x_):
            return {k_: x_.get(k_) for k_ in ("trades", "filled", "missed")} if isinstance(x_, dict) else x_
        print(f"   raw paper signals (no margin limit; P&L only from the validated book below) today {_cnt(pp['today'])}  |  7 days {_cnt(pp['period'])}")
        for t_ in call("GET", "/api/mispricing/trades?days=1")[:40]:
            try:
                lg_ = json.loads(t_["legs"]) if isinstance(t_["legs"], str) else (t_["legs"] or [])
                short_ = " ".join(f"{'B' if l.get('side') == 'BUY' else 'S'} {str(l.get('symbol'))[-9:]} {l.get('filled')}(seen {l.get('seen')})" for l in lg_)
            except Exception:
                short_ = str(t_["legs"])[:200]
            extra_ = {k: t_.get(k) for k in ("seq_status", "seq_lots", "seq_net", "seq_legging") if t_.get(k) is not None}
            print(f"   trade {str(t_['detected_at'])[11:19]} {t_['detector']:10} {t_['description'][:34]:34} {t_['status']:8} lots {t_['lots_filled']}/{t_['lots_seen']} "
                  f"expected {t_['expected_net']:.0f} got {t_['realized_net']:.0f} | {short_} {extra_}"[:700])
        try:
            bk = call("GET", "/api/mispricing/book?days=7")
            sm = bk.get("summary") or {}
            se = bk.get("settings") or {}
            print(f"   validated book (capital {se.get('capital')}, margin/lot {se.get('marginPerLot')} {bk.get('marginSource')}, min {sm.get('minNet')}):")
            print(f"     raw {sm.get('rawRealized')} -> achievable {sm.get('feasibleNet')} (cash at expiry {sm.get('feasibleCashAtExpiry')}), "
                  f"peak margin {sm.get('peakMargin')}, cut by margin {sm.get('cutByMargin')}")
            print(f"     counts {sm.get('counts')}")
            print(f"     raw P&L by outcome {sm.get('rawByStatus')}")
            fails = {}
            for b_ in bk.get("trades") or []:
                for c_ in b_.get("checks") or []:
                    if c_.get("ok") is False:
                        fails[c_["name"]] = fails.get(c_["name"], 0) + 1
            print(f"     failed checks {fails}")
            shapes = {}
            for b_ in bk.get("trades") or []:
                legs_ = (b_.get("trade") or {}).get("legs") or []
                sig = "+".join(("FUT" if l.get("future") else ("FUT?" if str(l.get("symbol", "")).endswith("FUT") else str(l.get("symbol", ""))[-2:])) + ("B" if l.get("buy") else "S") for l in legs_) or "no-legs"
                key = f"{(b_.get('trade') or {}).get('detector')} {b_.get('kind')} {sig}"
                shapes[key] = shapes.get(key, 0) + 1
            print(f"     leg shapes {shapes}")
            import datetime as _dt
            today_ = (_dt.datetime.utcnow() + _dt.timedelta(hours=5, minutes=30)).strftime("%Y-%m-%d")
            seqs_ = (bk.get("sequential") or {}).get("byTrade") or {}
            tt_ = [x for x in bk.get("trades") or [] if str((x.get("trade") or {}).get("executedAt", "")).startswith(today_)]
            st_ = {}
            for x in tt_:
                st_[x.get("bookStatus")] = st_.get(x.get("bookStatus"), 0) + 1
            print(f"     TODAY {today_}: {len(tt_)} executions, by outcome {st_}")
            agg = {"cash": 0.0, "seq": 0.0, "seqN": 0, "seqFull": 0, "seqMissed": 0, "legging": 0.0, "cashOfSeq": 0.0}
            for x in tt_:
                t_ = x["trade"]
                sq = seqs_.get(str(t_["id"]))
                cash = x.get("cashAtExpiry")
                if cash is not None:
                    agg["cash"] += cash
                if sq:
                    agg["seqN"] += 1
                    agg["seq"] += float(sq.get("net") or 0)
                    agg["legging"] += float(sq.get("leggingLoss") or 0)
                    agg["cashOfSeq"] += cash or 0
                    agg["seqFull"] += 1 if sq.get("status") == "FILLED" else 0
                    agg["seqMissed"] += 1 if sq.get("status") in ("MISSED", "NO_PRICE") else 0
                print(f"     today {str(t_['executedAt'])[11:19]} {t_['description'][:34]:34} {x.get('bookStatus'):13} lots {t_['lotsFilled']}/{t_['lotsSeen']} "
                      f"seen {t_['expectedNet']:.0f} cash {cash if cash is None else round(cash)} "
                      f"seq {None if not sq else (sq.get('status'), sq.get('lots'), round(float(sq.get('net') or 0)), round(float(sq.get('leggingLoss') or 0)))}")
            print(f"     TODAY totals: cash all-at-once {agg['cash']:.0f}; leg-by-leg measured {agg['seqN']} (all legs {agg['seqFull']}, missed {agg['seqMissed']}): "
                  f"seq net {agg['seq']:.0f} vs all-at-once {agg['cashOfSeq']:.0f} on the same trades, legging {agg['legging']:.0f}")

            lots_ = {}
            for b_ in bk.get("trades") or []:
                n_ = (b_.get("trade") or {}).get("lotsFilled")
                lots_[n_] = lots_.get(n_, 0) + 1
            print(f"     lots filled distribution {dict(sorted(lots_.items(), key=lambda x: (x[0] is None, x[0])))}")

            for b_ in [x for x in bk.get("trades") or [] if x.get("bookLots")][:12]:
                t_ = b_["trade"]
                print(f"     taken {str(t_['executedAt'])[:19]} {t_['description'][:32]:32} lots {b_['bookLots']}/{t_['lotsFilled']} net {b_['bookNet']:.0f} "
                      f"cash {b_.get('cashAtExpiry')} margin after {b_['marginAfter']:.0f}")
        except Exception as e3:
            print("   book: unavailable", e3)
        try:
            po = call("GET", "/api/mispricing/positions?days=30")
            print(f"   paper positions (early unwind): {po.get('summary')}")
            bk_ = po.get("book") or {}
            print(f"     margin used {bk_.get('marginUsed')} of {bk_.get('capital')} ({bk_.get('marginSource')} {bk_.get('marginPerLot')}/lot), unwind gain >= {bk_.get('unwindMinGain')}")
            for p_ in (po.get("positions") or [])[:12]:
                print(f"     {p_['status']:8} {p_['kind']} {p_['strike']} x{p_['lots']} exp {p_['expiry']} entry {str(p_['entry_at'])[:19]} hold {p_['hold_cash']} "
                      f"exit {str(p_.get('exit_at'))[:19]} net {p_.get('exit_net')} best unwind {p_.get('best_unwind')} [{p_.get('source')}]")
        except Exception as e4:
            print("   positions: unavailable", e4)
        try:
            ex = call("GET", "/api/mispricing/expiry-study?days=30")
            sw = ex.get("settlementWindow") or {}
            print(f"   EXPIRY STUDY settlement window: raw sightings {sw.get('rawSightings')}, capital {sw.get('capital')}, short margin {sw.get('shortMarginPct')}")
            for d_ in sw.get("days") or []:
                print(f"     {d_['day']} S {d_['settlement']} ({d_['source']}): distinct {d_['distinct']} wins {d_['wins']} net {d_['netAllLots']} "
                      f"(S-2 {d_['ifSettlement2ptsLower']}, S+2 {d_['ifSettlement2ptsHigher']}) bet-higher {d_['betHigherShare']}%")
                for p_ in d_.get("path") or []:
                    print(f"       path {p_['t']} close {p_['close']} avg-so-far {p_['runningAvg']} ({p_['minutesIn']} min)")
                try:
                    for e_ in call("GET", "/api/mispricing/events?days=1&detector=SETTLEMENT"):
                        if "26100PE" in str(e_.get("event_key", "")) + str(e_.get("description", "")) or "26100 PE" in str(e_.get("description", "")):
                            print(f"       event {str(e_.get('first_at'))[11:19]}-{str(e_.get('last_at'))[11:19]} {e_.get('description')} net {e_.get('best_net')} details {e_.get('details')}"[:400])
                except Exception as e6:
                    print("       events: unavailable", e6)
                for b_ in d_.get("byEntryTime") or []:
                    print(f"       entry {b_}")
                for c_ in ("from1500", "from1515", "mid1510buy", "from1510buy", "mid1510bal", "from1510bal"):
                    rb = d_.get(c_) or {}
                    print(f"       capital {c_}: taken {rb.get('taken')} lots {rb.get('lots')} net {rb.get('net')} worst {rb.get('worst')} "
                          f"per-pt {rb.get('exposurePerPointAtEntry')} if-moved {rb.get('ifSettlementMoved')}")
                    for t_ in (rb.get("trades") or [])[:12 if c_.endswith("bal") else 0]:
                        print(f"         {t_}")
            for g_ in ex.get("gaps") or []:
                print(f"     gaps  {g_}")
            for f_ in ex.get("fills") or []:
                print(f"     fills {f_}")
        except Exception as e5:
            print("   expiry study: unavailable", e5)
        try:
            bh = call("GET", "/api/mispricing/band-history?days=120&distance=0")
            print(f"   BAND HISTORY (any strikes, call below put; {bh.get('note')}):")
            for e_ in bh.get("expiries") or []:
                print(f"     {e_['expiry']}: minutes {e_['minutesWithQuotes']} with lock {e_['minutesWithLock']} (after 15:00 {e_['minutesWithLockAfter1500']}) "
                      f"above min {e_.get('minutesWithLockAboveMin')} best/lot {e_['bestNetPerLot']} settle {e_.get('settlement')}")
                pp_ = e_.get("pairPlan") or {}
                print(f"       pair plan: net {pp_.get('net')} capital {pp_.get('capitalTotal')} lots each {pp_.get('lotsEach')} trades {len(pp_.get('trades') or [])}")
                for x_ in (pp_.get("trades") or [])[:25]:
                    print(f"         {x_}")
            bh1 = call("GET", "/api/mispricing/band-history?days=120&distance=100")
            print(f"   BAND HISTORY distance 100: " + "; ".join(f"{e_['expiry']} {e_['minutesWithLock']}/{e_['minutesWithQuotes']} best {e_['bestNetPerLot']}" for e_ in bh1.get("expiries") or []))
            bh3 = call("GET", "/api/mispricing/band-history?days=120&distance=300")
            print(f"   BAND HISTORY distance 300: " + "; ".join(f"{e_['expiry']} {e_['minutesWithLock']}/{e_['minutesWithQuotes']} best {e_['bestNetPerLot']}" for e_ in bh3.get("expiries") or []))
            for b_ in (call("GET", "/api/mispricing/expiry-study?days=30").get("bandLocks") or [])[:20]:
                print(f"     band trade {b_}")
        except Exception as e7:
            print("   band history: unavailable", e7)
        try:
            bt = call("GET", "/api/mispricing/settlement-backtest?days=365")
            print(f"   SETTLEMENT BACKTEST recorded {bt.get('recorded')} minNet {bt.get('minNetPerTrade')} maxLots {bt.get('maxLots')} cap/pt {bt.get('balanceMaxPerPoint')}")
            for r_ in bt.get("summary") or []:
                print(f"     total {r_}")
            for d_ in bt.get("days") or []:
                print(f"     day {d_.get('day')} settle {d_.get('settlement')} ({d_.get('source')}) minutes {d_.get('minutesWithQuotes')} signals {d_.get('signals')} {d_.get('skipped') or ''} proxy {d_.get('minuteCloseAverage')} index {d_.get('index')}")
                for p_ in d_.get("plans") or []:
                    print(f"       {p_['key']}: taken {p_['taken']} wins {p_['wins']} lots {p_['lots']} net {p_['net']} per-pt {p_['exposurePerPoint']} moved {p_['ifSettlementMoved']}")
                    if p_["key"] in ("mid1510bal", "from1500bal"):
                        print(f"         capitalUsed {p_.get('capitalUsed')}")
                        for t_ in p_.get("trades") or []:
                            print(f"         {t_}")
        except Exception as e8:
            print("   settlement backtest: unavailable", e8)
        try:
            eb = call("GET", "/api/mispricing/expiry-book")
            print(f"   EXPIRY BOOK day {eb.get('day')} rules {eb.get('rules')}")
            print(f"     summary {eb.get('summary')}")
            print(f"     stress {eb.get('stress')} range {eb.get('payoffRange')}")
            for p_ in eb.get("positions") or []:
                print(f"     pos {p_.get('at','')[11:19]} Buy {p_.get('strike')} {p_.get('type')} x{p_.get('lots')} @ {p_.get('entry')} pays {p_.get('payoff')} net {p_.get('net')} {p_.get('note')}")
            print(f"     decisions {len(eb.get('decisions') or [])}; history {eb.get('history')}")
        except Exception as e9:
            print("   expiry book: unavailable", e9)
        try:
            bb_ = call("GET", "/api/buybacks", timeout=120)
            print(f"   BUYBACKS quoteError {bb_.get('quoteError')}")
            for o_ in bb_.get("offers") or []:
                c_ = o_.get("calc") or {}
                print(f"     {o_.get('symbol')} bb {o_.get('buyback_price')} rec {o_.get('record_date')} phase {o_.get('phase')} buyBy {o_.get('buyBy')} sell {o_.get('sellDay')} ltp {o_.get('ltp')} exp {(c_.get('expected') or {}).get('net')} worst {(c_.get('worst') or {}).get('net')}"[:400])
                for p_ in o_.get("paper") or []:
                    print(f"       paper {p_.get('status')} {p_.get('source')} {p_.get('shares')} @ {p_.get('buy_price')} net {p_.get('net')} mark {p_.get('markNet')} | {p_.get('notes')}"[:300])
                try:
                    ck_ = call("GET", f"/api/buybacks/{o_.get('id')}/check", timeout=120)
                    r_ = ck_.get("result") or {}
                    print(f"       replay: {ck_.get('error') or ''} buy {ck_.get('buyDay')} @ {ck_.get('entry')} prem {ck_.get('premiumAtEntryPct')}% acc {ck_.get('acceptance')} ({ck_.get('acceptanceSource')}) exit {ck_.get('exitDay')} @ {ck_.get('exit')} net {r_.get('net')} final {ck_.get('final')}"[:400])
                except Exception as e14:
                    print("       replay unavailable", e14)
            print(f"   BUYBACKS summary {bb_.get('summary')} lastRun {bb_.get('lastRun')}")
            hi_ = call("GET", "/api/buybacks/history", timeout=300)
            for o_ in hi_.get("offers") or []:
                c_ = o_.get("check") or {}
                sc_ = c_.get("scenarios") or {}
                print(f"     HIST {o_.get('symbol')} rec {o_.get('record_date')} {c_.get('error') or ''} buy {c_.get('buyDay')} @ {c_.get('entry')} exit {c_.get('exitDay')} @ {c_.get('exit')} days {c_.get('daysHeld')} be {c_.get('breakEvenAcceptance')} floor {(sc_.get('floor') or {}).get('net')} plan {(sc_.get('plan') or {}).get('net')} actual {(sc_.get('actual') or {}).get('net')} final {c_.get('final')}"[:400])
                st_ = c_.get("strategies") or {}
                print("       STRAT " + " | ".join(f"{k} n{v.get('shares')} net {v.get('net')} taken {v.get('taken')} plan {v.get('planNet')}" if isinstance(v, dict) else f"{k} {v}" for k, v in st_.items())[:600])
        except Exception as e13:
            print("   buybacks: unavailable", e13)
        try:
            fs_ = call("GET", "/api/flow/status", timeout=60)
            print(f"   ORDER FLOW enabled {fs_.get('enabled')} mode {fs_.get('mode')} paperTrades {fs_.get('paperTrades')} day {fs_.get('day')} feed {fs_.get('feedLive')} open {fs_.get('marketOpen')} problem {fs_.get('problem')} summary {fs_.get('summary')}"[:500])
            for x_ in fs_.get("instruments") or []:
                print(f"     {x_.get('symbol')} {x_.get('contract')} ltp {x_.get('ltp')} vwap {x_.get('vwap')} bars {x_.get('bars')} bias {x_.get('bias')} buy {x_.get('dayBuyVol')} sell {x_.get('daySellVol')} trades {x_.get('tradesToday')} open {x_.get('open')} | {x_.get('levelsNote') or ''}"[:500])
                print(f"       levels {[(l.get('name'), l.get('price')) for l in x_.get('levels') or []]}"[:500])
                print(f"       last {x_.get('lastDecision')}"[:300])
            for t_ in call("GET", "/api/flow/trades?days=30") or []:
                print(f"     trade {t_.get('entry_at')} {t_.get('symbol')} {'L' if t_.get('side', 0) > 0 else 'S'} {t_.get('level')} @ {t_.get('entry')} stop {t_.get('initial_stop')} tgt {t_.get('target')} exit {t_.get('exit')} {t_.get('exit_reason')} net {t_.get('net')} {t_.get('status')}"[:300])
            dc_ = call("GET", "/api/flow/decisions") or []
            print(f"     decisions today {len(dc_)}")
            for d_ in dc_[:15]:
                print(f"       {d_.get('ts')} {d_.get('symbol')} {d_.get('status')} {d_.get('reason')}"[:250])
            fb_ = call("GET", "/api/flow/backtest?days=45", timeout=600)
            print(f"   FLOW BACKTEST contracts {fb_.get('contracts')} days {fb_.get('calendarDays')}"[:400])
            for k_ in ("rules", "withoutOiRule"):
                r_ = dict(fb_.get(k_) or {})
                tl_ = r_.pop("trades_list", None) or []
                r_.pop("rules", None)
                print(f"     {k_}: {r_}"[:1500])
                for t_ in tl_[-40:]:
                    print(f"       {t_.get('day')} {t_.get('symbol')} {'L' if t_.get('side', 0) > 0 else 'S'} {t_.get('level')} {str(t_.get('entryAt'))[11:16]} @ {t_.get('entry')} -> {t_.get('exit')} {t_.get('exitReason')} net {t_.get('net')}"[:250])
        except Exception as e15:
            print("   order flow: unavailable", e15)
        try:
            lb_ = call("GET", "/api/flow/lab?days=90", timeout=900)
            print(f"   FLOW LAB split {lb_.get('split')} contracts {lb_.get('contracts')}"[:500])
            print(f"     pass rule: {lb_.get('passRule')}; PASSED: {lb_.get('passed')}")
            for k_, v_ in (lb_.get("variants") or {}).items():
                for p_ in ("design", "check"):
                    print(f"     {k_:16} {p_:6} {v_.get(p_)}"[:600])
            for k_, v_ in (lb_.get("variants") or {}).items():
                for t_ in (v_.get("checkTrades") or [])[:30]:
                    print(f"       {k_} {t_.get('day')} {t_.get('symbol')} {'L' if t_.get('side', 0) > 0 else 'S'} {t_.get('level')} {str(t_.get('entryAt'))[11:16]} @ {t_.get('entry')} stop {t_.get('stop')} tgt {t_.get('target')} -> {t_.get('exit')} {t_.get('exitReason')} net {t_.get('net')}"[:300])
        except Exception as e16:
            print("   flow lab: unavailable", e16)
        try:
            rl_ = call("GET", "/api/regime/lab", timeout=1500)
            print(f"   REGIME LAB data {rl_.get('data')} periods {rl_.get('periods')}"[:500])
            print(f"     pass rule: {rl_.get('passRule')}; PASSED: {rl_.get('passed')}")
            print(f"     buy and hold: {rl_.get('buyAndHold')}")
            for k_, v_ in (rl_.get("runs") or {}).items():
                for p_ in ("design", "check"):
                    print(f"     {k_:20} {p_:6} {v_.get(p_)}"[:900])
                print(f"     {k_:20} skips {v_.get('skips')}"[:700])
            mn_ = rl_.get("main") or {}
            for y_, v_ in (mn_.get("byYear") or {}).items():
                print(f"     MAIN {y_} {v_}"[:700])
            for k_ in ("covidCrash_Feb15_Apr30_2020", "electionResult_May27_Jun14_2024", "regimeDays", "legsPricedFromNse", "legsPricedByModel", "modelCheck"):
                print(f"     MAIN {k_}: {mn_.get(k_)}"[:700])
            for t_ in (mn_.get("recentTrades") or [])[-25:]:
                print(f"       {t_}"[:400])
            print(f"     WALK-FORWARD {rl_.get('walkForward')}"[:1500])
            cov_ = (rl_.get("data") or {}).get("bhavcopy") or {}
            if not cov_.get("first") or cov_.get("first") > "2019-03-01":
                r_ = call("POST", "/api/admin/core/data/bhavcopy", {"from": "2019-02-01", "to": (cov_.get("first") or dt.date.today().isoformat())})
                print("     bhavcopy backfill from 2019-02-01 started:", r_.get("started") if isinstance(r_, dict) else r_)
        except Exception as e17:
            print("   regime lab: unavailable", e17)
        try:
            em_ = call("GET", "/api/etfmom/lab", timeout=900)
            print(f"   ETF MOMENTUM data {em_.get('data')} splits {em_.get('splitsAdjusted')}"[:900])
            print(f"     periods {em_.get('periods')}")
            print(f"     pass rule: {em_.get('passRule')}; PASSED: {em_.get('passed')}")
            for k_, v_ in (em_.get("runs") or {}).items():
                for p_ in ("all", "design", "check"):
                    print(f"     {k_:13} {p_:6} {v_.get(p_)}"[:1200])
                print(f"     {k_:13} trades {v_.get('trades')} charges {v_.get('charges')} held% {v_.get('monthsHeldPct')}"[:500])
            for r_ in ((em_.get("runs") or {}).get("DUAL_TOP2") or {}).get("lastRebalances") or []:
                print(f"       DUAL_TOP2 {r_}"[:200])
        except Exception as e18:
            print("   etf momentum: unavailable", e18)
        try:
            ep_ = call("GET", "/api/etfmom/paper")
            print(f"   ETF PAPER lastRun {ep_.get('lastRun')} error {ep_.get('lastError')}")
            for b_ in ep_.get("books") or []:
                if not b_.get("started"):
                    print(f"     {b_.get('name')}: not started")
                    continue
                print(f"     {b_.get('name')} since {b_.get('startedOn')} last {b_.get('lastDay')} value {b_.get('value')} ret {b_.get('returnPct')}% nifty {b_.get('niftyHoldReturnPct')}% cash {b_.get('cash')} target {b_.get('target')}"[:400])
                for h_ in b_.get("holdings") or []:
                    print(f"       {h_.get('symbol')} {h_.get('qty')} @ {h_.get('avgCost')} now {h_.get('price')} w {h_.get('weightPct')}% u {h_.get('unrealized')}")
        except Exception as e19:
            print("   etf paper: unavailable", e19)
        try:
            cp_ = call("GET", "/api/mispricing/capital-plan?weeks=4", timeout=180)
            print(f"   CAPITAL PLAN now {cp_.get('now')} totals {cp_.get('totals')}")
            for w_ in cp_.get("weeks") or []:
                print(f"     week {w_}")
            print(f"     upcoming {cp_.get('upcoming')}")
        except Exception as e12:
            print("   capital plan: unavailable", e12)
        try:
            ws_ = call('GET', '/api/mispricing/expiry-watchers/status', timeout=180)
            for k_, v_ in ws_.items():
                print(f"   WATCHER {k_}: {v_}"[:1200])
            ebs_ = call("GET", "/api/mispricing/expiry-book?underlying=SENSEX", timeout=60)
            import re as _re
            for u_, d_ in (("NIFTY", "2026-12-08"), ("NIFTY", "2026-12-15"), ("SENSEX", "2026-12-10")):
                try:
                    fb_ = call("GET", f"/api/mispricing/expiry-book?underlying={u_}&day={d_}", timeout=120)
                    g_ = {}
                    for x_ in fb_.get("decisions") or []:
                        if x_.get("held"):
                            continue
                        k_ = _re.sub(r"[0-9.,]+", "#", str(x_.get("note")))[:40]
                        a_ = g_.setdefault(k_, [0, 0, 0.0, 0])
                        a_[0] += 1
                        h_ = x_.get("hindsightPerLot")
                        if h_ is not None:
                            a_[3] += 1
                            a_[2] += h_
                            if h_ > 0:
                                a_[1] += 1
                    print(f"   FILTER AUDIT {u_} {d_} settlement {fb_.get('judgeSettlement')} taken {(fb_.get('summary') or {}).get('taken')} net {(fb_.get('summary') or {}).get('net')}")
                    for k_, a_ in sorted(g_.items(), key=lambda kv: -kv[1][0]):
                        print(f"     {k_:40} n {a_[0]:3} judged {a_[3]:3} winners {a_[1]:3} sum/lot {a_[2]:9.0f}")
                except Exception as e16:
                    print("   filter audit unavailable", u_, d_, e16)
            print(f"   SENSEX BOOK day {ebs_.get('day')} underlying {ebs_.get('underlying')} rules {ebs_.get('rules', {}).get('capital')} summary {ebs_.get('summary')} live {ebs_.get('liveSettlement')}"[:900])
            print(f"     stress {ebs_.get('stress')} range {ebs_.get('payoffRange')}")
            for p_ in ebs_.get("positions") or []:
                print(f"     pos {str(p_.get('at'))[11:19]} Buy {p_.get('strike')} {p_.get('type')} x{p_.get('lots')} paid {p_.get('entry')} pays {p_.get('payoff')} net {p_.get('net')} cap {p_.get('capital')} | {p_.get('note')}"[:400])
            rs_ = {}
            for x_ in ebs_.get("decisions") or []:
                if not x_.get("held"):
                    k_ = str(x_.get("note"))[:45]
                    rs_[k_] = rs_.get(k_, 0) + 1
            print(f"     skipped {sum(rs_.values())}: {sorted(rs_.items(), key=lambda kv: -kv[1])[:12]}")
            print(f"     history {ebs_.get('history')}")
            for u_, d_, pr_ in (("SENSEX", "2026-12-10", "false"), ("NIFTY", "2026-12-08", "false"), ("SENSEX", "2026-12-10", "true"), ("NIFTY", "2026-12-08", "true"), ("NIFTY", "2026-12-15", "false"), ("NIFTY", "2026-12-15", "true")):
                rr_ = call("GET", f"/api/mispricing/expiry-book/rerun?underlying={u_}&day={d_}&plausibleRange={pr_}", timeout=180)
                print(f"   RERUN-MODE {u_} plausibleRange={pr_} guard {(rr_.get('after') or {}).get('guardRange')}")
                a_ = rr_.get("after") or {}
                print(f"   RERUN {u_} {d_} settle {rr_.get('settlement')} before {rr_.get('before')} after: positions {a_.get('positions')} capital {a_.get('capital')} net {a_.get('net')} worst {a_.get('worstWithinRange')} spreadAssumed {a_.get('spreadAssumed')}")
                for t_ in a_.get("trades") or []:
                    print(f"       {t_}")
                print(f"       reasons {a_.get('skipReasons')}"[:900])
            try:
                bt_ = call("GET", "/api/mispricing/expiry-book/backtest", timeout=900)
                print(f"   BACKTEST {bt_.get('note')}")
                for v_ in bt_.get("variants") or []:
                    print(f"   BT [{v_.get('variant')}] days {v_.get('days')} up {v_.get('upDays')} trades {v_.get('trades')} wins {v_.get('wins')} net {v_.get('net')} worstDay {v_.get('worstDay')} worstWithinRange {v_.get('worstWithinRange')}")
                    for pd_ in v_.get("perDay") or []:
                        print(f"       {pd_}")
            except Exception as e21:
                print("   BACKTEST unavailable", e21)
            try:
                # session-asymmetry experiment (record only): recompute since recording began, then the report
                ev_ = call("POST", "/api/admin/research/session-ledger/evaluate?from=2026-12-01", timeout=900)
                print(f"   SESSION LEDGER recomputed {len(ev_ or [])} days: " + ", ".join(f"{x.get('day')}:{x.get('rows', x.get('error'))}" for x in ev_ or [])[:600])
                sl_ = call("GET", "/api/research/session-ledger", timeout=120)
                print(f"   SL mode {sl_.get('mode')}")
                print(f"   SL verdict {sl_.get('verdict')}")
                print(f"   SL mechanism {sl_.get('mechanism')}")
                print(f"   SL vix terciles {sl_.get('vixTerciles')}")
                for k_, v_ in (sl_.get("variants") or {}).items():
                    if not v_.get("sessions"):
                        print(f"   SL {k_}: no sessions (missing {v_.get('missing')})")
                        continue
                    print(f"   SL {k_}: n {v_.get('sessions')} net {v_.get('net')} mean {v_.get('mean')} t {v_.get('t')} win {v_.get('win')}% "
                          f"worst {v_.get('worstDay')} best {v_.get('bestDay')} dd {v_.get('maxDrawdown')} worstMark {v_.get('worstMark')} "
                          f"mid {v_.get('meanAtMid')} charges {v_.get('meanCharges')} margin {v_.get('maxMargin')} futMargin {v_.get('maxFuturesMargin')} "
                          f"futDays {v_.get('sessionsWithFutures')} | vix {v_.get('byVix')} | dte {v_.get('byDaysToExpiry')} | months {v_.get('byMonth')}")
                print(f"   SL flags {sl_.get('flags')}")
                print(f"   SL missing {sl_.get('missing')}")
            except Exception as e22:
                print("   SESSION LEDGER unavailable", e22)
            for path_, label_ in (("/api/admin/research/etf-gaps/check-permissions", "ETF PERMISSIONS"),
                                  ("/api/admin/research/etf-gaps/fetch-nav", "ETF NAV"),
                                  ("/api/admin/research/post-drop/run", "POST-DROP RUN")):
                try:
                    print(f"   {label_} {json.dumps(call('POST', path_, timeout=400), default=str)[:1500]}")
                except Exception as e23:
                    print(f"   {label_} unavailable", e23)
            for path_, label_ in (("/api/research/etf-gaps", "ETF"), ("/api/research/post-drop", "PD")):
                try:
                    r_ = call("GET", path_, timeout=120)
                    for k_, v_ in r_.items():
                        if k_ == "permissions" and isinstance(v_, list):
                            sells_ = {p_["symbol"]: p_ for p_ in v_ if p_.get("side") == "SELL"}
                            print(f"   {label_} permissions (MIS short allowed / margin per unit or lot / leverage):")
                            for sym_, p_ in sells_.items():
                                print(f"      {sym_:26s} {'YES' if p_.get('ok') else 'NO ':3s} {p_.get('margin') or 0:>10.1f} {p_.get('leverage') or 0}")
                            continue
                        print(f"   {label_} {k_}: {json.dumps(v_, default=str)[:1800]}")
                except Exception as e24:
                    print(f"   {label_} report unavailable", e24)
            try:
                sb_ = call("GET", "/api/scoreboard", timeout=60)
                rows_ = sb_.get("strategies") or []
                for r_ in rows_ or []:
                    print(f"   SCOREBOARD {r_.get('key')} verdict {r_.get('verdict')} net {r_.get('net')} annual {r_.get('annualPct')} gate {(r_.get('gate') or {}).get('have')}/{(r_.get('gate') or {}).get('need')} {(r_.get('gate') or {}).get('unit')} | {r_.get('why')}"[:400])
            except Exception as e18:
                print("   SCOREBOARD unavailable", e18)
            enb_ = call("GET", "/api/mispricing/expiry-book?underlying=NIFTY&day=2026-12-08", timeout=60)
            print(f"   NIFTY 8 DEC REPLAY summary {enb_.get('summary')} stress {enb_.get('stress')} range {enb_.get('payoffRange')}"[:900])
            for p_ in enb_.get("positions") or []:
                print(f"     npos {str(p_.get('at'))[11:19]} Buy {p_.get('strike')} {p_.get('type')} x{p_.get('lots')} paid {p_.get('entry')} pays {p_.get('payoff')} net {p_.get('net')} | {p_.get('note')}"[:300])
        except Exception as e11:
            print("   sensex status: unavailable", e11)
        try:
            wi = call("GET", "/api/mispricing/expiry-book/what-if?day=2026-12-08", timeout=240)
            print(f"   WHAT-IF {wi.get('day')} settle {wi.get('settlement')} ({wi.get('settlementSource')}) signals {wi.get('signals')} spreadAssumed {wi.get('spreadAssumed')} rules {wi.get('rules')}")
            for sc_ in wi.get("scenarios") or []:
                print(f"     [{sc_['scenario']}] moved {sc_.get('ifSettlementMoved')}")
                print(f"     [{sc_['scenario']}] {sc_['label']}: positions {sc_['positions']} lots {sc_['lots']} capital {sc_['capital']} net {sc_['net']} ret% {sc_['returnOnCapitalPct']} worst150 {sc_['worstWithin150']} perPt {sc_['exposurePerPoint']}")
                for t_ in sc_.get("trades") or []:
                    print(f"        {t_}")
                for k_ in (sc_.get("skipped") or [])[:0]:
                    print(f"        skip {k_}")
        except Exception as e10:
            print("   what-if: unavailable", e10)
        try:
            mg = call("GET", "/api/mispricing/margin")
            print(f"   margin for a 1-lot reversal (Zerodha calculator): {mg}"[:400])
        except Exception as e2:
            print("   margin: unavailable", e2)
        lv = call("GET", "/api/mispricing/live").get("live") or {}
        print(f"   live: state {lv.get('state')} source {lv.get('source')} feed {lv.get('feed')} evaluations {lv.get('evaluationsToday')} errors {lv.get('errorsToday')} {lv.get('lastError') or ''}"[:400])
        try:
            g_ = lv.get("gap") or {}
            print(f"   gap now: mid {g_.get('mid')} bestExec {g_.get('bestExec')} strikes {g_.get('strikes')} expiry {g_.get('expiry')} in-memory minutes {len(g_.get('today') or [])}")
            gd = call("GET", "/api/mispricing/gap")
            mins = gd.get("minutes") or []
            print(f"   gap recorded: day {gd.get('day')} minutes {len(mins)} first {mins[:1]} last {mins[-1:]}"[:500])
            gh = call("GET", "/api/mispricing/gap-history?days=30")
            for d_ in gh.get("days") or []:
                print(f"     {d_}"[:300])
        except Exception as e11:
            print("   gap: unavailable", e11)
    except Exception as e:
        print("== mispricing: unavailable", e)
    ev = st.get("recentEvents") or []
    print(f"\n== recent engine events ({len(ev)}):")
    for e in ev[:40]:
        print("   " + " | ".join(str(e.get(k, "")) for k in ("at", "created_at", "type", "event_type", "strategy", "message") if e.get(k) is not None)[:220])


def rotation():
    """Month-end NIFTYBEES rotation: top up the data, print the backtest and step the paper book."""
    z = call("GET", "/api/zerodha/status")
    print("== zerodha:", {k: z.get(k) for k in ("connected", "tokenExpiry", "autoLogin", "autoLoginReady", "lastAutoLogin", "lastAutoLoginResult")})
    print("== NIFTYBEES data:", call("POST", "/api/rotation/data/load?years=10", timeout=300))
    print("== paper run:", json.dumps(call("POST", "/api/rotation/run", timeout=300), default=str))
    st = call("GET", "/api/rotation/status")
    bt = st["backtest"]
    print(f"== backtest {bt.get('from')} -> {bt.get('to')}: {bt.get('windows')} windows, beat liquid {bt.get('beatLiquid')}, "
          f"total net {bt.get('totalNet')}, worst {bt.get('worstWindow')}, all-in {bt.get('yearlyReturnPct')}%/yr vs {bt.get('liquidYieldPct')}%")
    for y in bt.get("yearly") or []:
        print(f"   {y['year']} windows {y['windows']} net {y['net']:,} liquid alt {y['liquidAlternative']:,} extra {y['extraOverLiquid']:,}")
    b_ = st.get("book") or {}
    print(f"== paper book: qty {b_.get('qty')} bought {b_.get('buyDate')} sell {b_.get('sellDate')} | closed {len(b_.get('trades') or [])}")
    print("== upcoming:", st.get("upcoming"))


def zerodha_login():
    """Runs the app's stored-credential Zerodha login now and checks a Kite data call works afterwards."""
    keys = ("connected", "tokenExpiry", "autoLogin", "autoLoginReady", "lastAutoLogin", "lastAutoLoginResult")
    z = call("GET", "/api/zerodha/status")
    print("== before:", {k: z.get(k) for k in keys})
    r = call("POST", "/api/zerodha/auto-login/run", timeout=180)
    print("== auto-login result:", r.get("result"))
    z = call("GET", "/api/zerodha/status")
    print("== after:", {k: z.get(k) for k in keys})
    print("== kite data check (NIFTYBEES 30 days):", call("POST", "/api/rotation/data/load?years=1", timeout=300))


if __name__ == "__main__":
    TOKEN = token()
    if len(sys.argv) >= 2 and sys.argv[1] == "--report":
        report(int(sys.argv[2]) if len(sys.argv) >= 3 else 60)
    elif len(sys.argv) >= 2 and sys.argv[1] == "--zerodha-login":
        zerodha_login()
    elif len(sys.argv) >= 2 and sys.argv[1] == "--rotation":
        rotation()
    elif len(sys.argv) >= 3 and sys.argv[1] == "--enable":
        enable(sys.argv[2])
    else:
        run_plan(sys.argv[1])
