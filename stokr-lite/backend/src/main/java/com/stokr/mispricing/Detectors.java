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

    // ------------------------------------------------------------------ boxes

    /** Boxes on every strike pair up to {@code maxWidth} apart, both directions; only those with a positive net. */
    public static List<Detection> boxes(Chain c, Chain.Expiry e, OptionCosts k, double rate, double maxWidth) {
        List<Detection> out = new ArrayList<>();
        List<Chain.Strike> s = new ArrayList<>(e.strikes().values());
        double df = Math.exp(-rate * e.years());
        for (int i = 0; i < s.size(); i++) {
            for (int j = i + 1; j < s.size(); j++) {
                Chain.Strike a = s.get(i), b = s.get(j);
                double w = b.strike() - a.strike();
                if (w > maxWidth) break;
                if (!a.call().ok() || !a.put().ok() || !b.call().ok() || !b.put().ok()) continue;
                Box buy = buyBox(a, b, df, c.lot(), k), sell = sellBox(a, b, df, c.lot(), k);
                for (Box x : List.of(buy, sell)) {
                    if (x.net <= 0 || x.lots < 1) continue;
                    Map<String, Object> d = new LinkedHashMap<>();
                    d.put("expiry", e.date().toString());
                    d.put("k1", a.strike());
                    d.put("k2", b.strike());
                    d.put("price", round(x.price));
                    d.put("fair", round(w * df));
                    d.put("charges", round(x.charges));
                    d.put("legs", x.legs);
                    out.add(new Detection(Detection.BOX, "BOX " + x.side + " " + e.date() + " " + (int) a.strike() + "/" + (int) b.strike(),
                            x.side + " box " + (int) a.strike() + "/" + (int) b.strike() + " " + e.date(), round(x.edge), round(x.net), x.lots, d));
                }
            }
        }
        return out;
    }

    record Box(String side, double price, double edge, double charges, double net, int lots, List<String> legs) {
    }

    /** Buy box: buy K1 call, sell K2 call, buy K2 put, sell K1 put; pays K2-K1 at expiry. */
    static Box buyBox(Chain.Strike a, Chain.Strike b, double df, int lot, OptionCosts k) {
        double w = b.strike() - a.strike();
        double cost = a.call().ask() - b.call().bid() + b.put().ask() - a.put().bid();
        double charges = k.option(true, a.call().ask(), lot) + k.option(false, b.call().bid(), lot)
                + k.option(true, b.put().ask(), lot) + k.option(false, a.put().bid(), lot) + k.exercise(w, lot);
        double edge = w * df - cost;
        long q = Math.min(Math.min(a.call().askQty(), b.call().bidQty()), Math.min(b.put().askQty(), a.put().bidQty()));
        return new Box("BUY", cost, edge, charges, edge * lot - charges, (int) (q / lot),
                List.of("buy " + a.call().symbol() + " @" + a.call().ask(), "sell " + b.call().symbol() + " @" + b.call().bid(),
                        "buy " + b.put().symbol() + " @" + b.put().ask(), "sell " + a.put().symbol() + " @" + a.put().bid()));
    }

    /** Sell box: the reverse; receives the price now, owes K2-K1 at expiry. */
    static Box sellBox(Chain.Strike a, Chain.Strike b, double df, int lot, OptionCosts k) {
        double w = b.strike() - a.strike();
        double got = a.call().bid() - b.call().ask() + b.put().bid() - a.put().ask();
        double charges = k.option(false, a.call().bid(), lot) + k.option(true, b.call().ask(), lot)
                + k.option(false, b.put().bid(), lot) + k.option(true, a.put().ask(), lot);
        double edge = got - w * df;
        long q = Math.min(Math.min(a.call().bidQty(), b.call().askQty()), Math.min(b.put().bidQty(), a.put().askQty()));
        return new Box("SELL", got, edge, charges, edge * lot - charges, (int) (q / lot),
                List.of("sell " + a.call().symbol() + " @" + a.call().bid(), "buy " + b.call().symbol() + " @" + b.call().ask(),
                        "sell " + b.put().symbol() + " @" + b.put().bid(), "buy " + a.put().symbol() + " @" + a.put().ask()));
    }

    // ------------------------------------------------------------------ conversions / reversals

    /** Option-built future vs the real future, for options expiring with the future. */
    public static List<Detection> conversions(Chain c, Chain.Expiry e, OptionCosts k, double rate) {
        List<Detection> out = new ArrayList<>();
        Chain.Leg f = c.future();
        if (f == null || !f.ok() || !e.date().equals(c.futureExpiry())) return out;
        double growth = Math.exp(rate * e.years()), df = 1 / growth;
        int lot = c.lot();
        for (Chain.Strike s : e.strikes().values()) {
            if (!s.call().ok() || !s.put().ok()) continue;
            double K = s.strike();
            // conversion: sell future, buy call, sell put
            double conv = ((f.bid() - K) - (s.call().ask() - s.put().bid()) * growth) * df;
            double convCh = k.future(false, f.bid(), lot) + k.option(true, s.call().ask(), lot) + k.option(false, s.put().bid(), lot)
                    + k.exercise(f.bid() - K, lot);
            long convQ = Math.min(f.bidQty(), Math.min(s.call().askQty(), s.put().bidQty()));
            // reversal: buy future, sell call, buy put
            double rev = ((s.call().bid() - s.put().ask()) * growth - (f.ask() - K)) * df;
            double revCh = k.future(true, f.ask(), lot) + k.option(false, s.call().bid(), lot) + k.option(true, s.put().ask(), lot)
                    + k.exercise(K - f.ask(), lot);
            long revQ = Math.min(f.askQty(), Math.min(s.call().bidQty(), s.put().askQty()));
            add(out, "CONVERSION", K, e, conv, convCh, convQ, lot, f, s, "sell fut @" + f.bid() + ", buy CE @" + s.call().ask() + ", sell PE @" + s.put().bid());
            add(out, "REVERSAL", K, e, rev, revCh, revQ, lot, f, s, "buy fut @" + f.ask() + ", sell CE @" + s.call().bid() + ", buy PE @" + s.put().ask());
        }
        return out;
    }

    private static void add(List<Detection> out, String side, double K, Chain.Expiry e, double edge, double charges, long qty, int lot,
                            Chain.Leg f, Chain.Strike s, String legs) {
        double net = edge * lot - charges;
        if (net <= 0 || qty < lot) return;
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("expiry", e.date().toString());
        d.put("strike", K);
        d.put("charges", round(charges));
        d.put("legs", legs);
        out.add(new Detection(Detection.CONVERSION, side + " " + e.date() + " " + (int) K, side.toLowerCase() + " " + (int) K + " " + e.date(),
                round(edge), round(net), (int) (qty / lot), d));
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

    public static List<Detection> settlementGaps(Chain c, Chain.Expiry e, Settlement st, OptionCosts k) {
        List<Detection> out = new ArrayList<>();
        int lot = c.lot();
        for (Chain.Strike s : e.strikes().values()) {
            for (OptionType t : OptionType.values()) {
                Chain.Leg l = t == OptionType.CE ? s.call() : s.put();
                if (!l.ok()) continue;
                double fair = expectedPayoff(st.expected(), st.sd(), s.strike(), t);
                double live = BlackScholes.intrinsic(c.spot(), s.strike(), t);
                double buyEdge = fair - l.ask(), sellEdge = l.bid() - fair;
                double buyNet = buyEdge * lot - k.option(true, l.ask(), lot) - k.exercise(fair, lot);
                double sellNet = sellEdge * lot - k.option(false, l.bid(), lot);
                if (buyNet > 0 && l.askQty() >= lot) out.add(settle("BUY", s, t, e, l.ask(), fair, live, st, buyEdge, buyNet, l.askQty() / lot, l));
                if (sellNet > 0 && l.bidQty() >= lot) out.add(settle("SELL", s, t, e, l.bid(), fair, live, st, sellEdge, sellNet, l.bidQty() / lot, l));
            }
        }
        return out;
    }

    private static Detection settle(String side, Chain.Strike s, OptionType t, Chain.Expiry e, double px, double fair, double live,
                                    Settlement st, double edge, double net, long lots, Chain.Leg l) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("symbol", l.symbol());
        d.put("price", px);
        d.put("fair", round(fair));
        d.put("intrinsicAtLiveIndex", round(live));
        d.put("expectedSettlement", round(st.expected()));
        d.put("settlementSd", round(st.sd()));
        d.put("runningAverage", round(st.average()));
        d.put("fractionDone", round(st.fractionDone()));
        d.put("edgeInSd", st.sd() > 0 ? round(edge / st.sd()) : null);
        return new Detection(Detection.SETTLEMENT, "SETTLE " + side + " " + l.symbol(), side.toLowerCase() + " " + (int) s.strike() + t,
                round(edge), round(net), (int) lots, d);
    }

    // ------------------------------------------------------------------ IV smile outliers

    /**
     * Fits a quadratic smile (implied vol vs log-moneyness) to out-of-the-money mids, then flags strikes whose bid is
     * richer than the curve, or whose ask is cheaper, by at least {@code minVolPts}. Relative value, not risk-free.
     */
    public static List<Detection> ivOutliers(Chain c, Chain.Expiry e, double rate, double minVolPts, OptionCosts k) {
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
            if (!Double.isNaN(ivBid) && (ivBid - fv) * 100 >= minVolPts && l.bidQty() >= lot) {
                double edge = l.bid() - model;
                out.add(iv("RICH", s, ty, e, l, fv, ivBid, edge, edge * lot - k.option(false, l.bid(), lot), l.bidQty() / lot));
            }
            if (!Double.isNaN(ivAsk) && (fv - ivAsk) * 100 >= minVolPts && l.askQty() >= lot) {
                double edge = model - l.ask();
                out.add(iv("CHEAP", s, ty, e, l, fv, ivAsk, edge, edge * lot - k.option(true, l.ask(), lot), l.askQty() / lot));
            }
        }
        return out;
    }

    private static Detection iv(String side, Chain.Strike s, OptionType ty, Chain.Expiry e, Chain.Leg l, double fitVol, double quoteVol,
                                double edge, double net, long lots) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("symbol", l.symbol());
        d.put("expiry", e.date().toString());
        d.put("fitVolPct", round(fitVol * 100));
        d.put("quoteVolPct", round(quoteVol * 100));
        d.put("bid", l.bid());
        d.put("ask", l.ask());
        return new Detection(Detection.IV_OUTLIER, "IV " + side + " " + l.symbol(), side.toLowerCase() + " " + (int) s.strike() + ty + " " + e.date(),
                round(edge), round(net), (int) lots, d);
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
