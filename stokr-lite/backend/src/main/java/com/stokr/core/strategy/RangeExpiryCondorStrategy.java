package com.stokr.core.strategy;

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
 * Range-day expiry iron condor. Only on expiry day (optionally also the day before), only when the
 * classifier calls the session RANGE. Short strikes sit outside the opening range plus a buffer
 * sized from the at-the-money straddle (the market's own estimate of the remaining move); long
 * wings cap the loss. The stop is on the index itself crossing a short strike, so a bad option
 * quote can never block it; a rupee backstop limits the loss to a multiple of the credit.
 */
public final class RangeExpiryCondorStrategy implements Strategy {

    public static final String ID = "RANGE_EXPIRY_CONDOR";

    private final List<String> underlyings;
    private final LocalTime entryStart;
    private final LocalTime entryEnd;
    private final LocalTime expiryDayExit;
    private final LocalTime dayBeforeExit;
    private final boolean tradeDayBefore;
    /** Trades only when expiry is at most this many trading days away (1 = expiry day and the day before). */
    private final int maxDaysToExpiry;
    /** Skip day-before trades when a holiday sits between today and expiry (risk builds up over the break). */
    private final boolean skipBeforeLongBreak;
    private final double straddleBufferFraction;
    private final double minBufferPct;
    private final int wingSteps;
    private final double minCreditToWidth;
    private final double stopCreditMultiple;
    private final double targetCreditFraction;
    private final double strikeStopTolerancePct;
    private final int maxLots;
    private final DayTypeClassifier classifier;
    private final Map<String, Object> params;

    public RangeExpiryCondorStrategy(Map<String, Object> overrides) {
        ParamReader r = new ParamReader(overrides);
        this.underlyings = r.list("underlyings", List.of("NIFTY"));
        this.entryStart = r.time("entryStart", LocalTime.of(9, 50));
        this.entryEnd = r.time("entryEnd", LocalTime.of(10, 45));
        this.expiryDayExit = r.time("expiryDayExit", LocalTime.of(14, 15));
        this.dayBeforeExit = r.time("dayBeforeExit", LocalTime.of(15, 10));
        this.tradeDayBefore = r.bool("tradeDayBefore", false);
        this.maxDaysToExpiry = r.integer("maxDaysToExpiry", 1);
        this.skipBeforeLongBreak = r.bool("skipBeforeLongBreak", false);
        this.straddleBufferFraction = r.num("straddleBufferFraction", 0.6);
        this.minBufferPct = r.num("minBufferPct", 0.25);
        this.wingSteps = r.integer("wingSteps", 3);
        this.minCreditToWidth = r.num("minCreditToWidth", 0.12);
        this.stopCreditMultiple = r.num("stopCreditMultiple", 1.0);
        this.targetCreditFraction = r.num("targetCreditFraction", 0.7);
        this.strikeStopTolerancePct = r.num("strikeStopTolerancePct", 0.05);
        this.maxLots = r.integer("maxLots", 4);
        DayTypeClassifier.Params d = DayTypeClassifier.Params.defaults();
        this.classifier = new DayTypeClassifier(new DayTypeClassifier.Params(
                r.integer("orMinutes", d.orMinutes()), d.noTradeGapPct(), d.noTradeVixRisePct(),
                r.num("rangeMaxGapPct", d.rangeMaxGapPct()), r.num("rangeMaxOrToAtr", d.rangeMaxOrToAtr()),
                r.num("rangeMaxVixRisePct", d.rangeMaxVixRisePct()), r.num("rangeMaxVwapSlopePct", d.rangeMaxVwapSlopePct()),
                d.trendMaxExtensionAtr()));

        Map<String, Object> p = new LinkedHashMap<>();
        p.put("underlyings", underlyings);
        p.put("entryStart", entryStart.toString());
        p.put("entryEnd", entryEnd.toString());
        p.put("expiryDayExit", expiryDayExit.toString());
        p.put("dayBeforeExit", dayBeforeExit.toString());
        p.put("tradeDayBefore", tradeDayBefore);
        p.put("maxDaysToExpiry", maxDaysToExpiry);
        p.put("skipBeforeLongBreak", skipBeforeLongBreak);
        p.put("straddleBufferFraction", straddleBufferFraction);
        p.put("minBufferPct", minBufferPct);
        p.put("wingSteps", wingSteps);
        p.put("minCreditToWidth", minCreditToWidth);
        p.put("stopCreditMultiple", stopCreditMultiple);
        p.put("targetCreditFraction", targetCreditFraction);
        p.put("strikeStopTolerancePct", strikeStopTolerancePct);
        p.put("maxLots", maxLots);
        p.put("orMinutes", classifier.params().orMinutes());
        p.put("rangeMaxGapPct", classifier.params().rangeMaxGapPct());
        p.put("rangeMaxOrToAtr", classifier.params().rangeMaxOrToAtr());
        p.put("rangeMaxVixRisePct", classifier.params().rangeMaxVixRisePct());
        p.put("rangeMaxVwapSlopePct", classifier.params().rangeMaxVwapSlopePct());
        this.params = p;
    }

    @Override public String id() { return ID; }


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
        LocalDate today = m.today();
        LocalDate expiry = m.expiries().nearest(u, today);
        int dte = m.expiries().tradingDaysTo(today, expiry);
        if (dte > maxDaysToExpiry || (dte == 1 && !tradeDayBefore)) return;
        if (dte == 1 && skipBeforeLongBreak && expiry.toEpochDay() - today.toEpochDay() > 1
                && !(today.getDayOfWeek() == java.time.DayOfWeek.FRIDAY && expiry.toEpochDay() - today.toEpochDay() == 3)) return;

        List<Bar> bars = m.intradayBars(u);
        DayTypeClassifier.Result c = classifier.classify(bars, m.dailyBars(u, 30), m.vix(), m.vixPrevClose());
        if (c.type() != DayType.RANGE) return;

        double spot = bars.get(bars.size() - 1).close();
        int step = Instruments.strikeStep(u);
        int atm = Instruments.atmStrike(u, spot);
        Quote atmCe = m.quote(new Contract(u, expiry, atm, OptionType.CE));
        Quote atmPe = m.quote(new Contract(u, expiry, atm, OptionType.PE));
        if (atmCe == null || atmPe == null) return;
        double straddle = atmCe.mid() + atmPe.mid();
        double buffer = Math.max(straddleBufferFraction * straddle, spot * minBufferPct / 100);

        double orHigh = (double) c.features().get("orHigh");
        double orLow = (double) c.features().get("orLow");
        int shortCall = (int) (Math.ceil((Math.max(orHigh, spot) + buffer) / step) * step);
        int shortPut = (int) (Math.floor((Math.min(orLow, spot) - buffer) / step) * step);
        int longCall = shortCall + wingSteps * step;
        int longPut = shortPut - wingSteps * step;

        Contract sc = new Contract(u, expiry, shortCall, OptionType.CE);
        Contract lc = new Contract(u, expiry, longCall, OptionType.CE);
        Contract sp = new Contract(u, expiry, shortPut, OptionType.PE);
        Contract lp = new Contract(u, expiry, longPut, OptionType.PE);
        Quote qsc = m.quote(sc), qlc = m.quote(lc), qsp = m.quote(sp), qlp = m.quote(lp);
        if (qsc == null || qlc == null || qsp == null || qlp == null) return;

        double credit = qsc.sellPrice() + qsp.sellPrice() - qlc.buyPrice() - qlp.buyPrice();
        double width = wingSteps * step;
        if (credit < minCreditToWidth * width) {
            ctx.note(ID, u + " skipped: credit " + round(credit) + " < " + round(minCreditToWidth * width));
            return;
        }
        int lot = m.lotSize(u);
        double stopPerLot = credit * stopCreditMultiple * lot;
        int lots = ctx.risk().sizeFor(stopPerLot, maxLots);
        if (lots < 1) {
            ctx.note(ID, u + " skipped: one lot risks " + Math.round(stopPerLot) + " > budget");
            return;
        }
        int qty = lots * lot;

        ExitRules rules = new ExitRules();
        double tol = strikeStopTolerancePct / 100;
        rules.priceStopAbove = shortCall * (1 - tol);
        rules.priceStopBelow = shortPut * (1 + tol);
        rules.maxLoss = credit * stopCreditMultiple * qty;
        rules.target = credit * targetCreditFraction * qty;
        rules.timeExit = dte == 0 ? expiryDayExit : dayBeforeExit;

        Map<String, Object> meta = new LinkedHashMap<>(c.features());
        meta.put("dayType", c.type().name());
        meta.put("credit", round(credit));
        meta.put("straddle", round(straddle));
        meta.put("daysToExpiry", dte);
        meta.put("lots", lots);
        meta.put("expiry", expiry.toString());
        TradePlan plan = new TradePlan(ID, u, List.of(
                Leg.option(sc, Side.SELL, qty), Leg.option(lc, Side.BUY, qty),
                Leg.option(sp, Side.SELL, qty), Leg.option(lp, Side.BUY, qty)),
                rules, rules.maxLoss, "Iron condor " + shortPut + "/" + shortCall + " on a RANGE day, " + dte + " DTE", meta);
        ctx.open(plan);
    }

    private static double round(double v) {
        return Math.round(v * 100) / 100.0;
    }
}
