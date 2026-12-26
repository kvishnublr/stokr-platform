package com.stokr.flow;

import com.stokr.mispricing.OptionCosts;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Replays {@link FlowStrategy} over one-minute bars. Conservative fills: entry at the next bar's open plus slippage;
 * a stop fills at the stop (or the open, if the bar opened beyond it) minus slippage; a target fills at the target; when a
 * bar reaches both, the stop is assumed first; the break-even move applies from the next bar; exits at 15:15 at that
 * bar's open minus slippage. Charges per order from {@link OptionCosts#future}.
 */
public final class FlowBacktest {

    private FlowBacktest() {
    }

    public record Trade(String symbol, LocalDate day, int side, LocalDateTime entryAt, double entry, double stop, double target,
                        String level, String targetFrom, LocalDateTime exitAt, double exit, String exitReason, double points, double charges,
                        double net) {
    }

    /** One instrument's history: bars by day (oldest first) and extra fixed levels per day (e.g. option OI strikes). */
    public record Series(String symbol, int lot, double bucket, double slippage, TreeMap<LocalDate, List<FlowMath.Bar>> days,
                         Map<LocalDate, List<FlowStrategy.Level>> extraLevels) {
    }

    public static Map<String, Object> run(List<Series> series, FlowStrategy.Rules r, OptionCosts k) {
        Result res = simulate(series, r, k);
        return summary(res.trades(), res.reasons(), res.setups(), res.daysTested(), r);
    }

    /** Raw replay output, for callers that split the trades (e.g. design vs check periods). */
    public record Result(List<Trade> trades, Map<String, Integer> reasons, int setups, int daysTested) {
    }

    public static Result simulate(List<Series> series, FlowStrategy.Rules r, OptionCosts k) {
        List<Trade> trades = new ArrayList<>();
        Map<String, Integer> reasons = new TreeMap<>();
        int setups = 0, daysTested = 0;
        for (Series s : series) {
            List<FlowMath.Bar> prev = null;
            for (Map.Entry<LocalDate, List<FlowMath.Bar>> e : s.days().entrySet()) {
                List<FlowMath.Bar> bars = e.getValue();
                if (prev != null && bars.size() > 60) {
                    daysTested++;
                    List<FlowStrategy.Level> levels = new ArrayList<>(FlowStrategy.previousDayLevels(prev, s.bucket()));
                    if (s.extraLevels() != null) levels.addAll(s.extraLevels().getOrDefault(e.getKey(), List.of()));
                    setups += day(s, e.getKey(), bars, levels, r, k, trades, reasons);
                }
                if (bars.size() > 60) prev = bars;
            }
        }
        return new Result(trades, reasons, setups, daysTested);
    }

    private static int day(Series s, LocalDate d, List<FlowMath.Bar> minuteBars, List<FlowStrategy.Level> levels, FlowStrategy.Rules r,
                           OptionCosts k, List<Trade> out, Map<String, Integer> reasons) {
        List<FlowMath.Bar> bars = FlowMath.resample(minuteBars, r.barMinutes());
        int trades = 0, losses = 0, setups = 0;
        LocalDateTime lastExit = null;
        Open open = null;
        for (int i = 0; i < bars.size(); i++) {
            FlowMath.Bar b = bars.get(i);
            if (open != null && i >= open.start) {
                Trade t = manage(open, b, s, r, k, d);
                if (t != null) {
                    out.add(t);
                    trades++;
                    if (t.net() < 0) losses++;
                    lastExit = t.exitAt();
                    open = null;
                }
            }
            if (open != null || i + 1 >= bars.size()) continue;
            FlowStrategy.Decision dec = FlowStrategy.evaluate(bars.subList(0, i + 1), levels,
                    new FlowStrategy.DayState(trades, losses, false, lastExit), r, s.lot());
            if (dec.setup() == null) {
                if (dec.reason() != null && !dec.reason().startsWith("outside") && !dec.reason().startsWith("pause")
                        && !dec.reason().startsWith("max trades") && !dec.reason().startsWith("stopped"))
                    reasons.merge(dec.reason().replaceAll("^(long|short) at [A-Z_]+: ", "").replaceAll("[-0-9.]+", "#"), 1, Integer::sum);
                continue;
            }
            setups++;
            FlowMath.Bar nx = bars.get(i + 1);
            double entry = nx.open() + dec.setup().side() * s.slippage();
            Object p = FlowStrategy.plan(dec.setup(), entry, bars.subList(0, i + 1), levels, r, s.lot());
            if (!(p instanceof FlowStrategy.Plan plan)) {
                reasons.merge("plan: " + String.valueOf(p).replaceAll("[-0-9.]+", "#"), 1, Integer::sum);
                continue;
            }
            open = new Open(plan, i + 1, nx.ts(), plan.stop());
        }
        if (open != null) {
            FlowMath.Bar last = bars.get(bars.size() - 1);
            out.add(close(open, last.ts(), last.close() - open.plan.side() * s.slippage(), "END_OF_DATA", s, k, d));
        }
        return setups;
    }

