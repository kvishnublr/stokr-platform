package com.stokr.arbitrage;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stokr.core.data.KiteQuoteClient;
import com.stokr.marketdata.MarketCalendar;
import com.stokr.mispricing.OptionCosts;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * Live Cross-Expiry Futures &amp; Futures+Options Combined Scanner (READ-ONLY; ZERO fake/mid prices).
 * Uses strictly executable Kite depth (`ask` to BUY, `bid` to SELL) and exact Zerodha 2026 rates
 * via {@link OptionCosts#defaults()} plus 20% STCG/business tax estimate.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CalendarArbService {

    private static final double CARRY_RATE = 0.065;
    private static final double TAX_RATE = 0.20;
    private static final OptionCosts COSTS = OptionCosts.defaults();

    private final JdbcTemplate jdbc;
    private final KiteQuoteClient quotes;
    private final KiteInstruments instruments;
    private final ObjectMapper mapper = new ObjectMapper();

    private static final String CAL_BOOK_NAME = "calendar_arb_paper";
    private volatile Map<String, Object> scanCache;
    private volatile long scanCachedAt = 0;

    public synchronized Map<String, Object> scan(boolean force) {
        if (!force && scanCache != null && System.currentTimeMillis() - scanCachedAt < 25_000L) {
            return scanCache;
        }
        Map<String, Object> out = runLiveScan();
        scanCache = out;
        scanCachedAt = System.currentTimeMillis();
        return out;
    }

    private Map<String, Object> runLiveScan() {
        LocalDate today = LocalDate.now(MarketCalendar.IST);
        List<Map<String, Object>> opps = new ArrayList<>();
        int scannedPairs = 0;
        String quoteErr = null;

        try {
            // 1. Index Fut-Fut Calendars & Fut+Options Combined (NIFTY, BANKNIFTY, FINNIFTY)
            for (String[] sp : new String[][]{
                    {"NIFTY", "NSE:NIFTY 50", "50", "300"},
                    {"BANKNIFTY", "NSE:NIFTY BANK", "100", "600"},
                    {"FINNIFTY", "NSE:NIFTY FIN SERVICE", "50", "250"}
            }) {
                String idx = sp[0], spotKey = sp[1];
                int step = Integer.parseInt(sp[2]), width = Integer.parseInt(sp[3]);
                List<KiteInstruments.IndexDerivative> derivs = instruments.indexDerivatives(idx, today);
                List<KiteInstruments.IndexDerivative> futs = derivs.stream()
                        .filter(d -> "FUT".equalsIgnoreCase(d.type()) && !d.expiry().isBefore(today))
                        .sorted(Comparator.comparing(KiteInstruments.IndexDerivative::expiry))
                        .toList();
                if (futs.size() < 2) continue;
                KiteInstruments.IndexDerivative f1 = futs.get(0);
                KiteInstruments.IndexDerivative f2 = futs.get(1);

                // Collect quote keys: spot + near/next futures
                List<String> keys = new ArrayList<>();
                keys.add(spotKey);
                keys.add("NFO:" + f1.tradingSymbol());
                keys.add("NFO:" + f2.tradingSymbol());
                Map<String, KiteQuoteClient.Raw> qBase = quotes.quotes(keys);
                KiteQuoteClient.Raw qs = qBase.get(spotKey);
                KiteQuoteClient.Raw qf1 = qBase.get("NFO:" + f1.tradingSymbol());
                KiteQuoteClient.Raw qf2 = qBase.get("NFO:" + f2.tradingSymbol());
                if (qs == null || qs.ltp() <= 0) continue;
                double spot = qs.ltp();

                // A. Fut1 vs Fut2 Calendar Spread (both directions)
                if (bookOk(qf1) && bookOk(qf2)) {
                    scannedPairs += 2;
                    long dDte = Math.max(1, ChronoUnit.DAYS.between(f1.expiry(), f2.expiry()));
                    double fairSpread = spot * CARRY_RATE * (dDte / 365.0);
                    // Long Near / Short Next: pay F1.ask, receive F2.bid -> profit when F2-F1 > fairSpread
                    opps.add(evalFutCalendar(idx, f1, qf1, f2, qf2, true, spot, dDte, fairSpread));
                    // Short Near / Long Next: receive F1.bid, pay F2.ask -> profit when F2-F1 < fairSpread
                    opps.add(evalFutCalendar(idx, f1, qf1, f2, qf2, false, spot, dDte, fairSpread));
                }

                // B. Options around ATM for M1 & M2 monthly expiries
                if ("FINNIFTY".equals(idx)) continue;
                double atm = Math.round(spot / step) * step;
                TreeSet<Double> strikes = new TreeSet<>();
                for (double k = atm - width; k <= atm + width; k += step) strikes.add(k);

                List<KiteInstruments.IndexDerivative> opts1 = derivs.stream()
                        .filter(d -> d.expiry().equals(f1.expiry()) && ("CE".equals(d.type()) || "PE".equals(d.type())) && strikes.contains(d.strike()))
                        .toList();
                List<KiteInstruments.IndexDerivative> opts2 = derivs.stream()
                        .filter(d -> d.expiry().equals(f2.expiry()) && ("CE".equals(d.type()) || "PE".equals(d.type())) && strikes.contains(d.strike()))
                        .toList();

                List<String> optKeys = new ArrayList<>();
                for (var o : opts1) optKeys.add("NFO:" + o.tradingSymbol());
                for (var o : opts2) optKeys.add("NFO:" + o.tradingSymbol());
                if (optKeys.isEmpty()) continue;
                Map<String, KiteQuoteClient.Raw> qo = quotes.quotes(optKeys);

                Map<Double, KiteInstruments.IndexDerivative> ce1 = new LinkedHashMap<>(), pe1 = new LinkedHashMap<>();
                for (var o : opts1) { if ("CE".equals(o.type())) ce1.put(o.strike(), o); else pe1.put(o.strike(), o); }
                Map<Double, KiteInstruments.IndexDerivative> ce2 = new LinkedHashMap<>(), pe2 = new LinkedHashMap<>();
                for (var o : opts2) { if ("CE".equals(o.type())) ce2.put(o.strike(), o); else pe2.put(o.strike(), o); }

                // B1. Same-expiry Locked CONVERSION & REVERSAL on M1 and M2
                for (double k : strikes) {
                    if (bookOk(qf1) && ce1.containsKey(k) && pe1.containsKey(k)) {
                        var qc = qo.get("NFO:" + ce1.get(k).tradingSymbol());
                        var qp = qo.get("NFO:" + pe1.get(k).tradingSymbol());
                        if (bookOk(qc) && bookOk(qp)) {
                            scannedPairs += 2;
                            opps.add(evalConvRev(idx, f1, qf1, ce1.get(k), qc, pe1.get(k), qp, k, spot, true, today));
                            opps.add(evalConvRev(idx, f1, qf1, ce1.get(k), qc, pe1.get(k), qp, k, spot, false, today));
                        }
                    }
                    if (bookOk(qf2) && ce2.containsKey(k) && pe2.containsKey(k)) {
                        var qc = qo.get("NFO:" + ce2.get(k).tradingSymbol());
                        var qp = qo.get("NFO:" + pe2.get(k).tradingSymbol());
                        if (bookOk(qc) && bookOk(qp)) {
                            scannedPairs += 2;
                            opps.add(evalConvRev(idx, f2, qf2, ce2.get(k), qc, pe2.get(k), qp, k, spot, true, today));
                            opps.add(evalConvRev(idx, f2, qf2, ce2.get(k), qc, pe2.get(k), qp, k, spot, false, today));
                        }
                    }
                }

                // B2. Cross-Expiry Futures + Options Combined (Fut1 vs Synth2 & Synth1 vs Fut2 at ATM)
                long dDte = Math.max(1, ChronoUnit.DAYS.between(f1.expiry(), f2.expiry()));
                double fairSpread = spot * CARRY_RATE * (dDte / 365.0);
                for (double k : strikes) {
                    if (Math.abs(k - atm) > step) continue;
                    // Long Fut1 + Short Synth2 (SELL CE2 + BUY PE2)
                    if (bookOk(qf1) && ce2.containsKey(k) && pe2.containsKey(k)) {
                        var qc = qo.get("NFO:" + ce2.get(k).tradingSymbol());
                        var qp = qo.get("NFO:" + pe2.get(k).tradingSymbol());
                        if (bookOk(qc) && bookOk(qp)) {
                            scannedPairs++;
                            opps.add(evalFutOptCalendar(idx, f1, qf1, f2, ce2.get(k), qc, pe2.get(k), qp, k, spot, dDte, fairSpread, true));
                        }
                    }
                    // Long Synth1 (BUY CE1 + SELL PE1) + Short Fut2
                    if (bookOk(qf2) && ce1.containsKey(k) && pe1.containsKey(k)) {
                        var qc = qo.get("NFO:" + ce1.get(k).tradingSymbol());
                        var qp = qo.get("NFO:" + pe1.get(k).tradingSymbol());
                        if (bookOk(qc) && bookOk(qp)) {
                            scannedPairs++;
                            opps.add(evalFutOptCalendar(idx, f2, qf2, f1, ce1.get(k), qc, pe1.get(k), qp, k, spot, dDte, fairSpread, false));
                        }
                    }
                }
            }

            // 2. Top 20 liquid Stock Futures M1 vs M2 Calendar Spreads
            List<FuturesInstrument> stFuts = instruments.stockFutures(today);
            Map<String, List<FuturesInstrument>> byName = new LinkedHashMap<>();
            for (FuturesInstrument f : stFuts) {
                if (f.expiry().isBefore(today)) continue;
                byName.computeIfAbsent(f.name(), x -> new ArrayList<>()).add(f);
            }
            List<String> topNames = List.of("RELIANCE","HDFCBANK","ICICIBANK","INFY","TCS","SBIN","AXISBANK","KOTAKBANK",
                    "LT","BHARTIARTL","ITC","BAJFINANCE","M&M","MARUTI","SUNPHARMA","TITAN","ADANIPORTS","TATASTEEL","HINDALCO","NTPC");
            List<String> stKeys = new ArrayList<>();
            Map<String, FuturesInstrument[]> stPairs = new LinkedHashMap<>();
            for (String nm : topNames) {
                List<FuturesInstrument> fl = byName.get(nm);
                if (fl == null || fl.size() < 2) continue;
                fl.sort(Comparator.comparing(FuturesInstrument::expiry));
                FuturesInstrument a = fl.get(0), b = fl.get(1);
                stPairs.put(nm, new FuturesInstrument[]{a, b});
                stKeys.add("NSE:" + nm);
                stKeys.add("NFO:" + a.tradingSymbol());
                stKeys.add("NFO:" + b.tradingSymbol());
            }
            if (!stKeys.isEmpty()) {
                Map<String, KiteQuoteClient.Raw> sq = quotes.quotes(stKeys);
                for (Map.Entry<String, FuturesInstrument[]> e : stPairs.entrySet()) {
                    String nm = e.getKey();
                    FuturesInstrument a = e.getValue()[0], b = e.getValue()[1];
                    KiteQuoteClient.Raw qs = sq.get("NSE:" + nm);
                    KiteQuoteClient.Raw qa = sq.get("NFO:" + a.tradingSymbol());
                    KiteQuoteClient.Raw qb = sq.get("NFO:" + b.tradingSymbol());
                    if (qs == null || qs.ltp() <= 0 || !bookOk(qa) || !bookOk(qb)) continue;
                    long dDte = Math.max(1, ChronoUnit.DAYS.between(a.expiry(), b.expiry()));
                    double fairSpread = qs.ltp() * CARRY_RATE * (dDte / 365.0);
                    scannedPairs += 2;
                    opps.add(evalStockFutCalendar(nm, a, qa, b, qb, true, qs.ltp(), dDte, fairSpread));
                    opps.add(evalStockFutCalendar(nm, a, qa, b, qb, false, qs.ltp(), dDte, fairSpread));
                }
            }
        } catch (Exception e) {
            quoteErr = e.getMessage();
            log.warn("CalendarArbService scan warning: {}", e.getMessage());
        }

        opps.sort((a, b) -> Double.compare(((Number) b.get("netAfterTax")).doubleValue(), ((Number) a.get("netAfterTax")).doubleValue()));
        List<Map<String, Object>> over1kTax = opps.stream().filter(o -> ((Number) o.get("netAfterTax")).doubleValue() >= 1000.0).toList();
        List<Map<String, Object>> over1kCharges = opps.stream().filter(o -> ((Number) o.get("netAfterCharges")).doubleValue() >= 1000.0).toList();
        List<Map<String, Object>> topDisplay = new ArrayList<>();
        for (Map<String, Object> o : opps) {
            if (((Number) o.get("netAfterCharges")).doubleValue() >= 1000.0 || topDisplay.size() < 15) {
                topDisplay.add(o);
            }
            if (topDisplay.size() >= 35) break;
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("scannedAt", LocalDateTime.now(MarketCalendar.IST).withNano(0).toString());
        out.put("scannedPairs", scannedPairs);
        out.put("countOver1kAfterTax", over1kTax.size());
        out.put("countOver1kAfterCharges", over1kCharges.size());
        out.put("opportunities", topDisplay);
        out.put("error", quoteErr);
        out.put("taxRatePct", TAX_RATE * 100.0);
        out.put("carryRatePct", CARRY_RATE * 100.0);
        return out;
    }

    // ------------------------------------------------------------------ PAPER-ONLY CALENDAR ARB BOOK (`paper_books`)

    @SuppressWarnings("unchecked")
    public synchronized Map<String, Object> calendarPaperBook() {
        Map<String, Object> st = loadCalState();
        List<Map<String, Object>> open = (List<Map<String, Object>>) st.getOrDefault("open", List.of());
        List<Map<String, Object>> closed = (List<Map<String, Object>>) st.getOrDefault("closed", List.of());
        double realized = numVal(st.getOrDefault("realizedNet", 0.0));
        double totalUnreal = 0.0;
        List<Map<String, Object>> marked = new ArrayList<>();
        if (!open.isEmpty()) {
            List<String> keys = new ArrayList<>();
            for (Map<String, Object> p : open) {
                List<Map<String, Object>> legs = (List<Map<String, Object>>) p.getOrDefault("legs", List.of());
                for (Map<String, Object> l : legs) keys.add("NFO:" + l.get("symbol"));
            }
            Map<String, KiteQuoteClient.Raw> qm = Map.of();
            try {
                if (!keys.isEmpty()) qm = quotes.quotes(keys.stream().distinct().toList());
            } catch (Exception ignored) {}
            for (Map<String, Object> p : open) {
                Map<String, Object> copy = new LinkedHashMap<>(p);
                List<Map<String, Object>> legs = (List<Map<String, Object>>) p.getOrDefault("legs", List.of());
                int qty = ((Number) p.getOrDefault("totalQty", 1)).intValue();
                double pnl = 0.0;
                boolean allQuoted = true;
                for (Map<String, Object> l : legs) {
                    KiteQuoteClient.Raw q = qm.get("NFO:" + l.get("symbol"));
                    if (q == null || q.ltp() <= 0) { allQuoted = false; break; }
                    boolean buy = "BUY".equalsIgnoreCase(String.valueOf(l.get("action")));
                    double entry = numVal(l.get("price"));
                    double mark = (q.bid() > 0 && q.ask() > q.bid()) ? (buy ? q.bid() : q.ask()) : q.ltp();
                    pnl += (buy ? (mark - entry) : (entry - mark)) * qty;
                }
                if (allQuoted) {
                    double chg = numVal(p.getOrDefault("chargesRs", 0.0));
                    double unrl = Math.round(pnl - chg);
                    copy.put("unrealizedNet", unrl);
                    totalUnreal += unrl;
                }
                marked.add(copy);
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("open", marked);
        out.put("closed", closed);
        out.put("realizedNet", Math.round(realized));
        out.put("unrealizedNet", Math.round(totalUnreal));
        out.put("totalNet", Math.round(realized + totalUnreal));
        return out;
    }

    @SuppressWarnings("unchecked")
    public synchronized Map<String, Object> openCalendarPaper(String oppId, int lots) {
        int safeLots = Math.max(1, Math.min(10, lots));
        Map<String, Object> s = scan(false);
        List<Map<String, Object>> opps = (List<Map<String, Object>>) s.getOrDefault("opportunities", List.of());
        Map<String, Object> opp = opps.stream().filter(o -> oppId.equals(String.valueOf(o.get("id")))).findFirst().orElse(null);
        if (opp == null) {
            return Map.of("ok", false, "error", "Opportunity expired or changed — click Refresh Live Scan and retry.");
        }
        Map<String, Object> st = loadCalState();
        List<Map<String, Object>> open = new ArrayList<>((List<Map<String, Object>>) st.getOrDefault("open", List.of()));
        boolean exists = open.stream().anyMatch(p -> oppId.equals(String.valueOf(p.get("oppId"))));
        if (exists) {
            return Map.of("ok", false, "error", "Already tracking this exact spread on paper.", "paperBook", calendarPaperBook());
        }
        int lotSize = ((Number) opp.get("lotSize")).intValue();
        int totalQty = lotSize * safeLots;
        Map<String, Object> pos = new LinkedHashMap<>();
        pos.put("id", "CAL-" + System.currentTimeMillis());
        pos.put("oppId", oppId);
        pos.put("symbol", opp.get("symbol"));
        pos.put("type", opp.get("type"));
        pos.put("strategy", opp.get("strategy"));
        pos.put("expiries", opp.get("expiries"));
        pos.put("lots", safeLots);
        pos.put("lotSize", lotSize);
        pos.put("totalQty", totalQty);
        pos.put("enteredAt", LocalDateTime.now(MarketCalendar.IST).withNano(0).toString().replace('T', ' '));
        pos.put("legs", opp.get("legs"));
        pos.put("edgePts", opp.get("edgePts"));
        pos.put("grossRs", Math.round(numVal(opp.get("grossRs")) * safeLots));
        pos.put("chargesRs", Math.round(numVal(opp.get("chargesRs")) * safeLots));
        pos.put("expectedAfterCharges", Math.round(numVal(opp.get("netAfterCharges")) * safeLots));
        pos.put("expectedAfterTax", Math.round(numVal(opp.get("netAfterTax")) * safeLots));
        pos.put("estMargin", Math.round(numVal(opp.get("estMargin")) * safeLots));
        pos.put("locked", opp.get("locked"));
        pos.put("riskNote", opp.get("riskNote"));
        pos.put("taxBreakdown", opp.get("taxBreakdown"));
        pos.put("payoff", opp.get("payoff"));
        pos.put("xLabel", opp.get("xLabel"));
        pos.put("status", "OPEN");
        open.add(0, pos);
        st.put("open", open);
        saveCalState(st);
        log.info("Calendar Arb PAPER opened: {} {} ({}L, expAfterTax=₹{})",
                pos.get("symbol"), pos.get("strategy"), safeLots, pos.get("expectedAfterTax"));
        return Map.of("ok", true, "opened", pos, "paperBook", calendarPaperBook());
    }

    @SuppressWarnings("unchecked")
    public synchronized Map<String, Object> closeCalendarPaper(String posId) {
        Map<String, Object> st = loadCalState();
        List<Map<String, Object>> open = new ArrayList<>((List<Map<String, Object>>) st.getOrDefault("open", List.of()));
        List<Map<String, Object>> closed = new ArrayList<>((List<Map<String, Object>>) st.getOrDefault("closed", List.of()));
        Map<String, Object> target = open.stream().filter(p -> posId.equals(String.valueOf(p.get("id")))).findFirst().orElse(null);
        if (target == null) return Map.of("ok", false, "error", "Paper position not found.");

        List<Map<String, Object>> legs = (List<Map<String, Object>>) target.getOrDefault("legs", List.of());
        List<String> keys = legs.stream().map(l -> "NFO:" + l.get("symbol")).toList();
        int qty = ((Number) target.getOrDefault("totalQty", 1)).intValue();
        double pnl = 0.0;
        try {
            Map<String, KiteQuoteClient.Raw> qm = quotes.quotes(keys);
            for (Map<String, Object> l : legs) {
                KiteQuoteClient.Raw q = qm.get("NFO:" + l.get("symbol"));
                if (q == null || q.ltp() <= 0) {
                    return Map.of("ok", false, "error", "Live exit quote unavailable for " + l.get("symbol"));
                }
                boolean buy = "BUY".equalsIgnoreCase(String.valueOf(l.get("action")));
                double entry = numVal(l.get("price"));
                double exitPx = (q.bid() > 0 && q.ask() > q.bid()) ? (buy ? q.bid() : q.ask()) : q.ltp();
                pnl += (buy ? (exitPx - entry) : (entry - exitPx)) * qty;
            }
        } catch (Exception e) {
            return Map.of("ok", false, "error", "Quote error: " + e.getMessage());
        }
        double chg = numVal(target.getOrDefault("chargesRs", 0.0));
        double net = Math.round(pnl - chg);
        Map<String, Object> done = new LinkedHashMap<>(target);
        done.put("status", "CLOSED");
        done.put("closedAt", LocalDateTime.now(MarketCalendar.IST).withNano(0).toString().replace('T', ' '));
        done.put("netRs", net);
        open.removeIf(p -> posId.equals(String.valueOf(p.get("id"))));
        closed.add(0, done);
        double realized = numVal(st.getOrDefault("realizedNet", 0.0)) + net;
        st.put("open", open);
        st.put("closed", closed);
        st.put("realizedNet", realized);
        saveCalState(st);
        log.info("Calendar Arb PAPER closed: {} {} netRs={}", done.get("symbol"), done.get("strategy"), net);
        return Map.of("ok", true, "closed", done, "paperBook", calendarPaperBook());
    }

    private Map<String, Object> loadCalState() {
        try {
            List<String> rows = jdbc.queryForList("SELECT book FROM paper_books WHERE name = ?", String.class, CAL_BOOK_NAME);
            if (!rows.isEmpty() && rows.get(0) != null && !rows.get(0).isBlank()) {
                return new LinkedHashMap<>(mapper.readValue(rows.get(0), new TypeReference<Map<String, Object>>() {}));
            }
        } catch (Exception ignored) {}
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("open", new ArrayList<>());
        e.put("closed", new ArrayList<>());
        e.put("realizedNet", 0.0);
        return e;
    }

    private void saveCalState(Map<String, Object> st) {
        try {
            String json = mapper.writeValueAsString(st);
            jdbc.update("INSERT INTO paper_books (name, book, updated_at) VALUES (?, ?, NOW()) "
                    + "ON CONFLICT (name) DO UPDATE SET book = EXCLUDED.book, updated_at = NOW()", CAL_BOOK_NAME, json);
        } catch (Exception e) {
            log.warn("saveCalState failed: {}", e.getMessage());
        }
    }

    /** Exact Zerodha itemized charge & 20% tax breakdown for any list of legs (entry + exit estimate). */
    public Map<String, Object> itemizedTaxes(List<Map<String, Object>> legs, int qty, boolean includeExit) {
        double brokerage = 0, stt = 0, exchange = 0, sebi = 0, stamp = 0;
        int mult = includeExit ? 2 : 1;
        for (Map<String, Object> l : legs) {
            boolean buy = Boolean.TRUE.equals(l.get("buy")) || "BUY".equalsIgnoreCase(String.valueOf(l.get("action")));
            boolean isFut = Boolean.TRUE.equals(l.get("future")) || String.valueOf(l.get("symbol")).endsWith("FUT");
            double px = numVal(l.get("price") != null ? l.get("price") : l.get("entry"));
            for (int sidePass = 0; sidePass < mult; sidePass++) {
                boolean effBuy = (sidePass == 0) ? buy : !buy;
                double t = px * qty;
                double b = isFut ? Math.min(COSTS.brokeragePerOrder(), 0.0003 * t) : COSTS.brokeragePerOrder();
                double ex = (isFut ? COSTS.exchangeFuture() : COSTS.exchangeOption()) * t;
                double sb = COSTS.sebi() * t;
                brokerage += b;
                exchange += ex;
                sebi += sb;
                if (effBuy) stamp += (isFut ? COSTS.stampFutureBuy() : COSTS.stampOptionBuy()) * t;
                else stt += (isFut ? COSTS.sttFutureSell() : COSTS.sttOptionSell()) * t;
            }
        }
        double gst = COSTS.gst() * (brokerage + exchange + sebi);
        double total = brokerage + stt + exchange + sebi + stamp + gst;
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("brokerage", round2(brokerage));
        m.put("stt", round2(stt));
        m.put("exchange", round2(exchange));
        m.put("sebi", round2(sebi));
        m.put("stamp", round2(stamp));
        m.put("gst", round2(gst));
        m.put("totalCharges", round2(total));
        return m;
    }

    /** Enriches a DB `mispricing_positions` row with parsed legs, exact taxes, and expiry payoff chart series. */
    public Map<String, Object> enrichMispricingPosition(Map<String, Object> row) {
        Map<String, Object> m = new LinkedHashMap<>(row);
        try {
            String legsRaw = String.valueOf(row.get("legs") == null ? "[]" : row.get("legs"));
            List<Map<String, Object>> parsed = mapper.readValue(legsRaw, new TypeReference<List<Map<String, Object>>>() {});
            int lots = ((Number) row.get("lots")).intValue();
            int lot = ((Number) row.get("lot")).intValue();
            int qty = lots * lot;
            double strike = ((Number) row.get("strike")).doubleValue();
            Map<String, Object> taxBreak = itemizedTaxes(parsed, qty, true);
            double charges = ((Number) taxBreak.get("totalCharges")).doubleValue();
            double entryNet = ((Number) row.get("entry_net")).doubleValue();
            double grossLocked = entryNet + charges;
            double tax20 = entryNet > 0 ? round2(entryNet * TAX_RATE) : 0.0;
            double netAfterTax = round2(entryNet - tax20);
            taxBreak.put("grossRs", round2(grossLocked));
            taxBreak.put("netBeforeTax", round2(entryNet));
            taxBreak.put("estTax20", tax20);
            taxBreak.put("netAfterTax", netAfterTax);

            List<Map<String, Object>> payoff = new ArrayList<>();
            double start = Math.round((strike * 0.94) / 100.0) * 100.0;
            double end = Math.round((strike * 1.06) / 100.0) * 100.0;
            double step = Math.max(100.0, Math.round((end - start) / 12.0 / 50.0) * 50.0);
            for (double sp = start; sp <= end; sp += step) {
                double legPnl = 0;
                for (Map<String, Object> l : parsed) {
                    boolean buy = Boolean.TRUE.equals(l.get("buy"));
                    boolean isFut = Boolean.TRUE.equals(l.get("future"));
                    double ent = numVal(l.get("entry"));
                    String sym = String.valueOf(l.get("symbol"));
                    double settlePx = isFut ? sp : (sym.endsWith("CE") ? Math.max(0.0, sp - strike) : Math.max(0.0, strike - sp));
                    legPnl += (buy ? (settlePx - ent) : (ent - settlePx)) * qty;
                }
                payoff.add(Map.of("spot", Math.round(sp), "net", Math.round(legPnl - charges)));
            }
            m.put("parsedLegs", parsed);
            m.put("taxBreakdown", taxBreak);
            m.put("payoff", payoff);
            m.put("netAfterTax", netAfterTax);
        } catch (Exception e) {
            log.debug("enrichMispricingPosition {}: {}", row.get("id"), e.getMessage());
        }
        return m;
    }

    /** Live count of ALL actually running paper positions across every desk in stokr-lite. */
    public Map<String, Object> runningSummary() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("conversionOpen", count("SELECT COUNT(*) FROM mispricing_positions WHERE status='OPEN'"));
        m.put("coreOpen", count("SELECT COUNT(*) FROM mover_trades WHERE status='OPEN' AND horizon='CORE_ENS'"));
        m.put("swingOpen", count("SELECT COUNT(*) FROM mover_trades WHERE status='OPEN' AND horizon='POSITIONAL'"));
        m.put("intradayOpen", count("SELECT COUNT(*) FROM mover_trades WHERE status='OPEN' AND horizon='INTRADAY'"));
        m.put("reversalsOpen", count("SELECT COUNT(*) FROM postdrop_ledger WHERE status='OPEN'"));
        m.put("buybackOpen", count("SELECT COUNT(*) FROM buyback_paper WHERE status='OPEN'"));
        m.put("stockArbOpen", count("SELECT COUNT(*) FROM arb_positions"));
        int m4Open = 0;
        try {
            List<String> rows = jdbc.queryForList("SELECT book FROM paper_books WHERE name='fno_monthly_M4'", String.class);
            if (!rows.isEmpty() && rows.get(0) != null) {
                Map<String, Object> st = mapper.readValue(rows.get(0), new TypeReference<Map<String, Object>>() {});
                Object o = st.get("open");
                if (o instanceof List<?> l) m4Open = l.size();
            }
        } catch (Exception ignored) {}
        m.put("fnoM4Open", m4Open);
        return m;
    }

    private long count(String sql) {
        try {
            Long c = jdbc.queryForObject(sql, Long.class);
            return c == null ? 0L : c;
        } catch (Exception e) {
            return 0L;
        }
    }

    private Map<String, Object> evalFutCalendar(String idx, KiteInstruments.IndexDerivative f1, KiteQuoteClient.Raw q1,
                                                KiteInstruments.IndexDerivative f2, KiteQuoteClient.Raw q2,
                                                boolean longNear, double spot, long dDte, double fairSpread) {
        int qty = f1.lotSize();
        double p1 = longNear ? q1.ask() : q1.bid();
        double p2 = longNear ? q2.bid() : q2.ask();
        double actualSpread = p2 - p1;
        double edgePts = longNear ? (actualSpread - fairSpread) : (fairSpread - actualSpread);
        List<Map<String, Object>> legs = List.of(
                Map.of("action", longNear ? "BUY" : "SELL", "symbol", f1.tradingSymbol(), "future", true, "price", round2(p1), "expiry", f1.expiry().toString()),
                Map.of("action", longNear ? "SELL" : "BUY", "symbol", f2.tradingSymbol(), "future", true, "price", round2(p2), "expiry", f2.expiry().toString())
        );
        Map<String, Object> tb = itemizedTaxes(legs, qty, true);
        double grossRs = edgePts * qty;
        double charges = ((Number) tb.get("totalCharges")).doubleValue();
        double netCharges = grossRs - charges;
        double tax20 = netCharges > 0 ? netCharges * TAX_RATE : 0;
        double netTax = netCharges - tax20;
        tb.put("grossRs", round2(grossRs));
        tb.put("netBeforeTax", round2(netCharges));
        tb.put("estTax20", round2(tax20));
        tb.put("netAfterTax", round2(netTax));

        // Calendar payoff vs final spread change (-100 to +100 pts around fair)
        List<Map<String, Object>> payoff = new ArrayList<>();
        for (int delta = -120; delta <= 120; delta += 20) {
            double pnl = (edgePts + delta) * qty - charges;
            payoff.add(Map.of("spot", Math.round(fairSpread + delta), "net", Math.round(pnl)));
        }
        return buildOpp(idx, "FUT_CALENDAR", longNear ? "LONG M1 / SHORT M2" : "SHORT M1 / LONG M2",
                f1.expiry() + " ↔ " + f2.expiry(), qty, dDte, spot, actualSpread, fairSpread, edgePts,
                grossRs, charges, netCharges, netTax, Math.round(spot * qty * 0.06), false,
                "CARRY (spread/div risk)", legs, tb, payoff, "Final M2−M1 spread pts");
    }

    private Map<String, Object> evalStockFutCalendar(String sym, FuturesInstrument f1, KiteQuoteClient.Raw q1,
                                                     FuturesInstrument f2, KiteQuoteClient.Raw q2,
                                                     boolean longNear, double spot, long dDte, double fairSpread) {
        int qty = f1.lotSize();
        double p1 = longNear ? q1.ask() : q1.bid();
        double p2 = longNear ? q2.bid() : q2.ask();
        double actualSpread = p2 - p1;
        double edgePts = longNear ? (actualSpread - fairSpread) : (fairSpread - actualSpread);
        List<Map<String, Object>> legs = List.of(
                Map.of("action", longNear ? "BUY" : "SELL", "symbol", f1.tradingSymbol(), "future", true, "price", round2(p1), "expiry", f1.expiry().toString()),
                Map.of("action", longNear ? "SELL" : "BUY", "symbol", f2.tradingSymbol(), "future", true, "price", round2(p2), "expiry", f2.expiry().toString())
        );
        Map<String, Object> tb = itemizedTaxes(legs, qty, true);
        double grossRs = edgePts * qty;
        double charges = ((Number) tb.get("totalCharges")).doubleValue();
        double netCharges = grossRs - charges;
        double tax20 = netCharges > 0 ? netCharges * TAX_RATE : 0;
        double netTax = netCharges - tax20;
        tb.put("grossRs", round2(grossRs));
        tb.put("netBeforeTax", round2(netCharges));
        tb.put("estTax20", round2(tax20));
        tb.put("netAfterTax", round2(netTax));

        List<Map<String, Object>> payoff = new ArrayList<>();
        double rng = Math.max(5.0, spot * 0.015);
        for (int i = -6; i <= 6; i++) {
            double delta = rng * i / 6.0;
            payoff.add(Map.of("spot", round2(fairSpread + delta), "net", Math.round((edgePts + delta) * qty - charges)));
        }
        return buildOpp(sym, "FUT_CALENDAR", longNear ? "LONG M1 / SHORT M2" : "SHORT M1 / LONG M2",
                f1.expiry() + " ↔ " + f2.expiry(), qty, dDte, spot, actualSpread, fairSpread, edgePts,
                grossRs, charges, netCharges, netTax, Math.round(spot * qty * 0.08), false,
                "CARRY (check dividend/corp action)", legs, tb, payoff, "Final M2−M1 spread pts");
    }

    private Map<String, Object> evalConvRev(String idx, KiteInstruments.IndexDerivative fut, KiteQuoteClient.Raw qf,
                                            KiteInstruments.IndexDerivative ce, KiteQuoteClient.Raw qc,
                                            KiteInstruments.IndexDerivative pe, KiteQuoteClient.Raw qp,
                                            double k, double spot, boolean isConv, LocalDate today) {
        int qty = fut.lotSize();
        double fp = isConv ? qf.ask() : qf.bid();
        double cp = isConv ? qc.bid() : qc.ask();
        double pp = isConv ? qp.ask() : qp.bid();
        // Conversion (Long Fut + Short CE + Long PE): locks (K - Fut + CE - PE)
        // Reversal   (Short Fut + Long CE + Short PE): locks (Fut - K - CE + PE)
        double lockPts = isConv ? (k - fp + cp - pp) : (fp - k - cp + pp);
        List<Map<String, Object>> legs = List.of(
                Map.of("action", isConv ? "BUY" : "SELL", "symbol", fut.tradingSymbol(), "future", true, "price", round2(fp), "expiry", fut.expiry().toString()),
                Map.of("action", isConv ? "SELL" : "BUY", "symbol", ce.tradingSymbol(), "future", false, "price", round2(cp), "expiry", ce.expiry().toString()),
                Map.of("action", isConv ? "BUY" : "SELL", "symbol", pe.tradingSymbol(), "future", false, "price", round2(pp), "expiry", pe.expiry().toString())
        );
        Map<String, Object> tb = itemizedTaxes(legs, qty, true);
        double grossRs = lockPts * qty;
        double charges = ((Number) tb.get("totalCharges")).doubleValue();
        double netCharges = grossRs - charges;
        double tax20 = netCharges > 0 ? netCharges * TAX_RATE : 0;
        double netTax = netCharges - tax20;
        tb.put("grossRs", round2(grossRs));
        tb.put("netBeforeTax", round2(netCharges));
        tb.put("estTax20", round2(tax20));
        tb.put("netAfterTax", round2(netTax));

        List<Map<String, Object>> payoff = new ArrayList<>();
        double start = Math.round((spot * 0.94) / 100.0) * 100.0;
        double end = Math.round((spot * 1.06) / 100.0) * 100.0;
        double step = Math.max(100.0, Math.round((end - start) / 12.0 / 50.0) * 50.0);
        for (double sp = start; sp <= end; sp += step) {
            payoff.add(Map.of("spot", Math.round(sp), "net", Math.round(netCharges)));
        }
        long dte = Math.max(1, ChronoUnit.DAYS.between(today, fut.expiry()));
        return buildOpp(idx, "LOCKED_CONV_REV", (isConv ? "CONVERSION" : "REVERSAL") + " @ " + Math.round(k),
                fut.expiry().toString(), qty, dte, spot, lockPts, 0.0, lockPts,
                grossRs, charges, netCharges, netTax, Math.round(spot * qty * 0.055), true,
                "LOCKED AT EXPIRY (watch legging)", legs, tb, payoff, "Expiry settlement spot");
    }

    private Map<String, Object> evalFutOptCalendar(String idx, KiteInstruments.IndexDerivative futLeg, KiteQuoteClient.Raw qf,
                                                   KiteInstruments.IndexDerivative optExp,
                                                   KiteInstruments.IndexDerivative ce, KiteQuoteClient.Raw qc,
                                                   KiteInstruments.IndexDerivative pe, KiteQuoteClient.Raw qp,
                                                   double k, double spot, long dDte, double fairSpread, boolean longNearFut) {
        int qty = futLeg.lotSize();
        double fp = longNearFut ? qf.ask() : qf.bid();
        double cp = longNearFut ? qc.bid() : qc.ask();
        double pp = longNearFut ? qp.ask() : qp.bid();
        double synthPx = k + cp - pp;
        double actualSpread = longNearFut ? (synthPx - fp) : (fp - synthPx);
        double edgePts = actualSpread - fairSpread;
        List<Map<String, Object>> legs = List.of(
                Map.of("action", longNearFut ? "BUY" : "SELL", "symbol", futLeg.tradingSymbol(), "future", true, "price", round2(fp), "expiry", futLeg.expiry().toString()),
                Map.of("action", longNearFut ? "SELL" : "BUY", "symbol", ce.tradingSymbol(), "future", false, "price", round2(cp), "expiry", optExp.expiry().toString()),
                Map.of("action", longNearFut ? "BUY" : "SELL", "symbol", pe.tradingSymbol(), "future", false, "price", round2(pp), "expiry", optExp.expiry().toString())
        );
        Map<String, Object> tb = itemizedTaxes(legs, qty, true);
        double grossRs = edgePts * qty;
        double charges = ((Number) tb.get("totalCharges")).doubleValue();
        double netCharges = grossRs - charges;
        double tax20 = netCharges > 0 ? netCharges * TAX_RATE : 0;
        double netTax = netCharges - tax20;
        tb.put("grossRs", round2(grossRs));
        tb.put("netBeforeTax", round2(netCharges));
        tb.put("estTax20", round2(tax20));
        tb.put("netAfterTax", round2(netTax));

        List<Map<String, Object>> payoff = new ArrayList<>();
        for (int delta = -120; delta <= 120; delta += 20) {
            payoff.add(Map.of("spot", Math.round(fairSpread + delta), "net", Math.round((edgePts + delta) * qty - charges)));
        }
        String label = longNearFut ? "FUT M1 vs SYNTH M2 @ " + Math.round(k) : "SYNTH M1 @ " + Math.round(k) + " vs FUT M2";
        return buildOpp(idx, "FUT_OPT_CALENDAR", label,
                (longNearFut ? futLeg.expiry() : optExp.expiry()) + " ↔ " + (longNearFut ? optExp.expiry() : futLeg.expiry()),
                qty, dDte, spot, actualSpread, fairSpread, edgePts,
                grossRs, charges, netCharges, netTax, Math.round(spot * qty * 0.065), false,
                "CALENDAR CARRY (3-leg, not risk-free)", legs, tb, payoff, "Final M2−M1 carry pts");
    }

    private Map<String, Object> buildOpp(String sym, String type, String strategy, String expiries, int qty, long days,
                                         double spot, double actualPts, double fairPts, double edgePts,
                                         double grossRs, double charges, double netCharges, double netTax,
                                         double estMargin, boolean locked, String riskNote,
                                         List<Map<String, Object>> legs, Map<String, Object> tb,
                                         List<Map<String, Object>> payoff, String xLabel) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", sym + "|" + type + "|" + strategy + "|" + expiries);
        m.put("symbol", sym);
        m.put("type", type);
        m.put("strategy", strategy);
        m.put("expiries", expiries);
        m.put("lotSize", qty);
        m.put("days", days);
        m.put("spot", round2(spot));
        m.put("actualPts", round2(actualPts));
        m.put("fairPts", round2(fairPts));
        m.put("edgePts", round2(edgePts));
        m.put("grossRs", Math.round(grossRs));
        m.put("chargesRs", Math.round(charges));
        m.put("netAfterCharges", Math.round(netCharges));
        m.put("netAfterTax", Math.round(netTax));
        m.put("estMargin", estMargin);
        m.put("annNetPct", estMargin > 0 && days > 0 ? round2((netCharges / estMargin) * (365.0 / days) * 100.0) : 0.0);
        m.put("locked", locked);
        m.put("riskNote", riskNote);
        m.put("legs", legs);
        m.put("taxBreakdown", tb);
        m.put("payoff", payoff);
        m.put("xLabel", xLabel);
        return m;
    }

    private static boolean bookOk(KiteQuoteClient.Raw q) {
        return q != null && q.bid() > 0 && q.ask() > q.bid() && q.ltp() > 0 && (q.ask() - q.bid()) / q.ltp() <= 0.08;
    }

    private static double numVal(Object v) {
        if (v == null) return 0.0;
        return v instanceof Number n ? n.doubleValue() : Double.parseDouble(String.valueOf(v));
    }

    private static double round2(double v) {
        return Double.isFinite(v) ? Math.round(v * 100.0) / 100.0 : 0.0;
    }
}
