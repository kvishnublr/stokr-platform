package com.stokr.research;

import java.time.LocalDate;
import java.util.*;

/**
 * Post-drop stock experiment, pure replay (no I/O). PAPER ONLY: nothing here places or suggests orders.
 * <p>
 * Hypothesis carried forward from the 2016-2026 backtest (edge lab E4), with every rule fixed on 17 Dec 2026, before any
 * forward data existed; the forward data is used ONLY to validate, never to tune:
 * <ul>
 *   <li>Eligible: stocks with F&O contracts on the signal day (the list as it stood that day).</li>
 *   <li>Signal on day d: ln(close/prev close) minus the same for NIFTYBEES &lt;= -5% (raw move within +-25%).
 *       Volume ratio = volume / mean of the 20 previous days. MID (2-4x) is the hypothesis; QUIET (&lt;2x) and LOUD (&gt;=4x)
 *       are controls tracked in the shadow book.</li>
 *   <li>Entry: open of the next trading day + {@link #SLIP} slippage. Size: floor(Rs {@link #POSITION} / price) shares.
 *       Portfolio: at most {@link #MAX_OPEN} MID positions at once, most negative excess move first; the rest go to the
 *       shadow book so the result is not shaped by which signals happened to get a slot.</li>
 *   <li>Exit: close of the third trading day counting the entry day (entry d+1 open, exit d+3 close) - {@link #SLIP}.
 *       Catastrophe stop: a close at or below {@link #STOP} x entry exits at the next open.</li>
 *   <li>Charges, Zerodha delivery: STT 0.1% each side, stamp 0.015% on buy, exchange 0.00297% and SEBI Rs 10/crore each
 *       side, GST 18% on exchange + SEBI, DP Rs 15.93 on the sale. No brokerage on delivery.</li>
 * </ul>
 */
public final class PostDropMath {

    public static final double DROP = -0.05, MAX_RAW = 0.25, SLIP = 0.0005, POSITION = 40_000, STOP = 0.85;
    public static final int MAX_OPEN = 4, VOL_DAYS = 20, HOLD_DAYS = 3;

    private PostDropMath() {
    }

    public record Bar(LocalDate day, double open, double high, double low, double close, long volume) {
    }

    public record Row(LocalDate signalDay, String symbol, String variant, boolean inPortfolio, double excessRet, double volRatio,
                      String status, LocalDate entryDay, double entryPrice, int qty, LocalDate exitDay, double exitPrice,
                      String exitReason, double gross, double charges, double net, double maxAdverse, double marketRet) {
    }

    public static double charges(double buyValue, double sellValue) {
        double stt = 0.001 * (buyValue + sellValue);
        double stamp = 0.00015 * buyValue;
        double exch = 0.0000297 * (buyValue + sellValue), sebi = 0.000001 * (buyValue + sellValue);
        double gst = 0.18 * (exch + sebi);
        double dp = sellValue > 0 ? 15.93 : 0;
        return stt + stamp + exch + sebi + gst + dp;
    }

    public static String variant(double volRatio) {
        return volRatio < 2 ? "QUIET" : volRatio < 4 ? "MID" : "LOUD";
    }

