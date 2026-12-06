package com.stokr.arbitrage;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** 21-Oct: condors / butterflies "bought" for a 5-30 pt net credit were stale-quote artefacts. */
class ConvexityArbSanityTest {
    @Test
    void creditCondorsAndFliesBeyondThreePointsAreDataErrors() {
        assertTrue(ArbSanity.implausibleEdge("CONDOR", 30.6));      // #289
        assertTrue(ArbSanity.implausibleEdge("BUTTERFLY", 11.45));  // #278
        assertTrue(ArbSanity.implausibleEdge("CONDOR", 5.45));      // #271
        assertFalse(ArbSanity.implausibleEdge("BUTTERFLY", 2.0));
        assertFalse(ArbSanity.implausibleEdge("IRON_CONDOR", 0.0));
    }
}
