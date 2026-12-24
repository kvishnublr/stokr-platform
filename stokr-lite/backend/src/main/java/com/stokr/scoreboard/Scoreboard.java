package com.stokr.scoreboard;

import com.stokr.marketdata.MarketCalendar;
import com.stokr.rotation.RotationBook;
import com.stokr.rotation.RotationService;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * One scoreboard for every paper strategy, each judged by a rule written down before the results came in: enough
 * evidence (weeks, trades or expiry days), and then a pass mark that beats simply holding the liquid ETF. Verdicts:
 * NOT_STARTED, COLLECTING (not enough evidence yet), STUCK (should be trading by now and is not), PASSING, FAILING.
 * Paper only: this reads what the strategies recorded and changes nothing.
 */
@Service
@RequiredArgsConstructor
public class Scoreboard {

    public static final double ETF_PCT = 6.5;
    /** Haircut on pledged liquid ETF (cash-equivalent collateral at Zerodha). */
    static final double ETF_HAIRCUT = 0.10;
    /**
     * Cash kept aside for the futures leg's daily mark-to-market: losses are settled in cash every day, while the
     * offsetting option gain only arrives at expiry. 5% of the notional covers a 5% adverse move (kept in unpledged liquid ETF).
     */
    static final double MTM_BUFFER = 0.05;
    /** Reversals must add at least this much a year on top of the ETF, on all the capital they tie up. */
    static final double REVERSAL_EXTRA_PCT = 3.0;

    private final JdbcTemplate jdbc;
    private final RotationService rotation;

    @org.springframework.beans.factory.annotation.Value("${stokr.mispricing.expiry-book.enabled:false}")
    boolean expiryBookEnabled = false;
    @org.springframework.beans.factory.annotation.Value("${stokr.mispricing.expiry-book.on-for:SENSEX}")
    String expiryBookOnFor = "SENSEX";

    /** The evidence and the verdict for one strategy. */
    public record Gate(String rule, int have, int need, String unit) {
    }

    /** Verdict from the evidence: pure, so the rules can be tested. */
    static String verdict(boolean started, boolean stuck, Gate g, boolean passMark) {
        if (!started) return "NOT_STARTED";
        if (stuck) return "STUCK";
        if (g.have() < g.need()) return "COLLECTING";
        return passMark ? "PASSING" : "FAILING";
    }

    /** Return on capital per year: {@code net} earned on {@code capitalDays} rupee-days of capital. */
    static Double annual(double net, double capitalDays) {
        return capitalDays <= 0 ? null : round(net / capitalDays * 365 * 100);
    }

    public Map<String, Object> board() {
        LocalDate today = LocalDate.now(MarketCalendar.IST);
        List<Map<String, Object>> rows = new ArrayList<>();
        rows.add(reversals(today));
        rows.add(expiry("NIFTY", today));
        rows.add(expiry("SENSEX", today));
        rows.add(cashFutures(today));
        rows.add(rotation(today));
        rows.add(buybacks());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("asOf", today.toString());
        out.put("etfPct", ETF_PCT);
        out.put("strategies", rows);
        Map<String, Long> counts = new LinkedHashMap<>();
        for (Map<String, Object> r : rows) counts.merge((String) r.get("verdict"), 1L, Long::sum);
        out.put("counts", counts);
        return out;
    }

