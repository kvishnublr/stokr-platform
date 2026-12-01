package com.stokr.core.engine;

import java.time.LocalDate;
import java.time.LocalTime;

/**
 * When an open trade must be closed. Every rule is optional; a strategy may tighten them while
 * the trade is open (e.g. move a stop). Rupee amounts are for the whole position, after charges.
 */
public final class ExitRules {

    /** Close when the reference instrument (index or stock) closes a bar at or above this. */
    public Double priceStopAbove;
    /** Close when the reference instrument closes a bar at or below this. */
    public Double priceStopBelow;
    /** Close when the position is down this many rupees. */
    public Double maxLoss;
    /** Close when the position is up this many rupees. */
    public Double target;
    /** Once profit reaches {@code trailActivate}, keep at least {@code trailLockFraction} of the peak. */
    public Double trailActivate;
    public Double trailLockFraction;
    /** Close at or after this time of day... */
    public LocalTime timeExit;
    /** ...on this date (null: the entry date; positional trades set a later date). */
    public LocalDate timeExitDate;
    /** Close after this many trading days held (positional cash). */
    public Integer maxHoldDays;
    /**
     * Positional trades: check the price stops only on the daily close (once a day), as the
     * daily backtest does, instead of on every 1-minute bar.
     */
    public boolean priceStopsOnDailyClose;

    public ExitRules copy() {
        ExitRules r = new ExitRules();
        r.priceStopAbove = priceStopAbove;
        r.priceStopBelow = priceStopBelow;
        r.maxLoss = maxLoss;
        r.target = target;
        r.trailActivate = trailActivate;
        r.trailLockFraction = trailLockFraction;
        r.timeExit = timeExit;
        r.timeExitDate = timeExitDate;
        r.maxHoldDays = maxHoldDays;
        r.priceStopsOnDailyClose = priceStopsOnDailyClose;
        return r;
    }
}
