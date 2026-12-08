package com.stokr.mispricing;

import com.stokr.core.model.Bar;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ExpiryStudyTest {

    static final OptionCosts K = OptionCosts.defaults();

    static List<Bar> bars(int fromMin, int toMin, double start, double step) {
        List<Bar> out = new ArrayList<>();
        for (int i = fromMin; i < toMin; i++) {
            double c = start + step * (i - fromMin);
            out.add(new Bar(LocalDateTime.of(2026, 12, 8, 14, 50).plusMinutes(i), c, c, c, c, 0));
        }
        return out;
    }

    @Test
    void settlementIsTheAverageOfTheLastThirtyMinuteClosesOnly() {
        // 14:50..15:40: closes rise by 1 a minute from 26000; window 15:00..15:29 -> 26010..26039, average 26024.5
        assertEquals(26024.5, ExpiryStudy.settlementAverage(bars(0, 50, 26000, 1)), 1e-9);
        // fewer than 25 minutes in the window: not trusted
        assertNull(ExpiryStudy.settlementAverage(bars(10, 30, 26000, 0)));
    }

    @Test
    void aBoughtCallIsValuedAtItsIntrinsicAtSettlementLessChargesAndExerciseStt() {
        ExpiryStudy.Scored s = ExpiryStudy.score("Buy 26000 CE (settles ~30.0)", 22.5, 2, 65, 26030, K);
        assertEquals(30, s.payoff(), 1e-9);
        double expected = (30 - 22.5) * 130 - K.option(true, 22.5, 130) - K.exercise(30, 65) * 2;
        assertEquals(expected, s.net(), 1e-6);
    }

    @Test
    void aSoldPutThatExpiresWorthlessKeepsThePremiumLessCharges() {
        ExpiryStudy.Scored s = ExpiryStudy.score("Sell 25900 PE (settles ~0.4)", 3.0, 1, 65, 26030, K);
        assertEquals(0, s.payoff(), 1e-9);
        assertEquals(3.0 * 65 - K.option(false, 3.0, 65), s.net(), 1e-6);
        assertNull(ExpiryStudy.score("Reversal 26000 2026-12-29", 1, 1, 65, 26000, K));
    }

    @Test
    void theReplayCutsLotsToCapitalAndSkipsEarlyEntries() {
        java.time.LocalDate d = java.time.LocalDate.of(2026, 12, 8);
        // buy 25800 CE at 120 (10 lots): ~7.8k a lot premium; sell 26000 PE at 75 (10 lots): 14% x 25930 x 65 ~ 2.36L a lot
        List<ExpiryStudy.Item> items = List.of(
                new ExpiryStudy.Item(d, d.atTime(15, 5), "Buy 25800 CE (settles ~130)", true, 25800, "CE", 120, 10, 25930),
                new ExpiryStudy.Item(d, d.atTime(15, 20), "Buy 25850 CE (settles ~80)", true, 25850, "CE", 70, 10, 25930),
                new ExpiryStudy.Item(d, d.atTime(15, 22), "Sell 26000 PE (settles ~70)", false, 26000, "PE", 75, 10, 25930));
        List<ExpiryStudy.Booked> all = ExpiryStudy.replay(items, 500_000, 0.14, 65, java.time.LocalTime.of(15, 0), K);
        assertEquals(10, all.get(0).lots());                       // 78k
        assertEquals(10, all.get(1).lots());                       // 46k, 124k used
        assertEquals(1, all.get(2).lots());                        // 376k left / 236k a lot -> 1 lot
        assertEquals("cut to capital", all.get(2).note());
        assertEquals((130 - 120) * 650 - K.option(true, 120, 650) - K.exercise(130, 65) * 10, all.get(0).net(), 1e-6);
        List<ExpiryStudy.Booked> late = ExpiryStudy.replay(items, 500_000, 0.14, 65, java.time.LocalTime.of(15, 15), K);
        assertEquals(0, late.get(0).lots());                       // 15:05 entry skipped
        assertEquals(10, late.get(1).lots());
    }

    @Test
    void buyOnlyWithinAWindowSkipsSellsAndOtherTimes() {
        java.time.LocalDate d = java.time.LocalDate.of(2026, 12, 8);
        List<ExpiryStudy.Item> items = List.of(
                new ExpiryStudy.Item(d, d.atTime(15, 5), "Buy 25800 CE (settles ~130)", true, 25800, "CE", 120, 10, 25930),
                new ExpiryStudy.Item(d, d.atTime(15, 12), "Sell 26000 PE (settles ~70)", false, 26000, "PE", 75, 10, 25930),
                new ExpiryStudy.Item(d, d.atTime(15, 14), "Buy 25850 CE (settles ~80)", true, 25850, "CE", 70, 10, 25930),
                new ExpiryStudy.Item(d, d.atTime(15, 25), "Buy 25900 CE (settles ~30)", true, 25900, "CE", 25, 10, 25930));
        List<ExpiryStudy.Booked> r = ExpiryStudy.replay(items, 500_000, 0.14, 65, java.time.LocalTime.of(15, 10), java.time.LocalTime.of(15, 20), true, K);
        assertEquals(List.of(0, 0, 10, 0), r.stream().map(ExpiryStudy.Booked::lots).toList());
        assertEquals("sell skipped (buy-only)", r.get(1).note());
    }
}
