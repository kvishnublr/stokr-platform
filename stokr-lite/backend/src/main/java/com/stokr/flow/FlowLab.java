package com.stokr.flow;

import com.stokr.mispricing.OptionCosts;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Variant test for the order-flow rules. The variants and the pass rule below were fixed before any of them was run.
 * Each variant is replayed once; trades before {@code split} form the design period and trades from {@code split} on
 * the check period. A variant passes only if it is profitable after charges in both periods with enough trades.
 *
 * <ul>
 *   <li>BASE: the live rules (1-minute bars).</li>
 *   <li>V1 5MIN: 5-minute bars, wider stops (0.15%-0.40%, up to Rs 8,000 a lot) so charges are a smaller part of the
 *       risk, targets at least 1.5R, break-even only at +1.5R.</li>
 *   <li>V2 5MIN_NO_BE: V1 with no break-even move.</li>
 *   <li>V3 5MIN_TREND: V1, trading only with the day's trend (opening range broken one way).</li>
 *   <li>V4 5MIN_STRONG: V1, previous-day and OI levels only (no VWAP / opening-range bounces).</li>
 *   <li>V5 ALL: V1 + trend + strong levels + no break-even.</li>
 *   <li>V6 ALL_NO_OI: V5 without the futures open-interest requirement.</li>
 * </ul>
 */
public final class FlowLab {

    private FlowLab() {
    }

    public static final int MIN_DESIGN_TRADES = 10, MIN_CHECK_TRADES = 5;

    public static Map<String, FlowStrategy.Rules> variants(FlowStrategy.Rules base) {
        Map<String, FlowStrategy.Rules> v = new LinkedHashMap<>();
        v.put("BASE", base);
        v.put("V1_5MIN", five(false, false, 1.5, true));
        v.put("V2_5MIN_NO_BE", five(false, false, 99, true));
        v.put("V3_5MIN_TREND", five(true, false, 1.5, true));
        v.put("V4_5MIN_STRONG", five(false, true, 1.5, true));
        v.put("V5_ALL", five(true, true, 99, true));
        v.put("V6_ALL_NO_OI", five(true, true, 99, false));
        return v;
    }

    static FlowStrategy.Rules five(boolean trend, boolean strong, double breakEvenR, boolean requireBias) {
        return new FlowStrategy.Rules(LocalTime.of(9, 45), LocalTime.of(14, 45), LocalTime.of(15, 15), 0.0005, 0.0008,
                0.0015, 0.0040, 8000, 1.3, 12, 0.10, 3, 0.0005, 0.001, requireBias,
                1.5, 3.0, 2.0, breakEvenR, 2, 1, 15, 5, trend, strong);
    }

    public static Map<String, Object> run(List<FlowBacktest.Series> series, LocalDate split, OptionCosts k) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("split", split.toString());
        out.put("passRule", "net > 0 after charges in BOTH periods, with >= " + MIN_DESIGN_TRADES + " design trades and >= "
                + MIN_CHECK_TRADES + " check trades");
        List<String> passed = new ArrayList<>();
        Map<String, Object> rows = new LinkedHashMap<>();
        for (Map.Entry<String, FlowStrategy.Rules> e : variants(FlowStrategy.Rules.defaults()).entrySet()) {
            FlowBacktest.Result res = FlowBacktest.simulate(series, e.getValue(), k);
            List<FlowBacktest.Trade> design = new ArrayList<>(), check = new ArrayList<>();
            for (FlowBacktest.Trade t : res.trades()) (t.day().isBefore(split) ? design : check).add(t);
            Map<String, Object> a = brief(design), b = brief(check);
            boolean pass = design.size() >= MIN_DESIGN_TRADES && check.size() >= MIN_CHECK_TRADES
                    && (double) a.get("net") > 0 && (double) b.get("net") > 0;
            if (pass) passed.add(e.getKey());
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("design", a);
            row.put("check", b);
            row.put("all", brief(res.trades()));
            row.put("pass", pass);
            row.put("rules", e.getValue().describe());
            row.put("checkTrades", check);
            rows.put(e.getKey(), row);
        }
        out.put("variants", rows);
        out.put("passed", passed);
        return out;
    }

    /** Compact per-period numbers. */
    static Map<String, Object> brief(List<FlowBacktest.Trade> trades) {
        Map<String, Object> m = new LinkedHashMap<>();
        double net = 0, gw = 0, gl = 0, eq = 0, peak = 0, dd = 0, charges = 0, gross = 0;
        int wins = 0;
        Map<String, Integer> exits = new TreeMap<>();
        Map<LocalDate, Double> byDay = new TreeMap<>();
        for (FlowBacktest.Trade t : trades) {
            net += t.net();
            charges += t.charges();
            gross += t.net() + t.charges();
            if (t.net() > 0) {
                wins++;
                gw += t.net();
            } else gl -= t.net();
            eq += t.net();
            peak = Math.max(peak, eq);
            dd = Math.max(dd, peak - eq);
            exits.merge(t.exitReason(), 1, Integer::sum);
            byDay.merge(t.day(), t.net(), Double::sum);
        }
        m.put("trades", trades.size());
        m.put("winRatePct", trades.isEmpty() ? null : FlowMath.round(100.0 * wins / trades.size()));
        m.put("net", FlowMath.round(net));
        m.put("grossBeforeCharges", FlowMath.round(gross));
        m.put("charges", FlowMath.round(charges));
        m.put("profitFactor", gl > 0 ? FlowMath.round(gw / gl) : null);
        m.put("maxDrawdown", FlowMath.round(dd));
        m.put("days", byDay.size());
        m.put("worstDay", FlowMath.round(byDay.values().stream().mapToDouble(Double::doubleValue).min().orElse(0)));
        m.put("exits", exits);
        return m;
    }
}
