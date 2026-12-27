package com.stokr.etfmom;

import com.stokr.rotation.EtfCosts;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * One PAPER ETF portfolio (stored as JSON in paper_books). Same rules as {@link EtfMomentumLab}: target weights from
 * closes up to the previous trading day, rebalanced at the close on the first trading day of each month (and on the
 * first day of the book), fills at the close +/- 0.1%, delivery charges, trades under Rs 2,000 skipped, cash at 6.5%,
 * estimated capital-gains tax paid from cash at each year end.
 */
public class EtfPaperBook {

    public String name;
    public LocalDate startedOn, lastDay;
    public double cash = EtfMomentumLab.CAPITAL, taxPaid, charges;
    public double startNifty;
    public List<Lot> lots = new ArrayList<>();
    public List<Trade> trades = new ArrayList<>();
    public List<Point> equity = new ArrayList<>();
    /** Realised gains of the running year: eqST, eqLT, otherST, otherLT. */
    public double[] gains = new double[4];
    public Map<String, Double> lastPrices = new LinkedHashMap<>();
    public List<String> target = new ArrayList<>();

    public static class Lot {
        public String symbol;
        public LocalDate day;
        public double qty, cost;

        public Lot() {
        }

        Lot(String symbol, LocalDate day, double qty, double cost) {
            this.symbol = symbol;
            this.day = day;
            this.qty = qty;
            this.cost = cost;
        }
    }

    public record Trade(LocalDate day, String symbol, String side, double qty, double price, double value, double charges, double gain) {
    }

    /** Daily mark: value, tax that selling everything would add, NIFTYBEES close for the buy-and-hold comparison. */
    public record Point(LocalDate day, double value, double taxIfSold, double nifty) {
    }

    /** Processes trading day i of the data (closes up to i are known). Returns true when it rebalanced. */
    public boolean step(EtfMomentumLab.Data data, EtfMomentumLab.Params p, int i) {
        LocalDate d = data.dates().get(i);
        if (lastDay != null && !d.isAfter(lastDay)) return false;
        List<String> syms = data.symbols();
        boolean first = startedOn == null;
        if (first) {
            startedOn = d;
            startNifty = data.px()[0][i];
        } else {
            cash += cash * EtfMomentumLab.CASH_YIELD * ChronoUnit.DAYS.between(lastDay, d) / 365.0;
            if (d.getYear() != lastDay.getYear()) {
                double tax = EtfMomentumLab.tax(gains);
                if (tax > 0) {
                    cash -= tax;
                    taxPaid += tax;
                    trades.add(new Trade(d, "TAX", "PAID", 0, 0, r2(tax), 0, 0));
                }
                gains = new double[4];
            }
        }
        boolean rebalance = first || d.getMonthValue() != lastDay.getMonthValue();
        if (rebalance) {
            double[] w = EtfMomentumLab.weights(data, i - 1, p);
            if (w == null) rebalance = false;
            else {
                double eq = cash;
                for (int j = 0; j < syms.size(); j++) eq += qty(syms.get(j)) * data.px()[j][i];
                for (int j = 0; j < syms.size(); j++) {
                    double px = data.px()[j][i], have = qty(syms.get(j)) * px, diff = w[j] * eq - have;
                    if (diff < -EtfMomentumLab.MIN_TRADE) {
                        double q = w[j] == 0 ? qty(syms.get(j)) : Math.min(qty(syms.get(j)), Math.ceil(-diff / px));
                        double sellPx = px * (1 - EtfMomentumLab.SLIP), value = q * sellPx, c = EtfCosts.sell(value);
                        double gain = realise(syms.get(j), q, sellPx, d, data.equity()[j]);
                        cash += value - c;
                        charges += c;
                        trades.add(new Trade(d, syms.get(j), "SELL", q, r2(sellPx), r2(value), r2(c), r2(gain)));
                    }
                }
                for (int j = 0; j < syms.size(); j++) {
                    double px = data.px()[j][i], have = qty(syms.get(j)) * px, diff = w[j] * eq - have;
                    if (diff > EtfMomentumLab.MIN_TRADE) {
                        double buyPx = px * (1 + EtfMomentumLab.SLIP);
                        double q = Math.floor(Math.min(diff, cash) / (buyPx * 1.0002));
                        if (q <= 0) continue;
                        double value = q * buyPx, c = EtfCosts.buy(value);
                        cash -= value + c;
                        charges += c;
                        lots.add(new Lot(syms.get(j), d, q, buyPx + c / q));
                        trades.add(new Trade(d, syms.get(j), "BUY", q, r2(buyPx), r2(value), r2(c), 0));
                    }
                }
                target = new ArrayList<>();
                for (int j = 0; j < syms.size(); j++) if (w[j] > 0) target.add(syms.get(j) + " " + Math.round(w[j] * 100) + "%");
                if (target.isEmpty()) target.add("CASH 100%");
            }
        }
        double eq = cash;
        double[] un = new double[4];
        for (int j = 0; j < syms.size(); j++) {
            double px = data.px()[j][i];
            lastPrices.put(syms.get(j), px);
            for (Lot l : lots) if (l.symbol.equals(syms.get(j))) {
                eq += l.qty * px;
                boolean lt = ChronoUnit.DAYS.between(l.day, d) >= 365;
                un[(data.equity()[j] ? 0 : 2) + (lt ? 1 : 0)] += l.qty * (px * (1 - EtfMomentumLab.SLIP) - l.cost);
            }
        }
        double[] both = gains.clone();
        for (int x = 0; x < 4; x++) both[x] += un[x];
        equity.add(new Point(d, r2(eq), r2(EtfMomentumLab.tax(both)), data.px()[0][i]));
        lastDay = d;
        return rebalance;
    }

    public double qty(String symbol) {
        double q = 0;
        for (Lot l : lots) if (l.symbol.equals(symbol)) q += l.qty;
        return q;
    }

    private double realise(String symbol, double q, double px, LocalDate d, boolean equityEtf) {
        double total = 0;
        for (var it = lots.iterator(); it.hasNext() && q > 1e-9; ) {
            Lot l = it.next();
            if (!l.symbol.equals(symbol)) continue;
            double take = Math.min(q, l.qty), g = take * (px - l.cost);
            boolean lt = ChronoUnit.DAYS.between(l.day, d) >= 365;
            gains[(equityEtf ? 0 : 2) + (lt ? 1 : 0)] += g;
            total += g;
            l.qty -= take;
            q -= take;
            if (l.qty <= 1e-9) it.remove();
        }
        return total;
    }

    static double r2(double x) {
        return Math.round(x * 100) / 100.0;
    }
}
