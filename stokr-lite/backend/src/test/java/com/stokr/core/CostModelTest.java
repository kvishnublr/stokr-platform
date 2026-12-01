package com.stokr.core;

import com.stokr.core.cost.CostModel;
import com.stokr.core.model.Side;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class CostModelTest {

    private final CostModel c = CostModel.zerodha2026();

    @Test
    void optionSellIncludesSttAndGst() {
        // Premium 100 x 75 = 7,500 turnover: 20 brokerage + 7.5 STT + 2.627 exchange + 0.0075 SEBI
        // + 18% GST on (20 + 2.627 + 0.0075) = 4.074
        assertEquals(34.21, c.orderCost(CostModel.Product.OPTIONS, Side.SELL, 100, 75), 0.01);
    }

    @Test
    void optionBuyHasStampNotStt() {
        // 20 + 2.627 + 0.0075 + stamp 0.225 + GST 4.074
        assertEquals(26.93, c.orderCost(CostModel.Product.OPTIONS, Side.BUY, 100, 75), 0.01);
    }

    @Test
    void deliveryRoundTripOnOneLakh() {
        double buy = c.orderCost(CostModel.Product.EQUITY_DELIVERY, Side.BUY, 1000, 100);
        double sell = c.orderCost(CostModel.Product.EQUITY_DELIVERY, Side.SELL, 1000, 100);
        // STT 100 each side, stamp 15 on buy, DP charge on sell: roughly 0.25% round trip.
        assertEquals(118.6, buy, 0.5);
        assertEquals(121.8, sell, 0.5);
    }
}
