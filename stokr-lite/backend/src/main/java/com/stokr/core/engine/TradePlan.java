package com.stokr.core.engine;

import com.stokr.core.cost.CostModel;
import com.stokr.core.model.Leg;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A strategy's request to open a position. {@code riskRupees} is the planned worst-case loss
 * (used for sizing checks and R-multiples); {@code reference} is the index or stock whose price
 * drives the price stops.
 */
public record TradePlan(String strategyId, String reference, CostModel.Product product, List<Leg> legs,
                        ExitRules rules, double riskRupees, String reason, Map<String, Object> meta) {

    public TradePlan {
        legs = List.copyOf(legs);
        meta = meta == null ? new LinkedHashMap<>() : new LinkedHashMap<>(meta);
    }
}
