package com.stokr.mispricing;

import com.stokr.core.market.BlackScholes;
import com.stokr.core.model.OptionType;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Pure checks on one chain snapshot. Every edge uses prices that could be hit at that moment (buy at the ask,
 * sell at the bid) and subtracts all charges for one lot; positions are assumed held to expiry (cash-settled).
 * The money that a box or conversion ties up is valued at the liquid-fund rate, so an "edge" means
 * "better than leaving the money in the liquid ETF".
 */
public final class Detectors {

    private Detectors() {
    }

    // ------------------------------------------------------------------ tickets

    /** Builds a sized ticket; null when no edge before charges or no size at the quoted prices. */
    static Detection ticket(String detector, String key, String desc, double constant, double fixedPerLot, List<Detection.LegSpec> legs,
                            int lot, int maxLots, Map<String, Object> details, OptionCosts k) {
        double pts = Ticket.points(constant, legs, Detection.LegSpec::price);
        if (pts <= 0) return null;
        int lots = Ticket.lots(legs, lot, maxLots);
        if (lots < 1) return null;
        double perLot = Ticket.net(constant, fixedPerLot, legs, Detection.LegSpec::price, lot, 1, k);
        double total = Ticket.net(constant, fixedPerLot, legs, Detection.LegSpec::price, lot, lots, k);
        return new Detection(detector, key, desc, round(pts), round(perLot), lots, details, legs, constant, fixedPerLot, round(total));
    }

    static Detection.LegSpec buy(Chain.Leg l, boolean future, double w) {
        return new Detection.LegSpec(l.symbol(), true, future, w, l.ask(), l.askQty());
    }

    static Detection.LegSpec sell(Chain.Leg l, boolean future, double w) {
        return new Detection.LegSpec(l.symbol(), false, future, w, l.bid(), l.bidQty());
    }

    // ------------------------------------------------------------------ boxes

    /** Boxes on every strike pair up to {@code maxWidth} apart, both directions, with an edge before charges. */
    public static List<Detection> boxes(Chain c, Chain.Expiry e, OptionCosts k, double rate, double maxWidth, int maxLots) {
        List<Detection> out = new ArrayList<>();
        List<Chain.Strike> s = new ArrayList<>(e.strikes().values());
        double df = Math.exp(-rate * e.years());
        for (int i = 0; i < s.size(); i++) {
            for (int j = i + 1; j < s.size(); j++) {
                Chain.Strike a = s.get(i), b = s.get(j);
                double w = b.strike() - a.strike();
                if (w > maxWidth) break;
                if (!a.call().ok() || !a.put().ok() || !b.call().ok() || !b.put().ok()) continue;
                String pair = (int) a.strike() + "/" + (int) b.strike();
                Map<String, Object> d = new LinkedHashMap<>();
                d.put("expiry", e.date().toString());
                d.put("width", w);
                d.put("fair", round(w * df));
                // buy box: buy K1 call, sell K2 call, buy K2 put, sell K1 put -> receives K2-K1 at expiry
                Detection buyBox = ticket(Detection.BOX, "BOX BUY " + e.date() + " " + pair, "Buy box " + pair, w * df,
                        k.exercise(w, c.lot()), List.of(buy(a.call(), false, 1), sell(b.call(), false, 1), buy(b.put(), false, 1), sell(a.put(), false, 1)),
                        c.lot(), maxLots, d, k);
                // sell box: the reverse -> owes K2-K1 at expiry
                Detection sellBox = ticket(Detection.BOX, "BOX SELL " + e.date() + " " + pair, "Sell box " + pair, -w * df, 0,
                        List.of(sell(a.call(), false, 1), buy(b.call(), false, 1), sell(b.put(), false, 1), buy(a.put(), false, 1)),
                        c.lot(), maxLots, d, k);
                if (buyBox != null) out.add(buyBox);
                if (sellBox != null) out.add(sellBox);
            }
        }
        return out;
    }

    // ------------------------------------------------------------------ conversions / reversals

