package com.stokr.core.backtest;

import com.stokr.core.engine.ClosedTrade;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.temporal.TemporalAdjusters;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Performance statistics, all after charges. Rupee figures are for the whole account. */
public record Metrics(int trades, int wins, int losses, double winRatePct, double netPnl, double grossPnl,
                      double charges, double avgWin, double avgLoss, double profitFactor, double expectancy,
                      double avgR, double maxDrawdown, double maxDrawdownPct, double returnPct, double sharpe,
                      double worstDay, double bestDay, double worstWeek, int maxLosingStreak, int maxWinningStreak,
                      double avgHoldMinutes, int quickTrades, double quickTradesPnl, double tradesPerMonth,
                      Map<String, Double> monthly, Map<String, Double> byExitReason) {

    /** Trades closed within this many minutes are flagged: they are where fake fills hide. */
    public static final double QUICK_MINUTES = 2;

    public static Metrics compute(List<ClosedTrade> trades, List<BacktestResult.EquityPoint> equity, double capital,
                                  LocalDate from, LocalDate to) {
        int wins = 0, losses = 0, quick = 0, streakW = 0, streakL = 0, maxW = 0, maxL = 0, rCount = 0;
        double net = 0, gross = 0, charges = 0, sumWin = 0, sumLoss = 0, holdSum = 0, quickPnl = 0, rSum = 0;
        Map<String, Double> monthly = new TreeMap<>();
        Map<String, Double> byReason = new TreeMap<>();
        Map<LocalDate, Double> byWeek = new TreeMap<>();
        for (ClosedTrade t : trades) {
            net += t.netPnl();
            gross += t.grossPnl();
            charges += t.charges();
            holdSum += t.holdMinutes();
            if (t.netPnl() > 0) {
                wins++; sumWin += t.netPnl(); streakW++; streakL = 0;
            } else {
                losses++; sumLoss += t.netPnl(); streakL++; streakW = 0;
            }
            maxW = Math.max(maxW, streakW);
            maxL = Math.max(maxL, streakL);
            if (t.holdMinutes() <= QUICK_MINUTES) { quick++; quickPnl += t.netPnl(); }
            if (!Double.isNaN(t.rMultiple())) { rSum += t.rMultiple(); rCount++; }
            LocalDate d = t.exitTime().toLocalDate();
            monthly.merge(YearMonth.from(d).toString(), t.netPnl(), Double::sum);
            byReason.merge(t.exitReason(), t.netPnl(), Double::sum);
            byWeek.merge(d.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)), t.netPnl(), Double::sum);
        }
        int n = trades.size();
        double maxDd = 0, maxDdPct = 0, worstDay = 0, bestDay = 0;
        double[] dayReturns = new double[equity.size()];
        for (int i = 0; i < equity.size(); i++) {
            BacktestResult.EquityPoint p = equity.get(i);
            maxDd = Math.min(maxDd, p.drawdown());
            double peak = p.equity() - p.drawdown();
            if (peak > 0) maxDdPct = Math.min(maxDdPct, p.drawdown() / peak * 100);
            worstDay = Math.min(worstDay, p.dayPnl());
            bestDay = Math.max(bestDay, p.dayPnl());
            double prev = i == 0 ? capital : equity.get(i - 1).equity();
            dayReturns[i] = prev > 0 ? p.dayPnl() / prev : 0;
        }
        double worstWeek = byWeek.values().stream().mapToDouble(Double::doubleValue).min().orElse(0);
        double months = Math.max(1.0, (to.toEpochDay() - from.toEpochDay() + 1) / 30.44);
        return new Metrics(n, wins, losses, n > 0 ? 100.0 * wins / n : 0, round(net), round(gross), round(charges),
                wins > 0 ? round(sumWin / wins) : 0, losses > 0 ? round(sumLoss / losses) : 0,
                sumLoss < 0 ? round(sumWin / -sumLoss) : (sumWin > 0 ? 99.0 : 0),
                n > 0 ? round(net / n) : 0, rCount > 0 ? round(rSum / rCount) : 0,
                round(maxDd), round(maxDdPct), round(net / capital * 100), round(sharpe(dayReturns)),
                round(Math.min(0, worstDay)), round(bestDay), round(Math.min(0, worstWeek)), maxL, maxW,
                n > 0 ? round(holdSum / n) : 0, quick, round(quickPnl), round(n / months),
                roundAll(monthly), roundAll(byReason));
    }

    /** Annualised Sharpe of daily returns (252 trading days, zero risk-free). */
    static double sharpe(double[] r) {
        if (r.length < 2) return 0;
        double mean = 0;
        for (double x : r) mean += x;
        mean /= r.length;
        double var = 0;
        for (double x : r) var += (x - mean) * (x - mean);
        double sd = Math.sqrt(var / (r.length - 1));
        return sd > 0 ? mean / sd * Math.sqrt(252) : 0;
    }

    private static Map<String, Double> roundAll(Map<String, Double> m) {
        Map<String, Double> out = new TreeMap<>();
        m.forEach((k, v) -> out.put(k, round(v)));
        return out;
    }

    static double round(double v) {
        return Math.round(v * 100) / 100.0;
    }
}
