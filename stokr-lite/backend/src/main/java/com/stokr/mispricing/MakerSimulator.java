package com.stokr.mispricing;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Paper test of "be the maker on one leg": for boxes on adjacent strikes, rest a virtual limit order on the leg with
 * the widest spread at the price that would lock {@code targetNet} rupees per lot if the other three legs were taken
 * at today's prices. It counts as filled when a later snapshot's opposite side reaches the limit; then the other three
 * legs are taken at that snapshot's prices, so the result includes what the market did in between (adverse selection
 * and legging). Orders not filled within {@code ttl} are dropped.
 */
public class MakerSimulator {

    record Order(String key, LocalDateTime placedAt, double k1, double k2, String side, int legIndex, boolean legBuy,
                 double limit, double expectedNet, java.time.LocalDate expiry) {
    }

    private final Map<String, Order> orders = new LinkedHashMap<>();
    private final double targetNet;
    private final Duration ttl;
    private final int maxOrders;
    int placed, filled, expired;

    public MakerSimulator(double targetNet, Duration ttl, int maxOrders) {
        this.targetNet = targetNet;
        this.ttl = ttl;
        this.maxOrders = maxOrders;
    }

    public int open() {
        return orders.size();
    }

    public void reset() {
        orders.clear();
        placed = filled = expired = 0;
    }

    /** Checks fills of resting orders against this snapshot, then places new ones. Returns the fills. */
    public List<Detection> step(Chain c, Chain.Expiry e, OptionCosts k, double rate) {
        List<Detection> fills = new ArrayList<>();
        double df = Math.exp(-rate * e.years());
        for (Iterator<Order> it = orders.values().iterator(); it.hasNext(); ) {
            Order o = it.next();
            if (!o.expiry().equals(e.date())) continue;
            if (Duration.between(o.placedAt(), c.at()).compareTo(ttl) > 0) {
                it.remove();
                expired++;
                continue;
            }
            Chain.Strike a = e.strikes().get(o.k1()), b = e.strikes().get(o.k2());
            if (a == null || b == null) continue;
            Chain.Leg[] legs = legs(a, b, o.side());
            Chain.Leg m = legs[o.legIndex()];
            boolean hit = o.legBuy() ? m.ask() > 0 && m.ask() <= o.limit() : m.bid() > 0 && m.bid() >= o.limit();
            if (!hit) continue;
            it.remove();
            filled++;
            boolean allOk = true;
            for (Chain.Leg l : legs) allOk &= l.ok();
            if (!allOk) continue;
            double[] r = value(a, b, o.side(), o.legIndex(), o.limit(), df, c.lot(), k);
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("expiry", e.date().toString());
            d.put("k1", o.k1());
            d.put("k2", o.k2());
            d.put("makerLeg", legs[o.legIndex()].symbol());
            d.put("limit", o.limit());
            d.put("expectedNet", Detectors.round(o.expectedNet()));
            d.put("waitSeconds", Duration.between(o.placedAt(), c.at()).toSeconds());
            fills.add(new Detection(Detection.MAKER_BOX, o.key() + " " + o.placedAt(), o.side().toLowerCase() + " box " + (int) o.k1() + "/" + (int) o.k2()
                    + " maker " + legs[o.legIndex()].symbol(), Detectors.round(r[0]), Detectors.round(r[1]), 1, d));
        }
        // new orders on adjacent pairs
        List<Chain.Strike> s = new ArrayList<>(e.strikes().values());
        for (int i = 0; i + 1 < s.size() && orders.size() < maxOrders; i++) {
            Chain.Strike a = s.get(i), b = s.get(i + 1);
            for (String side : new String[]{"BUY", "SELL"}) {
                String key = side + " " + e.date() + " " + (int) a.strike() + "/" + (int) b.strike();
                if (orders.containsKey(key)) continue;
                Chain.Leg[] legs = legs(a, b, side);
                boolean allOk = true;
                for (Chain.Leg l : legs) allOk &= l.ok();
                if (!allOk) continue;
                int mi = 0;
                for (int j = 1; j < 4; j++) if (legs[j].ask() - legs[j].bid() > legs[mi].ask() - legs[mi].bid()) mi = j;
                boolean legBuy = isBuy(side, mi);
                Chain.Leg m = legs[mi];
                double taker = legBuy ? m.ask() : m.bid();
                double[] atTaker = value(a, b, side, mi, taker, df, c.lot(), k);
                double need = (targetNet - atTaker[1]) / c.lot(); // points the maker leg must improve
                double spread = m.ask() - m.bid();
                if (need <= 0 || need > spread) continue; // already a taker edge, or would have to cross the spread
                double limit = legBuy ? Math.floor((taker - need) / 0.05) * 0.05 : Math.ceil((taker + need) / 0.05) * 0.05;
                double exp = value(a, b, side, mi, limit, df, c.lot(), k)[1];
                orders.put(key, new Order(key, c.at(), a.strike(), b.strike(), side, mi, legBuy, Detectors.round(limit), exp, e.date()));
                placed++;
            }
        }
        return fills;
    }

    /** Legs in order: K1 call, K2 call, K2 put, K1 put. */
    static Chain.Leg[] legs(Chain.Strike a, Chain.Strike b, String side) {
        return new Chain.Leg[]{a.call(), b.call(), b.put(), a.put()};
    }

    /** Buy box buys legs 0 and 2 and sells 1 and 3; a sell box the reverse. */
    static boolean isBuy(String side, int leg) {
        boolean buyLeg = leg == 0 || leg == 2;
        return "BUY".equals(side) == buyLeg;
    }

    /** {edge points, net rupees per lot} with leg {@code mi} at {@code px} and the others at executable prices. */
    static double[] value(Chain.Strike a, Chain.Strike b, String side, int mi, double px, double df, int lot, OptionCosts k) {
        Chain.Leg[] legs = legs(a, b, side);
        double w = b.strike() - a.strike();
        double cash = 0, charges = 0; // cash: + received, - paid
        for (int j = 0; j < 4; j++) {
            boolean buy = isBuy(side, j);
            double p = j == mi ? px : (buy ? legs[j].ask() : legs[j].bid());
            cash += buy ? -p : p;
            charges += k.option(buy, p, lot);
        }
        double edge = "BUY".equals(side) ? w * df + cash : cash - w * df;
        if ("BUY".equals(side)) charges += k.exercise(w, lot);
        return new double[]{edge, edge * lot - charges};
    }
}
