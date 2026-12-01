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
import com.stokr.core.strategy.VolPremiumCondorStrategy;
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

    @Test
    void condorRespectsThePerTradeRiskBudget() {
        BacktestResult r = new BacktestRunner(calmNifty(14), new SyntheticOptionModel(), CostModel.zerodha2026())
                .run(new BacktestConfig(VolPremiumCondorStrategy.ID, Map.of(), FROM, END, RiskConfig.defaults(), 1, true));
        assertEquals(0, r.metrics().trades(), "0.75% of 5 lakh cannot cover a 1.5x-credit stop on one lot");
        assertTrue(r.notes().stream().anyMatch(n -> n.contains("over budget")));
    }

    /** NIFTY drifting gently with ~0.3% daily noise (realized vol ~5%). */
    static FakeMarket calmNifty(double vix) {
        return new FakeMarket().dailyPath("NIFTY_50", DAYS, i -> 25000 * (1 + 0.003 * Math.sin(i * 1.7)) * Math.pow(1.0002, i))
                .flatVix(DAYS, vix);
    }

    // ---------------------------------------------------------------- volatility-premium condor

    @Test
    void condorSellsPremiumWhenVixIsRichAndExitsBeforeExpiry() {
        BacktestResult r = run(calmNifty(14), VolPremiumCondorStrategy.ID, Map.of());
        assertTrue(r.metrics().trades() >= 5, r.notes() + " " + r.rejections());
        for (ClosedTrade t : r.trades()) {
            assertEquals(4, t.legs().size());
            assertTrue(t.exitTime().toLocalDate().isAfter(t.entryTime().toLocalDate()), "positional");
            LocalDate expiry = LocalDate.parse((String) t.meta().get("expiry"));
            assertTrue(t.exitTime().toLocalDate().isBefore(expiry) || "END_OF_TEST".equals(t.exitReason()), t.exitReason());
        }
        assertTrue(r.metrics().netPnl() > 0, "calm market, rich VIX: " + r.metrics());
        assertEquals("ESTIMATED", r.dataQuality());
    }

    @Test
    void condorStaysOutWhenRealizedVolIsAboveVix() {
        FakeMarket fm = new FakeMarket().dailyPath("NIFTY_50", DAYS, i -> 25000 * (1 + 0.04 * Math.sin(i * 1.7))).flatVix(DAYS, 13);
        assertEquals(0, run(fm, VolPremiumCondorStrategy.ID, Map.of()).metrics().trades());
    }

    @Test
    void condorUsesRealEndOfDayPricesWhenStored() {
        FakeMarket fm = calmNifty(14);
        ExpiryCalendar cal = new ExpiryCalendar(d -> d.getDayOfWeek().getValue() <= 5);
        BarSource withEod = new BarSource() {
            @Override public List<Bar> minuteBars(String s, LocalDateTime f, LocalDateTime t) { return fm.minuteBars(s, f, t); }
            @Override public List<Bar> dailyBars(String s, LocalDate f, LocalDate t) { return fm.dailyBars(s, f, t); }
            @Override public Map<String, Quote> eodOptionQuotes(String u, LocalDate day) {
                List<Bar> b = fm.dailyBars("NIFTY_50", day, day);
                if (b.isEmpty()) return Map.of();
                double spot = b.get(0).close();
                Map<String, Quote> out = new HashMap<>();
                LocalDate e = cal.nearest(u, day);
                for (int n = 0; n < 6; n++, e = cal.nearest(u, e.plusDays(1))) {
                    for (int k = 20000; k <= 30000; k += 50) {
                        for (OptionType ty : OptionType.values()) {
                            double dist = ty == OptionType.CE ? k - spot : spot - k;
                            double px = Math.max(0.5, 200 * Math.exp(-Math.max(0, dist) / 300) + Math.max(0, -dist));
                            out.put(new Contract(u, e, k, ty).key(), new Quote(px - 0.1, px + 0.1, px, false, day.atTime(15, 30)));
                        }
                    }
                }
                return out;
            }
        };
        BacktestResult r = run(withEod, VolPremiumCondorStrategy.ID, Map.of("minCreditToWidth", 0.05));
        assertTrue(r.metrics().trades() >= 1, r.notes().toString());
        assertEquals("EXACT_EOD", r.dataQuality(), r.notes().toString());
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
    }

    @Test
    void portfolioGoesToCashWhenNiftyIsBelowTheLongAverage() {
        FakeMarket fm = stocks(new FakeMarket().dailyPath("NIFTY_50", DAYS, i -> 25000 * Math.pow(0.9994, i)), 0.003, 0.002);
        assertEquals(0, run(fm, MomentumPortfolioStrategy.ID, Map.of("universe", "S0,S1")).metrics().trades());
    }
}
