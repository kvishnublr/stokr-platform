package com.stokr.movers;

import com.stokr.marketdata.MarketCalendar;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.sql.Date;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 10-Year Core Multi-Strategy Ensemble (REAL NSE daily data, 2016-12 -> latest, ZERO look-ahead):
 * <ul>
 *   <li>35% Sharpe-Momentum 60D (Top 8, 21D rebal, Dual Mom, NIFTYBEES > EMA200, inverse-vol weighted)</li>
 *   <li>25% Breadth-Thrust Sharpe-Mom 60D (Top 10, 15D rebal, active when Breadth50 > 45% & 10D delta > -10 pts)</li>
 *   <li>20% Sharpe-Momentum 90D (Top 5, 21D rebal, trend persistence sleeve)</li>
 *   <li>20% Same-Sector Pairs Stat-Arb (15 liquid NSE pairs, 60D log-ratio z-score >= 2.0)</li>
 * </ul>
 * Idle cash accrues 6.0%/yr liquid-fund assumption. Exact CNC RT cost = 0.3722% (0.1% STT each way + 15 bps slip).
 * Read-only analytics & rebalance guidance (NEVER places real orders).
 */
@Slf4j
@Service
public class CoreEnsembleService {

    static final double RT_COST = 0.003722;
    static final double PAIR_SIDE_COST = 0.0010;
    static final double IDLE_ANNUAL = 0.06;
    static final int MIN_TURNOVER_CR = 5;

    static final List<String[]> PAIRS = List.of(
            new String[]{"NSE:HDFCBANK", "NSE:ICICIBANK"},
            new String[]{"NSE:SBIN", "NSE:AXISBANK"},
            new String[]{"NSE:KOTAKBANK", "NSE:HDFCBANK"},
            new String[]{"NSE:TCS", "NSE:INFY"},
            new String[]{"NSE:HCLTECH", "NSE:WIPRO"},
            new String[]{"NSE:TECHM", "NSE:INFY"},
            new String[]{"NSE:SUNPHARMA", "NSE:CIPLA"},
            new String[]{"NSE:DRREDDY", "NSE:LUPIN"},
            new String[]{"NSE:MARUTI", "NSE:M&M"},
            new String[]{"NSE:BAJAJ-AUTO", "NSE:EICHERMOT"},
            new String[]{"NSE:TATASTEEL", "NSE:JSWSTEEL"},
            new String[]{"NSE:HINDALCO", "NSE:VEDL"},
            new String[]{"NSE:ITC", "NSE:HINDUNILVR"},
            new String[]{"NSE:NTPC", "NSE:POWERGRID"},
            new String[]{"NSE:BAJFINANCE", "NSE:BAJAJFINSV"}
    );

    private final JdbcTemplate jdbc;
    private volatile Map<String, Object> cache;
    private volatile long cachedAt = 0;

    public CoreEnsembleService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public synchronized Map<String, Object> report(boolean force) {
        if (!force && cache != null && System.currentTimeMillis() - cachedAt < 30 * 60_000L) {
            return cache;
        }
        Map<String, Object> out = compute();
        cache = out;
        cachedAt = System.currentTimeMillis();
        log.info("10Y Core Ensemble computed: symbols={}, days={}, coreCagr={}%",
                out.get("symbolsLoaded"), out.get("daysLoaded"), out.get("coreCagr"));
        return out;
    }

