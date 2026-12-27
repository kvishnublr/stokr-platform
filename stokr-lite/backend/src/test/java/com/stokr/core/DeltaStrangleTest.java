package com.stokr.core;

import com.stokr.core.backtest.BacktestConfig;
import com.stokr.core.backtest.BacktestResult;
import com.stokr.core.backtest.BacktestRunner;
import com.stokr.core.cost.CostModel;
import com.stokr.core.engine.ClosedTrade;
import com.stokr.core.market.SyntheticOptionModel;
import com.stokr.core.risk.RiskConfig;
import com.stokr.core.strategy.DeltaStrangleStrategy;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class DeltaStrangleTest {

    static final List<LocalDate> DAYS = FakeMarket.weekdays(LocalDate.of(2026, 1, 1), LocalDate.of(2026, 6, 30));

    static BacktestResult run(FakeMarket.Shape shape, Map<String, Object> params) {
        // trend days alternate up and down so the index stays at a realistic level
        FakeMarket fm = new FakeMarket().index("NIFTY_50", 25000, DAYS, d -> shape == FakeMarket.Shape.RANGE ? shape
                : (d.getDayOfMonth() % 2 == 0 ? FakeMarket.Shape.TREND_UP : FakeMarket.Shape.TREND_DOWN), 5).flatVix(DAYS, 13);
        return new BacktestRunner(fm, new SyntheticOptionModel(), CostModel.zerodha2026())
                .run(new BacktestConfig(DeltaStrangleStrategy.ID, params, LocalDate.of(2026, 3, 2), LocalDate.of(2026, 6, 30),
                        new RiskConfig(500_000, 0.10, 0.10, 0.2, 0.5, 2, 3, true, 0.065), 1, false));
    }

    @Test
    void sellsBothSidesNearFifteenDeltaAndIsFlatBeforeTheClose() {
        BacktestResult r = run(FakeMarket.Shape.RANGE, Map.of());
        assertTrue(r.trades().size() > 20, "trades " + r.trades().size() + " notes " + r.notes());
        for (ClosedTrade t : r.trades()) {
            assertEquals(4, t.legs().size(), "protective wings are mandatory");
            assertTrue(Math.abs(((Number) t.meta().get("callDelta")).doubleValue()) <= 0.15 + 1e-9);
            assertTrue(Math.abs(((Number) t.meta().get("putDelta")).doubleValue()) <= 0.15 + 1e-9);
            assertTrue(Math.abs(((Number) t.meta().get("callDelta")).doubleValue()) > 0.05, "near, not far: " + t.meta());
            assertFalse(t.exitTime().toLocalTime().isAfter(LocalTime.of(15, 15)));
            assertEquals(t.entryTime().toLocalDate(), t.exitTime().toLocalDate());
        }
    }

    @Test
    void aTrendingDayRollsTheStrangle() {
        BacktestResult r = run(FakeMarket.Shape.TREND_UP, Map.of());
        assertTrue(r.trades().stream().anyMatch(t -> "ROLL".equals(t.exitReason())), "some rolls expected: " + r.notes() + " "
                + r.trades().stream().map(ClosedTrade::exitReason).distinct().toList());
        assertTrue(r.trades().stream().allMatch(t -> ((Number) t.meta().get("roll")).intValue() <= 2));
    }

    @Test
    void protectiveWingsDefineRiskWithFourLegs() {
        BacktestResult r = run(FakeMarket.Shape.RANGE, Map.of("wingSteps", 8));
        assertTrue(r.trades().size() > 15, "winged trades " + r.trades().size() + " notes " + r.notes());
        for (ClosedTrade t : r.trades()) {
            assertEquals(4, t.legs().size());
        }
    }

    @Test
    void wingsCannotBeSwitchedOff() {
        BacktestResult r = run(FakeMarket.Shape.RANGE, Map.of("wingSteps", 0));
        assertFalse(r.trades().isEmpty());
        for (ClosedTrade t : r.trades()) assertEquals(4, t.legs().size(), "wingSteps 0 must still trade with wings");
    }

    @Test
    void wideWingExceedingWorstCaseCapExplainsCapInNote() {
        BacktestResult r = run(FakeMarket.Shape.RANGE, Map.of("wingSteps", 12));
        assertEquals(0, r.trades().size());
        assertTrue(r.notes().stream().anyMatch(n -> n.contains("worst-case wing loss")),
                "expected worst-case cap note, got: " + r.notes());
    }

    @Test
    void vixFiltersSkipOutOfRangeDays() {
        BacktestResult low = run(FakeMarket.Shape.RANGE, Map.of("minVix", 15.0));
        assertEquals(0, low.trades().size());
        assertTrue(low.notes().stream().anyMatch(n -> n.contains("below minVix")));

        BacktestResult high = run(FakeMarket.Shape.RANGE, Map.of("maxVix", 11.0));
        assertEquals(0, high.trades().size());
        assertTrue(high.notes().stream().anyMatch(n -> n.contains("above maxVix")));
    }

    @Test
    void gapFilterSkipsLargeOpeningGaps() {
        FakeMarket fm = new FakeMarket().index("NIFTY_50", 25000, DAYS, d -> FakeMarket.Shape.GAP_UP, 5).flatVix(DAYS, 13);
        BacktestResult gap = new BacktestRunner(fm, new SyntheticOptionModel(), CostModel.zerodha2026())
                .run(new BacktestConfig(DeltaStrangleStrategy.ID, Map.of("maxGapPct", 0.5),
                        LocalDate.of(2026, 3, 2), LocalDate.of(2026, 6, 30),
                        new RiskConfig(500_000, 0.10, 0.10, 0.2, 0.5, 2, 3, true, 0.065), 1, false));
        assertEquals(0, gap.trades().size());
        assertTrue(gap.notes().stream().anyMatch(n -> n.contains("exceeds maxGapPct")), "notes: " + gap.notes());
    }
}
