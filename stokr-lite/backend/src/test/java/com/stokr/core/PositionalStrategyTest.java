package com.stokr.core;

import com.stokr.core.backtest.BacktestConfig;
import com.stokr.core.backtest.BacktestResult;
import com.stokr.core.backtest.BacktestRunner;
import com.stokr.core.backtest.BarSource;
import com.stokr.core.cost.CostModel;
import com.stokr.core.engine.ClosedTrade;
import com.stokr.core.market.ExpiryCalendar;
import com.stokr.core.market.SyntheticOptionModel;
import com.stokr.core.model.Bar;
import com.stokr.core.model.Contract;
import com.stokr.core.model.OptionType;
import com.stokr.core.model.Quote;
import com.stokr.core.risk.RiskConfig;
import com.stokr.core.strategy.MomentumPortfolioStrategy;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

class PositionalStrategyTest {

    static final LocalDate START = LocalDate.of(2025, 1, 1);
    static final LocalDate FROM = LocalDate.of(2026, 3, 2);
    static final LocalDate END = LocalDate.of(2026, 6, 30);
    static final List<LocalDate> DAYS = FakeMarket.weekdays(START, END);

    /** Rs 5 lakh with 1% risk per trade: one NIFTY condor lot's stop is ~Rs 4-5k. */
    static final RiskConfig RISK = new RiskConfig(500_000, 0.01, 0.015, 0.03, 2, 2, 3, 4, true);

    static BacktestResult run(BarSource data, String id, Map<String, Object> params) {
        return new BacktestRunner(data, new SyntheticOptionModel(), CostModel.zerodha2026())
                .run(new BacktestConfig(id, params, FROM, END, RISK, 1, true));
    }

    // ---------------------------------------------------------------- momentum portfolio

    static FakeMarket stocks(FakeMarket fm, double... drifts) {
        for (int s = 0; s < drifts.length; s++) {
            double d = drifts[s];
            int seed = s;
            fm.dailyPath("S" + s, DAYS, i -> 1000 * Math.pow(1 + d, i) * (1 + 0.004 * Math.sin(i * 1.3 + seed)));
        }
        return fm;
    }

    @Test
    void portfolioHoldsTheStrongestStocksAndRebalancesMonthly() {
        FakeMarket fm = stocks(new FakeMarket().dailyPath("NIFTY_50", DAYS, i -> 20000 * Math.pow(1.0006, i)),
                0.003, 0.0025, 0.002, 0.0015, 0.0001, -0.001);
        BacktestResult r = run(fm, MomentumPortfolioStrategy.ID,
                Map.of("universe", "S0,S1,S2,S3,S4,S5", "topN", 4, "holdRank", 4));
        assertEquals(4, r.metrics().trades(), "bought once, held to the end: " + r.notes() + " " + r.rejections());
        Set<String> names = r.trades().stream().map(ClosedTrade::reference).collect(Collectors.toSet());
        assertEquals(Set.of("S0", "S1", "S2", "S3"), names);
        for (ClosedTrade t : r.trades()) {
            assertEquals(LocalDate.of(2026, 3, 2), t.entryTime().toLocalDate(), "first trading day of the month");
            assertEquals("END_OF_TEST", t.exitReason());
        }
        assertTrue(r.metrics().netPnl() > 0);
        assertTrue(r.notes().stream().anyMatch(n -> n.startsWith("Benchmark: NIFTY buy & hold")), r.notes().toString());
    }

    @Test
    void portfolioGoesToCashWhenNiftyIsBelowTheLongAverage() {
        FakeMarket fm = stocks(new FakeMarket().dailyPath("NIFTY_50", DAYS, i -> 25000 * Math.pow(0.9994, i)), 0.003, 0.002);
        assertEquals(0, run(fm, MomentumPortfolioStrategy.ID, Map.of("universe", "S0,S1")).metrics().trades());
    }
}