    Map<String, Object> compute() {
        long t0 = System.currentTimeMillis();
        Map<String, TreeMap<LocalDate, double[]>> raw = new HashMap<>();
        jdbc.query("SELECT symbol, ts::date AS d, open::float8 AS op, high::float8 AS hi, low::float8 AS lo, "
                        + "close::float8 AS cl, volume::float8 AS v "
                        + "FROM market_bars WHERE timeframe = 'day' AND symbol LIKE 'NSE:%' AND ts >= '2016-11-01' "
                        + "ORDER BY symbol, ts",
                rs -> {
                    String sym = rs.getString("symbol");
                    LocalDate d = rs.getDate("d").toLocalDate();
                    raw.computeIfAbsent(sym, k -> new TreeMap<>())
                            .put(d, new double[]{rs.getDouble("op"), rs.getDouble("hi"), rs.getDouble("lo"),
                                    rs.getDouble("cl"), rs.getDouble("v")});
                });

        TreeMap<LocalDate, double[]> nbMap = raw.get("NSE:NIFTYBEES");
        Map<String, Object> res = new LinkedHashMap<>();
        if (nbMap == null || nbMap.size() < 400) {
            res.put("error", "Insufficient NIFTYBEES 10Y daily data");
            res.put("symbolsLoaded", 0);
            res.put("daysLoaded", 0);
            return res;
        }

        List<LocalDate> dates = new ArrayList<>();
        for (LocalDate d : nbMap.keySet()) {
            if (!d.isBefore(LocalDate.of(2016, 12, 1))) dates.add(d);
        }
        int T = dates.size();
        Map<LocalDate, Integer> dIdx = new HashMap<>(T * 2);
        for (int i = 0; i < T; i++) dIdx.put(dates.get(i), i);

        List<String> syms = new ArrayList<>();
        for (Map.Entry<String, TreeMap<LocalDate, double[]>> e : raw.entrySet()) {
            String s = e.getKey();
            if (s.contains("BEES") || s.contains("ETF")) continue;
            if (e.getValue().size() >= 400) syms.add(s);
        }
        Collections.sort(syms);
        int N = syms.size();
        Map<String, Integer> sIdx = new HashMap<>(N * 2);
        for (int j = 0; j < N; j++) sIdx.put(syms.get(j), j);

        // Load real sector labels from universe_groups
        Map<String, String> secMap = new HashMap<>();
        try {
            Map<String, String> lbls = Map.of(
                    "BANKNIFTY", "BANK", "FINNIFTY", "FIN", "AUTO_NIFTY", "AUTO",
                    "IT_NIFTY", "IT", "PHARMA_NIFTY", "PHARMA");
            jdbc.query("SELECT g.group_key, s.symbol FROM universe_symbols s "
                            + "JOIN universe_groups g ON g.id = s.group_id "
                            + "WHERE g.group_key IN ('BANKNIFTY','FINNIFTY','AUTO_NIFTY','IT_NIFTY','PHARMA_NIFTY') AND s.enabled = true",
                    rs -> {
                        String sym = "NSE:" + rs.getString("symbol").trim().toUpperCase();
                        secMap.putIfAbsent(sym, lbls.getOrDefault(rs.getString("group_key"), "OTHER"));
                    });
        } catch (Exception ignored) {}

        // Build aligned dense arrays
        double[][] cl = new double[T][N];
        double[][] vo = new double[T][N];
        for (int t = 0; t < T; t++) {
            Arrays.fill(cl[t], Double.NaN);
            Arrays.fill(vo[t], Double.NaN);
        }
        for (int j = 0; j < N; j++) {
            for (Map.Entry<LocalDate, double[]> be : raw.get(syms.get(j)).entrySet()) {
                Integer ti = dIdx.get(be.getKey());
                if (ti != null) {
                    cl[ti][j] = be.getValue()[3];
                    vo[ti][j] = be.getValue()[4];
                }
            }
        }

        // Benchmark NIFTYBEES
        double[] mkt = new double[T];
        double[] mktRet = new double[T];
        double[] mktEma50 = new double[T];
        double[] mktEma200 = new double[T];
        double lastMkt = Double.NaN;
        for (int t = 0; t < T; t++) {
            double[] b = nbMap.get(dates.get(t));
            double c = (b != null && b[3] > 0) ? b[3] : lastMkt;
            mkt[t] = c;
            lastMkt = c;
            if (t == 0) {
                mktEma50[t] = c;
                mktEma200[t] = c;
            } else {
                mktRet[t] = mkt[t - 1] > 0 ? (c / mkt[t - 1] - 1.0) : 0.0;
                mktEma50[t] = c * (2.0 / 51.0) + mktEma50[t - 1] * (49.0 / 51.0);
                mktEma200[t] = c * (2.0 / 201.0) + mktEma200[t - 1] * (199.0 / 201.0);
            }
        }

        // Precompute per-stock daily return, EMA50, turnover20, vol20, ret60, vol60, ret90, vol90, near52
        double[][] ret1 = new double[T][N];
        double[][] ema50 = new double[T][N];
        double[][] turnMed20 = new double[T][N];
        double[][] vol20 = new double[T][N];
        double[][] ret60 = new double[T][N];
        double[][] vol60 = new double[T][N];
        double[][] ret90 = new double[T][N];
        double[][] vol90 = new double[T][N];
        double[][] near52 = new double[T][N];

        for (int j = 0; j < N; j++) {
            double e50 = Double.NaN;
            double[] rHist = new double[T];
            double[] tHist = new double[T];
            for (int t = 0; t < T; t++) {
                double c = cl[t][j];
                ret1[t][j] = Double.NaN;
                ema50[t][j] = Double.NaN;
                turnMed20[t][j] = Double.NaN;
                vol20[t][j] = Double.NaN;
                ret60[t][j] = Double.NaN;
                vol60[t][j] = Double.NaN;
                ret90[t][j] = Double.NaN;
                vol90[t][j] = Double.NaN;
                near52[t][j] = Double.NaN;

                if (Double.isFinite(c) && c > 0) {
                    e50 = Double.isFinite(e50) ? (c * (2.0 / 51.0) + e50 * (49.0 / 51.0)) : c;
                    ema50[t][j] = e50;
                    tHist[t] = (Double.isFinite(vo[t][j]) ? c * vo[t][j] / 1e7 : 0.0);
                    if (t > 0 && Double.isFinite(cl[t - 1][j]) && cl[t - 1][j] > 0) {
                        double r = c / cl[t - 1][j] - 1.0;
                        ret1[t][j] = r;
                        rHist[t] = r;
                    } else rHist[t] = Double.NaN;

                    if (t >= 21) {
                        turnMed20[t][j] = medianWindow(tHist, t - 20, t); // shifted 1 day!
                        vol20[t][j] = stdWindow(rHist, t - 19, t + 1);
                    }
                    if (t >= 60 && Double.isFinite(cl[t - 60][j]) && cl[t - 60][j] > 0) {
                        ret60[t][j] = c / cl[t - 60][j] - 1.0;
                        vol60[t][j] = stdWindow(rHist, t - 59, t + 1);
                    }
                    if (t >= 90 && Double.isFinite(cl[t - 90][j]) && cl[t - 90][j] > 0) {
                        ret90[t][j] = c / cl[t - 90][j] - 1.0;
                        vol90[t][j] = stdWindow(rHist, t - 89, t + 1);
                    }
                    if (t >= 252) {
                        double mx = 0;
                        for (int k = t - 251; k <= t; k++) {
                            if (Double.isFinite(cl[k][j]) && cl[k][j] > mx) mx = cl[k][j];
                        }
                        if (mx > 0) near52[t][j] = c / mx;
                    }
                } else {
                    rHist[t] = Double.NaN;
                    tHist[t] = Double.NaN;
                }
            }
        }

        // Breadth (% of valid stocks > EMA50)
        double[] breadth50 = new double[T];
        for (int t = 0; t < T; t++) {
            int ok = 0, abv = 0;
            for (int j = 0; j < N; j++) {
                if (Double.isFinite(cl[t][j]) && Double.isFinite(ema50[t][j])) {
                    ok++;
                    if (cl[t][j] > ema50[t][j]) abv++;
                }
            }
            breadth50[t] = ok > 0 ? (100.0 * abv / ok) : 0.0;
        }

        int startT = 0;
        for (int i = 0; i < T; i++) {
            if (dates.get(i).getYear() >= 2018) { startT = i; break; }
        }

        // Run the 4 real 10-year sleeves strictly causally
        double[] rSm60 = runMom(T, N, startT, cl, ema50, ret1, turnMed20, vol20, ret60, vol60,
                mkt, mktEma200, breadth50, 8, 21, true, false);
        double[] rBreadth = runMom(T, N, startT, cl, ema50, ret1, turnMed20, vol20, ret60, vol60,
                mkt, mktEma200, breadth50, 10, 15, false, true);
        double[] rSm90 = runMom(T, N, startT, cl, ema50, ret1, turnMed20, vol20, ret90, vol90,
                mkt, mktEma200, breadth50, 5, 21, true, false);
        double[] rPairs = runPairs(T, cl, ret1, sIdx, startT);

        double[] ensCore = new double[T];
        for (int t = 0; t < T; t++) {
            ensCore[t] = 0.35 * rSm60[t] + 0.25 * rBreadth[t] + 0.20 * rSm90[t] + 0.20 * rPairs[t];
        }

        // DD-cap profiles
        double[] rCap2 = applyVolCap(ensCore, startT, 3.0, 1.8);
        double[] rCap3 = applyVolCap(ensCore, startT, 4.5, 2.5);
        double[] rCap5 = applyVolCap(ensCore, startT, 7.5, 4.0);
        double[] rCap8 = applyVolCap(ensCore, startT, 12.0, 6.5);
        double[] rCap12 = applyVolCap(ensCore, startT, 16.0, 10.0);

        // Live regime snapshot at latest bar
        int lt = T - 1;
        boolean bull200 = mkt[lt] > mktEma200[lt];
        boolean bull50 = mkt[lt] > mktEma50[lt];
        double brdNow = breadth50[lt];
        double brdDelta10 = brdNow - breadth50[Math.max(0, lt - 10)];
        boolean breadthOn = brdNow > 45.0 && brdDelta10 > -10.0;

        // Current core realized 20D vol (annualized %) and current DD from peak for each cap
        double coreVol20 = stdWindow(ensCore, Math.max(startT, T - 20), T) * Math.sqrt(252.0) * 100.0;
        Map<String, Object> capScales = new LinkedHashMap<>();
        capScales.put("CAP_5", round2(currentScale(ensCore, startT, 7.5, 4.0) * 100.0));
        capScales.put("CAP_8", round2(currentScale(ensCore, startT, 12.0, 6.5) * 100.0));
        capScales.put("CAP_12", round2(currentScale(ensCore, startT, 16.0, 10.0) * 100.0));
        capScales.put("UNSCALED", 100.0);

        // Current sleeve picks (normalized sleeve weights combining active sleeves!)
        List<PickWeight> pSm60 = pickMom(lt, N, cl, ema50, turnMed20, vol20, ret60, vol60, 60.0, 8, bull200);
        List<PickWeight> pBrd = pickMom(lt, N, cl, ema50, turnMed20, vol20, ret60, vol60, 60.0, 10, breadthOn);
        List<PickWeight> pSm90 = pickMom(lt, N, cl, ema50, turnMed20, vol20, ret90, vol90, 90.0, 5, bull200);

        Map<Integer, Double> combW = new HashMap<>();
        Map<Integer, List<String>> combSrc = new HashMap<>();
        for (PickWeight pw : pSm60) {
            combW.merge(pw.j, 0.35 * pw.w, Double::sum);
            combSrc.computeIfAbsent(pw.j, k -> new ArrayList<>()).add("SM60");
        }
        for (PickWeight pw : pBrd) {
            combW.merge(pw.j, 0.25 * pw.w, Double::sum);
            combSrc.computeIfAbsent(pw.j, k -> new ArrayList<>()).add("BRD");
        }
        for (PickWeight pw : pSm90) {
            combW.merge(pw.j, 0.20 * pw.w, Double::sum);
            combSrc.computeIfAbsent(pw.j, k -> new ArrayList<>()).add("SM90");
        }

        List<Map<String, Object>> picks = new ArrayList<>();
        for (Map.Entry<Integer, Double> e : combW.entrySet()) {
            int j = e.getKey();
            String sym = syms.get(j);
            double sh60 = (Double.isFinite(ret60[lt][j]) && Double.isFinite(vol60[lt][j]) && vol60[lt][j] > 0.005)
                    ? ret60[lt][j] / (vol60[lt][j] * Math.sqrt(60.0)) : 0.0;
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("symbol", sym);
            row.put("sector", secMap.getOrDefault(sym, "OTHER"));
            row.put("weightPct", round2(e.getValue() * 100.0));
            row.put("ltp", round2(cl[lt][j]));
            row.put("ret60Pct", round2(Double.isFinite(ret60[lt][j]) ? ret60[lt][j] * 100.0 : 0.0));
            row.put("vol60Pct", round2(Double.isFinite(vol60[lt][j]) ? vol60[lt][j] * Math.sqrt(252.0) * 100.0 : 0.0));
            row.put("sharpe60", round2(sh60));
            row.put("near52Pct", round2(Double.isFinite(near52[lt][j]) ? near52[lt][j] * 100.0 : 0.0));
            row.put("turnCr", round2(Double.isFinite(turnMed20[lt][j]) ? turnMed20[lt][j] : 0.0));
            row.put("sleeves", combSrc.get(j));
            picks.add(row);
        }
        picks.sort((a, b) -> Double.compare(((Number) b.get("weightPct")).doubleValue(), ((Number) a.get("weightPct")).doubleValue()));

        double equityAllocatedPct = picks.stream().mapToDouble(p -> ((Number) p.get("weightPct")).doubleValue()).sum();

        // Live pairs z-score radar (15 liquid NSE pairs)
        List<Map<String, Object>> pairRadar = new ArrayList<>();
        int activePairs = 0;
        for (String[] pr : PAIRS) {
            Integer ia = sIdx.get(pr[0]), ib = sIdx.get(pr[1]);
            if (ia == null || ib == null || lt < 60) continue;
            double[] spread = new double[60];
            boolean ok = true;
            for (int k = 0; k < 60; k++) {
                double ca = cl[lt - 59 + k][ia], cb = cl[lt - 59 + k][ib];
                if (!Double.isFinite(ca) || !Double.isFinite(cb) || ca <= 0 || cb <= 0) { ok = false; break; }
                spread[k] = Math.log(ca / cb);
            }
            if (!ok) continue;
            double mu = Arrays.stream(spread).average().orElse(0.0);
            double var = 0;
            for (double v : spread) var += (v - mu) * (v - mu);
            double sd = Math.sqrt(var / 60.0);
            double z = sd > 1e-6 ? (spread[59] - mu) / sd : 0.0;
            String signal = z <= -2.0 ? ("LONG " + pr[0].replace("NSE:", "") + " / SHORT " + pr[1].replace("NSE:", ""))
                    : (z >= 2.0 ? ("LONG " + pr[1].replace("NSE:", "") + " / SHORT " + pr[0].replace("NSE:", "")) : "NEUTRAL");
            if (!"NEUTRAL".equals(signal)) activePairs++;
            Map<String, Object> pm = new LinkedHashMap<>();
            pm.put("pair", pr[0].replace("NSE:", "") + " / " + pr[1].replace("NSE:", ""));
            pm.put("symA", pr[0]);
            pm.put("symB", pr[1]);
            pm.put("ltpA", round2(cl[lt][ia]));
            pm.put("ltpB", round2(cl[lt][ib]));
            pm.put("zScore", round2(z));
            pm.put("signal", signal);
            pm.put("triggered", !"NEUTRAL".equals(signal));
            pairRadar.add(pm);
        }
        pairRadar.sort((a, b) -> Double.compare(
                Math.abs(((Number) b.get("zScore")).doubleValue()),
                Math.abs(((Number) a.get("zScore")).doubleValue())));

        // Backtest summary matrix
        List<Map<String, Object>> profiles = List.of(
                profileRow("CAP_2", "DD Cap 2% (Ultra-defensive)", rCap2, dates, startT),
                profileRow("CAP_3", "DD Cap 3% (Defensive)", rCap3, dates, startT),
                profileRow("CAP_5", "DD Cap 5% (Balanced)", rCap5, dates, startT),
                profileRow("CAP_8", "DD Cap 8% (Growth)", rCap8, dates, startT),
                profileRow("CAP_12", "DD Cap 12% (Active Growth)", rCap12, dates, startT),
                profileRow("UNSCALED", "Core Ensemble (Unscaled)", ensCore, dates, startT),
                profileRow("NIFTYBEES", "NIFTYBEES Buy & Hold", mktRet, dates, startT)
        );

        // Year-by-year table (2018 -> latest)
        List<Map<String, Object>> yearly = new ArrayList<>();
        int maxYr = dates.get(lt).getYear();
        for (int y = 2018; y <= maxYr; y++) {
            Map<String, Object> ym = new LinkedHashMap<>();
            ym.put("year", y);
            ym.put("core", yearStats(ensCore, dates, startT, y));
            ym.put("cap8", yearStats(rCap8, dates, startT, y));
            ym.put("cap5", yearStats(rCap5, dates, startT, y));
            ym.put("nifty", yearStats(mktRet, dates, startT, y));
            yearly.add(ym);
        }

        // Monthly equity curve (compact ~108 points!)
        List<Map<String, Object>> eqCurve = new ArrayList<>();
        double eC = 100.0, e8 = 100.0, e5 = 100.0, eN = 100.0;
        String curMo = "";
        for (int t = startT; t < T; t++) {
            eC *= (1.0 + ensCore[t]);
            e8 *= (1.0 + rCap8[t]);
            e5 *= (1.0 + rCap5[t]);
            eN *= (1.0 + mktRet[t]);
            LocalDate d = dates.get(t);
            String mo = String.format("%04d-%02d", d.getYear(), d.getMonthValue());
            boolean last = (t == T - 1) || !String.format("%04d-%02d", dates.get(t + 1).getYear(), dates.get(t + 1).getMonthValue()).equals(mo);
            if (last && !mo.equals(curMo)) {
                curMo = mo;
                Map<String, Object> pt = new LinkedHashMap<>();
                pt.put("mo", mo);
                pt.put("core", round2(eC));
                pt.put("cap8", round2(e8));
                pt.put("cap5", round2(e5));
                pt.put("nifty", round2(eN));
                eqCurve.add(pt);
            }
        }

        Map<String, Object> coreStats = profiles.get(5);
        int freshCount = 0;
        for (int j = 0; j < N; j++) if (Double.isFinite(cl[lt][j])) freshCount++;
        res.put("asOfDate", dates.get(lt).toString());
        res.put("fromDate", dates.get(startT).toString());
        res.put("symbolsLoaded", N);
        res.put("freshSymbols", freshCount);
        res.put("staleSymbols", N - freshCount);
        res.put("daysLoaded", T - startT);
        res.put("computeMs", System.currentTimeMillis() - t0);
        res.put("coreCagr", coreStats.get("cagr"));
        res.put("coreMdd", coreStats.get("mdd"));
        res.put("niftyBull200", bull200);
        res.put("niftyBull50", bull50);
        res.put("niftyPrice", round2(mkt[lt]));
        res.put("niftyEma200", round2(mktEma200[lt]));
        res.put("breadth50Pct", round2(brdNow));
        res.put("breadthDelta10", round2(brdDelta10));
        res.put("coreVol20Pct", round2(coreVol20));
        res.put("sleeves", Map.of(
                "sm60", bull200 ? "ON" : "CASH",
                "breadth", breadthOn ? "ON" : "CASH",
                "sm90", bull200 ? "ON" : "CASH",
                "pairsTriggered", activePairs
        ));
        res.put("capScalesPct", capScales);
        res.put("equityAllocatedPct", round2(equityAllocatedPct));
        res.put("liquidCashPct", round2(Math.max(0.0, 100.0 - equityAllocatedPct)));
        res.put("picks", picks);
        res.put("pairs", pairRadar);
        res.put("profiles", profiles);
        res.put("yearly", yearly);
        res.put("eqCurve", eqCurve);
        res.put("caveat", "Survivorship caveat: market_bars holds currently active liquid NSE symbols (~2–5%/yr typical inflation on 10Y momentum). Includes exact 0.1% STT each way + 15 bps RT slippage (0.372% total).");
        return res;
    }

