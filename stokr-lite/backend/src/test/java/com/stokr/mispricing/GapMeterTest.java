package com.stokr.mispricing;

import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class GapMeterTest {

    @Test
    void readsTheFutureAgainstTheOptionsForward() {
        Chain.Expiry e = DetectorsTest.fairExpiry(26000, 0.12, 5 / 365.0, 0.5, 25700, 26300);
        // future 8 points below the forward the options imply
        Chain c = new Chain(DetectorsTest.NOW, 25980, new Chain.Leg("FUT", 25991.5, 25992.5, 650, 650), DetectorsTest.EXP, List.of(e), 65);
        GapMeter.Reading r = GapMeter.read(c, DetectorsTest.R);
        assertNotNull(r);
        assertEquals(8, r.mid(), 0.2);
        assertTrue(r.bestExec() < r.mid() && r.bestExec() > 6, "exec " + r.bestExec()); // pays the spreads
        assertEquals(12, r.strikes()); // 25700..26250 within 300 of 25992
    }

    @Test
    void closesAMinuteWhenTheClockMoves() {
        GapMeter g = new GapMeter();
        GapMeter.Reading a = new GapMeter.Reading(6, 4, 10, 26000, DetectorsTest.EXP, 5), b = new GapMeter.Reading(8, 5, 10, 26002, DetectorsTest.EXP, 5);
        LocalDateTime t = LocalDateTime.of(2026, 12, 3, 11, 0, 5);
        assertNull(g.add(t, a, 25990));
        assertNull(g.add(t.plusSeconds(30), b, 25992));
        GapMeter.Minute m = g.add(t.plusSeconds(60), a, 25990);
        assertNotNull(m);
        assertEquals(7, m.mid(), 1e-9);
        assertEquals(5, m.bestExec(), 1e-9);
        assertEquals(1, g.today().size());
    }
}
