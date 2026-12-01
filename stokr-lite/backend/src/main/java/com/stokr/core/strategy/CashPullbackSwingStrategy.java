package com.stokr.core.strategy;

import com.stokr.core.cost.CostModel;
import com.stokr.core.engine.ExitRules;
import com.stokr.core.engine.OpenTrade;
import com.stokr.core.engine.TradePlan;
import com.stokr.core.market.MarketView;
import com.stokr.core.model.Bar;
import com.stokr.core.model.Leg;
import com.stokr.core.model.Side;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Cash pullback swing (delivery). Buys a NIFTY 50 stock that is in an uptrend (above its long
 * average, NIFTY above its 50-day average) after a sharp short-term dip (2-day RSI very low), and
 * sells when it bounces back above its 5-day average. A wide ATR stop and a short maximum hold cap
 * the damage when the dip keeps going. Runs once a day at the close.
 */
public final class CashPullbackSwingStrategy implements Strategy {

    public static final String ID = "CASH_PULLBACK_SWING";

    private final List<String> universe;
    private final int trendSma;
    private final int regimeSma;
    private final int rsiPeriod;
    private final double rsiEntry;
    private final int exitSma;
    private final double stopAtr;
    private final int maxHoldDays;
    private final double maxPositionPctOfCapital;
    private final int maxNewPerDay;
    private final Map<String, Object> params;

    public CashPullbackSwingStrategy(Map<String, Object> overrides) {
        ParamReader r = new ParamReader(overrides);
        this.universe = r.list("universe", CashMomentumSwingStrategy.NIFTY_50);
        this.trendSma = r.integer("trendSma", 100);
        this.regimeSma = r.integer("regimeSma", 50);
        this.rsiPeriod = r.integer("rsiPeriod", 2);
        this.rsiEntry = r.num("rsiEntry", 10);
        this.exitSma = r.integer("exitSma", 5);
        this.stopAtr = r.num("stopAtr", 3.0);
        this.maxHoldDays = r.integer("maxHoldDays", 7);
        this.maxPositionPctOfCapital = r.num("maxPositionPctOfCapital", 25);
        this.maxNewPerDay = r.integer("maxNewPerDay", 2);

        Map<String, Object> p = new LinkedHashMap<>();
        p.put("universe", universe.equals(CashMomentumSwingStrategy.NIFTY_50) ? "NIFTY_50" : universe);
        p.put("trendSma", trendSma);
        p.put("regimeSma", regimeSma);
        p.put("rsiPeriod", rsiPeriod);
        p.put("rsiEntry", rsiEntry);
        p.put("exitSma", exitSma);
        p.put("stopAtr", stopAtr);
        p.put("maxHoldDays", maxHoldDays);
        p.put("maxPositionPctOfCapital", maxPositionPctOfCapital);
        p.put("maxNewPerDay", maxNewPerDay);
        this.params = p;
    }

    @Override public String id() { return ID; }

    @Override public Frequency frequency() { return Frequency.DAILY; }

    @Override public List<String> instruments() { return universe; }

    @Override public Map<String, Object> params() { return params; }

    @Override
    public void onBar(MarketView m, StrategyContext ctx) {
        // Exits first: sell once the bounce has happened.
        for (OpenTrade t : ctx.openTrades(ID)) {
            List<Bar> bars = withToday(m, t.reference, exitSma + 5);
            if (bars.size() < exitSma) continue;
            if (bars.get(bars.size() - 1).close() > Indicators.smaClose(bars, exitSma)) ctx.close(t, "BOUNCED");
        }
        if (!regimeOk(m)) return;

        record Candidate(String symbol, double close, double atr, double rsi) {}
        List<Candidate> picks = new ArrayList<>();
        for (String s : universe) {
            List<Bar> bars = withToday(m, s, trendSma + 20);
            if (bars.size() < trendSma + 1 || m.intradayBars(s).isEmpty()) continue;
            double close = bars.get(bars.size() - 1).close();
            double rsi = Indicators.rsi(bars, rsiPeriod);
            double atr = Indicators.atr(bars, 14);
            if (Double.isNaN(rsi) || Double.isNaN(atr)) continue;
            if (close > Indicators.smaClose(bars, trendSma) && rsi < rsiEntry) picks.add(new Candidate(s, close, atr, rsi));
        }
        picks.sort(Comparator.comparingDouble(Candidate::rsi));

        int opened = 0;
        for (Candidate c : picks) {
            if (opened >= maxNewPerDay) break;
            double stopDist = stopAtr * c.atr();
            int qty = (int) Math.floor(ctx.risk().config().riskPerTrade() / stopDist);
            qty = Math.min(qty, (int) Math.floor(ctx.risk().config().capital() * maxPositionPctOfCapital / 100 / c.close()));
            if (qty < 1) continue;
            ExitRules rules = new ExitRules();
            rules.priceStopBelow = c.close() - stopDist;
            rules.maxHoldDays = maxHoldDays;
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("rsi", Math.round(c.rsi() * 10) / 10.0);
            meta.put("atr", Math.round(c.atr() * 100) / 100.0);
            TradePlan plan = new TradePlan(ID, c.symbol(), CostModel.Product.EQUITY_DELIVERY,
                    List.of(Leg.equity(c.symbol(), Side.BUY, qty)), rules, stopDist * qty,
                    "Dip in an uptrend: " + rsiPeriod + "-day RSI " + Math.round(c.rsi()), meta);
            if (ctx.open(plan).isPresent()) opened++;
        }
    }

    private boolean regimeOk(MarketView m) {
        List<Bar> idx = withToday(m, "NIFTY", regimeSma + 5);
        return idx.size() >= regimeSma && idx.get(idx.size() - 1).close() > Indicators.smaClose(idx, regimeSma);
    }

    /** Completed daily bars plus today's bar (the daily step sees today's bar via intradayBars). */
    static List<Bar> withToday(MarketView m, String instrument, int count) {
        List<Bar> out = new ArrayList<>(m.dailyBars(instrument, count));
        List<Bar> today = m.intradayBars(instrument);
        if (!today.isEmpty()) out.add(today.get(today.size() - 1));
        return out;
    }
}
