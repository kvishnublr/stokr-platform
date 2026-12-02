package com.stokr.core.risk;

import com.stokr.core.cost.CostModel;
import com.stokr.core.engine.ClosedTrade;
import com.stokr.core.engine.OpenTrade;
import com.stokr.core.engine.TradePlan;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.temporal.TemporalAdjusters;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;

/**
 * Gatekeeper for every entry, live and in backtests: daily and weekly loss stops, position
 * and entry caps, one position per instrument, and a per-trade risk budget.
 */
public final class RiskManager {

    private final RiskConfig config;
    private final Map<LocalDate, Double> realizedByDay = new HashMap<>();
    private final Map<LocalDate, Integer> entriesByDay = new HashMap<>();
    private LocalDate haltedDay;
    /** Loss room left this month, refreshed at every engine step (see {@link #checkStops}). */
    private double monthRoom = Double.POSITIVE_INFINITY;

    /** Share of this month's realized profit that may be put back at risk ("house money"). */
    public static final double PROFIT_CUSHION_SHARE = 0.5;
    private String haltReason;

    public RiskManager(RiskConfig config) {
        this.config = config;
    }

    public RiskConfig config() { return config; }

    /**
     * Portfolio positions (long-term allocation holdings) are sized by allocation, not by a stop: they
     * are kept out of the per-trade risk, open-position, entries-per-day and daily/weekly loss
     * limits (which are for trading risk) and are capped by total exposure instead.
     */
    public static boolean isPortfolio(Map<String, Object> meta) {
        return meta != null && Boolean.TRUE.equals(meta.get("portfolio"));
    }

    /** Max share of capital held in portfolio positions. */
    public static final double MAX_PORTFOLIO_EXPOSURE = 1.0;

    /** Restores realized P&L for a day after a restart. */
    public void seedRealized(LocalDate day, double pnl) {
        realizedByDay.merge(day, pnl, Double::sum);
    }

    public void recordEntry(LocalDate day) {
        entriesByDay.merge(day, 1, Integer::sum);
    }

    public void recordClose(ClosedTrade t) {
        if (isPortfolio(t.meta())) return;
        realizedByDay.merge(t.exitTime().toLocalDate(), t.netPnl(), Double::sum);
    }

    /** Realized P&L today plus the open positions' current marks. */
    public double dayPnl(LocalDate day, Collection<OpenTrade> open) {
        double u = 0;
        for (OpenTrade t : open) if (!isPortfolio(t.meta)) u += t.lastPnl;
        return realizedByDay.getOrDefault(day, 0.0) + u;
    }

    public double weekPnl(LocalDate day, Collection<OpenTrade> open) {
        LocalDate monday = day.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
        double r = 0;
        for (var e : realizedByDay.entrySet()) {
            if (!e.getKey().isBefore(monday) && !e.getKey().isAfter(day)) r += e.getValue();
        }
        double u = 0;
        for (OpenTrade t : open) if (!isPortfolio(t.meta)) u += t.lastPnl;
        return r + u;
    }

    public double monthPnl(LocalDate day, Collection<OpenTrade> open) {
        LocalDate first = day.withDayOfMonth(1);
        double r = 0;
        for (var e : realizedByDay.entrySet()) {
            if (!e.getKey().isBefore(first) && !e.getKey().isAfter(day)) r += e.getValue();
        }
        double u = 0;
        for (OpenTrade t : open) if (!isPortfolio(t.meta)) u += t.lastPnl;
        return r + u;
    }

    /**
     * True when today's, this week's or this month's loss limit is hit; entries stop for the rest of
     * the day. The weekly and monthly limits stay hit on later days because their P&L stays below
     * the limit while no new trades are taken.
     */
    public boolean checkStops(LocalDate day, Collection<OpenTrade> open) {
        monthRoom = monthlyRoom(day, open);
        if (day.equals(haltedDay)) return true;
        double d = dayPnl(day, open);
        if (d <= -config.maxDailyLoss()) return halt(day, "Daily loss limit hit (" + Math.round(d) + ")");
        double w = weekPnl(day, open);
        if (w <= -config.maxWeeklyLoss()) return halt(day, "Weekly loss limit hit (" + Math.round(w) + ")");
        if (config.maxMonthlyLossPct() > 0) {
            double m = monthPnl(day, open);
            if (m <= -config.maxMonthlyLoss()) return halt(day, "Monthly loss limit hit (" + Math.round(m) + "): no entries until next month");
        }
        return false;
    }

