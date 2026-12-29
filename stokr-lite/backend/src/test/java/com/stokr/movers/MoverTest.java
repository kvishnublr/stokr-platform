package com.stokr.movers;

import com.stokr.core.model.Bar;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.*;

class MoverTest {

    @Test
    void misOrderCostMatchesDiscountBrokerFormula() {
        double buy = MoverMath.misOrderCost(true, 1000.0, 100);   // turnover 1,00,000
        double sell = MoverMath.misOrderCost(false, 1000.0, 100);
        // Buy: brok=20, exch=2.97, sebi=0.10, stamp=3.00, gst=0.18*(23.07)=4.1526 -> ~30.22
        assertEquals(30.22, buy, 0.05);
        // Sell: same minus stamp (3.00) + stt (25.00) -> ~52.22
        assertEquals(52.22, sell, 0.05);
    }

    @Test
    void coreMetricsCalculateCleanly() {
        List<Bar> daily = new ArrayList<>();
        LocalDate d0 = LocalDate.of(2025, 1, 1);
        for (int i = 0; i < 25; i++) {
            double c = 100 + i;
            daily.add(new Bar(d0.plusDays(i).atStartOfDay(), c - 1, c + 2, c - 2, c, 1_000_000));
        }
        double atr14 = MoverMath.atr(daily, 14);
        assertEquals(4.0, atr14, 0.1);
        double gs = MoverMath.gapSigma(128.0, 124.0, atr14);
        assertEquals(1.0, gs, 0.05);
        double ex = MoverMath.excessGapPct(102.0, 100.0, 1.0, 101.0, 100.0);
        assertEquals(1.0, ex, 1e-6);

        Bar strongBull = new Bar(LocalDateTime.of(2025, 2, 1, 9, 15), 100, 110, 100, 109, 50000);
        assertEquals(0.9, MoverMath.closeStrength(strongBull), 1e-6);
        assertTrue(MoverMath.score(1.0, 1.5, 3.0, 1.5, 0.7, 0.9) > 65.0);
    }

    @Test
    void backtestRespectsSplitVixAndStops() {
        TreeMap<LocalDate, List<MoverBacktest.DayCandidate>> ds = new TreeMap<>();
        LocalDate dDes = LocalDate.of(2025, 6, 10);
        LocalDate dChk = LocalDate.of(2026, 2, 10);
        LocalDate dHighVix = LocalDate.of(2026, 2, 11);

        ds.put(dDes, List.of(cand("NSE:RELIANCE", dDes, true, 15.0)));
        ds.put(dChk, List.of(cand("NSE:HDFCBANK", dChk, false, 16.0)));
        ds.put(dHighVix, List.of(cand("NSE:INFY", dHighVix, true, 26.0))); // skipped due to VIX > 22

        List<MoverBacktest.Trade> trades = MoverBacktest.simulate(ds, MoverBacktest.activeRules());
        assertEquals(2, trades.size());
        assertEquals(dDes, trades.get(0).day());
        assertEquals(1, trades.get(0).side());
        assertTrue(trades.get(0).net() > 0, "Winning trend day should be positive after charges");
        assertEquals("TARGET", trades.get(0).exitReason());

        assertEquals(dChk, trades.get(1).day());
        assertEquals("STOP", trades.get(1).exitReason());
        assertTrue(trades.get(1).net() < 0);

        Map<String, Object> lab = MoverBacktest.runVariants(ds);
        assertNotNull(lab.get("variants"));
        // Insufficient sample size (<20), so activePassed must be false
        assertEquals(false, lab.get("activePassed"));
    }

    @Test
    void parseNseEqCsvExtractsOnlyNseEquities() {
        String csv = "instrument_token,exchange_token,tradingsymbol,name,last_price,expiry,strike,tick_size,lot_size,instrument_type,segment,exchange\n"
                + "738561,2885,RELIANCE,\"RELIANCE IND\",0,,,0.05,1,EQ,NSE,NSE\n"
                + "256265,1001,NIFTY 50,\"NIFTY 50\",0,,,0,0,EQ,INDICES,NSE\n"
                + "999999,111,LIQUIDETF,LIQUID,0,,,0.01,1,EQ,NSE,NSE\n";
        Map<String, String> parsed = MoverService.parseNseEqCsv(csv);
        assertEquals("738561", parsed.get("NSE:RELIANCE"));
        assertFalse(parsed.containsKey("NSE:NIFTY 50"));
    }

    private static MoverBacktest.DayCandidate cand(String sym, LocalDate d, boolean winner, double vix) {
        List<Bar> bars = new ArrayList<>();
        bars.add(new Bar(LocalDateTime.of(d, LocalTime.of(9, 15)), 1000, 1012, 999, 1011, 200_000));
        if (winner) {
            bars.add(new Bar(LocalDateTime.of(d, LocalTime.of(9, 20)), 1011, 1045, 1010, 1040, 150_000));
            bars.add(new Bar(LocalDateTime.of(d, LocalTime.of(9, 25)), 1040, 1055, 1038, 1052, 120_000));
        } else {
            bars.add(new Bar(LocalDateTime.of(d, LocalTime.of(9, 20)), 1011, 1012, 992, 994, 150_000));
        }
        return new MoverBacktest.DayCandidate(sym, bars, 1000.0, 20.0, 1.0,
                0.55, 1.1, 2.5, 1.4, 0.85, 0.92, vix);
    }
}