    /**
     * Replays every signal day from {@code start}. {@code bars}: symbol -> bars by day (ascending, may predate start for the
     * volume average). {@code universe}: day -> eligible symbols. {@code market}: NIFTYBEES bars. {@code days}: trading
     * days with data, ascending.
     */
    public static List<Row> replay(Map<String, NavigableMap<LocalDate, Bar>> bars, Map<LocalDate, Set<String>> universe,
                                   NavigableMap<LocalDate, Bar> market, List<LocalDate> days, LocalDate start) {
        List<Row> out = new ArrayList<>();
        // open MID positions in the portfolio: symbol -> exit-decided day (last day it occupies a slot)
        Map<String, LocalDate> slots = new HashMap<>();
        for (int di = 0; di < days.size(); di++) {
            LocalDate d = days.get(di);
            if (d.isBefore(start) || !universe.containsKey(d)) continue;
            Bar m = market.get(d), mp = market.lowerEntry(d) == null ? null : market.lowerEntry(d).getValue();
            if (m == null || mp == null || mp.close <= 0) continue;
            double mr = Math.log(m.close / mp.close);
            List<Object[]> sigs = new ArrayList<>();
            for (String s : universe.get(d)) {
                NavigableMap<LocalDate, Bar> b = bars.get(s);
                if (b == null || !b.containsKey(d)) continue;
                Bar today = b.get(d);
                Map.Entry<LocalDate, Bar> pe = b.lowerEntry(d);
                if (pe == null || pe.getValue().close <= 0 || today.close <= 0) continue;
                double r = Math.log(today.close / pe.getValue().close);
                if (Math.abs(r) > MAX_RAW) continue;
                double ex = r - mr;
                if (ex > DROP) continue;
                List<Bar> prior = new ArrayList<>(b.headMap(d, false).descendingMap().values());
                if (prior.size() < VOL_DAYS) continue;
                double avg = prior.subList(0, VOL_DAYS).stream().mapToLong(Bar::volume).average().orElse(0);
                if (avg <= 0) continue;
                sigs.add(new Object[]{s, ex, today.volume / avg});
            }
            sigs.sort(Comparator.comparingDouble(o -> (double) o[1]));
            // free the slots of positions whose last day is before the entry day of these signals
            LocalDate entryDay = di + 1 < days.size() ? days.get(di + 1) : null;
            if (entryDay != null) slots.values().removeIf(last -> last.isBefore(entryDay));
            for (Object[] sg : sigs) {
                String s = (String) sg[0];
                double ex = (double) sg[1], vr = (double) sg[2];
                String v = variant(vr);
                boolean port = "MID".equals(v) && slots.size() < MAX_OPEN && !slots.containsKey(s);
                Row row = trade(bars.get(s), market, days, di, s, v, port, ex, vr);
                if (port && row.status().equals("CLOSED")) slots.put(s, row.exitDay());
                else if (port && (row.status().equals("OPEN") || row.status().equals("PENDING"))) slots.put(s, LocalDate.MAX);
                out.add(row);
            }
        }
        return out;
    }

    static Row trade(NavigableMap<LocalDate, Bar> b, NavigableMap<LocalDate, Bar> market, List<LocalDate> days, int di,
                     String s, String v, boolean port, double ex, double vr) {
        LocalDate d = days.get(di);
        if (di + 1 >= days.size()) return new Row(d, s, v, port, ex, vr, "PENDING", null, 0, 0, null, 0, null, 0, 0, 0, 0, 0);
        LocalDate ed = days.get(di + 1);
        Bar eb = b.get(ed);
        if (eb == null || eb.open <= 0)
            return new Row(d, s, v, port, ex, vr, "NO_DATA", ed, 0, 0, null, 0, "no entry bar", 0, 0, 0, 0, 0);
        double entry = eb.open * (1 + SLIP);
        int qty = (int) Math.floor(POSITION / entry);
        if (qty <= 0) return new Row(d, s, v, port, ex, vr, "NO_DATA", ed, entry, 0, null, 0, "price above position size", 0, 0, 0, 0, 0);
        double worst = 0;
        int last = di + HOLD_DAYS;
        for (int k = di + 1; k <= Math.min(last, days.size() - 1); k++) {
            LocalDate day = days.get(k);
            Bar x = b.get(day);
            if (x == null) continue;
            worst = Math.min(worst, (Math.min(x.low, x.close) - entry) * qty);
            if (k == last) {
                double exit = x.close * (1 - SLIP);
                return closed(d, s, v, port, ex, vr, ed, entry, qty, day, exit, "TIME", worst, market);
            }
            if (x.close <= STOP * entry) {
                if (k + 1 >= days.size())
                    return new Row(d, s, v, port, ex, vr, "OPEN", ed, entry, qty, null, 0, "STOP_PENDING", 0, 0, 0, worst, 0);
                LocalDate nd = days.get(k + 1);
                Bar nb = b.get(nd);
                if (nb == null) continue;
                worst = Math.min(worst, (nb.open - entry) * qty);
                return closed(d, s, v, port, ex, vr, ed, entry, qty, nd, nb.open * (1 - SLIP), "STOP", worst, market);
            }
        }
        if (last < days.size() && b.get(days.get(last)) == null)
            return new Row(d, s, v, port, ex, vr, "NO_DATA", ed, entry, qty, null, 0, "no exit bar", 0, 0, 0, worst, 0);
        return new Row(d, s, v, port, ex, vr, "OPEN", ed, entry, qty, null, 0, null, 0, 0, 0, worst, 0);
    }

