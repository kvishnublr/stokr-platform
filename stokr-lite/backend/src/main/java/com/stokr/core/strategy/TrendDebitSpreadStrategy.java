package com.stokr.core.strategy;

import com.stokr.core.cost.CostModel;
import com.stokr.core.engine.ExitRules;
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
import java.time.LocalTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Trend-day debit spread. On a day the classifier calls TREND_UP (or TREND_DOWN), buy a near-ATM
 * call (put) spread as soon as the opening-range breakout is confirmed. Defined risk: the most it can lose is the
 * debit. Stopped out when the index falls back through the opening-range midpoint, and never held
 * overnight.
 */
public final class TrendDebitSpreadStrategy implements Strategy {

    public static final String ID = "TREND_DEBIT_SPREAD";

    private final List<String> underlyings;
    private final LocalTime entryStart;
    private final LocalTime entryEnd;
    private final LocalTime exitTime;
    private final int widthSteps;
    private final int itmSteps;
    private final int minDaysToExpiry;
    private final double maxDebitFraction;
    private final double premiumStopFraction;
    private final double targetFractionOfMax;
    private final double trailActivateFraction;
    private final double trailLock;
    private final int maxLots;
    private final DayTypeClassifier classifier;
    private final Map<String, Object> params;

    public TrendDebitSpreadStrategy(Map<String, Object> overrides) {
        ParamReader r = new ParamReader(overrides);
        this.underlyings = r.list("underlyings", List.of("NIFTY", "BANKNIFTY"));
        this.entryStart = r.time("entryStart", LocalTime.of(9, 45));
        this.entryEnd = r.time("entryEnd", LocalTime.of(11, 30));
        this.exitTime = r.time("exitTime", LocalTime.of(15, 10));
        this.widthSteps = r.integer("widthSteps", 3);
        this.itmSteps = r.integer("itmSteps", 0);
        this.minDaysToExpiry = r.integer("minDaysToExpiry", 1);
        this.maxDebitFraction = r.num("maxDebitFraction", 0.62);
        this.premiumStopFraction = r.num("premiumStopFraction", 0.5);
        this.targetFractionOfMax = r.num("targetFractionOfMax", 0.7);
        this.trailActivateFraction = r.num("trailActivateFraction", 0.4);
        this.trailLock = r.num("trailLock", 0.5);
        this.maxLots = r.integer("maxLots", 4);
        DayTypeClassifier.Params d = DayTypeClassifier.Params.defaults();
        this.classifier = new DayTypeClassifier(new DayTypeClassifier.Params(
                r.integer("orMinutes", d.orMinutes()), r.num("noTradeGapPct", d.noTradeGapPct()),
                r.num("noTradeVixRisePct", d.noTradeVixRisePct()), d.rangeMaxGapPct(), d.rangeMaxOrToAtr(),
                d.rangeMaxVixRisePct(), d.rangeMaxVwapSlopePct(), r.num("trendMaxExtensionAtr", d.trendMaxExtensionAtr())));

        Map<String, Object> p = new LinkedHashMap<>();
        p.put("underlyings", underlyings);
        p.put("entryStart", entryStart.toString());
        p.put("entryEnd", entryEnd.toString());
        p.put("exitTime", exitTime.toString());
        p.put("widthSteps", widthSteps);
        p.put("itmSteps", itmSteps);
        p.put("minDaysToExpiry", minDaysToExpiry);
        p.put("maxDebitFraction", maxDebitFraction);
        p.put("premiumStopFraction", premiumStopFraction);
        p.put("targetFractionOfMax", targetFractionOfMax);
        p.put("trailActivateFraction", trailActivateFraction);
        p.put("trailLock", trailLock);
        p.put("maxLots", maxLots);
        p.put("orMinutes", classifier.params().orMinutes());
        p.put("noTradeGapPct", classifier.params().noTradeGapPct());
        p.put("noTradeVixRisePct", classifier.params().noTradeVixRisePct());
        p.put("trendMaxExtensionAtr", classifier.params().trendMaxExtensionAtr());
        this.params = p;
    }

    @Override public String id() { return ID; }

