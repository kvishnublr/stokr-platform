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
import java.util.ArrayList;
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
public final class RangeExpiryCondorStrategy implements Strategy, Explainable {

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
    /** No new condors before this day (a pause after a bad month); open trades are still managed. */
    private final LocalDate pausedUntil;
    private final DayTypeClassifier classifier;
    private final Map<String, Object> params;
    private final Map<String, Map<String, Object>> decisions = new java.util.concurrent.ConcurrentHashMap<>();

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
        Object pu = overrides == null ? null : overrides.get("pausedUntil");
        LocalDate pause = null;
        try {
            if (pu != null && !pu.toString().isBlank()) pause = LocalDate.parse(pu.toString().trim());
        } catch (Exception ignored) {
            // unreadable date: not paused
        }
        this.pausedUntil = pause;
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
        if (pausedUntil != null) p.put("pausedUntil", pausedUntil.toString());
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
    public Map<String, Map<String, Object>> decisions() {
        return Map.copyOf(decisions);
    }

    @Override
    public void onBar(MarketView m, StrategyContext ctx) {
        LocalTime now = m.now().toLocalTime();
        boolean inWindow = !now.isBefore(entryStart) && !now.isAfter(entryEnd);
        for (String u : underlyings) {
            Decision d = decide(u, m, ctx, now, inWindow);
            if (d.plan() != null && inWindow) {
                boolean opened = ctx.open(d.plan()).isPresent();
                d.info().put("status", opened ? "TRADED" : "REFUSED");
                d.info().put("reason", opened ? "Condor opened: " + d.plan().reason()
                        : "Risk or margin rules refused the trade (see engine events)");
            }
            decisions.put(u, d.info());
        }
    }

    private record Decision(Map<String, Object> info, TradePlan plan) {}