    private static Row closed(LocalDate d, String s, String v, boolean port, double ex, double vr, LocalDate ed, double entry,
                              int qty, LocalDate xd, double exit, String why, double worst, NavigableMap<LocalDate, Bar> market) {
        double gross = (exit - entry) * qty;
        double ch = charges(entry * qty, exit * qty);
        Bar m0 = market.get(ed), m1 = market.get(xd);
        double mr = m0 != null && m1 != null && m0.open > 0 ? m1.close / m0.open - 1 : Double.NaN;
        return new Row(d, s, v, port, ex, vr, "CLOSED", ed, entry, qty, xd, exit, why, gross, ch, gross - ch, worst, mr);
    }

    // ------------------------------------------------------------------ verdict (fixed 17 Dec 2026)

    public static final int MIN_TRADES = 60;

    /**
     * Pass rules on the PORTFOLIO's closed MID trades: P1 mean net > 0 with t >= 2 over per-day baskets; P2 both halves (by
     * signal date) positive; P3 worst trade >= -Rs 8,000 (20% of a position) and worst drawdown of cumulative net >= -Rs 15,000;
     * P4 MID beats the market over the same holds on average. Fewer than MIN_TRADES closed trades: COLLECTING.
     */
    public static Map<String, Object> verdict(List<Row> rows) {
        List<Row> t = rows.stream().filter(r -> r.inPortfolio() && "CLOSED".equals(r.status())).sorted(Comparator.comparing(Row::signalDay)).toList();
        Map<String, Object> v = new LinkedHashMap<>();
        int n = t.size();
        Map<LocalDate, List<Double>> byDay = new TreeMap<>();
        for (Row r : t) byDay.computeIfAbsent(r.signalDay(), k -> new ArrayList<>()).add(r.net());
        List<Double> baskets = byDay.values().stream().map(l -> l.stream().mapToDouble(x -> x).average().orElse(0)).toList();
        double mean = baskets.stream().mapToDouble(x -> x).average().orElse(0);
        double sd = baskets.size() > 1 ? Math.sqrt(baskets.stream().mapToDouble(x -> (x - mean) * (x - mean)).sum() / (baskets.size() - 1)) : 0;
        double tt = sd > 0 ? mean / sd * Math.sqrt(baskets.size()) : 0;
        double h1 = 0, h2 = 0, cum = 0, peak = 0, dd = 0, worst = 0, beat = 0;
        int nb = 0;
        for (int i = 0; i < n; i++) {
            Row r = t.get(i);
            if (i < n / 2) h1 += r.net();
            else h2 += r.net();
            cum += r.net();
            peak = Math.max(peak, cum);
            dd = Math.min(dd, cum - peak);
            worst = Math.min(worst, r.net());
            if (!Double.isNaN(r.marketRet())) {
                beat += r.net() / (r.entryPrice() * r.qty()) - r.marketRet();
                nb++;
            }
        }
        boolean p1 = mean > 0 && tt >= 2, p2 = h1 > 0 && h2 > 0, p3 = worst >= -8000 && dd >= -15000, p4 = nb > 0 && beat / nb > 0;
        v.put("closedTrades", n);
        v.put("totalNet", cum);
        v.put("meanPerDayBasket", mean);
        v.put("t", tt);
        v.put("firstHalf", h1);
        v.put("secondHalf", h2);
        v.put("worstTrade", worst);
        v.put("maxDrawdown", dd);
        v.put("meanExcessOverMarket", nb > 0 ? beat / nb : 0);
        v.put("P1_mean_t", p1);
        v.put("P2_halves", p2);
        v.put("P3_losses", p3);
        v.put("P4_beats_market", p4);
        v.put("verdict", n < MIN_TRADES ? "COLLECTING (" + n + "/" + MIN_TRADES + " closed portfolio trades)"
                : p1 && p2 && p3 && p4 ? "PASS (still paper only; real money needs your explicit approval)" : "REJECT");
        return v;
    }
}