    @Override public Frequency frequency() { return Frequency.MINUTE; }

    @Override public List<String> instruments() { return underlyings; }

    @Override public Map<String, Object> params() { return params; }

    @Override
    public void onBar(MarketView m, StrategyContext ctx) {
        LocalTime now = m.now().toLocalTime();
        if (now.isBefore(entryStart) || now.isAfter(entryEnd)) return;
        for (String u : underlyings) {
            if (ctx.entriesToday(ID, u) > 0) continue;
            tryEnter(u, m, ctx);
        }
    }

    private void tryEnter(String u, MarketView m, StrategyContext ctx) {
        List<Bar> today = m.intradayBars(u);
        List<Bar> daily = m.dailyBars(u, 30);
        DayTypeClassifier.Result c = classifier.classify(today, daily, m.vix(), m.vixPrevClose());
        if (c.type() != DayType.TREND_UP && c.type() != DayType.TREND_DOWN) return;
        boolean up = c.type() == DayType.TREND_UP;

        // Enter the first minute the trend is confirmed (once per day); the classifier's extension
        // cap already refuses entries that would chase a move far beyond the range.
        double orHigh = (double) c.features().get("orHigh");
        double orLow = (double) c.features().get("orLow");

        double spot = today.get(today.size() - 1).close();
        int step = Instruments.strikeStep(u);
        LocalDate expiry = pickExpiry(u, m);
        int atm = Instruments.atmStrike(u, spot);
        OptionType type = up ? OptionType.CE : OptionType.PE;
        int longStrike = up ? atm - itmSteps * step : atm + itmSteps * step;
        int shortStrike = up ? longStrike + widthSteps * step : longStrike - widthSteps * step;
        Contract longC = new Contract(u, expiry, longStrike, type);
        Contract shortC = new Contract(u, expiry, shortStrike, type);
        Quote lq = m.quote(longC), sq = m.quote(shortC);
        if (lq == null || sq == null) return;

        double debit = lq.buyPrice() - sq.sellPrice();
        double width = widthSteps * step;
        if (debit <= 0 || debit > maxDebitFraction * width) {
            ctx.note(ID, u + " skipped: debit " + round(debit) + " vs width " + width);
            return;
        }
        int lot = m.lotSize(u);
        double worstPerLot = debit * lot;
        int lots = ctx.risk().sizeFor(worstPerLot * premiumStopFraction, maxLots);
        if (lots < 1) {
            ctx.note(ID, u + " skipped: one lot risks " + Math.round(worstPerLot * premiumStopFraction) + " > budget");
            return;
        }
        int qty = lots * lot;
        double maxProfit = (width - debit) * qty;

        ExitRules rules = new ExitRules();
        double orMid = (orHigh + orLow) / 2;
        if (up) rules.priceStopBelow = orMid; else rules.priceStopAbove = orMid;
        rules.maxLoss = debit * qty * premiumStopFraction;
        rules.target = maxProfit * targetFractionOfMax;
        rules.trailActivate = maxProfit * trailActivateFraction;
        rules.trailLockFraction = trailLock;
        rules.timeExit = exitTime;

        Map<String, Object> meta = new LinkedHashMap<>(c.features());
        meta.put("dayType", c.type().name());
        meta.put("debit", round(debit));
        meta.put("lots", lots);
        meta.put("expiry", expiry.toString());
        TradePlan plan = new TradePlan(ID, u, CostModel.Product.OPTIONS,
                List.of(Leg.option(longC, Side.BUY, qty), Leg.option(shortC, Side.SELL, qty)),
                rules, rules.maxLoss, (up ? "Bull" : "Bear") + " call/put debit spread on " + c.type(), meta);
        ctx.open(plan);
    }

    private LocalDate pickExpiry(String u, MarketView m) {
        LocalDate d = m.today();
        LocalDate e = m.expiries().nearest(u, d);
        while (m.expiries().tradingDaysTo(d, e) < minDaysToExpiry) {
            e = m.expiries().nearest(u, e.plusDays(1));
        }
        return e;
    }

    private static double round(double v) {
        return Math.round(v * 100) / 100.0;
    }
}