    private Map<String, Object> row(String key, String name, String page, String how) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("key", key);
        m.put("name", name);
        m.put("page", page);
        m.put("how", how);
        return m;
    }

    private static void judge(Map<String, Object> m, boolean started, boolean stuck, Gate g, boolean pass, String why) {
        m.put("gate", Map.of("rule", g.rule(), "have", g.have(), "need", g.need(), "unit", g.unit()));
        m.put("verdict", verdict(started, stuck, g, pass));
        m.put("why", why);
    }

    // ------------------------------------------------------------------ reversals (locked at entry, held to expiry)
    private Map<String, Object> reversals(LocalDate today) {
        Map<String, Object> m = row("REVERSALS", "Reversals", "/positions", "Option-futures reversal locked at entry, held to the monthly expiry on margin.");
        Map<String, Object> a = jdbc.queryForMap("""
                SELECT MIN(entry_at) AS first, COUNT(*) FILTER (WHERE status = 'OPEN') AS open,
                       COUNT(*) FILTER (WHERE status <> 'OPEN') AS closed,
                       COUNT(*) FILTER (WHERE status <> 'OPEN' AND exit_net > 0) AS wins,
                       COALESCE(SUM(exit_net) FILTER (WHERE status <> 'OPEN'), 0) AS net,
                       COALESCE(SUM((margin / :hc + :buf * strike * lots * lot) * GREATEST(1, DATE_PART('day', exit_at - entry_at))) FILTER (WHERE status <> 'OPEN'), 0) AS cap_days,
                       COALESCE(SUM(hold_cash) FILTER (WHERE status = 'OPEN'), 0) AS locked,
                       COALESCE(SUM(margin) FILTER (WHERE status = 'OPEN'), 0) AS margin_now,
                       COALESCE(SUM((margin / :hc + :buf * strike * lots * lot) * GREATEST(1, expiry - entry_at::date)) FILTER (WHERE status = 'OPEN'), 0) AS open_cap_days,
                       COALESCE(SUM(margin / :hc + :buf * strike * lots * lot) FILTER (WHERE status = 'OPEN'), 0) AS capital_now
                FROM mispricing_positions""".replace(":hc", String.valueOf(1 - ETF_HAIRCUT)).replace(":buf", String.valueOf(MTM_BUFFER)));
        int closed = n(a.get("closed")), wins = n(a.get("wins")), open = n(a.get("open"));
        double net = d(a.get("net")), locked = d(a.get("locked"));
        Double annual = annual(net, d(a.get("cap_days")));
        Double lockedAnnual = annual(locked, d(a.get("open_cap_days")));
        LocalDate first = a.get("first") instanceof Timestamp t ? t.toLocalDateTime().toLocalDate() : null;
        int weeks = first == null ? 0 : (int) (ChronoUnit.DAYS.between(first, today) / 7);
        m.put("since", first == null ? null : first.toString());
        m.put("weeks", weeks);
        m.put("closed", closed);
        m.put("wins", wins);
        m.put("open", open);
        m.put("net", round(net));
        m.put("lockedOpen", round(locked));
        m.put("capitalNow", round(d(a.get("capital_now"))));
        m.put("marginNow", round(d(a.get("margin_now"))));
        m.put("extraOverEtf", true);   // the per-year figure is earned on top of the ETF the margin and buffer sit in
        m.put("extraBar", REVERSAL_EXTRA_PCT);
        m.put("annualPct", annual);
        m.put("lockedAnnualPct", lockedAnnual);
        Gate g = new Gate("4 closed at expiry and 8 weeks; every one positive and adding over " + REVERSAL_EXTRA_PCT
                + "%/yr on top of the ETF, on margin (pledged ETF after its 10% haircut) plus a 5% cash buffer for the futures' daily MTM",
                Math.min(closed, weeks >= 8 ? closed : Math.min(closed, 3)), 4, "closed");
        boolean pass = closed > 0 && wins == closed && annual != null && annual >= REVERSAL_EXTRA_PCT;
        boolean stuck = first != null && weeks >= 4 && open == 0 && closed == 0;
        judge(m, first != null, stuck, g, pass, lockedAnnual == null ? null
                : "Open book locks " + round(locked) + " ≈ +" + lockedAnnual + "%/yr on top of the ETF's " + ETF_PCT
                + "% (capital counted: margin after the ETF haircut plus a 5% MTM cash buffer), if held to expiry.");
        return m;
    }

    // ------------------------------------------------------------------ expiry settlement books (one per index)
    private Map<String, Object> expiry(String u, LocalDate today) {
        Map<String, Object> m = row("EXPIRY_" + u, u + " expiry book", "/mispricing", "Options bought 15:10-15:20 on expiry day below their settlement value, held to the 15:30 average.");
        List<Map<String, Object>> days = jdbc.queryForList("""
                SELECT day, COUNT(*) FILTER (WHERE status <> 'SKIPPED') AS taken, COUNT(*) AS decisions,
                       SUM(net) FILTER (WHERE status <> 'SKIPPED') AS net, COALESCE(SUM(capital) FILTER (WHERE status <> 'SKIPPED'), 0) AS capital
                FROM expiry_positions WHERE underlying = ? GROUP BY day ORDER BY day""", u);
        int observed = days.size(), traded = 0, winDays = 0;
        double net = 0, capDays = 0;
        List<Map<String, Object>> series = new ArrayList<>();
        for (Map<String, Object> r : days) {
            if (n(r.get("taken")) == 0 || r.get("net") == null) continue;
            traded++;
            double dn = d(r.get("net"));
            net += dn;
            capDays += d(r.get("capital"));   // capital is tied up for the day only
            if (dn > 0) winDays++;
            series.add(Map.of("day", String.valueOf(r.get("day")), "net", round(dn)));
        }
        m.put("since", observed == 0 ? null : String.valueOf(days.get(0).get("day")));
        m.put("expiryDays", observed);
        m.put("closed", traded);
        m.put("wins", winDays);
        m.put("net", round(net));
        m.put("annualPct", null);   // capital is used for minutes on one day a week: per-year return on it is not meaningful
        m.put("perExpiry", traded == 0 ? null : round(net / traded));
        m.put("series", series);
        Gate g = new Gate("6 expiry days with trades; profit on at least 4 of 6 and in total", traded, 6, "expiry days traded");
        boolean pass = net > 0 && winDays * 3 >= traded * 2;
        boolean stuck = observed >= 2 && traded == 0;
        judge(m, observed > 0, stuck, g, pass, stuck ? observed + " expiry days watched, nothing passed the live filters (the replay did trade): see the filter audit." : null);
        boolean onForU = expiryBookOnFor != null && java.util.Arrays.stream(expiryBookOnFor.split(",")).anyMatch(x -> x.trim().equalsIgnoreCase(u));
        if (onForU) m.put("why", "Back on for " + u + " from 24 Dec 2026 on paper with the strict rules (fixed ±200-point worst-case guard, 2% minimum edge, in-the-money only).");
        if (!expiryBookEnabled && !onForU) {
            m.put("verdict", "RETIRED");
            m.put("why", "Switched off 15 Dec 2026: replays of 8, 10 and 15 Dec made +1,229 in total while risking about 9,000 per trade. "
                    + "Not worth the risk. The settlement monitor still records the window, so it can be re-checked later.");
        }
        return m;
    }

    // ------------------------------------------------------------------ cash-futures arbitrage
    private Map<String, Object> cashFutures(LocalDate today) {
        Map<String, Object> m = row("CASH_FUTURES", "Cash-futures arbitrage", "/arbitrage", "Buy a stock, sell its future, unwind on expiry: a fixed spread, near risk-free.");
        Map<String, Object> a = jdbc.queryForMap("""
                SELECT COUNT(*) FILTER (WHERE status = 'CLOSED') AS closed, COUNT(*) FILTER (WHERE status = 'CLOSED' AND net_pnl > 0) AS wins,
                       COUNT(*) FILTER (WHERE status = 'OPEN') AS open, COALESCE(SUM(net_pnl) FILTER (WHERE status = 'CLOSED'), 0) AS net,
                       COALESCE(SUM(capital * GREATEST(1, DATE_PART('day', exited_at - entered_at))) FILTER (WHERE status = 'CLOSED'), 0) AS cap_days
                FROM arb_positions""");
        List<Map<String, Object>> scan = jdbc.queryForList("""
                WITH s AS (SELECT at, max(annual_pct) FILTER (WHERE affordable) AS fit FROM arb_scan_log GROUP BY at)
                SELECT at::date AS day, percentile_cont(0.5) WITHIN GROUP (ORDER BY fit) AS median_fit FROM s GROUP BY 1 ORDER BY 1""");
        int scanDays = scan.size(), goodDays = 0;
        for (Map<String, Object> r : scan) if (r.get("median_fit") instanceof Number x && x.doubleValue() >= ETF_PCT + 2) goodDays++;
        int closed = n(a.get("closed"));
        double net = d(a.get("net"));
        m.put("since", scanDays == 0 ? null : String.valueOf(scan.get(0).get("day")));
        m.put("closed", closed);
        m.put("wins", n(a.get("wins")));
        m.put("open", n(a.get("open")));
        m.put("net", round(net));
        m.put("annualPct", annual(net, d(a.get("cap_days"))));
        m.put("scanDays", scanDays);
        m.put("goodScanDays", goodDays);
        Gate g = new Gate("20 market days of scans; the best spread that fits the capital beats ETF + 2% (8.5%/yr) on at least half of them", scanDays, 20, "scan days");
        boolean pass = goodDays * 2 >= scanDays && net >= 0;
        judge(m, scanDays > 0 || closed > 0, false, g, pass,
                scanDays == 0 ? null : goodDays + " of " + scanDays + " scan days had a fitting spread over 8.5%/yr.");
        return m;
    }

    // ------------------------------------------------------------------ month-end rotation
    private Map<String, Object> rotation(LocalDate today) {
        Map<String, Object> m = row("ROTATION", "Month-end rotation", "/rotation", "NIFTYBEES held over the turn of each month, liquid ETF otherwise.");
        RotationBook b;
        try {
            b = rotation.book();
        } catch (Exception e) {
            b = null;
        }
        List<RotationBook.Trade> t = b == null || b.trades == null ? List.of() : b.trades;
        double net = 0, alt = 0;
        int wins = 0;
        for (RotationBook.Trade x : t) {
            net += x.netPnl();
            alt += x.liquidAlternative();
            if (x.netPnl() > x.liquidAlternative()) wins++;
        }
        boolean holding = b != null && b.qty > 0;
        m.put("since", t.isEmpty() ? (holding ? String.valueOf(b.buyDate) : null) : t.get(0).buyDate().toString());
        m.put("closed", t.size());
        m.put("wins", wins);
        m.put("open", holding ? 1 : 0);
        m.put("net", round(net));
        m.put("vsLiquid", round(net - alt));
        Gate g = new Gate("6 month-ends; together beat leaving the money in the liquid ETF", t.size(), 6, "month-ends");
        judge(m, !t.isEmpty() || holding, false, g, net > alt, null);
        return m;
    }

    // ------------------------------------------------------------------ buybacks
    private Map<String, Object> buybacks() {
        Map<String, Object> m = row("BUYBACKS", "Buybacks", "/buybacks", "Tender offers, bought only when the gap pays at 20% accepted (about 40%+). Dormant until one does.");
        Map<String, Object> a = jdbc.queryForMap("""
                SELECT COUNT(*) FILTER (WHERE status = 'SETTLED') AS closed, COUNT(*) FILTER (WHERE status = 'SETTLED' AND net > 0) AS wins,
                       COUNT(*) FILTER (WHERE status = 'OPEN') AS open, COUNT(*) FILTER (WHERE status = 'SKIPPED') AS skipped,
                       COALESCE(SUM(net) FILTER (WHERE status = 'SETTLED'), 0) AS net FROM buyback_paper""");
        int closed = n(a.get("closed"));
        double net = d(a.get("net"));
        m.put("closed", closed);
        m.put("wins", n(a.get("wins")));
        m.put("open", n(a.get("open")));
        m.put("net", round(net));
        Integer offers = jdbc.queryForObject("SELECT COUNT(*) FROM buyback_offers", Integer.class);
        m.put("since", null);
        Gate g = new Gate("4 settled paper trades; profit in total", closed, 4, "settled");
        judge(m, closed + n(a.get("open")) > 0, false, g, net > 0,
                "Replayed " + (offers == null ? 0 : offers) + " past offers: the rule would have skipped all of them (see Buybacks › History).");
        if ("NOT_STARTED".equals(m.get("verdict"))) m.put("verdict", "DORMANT");
        return m;
    }

    private static int n(Object o) {
        return o instanceof Number x ? x.intValue() : 0;
    }

    private static double d(Object o) {
        return o instanceof Number x ? x.doubleValue() : 0;
    }

    static double round(double v) {
        return Math.round(v * 100) / 100.0;
    }
}
