package com.stokr.flow;

import com.stokr.mispricing.OptionCosts;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.*;

class FlowTest {

    static final LocalDate D = LocalDate.of(2026, 12, 21);

    static FlowMath.Bar bar(int min, double o, double h, double l, double c, long vol, long buy, long oi, double vwap) {
        return new FlowMath.Bar(D.atTime(9, 15).plusMinutes(min), o, h, l, c, vol, buy, vol - buy, oi, vwap);
    }

    @Test
    void classifiesByQuoteThenTick() {
        FlowMath.Tick prev = new FlowMath.Tick(0, 100, 99.9, 100.1, 1000, 0, 0);
        assertEquals(1, FlowMath.classify(prev, new FlowMath.Tick(1, 100.1, 100, 100.2, 1100, 0, 0), 0));
        assertEquals(-1, FlowMath.classify(prev, new FlowMath.Tick(1, 99.9, 99.8, 100, 1100, 0, 0), 0));
        assertEquals(1, FlowMath.classify(prev, new FlowMath.Tick(1, 100.05, 100, 100.1, 1100, 0, 0), 0));
        // no quotes: tick rule, then the previous side
        FlowMath.Tick np = new FlowMath.Tick(0, 100, 0, 0, 1000, 0, 0);
        assertEquals(-1, FlowMath.classify(np, new FlowMath.Tick(1, 99.5, 0, 0, 1100, 0, 0), 1));
        assertEquals(1, FlowMath.classify(np, new FlowMath.Tick(1, 100, 0, 0, 1100, 0, 0), 1));
    }

    @Test
    void barBuilderSplitsNewVolume() {
        FlowMath.BarBuilder bb = new FlowMath.BarBuilder(D.atTime(10, 0), 0);
        FlowMath.Tick a = new FlowMath.Tick(0, 100, 99.9, 100.1, 1000, 50, 99);
        FlowMath.Tick b = new FlowMath.Tick(1, 100.1, 100, 100.2, 1300, 60, 99.5);
        FlowMath.Tick c = new FlowMath.Tick(2, 100.0, 99.9, 100.1, 1400, 70, 99.6);
        bb.add(null, a);
        bb.add(a, b);
        bb.add(b, c);
        FlowMath.Bar r = bb.build();
        assertEquals(400, r.volume());
        assertEquals(300, r.buyVol());
        assertEquals(100, r.sellVol());
        assertEquals(70, r.oi());
        assertEquals(99.6, r.vwap(), 1e-9);
        assertEquals(100.1, r.high(), 1e-9);
    }

    @Test
    void profileFindsPocAndValueArea() {
        List<FlowMath.Bar> bars = new ArrayList<>();
        for (int i = 0; i < 50; i++) bars.add(bar(i, 100, 101, 100, 100.5, 1000, 500, 0, 100));   // heavy at 100-101
        for (int i = 50; i < 60; i++) bars.add(bar(i, 110, 111, 110, 110.5, 100, 50, 0, 100));
        FlowMath.Profile p = FlowMath.profile(bars, 1);
        assertTrue(p.poc() >= 100 && p.poc() <= 101.5, "poc " + p.poc());
        assertTrue(p.val() <= 100 && p.vah() <= 102, "va " + p.val() + "-" + p.vah());
        assertEquals(111, p.high(), 1e-9);
    }

    @Test
    void oiBiasQuadrants() {
        assertEquals("LONG_BUILDUP", FlowMath.oiBias(0.002, 0.01, 0.0005, 0.001));
        assertEquals("SHORT_COVERING", FlowMath.oiBias(0.002, -0.01, 0.0005, 0.001));
        assertEquals("SHORT_BUILDUP", FlowMath.oiBias(-0.002, 0.01, 0.0005, 0.001));
        assertEquals("LONG_UNWINDING", FlowMath.oiBias(-0.002, -0.01, 0.0005, 0.001));
        assertEquals("NEUTRAL", FlowMath.oiBias(0.0001, 0.01, 0.0005, 0.001));
    }

    /** A rising morning that pulls back to the previous day's high, holds it with buying and volume: a long. */
    static List<FlowMath.Bar> pullbackDay(long lastBarBuy, double lastClose) {
        List<FlowMath.Bar> bars = new ArrayList<>();
        double px = 25900;
        long oi = 1_000_000;
        for (int i = 0; i < 40; i++) {
            px += 2;
            oi += 1500;
            bars.add(bar(i, px - 2, px + 1, px - 3, px, 1000, 550, oi, 25930));
        }
        // bar 40 (09:55, closes 09:56): dips to 25990 and closes back above, heavy volume
        bars.add(bar(40, px, px + 2, 25989, lastClose, 3000, lastBarBuy, oi + 1500, 25930));
        return bars;
    }

    @Test
    void longAtDemandLevelWithFlow() {
        List<FlowStrategy.Level> levels = List.of(new FlowStrategy.Level("PDH", 25990), new FlowStrategy.Level("CALL_OI", 26100));
        FlowStrategy.Rules r = FlowStrategy.Rules.defaults();
        FlowStrategy.Decision d = FlowStrategy.evaluate(pullbackDay(2000, 25996), levels, new FlowStrategy.DayState(0, 0, false, null), r, 65);
        assertNotNull(d.setup(), "reason " + d.reason());
        assertEquals(1, d.setup().side());
        assertEquals("PDH", d.setup().level().name());
        assertTrue(d.setup().stop() < 25989);
        Object p = FlowStrategy.plan(d.setup(), 25997, pullbackDay(2000, 25996), levels, r, 65);
        assertInstanceOf(FlowStrategy.Plan.class, p, String.valueOf(p));
        FlowStrategy.Plan plan = (FlowStrategy.Plan) p;
        assertTrue(plan.target() > plan.entry() && plan.stop() < plan.entry());
        assertTrue(plan.target() - plan.entry() >= 1.2 * plan.riskPts() - 1e-9);
    }

