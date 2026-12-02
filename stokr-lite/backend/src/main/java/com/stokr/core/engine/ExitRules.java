package com.stokr.core.engine;

import java.time.LocalTime;

/**
 * When an open trade must be closed. Every rule is optional; a strategy may tighten them while
 * the trade is open. Rupee amounts are for the whole position, after charges.
 */
public final class ExitRules {

    /** Close when the underlying index closes a bar at or above this. */
    public Double priceStopAbove;
    /** Close when the underlying index closes a bar at or below this. */
    public Double priceStopBelow;
    /** Close when the position is down this many rupees. */
    public Double maxLoss;
    /** Close when the position is up this many rupees. */
    public Double target;
    /** Once profit reaches {@code trailActivate}, keep at least {@code trailLockFraction} of the peak. */
    public Double trailActivate;
    public Double trailLockFraction;
    /** Close at or after this time on the entry day. */
    public LocalTime timeExit;

    public ExitRules copy() {
        ExitRules r = new ExitRules();
        r.priceStopAbove = priceStopAbove;
        r.priceStopBelow = priceStopBelow;
        r.maxLoss = maxLoss;
        r.target = target;
        r.trailActivate = trailActivate;
        r.trailLockFraction = trailLockFraction;
        r.timeExit = timeExit;
        return r;
    }

    /** The same rules with every rupee amount scaled by {@code f} (position resized). */
    public ExitRules scaled(double f) {
        ExitRules r = copy();
        if (r.maxLoss != null) r.maxLoss *= f;
        if (r.target != null) r.target *= f;
        if (r.trailActivate != null) r.trailActivate *= f;
        return r;
    }
}
