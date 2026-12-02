package com.stokr.core.market;

import com.stokr.core.model.Contract;
import com.stokr.core.model.Quote;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.LocalTime;

/**
 * Prices an option when no real quote exists (historical backtests without recorded chains,
 * or a live quote outage). Volatility comes from India VIX with a simple skew: OTM puts richer,
 * OTM calls slightly richer, which is the usual shape of the NIFTY smile. Spreads widen for cheap
 * and far-OTM options. Results built on this are labelled ESTIMATED, never exact.
 */
public final class SyntheticOptionModel {

    public static final double RATE = 0.065;
    /** NSE trades 375 minutes a day; option time value is counted in trading minutes. */
    private static final double TRADING_MINUTES_PER_YEAR = 252.0 * 375.0;
    private static final LocalTime CLOSE = LocalTime.of(15, 30);

    private final double putSkewPerSd;
    private final double callSkewPerSd;
    private final double spreadPct;
    private final double minHalfSpread;
    /** Price multipliers by "days-to-expiry bucket | moneyness bucket", measured against NSE closes. */
    private final java.util.Map<String, Double> correction;

    public SyntheticOptionModel() {
        this(0.08, 0.03, 0.006, 0.05);
    }

    public SyntheticOptionModel(double putSkewPerSd, double callSkewPerSd, double spreadPct, double minHalfSpread) {
        this(putSkewPerSd, callSkewPerSd, spreadPct, minHalfSpread, java.util.Map.of());
    }

    private SyntheticOptionModel(double putSkewPerSd, double callSkewPerSd, double spreadPct, double minHalfSpread,
                                 java.util.Map<String, Double> correction) {
        this.putSkewPerSd = putSkewPerSd;
        this.callSkewPerSd = callSkewPerSd;
        this.spreadPct = spreadPct;
        this.minHalfSpread = minHalfSpread;
        this.correction = java.util.Map.copyOf(correction);
    }

    /** The same model with its prices scaled by measured multipliers (see {@link #bucket}). */
    public SyntheticOptionModel withCorrection(java.util.Map<String, Double> factors) {
        return new SyntheticOptionModel(putSkewPerSd, callSkewPerSd, spreadPct, minHalfSpread, factors);
    }

    public boolean corrected() {
        return !correction.isEmpty();
    }

    public static final java.util.List<String> MONEYNESS = java.util.List.of("ATM (<=0.3%)", "0.3-1% OTM", "1-2% OTM", "2-4% OTM", "4%+ OTM");
    public static final java.util.List<String> DTE = java.util.List.of("expiry day", "1 day", "2-3 days", "4+ days");

    /** Calibration bucket of a contract: "days-to-expiry | moneyness"; null when in the money beyond 0.3%. */
    public static String bucket(Contract c, double spot, int tradingDaysToExpiry) {
        double otm = c.type() == com.stokr.core.model.OptionType.CE ? c.strike() / spot - 1 : 1 - c.strike() / spot;
        String mny = Math.abs(otm) <= 0.003 ? MONEYNESS.get(0) : otm > 0.003 && otm <= 0.01 ? MONEYNESS.get(1)
                : otm > 0.01 && otm <= 0.02 ? MONEYNESS.get(2) : otm > 0.02 && otm <= 0.04 ? MONEYNESS.get(3)
                : otm > 0.04 ? MONEYNESS.get(4) : null;
        if (mny == null) return null;
        int d = tradingDaysToExpiry;
        return (d <= 0 ? DTE.get(0) : d == 1 ? DTE.get(1) : d <= 3 ? DTE.get(2) : DTE.get(3)) + " | " + mny;
    }

