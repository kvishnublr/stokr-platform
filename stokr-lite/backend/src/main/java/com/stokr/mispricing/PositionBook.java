package com.stokr.mispricing;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/**
 * Paper positions of locked conversions / reversals, with early unwind.
 *
 * <p>Held to expiry, a reversal pays a fixed cash amount and ties up about Rs 69k of margin per lot for weeks, which is why
 * holding everything earns roughly a liquid-fund return. But the same gap often closes, or flips the other way, long
 * before expiry: then buying back the legs at the live bid/ask books more than holding would, today, and frees the
 * margin for the next opportunity. This class values both choices on every check:
 * <ul>
 *   <li><b>hold</b>: (K - F + C - P) per unit for a reversal (opposite for a conversion), less entry charges and the
 *       exercise STT on the in-the-money option;</li>
 *   <li><b>unwind now</b>: each leg closed at the price that closes it (a long sold at the bid, a short bought at the ask),
 *       less entry charges and exit charges (no exercise STT).</li>
 * </ul>
 * The monitor unwinds when the unwind value beats holding by {@code minGain}, confirmed on fresh quotes and re-priced
 * after the execution delay, like entries.
 */
public final class PositionBook {

    private PositionBook() {
    }

    public record Leg(String symbol, boolean buy, boolean future, double entry) {
    }

    /** Best bid/ask with size for one contract, and when it last updated (epoch ms). */
    public record Quote(double bid, double ask, long bidQty, long askQty, long at) {
        boolean ok() {
            return bid > 0 && ask >= bid;
        }
    }

    public record Position(long id, String detector, String kind, int strike, LocalDate expiry, int lots, int lot,
                           List<Leg> legs, LocalDateTime entryAt, double entryNet, double holdCash, double margin) {
        public String key() {
            return kind + " " + strike + " " + expiry;
        }

        int units() {
            return lots * lot;
        }
    }

    /** Value of closing now: rupees after all entry and exit charges, the exit price per leg, the oldest quote. */
    public record Unwind(double net, List<Double> exitPrices, long oldestQuoteAt, boolean sizeOk) {
    }

    /** Entry charges of a position at its entry prices. */
    public static double entryCharges(Position p, OptionCosts k) {
        double c = 0;
        for (Leg l : p.legs()) c += l.future() ? k.future(l.buy(), l.entry(), p.units()) : k.option(l.buy(), l.entry(), p.units());
        return c;
    }

    /** Cash at expiry if held, after entry charges and the exercise STT. */
    public static double holdCash(String kind, int strike, List<Leg> legs, int lots, int lot, OptionCosts k) {
        Leg fut = null, call = null, put = null;
        for (Leg l : legs) {
            if (l.future()) fut = l;
            else if (l.symbol().endsWith("CE")) call = l;
            else if (l.symbol().endsWith("PE")) put = l;
        }
        if (fut == null || call == null || put == null) return Double.NaN;
        boolean rev = "REVERSAL".equals(kind);
        double pts = rev ? strike - fut.entry() + call.entry() - put.entry() : fut.entry() - strike - call.entry() + put.entry();
        int units = lots * lot;
        double charges = 0;
        for (Leg l : legs) charges += l.future() ? k.future(l.buy(), l.entry(), units) : k.option(l.buy(), l.entry(), units);
        double exercise = k.exercise(rev ? strike - fut.entry() : fut.entry() - strike, lot) * lots;
        return pts * units - charges - exercise;
    }

    /** Closing every leg at the live book; null if a leg has no usable quote. */
    public static Unwind unwind(Position p, Function<String, Quote> quotes, OptionCosts k) {
        double pnl = 0, exitCharges = 0;
        long oldest = Long.MAX_VALUE;
        boolean size = true;
        List<Double> px = new ArrayList<>();
        for (Leg l : p.legs()) {
            Quote q = quotes.apply(l.symbol());
            if (q == null || !q.ok()) return null;
            boolean exitBuy = !l.buy();                       // a long is sold, a short is bought back
            double exit = exitBuy ? q.ask() : q.bid();
            size &= (exitBuy ? q.askQty() : q.bidQty()) >= p.units();
            pnl += (l.buy() ? exit - l.entry() : l.entry() - exit) * p.units();
            exitCharges += l.future() ? k.future(exitBuy, exit, p.units()) : k.option(exitBuy, exit, p.units());
            oldest = Math.min(oldest, q.at());
            px.add(exit);
        }
        return new Unwind(pnl - entryCharges(p, k) - exitCharges, px, oldest, size);
    }

    /** Unwind beats holding to expiry by at least {@code minGain} rupees, with the size on the book. */
    public static boolean worthUnwinding(Position p, Unwind u, double minGain) {
        return u != null && u.sizeOk() && u.net() >= p.holdCash() + minGain;
    }

