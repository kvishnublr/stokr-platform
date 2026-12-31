package com.stokr.movers;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stokr.marketdata.MarketCalendar;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Monthly NIFTY F&O Scanner & 2022-2026 Real-Data Backtest (`fo_bhavcopy`, READ-ONLY / PAPER-ONLY).
 * <ul>
 *   <li><b>M4 Monthly Bull Put Spread (-3% / -6%):</b> Active when `NIFTY > EMA50` &amp; DTE 20-35.</li>
 *   <li><b>M2 Monthly Iron Condor (±3% / ±6%):</b> Active when `12 <= VIX <= 22` &amp; DTE 20-35.</li>
 *   <li><b>M1 Wide Monthly Iron Condor (±4% / ±7%):</b> All-weather wide reference.</li>
 *   <li><b>W1 Weekly IC (±2% / ±4%):</b> Shown purely as empirical proof of why weekly hold-to-expiry loses.</li>
 * </ul>
 */
@Slf4j
@Service
public class MonthlyFnoService {

    static final int LOT_SIZE = 65;
    static final double COST_2LEG = 180.0;
    static final double COST_4LEG = 340.0;
    static final String PAPER_BOOK_NAME = "fno_monthly_M4";

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper = new ObjectMapper();
    private volatile Map<String, Object> cache;
    private volatile long cachedAt = 0;

    public MonthlyFnoService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public synchronized Map<String, Object> report(boolean force) {
        if (!force && cache != null && System.currentTimeMillis() - cachedAt < 30 * 60_000L) {
            return cache;
        }
        Map<String, Object> out = compute();
        cache = out;
        cachedAt = System.currentTimeMillis();
        log.info("Monthly F&O report ready: expiry={}, dte={}, nifty={}, vix={}",
                out.get("targetExpiry"), out.get("targetDte"), out.get("nifty"), out.get("vix"));
        return out;
    }

    private record OptQuote(double strike, double close) {}

