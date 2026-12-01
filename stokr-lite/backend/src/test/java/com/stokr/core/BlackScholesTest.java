package com.stokr.core;

import com.stokr.core.market.BlackScholes;
import com.stokr.core.model.OptionType;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class BlackScholesTest {

    @Test
    void putCallParityHolds() {
        double s = 25000, k = 25100, t = 7.0 / 365, r = 0.065, v = 0.14;
        double call = BlackScholes.price(s, k, t, r, v, OptionType.CE);
        double put = BlackScholes.price(s, k, t, r, v, OptionType.PE);
        assertEquals(s - k * Math.exp(-r * t), call - put, 1e-6);
    }

    @Test
    void impliedVolRoundTrips() {
        double p = BlackScholes.price(25000, 25200, 10.0 / 365, 0.065, 0.17, OptionType.CE);
        assertEquals(0.17, BlackScholes.impliedVol(p, 25000, 25200, 10.0 / 365, 0.065, OptionType.CE), 1e-4);
    }

    @Test
    void expiredOptionIsWorthIntrinsic() {
        assertEquals(100, BlackScholes.price(25100, 25000, 0, 0.065, 0.2, OptionType.CE), 1e-9);
        assertEquals(0, BlackScholes.price(25100, 25000, 0, 0.065, 0.2, OptionType.PE), 1e-9);
    }
}
