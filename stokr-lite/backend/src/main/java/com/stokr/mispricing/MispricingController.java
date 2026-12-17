package com.stokr.mispricing;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stokr.core.live.CoreSettings;
import com.stokr.marketdata.MarketCalendar;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.sql.Date;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Live state and recorded statistics of the paper mispricing monitor. */
@RestController
@RequiredArgsConstructor
public class MispricingController {

    /** Seconds an opportunity must stay open to count as real (every leg has refreshed) and catchable. */
    static final double CATCHABLE_SECONDS = 1.5;

    private final MispricingMonitor monitor;
    private final JdbcTemplate jdbc;
    private final KiteMargins margins;
    private final CoreSettings coreSettings;
    private final PaperPositions positions;
    private final com.stokr.core.data.MarketDataStore bars;
    private final com.stokr.core.data.BhavcopyLoader bhavcopy;
    private final ExpiryBook expiryBook;
    private final KitePositions kitePositions;
    private final ExpiryWatchers expiryWatchers;
    private final CapitalPlan capitalPlan;
    /** Estimated margin to sell one NIFTY option on expiry day, as a share of index notional (SPAN + 2% extra exposure). */
    @org.springframework.beans.factory.annotation.Value("${stokr.mispricing.short-margin-pct:0.14}")
    double shortMarginPct = 0.14;
    /** Balanced settlement plans: the most the book may gain or lose per point of settlement (₹650 = 10 lots fully in the money). */
    @org.springframework.beans.factory.annotation.Value("${stokr.mispricing.balance-max-per-point:650}")
    double balanceMaxPerPoint = 650;
    private final ObjectMapper json = new ObjectMapper();

    /** Zerodha's final margin per reversal lot, refreshed at most every 30 minutes. */
    private volatile double marginPerLot = 0;
    private volatile long marginAt = 0;
    static final double FALLBACK_MARGIN_PER_LOT = 70_000;