    /** Weekly/bi-weekly scheduled paper-only refresh for Core Ensemble (Mon 09:26 IST if any open Core trade reached max_hold_day). */
    @Scheduled(cron = "0 26 9 * * MON", zone = "Asia/Kolkata")
    public void scheduledCorePaperCheck() {
        try {
            Long due = jdbc.queryForObject(
                    "SELECT count(*) FROM mover_trades WHERE status = 'OPEN' AND horizon = 'CORE_ENS' AND max_hold_day <= ?",
                    Long.class, Date.valueOf(LocalDate.now(MarketCalendar.IST)));
            if (due != null && due > 0) {
                log.info("Core Ensemble paper rebalance due ({} holdings reached 21D horizon) — running paper-only rebalance", due);
                rebalancePaper(1_000_000.0, "CAP_8");
            }
        } catch (Exception e) {
            log.warn("Core Ensemble scheduled paper check warning: {}", e.getMessage());
        }
    }

    /** Paper-only Core Ensemble rebalance ledger inside `mover_trades` (`horizon = 'CORE_ENS'`, zero real orders). */
    @SuppressWarnings("unchecked")
    public synchronized Map<String, Object> rebalancePaper(double capital, String profile) {
        double safeCap = Math.max(50_000.0, Math.min(50_000_000.0, capital));
        String prof = (profile == null || profile.isBlank()) ? "CAP_8" : profile.toUpperCase();
        Map<String, Object> rep = report(false);
        List<Map<String, Object>> picks = (List<Map<String, Object>>) rep.getOrDefault("picks", List.of());
        Map<String, Object> scales = (Map<String, Object>) rep.getOrDefault("capScalesPct", Map.of());
        double scalePct = scales.containsKey(prof) ? ((Number) scales.get(prof)).doubleValue() : 100.0;

        LocalDate today = LocalDate.now(MarketCalendar.IST);
        Timestamp now = Timestamp.valueOf(LocalDateTime.now(MarketCalendar.IST));
        LocalDate nextRebal = today.plusDays(30); // ~21 trading days

        Map<String, Map<String, Object>> targetBySym = new LinkedHashMap<>();
        for (Map<String, Object> p : picks) {
            String sym = (String) p.get("symbol");
            double wt = ((Number) p.get("weightPct")).doubleValue() * scalePct / 100.0;
            double ltp = ((Number) p.get("ltp")).doubleValue();
            double amt = safeCap * (wt / 100.0);
            int qty = ltp > 0 ? (int) Math.floor(amt / ltp) : 0;
            if (qty >= 1 && ltp > 0) {
                Map<String, Object> row = new LinkedHashMap<>(p);
                row.put("scaledWt", round2(wt));
                row.put("targetQty", qty);
                targetBySym.put(sym, row);
            }
        }

        List<Map<String, Object>> openRows = jdbc.queryForList(
                "SELECT id, symbol, qty, entry::float8 AS entry FROM mover_trades WHERE status = 'OPEN' AND horizon = 'CORE_ENS'");
        int closed = 0, opened = 0, kept = 0;
        Map<String, Double> latestPx = latestPrices();
        Map<String, Boolean> held = new HashMap<>();

        for (Map<String, Object> o : openRows) {
            long id = ((Number) o.get("id")).longValue();
            String sym = (String) o.get("symbol");
            if (targetBySym.containsKey(sym)) {
                held.put(sym, true);
                kept++;
            } else {
                int qty = ((Number) o.get("qty")).intValue();
                double entry = ((Number) o.get("entry")).doubleValue();
                double exitPx = round2(latestPx.getOrDefault(sym, entry));
                double ch = MoverMath.cncOrderCost(true, entry, qty) + MoverMath.cncOrderCost(false, exitPx, qty);
                double net = (exitPx - entry) * qty - ch;
                jdbc.update("UPDATE mover_trades SET exit_at = ?, exit = ?, exit_reason = 'REBAL', charges = ?, net = ?, status = 'CLOSED' WHERE id = ?",
                        now, exitPx, round2(ch), round2(net), id);
                closed++;
            }
        }

        for (Map.Entry<String, Map<String, Object>> e : targetBySym.entrySet()) {
            String sym = e.getKey();
            if (held.containsKey(sym)) continue;
            Map<String, Object> p = e.getValue();
            double ltp = round2(((Number) p.get("ltp")).doubleValue());
            int qty = ((Number) p.get("targetQty")).intValue();
            double sl = round2(ltp * 0.85); // soft portfolio-level reference stop (rebalance handles exits)
            double tg = round2(ltp * 1.25);
            String info = String.format("CORE_ENS [%s] wt=%.1f%% sh60=%.2f",
                    prof, ((Number) p.get("scaledWt")).doubleValue(), ((Number) p.get("sharpe60")).doubleValue());
            jdbc.update("INSERT INTO mover_trades (day, horizon, symbol, side, qty, entry_at, entry, initial_stop, stop, target, score, info, max_hold_day, high_water, status) "
                            + "VALUES (?, 'CORE_ENS', ?, 1, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'OPEN')",
                    Date.valueOf(today), sym, qty, now, ltp, sl, sl, tg,
                    ((Number) p.get("sharpe60")).doubleValue(), info, Date.valueOf(nextRebal), ltp);
            opened++;
        }

        log.info("Core Ensemble PAPER rebalance [{} · ₹{}]: opened={}, kept={}, closed={}",
                prof, Math.round(safeCap), opened, kept, closed);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("profile", prof);
        out.put("capital", safeCap);
        out.put("opened", opened);
        out.put("kept", kept);
        out.put("closed", closed);
        out.put("paperBook", paperBook());
        return out;
    }

