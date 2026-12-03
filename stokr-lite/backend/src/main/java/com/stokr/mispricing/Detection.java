package com.stokr.mispricing;

import java.util.Map;

/**
 * Something a detector saw in one snapshot. {@code netPerLot} is rupees per lot after all charges at prices that
 * could be traded right then; {@code lots} is how many lots the thinnest leg showed at that price.
 */
public record Detection(String detector, String key, String description, double edgePts, double netPerLot, int lots,
                        Map<String, Object> details) {

    public static final String BOX = "BOX";
    public static final String CONVERSION = "CONVERSION";
    public static final String SETTLEMENT = "SETTLEMENT";
    public static final String IV_OUTLIER = "IV_OUTLIER";
    public static final String MAKER_BOX = "MAKER_BOX";
}
