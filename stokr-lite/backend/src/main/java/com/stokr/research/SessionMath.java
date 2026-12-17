package com.stokr.research;

import com.stokr.core.market.BlackScholes;
import com.stokr.core.model.OptionType;
import com.stokr.mispricing.OptionCosts;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.List;
import java.util.Map;

/**
 * One short option position over one session, priced the way it could really have been traded: shorts sold at the bid
 * and bought back at the ask, longs the other way round, every order charged. Optionally delta-hedged:
 * <ul>
 *   <li>IDEAL: a fractional index position, rebalanced every {@code rebalanceMin} minutes, free. Not tradeable; it measures
 *       what is left of the premium once direction is taken out (the volatility part alone).</li>
 *   <li>FUTLOT: what a small account can actually do: whole NIFTY futures lots (one lot = the option lot), bought at the ask
 *       and sold at the bid with futures charges. With one lot of options this only trades once the position's delta passes
 *       half a lot, i.e. after a large move.</li>
 * </ul>
 * Pure: no database, no clock.
 */
public final class SessionMath {

    private SessionMath() {
    }

    public record Q(double bid, double ask) {
        public boolean ok() {
            return bid > 0 && ask > 0 && ask >= bid;
        }

        public double mid() {
            return (bid + ask) / 2;
        }
    }

    /** The market at one minute: index, near futures (may be null) and the option legs by {@link #key}. */
    public record Mark(LocalDateTime ts, double spot, Q fut, Map<String, Q> legs) {
    }

    /** sign -1 = short, +1 = long, per unit of structure. */
    public record Leg(int strike, OptionType type, int sign) {
    }

    public enum Hedge { NONE, IDEAL, FUTLOT }

    public record Result(String reason, double credit, double debit, double charges, double hedgePnl, int hedgeTrades,
                         int maxFutLots, double pnl, double pnlMid, double maxAdverse, double realizedVar) {
        static Result missing(String why) {
            return new Result(why, Double.NaN, Double.NaN, Double.NaN, Double.NaN, 0, 0, Double.NaN, Double.NaN, Double.NaN, Double.NaN);
        }

        public boolean ok() {
            return reason == null;
        }
    }

    public static String key(int strike, OptionType type) {
        return strike + "|" + type;
    }

    static final double RATE = 0.065;

    /** Years from {@code t} to 15:30 on the expiry day (calendar time, at least one minute). */
    static double years(LocalDateTime t, LocalDate expiry) {
        long min = Duration.between(t, expiry.atTime(LocalTime.of(15, 30))).toMinutes();
        return Math.max(1, min) / (365.0 * 1440);
    }

    /** Delta of one unit of the structure, from each leg's own implied vol at its mid; NaN if any leg cannot be inverted. */
    static double delta(Mark m, List<Leg> legs, LocalDate expiry) {
        double y = years(m.ts(), expiry), d = 0;
        for (Leg l : legs) {
            Q q = m.legs().get(key(l.strike(), l.type()));
            if (q == null || !q.ok()) return Double.NaN;
            double iv = BlackScholes.impliedVol(q.mid(), m.spot(), l.strike(), y, RATE, l.type());
            if (Double.isNaN(iv)) iv = 0.0001;   // at/below intrinsic: behaves like the underlying (or nothing)
            d += l.sign() * BlackScholes.delta(m.spot(), l.strike(), y, RATE, iv, l.type());
        }
        return d;
    }

    private static boolean has(Mark m, List<Leg> legs) {
        for (Leg l : legs) {
            Q q = m.legs().get(key(l.strike(), l.type()));
            if (q == null || !q.ok()) return false;
        }
        return true;
    }

    /** Price paid (+) or received (-) per unit to open (open=true) or close a leg at the touch. */
    private static double touch(Q q, Leg l, boolean open) {
        boolean buying = open ? l.sign() > 0 : l.sign() < 0;
        return buying ? q.ask() : q.bid();
    }

