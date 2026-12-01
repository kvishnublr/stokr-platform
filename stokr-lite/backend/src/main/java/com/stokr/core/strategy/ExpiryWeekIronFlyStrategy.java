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
 * Expiry-week iron fly. Time value falls fastest in the last days before expiry. A few trading days
 * before expiry, sells the at-the-money call and put with wings, and is out at the close the day
 * before expiry (no expiry-day margin or settlement risk). Takes profit at a share of the credit and
 * stops at a share of it lost. Skipped after a big day or when VIX is out of band.
 */
public final class ExpiryWeekIronFlyStrategy implements Strategy {

    public static final String ID = "EXPIRY_WEEK_IRON_FLY";

    private final List<String> underlyings;
    private final int entryDte, exitDte, wingSteps, maxLots;
    private final double vixMin, vixMax, maxDayMovePct, targetCreditFraction, stopCreditFraction, maxGapLossPct;
    private final Map<String, Object> params = new LinkedHashMap<>();

    public ExpiryWeekIronFlyStrategy(Map<String, Object> o) {
        ParamReader r = new ParamReader(o);
        underlyings = r.list("underlyings", List.of("NIFTY"));
        entryDte = r.integer("entryDte", 3);
        exitDte = r.integer("exitDte", 1);
        wingSteps = r.integer("wingSteps", 4);
        vixMin = r.num("vixMin", 10);
        vixMax = r.num("vixMax", 22);
        maxDayMovePct = r.num("maxDayMovePct", 1.2);
        targetCreditFraction = r.num("targetCreditFraction", 0.3);
        stopCreditFraction = r.num("stopCreditFraction", 0.5);
        maxGapLossPct = r.num("maxGapLossPct", 3.0);
        maxLots = r.integer("maxLots", 4);
        params.put("underlyings", underlyings);
        params.put("entryDte", entryDte);
        params.put("exitDte", exitDte);
        params.put("wingSteps", wingSteps);
        params.put("vixMin", vixMin);
        params.put("vixMax", vixMax);
        params.put("maxDayMovePct", maxDayMovePct);
        params.put("targetCreditFraction", targetCreditFraction);
        params.put("stopCreditFraction", stopCreditFraction);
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
        for (String u : underlyings) {
            if (ctx.openTrades(ID).stream().noneMatch(t -> t.reference.equals(u))) enter(u, m, ctx);
        }
    }

    private void enter(String u, MarketView m, StrategyContext ctx) {
        List<Bar> bars = withToday(m, u, 5);
        if (bars.size() < 2 || m.intradayBars(u).isEmpty()) return;
        LocalDate e = m.expiries().nearest(u, m.today());
        if (m.expiries().tradingDaysTo(m.today(), e) != entryDte) return;
        double spot = bars.get(bars.size() - 1).close(), prev = bars.get(bars.size() - 2).close();
        double vix = m.vix();
        if (Double.isNaN(vix) || vix < vixMin || vix > vixMax || Math.abs(spot / prev - 1) * 100 > maxDayMovePct) return;
        int atm = Instruments.atmStrike(u, spot);
        int width = wingSteps * Instruments.strikeStep(u);
        List<Leg> unit = List.of(Leg.option(call(u, e, atm), Side.SELL, 1), Leg.option(call(u, e, atm + width), Side.BUY, 1),
                Leg.option(put(u, e, atm), Side.SELL, 1), Leg.option(put(u, e, atm - width), Side.BUY, 1));
        Double credit = netCredit(m, unit);
        if (credit == null || credit <= 0 || credit >= width) return;
        int lot = m.lotSize(u);
        int lots = lots(ctx, stopCreditFraction * credit * lot, (width - credit) * lot, maxGapLossPct, maxLots);
        if (lots < 1) {
            ctx.note(ID, u + " skipped: stop/gap risk over budget (credit " + r2(credit) + ")");
            return;
        }
        int qty = lots * lot;
        ExitRules rules = new ExitRules();
        rules.exitsOnDailyClose = true;
        rules.target = targetCreditFraction * credit * qty;
        rules.maxLoss = stopCreditFraction * credit * qty;
        rules.hardMaxLoss = 0.8 * (width - credit) * qty;
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("credit", r2(credit));
        meta.put("vix", r2(vix));
        meta.put("expiry", e.toString());
        meta.put("lots", lots);
        ctx.open(plan(ID, u, scale(unit, qty), rules, rules.maxLoss,
                "Expiry-week iron fly at " + atm + " +/-" + width + " to " + e + " for " + r2(credit), meta));
    }
}
