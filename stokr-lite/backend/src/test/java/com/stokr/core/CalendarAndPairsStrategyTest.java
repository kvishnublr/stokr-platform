package com.stokr.core;

import com.stokr.core.backtest.BacktestConfig;
import com.stokr.core.backtest.BacktestResult;
import com.stokr.core.backtest.BacktestRunner;
import com.stokr.core.cost.CostModel;
import com.stokr.core.engine.ClosedTrade;
import com.stokr.core.market.SyntheticOptionModel;
import com.stokr.core.model.Bar;
import com.stokr.core.risk.RiskConfig;
import com.stokr.core.strategy.OvernightIndexStrategy;
import com.stokr.core.strategy.PairsReversionStrategy;
import com.stokr.core.strategy.PreHolidayStrategy;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class CalendarAndPairsStrategyTest {

    static final LocalDate START = LocalDate.of(2025, 6, 2);
    static final LocalDate FROM = LocalDate.of(2026, 3, 2);
    static final LocalDate END = LocalDate.of(2026, 6, 30);
    static final List<LocalDate> DAYS = FakeMarket.weekdays(START, END);

    static BacktestResult run(FakeMarket fm, String id, Map<String, Object> params) {
        return new BacktestRunner(fm, new SyntheticOptionModel(), CostModel.zerodha2026())
                .run(new BacktestConfig(id, params, FROM, END, RiskConfig.defaults(), 1, true));
    }

    @Test
    void overnightBuysTheCloseAndSellsTheNextOpen() {
        List<Bar> b = new ArrayList<>();
        double close = 25000;
        for (LocalDate d : DAYS) {
            double open = close * 1.003, c = open * 0.999; // gains overnight, gives a little back in the session
            b.add(new Bar(d.atStartOfDay(), open, Math.max(open, c) * 1.001, Math.min(open, c) * 0.999, c, 0));
            close = c;
        }
        BacktestResult r = run(new FakeMarket().bars("NIFTY_50", b), OvernightIndexStrategy.ID, Map.of());
        assertTrue(r.metrics().trades() > 70, r.notes() + " " + r.rejections());
        for (ClosedTrade t : r.trades()) {
            if ("END_OF_TEST".equals(t.exitReason())) continue;
            assertEquals("NEXT_OPEN", t.exitReason());
            assertTrue(t.exitTime().toLocalDate().isAfter(t.entryTime().toLocalDate()));
            assertTrue(t.exitPrices()[0] > t.entryPrices()[0], "fills at the open, not the close");
        }
        assertTrue(r.metrics().netPnl() > 0, r.metrics().toString());
    }

    @Test
    void preHolidayHoldsOnlyTheSessionBeforeAHoliday() {
        LocalDate holiday = LocalDate.of(2026, 4, 14);
        List<LocalDate> days = DAYS.stream().filter(d -> !d.equals(holiday)).toList();
        FakeMarket fm = new FakeMarket().dailyPath("NIFTY_50", days, i -> 25000 + i);
        BacktestResult r = run(fm, PreHolidayStrategy.ID, Map.of());
        assertEquals(1, r.metrics().trades(), r.notes().toString());
        ClosedTrade t = r.trades().get(0);
        assertEquals(LocalDate.of(2026, 4, 10), t.entryTime().toLocalDate());
        assertEquals(LocalDate.of(2026, 4, 13), t.exitTime().toLocalDate());
    }

    @Test
    void pairsSellTheRichLegAndCloseWhenTheSpreadReverts() {
        int kick = DAYS.indexOf(LocalDate.of(2026, 4, 1));
        FakeMarket fm = new FakeMarket()
                .dailyPath("NIFTY_50", DAYS, i -> 25000 + i)
                .dailyPath("HDFCBANK", DAYS, i -> {
                    double base = 1600 * (1 + 0.05 * Math.sin(i / 9.0)) * (1 + 0.012 * Math.sin(i * 2.1));
                    return i >= kick && i < kick + 4 ? base * 1.04 : base;
                })
                .dailyPath("ICICIBANK", DAYS, i -> 1200 * (1 + 0.05 * Math.sin(i / 9.0)) * (1 + 0.012 * Math.cos(i * 1.7)));
        BacktestResult r = run(fm, PairsReversionStrategy.ID, Map.of("pairs", "HDFCBANK/ICICIBANK"));
        ClosedTrade t = r.trades().stream().filter(x -> x.entryTime().toLocalDate().equals(DAYS.get(kick))
                        || x.entryTime().toLocalDate().equals(DAYS.get(kick + 1))).findFirst()
                .orElseThrow(() -> new AssertionError("no trade on the divergence: " + r.trades() + r.notes()));
        assertTrue(t.legs().get(0).contains("SELL"), "rich leg sold: " + t.legs());
        assertEquals("CONVERGED", t.exitReason());
        assertTrue(t.netPnl() > 0, "net " + t.netPnl());
    }
}
