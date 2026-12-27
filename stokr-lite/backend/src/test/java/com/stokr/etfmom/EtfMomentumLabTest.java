package com.stokr.etfmom;

import org.junit.jupiter.api.Test;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EtfMomentumLabTest {

    static TreeMap<LocalDate, Double> series(int n, java.util.function.IntToDoubleFunction f) {
        TreeMap<LocalDate, Double> m = new TreeMap<>();
        LocalDate d = LocalDate.of(2012, 1, 2);
        for (int i = 0; m.size() < n; d = d.plusDays(1)) {
            if (d.getDayOfWeek() == DayOfWeek.SATURDAY || d.getDayOfWeek() == DayOfWeek.SUNDAY) continue;
            m.put(d, f.applyAsDouble(i++));
        }
        return m;
    }

    static EtfMomentumLab.Data data() {
        Map<String, TreeMap<LocalDate, Double>> s = new LinkedHashMap<>();
        s.put("A", series(900, i -> 100 * Math.pow(1.0006, i)));   // steady riser (~16%/yr)
        s.put("B", series(900, i -> 100 * Math.pow(0.9997, i)));   // slow faller
        s.put("C", series(900, i -> 100));                           // flat
        return EtfMomentumLab.align(List.of("A", "B", "C"), s, new boolean[]{true, true, false});
    }

    @Test
    void holdsTheRiserAndAvoidsTheFaller() {
        EtfMomentumLab.Data d = data();
        EtfMomentumLab.Result r = EtfMomentumLab.run(d, new EtfMomentumLab.Params("T1", 1, "ABS", false, false), 253);
        assertTrue(r.heldMonths[0] > 0.9 * r.months - 2, "months " + r.months + " held " + java.util.Arrays.toString(r.heldMonths));
        assertEquals(0, r.heldMonths[1]);
        assertTrue(r.equity[899] > EtfMomentumLab.CAPITAL * 1.2);
    }

    @Test
    void absoluteFilterGoesToCashWhenNothingBeatsCash() {
        Map<String, TreeMap<LocalDate, Double>> s = new LinkedHashMap<>();
        s.put("A", series(600, i -> 100 * Math.pow(0.9998, i)));
        s.put("B", series(600, i -> 100));
        EtfMomentumLab.Data d = EtfMomentumLab.align(List.of("A", "B"), s, new boolean[]{true, true});
        EtfMomentumLab.Result r = EtfMomentumLab.run(d, new EtfMomentumLab.Params("T1", 1, "ABS", false, false), 253);
        assertEquals(0, r.trades);
        assertTrue(r.equity[599] > EtfMomentumLab.CAPITAL);   // cash interest
    }

    @Test
    void buyAndHoldTradesOnce() {
        EtfMomentumLab.Result r = EtfMomentumLab.run(data(), new EtfMomentumLab.Params("H", 0, "NONE", false, true), 253);
        assertEquals(1, r.trades);
        assertEquals(1, r.rebalances.size());
    }

    @Test
    void shortTermGainsAreTaxedAtYearEnd() {
        EtfMomentumLab.Result r = EtfMomentumLab.run(data(), new EtfMomentumLab.Params("EQ", 0, "NONE", true, false), 253);
        assertTrue(r.trades > 10);
        double paid = r.taxPaid[899];
        assertTrue(paid >= 0);
        assertTrue(EtfMomentumLab.tax(new double[]{1000, 200_000, 1000, 1000}) == 0.2 * 1000 + 0.125 * 75_000 + 0.3 * 1000 + 0.125 * 1000);
    }

    @Test
    void splitIsDetectedAndAdjusted() {
        TreeMap<LocalDate, Double> m = series(10, i -> i < 5 ? 1000.0 + i : 10.05 + i * 0.01);
        List<String> notes = EtfMomentumLab.adjustSplits("X", m);
        assertEquals(1, notes.size());
        assertTrue(notes.get(0).contains("1:100"));
        assertTrue(Math.abs(m.firstEntry().getValue() - 10.0) < 0.01);
        assertFalse(EtfMomentumLab.adjustSplits("Y", series(10, i -> 100 - i)).size() > 0);
    }

    @Test
    void passRule() {
        Map<String, Object> hold = Map.of("cagrAfterTaxPct", 10.0, "calmar", 0.3);
        assertTrue(EtfMomentumController.passes(Map.of("cagrAfterTaxPct", 9.0, "maxDrawdownPct", 20.0, "calmar", 0.45), hold));
        assertFalse(EtfMomentumController.passes(Map.of("cagrAfterTaxPct", 7.0, "maxDrawdownPct", 10.0, "calmar", 0.7), hold));
        assertFalse(EtfMomentumController.passes(Map.of("cagrAfterTaxPct", 9.0, "maxDrawdownPct", 30.0, "calmar", 0.31), hold));
    }
}
