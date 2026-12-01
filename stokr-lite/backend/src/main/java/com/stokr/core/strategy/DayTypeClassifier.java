package com.stokr.core.strategy;

import com.stokr.core.model.Bar;

import java.time.LocalTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Classifies the session so that only the strategy suited to today's conditions trades.
 * All thresholds are parameters so backtests can test their robustness.
 */
public final class DayTypeClassifier {

    public record Params(int orMinutes, double noTradeGapPct, double noTradeVixRisePct, double rangeMaxGapPct,
                         double rangeMaxOrToAtr, double rangeMaxVixRisePct, double rangeMaxVwapSlopePct,
                         double trendMaxExtensionAtr) {

        public static Params defaults() {
            return new Params(30, 1.2, 8.0, 0.5, 0.55, 3.0, 0.15, 0.45);
        }
    }

    public record Result(DayType type, Map<String, Object> features) {}

    private final Params p;

    public DayTypeClassifier(Params p) {
        this.p = p;
    }

    public Params params() { return p; }

    /** End of the opening range for a session that opens at 09:15. */
    public LocalTime openingRangeEnd() {
        return LocalTime.of(9, 15).plusMinutes(p.orMinutes());
    }

    /**
     * @param today      today's 1-minute bars so far
     * @param daily      completed daily bars before today (at least 15)
     * @param vix        India VIX now (NaN if unknown)
     * @param vixPrev    India VIX previous close (NaN if unknown)
     */
    public Result classify(List<Bar> today, List<Bar> daily, double vix, double vixPrev) {
        Map<String, Object> f = new LinkedHashMap<>();
        int orBars = Indicators.countBefore(today, openingRangeEnd());
        if (orBars < p.orMinutes() * 0.8 || today.size() <= orBars || daily.size() < 15) {
            f.put("why", "not enough data");
            return new Result(DayType.NO_TRADE, f);
        }
        Bar first = today.get(0);
        double prevClose = daily.get(daily.size() - 1).close();
        double gapPct = (first.open() / prevClose - 1) * 100;
        double orHigh = Indicators.highestHigh(today, 0, orBars);
        double orLow = Indicators.lowestLow(today, 0, orBars);
        double atr = Indicators.atr(daily, 14);
        double orToAtr = (orHigh - orLow) / atr;
        double close = today.get(today.size() - 1).close();
        double vwapNow = Indicators.vwap(today);
        int back = Math.max(1, today.size() - 30);
        double vwapSlopePct = (vwapNow / Indicators.vwap(today, back) - 1) * 100;
        double vixRisePct = (!Double.isNaN(vix) && !Double.isNaN(vixPrev) && vixPrev > 0) ? (vix / vixPrev - 1) * 100 : 0;

        f.put("gapPct", round(gapPct));
        f.put("orHigh", orHigh);
        f.put("orLow", orLow);
        f.put("orToAtr", round(orToAtr));
        f.put("vwap", round(vwapNow));
        f.put("vwapSlopePct", round(vwapSlopePct));
        f.put("vixRisePct", round(vixRisePct));
        f.put("close", close);

        if (Math.abs(gapPct) > p.noTradeGapPct()) return result(DayType.NO_TRADE, f, "gap too large");
        if (vixRisePct > p.noTradeVixRisePct()) return result(DayType.NO_TRADE, f, "VIX spiking");

        double extension = close > orHigh ? (close - orHigh) / atr : close < orLow ? (orLow - close) / atr : 0;
        f.put("extensionAtr", round(extension));
        if (close > orHigh && close > vwapNow && vwapSlopePct > 0 && extension <= p.trendMaxExtensionAtr()) {
            return result(DayType.TREND_UP, f, "breakout above opening range");
        }
        if (close < orLow && close < vwapNow && vwapSlopePct < 0 && extension <= p.trendMaxExtensionAtr()) {
            return result(DayType.TREND_DOWN, f, "breakdown below opening range");
        }
        boolean inside = close <= orHigh && close >= orLow;
        if (inside && Math.abs(gapPct) <= p.rangeMaxGapPct() && orToAtr <= p.rangeMaxOrToAtr()
                && vixRisePct <= p.rangeMaxVixRisePct() && Math.abs(vwapSlopePct) <= p.rangeMaxVwapSlopePct()) {
            return result(DayType.RANGE, f, "quiet, inside a narrow opening range");
        }
        return result(DayType.UNCLEAR, f, "mixed signals");
    }

    private static Result result(DayType t, Map<String, Object> f, String why) {
        f.put("why", why);
        return new Result(t, f);
    }

    private static double round(double v) {
        return Math.round(v * 1000) / 1000.0;
    }
}
