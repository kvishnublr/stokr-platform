package com.stokr.flow;

import java.time.LocalTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Supply / demand with order-flow confirmation on index futures. The rules are fixed here, before any result was seen,
 * and the backtest and the live paper engine call exactly this code.
 *
 * <p>Long (short is the mirror):
 * <ol>
 *   <li><b>Where</b>: a closed one-minute bar dips to a demand level (previous day's high/low/POC/value-area edges,
 *       today's VWAP, the opening-range high/low after 09:45, the strike with the most put open interest) and closes back
 *       above it; the low may pierce the level by at most the stop buffer.</li>
 *   <li><b>Trend</b>: the bar closes at or above the day's VWAP.</li>
 *   <li><b>Who is in control</b>: over the last 15 minutes price and futures open interest say long build-up (price up,
 *       OI up) or short covering (price up, OI down).</li>
 *   <li><b>Order flow</b>: the bar's estimated buying beats selling by at least 10% of its volume, and its volume is at
 *       least 1.3x the average of the previous 20 bars (real participation at the level).</li>
 *   <li><b>Risk</b>: stop a buffer beyond the level and the bar's low, between 0.03% and 0.15% of price and at most
 *       ₹3,000 per lot; the next supply level above must be at least 1.2x the risk away (otherwise there is no room), and
 *       becomes the target (capped at 3R; 2R when there is no level above).</li>
 *   <li><b>Discipline</b>: entries 09:45-14:45 only, one position at a time, at most 2 trades a day, no new trade after a
 *       loss, 10 minutes' pause after any exit, stop to break-even at +1R, everything closed at 15:15.</li>
 * </ol>
 */
public final class FlowStrategy {

    private FlowStrategy() {
    }

    public record Rules(LocalTime entryFrom, LocalTime entryTo, LocalTime exitAt, double touchPct, double stopBufferPct,
                        double minStopPct, double maxStopPct, double maxRiskRupees, double volMult, int volLookback,
                        double minDeltaRatio, int biasBars, double biasMinPricePct, double biasMinOiPct, boolean requireBias,
                        double minRR, double maxRR, double defaultRR, double breakEvenR, int maxTradesPerDay, int maxLossesPerDay,
                        int cooldownMinutes, int barMinutes, boolean trendOnly, boolean strongLevelsOnly) {
        public static Rules defaults() {
            return new Rules(LocalTime.of(9, 45), LocalTime.of(14, 45), LocalTime.of(15, 15), 0.0003, 0.0005,
                    0.0003, 0.0015, 3000, 1.3, 20, 0.10, 15, 0.0005, 0.001, true,
                    1.2, 3.0, 2.0, 1.0, 2, 1, 10, 1, false, false);
        }

        /** The same rules without the open-interest requirement (shown in the backtest for comparison only). */
        public Rules withoutBias() {
            return new Rules(entryFrom, entryTo, exitAt, touchPct, stopBufferPct, minStopPct, maxStopPct, maxRiskRupees, volMult,
                    volLookback, minDeltaRatio, biasBars, biasMinPricePct, biasMinOiPct, false, minRR, maxRR, defaultRR, breakEvenR,
                    maxTradesPerDay, maxLossesPerDay, cooldownMinutes, barMinutes, trendOnly, strongLevelsOnly);
        }

        public Map<String, Object> describe() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("entries", entryFrom + "-" + entryTo + ", all closed " + exitAt);
            if (barMinutes > 1 || trendOnly || strongLevelsOnly)
                m.put("variant", barMinutes + "-min bars" + (trendOnly ? ", with the day's trend only (opening range broken one way)" : "")
                        + (strongLevelsOnly ? ", previous-day and OI levels only (no VWAP/opening-range bounces)" : ""));
            m.put("where", "1-min bar touches a level (within " + pct(touchPct) + ", may pierce by the stop buffer) and closes back on the right side");
            m.put("levels", "previous day high/low/POC/VAH/VAL, today's VWAP, opening range 09:15-09:45, max put/call OI strikes");
            m.put("trend", "long only at/above VWAP, short only at/below");
            m.put("control", requireBias ? "last " + biasBars + " min: long build-up or short covering for longs, short build-up or long unwinding for shorts"
                    : "not required");
            m.put("orderFlow", "estimated delta >= " + pct(minDeltaRatio) + " of bar volume in the trade's direction, volume >= " + volMult + "x the last " + volLookback + " bars");
            m.put("stop", "beyond the level and the bar extreme by " + pct(stopBufferPct) + "; risk " + pct(minStopPct) + "-" + pct(maxStopPct) + " of price, max Rs " + (long) maxRiskRupees + " per lot");
            m.put("target", "next opposing level, which must be >= " + minRR + "R away (else skip); capped at " + maxRR + "R; " + defaultRR + "R if none");
            m.put("management", "stop to break-even at +" + breakEvenR + "R; max " + maxTradesPerDay + " trades a day, none after " + maxLossesPerDay
                    + " loss, " + cooldownMinutes + " min pause after an exit, one position at a time");
            return m;
        }

        private static String pct(double x) {
            return Math.round(x * 10000) / 100.0 + "%";
        }
    }

    /** A named price level. */
    public record Level(String name, double price) {
    }

    /** A setup found on a closed bar; the plan (target, risk check) needs the actual entry price. */
    public record Setup(int side, Level level, double stop, String bias, Map<String, Object> why) {
    }

    public record Plan(int side, double entry, double stop, double target, double riskPts, Level level, String targetFrom) {
    }

    /** Decision on one closed bar: a setup, or the reason there is none (null reason = nothing near a level). */
    public record Decision(Setup setup, String reason) {
    }

    /** State of the day that the discipline rules need. */
    public record DayState(int trades, int losses, boolean inPosition, java.time.LocalDateTime lastExit) {
    }

    /**
     * Looks at the last bar of {@code bars} (today's closed bars, oldest first).
     *
     * @param levels the day's static levels (VWAP and the opening range are added here from the bars)
     */
    public static Decision evaluate(List<FlowMath.Bar> bars, List<Level> levels, DayState st, Rules r, int lot) {
        if (bars.isEmpty()) return new Decision(null, "no bars");
        FlowMath.Bar b = bars.get(bars.size() - 1);
        LocalTime t = b.ts().toLocalTime();
        // the bar labelled t closes at t+1 min: entries are taken on bars that close inside the window
        LocalTime closesAt = t.plusMinutes(r.barMinutes());
        if (closesAt.isBefore(r.entryFrom()) || closesAt.isAfter(r.entryTo())) return new Decision(null, "outside entry window");
        if (st.inPosition()) return new Decision(null, "position open");
        if (st.trades() >= r.maxTradesPerDay()) return new Decision(null, "max trades for the day");
        if (st.losses() >= r.maxLossesPerDay()) return new Decision(null, "stopped for the day after a loss");
        if (st.lastExit() != null && b.ts().plusMinutes(r.barMinutes()).isBefore(st.lastExit().plusMinutes(r.cooldownMinutes())))
            return new Decision(null, "pause after the last exit");

        List<Level> all = allLevels(bars, levels, r);
        double px = b.close(), touch = px * r.touchPct(), buffer = px * r.stopBufferPct();
        Level demand = null, supply = null;
        for (Level l : all) {
            if (b.low() <= l.price() + touch && b.low() >= l.price() - buffer && b.close() > l.price()
                    && (demand == null || l.price() > demand.price())) demand = l;
            if (b.high() >= l.price() - touch && b.high() <= l.price() + buffer && b.close() < l.price()
                    && (supply == null || l.price() < supply.price())) supply = l;
        }
        if (demand == null && supply == null) return new Decision(null, null);
        int side;
        Level lv;
        if (demand != null && supply != null) {
            // touched both in one bar: follow the bar's close relative to its middle
            boolean up = b.close() >= (b.high() + b.low()) / 2;
            side = up ? 1 : -1;
            lv = up ? demand : supply;
        } else {
            side = demand != null ? 1 : -1;
            lv = demand != null ? demand : supply;
        }
        Map<String, Object> why = new LinkedHashMap<>();
        why.put("level", lv.name() + " " + FlowMath.round(lv.price()));
        why.put("vwap", FlowMath.round(b.vwap()));
        String tag = (side > 0 ? "long at " : "short at ") + lv.name() + ": ";
        if (side > 0 && b.close() < b.vwap()) return new Decision(null, tag + "below VWAP");
        if (side < 0 && b.close() > b.vwap()) return new Decision(null, tag + "above VWAP");
        if (r.trendOnly()) {
            int trend = trend(bars, r);
            if (trend != side) return new Decision(null, tag + (trend == 0 ? "no one-way break of the opening range" : "against the day's trend"));
        }

        String bias = bias(bars, r);
        why.put("bias", bias);
        if (r.requireBias()) {
            boolean ok = side > 0 ? bias.equals("LONG_BUILDUP") || bias.equals("SHORT_COVERING")
                    : bias.equals("SHORT_BUILDUP") || bias.equals("LONG_UNWINDING");
            if (!ok) return new Decision(null, tag + "futures OI says " + bias);
        }
        double dr = b.deltaRatio();
        why.put("deltaRatio", FlowMath.round(dr));
        if (side * dr < r.minDeltaRatio()) return new Decision(null, tag + "order flow " + FlowMath.round(dr * 100) + "% not with the trade");
        double avg = avgVolume(bars, r.volLookback());
        why.put("volumeX", avg > 0 ? FlowMath.round(b.volume() / avg) : null);
        if (avg <= 0 || b.volume() < r.volMult() * avg) return new Decision(null, tag + "volume " + (avg > 0 ? FlowMath.round(b.volume() / avg) : 0) + "x, need " + r.volMult() + "x");

        double stop = side > 0 ? Math.min(lv.price(), b.low()) - buffer : Math.max(lv.price(), b.high()) + buffer;
        return new Decision(new Setup(side, lv, stop, bias, why), null);
    }

    /** Target and risk checks once the entry price is known; null plan with a reason when the trade does not qualify. */
    public static Object plan(Setup s, double entry, List<FlowMath.Bar> bars, List<Level> levels, Rules r, int lot) {
        double risk = s.side() > 0 ? entry - s.stop() : s.stop() - entry;
        double minRisk = entry * r.minStopPct(), maxRisk = entry * r.maxStopPct();
        double stop = s.stop();
        if (risk < minRisk) {
            risk = minRisk;
            stop = entry - s.side() * risk;
        }
        if (risk > maxRisk) return "stop " + FlowMath.round(risk) + " pts is wider than " + FlowMath.round(maxRisk);
        if (risk * lot > r.maxRiskRupees()) return "risk Rs " + Math.round(risk * lot) + " per lot is above Rs " + (long) r.maxRiskRupees();
        Double next = null;
        String from = null;
        for (Level l : allLevels(bars, levels, r)) {
            double d = s.side() * (l.price() - entry);
            if (d > 0 && (next == null || d < s.side() * (next - entry))) {
                next = l.price();
                from = l.name();
            }
        }
        double target;
        if (next == null) {
            target = entry + s.side() * r.defaultRR() * risk;
            from = r.defaultRR() + "R (no level beyond)";
        } else {
            double room = s.side() * (next - entry);
            if (room < r.minRR() * risk) return "next level " + from + " only " + FlowMath.round(room / risk) + "R away";
            target = room > r.maxRR() * risk ? entry + s.side() * r.maxRR() * risk : next;
            if (room > r.maxRR() * risk) from = r.maxRR() + "R (before " + from + ")";
        }
        return new Plan(s.side(), entry, stop, target, risk, s.level(), from);
    }

    /** Static levels plus VWAP and, once formed, the opening range. */
    static List<Level> allLevels(List<FlowMath.Bar> bars, List<Level> levels, Rules r) {
        List<Level> all = new ArrayList<>(levels);
        if (r.strongLevelsOnly()) return all;
        FlowMath.Bar last = bars.get(bars.size() - 1);
        all.add(new Level("VWAP", last.vwap()));
        double orh = Double.NEGATIVE_INFINITY, orl = Double.POSITIVE_INFINITY;
        boolean formed = false;
        for (FlowMath.Bar x : bars) {
            if (x.ts().toLocalTime().isBefore(r.entryFrom())) {
                orh = Math.max(orh, x.high());
                orl = Math.min(orl, x.low());
            } else formed = true;
        }
        if (formed && orh > 0 && orl < Double.POSITIVE_INFINITY) {
            all.add(new Level("OR_HIGH", orh));
            all.add(new Level("OR_LOW", orl));
        }
        return all;
    }

    /**
     * The day's direction from the opening range: +1 when a bar after it closed above its high and none closed below its
     * low, -1 for the mirror, 0 when neither or both happened.
     */
    static int trend(List<FlowMath.Bar> bars, Rules r) {
        double orh = Double.NEGATIVE_INFINITY, orl = Double.POSITIVE_INFINITY;
        boolean up = false, down = false;
        for (FlowMath.Bar x : bars) {
            if (x.ts().toLocalTime().isBefore(r.entryFrom())) {
                orh = Math.max(orh, x.high());
                orl = Math.min(orl, x.low());
            } else if (orh > Double.NEGATIVE_INFINITY) {
                if (x.close() > orh) up = true;
                if (x.close() < orl) down = true;
            }
        }
        return up == down ? 0 : up ? 1 : -1;
    }

    static String bias(List<FlowMath.Bar> bars, Rules r) {
        int n = bars.size();
        if (n <= r.biasBars()) return "NEUTRAL";
        FlowMath.Bar a = bars.get(n - 1 - r.biasBars()), b = bars.get(n - 1);
        if (a.oi() <= 0 || b.oi() <= 0 || a.close() <= 0) return "NEUTRAL";
        return FlowMath.oiBias((b.close() - a.close()) / a.close(), (double) (b.oi() - a.oi()) / a.oi(), r.biasMinPricePct(), r.biasMinOiPct());
    }

    static double avgVolume(List<FlowMath.Bar> bars, int lookback) {
        int n = bars.size() - 1;
        int from = Math.max(0, n - lookback);
        if (n - from < 5) return 0;
        double s = 0;
        for (int i = from; i < n; i++) s += bars.get(i).volume();
        return s / (n - from);
    }

    /** The previous day's levels from its bars. */
    public static List<Level> previousDayLevels(List<FlowMath.Bar> prev, double bucket) {
        List<Level> out = new ArrayList<>();
        FlowMath.Profile p = FlowMath.profile(prev, bucket);
        if (p == null) return out;
        out.add(new Level("PDH", p.high()));
        out.add(new Level("PDL", p.low()));
        out.add(new Level("P_POC", p.poc()));
        out.add(new Level("P_VAH", p.vah()));
        out.add(new Level("P_VAL", p.val()));
        return out;
    }
}