    Map<String, Object> compute() {
        Map<String, Object> out = new LinkedHashMap<>();

        // 1. Load NIFTY_50 and INDIA_VIX daily
        TreeMap<LocalDate, Double> spotMap = new TreeMap<>();
        TreeMap<LocalDate, Double> vixMap = new TreeMap<>();
        jdbc.query("SELECT symbol, ts::date AS d, close::float8 AS c FROM market_bars "
                        + "WHERE timeframe = 'day' AND symbol IN ('NIFTY_50', 'INDIA_VIX') ORDER BY ts",
                rs -> {
                    LocalDate d = rs.getDate("d").toLocalDate();
                    double c = rs.getDouble("c");
                    if ("NIFTY_50".equals(rs.getString("symbol"))) spotMap.put(d, c);
                    else vixMap.put(d, c);
                });

        if (spotMap.isEmpty()) {
            out.put("error", "No NIFTY_50 daily data available");
            return out;
        }

        // Compute EMA50 & EMA200
        Map<LocalDate, Boolean> bull50 = new HashMap<>();
        Map<LocalDate, Boolean> bull200 = new HashMap<>();
        double e50 = 0, e200 = 0;
        boolean init = false;
        double lastNifty = 0;
        LocalDate spotDate = spotMap.lastKey();
        for (Map.Entry<LocalDate, Double> e : spotMap.entrySet()) {
            double c = e.getValue();
            e50 = init ? c * (2.0 / 51.0) + e50 * (49.0 / 51.0) : c;
            e200 = init ? c * (2.0 / 201.0) + e200 * (199.0 / 201.0) : c;
            init = true;
            bull50.put(e.getKey(), c > e50);
            bull200.put(e.getKey(), c > e200);
            lastNifty = c;
        }
        double lastVix = vixMap.isEmpty() ? 15.0 : vixMap.lastEntry().getValue();
        boolean isBull50 = Boolean.TRUE.equals(bull50.get(spotDate));
        boolean isBull200 = Boolean.TRUE.equals(bull200.get(spotDate));
        boolean vixOk = lastVix >= 12.0 && lastVix <= 22.0;

        // 2. Load fo_bhavcopy NIFTY options (2022-01 -> latest, DTE 0..38)
        Map<String, List<OptQuote>> chain = new HashMap<>();
        TreeSet<LocalDate> allExps = new TreeSet<>();
        TreeSet<LocalDate> quoteDates = new TreeSet<>();
        jdbc.query("SELECT trade_date, expiry, strike::float8 AS k, option_type, close::float8 AS c "
                        + "FROM fo_bhavcopy WHERE symbol = 'NIFTY' AND trade_date >= '2022-01-01' "
                        + "AND option_type IN ('CE', 'PE') AND close > 0.5 "
                        + "AND (expiry - trade_date) BETWEEN 0 AND 45",
                rs -> {
                    LocalDate td = rs.getDate("trade_date").toLocalDate();
                    LocalDate ex = rs.getDate("expiry").toLocalDate();
                    String ot = rs.getString("option_type");
                    allExps.add(ex);
                    quoteDates.add(td);
                    String key = key(td, ex, ot);
                    chain.computeIfAbsent(key, x -> new ArrayList<>())
                            .add(new OptQuote(rs.getDouble("k"), rs.getDouble("c")));
                });

        LocalDate latestQuoteDate = quoteDates.isEmpty() ? spotDate : quoteDates.last();
        LocalDate today = LocalDate.now(MarketCalendar.IST);

        // Identify monthly expiry = last expiry in each (year, month)
        Map<String, LocalDate> monthlyByYm = new TreeMap<>();
        for (LocalDate ex : allExps) {
            monthlyByYm.put(String.format("%04d-%02d", ex.getYear(), ex.getMonthValue()), ex);
        }
        List<LocalDate> monthlyExps = new ArrayList<>(monthlyByYm.values());

        // Select next upcoming live monthly expiry (prefer 18..42 DTE, else first future monthly)
        LocalDate targetExp = pickTargetMonthlyExpiry(monthlyExps, latestQuoteDate);
        long targetDte = targetExp != null ? ChronoUnit.DAYS.between(today, targetExp) : -1;
        boolean dteWindow = targetDte >= 20 && targetDte <= 36;

        // 3. Build LIVE actionable strike cards for targetExp
        List<Map<String, Object>> liveCards = new ArrayList<>();
        if (targetExp != null) {
            liveCards.add(buildBpsCard("M4", "Monthly Bull Put Spread (−3% / −6%)",
                    latestQuoteDate, targetExp, targetDte, lastNifty, 0.03, 0.06,
                    isBull50 && dteWindow,
                    isBull50 ? (dteWindow ? "NIFTY > EMA50 & DTE window open" : "NIFTY > EMA50 · wait for 20-36 DTE") : "NIFTY <= EMA50 (regime block)",
                    chain));
            liveCards.add(buildIcCard("M2", "Monthly Iron Condor (±3% / ±6%)",
                    latestQuoteDate, targetExp, targetDte, lastNifty, 0.03, 0.06,
                    vixOk && dteWindow,
                    vixOk ? (dteWindow ? "VIX 12-22 & DTE window open" : "VIX ok · wait for 20-36 DTE") : String.format("VIX %.1f outside [12, 22]", lastVix),
                    chain));
            liveCards.add(buildIcCard("M1", "Wide Monthly Iron Condor (±4% / ±7%)",
                    latestQuoteDate, targetExp, targetDte, lastNifty, 0.04, 0.07,
                    dteWindow,
                    dteWindow ? "All-weather wide wings · DTE window open" : "Wait for 20-36 DTE",
                    chain));
        }

        // 4. Real 2022-2026 backtest rows (using settled expiries only)
        List<LocalDate> pastExps = allExps.stream().filter(e -> !e.isAfter(spotDate) && e.getYear() >= 2022).toList();
        List<LocalDate> pastMonthly = monthlyExps.stream().filter(e -> !e.isAfter(spotDate) && e.getYear() >= 2022).toList();
        List<LocalDate> qDatesList = new ArrayList<>(quoteDates);

        BtRes m4Bt = backtest("M4", "M4. Monthly BPS (−3%/−6%, >EMA50)", pastMonthly, qDatesList, 24, 33, "BPS", 0.03, 0.06, "BULL50", spotMap, vixMap, bull50, chain);
        BtRes m2Bt = backtest("M2", "M2. Monthly IC (±3%/±6%, VIX 12-22)", pastMonthly, qDatesList, 24, 33, "IC", 0.03, 0.06, "VIX12_22", spotMap, vixMap, bull50, chain);
        BtRes m1Bt = backtest("M1", "M1. Wide Monthly IC (±4%/±7%, all)", pastMonthly, qDatesList, 24, 33, "IC", 0.04, 0.07, "ALL", spotMap, vixMap, bull50, chain);
        BtRes w1Bt = backtest("W1", "W1. Weekly IC (±2%/±4% — AVOID!)", pastExps, qDatesList, 5, 8, "IC", 0.02, 0.04, "ALL", spotMap, vixMap, bull50, chain);

        out.put("spotDate", spotDate.toString());
        out.put("quoteDate", latestQuoteDate.toString());
        out.put("lotSize", LOT_SIZE);
        out.put("nifty", round2(lastNifty));
        out.put("ema50", round2(e50));
        out.put("ema200", round2(e200));
        out.put("niftyBull50", isBull50);
        out.put("niftyBull200", isBull200);
        out.put("vix", round2(lastVix));
        out.put("vixOk", vixOk);
        out.put("targetExpiry", targetExp != null ? targetExp.toString() : null);
        out.put("targetDte", targetDte);
        out.put("dteWindow", dteWindow);
        out.put("liveCards", liveCards);
        out.put("backtest", List.of(m4Bt.summary, m2Bt.summary, m1Bt.summary, w1Bt.summary));
        out.put("yearly", mergeYearly(m4Bt.byYear, m2Bt.byYear, m1Bt.byYear, w1Bt.byYear));
        out.put("note", "All prices from real NSE fo_bhavcopy (1 lot = 65 qty, conservative RT cost ₹180 for 2-leg / ₹340 for 4-leg). Paper/Sandbox only — never auto-places live orders.");
        return out;
    }

