package com.stokr.arbitrage;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** A failed Kite spot fetch must never fall back to an old or invented price while the market is open. */
class SpotFallbackTest {
    private static final long NOW = 1_000_000_000_000L;

    @Test
    void recentPriceIsUsable() {
        assertTrue(ZerodhaSpotPriceFetcher.usable(23050.0, NOW - 60_000, NOW, true));
    }

    @Test
    void oldOrMissingPriceIsNotUsableDuringMarketHours() {
        assertFalse(ZerodhaSpotPriceFetcher.usable(23050.0, NOW - 3_600_000, NOW, true));
        assertFalse(ZerodhaSpotPriceFetcher.usable(null, null, NOW, true));
        assertFalse(ZerodhaSpotPriceFetcher.usable(0.0, NOW, NOW, true));
    }

    @Test
    void afterHoursTheLastPriceIsTheClose() {
        assertTrue(ZerodhaSpotPriceFetcher.usable(23050.0, NOW - 3_600_000, NOW, false));
    }
}
