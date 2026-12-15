package com.stokr.arbitrage;

import com.stokr.core.data.KiteQuoteClient;
import com.stokr.core.live.CoreSettings;
import com.stokr.marketdata.MarketCalendar;
import com.stokr.risk.KillSwitchService;
import com.stokr.zerodha.ZerodhaSession;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Cash-futures arbitrage scanner, PAPER only. Every 5 minutes in market hours it prices "buy the
 * stock, sell its near-month future" for every NSE stock future, after all charges, and opens a
 * paper position only when the locked-in yield beats the liquid-ETF alternative by a margin. Both
 * legs are unwound on expiry day, or earlier once most of the expected profit can be taken.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ArbitrageService {

    static final LocalTime FIRST_SCAN = LocalTime.of(9, 20);
    static final LocalTime LAST_ENTRY = LocalTime.of(15, 0);
    static final LocalTime EXPIRY_UNWIND = LocalTime.of(15, 0);
    /** Take profit early once an unwind now would book this share of the expected profit. */
    static final double EARLY_EXIT_SHARE = 0.9;

    private final KiteInstruments instruments;
    private final KiteQuoteClient quotes;
    private final ZerodhaSession zerodha;
    private final CoreSettings settings;
    private final KillSwitchService killSwitch;
    private final JdbcTemplate jdbc;

    @Value("${stokr.arb.enabled:true}")
    boolean enabled;
    @Value("${stokr.arb.min-net-annual-pct:9}")
    double minNetAnnualPct;
    @Value("${stokr.arb.min-days:3}")
    int minDays;
    @Value("${stokr.arb.max-capital-pct:60}")
    double maxCapitalPct;
    @Value("${stokr.arb.max-position-pct:60}")
    double maxPositionPct;
    @Value("${stokr.arb.max-positions:3}")
    int maxPositions;
    @Value("${stokr.arb.max-spread-pct:0.05}")
    double maxSpreadPct;

    private volatile Map<String, Object> lastScan = Map.of("state", "NOT_STARTED");

    @Scheduled(cron = "35 */5 9-15 * * MON-FRI", zone = "Asia/Kolkata")
    public void onSchedule() {
        LocalDateTime now = LocalDateTime.now(MarketCalendar.IST).truncatedTo(ChronoUnit.SECONDS);
        if (!enabled || !MarketCalendar.isTradingDay(now.toLocalDate())) return;
        if (now.toLocalTime().isBefore(FIRST_SCAN) || now.toLocalTime().isAfter(LocalTime.of(15, 25))) return;
        try {
            scan(now);
        } catch (Exception e) {
            log.warn("arbitrage scan failed: {}", e.getMessage());
            lastScan = Map.of("state", "ERROR", "at", now.toString(), "problem", String.valueOf(e.getMessage()));
        }
    }

    synchronized void scan(LocalDateTime now) throws Exception {
        LocalDate today = now.toLocalDate();
        if (!zerodha.ready()) {
            lastScan = Map.of("state", "WAITING", "at", now.toString(), "problem", "Zerodha is not connected");
            return;
        }
        List<FuturesInstrument> all = instruments.stockFutures(today);
        List<Map<String, Object>> open = openPositions();

        // Near month per stock with enough days left, plus whatever futures open positions hold.
        Map<String, FuturesInstrument> chosen = new HashMap<>();
        for (FuturesInstrument f : all) {
            if (ChronoUnit.DAYS.between(today, f.expiry()) < minDays) continue;
            FuturesInstrument cur = chosen.get(f.name());
            if (cur == null || f.expiry().isBefore(cur.expiry())) chosen.put(f.name(), f);
        }
        Set<String> wanted = new HashSet<>();
        for (FuturesInstrument f : chosen.values()) {
            wanted.add("NSE:" + f.name());
            wanted.add("NFO:" + f.tradingSymbol());
        }
        for (Map<String, Object> p : open) {
            wanted.add("NSE:" + p.get("symbol"));
            wanted.add("NFO:" + p.get("fut_symbol"));
        }
        Map<String, KiteQuoteClient.Raw> q = quotes.quotes(wanted);
        if (q.isEmpty()) {
            lastScan = Map.of("state", "ERROR", "at", now.toString(), "problem", "Kite returned no quotes");
            return;
        }

        manage(open, q, now);

        double capital = settings.risk().capital();
        List<ArbMath.Opportunity> ops = new ArrayList<>();
        for (FuturesInstrument f : chosen.values()) {
            KiteQuoteClient.Raw s = q.get("NSE:" + f.name()), fu = q.get("NFO:" + f.tradingSymbol());
            if (!tight(s) || !tight(fu)) continue;
            // Lots that fit the per-position cap; a one-lot quote is still listed (flagged) when none fit.
            int lots = (int) Math.floor(capital * maxPositionPct / 100 / (s.ask() * f.lotSize() * ArbMath.CAPITAL_PER_NOTIONAL));
            ops.add(ArbMath.evaluate(f.name(), f.tradingSymbol(), f.expiry(), f.lotSize(), Math.max(1, lots), s.ask(), fu.bid(),
                    ChronoUnit.DAYS.between(today, f.expiry()), lots >= 1));
        }
        ops.sort(Comparator.comparingDouble(ArbMath.Opportunity::annualPct).reversed());
        record(ops, now);

        String block = killSwitch.isActive() ? "Kill switch is active" : now.toLocalTime().isAfter(LAST_ENTRY) ? "After 15:00" : null;
        int opened = 0;
        if (block == null) {
            List<Map<String, Object>> stillOpen = openPositions();
            double inUse = stillOpen.stream().mapToDouble(p -> ((Number) p.get("capital")).doubleValue()).sum();
            Set<String> held = new HashSet<>();
            for (Map<String, Object> p : stillOpen) held.add((String) p.get("symbol"));
            for (ArbMath.Opportunity o : ops) {
                if (o.annualPct() < minNetAnnualPct || o.expectedNet() <= 0) break;
                if (held.size() >= maxPositions) break;
                if (!o.affordable() || held.contains(o.symbol()) || inUse + o.capital() > capital * maxCapitalPct / 100) continue;
                open(o, now);
                held.add(o.symbol());
                inUse += o.capital();
                opened++;
            }
        }

        Map<String, Object> s = new LinkedHashMap<>();
        s.put("state", block == null ? "RUNNING" : "ENTRIES_BLOCKED");
        s.put("at", now.toString());
        s.put("problem", block);
        s.put("futuresScanned", chosen.size());
        s.put("priced", ops.size());
        s.put("aboveThreshold", ops.stream().filter(o -> o.annualPct() >= minNetAnnualPct).count());
        s.put("affordableAboveThreshold", ops.stream().filter(o -> o.affordable() && o.annualPct() >= minNetAnnualPct).count());
        s.put("openedThisScan", opened);
        s.put("top", ops.subList(0, Math.min(25, ops.size())));
        s.put("bestFit", ops.stream().filter(ArbMath.Opportunity::affordable).findFirst().orElse(null));
        s.put("cheapestAboveThreshold", ops.stream().filter(o -> o.annualPct() >= minNetAnnualPct)
                .min(Comparator.comparingDouble(o -> o.capital() / Math.max(1, o.lots()))).orElse(null));
        s.put("capitalPerPosition", capital * maxPositionPct / 100);
        lastScan = s;
    }

    /** Keeps the best 15 by yield and the best one that fits the capital; trims rows older than 180 days once a day. */
    private void record(List<ArbMath.Opportunity> ops, LocalDateTime now) {
        try {
            List<ArbMath.Opportunity> keep = new ArrayList<>(ops.subList(0, Math.min(15, ops.size())));
            ops.stream().filter(ArbMath.Opportunity::affordable).findFirst().filter(o -> !keep.contains(o)).ifPresent(keep::add);
            List<Object[]> rows = new ArrayList<>();
            for (ArbMath.Opportunity o : keep) {
                rows.add(new Object[]{Timestamp.valueOf(now), o.symbol(), o.futSymbol(), java.sql.Date.valueOf(o.expiry()), (int) o.daysToExpiry(), o.lotSize(),
                        round(o.capital() / Math.max(1, o.lots())), o.basisPct(), o.netPct(), o.annualPct(), o.affordable()});
            }
            jdbc.batchUpdate("INSERT INTO arb_scan_log (at, symbol, fut_symbol, expiry, days, lot_size, lot_capital, basis_pct, net_pct, annual_pct, affordable) "
                    + "VALUES (?,?,?,?,?,?,?,?,?,?,?)", rows);
            if (now.toLocalTime().isBefore(LocalTime.of(9, 26))) jdbc.update("DELETE FROM arb_scan_log WHERE at < ?", Timestamp.valueOf(now.minusDays(180)));
        } catch (Exception e) {
            log.debug("arb scan log: {}", e.getMessage());
        }
    }

    /**
     * Day by day: how many scans ran, the best yield seen, the best that fit the capital, how often the best affordable one
     * beat the liquid ETF (6.5%) and the entry threshold, and the smallest capital that would have reached the threshold.
     */
    public Map<String, Object> history(int days) {
        LocalDate from = LocalDate.now(MarketCalendar.IST).minusDays(Math.max(1, days));
        List<Map<String, Object>> byDay = jdbc.queryForList("""
                WITH per_scan AS (
                  SELECT at, max(annual_pct) AS best, max(annual_pct) FILTER (WHERE affordable) AS best_fit,
                         min(lot_capital) FILTER (WHERE annual_pct >= ?) AS min_capital_at_threshold
                  FROM arb_scan_log WHERE at >= ? GROUP BY at)
                SELECT at::date AS day, count(*) AS scans, round(max(best)::numeric, 2) AS best,
                       round(max(best_fit)::numeric, 2) AS best_fit,
                       round((percentile_cont(0.5) WITHIN GROUP (ORDER BY best))::numeric, 2) AS median_best,
                       round((percentile_cont(0.5) WITHIN GROUP (ORDER BY best_fit))::numeric, 2) AS median_best_fit,
                       count(*) FILTER (WHERE best_fit >= 6.5) AS scans_fit_above_etf,
                       count(*) FILTER (WHERE best_fit >= ?) AS scans_fit_above_threshold,
                       count(*) FILTER (WHERE best >= ?) AS scans_any_above_threshold,
                       round(min(min_capital_at_threshold)::numeric, 0) AS min_capital_at_threshold
                FROM per_scan GROUP BY 1 ORDER BY 1 DESC""", minNetAnnualPct, Timestamp.valueOf(from.atStartOfDay()), minNetAnnualPct, minNetAnnualPct);
        List<Map<String, Object>> leaders = jdbc.queryForList("""
                SELECT symbol, count(*) AS seen, round(max(annual_pct)::numeric, 2) AS best, round(avg(annual_pct)::numeric, 2) AS avg,
                       round(min(lot_capital)::numeric, 0) AS lot_capital, bool_or(affordable) AS ever_fit
                FROM arb_scan_log WHERE at >= ? AND annual_pct >= ? GROUP BY symbol ORDER BY count(*) DESC, max(annual_pct) DESC LIMIT 15""",
                Timestamp.valueOf(from.atStartOfDay()), minNetAnnualPct);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("threshold", minNetAnnualPct);
        m.put("capital", settings.risk().capital());
        m.put("maxPositionCapital", settings.risk().capital() * maxPositionPct / 100);
        m.put("days", byDay);
        m.put("leaders", leaders);
        return m;
    }

    private boolean tight(KiteQuoteClient.Raw r) {
        if (r == null || r.bid() <= 0 || r.ask() < r.bid()) return false;
        return (r.ask() - r.bid()) / r.bid() * 100 <= maxSpreadPct;
    }

    private void manage(List<Map<String, Object>> open, Map<String, KiteQuoteClient.Raw> q, LocalDateTime now) {
        for (Map<String, Object> p : open) {
            KiteQuoteClient.Raw s = q.get("NSE:" + p.get("symbol")), fu = q.get("NFO:" + p.get("fut_symbol"));
            LocalDate expiry = ((java.sql.Date) p.get("expiry")).toLocalDate();
            boolean pastExpiry = now.toLocalDate().isAfter(expiry);
            if (s == null || s.bid() <= 0 || (!pastExpiry && (fu == null || fu.ask() <= 0))) continue;
            double spotOut = s.bid();
            double futOut = pastExpiry ? spotOut : fu.ask(); // after expiry the future has settled at spot
            int qty = ((Number) p.get("qty")).intValue();
            double spotIn = ((Number) p.get("spot_entry")).doubleValue(), futIn = ((Number) p.get("fut_entry")).doubleValue();
            double gross = (spotOut - spotIn) * qty + (futIn - futOut) * qty;
            double charges = ArbMath.roundTripCharges(spotIn, futIn, spotOut, futOut, qty);
            double net = gross - charges;
            double expected = ((Number) p.get("expected_net")).doubleValue();
            String reason = null;
            if (pastExpiry || (now.toLocalDate().equals(expiry) && !now.toLocalTime().isBefore(EXPIRY_UNWIND))) reason = "EXPIRY_UNWIND";
            else if (expected > 0 && net >= EARLY_EXIT_SHARE * expected) reason = "CONVERGED_EARLY";
            if (reason == null) continue;
            jdbc.update("UPDATE arb_positions SET status = 'CLOSED', exited_at = ?, spot_exit = ?, fut_exit = ?, gross_pnl = ?, "
                            + "charges = ?, net_pnl = ?, exit_reason = ? WHERE id = ?",
                    Timestamp.valueOf(now), spotOut, futOut, round(gross), round(charges), round(net), reason, p.get("id"));
            log.info("arbitrage close {} {} net {}", p.get("symbol"), reason, Math.round(net));
        }
    }

    private void open(ArbMath.Opportunity o, LocalDateTime now) {
        jdbc.update("INSERT INTO arb_positions (symbol, fut_symbol, expiry, lot_size, lots, qty, entered_at, spot_entry, fut_entry, "
                        + "capital, expected_net, annual_pct) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                o.symbol(), o.futSymbol(), java.sql.Date.valueOf(o.expiry()), o.lotSize(), o.lots(), o.lotSize() * o.lots(),
                Timestamp.valueOf(now), o.spotAsk(), o.futBid(), o.capital(), o.expectedNet(), o.annualPct());
        log.info("arbitrage open {} {} lots, {}%/yr net, expected {}", o.symbol(), o.lots(), o.annualPct(), o.expectedNet());
    }

    List<Map<String, Object>> openPositions() {
        return jdbc.queryForList("SELECT * FROM arb_positions WHERE status = 'OPEN' ORDER BY entered_at");
    }

    public Map<String, Object> status() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("mode", "PAPER");
        m.put("enabled", enabled);
        Map<String, Object> cfg = new LinkedHashMap<>();
        cfg.put("minNetAnnualPct", minNetAnnualPct);
        cfg.put("minDaysToExpiry", minDays);
        cfg.put("maxCapitalPct", maxCapitalPct);
        cfg.put("maxPositionPct", maxPositionPct);
        cfg.put("maxPositions", maxPositions);
        cfg.put("maxSpreadPct", maxSpreadPct);
        m.put("config", cfg);
        m.put("scan", lastScan);
        m.put("open", openPositions());
        m.put("closed", jdbc.queryForList("SELECT * FROM arb_positions WHERE status = 'CLOSED' ORDER BY exited_at DESC LIMIT 200"));
        Map<String, Object> totals = jdbc.queryForMap("SELECT count(*) FILTER (WHERE status = 'CLOSED') AS closed, "
                + "coalesce(sum(net_pnl) FILTER (WHERE status = 'CLOSED'), 0) AS realized, "
                + "coalesce(sum(capital) FILTER (WHERE status = 'OPEN'), 0) AS capital_in_use, "
                + "coalesce(sum(expected_net) FILTER (WHERE status = 'OPEN'), 0) AS open_expected FROM arb_positions");
        m.put("totals", totals);
        return m;
    }

    private static double round(double v) {
        return Math.round(v * 100) / 100.0;
    }
}
