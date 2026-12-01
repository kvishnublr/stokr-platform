package com.stokr.core.strategy;

import com.stokr.core.engine.ExitRules;
import com.stokr.core.engine.OpenTrade;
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
 * Weekend decay condor. Options lose two calendar days of time value over a weekend (or more over a
 * long weekend) while the market is shut. At the close of the last trading day before a 2+ day break,
 * sells an iron condor about one expected move wide on the nearest expiry, and buys it back at the
 * close of the next trading day. Defined risk; skipped when VIX is out of its normal band or the day
 * itself was a big move.
 */
public final class WeekendThetaCondorStrategy implements Strategy {

    public static final String ID = "WEEKEND_THETA_CONDOR";

    private final List<String> underlyings;
    private final int minDte, maxDte, wingSteps, maxLots;
    private final double emMultiple, vixMin, vixMax, maxDayMovePct, minCreditToWidth, stopCreditMultiple, maxGapLossPct;
    private final Map<String, Object> params = new LinkedHashMap<>();

    public WeekendThetaCondorStrategy(Map<String, Object> o) {
        ParamReader r = new ParamReader(o);
        underlyings = r.list("underlyings", List.of("NIFTY"));
        minDte = r.integer("minDte", 2);
        maxDte = r.integer("maxDte", 7);
        emMultiple = r.num("emMultiple", 1.0);
        wingSteps = r.integer("wingSteps", 4);
        vixMin = r.num("vixMin", 10);
        vixMax = r.num("vixMax", 25);
        maxDayMovePct = r.num("maxDayMovePct", 1.5);
        minCreditToWidth = r.num("minCreditToWidth", 0.08);
        stopCreditMultiple = r.num("stopCreditMultiple", 1.5);
        maxGapLossPct = r.num("maxGapLossPct", 3.0);
        maxLots = r.integer("maxLots", 4);
        params.put("underlyings", underlyings);
        params.put("minDte", minDte);
        params.put("maxDte", maxDte);
        params.put("emMultiple", emMultiple);
        params.put("wingSteps", wingSteps);
        params.put("vixMin", vixMin);
        params.put("vixMax", vixMax);
        params.put("maxDayMovePct", maxDayMovePct);
        params.put("minCreditToWidth", minCreditToWidth);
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
            if (m.today().isAfter(t.entryTime.toLocalDate())) ctx.close(t, "AFTER_WEEKEND");
        }
        if (calendarDaysToNextSession(m) < 3) return;
        for (String u : underlyings) {
            if (ctx.openTrades(ID).stream().noneMatch(t -> t.reference.equals(u))) enter(u, m, ctx);
        }
    }

    /** Calendar days until the next trading session (1 on a normal weekday, 3 on a Friday). */
    static int calendarDaysToNextSession(MarketView m) {
        LocalDate today = m.today();
        for (int d = 1; d <= 7; d++) {
            if (m.expiries().tradingDaysTo(today, today.plusDays(d)) >= 1) return d;
        }
        return 1;
    }

    private void enter(String u, MarketView m, StrategyContext ctx) {
        List<Bar> bars = withToday(m, u, 5);
        if (bars.size() < 2 || m.intradayBars(u).isEmpty()) return;
        double spot = bars.get(bars.size() - 1).close(), prev = bars.get(bars.size() - 2).close();
        double vix = m.vix();
        if (Double.isNaN(vix) || vix < vixMin || vix > vixMax || Math.abs(spot / prev - 1) * 100 > maxDayMovePct) return;
        LocalDate e = expiryWithin(m, u, minDte, maxDte);
        if (e == null) return;
        double em = expectedMove(m, u, spot, e) * emMultiple;
        int sc = strikeAbove(u, spot + em), sp = strikeBelow(u, spot - em);
        int width = wingSteps * com.stokr.core.market.Instruments.strikeStep(u);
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
        rules.maxLoss = stopCreditMultiple * credit * qty;
        rules.hardMaxLoss = 0.8 * (width - credit) * qty;
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("credit", r2(credit));
        meta.put("vix", r2(vix));
        meta.put("expiry", e.toString());
        meta.put("lots", lots);
        ctx.open(plan(ID, u, scale(unit, qty), rules, rules.maxLoss,
                "Weekend decay: sell " + sp + "/" + sc + " condor to " + e + " for " + r2(credit), meta));
    }
}
