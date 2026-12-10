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
 * Buyback tracker: tender offers with the small-shareholder calculator at the live price, the futures-hedge check, and paper
 * positions. Paper only; offers are entered by the admin (no automatic feed yet) and marked verified once checked.
 */
@Slf4j
@RestController
@RequiredArgsConstructor
public class BuybackController {

    private final JdbcTemplate jdbc;
    private final KiteQuoteClient quotes;
    private final KiteInstruments instruments;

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
            if (r != null && r.ltp() > 0) {
                LocalDate rec = o.get("record_date") == null ? null : ((Date) o.get("record_date")).toLocalDate();
                LocalDate pay = o.get("payout_date") == null ? null : ((Date) o.get("payout_date")).toLocalDate();
                Map<String, Object> calc = BuybackCalculator.evaluate(r.ltp(), bb, num(o.get("entitlement_small")), num(o.get("est_acceptance_small")), today, rec, pay);
                v.put("calc", calc);
            }
            FuturesInstrument f = fut.get((String) o.get("symbol"));
            if (f != null && r != null && r.ltp() > 0) {
                int n = BuybackCalculator.shares(r.ltp());
                v.put("hedge", Map.of("future", f.tradingSymbol(), "lotSize", f.lotSize(),
                        "possible", n >= f.lotSize(),
                        "why", n >= f.lotSize() ? "the holding covers at least one futures lot" : "one futures lot (" + f.lotSize() + " shares) is larger than a 2-lakh holding (" + n + " shares)"));
            } else {
                v.put("hedge", Map.of("possible", false, "why", "no stock futures on this share"));
            }
            v.put("paper", jdbc.queryForList("SELECT * FROM buyback_paper WHERE offer_id = ? ORDER BY id", o.get("id")));
            rows.add(v);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("offers", rows);
        out.put("quoteError", quoteError);
        out.put("rules", Map.of(
                "smallHolderLimit", BuybackCalculator.SMALL_HOLDER_LIMIT,
                "tax", "Buybacks announced from 1 Apr 2026: capital gains on the gain only (short-term 20% if held under a year). Earlier offers: the whole payout was taxed as dividend.",
                "charges", "STT 0.1% on the buy and on each sale (tender included), stamp 0.015% on the buy, exchange fees, DP charge per sale",
                "how", "Buy just under 2 lakh worth at least one trading day before the record date, tender all shares, sell the unaccepted ones after the result."));
        return out;
    }

    /** Add or update an offer (admin). */
    @PostMapping("/api/admin/buybacks")
    public Map<String, Object> save(@RequestBody Map<String, Object> b) {
        Object id = b.get("id");
        Object[] vals = {str(b, "symbol").toUpperCase(), str(b, "company"), b.getOrDefault("exchange", "NSE"), num(b.get("buybackPrice")),
                lng(b.get("offerShares")), num(b.get("offerSizeCr")), date(b.get("recordDate")), date(b.get("openDate")), date(b.get("closeDate")),
                date(b.get("payoutDate")), b.get("reservedPct") == null ? 15.0 : num(b.get("reservedPct")), num(b.get("entitlementSmall")),
                num(b.get("estAcceptanceSmall")), num(b.get("actualAcceptance")), b.getOrDefault("status", "ANNOUNCED"),
                Boolean.TRUE.equals(b.get("verified")), b.get("sourceUrl"), b.get("notes")};
        if (id == null) {
            jdbc.update("""
                    INSERT INTO buyback_offers (symbol, company, exchange, buyback_price, offer_shares, offer_size_cr, record_date, open_date,
                        close_date, payout_date, reserved_pct, entitlement_small, est_acceptance_small, actual_acceptance, status, verified, source_url, notes)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""", vals);
        } else {
            Object[] withId = java.util.Arrays.copyOf(vals, vals.length + 1);
            withId[vals.length] = ((Number) id).longValue();
            jdbc.update("""
                    UPDATE buyback_offers SET symbol=?, company=?, exchange=?, buyback_price=?, offer_shares=?, offer_size_cr=?, record_date=?, open_date=?,
                        close_date=?, payout_date=?, reserved_pct=?, entitlement_small=?, est_acceptance_small=?, actual_acceptance=?, status=?, verified=?,
                        source_url=?, notes=? WHERE id=?""", withId);
        }
        return Map.of("ok", true);
    }

    /** Take a paper position: shares just under 2 lakh at the live price (admin). */
    @PostMapping("/api/admin/buybacks/{id}/paper")
    public Map<String, Object> paper(@PathVariable long id) {
        Map<String, Object> o = jdbc.queryForMap("SELECT * FROM buyback_offers WHERE id = ?", id);
        KiteQuoteClient.Raw r = quotes.quotes(List.of(o.get("exchange") + ":" + o.get("symbol"))).get(o.get("exchange") + ":" + o.get("symbol"));
        if (r == null || r.ltp() <= 0) return Map.of("ok", false, "error", "no live price");
        double px = r.ask() > 0 ? r.ask() : r.ltp();
        int n = BuybackCalculator.shares(px);
        jdbc.update("INSERT INTO buyback_paper (offer_id, shares, buy_price, buy_date) VALUES (?,?,?,?)", id, n, px, Date.valueOf(LocalDate.now(MarketCalendar.IST)));
        return Map.of("ok", true, "shares", n, "price", px);
    }

    /** Settle a paper position once the acceptance is known (admin): accepted shares and the price the rest were sold at. */
    @PostMapping("/api/admin/buybacks/paper/{pid}/settle")
    public Map<String, Object> settle(@PathVariable long pid, @RequestBody Map<String, Object> b) {
        Map<String, Object> p = jdbc.queryForMap("SELECT p.*, o.buyback_price FROM buyback_paper p JOIN buyback_offers o ON o.id = p.offer_id WHERE p.id = ?", pid);
        int n = ((Number) p.get("shares")).intValue();
        int acc = Math.min(n, ((Number) b.get("acceptedShares")).intValue());
        double buy = ((Number) p.get("buy_price")).doubleValue(), bb = ((Number) p.get("buyback_price")).doubleValue();
        double exit = num(b.get("exitPrice")) == null ? buy : num(b.get("exitPrice"));
        BuybackCalculator.Scenario s = BuybackCalculator.scenario("actual", n, buy, bb, n == 0 ? 0 : (double) acc / n, buy > 0 ? 1 - exit / buy : 0);
        jdbc.update("UPDATE buyback_paper SET accepted_shares = ?, exit_price = ?, net = ?, status = 'SETTLED' WHERE id = ?", acc, exit, s.net(), pid);
        return Map.of("ok", true, "net", s.net());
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
        return v == null || String.valueOf(v).isBlank() ? null : Date.valueOf(LocalDate.parse(String.valueOf(v)));
    }
}