    /** What the strategy would do now for {@code u}, with the checks behind it; a plan only when it may enter. */
    private Decision decide(String u, MarketView m, StrategyContext ctx, LocalTime now, boolean inWindow) {
        LocalDate today = m.today();
        LocalDate expiry = m.expiries().nearest(u, today);
        int dte = m.expiries().tradingDaysTo(today, expiry);
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("underlying", u);
        d.put("day", today.toString());
        d.put("time", now.toString());
        d.put("expiry", expiry.toString());
        d.put("daysToExpiry", dte);
        d.put("entryWindow", entryStart + "-" + entryEnd);

        if (pausedUntil != null && today.isBefore(pausedUntil)) {
            return status(d, "PAUSED", "Paused until " + pausedUntil + " (monthly loss limit nearly used)");
        }
        if (dte > maxDaysToExpiry || (dte == 1 && !tradeDayBefore)) {
            return status(d, "NOT_TODAY", (maxDaysToExpiry == 1 && !tradeDayBefore ? "Trades on expiry day only" : "Outside the trading days")
                    + "; next expiry " + expiry);
        }
        if (dte == 1 && skipBeforeLongBreak && expiry.toEpochDay() - today.toEpochDay() > 1
                && !(today.getDayOfWeek() == java.time.DayOfWeek.FRIDAY && expiry.toEpochDay() - today.toEpochDay() == 3)) {
            return status(d, "NOT_TODAY", "Day before a holiday break");
        }
        Map<String, Object> previous = decisions.get(u);
        boolean sameDay = previous != null && today.toString().equals(previous.get("day"));
        if (ctx.entriesToday(ID, u) > 0) {
            Map<String, Object> kept = sameDay ? new LinkedHashMap<>(previous) : d;
            kept.put("time", now.toString());
            return status(kept, "TRADED", sameDay && "TRADED".equals(previous.get("status"))
                    ? (String) previous.get("reason") : "A condor was already opened today");
        }
        if (now.isAfter(entryEnd)) {
            if (sameDay && !"WINDOW_CLOSED".equals(previous.get("status"))) {
                Map<String, Object> kept = new LinkedHashMap<>(previous);
                kept.put("time", now.toString());
                return status(kept, "WINDOW_CLOSED", "No trade today. At the last check: " + previous.get("reason"));
            }
            if (sameDay) return new Decision(new LinkedHashMap<>(previous), null);
            return status(d, "WINDOW_CLOSED", "Entry window " + entryStart + "-" + entryEnd + " has passed");
        }
        List<Bar> bars = m.intradayBars(u);
        if (bars.isEmpty() || now.isBefore(classifier.openingRangeEnd())) {
            return status(d, "WAITING", "Opening range forms until " + classifier.openingRangeEnd() + "; entry window " + entryStart + "-" + entryEnd);
        }

        DayTypeClassifier.Result c = classifier.classify(bars, m.dailyBars(u, 30), m.vix(), m.vixPrevClose());
        Map<String, Object> f = c.features();
        d.put("dayType", c.type().name());
        d.put("why", f.get("why"));
        d.put("spot", f.get("close"));
        d.put("features", new LinkedHashMap<>(f));
        d.put("checks", checks(f, dte));
        if (c.type() != DayType.RANGE) return status(d, "SITTING_OUT", "Not a quiet range day: " + f.get("why"));

        double spot = bars.get(bars.size() - 1).close();
        int step = Instruments.strikeStep(u);
        int atm = Instruments.atmStrike(u, spot);
        Quote atmCe = m.quote(new Contract(u, expiry, atm, OptionType.CE));
        Quote atmPe = m.quote(new Contract(u, expiry, atm, OptionType.PE));
        if (atmCe == null || atmPe == null) return status(d, "SITTING_OUT", "No at-the-money option quotes");
        double straddle = atmCe.mid() + atmPe.mid();
        double buffer = Math.max(straddleBufferFraction * straddle, spot * minBufferPct / 100);

        double orHigh = (double) f.get("orHigh");
        double orLow = (double) f.get("orLow");
        int shortCall = (int) (Math.ceil((Math.max(orHigh, spot) + buffer) / step) * step);
        int shortPut = (int) (Math.floor((Math.min(orLow, spot) - buffer) / step) * step);
        int longCall = shortCall + wingSteps * step;
        int longPut = shortPut - wingSteps * step;

        Contract sc = new Contract(u, expiry, shortCall, OptionType.CE);
        Contract lc = new Contract(u, expiry, longCall, OptionType.CE);
        Contract sp = new Contract(u, expiry, shortPut, OptionType.PE);
        Contract lp = new Contract(u, expiry, longPut, OptionType.PE);
        Quote qsc = m.quote(sc), qlc = m.quote(lc), qsp = m.quote(sp), qlp = m.quote(lp);
        if (qsc == null || qlc == null || qsp == null || qlp == null) return status(d, "SITTING_OUT", "Missing option quotes for the strikes");

        double credit = qsc.sellPrice() + qsp.sellPrice() - qlc.buyPrice() - qlp.buyPrice();
        double width = wingSteps * step;
        int lot = m.lotSize(u);
        double stopPerLot = credit * stopCreditMultiple * lot;
        int lots = ctx.risk().sizeFor(stopPerLot, Math.max(1, width - credit) * lot, maxLots);   // worst case capped too
        double tol = strikeStopTolerancePct / 100;
        Map<String, Object> cand = new LinkedHashMap<>();
        cand.put("longPut", longPut);
        cand.put("shortPut", shortPut);
        cand.put("shortCall", shortCall);
        cand.put("longCall", longCall);
        cand.put("credit", round(credit));
        cand.put("straddle", round(straddle));
        cand.put("buffer", round(buffer));
        cand.put("lots", lots);
        cand.put("qty", lots * lot);
        cand.put("risk", Math.round(stopPerLot * lots));
        cand.put("target", Math.round(credit * targetCreditFraction * lots * lot));
        cand.put("stopAbove", round(shortCall * (1 - tol)));
        cand.put("stopBelow", round(shortPut * (1 + tol)));
        cand.put("maxProfit", Math.round(credit * lots * lot));
        cand.put("maxLossAtExpiry", Math.round((width - credit) * lots * lot));
        d.put("candidate", cand);

        if (credit < minCreditToWidth * width) {
            if (inWindow) ctx.note(ID, u + " skipped: credit " + round(credit) + " < " + round(minCreditToWidth * width));
            return status(d, "SKIPPED", "Credit " + round(credit) + " is below the minimum " + round(minCreditToWidth * width));
        }
        if (lots < 1) {
            if (inWindow) ctx.note(ID, u + " skipped: one lot risks " + Math.round(stopPerLot) + " > budget");
            return status(d, "SKIPPED", "One lot risks Rs " + Math.round(stopPerLot) + ", more than the trade budget");
        }
        if (!inWindow) return status(d, "READY", "Range day so far; the entry window opens at " + entryStart);

        int qty = lots * lot;
        ExitRules rules = new ExitRules();
        rules.priceStopAbove = shortCall * (1 - tol);
        rules.priceStopBelow = shortPut * (1 + tol);
        rules.maxLoss = credit * stopCreditMultiple * qty;
        rules.target = credit * targetCreditFraction * qty;
        rules.timeExit = dte == 0 ? expiryDayExit : dayBeforeExit;

        Map<String, Object> meta = new LinkedHashMap<>(f);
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
        d.put("status", "ENTRY");
        d.put("reason", "All checks pass: opening the condor");
        return new Decision(d, plan);
    }

