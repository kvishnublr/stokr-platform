package com.stokr.core;

import com.stokr.core.backtest.BacktestConfig;
import com.stokr.core.backtest.BacktestResult;
import com.stokr.core.backtest.BacktestRunner;
import com.stokr.core.cost.CostModel;
import com.stokr.core.engine.ClosedTrade;
import com.stokr.core.market.SyntheticOptionModel;
import com.stokr.core.risk.RiskConfig;
import com.stokr.core.strategy.DoubleCalendarStrategy;
import com.stokr.core.strategy.ExpiryWeekIronFlyStrategy;
import com.stokr.core.strategy.VixSpikeCondorStrategy;
import com.stokr.core.strategy.WeekendThetaCondorStrategy;
import org.junit.jupiter.api.Test;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class NeutralStrategyTest {

    static final LocalDate START = LocalDate.of(2025, 6, 2);
    static final LocalDate FROM = LocalDate.of(2026, 3, 2);
    static final LocalDate END = LocalDate.of(2026, 6, 30);
    static final List<LocalDate> DAYS = FakeMarket.weekdays(START, END);
    static final RiskConfig RISK = new RiskConfig(500_000, 0.01, 0.015, 0.03, 2, 2, 3, 4, true);

    static BacktestResult run(FakeMarket fm, String id, Map<String, Object> params) {
        return new BacktestRunner(fm, new SyntheticOptionModel(), CostModel.zerodha2026())
                .run(new BacktestConfig(id, params, FROM, END, RISK, 1, true));
    }

    static FakeMarket calm() {
        return new FakeMarket().dailyPath("NIFTY_50", DAYS, i -> 25000 * (1 + 0.003 * Math.sin(i * 1.7)) * Math.pow(1.0002, i));
    }

    @Test
    void weekendCondorHoldsOnlyOverTheWeekend() {
        BacktestResult r = run(calm().flatVix(DAYS, 14), WeekendThetaCondorStrategy.ID, Map.of());
        assertTrue(r.metrics().trades() >= 10, r.notes() + " " + r.rejections());
        for (ClosedTrade t : r.trades()) {
            assertEquals(DayOfWeek.FRIDAY, t.entryTime().getDayOfWeek());
            assertEquals(4, t.legs().size());
            if (!"END_OF_TEST".equals(t.exitReason())) assertEquals(DayOfWeek.MONDAY, t.exitTime().getDayOfWeek(), t.exitReason());
        }
    }

    @Test
    void vixSpikeCondorWaitsForAFadingSpike() {
        assertEquals(0, run(calm().flatVix(DAYS, 14), VixSpikeCondorStrategy.ID, Map.of()).metrics().trades());
        int spike = DAYS.indexOf(LocalDate.of(2026, 4, 6));
        FakeMarket fm = calm().dailyPath("INDIA_VIX", DAYS, i -> i < spike ? 13 : i == spike ? 22 : Math.max(13, 21 - (i - spike)));
        BacktestResult r = run(fm, VixSpikeCondorStrategy.ID, Map.of());
        assertTrue(r.metrics().trades() >= 1, r.notes().toString());
        ClosedTrade t = r.trades().get(0);
        assertEquals(DAYS.get(spike + 1), t.entryTime().toLocalDate(), "first day VIX falls after the spike");
        LocalDate expiry = LocalDate.parse((String) t.meta().get("expiry"));
        assertTrue(t.exitTime().toLocalDate().isBefore(expiry));
    }

    @Test
    void doubleCalendarSellsNearAndBuysNextExpiry() {
        BacktestResult r = run(calm().flatVix(DAYS, 14), DoubleCalendarStrategy.ID, Map.of());
        assertTrue(r.metrics().trades() >= 5, r.notes() + " " + r.rejections());
        for (ClosedTrade t : r.trades()) {
            LocalDate near = LocalDate.parse((String) t.meta().get("nearExpiry"));
            LocalDate far = LocalDate.parse((String) t.meta().get("farExpiry"));
            assertTrue(far.isAfter(near));
            assertTrue((double) t.meta().get("debit") > 0);
            assertTrue(t.exitTime().toLocalDate().isBefore(near) || "END_OF_TEST".equals(t.exitReason()));
        }
    }

    @Test
    void ironFlyEntersThreeSessionsBeforeExpiryAndExitsTheDayBefore() {
        BacktestResult r = run(calm().flatVix(DAYS, 14), ExpiryWeekIronFlyStrategy.ID, Map.of());
        assertTrue(r.metrics().trades() >= 10, r.notes() + " " + r.rejections());
        for (ClosedTrade t : r.trades()) {
            LocalDate expiry = LocalDate.parse((String) t.meta().get("expiry"));
            assertTrue(t.exitTime().toLocalDate().isBefore(expiry), t.exitReason());
            assertEquals(4, t.legs().size());
        }
        assertTrue(r.metrics().netPnl() > 0, "calm market should let ATM premium decay: " + r.metrics());
    }
}
