package com.stokr.core.risk;

/**
 * The one set of risk limits. Percentages are fractions of {@code capital}; defaults suit Rs 5 lakh.
 *
 * <ul>
 *   <li>{@code riskPerTradePct}: most a new trade may lose at its stop (also capped by the monthly room).</li>
 *   <li>{@code maxDailyLossPct}, {@code maxWeeklyLossPct}, {@code maxMonthlyLossPct}: when reached, open
 *       trades close and no new ones open for the rest of that day / week / month.</li>
 *   <li>{@code collateralYieldPct}: yearly yield of the capital while pledged as a liquid ETF; shown next to
 *       trading P&L, never used to size or permit trades.</li>
 * </ul>
 */
public record RiskConfig(double capital, double riskPerTradePct, double maxDailyLossPct, double maxWeeklyLossPct,
                         double maxMonthlyLossPct, int maxOpenTrades, int maxEntriesPerDay, boolean flattenOnDailyStop,
                         double collateralYieldPct) {

    public static RiskConfig defaults() {
        return new RiskConfig(500_000, 0.015, 0.015, 0.03, 0.015, 2, 3, true, 0.065);
    }

    public double riskPerTrade() { return capital * riskPerTradePct; }

    public double maxDailyLoss() { return capital * maxDailyLossPct; }

    public double maxWeeklyLoss() { return capital * maxWeeklyLossPct; }

    public double maxMonthlyLoss() { return capital * maxMonthlyLossPct; }

    /** Collateral yield for {@code days} calendar days. */
    public double collateralYield(long days) { return capital * collateralYieldPct * days / 365.0; }

    public RiskConfig withCapital(double c) {
        return new RiskConfig(c, riskPerTradePct, maxDailyLossPct, maxWeeklyLossPct, maxMonthlyLossPct, maxOpenTrades,
                maxEntriesPerDay, flattenOnDailyStop, collateralYieldPct);
    }
}
