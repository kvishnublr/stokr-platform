package com.stokr.core.strategy;

import com.stokr.core.engine.ExitRules;
import com.stokr.core.engine.OpenTrade;
import com.stokr.core.market.Instruments;
import com.stokr.core.market.MarketView;
import com.stokr.core.model.Bar;
import com.stokr.core.model.Leg;
import com.stokr.core.model.Side;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.stokr.core.strategy.NeutralOptions.*;

/**
 * Sell after a fear spike. When India VIX is well above its 20-day average and has started to fall
 * (fear fading), option premium is at its richest just as it is most likely to shrink. Sells an iron
 * condor about 1.25 expected moves wide on a near expiry; takes profit at half the credit, stops when
 * the credit is lost again or on a close beyond a short strike, and is out the day before expiry.
 */
public final class VixSpikeCondorStrategy implements Strategy {

    public static final String ID = "VIX_SPIKE_CONDOR";

    private final List<String> underlyings;
    private final int vixAvgDays, minDte, maxDte, exitDte, wingSteps, maxLots;
    private final double spikeRatio, vixMax, emMultiple, minCreditToWidth, targetCreditFraction, stopCreditMultiple, maxGapLossPct;
    private final Map<String, Object> params = new LinkedHashMap<>();

    public VixSpikeCondorStrategy(Map<String, Object> o) {
        ParamReader r = new ParamReader(o);
        underlyings = r.list("underlyings", List.of("NIFTY"));
        vixAvgDays = r.integer("vixAvgDays", 20);
        spikeRatio = r.num("spikeRatio", 1.25);
        vixMax = r.num("vixMax", 40);
        minDte = r.integer("minDte", 3);
        maxDte = r.integer("maxDte", 8);
        exitDte = r.integer("exitDte", 1);
        emMultiple = r.num("emMultiple", 1.25);
        wingSteps = r.integer("wingSteps", 5);
        minCreditToWidth = r.num("minCreditToWidth", 0.10);
        targetCreditFraction = r.num("targetCreditFraction", 0.5);
        stopCreditMultiple = r.num("stopCreditMultiple", 1.0);
        maxGapLossPct = r.num("maxGapLossPct", 3.0);
        maxLots = r.integer("maxLots", 4);
        params.put("underlyings", underlyings);
        params.put("vixAvgDays", vixAvgDays);
        params.put("spikeRatio", spikeRatio);
        params.put("vixMax", vixMax);
        params.put("minDte", minDte);
        params.put("maxDte", maxDte);
        params.put("exitDte", exitDte);
        params.put("emMultiple", emMultiple);
        params.put("wingSteps", wingSteps);
        params.put("minCreditToWidth", minCreditToWidth);
        params.put("targetCreditFraction", targetCreditFraction);
        params.put("stopCreditMultiple", stopCreditMultiple);
        params.put("maxGapLossPct", maxGapLossPct);
        params.put("maxLots", maxLots);
    }

    @Override public String id() { return ID; }
    @Override public Frequency frequency() { return Frequency.DAILY; }
    @Override public List<String> instruments() { return underlyings; }
    @Override public Map<String, Object> params() { return params; }

    @Override
    public void onBar(MarketView m, StrategyContext ctx) {
        for (OpenTrade t : ctx.openTrades(ID)) {
            if (m.expiries().tradingDaysTo(m.today(), firstExpiry(t)) <= exitDte) ctx.close(t, "BEFORE_EXPIRY");
        }
        List<Bar> vixHist = m.dailyBars(Instruments.VIX, vixAvgDays);
        double vix = m.vix();
        if (vixHist.size() < vixAvgDays || Double.isNaN(vix) || vix > vixMax) return;
        double avg = vixHist.stream().mapToDouble(Bar::close).average().orElse(Double.NaN);
        if (!(vix >= spikeRatio * avg && vix < m.vixPrevClose())) return;
        for (String u : underlyings) {
            if (ctx.openTrades(ID).stream().noneMatch(t -> t.reference.equals(u))) enter(u, m, ctx, vix, avg);
        }
    }

    private void enter(String u, MarketView m, StrategyContext ctx, double vix, double avg) {
        if (m.intradayBars(u).isEmpty()) return;
        double spot = m.price(u);
        LocalDate e = expiryWithin(m, u, minDte, maxDte);
        if (e == null) return;
        double em = expectedMove(m, u, spot, e) * emMultiple;
        int sc = strikeAbove(u, spot + em), sp = strikeBelow(u, spot - em);
        int width = wingSteps * Instruments.strikeStep(u);
        List<Leg> unit = List.of(Leg.option(call(u, e, sc), Side.SELL, 1), Leg.option(call(u, e, sc + width), Side.BUY, 1),
                Leg.option(put(u, e, sp), Side.SELL, 1), Leg.option(put(u, e, sp - width), Side.BUY, 1));
        Double credit = netCredit(m, unit);
        if (credit == null || credit < minCreditToWidth * width) return;
        int lot = m.lotSize(u);
        int lots = lots(ctx, stopCreditMultiple * credit * lot, (width - credit) * lot, maxGapLossPct, maxLots);
        if (lots < 1) {
            ctx.note(ID, u + " skipped: stop/gap risk over budget (credit " + r2(credit) + ")");
            return;
        }
        int qty = lots * lot;
        ExitRules rules = new ExitRules();
        rules.exitsOnDailyClose = true;
        rules.target = targetCreditFraction * credit * qty;
        rules.maxLoss = stopCreditMultiple * credit * qty;
        rules.priceStopAbove = (double) sc;
        rules.priceStopBelow = (double) sp;
        rules.hardMaxLoss = 0.8 * (width - credit) * qty;
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("credit", r2(credit));
        meta.put("vix", r2(vix));
        meta.put("vixAvg", r2(avg));
        meta.put("expiry", e.toString());
        meta.put("lots", lots);
        ctx.open(plan(ID, u, scale(unit, qty), rules, rules.maxLoss,
                "VIX " + r2(vix) + " vs avg " + r2(avg) + ", falling: sell " + sp + "/" + sc + " condor to " + e, meta));
    }
}
