package com.stokr.mispricing;

/**
 * NSE index F&O charges at a flat-fee broker, per leg. Rates are settings (stokr.mispricing.*) because STT changes
 * with budgets; the defaults are deliberately on the high side so the monitor does not report edges that charges eat.
 */
public record OptionCosts(double brokeragePerOrder, double sttOptionSell, double sttExercise, double sttFutureSell,
                          double exchangeOption, double exchangeFuture, double stampOptionBuy, double stampFutureBuy,
                          double sebi, double gst) {

    public static OptionCosts defaults() {
        return new OptionCosts(20, 0.0015, 0.0015, 0.0005, 0.0003503, 0.0000173, 0.00003, 0.00002, 0.000001, 0.18);
    }

    /** One option order (premium per unit, quantity in units). */
    public double option(boolean buy, double premium, int qty) {
        double t = premium * qty;
        double brokerage = brokeragePerOrder, exch = exchangeOption * t, sebiFee = sebi * t;
        return brokerage + exch + sebiFee + gst * (brokerage + exch + sebiFee) + (buy ? stampOptionBuy * t : sttOptionSell * t);
    }

    /** One futures order. */
    public double future(boolean buy, double price, int qty) {
        double t = price * qty;
        double brokerage = Math.min(brokeragePerOrder, 0.0003 * t), exch = exchangeFuture * t, sebiFee = sebi * t;
        return brokerage + exch + sebiFee + gst * (brokerage + exch + sebiFee) + (buy ? stampFutureBuy * t : sttFutureSell * t);
    }

    /** STT when a long option expires in the money and is exercised. */
    public double exercise(double intrinsic, int qty) {
        return sttExercise * Math.max(0, intrinsic) * qty;
    }
}