    /**
     * How much more may be put at risk this month without the monthly limit being breached if every
     * open trade hits its stop: the limit, minus realized losses (plus half of realized profit), minus
     * the stop risk of trades already open. Unlimited when no monthly limit is set.
     */
    public double monthlyRoom(LocalDate day, Collection<OpenTrade> open) {
        if (config.maxMonthlyLossPct() <= 0) return Double.POSITIVE_INFINITY;
        LocalDate first = day.withDayOfMonth(1);
        double realized = 0;
        for (var e : realizedByDay.entrySet()) {
            if (!e.getKey().isBefore(first) && !e.getKey().isAfter(day)) realized += e.getValue();
        }
        double reserved = 0;
        for (OpenTrade t : open) if (!isPortfolio(t.meta)) reserved += Math.max(0, t.riskRupees);
        double cushion = realized > 0 ? PROFIT_CUSHION_SHARE * realized : realized;
        return Math.max(0, config.maxMonthlyLoss() + cushion - reserved);
    }

    /** Risk a new trade may take now: the per-trade budget, capped by the monthly room left. */
    public double tradeBudget() {
        return Math.min(config.riskPerTrade(), monthRoom);
    }

    private boolean halt(LocalDate day, String why) {
        haltedDay = day;
        haltReason = why;
        return true;
    }

    public boolean haltedOn(LocalDate day) { return day.equals(haltedDay); }

    public String haltReason() { return haltReason; }

    /** Null when the plan may open, otherwise the reason it may not. */
    public String rejectReason(TradePlan plan, LocalDate day, Collection<OpenTrade> open) {
        if (haltedOn(day)) return "Trading halted: " + haltReason;
        if (isPortfolio(plan.meta())) return portfolioReject(plan, open);
        if (entriesByDay.getOrDefault(day, 0) >= config.maxEntriesPerDay()) return "Max entries per day reached";
        boolean options = plan.product() == CostModel.Product.OPTIONS;
        long sameKind = open.stream().filter(t -> !isPortfolio(t.meta))
                .filter(t -> (t.product == CostModel.Product.OPTIONS) == options).count();
        if (options && sameKind >= config.maxOpenOptions()) return "Max open option positions reached";
        if (!options && sameKind >= config.maxOpenEquity()) return "Max open cash positions reached";
        if (open.stream().anyMatch(t -> t.reference.equals(plan.reference()))) {
            return "Already have a position on " + plan.reference();
        }
        if (plan.riskRupees() <= 0) return "Plan has no defined risk";
        if (plan.riskRupees() > config.riskPerTrade() * 1.5) {
            return "Risk " + Math.round(plan.riskRupees()) + " exceeds per-trade budget " + Math.round(config.riskPerTrade());
        }
        if (plan.riskRupees() > monthRoom * 1.05) {
            return "Risk " + Math.round(plan.riskRupees()) + " exceeds this month's remaining loss room " + Math.round(monthRoom);
        }
        return null;
    }

    private String portfolioReject(TradePlan plan, Collection<OpenTrade> open) {
        if (plan.product() == CostModel.Product.OPTIONS) return "Portfolio positions must be cash";
        if (open.stream().anyMatch(t -> t.reference.equals(plan.reference()))) {
            return "Already have a position on " + plan.reference();
        }
        double held = 0;
        for (OpenTrade t : open) {
            if (isPortfolio(t.meta)) held += notional(t.entryPrices, t.legs);
        }
        Object n = plan.meta().get("notional");
        double add = n instanceof Number x ? x.doubleValue() : 0;
        if (add <= 0) return "Portfolio plan has no notional";
        if (held + add > config.capital() * MAX_PORTFOLIO_EXPOSURE * 1.02) {
            return "Portfolio exposure " + Math.round(held + add) + " would exceed capital " + Math.round(config.capital());
        }
        return null;
    }

    private static double notional(double[] prices, java.util.List<com.stokr.core.model.Leg> legs) {
        double s = 0;
        for (int i = 0; i < legs.size(); i++) s += prices[i] * legs.get(i).quantity();
        return s;
    }

    /** Units that fit the trade budget (per-trade risk, capped by the monthly room), at most {@code max}; 0 if none. */
    public int sizeFor(double riskPerUnit, int max) {
        if (riskPerUnit <= 0) return 0;
        int n = (int) Math.floor(tradeBudget() / riskPerUnit);
        return Math.max(0, Math.min(n, max));
    }
}
