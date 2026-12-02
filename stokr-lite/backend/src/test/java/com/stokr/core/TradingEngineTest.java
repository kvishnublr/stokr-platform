package com.stokr.core;

import com.stokr.core.cost.CostModel;
import com.stokr.core.engine.ClosedTrade;
import com.stokr.core.engine.ExitRules;
import com.stokr.core.engine.FillModel;
import com.stokr.core.engine.OpenTrade;
import com.stokr.core.engine.TradeListener;
import com.stokr.core.engine.TradePlan;
import com.stokr.core.engine.TradingEngine;
import com.stokr.core.market.ExpiryCalendar;
import com.stokr.core.market.MarketView;
import com.stokr.core.model.Bar;
import com.stokr.core.model.Contract;
import com.stokr.core.model.Leg;
import com.stokr.core.model.OptionType;
import com.stokr.core.model.Quote;
import com.stokr.core.model.Side;
import com.stokr.core.risk.RiskConfig;
import com.stokr.core.risk.RiskManager;
import com.stokr.core.strategy.Strategy;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class TradingEngineTest {

    static final LocalDate DAY = LocalDate.of(2026, 11, 12);
    static final Contract CALL = new Contract("NIFTY", LocalDate.of(2026, 11, 17), 25000, OptionType.CE);

    /** A hand-driven market. */
    static final class Stub implements MarketView {
        LocalDateTime now = DAY.atTime(10, 0);
        double spot = 25000;
        Map<String, Quote> quotes = new HashMap<>();

        @Override public LocalDateTime now() { return now; }
        @Override public List<Bar> intradayBars(String i) { return List.of(new Bar(now.minusMinutes(1), spot, spot, spot, spot, 0)); }
        @Override public List<Bar> dailyBars(String i, int c) { return List.of(); }
        @Override public double price(String i) { return spot; }
        @Override public double vix() { return 14; }
        @Override public double vixPrevClose() { return 14; }
        @Override public Quote quote(Contract c) { return quotes.get(c.key()); }
        @Override public Quote equityQuote(String s) { return quotes.get("EQ|" + s); }
        @Override public ExpiryCalendar expiries() { return new ExpiryCalendar(d -> true); }
        @Override public int lotSize(String u) { return 65; }

        void price(Contract c, double bid, double ask) { quotes.put(c.key(), new Quote(bid, ask, (bid + ask) / 2, false, now)); }
    }

    final List<ClosedTrade> closed = new ArrayList<>();
    final List<String> rejected = new ArrayList<>();
    final AtomicInteger ids = new AtomicInteger();
    Stub m;
    TradingEngine engine;

    @BeforeEach
    void setUp() {
        m = new Stub();
        engine = engine(RiskConfig.defaults());
    }

    TradingEngine engine(RiskConfig cfg) {
        TradeListener l = new TradeListener() {
            @Override public void onClose(OpenTrade t, ClosedTrade c) { closed.add(c); }
            @Override public void onRejected(TradePlan p, String reason) { rejected.add(reason); }
        };
        return new TradingEngine(List.<Strategy>of(), new RiskManager(cfg), CostModel.zerodha2026(),
                new FillModel(0, 0.05, false), l, () -> "T" + ids.incrementAndGet());
    }

    OpenTrade openLongCall(ExitRules rules) {
        m.price(CALL, 99.5, 100);
        engine.step(m, Strategy.Frequency.MINUTE);
        return engine.open(new TradePlan("TEST", "NIFTY", CostModel.Product.OPTIONS,
                List.of(Leg.option(CALL, Side.BUY, 65)), rules, 2000, "test", null)).orElseThrow();
    }

    @Test
    void entryFillsAtAskAndChargesAreCounted() {
        OpenTrade t = openLongCall(new ExitRules());
        assertEquals(100, t.entryPrices[0], 1e-9);
        assertTrue(t.entryCharges > 20);
    }

    @Test
    void entryRefusedWithoutTradableQuote() {
        m.quotes.clear();
        engine.step(m, Strategy.Frequency.MINUTE);
        var r = engine.open(new TradePlan("TEST", "NIFTY", CostModel.Product.OPTIONS,
                List.of(Leg.option(CALL, Side.BUY, 65)), new ExitRules(), 3000, "test", null));
        assertTrue(r.isEmpty());
        assertTrue(rejected.get(0).startsWith("No tradable quote"));
    }

    @Test
    void timeExitStillFiresWhenQuotesDisappear() {
        ExitRules r = new ExitRules();
        r.timeExit = LocalTime.of(14, 0);
        openLongCall(r);
        m.quotes.clear(); // data outage
        m.now = DAY.atTime(14, 0);
        engine.step(m, Strategy.Frequency.MINUTE);
        assertEquals(1, closed.size(), "the old system skipped exits without quotes; this one must not");
        assertEquals("TIME_EXIT", closed.get(0).exitReason());
        assertTrue(closed.get(0).estimated());
    }

    @Test
    void priceStopUsesTheIndexNotOptionQuotes() {
        ExitRules r = new ExitRules();
        r.priceStopBelow = 24950.0;
        openLongCall(r);
        m.quotes.clear();
        m.now = m.now.plusMinutes(1);
        m.spot = 24940;
        engine.step(m, Strategy.Frequency.MINUTE);
        assertEquals("STOP_PRICE", closed.get(0).exitReason());
    }

    @Test
    void maxLossAndTargetAreAfterCharges() {
        ExitRules r = new ExitRules();
        r.maxLoss = 1000.0;
        openLongCall(r);
        m.now = m.now.plusMinutes(1);
        m.price(CALL, 86, 86.5); // -14 x 65 = -910 gross, ~-970 after charges: not yet
        engine.step(m, Strategy.Frequency.MINUTE);
        assertTrue(closed.isEmpty());
        m.now = m.now.plusMinutes(1);
        m.price(CALL, 85, 85.5);
        engine.step(m, Strategy.Frequency.MINUTE);
        assertEquals("MAX_LOSS", closed.get(0).exitReason());
        assertTrue(closed.get(0).netPnl() <= -1000);
    }

    @Test
    void trailingStopLocksPartOfThePeak() {
        ExitRules r = new ExitRules();
        r.trailActivate = 1000.0;
        r.trailLockFraction = 0.5;
        openLongCall(r);
        m.now = m.now.plusMinutes(1);
        m.price(CALL, 140, 140.5); // ~ +2,550 net
        engine.step(m, Strategy.Frequency.MINUTE);
        assertTrue(closed.isEmpty());
        m.now = m.now.plusMinutes(1);
        m.price(CALL, 118, 118.5); // ~ +1,120 < half of peak
        engine.step(m, Strategy.Frequency.MINUTE);
        assertEquals("TRAIL_STOP", closed.get(0).exitReason());
        assertTrue(closed.get(0).netPnl() > 0);
    }

    @Test
    void optionsAreClosedBeforeExpirySettlement() {
        openLongCall(new ExitRules());
        m.now = LocalDate.of(2026, 11, 17).atTime(15, 15);
        engine.step(m, Strategy.Frequency.MINUTE);
        assertEquals("EXPIRY_DAY_CLOSE", closed.get(0).exitReason());
    }

    @Test
    void oneTradePerInstrumentAndDailyLossLimitFlattens() {
        RiskConfig cfg = new RiskConfig(500_000, 0.0075, 0.002, 0.03, 2, 2, 3, 4, true); // daily stop Rs 1,000
        engine = engine(cfg);
        openLongCall(new ExitRules());
        var second = engine.open(new TradePlan("TEST", "NIFTY", CostModel.Product.OPTIONS,
                List.of(Leg.option(CALL, Side.BUY, 65)), new ExitRules(), 3000, "again", null));
        assertTrue(second.isEmpty());
        assertTrue(rejected.get(0).startsWith("Already have a position"));

        m.now = m.now.plusMinutes(1);
        m.price(CALL, 80, 80.5); // ~ -1,350
        engine.step(m, Strategy.Frequency.MINUTE);
        assertEquals("LOSS_LIMIT_STOP", closed.get(0).exitReason());
        var after = engine.open(new TradePlan("TEST", "BANKNIFTY", CostModel.Product.OPTIONS,
                List.of(Leg.option(CALL, Side.BUY, 65)), new ExitRules(), 3000, "after stop", null));
        assertTrue(after.isEmpty(), "no new entries after the daily stop");
    }

    @Test
    void riskBudgetRejectsOversizedTrades() {
        m.price(CALL, 99.5, 100);
        engine.step(m, Strategy.Frequency.MINUTE);
        var r = engine.open(new TradePlan("TEST", "NIFTY", CostModel.Product.OPTIONS,
                List.of(Leg.option(CALL, Side.BUY, 65)), new ExitRules(), 50_000, "huge", null));
        assertTrue(r.isEmpty());
        assertTrue(rejected.get(0).contains("exceeds per-trade budget"));
    }

    @Test
    void monthlyLossLimitBlocksEntriesForTheRestOfTheMonth() {
        // Daily/weekly stops wide; monthly stop Rs 2,500 (0.5% of 5 lakh).
        RiskConfig cfg = new RiskConfig(500_000, 0.0075, 0.05, 0.05, 2, 2, 3, 4, true, 0.005, 0.065);
        engine = engine(cfg);
        openLongCall(new ExitRules());
        m.now = m.now.plusMinutes(1);
        m.price(CALL, 55, 55.5); // ~ -2,950
        engine.step(m, Strategy.Frequency.MINUTE);
        assertEquals("LOSS_LIMIT_STOP", closed.get(0).exitReason());

        m.now = m.now.plusDays(1);
        engine.step(m, Strategy.Frequency.MINUTE);
        var nextDay = engine.open(new TradePlan("TEST", "NIFTY", CostModel.Product.OPTIONS,
                List.of(Leg.option(CALL, Side.BUY, 65)), new ExitRules(), 3000, "next day", null));
        assertTrue(nextDay.isEmpty(), "still blocked later in the month");
        assertTrue(rejected.get(rejected.size() - 1).contains("Monthly loss limit"), rejected.toString());
        assertEquals(500_000 * 0.065 * 30 / 365, cfg.collateralYield(30), 1e-6);
    }

    @Test
    void tradeSizeShrinksToTheMonthlyRoomLeft() {
        // 1.5% per trade (Rs 7,500) but a 1% monthly limit (Rs 5,000).
        RiskConfig cfg = new RiskConfig(500_000, 0.015, 0.05, 0.05, 2, 2, 3, 4, true, 0.01, 0.065);
        RiskManager risk = new RiskManager(cfg);
        LocalDate day = LocalDate.of(2026, 11, 10);
        risk.checkStops(day, List.of());
        assertEquals(5_000, risk.tradeBudget(), 1e-6, "first trade of the month: capped by the monthly limit");
        assertEquals(2, risk.sizeFor(2_400, 4));

        risk.recordClose(new ClosedTrade("x", "TEST", "NIFTY", "OPTIONS", List.of(), new double[0], new double[0],
                day.atTime(10, 0), day.atTime(11, 0), -3000, 0, -3000, 2400, "", "STOP", false, java.util.Map.of()));
        risk.checkStops(day, List.of());
        assertEquals(2_000, risk.tradeBudget(), 1e-6, "after a Rs 3,000 loss only Rs 2,000 of room is left");
        assertEquals(0, risk.sizeFor(2_400, 4));

        risk.recordClose(new ClosedTrade("y", "TEST", "NIFTY", "OPTIONS", List.of(), new double[0], new double[0],
                day.atTime(12, 0), day.atTime(13, 0), 9000, 0, 9000, 2400, "", "TARGET", false, java.util.Map.of()));
        risk.checkStops(day, List.of());
        assertEquals(8_000, risk.monthlyRoom(day, List.of()), 1e-6, "limit 5,000 + half of the month's net profit 6,000");
        assertEquals(7_500, risk.tradeBudget(), 1e-6, "then the per-trade budget is the cap again");
    }
}
