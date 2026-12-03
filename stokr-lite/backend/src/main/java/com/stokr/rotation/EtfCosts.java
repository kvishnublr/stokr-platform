package com.stokr.rotation;

/**
 * NIFTYBEES delivery charges at a zero-brokerage broker: STT 0.001% on sells only, stamp duty 0.015% on buys,
 * exchange 0.00297% and SEBI 0.0001% (plus 18% GST) both sides, DP charge Rs 15.93 + GST per sell.
 */
public final class EtfCosts {

    static final double STAMP = 0.00015, EXCHANGE = 0.0000297, SEBI = 0.000001, GST = 0.18, DP = 15.93, SELL_STT = 0.00001;

    private EtfCosts() {
    }

    public static double buy(double value) {
        return value * (STAMP + (EXCHANGE + SEBI) * (1 + GST));
    }

    public static double sell(double value) {
        return value * (SELL_STT + (EXCHANGE + SEBI) * (1 + GST)) + DP * (1 + GST);
    }
}
