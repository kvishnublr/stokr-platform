package com.stokr.mispricing;

import java.util.List;
import java.util.Map;

/**
 * One opportunity seen in one snapshot, as a trade ticket. {@code netPerLot} and {@code netTotal} are rupees after all
 * charges at prices that could be traded right then ({@code netTotal} for {@code lots} lots, the size every leg showed
 * at the best price, capped by the settings). The legs plus {@code constant} let the same ticket be re-priced later
 * (paper execution after a delay): value in points = constant + sum(sell legs: +w*price, buy legs: -w*price).
 */
public record Detection(String detector, String key, String description, double edgePts, double netPerLot, int lots,
                        Map<String, Object> details, List<LegSpec> legs, double constant, double fixedPerLot, double netTotal) {

    public static final String BOX = "BOX";
    public static final String CONVERSION = "CONVERSION";
    public static final String SETTLEMENT = "SETTLEMENT";
    public static final String IV_OUTLIER = "IV_OUTLIER";
    public static final String MAKER_BOX = "MAKER_BOX";
    /** Expiry day: an in-the-money call and an in-the-money put bought together pay the strike gap at settlement. */
    public static final String BAND = "BAND";

    /** @param weight points per unit of price (1 for options; the discount factor for a future held to expiry) */
    public record LegSpec(String symbol, boolean buy, boolean future, double weight, double price, long qty) {
    }

    public Detection(String detector, String key, String description, double edgePts, double netPerLot, int lots, Map<String, Object> details) {
        this(detector, key, description, edgePts, netPerLot, lots, details, List.of(), 0, 0, netPerLot * lots);
    }
}
