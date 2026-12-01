package com.stokr.core.risk;

/**
 * The one set of risk limits for the whole system. Percentages are of {@code capital}.
 * Defaults are sized for Rs 5 lakh.
 */
public record RiskConfig(double capital, double riskPerTradePct, double maxDailyLossPct, double maxWeeklyLossPct,
                         int maxOpenOptions, int maxOpenEquity, int maxEntriesPerDay, int maxLotsPerTrade,
                         boolean flattenOnDailyStop) {

    public static RiskConfig defaults() {
        return new RiskConfig(500_000, 0.0075, 0.015, 0.03, 2, 2, 3, 4, true);
    }

    public double riskPerTrade() { return capital * riskPerTradePct; }

    public double maxDailyLoss() { return capital * maxDailyLossPct; }

    public double maxWeeklyLoss() { return capital * maxWeeklyLossPct; }

    public RiskConfig withCapital(double c) {
        return new RiskConfig(c, riskPerTradePct, maxDailyLossPct, maxWeeklyLossPct, maxOpenOptions, maxOpenEquity,
                maxEntriesPerDay, maxLotsPerTrade, flattenOnDailyStop);
    }
}