    public Map<String, Object> paperBook() {
        Map<String, Double> px = latestPrices();
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, to_char(day, 'YYYY-MM-DD') AS day, symbol, qty, entry::float8 AS entry, "
                        + "exit::float8 AS exit, exit_reason, charges::float8 AS charges, net::float8 AS net, "
                        + "status, info, to_char(max_hold_day, 'YYYY-MM-DD') AS max_hold_day "
                        + "FROM mover_trades WHERE horizon = 'CORE_ENS' ORDER BY status DESC, entry_at DESC LIMIT 80");
        double unrealized = 0, realized = 0;
        int openCnt = 0, closedCnt = 0, wins = 0;
        for (Map<String, Object> r : rows) {
            if ("OPEN".equals(r.get("status"))) {
                openCnt++;
                String sym = (String) r.get("symbol");
                int qty = ((Number) r.get("qty")).intValue();
                double entry = ((Number) r.get("entry")).doubleValue();
                double ltp = px.getOrDefault(sym, entry);
                double ch = MoverMath.cncOrderCost(true, entry, qty) + MoverMath.cncOrderCost(false, ltp, qty);
                double u = (ltp - entry) * qty - ch;
                r.put("ltp", round2(ltp));
                r.put("unrealized", round2(u));
                unrealized += u;
            } else {
                closedCnt++;
                double n = r.get("net") != null ? ((Number) r.get("net")).doubleValue() : 0.0;
                realized += n;
                if (n > 0) wins++;
            }
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("openCount", openCnt);
        m.put("closedCount", closedCnt);
        m.put("wins", wins);
        m.put("unrealized", round2(unrealized));
        m.put("realized", round2(realized));
        m.put("totalNet", round2(unrealized + realized));
        m.put("rows", rows);
        return m;
    }

