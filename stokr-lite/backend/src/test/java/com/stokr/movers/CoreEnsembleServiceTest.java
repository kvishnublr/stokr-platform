package com.stokr.movers;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;

class CoreEnsembleServiceTest {

    @Test
    void volCapReducesDrawdownOnSevereLossSeries() {
        double[] raw = new double[260];
        for (int i = 0; i < raw.length; i++) {
            raw[i] = (i >= 100 && i < 140) ? -0.015 : 0.002;
        }
        double[] capped = CoreEnsembleService.applyVolCap(raw, 0, 7.5, 4.0);
        double eqRaw = 1.0, pkRaw = 1.0, ddRaw = 0;
        double eqCap = 1.0, pkCap = 1.0, ddCap = 0;
        for (int i = 0; i < raw.length; i++) {
            eqRaw *= (1.0 + raw[i]);
            pkRaw = Math.max(pkRaw, eqRaw);
            ddRaw = Math.min(ddRaw, eqRaw / pkRaw - 1.0);

            eqCap *= (1.0 + capped[i]);
            pkCap = Math.max(pkCap, eqCap);
            ddCap = Math.min(ddCap, eqCap / pkCap - 1.0);
        }
        assertTrue(ddCap > ddRaw * 0.5, "DD-Cap 5% should dramatically cut drawdown vs unscaled series");
        double sc = CoreEnsembleService.currentScale(raw, 0, 7.5, 4.0);
        assertTrue(sc <= 1.0 && sc > 0.0);
    }
}
