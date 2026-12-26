package com.stokr.flow;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Supply / demand arithmetic on futures data, all pure (no I/O) so the backtest and the live paper engine share it.
 *
 * <p>What is exact and what is estimated: price, volume, open interest and the exchange's VWAP are exact. Buying vs
 * selling volume is an estimate: Zerodha streams about one snapshot a second, not every trade, so each snapshot's new
 * volume is classed by where the last price printed against the previous bid/ask (at/above the ask = buyers lifting,
 * at/below the bid = sellers hitting, in between by the price change). Historical minute candles have no bid/ask, so
 * there the split uses bulk volume classification (buy share = Φ(ΔP/σ)).
 */
public final class FlowMath {

    private FlowMath() {
    }

    /** One closed one-minute futures bar. {@code vwap} = the day's VWAP at the bar's close; {@code oi} = open interest at the close. */
    public record Bar(LocalDateTime ts, double open, double high, double low, double close, long volume, long buyVol, long sellVol,
                      long oi, double vwap) {
        public long delta() {
            return buyVol - sellVol;
        }

        public double deltaRatio() {
            long t = buyVol + sellVol;
            return t == 0 ? 0 : (double) (buyVol - sellVol) / t;
        }
    }

    /** One streamed snapshot. */
    public record Tick(long atMs, double ltp, double bid, double ask, long volume, long oi, double vwap) {
    }

    /** Volume profile of a session: price with the most volume (POC) and the band holding 70% of it (VAL..VAH). */
    public record Profile(double poc, double vah, double val, double high, double low, long volume) {
    }

    /** Builds one minute bar from snapshots, classifying each snapshot's new volume as buying or selling. */
    public static final class BarBuilder {
        private final LocalDateTime minute;
        private double open = Double.NaN, high = Double.NEGATIVE_INFINITY, low = Double.POSITIVE_INFINITY, close = Double.NaN;
        private long volume, buy, sell, oi;
        private double vwap = Double.NaN;
        private int lastSide;   // +1 buy, -1 sell, 0 unknown

        public BarBuilder(LocalDateTime minute, int carriedSide) {
            this.minute = minute;
            this.lastSide = carriedSide;
        }

        public LocalDateTime minute() {
            return minute;
        }

        public int lastSide() {
            return lastSide;
        }

        public boolean empty() {
            return Double.isNaN(open);
        }

        /** Adds snapshot {@code cur}; {@code prev} is the snapshot before it (may be from the previous minute, or null). */
        public void add(Tick prev, Tick cur) {
            if (cur.ltp() <= 0) return;
            if (Double.isNaN(open)) open = cur.ltp();
            high = Math.max(high, cur.ltp());
            low = Math.min(low, cur.ltp());
            close = cur.ltp();
            if (cur.oi() > 0) oi = cur.oi();
            if (cur.vwap() > 0) vwap = cur.vwap();
            if (prev == null) return;
            long dv = cur.volume() - prev.volume();
            if (dv <= 0) return;   // no trade, or the day's counter reset
            int side = classify(prev, cur, lastSide);
            volume += dv;
            if (side > 0) buy += dv;
            else if (side < 0) sell += dv;
            else {
                buy += dv / 2;
                sell += dv - dv / 2;
            }
            if (side != 0) lastSide = side;
        }

        public Bar build() {
            return new Bar(minute, open, high, low, close, volume, buy, sell, oi, Double.isNaN(vwap) ? close : vwap);
        }
    }

    /** Quote rule, then tick rule, then the previous side: +1 buyer-initiated, -1 seller-initiated, 0 unknown. */
    static int classify(Tick prev, Tick cur, int lastSide) {
        if (prev.ask() > 0 && cur.ltp() >= prev.ask()) return 1;
        if (prev.bid() > 0 && cur.ltp() <= prev.bid()) return -1;
        if (prev.bid() > 0 && prev.ask() > prev.bid()) {
            double mid = (prev.bid() + prev.ask()) / 2;
            if (cur.ltp() > mid) return 1;
            if (cur.ltp() < mid) return -1;
        }
        if (cur.ltp() > prev.ltp()) return 1;
        if (cur.ltp() < prev.ltp()) return -1;
        return lastSide;
    }

    /** Standard normal CDF (Abramowitz-Stegun 7.1.26, error < 1.5e-7). */
    static double phi(double x) {
        double t = 1 / (1 + 0.3275911 * Math.abs(x) / Math.sqrt(2));
        double y = 1 - (((((1.061405429 * t - 1.453152027) * t) + 1.421413741) * t - 0.284496736) * t + 0.254829592) * t
                * Math.exp(-x * x / 2);
        return x >= 0 ? (1 + y) / 2 : (1 - y) / 2;
    }

