package com.stokr.mispricing;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class SpotFrozenTest {

    @Test
    void pausesOnlyAfterThreeMinutesWithoutAChange() {
        long t = 1_000_000;
        assertFalse(MispricingMonitor.spotFrozen(0, t));                       // nothing seen yet
        assertFalse(MispricingMonitor.spotFrozen(t, t + 179_999));
        assertTrue(MispricingMonitor.spotFrozen(t, t + 180_000));
    }
}
