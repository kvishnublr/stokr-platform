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
    void enterableOnlyUntilTheLastTradingDayBeforeTheRecordDate() {
        var a = BuybackCalculator.evaluate(220, 250, 0.3, null, LocalDate.of(2026, 12, 10), LocalDate.of(2026, 12, 15), null, null);
        assertEquals(true, a.get("enterable"));
        var b = BuybackCalculator.evaluate(220, 250, 0.3, null, LocalDate.of(2026, 12, 10), LocalDate.of(2026, 12, 8), null, null);
        assertEquals(false, b.get("enterable"));
    }

    @Test
    void buyDayIsTheTradingDayBeforeTheRecordDate() {
        // record date Monday 14 Dec 2026: buy on Friday 11 Dec, not Sunday
        assertEquals(LocalDate.of(2026, 12, 11), BuybackCalculator.buyBy(LocalDate.of(2026, 12, 14)));
        assertEquals(LocalDate.of(2026, 12, 7), BuybackCalculator.buyBy(LocalDate.of(2026, 12, 8)));
    }

    @Test
    void sellDayIsPayoutOrFourTradingDaysAfterClose() {
        // tender closes Friday 18 Dec: Mon 21, Tue 22, Wed 23, Thu 24
        assertEquals(LocalDate.of(2026, 12, 24), BuybackCalculator.sellDay(LocalDate.of(2026, 12, 18), null));
        // a payout on a Saturday rolls to Monday
        assertEquals(LocalDate.of(2026, 12, 21), BuybackCalculator.sellDay(LocalDate.of(2026, 12, 18), LocalDate.of(2026, 12, 19)));
    }

    @Test
    void entitlementIsTheFloorOfTheAcceptance() {
        assertEquals(0.4, BuybackCalculator.baseAcceptance(0.4, 0.2), 1e-9);
        assertEquals(0.6, BuybackCalculator.baseAcceptance(0.4, 0.6), 1e-9);
        assertEquals(0.30, BuybackCalculator.baseAcceptance(null, null), 1e-9);
        assertEquals(0.15, BuybackCalculator.floorAcceptance(null), 1e-9);
        var m = BuybackCalculator.evaluate(200, 250, null, null, LocalDate.of(2026, 12, 10), LocalDate.of(2026, 12, 15), null, null);
        assertEquals(true, m.get("acceptanceAssumed"));
        var w = (BuybackCalculator.Scenario) m.get("worst");
        assertEquals(0.15, w.acceptance(), 1e-9);
        assertEquals(0.20, w.dropPct(), 1e-9);
    }

    @Test
    void phaseFollowsTheDatesAndThePosition() {
        LocalDate rec = LocalDate.of(2026, 12, 14), sell = LocalDate.of(2026, 12, 24);
        assertEquals("BEFORE", BuybackCalculator.phase(LocalDate.of(2026, 12, 10), rec, sell, null));
        assertEquals("BUY_DAY", BuybackCalculator.phase(LocalDate.of(2026, 12, 11), rec, sell, null));
        assertEquals("MISSED", BuybackCalculator.phase(LocalDate.of(2026, 12, 14), rec, sell, null));
        assertEquals("HOLDING", BuybackCalculator.phase(LocalDate.of(2026, 12, 20), rec, sell, "OPEN"));
        assertEquals("SELL_DUE", BuybackCalculator.phase(LocalDate.of(2026, 12, 24), rec, sell, "OPEN"));
        assertEquals("SETTLED", BuybackCalculator.phase(LocalDate.of(2026, 12, 28), rec, sell, "SETTLED"));
        assertEquals("SKIPPED", BuybackCalculator.phase(LocalDate.of(2026, 12, 12), rec, sell, "SKIPPED"));
    }

    @Test
    void settleUsesTheActualExitPrice() {
        var s = BuybackCalculator.settle("x", 1000, 180, 250, 0.5, 171);
        assertEquals(500, s.accepted());
        assertEquals(500 * 70 - 500 * 9, s.gross(), 1e-6);
        assertEquals(0.05, s.dropPct(), 1e-9);
    }
}
