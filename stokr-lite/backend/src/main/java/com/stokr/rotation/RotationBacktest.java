package com.stokr.rotation;

import com.stokr.core.model.Bar;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Replays the month-end windows on NIFTYBEES daily closes and compares each with the liquid ETF. */
public final class RotationBacktest {

    private RotationBacktest() {
    }

    public static Map<String, Object> run(List<Bar> etf, double capital, double liquidYieldPct, LocalDate from, LocalDate to) {
        return run(etf, capital, liquidYieldPct, from, to, 0, List.of(), 0, false);
    }

    /**
     * Replays month-end rotation with optional 200-DMA / India VIX regime gating and capital compounding.
     */
    public static Map<String, Object> run(List<Bar> etf, double capital, double liquidYieldPct, LocalDate from, LocalDate to,
                                          int smaPeriod, List<Bar> vixBars, double maxVix, boolean compound) {
        List<LocalDate> days = new ArrayList<>();
        Map<LocalDate, Double> close = new LinkedHashMap<>();
        TreeMap<LocalDate, Double> etfHistory = new TreeMap<>();
        for (Bar b : etf) {
            LocalDate d = b.time().toLocalDate();
            if (!d.isAfter(to)) etfHistory.put(d, b.close());
            if (d.isBefore(from) || d.isAfter(to)) continue;
            days.add(d);
            close.put(d, b.close());
        }
        TreeMap<LocalDate, Double> vixHistory = new TreeMap<>();
        if (vixBars != null) {
            for (Bar b : vixBars) {
                LocalDate d = b.time().toLocalDate();
                if (!d.isAfter(to)) vixHistory.put(d, b.close());
            }
        }
        List<Map<String, Object>> windows = new ArrayList<>();
        Map<Integer, double[]> byYear = new TreeMap<>();
        double total = 0, worst = 0, equity = capital;
        int wins = 0, skippedRegime = 0;
        for (RotationWindows.Window w : RotationWindows.of(days)) {
            Double a = close.get(w.buy()), b = close.get(w.sell());
            if (a == null || b == null) continue;
            if (!regimeAllows(w.buy(), a, etfHistory, smaPeriod, vixHistory, maxVix)) {
                skippedRegime++;
                continue;
            }
            double tradeCapital = compound ? Math.max(capital * 0.5, equity) : capital;
            double qty = Math.floor(tradeCapital / a);
            double net = (b - a) * qty - EtfCosts.buy(qty * a) - EtfCosts.sell(qty * b);
            int heldDays = (int) days.stream().filter(d -> d.isAfter(w.buy()) && !d.isAfter(w.sell())).count();
            double liquid = tradeCapital * liquidYieldPct / 100 / 252 * heldDays; // what the money would have earned in the liquid ETF
            total += net;
            if (compound) equity += net;
            worst = Math.min(worst, net);
            if (net > liquid) wins++;
            double[] y = byYear.computeIfAbsent(w.sell().getYear(), k -> new double[3]);
            y[0] += net;
            y[1] += liquid;
            y[2]++;
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("buy", w.buy().toString());
            row.put("sell", w.sell().toString());
            row.put("buyPrice", a);
            row.put("sellPrice", b);
            row.put("net", Math.round(net));
            row.put("liquidAlternative", Math.round(liquid));
            windows.add(row);
        }
        List<Map<String, Object>> yearly = new ArrayList<>();
        byYear.forEach((y, v) -> yearly.add(Map.of("year", y, "windows", (int) v[2], "net", Math.round(v[0]),
                "liquidAlternative", Math.round(v[1]), "extraOverLiquid", Math.round(v[0] - v[1]))));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("from", days.isEmpty() ? null : days.get(0).toString());
        m.put("to", days.isEmpty() ? null : days.get(days.size() - 1).toString());
        m.put("capital", capital);
        m.put("windows", windows.size());
        m.put("skippedRegime", skippedRegime);
        m.put("smaPeriod", smaPeriod);
        m.put("maxVix", maxVix);
        m.put("compound", compound);
        m.put("beatLiquid", wins);
        m.put("totalNet", Math.round(total));
        m.put("worstWindow", Math.round(worst));
        double years = days.size() / 248.0;
        // whole-year return: the windows' net plus the liquid ETF on the money while it is not in a window
        double liquidOutside = capital * liquidYieldPct / 100 * years
                - yearly.stream().mapToDouble(y -> ((Number) y.get("liquidAlternative")).doubleValue()).sum();
        m.put("yearlyReturnPct", years < 0.5 ? null : Math.round((total + liquidOutside) / capital / years * 1000) / 10.0);
        m.put("liquidYieldPct", liquidYieldPct);
        m.put("yearly", yearly);
        m.put("windowsList", windows);
        return m;
    }

    static boolean regimeAllows(LocalDate buyDay, double buyClose, TreeMap<LocalDate, Double> etfHistory,
                                int smaPeriod, TreeMap<LocalDate, Double> vixHistory, double maxVix) {
        if (smaPeriod > 0) {
            var upTo = etfHistory.headMap(buyDay, true);
            if (upTo.size() >= smaPeriod) {
                double sum = 0;
                int skip = upTo.size() - smaPeriod;
                int idx = 0;
                for (double c : upTo.values()) {
                    if (idx++ >= skip) sum += c;
                }
                if (buyClose < sum / smaPeriod) return false;
            }
        }
        if (maxVix > 0 && !vixHistory.isEmpty()) {
            var e = vixHistory.floorEntry(buyDay);
            if (e != null && !e.getKey().isBefore(buyDay.minusDays(7)) && e.getValue() > maxVix) {
                return false;
            }
        }
        return true;
    }
}