    private static Decision status(Map<String, Object> d, String status, String reason) {
        d.put("status", status);
        d.put("reason", reason);
        return new Decision(d, null);
    }

    /** The day-type rules as a checklist: value, limit and whether it passes. */
    private List<Map<String, Object>> checks(Map<String, Object> f, int dte) {
        List<Map<String, Object>> out = new ArrayList<>();
        DayTypeClassifier.Params p = classifier.params();
        out.add(check("Expiry", dte == 0 ? "today" : dte + " day(s) away", dte == 0 ? "expiry day" : "day before", true));
        if (!f.containsKey("gapPct")) return out;
        double gap = num(f, "gapPct"), orAtr = num(f, "orToAtr"), vix = num(f, "vixRisePct"), slope = num(f, "vwapSlopePct");
        double close = num(f, "close"), hi = num(f, "orHigh"), lo = num(f, "orLow");
        out.add(check("Opening gap", round(gap) + "%", "within ±" + p.rangeMaxGapPct() + "%", Math.abs(gap) <= p.rangeMaxGapPct()));
        out.add(check("Opening range vs daily ATR", round(orAtr) + "x", "≤ " + p.rangeMaxOrToAtr() + "x", orAtr <= p.rangeMaxOrToAtr()));
        out.add(check("India VIX change", round(vix) + "%", "≤ +" + p.rangeMaxVixRisePct() + "%", vix <= p.rangeMaxVixRisePct()));
        out.add(check("VWAP slope (30 min)", round(slope) + "%", "within ±" + p.rangeMaxVwapSlopePct() + "%", Math.abs(slope) <= p.rangeMaxVwapSlopePct()));
        out.add(check("NIFTY inside opening range", String.format("%.0f in %.0f-%.0f", close, lo, hi), "inside", close <= hi && close >= lo));
        return out;
    }

    private static Map<String, Object> check(String name, String value, String limit, boolean pass) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", name);
        m.put("value", value);
        m.put("limit", limit);
        m.put("pass", pass);
        return m;
    }

    private static double num(Map<String, Object> f, String k) {
        Object v = f.get(k);
        return v instanceof Number n ? n.doubleValue() : Double.NaN;
    }

    private static double round(double v) {
        return Math.round(v * 100) / 100.0;
    }
}
