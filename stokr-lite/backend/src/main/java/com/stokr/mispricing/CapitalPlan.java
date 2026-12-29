package com.stokr.mispricing;

import com.stokr.marketdata.MarketCalendar;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Date;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The whole paper account as one plan: the capital sits in a liquid ETF (earning daily), one slice pledged as margin for
 * reversals (locked to expiry), the other turned into cash for the expiry books on expiry days. Week by week: liquid-fund
 * interest, expiry-book results per index, and reversal profit locked in that week (paid at expiry). Paper accounting only.
 */
@Service
public class CapitalPlan {

    private final JdbcTemplate jdbc;
    private final ExpiryWatchers watchers;

    @Value("${stokr.plan.capital:500000}")
    double capital = 500000;
    @Value("${stokr.plan.reversal-slice:500000}")
    double reversalSlice = 500000;
    /** 0 since the expiry book was switched off (15 Dec 2026). */
    @Value("${stokr.plan.expiry-slice:0}")
    double expirySlice = 0;
    @Value("${stokr.plan.liquid-rate-pct:6.5}")
    double liquidRatePct = 6.5;
    @Value("${stokr.plan.start:2026-12-07}")
    String start = "2026-12-07";

    public CapitalPlan(JdbcTemplate jdbc, ExpiryWatchers watchers) {
        this.jdbc = jdbc;
        this.watchers = watchers;
    }

    public Map<String, Object> view(int weeks) {
        LocalDate today = LocalDate.now(MarketCalendar.IST);
        LocalDate planStart = LocalDate.parse(start);
        Map<String, Object> out = new LinkedHashMap<>();
        Map<String, Object> plan = new LinkedHashMap<>();
        plan.put("capital", capital);
        plan.put("liquidRatePct", liquidRatePct);
        plan.put("start", planStart.toString());
        List<Map<String, Object>> slices = new ArrayList<>();
        slices.add(Map.of("name", "Reversals", "amount", reversalSlice, "how",
                "Liquid ETF pledged as margin (10% haircut) plus 5% of notional kept as cash for the futures' daily MTM; locked to monthly expiry"));
        if (expirySlice > 0) slices.add(Map.of("name", "Expiry books", "amount", expirySlice, "how",
                "Liquid ETF turned into cash the day before each expiry; options bought 15:10-15:20, settled 15:30"));
        plan.put("slices", slices);
        out.put("plan", plan);

        // reversal margin in use now against its slice
        double marginUsed = num(jdbc.queryForObject("SELECT COALESCE(SUM(margin), 0) FROM mispricing_positions WHERE status = 'OPEN'", Double.class));
        double lockedOpen = num(jdbc.queryForObject("SELECT COALESCE(SUM(hold_cash), 0) FROM mispricing_positions WHERE status = 'OPEN'", Double.class));
        double tiedUsed = num(jdbc.queryForObject("SELECT COALESCE(SUM(margin / " + (1 - PositionBook.ETF_HAIRCUT) + " + "
                + PositionBook.MTM_BUFFER + " * strike * lots * lot), 0) FROM mispricing_positions WHERE status = 'OPEN'", Double.class));
        Map<String, Object> now = new LinkedHashMap<>();
        now.put("reversalMarginUsed", round(marginUsed));
        now.put("reversalCapitalUsed", round(tiedUsed));
        now.put("reversalSlice", reversalSlice);
        now.put("reversalOverBy", round(Math.max(0, tiedUsed - reversalSlice)));
        now.put("reversalLockedOpen", round(lockedOpen));
        out.put("now", now);

        // the coming expiries per index (from the exchanges' option lists) plus NIFTY's weekly Tuesday
        out.put("upcoming", upcoming(today));

        // week by week from the plan start
        List<Map<String, Object>> rows = new ArrayList<>();
        LocalDate firstMonday = planStart.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
        LocalDate thisMonday = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
        LocalDate from = thisMonday.minusWeeks(Math.max(0, weeks - 1));
        if (from.isBefore(firstMonday)) from = firstMonday;
        double tLiquid = 0, tExpiry = 0, tRev = 0, tBuy = 0, tEngine = 0, tMovers = 0;
        for (LocalDate wk = from; !wk.isAfter(thisMonday); wk = wk.plusWeeks(1)) {
            LocalDate end = wk.plusDays(6);
            LocalDate accrueFrom = wk.isBefore(planStart) ? planStart : wk;
            LocalDate accrueTo = end.isAfter(today) ? today : end;
            long days = Math.max(0, ChronoUnit.DAYS.between(accrueFrom, accrueTo) + 1);
            double liquid = capital * liquidRatePct / 100 * days / 365;
            Map<String, Double> byIndex = new LinkedHashMap<>();
            int openExpiry = 0;
            for (Map<String, Object> r : jdbc.queryForList("""
                    SELECT underlying, COALESCE(SUM(net), 0) AS net, COUNT(*) FILTER (WHERE status = 'OPEN') AS open
                    FROM expiry_positions WHERE day >= ? AND day <= ? AND status <> 'SKIPPED' GROUP BY underlying ORDER BY underlying""",
                    Date.valueOf(wk), Date.valueOf(end))) {
                byIndex.put((String) r.get("underlying"), round(num(r.get("net"))));
                openExpiry += ((Number) r.get("open")).intValue();
            }
            double expiry = byIndex.values().stream().mapToDouble(Double::doubleValue).sum();
            double rev = num(jdbc.queryForObject("""
                    SELECT COALESCE(SUM(hold_cash), 0) FROM mispricing_positions WHERE entry_at >= ? AND entry_at < ?""",
                    Double.class, java.sql.Timestamp.valueOf(wk.atStartOfDay()), java.sql.Timestamp.valueOf(end.plusDays(1).atStartOfDay())));
            // buybacks: settled paper positions, in the week the unaccepted shares were sold (their own ~2 lakh, outside the slices)
            double buyb = num(jdbc.queryForObject("""
                    SELECT COALESCE(SUM(net), 0) FROM buyback_paper
                    WHERE status = 'SETTLED' AND COALESCE(sell_date, settled_at::date) BETWEEN ? AND ?""",
                    Double.class, Date.valueOf(wk), Date.valueOf(end)));
            // Options strategy engine (live_positions closed/exited in the week)
            double enginePnl = num(jdbc.queryForObject("""
                    SELECT COALESCE(SUM(current_pnl), 0) FROM live_positions
                    WHERE status <> 'OPEN' AND exited_at >= ? AND exited_at < ?""",
                    Double.class, java.sql.Timestamp.valueOf(wk.atStartOfDay()), java.sql.Timestamp.valueOf(end.plusDays(1).atStartOfDay())));
            // Morning Movers (Intraday + Positional) closed paper trades in the week
            double moversPnl = num(jdbc.queryForObject("""
                    SELECT COALESCE(SUM(net), 0) FROM mover_trades
                    WHERE status = 'CLOSED' AND day >= ? AND day <= ?""",
                    Double.class, Date.valueOf(wk), Date.valueOf(end)));
            double wkTotal = liquid + expiry + rev + buyb + enginePnl + moversPnl;
            Map<String, Object> v = new LinkedHashMap<>();
            v.put("week", wk.toString());
            v.put("liquidInterest", round(liquid));
            v.put("expiryBooks", round(expiry));
            v.put("expiryByIndex", byIndex);
            v.put("expiryOpen", openExpiry);
            v.put("reversalsLocked", round(rev));
            v.put("buybacks", round(buyb));
            v.put("strategyEngine", round(enginePnl));
            v.put("morningMovers", round(moversPnl));
            v.put("total", round(wkTotal));
            v.put("returnPct", round(wkTotal / capital * 100));
            v.put("partial", end.isAfter(today));
            rows.add(0, v);
            tLiquid += liquid;
            tExpiry += expiry;
            tRev += rev;
            tBuy += buyb;
            tEngine += enginePnl;
            tMovers += moversPnl;
        }
        out.put("weeks", rows);
        double grand = tLiquid + tExpiry + tRev + tBuy + tEngine + tMovers;
        Map<String, Object> tot = new LinkedHashMap<>();
        tot.put("liquidInterest", round(tLiquid));
        tot.put("expiryBooks", round(tExpiry));
        tot.put("reversalsLocked", round(tRev));
        tot.put("buybacks", round(tBuy));
        tot.put("strategyEngine", round(tEngine));
        tot.put("morningMovers", round(tMovers));
        tot.put("total", round(grand));
        tot.put("returnPct", round(grand / capital * 100));
        out.put("totals", tot);
        out.put("notes", List.of(
                "Paper accounting. Liquid-fund interest is accrued on the whole capital at the plan rate; on expiry days the expiry slice is briefly in cash.",
                "Buybacks count in the week the unaccepted shares are sold; each needs its own ~2 lakh for 3-4 weeks, on top of the slices above.",
                "Reversals count in the week they are entered at the cash they lock (paid at their expiry); early unwinds change it.",
                "Check with Zerodha: share of margin that must be cash or cash-equivalent (liquid ETFs usually qualify), and when sale proceeds become usable for buying options."));
        return out;
    }

