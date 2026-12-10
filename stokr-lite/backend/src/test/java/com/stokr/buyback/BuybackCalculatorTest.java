package com.stokr.buyback;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.*;

class BuybackCalculatorTest {

    @Test
    void staysUnderTheSmallShareholderLimit() {
        int n = BuybackCalculator.shares(220);
        assertTrue(n * 220 <= 200_000);
        assertTrue((n + 1) * 220 > 199_000);
    }

    @Test
    void fullAcceptanceEarnsThePremiumLessChargesAndShortTermTax() {
        // 900 shares at 220, all accepted at 250: gross 27,000
        var s = BuybackCalculator.scenario("x", 900, 220, 250, 1.0, 0);
        assertEquals(27_000, s.gross(), 1e-6);
        assertTrue(s.charges() > 400 && s.charges() < 500, "charges " + s.charges());
        assertEquals((s.gross() - s.charges()) * 0.20, s.tax(), 0.02);
        assertEquals(s.gross() - s.charges() - s.tax(), s.net(), 0.02);
    }

    @Test
    void lowAcceptanceAndAFallAfterwardsCanLose() {
        var s = BuybackCalculator.scenario("x", 900, 220, 250, 0.2, 0.10);
        // 180 accepted (+5,400), 720 sold 22 lower (-15,840): a loss, and no tax on a loss
        assertEquals(180, s.accepted());
        assertTrue(s.net() < 0);
        assertEquals(0, s.tax(), 1e-9);
    }

    @Test
    void enterableOnlyBeforeTheRecordDate() {
        var a = BuybackCalculator.evaluate(220, 250, 0.3, null, LocalDate.of(2026, 12, 10), LocalDate.of(2026, 12, 15), null);
        assertEquals(true, a.get("enterable"));
        var b = BuybackCalculator.evaluate(220, 250, 0.3, null, LocalDate.of(2026, 12, 10), LocalDate.of(2026, 12, 8), null);
        assertEquals(false, b.get("enterable"));
    }
}
