#!/usr/bin/env python3
"""Feasibility study: are NSE Rights Entitlements (REs) mispriced, and does buying them pay?

Runs on the server (NSE blocks many cloud IPs). Public market data only; prints a summary.
For every rights issue in the last N years (NSE corporate actions), finds the RE in NSE's daily
equity bhavcopies, compares each day's RE close with its value (share close - issue price) and
simulates: buy RE at the close, pay the issue price, sell the new share ~15 trading days after
the last RE trading day, net of charges. Also a NIFTY-hedged version (market move removed).
"""
import csv, datetime as dt, http.cookiejar, io, json, os, re, sys, time, urllib.request, zipfile

UA = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124 Safari/537.36"
CACHE = "/tmp/stokr-research/cm"
YEARS = int(sys.argv[1]) if len(sys.argv) > 1 else 3
COSTS = 0.0035          # RE buy + share sell: STT, stamp, exchange, DP, GST (~0.35% of the money involved)
HOLD_AFTER_RE = 15      # trading days from the last RE day until the new shares can be sold
MIN_TRADED_VALUE = 5e5  # Rs traded in the RE that day, to count as enterable
os.makedirs(CACHE, exist_ok=True)

jar = http.cookiejar.CookieJar()
opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(jar))
opener.addheaders = [("User-Agent", UA), ("Accept", "*/*"), ("Referer", "https://www.nseindia.com/")]


def get(url, tries=3):
    for i in range(tries):
        try:
            with opener.open(url, timeout=60) as r:
                return r.read()
        except Exception as e:
            if i == tries - 1:
                raise
            time.sleep(3)


def rights_actions(frm, to):
    get("https://www.nseindia.com/")  # cookies
    out = []
    d = frm
    while d <= to:
        e = min(to, d + dt.timedelta(days=180))
        url = ("https://www.nseindia.com/api/corporates-corporateActions?index=equities&from_date="
               f"{d:%d-%m-%Y}&to_date={e:%d-%m-%Y}")
        try:
            rows = json.loads(get(url))
        except Exception as ex:
            print("corporate actions failed", d, e, ex)
            rows = []
        for r in rows:
            subj = r.get("subject") or r.get("purpose") or ""
            if "right" in subj.lower():
                out.append(r)
        d = e + dt.timedelta(days=1)
        time.sleep(1.5)
    return out


def parse_rights(r):
    subj = (r.get("subject") or "").replace(",", "")
    m = re.search(r"(\d+)\s*:\s*(\d+)", subj)
    prem = re.search(r"premium\s*(?:of\s*)?(?:rs\.?|re\.?|inr)?\s*([\d.]+)", subj, re.I)
    price = re.search(r"@\s*(?:rs\.?|re\.?|inr)?\s*([\d.]+)", subj, re.I)
    fv = float(r.get("faceVal") or 0) if str(r.get("faceVal") or "").replace(".", "").isdigit() else 0
    issue = None
    if prem:
        issue = float(prem.group(1)) + fv
    elif price:
        issue = float(price.group(1))
    try:
        ex = dt.datetime.strptime(r.get("exDate"), "%d-%b-%Y").date()
    except Exception:
        ex = None
    return dict(symbol=r.get("symbol"), subject=subj, ratio=m.group(0) if m else None, issue=issue, ex=ex,
                partly="partly" in subj.lower())


def bhav(day):
    """Rows {symbol: (series, close, traded value, isin)} of NSE's equity bhavcopy, cached."""
    path = f"{CACHE}/{day:%Y%m%d}.json"
    if os.path.exists(path):
        return json.load(open(path))
    rows = {}
    try:
        if day >= dt.date(2024, 7, 8):
            raw = get(f"https://nsearchives.nseindia.com/content/cm/BhavCopy_NSE_CM_0_0_0_{day:%Y%m%d}_F_0000.csv.zip")
        else:
            mon = day.strftime("%b").upper()
            raw = get(f"https://nsearchives.nseindia.com/content/historical/EQUITIES/{day.year}/{mon}/cm{day:%d}{mon}{day.year}bhav.csv.zip")
        z = zipfile.ZipFile(io.BytesIO(raw))
        text = z.read(z.namelist()[0]).decode("utf-8", "replace")
        for r in csv.DictReader(io.StringIO(text)):
            r = {k.strip(): (v or "").strip() for k, v in r.items() if k}
            sym = r.get("TckrSymb") or r.get("SYMBOL")
            ser = r.get("SctySrs") or r.get("SERIES")
            close = float(r.get("ClsPric") or r.get("CLOSE") or 0)
            val = float(r.get("TtlTrfVal") or r.get("TOTTRDVAL") or 0)
            isin = r.get("ISIN") or ""
            if sym:
                rows[sym + "|" + ser] = (ser, close, val, isin)
    except Exception as e:
        rows = {"_error": str(e)}
    json.dump(rows, open(path, "w"))
    time.sleep(1.2)
    return rows


def trading_days(frm, to):
    d = frm
    while d <= to:
        if d.weekday() < 5:
            yield d
        d += dt.timedelta(days=1)


