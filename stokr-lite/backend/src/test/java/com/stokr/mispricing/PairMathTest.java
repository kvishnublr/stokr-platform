package com.stokr.mispricing;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class PairMathTest {

    static final OptionCosts K = OptionCosts.defaults();

    static PairMath.Leg leg(int k, String t, double... priceQty) {
        java.util.ArrayList<PairMath.Level> l = new java.util.ArrayList<>();
        for (int i = 0; i < priceQty.length; i += 2) l.add(new PairMath.Level(priceQty[i], (long) priceQty[i + 1]));
        return new PairMath.Leg(t + k, k, t, l);
    }

    @Test
    void payoffNeverBelowTheGap() {
        for (double s = 25000; s <= 27000; s += 50) assertTrue(PairMath.payoff(s, 25750, 26050) >= 300 - 1e-9);
        assertEquals(300, PairMath.payoff(25900, 25750, 26050), 1e-9);
        assertEquals(500, PairMath.payoff(26250, 25750, 26050), 1e-9);
    }

    @Test
    void fillWalksTheDepthAndRefusesThinBooks() {
        List<PairMath.Level> a = List.of(new PairMath.Level(100, 30), new PairMath.Level(101, 100));
        assertEquals((100 * 30 + 101 * 35) / 65.0, PairMath.fill(a, 65), 1e-9);
        assertTrue(Double.isNaN(PairMath.fill(List.of(new PairMath.Level(100, 30)), 65)));
    }

    @Test
    void floorNetMatchesTheLabExample() {
        // C25750 + P26050 bought for 293.25 points in total: (300 - 293.25) x 65 = 438.75 minus charges and exercise STT
        double net = PairMath.floorNet(K, 25750, 26050, 150, 143.25, 65);
        assertTrue(net > 300 && net < 438.75, "net " + net);
        // settled outside the strikes pays more
        assertTrue(PairMath.settledNet(K, 26300, 25750, 26050, 150, 143.25, 65) > net);
    }

    @Test
    void selectsOnlyProfitableDeepPairsWithinCashAndDepth() {
        double spot = 25900;
        List<PairMath.Leg> calls = List.of(leg(25750, "CE", 150, 65), leg(25850, "CE", 60, 650));   // 25850 is only 50 ITM
        List<PairMath.Leg> puts = List.of(leg(26050, "PE", 143.25, 130), leg(26100, "PE", 210, 650)); // 26100 pair costs too much
        Set<String> seen = new HashSet<>();
        List<PairMath.Pair> p = PairMath.select(spot, calls, puts, 65, 100, 100, K, seen, 200000);
        assertEquals(1, p.size());
        assertEquals("25750/26050", p.get(0).key());
        // the call's single lot of depth is used up: a second pair on the same call cannot fill this minute
        seen.add(p.get(0).key());
        assertTrue(PairMath.select(spot, calls, puts, 65, 100, 100, K, seen, 200000).isEmpty());
        // not enough cash left
        assertTrue(PairMath.select(spot, calls, puts, 65, 100, 100, K, new HashSet<>(), 10000).isEmpty());
    }

    @Test
    void sensexLotAndWiderStrikes() {
        double spot = 85000;
        List<PairMath.Leg> calls = List.of(leg(84600, "CE", 401, 100));
        List<PairMath.Leg> puts = List.of(leg(85400, "PE", 387, 100));
        List<PairMath.Pair> p = PairMath.select(spot, calls, puts, 20, 300, 100, K, new HashSet<>(), 200000);
        assertEquals(1, p.size());
        assertEquals(800, p.get(0).gap());
        assertEquals(12, p.get(0).edgePoints(), 1e-9);
        // 7 points of edge on a 20-unit lot (Rs 140 before charges) is below the Rs 100 floor after charges
        assertTrue(PairMath.select(spot, calls, List.of(leg(85400, "PE", 392, 100)), 20, 300, 100, K, new HashSet<>(), 200000).isEmpty());
    }
}
