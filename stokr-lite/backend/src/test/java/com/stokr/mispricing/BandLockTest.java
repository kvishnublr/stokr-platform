package com.stokr.mispricing;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.*;

class BandLockTest {

    static final OptionCosts K = OptionCosts.defaults();
    static final LocalDate D = LocalDate.of(2026, 12, 8);

    static Chain.Leg q(String s, double bid, double ask) {
        return new Chain.Leg(s, bid, ask, 9999, 9999);
    }

    /** Index 25930: 25800 call fair ~130, 26100 put fair ~170 -> the pair should cost ~300 for a 300-point gap. */
    static Chain chain(double callAsk, double putAsk) {
        TreeMap<Double, Chain.Strike> m = new TreeMap<>();
        m.put(25800.0, new Chain.Strike(25800, q("C25800", callAsk - 1, callAsk), q("P25800", 0.05, 0.1)));
        m.put(25900.0, new Chain.Strike(25900, q("C25900", 40, 41), q("P25900", 10, 11)));
        m.put(26100.0, new Chain.Strike(26100, q("C26100", 0.05, 0.1), q("P26100", putAsk - 1, putAsk)));
        return new Chain(LocalDateTime.of(D, java.time.LocalTime.of(15, 12)), 25930, null, D, List.of(new Chain.Expiry(D, 1e-5, m)), 65);
    }

    @Test
    void aPairCheaperThanTheGapAfterAllCostsIsFound() {
        Chain c = chain(126, 166);                      // pays 292 for a 300 gap
        List<Detection> d = Detectors.bandLocks(c, c.expiries().get(0), c.spot(), 100, K, 10);
        assertEquals(1, d.size());                       // 25900 call is only 30 below the index: not deep enough
        Detection t = d.get(0);
        assertEquals("Band 25800/26100", t.description());
        double expected = 8 * 650 - K.option(true, 126, 650) - K.option(true, 166, 650) - K.exercise(300, 65) * 10;
        assertEquals(expected, t.netTotal(), 0.01);
    }

    @Test
    void aFairlyPricedPairIsNotALock() {
        Chain c = chain(130.5, 170.5);                  // 301 for a 300 gap
        assertTrue(Detectors.bandLocks(c, c.expiries().get(0), c.spot(), 100, K, 10).isEmpty());
    }

    @Test
    void scoredAtSettlementInsideTheBandItPaysTheGapWhereverItSettles() {
        ExpiryStudy.Scored a = ExpiryStudy.scoreBand("Band 25800/26100", 126, 166, 2, 65, 25930.51, K);
        ExpiryStudy.Scored b = ExpiryStudy.scoreBand("Band 25800/26100", 126, 166, 2, 65, 25850, K);
        assertEquals(300, a.payoff(), 1e-9);
        assertEquals(300, b.payoff(), 1e-9);
        assertEquals(8 * 130 - K.option(true, 126, 130) - K.option(true, 166, 130), a.net() + a.exercise(), 1e-6);
        // exercise STT is on each leg's intrinsic: together always 0.15% of the 300 gap inside the band
        assertEquals(K.exercise(300, 65) * 2, a.exercise(), 1e-6);
        assertEquals(a.net(), b.net(), 1e-6);
    }

    @Test
    void theHistoryScanPicksTheBestPairPerMinute() {
        ExpiryStudy.BandQuote bq = ExpiryStudy.bestBand(Map.of(25800, 126.0, 25700, 229.0), Map.of(26100, 166.0, 26200, 270.0), 25930, 100, 65, K);
        assertNotNull(bq);
        assertEquals(25800, bq.kc());
        assertEquals(26100, bq.kp());
        assertNull(ExpiryStudy.bestBand(Map.of(25800, 131.0), Map.of(26100, 171.0), 25930, 100, 65, K));
    }

    @Test
    void theFloorHoldsForAnyCallStrikeBelowThePutStrikeWhereverItSettles() {
        // both strikes above the index (call out of the money): still pays at least the 100-point gap anywhere
        for (double settle : new double[]{25500, 25900, 26000, 26050, 26100, 26500}) {
            ExpiryStudy.Scored sc = ExpiryStudy.scoreBand("Band 26000/26100", 20, 75, 1, 65, settle, K);
            assertTrue(sc.payoff() >= 100 - 1e-9, "payoff at " + settle);
        }
        // with no distance rule the scan finds such a pair; with 100 points it does not
        assertNotNull(ExpiryStudy.bestBand(Map.of(26000, 20.0), Map.of(26100, 75.0), 25930, 0, 65, K));
        assertNull(ExpiryStudy.bestBand(Map.of(26000, 20.0), Map.of(26100, 75.0), 25930, 100, 65, K));
        // a put strike at or below the call strike has no floor and is never a pair
        assertNull(ExpiryStudy.bestBand(Map.of(26000, 1.0), Map.of(26000, 1.0), 25930, 0, 65, K));
    }
}
