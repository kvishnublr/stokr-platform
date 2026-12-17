package com.stokr.core.risk;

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
 * Enforces {@link RiskConfig}: daily / weekly / monthly loss stops, open-trade and entry counts, and
 * the size of each new trade. A trade's budget is the per-trade risk capped by the "monthly room":
 * the monthly limit minus realized losses (plus half of realized profit) minus the stop risk of
 * trades already open, so sizing alone can never take the month past its limit.
 */
public final class RiskManager {

    /** Share of this month's realized profit that may be put back at risk. */
    public static final double PROFIT_CUSHION_SHARE = 0.5;

    private final RiskConfig config;
    private final Map<LocalDate, Double> realizedByDay = new HashMap<>();
    private final Map<LocalDate, Integer> entriesByDay = new HashMap<>();
    private LocalDate haltedDay;
    private String haltReason;
    private double monthRoom = Double.POSITIVE_INFINITY;

    public RiskManager(RiskConfig config) {
        this.config = config;
    }

    public RiskConfig config() { return config; }

    /** Restores realized P&L for a day after a restart. */
    public void seedRealized(LocalDate day, double pnl) {
        realizedByDay.merge(day, pnl, Double::sum);
    }

    public void recordEntry(LocalDate day) {
        entriesByDay.merge(day, 1, Integer::sum);
    }

    public void recordClose(ClosedTrade t) {
        realizedByDay.merge(t.exitTime().toLocalDate(), t.netPnl(), Double::sum);
    }

    /** Realized P&L from {@code from} to {@code day} plus the open trades' current marks. */
    private double pnlSince(LocalDate from, LocalDate day, Collection<OpenTrade> open) {
        return realizedSince(from, day) + open.stream().mapToDouble(t -> t.lastPnl).sum();
    }

    private double realizedSince(LocalDate from, LocalDate day) {
        double r = 0;
        for (var e : realizedByDay.entrySet()) {
            if (!e.getKey().isBefore(from) && !e.getKey().isAfter(day)) r += e.getValue();
        }
        return r;
    }

    public double dayPnl(LocalDate day, Collection<OpenTrade> open) {
        return pnlSince(day, day, open);
    }

    public double weekPnl(LocalDate day, Collection<OpenTrade> open) {
        return pnlSince(day.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)), day, open);
    }

    public double monthPnl(LocalDate day, Collection<OpenTrade> open) {
        return pnlSince(day.withDayOfMonth(1), day, open);
    }

    /**
     * True when today's, this week's or this month's loss limit is hit; entries stop for the rest of
     * the day. Weekly and monthly limits stay hit on later days because their P&L stays below the
     * limit while no new trades are taken. Also refreshes the monthly room used to size trades.
     */
    public boolean checkStops(LocalDate day, Collection<OpenTrade> open) {
        monthRoom = monthlyRoom(day, open);
        if (day.equals(haltedDay)) return true;
        double d = dayPnl(day, open);
        if (d <= -config.maxDailyLoss()) return halt(day, "Daily loss limit hit (" + Math.round(d) + ")");
        double w = weekPnl(day, open);
        if (w <= -config.maxWeeklyLoss()) return halt(day, "Weekly loss limit hit (" + Math.round(w) + ")");
        double m = monthPnl(day, open);
        if (m <= -config.maxMonthlyLoss()) return halt(day, "Monthly loss limit hit (" + Math.round(m) + "): no entries until next month");
        return false;
    }

    /** How much more may be put at risk this month if every open trade hits its stop. */
    public double monthlyRoom(LocalDate day, Collection<OpenTrade> open) {
        double realized = realizedSince(day.withDayOfMonth(1), day);
        double reserved = open.stream().mapToDouble(t -> Math.max(0, t.riskRupees)).sum();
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
        if (entriesByDay.getOrDefault(day, 0) >= config.maxEntriesPerDay()) return "Max entries per day reached";
        if (open.size() >= config.maxOpenTrades()) return "Max open trades reached";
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

    /** The most a single trade may lose if a gap or a spike jumps its stop (e.g. straight through to the protective wing). */
    public static final double WORST_CASE_CAP_PCT = 0.05;

    /**
     * Units that fit the trade budget at the stop AND keep the worst case (stop skipped, loss to the wing) within
     * {@link #WORST_CASE_CAP_PCT} of capital; at most {@code max}, 0 if none.
     */
    public int sizeFor(double stopPerUnit, double worstPerUnit, int max) {
        int n = sizeFor(stopPerUnit, max);
        if (worstPerUnit > 0) n = Math.min(n, (int) Math.floor(WORST_CASE_CAP_PCT * config.capital() / worstPerUnit));
        return Math.max(0, n);
    }

    /** Units that fit the trade budget, at most {@code max}; 0 if none. */
    public int sizeFor(double riskPerUnit, int max) {
        if (riskPerUnit <= 0) return 0;
        int n = (int) Math.floor(tradeBudget() / riskPerUnit);
        return Math.max(0, Math.min(n, max));
    }
}