    /** Year fraction of trading time left until 15:30 on expiry day. */
    public static double yearsToExpiry(LocalDateTime now, Contract c, ExpiryCalendar cal) {
        LocalDateTime expiryClose = c.expiry().atTime(CLOSE);
        if (!now.isBefore(expiryClose)) return 0;
        double minutesToday = Math.max(0, Duration.between(now.toLocalTime(), CLOSE).toMinutes());
        if (now.toLocalDate().equals(c.expiry())) return Math.max(1, minutesToday) / TRADING_MINUTES_PER_YEAR;
        int fullDays = cal.tradingDaysTo(now.toLocalDate(), c.expiry());
        return (minutesToday + fullDays * 375.0) / TRADING_MINUTES_PER_YEAR;
    }

    public double vol(Contract c, double spot, double vixLevel, double years) {
        double base = Math.max(0.05, vixLevel / 100.0);
        double sd = base * Math.sqrt(Math.max(years, 1e-6));
        double moneynessSd = Math.log(c.strike() / spot) / sd;
        double skew = moneynessSd < 0
                ? putSkewPerSd * Math.min(3, -moneynessSd)
                : callSkewPerSd * Math.min(3, moneynessSd);
        return base * (1 + skew);
    }

    public double fair(Contract c, double spot, double vixLevel, double years) {
        return BlackScholes.price(spot, c.strike(), years, RATE, vol(c, spot, vixLevel, years), c.type());
    }

    public Quote quote(Contract c, double spot, double vixLevel, LocalDateTime now, ExpiryCalendar cal) {
        double years = yearsToExpiry(now, c, cal);
        double mid = fair(c, spot, vixLevel, years);
        if (!correction.isEmpty()) {
            int dte = cal.tradingDaysTo(now.toLocalDate(), c.expiry());
            mid *= multiplier(otmFraction(c, spot), dte);
            // A further-out-of-the-money option can never be worth more than its neighbour one strike nearer.
            int step = Instruments.strikeStep(c.underlying());
            int nearer = c.type() == com.stokr.core.model.OptionType.CE ? c.strike() - step : c.strike() + step;
            Contract n = new Contract(c.underlying(), c.expiry(), nearer, c.type());
            double otmNearer = otmFraction(n, spot);
            if (otmNearer > 0) mid = Math.min(mid, fair(n, spot, vixLevel, years) * multiplier(otmNearer, dte));
        }
        mid = Math.max(0.05, mid);
        double half = Math.max(minHalfSpread, mid * spreadPct / 2 + (mid < 10 ? 0.1 : 0));
        return Quote.synthetic(round05(mid), half, now);
    }

    /** Midpoints of the moneyness buckets, as fractions out of the money. */
    private static final double[] BUCKET_CENTRES = {0.0015, 0.0065, 0.015, 0.03, 0.05};

    /**
     * Price multiplier for an option {@code otm} out of the money: interpolated linearly between the
     * measured buckets (flat beyond the outermost ones), so the price never jumps as the index moves.
     */
    double multiplier(double otm, int tradingDaysToExpiry) {
        String dteKey = tradingDaysToExpiry <= 0 ? DTE.get(0) : tradingDaysToExpiry == 1 ? DTE.get(1)
                : tradingDaysToExpiry <= 3 ? DTE.get(2) : DTE.get(3);
        double x = Math.max(BUCKET_CENTRES[0], otm);
        double prevX = Double.NaN, prevY = Double.NaN;
        for (int i = 0; i < BUCKET_CENTRES.length; i++) {
            Double y = correction.get(dteKey + " | " + MONEYNESS.get(i));
            if (y == null) continue;
            if (x <= BUCKET_CENTRES[i]) {
                if (Double.isNaN(prevX)) return y;
                return prevY + (y - prevY) * (x - prevX) / (BUCKET_CENTRES[i] - prevX);
            }
            prevX = BUCKET_CENTRES[i];
            prevY = y;
        }
        return Double.isNaN(prevY) ? 1.0 : prevY;
    }

    private static double otmFraction(Contract c, double spot) {
        return c.type() == com.stokr.core.model.OptionType.CE ? c.strike() / spot - 1 : 1 - c.strike() / spot;
    }

    public static double round05(double p) {
        return Math.round(p * 20.0) / 20.0;
    }
}
