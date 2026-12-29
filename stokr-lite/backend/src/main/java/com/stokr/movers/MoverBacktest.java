package com.stokr.movers;

import com.stokr.core.model.Bar;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Date;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Pure out-of-sample backtest & variant lab for the Morning Movers scanner across liquid NSE F&O stocks.
 * Splits stored 5-minute + daily + NSE delivery data into Design (before 2026-01-01) and Check (>= 2026-01-01)
 * periods with 5 bps slippage per leg and exact NSE Equity MIS charges.
 */
public final class MoverBacktest {

    private MoverBacktest() {}

    public static final LocalDate SPLIT_DATE = LocalDate.of(2026, 1, 1);
    public static final int MIN_DESIGN_TRADES = 20;
    public static final int MIN_CHECK_TRADES = 20;
    public static final String ACTIVE_VARIANT = "D2_DELIV_BOTH";

    public record Rules(
            String sideFilter,      // BOTH / LONG / SHORT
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
            int maxPositions,
            double notional,
            double slippageBps,
            double maxVix
    ) {
        public Map<String, Object> describe() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("sides", sideFilter);
            m.put("gapSigma", minGapSigma + " to " + maxGapSigma + " ATR");
            m.put("excessGap", ">= " + minExcessGapPct + "% (beta-adjusted vs NIFTY)");
            m.put("rvol5m", ">= " + minRvol + "x vs trailing 20d 09:15 bar");
            m.put("deliveryRatio", minDelivRatio > 0 ? ">= " + minDelivRatio + "x 20d median" : "off (comparison)");
            m.put("rangeCompression", maxCompression < 50 ? "<= " + maxCompression + " ATR prior day" : "off");
            m.put("closeStrength", ">= " + minCloseAligned + " aligned inside 09:15 5m bar");
            m.put("stop", atrStopMult + "x ATR14 (clamped 0.50%-2.50%), BE at +" + trailBeR + "R");
            m.put("target", targetR + "R or 5m close crosses VWAP after 09:45, flat 15:10");
            m.put("sizing", "Rs " + (int) notional + "/trade, max " + maxPositions + " stocks/day, VIX <= " + (int) maxVix);
            m.put("costs", "Exact MIS charges + " + slippageBps + " bps slippage each way");
            return m;
        }
    }

    /** Pre-registered rule variants — fixed identically across Design and Check with zero per-period tuning. */
    public static Map<String, Rules> variants() {
        Map<String, Rules> m = new LinkedHashMap<>();
        m.put("D2_DELIV_BOTH", new Rules("BOTH", 0.30, 1.60, 1.6, 0.5, 1.20, 1.05, 0.60, 0.65, 2.5, 1.0, true, 3, 100_000, 5.0, 22.0));
        m.put("D1_DELIV_LONG", new Rules("LONG", 0.30, 1.60, 1.6, 0.5, 1.20, 1.05, 0.60, 0.65, 2.5, 1.0, true, 3, 100_000, 5.0, 22.0));
        m.put("D3_DELIV_WIDE", new Rules("BOTH", 0.30, 1.60, 1.6, 0.5, 1.15, 1.15, 0.60, 0.65, 2.5, 1.0, true, 3, 100_000, 5.0, 22.0));
        m.put("D7_DELIV_NOCOMP", new Rules("LONG", 0.35, 1.60, 1.8, 0.5, 1.20, 99.0, 0.60, 0.65, 2.5, 1.0, true, 3, 100_000, 5.0, 22.0));
        m.put("BASE_NO_DELIV", new Rules("BOTH", 0.40, 1.60, 2.2, 0.8, 0.00, 99.0, 0.65, 0.65, 2.5, 1.0, true, 3, 100_000, 5.0, 22.0));
        return m;
    }

    public static Rules activeRules() {
        return variants().get(ACTIVE_VARIANT);
    }

    public record DayCandidate(
            String symbol, List<Bar> bars5m, double prevClose, double atr14, double beta,
            double gapSigma, double excessGapPct, double rvol5m, double delivRatio,
            double compression, double closeStrength, double vix
    ) {}

    public record Trade(LocalDate day, String symbol, int side, int qty, double entry, double exit,
                        String exitReason, double charges, double net, double score) {}

    /** Loads all stored data from Postgres in bulk SQL queries and executes every variant cleanly. */
    public static Map<String, Object> runFromDb(JdbcTemplate jdbc) {
        List<String> symbols = jdbc.queryForList(
                "SELECT DISTINCT symbol FROM market_bars WHERE timeframe = '5minute' AND symbol LIKE 'NSE:%' ORDER BY symbol",
                String.class);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("split", SPLIT_DATE.toString());
        out.put("activeVariant", ACTIVE_VARIANT);
        out.put("passRule", "net > 0 after MIS charges + 10 bps RT slippage in BOTH Design (2025) & Check (2026), with >= "
                + MIN_DESIGN_TRADES + " / " + MIN_CHECK_TRADES + " trades");
        if (symbols.isEmpty()) {
            out.put("variants", Map.of());
            out.put("passed", List.of());
            out.put("activePassed", false);
            out.put("daysLoaded", 0);
            out.put("symbolsLoaded", 0);
            return out;
        }

        // Daily bars since 2024-11-01
        Map<String, TreeMap<LocalDate, Bar>> daily = new HashMap<>();
        jdbc.query("SELECT symbol, ts, open, high, low, close, volume FROM market_bars "
                        + "WHERE timeframe = 'day' AND (symbol LIKE 'NSE:%' OR symbol IN ('NIFTY_50', 'INDIA_VIX')) "
                        + "AND ts >= '2024-11-01' ORDER BY ts",
                rs -> {
                    String sym = rs.getString("symbol");
                    LocalDateTime ts = rs.getTimestamp("ts").toLocalDateTime();
                    daily.computeIfAbsent(sym, k -> new TreeMap<>())
                            .put(ts.toLocalDate(), new Bar(ts, rs.getDouble("open"), rs.getDouble("high"),
                                    rs.getDouble("low"), rs.getDouble("close"), rs.getLong("volume")));
                });

        // NIFTY 09:15..09:20 open & close per day
        Map<LocalDate, double[]> nifty5m = new HashMap<>();
        jdbc.query("SELECT ts::date AS d, (array_agg(open ORDER BY ts))[1] AS op, "
                        + "(array_agg(close ORDER BY ts DESC))[1] AS cl "
                        + "FROM market_bars WHERE symbol = 'NIFTY_50' AND timeframe = 'minute' AND ts >= '2025-01-01' "
                        + "AND ts::time >= '09:15:00' AND ts::time < '09:20:00' GROUP BY ts::date",
                rs -> {
                    nifty5m.put(rs.getDate("d").toLocalDate(), new double[]{rs.getDouble("op"), rs.getDouble("cl")});
                });

        // Delivery pct by NSE:SYM -> day
        Map<String, Map<LocalDate, Double>> deliv = new HashMap<>();
        jdbc.query("SELECT symbol, trade_date, COALESCE(deliv_pct, 0)::float8 AS dp "
                        + "FROM nse_delivery_data WHERE trade_date >= '2024-11-01'",
                rs -> {
                    deliv.computeIfAbsent("NSE:" + rs.getString("symbol"), k -> new HashMap<>())
                            .put(rs.getDate("trade_date").toLocalDate(), rs.getDouble("dp"));
                });

        // 5minute bars grouped by day -> symbol
        TreeMap<LocalDate, Map<String, List<Bar>>> barsByDay = new TreeMap<>();
        jdbc.query("SELECT symbol, ts, open, high, low, close, volume FROM market_bars "
                        + "WHERE timeframe = '5minute' AND symbol LIKE 'NSE:%' AND ts >= '2025-01-01' "
                        + "ORDER BY market_bars.ts, symbol",
                rs -> {
                    LocalDateTime ts = rs.getTimestamp("ts").toLocalDateTime();
                    barsByDay.computeIfAbsent(ts.toLocalDate(), k -> new HashMap<>())
                            .computeIfAbsent(rs.getString("symbol"), k -> new ArrayList<>())
                            .add(new Bar(ts, rs.getDouble("open"), rs.getDouble("high"),
                                    rs.getDouble("low"), rs.getDouble("close"), rs.getLong("volume")));
                });

        TreeMap<LocalDate, List<DayCandidate>> dataset = buildCandidates(symbols, daily, nifty5m, deliv, barsByDay);
        out.put("daysLoaded", dataset.size());
        out.put("symbolsLoaded", symbols.size());
        if (!dataset.isEmpty()) {
            out.put("fromDate", dataset.firstKey().toString());
            out.put("toDate", dataset.lastKey().toString());
        }
        out.putAll(runVariants(dataset));
        return out;
    }

    static TreeMap<LocalDate, List<DayCandidate>> buildCandidates(
            List<String> symbols,
            Map<String, TreeMap<LocalDate, Bar>> daily,
            Map<LocalDate, double[]> nifty5m,
            Map<String, Map<LocalDate, Double>> deliv,
            TreeMap<LocalDate, Map<String, List<Bar>>> barsByDay
    ) {
        TreeMap<LocalDate, List<DayCandidate>> out = new TreeMap<>();
        Map<String, List<Long>> rolling5mVol = new HashMap<>();
        TreeMap<LocalDate, Bar> niftyDaily = daily.getOrDefault("NIFTY_50", new TreeMap<>());
        TreeMap<LocalDate, Bar> vixDaily = daily.getOrDefault("INDIA_VIX", new TreeMap<>());

        for (Map.Entry<LocalDate, Map<String, List<Bar>>> dayEntry : barsByDay.entrySet()) {
            LocalDate d = dayEntry.getKey();
            Bar vixBar = vixDaily.get(d);
            double vix = vixBar != null ? vixBar.open() : 15.0;
            Map.Entry<LocalDate, Bar> niftyPrevEntry = niftyDaily.lowerEntry(d);
            double niftyPrev = niftyPrevEntry != null ? niftyPrevEntry.getValue().close() : 0;
            double[] n5 = nifty5m.get(d);
            double nifty0920 = n5 != null ? n5[1] : 0;

            List<DayCandidate> cands = new ArrayList<>();
            for (String sym : symbols) {
                List<Bar> sb = dayEntry.getValue().get(sym);
                if (sb == null || sb.size() < 20) continue;
                Bar b0 = sb.get(0);
                if (!b0.time().toLocalTime().equals(LocalTime.of(9, 15))) continue;

                List<Long> histVols = rolling5mVol.computeIfAbsent(sym, k -> new ArrayList<>());
                double medVol = histVols.size() >= 10
                        ? MoverMath.medianLong(histVols.subList(Math.max(0, histVols.size() - 20), histVols.size()))
                        : 0;
                histVols.add(b0.volume());
                if (medVol <= 0) continue;

                TreeMap<LocalDate, Bar> sdMap = daily.get(sym);
                if (sdMap == null) continue;
                List<Bar> prevDaily = new ArrayList<>(sdMap.headMap(d, false).values());
                if (prevDaily.size() < 21) continue;
                Bar prevBar = prevDaily.get(prevDaily.size() - 1);
                if (prevBar.close() <= 0) continue;

                double atr14 = MoverMath.atr(prevDaily, 14);
                if (Double.isNaN(atr14) || atr14 <= 0) continue;

                List<Bar> idxPrev = new ArrayList<>(niftyDaily.headMap(d, false).values());
                double beta = MoverMath.beta(prevDaily, idxPrev, 30);

                // Delivery ratio (prior day deliv % vs 20d trailing median before prior day)
                Map<LocalDate, Double> dMap = deliv.getOrDefault(sym, Map.of());
                LocalDate prevDate = prevBar.time().toLocalDate();
                double prevDeliv = dMap.getOrDefault(prevDate, 0.0);
                List<Double> dHist = new ArrayList<>();
                for (int i = Math.max(0, prevDaily.size() - 21); i < prevDaily.size() - 1; i++) {
                    double dp = dMap.getOrDefault(prevDaily.get(i).time().toLocalDate(), 0.0);
                    if (dp > 0) dHist.add(dp);
                }
                double delivMed = dHist.size() >= 10 ? MoverMath.median(dHist) : 0;
                double delivRatio = (prevDeliv > 0 && delivMed > 0) ? (prevDeliv / delivMed) : 1.0;
                double compression = (prevBar.high() - prevBar.low()) / atr14;

                double gapSigma = MoverMath.gapSigma(b0.close(), prevBar.close(), atr14);
                double rvol = b0.volume() / medVol;
                double cs = MoverMath.closeStrength(b0);
                double excessGap = (niftyPrev > 0 && nifty0920 > 0)
                        ? MoverMath.excessGapPct(b0.close(), prevBar.close(), beta, nifty0920, niftyPrev)
                        : ((b0.close() - prevBar.close()) / prevBar.close() * 100.0);

                cands.add(new DayCandidate(sym, sb, prevBar.close(), atr14, beta,
                        gapSigma, excessGap, rvol, delivRatio, compression, cs, vix));
            }
            out.put(d, cands);
        }
        return out;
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
                double rawEntry = sb.get(1).open();
                double entry = rawEntry * (dir > 0 ? (1.0 + slip) : (1.0 - slip));
                int qty = Math.max(1, (int) (r.notional() / entry));
                double risk = Math.max(0.005 * entry, Math.min(0.025 * entry, r.atrStopMult() * c.atr14()));
                double stop = dir > 0 ? entry - risk : entry + risk;
                double target = dir > 0 ? entry + r.targetR() * risk : entry - r.targetR() * risk;

                Bar b0 = sb.get(0);
                double pv = ((b0.high() + b0.low() + b0.close()) / 3.0) * b0.volume();
                double vol = b0.volume();
                double exitPx = sb.get(sb.size() - 1).close() * (dir > 0 ? (1.0 - slip) : (1.0 + slip));
                String why = "EOD";
                boolean beDone = false;

                for (int j = 1; j < sb.size(); j++) {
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
}
