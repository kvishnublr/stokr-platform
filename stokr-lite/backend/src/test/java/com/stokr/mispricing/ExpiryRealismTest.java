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
}
