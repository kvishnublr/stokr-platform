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
}
