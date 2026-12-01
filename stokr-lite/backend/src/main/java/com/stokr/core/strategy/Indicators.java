package com.stokr.core.strategy;

import com.stokr.core.model.Bar;

import java.time.LocalTime;
import java.util.List;

/** Small, allocation-free indicator helpers over bar lists (oldest first). */
public final class Indicators {

    private Indicators() {}

    /** Session VWAP over all bars; falls back to the average close when volume is missing (indices). */
    public static double vwap(List<Bar> bars, int uptoExclusive) {
        double pv = 0, v = 0, sum = 0;
        int n = Math.min(uptoExclusive, bars.size());
        for (int i = 0; i < n; i++) {
            Bar b = bars.get(i);
            double typical = (b.high() + b.low() + b.close()) / 3;
            pv += typical * b.volume();
            v += b.volume();
            sum += typical;
        }
        if (n == 0) return Double.NaN;
        return v > 0 ? pv / v : sum / n;
    }

    public static double vwap(List<Bar> bars) {
        return vwap(bars, bars.size());
    }

    /** Average true range of the last {@code period} bars. */
    public static double atr(List<Bar> bars, int period) {
        if (bars.size() < period + 1) return Double.NaN;
        double sum = 0;
        for (int i = bars.size() - period; i < bars.size(); i++) {
            Bar b = bars.get(i), p = bars.get(i - 1);
            sum += Math.max(b.high() - b.low(), Math.max(Math.abs(b.high() - p.close()), Math.abs(b.low() - p.close())));
        }
        return sum / period;
    }

    public static double smaClose(List<Bar> bars, int period) {
        if (bars.size() < period) return Double.NaN;
        double s = 0;
        for (int i = bars.size() - period; i < bars.size(); i++) s += bars.get(i).close();
        return s / period;
    }

    /** Exponential moving average of closes over the whole list (seeded with the first close). */
    public static double emaClose(List<Bar> bars, int period) {
        if (bars.size() < period) return Double.NaN;
        double k = 2.0 / (period + 1), ema = bars.get(0).close();
        for (int i = 1; i < bars.size(); i++) ema = bars.get(i).close() * k + ema * (1 - k);
        return ema;
    }

    /** Wilder RSI of closes over the last bars; NaN without enough history. */
    public static double rsi(List<Bar> bars, int period) {
        if (bars.size() < period + 1) return Double.NaN;
        double gain = 0, loss = 0;
        int start = Math.max(1, bars.size() - period * 5);
        for (int i = start; i < bars.size(); i++) {
            double ch = bars.get(i).close() - bars.get(i - 1).close();
            double g = Math.max(0, ch), l = Math.max(0, -ch);
            if (i < start + period) {
                gain += g / period;
                loss += l / period;
            } else {
                gain = (gain * (period - 1) + g) / period;
                loss = (loss * (period - 1) + l) / period;
            }
        }
        if (loss == 0) return 100;
        return 100 - 100 / (1 + gain / loss);
    }

    public static double avgVolume(List<Bar> bars, int period) {
        if (bars.size() < period) return Double.NaN;
        double s = 0;
        for (int i = bars.size() - period; i < bars.size(); i++) s += bars.get(i).volume();
        return s / period;
    }

    public static double highestHigh(List<Bar> bars, int from, int toExclusive) {
        double h = Double.NEGATIVE_INFINITY;
        for (int i = Math.max(0, from); i < Math.min(toExclusive, bars.size()); i++) h = Math.max(h, bars.get(i).high());
        return h;
    }

    public static double lowestLow(List<Bar> bars, int from, int toExclusive) {
        double l = Double.POSITIVE_INFINITY;
        for (int i = Math.max(0, from); i < Math.min(toExclusive, bars.size()); i++) l = Math.min(l, bars.get(i).low());
        return l;
    }

    /** Number of bars that started before {@code end} (bars are 1-minute, first at 09:15). */
    public static int countBefore(List<Bar> bars, LocalTime end) {
        int n = 0;
        for (Bar b : bars) {
            if (b.time().toLocalTime().isBefore(end)) n++; else break;
        }
        return n;
    }
}
