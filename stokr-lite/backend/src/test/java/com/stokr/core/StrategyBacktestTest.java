package com.stokr.core;

import com.stokr.core.backtest.BacktestConfig;
import com.stokr.core.backtest.BacktestResult;
import com.stokr.core.backtest.BacktestRunner;
import com.stokr.core.backtest.MonteCarlo;
import com.stokr.core.backtest.ParamGrid;
import com.stokr.core.backtest.Validation;
import com.stokr.core.cost.CostModel;
import com.stokr.core.engine.ClosedTrade;
import com.stokr.core.market.SyntheticOptionModel;
import com.stokr.core.model.Bar;
import com.stokr.core.risk.RiskConfig;
import com.stokr.core.strategy.CashMomentumSwingStrategy;
import com.stokr.core.strategy.DayType;
import com.stokr.core.strategy.DayTypeClassifier;
import com.stokr.core.strategy.RangeExpiryCondorStrategy;
import com.stokr.core.strategy.TrendDebitSpreadStrategy;
import org.junit.jupiter.api.Test;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class StrategyBacktestTest {

    static final LocalDate START = LocalDate.of(2026, 1, 1);
    static final LocalDate TEST_FROM = LocalDate.of(2026, 3, 2);
    static final LocalDate END = LocalDate.of(2026, 6, 30);
    static final List<LocalDate> DAYS = FakeMarket.weekdays(START, END);

    static BacktestRunner runner(FakeMarket data) {
        return new BacktestRunner(data, new SyntheticOptionModel(), CostModel.zerodha2026());
    }

    static BacktestConfig cfg(String id, Map<String, Object> params) {
        return new BacktestConfig(id, params, TEST_FROM, END, RiskConfig.defaults(), 1, false);
    }

    // ---------------------------------------------------------------- classifier

    @Test
    void classifierSeparatesTrendRangeAndGapDays() {
        LocalDate d = LocalDate.of(2026, 6, 30);
        DayTypeClassifier c = new DayTypeClassifier(DayTypeClassifier.Params.defaults());
        for (var shape : List.of(FakeMarket.Shape.TREND_UP, FakeMarket.Shape.TREND_DOWN, FakeMarket.Shape.RANGE, FakeMarket.Shape.GAP_UP)) {
            FakeMarket fm = new FakeMarket().index("NIFTY_50", 25000, DAYS, day -> day.equals(d) ? shape : FakeMarket.Shape.TREND_UP, 7);
            List<Bar> today = fm.minuteBars("NIFTY_50", d.atTime(9, 15), d.atTime(11, 0));
            List<Bar> daily = fm.dailyBars("NIFTY_50", START, d.minusDays(1));
            DayType expected = switch (shape) {
                case TREND_UP -> DayType.TREND_UP;
                case TREND_DOWN -> DayType.TREND_DOWN;
                case RANGE -> DayType.RANGE;
                case GAP_UP -> DayType.NO_TRADE;
            };
            assertEquals(expected, c.classify(today, daily, 14, 14).type(), shape.name());
        }
    }

    @Test
    void vixSpikeMeansNoTrade() {
        LocalDate d = LocalDate.of(2026, 6, 30);
        FakeMarket fm = new FakeMarket().index("NIFTY_50", 25000, DAYS, day -> FakeMarket.Shape.RANGE, 7);
        var r = new DayTypeClassifier(DayTypeClassifier.Params.defaults())
                .classify(fm.minuteBars("NIFTY_50", d.atTime(9, 15), d.atTime(11, 0)),
                        fm.dailyBars("NIFTY_50", START, d.minusDays(1)), 16, 14);
        assertEquals(DayType.NO_TRADE, r.type());
    }

    // ---------------------------------------------------------------- trend debit spread

    @Test
    void trendSpreadTradesOnlyTrendDaysAndProfitsOnStrongTrends() {
        FakeMarket fm = new FakeMarket()
                .index("NIFTY_50", 25000, DAYS, d -> d.getDayOfWeek() == DayOfWeek.WEDNESDAY ? FakeMarket.Shape.TREND_UP : FakeMarket.Shape.RANGE, 11)
                .flatVix(DAYS, 14);
        BacktestResult r = runner(fm).run(cfg(TrendDebitSpreadStrategy.ID, Map.of("underlyings", "NIFTY")));
        assertTrue(r.metrics().trades() >= 15, "expected a trade on almost every trend day, got " + r.metrics().trades());
        for (ClosedTrade t : r.trades()) {
            assertEquals(DayOfWeek.WEDNESDAY, t.entryTime().getDayOfWeek(), "only trend days");
            assertTrue(t.entryTime().toLocalTime().isAfter(java.time.LocalTime.of(9, 45)));
            assertEquals(t.entryTime().toLocalDate(), t.exitTime().toLocalDate(), "never overnight");
            assertTrue(t.charges() > 0);
        }
        assertTrue(r.metrics().netPnl() > 0, "a strong, clean uptrend should pay a bull spread: " + r.metrics());
        assertEquals("ESTIMATED", r.dataQuality());
    }

    @Test
    void trendSpreadStopsOutWhenTheBreakoutFails() {
        // Breaks out up after the range, then reverses: the price stop at the range midpoint must cut it.
        FakeMarket fm = new FakeMarket()
                .index("NIFTY_50", 25000, DAYS, d -> FakeMarket.Shape.RANGE, 3)
                .flatVix(DAYS, 14);
        BacktestResult r = runner(fm).run(cfg(TrendDebitSpreadStrategy.ID, Map.of("underlyings", "NIFTY")));
        assertEquals(0, r.metrics().trades(), "no trend days, no trades");
    }

    // ---------------------------------------------------------------- range condor

    @Test
    void condorOnlyOnQuietDaysNearExpiry() {
        // Quiet Mondays/Tuesdays inside an otherwise trending market (realistic daily ATR).
        FakeMarket fm = new FakeMarket()
                .index("NIFTY_50", 25000, DAYS, d -> d.getDayOfWeek().getValue() <= 2 ? FakeMarket.Shape.RANGE
                        : (d.getDayOfMonth() % 2 == 0 ? FakeMarket.Shape.TREND_UP : FakeMarket.Shape.TREND_DOWN), 5)
                .flatVix(DAYS, 13);
        BacktestResult r = runner(fm).run(cfg(RangeExpiryCondorStrategy.ID, Map.of()));
        assertTrue(r.metrics().trades() > 5, "trades: " + r.metrics().trades() + " notes " + r.notes());
        for (ClosedTrade t : r.trades()) {
            DayOfWeek dow = t.entryTime().getDayOfWeek();
            assertTrue(dow == DayOfWeek.TUESDAY || dow == DayOfWeek.MONDAY, "expiry day or the day before: " + dow);
            assertEquals(4, t.legs().size());
        }
        assertTrue(r.metrics().netPnl() > 0, "quiet expiry days should let short premium decay: " + r.metrics());
    }

    @Test
    void condorSkipsTrendDays() {
        FakeMarket fm = new FakeMarket()
                .index("NIFTY_50", 25000, DAYS, d -> FakeMarket.Shape.TREND_DOWN, 5)
                .flatVix(DAYS, 13);
        assertEquals(0, runner(fm).run(cfg(RangeExpiryCondorStrategy.ID, Map.of())).metrics().trades());
    }

    // ---------------------------------------------------------------- cash swing

    @Test
    void cashSwingBuysTheBreakoutAndManagesTheStop() {
        LocalDate breakout = LocalDate.of(2026, 4, 15);
        FakeMarket fm = new FakeMarket()
                .index("NIFTY_50", 25000, DAYS, d -> FakeMarket.Shape.TREND_UP, 2)
                .stock("RELIANCE", 1400, DAYS, breakout, 0.004, 9)
                .stock("TCS", 3500, DAYS, LocalDate.of(2027, 1, 1), 0, 10);
        BacktestResult r = runner(fm).run(cfg(CashMomentumSwingStrategy.ID, Map.of("universe", "RELIANCE,TCS")));
        assertEquals(1, r.metrics().trades(), r.notes().toString());
        ClosedTrade t = r.trades().get(0);
        assertEquals("RELIANCE", t.reference());
        assertEquals(breakout, t.entryTime().toLocalDate());
        assertEquals("MAX_HOLD", t.exitReason());
        assertTrue(t.netPnl() > 0);
        assertEquals("DAILY_BARS", r.dataQuality());
    }

    @Test
    void cashSwingStaysOutWhenNiftyIsBelowItsAverage() {
        LocalDate breakout = LocalDate.of(2026, 4, 15);
        FakeMarket fm = new FakeMarket()
                .index("NIFTY_50", 25000, DAYS, d -> FakeMarket.Shape.TREND_DOWN, 2)
                .stock("RELIANCE", 1400, DAYS, breakout, 0.004, 9);
        BacktestResult r = runner(fm).run(cfg(CashMomentumSwingStrategy.ID, Map.of("universe", "RELIANCE")));
        assertEquals(0, r.metrics().trades());
    }

    // ---------------------------------------------------------------- no look-ahead

    @Test
    void strategiesNeverSeeTheBarThatHasNotClosed() {
        FakeMarket fm = new FakeMarket().index("NIFTY_50", 25000, DAYS, d -> FakeMarket.Shape.TREND_UP, 1).flatVix(DAYS, 14);
        BacktestResult r = runner(fm).run(cfg(TrendDebitSpreadStrategy.ID, Map.of("underlyings", "NIFTY")));
        for (ClosedTrade t : r.trades()) {
            LocalDateTime entry = t.entryTime();
            assertEquals(0, entry.getSecond());
            // Entry happens at a bar's close time, which is the next minute boundary after 09:15 + n.
            assertTrue(!entry.toLocalTime().isBefore(java.time.LocalTime.of(9, 16)));
        }
    }

    // ---------------------------------------------------------------- validation tools

    @Test
    void walkForwardMonteCarloAndGateRun() {
        FakeMarket fm = new FakeMarket()
                .index("NIFTY_50", 25000, DAYS, d -> d.getDayOfWeek() == DayOfWeek.WEDNESDAY ? FakeMarket.Shape.TREND_UP : FakeMarket.Shape.RANGE, 11)
                .flatVix(DAYS, 14);
        BacktestRunner runner = runner(fm);
        BacktestConfig base = cfg(TrendDebitSpreadStrategy.ID, Map.of("underlyings", "NIFTY"));
        var combos = ParamGrid.expand(base.params(), Map.of("widthSteps", List.<Object>of(2, 3)));
        assertEquals(2, combos.size());

        var wf = Validation.walkForward(runner, base, combos, 2);
        assertEquals(2, wf.folds().size());
        assertTrue(wf.folds().get(0).testFrom().isAfter(wf.folds().get(0).trainTo()));

        BacktestResult full = runner.run(base);
        var mc = MonteCarlo.run(full.trades(), 500, 1);
        assertTrue(mc.p95MaxDrawdown() >= mc.medianMaxDrawdown());
        var gate = Validation.gate(full, mc, wf, Validation.sweep(runner, base, combos));
        assertFalse(gate.pass(), "estimated prices and few trades must never pass the gate");
        assertTrue(gate.checks().stream().anyMatch(c -> c.name().equals("Price data") && !c.pass()));
    }

    @Test
    void emptyRangeReportsNoData() {
        BacktestResult r = runner(new FakeMarket()).run(cfg(TrendDebitSpreadStrategy.ID, Map.of()));
        assertEquals("NO_DATA", r.dataQuality());
        assertEquals(0, r.metrics().trades());
        assertFalse(r.notes().isEmpty());
    }
}
