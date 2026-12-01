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
        register(new Info(WeekendThetaCondorStrategy.ID, "Weekend decay condor",
                "At the close before a weekend, sells a NIFTY iron condor ~1 expected move wide; buys it back at the "
                        + "next session's close. Collects the weekend's time decay; defined risk.",
                Strategy.Frequency.DAILY), WeekendThetaCondorStrategy::new);
        register(new Info(VixSpikeCondorStrategy.ID, "Sell-after-VIX-spike condor",
                "When India VIX is 25%+ above its 20-day average and falling, sells a NIFTY iron condor ~1.25 expected "
                        + "moves wide on a near expiry. Half-credit target, 1x-credit stop, out the day before expiry.",
                Strategy.Frequency.DAILY), VixSpikeCondorStrategy::new);
        register(new Info(DoubleCalendarStrategy.ID, "Double calendar",
                "Sells this week's NIFTY call and put ~half an expected move out and buys the same strikes next week. "
                        + "Gains from faster near-term decay; a VIX spike cushions it. Out before the near expiry.",
                Strategy.Frequency.DAILY), DoubleCalendarStrategy::new);
        register(new Info(ExpiryWeekIronFlyStrategy.ID, "Expiry-week iron fly",
                "Three sessions before expiry, sells the ATM NIFTY call and put with wings; out at the close the day "
                        + "before expiry. Collects the fastest time decay without expiry-day risk.",
                Strategy.Frequency.DAILY), ExpiryWeekIronFlyStrategy::new);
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
