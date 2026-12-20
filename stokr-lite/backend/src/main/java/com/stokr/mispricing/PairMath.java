package com.stokr.mispricing;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Expiry-day "deep in the money call + deep in the money put" pair (rules fixed 20 Dec 2026). A call at K1 below the index
 * plus a put at K2 above it pays at least K2 - K1 at settlement whatever the direction (more if the index ends outside the
 * strikes), so a pair is worth buying only when both asks together, plus every charge, cost less than the gap.
 * Pure arithmetic, no I/O: fills walk the real ask depth, and depth taken by one pair is not available to the next.
 */
public final class PairMath {

    private PairMath() {
    }

    public record Level(double price, long qty) {
    }

    /** One option leg: its strike, type (CE/PE) and the sell side of its order book (best first). */
    public record Leg(String symbol, int strike, String type, List<Level> asks) {
    }

    /** A pair chosen at one minute, one lot. */
    public record Pair(Leg call, Leg put, double callPrice, double putPrice, double entryCosts, double expectedNet, double cash) {
        public int gap() {
            return put.strike() - call.strike();
        }

        public double edgePoints() {
            return gap() - callPrice - putPrice;
        }

        public String key() {
            return call.strike() + "/" + put.strike();
        }
    }

    /** Average price to buy {@code qty} units from the ask levels; NaN when the book shows fewer. */
    public static double fill(List<Level> asks, long qty) {
        long left = qty;
        double paid = 0;
        for (Level l : asks) {
            if (l.price() <= 0 || l.qty() <= 0) continue;
            long q = Math.min(left, l.qty());
            paid += q * l.price();
            left -= q;
            if (left == 0) return paid / qty;
        }
        return Double.NaN;
    }

    /** The ask levels left after buying {@code qty} units. */
    static List<Level> consume(List<Level> asks, long qty) {
        List<Level> out = new ArrayList<>();
        long left = qty;
        for (Level l : asks) {
            if (left <= 0) {
                out.add(l);
                continue;
            }
            long q = Math.min(left, l.qty());
            left -= q;
            if (l.qty() > q) out.add(new Level(l.price(), l.qty() - q));
        }
        return out;
    }

    /** What the pair pays per unit at settlement price {@code s}. */
    public static double payoff(double s, int k1, int k2) {
        return Math.max(0, s - k1) + Math.max(0, k2 - s);
    }

    /** Buying both legs (one lot each): brokerage, exchange, SEBI, GST and stamp. */
    public static double entryCosts(OptionCosts k, double callPrice, double putPrice, int lot) {
        return k.option(true, callPrice, lot) + k.option(true, putPrice, lot);
    }

    /**
     * Net rupees at settlement {@code s}, after entry charges, exercise STT on each leg that ends in the money, and (to stay
     * conservative) one brokerage order plus GST per exercised leg.
     */
    public static double settledNet(OptionCosts k, double s, int k1, int k2, double callPrice, double putPrice, int lot) {
        double ic = Math.max(0, s - k1), ip = Math.max(0, k2 - s);
        double exerciseOrders = ((ic > 0 ? 1 : 0) + (ip > 0 ? 1 : 0)) * k.brokeragePerOrder() * (1 + k.gst());
        return (ic + ip - callPrice - putPrice) * lot - entryCosts(k, callPrice, putPrice, lot) - k.exercise(ic, lot) - k.exercise(ip, lot)
                - exerciseOrders;
    }

    /** Net if the index settles anywhere between the strikes (the pair's floor). */
    public static double floorNet(OptionCosts k, int k1, int k2, double callPrice, double putPrice, int lot) {
        return settledNet(k, (k1 + k2) / 2.0, k1, k2, callPrice, putPrice, lot);
    }

    /**
     * Pairs to buy this minute, one lot each, best return on cash first. A call must be at least {@code minItm} points below
     * {@code spot} and a put at least {@code minItm} above; the floor net must be >= {@code minNet}; a strike pair already in
     * {@code seen} is skipped; total cash may not exceed {@code cashLeft}. Depth used by one pair is gone for the next.
     */
    public static List<Pair> select(double spot, List<Leg> calls, List<Leg> puts, int lot, double minItm, double minNet,
                                    OptionCosts k, Set<String> seen, double cashLeft) {
        Map<String, List<Level>> depth = new HashMap<>();
        for (Leg l : calls) depth.put(l.symbol(), l.asks());
        for (Leg l : puts) depth.put(l.symbol(), l.asks());
        List<Pair> all = new ArrayList<>();
        for (Leg c : calls) {
            if (!"CE".equals(c.type()) || c.strike() > spot - minItm) continue;
            double pc = fill(c.asks(), lot);
            if (Double.isNaN(pc)) continue;
            for (Leg p : puts) {
                if (!"PE".equals(p.type()) || p.strike() < spot + minItm) continue;
                double pp = fill(p.asks(), lot);
                if (Double.isNaN(pp)) continue;
                Pair x = pair(k, c, p, pc, pp, lot);
                if (x.expectedNet() >= minNet) all.add(x);
            }
        }
        all.sort(Comparator.comparingDouble((Pair x) -> -x.expectedNet() / x.cash()).thenComparing(Pair::key));
        List<Pair> out = new ArrayList<>();
        double left = cashLeft;
        for (Pair x : all) {
            if (seen.contains(x.key())) continue;
            double pc = fill(depth.get(x.call().symbol()), lot), pp = fill(depth.get(x.put().symbol()), lot);
            if (Double.isNaN(pc) || Double.isNaN(pp)) continue;
            Pair y = pair(k, x.call(), x.put(), pc, pp, lot);
            if (y.expectedNet() < minNet || y.cash() > left) continue;
            depth.put(y.call().symbol(), consume(depth.get(y.call().symbol()), lot));
            depth.put(y.put().symbol(), consume(depth.get(y.put().symbol()), lot));
            left -= y.cash();
            out.add(y);
        }
        return out;
    }

    private static Pair pair(OptionCosts k, Leg c, Leg p, double pc, double pp, int lot) {
        double costs = entryCosts(k, pc, pp, lot);
        return new Pair(c, p, pc, pp, costs, floorNet(k, c.strike(), p.strike(), pc, pp, lot), (pc + pp) * lot + costs);
    }
}
