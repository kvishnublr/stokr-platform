package com.stokr.core.live;

import com.stokr.core.cost.CostModel;
import com.stokr.core.engine.ExitRules;
import com.stokr.core.engine.OpenTrade;
import com.stokr.core.engine.TradePlan;
import com.stokr.core.model.Contract;
import com.stokr.core.model.Leg;
import com.stokr.core.model.OptionType;
import com.stokr.core.model.Side;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** What is stored for an open trade so the engine can resume it after a restart. */
public record TradeState(String id, String strategyId, String reference, String product, List<LegState> legs,
                         double[] entryPrices, LocalDateTime entryTime, double entryCharges, double riskRupees,
                         String reason, Map<String, Object> meta, Rules rules, double peakPnl, boolean syntheticEntry) {

    public record LegState(String underlying, LocalDate expiry, Integer strike, String optionType, String equitySymbol,
                           String side, int quantity) {}

    public record Rules(Double priceStopAbove, Double priceStopBelow, Double maxLoss, Double target, Double trailActivate,
                        Double trailLockFraction, LocalTime timeExit, LocalDate timeExitDate, Integer maxHoldDays,
                        Boolean exitsOnDailyClose, Double hardMaxLoss, Boolean exitAtNextOpen) {}

    public static TradeState of(OpenTrade t) {
        List<LegState> legs = new ArrayList<>();
        for (Leg l : t.legs) {
            Contract c = l.contract();
            legs.add(c != null
                    ? new LegState(c.underlying(), c.expiry(), c.strike(), c.type().name(), null, l.side().name(), l.quantity())
                    : new LegState(null, null, null, null, l.equitySymbol(), l.side().name(), l.quantity()));
        }
        ExitRules r = t.rules;
        return new TradeState(t.id, t.strategyId, t.reference, t.product.name(), legs, t.entryPrices, t.entryTime,
                t.entryCharges, t.riskRupees, t.reason, t.meta,
                new Rules(r.priceStopAbove, r.priceStopBelow, r.maxLoss, r.target, r.trailActivate, r.trailLockFraction,
                        r.timeExit, r.timeExitDate, r.maxHoldDays, r.exitsOnDailyClose, r.hardMaxLoss, r.exitAtNextOpen),
                t.peakPnl, t.syntheticEntry);
    }

    public OpenTrade toOpenTrade() {
        List<Leg> ls = new ArrayList<>();
        for (LegState l : legs) {
            Side side = Side.valueOf(l.side());
            ls.add(l.equitySymbol() != null
                    ? Leg.equity(l.equitySymbol(), side, l.quantity())
                    : Leg.option(new Contract(l.underlying(), l.expiry(), l.strike(), OptionType.valueOf(l.optionType())), side, l.quantity()));
        }
        ExitRules er = new ExitRules();
        if (rules != null) {
            er.priceStopAbove = rules.priceStopAbove();
            er.priceStopBelow = rules.priceStopBelow();
            er.maxLoss = rules.maxLoss();
            er.target = rules.target();
            er.trailActivate = rules.trailActivate();
            er.trailLockFraction = rules.trailLockFraction();
            er.timeExit = rules.timeExit();
            er.timeExitDate = rules.timeExitDate();
            er.maxHoldDays = rules.maxHoldDays();
            er.exitsOnDailyClose = Boolean.TRUE.equals(rules.exitsOnDailyClose());
            er.hardMaxLoss = rules.hardMaxLoss();
            er.exitAtNextOpen = Boolean.TRUE.equals(rules.exitAtNextOpen());
        }
        TradePlan plan = new TradePlan(strategyId, reference, CostModel.Product.valueOf(product), ls, er, riskRupees, reason, meta);
        OpenTrade t = new OpenTrade(id, plan, entryPrices, entryTime, entryCharges, syntheticEntry);
        t.peakPnl = peakPnl;
        return t;
    }
}