    /** Option-built future vs the real future, for options expiring with the future. */
    public static List<Detection> conversions(Chain c, Chain.Expiry e, OptionCosts k, double rate, int maxLots) {
        List<Detection> out = new ArrayList<>();
        Chain.Leg f = c.future();
        if (f == null || !f.ok() || !e.date().equals(c.futureExpiry())) return out;
        double df = Math.exp(-rate * e.years());
        for (Chain.Strike s : e.strikes().values()) {
            if (!s.call().ok() || !s.put().ok()) continue;
            double K = s.strike();
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("expiry", e.date().toString());
            d.put("strike", K);
            // conversion: sell future, buy call, sell put; value = df*F - df*K - C + P
            Detection conv = ticket(Detection.CONVERSION, "CONVERSION " + e.date() + " " + (int) K, "Conversion " + (int) K, -K * df,
                    k.exercise(f.bid() - K, c.lot()), List.of(sell(f, true, df), buy(s.call(), false, 1), sell(s.put(), false, 1)), c.lot(), maxLots, d, k);
            // reversal: buy future, sell call, buy put; value = df*K - df*F + C - P
            Detection rev = ticket(Detection.CONVERSION, "REVERSAL " + e.date() + " " + (int) K, "Reversal " + (int) K, K * df,
                    k.exercise(K - f.ask(), c.lot()), List.of(buy(f, true, df), sell(s.call(), false, 1), buy(s.put(), false, 1)), c.lot(), maxLots, d, k);
            if (conv != null) out.add(conv);
            if (rev != null) out.add(rev);
        }
        return out;
    }

    // ------------------------------------------------------------------ expiry-day settlement gap

    /** Where settlement is heading on expiry day after 15:00. */
    public record Settlement(double average, double fractionDone, double expected, double sd) {
    }

    /**
     * Settlement = time-average of the index over 15:00-15:30 (NSE weights by trades; a time-average is a close proxy).
     * With fraction {@code f} done at running average {@code avg}, and the rest assumed to start at {@code spot} and
     * wander at {@code volPerMin} (fraction per minute): mean f*avg + (1-f)*spot, sd (1-f)*spot*vol*sqrt(minutesLeft/3).
     */
    public static Settlement settlement(double avg, double f, double spot, double volPerMin) {
        f = Math.max(0, Math.min(1, f));
        double minutesLeft = 30 * (1 - f);
        double sd = (1 - f) * spot * volPerMin * Math.sqrt(minutesLeft / 3);
        return new Settlement(avg, f, f * avg + (1 - f) * spot, sd);
    }

    /** Expected payoff of an option at a normally distributed settlement. */
    public static double expectedPayoff(double mean, double sd, double strike, OptionType type) {
        double diff = type == OptionType.CE ? mean - strike : strike - mean;
        if (sd < 1e-9) return Math.max(0, diff);
        double d = diff / sd;
        return diff * cdf(d) + sd * pdf(d);
    }

    public static List<Detection> settlementGaps(Chain c, Chain.Expiry e, Settlement st, OptionCosts k, int maxLots) {
        List<Detection> out = new ArrayList<>();
        for (Chain.Strike s : e.strikes().values()) {
            for (OptionType t : OptionType.values()) {
                Chain.Leg l = t == OptionType.CE ? s.call() : s.put();
                if (!l.ok()) continue;
                double fair = expectedPayoff(st.expected(), st.sd(), s.strike(), t);
                Map<String, Object> d = new LinkedHashMap<>();
                d.put("fair", round(fair));
                d.put("intrinsicAtLiveIndex", round(BlackScholes.intrinsic(c.spot(), s.strike(), t)));
                d.put("expectedSettlement", round(st.expected()));
                d.put("settlementSd", round(st.sd()));
                String name = (int) s.strike() + " " + t;
                Detection b = ticket(Detection.SETTLEMENT, "SETTLE BUY " + l.symbol(), "Buy " + name + " (settles ~" + round(fair) + ")", fair,
                        k.exercise(fair, c.lot()), List.of(buy(l, false, 1)), c.lot(), maxLots, d, k);
                Detection sl = ticket(Detection.SETTLEMENT, "SETTLE SELL " + l.symbol(), "Sell " + name + " (settles ~" + round(fair) + ")", -fair,
                        0, List.of(sell(l, false, 1)), c.lot(), maxLots, d, k);
                if (b != null) out.add(b);
                if (sl != null) out.add(sl);
            }
        }
        return out;
    }

    // ------------------------------------------------------------------ expiry-day band lock

