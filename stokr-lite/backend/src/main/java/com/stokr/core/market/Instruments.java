package com.stokr.core.market;

import java.util.Map;

/** Static facts about the index underlyings the core trades. */
public final class Instruments {

    private Instruments() {}

    /** Current NSE lot sizes; live code overrides these from the instruments dump. */
    private static final Map<String, Integer> DEFAULT_LOT = Map.of("NIFTY", 65, "BANKNIFTY", 30, "SENSEX", 20);

    private static final Map<String, Integer> STRIKE_STEP = Map.of("NIFTY", 50, "BANKNIFTY", 100, "SENSEX", 100);

    /** BANKNIFTY options usually trade ~10-20% richer than India VIX (which is NIFTY-based). */
    private static final Map<String, Double> IV_MULTIPLIER = Map.of("NIFTY", 1.0, "BANKNIFTY", 1.15, "SENSEX", 1.0);

    /** Symbol under which each index's own bars are stored in market_bars. */
    private static final Map<String, String> BAR_SYMBOL = Map.of("NIFTY", "NIFTY_50", "BANKNIFTY", "NIFTY_BANK", "SENSEX", "SENSEX");

    public static final String VIX = "INDIA_VIX";

    public static int defaultLotSize(String underlying) { return DEFAULT_LOT.getOrDefault(underlying, 1); }

    public static int strikeStep(String underlying) { return STRIKE_STEP.getOrDefault(underlying, 50); }

    public static double ivMultiplier(String underlying) { return IV_MULTIPLIER.getOrDefault(underlying, 1.0); }

    public static String barSymbol(String underlying) { return BAR_SYMBOL.getOrDefault(underlying, underlying); }

    public static boolean isIndex(String instrument) { return STRIKE_STEP.containsKey(instrument); }

    public static int atmStrike(String underlying, double spot) {
        int step = strikeStep(underlying);
        return (int) (Math.round(spot / step) * step);
    }
}
