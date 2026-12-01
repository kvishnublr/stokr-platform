package com.stokr.core.engine;

import com.stokr.core.model.Quote;
import com.stokr.core.model.Side;

/**
 * Turns a quote into an execution price: buy at the ask, sell at the bid, then a few ticks of
 * slippage against us. Entries need a tradable quote unless {@code allowSyntheticEntries}
 * (backtests without recorded option prices).
 */
public final class FillModel {

    public static final double TICK = 0.05;

    private final int slippageTicks;
    private final double maxEntrySpreadPct;
    private final boolean allowSyntheticEntries;

    public FillModel(int slippageTicks, double maxEntrySpreadPct, boolean allowSyntheticEntries) {
        this.slippageTicks = slippageTicks;
        this.maxEntrySpreadPct = maxEntrySpreadPct;
        this.allowSyntheticEntries = allowSyntheticEntries;
    }

    public static FillModel live() { return new FillModel(1, 0.05, false); }

    public boolean canEnter(Quote q) {
        if (q == null) return false;
        if (q.synthetic()) return allowSyntheticEntries && q.mid() > 0;
        return q.tradable(maxEntrySpreadPct);
    }

    public double price(Quote q, Side side) {
        double base = side == Side.BUY ? q.buyPrice() : q.sellPrice();
        double slip = slippageTicks * TICK;
        return Math.max(TICK, side == Side.BUY ? base + slip : base - slip);
    }
}
