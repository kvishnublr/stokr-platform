package com.stokr.rotation;

import com.stokr.core.model.Bar;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class RotationTest {

    static List<LocalDate> weekdays(LocalDate from, LocalDate to) {
        List<LocalDate> days = new ArrayList<>();
        for (LocalDate d = from; d.isBefore(to); d = d.plusDays(1)) if (d.getDayOfWeek().getValue() <= 5) days.add(d);
        return days;
    }

    @Test
    void windowsAreFifthLastAndThirdDay() {
        List<RotationWindows.Window> w = RotationWindows.of(weekdays(LocalDate.of(2026, 1, 1), LocalDate.of(2026, 3, 31)));
        assertEquals(LocalDate.of(2026, 1, 26), w.get(0).buy()); // Jan 2026: last weekdays 26..30
        assertEquals(LocalDate.of(2026, 2, 4), w.get(0).sell()); // Feb: 2, 3, 4
    }

    @Test
    void etfCostsAreSmall() {
        double v = 300000;
        double rt = EtfCosts.buy(v) + EtfCosts.sell(v);
        assertTrue(rt > 50 && rt < 100, "round trip " + rt); // stamp 45 + exchange ~21 + DP ~19
    }

    @Test
    void backtestCountsWindowsAndBeatsLiquidWhenPricesJumpInWindows() {
        List<LocalDate> days = weekdays(LocalDate.of(2025, 1, 1), LocalDate.of(2026, 1, 1));
        List<RotationWindows.Window> ws = RotationWindows.of(days);
        List<Bar> bars = new ArrayList<>();
        double px = 250;
        for (LocalDate d : days) {
            final LocalDate day = d;
            boolean inWindow = ws.stream().anyMatch(w -> day.isAfter(w.buy()) && !day.isAfter(w.sell()));
            px *= inWindow ? 1.002 : 0.9995;
            bars.add(new Bar(d.atStartOfDay(), px, px, px, px, 1000));
        }
        Map<String, Object> r = RotationBacktest.run(bars, 300000, 6.5, days.get(0), days.get(days.size() - 1));
        assertEquals(11, r.get("windows"));
        assertEquals(11, r.get("beatLiquid"));
        assertTrue(((Number) r.get("totalNet")).doubleValue() > 0);
        assertTrue(((Number) r.get("yearlyReturnPct")).doubleValue() > 6.5);
    }

    @Test
    void findsEtfTokenInInstrumentsCsv() {
        String csv = "instrument_token,exchange_token,tradingsymbol,name,last_price,expiry,strike,tick_size,lot_size,instrument_type,segment,exchange\n"
                + "2707457,10576,NIFTYBEES,NIP IND ETF NIFTY BEES,0,,0,0.01,1,EQ,NSE,NSE\n"
                + "1,2,OTHER,X,0,,0,0.05,1,EQ,NSE,NSE\n";
        assertEquals("2707457", RotationService.equityToken(csv, "NIFTYBEES"));
        assertNull(RotationService.equityToken(csv, "MISSING"));
    }

    @Test
    void regimeFilterSkipsHighVixAndDowntrendWindows() {
        List<LocalDate> days = weekdays(LocalDate.of(2025, 1, 1), LocalDate.of(2025, 12, 31));
        List<RotationWindows.Window> ws = RotationWindows.of(days);
        List<Bar> etf = new ArrayList<>();
        List<Bar> vix = new ArrayList<>();
        for (int i = 0; i < days.size(); i++) {
            LocalDate d = days.get(i);
            // Put prices in uptrend first half and downtrend second half
            double px = i < days.size() / 2 ? 250 + i * 0.2 : 290 - (i - days.size() / 2) * 0.4;
            etf.add(new Bar(d.atTime(15, 29), px, px, px, px, 1000));
            // Spike VIX on the third window buy date
            double v = (!ws.isEmpty() && ws.size() > 2 && d.equals(ws.get(2).buy())) ? 24.5 : 13.0;
            vix.add(new Bar(d.atTime(15, 29), v, v, v, v, 0));
        }
        Map<String, Object> filtered = RotationBacktest.run(etf, 300000, 6.5,
                days.get(0), days.get(days.size() - 1), 20, vix, 20.0, true);
        int taken = ((Number) filtered.get("windows")).intValue();
        int skipped = ((Number) filtered.get("skippedRegime")).intValue();
        assertTrue(skipped > 0, "expected regime gate to skip windows");
        assertTrue(taken > 0 && taken + skipped <= ws.size());
    }
}