    /**
     * Capital-velocity unwind: true when the classic unwind holds OR when closing early already captures at least
     * {@code velocityMinShare} of {@code holdCash} and the remaining incremental annual return from holding to expiry
     * is below {@code minIncrementalAnnual} (freeing capital to rotate into higher-yielding setups).
     */
    public static boolean worthUnwinding(Position p, Unwind u, double minGain, LocalDateTime now,
                                         double minIncrementalAnnual, double velocityMinShare, int minDaysLeft) {
        if (worthUnwinding(p, u, minGain)) return true;
        if (u == null || !u.sizeOk() || u.net() <= 0 || p.holdCash() <= 0) return false;
        double daysLeft = daysToExpiry(p, now);
        if (daysLeft < minDaysLeft) return false;
        if (u.net() < p.holdCash() * velocityMinShare) return false;
        double cap = capitalTied(p.margin(), p.strike(), p.lots(), p.lot());
        if (cap <= 0) return false;
        double remAnnual = (p.holdCash() - u.net()) / cap * 365.0 / daysLeft;
        return remAnnual < minIncrementalAnnual;
    }

    /** Close {@code close} now (at its unwind value) to make room for {@code lots} of a new trade. */
    public record Swap(Position close, Unwind unwind, int lots, double newNet, double gain) {
    }

    /**
     * Capital rotation. Margin is the bottleneck: when a valid new trade cannot fit, closing one open position now and
     * taking the new trade can be worth more than holding. For every open position with a live unwind quote, frees its
     * margin, sizes the new trade into what is then free, and values
     * {@code gain = unwind now + new trade - position's value if held}. Returns the best swap whose gain is at least
     * {@code minGain} and whose new trade still clears {@code minNet}, or null.
     *
     * @param newNetPerLot the new trade's net per lot at its fill
     * @param newMarginPerLot margin one lot of the new trade ties up
     */
    public static Swap bestSwap(List<Position> open, java.util.Map<Long, Unwind> unwinds, double newNetPerLot, int newLotsWanted,
                                double newMarginPerLot, double capital, double minNet, double minGain) {
        return bestSwap(open, unwinds, newNetPerLot, newLotsWanted, newMarginPerLot, capital, minNet, minGain, Position::margin);
    }

    /** As above, with {@code capitalOf} giving the capital each open position ties up (margin plus any cash buffer). */
    public static Swap bestSwap(List<Position> open, java.util.Map<Long, Unwind> unwinds, double newNetPerLot, int newLotsWanted,
                                double newMarginPerLot, double capital, double minNet, double minGain,
                                java.util.function.ToDoubleFunction<Position> capitalOf) {
        double used = open.stream().mapToDouble(capitalOf).sum();
        Swap best = null;
        for (Position p : open) {
            Unwind u = unwinds.get(p.id());
            if (u == null || !u.sizeOk()) continue;
            int fit = (int) Math.floor((capital - (used - capitalOf.applyAsDouble(p))) / newMarginPerLot);
            int lots = Math.min(newLotsWanted, Math.max(0, fit));
            if (lots < 1) continue;
            double newNet = newNetPerLot * lots;
            if (newNet < minNet) continue;
            double gain = u.net() + newNet - p.holdCash();
            if (gain >= minGain && (best == null || gain > best.gain())) best = new Swap(p, u, lots, newNet, gain);
        }
        return best;
    }

    /**
     * The open position (not expiring today, with a live unwind at size) whose early close gives up the least locked cash
     * per rupee of margin it frees; null when none can be closed.
     */
    /** Capital a reversal ties up: margin met by pledged liquid ETF (after its haircut) plus cash kept for the futures' daily MTM. */
    public static double capitalTied(double margin, int strike, int lots, int lot) {
        return margin / (1 - ETF_HAIRCUT) + MTM_BUFFER * strike * lots * lot;
    }

    /** Haircut on pledged liquid ETF at Zerodha (cash-equivalent collateral). */
    public static final double ETF_HAIRCUT = 0.10;
    /** Futures MTM is settled in cash daily, the option gain only at expiry: 5% of notional covers a 5% adverse move. */
    public static final double MTM_BUFFER = 0.05;

    public static Position cheapestToCut(List<Position> open, java.util.Map<Long, Unwind> unwinds, LocalDate today) {
        Position best = null;
        double bestCost = Double.POSITIVE_INFINITY;
        for (Position p : open) {
            if (!today.isBefore(p.expiry()) || !(p.margin() > 0)) continue;
            Unwind u = unwinds.get(p.id());
            if (u == null || !u.sizeOk()) continue;
            double cost = (p.holdCash() - u.net()) / p.margin();
            if (cost < bestCost) {
                bestCost = cost;
                best = p;
            }
        }
        return best;
    }

    /** Days the margin would stay blocked if held (to 15:30 on expiry). */
    public static double daysToExpiry(Position p, LocalDateTime now) {
        return Math.max(0, Duration.between(now, p.expiry().atTime(15, 30)).toMinutes() / 1440.0);
    }
}