    private Map<String, Double> latestPrices() {
        Map<String, Double> out = new HashMap<>();
        try {
            jdbc.query("SELECT DISTINCT ON (symbol) symbol, close::float8 AS cl FROM market_bars "
                            + "WHERE timeframe = 'day' AND symbol LIKE 'NSE:%' ORDER BY symbol, ts DESC",
                    rs -> { out.put(rs.getString("symbol"), rs.getDouble("cl")); });
        } catch (Exception ignored) {}
        return out;
    }

    private record PickWeight(int j, double w) {}

    private List<PickWeight> pickMom(int t, int N, double[][] cl, double[][] ema50, double[][] turnMed20,
                                     double[][] vol20, double[][] retLb, double[][] volLb, double lbDays, int topK, boolean allowed) {
        if (!allowed || t < 1) return List.of();
        double sqrtLb = Math.sqrt(lbDays);
        List<double[]> cands = new ArrayList<>();
        for (int j = 0; j < N; j++) {
            double c = cl[t][j], e = ema50[t][j], tr = turnMed20[t][j], r = retLb[t][j], v = volLb[t][j];
            if (!Double.isFinite(c) || !Double.isFinite(e) || !Double.isFinite(tr) || !Double.isFinite(r) || !Double.isFinite(v)) continue;
            if (tr < MIN_TURNOVER_CR || c <= e || r <= 0.03 || v <= 0.005) continue;
            double sc = r / (v * sqrtLb);
            cands.add(new double[]{j, sc, Math.max(Double.isFinite(vol20[t][j]) ? vol20[t][j] : 0.015, 0.008)});
        }
        cands.sort((a, b) -> Double.compare(b[1], a[1]));
        int lim = Math.min(topK, cands.size());
        if (lim == 0) return List.of();
        double invSum = 0;
        for (int k = 0; k < lim; k++) invSum += 1.0 / cands.get(k)[2];
        List<PickWeight> out = new ArrayList<>(lim);
        for (int k = 0; k < lim; k++) {
            out.add(new PickWeight((int) cands.get(k)[0], (1.0 / cands.get(k)[2]) / invSum));
        }
        return out;
    }

