package com.stokr.core.market;

/** Static facts about NIFTY, the index the system trades. */
public final class Instruments {

    private Instruments() {}

    public static final String NIFTY = "NIFTY";
    public static final String VIX = "INDIA_VIX";

    /** Current NSE lot size. */
    public static int defaultLotSize(String underlying) { return 65; }

    public static int strikeStep(String underlying) { return 50; }

    /** Symbol under which the index's own bars are stored in market_bars. */
    public static String barSymbol(String underlying) { return NIFTY.equals(underlying) ? "NIFTY_50" : underlying; }

    public static boolean isIndex(String instrument) { return NIFTY.equals(instrument); }

    public static int atmStrike(String underlying, double spot) {
        int step = strikeStep(underlying);
        return (int) (Math.round(spot / step) * step);
    }
}
