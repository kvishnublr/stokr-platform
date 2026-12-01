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
 * Cash momentum swing (delivery). Buys liquid large caps breaking out of a tight multi-week base on
 * strong volume, only while NIFTY itself is above its 50-day average. Risk is set by an ATR stop
 * that only ever moves up (trailing), with a maximum holding period. Runs once a day at the close.
 */
public final class CashMomentumSwingStrategy implements Strategy {

    public static final String ID = "CASH_MOMENTUM_SWING";

    /** NIFTY 50 constituents (2026). */
    public static final List<String> NIFTY_50 = List.of(
            "ADANIENT", "ADANIPORTS", "APOLLOHOSP", "ASIANPAINT", "AXISBANK", "BAJAJ-AUTO", "BAJFINANCE",
            "BAJAJFINSV", "BEL", "BHARTIARTL", "CIPLA", "COALINDIA", "DRREDDY", "EICHERMOT", "ETERNAL",
            "GRASIM", "HCLTECH", "HDFCBANK", "HDFCLIFE", "HEROMOTOCO", "HINDALCO", "HINDUNILVR", "ICICIBANK",
            "INDUSINDBK", "INFY", "ITC", "JIOFIN", "JSWSTEEL", "KOTAKBANK", "LT", "M&M", "MARUTI", "NESTLEIND",
            "NTPC", "ONGC", "POWERGRID", "RELIANCE", "SBILIFE", "SBIN", "SHRIRAMFIN", "SUNPHARMA", "TATACONSUM",
            "TATAMOTORS", "TATASTEEL", "TCS", "TECHM", "TITAN", "TRENT", "ULTRACEMCO", "WIPRO");

    private final List<String> universe;
    private final String regimeIndex;
    private final int regimeSma;
    private final int baseDays;
    private final double maxBaseDepthPct;
    private final double minVolumeRatio;
    private final double stopAtr;
    private final double minStopPct;
    private final double maxStopPct;
    private final double trailAtr;
    private final int maxHoldDays;
    private final double maxPositionPctOfCapital;
    private final int maxNewPerDay;
    private final Map<String, Object> params;

    public CashMomentumSwingStrategy(Map<String, Object> overrides) {
        ParamReader r = new ParamReader(overrides);
        this.universe = r.list("universe", NIFTY_50);
        this.regimeIndex = "NIFTY";
        this.regimeSma = r.integer("regimeSma", 50);
        this.baseDays = r.integer("baseDays", 30);
        this.maxBaseDepthPct = r.num("maxBaseDepthPct", 15);
        this.minVolumeRatio = r.num("minVolumeRatio", 1.5);
        this.stopAtr = r.num("stopAtr", 2.0);
        this.minStopPct = r.num("minStopPct", 4);
        this.maxStopPct = r.num("maxStopPct", 8);
        this.trailAtr = r.num("trailAtr", 3.0);
        this.maxHoldDays = r.integer("maxHoldDays", 15);
        this.maxPositionPctOfCapital = r.num("maxPositionPctOfCapital", 25);
        this.maxNewPerDay = r.integer("maxNewPerDay", 1);

        Map<String, Object> p = new LinkedHashMap<>();
        p.put("universe", universe.size() == NIFTY_50.size() && universe.equals(NIFTY_50) ? "NIFTY_50" : universe);
        p.put("regimeSma", regimeSma);
        p.put("baseDays", baseDays);
        p.put("maxBaseDepthPct", maxBaseDepthPct);
        p.put("minVolumeRatio", minVolumeRatio);
        p.put("stopAtr", stopAtr);
        p.put("minStopPct", minStopPct);
        p.put("maxStopPct", maxStopPct);
        p.put("trailAtr", trailAtr);
        p.put("maxHoldDays", maxHoldDays);
        p.put("maxPositionPctOfCapital", maxPositionPctOfCapital);
        p.put("maxNewPerDay", maxNewPerDay);
        this.params = p;
    }

    @Override public String id() { return ID; }

    @Override public Frequency frequency() { return Frequency.DAILY; }

    @Override public List<String> instruments() { return universe; }

    @Override public Map<String, Object> params() { return params; }