    // ------------------------------------------------------------------ PAPER-ONLY M4 BOOK (stored in paper_books)

    @Scheduled(cron = "0 40 9 * * MON-FRI", zone = "Asia/Kolkata")
    public void scheduledPaperTick() {
        try {
            if (!MarketCalendar.isTradingDayToday()) return;
            settleExpiredIfDue();
            Map<String, Object> pb = loadPaperState();
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> open = (List<Map<String, Object>>) pb.getOrDefault("open", new ArrayList<>());
            if (open.isEmpty()) {
                Map<String, Object> rep = report(false);
                if (Boolean.TRUE.equals(rep.get("dteWindow")) && Boolean.TRUE.equals(rep.get("niftyBull50"))) {
                    enterM4Paper(1, false);
                }
            }
        } catch (Exception e) {
            log.warn("Monthly F&O paper tick warning: {}", e.getMessage());
        }
    }

    @SuppressWarnings("unchecked")
    public synchronized Map<String, Object> paperBook() {
        settleExpiredIfDue();
        Map<String, Object> st = loadPaperState();
        List<Map<String, Object>> open = (List<Map<String, Object>>) st.getOrDefault("open", List.of());
        List<Map<String, Object>> closed = (List<Map<String, Object>>) st.getOrDefault("closed", List.of());
        double realizedNet = ((Number) st.getOrDefault("realizedNet", 0.0)).doubleValue();
        double totalUnreal = 0.0;
        List<Map<String, Object>> marked = new ArrayList<>();
        for (Map<String, Object> pos : open) {
            Map<String, Object> copy = new LinkedHashMap<>(pos);
            markSpread(copy);
            totalUnreal += ((Number) copy.getOrDefault("unrealizedRs", 0.0)).doubleValue();
            marked.add(copy);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("open", marked);
        out.put("closed", closed);
        out.put("realizedNet", Math.round(realizedNet));
        out.put("unrealizedNet", Math.round(totalUnreal));
        out.put("totalNet", Math.round(realizedNet + totalUnreal));
        out.put("wins", closed.stream().filter(c -> ((Number) c.getOrDefault("netRs", 0)).doubleValue() > 0).count());
        out.put("mode", "PAPER_ONLY");
        return out;
    }

    @SuppressWarnings("unchecked")
    public synchronized Map<String, Object> enterM4Paper(int lots, boolean force) {
        int safeLots = Math.max(1, Math.min(5, lots));
        Map<String, Object> rep = report(false);
        List<Map<String, Object>> cards = (List<Map<String, Object>>) rep.getOrDefault("liveCards", List.of());
        Map<String, Object> m4 = cards.stream().filter(c -> "M4".equals(c.get("code"))).findFirst().orElse(null);
        if (m4 == null || m4.get("legs") == null) {
            return Map.of("ok", false, "error", "M4 monthly strikes unavailable in fo_bhavcopy");
        }
        if (!force && !Boolean.TRUE.equals(m4.get("ready"))) {
            return Map.of("ok", false, "error", String.valueOf(m4.getOrDefault("reason", "M4 entry conditions not met")));
        }
        String exp = String.valueOf(m4.get("expiry"));
        Map<String, Object> st = loadPaperState();
        List<Map<String, Object>> open = new ArrayList<>((List<Map<String, Object>>) st.getOrDefault("open", List.of()));
        boolean exists = open.stream().anyMatch(p -> exp.equals(String.valueOf(p.get("expiry"))));
        if (exists) {
            return Map.of("ok", false, "error", "M4 paper spread already OPEN for expiry " + exp, "paperBook", paperBook());
        }
        Map<String, Object> pos = new LinkedHashMap<>();
        pos.put("id", "M4-" + exp);
        pos.put("code", "M4");
        pos.put("title", m4.get("title"));
        pos.put("expiry", exp);
        pos.put("entryDate", String.valueOf(rep.get("quoteDate")));
        pos.put("lots", safeLots);
        pos.put("lotSize", LOT_SIZE);
        pos.put("legs", m4.get("legs"));
        pos.put("creditPts", m4.get("creditPts"));
        pos.put("maxProfitRs", ((Number) m4.get("maxProfitRs")).longValue() * safeLots);
        pos.put("maxLossRs", ((Number) m4.get("maxLossRs")).longValue() * safeLots);
        pos.put("estMarginRs", ((Number) m4.get("estMarginRs")).longValue() * safeLots);
        pos.put("breakevenLow", m4.get("breakevenLow"));
        pos.put("status", "OPEN");
        open.add(pos);
        st.put("open", open);
        savePaperState(st);
        log.info("Monthly F&O PAPER opened: M4 expiry={} lots={} credit={} pts", exp, safeLots, m4.get("creditPts"));
        return Map.of("ok", true, "opened", pos, "paperBook", paperBook());
    }

    @SuppressWarnings("unchecked")
    private void settleExpiredIfDue() {
        Map<String, Object> st = loadPaperState();
        List<Map<String, Object>> open = new ArrayList<>((List<Map<String, Object>>) st.getOrDefault("open", List.of()));
        if (open.isEmpty()) return;
        List<Map<String, Object>> closed = new ArrayList<>((List<Map<String, Object>>) st.getOrDefault("closed", List.of()));
        double realized = ((Number) st.getOrDefault("realizedNet", 0.0)).doubleValue();
        List<Map<String, Object>> keep = new ArrayList<>();
        boolean changed = false;
        for (Map<String, Object> pos : open) {
            LocalDate exp = LocalDate.parse(String.valueOf(pos.get("expiry")));
            Double sExp = jdbc.query(
                    "SELECT close::float8 FROM market_bars WHERE symbol='NIFTY_50' AND timeframe='day' AND ts::date = ? LIMIT 1",
                    rs -> rs.next() ? rs.getDouble(1) : null, java.sql.Date.valueOf(exp));
            if (sExp == null || LocalDate.now(MarketCalendar.IST).isBefore(exp)) {
                keep.add(pos);
                continue;
            }
            List<Map<String, Object>> legs = (List<Map<String, Object>>) pos.getOrDefault("legs", List.of());
            double cred = ((Number) pos.getOrDefault("creditPts", 0.0)).doubleValue();
            int lots = ((Number) pos.getOrDefault("lots", 1)).intValue();
            double shortK = 0, longK = 0;
            for (Map<String, Object> l : legs) {
                if ("SELL".equals(l.get("action"))) shortK = ((Number) l.get("strike")).doubleValue();
                else longK = ((Number) l.get("strike")).doubleValue();
            }
            double lossPts = intrinsic(sExp, shortK, "PE") - intrinsic(sExp, longK, "PE");
            double netRs = Math.round(((cred - lossPts) * LOT_SIZE - COST_2LEG) * lots);
            Map<String, Object> done = new LinkedHashMap<>(pos);
            done.put("status", "SETTLED");
            done.put("expirySpot", round2(sExp));
            done.put("netRs", netRs);
            closed.add(0, done);
            realized += netRs;
            changed = true;
            log.info("Monthly F&O PAPER settled: M4 expiry={} spot={} netRs={}", exp, sExp, netRs);
        }
        if (changed) {
            st.put("open", keep);
            st.put("closed", closed);
            st.put("realizedNet", realized);
            savePaperState(st);
        }
    }

    @SuppressWarnings("unchecked")
    private void markSpread(Map<String, Object> pos) {
        try {
            LocalDate exp = LocalDate.parse(String.valueOf(pos.get("expiry")));
            List<Map<String, Object>> legs = (List<Map<String, Object>>) pos.getOrDefault("legs", List.of());
            double cred = ((Number) pos.getOrDefault("creditPts", 0.0)).doubleValue();
            int lots = ((Number) pos.getOrDefault("lots", 1)).intValue();
            double debitNow = 0.0;
            String markDate = null;
            for (Map<String, Object> l : legs) {
                double k = ((Number) l.get("strike")).doubleValue();
                String ot = String.valueOf(l.get("type"));
                Map<String, Object> row = jdbc.query(
                        "SELECT trade_date, close::float8 AS c FROM fo_bhavcopy "
                                + "WHERE symbol='NIFTY' AND expiry=? AND strike=? AND option_type=? ORDER BY trade_date DESC LIMIT 1",
                        rs -> rs.next() ? Map.of("d", rs.getDate("trade_date").toString(), "c", rs.getDouble("c")) : null,
                        java.sql.Date.valueOf(exp), k, ot);
                if (row == null) return;
                double c = ((Number) row.get("c")).doubleValue();
                markDate = String.valueOf(row.get("d"));
                debitNow += "SELL".equals(l.get("action")) ? c : -c;
            }
            double unrl = Math.round(((cred - debitNow) * LOT_SIZE - COST_2LEG) * lots);
            pos.put("markDate", markDate);
            pos.put("markDebitPts", round2(Math.max(0.0, debitNow)));
            pos.put("unrealizedRs", unrl);
            pos.put("dteLeft", Math.max(0, ChronoUnit.DAYS.between(LocalDate.now(MarketCalendar.IST), exp)));
        } catch (Exception ignored) {}
    }

    private Map<String, Object> loadPaperState() {
        try {
            List<String> rows = jdbc.queryForList("SELECT book FROM paper_books WHERE name = ?", String.class, PAPER_BOOK_NAME);
            if (!rows.isEmpty() && rows.get(0) != null && !rows.get(0).isBlank()) {
                return new LinkedHashMap<>(mapper.readValue(rows.get(0), new TypeReference<Map<String, Object>>() {}));
            }
        } catch (Exception e) {
            log.debug("loadPaperState fno_monthly_M4: {}", e.getMessage());
        }
        Map<String, Object> empty = new LinkedHashMap<>();
        empty.put("open", new ArrayList<>());
        empty.put("closed", new ArrayList<>());
        empty.put("realizedNet", 0.0);
        return empty;
    }

    private void savePaperState(Map<String, Object> st) {
        try {
            String json = mapper.writeValueAsString(st);
            jdbc.update("INSERT INTO paper_books (name, book, updated_at) VALUES (?, ?, NOW()) "
                    + "ON CONFLICT (name) DO UPDATE SET book = EXCLUDED.book, updated_at = NOW()", PAPER_BOOK_NAME, json);
        } catch (Exception e) {
            log.warn("savePaperState fno_monthly_M4 failed: {}", e.getMessage());
        }
    }

    static LocalDate pickTargetMonthlyExpiry(List<LocalDate> monthlyExps, LocalDate asOf) {
        LocalDate fallback = null;
        for (LocalDate ex : monthlyExps) {
            if (!ex.isAfter(asOf)) continue;
            if (fallback == null) fallback = ex;
            long dte = ChronoUnit.DAYS.between(asOf, ex);
            if (dte >= 18 && dte <= 42) return ex;
        }
        return fallback;
    }

    static double intrinsic(double spot, double strike, String ot) {
        return "CE".equals(ot) ? Math.max(0.0, spot - strike) : Math.max(0.0, strike - spot);
    }

    private Map<String, Object> buildBpsCard(String code, String title, LocalDate qDate, LocalDate exp, long dte,
                                             double spot, double shortPct, double hedgePct, boolean ready,
                                             String why, Map<String, List<OptQuote>> chain) {
        OptQuote sp = nearest(chain, qDate, exp, "PE", spot * (1.0 - shortPct));
        OptQuote lp = nearest(chain, qDate, exp, "PE", spot * (1.0 - hedgePct));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("code", code);
        m.put("title", title);
        m.put("kind", "BPS");
        m.put("ready", ready && sp != null && lp != null && lp.strike < sp.strike);
        m.put("verdict", (ready && sp != null && lp != null) ? "READY (PAPER)" : "WAIT");
        m.put("reason", why);
        m.put("expiry", exp.toString());
        m.put("dte", dte);
        if (sp == null || lp == null || lp.strike >= sp.strike) return m;
        double credPts = Math.max(0.0, sp.close - lp.close);
        double widthPts = sp.strike - lp.strike;
        double maxProf = credPts * LOT_SIZE - COST_2LEG;
        double maxLoss = (widthPts - credPts) * LOT_SIZE + COST_2LEG;
        m.put("legs", List.of(
                Map.of("action", "SELL", "type", "PE", "strike", sp.strike, "ltp", round2(sp.close)),
                Map.of("action", "BUY", "type", "PE", "strike", lp.strike, "ltp", round2(lp.close))
        ));
        m.put("creditPts", round2(credPts));
        m.put("maxProfitRs", Math.round(maxProf));
        m.put("maxLossRs", Math.round(maxLoss));
        m.put("estMarginRs", Math.round(Math.min(75000.0, maxLoss * 1.15 + 15000.0)));
        m.put("breakevenLow", round2(sp.strike - credPts));
        m.put("breakevenHigh", null);
        return m;
    }

    private Map<String, Object> buildIcCard(String code, String title, LocalDate qDate, LocalDate exp, long dte,
                                            double spot, double shortPct, double hedgePct, boolean ready,
                                            String why, Map<String, List<OptQuote>> chain) {
        OptQuote sc = nearest(chain, qDate, exp, "CE", spot * (1.0 + shortPct));
        OptQuote lc = nearest(chain, qDate, exp, "CE", spot * (1.0 + hedgePct));
        OptQuote sp = nearest(chain, qDate, exp, "PE", spot * (1.0 - shortPct));
        OptQuote lp = nearest(chain, qDate, exp, "PE", spot * (1.0 - hedgePct));
        boolean valid = sc != null && lc != null && sp != null && lp != null && lc.strike > sc.strike && lp.strike < sp.strike;
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("code", code);
        m.put("title", title);
        m.put("kind", "IC");
        m.put("ready", ready && valid);
        m.put("verdict", (ready && valid) ? "READY (PAPER)" : "WAIT");
        m.put("reason", why);
        m.put("expiry", exp.toString());
        m.put("dte", dte);
        if (!valid) return m;
        double credPts = Math.max(0.0, (sc.close - lc.close) + (sp.close - lp.close));
        double widthPts = Math.max(lc.strike - sc.strike, sp.strike - lp.strike);
        double maxProf = credPts * LOT_SIZE - COST_4LEG;
        double maxLoss = (widthPts - credPts) * LOT_SIZE + COST_4LEG;
        m.put("legs", List.of(
                Map.of("action", "SELL", "type", "PE", "strike", sp.strike, "ltp", round2(sp.close)),
                Map.of("action", "BUY", "type", "PE", "strike", lp.strike, "ltp", round2(lp.close)),
                Map.of("action", "SELL", "type", "CE", "strike", sc.strike, "ltp", round2(sc.close)),
                Map.of("action", "BUY", "type", "CE", "strike", lc.strike, "ltp", round2(lc.close))
        ));
        m.put("creditPts", round2(credPts));
        m.put("maxProfitRs", Math.round(maxProf));
        m.put("maxLossRs", Math.round(maxLoss));
        m.put("estMarginRs", Math.round(Math.min(95000.0, maxLoss * 1.2 + 20000.0)));
        m.put("breakevenLow", round2(sp.strike - credPts));
        m.put("breakevenHigh", round2(sc.strike + credPts));
        return m;
    }

    private record BtRes(Map<String, Object> summary, Map<Integer, Double> byYear) {}

    private BtRes backtest(String code, String label, List<LocalDate> exps, List<LocalDate> qDates,
                           int dteMin, int dteMax, String kind, double shortPct, double hedgePct, String filter,
                           Map<LocalDate, Double> spotMap, Map<LocalDate, Double> vixMap,
                           Map<LocalDate, Boolean> bull50, Map<String, List<OptQuote>> chain) {
        List<Double> pnls = new ArrayList<>();
        Map<Integer, Double> byYear = new TreeMap<>();
        double gw = 0, gl = 0, eq = 0, pk = 0, dd = 0;
        int wins = 0;
        for (LocalDate exp : exps) {
            Double sExp = spotMap.get(exp);
            if (sExp == null) continue;
            LocalDate ed = null;
            for (LocalDate d : qDates) {
                long dte = ChronoUnit.DAYS.between(d, exp);
                if (dte >= dteMin && dte <= dteMax && spotMap.containsKey(d)) { ed = d; break; }
            }
            if (ed == null) continue;
            double vix = vixMap.getOrDefault(ed, 15.0);
            if ("BULL50".equals(filter) && !Boolean.TRUE.equals(bull50.get(ed))) continue;
            if ("VIX12_22".equals(filter) && (vix < 12.0 || vix > 22.0)) continue;
            double sIn = spotMap.get(ed);
            double pnl;
            if ("IC".equals(kind)) {
                OptQuote sc = nearest(chain, ed, exp, "CE", sIn * (1.0 + shortPct));
                OptQuote lc = nearest(chain, ed, exp, "CE", sIn * (1.0 + hedgePct));
                OptQuote sp = nearest(chain, ed, exp, "PE", sIn * (1.0 - shortPct));
                OptQuote lp = nearest(chain, ed, exp, "PE", sIn * (1.0 - hedgePct));
                if (sc == null || lc == null || sp == null || lp == null || lc.strike <= sc.strike || lp.strike >= sp.strike) continue;
                double cred = (sc.close - lc.close) + (sp.close - lp.close);
                if (cred <= 2.0) continue;
                double loss = (intrinsic(sExp, sc.strike, "CE") - intrinsic(sExp, lc.strike, "CE"))
                        + (intrinsic(sExp, sp.strike, "PE") - intrinsic(sExp, lp.strike, "PE"));
                pnl = (cred - loss) * LOT_SIZE - COST_4LEG;
            } else {
                OptQuote sp = nearest(chain, ed, exp, "PE", sIn * (1.0 - shortPct));
                OptQuote lp = nearest(chain, ed, exp, "PE", sIn * (1.0 - hedgePct));
                if (sp == null || lp == null || lp.strike >= sp.strike) continue;
                double cred = sp.close - lp.close;
                if (cred <= 2.0) continue;
                double loss = intrinsic(sExp, sp.strike, "PE") - intrinsic(sExp, lp.strike, "PE");
                pnl = (cred - loss) * LOT_SIZE - COST_2LEG;
            }
            pnls.add(pnl);
            byYear.merge(exp.getYear(), pnl, Double::sum);
            if (pnl > 0) { wins++; gw += pnl; } else gl -= pnl;
            eq += pnl;
            if (eq > pk) pk = eq;
            dd = Math.max(dd, pk - eq);
        }
        int n = pnls.size();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("code", code);
        m.put("label", label);
        m.put("trades", n);
        m.put("winPct", n > 0 ? round2(100.0 * wins / n) : 0.0);
        m.put("pf", gl > 0 ? round2(gw / gl) : (gw > 0 ? 99.0 : 0.0));
        m.put("net", Math.round(eq));
        m.put("maxDd", Math.round(dd));
        m.put("avoid", "W1".equals(code));
        return new BtRes(m, byYear);
    }

    private List<Map<String, Object>> mergeYearly(Map<Integer, Double> m4, Map<Integer, Double> m2,
                                                  Map<Integer, Double> m1, Map<Integer, Double> w1) {
        TreeSet<Integer> yrs = new TreeSet<>();
        yrs.addAll(m4.keySet()); yrs.addAll(m2.keySet()); yrs.addAll(m1.keySet()); yrs.addAll(w1.keySet());
        List<Map<String, Object>> out = new ArrayList<>();
        for (int y : yrs) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("year", y);
            row.put("m4", Math.round(m4.getOrDefault(y, 0.0)));
            row.put("m2", Math.round(m2.getOrDefault(y, 0.0)));
            row.put("m1", Math.round(m1.getOrDefault(y, 0.0)));
            row.put("w1", Math.round(w1.getOrDefault(y, 0.0)));
            out.add(row);
        }
        return out;
    }

    private static OptQuote nearest(Map<String, List<OptQuote>> chain, LocalDate d, LocalDate ex, String ot, double targetK) {
        List<OptQuote> list = chain.get(key(d, ex, ot));
        if (list == null || list.isEmpty()) return null;
        return list.stream().min(Comparator.comparingDouble(q -> Math.abs(q.strike - targetK))).orElse(null);
    }

    private static String key(LocalDate d, LocalDate ex, String ot) {
        return d + "|" + ex + "|" + ot;
    }

    private static double round2(double v) {
        return Double.isFinite(v) ? Math.round(v * 100.0) / 100.0 : 0.0;
    }
}