    @Test
    void noLongWhenSellersDominateTheBar() {
        List<FlowStrategy.Level> levels = List.of(new FlowStrategy.Level("PDH", 25990));
        FlowStrategy.Decision d = FlowStrategy.evaluate(pullbackDay(1200, 25996), levels, new FlowStrategy.DayState(0, 0, false, null),
                FlowStrategy.Rules.defaults(), 65);
        assertNull(d.setup());
        assertTrue(d.reason().contains("order flow"), d.reason());
    }

    @Test
    void disciplineRulesBlock() {
        List<FlowStrategy.Level> levels = List.of(new FlowStrategy.Level("PDH", 25990));
        FlowStrategy.Rules r = FlowStrategy.Rules.defaults();
        assertEquals("stopped for the day after a loss",
                FlowStrategy.evaluate(pullbackDay(2000, 25996), levels, new FlowStrategy.DayState(1, 1, false, null), r, 65).reason());
        assertEquals("max trades for the day",
                FlowStrategy.evaluate(pullbackDay(2000, 25996), levels, new FlowStrategy.DayState(2, 0, false, null), r, 65).reason());
        assertEquals("position open",
                FlowStrategy.evaluate(pullbackDay(2000, 25996), levels, new FlowStrategy.DayState(0, 0, true, null), r, 65).reason());
    }

    @Test
    void planSkipsWhenSupplyTooClose() {
        List<FlowStrategy.Level> levels = List.of(new FlowStrategy.Level("PDH", 25990), new FlowStrategy.Level("CALL_OI", 26003));
        FlowStrategy.Rules r = FlowStrategy.Rules.defaults();
        FlowStrategy.Decision d = FlowStrategy.evaluate(pullbackDay(2000, 25996), levels, new FlowStrategy.DayState(0, 0, false, null), r, 65);
        assertNotNull(d.setup());
        Object p = FlowStrategy.plan(d.setup(), 25997, pullbackDay(2000, 25996), levels, r, 65);
        assertInstanceOf(String.class, p);
        assertTrue(((String) p).contains("CALL_OI"));
    }

    @Test
    void backtestTakesTheTradeAndHitsTarget() {
        List<FlowMath.Bar> day = new ArrayList<>(pullbackDay(2000, 25996));
        double px = 25996;
        for (int i = 41; i < 360; i++) {
            px += i < 80 ? 3 : 0;
            day.add(bar(i, px, px + 2, px - 2, px, 800, 400, 1_100_000, 25960));
        }
        List<FlowMath.Bar> prev = new ArrayList<>();
        for (int i = 0; i < 375; i++) prev.add(new FlowMath.Bar(D.minusDays(1).atTime(9, 15).plusMinutes(i), 25900, 25990, 25850, 25950, 1000, 500, 500, 1_000_000, 25930));
        TreeMap<LocalDate, List<FlowMath.Bar>> days = new TreeMap<>();
        days.put(D.minusDays(1), prev);
        days.put(D, day);
        Map<String, Object> res = FlowBacktest.run(List.of(new FlowBacktest.Series("NIFTY", 65, 5, 1, days, Map.of())),
                FlowStrategy.Rules.defaults(), OptionCosts.defaults());
        assertEquals(1, ((Number) res.get("trades")).intValue(), res.toString());
        @SuppressWarnings("unchecked") List<FlowBacktest.Trade> t = (List<FlowBacktest.Trade>) res.get("trades_list");
        assertEquals("TARGET", t.get(0).exitReason());
        assertTrue(t.get(0).net() > 0);
        assertTrue(t.get(0).charges() > 0);
    }

    @Test
    void bulkVolumeSplitFollowsPrice() {
        List<LocalDateTime> ts = new ArrayList<>();
        List<double[]> rows = new ArrayList<>();
        double px = 100;
        for (int i = 0; i < 40; i++) {
            ts.add(D.atTime(9, 15).plusMinutes(i));
            double np = px + (i % 2 == 0 ? 0.5 : -0.4);
            rows.add(new double[]{px, Math.max(px, np), Math.min(px, np), np, 1000, 5000});
            px = np;
        }
        ts.add(D.atTime(9, 55));
        rows.add(new double[]{px, px + 3, px, px + 3, 1000, 5000});   // a big up minute: mostly buying
        List<FlowMath.Bar> bars = FlowMath.fromCandles(ts, rows);
        FlowMath.Bar last = bars.get(bars.size() - 1);
        assertTrue(last.buyVol() > 900, "buy " + last.buyVol());
        assertEquals(5000, last.oi());
    }

    @Test
    void levelMapTagsMajorKeyAndSecondaryTiers() {
        assertEquals("MAJOR", FlowEngine.levelMap(new FlowStrategy.Level("PDH", 25500)).get("tier"));
        assertEquals("MAJOR", FlowEngine.levelMap(new FlowStrategy.Level("CALL_OI", 26000)).get("tier"));
        assertEquals("MAJOR", FlowEngine.levelMap(new FlowStrategy.Level("VWAP", 25300)).get("tier"));
        assertEquals("KEY", FlowEngine.levelMap(new FlowStrategy.Level("OR_HIGH", 25355)).get("tier"));
        assertEquals("SECONDARY", FlowEngine.levelMap(new FlowStrategy.Level("P_VAH", 25390)).get("tier"));
    }
}