    /**
     * The daily step runs with today's (nearly) complete bar as the last element of
     * {@link MarketView#dailyBars} supplemented by {@link MarketView#intradayBars}: implementations
     * give a DAILY strategy today's bar via {@code intradayBars(symbol)} (one bar) and previous days
     * via {@code dailyBars}.
     */
    @Override
    public void onBar(MarketView m, StrategyContext ctx) {
        trailStops(m, ctx);
        if (!regimeOk(m)) return;

        record Candidate(String symbol, double close, double atr, double volRatio) {}
        List<Candidate> picks = new ArrayList<>();
        for (String s : universe) {
            List<Bar> hist = m.dailyBars(s, Math.max(regimeSma, baseDays) + 20);
            List<Bar> todayBars = m.intradayBars(s);
            if (todayBars.isEmpty() || hist.size() < Math.max(baseDays, 20) + 15) continue;
            Bar today = todayBars.get(todayBars.size() - 1);

            double baseHigh = Indicators.highestHigh(hist, hist.size() - baseDays, hist.size());
            double baseLow = Indicators.lowestLow(hist, hist.size() - baseDays, hist.size());
            double depthPct = (baseHigh - baseLow) / baseHigh * 100;
            double avgVol = Indicators.avgVolume(hist, 20);
            double sma50 = Indicators.smaClose(hist, Math.min(50, hist.size()));
            double atr = Indicators.atr(hist, 14);
            if (Double.isNaN(atr) || avgVol <= 0) continue;
            boolean breakout = today.close() > baseHigh && hist.get(hist.size() - 1).close() <= baseHigh;
            double volRatio = today.volume() / avgVol;
            if (breakout && depthPct <= maxBaseDepthPct && volRatio >= minVolumeRatio && today.close() > sma50) {
                picks.add(new Candidate(s, today.close(), atr, volRatio));
            }
        }
        picks.sort(Comparator.comparingDouble(Candidate::volRatio).reversed());

        int opened = 0;
        for (Candidate c : picks) {
            if (opened >= maxNewPerDay) break;
            if (!ctx.openTrades(ID).stream().filter(t -> t.reference.equals(c.symbol())).toList().isEmpty()) continue;
            double stopDist = clamp(stopAtr * c.atr(), c.close() * minStopPct / 100, c.close() * maxStopPct / 100);
            double stop = c.close() - stopDist;
            double budget = ctx.risk().config().riskPerTrade();
            int qty = (int) Math.floor(budget / stopDist);
            int maxQty = (int) Math.floor(ctx.risk().config().capital() * maxPositionPctOfCapital / 100 / c.close());
            qty = Math.min(qty, maxQty);
            if (qty < 1) continue;

            ExitRules rules = new ExitRules();
            rules.priceStopBelow = stop;
            rules.maxHoldDays = maxHoldDays;
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("atr", Math.round(c.atr() * 100) / 100.0);
            meta.put("volumeRatio", Math.round(c.volRatio() * 100) / 100.0);
            meta.put("initialStop", Math.round(stop * 100) / 100.0);
            TradePlan plan = new TradePlan(ID, c.symbol(), CostModel.Product.EQUITY_DELIVERY,
                    List.of(Leg.equity(c.symbol(), Side.BUY, qty)), rules, stopDist * qty,
                    "Breakout of a " + baseDays + "-day base on " + Math.round(c.volRatio() * 10) / 10.0 + "x volume", meta);
            if (ctx.open(plan).isPresent()) opened++;
        }
    }

    private boolean regimeOk(MarketView m) {
        List<Bar> idx = m.dailyBars(regimeIndex, regimeSma + 5);
        List<Bar> today = m.intradayBars(regimeIndex);
        if (idx.size() < regimeSma) return false;
        double last = today.isEmpty() ? idx.get(idx.size() - 1).close() : today.get(today.size() - 1).close();
        return last > Indicators.smaClose(idx, regimeSma);
    }

    /** Ratchets each open position's stop up to (highest close since entry − trailAtr × ATR). */
    private void trailStops(MarketView m, StrategyContext ctx) {
        for (OpenTrade t : ctx.openTrades(ID)) {
            List<Bar> hist = m.dailyBars(t.reference, 60);
            List<Bar> today = m.intradayBars(t.reference);
            if (hist.size() < 15 || today.isEmpty()) continue;
            double atr = Indicators.atr(hist, 14);
            double highest = today.get(today.size() - 1).close();
            for (Bar b : hist) {
                if (!b.time().isBefore(t.entryTime.toLocalDate().atStartOfDay())) highest = Math.max(highest, b.close());
            }
            double trail = highest - trailAtr * atr;
            if (t.rules.priceStopBelow == null || trail > t.rules.priceStopBelow) t.rules.priceStopBelow = trail;
        }
    }

    private static double clamp(double v, double lo, double hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}
