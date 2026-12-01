package com.stokr.core.strategy;

/** How today's session is behaving, decided from measurable features (see {@link DayTypeClassifier}). */
public enum DayType {
    /** Broke above the opening range, above a rising VWAP. */
    TREND_UP,
    /** Broke below the opening range, below a falling VWAP. */
    TREND_DOWN,
    /** Small gap, narrow opening range, VIX calm, price still inside the range. */
    RANGE,
    /** Mixed signals: no strategy should act. */
    UNCLEAR,
    /** Too dangerous or not enough data: big gap, VIX spike, missing bars. */
    NO_TRADE
}
