package com.stokr.core.cost;

import com.stokr.core.model.Side;

/**
 * Zerodha + statutory charges for one index-option order, in rupees (NSE schedule as of 2026):
 * flat brokerage, STT on sold premium, exchange transaction charge, SEBI fee, stamp duty on buys,
 * GST on brokerage + exchange + SEBI.
 */
public final class CostModel {

    private final double brokeragePerOrder;
    private final double sttSell;
    private final double exchange;
    private final double stampBuy;
    private final double sebiPerRupee;
    private final double gst;

    public CostModel(double brokeragePerOrder, double sttSell, double exchange, double stampBuy, double sebiPerRupee, double gst) {
        this.brokeragePerOrder = brokeragePerOrder;
        this.sttSell = sttSell;
        this.exchange = exchange;
        this.stampBuy = stampBuy;
        this.sebiPerRupee = sebiPerRupee;
        this.gst = gst;
    }

    public static CostModel zerodha2026() {
        return new CostModel(20, 0.001, 0.0003503, 0.00003, 0.000001, 0.18);
    }

    /** Charges for one order of {@code quantity} units at premium {@code price}. */
    public double orderCost(Side side, double price, int quantity) {
        double turnover = Math.abs(price * quantity);
        if (turnover == 0) return 0;
        boolean buy = side == Side.BUY;
        double stt = buy ? 0 : turnover * sttSell;
        double exch = turnover * exchange;
        double stamp = buy ? turnover * stampBuy : 0;
        double sebi = turnover * sebiPerRupee;
        return brokeragePerOrder + stt + exch + stamp + sebi + gst * (brokeragePerOrder + exch + sebi);
    }
}