    /**
     * On the expiry day: buy a call at Kc below the index and a put at Kp above it. If NIFTY settles anywhere between them,
     * together they pay exactly Kp - Kc (call S - Kc plus put Kp - S), so buying both for less than that, after charges and
     * the exercise STT on the gap, locks the difference without selling anything (no margin) and without an exit order.
     * Outside the band the pair pays more (below Kc the put alone pays Kp - S), so the floor Kp - Kc holds for ANY call
     * strike below the put strike, wherever the index is: no distance from the index is needed ({@code minDistance} <= 0).
     * A positive {@code minDistance} still restricts to strikes that far either side. Only the best pair per expiry is
     * returned: overlapping pairs share the same books, and executing several would count the same depth twice.
     */
    public static List<Detection> bandLocks(Chain c, Chain.Expiry e, double spot, double minDistance, OptionCosts k, int maxLots) {
        List<Detection> out = new ArrayList<>();
        List<Chain.Strike> s = new ArrayList<>(e.strikes().values());
        boolean anywhere = minDistance <= 0;
        for (Chain.Strike lo : s) {
            if (!lo.call().ok() || (!anywhere && lo.strike() > spot - minDistance)) continue;
            for (Chain.Strike hi : s) {
                if (hi.strike() <= lo.strike() || !hi.put().ok() || (!anywhere && hi.strike() < spot + minDistance)) continue;
                double width = hi.strike() - lo.strike();
                Map<String, Object> d = new LinkedHashMap<>();
                d.put("expiry", e.date().toString());
                d.put("width", width);
                d.put("band", (int) lo.strike() + "-" + (int) hi.strike());
                d.put("distanceBelow", round(spot - lo.strike()));
                d.put("distanceAbove", round(hi.strike() - spot));
                String pair = (int) lo.strike() + "/" + (int) hi.strike();
                Detection t = ticket(Detection.BAND, "BAND " + e.date() + " " + pair, "Band " + pair, width, k.exercise(width, c.lot()),
                        List.of(buy(lo.call(), false, 1), buy(hi.put(), false, 1)), c.lot(), maxLots, d, k);
                if (t != null) out.add(t);
            }
        }
        return out.stream().max(java.util.Comparator.comparingDouble(Detection::netTotal)).map(List::of).orElse(List.of());
    }

    // ------------------------------------------------------------------ IV smile outliers

    /**
     * Fits a quadratic smile (implied vol vs log-moneyness) to out-of-the-money mids, then flags strikes whose bid is
     * richer than the curve, or whose ask is cheaper, by at least {@code minVolPts}. Relative value, not risk-free.
     */
    public static List<Detection> ivOutliers(Chain c, Chain.Expiry e, double rate, double minVolPts, OptionCosts k, int maxLots) {
        List<Detection> out = new ArrayList<>();
        double t = e.years();
        if (t < 1.0 / 365) return out;
        Double fwd = forward(e, rate, c.spot());
        if (fwd == null) return out;
        double df = Math.exp(-rate * t), s0 = fwd * df; // Black-76 through Black-Scholes on a discounted forward
        List<double[]> pts = new ArrayList<>(); // x, iv, strike, type(1=CE)
        for (Chain.Strike s : e.strikes().values()) {
            OptionType ty = s.strike() >= fwd ? OptionType.CE : OptionType.PE;
            Chain.Leg l = ty == OptionType.CE ? s.call() : s.put();
            if (!l.ok() || l.mid() < 1) continue;
            double iv = BlackScholes.impliedVol(l.mid(), s0, s.strike(), t, rate, ty);
            if (Double.isNaN(iv) || iv < 0.02 || iv > 2) continue;
            pts.add(new double[]{Math.log(s.strike() / fwd), iv, s.strike(), ty == OptionType.CE ? 1 : 0});
        }
        if (pts.size() < 6) return out;
        double[] fit = quadFit(pts, null);
        if (fit == null) return out;
        // refit without the worst points so one bad quote does not bend the curve
        double[] res = pts.stream().mapToDouble(p -> Math.abs(p[1] - poly(fit, p[0]))).toArray();
        double med = java.util.Arrays.stream(res).sorted().toArray()[res.length / 2];
        boolean[] keep = new boolean[pts.size()];
        for (int i = 0; i < keep.length; i++) keep[i] = res[i] <= Math.max(3 * med, 0.005);
        double[] fit2 = quadFit(pts, keep);
        double[] f = fit2 != null ? fit2 : fit;
        int lot = c.lot();
        for (double[] p : pts) {
            OptionType ty = p[3] == 1 ? OptionType.CE : OptionType.PE;
            Chain.Strike s = e.strikes().get(p[2]);
            Chain.Leg l = ty == OptionType.CE ? s.call() : s.put();
            double fv = poly(f, p[0]);
            double model = BlackScholes.price(s0, p[2], t, rate, fv, ty);
            double ivBid = BlackScholes.impliedVol(l.bid(), s0, p[2], t, rate, ty);
            double ivAsk = BlackScholes.impliedVol(l.ask(), s0, p[2], t, rate, ty);
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("expiry", e.date().toString());
            d.put("fitVolPct", round(fv * 100));
            d.put("bidVolPct", Double.isNaN(ivBid) ? null : round(ivBid * 100));
            d.put("askVolPct", Double.isNaN(ivAsk) ? null : round(ivAsk * 100));
            String name = (int) p[2] + " " + ty + " " + e.date();
            if (!Double.isNaN(ivBid) && (ivBid - fv) * 100 >= minVolPts) {
                Detection x = ticket(Detection.IV_OUTLIER, "IV RICH " + l.symbol(), "Rich " + name, -model, 0, List.of(sell(l, false, 1)), lot, maxLots, d, k);
                if (x != null) out.add(x);
            }
            if (!Double.isNaN(ivAsk) && (fv - ivAsk) * 100 >= minVolPts) {
                Detection x = ticket(Detection.IV_OUTLIER, "IV CHEAP " + l.symbol(), "Cheap " + name, model, 0, List.of(buy(l, false, 1)), lot, maxLots, d, k);
                if (x != null) out.add(x);
            }
        }
        return out;
    }