    private volatile List<Map<String, Object>> upcomingCache;
    private volatile long upcomingAt;
    private volatile LocalDate upcomingDay;

    /**
     * The next expiry per index. NIFTY's weekly is Tuesday, or the trading day before when Tuesday is a holiday; the others
     * come from the exchanges' option lists (slow to read, so cached for 30 minutes).
     */
    List<Map<String, Object>> upcoming(LocalDate today) {
        long now = System.currentTimeMillis();
        if (upcomingCache != null && today.equals(upcomingDay) && now - upcomingAt < 30 * 60_000) return upcomingCache;
        List<Map<String, Object>> upcoming = new ArrayList<>();
        LocalDate tue = today.with(TemporalAdjusters.nextOrSame(DayOfWeek.TUESDAY));
        LocalDate nifty = tue;
        while (!MarketCalendar.isTradingDay(nifty)) nifty = nifty.minusDays(1);
        if (nifty.isBefore(today)) {   // this week's moved expiry already passed: next week's
            tue = tue.plusWeeks(1);
            nifty = tue;
            while (!MarketCalendar.isTradingDay(nifty)) nifty = nifty.minusDays(1);
        }
        upcoming.add(Map.of("index", "NIFTY",
                "expiresToday", nifty.equals(today),
                "next", nifty + " " + nifty.getDayOfWeek().toString().substring(0, 3) + (nifty.equals(tue) ? " (weekly)" : " (weekly, moved: holiday)")));
        try {
            for (var e : watchers.upcomingExpiries().entrySet()) {
                upcoming.add(Map.of("index", e.getKey(),
                        "expiresToday", String.valueOf(e.getValue()).startsWith(today.toString()),
                        "next", e.getValue()));
            }
        } catch (Exception ignored) {
            // the schedule is a convenience; the plan stands without it
        }
        upcomingCache = upcoming;
        upcomingAt = now;
        upcomingDay = today;
        return upcoming;
    }

    private static double num(Object o) {
        return o instanceof Number n ? n.doubleValue() : 0;
    }

    private static double round(double v) {
        return Math.round(v * 100) / 100.0;
    }
}
