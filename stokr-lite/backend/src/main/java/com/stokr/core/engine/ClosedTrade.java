package com.stokr.core.engine;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/** A finished trade, with every rupee of charges already deducted from {@code netPnl}. */
public record ClosedTrade(String id, String strategyId, String reference, String product, List<String> legs,
                          double[] entryPrices, double[] exitPrices, LocalDateTime entryTime, LocalDateTime exitTime,
                          double grossPnl, double charges, double netPnl, double riskRupees, String entryReason,
                          String exitReason, boolean estimated, Map<String, Object> meta) {

    public double holdMinutes() {
        return java.time.Duration.between(entryTime, exitTime).toMinutes();
    }

    /** P&L in units of planned risk; NaN when no risk was planned. */
    public double rMultiple() {
        return riskRupees > 0 ? netPnl / riskRupees : Double.NaN;
    }
}
