package com.stokr.core.strategy;

import com.stokr.core.cost.CostModel;
import com.stokr.core.engine.ExitRules;
import com.stokr.core.engine.OpenTrade;
import com.stokr.core.engine.TradePlan;
import com.stokr.core.market.MarketView;
import com.stokr.core.model.Bar;
import com.stokr.core.model.Leg;
import com.stokr.core.model.Side;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Pre-holiday effect. Indian indices have tended to rise on the session before a market holiday.
 * Buys NIFTY futures at the close of the session before that day and sells at its close.
 */
public final class PreHolidayStrategy implements Strategy {

    public static final String ID = "PRE_HOLIDAY";

    private final String underlying;
    private final double notionalPct, gapRiskPct;
    private final boolean holdOverHoliday;
    private final Map<String, Object> params = new LinkedHashMap<>();

    public PreHolidayStrategy(Map<String, Object> o) {
        ParamReader r = new ParamReader(o);
        underlying = r.list("underlyings", List.of("NIFTY")).get(0);
        notionalPct = r.num("notionalPct", 50);
        gapRiskPct = r.num("gapRiskPct", 1.5);
        holdOverHoliday = r.bool("holdOverHoliday", false);
        params.put("underlyings", List.of(underlying));
        params.put("notionalPct", notionalPct);
        params.put("gapRiskPct", gapRiskPct);
        params.put("holdOverHoliday", holdOverHoliday);
    }

    @Override public String id() { return ID; }
    @Override public Frequency frequency() { return Frequency.DAILY; }
    @Override public List<String> instruments() { return List.of(underlying); }
    @Override public Map<String, Object> params() { return params; }

    @Override
    public void onBar(MarketView m, StrategyContext ctx) {
        LocalDate today = m.today();
        for (OpenTrade t : ctx.openTrades(ID)) {
            LocalDate entry = t.entryTime.toLocalDate();
            boolean preHolidayDone = today.isAfter(entry) && !holdOverHoliday;
            if (preHolidayDone) ctx.close(t, "PRE_HOLIDAY_DONE");
        }
        if (!ctx.openTrades(ID).isEmpty() || m.intradayBars(underlying).isEmpty()) return;
        LocalDate next = DailyBars.nextSession(m, today);
        if (!DailyBars.holidayFollows(m, next)) return;
        List<Bar> bars = DailyBars.withToday(m, underlying, 2);
        double px = bars.get(bars.size() - 1).close();
        int qty = (int) Math.floor(ctx.risk().config().capital() * notionalPct / 100 / px);
        if (qty < 1) return;
        ExitRules rules = new ExitRules();
        if (holdOverHoliday) {
            rules.maxHoldDays = 2; // out at the close of the first session after the holiday
        }
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("preHolidaySession", next.toString());
        ctx.open(new TradePlan(ID, underlying, CostModel.Product.FUTURES, List.of(Leg.equity(underlying, Side.BUY, qty)),
                rules, qty * px * gapRiskPct / 100, "Session before a holiday (" + next + ")", meta));
    }
}
