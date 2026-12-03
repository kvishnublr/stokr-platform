package com.stokr.swing;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Runs one trading day of the Triple Screen book after the close: fills yesterday's buy-stops on
 * today's bar, takes stops (at the open on a gap, else at the stop), trails stops, pays the liquid
 * yield on idle cash and places tomorrow's orders. The backtest and the paper runner both call this.
 */
public final class SwingEngine {

    private final SwingParams p;

    public SwingEngine(SwingParams p) {
        this.p = p;
    }

    /** @param allowNewOrders false while the kill switch is on (open positions are still managed) */
    public void step(SwingBook book, LocalDate day, Map<String, StockSeries> data, boolean allowNewOrders) {
        double slip = p.slippagePct() / 100;
        double equityAtOpen = book.equity();

        // 1. fill yesterday's orders, best-ranked first
        List<StockSeries.Order> orders = new ArrayList<>(book.orders);
        orders.sort(Comparator.comparingDouble(StockSeries.Order::rank).reversed());
        book.orders = new ArrayList<>();
        Set<String> held = new HashSet<>();
        for (SwingBook.Position pos : book.positions) held.add(pos.symbol);
        for (StockSeries.Order o : orders) {
            StockSeries s = data.get(o.symbol());
            Integer i = s == null ? null : s.indexOf(day);
            if (i == null || held.contains(o.symbol()) || book.positions.size() >= p.maxPositions()) continue;
            if (s.high[i] < o.entry()) continue; // never triggered
            double fill = Math.max(s.open[i], o.entry()) * (1 + slip);
            double risk = fill - o.stop();
            if (risk <= 0 || risk / fill * 100 > p.maxRiskPct()) continue; // gapped too far above the setup
            double qty = Math.floor(equityAtOpen * p.riskPct() / 100 / risk);
            qty = Math.min(qty, Math.floor(equityAtOpen * p.maxPositionPct() / 100 / fill));
            double charges = DeliveryCosts.buy(qty * fill);
            while (qty > 0 && qty * fill + charges > book.cash) {
                qty--;
                charges = DeliveryCosts.buy(qty * fill);
            }
            if (qty < 1) continue;
            book.cash -= qty * fill + charges;
            SwingBook.Position pos = new SwingBook.Position();
            pos.symbol = o.symbol();
            pos.entryDate = day;
            pos.entry = fill;
            pos.qty = qty;
            pos.stop = o.stop();
            pos.initialStop = o.stop();
            pos.highestClose = s.close[i];
            pos.buyCharges = charges;
            pos.lastClose = s.close[i];
            book.positions.add(pos);
            held.add(o.symbol());
        }

        // 2. stops, then trail
        for (Iterator<SwingBook.Position> it = book.positions.iterator(); it.hasNext(); ) {
            SwingBook.Position pos = it.next();
            StockSeries s = data.get(pos.symbol);
            Integer i = s == null ? null : s.indexOf(day);
            if (i == null) continue; // no bar today (suspended / missing): hold
            String reason = null;
            double exit = 0;
            if (s.open[i] <= pos.stop && !pos.entryDate.equals(day)) {
                exit = s.open[i] * (1 - slip);
                reason = "GAP_BELOW_STOP";
            } else if (s.low[i] <= pos.stop) {
                exit = pos.stop * (1 - slip);
                reason = pos.stop > pos.initialStop ? "TRAILING_STOP" : "STOP";
            }
            if (reason != null) {
                close(book, pos, day, exit, reason);
                it.remove();
                continue;
            }
            pos.lastClose = s.close[i];
            pos.highestClose = Math.max(pos.highestClose, s.close[i]);
            pos.stop = Math.max(pos.stop, pos.highestClose - p.trailAtr() * s.atr[i]);
        }

        // 3. idle cash earns the liquid-ETF yield
        if (book.lastDay != null && day.isAfter(book.lastDay)) book.cash *= 1 + p.liquidYieldPct() / 100 / 252;

        // 4. tomorrow's orders
        if (allowNewOrders) {
            for (StockSeries s : data.values()) {
                if (held.contains(s.symbol)) continue;
                Integer i = s.indexOf(day);
                if (i == null) continue;
                StockSeries.Order o = s.signal(i, p);
                if (o != null) book.orders.add(o);
            }
        }
        book.lastDay = day;
        book.equity.add(new SwingBook.EquityPoint(day, round(book.equity()), round(book.cash), book.positions.size()));
    }

    /** Sells everything at the last close (end of a backtest). */
    public void liquidate(SwingBook book, LocalDate day) {
        for (SwingBook.Position pos : new ArrayList<>(book.positions)) close(book, pos, day, pos.lastClose, "END_OF_TEST");
        book.positions.clear();
    }

    private void close(SwingBook book, SwingBook.Position pos, LocalDate day, double exit, String reason) {
        double sellCharges = DeliveryCosts.sell(pos.qty * exit);
        book.cash += pos.qty * exit - sellCharges;
        double charges = pos.buyCharges + sellCharges;
        double net = (exit - pos.entry) * pos.qty - charges;
        double riskRs = (pos.entry - pos.initialStop) * pos.qty;
        book.closed.add(new SwingBook.Trade(pos.symbol, pos.entryDate, round(pos.entry), day, round(exit), pos.qty,
                round(pos.initialStop), reason, round(charges), round(net), riskRs > 0 ? Math.round(net / riskRs * 100) / 100.0 : 0,
                (int) ChronoUnit.DAYS.between(pos.entryDate, day)));
    }

    static double round(double v) {
        return Math.round(v * 100) / 100.0;
    }
}
