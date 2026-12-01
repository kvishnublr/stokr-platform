package com.stokr.core.strategy;

import com.stokr.core.engine.ExitRules;
import com.stokr.core.engine.OpenTrade;
import com.stokr.core.market.MarketView;
import com.stokr.core.model.Leg;
import com.stokr.core.model.Side;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.stokr.core.strategy.NeutralOptions.*;

/**
 * Double calendar. Sells this week's call and put about half an expected move out and buys the
 * same strikes on the next expiry. The near options lose value faster than the later ones; being
 * long the later options means a volatility spike cushions the position instead of hurting it.
 * Paid as a debit (the most it can lose, in practice). Takes profit at a share of the debit,
 * stops at half the debit lost, and is out the day before the near expiry.
 */
public final class DoubleCalendarStrategy implements Strategy {

    public static final String ID = "DOUBLE_CALENDAR";

    private final List<String> underlyings;
    private final int minDte, maxDte, exitDte, maxLots;
    private final double emMultiple, vixMax, targetDebitFraction, stopDebitFraction, maxGapLossPct;
    private final Map<String, Object> params = new LinkedHashMap<>();

    public DoubleCalendarStrategy(Map<String, Object> o) {
        ParamReader r = new ParamReader(o);
        underlyings = r.list("underlyings", List.of("NIFTY"));
        minDte = r.integer("minDte", 3);
        maxDte = r.integer("maxDte", 6);
        exitDte = r.integer("exitDte", 1);
        emMultiple = r.num("emMultiple", 0.5);
        vixMax = r.num("vixMax", 20);
        targetDebitFraction = r.num("targetDebitFraction", 0.3);
        stopDebitFraction = r.num("stopDebitFraction", 0.5);
        maxGapLossPct = r.num("maxGapLossPct", 3.0);
        maxLots = r.integer("maxLots", 4);
        params.put("underlyings", underlyings);
        params.put("minDte", minDte);
        params.put("maxDte", maxDte);
        params.put("exitDte", exitDte);
        params.put("emMultiple", emMultiple);
        params.put("vixMax", vixMax);
        params.put("targetDebitFraction", targetDebitFraction);
        params.put("stopDebitFraction", stopDebitFraction);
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
            if (m.expiries().tradingDaysTo(m.today(), firstExpiry(t)) <= exitDte) ctx.close(t, "BEFORE_NEAR_EXPIRY");
        }
        double vix = m.vix();
        if (Double.isNaN(vix) || vix > vixMax) return;
        for (String u : underlyings) {
            if (ctx.openTrades(ID).stream().noneMatch(t -> t.reference.equals(u))) enter(u, m, ctx, vix);
        }
    }

    private void enter(String u, MarketView m, StrategyContext ctx, double vix) {
        if (m.intradayBars(u).isEmpty()) return;
        double spot = m.price(u);
        LocalDate near = expiryWithin(m, u, minDte, maxDte);
        if (near == null) return;
        LocalDate far = nextExpiry(m, u, near);
        double em = expectedMove(m, u, spot, near) * emMultiple;
        int kc = strikeAbove(u, spot + em), kp = strikeBelow(u, spot - em);
        List<Leg> unit = List.of(Leg.option(call(u, near, kc), Side.SELL, 1), Leg.option(call(u, far, kc), Side.BUY, 1),
                Leg.option(put(u, near, kp), Side.SELL, 1), Leg.option(put(u, far, kp), Side.BUY, 1));
        Double net = netCredit(m, unit);
        if (net == null || net >= 0) return;
        double debit = -net;
        int lot = m.lotSize(u);
        int lots = lots(ctx, stopDebitFraction * debit * lot, debit * lot, maxGapLossPct, maxLots);
        if (lots < 1) {
            ctx.note(ID, u + " skipped: stop/debit over budget (debit " + r2(debit) + ")");
            return;
        }
        int qty = lots * lot;
        ExitRules rules = new ExitRules();
        rules.exitsOnDailyClose = true;
        rules.target = targetDebitFraction * debit * qty;
        rules.maxLoss = stopDebitFraction * debit * qty;
        rules.hardMaxLoss = 0.9 * debit * qty;
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("debit", r2(debit));
        meta.put("vix", r2(vix));
        meta.put("nearExpiry", near.toString());
        meta.put("farExpiry", far.toString());
        meta.put("lots", lots);
        ctx.open(plan(ID, u, scale(unit, qty), rules, rules.maxLoss,
                "Double calendar " + kp + "/" + kc + ": sell " + near + ", buy " + far + " for " + r2(debit), meta));
    }
}