    /**
     * Minute candles (no bid/ask) to bars with an estimated buy/sell split by bulk volume classification: buy share =
     * Φ(ΔP / σ) with σ the standard deviation of the previous 30 one-minute changes. VWAP is accumulated per day.
     *
     * @param ohlcvOi rows of {open, high, low, close, volume, oi}
     */
    public static List<Bar> fromCandles(List<LocalDateTime> ts, List<double[]> ohlcvOi) {
        List<Bar> out = new ArrayList<>();
        double pv = 0, vol = 0;
        java.time.LocalDate day = null;
        double prevClose = Double.NaN;
        List<Double> changes = new ArrayList<>();
        for (int i = 0; i < ts.size(); i++) {
            double[] r = ohlcvOi.get(i);
            LocalDateTime t = ts.get(i);
            if (!t.toLocalDate().equals(day)) {
                day = t.toLocalDate();
                pv = 0;
                vol = 0;
            }
            double v = r[4];
            pv += (r[1] + r[2] + r[3]) / 3 * v;
            vol += v;
            double dp = Double.isNaN(prevClose) ? r[3] - r[0] : r[3] - prevClose;
            double sd = sd(changes);
            double share = sd > 0 ? phi(dp / sd) : dp > 0 ? 1 : dp < 0 ? 0 : 0.5;
            long buy = Math.round(v * share);
            out.add(new Bar(t, r[0], r[1], r[2], r[3], (long) v, buy, (long) v - buy, (long) r[5], vol > 0 ? pv / vol : r[3]));
            if (!Double.isNaN(prevClose)) {
                changes.add(r[3] - prevClose);
                if (changes.size() > 30) changes.remove(0);
            }
            prevClose = r[3];
        }
        return out;
    }

    static double sd(List<Double> xs) {
        if (xs.size() < 5) return 0;
        double m = 0;
        for (double x : xs) m += x;
        m /= xs.size();
        double s = 0;
        for (double x : xs) s += (x - m) * (x - m);
        return Math.sqrt(s / (xs.size() - 1));
    }

    /** Volume profile from minute bars: each bar's volume spread evenly over the buckets its range covers. */
    public static Profile profile(List<Bar> bars, double bucket) {
        if (bars.isEmpty()) return null;
        TreeMap<Long, Double> vol = new TreeMap<>();
        double hi = Double.NEGATIVE_INFINITY, lo = Double.POSITIVE_INFINITY;
        long total = 0;
        for (Bar b : bars) {
            hi = Math.max(hi, b.high());
            lo = Math.min(lo, b.low());
            total += b.volume();
            long a = Math.round(Math.floor(b.low() / bucket)), z = Math.round(Math.floor(b.high() / bucket));
            double each = (double) b.volume() / (z - a + 1);
            for (long k = a; k <= z; k++) vol.merge(k, each, Double::sum);
        }
        if (vol.isEmpty() || total == 0) return new Profile(bars.get(bars.size() - 1).close(), hi, lo, hi, lo, total);
        long poc = vol.entrySet().stream().max(Map.Entry.comparingByValue()).get().getKey();
        double sum = vol.values().stream().mapToDouble(Double::doubleValue).sum(), in = vol.get(poc);
        long up = poc, dn = poc;
        while (in < 0.7 * sum) {
            Double above = vol.get(up + 1), below = vol.get(dn - 1);
            if (above == null && below == null) break;
            if (below == null || (above != null && above >= below)) {
                up++;
                in += above;
            } else {
                dn--;
                in += below;
            }
        }
        return new Profile((poc + 0.5) * bucket, (up + 1) * bucket, dn * bucket, hi, lo, total);
    }

    /** Who is in control over a window: price change and open-interest change together. */
    public static String oiBias(double pricePct, double oiPct, double minPricePct, double minOiPct) {
        if (Math.abs(pricePct) < minPricePct || Math.abs(oiPct) < minOiPct) return "NEUTRAL";
        if (pricePct > 0) return oiPct > 0 ? "LONG_BUILDUP" : "SHORT_COVERING";
        return oiPct > 0 ? "SHORT_BUILDUP" : "LONG_UNWINDING";
    }

    static double round(double x) {
        return Math.round(x * 100) / 100.0;
    }

    /** Groups one-minute bars into {@code minutes}-minute bars counted from 09:15 (bar time = its first minute). */
    public static List<Bar> resample(List<Bar> bars, int minutes) {
        if (minutes <= 1) return bars;
        List<Bar> out = new java.util.ArrayList<>();
        Bar cur = null;
        java.time.LocalDateTime start = null;
        for (Bar b : bars) {
            int m = b.ts().getHour() * 60 + b.ts().getMinute() - (9 * 60 + 15);
            java.time.LocalDateTime bucket = b.ts().withSecond(0).withNano(0).minusMinutes(Math.floorMod(m, minutes));
            if (cur != null && bucket.equals(start)) {
                cur = new Bar(start, cur.open(), Math.max(cur.high(), b.high()), Math.min(cur.low(), b.low()), b.close(),
                        cur.volume() + b.volume(), cur.buyVol() + b.buyVol(), cur.sellVol() + b.sellVol(), b.oi(), b.vwap());
            } else {
                if (cur != null) out.add(cur);
                start = bucket;
                cur = new Bar(start, b.open(), b.high(), b.low(), b.close(), b.volume(), b.buyVol(), b.sellVol(), b.oi(), b.vwap());
            }
        }
        if (cur != null) out.add(cur);
        return out;
    }
}
