package com.stokr.flow;

import com.stokr.mispricing.OptionCosts;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;

class FlowLabTest {

    static final LocalDate D = LocalDate.of(2026, 12, 14);

    static FlowMath.Bar bar(int min, double c, long vol, long buy) {
        return new FlowMath.Bar(D.atTime(9, 15).plusMinutes(min), c, c + 1, c - 1, c, vol, buy, vol - buy, 1000, c);
    }

    @Test
    void resampleBuildsFiveMinuteBarsFromTheOpen() {
        List<FlowMath.Bar> m = new ArrayList<>();
        for (int i = 0; i < 12; i++) m.add(bar(i, 100 + i, 10, 6));
        List<FlowMath.Bar> five = FlowMath.resample(m, 5);
        assertEquals(3, five.size());
        FlowMath.Bar a = five.get(0);
        assertEquals(D.atTime(9, 15), a.ts());
        assertEquals(100, a.open());
        assertEquals(104, a.close());
        assertEquals(105, a.high());
        assertEquals(99, a.low());
        assertEquals(50, a.volume());
        assertEquals(30, a.buyVol());
        assertEquals(20, a.sellVol());
        assertEquals(D.atTime(9, 25), five.get(2).ts());
        assertEquals(2, five.get(2).volume() / 10);
        assertEquals(m, FlowMath.resample(m, 1));
    }

    @Test
    void trendNeedsAOneWayBreakOfTheOpeningRange() {
        FlowStrategy.Rules r = FlowLab.five(true, false, 99, true);
        List<FlowMath.Bar> m = new ArrayList<>();
        for (int i = 0; i < 30; i++) m.add(bar(i, 100 + (i % 3), 10, 5)); // opening range 99..103
        assertEquals(0, FlowStrategy.trend(m, r));
        m.add(bar(31, 110, 10, 5));
        assertEquals(1, FlowStrategy.trend(m, r));
        m.add(bar(32, 90, 10, 5));
        assertEquals(0, FlowStrategy.trend(m, r));
    }

    @Test
    void labRunsEveryVariantAndSplitsPeriods() {
        TreeMap<LocalDate, List<FlowMath.Bar>> days = new TreeMap<>();
        for (LocalDate d = LocalDate.of(2026, 11, 24); !d.isAfter(LocalDate.of(2026, 12, 3)); d = d.plusDays(1)) {
            List<FlowMath.Bar> b = new ArrayList<>();
            for (int i = 0; i < 375; i++) {
                double c = 26000 + 30 * Math.sin(i / 20.0);
                b.add(new FlowMath.Bar(d.atTime(9, 15).plusMinutes(i), c, c + 5, c - 5, c, 1000 + (i % 7) * 300, 600, 400 + (i % 7) * 300, 1_000_000 + i, c));
            }
            days.put(d, b);
        }
        Map<String, Object> out = FlowLab.run(List.of(new FlowBacktest.Series("NIFTY", 65, 5, 1, days, Map.of())),
                LocalDate.of(2026, 12, 1), OptionCosts.defaults());
        @SuppressWarnings("unchecked") Map<String, Object> v = (Map<String, Object>) out.get("variants");
        assertEquals(7, v.size());
        assertNotNull(out.get("passed"));
        assertFalse(((String) out.get("passRule")).isBlank());
    }
}
