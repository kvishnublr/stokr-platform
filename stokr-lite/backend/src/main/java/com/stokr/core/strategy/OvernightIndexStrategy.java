package com.stokr.core.strategy;

import com.stokr.core.cost.CostModel;
import com.stokr.core.engine.ExitRules;
import com.stokr.core.engine.TradePlan;
import com.stokr.core.market.MarketView;
import com.stokr.core.model.Bar;
import com.stokr.core.model.Leg;
import com.stokr.core.model.Side;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Overnight index hold. Much of the index's long-run return has historically come between the close
 * and the next open, while the session itself adds little. Buys NIFTY futures near the close and sells
 * at the next open. Optional filter: only when NIFTY is above its N-day average.
 *
 * <p>Sized as a share of capital in units; real NIFTY futures trade in lots (~Rs 17 lakh notional),
 * so {@code wholeLots=true} applies that constraint.
 */
public final class OvernightIndexStrategy implements Strategy {

    public static final String ID = "OVERNIGHT_INDEX";

    private final String underlying;
    private final double notionalPct, gapRiskPct;
    private final int trendSma;
    private final boolean wholeLots, skipBeforeHolidays;
    private final Map<String, Object> params = new LinkedHashMap<>();

    public OvernightIndexStrategy(Map<String, Object> o) {
        ParamReader r = new ParamReader(o);
        underlying = r.list("underlyings", List.of("NIFTY")).get(0);
        notionalPct = r.num("notionalPct", 50);
        gapRiskPct = r.num("gapRiskPct", 1.5);
        trendSma = r.integer("trendSma", 0);
        wholeLots = r.bool("wholeLots", false);
        skipBeforeHolidays = r.bool("skipBeforeHolidays", false);
        params.put("underlyings", List.of(underlying));
        params.put("notionalPct", notionalPct);
        params.put("gapRiskPct", gapRiskPct);
        params.put("trendSma", trendSma);
        params.put("wholeLots", wholeLots);
        params.put("skipBeforeHolidays", skipBeforeHolidays);
    }

    @Override public String id() { return ID; }
    @Override public Frequency frequency() { return Frequency.DAILY; }
    @Override public List<String> instruments() { return List.of(underlying); }
    @Override public Map<String, Object> params() { return params; }

    @Override
    public void onBar(MarketView m, StrategyContext ctx) {
        if (!ctx.openTrades(ID).isEmpty() || m.intradayBars(underlying).isEmpty()) return;
        if (skipBeforeHolidays && DailyBars.holidayFollows(m, m.today())) return;
        List<Bar> bars = DailyBars.withToday(m, underlying, Math.max(trendSma, 1) + 2);
        double px = bars.get(bars.size() - 1).close();
        if (trendSma > 0 && (bars.size() < trendSma || px < Indicators.smaClose(bars, trendSma))) return;
        int qty = (int) Math.floor(ctx.risk().config().capital() * notionalPct / 100 / px);
        if (wholeLots) qty = qty / m.lotSize(underlying) * m.lotSize(underlying);
        if (qty < 1) {
            ctx.note(ID, "skipped: capital too small for one lot");
            return;
        }
        ExitRules rules = new ExitRules();
        rules.exitAtNextOpen = true;
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("notional", Math.round(qty * px));
        ctx.open(new TradePlan(ID, underlying, CostModel.Product.FUTURES, List.of(Leg.equity(underlying, Side.BUY, qty)),
                rules, qty * px * gapRiskPct / 100, "Overnight hold: buy at the close, sell at the next open", meta));
    }

}
