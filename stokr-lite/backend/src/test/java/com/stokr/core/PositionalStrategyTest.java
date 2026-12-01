package com.stokr.core;

import com.stokr.core.backtest.BacktestConfig;
import com.stokr.core.backtest.BacktestResult;
import com.stokr.core.backtest.BacktestRunner;
import com.stokr.core.cost.CostModel;
import com.stokr.core.engine.ClosedTrade;
import com.stokr.core.market.SyntheticOptionModel;
import com.stokr.core.risk.RiskConfig;
import com.stokr.core.strategy.CashPullbackSwingStrategy;
import com.stokr.core.strategy.IndexTrendPositionalStrategy;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class PositionalStrategyTest {

    static final LocalDate START = LocalDate.of(2025, 6, 2);
    static final LocalDate FROM = LocalDate.of(2026, 3, 2);
    static final LocalDate END = LocalDate.of(2026, 6, 30);
    static final List<LocalDate> DAYS = FakeMarket.weekdays(START, END);

    static BacktestResult run(FakeMarket fm, String id, Map<String, Object> params) {
        return new BacktestRunner(fm, new SyntheticOptionModel(), CostModel.zerodha2026())
                .run(new BacktestConfig(id, params, FROM, END, RiskConfig.defaults(), 1, false));
    }

    static FakeMarket risingNifty() {
        return new FakeMarket().dailyPath("NIFTY_50", DAYS, i -> 22000 * Math.pow(1.001, i)).flatVix(DAYS, 14);
    }

    // ---------------------------------------------------------------- pullback

    @Test
    void pullbackBuysTheDipInAnUptrendAndSellsTheBounce() {
        int dip = DAYS.indexOf(LocalDate.of(2026, 4, 15));
        FakeMarket fm = risingNifty().dailyPath("RELIANCE", DAYS, i -> {
            double base = 1000 * Math.pow(1.001, i);
            if (i == dip) return base * 0.96;
            return base;
        });
        BacktestResult r = run(fm, CashPullbackSwingStrategy.ID, Map.of("universe", "RELIANCE"));
        assertEquals(1, r.metrics().trades(), r.notes() + " " + r.rejections());
        ClosedTrade t = r.trades().get(0);
        assertEquals(DAYS.get(dip), t.entryTime().toLocalDate());
        assertEquals("BOUNCED", t.exitReason());
        assertTrue(t.netPnl() > 0);
        assertEquals("DAILY_BARS", r.dataQuality());
    }

    @Test
    void pullbackIgnoresDipsInADowntrend() {
        int dip = DAYS.indexOf(LocalDate.of(2026, 4, 15));
        FakeMarket fm = risingNifty().dailyPath("RELIANCE", DAYS, i -> {
            double base = 1500 * Math.pow(0.999, i);
            return i == dip ? base * 0.96 : base;
        });
        assertEquals(0, run(fm, CashPullbackSwingStrategy.ID, Map.of("universe", "RELIANCE")).metrics().trades());
    }

    // ---------------------------------------------------------------- index trend

    @Test
    void indexTrendBuysCallSpreadsInAnUptrend() {
        BacktestResult r = run(risingNifty(), IndexTrendPositionalStrategy.ID, Map.of());
        assertTrue(r.metrics().trades() >= 1, r.notes() + " " + r.rejections());
        assertEquals(FROM, r.trades().get(0).entryTime().toLocalDate());
        for (ClosedTrade t : r.trades()) {
            assertEquals("UP", t.meta().get("direction"));
            assertTrue(t.legs().stream().allMatch(l -> l.contains("CE")), t.legs().toString());
        }
        assertEquals("ESTIMATED", r.dataQuality());
        // Holds for days, not minutes.
        assertTrue(r.trades().get(0).exitTime().toLocalDate().isAfter(FROM));
    }

    @Test
    void indexTrendExitsWhenTheTrendTurns() {
        int turn = DAYS.indexOf(LocalDate.of(2026, 3, 9));
        FakeMarket fm = new FakeMarket().dailyPath("NIFTY_50", DAYS, i -> i <= turn
                ? 22000 * Math.pow(1.001, i) : 22000 * Math.pow(1.001, turn) * Math.pow(0.994, i - turn)).flatVix(DAYS, 14);
        BacktestResult r = run(fm, IndexTrendPositionalStrategy.ID, Map.of("allowShort", false));
        assertTrue(r.metrics().trades() >= 1);
        ClosedTrade t = r.trades().get(0);
        assertTrue(Set.of("TREND_END", "STOP_PRICE", "MAX_LOSS").contains(t.exitReason()), t.exitReason());
        assertTrue(t.exitTime().toLocalDate().isBefore(LocalDate.of(2026, 3, 20)));
        assertEquals(1, r.metrics().trades(), "no new long entries in a downtrend");
    }
}