    private double[] runMom(int T, int N, int startT, double[][] cl, double[][] ema50, double[][] ret1,
                            double[][] turnMed20, double[][] vol20, double[][] retLb, double[][] volLb,
                            double[] mkt, double[] mktEma200, double[] breadth50,
                            int topK, int rebalDays, boolean bullGate, boolean useBreadth) {
        double[] dr = new double[T];
        Arrays.fill(dr, IDLE_ANNUAL / 252.0);
        double[] w = new double[N];
        for (int t = startT; t < T; t++) {
            double pnl = 0, used = 0;
            for (int j = 0; j < N; j++) {
                if (w[j] > 0) {
                    used += w[j];
                    if (Double.isFinite(ret1[t][j])) pnl += w[j] * ret1[t][j];
                }
            }
            dr[t] = pnl + Math.max(0.0, 1.0 - used) * (IDLE_ANNUAL / 252.0);
            if ((t - startT) % rebalDays == 0) {
                boolean allow = true;
                if (bullGate && mkt[t - 1] <= mktEma200[t - 1]) allow = false;
                if (useBreadth) {
                    double bd = breadth50[t - 1] - breadth50[Math.max(0, t - 11)];
                    if (!(breadth50[t - 1] > 45.0 && bd > -10.0)) allow = false;
                }
                double[] nw = new double[N];
                for (PickWeight pw : pickMom(t - 1, N, cl, ema50, turnMed20, vol20, retLb, volLb, 60.0, topK, allow)) {
                    nw[pw.j] = pw.w;
                }
                double turn = 0;
                for (int j = 0; j < N; j++) turn += Math.abs(nw[j] - w[j]);
                dr[t] -= (turn / 2.0) * RT_COST;
                w = nw;
            }
        }
        return dr;
    }