def main():
    today = dt.date.today()
    frm = today - dt.timedelta(days=int(365.25 * YEARS))
    acts = rights_actions(frm, today)
    events = [parse_rights(a) for a in acts]
    print(f"== rights corporate actions found: {len(events)}")
    for e in events[:5]:
        print("   sample:", e)
    usable = [e for e in events if e["ex"] and e["issue"] and not e["partly"] and e["ex"] < today - dt.timedelta(days=45)]
    print(f"== usable (issue price parsed, fully paid, finished): {len(usable)}")

    days = sorted({d for e in usable for d in trading_days(e["ex"], e["ex"] + dt.timedelta(days=60))} |
                  {d for d in trading_days(frm, today) if d.weekday() == 0})  # Mondays for NIFTY
    cache = {}
    for i, d in enumerate(days):
        b = bhav(d)
        if "_error" not in b and b:
            cache[d] = b
        if i % 100 == 0:
            print(f"   bhavcopy {i}/{len(days)} ({len(cache)} ok)", flush=True)
    tdays = sorted(cache)

    def close(sym, d, series=("EQ", "BE")):
        b = cache.get(d, {})
        for s in series:
            r = b.get(f"{sym}|{s}")
            if r:
                return r[1]
        return None

    results, found = [], 0
    for e in usable:
        sym, issue = e["symbol"], e["issue"]
        window = [d for d in tdays if e["ex"] <= d <= e["ex"] + dt.timedelta(days=45)]
        # RE securities: symbol starting with the company's, series other than EQ/BE, e.g. "E1"/"RE".
        re_rows = {}
        for d in window:
            for k, (ser, cl, val, isin) in cache[d].items():
                s = k.split("|")[0]
                if s != sym and s.startswith(sym[:8]) and ser not in ("EQ", "BE", "BZ", "SM", "ST") and cl > 0:
                    re_rows.setdefault(s + "|" + ser, {})[d] = (cl, val)
        if not re_rows:
            continue
        key = max(re_rows, key=lambda k: len(re_rows[k]))
        series = re_rows[key]
        found += 1
        re_days = sorted(series)
        last = re_days[-1]
        later = [d for d in tdays if d > last]
        sell_day = later[HOLD_AFTER_RE - 1] if len(later) >= HOLD_AFTER_RE else None
        sell = close(sym, sell_day) if sell_day else None
        for d in re_days:
            px, val = series[d]
            share = close(sym, d)
            if not share or share <= issue:
                continue
            fair = share - issue
            cost = px + issue
            disc = (share - cost) / share * 100
            if sell is None:
                continue
            ret = (sell - cost) / cost * 100 - COSTS * 100
            results.append(dict(sym=sym, re=key, day=str(d), last=str(last), dayFromLast=len([x for x in re_days if x > d]),
                                share=share, issue=issue, rePx=px, fair=round(fair, 2), discPct=round(disc, 2),
                                tradedValue=round(val), sell=sell, retPct=round(ret, 2),
                                shareMovePct=round((sell - share) / share * 100, 2)))
    print(f"== events with an RE found in bhavcopies: {found}")
    if not results:
        print("no results; check RE symbol mapping")
        return

    def summarize(rows, label):
        if not rows:
            print(f"   {label}: none")
            return
        n = len(rows)
        avg = sum(r["retPct"] for r in rows) / n
        hedged = sum(r["retPct"] - r["shareMovePct"] for r in rows) / n  # share move removed = discount captured
        win = sum(r["retPct"] > 0 for r in rows)
        print(f"   {label}: n={n} avg return {avg:+.2f}% | won {win}/{n} | avg discount {sum(r['discPct'] for r in rows)/n:.2f}% "
              f"| avg if share price held flat {hedged:+.2f}% | worst {min(r['retPct'] for r in rows):+.2f}% best {max(r['retPct'] for r in rows):+.2f}%")

    print("== all RE-days with a sale price")
    summarize(results, "every RE trading day")
    liq = [r for r in results if r["tradedValue"] >= MIN_TRADED_VALUE]
    summarize(liq, f"traded >= Rs {MIN_TRADED_VALUE:,.0f} that day")
    for th in (2, 3, 5, 8):
        summarize([r for r in liq if r["discPct"] >= th], f"liquid & discount >= {th}%")
    summarize([r for r in liq if r["dayFromLast"] == 0], "liquid, last RE trading day")
    # one entry per event: first liquid day with discount >= 3%
    seen, firsts = set(), []
    for r in sorted(results, key=lambda r: (r["sym"], r["day"])):
        if r["sym"] in seen or r["tradedValue"] < MIN_TRADED_VALUE or r["discPct"] < 3:
            continue
        seen.add(r["sym"])
        firsts.append(r)
    print("== strategy: one entry per issue, first liquid day with discount >= 3%")
    summarize(firsts, "per-issue entries")
    for r in sorted(firsts, key=lambda r: r["day"]):
        print(f"   {r['day']} {r['sym']:12} RE {r['rePx']:>8} share {r['share']:>8} issue {r['issue']:>8} disc {r['discPct']:>5}% "
              f"traded {r['tradedValue']:>12,} -> sell {r['sell']:>8} ret {r['retPct']:+6.2f}% (share move {r['shareMovePct']:+.2f}%)")
    by_year = {}
    for r in firsts:
        by_year.setdefault(r["day"][:4], []).append(r["retPct"])
    print("== per year:", {y: (len(v), round(sum(v) / len(v), 2)) for y, v in sorted(by_year.items())})


if __name__ == "__main__":
    main()
