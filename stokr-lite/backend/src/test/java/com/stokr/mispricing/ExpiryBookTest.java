package com.stokr.mispricing;

import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.time.LocalTime;

import static org.junit.jupiter.api.Assertions.*;

class ExpiryBookTest {

    static final OptionCosts K = OptionCosts.defaults();
    static final ExpiryBook.Rules R = new ExpiryBook.Rules(LocalTime.of(15, 10), LocalTime.of(15, 20), 500_000, 650, 5000);

    static ExpiryBook.Candidate c(int min, boolean buy, int strike, String type, double price, int lots) {
        return new ExpiryBook.Candidate(1L, LocalDateTime.of(2026, 12, 15, 15, min), "NIFTY" + strike + type, buy, strike, type, price, lots, 65, 26000.0);
    }

    @Test
    void onlyTheWindowAndTheFirstSightingOfEachOptionCount() {
        ExpiryBook.DayState st = new ExpiryBook.DayState();
        assertNull(ExpiryBook.decide(R, st, c(9, true, 26100, "PE", 100, 10), K));    // before 15:10
        assertNull(ExpiryBook.decide(R, st, c(20, true, 26100, "PE", 100, 10), K));   // 15:20 is outside [15:10, 15:20)
        assertEquals("OPEN", ExpiryBook.decide(R, st, c(10, true, 26100, "PE", 100, 10), K).status());
        assertNull(ExpiryBook.decide(R, st, c(11, true, 26100, "PE", 95, 10), K));    // same option again
    }

    @Test
    void sellsAreSkippedAndTheBookStaysBalanced() {
        ExpiryBook.DayState st = new ExpiryBook.DayState();
        assertEquals("sell signal (book buys only)", ExpiryBook.decide(R, st, c(10, false, 25900, "CE", 100, 10), K).note());
        ExpiryBook.Decision a = ExpiryBook.decide(R, st, c(10, true, 26100, "PE", 100, 10), K);
        assertEquals(10, a.lots());                                    // -650/pt: at the cap
        ExpiryBook.Decision b = ExpiryBook.decide(R, st, c(11, true, 26150, "PE", 150, 10), K);
        assertEquals("SKIPPED", b.status());
        assertEquals("book already leans this way", b.note());
        ExpiryBook.Decision call = ExpiryBook.decide(R, st, c(12, true, 25900, "CE", 100, 10), K);
        assertEquals(10, call.lots());                                 // brings it back to zero
        assertEquals(0, st.exposure, 1e-9);
    }

    @Test
    void capitalAndTheLossStopLimitEntries() {
        ExpiryBook.DayState st = new ExpiryBook.DayState();
        ExpiryBook.Rules small = new ExpiryBook.Rules(LocalTime.of(15, 10), LocalTime.of(15, 20), 30_000, 100_000, 5000);
        ExpiryBook.Decision a = ExpiryBook.decide(small, st, c(10, true, 26100, "PE", 100, 10), K);
        assertEquals(4, a.lots());                                     // 6,500 + charges a lot: 4 fit in 30,000
        assertEquals("cut to capital", a.note());
        assertEquals("no capital left", ExpiryBook.decide(small, st, c(11, true, 25900, "CE", 100, 10), K).note());
        st.stopped = true;
        assertEquals("loss limit reached: no new entries today", ExpiryBook.decide(small, st, c(12, true, 26000, "PE", 1, 10), K).note());
    }

    @Test
    void theWorstCaseGuardCutsLotsSoNoSettlementLosesMoreThanTheLimit() {
        // an at-the-money call bought at 40 with nothing else held: below the strike it is worth 0, so each lot can lose 2,600
        var c = new ExpiryBook.Candidate(1L, LocalDateTime.of(2026, 12, 15, 15, 12), "X", true, 26000, "CE", 40, 10, 65, 26000.0);
        assertEquals(0, ExpiryBook.guardLots(new java.util.ArrayList<>(), c, 26000, K, 2000, 200));
        assertEquals(2, ExpiryBook.guardLots(new java.util.ArrayList<>(), c, 26000, K, 6000, 200));
        // a put at 26100 already held makes a band: the pair pays at least 100 wherever it settles, so the call fits
        java.util.List<double[]> held = new java.util.ArrayList<>();
        held.add(new double[]{26100, 0, 60, 2, 65});
        var call = new ExpiryBook.Candidate(1L, LocalDateTime.of(2026, 12, 15, 15, 12), "X", true, 26000, "CE", 38, 2, 65, 26050.0);
        assertEquals(2, ExpiryBook.guardLots(held, call, 26050, K, 2000, 200));
    }

    @Test
    void onlySensexTradesWhileGlobalSwitchIsOff() {
        ExpiryBook b = new ExpiryBook(null, null, null, null);
        org.junit.jupiter.api.Assertions.assertTrue(b.on("SENSEX"));
        org.junit.jupiter.api.Assertions.assertTrue(b.on("sensex"));
        org.junit.jupiter.api.Assertions.assertFalse(b.on("NIFTY"));
        org.junit.jupiter.api.Assertions.assertFalse(b.on("BANKEX"));
        org.junit.jupiter.api.Assertions.assertFalse(b.plausibleRange, "strict: fixed range guard");
        org.junit.jupiter.api.Assertions.assertEquals(0.02, b.minEdgePct, 1e-9);
        b.onFor = "";
        org.junit.jupiter.api.Assertions.assertFalse(b.on("SENSEX"));
    }
}
