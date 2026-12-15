package com.stokr.mispricing;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stokr.core.live.CoreSettings;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.Date;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * The monitor's live PAPER position book. A paper execution becomes a position only if it is valid (same checks as
 * {@link PaperBook}), clears the minimum net at the fill, no position on that strike/expiry is open, and its Zerodha
 * margin fits in the risk capital. Every check after that values unwinding now against holding to expiry
 * ({@link PositionBook}); when unwinding is better by {@code unwind-min-gain} on fresh quotes for {@code confirmMs}, it is
 * re-priced {@code execDelayMs} later and closed if still better than holding. Margin is freed on close. Never trades.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PaperPositions {

    static final double FALLBACK_MARGIN_PER_LOT = 70_000;

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final CoreSettings coreSettings;
    private final KiteMargins margins;

    @Value("${stokr.mispricing.unwind-min-gain:200}")
    double unwindMinGain;
    @Value("${stokr.mispricing.positions-enabled:true}")
    boolean enabled;
    /** Capital rotation: when margin is full, close an open position early for a better new trade. */
    @Value("${stokr.mispricing.rotation-enabled:true}")
    boolean rotation;
    /** A swap must add at least this many rupees over holding (covers the slippage the paper fill cannot see). */
    @Value("${stokr.mispricing.swap-min-gain:300}")
    double swapMinGain;

    /** Capital the reversal book may tie up (its slice of the plan), never more than the risk capital. */
    @Value("${stokr.mispricing.reversal-capital:300000}")
    double reversalCapital = 300000;
    /** A new reversal must lock at least this return a year on the margin it blocks (liquid funds pay about 6.5%). */
    @Value("${stokr.mispricing.min-annual-return:0.10}")
    double minAnnualReturn = 0.10;

    private List<PositionBook.Position> open;          // loaded lazily
    private final Map<Long, Long> unwindSeenMs = new HashMap<>();
    private final Map<Long, Long> unwindDueMs = new HashMap<>();
    private final Map<Long, PositionBook.Unwind> lastUnwind = new HashMap<>();
    private final Map<Long, Double> bestUnwind = new HashMap<>();
    private double marginPerLot = 0;
    private long marginAt = 0;
    private String marginSource = "estimate";

    // ------------------------------------------------------------------ state

    synchronized List<PositionBook.Position> open() {
        if (open == null) open = load();
        return open;
    }

    double capital() {
        double risk = coreSettings.risk().capital();
        return reversalCapital > 0 ? Math.min(risk, reversalCapital) : risk;
    }

    /** Yearly return of locking {@code cashPerLot} on {@code marginPerLot} from {@code at} until 15:30 on expiry. */
    static double annualReturn(double cashPerLot, double marginPerLot, LocalDateTime at, LocalDate expiry) {
        double days = Math.max(1, java.time.Duration.between(at, expiry.atTime(15, 30)).toMinutes() / 1440.0);
        return marginPerLot > 0 ? cashPerLot / marginPerLot * 365 / days : 0;
    }

    synchronized double marginPerLot() {
        return marginPerLot > 0 ? marginPerLot : FALLBACK_MARGIN_PER_LOT;
    }

    synchronized String marginSource() {
        return marginSource;
    }

    synchronized double marginUsed() {
        return open().stream().mapToDouble(PositionBook.Position::margin).sum();
    }

    /** Zerodha's final margin for a 1-lot reversal, refreshed at most every 30 minutes. */
    synchronized void refreshMargin(Supplier<List<KiteMargins.Order>> sample) {
        long now = System.currentTimeMillis();
        if (marginPerLot > 0 && now - marginAt < 30 * 60_000) return;
        marginAt = now;   // also throttles failures
        try {
            List<KiteMargins.Order> legs = sample.get();
            if (legs.isEmpty()) return;
            Object f = margins.basket(legs).get("final");
            if (f instanceof Number n && n.doubleValue() > 0) {
                marginPerLot = n.doubleValue();
                marginSource = "zerodha";
            }
        } catch (Exception e) {
            log.debug("margin refresh failed: {}", e.getMessage());
        }
    }

    /** Symbols whose quotes the monitor must stream for the open positions. */
    synchronized List<String> symbols() {
        List<String> s = new ArrayList<>();
        for (PositionBook.Position p : open()) for (PositionBook.Leg l : p.legs()) s.add(l.symbol());
        return s;
    }

    // ------------------------------------------------------------------ entries

    /**
     * Called for every paper execution. Returns the position opened, or null with the reason logged in the live view.
     */
    synchronized PositionBook.Position onExecution(long tradeId, Detection d, String description, LocalDateTime detectedAt, LocalDateTime at,
                                                   long delayMs, int lotsFilled, double realized, String status, List<PaperBook.Leg> legs,
                                                   int lot, double minNet, double rate, OptionCosts k) {
        if (!enabled || !Detection.CONVERSION.equals(d.detector())) return null;
        if (!("FILLED".equals(status) || "PARTIAL".equals(status)) || lotsFilled < 1) return null;
        PaperBook.Trade t = new PaperBook.Trade(tradeId, d.detector(), description, detectedAt, at, delayMs, d.lots(), lotsFilled,
                d.netTotal(), realized, status, legs);
        PaperBook.Booked b = PaperBook.check(t, new PaperBook.Settings(capital(), marginPerLot(), lot, rate, 1500, 15), k);
        if (!b.valid() || b.kind() == null) return null;
        // judged on cash at expiry after all charges (no assumed interest on the premium)
        double cash = b.cashAtExpiry() != null ? b.cashAtExpiry() : realized;
        if (cash < minNet) return null;
        if (minAnnualReturn > 0 && b.expiry() != null
                && annualReturn(cash / lotsFilled, marginPerLot(), at, b.expiry()) < minAnnualReturn) return null;
        String key = b.kind() + " " + b.strike() + " " + b.expiry();
        if (open().stream().anyMatch(p -> p.key().equals(key))) return null;
        int fit = (int) Math.floor((capital() - marginUsed()) / marginPerLot());
        int lots = Math.min(lotsFilled, Math.max(0, fit));
        List<PositionBook.Leg> pl = legs.stream().map(l -> new PositionBook.Leg(l.symbol(), l.buy(), l.future(), l.filled())).toList();
        if (lots < 1 || cash * lots / lotsFilled < minNet) {
            // margin full: rotate out of the open position whose early close costs least, if the new trade is worth more
            PositionBook.Swap sw = rotation ? PositionBook.bestSwap(open(), lastUnwind, cash / lotsFilled, lotsFilled, marginPerLot(), capital(),
                    minNet, swapMinGain) : null;
            if (sw == null || !(PositionBook.holdCash(b.kind(), b.strike(), pl, sw.lots(), lot, k) > 0)) return null;
            close(sw.close(), at, sw.unwind(), "SWAPPED", "closed early for a better trade (" + key + " x" + sw.lots() + "): unwind "
                    + Math.round(sw.unwind().net()) + " + new " + Math.round(sw.newNet()) + " vs " + Math.round(sw.close().holdCash()) + " if held, gain "
                    + Math.round(sw.gain()));
            lots = sw.lots();
        }
        double hold = PositionBook.holdCash(b.kind(), b.strike(), pl, lots, lot, k);
        if (!(hold > 0)) return null;
        return insert(tradeId, d.detector(), b.kind(), b.strike(), b.expiry(), lots, lot, pl, at, cash * lots / lotsFilled, hold,
                lots * marginPerLot(), "live");
    }

    private PositionBook.Position insert(Long tradeId, String detector, String kind, int strike, LocalDate expiry, int lots, int lot,
                                         List<PositionBook.Leg> legs, LocalDateTime at, double entryNet, double hold, double margin, String source) {
        List<PositionBook.Position> book = open();   // load before inserting, or the new row would be loaded and added twice
        try {
            Long id = jdbc.queryForObject("""
                            INSERT INTO mispricing_positions (trade_id, detector, kind, strike, expiry, lots, lot, legs, entry_at, entry_net,
                                   hold_cash, margin, status, source) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,'OPEN',?) RETURNING id""", Long.class,
                    tradeId, detector, kind, strike, Date.valueOf(expiry), lots, lot, json.writeValueAsString(legs), Timestamp.valueOf(at),
                    Detectors.round(entryNet), Detectors.round(hold), Detectors.round(margin), source);
            PositionBook.Position p = new PositionBook.Position(id, detector, kind, strike, expiry, lots, lot, legs, at, entryNet, hold, margin);
            book.add(p);
            log.info("paper position opened: {} x{} hold {}", p.key(), lots, Math.round(hold));
            return p;
        } catch (Exception e) {
            log.warn("paper position not saved: {}", e.getMessage());
            return null;
        }
    }

    /**
     * First start only: the book has no rows yet, so carry over the positions the validated replay holds today
     * (taken trades not yet expired), so margin and unwinds start from where the paper record already is.
     */
    synchronized void seedFromHistory(LocalDate today, double rate, Map<String, Double> minNet, OptionCosts k, int lot) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM mispricing_positions", Integer.class);
        if (n != null && n > 0) return;
        List<PaperBook.Trade> trades = new ArrayList<>();
        for (Map<String, Object> r : jdbc.queryForList("""
                SELECT id, detector, description, detected_at, executed_at, delay_ms, lots_seen, lots_filled, expected_net, realized_net, status, legs
                FROM mispricing_trades WHERE day >= ? AND rule = 'fresh-legs' ORDER BY executed_at""", Date.valueOf(today.minusDays(45))))
            trades.add(toTrade(r));
        PaperBook.Result res = PaperBook.run(trades, new PaperBook.Settings(capital(), marginPerLot(), lot, rate, 1500, 15, minNet), k);
        for (PaperBook.Booked b : res.trades()) {
            if (b.bookLots() < 1 || b.expiry() == null || b.expiry().isBefore(today)) continue;
            PaperBook.Trade t = b.trade();
            List<PositionBook.Leg> pl = t.legs().stream().map(l -> new PositionBook.Leg(l.symbol(), l.buy(), l.future(), l.filled())).toList();
            insert(t.id(), t.detector(), b.kind(), b.strike(), b.expiry(), b.bookLots(), lot, pl, t.executedAt(), b.bookNet(),
                    PositionBook.holdCash(b.kind(), b.strike(), pl, b.bookLots(), lot, k), b.bookLots() * marginPerLot(), "replay");
        }
    }

    // ------------------------------------------------------------------ unwinds

    /**
     * One check: value every open position's unwind; confirm, delay and close the ones worth it.
     * {@code quotes} gives the live book by symbol (null when unknown).
     */
    synchronized List<Map<String, Object>> step(LocalDateTime now, long wall, Function<String, PositionBook.Quote> quotes, OptionCosts k,
                                                long confirmMs, long execDelayMs) {
        List<Map<String, Object>> closed = new ArrayList<>();
        for (PositionBook.Position p : new ArrayList<>(open())) {
            if (!now.toLocalDate().isBefore(p.expiry())) continue;   // expiry day: hold into settlement
            PositionBook.Unwind u = PositionBook.unwind(p, quotes, k);
            if (u == null) continue;
            lastUnwind.put(p.id(), u);
            if (u.net() > bestUnwind.getOrDefault(p.id(), Double.NEGATIVE_INFINITY)) {
                bestUnwind.put(p.id(), u.net());
                jdbc.update("UPDATE mispricing_positions SET best_unwind = ?, best_unwind_at = ? WHERE id = ?",
                        Detectors.round(u.net()), Timestamp.valueOf(now), p.id());
            }
            Long due = unwindDueMs.get(p.id());
            if (due != null) {
                if (wall < due) continue;
                unwindDueMs.remove(p.id());
                unwindSeenMs.remove(p.id());
                if (u.sizeOk() && u.net() >= p.holdCash()) closed.add(close(p, now, u, "UNWOUND",
                        "unwound early: " + Math.round(u.net()) + " now vs " + Math.round(p.holdCash()) + " at expiry, margin freed "
                                + Math.round(p.margin())));
                continue;
            }
            if (!PositionBook.worthUnwinding(p, u, unwindMinGain)) {
                unwindSeenMs.remove(p.id());
                continue;
            }
            long first = unwindSeenMs.computeIfAbsent(p.id(), x -> wall);
            // confirmed: better for confirmMs and every leg has a quote newer than when it first looked better
            if (wall - first >= confirmMs && u.oldestQuoteAt() > first) unwindDueMs.put(p.id(), wall + execDelayMs);
        }
        // margin cap: the book may never hold more margin than its slice (positions carried over from before the cap
        // can exceed it). Close the position whose early close gives up the least per rupee of margin freed, until it fits.
        while (marginUsed() > capital() + 1) {
            PositionBook.Position cut = PositionBook.cheapestToCut(open(), lastUnwind, now.toLocalDate());
            if (cut == null) break;
            PositionBook.Unwind u = lastUnwind.get(cut.id());
            closed.add(close(cut, now, u, "TRIMMED", "closed to bring margin within the " + Math.round(capital()) + " cap: unwind "
                    + Math.round(u.net()) + " vs " + Math.round(cut.holdCash()) + " if held, margin freed " + Math.round(cut.margin())));
        }
        return closed;
    }

    /** Positions whose expiry has passed (or today after the close) settle at their locked cash. */
    synchronized void expireDue(LocalDateTime now) {
        if (open == null) return;
        for (PositionBook.Position p : new ArrayList<>(open)) {
            boolean due = now.toLocalDate().isAfter(p.expiry()) || (now.toLocalDate().equals(p.expiry()) && !now.toLocalTime().isBefore(java.time.LocalTime.of(15, 30)));
            if (due) close(p, p.expiry().atTime(15, 30), null, "EXPIRED", "held to expiry, settled at the close");
        }
    }

    private Map<String, Object> close(PositionBook.Position p, LocalDateTime at, PositionBook.Unwind u, String status, String reason) {
        double net = u == null ? p.holdCash() : u.net();
        String exitLegs = null;
        try {
            if (u != null) {
                List<Map<String, Object>> l = new ArrayList<>();
                for (int i = 0; i < p.legs().size(); i++)
                    l.add(Map.of("symbol", p.legs().get(i).symbol(), "exit", u.exitPrices().get(i), "buy", !p.legs().get(i).buy()));
                exitLegs = json.writeValueAsString(l);
            }
            jdbc.update("UPDATE mispricing_positions SET status = ?, exit_at = ?, exit_legs = ?, exit_net = ?, exit_reason = ? WHERE id = ?",
                    status, Timestamp.valueOf(at), exitLegs, Detectors.round(net), reason, p.id());
        } catch (Exception e) {
            log.warn("paper position close not saved: {}", e.getMessage());
        }
        open.remove(p);
        lastUnwind.remove(p.id());
        bestUnwind.remove(p.id());
        log.info("paper position {}: {} net {}", status, p.key(), Math.round(net));
        return Map.of("id", p.id(), "key", p.key(), "status", status, "net", Detectors.round(net));
    }

    /** Live view of the open book for the page. */
    synchronized Map<String, Object> view(LocalDateTime now) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("capital", capital());
        m.put("minAnnualReturnPct", Detectors.round(minAnnualReturn * 100));
        m.put("marginPerLot", Detectors.round(marginPerLot()));
        m.put("marginSource", marginSource);
        m.put("marginUsed", Detectors.round(marginUsed()));
        m.put("unwindMinGain", unwindMinGain);
        List<Map<String, Object>> ps = new ArrayList<>();
        for (PositionBook.Position p : open()) {
            Map<String, Object> v = new LinkedHashMap<>();
            v.put("id", p.id());
            v.put("key", p.key());
            v.put("lots", p.lots());
            v.put("holdCash", Detectors.round(p.holdCash()));
            PositionBook.Unwind u = lastUnwind.get(p.id());
            v.put("unwindNow", u == null ? null : Detectors.round(u.net()));
            v.put("bestUnwind", bestUnwind.containsKey(p.id()) ? Detectors.round(bestUnwind.get(p.id())) : null);
            v.put("unwindAt", Detectors.round(p.holdCash() + unwindMinGain));
            v.put("confirming", unwindSeenMs.containsKey(p.id()) || unwindDueMs.containsKey(p.id()));
            v.put("daysLeft", Detectors.round(PositionBook.daysToExpiry(p, now)));
            ps.add(v);
        }
        m.put("open", ps);
        return m;
    }

    // ------------------------------------------------------------------ persistence

    private List<PositionBook.Position> load() {
        List<PositionBook.Position> out = new ArrayList<>();
        try {
            for (Map<String, Object> r : jdbc.queryForList("SELECT * FROM mispricing_positions WHERE status = 'OPEN' ORDER BY entry_at")) {
                List<PositionBook.Leg> legs = new ArrayList<>();
                for (JsonNode l : json.readTree((String) r.get("legs")))
                    legs.add(new PositionBook.Leg(l.path("symbol").asText(), l.path("buy").asBoolean(), (l.path("future").asBoolean() || l.path("symbol").asText().endsWith("FUT")), l.path("entry").asDouble()));
                out.add(new PositionBook.Position(((Number) r.get("id")).longValue(), (String) r.get("detector"), (String) r.get("kind"),
                        ((Number) r.get("strike")).intValue(), ((Date) r.get("expiry")).toLocalDate(), ((Number) r.get("lots")).intValue(),
                        ((Number) r.get("lot")).intValue(), legs, ((Timestamp) r.get("entry_at")).toLocalDateTime(),
                        ((Number) r.get("entry_net")).doubleValue(), ((Number) r.get("hold_cash")).doubleValue(), ((Number) r.get("margin")).doubleValue()));
            }
        } catch (Exception e) {
            log.warn("paper positions not loaded: {}", e.getMessage());
        }
        return out;
    }

    PaperBook.Trade toTrade(Map<String, Object> r) {
        List<PaperBook.Leg> legs = new ArrayList<>();
        try {
            Object raw = r.get("legs");
            for (JsonNode l : json.readTree(raw == null ? "[]" : raw.toString()))
                legs.add(new PaperBook.Leg(l.path("symbol").asText(), "BUY".equals(l.path("side").asText()), (l.path("future").asBoolean() || l.path("symbol").asText().endsWith("FUT")),
                        l.path("seen").asDouble(), l.path("filled").asDouble(), l.path("ageSeenMs").asLong(-1), l.path("ageFilledMs").asLong(-1)));
        } catch (Exception ignored) {
            // unreadable legs: the checks flag it
        }
        return new PaperBook.Trade(((Number) r.get("id")).longValue(), (String) r.get("detector"), (String) r.get("description"),
                ((Timestamp) r.get("detected_at")).toLocalDateTime(), ((Timestamp) r.get("executed_at")).toLocalDateTime(),
                num(r.get("delay_ms")).longValue(), num(r.get("lots_seen")).intValue(), num(r.get("lots_filled")).intValue(),
                num(r.get("expected_net")).doubleValue(), num(r.get("realized_net")).doubleValue(), (String) r.get("status"), legs);
    }

    private static Number num(Object o) {
        return o instanceof Number n ? n : 0;
    }
}