    /** Forward from put-call parity at the strike nearest the spot. */
    static Double forward(Chain.Expiry e, double rate, double spot) {
        var near = e.strikes().floorEntry(spot);
        var up = e.strikes().ceilingEntry(spot);
        Chain.Strike s = near == null ? (up == null ? null : up.getValue())
                : up == null ? near.getValue()
                : (spot - near.getKey() <= up.getKey() - spot ? near.getValue() : up.getValue());
        if (s == null || !s.call().ok() || !s.put().ok()) return null;
        return s.strike() + (s.call().mid() - s.put().mid()) * Math.exp(rate * e.years());
    }

    /** Least-squares a + b x + c x^2 over the points (keep[i] false skips a point); null if singular. */
    static double[] quadFit(List<double[]> pts, boolean[] keep) {
        double[][] m = new double[3][4];
        int n = 0;
        for (int i = 0; i < pts.size(); i++) {
            if (keep != null && !keep[i]) continue;
            double x = pts.get(i)[0], y = pts.get(i)[1];
            double[] v = {1, x, x * x};
            for (int r = 0; r < 3; r++) {
                for (int q = 0; q < 3; q++) m[r][q] += v[r] * v[q];
                m[r][3] += v[r] * y;
            }
            n++;
        }
        if (n < 4) return null;
        for (int col = 0; col < 3; col++) { // Gauss-Jordan
            int piv = col;
            for (int r = col + 1; r < 3; r++) if (Math.abs(m[r][col]) > Math.abs(m[piv][col])) piv = r;
            if (Math.abs(m[piv][col]) < 1e-14) return null;
            double[] tmp = m[col];
            m[col] = m[piv];
            m[piv] = tmp;
            for (int r = 0; r < 3; r++) {
                if (r == col) continue;
                double fct = m[r][col] / m[col][col];
                for (int q = col; q < 4; q++) m[r][q] -= fct * m[col][q];
            }
        }
        return new double[]{m[0][3] / m[0][0], m[1][3] / m[1][1], m[2][3] / m[2][2]};
    }

    static double poly(double[] f, double x) {
        return f[0] + f[1] * x + f[2] * x * x;
    }

    static double cdf(double x) {
        double t = 1 / (1 + 0.2316419 * Math.abs(x));
        double p = t * (0.319381530 + t * (-0.356563782 + t * (1.781477937 + t * (-1.821255978 + t * 1.330274429))));
        double tail = pdf(x) * p;
        return x >= 0 ? 1 - tail : tail;
    }

    static double pdf(double x) {
        return Math.exp(-x * x / 2) / Math.sqrt(2 * Math.PI);
    }

    static double round(double v) {
        return Math.round(v * 100) / 100.0;
    }
}
