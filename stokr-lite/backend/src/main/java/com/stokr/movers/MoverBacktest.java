package com.stokr.movers;

import com.stokr.core.model.Bar;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Pure out-of-sample backtest & variant lab for BOTH:
 * <ul>
 *   <li><b>Intraday (`D6_ORB_EOD_RIDE` MIS):</b> Wait for 09:15 ORB break (09:20-09:45), no early VWAP choke,
 *       no 2.5R cap (BE trail at +1.0R, ride to 15:10 EOD), Delivery >= 1.20x + Compression + Gap/RVOL.
 *       `D3_ORB_NOVWAP_BOTH` (2.5R cap) kept alongside for auditability.</li>
 *   <li><b>Positional Swing (`P10_DELIV1_SL28_BULL` CNC):</b> Next-morning open entry on non-extended 20D breakout +
 *       Delivery >= 1.00x + RS >= +2% vs NIFTY (`NIFTY > EMA50`, `VIX <= 21`), `2.8 ATR` stop / `3.22 ATR` trail, 15D hold.
 *       A+ tier (`P11_APLUS_SL28`: Delivery >= 1.20x &amp; RS >= +6%) + legacy `P6`/`P5` kept for auditability.</li>
 * </ul>
 * Uses O(1) sliding slice pointers so memory usage stays low across 1.64M+ intraday bars.
 */
public final class MoverBacktest {

    private MoverBacktest() {}

    public static final LocalDate SPLIT_DATE = LocalDate.of(2026, 1, 1);
    public static final int MIN_DESIGN_TRADES = 20;
    public static final int MIN_CHECK_TRADES = 20;
    public static final String ACTIVE_VARIANT = "D6_ORB_EOD_RIDE";
    public static final String ACTIVE_SWING_VARIANT = "P10_DELIV1_SL28_BULL";