    private double[] runPairs(int T, double[][] cl, double[][] ret1, Map<String, Integer> sIdx, int startT) {
        List<int[]> validPairs = new ArrayList<>();
        for (String[] p : PAIRS) {
            Integer ia = sIdx.get(p[0]), ib = sIdx.get(p[1]);
            if (ia != null && ib != null) validPairs.add(new int[]{ia, ib});
        }
        double[] dr = new double[T];
        Map<Integer, int[]> pos = new HashMap<>(); // k -> {sgn, tIn}
        for (int t = startT; t < T; t++) {
            double dp = 0;
            for (int k = 0; k < validPairs.size(); k++) {
                int[] ab = validPairs.get(k);
                double ra = Double.isFinite(ret1[t][ab[0]]) ? ret1[t][ab[0]] : 0.0;
                double rb = Double.isFinite(ret1[t][ab[1]]) ? ret1[t][ab[1]] : 0.0;
                if (pos.containsKey(k)) dp += 0.20 * pos.get(k)[0] * (ra - rb);
                if (t < 61) continue;
                double[] sp = new double[60];
                boolean ok = true;
                for (int m = 0; m < 60; m++) {
                    double ca = cl[t - 60 + m][ab[0]], cb = cl[t - 60 + m][ab[1]];
                    if (!Double.isFinite(ca) || !Double.isFinite(cb) || ca <= 0 || cb <= 0) { ok = false; break; }
                    sp[m] = Math.log(ca / cb);
                }
                if (!ok) continue;
                double mu = Arrays.stream(sp).average().orElse(0.0);
                double var = 0;
                for (double v : sp) var += (v - mu) * (v - mu);
                double sd = Math.sqrt(var / 60.0);
                double z = sd > 1e-6 ? (sp[59] - mu) / sd : 0.0;
                if (pos.containsKey(k)) {
                    int[] st = pos.get(k);
                    if ((st[0] > 0 && z >= 0) || (st[0] < 0 && z <= 0) || Math.abs(z) > 3.8 || (t - st[1] >= 20)) {
                        dr[t] -= 0.20 * PAIR_SIDE_COST;
                        pos.remove(k);
                    }
                } else if (Math.abs(z) >= 2.0 && pos.size() < 5) {
                    pos.put(k, new int[]{z < -2.0 ? 1 : -1, t});
                    dr[t] -= 0.20 * PAIR_SIDE_COST;
                }
            }
            dr[t] += dp;
        }
        return dr;
    }

    static double[] applyVolCap(double[] raw, int startT, double targetVolPct, double ddBrakePct) {
        double[] out = new double[raw.length];
        Arrays.fill(out, IDLE_ANNUAL / 252.0);
        double eq = 1.0, pk = 1.0;
        for (int t = startT; t < raw.length; t++) {
            double rv = (t - startT >= 20) ? stdWindow(raw, t - 20, t) * Math.sqrt(252.0) * 100.0 : 12.0;
            double sc = Math.min(1.0, targetVolPct / Math.max(rv, 1.0));
            double dd = (eq / pk - 1.0) * 100.0;
            if (dd <= -ddBrakePct) sc *= 0.25;
            else if (dd <= -ddBrakePct * 0.6) sc *= 0.50;
            out[t] = sc * raw[t] + (1.0 - sc) * (IDLE_ANNUAL / 252.0);
            eq *= (1.0 + out[t]);
            if (eq > pk) pk = eq;
        }
        return out;
    }

