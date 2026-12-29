package com.stokr.movers;

import com.stokr.core.model.Bar;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * Pure quantitative calculations shared across Intraday and Positional Morning Movers scanners & backtests.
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

    /** Exact NSE Equity Delivery (CNC) charges: zero brokerage, 0.1% STT on BOTH buy and sell, 0.015% buy stamp. */
    public static double cncOrderCost(boolean buy, double price, int qty) {
        double turnover = Math.abs(price * qty);
        if (turnover <= 0) return 0;
        double stt = 0.001 * turnover;
        double exch = 0.0000297 * turnover;
        double sebi = 0.000001 * turnover;
        double stamp = buy ? 0.00015 * turnover : 0.0;
        double gst = 0.18 * (exch + sebi);
        return stt + exch + sebi + stamp + gst;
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

    /** Date-aligned OLS beta of stock daily returns vs benchmark index daily returns over {@code lookback} bars. */
    public static double beta(List<Bar> stockDaily, Map<LocalDate, Bar> indexByDate, int lookback) {
        if (stockDaily == null || indexByDate == null || stockDaily.size() < 20 || indexByDate.size() < 20) return 1.0;
        int start = Math.max(1, stockDaily.size() - lookback);
        List<Double> sRets = new ArrayList<>(lookback);
        List<Double> iRets = new ArrayList<>(lookback);
        for (int i = start; i < stockDaily.size(); i++) {
            Bar cur = stockDaily.get(i);
            Bar prev = stockDaily.get(i - 1);
            Bar idxCur = indexByDate.get(cur.time().toLocalDate());
            Bar idxPrev = indexByDate.get(prev.time().toLocalDate());
            if (idxCur != null && idxPrev != null && prev.close() > 0 && idxPrev.close() > 0) {
                sRets.add((cur.close() - prev.close()) / prev.close());
                iRets.add((idxCur.close() - idxPrev.close()) / idxPrev.close());
            }
        }
        return regressBeta(sRets, iRets);
    }

    /** Trailing OLS beta from parallel stock/index bar lists (kept for compact callers). */
    public static double beta(List<Bar> stockDaily, List<Bar> indexDaily, int lookback) {
        if (stockDaily == null || indexDaily == null || stockDaily.size() < 20 || indexDaily.size() < 20) return 1.0;
        int n = Math.min(lookback, Math.min(stockDaily.size(), indexDaily.size()) - 1);
        if (n < 15) return 1.0;
        List<Double> sRets = new ArrayList<>(n);
        List<Double> iRets = new ArrayList<>(n);
        for (int k = 0; k < n; k++) {
            int si = stockDaily.size() - n + k;
            int ii = indexDaily.size() - n + k;
            double scPrev = stockDaily.get(si - 1).close();
            double icPrev = indexDaily.get(ii - 1).close();
            if (scPrev > 0 && icPrev > 0) {
                sRets.add((stockDaily.get(si).close() - scPrev) / scPrev);
                iRets.add((indexDaily.get(ii).close() - icPrev) / icPrev);
            }
        }
        return regressBeta(sRets, iRets);
    }

    private static double regressBeta(List<Double> sRets, List<Double> iRets) {
        int n = sRets.size();
        if (n < 15) return 1.0;
        double mx = 0, my = 0;
        for (int k = 0; k < n; k++) { mx += iRets.get(k); my += sRets.get(k); }
        mx /= n;
        my /= n;
        double cov = 0, var = 0;
        for (int k = 0; k < n; k++) {
            double dx = iRets.get(k) - mx;
            cov += dx * (sRets.get(k) - my);
            var += dx * dx;
        }
        if (var <= 1e-12) return 1.0;
        return Math.max(0.2, Math.min(2.5, cov / var));
    }

    /** Final Exponential Moving Average value over {@code period} bars (oldest first). */
    public static double ema(List<Bar> bars, int period) {
        if (bars == null || bars.isEmpty()) return Double.NaN;
        double k = 2.0 / (period + 1.0);
        double e = bars.get(0).close();
        for (int i = 1; i < bars.size(); i++) {
            e = bars.get(i).close() * k + e * (1.0 - k);
        }
        return e;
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

    /** Intraday Morning Mover score [0..100]. */
    public static double score(double absGapSigma, double absExcessPct, double rvol, double delivRatio,
                               double compression, double closeAligned) {
        double s = 0;
        if (absGapSigma >= 0.4 && absGapSigma <= 1.6) s += 25.0 * Math.min(1.0, absGapSigma / 1.1);
        else if (absGapSigma >= 0.3 && absGapSigma <= 2.2) s += 16.0;
        s += 20.0 * Math.min(1.0, absExcessPct / 1.8);
        if (rvol > 0) s += 30.0 * Math.min(1.0, Math.max(0.0, rvol - 1.0) / 3.0);
        double delivPts = delivRatio > 1.0 ? Math.min(1.0, (delivRatio - 1.0) / 0.8) : 0;
        double compPts = (compression > 0 && compression < 1.05) ? (1.05 - compression) / 1.05 : 0;
        s += 10.0 * delivPts + 5.0 * Math.max(0, compPts);
        s += 10.0 * Math.max(0.0, Math.min(1.0, closeAligned));
        return Math.round(Math.min(100.0, s) * 10.0) / 10.0;
    }

    /** Positional Swing score [0..100]: rewards Institutional Delivery Spike, RS vs NIFTY, non-extended trend continuation. */
    public static double swingScore(double delivRatio, double rvol, double rs20Pct, double atrExtFromEma20, double closeAligned) {
        double s = 0;
        s += 30.0 * Math.min(1.0, Math.max(0.0, delivRatio - 0.9) / 0.9);
        s += 25.0 * Math.min(1.0, Math.max(0.0, rs20Pct) / 10.0);
        s += 20.0 * Math.min(1.0, Math.max(0.0, rvol - 0.8) / 2.0);
        double extScore = atrExtFromEma20 <= 2.2 ? Math.max(0.2, 1.0 - Math.max(0, atrExtFromEma20 - 0.5) / 2.2) : 0;
        s += 15.0 * extScore;
        s += 10.0 * Math.max(0.0, Math.min(1.0, closeAligned));
        return Math.round(Math.min(100.0, s) * 10.0) / 10.0;
    }

    public static double round(double v) {
        return Math.round(v * 100.0) / 100.0;
    }
}
