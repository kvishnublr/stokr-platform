package com.stokr.etfmom;

import com.stokr.rotation.EtfCosts;

import java.time.LocalDate;
import java.time.YearMonth;
import java.time.temporal.ChronoUnit;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Monthly cross-asset ETF momentum, replayed on daily closes. Everything here (universe, signal, variants, costs, tax
 * estimate, pass rule) was fixed before the first run.
 *
 * <p>At each month's last close every ETF gets a score = average of its 3-, 6- and 12-month returns (63/126/252 trading
 * days). The portfolio is rebalanced to the target at the next trading day's close:
 * <ul>
 *   <li>DUAL_TOP2 (main): the 2 best scores, 50% each; a slot whose score is not above cash's (6.5% a year over the same
 *       horizons) stays in cash.</li>
 *   <li>DUAL_TOP1, DUAL_TOP3: the same with 1 or 3 slots.</li>
 *   <li>TOP2_TREND: the 2 best scores, each only while its price is above its 210-day average.</li>
 *   <li>EQUAL_WEIGHT (control): all ETFs equally, rebalanced monthly. NIFTY_HOLD (benchmark): NIFTYBEES bought once.</li>
 * </ul>
 * Fills at the close +/- 0.1%, delivery charges from {@link EtfCosts}, trades under Rs 2,000 skipped; cash earns 6.5%.
 *
 * <p>Tax estimate (today's rules applied to every year; losses are not carried forward): equity ETFs 20% on short-term
 * and 12.5% on long-term gains above Rs 1.25 lakh a year; gold and international ETFs 30% (slab) short-term and 12.5%
 * long-term; long-term = held 12 months or more, first-in first-out. Tax is paid from the portfolio at each year end; the
 * after-tax figures also subtract the tax that selling everything would cost at the start and end of each period.
 */
public final class EtfMomentumLab {

    private EtfMomentumLab() {
    }

    public static final double CAPITAL = 500_000, CASH_YIELD = 0.065, SLIP = 0.001, MIN_TRADE = 2000;
    public static final int[] LOOKBACK = {63, 126, 252};
    public static final int SMA = 210;

    public record Params(String name, int top, String filter, boolean equalAll, boolean holdFirst) {
    }

    /** Daily closes aligned on common dates (missing values carried forward), plus which ETFs are equity for tax. */
    public record Data(List<LocalDate> dates, List<String> symbols, double[][] px, boolean[] equity) {
    }

    public static final class Result {
        public final Params p;
        public final double[] equity, taxPaid, liqTax;
        public final List<Map<String, Object>> rebalances = new ArrayList<>();
        public int trades;
        public double charges, turnover;
        public final double[] heldMonths;   // months each ETF was held; last = all cash
        public int months;

        Result(Params p, int n, int k) {
            this.p = p;
            equity = new double[n];
            taxPaid = new double[n];
            liqTax = new double[n];
            heldMonths = new double[k + 1];
        }
    }

    static final class Lot {
        final LocalDate d;
        double qty;
        final double cost;

        Lot(LocalDate d, double qty, double cost) {
            this.d = d;
            this.qty = qty;
            this.cost = cost;
        }
    }

    public static Result run(Data data, Params p, int start) {
        int n = data.dates().size(), k = data.symbols().size();
        Result r = new Result(p, n, k);
        double cash = CAPITAL, taxCum = 0;
        List<Deque<Lot>> lots = new ArrayList<>();
        for (int j = 0; j < k; j++) lots.add(new ArrayDeque<>());
        double[] gains = new double[4];   // eqST, eqLT, otherST, otherLT for the running year
        for (int i = start; i < n; i++) {
            LocalDate d = data.dates().get(i);
            if (i > start) cash += cash * CASH_YIELD * ChronoUnit.DAYS.between(data.dates().get(i - 1), d) / 365.0;
            // year end: tax on the year's realised gains
            if (i > start && d.getYear() != data.dates().get(i - 1).getYear()) {
                double tax = tax(gains);
                cash -= tax;
                taxCum += tax;
                Arrays.fill(gains, 0);
            }
            boolean first = i == start;
            boolean newMonth = i > start && d.getMonthValue() != data.dates().get(i - 1).getMonthValue();
            if ((first && p.holdFirst()) || (newMonth && !p.holdFirst())) {
                double[] w = weights(data, i - 1, p);
                if (w != null) {
                    double eq = cash;
                    for (int j = 0; j < k; j++) eq += qty(lots.get(j)) * data.px()[j][i];
                    Map<String, Object> reb = new LinkedHashMap<>();
                    reb.put("date", d.toString());
                    // sells first
                    for (int j = 0; j < k; j++) {
                        double px = data.px()[j][i], have = qty(lots.get(j)) * px, diff = w[j] * eq - have;
                        if (diff < -MIN_TRADE) {
                            double q = Math.min(qty(lots.get(j)), Math.ceil(-diff / px));
                            if (w[j] == 0) q = qty(lots.get(j));
                            double sellPx = px * (1 - SLIP), value = q * sellPx, c = EtfCosts.sell(value);
                            realise(lots.get(j), q, sellPx, d, data.equity()[j], gains);
                            cash += value - c;
                            r.charges += c + q * px * SLIP;
                            r.turnover += value;
                            r.trades++;
                        }
                    }
                    for (int j = 0; j < k; j++) {
                        double px = data.px()[j][i], have = qty(lots.get(j)) * px, diff = w[j] * eq - have;
                        if (diff > MIN_TRADE) {
                            double buyPx = px * (1 + SLIP);
                            double q = Math.floor(Math.min(diff, cash) / (buyPx * (1 + 0.0002)));
                            if (q <= 0) continue;
                            double value = q * buyPx, c = EtfCosts.buy(value);
                            cash -= value + c;
                            lots.get(j).add(new Lot(d, q, buyPx + c / q));
                            r.charges += c + q * px * SLIP;
                            r.turnover += value;
                            r.trades++;
                        }
                    }
                    List<String> held = new ArrayList<>();
                    for (int j = 0; j < k; j++) if (w[j] > 0) held.add(data.symbols().get(j) + " " + Math.round(w[j] * 100) + "%");
                    reb.put("hold", held.isEmpty() ? List.of("CASH 100%") : held);
                    r.rebalances.add(reb);
                }
            }
            if (newMonth || first) {
                r.months++;
                boolean any = false;
                for (int j = 0; j < k; j++) if (qty(lots.get(j)) > 0) {
                    r.heldMonths[j]++;
                    any = true;
                }
                if (!any) r.heldMonths[k]++;
            }
            double eq = cash, liq = 0;
            double[] un = new double[4];
            for (int j = 0; j < k; j++) {
                double px = data.px()[j][i];
                for (Lot l : lots.get(j)) {
                    eq += l.qty * px;
                    boolean lt = ChronoUnit.DAYS.between(l.d, d) >= 365;
                    un[(data.equity()[j] ? 0 : 2) + (lt ? 1 : 0)] += l.qty * (px * (1 - SLIP) - l.cost);
                }
            }
            double[] both = gains.clone();
            for (int x = 0; x < 4; x++) both[x] += un[x];
            liq = Math.max(0, tax(both) - tax(gains));
            r.equity[i] = eq;
            r.taxPaid[i] = taxCum;
            r.liqTax[i] = liq + tax(gains);   // this year's tax still due plus what selling everything would add
        }
        return r;
    }

    static double tax(double[] g) {
        return 0.20 * Math.max(0, g[0]) + 0.125 * Math.max(0, g[1] - 125_000) + 0.30 * Math.max(0, g[2]) + 0.125 * Math.max(0, g[3]);
    }

    static double qty(Deque<Lot> lots) {
        double q = 0;
        for (Lot l : lots) q += l.qty;
        return q;
    }

    static void realise(Deque<Lot> lots, double q, double px, LocalDate d, boolean equity, double[] gains) {
        while (q > 1e-9 && !lots.isEmpty()) {
            Lot l = lots.peekFirst();
            double take = Math.min(q, l.qty);
            boolean lt = ChronoUnit.DAYS.between(l.d, d) >= 365;
            gains[(equity ? 0 : 2) + (lt ? 1 : 0)] += take * (px - l.cost);
            l.qty -= take;
            q -= take;
            if (l.qty <= 1e-9) lots.pollFirst();
        }
    }

    /** Target weights from closes up to index s (inclusive); null when there is not enough history. */
    static double[] weights(Data data, int s, Params p) {
        int k = data.symbols().size();
        double[] w = new double[k];
        if (p.holdFirst()) {
            w[0] = 1;
            return w;
        }
        if (p.equalAll()) {
            Arrays.fill(w, 1.0 / k);
            return w;
        }
        if (s < LOOKBACK[2] || s < SMA) return null;
        double[] score = new double[k];
        double cashScore = 0;
        for (int lb : LOOKBACK) cashScore += Math.pow(1 + CASH_YIELD, lb / 252.0) - 1;
        cashScore /= LOOKBACK.length;
        Integer[] order = new Integer[k];
        for (int j = 0; j < k; j++) {
            order[j] = j;
            double sc = 0;
            for (int lb : LOOKBACK) sc += data.px()[j][s] / data.px()[j][s - lb] - 1;
            score[j] = sc / LOOKBACK.length;
        }
        Arrays.sort(order, (a, b) -> Double.compare(score[b], score[a]));
        for (int t = 0; t < p.top(); t++) {
            int j = order[t];
            boolean ok = switch (p.filter()) {
                case "ABS" -> score[j] > cashScore;
                case "SMA" -> {
                    double m = 0;
                    for (int x = s - SMA + 1; x <= s; x++) m += data.px()[j][x];
                    yield data.px()[j][s] > m / SMA;
                }
                default -> true;
            };
            if (ok) w[j] = 1.0 / p.top();
        }
        return w;
    }

    // ------------------------------------------------------------------ data helpers

    /** Divides earlier prices when a one-day drop matches a standard unit split (1:2 ... 1:100) within 15%. */
    public static List<String> adjustSplits(String sym, TreeMap<LocalDate, Double> s) {
        List<String> notes = new ArrayList<>();
        List<LocalDate> ds = new ArrayList<>(s.keySet());
        for (int i = 1; i < ds.size(); i++) {
            double a = s.get(ds.get(i - 1)), b = s.get(ds.get(i)), ratio = a / b;
            long f = 0;
            for (long c : new long[]{2, 3, 4, 5, 10, 20, 25, 50, 100}) if (Math.abs(ratio / c - 1) < 0.15) f = c;
            if (f > 0) {
                for (int j = 0; j < i; j++) s.put(ds.get(j), s.get(ds.get(j)) / f);
                notes.add(sym + " split 1:" + f + " on " + ds.get(i));
            }
        }
        return notes;
    }

    /** Aligns series on the first symbol's dates from the first day every symbol has a price. */
    public static Data align(List<String> symbols, Map<String, TreeMap<LocalDate, Double>> series, boolean[] equity) {
        LocalDate from = null;
        for (String s : symbols) {
            LocalDate f = series.get(s).firstKey();
            if (from == null || f.isAfter(from)) from = f;
        }
        List<LocalDate> dates = new ArrayList<>(series.get(symbols.get(0)).tailMap(from, true).keySet());
        double[][] px = new double[symbols.size()][dates.size()];
        for (int j = 0; j < symbols.size(); j++) {
            TreeMap<LocalDate, Double> s = series.get(symbols.get(j));
            for (int i = 0; i < dates.size(); i++) {
                Map.Entry<LocalDate, Double> e = s.floorEntry(dates.get(i));
                px[j][i] = e == null ? s.firstEntry().getValue() : e.getValue();
            }
        }
        return new Data(dates, symbols, px, equity);
    }

    // ------------------------------------------------------------------ summaries

    public static Map<String, Object> period(Data data, Result r, LocalDate from, LocalDate to) {
        int a = -1, b = -1;
        for (int i = 0; i < data.dates().size(); i++) {
            LocalDate d = data.dates().get(i);
            if (r.equity[i] <= 0) continue;
            if (!d.isBefore(from) && d.isBefore(to)) {
                if (a < 0) a = i;
                b = i;
            }
        }
        Map<String, Object> m = new LinkedHashMap<>();
        if (a < 0 || b <= a) return m;
        double years = ChronoUnit.DAYS.between(data.dates().get(a), data.dates().get(b)) / 365.25;
        double preA = r.equity[a] + r.taxPaid[a], preB = r.equity[b] + r.taxPaid[b];
        double postA = r.equity[a] - r.liqTax[a], postB = r.equity[b] - r.liqTax[b];
        m.put("from", data.dates().get(a).toString());
        m.put("to", data.dates().get(b).toString());
        m.put("cagrBeforeTaxPct", r2(100 * (Math.pow(preB / preA, 1 / years) - 1)));
        m.put("cagrAfterTaxPct", r2(100 * (Math.pow(postB / postA, 1 / years) - 1)));
        double peak = 0, dd = 0;
        for (int i = a; i <= b; i++) {
            peak = Math.max(peak, r.equity[i]);
            dd = Math.max(dd, 1 - r.equity[i] / peak);
        }
        m.put("maxDrawdownPct", r2(100 * dd));
        Map<YearMonth, double[]> mon = new TreeMap<>();
        Map<Integer, double[]> yr = new TreeMap<>();
        for (int i = a; i <= b; i++) {
            final int ii = i;
            LocalDate d = data.dates().get(i);
            double prev = i > a ? r.equity[i - 1] : r.equity[a];
            mon.computeIfAbsent(YearMonth.from(d), z -> new double[]{prev, 0})[1] = r.equity[ii];
            yr.computeIfAbsent(d.getYear(), z -> new double[]{prev, 0})[1] = r.equity[ii];
        }
        double worstM = 0;
        int up = 0;
        for (double[] v : mon.values()) {
            double c = v[1] / v[0] - 1;
            worstM = Math.min(worstM, c);
            if (c > 0) up++;
        }
        m.put("worstMonthPct", r2(100 * worstM));
        m.put("positiveMonthsPct", r2(100.0 * up / mon.size()));
        Map<String, Object> yearly = new LinkedHashMap<>();
        yr.forEach((y, v) -> yearly.put(String.valueOf(y), r2(100 * (v[1] / v[0] - 1))));
        m.put("yearReturnsPct", yearly);
        m.put("taxPaid", r2(r.taxPaid[b] - r.taxPaid[a]));
        m.put("endValueAfterSellingAll", r2(postB));
        double cal = dd > 0 ? (Math.pow(postB / postA, 1 / years) - 1) / dd : 0;
        m.put("calmar", r2(cal));
        return m;
    }

    static double r2(double x) {
        return Math.round(x * 100) / 100.0;
    }
}
