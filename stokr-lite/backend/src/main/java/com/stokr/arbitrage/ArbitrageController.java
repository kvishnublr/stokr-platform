package com.stokr.arbitrage;

import com.stokr.core.data.KiteQuoteClient;
import com.stokr.marketdata.MarketCalendar;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Scanner results, paper positions, and unified Basis & Arb overview (reusing existing live tables). */
@Slf4j
@RestController
@RequiredArgsConstructor
public class ArbitrageController {

    private static final double CARRY_RATE = 0.065;
    private static final double IDX_RT_COST_PCT = 0.0012; // approx round-trip index basis cost (0.12%)

    private final ArbitrageService arbitrage;
    private final CalendarArbService calendarArb;
    private final JdbcTemplate jdbc;
    private final KiteQuoteClient quotes;
    private final KiteInstruments instruments;

    @GetMapping("/api/arbitrage/status")
    public Map<String, Object> status() {
        return arbitrage.status();
    }

    @GetMapping("/api/arbitrage/history")
    public Map<String, Object> history(@RequestParam(defaultValue = "30") int days) {
        return arbitrage.history(days);
    }

    @GetMapping("/api/arbitrage/calendar-scan")
    public Map<String, Object> calendarScan(@RequestParam(defaultValue = "false") boolean refresh) {
        return calendarArb.scan(refresh);
    }

    @org.springframework.web.bind.annotation.PostMapping("/api/arbitrage/calendar-paper")
    @org.springframework.security.access.prepost.PreAuthorize("hasRole('ADMIN')")
    public Map<String, Object> openCalendarPaper(@RequestParam String id, @RequestParam(defaultValue = "1") int lots) {
        return calendarArb.openCalendarPaper(id, lots);
    }

    @org.springframework.web.bind.annotation.PostMapping("/api/arbitrage/calendar-paper/{posId}/close")
    @org.springframework.security.access.prepost.PreAuthorize("hasRole('ADMIN')")
    public Map<String, Object> closeCalendarPaper(@org.springframework.web.bind.annotation.PathVariable String posId) {
        return calendarArb.closeCalendarPaper(posId);
    }

    @GetMapping("/api/arbitrage/basis-overview")
    public Map<String, Object> basisOverview(@RequestParam(defaultValue = "false") boolean refresh) {
        Map<String, Object> out = new LinkedHashMap<>();

        // 1. Live & expired CONVERSION / REVERSAL paper positions enriched with parsed legs, taxes & expiry payoff
        List<Map<String, Object>> mPosRaw = jdbc.queryForList("""
                SELECT id, detector, kind, strike, to_char(expiry, 'YYYY-MM-DD') AS expiry, lots, lot,
                       to_char(entry_at, 'YYYY-MM-DD HH24:MI') AS entry_at,
                       ROUND(entry_net::numeric, 2)::float8 AS entry_net,
                       ROUND(margin::numeric, 0)::float8 AS margin,
                       status,
                       to_char(exit_at, 'YYYY-MM-DD HH24:MI') AS exit_at,
                       ROUND(exit_net::numeric, 2)::float8 AS exit_net,
                       exit_reason,
                       ROUND(best_unwind::numeric, 2)::float8 AS best_unwind,
                       legs
                FROM mispricing_positions
                ORDER BY (status = 'OPEN') DESC, entry_at DESC
                LIMIT 20
                """);
        List<Map<String, Object>> mPos = mPosRaw.stream().map(calendarArb::enrichMispricingPosition).toList();
        Map<String, Object> scanData = calendarArb.scan(refresh);
        List<Map<String, Object>> freeRolls = calendarArb.freeRollSuggestions();
        List<Map<String, Object>> idxBasis = computeIndexBasis();
        out.put("mispricingPositions", mPos);
        out.put("runningSummary", calendarArb.runningSummary());
        out.put("calendarScan", scanData);
        out.put("calendarPaper", calendarArb.calendarPaperBook());
        out.put("hourlyHeatmap", calendarArb.hourlyHeatmap());
        out.put("primeLog", calendarArb.primeLog());
        out.put("marketState", calendarArb.marketState());
        out.put("swapSuggestions", calendarArb.swapSuggestions(mPos, scanData));
        out.put("freeRollSuggestions", freeRolls);
        out.put("settlementRadar", calendarArb.settlementRadar());
        out.put("capitalPlan", calendarArb.capitalPlan(mPos, freeRolls, idxBasis));

        // 2. Detector track record (real tick-level paper/sim ledger)
        List<Map<String, Object>> detStats = jdbc.queryForList("""
                SELECT detector, COUNT(*) AS trades,
                       COUNT(*) FILTER (WHERE status = 'FILLED') AS filled,
                       ROUND(COALESCE(SUM(realized_net) FILTER (WHERE status = 'FILLED'), 0)::numeric, 0)::float8 AS filled_net,
                       COUNT(*) FILTER (WHERE seq_status = 'FILLED') AS seq_filled,
                       ROUND(COALESCE(SUM(seq_net) FILTER (WHERE seq_status = 'FILLED'), 0)::numeric, 0)::float8 AS seq_net
                FROM mispricing_trades
                GROUP BY detector
                ORDER BY detector
                """);
        out.put("detectorStats", detStats);

        // 3. Stock cash-futures basis summary (arb_scan_log)
        Map<String, Object> arbSummary = jdbc.queryForMap("""
                SELECT COUNT(*) AS total_scans,
                       to_char(MIN(at), 'YYYY-MM-DD') AS from_date,
                       to_char(MAX(at), 'YYYY-MM-DD HH24:MI') AS last_at,
                       ROUND(COALESCE(MAX(annual_pct), 0)::numeric, 2)::float8 AS best_annual_pct,
                       ROUND(COALESCE(PERCENTILE_CONT(0.95) WITHIN GROUP (ORDER BY annual_pct), 0)::numeric, 2)::float8 AS p95_annual_pct,
                       COUNT(*) FILTER (WHERE annual_pct >= 8.0) AS over_8pct,
                       COUNT(*) FILTER (WHERE annual_pct >= 8.0 AND affordable) AS over_8pct_affordable
                FROM arb_scan_log
                """);
        out.put("arbSummary", arbSummary);

        // 4. Latest scan snapshot top 12 carries
        List<Map<String, Object>> latestCarries = jdbc.queryForList("""
                SELECT symbol, fut_symbol, to_char(expiry, 'YYYY-MM-DD') AS expiry, days, lot_size,
                       ROUND(lot_capital::numeric, 0)::float8 AS lot_capital,
                       ROUND(basis_pct::numeric, 2)::float8 AS basis_pct,
                       ROUND(net_pct::numeric, 2)::float8 AS net_pct,
                       ROUND(annual_pct::numeric, 2)::float8 AS annual_pct,
                       affordable,
                       to_char(at, 'YYYY-MM-DD HH24:MI') AS at
                FROM arb_scan_log
                WHERE at >= (SELECT MAX(at) - INTERVAL '2 minutes' FROM arb_scan_log)
                ORDER BY annual_pct DESC
                LIMIT 12
                """);
        out.put("latestCarries", latestCarries);

        // 5. ETF premium / discount scanner stats
        Map<String, Object> etfStats = new LinkedHashMap<>();
        etfStats.put("checks", jdbc.queryForObject("SELECT COUNT(*) FROM etf_checks", Long.class));
        etfStats.put("gapEvents", jdbc.queryForObject("SELECT COUNT(*) FROM etf_gap_events", Long.class));
        etfStats.put("latestDay", jdbc.queryForObject("SELECT to_char(MAX(day), 'YYYY-MM-DD') FROM etf_checks", String.class));
        out.put("etfStats", etfStats);

        // 6. NIFTY & BANKNIFTY cash-futures basis vs fair carry (6.5% p.a.)
        out.put("indexBasis", idxBasis);
        out.put("carryRatePct", CARRY_RATE * 100.0);
        return out;
    }