    public record Rules(
            String sideFilter,
            double minGapSigma,
            double maxGapSigma,
            double minRvol,
            double minExcessGapPct,
            double minDelivRatio,
            double maxCompression,
            double minCloseAligned,
            double atrStopMult,
            double targetR,
            double trailBeR,
            boolean vwapExit,
            boolean waitOrb,
            double minRsAligned,
            int maxPositions,
            double notional,
            double slippageBps,
            double maxVix
    ) {
        public Rules(String sideFilter, double minGapSigma, double maxGapSigma, double minRvol,
                     double minExcessGapPct, double minDelivRatio, double maxCompression, double minCloseAligned,
                     double atrStopMult, double targetR, double trailBeR, boolean vwapExit,
                     int maxPositions, double notional, double slippageBps, double maxVix) {
            this(sideFilter, minGapSigma, maxGapSigma, minRvol, minExcessGapPct, minDelivRatio,
                    maxCompression, minCloseAligned, atrStopMult, targetR, trailBeR, vwapExit,
                    false, -999.0, maxPositions, notional, slippageBps, maxVix);
        }

        public Map<String, Object> describe() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("horizon", "INTRADAY (MIS · " + (waitOrb ? "ORB 09:20-09:45" : "09:20") + " → 15:10)");
            m.put("sides", sideFilter);
            m.put("gapSigma", minGapSigma + " to " + maxGapSigma + " ATR");
            m.put("excessGap", ">= " + minExcessGapPct + "% (date-aligned beta vs NIFTY)");
            m.put("rvol5m", ">= " + minRvol + "x vs trailing 20d 09:15 bar");
            m.put("deliveryRatio", minDelivRatio > 0 ? ">= " + minDelivRatio + "x 20d median" : "off (control)");
            m.put("rangeCompression", maxCompression < 50 ? "<= " + maxCompression + " ATR prior day" : "off");
            m.put("closeStrength", ">= " + minCloseAligned + " aligned inside 09:15 bar");
            m.put("orbTrigger", waitOrb ? "Wait for 09:15 High/Low break (09:20-09:45)" : "Immediate 09:20 open");
            m.put("rsFilter", minRsAligned > -900 ? "RS20 aligned >= " + minRsAligned + "%" : "A+ boost (not hard-gated)");
            m.put("stop", atrStopMult + "x ATR14 (clamped 0.5%-2.5%), BE at +" + trailBeR + "R");
            m.put("target", (targetR >= 50 ? "Ride to 15:10 EOD" : (targetR + "R")) + (vwapExit ? " or 5m close crosses VWAP after 09:45" : " (no early VWAP exit)") + ", flat 15:10");
            m.put("costs", "Exact MIS charges + " + slippageBps + " bps slippage each way, max " + maxPositions + " slots, VIX <= " + (int) maxVix);
            return m;
        }
    }

    public record SwingRules(
            int holdDays,
            double atrStopMult,
            double trailMult,
            double minDelivRatio,
            double minRs20Pct,
            double maxEma20ExtAtr,
            boolean niftyBullOnly,
            boolean niftyBull200Only,
            int maxPositions,
            double notional,
            double slippageBps,
            double maxVix
    ) {
        public SwingRules(int holdDays, double atrStopMult, double trailMult, double minDelivRatio,
                          double minRs20Pct, double maxEma20ExtAtr, boolean niftyBullOnly,
                          int maxPositions, double notional, double slippageBps, double maxVix) {
            this(holdDays, atrStopMult, trailMult, minDelivRatio, minRs20Pct, maxEma20ExtAtr,
                    niftyBullOnly, false, maxPositions, notional, slippageBps, maxVix);
        }

        public Map<String, Object> describe() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("horizon", "POSITIONAL SWING (CNC · up to " + holdDays + " trading days)");
            m.put("entrySetup", "Close > 20D High, EMA20 > EMA50, extension <= " + maxEma20ExtAtr + " ATR from EMA20");
            m.put("relativeStrength", "20D RS vs NIFTY >= +" + minRs20Pct + "%");
            m.put("deliveryRatio", minDelivRatio > 0 ? ">= " + minDelivRatio + "x 20d median" : "off (control)");
            m.put("regime", (niftyBull200Only ? "NIFTY > EMA50 & EMA200 & " : (niftyBullOnly ? "NIFTY > EMA50 & " : "All NIFTY regimes, ")) + "VIX <= " + (int) maxVix);
            m.put("risk", atrStopMult + "x ATR initial stop, " + MoverMath.round(atrStopMult * trailMult) + "x ATR trailing stop, T1 2.0R / T2 3.5R");
            m.put("costs", "Exact CNC delivery charges (0.1% STT each way) + " + slippageBps + " bps slippage each way");
            return m;
        }
    }

    public static Map<String, Rules> variants() {
        Map<String, Rules> m = new LinkedHashMap<>();
        m.put("D6_ORB_EOD_RIDE", new Rules("BOTH", 0.30, 1.60, 1.6, 0.5, 1.20, 1.05, 0.60, 0.65, 99.0, 1.0, false, true, -999.0, 3, 100_000, 5.0, 22.0));
        m.put("D7_ORB_DELIV_110", new Rules("BOTH", 0.30, 1.60, 1.6, 0.5, 1.10, 1.05, 0.60, 0.65, 99.0, 1.0, false, true, -999.0, 3, 100_000, 5.0, 22.0));
        m.put("D8_ORB_DELIV_100", new Rules("BOTH", 0.30, 1.60, 1.6, 0.5, 1.00, 1.05, 0.60, 0.65, 99.0, 1.0, false, true, -999.0, 3, 100_000, 5.0, 22.0));
        m.put("D3_ORB_NOVWAP_BOTH", new Rules("BOTH", 0.30, 1.60, 1.6, 0.5, 1.20, 1.05, 0.60, 0.65, 2.5, 1.0, false, true, -999.0, 3, 100_000, 5.0, 22.0));
        m.put("D4_ORB_NOVWAP_RS", new Rules("BOTH", 0.30, 1.60, 1.6, 0.5, 1.20, 1.05, 0.60, 0.65, 2.5, 1.0, false, true, 0.0, 3, 100_000, 5.0, 22.0));
        m.put("D5_0920_NOVWAP_LONG", new Rules("LONG", 0.30, 1.60, 1.6, 0.5, 1.20, 1.05, 0.60, 0.65, 2.5, 1.0, false, false, -999.0, 3, 100_000, 5.0, 22.0));
        m.put("D2_DELIV_BOTH", new Rules("BOTH", 0.30, 1.60, 1.6, 0.5, 1.20, 1.05, 0.60, 0.65, 2.5, 1.0, true, false, -999.0, 3, 100_000, 5.0, 22.0));
        m.put("BASE_NO_DELIV", new Rules("BOTH", 0.40, 1.60, 2.2, 0.8, 0.00, 99.0, 0.65, 0.65, 2.5, 1.0, true, false, -999.0, 3, 100_000, 5.0, 22.0));
        return m;
    }

    public static Map<String, SwingRules> swingVariants() {
        Map<String, SwingRules> m = new LinkedHashMap<>();
        m.put("P10_DELIV1_SL28_BULL", new SwingRules(15, 2.8, 1.15, 1.00, 2.0, 2.2, true, false, 5, 100_000, 5.0, 21.0));
        m.put("P11_APLUS_SL28", new SwingRules(15, 2.8, 1.15, 1.20, 6.0, 2.2, true, false, 5, 100_000, 5.0, 21.0));
        m.put("P6_DELIV1_BULL", new SwingRules(15, 2.2, 1.15, 1.00, 2.0, 2.2, true, false, 5, 100_000, 5.0, 21.0));
        m.put("P7_APLUS_RS6_D12", new SwingRules(15, 2.2, 1.15, 1.20, 6.0, 2.2, true, false, 5, 100_000, 5.0, 21.0));
        m.put("P9_DELIV1_BULL200", new SwingRules(15, 2.2, 1.15, 1.00, 2.0, 2.2, true, true, 5, 100_000, 5.0, 21.0));
        m.put("P5_CONT_15D_BULL", new SwingRules(15, 2.2, 1.15, 1.20, 2.0, 2.2, true, false, 5, 100_000, 5.0, 21.0));
        m.put("S8_NO_DELIV_CTL", new SwingRules(15, 2.2, 1.15, 0.00, 2.0, 2.2, true, false, 5, 100_000, 5.0, 21.0));
        return m;
    }

    public static Rules activeRules() { return variants().get(ACTIVE_VARIANT); }
    public static SwingRules activeSwingRules() { return swingVariants().get(ACTIVE_SWING_VARIANT); }

    public record DayCandidate(
            String symbol, List<Bar> bars5m, double prevClose, double atr14, double beta,
            double gapSigma, double excessGapPct, double rvol5m, double delivRatio,
            double compression, double closeStrength, double vix, double rs20Pct
    ) {
        public DayCandidate(String symbol, List<Bar> bars5m, double prevClose, double atr14, double beta,
                            double gapSigma, double excessGapPct, double rvol5m, double delivRatio,
                            double compression, double closeStrength, double vix) {
            this(symbol, bars5m, prevClose, atr14, beta, gapSigma, excessGapPct, rvol5m, delivRatio,
                    compression, closeStrength, vix, 0.0);
        }
    }

    public record Trade(LocalDate day, String symbol, int side, int qty, double entry, double exit,
                        String exitReason, double charges, double net, double score, LocalDate exitDay) {
        public Trade(LocalDate day, String symbol, int side, int qty, double entry, double exit,
                     String exitReason, double charges, double net, double score) {
            this(day, symbol, side, qty, entry, exit, exitReason, charges, net, score, day);
        }
    }

    /** Memory-lean full lab run covering both Intraday (2025 vs 2026) and Positional Swing (2025 vs 2026). */
    public static Map<String, Object> runFromDb(JdbcTemplate jdbc) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("split", SPLIT_DATE.toString());
        out.put("activeVariant", ACTIVE_VARIANT);
        out.put("activeSwingVariant", ACTIVE_SWING_VARIANT);
        out.put("passRule", "net > 0 after full charges + 10 bps RT slippage in BOTH Design (2025) & Check (2026)");

        // 1. Load NIFTY_50 & INDIA_VIX daily once
        Map<LocalDate, Bar> niftyDaily = new TreeMap<>();
        Map<LocalDate, Bar> vixDaily = new TreeMap<>();
        jdbc.query("SELECT symbol, ts, open, high, low, close, volume FROM market_bars "
                        + "WHERE timeframe = 'day' AND symbol IN ('NIFTY_50', 'INDIA_VIX') AND ts >= '2024-01-01' ORDER BY ts",
                rs -> {
                    LocalDateTime ts = rs.getTimestamp("ts").toLocalDateTime();
                    Bar b = new Bar(ts, rs.getDouble("open"), rs.getDouble("high"), rs.getDouble("low"),
                            rs.getDouble("close"), rs.getLong("volume"));
                    if ("NIFTY_50".equals(rs.getString("symbol"))) niftyDaily.put(ts.toLocalDate(), b);
                    else vixDaily.put(ts.toLocalDate(), b);
                });

        // 2. Intraday dataset (45 stocks with 5minute bars)
        List<String> intradaySyms = jdbc.queryForList(
                "SELECT DISTINCT symbol FROM market_bars WHERE timeframe = '5minute' AND symbol LIKE 'NSE:%' ORDER BY symbol",
                String.class);
        if (!intradaySyms.isEmpty()) {
            TreeMap<LocalDate, List<DayCandidate>> dataset = loadIntradayDataset(jdbc, intradaySyms, niftyDaily, vixDaily);
            out.put("daysLoaded", dataset.size());
            out.put("symbolsLoaded", intradaySyms.size());
            if (!dataset.isEmpty()) {
                out.put("fromDate", dataset.firstKey().toString());
                out.put("toDate", dataset.lastKey().toString());
            }
            out.putAll(runVariants(dataset));
        } else {
            out.put("variants", Map.of());
            out.put("passed", List.of());
            out.put("activePassed", false);
            out.put("daysLoaded", 0);
            out.put("symbolsLoaded", 0);
        }

        // 3. Positional Swing lab across top 180 liquid NSE equities (>= 50 Cr/day in nse_delivery_data)
        out.put("swingLab", runSwingFromDb(jdbc, niftyDaily, vixDaily));
        return out;
    }

    private static TreeMap<LocalDate, List<DayCandidate>> loadIntradayDataset(
            JdbcTemplate jdbc, List<String> symbols, Map<LocalDate, Bar> niftyDaily, Map<LocalDate, Bar> vixDaily) {
        Map<String, List<Bar>> dailyLists = new HashMap<>();
        jdbc.query("SELECT symbol, ts, open, high, low, close, volume FROM market_bars "
                        + "WHERE timeframe = 'day' AND symbol LIKE 'NSE:%' AND ts >= '2024-11-01' ORDER BY symbol, ts",
                rs -> {
                    dailyLists.computeIfAbsent(rs.getString("symbol"), k -> new ArrayList<>())
                            .add(new Bar(rs.getTimestamp("ts").toLocalDateTime(), rs.getDouble("open"),
                                    rs.getDouble("high"), rs.getDouble("low"), rs.getDouble("close"), rs.getLong("volume")));
                });

        Map<LocalDate, Double> nifty0920 = new HashMap<>();
        jdbc.query("SELECT ts::date AS d, (array_agg(close ORDER BY ts DESC))[1] AS cl "
                        + "FROM market_bars WHERE symbol = 'NIFTY_50' AND timeframe = 'minute' AND ts >= '2025-01-01' "
                        + "AND ts::time >= '09:15:00' AND ts::time < '09:20:00' GROUP BY ts::date",
                rs -> { nifty0920.put(rs.getDate("d").toLocalDate(), rs.getDouble("cl")); });

        Map<String, Map<LocalDate, Double>> deliv = new HashMap<>();
        jdbc.query("SELECT symbol, trade_date, COALESCE(deliv_pct, 0)::float8 AS dp "
                        + "FROM nse_delivery_data WHERE trade_date >= '2024-11-01'",
                rs -> {
                    deliv.computeIfAbsent("NSE:" + rs.getString("symbol"), k -> new HashMap<>())
                            .put(rs.getDate("trade_date").toLocalDate(), rs.getDouble("dp"));
                });

        // Stream 5minute bars sorted by (symbol, ts) so we never allocate redundant daily sublists
        TreeMap<LocalDate, List<DayCandidate>> byDay = new TreeMap<>();
        Map<String, Integer> dailyPtr = new HashMap<>();
        Map<String, List<Long>> rolling5mVol = new HashMap<>();
        List<LocalDate> niftyDates = new ArrayList<>(niftyDaily.keySet());

        final String[] curSym = {null};
        final LocalDate[] curDay = {null};
        @SuppressWarnings("unchecked")
        final List<Bar>[] curBars = new List[]{new ArrayList<>(80)};

        Runnable flush = () -> {
            if (curSym[0] == null || curDay[0] == null || curBars[0].size() < 20) return;
            String sym = curSym[0];
            LocalDate d = curDay[0];
            List<Bar> sb = curBars[0];
            Bar b0 = sb.get(0);
            if (!b0.time().toLocalTime().equals(LocalTime.of(9, 15))) return;

            List<Long> histVols = rolling5mVol.computeIfAbsent(sym, k -> new ArrayList<>());
            double medVol = histVols.size() >= 10
                    ? MoverMath.medianLong(histVols.subList(Math.max(0, histVols.size() - 20), histVols.size()))
                    : 0;
            histVols.add(b0.volume());
            if (medVol <= 0) return;

            List<Bar> sd = dailyLists.get(sym);
            if (sd == null || sd.size() < 22) return;
            int ptr = dailyPtr.getOrDefault(sym, 0);
            while (ptr < sd.size() && sd.get(ptr).time().toLocalDate().isBefore(d)) ptr++;
            dailyPtr.put(sym, ptr);
            if (ptr < 21) return;

            List<Bar> prevSlice = sd.subList(Math.max(0, ptr - 35), ptr);
            Bar prevBar = prevSlice.get(prevSlice.size() - 1);
            if (prevBar.close() <= 0) return;
            double atr14 = MoverMath.atr(prevSlice, 14);
            if (Double.isNaN(atr14) || atr14 <= 0) return;

            double beta = MoverMath.beta(prevSlice, niftyDaily, 30);
            Map<LocalDate, Double> dMap = deliv.getOrDefault(sym, Map.of());
            double prevDeliv = dMap.getOrDefault(prevBar.time().toLocalDate(), 0.0);
            List<Double> dHist = new ArrayList<>(20);
            for (int i = Math.max(0, ptr - 21); i < ptr - 1; i++) {
                double dp = dMap.getOrDefault(sd.get(i).time().toLocalDate(), 0.0);
                if (dp > 0) dHist.add(dp);
            }
            double delivMed = dHist.size() >= 10 ? MoverMath.median(dHist) : 0;
            double delivRatio = (prevDeliv > 0 && delivMed > 0) ? (prevDeliv / delivMed) : 1.0;
            double compression = (prevBar.high() - prevBar.low()) / atr14;

            Bar vixBar = vixDaily.get(d);
            double vix = vixBar != null ? vixBar.open() : 15.0;
            LocalDate niftyPrevD = lowerKey(niftyDates, d);
            double niftyPrev = niftyPrevD != null ? niftyDaily.get(niftyPrevD).close() : 0;
            double n0920 = nifty0920.getOrDefault(d, 0.0);

            double gapSigma = MoverMath.gapSigma(b0.close(), prevBar.close(), atr14);
            double rvol = b0.volume() / medVol;
            double cs = MoverMath.closeStrength(b0);
            double excessGap = (niftyPrev > 0 && n0920 > 0)
                    ? MoverMath.excessGapPct(b0.close(), prevBar.close(), beta, n0920, niftyPrev)
                    : ((b0.close() - prevBar.close()) / prevBar.close() * 100.0);

            double rs20 = 0.0;
            if (ptr >= 21 && niftyPrevD != null) {
                Bar s20 = sd.get(ptr - 21);
                LocalDate n20D = lowerKey(niftyDates, s20.time().toLocalDate().plusDays(1));
                Bar n20 = n20D != null ? niftyDaily.get(n20D) : null;
                Bar nPrev = niftyDaily.get(niftyPrevD);
                if (s20.close() > 0 && n20 != null && n20.close() > 0 && nPrev != null) {
                    rs20 = ((prevBar.close() - s20.close()) / s20.close()
                            - (nPrev.close() - n20.close()) / n20.close()) * 100.0;
                }
            }

            byDay.computeIfAbsent(d, k -> new ArrayList<>())
                    .add(new DayCandidate(sym, sb, prevBar.close(), atr14, beta,
                            gapSigma, excessGap, rvol, delivRatio, compression, cs, vix, rs20));
        };

        jdbc.query("SELECT symbol, ts, open, high, low, close, volume FROM market_bars "
                        + "WHERE timeframe = '5minute' AND symbol LIKE 'NSE:%' AND ts >= '2025-01-01' "
                        + "ORDER BY symbol, market_bars.ts",
                rs -> {
                    String sym = rs.getString("symbol");
                    LocalDateTime ts = rs.getTimestamp("ts").toLocalDateTime();
                    LocalDate d = ts.toLocalDate();
                    if (!sym.equals(curSym[0]) || !d.equals(curDay[0])) {
                        flush.run();
                        curSym[0] = sym;
                        curDay[0] = d;
                        curBars[0] = new ArrayList<>(80);
                    }
                    curBars[0].add(new Bar(ts, rs.getDouble("open"), rs.getDouble("high"),
                            rs.getDouble("low"), rs.getDouble("close"), rs.getLong("volume")));
                });
        flush.run();
        return byDay;
    }

    private static LocalDate lowerKey(List<LocalDate> sorted, LocalDate target) {
        int lo = 0, hi = sorted.size() - 1;
        LocalDate best = null;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            LocalDate d = sorted.get(mid);
            if (d.isBefore(target)) { best = d; lo = mid + 1; } else hi = mid - 1;
        }
        return best;
    }

    public static Map<String, Object> runVariants(TreeMap<LocalDate, List<DayCandidate>> dataset) {
        Map<String, Object> out = new LinkedHashMap<>();
        List<String> passed = new ArrayList<>();
        Map<String, Object> variantRows = new LinkedHashMap<>();
        for (Map.Entry<String, Rules> e : variants().entrySet()) {
            List<Trade> all = simulate(dataset, e.getValue());
            List<Trade> des = new ArrayList<>(), chk = new ArrayList<>();
            for (Trade t : all) (t.day().isBefore(SPLIT_DATE) ? des : chk).add(t);
            Map<String, Object> ds = brief(des);
            Map<String, Object> cs = brief(chk);
            boolean ok = des.size() >= MIN_DESIGN_TRADES && chk.size() >= MIN_CHECK_TRADES
                    && ((Number) ds.get("net")).doubleValue() > 0
                    && ((Number) cs.get("net")).doubleValue() > 0;
            if (ok) passed.add(e.getKey());
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("design", ds);
            row.put("check", cs);
            row.put("all", brief(all));
            row.put("pass", ok);
            row.put("rules", e.getValue().describe());
            if (e.getKey().equals(ACTIVE_VARIANT)) {
                List<Trade> recent = all.subList(Math.max(0, all.size() - 40), all.size());
                List<Trade> rev = new ArrayList<>(recent);
                Collections.reverse(rev);
                row.put("recentTrades", rev);
                row.put("eqCurve", equityCurve(all));
                row.put("bySymbol", symbolStats(all));
            }
            variantRows.put(e.getKey(), row);
        }
        out.put("variants", variantRows);
        out.put("passed", passed);
        out.put("activePassed", passed.contains(ACTIVE_VARIANT));
        return out;
    }

    public static List<Trade> simulate(TreeMap<LocalDate, List<DayCandidate>> dataset, Rules r) {
        List<Trade> trades = new ArrayList<>();
        double slip = r.slippageBps() / 10_000.0;
        for (Map.Entry<LocalDate, List<DayCandidate>> entryDay : dataset.entrySet()) {
            LocalDate d = entryDay.getKey();
            List<DayCandidate> cands = entryDay.getValue();
            if (cands.isEmpty() || cands.get(0).vix() > r.maxVix()) continue;

            List<ScoredCand> picked = new ArrayList<>();
            for (DayCandidate c : cands) {
                if (c.rvol5m() < r.minRvol() || c.delivRatio() < r.minDelivRatio() || c.compression() > r.maxCompression()) continue;
                int dir = (c.gapSigma() > 0 && c.excessGapPct() > 0) ? 1
                        : ((c.gapSigma() < 0 && c.excessGapPct() < 0) ? -1 : 0);
                if (dir == 0) continue;
                if ("LONG".equals(r.sideFilter()) && dir != 1) continue;
                if ("SHORT".equals(r.sideFilter()) && dir != -1) continue;
                double ags = Math.abs(c.gapSigma()), aex = Math.abs(c.excessGapPct());
                if (ags < r.minGapSigma() || ags > r.maxGapSigma() || aex < r.minExcessGapPct()) continue;
                double closeAligned = dir > 0 ? c.closeStrength() : (1.0 - c.closeStrength());
                if (closeAligned < r.minCloseAligned()) continue;
                if (r.minRsAligned() > -900.0) {
                    double rsAligned = dir > 0 ? c.rs20Pct() : -c.rs20Pct();
                    if (rsAligned < r.minRsAligned()) continue;
                }
                double sc = MoverMath.score(ags, aex, c.rvol5m(), c.delivRatio(), c.compression(), closeAligned);
                picked.add(new ScoredCand(sc, dir, c));
            }
            picked.sort((a, b) -> Double.compare(b.score(), a.score()));

            int lim = Math.min(r.maxPositions(), picked.size());
            for (int idx = 0; idx < lim; idx++) {
                ScoredCand sc = picked.get(idx);
                DayCandidate c = sc.cand();
                List<Bar> sb = c.bars5m();
                if (sb.size() < 2) continue;
                int dir = sc.dir();
                Bar b0 = sb.get(0);
                double pv = ((b0.high() + b0.low() + b0.close()) / 3.0) * b0.volume();
                double vol = b0.volume();

                int entryIdx = 1;
                double rawEntry;
                if (r.waitOrb()) {
                    double orbLevel = dir > 0 ? b0.high() : b0.low();
                    int found = -1;
                    double foundPx = 0.0;
                    for (int j = 1; j < sb.size(); j++) {
                        Bar bj = sb.get(j);
                        LocalTime tm = bj.time().toLocalTime();
                        if (tm.isAfter(LocalTime.of(9, 45))) break;
                        if (dir > 0 && bj.high() >= orbLevel) {
                            found = j;
                            foundPx = Math.max(bj.open(), orbLevel);
                            break;
                        }
                        if (dir < 0 && bj.low() <= orbLevel) {
                            found = j;
                            foundPx = Math.min(bj.open(), orbLevel);
                            break;
                        }
                        pv += ((bj.high() + bj.low() + bj.close()) / 3.0) * bj.volume();
                        vol += bj.volume();
                    }
                    if (found < 0) continue;
                    entryIdx = found;
                    rawEntry = foundPx;
                } else {
                    rawEntry = sb.get(1).open();
                }

                double entry = rawEntry * (dir > 0 ? (1.0 + slip) : (1.0 - slip));
                int qty = Math.max(1, (int) (r.notional() / entry));
                double risk = Math.max(0.005 * entry, Math.min(0.025 * entry, r.atrStopMult() * c.atr14()));
                double stop = dir > 0 ? entry - risk : entry + risk;
                double target = dir > 0 ? entry + r.targetR() * risk : entry - r.targetR() * risk;

                double exitPx = sb.get(sb.size() - 1).close() * (dir > 0 ? (1.0 - slip) : (1.0 + slip));
                String why = "EOD";
                boolean beDone = false;

                for (int j = entryIdx; j < sb.size(); j++) {
                    Bar bj = sb.get(j);
                    pv += ((bj.high() + bj.low() + bj.close()) / 3.0) * bj.volume();
                    vol += bj.volume();
                    double vw = vol > 0 ? pv / vol : bj.close();
                    LocalTime tm = bj.time().toLocalTime();
                    if (dir > 0) {
                        if (bj.low() <= stop) { exitPx = stop * (1.0 - slip); why = beDone ? "BE" : "STOP"; break; }
                        if (bj.high() >= target) { exitPx = target * (1.0 - slip); why = "TARGET"; break; }
                        if (!beDone && bj.high() >= entry + r.trailBeR() * risk) { stop = entry; beDone = true; }
                        if (r.vwapExit() && !tm.isBefore(LocalTime.of(9, 45)) && bj.close() < vw) {
                            exitPx = bj.close() * (1.0 - slip); why = "VWAP"; break;
                        }
                    } else {
                        if (bj.high() >= stop) { exitPx = stop * (1.0 + slip); why = beDone ? "BE" : "STOP"; break; }
                        if (bj.low() <= target) { exitPx = target * (1.0 + slip); why = "TARGET"; break; }
                        if (!beDone && bj.low() <= entry - r.trailBeR() * risk) { stop = entry; beDone = true; }
                        if (r.vwapExit() && !tm.isBefore(LocalTime.of(9, 45)) && bj.close() > vw) {
                            exitPx = bj.close() * (1.0 + slip); why = "VWAP"; break;
                        }
                    }
                    if (!tm.isBefore(LocalTime.of(15, 10))) {
                        exitPx = bj.close() * (dir > 0 ? (1.0 - slip) : (1.0 + slip));
                        why = "EOD";
                        break;
                    }
                }
                double charges = MoverMath.misOrderCost(dir > 0, entry, qty)
                        + MoverMath.misOrderCost(dir < 0, exitPx, qty);
                double net = (exitPx - entry) * qty * dir - charges;
                trades.add(new Trade(d, c.symbol(), dir, qty, MoverMath.round(entry), MoverMath.round(exitPx),
                        why, MoverMath.round(charges), MoverMath.round(net), sc.score()));
            }
        }
        return trades;
    }

    // ------------------------------------------------------------------ Positional Swing OOS Lab

    public record SwingBar(LocalDate day, double open, double high, double low, double close, long volume, double delivPct) {}
    public record SwingSignal(double score, String symbol, List<SwingBar> bars, int idx, double atr14) {}

    public static Map<String, Object> runSwingFromDb(JdbcTemplate jdbc, Map<LocalDate, Bar> niftyDaily, Map<LocalDate, Bar> vixDaily) {
        List<String> syms = jdbc.queryForList(
                "SELECT symbol FROM ("
                        + "SELECT symbol, count(*) AS cnt, avg(close_price * total_qty)/1e7 AS cr "
                        + "FROM nse_delivery_data WHERE trade_date >= '2025-01-01' AND close_price > 20 "
                        + "AND symbol NOT LIKE '%BEES' AND symbol NOT LIKE '%ETF' AND symbol NOT LIKE 'LIQUID%' AND symbol NOT LIKE 'GILT%' "
                        + "GROUP BY symbol HAVING count(*) >= 470 AND avg(close_price * total_qty)/1e7 >= 50.0 "
                        + "ORDER BY cr DESC LIMIT 180) t", String.class);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("activeVariant", ACTIVE_SWING_VARIANT);
        out.put("symbolsLoaded", syms.size());
        if (syms.isEmpty() || niftyDaily.isEmpty()) {
            out.put("variants", Map.of());
            out.put("passed", List.of());
            out.put("activePassed", false);
            return out;
        }

        Map<String, List<SwingBar>> stockBars = new HashMap<>();
        TreeSet<LocalDate> dateSet = new TreeSet<>();
        jdbc.query("SELECT symbol, trade_date, open_price::float8 AS op, high_price::float8 AS hi, "
                        + "low_price::float8 AS lo, close_price::float8 AS cl, total_qty::bigint AS v, "
                        + "COALESCE(deliv_pct, 0)::float8 AS dp "
                        + "FROM nse_delivery_data WHERE symbol = ANY(?) AND trade_date >= '2025-01-01' "
                        + "ORDER BY trade_date, symbol",
                ps -> ps.setArray(1, ps.getConnection().createArrayOf("varchar", syms.toArray())),
                rs -> {
                    LocalDate d = rs.getDate("trade_date").toLocalDate();
                    dateSet.add(d);
                    stockBars.computeIfAbsent(rs.getString("symbol"), k -> new ArrayList<>())
                            .add(new SwingBar(d, rs.getDouble("op"), rs.getDouble("hi"), rs.getDouble("lo"),
                                    rs.getDouble("cl"), rs.getLong("v"), rs.getDouble("dp")));
                });
        List<LocalDate> allDates = new ArrayList<>(dateSet);
        out.put("daysLoaded", allDates.size());

        List<String> passed = new ArrayList<>();
        Map<String, Object> variantRows = new LinkedHashMap<>();
        for (Map.Entry<String, SwingRules> e : swingVariants().entrySet()) {
            List<Trade> all = simulateSwing(allDates, stockBars, niftyDaily, vixDaily, e.getValue());
            List<Trade> des = new ArrayList<>(), chk = new ArrayList<>();
            for (Trade t : all) (t.day().isBefore(SPLIT_DATE) ? des : chk).add(t);
            Map<String, Object> ds = brief(des);
            Map<String, Object> cs = brief(chk);
            boolean ok = des.size() >= MIN_DESIGN_TRADES && chk.size() >= MIN_CHECK_TRADES
                    && ((Number) ds.get("net")).doubleValue() > 0
                    && ((Number) cs.get("net")).doubleValue() > 0;
            if (ok) passed.add(e.getKey());
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("design", ds);
            row.put("check", cs);
            row.put("all", brief(all));
            row.put("pass", ok);
            row.put("rules", e.getValue().describe());
            if (e.getKey().equals(ACTIVE_SWING_VARIANT)) {
                List<Trade> recent = all.subList(Math.max(0, all.size() - 40), all.size());
                List<Trade> rev = new ArrayList<>(recent);
                Collections.reverse(rev);
                row.put("recentTrades", rev);
                row.put("eqCurve", equityCurve(all));
                row.put("bySymbol", symbolStats(all));
            }
            variantRows.put(e.getKey(), row);
        }
        out.put("variants", variantRows);
        out.put("passed", passed);
        out.put("activePassed", passed.contains(ACTIVE_SWING_VARIANT));
        return out;
    }

    public static List<Trade> simulateSwing(List<LocalDate> allDates, Map<String, List<SwingBar>> stockBars,
                                            Map<LocalDate, Bar> niftyDaily, Map<LocalDate, Bar> vixDaily, SwingRules r) {
        // Compute NIFTY EMA50 & EMA200 regime per day
        Map<LocalDate, Boolean> niftyBull = new HashMap<>();
        Map<LocalDate, Boolean> niftyBull200 = new HashMap<>();
        double nEma50 = 0, nEma200 = 0;
        boolean init = false;
        for (Map.Entry<LocalDate, Bar> ne : niftyDaily.entrySet()) {
            double c = ne.getValue().close();
            nEma50 = init ? (c * (2.0 / 51.0) + nEma50 * (1.0 - 2.0 / 51.0)) : c;
            nEma200 = init ? (c * (2.0 / 201.0) + nEma200 * (1.0 - 2.0 / 201.0)) : c;
            init = true;
            niftyBull.put(ne.getKey(), c > nEma50);
            niftyBull200.put(ne.getKey(), c > nEma50 && c > nEma200);
        }

        // Collect signals indexed by signal date
        Map<LocalDate, List<SwingSignal>> signalsByDate = new HashMap<>();
        for (Map.Entry<String, List<SwingBar>> entry : stockBars.entrySet()) {
            String sym = entry.getKey();
            List<SwingBar> bars = entry.getValue();
            if (bars.size() < 75) continue;
            double ema20 = bars.get(0).close(), ema50 = ema20;
            for (int i = 1; i < bars.size(); i++) {
                SwingBar b = bars.get(i);
                ema20 = b.close() * (2.0 / 21.0) + ema20 * (1.0 - 2.0 / 21.0);
                ema50 = b.close() * (2.0 / 51.0) + ema50 * (1.0 - 2.0 / 51.0);
                if (i < 65 || i + 1 >= bars.size()) continue;
                double trSum = 0;
                for (int j = i - 13; j <= i; j++) {
                    SwingBar bj = bars.get(j);
                    double pc = bars.get(j - 1).close();
                    trSum += Math.max(bj.high() - bj.low(), Math.max(Math.abs(bj.high() - pc), Math.abs(bj.low() - pc)));
                }
                double atr14 = trSum / 14.0;
                if (atr14 <= 0 || b.close() <= 0 || ema20 <= ema50) continue;

                double prev20Hi = Double.NEGATIVE_INFINITY;
                List<Double> dHist = new ArrayList<>(20);
                for (int j = i - 20; j < i; j++) {
                    prev20Hi = Math.max(prev20Hi, bars.get(j).high());
                    if (bars.get(j).delivPct() > 0) dHist.add(bars.get(j).delivPct());
                }
                double medDp = dHist.size() >= 10 ? MoverMath.median(dHist) : 0;
                double delivRatio = (b.delivPct() > 0 && medDp > 0) ? (b.delivPct() / medDp) : 1.0;

                LocalDate d20 = bars.get(i - 20).day();
                Bar nNow = niftyDaily.get(b.day());
                Bar nOld = niftyDaily.get(d20);
                double rs20 = (nNow != null && nOld != null && nOld.close() > 0 && bars.get(i - 20).close() > 0)
                        ? ((b.close() - bars.get(i - 20).close()) / bars.get(i - 20).close()
                        - (nNow.close() - nOld.close()) / nOld.close()) * 100.0
                        : 0.0;

                double extAtr = (b.close() - ema20) / atr14;
                if (b.close() > prev20Hi && extAtr <= r.maxEma20ExtAtr()
                        && rs20 >= r.minRs20Pct() && delivRatio >= r.minDelivRatio()) {
                    double sc = delivRatio * 30.0 + rs20 * 2.0;
                    signalsByDate.computeIfAbsent(b.day(), k -> new ArrayList<>())
                            .add(new SwingSignal(sc, sym, bars, i, atr14));
                }
            }
        }

        // Simulate portfolio holdings cleanly across allDates
        List<OpenSwing> active = new ArrayList<>();
        List<Trade> trades = new ArrayList<>();
        double slip = r.slippageBps() / 10_000.0;
        for (int di = 1; di < allDates.size(); di++) {
            LocalDate d = allDates.get(di);
            List<OpenSwing> still = new ArrayList<>();
            for (OpenSwing pos : active) {
                while (pos.barIdx < pos.bars.size() && pos.bars.get(pos.barIdx).day().isBefore(d)) pos.barIdx++;
                if (pos.barIdx >= pos.bars.size() || pos.bars.get(pos.barIdx).day().isAfter(d)) {
                    still.add(pos);
                    continue;
                }
                SwingBar sb = pos.bars.get(pos.barIdx);
                Double exitPx = null;
                String why = null;
                if (sb.low() <= pos.sl) {
                    exitPx = Math.min(sb.open(), pos.sl) * (1.0 - slip);
                    why = "STOP";
                } else if (pos.barIdx >= pos.maxIdx) {
                    exitPx = sb.close() * (1.0 - slip);
                    why = "TIME";
                } else {
                    pos.hw = Math.max(pos.hw, sb.high());
                    pos.sl = Math.max(pos.sl, pos.hw - r.atrStopMult() * r.trailMult() * pos.atr14);
                    pos.barIdx++;
                    still.add(pos);
                }
                if (exitPx != null) {
                    double ch = MoverMath.cncOrderCost(true, pos.entry, pos.qty)
                            + MoverMath.cncOrderCost(false, exitPx, pos.qty);
                    double net = (exitPx - pos.entry) * pos.qty - ch;
                    trades.add(new Trade(pos.entryDay, "NSE:" + pos.sym, 1, pos.qty,
                            MoverMath.round(pos.entry), MoverMath.round(exitPx), why,
                            MoverMath.round(ch), MoverMath.round(net), pos.score, d));
                }
            }
            active = still;

            LocalDate prevD = allDates.get(di - 1);
            Bar vb = vixDaily.get(prevD);
            double vix = vb != null ? vb.close() : 15.0;
            if (vix > r.maxVix()) continue;
            if (r.niftyBullOnly() && !Boolean.TRUE.equals(niftyBull.get(prevD))) continue;
            if (r.niftyBull200Only() && !Boolean.TRUE.equals(niftyBull200.get(prevD))) continue;

            List<SwingSignal> cands = signalsByDate.getOrDefault(prevD, List.of());
            if (cands.isEmpty()) continue;
            List<SwingSignal> sorted = new ArrayList<>(cands);
            sorted.sort((a, b) -> Double.compare(b.score(), a.score()));
            for (SwingSignal s : sorted) {
                if (active.size() >= r.maxPositions()) break;
                boolean already = active.stream().anyMatch(p -> p.sym.equals(s.symbol()));
                if (already) continue;
                int ni = s.idx() + 1;
                SwingBar nextBar = s.bars().get(ni);
                if (!nextBar.day().equals(d)) continue;
                if (nextBar.open() <= 0 || nextBar.open() > s.bars().get(s.idx()).close() * 1.04) continue;
                double ep = nextBar.open() * (1.0 + slip);
                int qty = Math.max(1, (int) (r.notional() / ep));
                double sl = ep - r.atrStopMult() * s.atr14();
                if (nextBar.low() <= sl) {
                    double ex = sl * (1.0 - slip);
                    double ch = MoverMath.cncOrderCost(true, ep, qty) + MoverMath.cncOrderCost(false, ex, qty);
                    trades.add(new Trade(d, "NSE:" + s.symbol(), 1, qty, MoverMath.round(ep),
                            MoverMath.round(ex), "STOP", MoverMath.round(ch),
                            MoverMath.round((ex - ep) * qty - ch), s.score(), d));
                } else {
                    active.add(new OpenSwing(s.symbol(), s.bars(), ni + 1, d, ep, qty, sl,
                            nextBar.high(), s.atr14(), ni + r.holdDays(), s.score()));
                }
            }
        }
        return trades;
    }

    private static final class OpenSwing {
        final String sym;
        final List<SwingBar> bars;
        int barIdx;
        final LocalDate entryDay;
        final double entry;
        final int qty;
        double sl;
        double hw;
        final double atr14;
        final int maxIdx;
        final double score;

        OpenSwing(String sym, List<SwingBar> bars, int barIdx, LocalDate entryDay, double entry, int qty,
                  double sl, double hw, double atr14, int maxIdx, double score) {
            this.sym = sym; this.bars = bars; this.barIdx = barIdx; this.entryDay = entryDay;
            this.entry = entry; this.qty = qty; this.sl = sl; this.hw = hw;
            this.atr14 = atr14; this.maxIdx = maxIdx; this.score = score;
        }
    }

    private record ScoredCand(double score, int dir, DayCandidate cand) {}

    public static Map<String, Object> brief(List<Trade> trades) {
        Map<String, Object> m = new LinkedHashMap<>();
        double net = 0, gw = 0, gl = 0, eq = 0, peak = 0, dd = 0, charges = 0;
        int wins = 0;
        Map<String, Integer> exits = new TreeMap<>();
        Map<LocalDate, Double> byDay = new TreeMap<>();
        for (Trade t : trades) {
            net += t.net();
            charges += t.charges();
            if (t.net() > 0) { wins++; gw += t.net(); } else gl -= t.net();
            eq += t.net();
            peak = Math.max(peak, eq);
            dd = Math.max(dd, peak - eq);
            exits.merge(t.exitReason(), 1, Integer::sum);
            byDay.merge(t.day(), t.net(), Double::sum);
        }
        double worst = byDay.values().stream().min(Double::compare).orElse(0.0);
        m.put("trades", trades.size());
        m.put("wins", wins);
        m.put("winRatePct", trades.isEmpty() ? null : Math.round(1000.0 * wins / trades.size()) / 10.0);
        m.put("net", Math.round(net));
        m.put("charges", Math.round(charges));
        m.put("profitFactor", gl > 0 ? Math.round(100.0 * gw / gl) / 100.0 : (gw > 0 ? 99.0 : 0.0));
        m.put("maxDrawdown", Math.round(dd));
        m.put("worstDay", Math.round(Math.min(0, worst)));
        m.put("exits", exits);
        return m;
    }

    static List<Map<String, Object>> equityCurve(List<Trade> trades) {
        List<Map<String, Object>> pts = new ArrayList<>(trades.size());
        double eq = 0;
        for (Trade t : trades) {
            eq += t.net();
            pts.add(Map.of("day", t.day().toString(), "eq", Math.round(eq), "net", Math.round(t.net()),
                    "symbol", t.symbol().replace("NSE:", ""), "oos", !t.day().isBefore(SPLIT_DATE)));
        }
        return pts;
    }

    static Map<String, Map<String, Object>> symbolStats(List<Trade> trades) {
        Map<String, int[]> cnt = new HashMap<>();
        Map<String, Double> net = new HashMap<>();
        for (Trade t : trades) {
            int[] c = cnt.computeIfAbsent(t.symbol(), k -> new int[2]);
            c[0]++;
            if (t.net() > 0) c[1]++;
            net.merge(t.symbol(), t.net(), Double::sum);
        }
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        for (Map.Entry<String, int[]> e : cnt.entrySet()) {
            int[] c = e.getValue();
            out.put(e.getKey(), Map.of("trades", c[0], "wins", c[1],
                    "winPct", Math.round(100.0 * c[1] / c[0]),
                    "net", Math.round(net.getOrDefault(e.getKey(), 0.0))));
        }
        return out;
    }
}
