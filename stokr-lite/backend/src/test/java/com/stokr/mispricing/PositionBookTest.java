package com.stokr.mispricing;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class PositionBookTest {

    static final OptionCosts K = OptionCosts.defaults();
    static final LocalDate EXP = LocalDate.of(2026, 12, 29);

    /** Reversal 26000, 2 lots: long future 26200, short call 520, long put 300 -> 26000-26200+520-300 = 20 pts locked. */
    static PositionBook.Position rev() {
        List<PositionBook.Leg> legs = List.of(new PositionBook.Leg("NIFTY26DECFUT", true, true, 26200),
                new PositionBook.Leg("NIFTY26DEC26000CE", false, false, 520), new PositionBook.Leg("NIFTY26DEC26000PE", true, false, 300));
        double hold = PositionBook.holdCash("REVERSAL", 26000, legs, 2, 65, K);
        return new PositionBook.Position(1, "CONVERSION", "REVERSAL", 26000, EXP, 2, 65, legs, LocalDateTime.of(2026, 12, 4, 10, 0), hold, hold, 140_000);
    }

    static PositionBook.Quote q(double bid, double ask) {
        return new PositionBook.Quote(bid, ask, 10_000, 10_000, 1000);
    }

    @Test
    void holdValueIsLockedPointsLessChargesAndExerciseStt() {
        PositionBook.Position p = rev();
        double gross = 20 * 130;
        assertTrue(p.holdCash() < gross && p.holdCash() > gross - 700, "hold " + p.holdCash());
    }

    @Test
    void unwindAtTheSameParityLosesTheSpreadAndChargesSoItIsNotTaken() {
        PositionBook.Position p = rev();
        // market moved 100 up, parity unchanged (C - P = F - K roughly), quoted with a 1-pt spread on each leg
        Map<String, PositionBook.Quote> m = Map.of("NIFTY26DECFUT", q(26299, 26300), "NIFTY26DEC26000CE", q(600, 601), "NIFTY26DEC26000PE", q(285, 286));
        PositionBook.Unwind u = PositionBook.unwind(p, m::get, K);
        assertNotNull(u);
        assertFalse(PositionBook.worthUnwinding(p, u, 200), "unwind " + u.net() + " hold " + p.holdCash());
    }

    @Test
    void whenTheGapFlipsTheUnwindBooksMoreThanHoldingAndFreesMargin() {
        PositionBook.Position p = rev();
        // now the call is cheap vs the put: buying the call back and selling the put/future earns far more than the 20 pts locked
        Map<String, PositionBook.Quote> m = Map.of("NIFTY26DECFUT", q(26200, 26201), "NIFTY26DEC26000CE", q(480, 481), "NIFTY26DEC26000PE", q(299, 300));
        PositionBook.Unwind u = PositionBook.unwind(p, m::get, K);
        // futures flat, call +39 (sold 520, buy back 481), put -1 (bought 300, sell 299) = 38 pts gross on 130 units
        assertEquals(38 * 130, u.net() + PositionBook.entryCharges(p, K) + exitChargesOf(p, u), 1);
        assertTrue(PositionBook.worthUnwinding(p, u, 200), "unwind " + u.net() + " hold " + p.holdCash());
        assertEquals(List.of(26200.0, 481.0, 299.0), u.exitPrices());
    }

    @Test
    void notEnoughSizeOrAMissingQuoteBlocksTheUnwind() {
        PositionBook.Position p = rev();
        Map<String, PositionBook.Quote> thin = Map.of("NIFTY26DECFUT", q(26200, 26201), "NIFTY26DEC26000CE", new PositionBook.Quote(480, 481, 10_000, 65, 1000),
                "NIFTY26DEC26000PE", q(299, 300));
        assertFalse(PositionBook.worthUnwinding(p, PositionBook.unwind(p, thin::get, K), 200));
        Map<String, PositionBook.Quote> missing = Map.of("NIFTY26DECFUT", q(26200, 26201), "NIFTY26DEC26000PE", q(299, 300));
        assertNull(PositionBook.unwind(p, missing::get, K));
    }

    static double exitChargesOf(PositionBook.Position p, PositionBook.Unwind u) {
        double c = 0;
        for (int i = 0; i < p.legs().size(); i++) {
            PositionBook.Leg l = p.legs().get(i);
            c += l.future() ? K.future(!l.buy(), u.exitPrices().get(i), 130) : K.option(!l.buy(), u.exitPrices().get(i), 130);
        }
        return c;
    }

    @Test
    void capitalRotationSwapsOnlyWhenTheNewTradeIsWorthMoreThanHolding() {
        PositionBook.Position p = rev();                                       // 2 lots, 140k margin, holds ~2.2k
        double hold = p.holdCash();
        java.util.Map<Long, PositionBook.Unwind> cheapExit = Map.of(1L, new PositionBook.Unwind(hold - 100, List.of(), 0, true));
        java.util.Map<Long, PositionBook.Unwind> dearExit = Map.of(1L, new PositionBook.Unwind(hold - 3000, List.of(), 0, true));
        // capital 140k: full. New trade pays 900 a lot, wants 3 lots, 70k a lot -> only 2 fit after freeing 140k
        PositionBook.Swap sw = PositionBook.bestSwap(List.of(p), cheapExit, 900, 3, 70_000, 140_000, 1000, 300);
        assertNotNull(sw);
        assertEquals(2, sw.lots());
        assertEquals(1800, sw.newNet(), 0.01);
        assertEquals(1700, sw.gain(), 0.01);                                   // -100 on the exit + 1800 new
        // closing costs 3000 against 1800 new: not worth it
        assertNull(PositionBook.bestSwap(List.of(p), dearExit, 900, 3, 70_000, 140_000, 1000, 300));
        // new trade below the minimum after sizing: no swap
        assertNull(PositionBook.bestSwap(List.of(p), cheapExit, 400, 2, 70_000, 140_000, 1000, 300));
        // no live unwind quote or too thin to close: no swap
        assertNull(PositionBook.bestSwap(List.of(p), Map.of(), 900, 3, 70_000, 140_000, 1000, 300));
        assertNull(PositionBook.bestSwap(List.of(p), Map.of(1L, new PositionBook.Unwind(hold, List.of(), 0, false)), 900, 3, 70_000, 140_000, 1000, 300));
    }

    @Test
    void cheapestToCutGivesUpLeastPerRupeeOfMargin() {
        PositionBook.Position a = rev();
        PositionBook.Position b = new PositionBook.Position(2, a.detector(), a.kind(), 25800, EXP, 2, 65, a.legs(), a.entryAt(), 900, 900, 140_000);
        LocalDate today = LocalDate.of(2026, 12, 15);
        // a gives up 2000 for 140k, b gives up 100 for the same margin: cut b
        Map<Long, PositionBook.Unwind> u = Map.of(1L, new PositionBook.Unwind(a.holdCash() - 2000, List.of(), 0, true),
                2L, new PositionBook.Unwind(800, List.of(), 0, true));
        assertEquals(2L, PositionBook.cheapestToCut(List.of(a, b), u, today).id());
        // no quote at size, or expiring today: nothing to cut
        assertNull(PositionBook.cheapestToCut(List.of(a), Map.of(1L, new PositionBook.Unwind(0, List.of(), 0, false)), today));
        assertNull(PositionBook.cheapestToCut(List.of(a), u, EXP));
    }

    @Test
    void velocityUnwindCapturesMostOfGainEarlyWithDaysLeft() {
        PositionBook.Position p = rev(); // holdCash = 20 * 130 = 2600
        LocalDate fiveDaysBefore = EXP.minusDays(5);
        // Unwind yields 2300 (netGain = -300 against 2600, wait -> let's give u.net() = 2300, holdCash = 2600)
        // Wait: 88.5% of holdCash captured (2300 / 2600), incremental gain is -300 (< 800 minGain)
        // Velocity rule locks 88.5% >= 85% with 5 days left >= 2 minDaysLeft
        PositionBook.Unwind fast = new PositionBook.Unwind(2300, List.of(26200.0, 500.0, 299.0), 0, true);
        assertFalse(PositionBook.worthUnwinding(p, fast, 800));
        assertTrue(PositionBook.worthUnwinding(p, fast, 800, fiveDaysBefore.atTime(11, 0), 0.04, 0.85, 2));
        // Inside last 1 day before expiry: no velocity early exit, hold to settlement
        assertFalse(PositionBook.worthUnwinding(p, fast, 800, EXP.minusDays(1).atTime(11, 0), 0.04, 0.85, 2));
    }
}
