package com.stokr.core.strategy;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/** The strategies the core can run, by id. */
public final class StrategyRegistry {

    public record Info(String id, String name, String description, Strategy.Frequency frequency) {}

    private static final Map<String, Function<Map<String, Object>, Strategy>> FACTORIES = new LinkedHashMap<>();
    private static final Map<String, Info> INFO = new LinkedHashMap<>();

    static {
        register(new Info(TrendDebitSpreadStrategy.ID, "Trend-day debit spread",
                "On a TREND day, buys a near-ATM call or put spread once the opening-range breakout is confirmed. "
                        + "Stop: index back through the range midpoint or half the debit. Out by 15:10.",
                Strategy.Frequency.MINUTE), TrendDebitSpreadStrategy::new);
        register(new Info(RangeExpiryCondorStrategy.ID, "Range-day expiry iron condor",
                "On expiry day (or the day before), only on a RANGE day: sells strikes outside the opening "
                        + "range plus a straddle-based buffer, with wings. Stop: index crosses a short strike.",
                Strategy.Frequency.MINUTE), RangeExpiryCondorStrategy::new);
        register(new Info(CashMomentumSwingStrategy.ID, "Cash momentum swing",
                "Buys NIFTY 50 stocks breaking out of a tight base on volume while NIFTY is above its 50-day "
                        + "average. ATR trailing stop, max 15 days.",
                Strategy.Frequency.DAILY), CashMomentumSwingStrategy::new);
        register(new Info(CashPullbackSwingStrategy.ID, "Cash pullback swing",
                "Buys a NIFTY 50 stock in an uptrend (above its 100-day average, NIFTY above its 50-day) after a "
                        + "sharp 2-day dip; sells on the bounce above its 5-day average. 3-ATR stop, max 7 days.",
                Strategy.Frequency.DAILY), CashPullbackSwingStrategy::new);
        register(new Info(IndexTrendPositionalStrategy.ID, "Index positional trend spread",
                "When NIFTY closes at a 20-day high (low) with the 20-day EMA above (below) the 50-day, buys a "
                        + "call (put) debit spread 2+ weeks out. Exits on a close back through the 20-day EMA, "
                        + "a daily-close ATR stop, half the debit lost, or 3 days before expiry.",
                Strategy.Frequency.DAILY), IndexTrendPositionalStrategy::new);
    }

    private StrategyRegistry() {}

    private static void register(Info info, Function<Map<String, Object>, Strategy> factory) {
        INFO.put(info.id(), info);
        FACTORIES.put(info.id(), factory);
    }

    public static List<Info> all() {
        return List.copyOf(INFO.values());
    }

    public static boolean exists(String id) {
        return FACTORIES.containsKey(id);
    }

    public static Strategy create(String id, Map<String, Object> params) {
        var f = FACTORIES.get(id);
        if (f == null) throw new IllegalArgumentException("Unknown strategy: " + id);
        return f.apply(params);
    }
}
