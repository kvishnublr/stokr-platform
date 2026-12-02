package com.stokr.core.engine;

import com.stokr.core.cost.CostModel;
import com.stokr.core.model.Leg;
import com.stokr.core.model.Quote;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** A position the engine is managing. */
public final class OpenTrade {

    public final String id;
    public final String strategyId;
    public final String reference;
    public final CostModel.Product product;
    public final List<Leg> legs;
    public final double[] entryPrices;
    public final LocalDateTime entryTime;
    public final double entryCharges;
    public final double riskRupees;
    public final String reason;
    public final Map<String, Object> meta;
    public final ExitRules rules;
    public boolean syntheticEntry;

    public double peakPnl;
    /** Worst mark seen while open (most negative net P&L). */
    public double troughPnl;
    public double lastPnl;
    public boolean lastMarkSynthetic;
    public LocalDateTime lastMarkTime;
    /** Database id once persisted by the live store. */
    public Long storeId;

    public OpenTrade(String id, TradePlan plan, double[] entryPrices, LocalDateTime entryTime, double entryCharges,
                     boolean syntheticEntry) {
        this.id = id;
        this.strategyId = plan.strategyId();
        this.reference = plan.reference();
        this.product = plan.product();
        this.legs = List.copyOf(plan.legs());
        this.entryPrices = entryPrices.clone();
        this.entryTime = entryTime;
        this.entryCharges = entryCharges;
        this.riskRupees = plan.riskRupees();
        this.reason = plan.reason();
        this.meta = new LinkedHashMap<>(plan.meta());
        this.rules = plan.rules() == null ? new ExitRules() : plan.rules().copy();
        this.syntheticEntry = syntheticEntry;
    }

    /** Premium paid (positive) or received (negative) at entry, in rupees. */
    public double netEntryPremium() {
        double v = 0;
        for (int i = 0; i < legs.size(); i++) v += legs.get(i).side().sign * entryPrices[i] * legs.get(i).quantity();
        return v;
    }

    /** Executable exit prices for every leg given current quotes. */
    public double[] exitPrices(List<Quote> quotes, FillModel fills) {
        double[] px = new double[legs.size()];
        for (int i = 0; i < legs.size(); i++) px[i] = fills.price(quotes.get(i), legs.get(i).side().opposite());
        return px;
    }

    /** Gross P&L if closed at {@code exitPrices}. */
    public double grossPnl(double[] exitPrices) {
        double v = 0;
        for (int i = 0; i < legs.size(); i++) {
            Leg l = legs.get(i);
            v += l.side().sign * (exitPrices[i] - entryPrices[i]) * l.quantity();
        }
        return v;
    }

    public double exitCharges(double[] exitPrices, CostModel costs) {
        double c = 0;
        for (int i = 0; i < legs.size(); i++) {
            Leg l = legs.get(i);
            c += costs.orderCost(product, l.side().opposite(), exitPrices[i], l.quantity());
        }
        return c;
    }

    public List<String> legLabels() {
        List<String> out = new ArrayList<>();
        for (Leg l : legs) out.add(l.label());
        return out;
    }
}
