package com.stokr.core.strategy;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/** The strategies the core can run, by id. */
public final class StrategyRegistry {

    public record Info(String id, String name, String description) {}

    private static final Map<String, Function<Map<String, Object>, Strategy>> FACTORIES = new LinkedHashMap<>();
    private static final Map<String, Info> INFO = new LinkedHashMap<>();

    static {
        register(new Info(RangeExpiryCondorStrategy.ID, "Range-day expiry iron condor",
                "NIFTY, on expiry day only, on a quiet RANGE day: sells strikes outside the "
                        + "opening range plus a straddle-based buffer, with wings. Takes profit at 70% of the credit; "
                        + "stops when the credit is lost or the index reaches a short strike; out the same day."),
                RangeExpiryCondorStrategy::new);
        register(new Info(DeltaStrangleStrategy.ID, "Intraday delta-neutral strangle",
                "NIFTY, intraday: sells the ~15-delta call and put on the nearest weekly expiry (with optional protective wings via wingSteps); "
                        + "when either side reaches 30 delta the strangle is closed and re-sold around the new price (up to 2 times a day). "
                        + "Stop at 1.5x the credit; flat by 15:10."),
                DeltaStrangleStrategy::new);
        register(new Info(MonthlyCreditSpreadStrategy.ID, "Monthly trend-following credit spread",
                "NIFTY, 10-30 trading days to expiry: uses 20-DMA trend to sell a ~16-delta defined-risk bull put (uptrend) "
                        + "or bear call (downtrend) spread when VIX >= 12; takes profit at 65% of credit, stops at 1.0x credit or short breach, "
                        + "and exits 4 trading days before expiry."),
                MonthlyCreditSpreadStrategy::new);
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
