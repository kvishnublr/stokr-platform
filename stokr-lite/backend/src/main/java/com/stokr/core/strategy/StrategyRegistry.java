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
        register(new Info(VolPremiumCondorStrategy.ID, "Volatility-premium condor (positional)",
                "When India VIX is in a normal band and clearly above NIFTY's recent realized volatility, sells an "
                        + "iron condor about one expected move wide, 1-2 weeks before expiry. Half-credit target, "
                        + "stop at 1.5x the credit lost, exit on a close beyond a short strike, out the day before expiry.",
                Strategy.Frequency.DAILY), VolPremiumCondorStrategy::new);
        register(new Info(MomentumPortfolioStrategy.ID, "Monthly momentum portfolio",
                "Each month holds the 6 strongest NIFTY 50 stocks by 6-month risk-adjusted return (skipping the "
                        + "last month); sells a holding only when it drops out of the top 12. All cash when NIFTY is "
                        + "below its 200-day average.",
                Strategy.Frequency.DAILY), MomentumPortfolioStrategy::new);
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