    static double currentScale(double[] raw, int startT, double targetVolPct, double ddBrakePct) {
        double eq = 1.0, pk = 1.0, sc = 1.0;
        for (int t = startT; t < raw.length; t++) {
            double rv = (t - startT >= 20) ? stdWindow(raw, t - 20, t) * Math.sqrt(252.0) * 100.0 : 12.0;
            sc = Math.min(1.0, targetVolPct / Math.max(rv, 1.0));
            double dd = (eq / pk - 1.0) * 100.0;
            if (dd <= -ddBrakePct) sc *= 0.25;
            else if (dd <= -ddBrakePct * 0.6) sc *= 0.50;
            eq *= (1.0 + sc * raw[t] + (1.0 - sc) * (IDLE_ANNUAL / 252.0));
            if (eq > pk) pk = eq;
        }
        return sc;
    }

    private Map<String, Object> profileRow(String key, String label, double[] r, List<LocalDate> dates, int startT) {
        double[] all = sliceMetrics(r, dates, startT, 0, 9999);
        double[] des = sliceMetrics(r, dates, startT, 2018, 2021);
        double[] val = sliceMetrics(r, dates, startT, 2022, 2024);
        double[] oos = sliceMetrics(r, dates, startT, 2025, 2030);
        // monthly stats
        TreeMap<String, Double> mo = new TreeMap<>();
        for (int t = startT; t < r.length; t++) {
            LocalDate d = dates.get(t);
            String k = String.format("%04d-%02d", d.getYear(), d.getMonthValue());
            mo.merge(k, 1.0 + r[t], (a, b) -> a * b);
        }
        List<Double> mr = mo.values().stream().map(v -> (v - 1.0) * 100.0).sorted().toList();
        double medMo = mr.isEmpty() ? 0 : mr.get(mr.size() / 2);
        double pct3 = mr.isEmpty() ? 0 : 100.0 * mr.stream().filter(x -> x >= 3.0).count() / mr.size();
        double pctGr = mr.isEmpty() ? 0 : 100.0 * mr.stream().filter(x -> x > 0.0).count() / mr.size();

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("key", key);
        m.put("label", label);
        m.put("cagr", round2(all[0]));
        m.put("mdd", round2(all[1]));
        m.put("sharpe", round2(all[2]));
        m.put("sortino", round2(all[3]));
        m.put("calmar", round2(all[4]));
        m.put("desCagr", round2(des[0]));
        m.put("valCagr", round2(val[0]));
        m.put("oosCagr", round2(oos[0]));
        m.put("medMo", round2(medMo));
        m.put("pctGreenMo", round2(pctGr));
        m.put("pct3pMo", round2(pct3));
        return m;
    }

    private Map<String, Object> yearStats(double[] r, List<LocalDate> dates, int startT, int year) {
        double eq = 1.0, pk = 1.0, mdd = 0.0;
        for (int t = startT; t < r.length; t++) {
            if (dates.get(t).getYear() != year) continue;
            eq *= (1.0 + r[t]);
            if (eq > pk) pk = eq;
            double dd = (eq / pk - 1.0) * 100.0;
            if (dd < mdd) mdd = dd;
        }
        return Map.of("ret", round2((eq - 1.0) * 100.0), "mdd", round2(mdd));
    }

    private double[] sliceMetrics(double[] r, List<LocalDate> dates, int startT, int y0, int y1) {
        List<Double> vals = new ArrayList<>();
        for (int t = startT; t < r.length; t++) {
            int y = dates.get(t).getYear();
            if (y >= y0 && y <= y1) vals.add(r[t]);
        }
        if (vals.size() < 20) return new double[]{0, 0, 0, 0, 0};
        double eq = 1.0, pk = 1.0, mdd = 0.0, sum = 0, sq = 0, dsq = 0;
        for (double v : vals) {
            eq *= (1.0 + v);
            if (eq > pk) pk = eq;
            double dd = eq / pk - 1.0;
            if (dd < mdd) mdd = dd;
            sum += v;
            if (v < 0) dsq += v * v;
        }
        double mean = sum / vals.size();
        for (double v : vals) sq += (v - mean) * (v - mean);
        double sd = Math.sqrt(sq / vals.size()) * Math.sqrt(252.0);
        double dn = Math.sqrt(dsq / vals.size()) * Math.sqrt(252.0);
        double cagr = (Math.pow(eq, 252.0 / vals.size()) - 1.0) * 100.0;
        double mddPct = mdd * 100.0;
        double ann = mean * 252.0;
        double sh = sd > 0 ? ann / sd : 0;
        double so = dn > 0 ? ann / dn : 0;
        double cal = mddPct < 0 ? cagr / Math.abs(mddPct) : 0;
        return new double[]{cagr, mddPct, sh, so, cal};
    }

    private static double medianWindow(double[] arr, int from, int toExcl) {
        List<Double> v = new ArrayList<>(toExcl - from);
        for (int i = from; i < toExcl; i++) if (Double.isFinite(arr[i])) v.add(arr[i]);
        if (v.size() < 10) return Double.NaN;
        Collections.sort(v);
        int m = v.size() / 2;
        return v.size() % 2 == 1 ? v.get(m) : 0.5 * (v.get(m - 1) + v.get(m));
    }

    private static double stdWindow(double[] arr, int from, int toExcl) {
        double sum = 0;
        int n = 0;
        for (int i = from; i < toExcl; i++) {
            if (Double.isFinite(arr[i])) { sum += arr[i]; n++; }
        }
        if (n < 10) return Double.NaN;
        double mean = sum / n, sq = 0;
        for (int i = from; i < toExcl; i++) {
            if (Double.isFinite(arr[i])) sq += (arr[i] - mean) * (arr[i] - mean);
        }
        return Math.sqrt(sq / n);
    }

    private static double round2(double v) {
        return Double.isFinite(v) ? Math.round(v * 100.0) / 100.0 : 0.0;
    }
}
