package com.stokr.core.strategy;

import com.stokr.core.cost.CostModel;
import com.stokr.core.engine.ExitRules;
import com.stokr.core.engine.OpenTrade;
import com.stokr.core.engine.TradePlan;
import com.stokr.core.market.Instruments;
import com.stokr.core.market.MarketView;
import com.stokr.core.model.Bar;
import com.stokr.core.model.Contract;
import com.stokr.core.model.Leg;
import com.stokr.core.model.OptionType;
import com.stokr.core.model.Quote;
import com.stokr.core.model.Side;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Positional index trend. When NIFTY (or BANKNIFTY) makes a new 20-day closing high with its 20-day
 * average above the 50-day one (or the mirror image for a downtrend), buy a debit spread on an
 * expiry at least ~2 weeks out and ride the move for days, not minutes. Exits on a close back
 * through the 20-day average, a daily-close ATR stop, a loss cap on the debit, or before expiry.
 * Runs once a day near the close; risk is limited to the debit paid.
 */
public final class IndexTrendPositionalStrategy implements Strategy {

    public static final String ID = "INDEX_TREND_POSITIONAL";

    private final List<String> underlyings;
    private final int breakoutDays;
    private final int fastEma;
    private final int slowEma;
    private final int widthSteps;
    private final int minDaysToExpiry;
    private final int exitDaysToExpiry;
    private final double stopAtr;
    private final double maxLossFraction;
    private final double targetFractionOfMax;
    private final int maxHoldDays;
    private final int maxLots;
    private final boolean allowShort;
    private final Map<String, Object> params;

    public IndexTrendPositionalStrategy(Map<String, Object> overrides) {
        ParamReader r = new ParamReader(overrides);
        this.underlyings = r.list("underlyings", List.of("NIFTY"));
        this.breakoutDays = r.integer("breakoutDays", 20);
        this.fastEma = r.integer("fastEma", 20);
        this.slowEma = r.integer("slowEma", 50);
        this.widthSteps = r.integer("widthSteps", 4);
        this.minDaysToExpiry = r.integer("minDaysToExpiry", 15);
        this.exitDaysToExpiry = r.integer("exitDaysToExpiry", 3);
        this.stopAtr = r.num("stopAtr", 1.5);
        this.maxLossFraction = r.num("maxLossFraction", 0.5);
        this.targetFractionOfMax = r.num("targetFractionOfMax", 0.8);
        this.maxHoldDays = r.integer("maxHoldDays", 15);
        this.maxLots = r.integer("maxLots", 4);
        this.allowShort = r.bool("allowShort", true);

        Map<String, Object> p = new LinkedHashMap<>();
        p.put("underlyings", underlyings);
        p.put("breakoutDays", breakoutDays);
        p.put("fastEma", fastEma);
        p.put("slowEma", slowEma);
        p.put("widthSteps", widthSteps);
        p.put("minDaysToExpiry", minDaysToExpiry);
        p.put("exitDaysToExpiry", exitDaysToExpiry);
        p.put("stopAtr", stopAtr);
        p.put("maxLossFraction", maxLossFraction);
        p.put("targetFractionOfMax", targetFractionOfMax);
        p.put("maxHoldDays", maxHoldDays);
        p.put("maxLots", maxLots);
        p.put("allowShort", allowShort);
        this.params = p;
    }

    @Override public String id() { return ID; }

    @Override public Frequency frequency() { return Frequency.DAILY; }

    @Override public List<String> instruments() { return underlyings; }

    @Override public Map<String, Object> params() { return params; }

    @Override
    public void onBar(MarketView m, StrategyContext ctx) {
        for (OpenTrade t : ctx.openTrades(ID)) manageOpen(m, ctx, t);
        for (String u : underlyings) {
            if (ctx.openTrades(ID).stream().anyMatch(t -> t.reference.equals(u))) continue;
            tryEnter(u, m, ctx);
        }
    }

