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
        register(new Info(RangeExpiryCondorStrategy.ID, "Range-day expiry iron condor",
                "On expiry day (or the day before), only on a RANGE day: sells strikes outside the opening "
                        + "range plus a straddle-based buffer, with wings. Stop: index crosses a short strike.",
                Strategy.Frequency.MINUTE), RangeExpiryCondorStrategy::new);
        register(new Info(OvernightIndexStrategy.ID, "Overnight index hold",
                "Buys NIFTY futures near the close and sells at the next open, to collect the overnight part of the "
                        + "index's return. Optional trend filter.",
                Strategy.Frequency.DAILY), OvernightIndexStrategy::new);
        register(new Info(PreHolidayStrategy.ID, "Pre-holiday long",
                "Holds NIFTY futures over the session before a market holiday (close to close).",
                Strategy.Frequency.DAILY), PreHolidayStrategy::new);
        register(new Info(PairsReversionStrategy.ID, "Pairs mean reversion (futures)",
                "Market-neutral: when two related stocks' price spread stretches past 2 standard deviations, sells "
                        + "the rich one and buys the cheap one; closes when it is back near normal or stops if it widens further.",
                Strategy.Frequency.DAILY), PairsReversionStrategy::new);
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
