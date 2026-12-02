package com.stokr.core;

import com.stokr.core.cost.CostModel;
import com.stokr.core.model.Contract;
import com.stokr.core.model.Leg;
import com.stokr.core.model.OptionType;
import com.stokr.core.model.Side;
import com.stokr.core.risk.MarginModel;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class MarginModelTest {

    static final LocalDate EXPIRY = LocalDate.of(2026, 12, 8);

    static List<Leg> condor(int qty) {
        return List.of(
                Leg.option(new Contract("NIFTY", EXPIRY, 26200, OptionType.CE), Side.SELL, qty),
                Leg.option(new Contract("NIFTY", EXPIRY, 26350, OptionType.CE), Side.BUY, qty),
                Leg.option(new Contract("NIFTY", EXPIRY, 25800, OptionType.PE), Side.SELL, qty),
                Leg.option(new Contract("NIFTY", EXPIRY, 25650, OptionType.PE), Side.BUY, qty));
    }

    @Test
    void condorMarginIsWingRiskPlusExposureAndMoreOnExpiryDay() {
        double[] px = {20, 8, 20, 8};
        double normal = MarginModel.margin(CostModel.Product.OPTIONS, condor(65), px, u -> 26000, LocalDate.of(2026, 12, 7));
        double expiry = MarginModel.margin(CostModel.Product.OPTIONS, condor(65), px, u -> 26000, EXPIRY);
        // wing loss 150 x 65 = 9,750; exposure 2% x 26,000 x 65 x 2 shorts = 67,600; premium paid 8 x 65 x 2 = 1,040
        assertEquals(9_750 + 67_600 + 1_040, normal, 1);
        assertEquals(normal + 67_600, expiry, 1);
        assertEquals(450_000, MarginModel.usableCollateral(com.stokr.core.risk.RiskConfig.defaults()), 1e-6);
    }

    @Test
    void nakedShortUsesAPercentOfNotional() {
        double m = MarginModel.margin(CostModel.Product.OPTIONS,
                List.of(Leg.option(new Contract("NIFTY", EXPIRY, 26200, OptionType.CE), Side.SELL, 65)), new double[]{50},
                u -> 26000, LocalDate.of(2026, 12, 1));
        assertTrue(m >= 0.12 * 26000 * 65 + 0.02 * 26000 * 65 - 1, "naked short margin " + m);
    }
}