    private void manageOpen(MarketView m, StrategyContext ctx, OpenTrade t) {
        List<Bar> bars = CashPullbackSwingStrategy.withToday(m, t.reference, slowEma * 3);
        if (bars.size() < fastEma) return;
        double close = bars.get(bars.size() - 1).close();
        double ema = Indicators.emaClose(bars, fastEma);
        boolean up = "UP".equals(t.meta.get("direction"));
        if (up ? close < ema : close > ema) {
            ctx.close(t, "TREND_END");
            return;
        }
        LocalDate expiry = t.legs.get(0).contract().expiry();
        if (m.expiries().tradingDaysTo(m.today(), expiry) <= exitDaysToExpiry) ctx.close(t, "BEFORE_EXPIRY");
    }

    private void tryEnter(String u, MarketView m, StrategyContext ctx) {
        List<Bar> bars = CashPullbackSwingStrategy.withToday(m, u, slowEma * 3);
        if (bars.size() < Math.max(slowEma, breakoutDays) + 2 || m.intradayBars(u).isEmpty()) return;
        double close = bars.get(bars.size() - 1).close();
        // Breakout = today's close beyond the highest (lowest) close of the prior N days.
        double priorHigh = Double.NEGATIVE_INFINITY, priorLow = Double.POSITIVE_INFINITY;
        for (int i = bars.size() - 1 - breakoutDays; i < bars.size() - 1; i++) {
            priorHigh = Math.max(priorHigh, bars.get(i).close());
            priorLow = Math.min(priorLow, bars.get(i).close());
        }
        double fast = Indicators.emaClose(bars, fastEma), slow = Indicators.emaClose(bars, slowEma);
        double atr = Indicators.atr(bars, 14);
        boolean up = close > priorHigh && fast > slow;
        boolean down = allowShort && close < priorLow && fast < slow;
        if (!up && !down) return;

        int step = Instruments.strikeStep(u);
        LocalDate expiry = m.expiries().nearestWithMinDays(u, m.today(), minDaysToExpiry);
        int atm = Instruments.atmStrike(u, close);
        OptionType type = up ? OptionType.CE : OptionType.PE;
        Contract longC = new Contract(u, expiry, atm, type);
        Contract shortC = new Contract(u, expiry, up ? atm + widthSteps * step : atm - widthSteps * step, type);
        Quote lq = m.quote(longC), sq = m.quote(shortC);
        if (lq == null || sq == null) return;
        double debit = lq.buyPrice() - sq.sellPrice();
        double width = widthSteps * step;
        if (debit <= 0 || debit >= width * 0.8) return;

        int lot = m.lotSize(u);
        int lots = ctx.risk().sizeFor(debit * lot * maxLossFraction, maxLots);
        if (lots < 1) {
            ctx.note(ID, u + " skipped: one lot risks " + Math.round(debit * lot * maxLossFraction) + " > budget");
            return;
        }
        int qty = lots * lot;
        ExitRules rules = new ExitRules();
        rules.priceStopsOnDailyClose = true;
        if (up) rules.priceStopBelow = close - stopAtr * atr; else rules.priceStopAbove = close + stopAtr * atr;
        rules.maxLoss = debit * qty * maxLossFraction;
        rules.target = (width - debit) * qty * targetFractionOfMax;
        rules.maxHoldDays = maxHoldDays;

        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("direction", up ? "UP" : "DOWN");
        meta.put("debit", Math.round(debit * 100) / 100.0);
        meta.put("lots", lots);
        meta.put("expiry", expiry.toString());
        meta.put("atr", Math.round(atr));
        ctx.open(new TradePlan(ID, u, CostModel.Product.OPTIONS,
                List.of(Leg.option(longC, Side.BUY, qty), Leg.option(shortC, Side.SELL, qty)), rules, rules.maxLoss,
                "New " + breakoutDays + "-day closing " + (up ? "high" : "low") + " with the trend: "
                        + (up ? "bull call" : "bear put") + " spread to " + expiry, meta));
    }
}