    private List<Map<String, Object>> computeIndexBasis() {
        List<Map<String, Object>> rows = new ArrayList<>();
        LocalDate today = LocalDate.now(MarketCalendar.IST);
        List<Object[]> specs = List.of(
                new Object[]{"NIFTY", "NSE:NIFTY 50", "NIFTY_50"},
                new Object[]{"BANKNIFTY", "NSE:NIFTY BANK", "NIFTY_BANK"}
        );
        try {
            for (Object[] sp : specs) {
                String name = (String) sp[0];
                String spotKey = (String) sp[1];
                String dbSym = (String) sp[2];
                KiteInstruments.IndexDerivative fut = instruments.indexDerivatives(name, today).stream()
                        .filter(d -> "FUT".equalsIgnoreCase(d.type()) && !d.expiry().isBefore(today))
                        .min((a, b) -> a.expiry().compareTo(b.expiry()))
                        .orElse(null);
                if (fut == null) continue;
                String futKey = "NFO:" + fut.tradingSymbol();
                double spot = 0, futPx = 0;
                String source = "LIVE";
                try {
                    Map<String, KiteQuoteClient.Raw> q = quotes.quotes(List.of(spotKey, futKey));
                    KiteQuoteClient.Raw qs = q.get(spotKey);
                    KiteQuoteClient.Raw qf = q.get(futKey);
                    if (qs != null && qs.ltp() > 0) spot = qs.ltp();
                    if (qf != null && qf.ltp() > 0) futPx = qf.ltp();
                } catch (Exception ignored) {}
                if (spot <= 0) {
                    source = "EOD";
                    Double dbS = jdbc.query("SELECT close::float8 FROM market_bars WHERE symbol=? AND timeframe='day' ORDER BY ts DESC LIMIT 1",
                            rs -> rs.next() ? rs.getDouble(1) : null, dbSym);
                    if (dbS != null) spot = dbS;
                }
                if (spot <= 0 || futPx <= 0) continue;
                long dte = Math.max(1, ChronoUnit.DAYS.between(today, fut.expiry()));
                double fair = spot * (1.0 + CARRY_RATE * (dte / 365.0));
                double basisPts = futPx - spot;
                double vsFairPts = futPx - fair;
                double basisPct = (basisPts / spot) * 100.0;
                double netPct = (basisPts / spot - IDX_RT_COST_PCT) * 100.0;
                double annPct = netPct * (365.0 / dte);
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("index", name);
                m.put("future", fut.tradingSymbol());
                m.put("expiry", fut.expiry().toString());
                m.put("dte", dte);
                m.put("spot", round2(spot));
                m.put("futPrice", round2(futPx));
                m.put("fairPrice", round2(fair));
                m.put("basisPts", round2(basisPts));
                m.put("vsFairPts", round2(vsFairPts));
                m.put("basisPct", round2(basisPct));
                m.put("estAnnNetPct", round2(annPct));
                m.put("lotSize", fut.lotSize());
                m.put("source", source);
                rows.add(m);
            }
        } catch (Exception e) {
            log.debug("indexBasis unavailable: {}", e.getMessage());
        }
        return rows;
    }

    private static double round2(double v) {
        return Double.isFinite(v) ? Math.round(v * 100.0) / 100.0 : 0.0;
    }
}
