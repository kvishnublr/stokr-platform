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
    void misAndCncOrderCostsMatchBrokerSchedules() {
        double misBuy = MoverMath.misOrderCost(true, 1000.0, 100);
        double misSell = MoverMath.misOrderCost(false, 1000.0, 100);
        assertEquals(30.22, misBuy, 0.05);
        assertEquals(52.22, misSell, 0.05);

        double cncBuy = MoverMath.cncOrderCost(true, 1000.0, 100);
        double cncSell = MoverMath.cncOrderCost(false, 1000.0, 100);
        // CNC: 0.1% STT each way (100) + 0.015% buy stamp (15) + exch/sebi/gst (~3.6)
        assertEquals(118.62, cncBuy, 0.25);
        assertEquals(103.62, cncSell, 0.25);
    }

    @Test
    void coreMetricsAndDateAlignedBetaWorkCleanly() {
        List<Bar> daily = new ArrayList<>();
        TreeMap<LocalDate, Bar> nifty = new TreeMap<>();
        LocalDate d0 = LocalDate.of(2025, 1, 1);
        for (int i = 0; i < 30; i++) {
            LocalDate d = d0.plusDays(i);
            double c = 100 + i;
            daily.add(new Bar(d.atStartOfDay(), c - 1, c + 2, c - 2, c, 1_000_000));
            nifty.put(d, new Bar(d.atStartOfDay(), 20000 + i * 200, 20050 + i * 200, 19950 + i * 200, 20000 + i * 200, 10_000_000));
        }
        assertEquals(4.0, MoverMath.atr(daily, 14), 0.1);
        assertTrue(MoverMath.ema(daily, 20) > 115.0);
        assertTrue(MoverMath.beta(daily, nifty, 25) >= 0.2);

        double gs = MoverMath.gapSigma(133.0, 129.0, 4.0);
        assertEquals(1.0, gs, 0.05);
        assertEquals(1.0, MoverMath.excessGapPct(102.0, 100.0, 1.0, 101.0, 100.0), 1e-6);

        Bar strongBull = new Bar(LocalDateTime.of(2025, 2, 1, 9, 15), 100, 110, 100, 109, 50000);
        assertEquals(0.9, MoverMath.closeStrength(strongBull), 1e-6);
        assertTrue(MoverMath.score(1.0, 1.5, 3.0, 1.5, 0.7, 0.9) > 65.0);
        assertTrue(MoverMath.swingScore(1.5, 2.0, 6.0, 1.2, 0.85) > 65.0);
    }

    @Test
    void intradayBacktestRespectsSplitVixAndStops() {
        TreeMap<LocalDate, List<MoverBacktest.DayCandidate>> ds = new TreeMap<>();
        LocalDate dDes = LocalDate.of(2025, 6, 10);
        LocalDate dChk = LocalDate.of(2026, 2, 10);
        LocalDate dHighVix = LocalDate.of(2026, 2, 11);

        ds.put(dDes, List.of(cand("NSE:RELIANCE", dDes, true, 15.0)));
        ds.put(dChk, List.of(cand("NSE:HDFCBANK", dChk, false, 16.0)));
        ds.put(dHighVix, List.of(cand("NSE:INFY", dHighVix, true, 26.0)));

        List<MoverBacktest.Trade> trades = MoverBacktest.simulate(ds, MoverBacktest.activeRules());
        assertEquals(2, trades.size());
        assertTrue(trades.get(0).net() > 0);
        assertEquals("EOD", trades.get(0).exitReason());
        assertEquals("STOP", trades.get(1).exitReason());

        List<MoverBacktest.Trade> capped = MoverBacktest.simulate(ds, MoverBacktest.variants().get("D3_ORB_NOVWAP_BOTH"));
        assertEquals("TARGET", capped.get(0).exitReason());

        Map<String, Object> lab = MoverBacktest.runVariants(ds);
        assertEquals(false, lab.get("activePassed"));
    }

    @Test
    void waitOrbSkipsWhenOpeningRangeNeverBreaks() {
        LocalDate d = LocalDate.of(2026, 2, 12);
        List<Bar> bars = List.of(
                new Bar(LocalDateTime.of(d, LocalTime.of(9, 15)), 1000, 1015, 999, 1013, 200_000),
                new Bar(LocalDateTime.of(d, LocalTime.of(9, 20)), 1012, 1014, 1005, 1008, 120_000),
                new Bar(LocalDateTime.of(d, LocalTime.of(9, 25)), 1008, 1013, 1002, 1006, 110_000),
                new Bar(LocalDateTime.of(d, LocalTime.of(9, 50)), 1006, 1030, 1005, 1028, 150_000)
        );
        MoverBacktest.DayCandidate noBreak = new MoverBacktest.DayCandidate(
                "NSE:RELIANCE", bars, 1000.0, 20.0, 1.0, 0.65, 1.2, 2.5, 1.4, 0.85, 0.90, 15.0, 3.5);
        TreeMap<LocalDate, List<MoverBacktest.DayCandidate>> ds = new TreeMap<>();
        ds.put(d, List.of(noBreak));
        List<MoverBacktest.Trade> trades = MoverBacktest.simulate(ds, MoverBacktest.activeRules());
        assertTrue(trades.isEmpty(), "waitOrb should skip when 09:15 high is not broken by 09:45");
    }

    @Test
    void positionalSwingSimulatesBreakoutTrend() {
        List<LocalDate> dates = new ArrayList<>();
        TreeMap<LocalDate, Bar> nifty = new TreeMap<>();
        TreeMap<LocalDate, Bar> vix = new TreeMap<>();
        List<MoverBacktest.SwingBar> bars = new ArrayList<>();
        LocalDate d0 = LocalDate.of(2025, 1, 1);

        for (int i = 0; i < 95; i++) {
            LocalDate d = d0.plusDays(i);
            dates.add(d);
            nifty.put(d, new Bar(d.atStartOfDay(), 22000 + i * 10, 22050 + i * 10, 21950 + i * 10, 22000 + i * 10, 100000));
            vix.put(d, new Bar(d.atStartOfDay(), 14, 14.5, 13.5, 14, 0));
            double px = 100 + i * 0.4;
            double deliv = 45.0;
            if (i == 68) {
                px = 129.0; // clean breakout above 20D High (127.9) while staying <= 2.2 ATR from EMA20 (~123)
                deliv = 75.0;
            } else if (i > 68) {
                px = 129.5 + (i - 68) * 1.1; // clean follow-through after entry on day 69
            }
            bars.add(new MoverBacktest.SwingBar(d, px - 0.5, px + 1.5, px - 1.0, px, 500_000, deliv));
        }

        List<MoverBacktest.Trade> trades = MoverBacktest.simulateSwing(
                dates, Map.of("TCS", bars), nifty, vix, MoverBacktest.activeSwingRules());
        assertFalse(trades.isEmpty(), "Expected qualifying delivery breakout swing trade");
        assertTrue(trades.get(0).net() > 0, "Steady post-breakout trend should be profitable after CNC charges");
    }

    @Test
    void swingP6AllowsNormalDeliveryRatioOnePointZero() {
        List<LocalDate> dates = new ArrayList<>();
        TreeMap<LocalDate, Bar> nifty = new TreeMap<>();
        TreeMap<LocalDate, Bar> vix = new TreeMap<>();
        List<MoverBacktest.SwingBar> bars = new ArrayList<>();
        LocalDate d0 = LocalDate.of(2025, 1, 1);

        for (int i = 0; i < 95; i++) {
            LocalDate d = d0.plusDays(i);
            dates.add(d);
            nifty.put(d, new Bar(d.atStartOfDay(), 22000 + i * 10, 22050 + i * 10, 21950 + i * 10, 22000 + i * 10, 100000));
            vix.put(d, new Bar(d.atStartOfDay(), 14, 14.5, 13.5, 14, 0));
            double px = 100 + i * 0.4;
            double deliv = 45.0; // steady 1.0x delivery ratio
            if (i == 68) {
                px = 129.0;
                deliv = 46.0; // 1.02x — passes P6_DELIV1_BULL (1.00x), blocked by legacy P5 (1.20x)
            } else if (i > 68) {
                px = 129.5 + (i - 68) * 1.1;
            }
            bars.add(new MoverBacktest.SwingBar(d, px - 0.5, px + 1.5, px - 1.0, px, 500_000, deliv));
        }

        List<MoverBacktest.Trade> p6 = MoverBacktest.simulateSwing(
                dates, Map.of("TCS", bars), nifty, vix, MoverBacktest.activeSwingRules());
        List<MoverBacktest.Trade> p5 = MoverBacktest.simulateSwing(
                dates, Map.of("TCS", bars), nifty, vix, MoverBacktest.swingVariants().get("P5_CONT_15D_BULL"));
        assertFalse(p6.isEmpty(), "P6_DELIV1_BULL should accept 1.02x delivery ratio breakout");
        assertTrue(p5.isEmpty(), "Legacy P5_CONT_15D_BULL should skip 1.02x delivery ratio");
    }

    @Test
    void parseNseEqCsvExtractsOnlyNseEquities() {
        String csv = "instrument_token,exchange_token,tradingsymbol,name,last_price,expiry,strike,tick_size,lot_size,instrument_type,segment,exchange\n"
                + "738561,2885,RELIANCE,\"RELIANCE IND\",0,,,0.05,1,EQ,NSE,NSE\n"
                + "256265,1001,NIFTY 50,\"NIFTY 50\",0,,,0,0,EQ,INDICES,NSE\n";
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
