package com.stokr.core.model;

import java.time.LocalDateTime;

/**
 * A price for one instrument at one moment. {@code synthetic} quotes come from a pricing model
 * (no real bid/ask was available): good enough to mark and exit a position, never to open one.
 */
public record Quote(double bid, double ask, double ltp, boolean synthetic, LocalDateTime asOf) {

    /** A model price with a spread around it, on the exchange's 0.05 tick (bid rounded down, ask up). */
    public static Quote synthetic(double mid, double halfSpread, LocalDateTime asOf) {
        double bid = Math.max(0.05, Math.floor((mid - halfSpread) * 20 + 1e-9) / 20);
        double ask = Math.max(bid + 0.05, Math.ceil((mid + halfSpread) * 20 - 1e-9) / 20);
        return new Quote(bid, ask, mid, true, asOf);
    }

    public boolean hasTwoSides() { return bid > 0 && ask > 0 && ask >= bid; }

    public double mid() {
        if (hasTwoSides()) return (bid + ask) / 2.0;
        return ltp;
    }

    /** Price we pay to buy now. */
    public double buyPrice() { return ask > 0 ? ask : ltp; }

    /** Price we receive to sell now. */
    public double sellPrice() { return bid > 0 ? bid : ltp; }

    /** A real, two-sided quote with a sane spread: the only kind a new entry may fill against. */
    public boolean tradable(double maxSpreadPct) {
        if (synthetic || !hasTwoSides()) return false;
        double mid = mid();
        return mid > 0 && (ask - bid) / mid <= maxSpreadPct;
    }
}
