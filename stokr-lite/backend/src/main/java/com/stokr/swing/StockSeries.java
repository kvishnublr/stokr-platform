package com.stokr.swing;

import com.stokr.core.model.Bar;

import java.time.LocalDate;
import java.time.temporal.IsoFields;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * One stock's daily bars with the three screens worked out for every day, using only data known at
 * that day's close (the current week and month count as they stand on that day).
 */
public final class StockSeries {

    /** Daily drops this deep at a split ratio are treated as a split / bonus and earlier prices are adjusted. */
    private static final double[] SPLIT_RATIOS = {2, 3, 4, 5, 10, 1.5, 1.25, 2.5};

    public final String symbol;
    public final LocalDate[] date;
    public final double[] open, high, low, close;
    final double[] atr, slowK, momentum;
    final boolean[] trendUp, oversoldRecently;
    private final Map<LocalDate, Integer> index = new HashMap<>();

    public StockSeries(String symbol, List<Bar> bars, SwingParams p) {
        this.symbol = symbol;
        int n = bars.size();
        date = new LocalDate[n];
        open = new double[n];
        high = new double[n];
        low = new double[n];
        close = new double[n];
        for (int i = 0; i < n; i++) {
            Bar b = bars.get(i);
            date[i] = b.time().toLocalDate();
            open[i] = b.open();
            high[i] = b.high();
            low[i] = b.low();
            close[i] = b.close();
            index.put(date[i], i);
        }
        adjustSplits();
        atr = atr(p.atrDays());
        slowK = weeklySlowK(p.stochPeriod(), p.stochSmooth());
        trendUp = monthlyTrend(p.trendMonths(), p.highWithinDays());
        oversoldRecently = new boolean[n];
        int last = -1_000_000;
        for (int i = 0; i < n; i++) {
            if (!Double.isNaN(slowK[i]) && slowK[i] < p.oversold()) last = i;
            oversoldRecently[i] = i - last < p.setupDays();
        }
        momentum = new double[n];
        for (int i = 0; i < n; i++) momentum[i] = i >= 250 ? close[i] / close[i - 250] - 1 : 0;
    }

    public Integer indexOf(LocalDate d) {
        return index.get(d);
    }

    public int size() {
        return date.length;
    }

    /** Buy-stop order for the next session if day i completes a Triple Screen setup, else null. */
    public Order signal(int i, SwingParams p) {
        if (i < 260 || !trendUp[i] || !oversoldRecently[i]) return null;
        double range = high[i] - low[i];
        if (range <= 0) return null;
        double closePos = (close[i] - low[i]) / range;
        double lowerWick = Math.min(open[i], close[i]) - low[i];
        boolean bullish = closePos >= 0.6 && (close[i] > open[i] || lowerWick >= 0.5 * range);
        if (!bullish) return null;
        double entry = high[i] * 1.001;
        double swingLow = low[i];
        for (int k = Math.max(0, i - p.swingLowDays() + 1); k <= i; k++) swingLow = Math.min(swingLow, low[k]);
        double stop = swingLow * 0.999;
        double riskPct = (entry - stop) / entry * 100;
        if (riskPct < p.minRiskPct() || riskPct > p.maxRiskPct()) return null;
        return new Order(symbol, date[i], entry, stop, momentum[i]);
    }

    /** A pending buy-stop: fill tomorrow if the price trades at or above {@code entry}. */
    public record Order(String symbol, LocalDate setupDay, double entry, double stop, double rank) {
    }

    // ------------------------------------------------------------------ indicators

    private void adjustSplits() {
        for (int i = 1; i < close.length; i++) {
            double drop = close[i - 1] / Math.max(open[i], close[i]);
            if (drop < 1.2) continue;
            for (double r : SPLIT_RATIOS) {
                if (Math.abs(drop / r - 1) < 0.06) {
                    for (int k = 0; k < i; k++) {
                        open[k] /= r;
                        high[k] /= r;
                        low[k] /= r;
                        close[k] /= r;
                    }
                    break;
                }
            }
        }
    }

    private double[] atr(int days) {
        int n = close.length;
        double[] out = new double[n];
        double sum = 0;
        double[] tr = new double[n];
        for (int i = 0; i < n; i++) {
            tr[i] = i == 0 ? high[i] - low[i]
                    : Math.max(high[i] - low[i], Math.max(Math.abs(high[i] - close[i - 1]), Math.abs(low[i] - close[i - 1])));
            sum += tr[i];
            if (i >= days) sum -= tr[i - days];
            out[i] = sum / Math.min(i + 1, days);
        }
        return out;
    }

    /** Weekly slow Stochastic %K on each day, the running week counted as it stands that day. */
    private double[] weeklySlowK(int period, int smooth) {
        int n = close.length;
        double[] out = new double[n];
        List<double[]> weeks = new ArrayList<>(); // completed weeks: {high, low, close, fastK}
        double wh = Double.NEGATIVE_INFINITY, wl = Double.POSITIVE_INFINITY;
        int wk = -1;
        for (int i = 0; i < n; i++) {
            int key = date[i].get(IsoFields.WEEK_BASED_YEAR) * 100 + date[i].get(IsoFields.WEEK_OF_WEEK_BASED_YEAR);
            if (key != wk) {
                if (wk != -1) weeks.add(new double[]{wh, wl, close[i - 1], fastK(weeks, wh, wl, close[i - 1], period)});
                wk = key;
                wh = Double.NEGATIVE_INFINITY;
                wl = Double.POSITIVE_INFINITY;
            }
            wh = Math.max(wh, high[i]);
            wl = Math.min(wl, low[i]);
            double k = fastK(weeks, wh, wl, close[i], period);
            if (Double.isNaN(k) || weeks.size() < smooth - 1) {
                out[i] = Double.NaN;
                continue;
            }
            double s = k;
            for (int j = 1; j < smooth; j++) s += weeks.get(weeks.size() - j)[3];
            out[i] = s / smooth;
        }
        return out;
    }

    private static double fastK(List<double[]> weeks, double wh, double wl, double c, int period) {
        if (weeks.size() < period - 1) return Double.NaN;
        double hh = wh, ll = wl;
        for (int j = 1; j < period; j++) {
            double[] w = weeks.get(weeks.size() - j);
            hh = Math.max(hh, w[0]);
            ll = Math.min(ll, w[1]);
        }
        return hh > ll ? (c - ll) / (hh - ll) * 100 : 50;
    }

    /** Monthly uptrend: close above the average of the last N monthly closes and the 1-year high is recent. */
    private boolean[] monthlyTrend(int months, int highWithin) {
        int n = close.length;
        boolean[] out = new boolean[n];
        List<Double> monthCloses = new ArrayList<>();
        int mk = -1;
        int hiIdx = 0;
        for (int i = 0; i < n; i++) {
            int key = date[i].getYear() * 100 + date[i].getMonthValue();
            if (key != mk) {
                if (mk != -1) monthCloses.add(close[i - 1]);
                mk = key;
            }
            if (hiIdx < i - 251) { // re-find the 1-year high once the old one drops out of the window
                hiIdx = i - 251;
                for (int k = i - 251; k <= i; k++) if (high[k] >= high[hiIdx]) hiIdx = k;
            } else if (high[i] >= high[hiIdx]) {
                hiIdx = i;
            }
            if (monthCloses.size() < months - 1 || i < 251) continue;
            double s = close[i];
            for (int j = 1; j < months; j++) s += monthCloses.get(monthCloses.size() - j);
            out[i] = close[i] > s / months && i - hiIdx <= highWithin;
        }
        return out;
    }
}
