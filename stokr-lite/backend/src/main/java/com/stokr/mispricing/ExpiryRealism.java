package com.stokr.mispricing;

import com.stokr.core.model.OptionType;

/**
 * Stricter, more realistic rules for the expiry book: pay the spread, skip stale or wide quotes, demand an edge several
 * times the spread and a share of the premium, keep out of deep in-the-money options (futures in disguise that tie up
 * capital for a thin edge), cap each position and take at most part of the quantity shown.
 */
final class ExpiryRealism {

    private ExpiryRealism() {
    }

    /**
     * {@code minItmPct}: the option must already be in the money at the projected settlement by this share of the index
     * (0 = no requirement); {@code intrinsicEdge}: the edge is measured against that in-the-money value only, not against
     * time value that depends on the index still moving; {@code worstPct}: the book may not lose more than this share of
     * the capital it uses at any settlement within 3 standard deviations of the projection (0 = off).
     */
    record Strict(double bookCapital, double maxPerPosition, double maxItmPoints, double maxSpreadPct, double minSpreadAbs,
                  long maxQuoteAgeMs, double minEdgeToSpread, double minEdgePct, double depthShare, double tick,
                  double minItmPct, boolean intrinsicEdge, double worstPct) {
        Strict(double bookCapital, double maxPerPosition, double maxItmPoints, double maxSpreadPct, double minSpreadAbs,
               long maxQuoteAgeMs, double minEdgeToSpread, double minEdgePct, double depthShare, double tick) {
            this(bookCapital, maxPerPosition, maxItmPoints, maxSpreadPct, minSpreadAbs, maxQuoteAgeMs, minEdgeToSpread, minEdgePct,
                    depthShare, tick, 0, false, 0);
        }

        static Strict defaults() {
            return new Strict(200_000, 75_000, 300, 0.01, 0.20, 3_000, 3, 0.02, 0.5, 0.05);
        }
    }

    /** The market around one candidate: the book when it was bought, how old the quote was, and what it is expected to pay. */
    record Market(double bid, double ask, Long quoteAgeMs, int lotsShown, double fair, double sd) {
        Market(double bid, double ask, Long quoteAgeMs, int lotsShown, double fair) {
            this(bid, ask, quoteAgeMs, lotsShown, fair, Double.NaN);
        }

        double spread() {
            return Math.max(0, ask - bid);
        }
    }

    /** Result of the screen: null reason = pass, with the realistic fill price and the most lots allowed. */
    record Screen(String reason, double fill, int maxLots, double edge, double itm) {
    }

    /** Price actually paid: the ask, one tick worse, plus a share of the spread (half for deep options, a quarter otherwise). */
    static double fillPrice(double ask, double spread, double itm, double tick) {
        return ask + tick + spread * (itm > 150 ? 0.5 : 0.25);
    }

    static double itmPoints(int strike, String type, double projected) {
        return "CE".equals(type) ? projected - strike : strike - projected;
    }

    /** Expected payoff at settlement given its projection and the uncertainty left ({@code fractionDone} of the window). */
    /** Standard deviation of the settlement still to come, with {@code fractionDone} of the window fixed (0.04%/min index vol). */
    /** Per-minute index volatility assumed when none was measured. */
    static final double DEFAULT_VOL_PER_MIN = 0.0004;

    static double sdLeft(double projected, double fractionDone) {
        return sdLeft(projected, fractionDone, DEFAULT_VOL_PER_MIN);
    }

    static double sdLeft(double projected, double fractionDone, double volPerMin) {
        double f = Math.max(0, Math.min(1, fractionDone));
        return (1 - f) * projected * volPerMin * Math.sqrt(30 * (1 - f) / 3);
    }

    static double fair(int strike, String type, double projected, double fractionDone) {
        return fair(strike, type, projected, fractionDone, DEFAULT_VOL_PER_MIN);
    }

    static double fair(int strike, String type, double projected, double fractionDone, double volPerMin) {
        double sd = sdLeft(projected, fractionDone, volPerMin);
        return Detectors.expectedPayoff(projected, sd, strike, "CE".equals(type) ? OptionType.CE : OptionType.PE);
    }

    static Screen screen(Strict s, int strike, String type, double projected, Market m, int lot, OptionCosts k) {
        double itm = itmPoints(strike, type, projected);
        if (m.ask() <= 0 || m.bid() <= 0) return new Screen("no two-sided quote", 0, 0, 0, itm);
        double spread = m.spread();
        double fill = fillPrice(m.ask(), spread, itm, s.tick());
        double value = s.intrinsicEdge() ? Math.max(0, itm) : m.fair();
        double edge = value - fill;
        if (s.minItmPct() > 0 && itm < s.minItmPct() * projected)
            return new Screen(itm <= 0 ? String.format("out of the money (%.0f pts): a bet on movement", -itm)
                    : String.format("only %.0f pts in the money (need %.0f)", itm, s.minItmPct() * projected), fill, 0, edge, itm);
        if (itm > s.maxItmPoints()) return new Screen(String.format("deep in the money (%.0f pts): ties up capital for a thin edge", itm), fill, 0, edge, itm);
        if (spread > Math.max(s.maxSpreadPct() * m.ask(), s.minSpreadAbs()))
            return new Screen(String.format("spread %.2f too wide (%.1f%% of price)", spread, spread / m.ask() * 100), fill, 0, edge, itm);
        if (m.quoteAgeMs() != null && m.quoteAgeMs() > s.maxQuoteAgeMs())
            return new Screen("quote " + m.quoteAgeMs() + " ms old", fill, 0, edge, itm);
        if (edge < s.minEdgeToSpread() * Math.max(spread, s.tick()))
            return new Screen(String.format("edge %.2f < %.0fx spread %.2f", edge, s.minEdgeToSpread(), spread), fill, 0, edge, itm);
        if (edge < s.minEdgePct() * fill)
            return new Screen(String.format("edge %.2f < %.0f%% of price", edge, s.minEdgePct() * 100), fill, 0, edge, itm);
        double netPerLot = edge * lot - k.option(true, fill, lot) - k.exercise(Math.max(0, value), lot);
        if (netPerLot <= 0) return new Screen(String.format("charges eat the edge (%.0f a lot)", netPerLot), fill, 0, edge, itm);
        int byDepth = (int) Math.floor(m.lotsShown() * s.depthShare());
        if (byDepth < 1) return new Screen("too little quantity shown (" + m.lotsShown() + " lot)", fill, 0, edge, itm);
        double perLot = fill * lot + k.option(true, fill, lot);
        int byPosition = (int) Math.floor(s.maxPerPosition() / perLot);
        if (byPosition < 1) return new Screen("one lot costs more than the per-position cap", fill, 0, edge, itm);
        return new Screen(null, fill, Math.min(byDepth, byPosition), edge, itm);
    }
}