    @GetMapping("/api/mispricing/status")
    public Map<String, Object> status() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("mode", "PAPER");
        m.put("live", monitor.live());
        m.put("settings", monitor.settings());
        m.put("summary", summary(7));
        m.put("paper", paper(7));
        return m;
    }

    /** In-memory live state only (no database), cheap enough to poll every second. */
    @GetMapping("/api/mispricing/live")
    public Map<String, Object> live() {
        java.time.ZonedDateTime now = java.time.ZonedDateTime.now(MarketCalendar.IST);
        boolean open = MarketCalendar.isMarketOpen(now);
        Map<String, Object> session = new LinkedHashMap<>();
        session.put("open", open);
        session.put("tradingDay", MarketCalendar.isTradingDay(now.toLocalDate()));
        session.put("secondsLeft", open ? java.time.Duration.between(now, now.toLocalDate().atTime(MarketCalendar.CLOSE).atZone(MarketCalendar.IST)).getSeconds()
                : java.time.Duration.between(now, MarketCalendar.nextOpen(now)).getSeconds());
        return Map.of("live", monitor.live(), "settings", monitor.settings(), "session", session);
    }

    /** Zerodha's margin for a 1-lot reversal at the money (read-only calculator call). */
    @GetMapping("/api/mispricing/margin")
    public Map<String, Object> margin() throws Exception {
        List<KiteMargins.Order> legs = monitor.sampleReversal();
        if (legs.isEmpty()) return Map.of("problem", "monitor has not loaded today's contracts yet");
        Map<String, Object> m = new LinkedHashMap<>(margins.basket(legs));
        m.put("legs", legs);
        return m;
    }

    /** Reversal gap by minute for one day (default: the latest recorded day). */
    @GetMapping("/api/mispricing/gap")
    public Map<String, Object> gapDay(@RequestParam(required = false) String day) {
        LocalDate d = day != null ? LocalDate.parse(day)
                : jdbc.queryForObject("SELECT max(day) FROM mispricing_gap_minutes", LocalDate.class);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("day", d == null ? null : d.toString());
        m.put("minutes", d == null ? List.of() : jdbc.queryForList("""
                SELECT to_char(minute, 'HH24:MI') AS t, gap_mid AS mid, best_exec AS exec, future, spot, days_left
                FROM mispricing_gap_minutes WHERE day = ? ORDER BY minute""", Date.valueOf(d)));
        return m;
    }

    /**
     * Reversal gap per recorded day: is it there every day, and how big against what a trade needs ({@code needPts}).
     * The opening two minutes are left out of the executable figures: on 14 Dec 2026 the 09:15 minute showed a 27.5 pt
     * "executable" edge built from quotes still settling after the pre-open auction.
     */
    @GetMapping("/api/mispricing/gap-history")
    public Map<String, Object> gapHistory(@RequestParam(defaultValue = "120") int days, @RequestParam(defaultValue = "7") double needPts) {
        Date from = Date.valueOf(LocalDate.now(MarketCalendar.IST).minusDays(Math.max(0, days - 1)));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("needPts", needPts);
        m.put("days", jdbc.queryForList("""
                SELECT day, max(expiry) AS expiry, min(days_left) AS days_left, count(*) AS minutes,
                       round((percentile_cont(0.5) WITHIN GROUP (ORDER BY gap_mid))::numeric, 2) AS median,
                       round(min(gap_mid)::numeric, 2) AS low, round(max(gap_mid)::numeric, 2) AS high,
                       round((max(best_exec) FILTER (WHERE minute::time >= '09:17'))::numeric, 2) AS best_exec,
                       count(*) FILTER (WHERE best_exec >= ? AND minute::time >= '09:17') AS minutes_tradeable
                FROM mispricing_gap_minutes WHERE day >= ? GROUP BY day ORDER BY day""", needPts, from));
        return m;
    }

    @GetMapping("/api/mispricing/summary")
    public Map<String, Object> summary(@RequestParam(defaultValue = "7") int days) {
        Date from = Date.valueOf(LocalDate.now(MarketCalendar.IST).minusDays(Math.max(0, days - 1)));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("from", from.toString());
        m.put("catchableSeconds", CATCHABLE_SECONDS);
        m.put("days", jdbc.queryForList("SELECT day, snapshots, errors, last_error FROM mispricing_days WHERE day >= ? ORDER BY day DESC", from));
        m.put("detectors", jdbc.queryForList("""
                SELECT detector, count(*) AS events,
                       count(*) FILTER (WHERE extract(epoch FROM last_at - first_at) >= ?) AS catchable,
                       round(coalesce(sum(best_net) FILTER (WHERE extract(epoch FROM last_at - first_at) >= ?), 0)::numeric) AS catchable_net,
                       round(coalesce(sum(best_net) FILTER (WHERE best_net > 0), 0)::numeric) AS positive_net,
                       count(*) FILTER (WHERE best_net > 0) AS positive,
                       round(avg(best_net)::numeric, 1) AS avg_net,
                       round(max(best_net)::numeric, 1) AS best_net,
                       round((percentile_cont(0.5) WITHIN GROUP (ORDER BY extract(epoch FROM last_at - first_at)))::numeric, 1) AS median_seconds,
                       round(max(extract(epoch FROM last_at - first_at))::numeric) AS max_seconds
                FROM mispricing_events WHERE day >= ? GROUP BY detector ORDER BY detector""", CATCHABLE_SECONDS, CATCHABLE_SECONDS, from));
        m.put("byDay", jdbc.queryForList("""
                SELECT day, detector, count(*) AS events, count(*) FILTER (WHERE extract(epoch FROM last_at - first_at) >= ?) AS catchable,
                       round(coalesce(sum(best_net) FILTER (WHERE extract(epoch FROM last_at - first_at) >= ?), 0)::numeric) AS catchable_net
                FROM mispricing_events WHERE day >= ? GROUP BY day, detector ORDER BY day DESC, detector""", CATCHABLE_SECONDS, CATCHABLE_SECONDS, from));
        return m;
    }

    @GetMapping("/api/mispricing/events")
    public List<Map<String, Object>> events(@RequestParam(defaultValue = "1") int days, @RequestParam(required = false) String detector,
                                            @RequestParam(defaultValue = "false") boolean catchableOnly) {
        Date from = Date.valueOf(LocalDate.now(MarketCalendar.IST).minusDays(Math.max(0, days - 1)));
        return jdbc.queryForList("""
                SELECT id, day, detector, description, first_at, last_at, snapshots, best_net, last_net, best_edge_pts, lots, details,
                       extract(epoch FROM last_at - first_at) AS seconds
                FROM mispricing_events WHERE day >= ? AND (CAST(? AS VARCHAR) IS NULL OR detector = CAST(? AS VARCHAR)) AND extract(epoch FROM last_at - first_at) >= ?
                ORDER BY best_net DESC LIMIT 200""", from, detector, detector, catchableOnly ? CATCHABLE_SECONDS : 0);
    }

    /** Paper executions: what the opportunities actually paid when re-priced after the execution delay. */
    @GetMapping("/api/mispricing/paper")
    public Map<String, Object> paper(@RequestParam(defaultValue = "7") int days) {
        Date from = Date.valueOf(LocalDate.now(MarketCalendar.IST).minusDays(Math.max(0, days - 1)));
        Date today = Date.valueOf(LocalDate.now(MarketCalendar.IST));
        Map<String, Object> m = new LinkedHashMap<>();
        String agg = """
                SELECT count(*) AS trades, count(*) FILTER (WHERE status IN ('FILLED','PARTIAL')) AS filled,
                       count(*) FILTER (WHERE status = 'MISSED') AS missed,
                       round(coalesce(sum(realized_net), 0)::numeric) AS realized,
                       round(coalesce(sum(expected_net), 0)::numeric) AS expected,
                       count(*) FILTER (WHERE realized_net > 0) AS wins, count(*) FILTER (WHERE realized_net < 0) AS losses
                FROM mispricing_trades WHERE day >= ? AND rule = 'fresh-legs'""";
        m.put("today", jdbc.queryForMap(agg, today));
        m.put("period", jdbc.queryForMap(agg, from));
        m.put("byDetector", jdbc.queryForList("""
                SELECT detector, count(*) AS trades, count(*) FILTER (WHERE status IN ('FILLED','PARTIAL')) AS filled,
                       round(coalesce(sum(realized_net), 0)::numeric) AS realized, round(coalesce(sum(expected_net), 0)::numeric) AS expected
                FROM mispricing_trades WHERE day >= ? AND rule = 'fresh-legs' GROUP BY detector ORDER BY detector""", from));
        m.put("byDay", jdbc.queryForList("""
                SELECT day, round(coalesce(sum(realized_net), 0)::numeric) AS realized, count(*) AS trades
                FROM mispricing_trades WHERE day >= ? AND rule = 'fresh-legs' GROUP BY day ORDER BY day""", from));
        return m;
    }

    @GetMapping("/api/mispricing/trades")
    public List<Map<String, Object>> trades(@RequestParam(defaultValue = "1") int days) {
        Date from = Date.valueOf(LocalDate.now(MarketCalendar.IST).minusDays(Math.max(0, days - 1)));
        return jdbc.queryForList("""
                SELECT id, day, detector, description, detected_at, executed_at, delay_ms, lots_seen, lots_filled,
                       expected_net, realized_net, status, legs
                FROM mispricing_trades WHERE day >= ? AND rule = 'fresh-legs' ORDER BY executed_at DESC LIMIT 200""", from);
    }

    /** Today's opportunities for a time chart: when, how much, how long. */
    @GetMapping("/api/mispricing/timeline")
    public List<Map<String, Object>> timeline() {
        return jdbc.queryForList("""
                SELECT detector, description, to_char(first_at, 'HH24:MI:SS') AS at, extract(epoch FROM first_at::time) / 3600 AS hour,
                       round(best_net::numeric) AS net, round(extract(epoch FROM last_at - first_at)::numeric, 1) AS seconds
                FROM mispricing_events WHERE day = ? ORDER BY best_net DESC LIMIT 600""", Date.valueOf(LocalDate.now(MarketCalendar.IST)));
    }

    /**
     * Every paper execution checked and replayed through one account with the risk capital: re-priced from its own
     * leg prices, quotes freshness, market hours, edge plausibility; then taken only if no same strike/expiry is
     * already held and its margin fits. Gives the honest "what ₹capital could actually have locked in" number.
     */
    @GetMapping("/api/mispricing/book")
    public Map<String, Object> book(@RequestParam(defaultValue = "7") int days) {
        Date from = Date.valueOf(LocalDate.now(MarketCalendar.IST).minusDays(Math.max(0, days - 1)));
        List<PaperBook.Trade> trades = new ArrayList<>();
        List<Map<String, Object>> seqRows = new ArrayList<>();
        for (Map<String, Object> r : jdbc.queryForList("""
                SELECT id, detector, description, detected_at, executed_at, delay_ms, lots_seen, lots_filled,
                       expected_net, realized_net, status, legs, seq_status, seq_lots, seq_net, seq_legging, seq_legs, seq_gap_ms
                FROM mispricing_trades WHERE day >= ? AND rule = 'fresh-legs' ORDER BY executed_at LIMIT 2000""", from)) {
            trades.add(toTrade(r));
            if (r.get("seq_status") != null) seqRows.add(r);
        }
        String marginSource = refreshMargin();
        double capital = positions.capital();   // the reversal slice, same as the live paper book
        Map<String, Object> s = monitor.settings();
        double perLot = positions.capitalPerLot(26000, 65);
        PaperBook.Settings ps = new PaperBook.Settings(capital, perLot, 65,
                ((Number) s.getOrDefault("rate", 0.065)).doubleValue(), 1500, 15, monitor.thresholds());
        PaperBook.Result res = PaperBook.run(trades, ps, monitor.costs());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("from", from.toString());
        m.put("settings", ps);
        m.put("marginSource", marginSource);
        m.put("summary", res.summary());
        m.put("byDay", res.byDay());
        m.put("trades", res.trades());
        m.put("sequential", sequential(seqRows));
        return m;
    }

    private String refreshMargin() {
        long now = System.currentTimeMillis();
        if (marginPerLot > 0 && now - marginAt < 30 * 60_000) return "zerodha";
        try {
            List<KiteMargins.Order> legs = monitor.sampleReversal();
            if (!legs.isEmpty()) {
                Object f = margins.basket(legs).get("final");
                if (f instanceof Number n && n.doubleValue() > 0) {
                    marginPerLot = n.doubleValue();
                    marginAt = now;
                    return "zerodha";
                }
            }
        } catch (Exception ignored) {
            // calculator unavailable (logged out / weekend): fall back below
        }
        return marginPerLot > 0 ? "zerodha (cached)" : "estimate";
    }

    PaperBook.Trade toTrade(Map<String, Object> r) {
        List<PaperBook.Leg> legs = new ArrayList<>();
        try {
            Object raw = r.get("legs");
            JsonNode arr = json.readTree(raw == null ? "[]" : raw.toString());
            for (JsonNode l : arr)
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

    /**
     * Live paper positions with early unwind: open ones (with the live unwind value when the market is open) and those
     * closed in the last {@code days}, unwound early or settled at expiry.
     */
    /** The balanced expiry-day settlement book traded on paper: positions with live marks, decisions, payoff, history. */
    @GetMapping("/api/mispricing/expiry-book")
    public Map<String, Object> expiryBook(@RequestParam(required = false) String day, @RequestParam(defaultValue = "NIFTY") String underlying) {
        String up = underlying == null ? "NIFTY" : underlying.toUpperCase();
        String u = expiryWatchers.names().contains(up) ? up : "NIFTY";
        return expiryBook.view(day == null || day.isBlank() ? null : LocalDate.parse(day), u);
    }

    /** The expiry book of one past day replayed three ways: as paper-traded, paying the spread, and under the stricter rules. */
    @GetMapping("/api/mispricing/expiry-book/what-if")
    public Map<String, Object> expiryWhatIf(@RequestParam String day) throws Exception {
        return expiryBook.whatIf(LocalDate.parse(day));
    }

    /** Expiry watchers (SENSEX, BANKEX, BANKNIFTY, FINNIFTY, MIDCPNIFTY): status and a read-only check of their option lists. */
    /** The paper account as one weekly plan: liquid-fund interest, expiry books by index, reversals locked. */
    @GetMapping("/api/mispricing/capital-plan")
    public Map<String, Object> capitalPlan(@RequestParam(defaultValue = "8") int weeks) {
        return capitalPlan.view(Math.max(1, Math.min(52, weeks)));
    }

    @GetMapping({"/api/mispricing/expiry-watchers/status", "/api/mispricing/sensex/status"})
    public Map<String, Object> expiryWatchersStatus() {
        return expiryWatchers.probe();
    }

    /** A day's stored expiry-book decisions re-run through the current rules (nothing written). */
    @GetMapping("/api/mispricing/expiry-book/rerun")
    public Map<String, Object> expiryRerun(@RequestParam String day, @RequestParam(defaultValue = "NIFTY") String underlying,
                                           @RequestParam(defaultValue = "false") boolean plausibleRange,
                                           @RequestParam(required = false) Double minEdgePct,
                                           @RequestParam(required = false) Double worstCaseLimit) {
        return expiryBook.rerun(underlying.toUpperCase(), LocalDate.parse(day), plausibleRange, minEdgePct == null ? null : minEdgePct / 100,
                worstCaseLimit);
    }

    /** Every recorded expiry day replayed under several rule sets (nothing written). */
    @GetMapping("/api/mispricing/expiry-book/backtest")
    public Map<String, Object> expiryBacktest() {
        return expiryBook.backtest();
    }

    /** The real Zerodha account's positions, read-only (admin only: it is the owner's account). */
    @GetMapping("/api/admin/broker/positions")
    public Map<String, Object> brokerPositions() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("liveTrading", false);
        try {
            m.put("positions", kitePositions.net());
            m.put("connected", true);
        } catch (Exception e) {
            m.put("connected", false);
            m.put("error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage().replaceAll("[A-Za-z0-9]{20,}", "…"));
            m.put("positions", List.of());
        }
        return m;
    }

    @GetMapping("/api/mispricing/positions")
    public Map<String, Object> positions(@RequestParam(defaultValue = "30") int days) {
        Date from = Date.valueOf(LocalDate.now(MarketCalendar.IST).minusDays(Math.max(0, days - 1)));
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT id, trade_id, detector, kind, strike, expiry, lots, lot, legs, entry_at, entry_net, hold_cash, margin, status,
                       exit_at, exit_legs, exit_net, exit_reason, best_unwind, best_unwind_at, source
                FROM mispricing_positions WHERE status = 'OPEN' OR exit_at >= ? ORDER BY entry_at DESC LIMIT 500""", from);
        double realized = 0, holdOfClosed = 0, openHold = 0, marginDays = 0, blockedDaysAll = 0;
        long nowMs = System.currentTimeMillis();
        int unwound = 0, expired = 0, swapped = 0;
        for (Map<String, Object> r : rows) {
            String st = (String) r.get("status");
            double hold = ((Number) r.get("hold_cash")).doubleValue();
            Timestamp ea = (Timestamp) r.get("entry_at"), xa = (Timestamp) r.get("exit_at");
            // stored as IST wall time: compare in the same frame
            long entryMs = ea.toLocalDateTime().atZone(MarketCalendar.IST).toInstant().toEpochMilli();
            long endMs = xa != null ? xa.toLocalDateTime().atZone(MarketCalendar.IST).toInstant().toEpochMilli() : nowMs;
            blockedDaysAll += ((Number) r.get("margin")).doubleValue() * Math.max(0, endMs - entryMs) / 86_400_000.0;
            if ("OPEN".equals(st)) {
                openHold += hold;
                continue;
            }
            realized += ((Number) r.get("exit_net")).doubleValue();
            holdOfClosed += hold;
            if ("UNWOUND".equals(st) || "SWAPPED".equals(st) || "TRIMMED".equals(st)) unwound++;
            else expired++;
            if ("SWAPPED".equals(st)) swapped++;
            Timestamp a = (Timestamp) r.get("entry_at"), b = (Timestamp) r.get("exit_at");
            marginDays += ((Number) r.get("margin")).doubleValue() * Math.max(0, b.getTime() - a.getTime()) / 86_400_000.0;
        }
        Map<String, Object> sum = new LinkedHashMap<>();
        sum.put("realized", PaperBook.round(realized));
        sum.put("holdValueOfClosed", PaperBook.round(holdOfClosed));
        sum.put("gainFromUnwinding", PaperBook.round(realized - holdOfClosed));
        sum.put("openLockedAtExpiry", PaperBook.round(openHold));
        sum.put("unwound", unwound);
        sum.put("expired", expired);
        sum.put("swapped", swapped);
        double liquidRate = ((Number) monitor.settings().getOrDefault("rate", 0.065)).doubleValue();
        sum.put("liquidRatePct", PaperBook.round(liquidRate * 100));
        sum.put("liquidInterestOnBlockedMargin", PaperBook.round(blockedDaysAll * liquidRate / 365));
        sum.put("annualReturnOnMarginPct", marginDays > 0 ? PaperBook.round(realized / marginDays * 365 * 100) : null);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("from", from.toString());
        m.put("book", positions.view(java.time.LocalDateTime.now(MarketCalendar.IST)));
        m.put("summary", sum);
        m.put("positions", rows);
        return m;
    }

    /**
     * The leg-by-leg paper fill next to the simultaneous one, for the trades that have both: per trade by id, and totals
     * (how much of the simultaneous result survives when legs go one after another).
     */
    Map<String, Object> sequential(List<Map<String, Object>> rows) {
        Map<String, Object> byId = new LinkedHashMap<>();
        double seq = 0, sim = 0, legging = 0;
        int n = 0, full = 0, missed = 0, worse = 0;
        for (Map<String, Object> r : rows) {
            Map<String, Object> v = new LinkedHashMap<>();
            v.put("status", r.get("seq_status"));
            v.put("lots", r.get("seq_lots"));
            v.put("net", r.get("seq_net"));
            v.put("leggingLoss", r.get("seq_legging"));
            v.put("gapMs", r.get("seq_gap_ms"));
            try {
                v.put("legs", json.readTree(String.valueOf(r.get("seq_legs"))));
            } catch (Exception e) {
                v.put("legs", List.of());
            }
            byId.put(String.valueOf(r.get("id")), v);
            n++;
            double sn = num(r.get("seq_net")).doubleValue(), rn = num(r.get("realized_net")).doubleValue();
            seq += sn;
            sim += rn;
            legging += num(r.get("seq_legging")).doubleValue();
            if ("FILLED".equals(r.get("seq_status"))) full++;
            if ("MISSED".equals(r.get("seq_status")) || "NO_PRICE".equals(r.get("seq_status"))) missed++;
            if (sn < rn - 1) worse++;
        }
        Map<String, Object> sum = new LinkedHashMap<>();
        sum.put("trades", n);
        sum.put("simultaneousNet", PaperBook.round(sim));
        sum.put("sequentialNet", PaperBook.round(seq));
        sum.put("leggingLoss", PaperBook.round(legging));
        sum.put("keptPct", sim > 0 ? PaperBook.round(seq / sim * 100) : null);
        sum.put("allLegsFilled", full);
        sum.put("missed", missed);
        sum.put("worse", worse);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("summary", sum);
        m.put("byTrade", byId);
        return m;
    }

    /**
     * Live mark of every filled trade that has not expired: what closing all its legs right now at the live bid/ask
     * would leave after entry and exit charges ("if closed now"), next to the cash it locks if held to expiry. Contracts
     * not yet streamed are subscribed so the next call can mark them.
     */
    @GetMapping("/api/mispricing/marks")
    public Map<String, Object> marks(@RequestParam(defaultValue = "7") int days) {
        Date from = Date.valueOf(LocalDate.now(MarketCalendar.IST).minusDays(Math.max(0, days - 1)));
        LocalDate today = LocalDate.now(MarketCalendar.IST);
        OptionCosts k = monitor.costs();
        Map<String, Object> s = monitor.settings();
        PaperBook.Settings ps = new PaperBook.Settings(coreSettings.risk().capital(), FALLBACK_MARGIN_PER_LOT, 65,
                ((Number) s.getOrDefault("rate", 0.065)).doubleValue(), 1500, 15);
        Map<String, Object> out = new LinkedHashMap<>();
        java.util.Set<String> want = new java.util.LinkedHashSet<>();
        for (Map<String, Object> r : jdbc.queryForList("""
                SELECT id, detector, description, detected_at, executed_at, delay_ms, lots_seen, lots_filled,
                       expected_net, realized_net, status, legs
                FROM mispricing_trades WHERE day >= ? AND rule = 'fresh-legs' AND status IN ('FILLED','PARTIAL') AND lots_filled > 0
                ORDER BY executed_at DESC LIMIT 300""", from)) {
            PaperBook.Trade t = toTrade(r);
            PaperBook.Booked b = PaperBook.check(t, ps, k);
            if (b.kind() == null || b.expiry() == null || b.expiry().isBefore(today)) continue;
            List<PositionBook.Leg> legs = t.legs().stream().map(l -> new PositionBook.Leg(l.symbol(), l.buy(), l.future(), l.filled())).toList();
            legs.forEach(l -> want.add(l.symbol()));
            PositionBook.Position p = new PositionBook.Position(t.id(), t.detector(), b.kind(), b.strike(), b.expiry(), t.lotsFilled(), 65, legs,
                    t.executedAt(), t.realizedNet(), b.cashAtExpiry() == null ? 0 : b.cashAtExpiry(), 0);
            PositionBook.Unwind u = PositionBook.unwind(p, monitor::liveQuote, k);
            Map<String, Object> v = new LinkedHashMap<>();
            v.put("closeNow", u == null ? null : PaperBook.round(u.net()));
            v.put("sizeOk", u != null && u.sizeOk());
            v.put("quotesAt", u == null || u.oldestQuoteAt() == Long.MAX_VALUE ? null : u.oldestQuoteAt());
            v.put("exitPrices", u == null ? null : u.exitPrices());
            out.put(String.valueOf(t.id()), v);
        }
        monitor.watchSymbols(want);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("asOf", System.currentTimeMillis());
        m.put("live", monitor.live().get("state"));
        m.put("marks", out);
        return m;
    }

    /**
     * Expiry-day study. (1) Settlement-window trades scored at the actual settlement (NIFTY minute-close average
     * 15:00-15:29). (2) Gaps and paper fills on days where the contract expires that same day (settles at 15:30, so no exit
     * order and no exit costs) against all other days, per detector.
     */
    /** Settlement as it could be projected at {@code at}: closes of the window minutes already finished, the latest index for the rest. */
    static double projectedSettlement(List<com.stokr.core.model.Bar> bars, java.time.LocalTime at, double fallback) {
        double fixed = 0, last = Double.NaN;
        int n = 0;
        for (com.stokr.core.model.Bar b : bars) {
            java.time.LocalTime bt = b.time().toLocalTime();
            if (bt.plusMinutes(1).isAfter(at)) break;          // that minute had not closed yet
            last = b.close();
            if (!bt.isBefore(java.time.LocalTime.of(15, 0)) && bt.isBefore(java.time.LocalTime.of(15, 30))) {
                fixed += b.close();
                n++;
            }
        }
        if (Double.isNaN(last)) return fallback;
        return (fixed + (30 - n) * last) / 30;
    }

    @GetMapping("/api/mispricing/expiry-study")
    public Map<String, Object> expiryStudy(@RequestParam(defaultValue = "30") int days) {
        Date from = Date.valueOf(LocalDate.now(MarketCalendar.IST).minusDays(Math.max(0, days - 1)));
        OptionCosts k = monitor.costs();
        Map<String, Object> m = new LinkedHashMap<>();

        // (1) settlement window: distinct trades (first per option and side per day) scored at the official settlement
        Map<LocalDate, Double> settle = new java.util.TreeMap<>();
        Map<LocalDate, String> source = new java.util.TreeMap<>();
        List<ExpiryStudy.Item> items = new ArrayList<>();
        int raw = 0;
        for (Map<String, Object> r : jdbc.queryForList("""
                SELECT id, day, description, executed_at, lots_seen, lots_filled, expected_net, realized_net, status, legs
                FROM mispricing_trades WHERE day >= ? AND detector = 'SETTLEMENT' AND rule = 'fresh-legs' AND lots_filled > 0
                ORDER BY executed_at""", from)) {
            raw++;
            LocalDate day = ((Date) r.get("day")).toLocalDate();
            Double s = settle.computeIfAbsent(day, d -> {
                Double proxy = ExpiryStudy.settlementAverage(bars.minuteBars("NIFTY_50", d.atTime(14, 59), d.atTime(15, 31)));
                Double official = officialSettlement(d, proxy);
                if (official != null) {
                    source.put(d, "NSE bhavcopy");
                    return official;
                }
                source.put(d, "minute-close average (bhavcopy not loaded yet)");
                LocalDate today0 = LocalDate.now(MarketCalendar.IST);
                boolean published = d.isBefore(today0) || (d.equals(today0) && java.time.LocalTime.now(MarketCalendar.IST).isAfter(java.time.LocalTime.of(18, 0)));
                if (published) bhavcopy.start(d, d);   // NSE publishes in the evening; loads in the background, the next call uses it
                return proxy;
            });
            if (s == null) continue;
            PaperBook.Trade t = toTrade(withDetector(r));
            if (t.legs().isEmpty()) continue;
            ExpiryStudy.Scored sc = ExpiryStudy.score(t.description(), t.legs().get(0).filled(), t.lotsFilled(), 65, s, k);
            if (sc == null) continue;
            items.add(new ExpiryStudy.Item(day, t.executedAt(), t.description(), sc.buy(), sc.strike(), sc.type(), sc.price(), t.lotsFilled(), s));
        }
        double capital = coreSettings.risk().capital();
        List<Map<String, Object>> dayRows = new ArrayList<>();
        for (Map.Entry<LocalDate, Double> e : settle.entrySet()) {
            LocalDate d = e.getKey();
            List<ExpiryStudy.Item> dayAll = items.stream().filter(i -> i.day().equals(d)).toList();
            List<ExpiryStudy.Item> di = firstPerOption(dayAll, java.time.LocalTime.of(15, 0), java.time.LocalTime.of(15, 31));
            Map<String, Object> v = new LinkedHashMap<>();
            v.put("day", d.toString());
            v.put("settlement", e.getValue() == null ? null : PaperBook.round(e.getValue()));
            v.put("source", source.get(d));
            v.put("distinct", di.size());
            // the index in the settlement window: each minute's close and the running average so far
            List<Map<String, Object>> path = new ArrayList<>();
            double run = 0;
            int nb = 0;
            for (com.stokr.core.model.Bar b : bars.minuteBars("NIFTY_50", d.atTime(14, 55), d.atTime(15, 31))) {
                java.time.LocalTime bt = b.time().toLocalTime();
                if (!bt.isBefore(java.time.LocalTime.of(15, 0)) && bt.isBefore(java.time.LocalTime.of(15, 30))) {
                    run += b.close();
                    nb++;
                }
                path.add(Map.of("t", bt.toString(), "close", b.close(), "runningAvg", nb == 0 ? 0 : PaperBook.round(run / nb), "minutesIn", nb));
            }
            v.put("path", path);
            double all = 0, lo = 0, hi = 0;
            int wins = 0, buys = 0;
            for (ExpiryStudy.Item i : di) {
                double net = ExpiryStudy.score(i.description(), i.filled(), i.lots(), 65, i.settlement(), k).net();
                all += net;
                lo += ExpiryStudy.score(i.description(), i.filled(), i.lots(), 65, i.settlement() - 2, k).net();
                hi += ExpiryStudy.score(i.description(), i.filled(), i.lots(), 65, i.settlement() + 2, k).net();
                if (net > 0) wins++;
                if (i.buy() == "CE".equals(i.type())) buys++;   // bought calls / sold puts = betting settlement higher
            }
            v.put("wins", wins);
            v.put("netAllLots", PaperBook.round(all));
            v.put("ifSettlement2ptsLower", PaperBook.round(lo));
            v.put("ifSettlement2ptsHigher", PaperBook.round(hi));
            v.put("betHigherShare", di.isEmpty() ? null : PaperBook.round(100.0 * buys / di.size()));
            // entry-time buckets: later = more of the average already fixed
            List<Map<String, Object>> buckets = new ArrayList<>();
            for (int[] w : new int[][]{{0, 10}, {10, 20}, {20, 30}}) {
                List<ExpiryStudy.Item> bi = firstPerOption(dayAll, java.time.LocalTime.of(15, w[0]), java.time.LocalTime.of(15, w[1] == 30 ? 30 : w[1]).plusSeconds(w[1] == 30 ? 60 : 0));
                double bn = 0, worst = 0;
                int bw = 0;
                for (ExpiryStudy.Item i : bi) {
                    double net = ExpiryStudy.score(i.description(), i.filled(), i.lots(), 65, i.settlement(), k).net();
                    bn += net;
                    worst = Math.min(worst, net);
                    if (net > 0) bw++;
                }
                buckets.add(Map.of("window", String.format("15:%02d-15:%02d", w[0], w[1]), "trades", bi.size(), "wins", bw,
                        "net", PaperBook.round(bn), "worst", PaperBook.round(worst)));
            }
            v.put("byEntryTime", buckets);
            // what the capital could actually have taken
            List<Map<String, Object>> plans = new ArrayList<>();
            // settlement as projected at each entry: minutes already closed, the index at that moment for the rest
            List<com.stokr.core.model.Bar> dayBars = bars.minuteBars("NIFTY_50", d.atTime(14, 50), d.atTime(15, 31));
            java.util.function.ToDoubleFunction<ExpiryStudy.Item> projectedAt = it -> projectedSettlement(dayBars, it.at().toLocalTime(), it.settlement());
            for (String[] c : new String[][]{{"from1500", "15:00", "15:31", "all", "From 15:00 · buys and sells"}, {"from1515", "15:15", "15:31", "all", "From 15:15 · buys and sells"},
                    {"mid1510buy", "15:10", "15:20", "buy", "15:10-15:20 · buys only"}, {"from1510buy", "15:10", "15:31", "buy", "From 15:10 · buys only"},
                    {"mid1510bal", "15:10", "15:20", "buy", "15:10-15:20 · buys only · balanced (max ₹" + Math.round(balanceMaxPerPoint) + "/pt)"},
                    {"from1510bal", "15:10", "15:31", "buy", "From 15:10 · buys only · balanced (max ₹" + Math.round(balanceMaxPerPoint) + "/pt)"}}) {
                java.time.LocalTime f0 = java.time.LocalTime.parse(c[1]), t0 = java.time.LocalTime.parse(c[2]);
                List<ExpiryStudy.Item> from0 = firstPerOption(dayAll, f0, t0);
                List<ExpiryStudy.Booked> bk = c[0].endsWith("bal")
                        ? ExpiryStudy.replayBalanced(from0, capital, shortMarginPct, 65, f0, t0, true, balanceMaxPerPoint, projectedAt, k)
                        : ExpiryStudy.replay(from0, capital, shortMarginPct, 65, f0, t0, "buy".equals(c[3]), k);
                // the same book if the settlement had come out differently: how much it leans one way
                Map<String, Object> stress = new LinkedHashMap<>();
                for (int dPts : new int[]{-20, -10, 10, 20}) {
                    double sn = 0;
                    for (ExpiryStudy.Booked x : bk) {
                        if (x.lots() < 1) continue;
                        ExpiryStudy.Scored ss = ExpiryStudy.score(x.item().description(), x.item().filled(), x.lots(), 65, x.item().settlement() + dPts, k);
                        if (ss != null) sn += ss.net();
                    }
                    stress.put((dPts > 0 ? "+" : "") + dPts, PaperBook.round(sn));
                }
                double expo = 0;
                for (ExpiryStudy.Booked x : bk) if (x.lots() > 0) expo += x.lots() * ExpiryStudy.exposurePerLot(x.item(), projectedAt.applyAsDouble(x.item()), 65);
                Map<String, Object> rb = new LinkedHashMap<>();
                rb.put("taken", bk.stream().filter(x -> x.lots() > 0).count());
                rb.put("lots", bk.stream().mapToInt(ExpiryStudy.Booked::lots).sum());
                rb.put("net", PaperBook.round(bk.stream().mapToDouble(ExpiryStudy.Booked::net).sum()));
                rb.put("worst", PaperBook.round(bk.stream().mapToDouble(ExpiryStudy.Booked::net).min().orElse(0)));
                rb.put("trades", bk.stream().filter(x -> x.lots() > 0).map(x -> Map.of("at", x.item().at().toLocalTime().toString(),
                        "trade", x.item().description().replaceAll("\\s*\\(.*", ""), "price", x.item().filled(), "lots", x.lots(),
                        "capitalPerLot", PaperBook.round(x.capitalPerLot()), "net", PaperBook.round(x.net()), "note", x.note())).toList());
                rb.put("ifSettlementMoved", stress);
                rb.put("exposurePerPointAtEntry", PaperBook.round(expo));
                rb.put("balanced", c[0].endsWith("bal"));
                rb.put("key", c[0]);
                rb.put("label", c[4]);
                rb.put("wins", bk.stream().filter(x -> x.lots() > 0 && x.net() > 0).count());
                rb.put("capitalUsed", PaperBook.round(bk.stream().mapToDouble(x -> x.lots() * x.capitalPerLot()).sum()));
                plans.add(rb);
                v.put(c[0], rb);
            }
            v.put("plans", plans);
            dayRows.add(v);
        }
        Map<String, Object> sw = new LinkedHashMap<>();
        sw.put("rawSightings", raw);
        sw.put("capital", capital);
        sw.put("shortMarginPct", shortMarginPct);
        sw.put("days", dayRows);
        m.put("settlementWindow", sw);

        // band locks taken on paper (bought call + bought put of the expiring series), scored at the official settlement
        List<Map<String, Object>> bandRows = new ArrayList<>();
        Map<LocalDate, java.util.Set<String>> bandSeen = new java.util.HashMap<>();
        for (Map<String, Object> r : jdbc.queryForList("""
                SELECT id, day, description, executed_at, lots_seen, lots_filled, expected_net, realized_net, status, legs, seq_net
                FROM mispricing_trades WHERE day >= ? AND detector = 'BAND' AND rule = 'fresh-legs' AND lots_filled > 0 ORDER BY executed_at""", from)) {
            LocalDate day = ((Date) r.get("day")).toLocalDate();
            PaperBook.Trade t = toTrade(withDetector(r));
            if (t.legs().size() < 2 || !bandSeen.computeIfAbsent(day, x -> new java.util.HashSet<>()).add(t.description())) continue;
            Double s = settle.get(day);
            if (s == null) {
                Double proxy = ExpiryStudy.settlementAverage(bars.minuteBars("NIFTY_50", day.atTime(14, 59), day.atTime(15, 31)));
                s = officialSettlement(day, proxy);
                if (s == null) s = proxy;
            }
            ExpiryStudy.Scored sc = s == null ? null : ExpiryStudy.scoreBand(t.description(), t.legs().get(0).filled(), t.legs().get(1).filled(), t.lotsFilled(), 65, s, k);
            Map<String, Object> v = new LinkedHashMap<>();
            v.put("day", day.toString());
            v.put("at", t.executedAt().toLocalTime().toString());
            v.put("band", t.description());
            v.put("callPrice", t.legs().get(0).filled());
            v.put("putPrice", t.legs().get(1).filled());
            v.put("lots", t.lotsFilled() + "/" + t.lotsSeen());
            v.put("lockedAtFill", PaperBook.round(t.realizedNet()));
            v.put("legByLeg", r.get("seq_net"));
            v.put("settlement", s == null ? null : PaperBook.round(s));
            v.put("actual", sc == null ? null : PaperBook.round(sc.net()));
            v.put("premiumPaid", PaperBook.round((t.legs().get(0).filled() + t.legs().get(1).filled()) * 65 * t.lotsFilled()));
            bandRows.add(v);
        }
        m.put("bandLocks", bandRows);

        // (2) same-day expiry vs other days
        m.put("gaps", jdbc.queryForList("""
                SELECT detector, (substring(event_key from '\\d{4}-\\d{2}-\\d{2}')::date = day) AS same_day,
                       count(*) AS gaps, count(*) FILTER (WHERE extract(epoch FROM last_at - first_at) >= ?) AS catchable,
                       round((percentile_cont(0.5) WITHIN GROUP (ORDER BY extract(epoch FROM last_at - first_at)))::numeric, 2) AS median_seconds,
                       round(avg(best_net)::numeric) AS avg_best_net, count(DISTINCT day) AS days
                FROM mispricing_events WHERE day >= ? AND detector IN ('CONVERSION','BOX') AND event_key ~ '\\d{4}-\\d{2}-\\d{2}'
                GROUP BY 1, 2 ORDER BY 1, 2""", CATCHABLE_SECONDS, from));
        m.put("fills", jdbc.queryForList("""
                SELECT detector, (substring(description from '\\d{4}-\\d{2}-\\d{2}')::date = day) AS same_day,
                       count(*) AS trades, count(DISTINCT day) AS days,
                       round(avg(lots_filled::numeric / NULLIF(lots_seen, 0)) * 100) AS fill_pct,
                       round(sum(realized_net)::numeric) AS at_fill, round(sum(expected_net)::numeric) AS seen,
                       count(*) FILTER (WHERE seq_net IS NOT NULL) AS seq_trades, round(coalesce(sum(seq_net), 0)::numeric) AS seq_net,
                       count(*) FILTER (WHERE seq_net > 0) AS seq_positive
                FROM mispricing_trades WHERE day >= ? AND rule = 'fresh-legs' AND detector IN ('CONVERSION','BOX')
                  AND description ~ '\\d{4}-\\d{2}-\\d{2}'
                GROUP BY 1, 2 ORDER BY 1, 2""", from));
        m.put("note", "same_day = the contract expires that day, so it settles at 15:30 with no exit order. at_fill and seq_net are "
                + "as logged (seq_net counts 6.5%/yr on premium); settlement-window actuals are cash at the real settlement.");
        return m;
    }

    private static Map<String, Object> withDetector(Map<String, Object> r) {
        Map<String, Object> c = new LinkedHashMap<>(r);
        c.put("detector", "SETTLEMENT");
        c.put("detected_at", r.get("executed_at"));
        c.putIfAbsent("delay_ms", 0);
        return c;
    }

    /**
     * Official final settlement of NIFTY options expiring on {@code day}, from NSE's bhavcopy. For expiring options the
     * settlement column carries either the index settlement itself or the option's intrinsic value, so both readings
     * are tried (settle, strike + settle for calls); only values within 1% of the minute-bar proxy count, median taken.
     */
    Double officialSettlement(LocalDate day, Double proxy) {
        return SettlementPrice.official(bars, day, proxy);
    }

    /** First sighting of each option and side whose entry time is in [from, to): later sightings are the same opportunity. */
    static List<ExpiryStudy.Item> firstPerOption(List<ExpiryStudy.Item> items, java.time.LocalTime from, java.time.LocalTime to) {
        java.util.Set<String> seen = new java.util.HashSet<>();
        List<ExpiryStudy.Item> out = new ArrayList<>();
        for (ExpiryStudy.Item i : items) {
            java.time.LocalTime t = i.at().toLocalTime();
            if (t.isBefore(from) || !t.isBefore(to)) continue;
            if (seen.add((i.buy() ? "B " : "S ") + i.strike() + i.type())) out.add(i);
        }
        return out;
    }

    /**
     * Backtest of the expiry-day settlement plans on every expiry day the core recorder has minute bid/ask for: each minute
     * from 15:00 the settlement is projected from what was known then (minutes already closed, the index at that moment for
     * the rest, recent 1-minute volatility), each option's expected payoff is compared with its recorded ask, and a buy is
     * taken when it clears the live detector's minimum after charges and exercise STT. Distinct trades then go through the
     * same capital replays (plain and balanced) as the live study and are scored at the official settlement. Minute
     * snapshots carry no size: each trade is assumed fillable for the live maximum lots at the recorded ask, so this is an
     * upper bound.
     */
    @GetMapping("/api/mispricing/settlement-backtest")
    public Map<String, Object> settlementBacktest(@RequestParam(defaultValue = "180") int days) {
        LocalDate fromDay = LocalDate.now(MarketCalendar.IST).minusDays(Math.max(0, days - 1));
        OptionCosts k = monitor.costs();
        double capital = coreSettings.risk().capital();
        int lot = 65, maxLots = Math.max(1, monitor.maxLots);
        double minNet = monitor.minNetSettlement;
        List<Map<String, Object>> dayRows = new ArrayList<>();
        Map<String, double[]> totals = new LinkedHashMap<>();   // plan -> {net, -10, +10, -20, +20, worstDay, days won}
        String[][] planDefs = {{"mid1510buy", "15:10", "15:20", "plain", "15:10-15:20 · buys only"},
                {"mid1510bal", "15:10", "15:20", "bal", "15:10-15:20 · buys only · balanced"},
                {"from1510buy", "15:10", "15:31", "plain", "From 15:10 · buys only"},
                {"from1510bal", "15:10", "15:31", "bal", "From 15:10 · buys only · balanced"},
                {"from1500bal", "15:00", "15:31", "bal", "From 15:00 · buys only · balanced"}};
        for (Date ed : jdbc.queryForList("""
                SELECT DISTINCT expiry FROM option_quote_snapshots WHERE expiry >= ? AND CAST(ts AS DATE) = expiry ORDER BY expiry""",
                Date.class, Date.valueOf(fromDay))) {
            LocalDate d = ed.toLocalDate();
            Map<String, Object> v = new LinkedHashMap<>();
            v.put("day", d.toString());
            List<com.stokr.core.model.Bar> dayBars = bars.minuteBars("NIFTY_50", d.atTime(14, 30), d.atTime(15, 31));
            Double proxy = ExpiryStudy.settlementAverage(dayBars);
            Double official = proxy == null ? null : officialSettlement(d, proxy);
            Double s = official != null ? official : proxy;
            if (s == null) {
                v.put("skipped", "no NIFTY minute bars for the settlement window");
                dayRows.add(v);
                continue;
            }
            v.put("settlement", PaperBook.round(s));
            v.put("source", official != null ? "NSE bhavcopy" : "minute-close average");
            v.put("minuteCloseAverage", PaperBook.round(proxy));
            Map<String, Object> idx = new LinkedHashMap<>();
            for (com.stokr.core.model.Bar b : dayBars) if (b.time().getMinute() % 5 == 0 || b.time().getMinute() == 29) idx.put(b.time().toLocalTime().toString(), b.close());
            v.put("index", idx);
            // a frozen index feed (the same close 5+ minutes running inside the window) makes every projection wrong
            int run = 1, longest = 1;
            Double prev = null;
            for (com.stokr.core.model.Bar b : dayBars) {
                java.time.LocalTime bt = b.time().toLocalTime();
                if (bt.isBefore(java.time.LocalTime.of(15, 0)) || !bt.isBefore(java.time.LocalTime.of(15, 30))) continue;
                run = prev != null && prev == b.close() ? run + 1 : 1;
                longest = Math.max(longest, run);
                prev = b.close();
            }
            if (longest >= 5) {
                v.put("skipped", "index feed frozen for " + longest + " minutes in the window (recorded closes unchanged); projections would be wrong");
                dayRows.add(v);
                continue;
            }
            // recorded asks per minute in the window
            Map<java.time.LocalDateTime, List<Object[]>> byMinute = new java.util.TreeMap<>();
            jdbc.query("""
                    SELECT ts, strike, option_type, ask FROM option_quote_snapshots
                    WHERE expiry = ? AND ts >= ? AND ts < ? AND ask > 0""", rs -> {
                byMinute.computeIfAbsent(rs.getTimestamp("ts").toLocalDateTime(), x -> new ArrayList<>())
                        .add(new Object[]{rs.getInt("strike"), rs.getString("option_type"), rs.getDouble("ask")});
            }, ed, java.sql.Timestamp.valueOf(d.atTime(15, 0)), java.sql.Timestamp.valueOf(d.atTime(15, 30)));
            v.put("minutesWithQuotes", byMinute.size());
            List<ExpiryStudy.Item> items = new ArrayList<>();
            int signals = 0;
            for (Map.Entry<java.time.LocalDateTime, List<Object[]>> me : byMinute.entrySet()) {
                java.time.LocalTime at = me.getKey().toLocalTime();
                double fixed = 0, spot = Double.NaN;
                int n = 0;
                List<Double> closes = new ArrayList<>();
                for (com.stokr.core.model.Bar b : dayBars) {
                    java.time.LocalTime bt = b.time().toLocalTime();
                    if (bt.plusMinutes(1).isAfter(at)) break;
                    spot = b.close();
                    closes.add(b.close());
                    if (!bt.isBefore(java.time.LocalTime.of(15, 0))) {
                        fixed += b.close();
                        n++;
                    }
                }
                if (Double.isNaN(spot)) continue;
                double sumSq = 0;
                int nr = 0;
                for (int i = Math.max(1, closes.size() - 20); i < closes.size(); i++) {
                    double r = Math.log(closes.get(i) / closes.get(i - 1));
                    sumSq += r * r;
                    nr++;
                }
                double vol = Math.max(nr > 2 ? Math.sqrt(sumSq / nr) : 0.0004, 0.0002);
                Detectors.Settlement st = Detectors.settlement(n == 0 ? spot : fixed / n, n / 30.0, spot, vol);
                List<Object[]> minute = new ArrayList<>();
                for (Object[] q : me.getValue()) {
                    int strike = (Integer) q[0];
                    String type = (String) q[1];
                    double ask = (Double) q[2];
                    double fair = Detectors.expectedPayoff(st.expected(), st.sd(), strike,
                            "CE".equals(type) ? com.stokr.core.model.OptionType.CE : com.stokr.core.model.OptionType.PE);
                    double netPerLot = (fair - ask) * lot - k.option(true, ask, lot) - k.exercise(fair, lot);
                    if (netPerLot <= 0 || netPerLot * maxLots < minNet) continue;   // as live: the ticket's net at its size clears the minimum
                    signals++;
                    minute.add(new Object[]{netPerLot, new ExpiryStudy.Item(d, me.getKey(), "Buy " + strike + " " + type, true, strike, type, ask, maxLots, s)});
                }
                // within one minute, the biggest expected gap is sent first (deterministic, and what a trader would do)
                minute.sort((a, b) -> Double.compare((Double) b[0], (Double) a[0]));
                for (Object[] o : minute) items.add((ExpiryStudy.Item) o[1]);
            }
            items.sort(java.util.Comparator.comparing(ExpiryStudy.Item::at));
            v.put("signals", signals);
            java.util.function.ToDoubleFunction<ExpiryStudy.Item> projectedAt = it -> projectedSettlement(dayBars, it.at().toLocalTime(), it.settlement());
            List<Map<String, Object>> plans = new ArrayList<>();
            for (String[] c : planDefs) {
                java.time.LocalTime f0 = java.time.LocalTime.parse(c[1]), t0 = java.time.LocalTime.parse(c[2]);
                List<ExpiryStudy.Item> pick = firstPerOption(items, f0, t0);
                List<ExpiryStudy.Booked> bk = "bal".equals(c[3])
                        ? ExpiryStudy.replayBalanced(pick, capital, shortMarginPct, lot, f0, t0, true, balanceMaxPerPoint, projectedAt, k)
                        : ExpiryStudy.replay(pick, capital, shortMarginPct, lot, f0, t0, true, k);
                double net = 0, expo = 0;
                double[] moved = new double[4];
                int[] shifts = {-10, 10, -20, 20};
                int taken = 0, lots = 0, wins = 0;
                List<Map<String, Object>> trades = new ArrayList<>();
                for (ExpiryStudy.Booked x : bk) {
                    if (x.lots() < 1) continue;
                    taken++;
                    lots += x.lots();
                    net += x.net();
                    if (x.net() > 0) wins++;
                    expo += x.lots() * ExpiryStudy.exposurePerLot(x.item(), projectedAt.applyAsDouble(x.item()), lot);
                    for (int i = 0; i < 4; i++) {
                        ExpiryStudy.Scored ss = ExpiryStudy.score(x.item().description(), x.item().filled(), x.lots(), lot, s + shifts[i], k);
                        if (ss != null) moved[i] += ss.net();
                    }
                    trades.add(Map.of("at", x.item().at().toLocalTime().toString(), "trade", x.item().description(), "ask", x.item().filled(),
                            "lots", x.lots(), "net", PaperBook.round(x.net()), "note", x.note()));
                }
                Map<String, Object> rb = new LinkedHashMap<>();
                rb.put("key", c[0]);
                rb.put("label", c[4]);
                rb.put("taken", taken);
                rb.put("wins", wins);
                rb.put("lots", lots);
                rb.put("net", PaperBook.round(net));
                rb.put("capitalUsed", PaperBook.round(bk.stream().mapToDouble(x -> x.lots() * x.capitalPerLot()).sum()));
                rb.put("exposurePerPoint", PaperBook.round(expo));
                rb.put("ifSettlementMoved", Map.of("-10", PaperBook.round(moved[0]), "+10", PaperBook.round(moved[1]),
                        "-20", PaperBook.round(moved[2]), "+20", PaperBook.round(moved[3])));
                rb.put("trades", trades);
                plans.add(rb);
                double[] t = totals.computeIfAbsent(c[0], x -> new double[]{0, 0, 0, 0, 0, Double.MAX_VALUE, 0, 0});
                t[0] += net;
                for (int i = 0; i < 4; i++) t[i + 1] += moved[i];
                t[5] = Math.min(t[5], net);
                if (net > 0) t[6]++;
                t[7]++;
            }
            v.put("plans", plans);
            dayRows.add(v);
        }
        List<Map<String, Object>> summary = new ArrayList<>();
        for (String[] c : planDefs) {
            double[] t = totals.get(c[0]);
            if (t == null) continue;
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("key", c[0]);
            r.put("label", c[4]);
            r.put("expiries", (int) t[7]);
            r.put("profitableExpiries", (int) t[6]);
            r.put("net", PaperBook.round(t[0]));
            r.put("perExpiry", PaperBook.round(t[0] / Math.max(1, t[7])));
            r.put("worstExpiry", PaperBook.round(t[5]));
            r.put("ifEverySettlementMoved", Map.of("-10", PaperBook.round(t[1]), "+10", PaperBook.round(t[2]), "-20", PaperBook.round(t[3]), "+20", PaperBook.round(t[4])));
            summary.add(r);
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("capital", capital);
        m.put("minNetPerTrade", minNet);
        m.put("maxLots", maxLots);
        m.put("balanceMaxPerPoint", balanceMaxPerPoint);
        m.put("recorded", jdbc.queryForList("""
                SELECT MIN(ts) AS first, MAX(ts) AS last, COUNT(DISTINCT CAST(ts AS DATE)) AS days FROM option_quote_snapshots"""));
        m.put("note", "Minute snapshots, recorded ask, no size: each trade assumed fillable for " + maxLots + " lots. An upper bound.");
        m.put("summary", summary);
        m.put("days", dayRows);
        return m;
    }

    /**
     * Band locks in the recorded past: on every expiry day the core recorder has minute bid/ask for, scans each minute for
     * a call at least {@code distance} below the index plus a put at least that far above whose two asks cost less than
     * the strike gap after charges and exercise STT. Size is not recorded, so results are per lot and an upper bound.
     */
    @GetMapping("/api/mispricing/band-history")
    public Map<String, Object> bandHistory(@RequestParam(defaultValue = "90") int days, @RequestParam(defaultValue = "0") double distance) {
        LocalDate fromDay = LocalDate.now(MarketCalendar.IST).minusDays(Math.max(0, days - 1));
        OptionCosts k = monitor.costs();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Date ed : jdbc.queryForList("""
                SELECT DISTINCT expiry FROM option_quote_snapshots WHERE expiry >= ? AND CAST(ts AS DATE) = expiry ORDER BY expiry""",
                Date.class, Date.valueOf(fromDay))) {
            LocalDate d = ed.toLocalDate();
            Map<java.time.LocalDateTime, Double> spot = new java.util.HashMap<>();
            for (com.stokr.core.model.Bar b : bars.minuteBars("NIFTY_50", d.atTime(9, 0), d.atTime(15, 31))) spot.put(b.time().withSecond(0).withNano(0), b.close());
            Map<java.time.LocalDateTime, Map<Integer, Double>> calls = new java.util.TreeMap<>(), puts = new java.util.TreeMap<>();
            jdbc.query("""
                    SELECT ts, strike, option_type, ask FROM option_quote_snapshots WHERE expiry = ? AND CAST(ts AS DATE) = expiry AND ask > 0""", rs -> {
                java.time.LocalDateTime ts = rs.getTimestamp("ts").toLocalDateTime().withSecond(0).withNano(0);
                ("CE".equals(rs.getString("option_type")) ? calls : puts).computeIfAbsent(ts, x -> new java.util.HashMap<>()).put(rs.getInt("strike"), rs.getDouble("ask"));
            }, ed);
            int minutes = 0, hits = 0, hitsWindow = 0, hitsMin = 0;
            double bestNet = 0;
            // pair plan: the best lock each minute that clears the band minimum, bought as a pair (both legs at that minute's
            // asks), 2 lots, first time per pair only; scored at the official settlement
            Double proxy0 = ExpiryStudy.settlementAverage(bars.minuteBars("NIFTY_50", d.atTime(14, 59), d.atTime(15, 31)));
            Double settle0 = proxy0 == null ? null : officialSettlement(d, proxy0);
            if (settle0 == null) settle0 = proxy0;
            java.util.Set<String> pairsTaken = new java.util.HashSet<>();
            List<Map<String, Object>> planTrades = new ArrayList<>();
            double planNet = 0, planCapital = 0;
            int planLots = 2;
            List<Map<String, Object>> examples = new ArrayList<>();
            for (var e : calls.entrySet()) {
                Double sp = spot.get(e.getKey());
                Map<Integer, Double> pu = puts.get(e.getKey());
                if (sp == null || pu == null) continue;
                minutes++;
                ExpiryStudy.BandQuote bq = ExpiryStudy.bestBand(e.getValue(), pu, sp, distance, 65, k);
                if (bq == null) continue;
                hits++;
                if (!e.getKey().toLocalTime().isBefore(java.time.LocalTime.of(15, 0))) hitsWindow++;
                bestNet = Math.max(bestNet, bq.netPerLot());
                if (bq.netPerLot() >= monitor.minNetBand) {
                    hitsMin++;
                    if (settle0 != null && pairsTaken.add(bq.kc() + "/" + bq.kp())) {
                        ExpiryStudy.Scored sc = ExpiryStudy.scoreBand("Band " + bq.kc() + "/" + bq.kp(), bq.callAsk(), bq.putAsk(), planLots, 65, settle0, k);
                        double cap = (bq.callAsk() + bq.putAsk()) * 65 * planLots;
                        planNet += sc.net();
                        planCapital += cap;
                        planTrades.add(Map.of("at", e.getKey().toLocalTime().toString(), "spot", sp, "buy", bq.kc() + " CE @" + bq.callAsk() + " + " + bq.kp() + " PE @" + bq.putAsk(),
                                "floorPts", bq.kp() - bq.kc(), "costPts", PaperBook.round(bq.callAsk() + bq.putAsk()), "lockedPerLot", PaperBook.round(bq.netPerLot()),
                                "lots", planLots, "capital", PaperBook.round(cap), "netAtSettlement", PaperBook.round(sc.net())));
                    }
                }
                if (examples.size() < 15) examples.add(Map.of("at", e.getKey().toLocalTime().toString(), "spot", sp, "band", bq.kc() + "/" + bq.kp(),
                        "callAsk", bq.callAsk(), "putAsk", bq.putAsk(), "netPerLot", PaperBook.round(bq.netPerLot())));
            }
            Map<String, Object> v = new LinkedHashMap<>();
            v.put("expiry", d.toString());
            v.put("minutesWithQuotes", minutes);
            v.put("minutesWithLock", hits);
            v.put("minutesWithLockAfter1500", hitsWindow);
            v.put("bestNetPerLot", PaperBook.round(bestNet));
            v.put("minutesWithLockAboveMin", hitsMin);
            v.put("settlement", settle0 == null ? null : PaperBook.round(settle0));
            v.put("pairPlan", Map.of("trades", planTrades, "net", PaperBook.round(planNet), "capitalTotal", PaperBook.round(planCapital),
                    "lotsEach", planLots, "minNetPerLot", monitor.minNetBand));
            v.put("examples", examples);
            out.add(v);
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("distance", distance);
        m.put("note", "minute snapshots, no size: per lot and an upper bound; a real order may find less");
        m.put("expiries", out);
        return m;
    }
}
