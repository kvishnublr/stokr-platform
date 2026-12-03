package com.stokr.swing;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Rules of the Triple Screen swing strategy (cash stocks, long only).
 *
 * @param stochPeriod       weekly Stochastic look-back in weeks (screen 2)
 * @param stochSmooth       smoothing of the weekly %K
 * @param oversold          weekly slow %K below this = oversold
 * @param setupDays         an oversold reading stays valid this many trading days
 * @param trendMonths       monthly trend: close above the average of this many monthly closes (screen 1)
 * @param highWithinDays    and the 1-year high was made within this many trading days
 * @param swingLowDays      initial stop below the lowest low of this many days
 * @param minRiskPct        skip setups whose stop is closer than this (% of entry)
 * @param maxRiskPct        skip setups whose stop is further than this (% of entry)
 * @param atrDays           ATR period for the trailing stop
 * @param trailAtr          trailing stop = highest close since entry - trailAtr x ATR
 * @param riskPct           % of equity lost if a new trade's stop is hit
 * @param maxPositions      open positions at most
 * @param maxPositionPct    one position's value at most this % of equity
 * @param slippagePct       paid on every fill, each side
 * @param liquidYieldPct    yearly yield on idle cash (liquid ETF)
 */
public record SwingParams(int stochPeriod, int stochSmooth, double oversold, int setupDays, int trendMonths, int highWithinDays,
                          int swingLowDays, double minRiskPct, double maxRiskPct, int atrDays, double trailAtr, double riskPct,
                          int maxPositions, double maxPositionPct, double slippagePct, double liquidYieldPct) {

    public static SwingParams defaults() {
        return new SwingParams(5, 3, 20, 5, 10, 126, 5, 1.0, 10.0, 20, 3.0, 1.0, 12, 20, 0.05, 6.5);
    }

    /** These rules with some values replaced (keys are the field names). */
    public SwingParams with(Map<String, ?> o) {
        Map<String, Object> m = toMap();
        if (o != null) o.forEach((k, v) -> { if (m.containsKey(k) && v != null) m.put(k, v); });
        return new SwingParams(i(m, "stochPeriod"), i(m, "stochSmooth"), d(m, "oversold"), i(m, "setupDays"), i(m, "trendMonths"),
                i(m, "highWithinDays"), i(m, "swingLowDays"), d(m, "minRiskPct"), d(m, "maxRiskPct"), i(m, "atrDays"),
                d(m, "trailAtr"), d(m, "riskPct"), i(m, "maxPositions"), d(m, "maxPositionPct"), d(m, "slippagePct"),
                d(m, "liquidYieldPct"));
    }

    public Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("stochPeriod", stochPeriod);
        m.put("stochSmooth", stochSmooth);
        m.put("oversold", oversold);
        m.put("setupDays", setupDays);
        m.put("trendMonths", trendMonths);
        m.put("highWithinDays", highWithinDays);
        m.put("swingLowDays", swingLowDays);
        m.put("minRiskPct", minRiskPct);
        m.put("maxRiskPct", maxRiskPct);
        m.put("atrDays", atrDays);
        m.put("trailAtr", trailAtr);
        m.put("riskPct", riskPct);
        m.put("maxPositions", maxPositions);
        m.put("maxPositionPct", maxPositionPct);
        m.put("slippagePct", slippagePct);
        m.put("liquidYieldPct", liquidYieldPct);
        return m;
    }

    private static int i(Map<String, Object> m, String k) {
        return ((Number) num(m.get(k))).intValue();
    }

    private static double d(Map<String, Object> m, String k) {
        return ((Number) num(m.get(k))).doubleValue();
    }

    private static Object num(Object v) {
        return v instanceof String s ? Double.valueOf(s) : v;
    }
}
