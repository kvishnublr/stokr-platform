package com.stokr.core.backtest;

import com.stokr.core.engine.ClosedTrade;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * Checks that a strategy's result is not a fluke: parameter sweeps (does it work across nearby
 * settings?), walk-forward (does the setting chosen on past data still work on the next, unseen
 * period?) and the pass/fail gate a strategy must clear before paper trading.
 */
public final class Validation {

    /** A fold needs at least this many trades for its result to count when picking parameters. */
    public static final int MIN_TRAIN_TRADES = 5;

    public record SweepRow(Map<String, Object> params, Metrics metrics, String dataQuality) {}

    public record SweepResult(List<SweepRow> rows, double profitableSharePct) {}

    public record Fold(LocalDate trainFrom, LocalDate trainTo, LocalDate testFrom, LocalDate testTo,
                       Map<String, Object> bestParams, Metrics train, Metrics test) {}

    public record WalkForwardResult(List<Fold> folds, Metrics outOfSample, List<ClosedTrade> outOfSampleTrades,
                                    List<BacktestResult.EquityPoint> outOfSampleEquity) {}

    public record Check(String name, String value, String threshold, boolean pass) {}

    public record Gate(boolean pass, List<Check> checks) {}

    private Validation() {}

    public static SweepResult sweep(BacktestRunner runner, BacktestConfig base, List<Map<String, Object>> combos) {
        List<SweepRow> rows = new ArrayList<>();
        for (Map<String, Object> p : combos) {
            BacktestResult r = runner.run(base.withParams(p));
            rows.add(new SweepRow(p, r.metrics(), r.dataQuality()));
        }
        rows.sort(Comparator.comparingDouble((SweepRow r) -> r.metrics().netPnl()).reversed());
        long profitable = rows.stream().filter(r -> r.metrics().netPnl() > 0 && r.metrics().profitFactor() > 1).count();
        return new SweepResult(rows, rows.isEmpty() ? 0 : Metrics.round(100.0 * profitable / rows.size()));
    }

    /**
     * Anchored walk-forward: the range is cut into {@code folds + 1} equal parts; fold k picks the
     * best parameters on parts 0..k-1 and is scored on part k, which it has never seen.
     */
    public static WalkForwardResult walkForward(BacktestRunner runner, BacktestConfig base,
                                                List<Map<String, Object>> combos, int folds) {
        if (folds < 1) throw new IllegalArgumentException("folds must be >= 1");
        long span = base.to().toEpochDay() - base.from().toEpochDay() + 1;
        long part = span / (folds + 1);
        if (part < 20) throw new IllegalArgumentException("Range too short for " + folds + " folds");

        List<Fold> out = new ArrayList<>();
        List<ClosedTrade> oosTrades = new ArrayList<>();
        List<BacktestResult.EquityPoint> oosEquity = new ArrayList<>();
        double capital = base.risk().capital();
        double carried = 0, peak = capital;
        for (int k = 1; k <= folds; k++) {
            LocalDate trainFrom = base.from();
            LocalDate trainTo = base.from().plusDays(part * k - 1);
            LocalDate testFrom = trainTo.plusDays(1);
            LocalDate testTo = k == folds ? base.to() : base.from().plusDays(part * (k + 1) - 1);

            Map<String, Object> best = null;
            Metrics bestTrain = null;
            for (Map<String, Object> p : combos) {
                Metrics m = runner.run(base.withParams(p).withRange(trainFrom, trainTo)).metrics();
                if (m.trades() < MIN_TRAIN_TRADES) continue;
                if (bestTrain == null || score(m) > score(bestTrain)) {
                    best = p;
                    bestTrain = m;
                }
            }
            if (best == null) {
                best = combos.get(0);
                bestTrain = runner.run(base.withParams(best).withRange(trainFrom, trainTo)).metrics();
            }
            BacktestResult test = runner.run(base.withParams(best).withRange(testFrom, testTo));
            out.add(new Fold(trainFrom, trainTo, testFrom, testTo, best, bestTrain, test.metrics()));
            oosTrades.addAll(test.trades());
            for (BacktestResult.EquityPoint p : test.equity()) {
                double eq = p.equity() + carried;
                peak = Math.max(peak, eq);
                oosEquity.add(new BacktestResult.EquityPoint(p.date(), Metrics.round(eq), p.dayPnl(), Metrics.round(eq - peak)));
            }
            if (!test.equity().isEmpty()) carried += test.equity().get(test.equity().size() - 1).equity() - capital;
        }
        LocalDate oosFrom = out.get(0).testFrom();
        Metrics oos = Metrics.compute(oosTrades, oosEquity, capital, oosFrom, base.to());
        return new WalkForwardResult(out, oos, oosTrades, oosEquity);
    }

    /** Net P&L, discounted when the profit factor is thin, so a lucky single trade does not win. */
    static double score(Metrics m) {
        double pf = Math.min(m.profitFactor(), 3.0);
        return m.netPnl() * Math.min(1.0, pf / 1.5);
    }

    /** The bar a strategy must clear before paper trading. */
    public static Gate gate(BacktestResult r, MonteCarlo.Summary mc, WalkForwardResult wf, SweepResult sweep) {
        Metrics m = r.metrics();
        double capital = r.config().risk().capital();
        long spanDays = r.config().to().toEpochDay() - r.config().from().toEpochDay();
        List<Check> c = new ArrayList<>();
        c.add(new Check("Enough evidence", m.trades() + " trades over " + spanDays + " days",
                ">= 100 trades or >= 2 years with 30+ trades",
                m.trades() >= 100 || (spanDays >= 730 && m.trades() >= 30)));
        c.add(new Check("Profitable after charges", fmt(m.netPnl()), "> 0", m.netPnl() > 0));
        c.add(new Check("Profit factor", m.losses() == 0 && m.wins() > 0 ? "no losing trades" : String.valueOf(m.profitFactor()),
                ">= 1.3", m.profitFactor() >= 1.3));
        c.add(new Check("Max drawdown", fmt(m.maxDrawdown()) + " (" + m.maxDrawdownPct() + "%)",
                "<= 8% of capital", -m.maxDrawdown() <= 0.08 * capital));
        if (mc != null && mc.runs() > 0) {
            c.add(new Check("Monte Carlo 95th pct drawdown", fmt(mc.p95MaxDrawdown()), "<= 12% of capital",
                    mc.p95MaxDrawdown() <= 0.12 * capital));
        }
        if (wf != null) {
            c.add(new Check("Walk-forward unseen periods", fmt(wf.outOfSample().netPnl()), "> 0",
                    wf.outOfSample().netPnl() > 0));
        }
        if (sweep != null) {
            c.add(new Check("Robust to parameter changes", sweep.profitableSharePct() + "% of settings profitable",
                    ">= 60%", sweep.profitableSharePct() >= 60));
        }
        c.add(new Check("Price data", r.dataQuality(), "EXACT, EXACT_EOD or DAILY_BARS (ESTIMATED needs paper confirmation)",
                "EXACT".equals(r.dataQuality()) || "EXACT_EOD".equals(r.dataQuality()) || "DAILY_BARS".equals(r.dataQuality())));
        boolean pass = c.stream().allMatch(Check::pass);
        return new Gate(pass, c);
    }

    private static String fmt(double v) {
        return String.format("%,.0f", v);
    }
}
