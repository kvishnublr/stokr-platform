package com.stokr.core.market;

import com.stokr.core.model.OptionType;

/** European Black-Scholes pricing (index options are European and cash-settled). */
public final class BlackScholes {

    private BlackScholes() {}

    public static double price(double spot, double strike, double years, double rate, double vol, OptionType type) {
        if (years <= 0 || vol <= 0) return intrinsic(spot, strike, type);
        double sqrtT = Math.sqrt(years);
        double d1 = (Math.log(spot / strike) + (rate + vol * vol / 2) * years) / (vol * sqrtT);
        double d2 = d1 - vol * sqrtT;
        double df = Math.exp(-rate * years);
        return type == OptionType.CE
                ? spot * cdf(d1) - strike * df * cdf(d2)
                : strike * df * cdf(-d2) - spot * cdf(-d1);
    }

    public static double delta(double spot, double strike, double years, double rate, double vol, OptionType type) {
        if (years <= 0 || vol <= 0) {
            boolean itm = type == OptionType.CE ? spot > strike : spot < strike;
            return itm ? (type == OptionType.CE ? 1 : -1) : 0;
        }
        double d1 = (Math.log(spot / strike) + (rate + vol * vol / 2) * years) / (vol * Math.sqrt(years));
        return type == OptionType.CE ? cdf(d1) : cdf(d1) - 1;
    }

    /** Implied volatility by bisection; NaN when the price is outside no-arbitrage bounds. */
    public static double impliedVol(double optionPrice, double spot, double strike, double years, double rate, OptionType type) {
        if (years <= 0 || optionPrice <= intrinsic(spot, strike, type) - 1e-9) return Double.NaN;
        double lo = 0.001, hi = 5.0;
        for (int i = 0; i < 100; i++) {
            double mid = (lo + hi) / 2;
            if (price(spot, strike, years, rate, mid, type) > optionPrice) hi = mid; else lo = mid;
        }
        return (lo + hi) / 2;
    }

    public static double intrinsic(double spot, double strike, OptionType type) {
        return Math.max(0, type == OptionType.CE ? spot - strike : strike - spot);
    }

    /** Standard normal CDF (Abramowitz-Stegun 7.1.26, error < 7.5e-8). */
    static double cdf(double x) {
        double t = 1 / (1 + 0.2316419 * Math.abs(x));
        double poly = t * (0.319381530 + t * (-0.356563782 + t * (1.781477937 + t * (-1.821255978 + t * 1.330274429))));
        double tail = Math.exp(-x * x / 2) / Math.sqrt(2 * Math.PI) * poly;
        return x >= 0 ? 1 - tail : tail;
    }
}
