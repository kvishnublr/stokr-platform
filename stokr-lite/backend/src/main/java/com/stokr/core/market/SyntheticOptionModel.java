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

    public SyntheticOptionModel() {
        this(0.08, 0.03, 0.006, 0.05);
    }

    public SyntheticOptionModel(double putSkewPerSd, double callSkewPerSd, double spreadPct, double minHalfSpread) {
        this.putSkewPerSd = putSkewPerSd;
        this.callSkewPerSd = callSkewPerSd;
        this.spreadPct = spreadPct;
        this.minHalfSpread = minHalfSpread;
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
        double base = Math.max(0.05, vixLevel / 100.0 * Instruments.ivMultiplier(c.underlying()));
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
        double mid = Math.max(0.05, fair(c, spot, vixLevel, years));
        double half = Math.max(minHalfSpread, mid * spreadPct / 2 + (mid < 10 ? 0.1 : 0));
        return Quote.synthetic(round05(mid), half, now);
    }

    public static double round05(double p) {
        return Math.round(p * 20.0) / 20.0;
    }
}
