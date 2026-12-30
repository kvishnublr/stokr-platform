package com.stokr.buyback;

import com.stokr.arbitrage.FuturesInstrument;
import com.stokr.arbitrage.KiteInstruments;
import com.stokr.core.data.KiteQuoteClient;
import com.stokr.marketdata.MarketCalendar;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.sql.Date;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Buyback tracker: tender offers with where each stands (buy day ahead, missed, holding, settled), the small-shareholder plan
 * at the live price while it can still be entered, automatic paper positions, and a replay of past offers on real prices.
 * Paper only; offers are entered by the admin (no automatic feed) and marked verified once checked.
 */
@Slf4j
@RestController
@RequiredArgsConstructor
public class BuybackController {

    private final JdbcTemplate jdbc;
    private final KiteQuoteClient quotes;
    private final KiteInstruments instruments;
    private final BuybackService service;

    @GetMapping("/api/buybacks")
    public Map<String, Object> list() {
        LocalDate today = LocalDate.now(MarketCalendar.IST);
        List<Map<String, Object>> offers = jdbc.queryForList("SELECT * FROM buyback_offers ORDER BY COALESCE(record_date, DATE '2999-01-01') DESC, id DESC");
        List<String> keys = offers.stream().map(o -> o.get("exchange") + ":" + o.get("symbol")).distinct().toList();
        Map<String, KiteQuoteClient.Raw> q = Map.of();
        String quoteError = null;
        try {
            if (!keys.isEmpty()) q = quotes.quotes(keys);
        } catch (Exception e) {
            quoteError = e.getMessage();
        }
        Map<String, FuturesInstrument> fut = new LinkedHashMap<>();
        try {
            for (FuturesInstrument f : instruments.stockFutures(today)) fut.merge(f.name(), f, (a, b) -> a.expiry().isBefore(b.expiry()) ? a : b);
        } catch (Exception e) {
            log.debug("futures list: {}", e.getMessage());
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map<String, Object> o : offers) {
            Map<String, Object> v = new LinkedHashMap<>(o);
            KiteQuoteClient.Raw r = q.get(o.get("exchange") + ":" + o.get("symbol"));
            double bb = ((Number) o.get("buyback_price")).doubleValue();
            LocalDate rec = BuybackService.date(o.get("record_date")), close = BuybackService.date(o.get("close_date")), pay = BuybackService.date(o.get("payout_date"));
            List<Map<String, Object>> paper = paperRows(((Number) o.get("id")).longValue(), r, bb, o);
            String paperStatus = paper.isEmpty() ? null : (String) paper.get(paper.size() - 1).get("status");
            String phase = BuybackCalculator.phase(today, rec, BuybackCalculator.sellDay(close, pay), paperStatus);
            v.put("phase", phase);
            v.put("buyBy", rec == null ? null : BuybackCalculator.buyBy(rec).toString());
            LocalDate sell = BuybackCalculator.sellDay(close, pay);
            v.put("sellDay", sell == null ? null : sell.toString());
            v.put("ltp", r == null ? null : r.ltp());
            // the plan at today's price only while the offer can still be entered and buyback_price is verified (> 0)
            if (bb > 0 && r != null && r.ltp() > 0 && ("BEFORE".equals(phase) || "BUY_DAY".equals(phase) || "DATES_MISSING".equals(phase))) {
                v.put("calc", BuybackCalculator.evaluate(r.ask() > 0 ? r.ask() : r.ltp(), bb, BuybackService.dbl(o.get("entitlement_small")),
                        BuybackService.dbl(o.get("est_acceptance_small")), today, rec, close, pay));
            }
            FuturesInstrument f = fut.get((String) o.get("symbol"));
            if (f != null && r != null && r.ltp() > 0) {
                int n = BuybackCalculator.shares(r.ltp());
                v.put("hedge", Map.of("future", f.tradingSymbol(), "lotSize", f.lotSize(), "possible", n >= f.lotSize(),
                        "why", n >= f.lotSize() ? "the holding covers at least one futures lot" : "one futures lot (" + f.lotSize() + " shares) is larger than a 2-lakh holding (" + n + " shares)"));
            } else {
                v.put("hedge", Map.of("possible", false, "why", "no stock futures on this share"));
            }
            v.put("paper", paper);
            rows.add(v);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("offers", rows);
        out.put("quoteError", quoteError);
        out.put("summary", summary());
        out.put("lastRun", service.lastRun());
        out.put("lastSync", service.lastSync());
        out.put("rules", Map.of(
                "smallHolderLimit", BuybackCalculator.SMALL_HOLDER_LIMIT,
                "tax", "Buybacks announced from 1 Apr 2026: capital gains on the gain only (short-term 20% if held under a year). Earlier offers: the whole payout was taxed as dividend. Confirm with a tax adviser before real money.",
                "charges", "STT 0.1% on the buy and on each sale (tender included), stamp 0.015% on the buy, exchange fees, DP charge per sale",
                "acceptance", "Expected: our estimate, never below the entitlement ratio (20% assumed when neither is entered), rest sold 10% lower. Worst: only the entitlement accepted (7% assumed when not entered), rest sold 20% lower. Recent offers: small-holder entitlement 5-18%, final acceptance 17-25%.",
                "auto", "Paper: bought automatically 15:15-15:25 on the last trading day before the record date when the expected case pays; the rest sold on the payout day (or 4 trading days after the tender closes) once the acceptance ratio is entered.",
                "how", "Buy just under 2 lakh worth on the last trading day before the record date, tender all shares, sell the unaccepted ones when they come back."));
        return out;
    }

    /** Paper positions across all offers, for the Positions page: open ones marked to the live price, settled ones booked. */
    @GetMapping("/api/buybacks/paper")
    public Map<String, Object> paper() {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT p.*, o.symbol, o.company, o.exchange, o.buyback_price, o.record_date, o.open_date, o.close_date, o.payout_date,
                       o.entitlement_small, o.est_acceptance_small, o.actual_acceptance, o.verified
                FROM buyback_paper p JOIN buyback_offers o ON o.id = p.offer_id ORDER BY p.buy_date DESC, p.id DESC""");
        List<String> keys = rows.stream().filter(r -> "OPEN".equals(r.get("status"))).map(r -> r.get("exchange") + ":" + r.get("symbol")).distinct().toList();
        Map<String, KiteQuoteClient.Raw> q = Map.of();
        try {
            if (!keys.isEmpty()) q = quotes.quotes(keys);
        } catch (Exception e) {
            log.debug("buyback marks: {}", e.getMessage());
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> v = new LinkedHashMap<>(r);
            if ("OPEN".equals(r.get("status"))) mark(v, q.get(r.get("exchange") + ":" + r.get("symbol")), ((Number) r.get("buyback_price")).doubleValue(), r);
            out.add(v);
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("positions", out);
        m.put("summary", summary());
        m.put("lastRun", service.lastRun());
        m.put("lastSync", service.lastSync());
        return m;
    }

    /** A past (or running) offer replayed on Kite's daily prices: bought at the close before the record date. */
    @GetMapping("/api/buybacks/{id}/check")
    public Map<String, Object> check(@PathVariable long id) {
        Map<String, Object> m = new LinkedHashMap<>(service.check(jdbc.queryForMap("SELECT * FROM buyback_offers WHERE id = ?", id)));
        m.remove("_at");
        return m;
    }

    /**
     * Every offer whose last buy day has passed, replayed on real daily prices (path thinned for a sparkline), with its paper
     * positions: the History tab and its performance numbers.
     */
    @GetMapping("/api/buybacks/history")
    public Map<String, Object> history() {
        LocalDate today = LocalDate.now(MarketCalendar.IST);
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map<String, Object> o : jdbc.queryForList("SELECT * FROM buyback_offers WHERE record_date IS NOT NULL ORDER BY record_date DESC, id DESC")) {
            LocalDate rec = BuybackService.date(o.get("record_date"));
            if (!BuybackCalculator.buyBy(rec).isBefore(today)) continue;
            Map<String, Object> v = new LinkedHashMap<>(o);
            LocalDate sell = BuybackCalculator.sellDay(BuybackService.date(o.get("close_date")), BuybackService.date(o.get("payout_date")));
            List<Map<String, Object>> paper = jdbc.queryForList("SELECT * FROM buyback_paper WHERE offer_id = ? ORDER BY id", o.get("id"));
            v.put("phase", BuybackCalculator.phase(today, rec, sell, paper.isEmpty() ? null : (String) paper.get(paper.size() - 1).get("status")));
            v.put("buyBy", BuybackCalculator.buyBy(rec).toString());
            v.put("sellDay", sell == null ? null : sell.toString());
            v.put("paper", paper);
            Map<String, Object> c = new LinkedHashMap<>(service.check(o));
            c.remove("_at");
            Object path = c.remove("path");
            if (path instanceof List<?> l && !l.isEmpty()) {
                int step = Math.max(1, l.size() / 40);
                List<Object> thin = new ArrayList<>();
                for (int i = 0; i < l.size(); i += step) thin.add(l.get(i));
                if (thin.get(thin.size() - 1) != l.get(l.size() - 1)) thin.add(l.get(l.size() - 1));
                c.put("spark", thin);
            }
            v.put("check", c);
            rows.add(v);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("offers", rows);
        out.put("paper", summary());
        return out;
    }

    /** Add or update an offer (admin). */
    @PostMapping("/api/admin/buybacks")
    public Map<String, Object> save(@RequestBody Map<String, Object> b) {
        Object id = b.get("id");
        Double ent = fraction(b.get("entitlementSmall")), est = fraction(b.get("estAcceptanceSmall")), act = fraction(b.get("actualAcceptance"));
        Object[] vals = {str(b, "symbol").toUpperCase(), str(b, "company"), b.getOrDefault("exchange", "NSE"), num(b.get("buybackPrice")),
                lng(b.get("offerShares")), num(b.get("offerSizeCr")), date(b.get("recordDate")), date(b.get("openDate")), date(b.get("closeDate")),
                date(b.get("payoutDate")), b.get("reservedPct") == null || String.valueOf(b.get("reservedPct")).isBlank() ? 15.0 : num(b.get("reservedPct")), ent,
                est, act, b.getOrDefault("status", "ANNOUNCED"), Boolean.TRUE.equals(b.get("verified")), blank(b.get("sourceUrl")), blank(b.get("notes")), date(b.get("announceDate"))};
        if (num(b.get("buybackPrice")) == null || num(b.get("buybackPrice")) <= 0) throw new IllegalArgumentException("buybackPrice is required");
        if (id == null || String.valueOf(id).isBlank()) {
            jdbc.update("""
                    INSERT INTO buyback_offers (symbol, company, exchange, buyback_price, offer_shares, offer_size_cr, record_date, open_date,
                        close_date, payout_date, reserved_pct, entitlement_small, est_acceptance_small, actual_acceptance, status, verified, source_url, notes,
                        announce_date)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""", vals);
        } else {
            Object[] withId = java.util.Arrays.copyOf(vals, vals.length + 1);
            withId[vals.length] = Long.parseLong(String.valueOf(id));
            jdbc.update("""
                    UPDATE buyback_offers SET symbol=?, company=?, exchange=?, buyback_price=?, offer_shares=?, offer_size_cr=?, record_date=?, open_date=?,
                        close_date=?, payout_date=?, reserved_pct=?, entitlement_small=?, est_acceptance_small=?, actual_acceptance=?, status=?, verified=?,
                        source_url=?, notes=?, announce_date=? WHERE id=?""", withId);
            service.run(false);   // a newly entered acceptance may settle a position whose sell day has passed
        }
        service.clearChecks();
        return Map.of("ok", true);
    }

    /** Enter the published acceptance ratio for small shareholders (admin); settles positions whose sell day has come. */
    @PostMapping("/api/admin/buybacks/{id}/result")
    public Map<String, Object> result(@PathVariable long id, @RequestBody Map<String, Object> b) {
        Double acc = fraction(b.get("acceptance"));
        if (acc == null || acc <= 0 || acc > 1) throw new IllegalArgumentException("acceptance must be between 0 and 1 (or 0-100%)");
        jdbc.update("UPDATE buyback_offers SET actual_acceptance = ? WHERE id = ?", acc, id);
        service.clearChecks();
        return Map.of("ok", true, "run", service.run(false));
    }

    /** Take a paper position now at the ask (admin), only while the offer can still be entered. */
    @PostMapping("/api/admin/buybacks/{id}/paper")
    public Map<String, Object> takePaper(@PathVariable long id) {
        Map<String, Object> o = jdbc.queryForMap("SELECT * FROM buyback_offers WHERE id = ?", id);
        LocalDate today = LocalDate.now(MarketCalendar.IST), rec = BuybackService.date(o.get("record_date"));
        if (rec == null || today.isAfter(BuybackCalculator.buyBy(rec))) return Map.of("ok", false, "error", "the last day to buy has passed");
        Integer open = jdbc.queryForObject("SELECT COUNT(*) FROM buyback_paper WHERE offer_id = ? AND status IN ('OPEN','SETTLED')", Integer.class, id);
        if (open != null && open > 0) return Map.of("ok", false, "error", "already holding this offer on paper");
        jdbc.update("DELETE FROM buyback_paper WHERE offer_id = ? AND status = 'SKIPPED'", id);
        return Map.of("ok", true, "result", service.buy(o, today, "MANUAL"));
    }

    /** Settle a paper position by hand (admin): accepted shares and the price the rest were sold at. */
    @PostMapping("/api/admin/buybacks/paper/{pid}/settle")
    public Map<String, Object> settle(@PathVariable long pid, @RequestBody Map<String, Object> b) {
        Map<String, Object> p = jdbc.queryForMap("SELECT * FROM buyback_paper WHERE id = ?", pid);
        Map<String, Object> o = jdbc.queryForMap("SELECT * FROM buyback_offers WHERE id = ?", p.get("offer_id"));
        int n = ((Number) p.get("shares")).intValue();
        Double accShares = num(b.get("acceptedShares")), acc = fraction(b.get("acceptance"));
        double a = acc != null ? acc : accShares != null && n > 0 ? Math.min(1, accShares / n) : 0;
        double exit = num(b.get("exitPrice")) == null ? ((Number) p.get("buy_price")).doubleValue() : num(b.get("exitPrice"));
        return Map.of("ok", true, "result", service.settle(o, p, a, exit, "settled by hand, rest at " + exit));
    }

    /** Run the buy/settle check now (admin): buys due today regardless of the time window, settles what is due. */
    @PostMapping("/api/admin/buybacks/run")
    public Map<String, Object> run() {
        return Map.of("ok", true, "done", service.run(true));
    }

    /** Trigger official NSE Corporate Actions + Announcements buyback sync now (admin, read-only). */
    @PostMapping("/api/admin/buybacks/sync")
    public Map<String, Object> sync() {
        return Map.of("ok", true, "sync", service.syncNse());
    }

    private List<Map<String, Object>> paperRows(long offerId, KiteQuoteClient.Raw r, double bb, Map<String, Object> o) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> p : jdbc.queryForList("SELECT * FROM buyback_paper WHERE offer_id = ? ORDER BY id", offerId)) {
            Map<String, Object> v = new LinkedHashMap<>(p);
            if ("OPEN".equals(p.get("status")) && bb > 0) mark(v, r, bb, o);
            out.add(v);
        }
        return out;
    }

    /** Live mark of an open position: settled now at the plan's acceptance (actual once entered), the rest at the bid. */
    private static void mark(Map<String, Object> v, KiteQuoteClient.Raw r, double bb, Map<String, Object> o) {
        if (r == null || r.ltp() <= 0 || bb <= 0) return;
        int n = ((Number) v.get("shares")).intValue();
        double buy = ((Number) v.get("buy_price")).doubleValue();
        Double actual = BuybackService.dbl(o.get("actual_acceptance"));
        double acc = actual != null ? actual : BuybackCalculator.baseAcceptance(BuybackService.dbl(o.get("entitlement_small")), BuybackService.dbl(o.get("est_acceptance_small")));
        double px = r.bid() > 0 ? r.bid() : r.ltp();
        BuybackCalculator.Scenario s = BuybackCalculator.settle("mark", n, buy, bb, acc, px);
        BuybackCalculator.Scenario w = BuybackCalculator.settle("worst", n, buy, bb, BuybackCalculator.floorAcceptance(BuybackService.dbl(o.get("entitlement_small"))), px * 0.9);
        v.put("ltp", r.ltp());
        v.put("markNet", s.net());
        v.put("markAcceptance", acc);
        v.put("markAcceptanceActual", actual != null);
        v.put("worstFromHere", w.net());
    }

    private Map<String, Object> summary() {
        Map<String, Object> s = new LinkedHashMap<>(jdbc.queryForMap("""
                SELECT COUNT(*) FILTER (WHERE status = 'OPEN') AS open, COUNT(*) FILTER (WHERE status = 'SETTLED') AS settled,
                       COUNT(*) FILTER (WHERE status = 'SKIPPED') AS skipped,
                       COALESCE(SUM(net) FILTER (WHERE status = 'SETTLED'), 0) AS net,
                       COUNT(*) FILTER (WHERE status = 'SETTLED' AND net > 0) AS wins,
                       COALESCE(SUM(shares * buy_price) FILTER (WHERE status = 'OPEN'), 0) AS capital_in_use
                FROM buyback_paper"""));
        return s;
    }

    /** A ratio entered as 0.42 or as 42 (%). */
    static Double fraction(Object v) {
        Double d = num(v);
        if (d == null) return null;
        return d > 1 ? d / 100 : d;
    }

    private static Object blank(Object v) {
        return v == null || String.valueOf(v).isBlank() ? null : v;
    }

    private static String str(Map<String, Object> b, String k) {
        Object v = b.get(k);
        if (v == null || String.valueOf(v).isBlank()) throw new IllegalArgumentException(k + " is required");
        return String.valueOf(v).trim();
    }

    private static Double num(Object v) {
        if (v == null || String.valueOf(v).isBlank()) return null;
        return v instanceof Number n ? n.doubleValue() : Double.parseDouble(String.valueOf(v));
    }

    private static Long lng(Object v) {
        Double d = num(v);
        return d == null ? null : d.longValue();
    }

    private static Date date(Object v) {
        return v == null || String.valueOf(v).isBlank() ? null : Date.valueOf(LocalDate.parse(String.valueOf(v).substring(0, 10)));
    }
}
