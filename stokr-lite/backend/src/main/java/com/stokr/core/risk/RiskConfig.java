package com.stokr.core.risk;

/**
 * The one set of risk limits for the whole system. Percentages are of {@code capital}.
 * Defaults are sized for Rs 5 lakh.
 *
 * <p>{@code maxMonthlyLossPct}: once this month's trading P&L (closed plus open) reaches this loss,
 * open trades are closed and no new entries are taken until the month ends.
 * {@code collateralYieldPct}: yearly yield on the capital while it sits as pledged collateral
 * (e.g. a liquid ETF); shown next to trading P&L, never used to size or permit trades.
 */
public record RiskConfig(double capital, double riskPerTradePct, double maxDailyLossPct, double maxWeeklyLossPct,
                         int maxOpenOptions, int maxOpenEquity, int maxEntriesPerDay, int maxLotsPerTrade,
                         boolean flattenOnDailyStop, double maxMonthlyLossPct, double collateralYieldPct) {

    public static final double DEFAULT_MONTHLY_LOSS_PCT = 0.005;
    public static final double DEFAULT_COLLATERAL_YIELD_PCT = 0.065;

    public RiskConfig(double capital, double riskPerTradePct, double maxDailyLossPct, double maxWeeklyLossPct,
                      int maxOpenOptions, int maxOpenEquity, int maxEntriesPerDay, int maxLotsPerTrade,
                      boolean flattenOnDailyStop) {
        this(capital, riskPerTradePct, maxDailyLossPct, maxWeeklyLossPct, maxOpenOptions, maxOpenEquity, maxEntriesPerDay,
                maxLotsPerTrade, flattenOnDailyStop, DEFAULT_MONTHLY_LOSS_PCT, DEFAULT_COLLATERAL_YIELD_PCT);
    }

    public static RiskConfig defaults() {
        return new RiskConfig(500_000, 0.0075, 0.015, 0.03, 2, 2, 3, 4, true);
    }

    public double riskPerTrade() { return capital * riskPerTradePct; }

    public double maxDailyLoss() { return capital * maxDailyLossPct; }

    public double maxWeeklyLoss() { return capital * maxWeeklyLossPct; }

    public double maxMonthlyLoss() { return capital * maxMonthlyLossPct; }

    /** Collateral yield for {@code days} calendar days. */
    public double collateralYield(long days) { return capital * collateralYieldPct * days / 365.0; }

    public RiskConfig withCapital(double c) {
        return new RiskConfig(c, riskPerTradePct, maxDailyLossPct, maxWeeklyLossPct, maxOpenOptions, maxOpenEquity,
                maxEntriesPerDay, maxLotsPerTrade, flattenOnDailyStop, maxMonthlyLossPct, collateralYieldPct);
    }
}
