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
        assertEquals(34.21, c.orderCost(Side.SELL, 100, 75), 0.01);
    }

    @Test
    void optionBuyHasStampNotStt() {
        // 20 + 2.627 + 0.0075 + stamp 0.225 + GST 4.074
        assertEquals(26.93, c.orderCost(Side.BUY, 100, 75), 0.01);
    }
}
