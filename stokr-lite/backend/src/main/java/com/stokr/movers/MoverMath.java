package com.stokr.movers;

import com.stokr.core.model.Bar;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Pure quantitative calculations for the Morning Movers scanner and backtest (shared identically between live and
 * backtest with zero look-ahead).
 */
public final class MoverMath {

    private MoverMath() {}

    /** Exact NSE Equity Intraday (MIS) charges at a flat-fee discount broker. */
    public static double misOrderCost(boolean buy, double price, int qty) {
        double turnover = Math.abs(price * qty);
        if (turnover <= 0) return 0;
        double brokerage = Math.min(20.0, 0.0003 * turnover);
        double stt = buy ? 0.0 : 0.00025 * turnover;
        double exch = 0.0000297 * turnover;
        double sebi = 0.000001 * turnover;
        double stamp = buy ? 0.00003 * turnover : 0.0;
        double gst = 0.18 * (brokerage + exch + sebi);
        return brokerage + stt + exch + sebi + stamp + gst;
    }

    /** 14-day Average True Range from completed daily bars (oldest first). NaN if fewer than period + 1 bars. */
    public static double atr(List<Bar> daily, int period) {
        if (daily == null || daily.size() < period + 1) return Double.NaN;
        int start = daily.size() - period;
        double sum = 0;
        for (int i = start; i < daily.size(); i++) {
            Bar cur = daily.get(i);
            double prevClose = daily.get(i - 1).close();
            double tr = Math.max(cur.high() - cur.low(),
                    Math.max(Math.abs(cur.high() - prevClose), Math.abs(cur.low() - prevClose)));
            sum += tr;
        }
        return sum / period;
    }

    /** OLS beta of stock daily returns vs NIFTY daily returns over the trailing {@code lookback} bars. Defaults to 1.0. */
    public static double beta(List<Bar> stockDaily, List<Bar> indexDaily, int lookback) {
        if (stockDaily == null || indexDaily == null || stockDaily.size() < 20 || indexDaily.size() < 20) return 1.0;
        int n = Math.min(lookback, Math.min(stockDaily.size(), indexDaily.size()) - 1);
        if (n < 15) return 1.0;
        double[] sx = new double[n], ix = new double[n];
        double mx = 0, my = 0;
        for (int k = 0; k < n; k++) {
            int si = stockDaily.size() - n + k;
            int ii = indexDaily.size() - n + k;
            double sr = stockDaily.get(si - 1).close() > 0
                    ? (stockDaily.get(si).close() - stockDaily.get(si - 1).close()) / stockDaily.get(si - 1).close() : 0;
            double ir = indexDaily.get(ii - 1).close() > 0
                    ? (indexDaily.get(ii).close() - indexDaily.get(ii - 1).close()) / indexDaily.get(ii - 1).close() : 0;
            sx[k] = sr;
            ix[k] = ir;
            my += sr;
            mx += ir;
        }
        mx /= n;
        my /= n;
        double cov = 0, var = 0;
        for (int k = 0; k < n; k++) {
            double dx = ix[k] - mx;
            cov += dx * (sx[k] - my);
            var += dx * dx;
        }
        if (var <= 1e-12) return 1.0;
        return Math.max(0.2, Math.min(2.5, cov / var));
    }

    /** Median daily rupee turnover in Crores over trailing {@code lookback} sessions. */
    public static double medianTurnoverCr(List<Bar> daily, int lookback) {
        if (daily == null || daily.isEmpty()) return 0;
        int from = Math.max(0, daily.size() - lookback);
        List<Double> vals = new ArrayList<>();
        for (int i = from; i < daily.size(); i++) {
            Bar b = daily.get(i);
            vals.add(b.close() * b.volume() / 10_000_000.0);
        }
        return median(vals);
    }

    public static double median(List<Double> xs) {
        if (xs == null || xs.isEmpty()) return 0;
        List<Double> c = new ArrayList<>(xs);
        Collections.sort(c);
        int m = c.size() / 2;
        return c.size() % 2 == 1 ? c.get(m) : 0.5 * (c.get(m - 1) + c.get(m));
    }

    public static double medianLong(List<Long> xs) {
        if (xs == null || xs.isEmpty()) return 0;
        List<Double> d = new ArrayList<>(xs.size());
        for (long x : xs) d.add((double) x);
        return median(d);
    }

    public static double gapSigma(double price, double prevClose, double atr14) {
        if (prevClose <= 0 || atr14 <= 0 || Double.isNaN(atr14)) return 0;
        return (price - prevClose) / atr14;
    }

    public static double excessGapPct(double price, double prevClose, double beta, double indexOpen, double indexPrevClose) {
        if (prevClose <= 0 || indexPrevClose <= 0) return 0;
        double stockPct = (price - prevClose) / prevClose * 100.0;
        double indexPct = (indexOpen - indexPrevClose) / indexPrevClose * 100.0;
        return stockPct - beta * indexPct;
    }

    public static double closeStrength(Bar b) {
        double rng = b.high() - b.low();
        return rng <= 0 ? 0.5 : (b.close() - b.low()) / rng;
    }

    public static double vwap(List<Bar> bars) {
        double pv = 0, vol = 0;
        for (Bar b : bars) {
            double tp = (b.high() + b.low() + b.close()) / 3.0;
            pv += tp * b.volume();
            vol += b.volume();
        }
        return vol > 0 ? pv / vol : (bars.isEmpty() ? 0 : bars.get(bars.size() - 1).close());
    }

    /**
     * Composite Morning Mover score [0..100]: rewards clean Gap_Sigma (0.4-1.5), beta-adjusted ExcessGap, RVOL_5m,
     * prior-day Delivery spike with compression, and candle close strength.
     */
    public static double score(double absGapSigma, double absExcessPct, double rvol, double delivRatio,
                               double compression, double closeAligned) {
        double s = 0;
        // Gap_Sigma sweet spot 0.4..1.5 gets up to 25 pts
        if (absGapSigma >= 0.4 && absGapSigma <= 1.6) s += 25.0 * Math.min(1.0, absGapSigma / 1.1);
        else if (absGapSigma > 1.6 && absGapSigma <= 2.2) s += 14.0;
        // Idiosyncratic excess gap >= 0.8% gets up to 20 pts
        s += 20.0 * Math.min(1.0, absExcessPct / 1.8);
        // RVOL >= 2.5x gets up to 30 pts
        if (rvol > 0) s += 30.0 * Math.min(1.0, Math.max(0.0, rvol - 1.0) / 3.0);
        // Delivery ratio + prior compression up to 15 pts
        double delivPts = delivRatio > 1.0 ? Math.min(1.0, (delivRatio - 1.0) / 0.8) : 0;
        double compPts = (compression > 0 && compression < 0.85) ? (1.0 - compression) / 0.85 : 0;
        s += 10.0 * delivPts + 5.0 * Math.max(0, compPts);
        // Candle drive alignment (0..1) up to 10 pts
        s += 10.0 * Math.max(0.0, Math.min(1.0, closeAligned));
        return Math.round(Math.min(100.0, s) * 10.0) / 10.0;
    }

    public static double round(double v) {
        return Math.round(v * 100.0) / 100.0;
    }
}
