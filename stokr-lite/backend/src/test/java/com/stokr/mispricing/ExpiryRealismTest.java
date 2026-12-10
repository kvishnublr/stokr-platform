package com.stokr.mispricing;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ExpiryRealismTest {

    static final OptionCosts K = OptionCosts.defaults();
    static final ExpiryRealism.Strict S = ExpiryRealism.Strict.defaults();

    @Test
    void deepInTheMoneyIsSkipped() {
        // 26600 PE with the index projected at 25,938: 662 points in the money
        var m = new ExpiryRealism.Market(650, 657.75, 200L, 5, 669.5);
        assertTrue(ExpiryRealism.screen(S, 26600, "PE", 25938, m, 65, K).reason().startsWith("deep in the money"));
    }

    @Test
    void theEdgeMustBeatTheSpreadAfterPayingIt() {
        // 18.20 ask, 0.20 spread, worth ~19.5: paid 18.30, edge 1.2 < 3 x 0.20? no, 1.2 >= 0.6, and >= 2% of price: passes
        var ok = ExpiryRealism.screen(S, 25950, "PE", 25930, new ExpiryRealism.Market(18.0, 18.2, 200L, 10, 19.5), 65, K);
        assertNull(ok.reason(), String.valueOf(ok.reason()));
        assertEquals(18.2 + 0.05 + 0.05, ok.fill(), 1e-9);
        assertEquals(5, ok.maxLots());                       // half the 10 lots shown
        // the same option worth only 18.6: edge after paying the spread is too thin
        var thin = ExpiryRealism.screen(S, 25950, "PE", 25930, new ExpiryRealism.Market(18.0, 18.2, 200L, 10, 18.6), 65, K);
        assertNotNull(thin.reason());
    }

    @Test
    void wideOrStaleQuotesAndTinyDepthAreSkipped() {
        assertTrue(ExpiryRealism.screen(S, 25900, "CE", 25930, new ExpiryRealism.Market(28, 31, 200L, 10, 40), 65, K).reason().startsWith("spread"));
        assertTrue(ExpiryRealism.screen(S, 25900, "CE", 25930, new ExpiryRealism.Market(30.5, 30.6, 3500L, 10, 40), 65, K).reason().startsWith("quote"));
        assertTrue(ExpiryRealism.screen(S, 25900, "CE", 25930, new ExpiryRealism.Market(30.5, 30.6, 200L, 1, 40), 65, K).reason().startsWith("too little"));
    }

    @Test
    void eachPositionIsCappedInRupees() {
        // 250-point in-the-money call at ~260: about 17k a lot, so at most 4 lots under 75k
        var r = ExpiryRealism.screen(S, 25680, "CE", 25930, new ExpiryRealism.Market(259.5, 259.8, 200L, 10, 268), 65, K);
        assertNull(r.reason(), String.valueOf(r.reason()));
        assertEquals(4, r.maxLots());
    }

    static final ExpiryRealism.Strict ITM = new ExpiryRealism.Strict(200_000, 75_000, 100_000, 0.01, 0.20, 3_000, 3, 0.02, 0.5, 0.05, 0.001, true, 0.10);

    @Test
    void onlyOptionsAlreadyInTheMoneyAndTheEdgeIsTheirInTheMoneyValue() {
        // SENSEX 10 Dec: 84000 CE at 5.45 with the projection at 83,920: out of the money, a bet on movement
        var otm = ExpiryRealism.screen(ITM, 84000, "CE", 83920, new ExpiryRealism.Market(5.40, 5.45, 200L, 20, 12, 75), 20, K);
        assertTrue(otm.reason().startsWith("out of the money"), otm.reason());
        // 83900 CE only 20 points in: below 0.1% of the index (84 points)
        var shallow = ExpiryRealism.screen(ITM, 83900, "CE", 83920, new ExpiryRealism.Market(35.1, 35.2, 200L, 20, 40, 75), 20, K);
        assertTrue(shallow.reason().startsWith("only"), shallow.reason());
        // 26450 PE 517 points in the money bought at 503.6: edge measured against 517, not time value
        var deep = ExpiryRealism.screen(ITM, 26450, "PE", 25933, new ExpiryRealism.Market(501.95, 503.6, 200L, 2, 520, 20), 65, K);
        assertNull(deep.reason(), String.valueOf(deep.reason()));
        assertEquals(517 - deep.fill(), deep.edge(), 1e-9);
    }

    @Test
    void theRelativeGuardLimitsLossToAShareOfCapitalWithinThreeSd() {
        // a lone deep put (1 lot at 504.48, about 32,800 of capital, 12.5 points under its value): a 60-point rise
        // (3 x 20) costs about 3,140, 9.6% of the capital -> refused at 5%, allowed at 15%
        var put = new ExpiryBook.Candidate(1L, java.time.LocalDateTime.of(2026, 12, 8, 15, 14), "X", true, 26450, "PE", 504.48, 1, 65, 25933.0);
        assertEquals(0, ExpiryBook.guardLots(new java.util.ArrayList<>(), put, 25933, K, 100_000, 200, 0.05, 20));
        assertEquals(1, ExpiryBook.guardLots(new java.util.ArrayList<>(), put, 25933, K, 100_000, 200, 0.15, 20));
    }
}
