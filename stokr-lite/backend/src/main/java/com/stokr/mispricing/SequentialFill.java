package com.stokr.mispricing;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Paper fill of a ticket the way a retail account would really place it: one order per leg, one after another
 * ({@code gapMs} apart), each at that leg's own live price and size at that moment. Options go first (thinner books),
 * the future last (deepest book), so a missing leg is most likely found before the hedge is placed.
 *
 * <p>Each leg can only fill as many lots as the legs before it did and its own book shows. If a later leg fills fewer
 * lots, or none, the extra lots already traded on earlier legs are closed straight away at the live opposite price
 * (a long sold at the bid, a short bought back at the ask), paying charges both ways: that is the legging loss, which a
 * simultaneous paper fill never shows.
 */
public final class SequentialFill {

    /** One leg as filled: price, lots that filled, how many ms after the order was sent. */
    public record LegFill(String symbol, boolean buy, boolean future, Double price, int lots, long afterMs, Double unwindPrice, int unwound) {
    }

    public record Result(String status, int lots, double net, double tradeNet, double leggingLoss, List<LegFill> legs) {
        public Map<String, Object> view() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("status", status);
            m.put("lots", lots);
            m.put("net", Detectors.round(net));
            m.put("tradeNet", Detectors.round(tradeNet));
            m.put("leggingLoss", Detectors.round(leggingLoss));
            m.put("legs", legs);
            return m;
        }
    }

    /** Placing order: options in the ticket's order, then the future. */
    public static List<Detection.LegSpec> order(List<Detection.LegSpec> legs) {
        List<Detection.LegSpec> out = new ArrayList<>();
        for (Detection.LegSpec l : legs) if (!l.future()) out.add(l);
        for (Detection.LegSpec l : legs) if (l.future()) out.add(l);
        return out;
    }

    private final Detection d;
    private final int lot;
    private final List<Detection.LegSpec> order;
    private final List<LegFill> fills = new ArrayList<>();
    private int lotsSoFar;
    private boolean failed;

    public SequentialFill(Detection d, int lot) {
        this.d = d;
        this.lot = lot;
        this.order = order(d.legs());
        this.lotsSoFar = d.lots();
    }

    public String detector() {
        return d.detector();
    }

    public int next() {
        return fills.size();
    }

    public boolean done() {
        return failed || fills.size() == order.size();
    }

    public Detection.LegSpec nextLeg() {
        return order.get(fills.size());
    }

    /** Fills the next leg against its live quote ({@code null} or unusable = no fill). */
    public void fillNext(Chain.Leg q, long afterMs) {
        Detection.LegSpec l = nextLeg();
        if (q == null || !q.ok()) {
            fills.add(new LegFill(l.symbol(), l.buy(), l.future(), null, 0, afterMs, null, 0));
            failed = true;
            return;
        }
        double px = l.buy() ? q.ask() : q.bid();
        long qty = l.buy() ? q.askQty() : q.bidQty();
        int lots = (int) Math.min(lotsSoFar, qty / lot);
        fills.add(new LegFill(l.symbol(), l.buy(), l.future(), px, lots, afterMs, null, 0));
        lotsSoFar = lots;
        if (lots < 1) failed = true;
    }

    /**
     * Final result. {@code closeQuotes} are the live books when the last leg was tried, used to close the extra lots of
     * earlier legs.
     */
    public Result finish(Map<String, Chain.Leg> closeQuotes, OptionCosts k) {
        int finalLots = failed ? 0 : lotsSoFar;
        double legging = 0;
        List<LegFill> out = new ArrayList<>();
        Map<String, Double> px = new LinkedHashMap<>();
        for (LegFill f : fills) {
            int extra = f.price() == null ? 0 : f.lots() - finalLots;
            Double unwindPx = null;
            if (extra > 0) {
                Chain.Leg q = closeQuotes.get(f.symbol());
                // close at the live opposite price; if the book is gone, assume the fill price less a 1% haircut
                double exit = q != null && q.ok() ? (f.buy() ? q.bid() : q.ask()) : f.price() * (f.buy() ? 0.99 : 1.01);
                int units = extra * lot;
                double pnl = (f.buy() ? exit - f.price() : f.price() - exit) * units;
                double charges = f.future() ? k.future(f.buy(), f.price(), units) + k.future(!f.buy(), exit, units)
                        : k.option(f.buy(), f.price(), units) + k.option(!f.buy(), exit, units);
                legging += charges - pnl;
                unwindPx = exit;
            }
            out.add(new LegFill(f.symbol(), f.buy(), f.future(), f.price(), f.lots(), f.afterMs(), unwindPx, Math.max(0, extra)));
            if (f.price() != null) px.put(f.symbol(), f.price());
        }
        double tradeNet = finalLots < 1 ? 0 : Ticket.net(d.constant(), d.fixedPerLot(), d.legs(), l -> px.get(l.symbol()), lot, finalLots, k);
        String status = finalLots < 1 ? (fills.isEmpty() ? "NO_PRICE" : "MISSED") : finalLots < d.lots() ? "PARTIAL" : "FILLED";
        return new Result(status, finalLots, tradeNet - legging, tradeNet, legging, out);
    }
}
