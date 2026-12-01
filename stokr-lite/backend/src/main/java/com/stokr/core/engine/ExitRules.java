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
     * When true, the price stops, max loss, target and trailing stop are only checked at the daily
     * decision step (as a daily backtest does), not on every 1-minute bar. Expiry/time exits and
     * {@link #hardMaxLoss} are still checked on every step.
     */
    public boolean exitsOnDailyClose;

    /** Loss (rupees) that closes the trade at any step, even with {@link #exitsOnDailyClose}. */
    public Double hardMaxLoss;

    /** Close at the next session's open (overnight holds). Daily backtests fill at that day's open. */
    public boolean exitAtNextOpen;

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
        r.exitsOnDailyClose = exitsOnDailyClose;
        r.hardMaxLoss = hardMaxLoss;
        r.exitAtNextOpen = exitAtNextOpen;
        return r;
    }
}