    public static Result run(List<Mark> marks, List<Leg> legs, LocalDate expiry, int lot, OptionCosts k, Hedge hedge, int rebalanceMin) {
        if (marks.size() < 2) return Result.missing("fewer than two quote minutes");
        Mark in = marks.get(0), out = marks.get(marks.size() - 1);
        if (!has(in, legs)) return Result.missing("a leg had no two-sided quote at entry");
        if (!has(out, legs)) return Result.missing("a leg had no two-sided quote at exit");
        if (hedge == Hedge.FUTLOT && (in.fut() == null || !in.fut().ok() || out.fut() == null || !out.fut().ok()))
            return Result.missing("no futures quote at entry/exit");
        double[] entry = new double[legs.size()];
        double credit = 0, entryCharges = 0, midIn = 0;
        for (int i = 0; i < legs.size(); i++) {
            Leg l = legs.get(i);
            Q q = in.legs().get(key(l.strike(), l.type()));
            entry[i] = touch(q, l, true);
            credit += -l.sign() * entry[i];
            midIn += -l.sign() * q.mid();
            entryCharges += k.option(l.sign() > 0, entry[i], lot);
        }
        // hedge state: index units (IDEAL) or futures lots (FUTLOT)
        double idealUnits = 0, futCash = 0, futCharges = 0, idealPnl = 0;
        int futLots = 0, trades = 0, maxLots = 0;
        double worst = 0, rv = 0;
        Mark prev = in;
        LocalDateTime lastRebalance = null;
        for (int j = 0; j < marks.size(); j++) {
            Mark m = marks.get(j);
            if (j > 0) {
                if (m.spot() > 0 && prev.spot() > 0) {
                    double r = Math.log(m.spot() / prev.spot());
                    rv += r * r;
                    idealPnl += idealUnits * (m.spot() - prev.spot());
                }
                prev = m;
            }
            boolean last = j == marks.size() - 1;
            // rebalance (not on the last mark: everything is closed there)
            if (!last && hedge != Hedge.NONE && (lastRebalance == null || !m.ts().isBefore(lastRebalance.plusMinutes(rebalanceMin)))) {
                double d = delta(m, legs, expiry);
                if (!Double.isNaN(d)) {
                    lastRebalance = m.ts();
                    if (hedge == Hedge.IDEAL) {
                        idealUnits = -d * lot;
                    } else if (m.fut() != null && m.fut().ok()) {
                        int target = (int) Math.round(-d);   // whole lots: one futures lot = one option lot of delta 1
                        int change = target - futLots;
                        if (change != 0) {
                            double px = change > 0 ? m.fut().ask() : m.fut().bid();
                            futCash -= change * px * lot;
                            futCharges += k.future(change > 0, px, Math.abs(change) * lot);
                            futLots = target;
                            trades++;
                            maxLots = Math.max(maxLots, Math.abs(futLots));
                        }
                    }
                }
            }
            // executable mark: close everything now
            if (j > 0 && has(m, legs)) {
                double v = -entryCharges;
                for (int i = 0; i < legs.size(); i++) {
                    Leg l = legs.get(i);
                    double px = touch(m.legs().get(key(l.strike(), l.type())), l, false);
                    v += -l.sign() * (entry[i] - px) * lot - k.option(l.sign() < 0, px, lot);
                }
                if (hedge == Hedge.IDEAL) v += idealPnl;
                boolean marked = true;
                if (hedge == Hedge.FUTLOT) {
                    if (futLots == 0) v += futCash - futCharges;
                    else if (m.fut() != null && m.fut().ok()) {
                        double px = futLots > 0 ? m.fut().bid() : m.fut().ask();
                        v += futCash + futLots * px * lot - futCharges - k.future(futLots < 0, px, Math.abs(futLots) * lot);
                    } else marked = false;   // open futures and no quote this minute: skip the mark
                }
                if (!last && marked) worst = Math.min(worst, v);
            }
        }
        double debit = 0, exitCharges = 0, midOut = 0;
        for (Leg l : legs) {
            Q q = out.legs().get(key(l.strike(), l.type()));
            double px = touch(q, l, false);
            debit += -l.sign() * px;
            midOut += -l.sign() * q.mid();
            exitCharges += k.option(l.sign() < 0, px, lot);
        }
        double hedgePnl = 0;
        if (hedge == Hedge.IDEAL) hedgePnl = idealPnl;
        if (hedge == Hedge.FUTLOT) {
            if (futLots != 0) {
                double px = futLots > 0 ? out.fut().bid() : out.fut().ask();
                futCash += futLots * px * lot;
                futCharges += k.future(futLots < 0, px, Math.abs(futLots) * lot);
                trades++;
            }
            hedgePnl = futCash - futCharges;
        }
        double charges = entryCharges + exitCharges;
        double pnl = (credit - debit) * lot - charges + hedgePnl;
        worst = Math.min(worst, pnl);
        return new Result(null, credit, debit, charges, hedgePnl, trades, maxLots, pnl, (midIn - midOut) * lot, worst, rv);
    }
}
