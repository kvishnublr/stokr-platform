package com.stokr.core.backtest;

import com.stokr.core.engine.ClosedTrade;

import java.util.Arrays;
import java.util.List;
import java.util.Random;

/**
 * Resamples the trade sequence (with replacement) many times to show how bad the drawdown and
 * final result could plausibly have been with the same edge but a different order of trades.
 */
public final class MonteCarlo {

    public record Summary(int runs, double medianFinalPnl, double p5FinalPnl, double p95FinalPnl,
                          double medianMaxDrawdown, double p95MaxDrawdown, double probabilityOfLoss) {}

    private MonteCarlo() {}

    public static Summary run(List<ClosedTrade> trades, int runs, long seed) {
        if (trades.isEmpty()) return new Summary(0, 0, 0, 0, 0, 0, 0);
        double[] pnl = trades.stream().mapToDouble(ClosedTrade::netPnl).toArray();
        Random rnd = new Random(seed);
        double[] finals = new double[runs];
        double[] dds = new double[runs];
        int losing = 0;
        for (int r = 0; r < runs; r++) {
            double eq = 0, peak = 0, dd = 0;
            for (int i = 0; i < pnl.length; i++) {
                eq += pnl[rnd.nextInt(pnl.length)];
                peak = Math.max(peak, eq);
                dd = Math.min(dd, eq - peak);
            }
            finals[r] = eq;
            dds[r] = -dd;
            if (eq < 0) losing++;
        }
        Arrays.sort(finals);
        Arrays.sort(dds);
        return new Summary(runs, Metrics.round(pct(finals, 50)), Metrics.round(pct(finals, 5)),
                Metrics.round(pct(finals, 95)), Metrics.round(pct(dds, 50)), Metrics.round(pct(dds, 95)),
                Metrics.round(100.0 * losing / runs));
    }

    private static double pct(double[] sorted, double p) {
        int i = (int) Math.round((sorted.length - 1) * p / 100.0);
        return sorted[Math.max(0, Math.min(sorted.length - 1, i))];
    }
}
