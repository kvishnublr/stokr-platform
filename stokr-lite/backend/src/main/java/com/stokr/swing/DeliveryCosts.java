package com.stokr.swing;

/**
 * NSE equity delivery charges at a zero-brokerage broker: STT 0.1% on both sides, exchange 0.00297%,
 * SEBI 0.0001%, GST 18% on those two, stamp duty 0.015% on buys, DP charge Rs 15.93 + GST per sell.
 */
public final class DeliveryCosts {

    static final double STT = 0.001, EXCHANGE = 0.0000297, SEBI = 0.000001, STAMP = 0.00015, GST = 0.18, DP = 15.93;

    private DeliveryCosts() {
    }

    public static double buy(double value) {
        return value * (STT + STAMP + (EXCHANGE + SEBI) * (1 + GST));
    }

    public static double sell(double value) {
        return value * (STT + (EXCHANGE + SEBI) * (1 + GST)) + DP * (1 + GST);
    }

    /** ETF units (NIFTYBEES): STT only 0.001% on the sell side. */
    public static double etfBuy(double value) {
        return value * (STAMP + (EXCHANGE + SEBI) * (1 + GST));
    }

    public static double etfSell(double value) {
        return value * (0.00001 + (EXCHANGE + SEBI) * (1 + GST)) + DP * (1 + GST);
    }
}
