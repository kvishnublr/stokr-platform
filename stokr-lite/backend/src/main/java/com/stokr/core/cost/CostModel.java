package com.stokr.core.cost;

import com.stokr.core.model.Side;

/**
 * Indian broker + statutory charges per executed order, in rupees. Rates are the
 * NSE / Zerodha schedule as of 2026 and can be overridden for a different broker.
 */
public final class CostModel {

    public enum Product { OPTIONS, EQUITY_DELIVERY, EQUITY_INTRADAY, FUTURES }

    /** Futures (index or stock), NSE / Zerodha 2026: STT 0.02% sell, exchange 0.00173%, stamp 0.002% buy. */
    static final double FUTURES_STT_SELL = 0.0002, FUTURES_EXCHANGE = 0.0000173, FUTURES_STAMP_BUY = 0.00002;

    private final double brokeragePerOrder;   // flat brokerage, F&O and intraday cap
    private final double optionsSttSell;      // 0.1% of premium, sell side
    private final double optionsExchange;     // NSE transaction charge on premium
    private final double equityExchange;      // NSE transaction charge on equity turnover
    private final double deliverySttBoth;     // 0.1% buy and sell
    private final double intradaySttSell;     // 0.025% sell
    private final double stampOptionsBuy;     // 0.003% buy
    private final double stampDeliveryBuy;    // 0.015% buy
    private final double stampIntradayBuy;    // 0.003% buy
    private final double sebiPerRupee;        // Rs 10 per crore
    private final double gst;                 // 18% on brokerage + exchange + SEBI
    private final double dpChargePerSell;     // depository charge per delivery sell (incl. GST)

    public CostModel(double brokeragePerOrder, double optionsSttSell, double optionsExchange, double equityExchange,
                     double deliverySttBoth, double intradaySttSell, double stampOptionsBuy, double stampDeliveryBuy,
                     double stampIntradayBuy, double sebiPerRupee, double gst, double dpChargePerSell) {
        this.brokeragePerOrder = brokeragePerOrder;
        this.optionsSttSell = optionsSttSell;
        this.optionsExchange = optionsExchange;
        this.equityExchange = equityExchange;
        this.deliverySttBoth = deliverySttBoth;
        this.intradaySttSell = intradaySttSell;
        this.stampOptionsBuy = stampOptionsBuy;
        this.stampDeliveryBuy = stampDeliveryBuy;
        this.stampIntradayBuy = stampIntradayBuy;
        this.sebiPerRupee = sebiPerRupee;
        this.gst = gst;
        this.dpChargePerSell = dpChargePerSell;
    }

    public static CostModel zerodha2026() {
        return new CostModel(20, 0.001, 0.0003503, 0.0000297, 0.001, 0.00025, 0.00003, 0.00015, 0.00003,
                0.000001, 0.18, 15.34 * 1.18);
    }

    /** Charges for one order of {@code quantity} units at {@code price}. */
    public double orderCost(Product product, Side side, double price, int quantity) {
        double turnover = Math.abs(price * quantity);
        if (turnover == 0) return 0;
        boolean buy = side == Side.BUY;
        double brokerage, stt, exchange, stamp, extra = 0;
        switch (product) {
            case OPTIONS -> {
                brokerage = brokeragePerOrder;
                stt = buy ? 0 : turnover * optionsSttSell;
                exchange = turnover * optionsExchange;
                stamp = buy ? turnover * stampOptionsBuy : 0;
            }
            case EQUITY_DELIVERY -> {
                brokerage = 0;
                stt = turnover * deliverySttBoth;
                exchange = turnover * equityExchange;
                stamp = buy ? turnover * stampDeliveryBuy : 0;
                extra = buy ? 0 : dpChargePerSell;
            }
            case FUTURES -> {
                brokerage = Math.min(brokeragePerOrder, turnover * 0.0003);
                stt = buy ? 0 : turnover * FUTURES_STT_SELL;
                exchange = turnover * FUTURES_EXCHANGE;
                stamp = buy ? turnover * FUTURES_STAMP_BUY : 0;
            }
            default -> {
                brokerage = Math.min(brokeragePerOrder, turnover * 0.0003);
                stt = buy ? 0 : turnover * intradaySttSell;
                exchange = turnover * equityExchange;
                stamp = buy ? turnover * stampIntradayBuy : 0;
            }
        }
        double sebi = turnover * sebiPerRupee;
        double tax = gst * (brokerage + exchange + sebi);
        return brokerage + stt + exchange + stamp + sebi + tax + extra;
    }
}
