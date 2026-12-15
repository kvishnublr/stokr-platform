package com.stokr.scoreboard;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class ScoreboardTest {

    private static final Scoreboard.Gate SIX = new Scoreboard.Gate("rule", 6, 6, "days");

    @Test
    void verdictNeedsEnoughEvidenceBeforeJudging() {
        assertEquals("NOT_STARTED", Scoreboard.verdict(false, false, SIX, true));
        assertEquals("COLLECTING", Scoreboard.verdict(true, false, new Scoreboard.Gate("r", 5, 6, "d"), true));
        assertEquals("COLLECTING", Scoreboard.verdict(true, false, new Scoreboard.Gate("r", 5, 6, "d"), false));
        assertEquals("PASSING", Scoreboard.verdict(true, false, SIX, true));
        assertEquals("FAILING", Scoreboard.verdict(true, false, SIX, false));
    }

    @Test
    void stuckWinsOverCollecting() {
        assertEquals("STUCK", Scoreboard.verdict(true, true, new Scoreboard.Gate("r", 0, 6, "d"), false));
    }

    @Test
    void annualReturnOnCapitalDays() {
        // 2,255 on 4.5 lakh for 25 days ≈ 7.3% a year
        assertEquals(7.32, Scoreboard.annual(2255, 450_000 * 25.0), 0.01);
        assertNull(Scoreboard.annual(100, 0));
    }
}
