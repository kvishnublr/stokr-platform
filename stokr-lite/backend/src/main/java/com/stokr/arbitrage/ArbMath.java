package com.stokr.arbitrage;

/**
 * Cash-futures arbitrage arithmetic: buy the stock, sell its future, unwind both on expiry day when
 * they converge. Charges are Zerodha / NSE 2026 rates for delivery equity and stock futures.
 */
public final class ArbMath {

    // Equity delivery
    static final double STT_DELIVERY = 0.001;       // buy and sell
    static final double STAMP_DELIVERY_BUY = 0.00015;
    static final double EXCHANGE_EQUITY = 0.0000297;
    static final double DP_CHARGE_PER_SELL = 15.34 * 1.18;
    // Stock futures
    static final double STT_FUTURES_SELL = 0.0002;
    static final double STAMP_FUTURES_BUY = 0.00002;
    static final double EXCHANGE_FUTURES = 0.0000173;
    static final double BROKERAGE_CAP = 20;
    static final double BROKERAGE_PCT = 0.0003;
    static final double SEBI = 0.000001;
    static final double GST = 0.18;
    /** Capital tied up per rupee of stock bought: the stock itself plus a cushion for futures margin. */
    public static final double CAPITAL_PER_NOTIONAL = 1.15;

    private ArbMath() {}

    /** Charges for opening (buy stock, sell future) and closing (sell stock, buy future), in rupees. */
    public static double roundTripCharges(double spotIn, double futIn, double spotOut, double futOut, int qty) {
        double buyStock = spotIn * qty, sellFut = futIn * qty, sellStock = spotOut * qty, buyFut = futOut * qty;
        double stt = STT_DELIVERY * (buyStock + sellStock) + STT_FUTURES_SELL * sellFut;
        double stamp = STAMP_DELIVERY_BUY * buyStock + STAMP_FUTURES_BUY * buyFut;
        double exchange = EXCHANGE_EQUITY * (buyStock + sellStock) + EXCHANGE_FUTURES * (sellFut + buyFut);
        double brokerage = Math.min(BROKERAGE_CAP, BROKERAGE_PCT * sellFut) + Math.min(BROKERAGE_CAP, BROKERAGE_PCT * buyFut);
        double sebi = SEBI * (buyStock + sellStock + sellFut + buyFut);
        return stt + stamp + exchange + brokerage + sebi + GST * (brokerage + exchange + sebi) + DP_CHARGE_PER_SELL;
    }

    /** What a position opened now would lock in if both legs converge at expiry. */
    public record Opportunity(String symbol, String futSymbol, java.time.LocalDate expiry, int lotSize, int lots,
                              double spotAsk, double futBid, double basisPct, double chargesPct, double netPct,
                              double annualPct, long daysToExpiry, double capital, double expectedNet, boolean affordable) {}

    /**
     * Buying at the stock's ask and selling the future at its bid; expects to unwind at a common
     * price near today's spot (charges estimated at that price).
     */
    public static Opportunity evaluate(String symbol, String futSymbol, java.time.LocalDate expiry, int lotSize, int lots,
                                       double spotAsk, double futBid, long daysToExpiry, boolean affordable) {
        int qty = lotSize * lots;
        double gross = (futBid - spotAsk) * qty;
        double charges = roundTripCharges(spotAsk, futBid, spotAsk, spotAsk, qty);
        double capital = spotAsk * qty * CAPITAL_PER_NOTIONAL;
        double net = gross - charges;
        double notional = spotAsk * qty;
        long days = Math.max(1, daysToExpiry);
        return new Opportunity(symbol, futSymbol, expiry, lotSize, lots, spotAsk, futBid,
                pct(gross / notional), pct(charges / notional), pct(net / notional), pct(net / capital * 365.0 / days),
                daysToExpiry, Math.round(capital), Math.round(net), affordable);
    }

    private static double pct(double v) {
        return Math.round(v * 10000) / 100.0;
    }
}