    private static final class Open {
        final FlowStrategy.Plan plan;
        final int start;
        final LocalDateTime at;
        double stop;

        Open(FlowStrategy.Plan plan, int start, LocalDateTime at, double stop) {
            this.plan = plan;
            this.start = start;
            this.at = at;
            this.stop = stop;
        }
    }

    private static Trade manage(Open o, FlowMath.Bar b, Series s, FlowStrategy.Rules r, OptionCosts k, LocalDate d) {
        int side = o.plan.side();
        if (!b.ts().toLocalTime().isBefore(r.exitAt())) return close(o, b.ts(), b.open() - side * s.slippage(), "TIME", s, k, d);
        boolean stopHit = side > 0 ? b.low() <= o.stop : b.high() >= o.stop;
        if (stopHit) {
            double px = side > 0 ? Math.min(o.stop, b.open()) : Math.max(o.stop, b.open());
            return close(o, b.ts(), px - side * s.slippage(), o.stop == o.plan.entry() ? "BREAKEVEN" : "STOP", s, k, d);
        }
        boolean targetHit = side > 0 ? b.high() >= o.plan.target() : b.low() <= o.plan.target();
        if (targetHit) return close(o, b.ts(), o.plan.target(), "TARGET", s, k, d);
        double fav = side > 0 ? b.high() - o.plan.entry() : o.plan.entry() - b.low();
        if (fav >= r.breakEvenR() * o.plan.riskPts()) o.stop = side > 0 ? Math.max(o.stop, o.plan.entry()) : Math.min(o.stop, o.plan.entry());
        return null;
    }

    private static Trade close(Open o, LocalDateTime at, double px, String why, Series s, OptionCosts k, LocalDate d) {
        FlowStrategy.Plan p = o.plan;
        int qty = s.lot();
        double pts = p.side() * (px - p.entry());
        double charges = k.future(p.side() > 0, p.entry(), qty) + k.future(p.side() < 0, px, qty);
        return new Trade(s.symbol(), d, p.side(), o.at, FlowMath.round(p.entry()), FlowMath.round(p.stop()), FlowMath.round(p.target()),
                p.level().name(), p.targetFrom(), at, FlowMath.round(px), why, FlowMath.round(pts), FlowMath.round(charges),
                FlowMath.round(pts * qty - charges));
    }

    static Map<String, Object> summary(List<Trade> trades, Map<String, Integer> reasons, int setups, int daysTested, FlowStrategy.Rules r) {
        Map<String, Object> m = new LinkedHashMap<>();
        double net = 0, gw = 0, gl = 0, peak = 0, dd = 0, eq = 0;
        int wins = 0;
        Map<String, double[]> bySymbol = new TreeMap<>();
        Map<LocalDate, Double> byDay = new TreeMap<>();
        Map<String, Integer> exits = new TreeMap<>();
        for (Trade t : trades) {
            net += t.net();
            if (t.net() > 0) {
                wins++;
                gw += t.net();
            } else gl -= t.net();
            eq += t.net();
            peak = Math.max(peak, eq);
            dd = Math.max(dd, peak - eq);
            bySymbol.computeIfAbsent(t.symbol(), x -> new double[3]);
            double[] a = bySymbol.get(t.symbol());
            a[0]++;
            a[1] += t.net();
            if (t.net() > 0) a[2]++;
            byDay.merge(t.day(), t.net(), Double::sum);
            exits.merge(t.exitReason(), 1, Integer::sum);
        }
        m.put("daysTested", daysTested);
        m.put("setups", setups);
        m.put("trades", trades.size());
        m.put("wins", wins);
        m.put("winRatePct", trades.isEmpty() ? null : FlowMath.round(100.0 * wins / trades.size()));
        m.put("net", FlowMath.round(net));
        m.put("avgPerTrade", trades.isEmpty() ? null : FlowMath.round(net / trades.size()));
        m.put("profitFactor", gl > 0 ? FlowMath.round(gw / gl) : null);
        m.put("maxDrawdown", FlowMath.round(dd));
        long upDays = byDay.values().stream().filter(v -> v > 0).count();
        m.put("tradingDays", byDay.size());
        m.put("profitableDays", upDays);
        m.put("worstDay", byDay.values().stream().mapToDouble(Double::doubleValue).min().orElse(0));
        m.put("exits", exits);
        Map<String, Object> bs = new LinkedHashMap<>();
        bySymbol.forEach((k, a) -> bs.put(k, Map.of("trades", (int) a[0], "net", FlowMath.round(a[1]), "wins", (int) a[2])));
        m.put("bySymbol", bs);
        m.put("skipReasons", reasons);
        m.put("trades_list", trades.size() > 200 ? trades.subList(trades.size() - 200, trades.size()) : trades);
        m.put("rules", r.describe());
        return m;
    }
}
