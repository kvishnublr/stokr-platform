package com.stokr.regime;

import com.stokr.mispricing.OptionCosts;
import org.junit.jupiter.api.Test;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RegimeLabTest {

    static List<RegimeLab.Day> series(int n, java.util.function.IntToDoubleFunction px, double vix) {
        List<RegimeLab.Day> out = new ArrayList<>();
        LocalDate d = LocalDate.of(2016, 1, 4);
        for (int i = 0; out.size() < n; d = d.plusDays(1)) {
            if (d.getDayOfWeek() == DayOfWeek.SATURDAY || d.getDayOfWeek() == DayOfWeek.SUNDAY) continue;
            double c = px.applyAsDouble(i++);
            out.add(new RegimeLab.Day(d, c, c * 1.003, c * 0.997, c, vix));
        }
        return out;
    }

    static final RegimeLab.Params MAIN = new RegimeLab.Params("MAIN", 1.2, 0.80, true, true, true, false);

    @Test
    void blackScholesIsSane() {
        double c = RegimeLab.bs(true, 10000, 10000, 7 / 365.0, 0.15), p = RegimeLab.bs(false, 10000, 10000, 7 / 365.0, 0.15);
        assertTrue(c > 70 && c < 110, "ATM weekly call " + c);
        assertTrue(Math.abs(c - p) < 20);
        assertTrue(RegimeLab.bs(false, 10000, 9500, 7 / 365.0, 0.15) < 5);
        assertEquals(200, RegimeLab.bs(true, 10200, 10000, 0, 0.15), 1e-9);
    }

    @Test
    void calmSidewaysMarketSellsCondorsThatMostlyWin() {
        // small zig-zag: realised vol well under VIX 15, no trend
        List<RegimeLab.Day> days = series(700, i -> 10000 * (1 + 0.003 * Math.sin(i * 1.7)), 15);
        RegimeLab.Result r = RegimeLab.run(days, RegimeLab.NONE, MAIN, OptionCosts.defaults());
        long condors = r.trades.stream().filter(t -> t.kind().equals("CONDOR")).count();
        long wins = r.trades.stream().filter(t -> t.kind().equals("CONDOR") && t.net() > 0).count();
        assertTrue(condors > 50, "condors " + condors + " skips " + r.skips);
        assertTrue(wins >= 0.9 * condors, wins + "/" + condors);
        assertTrue(r.trades.stream().noneMatch(t -> t.kind().equals("MOMENTUM")));
        assertTrue(r.equity.lastEntry().getValue()[0] > RegimeLab.CAPITAL);
        for (RegimeLab.Trade t : r.trades) assertTrue(t.net() >= -0.021 * RegimeLab.CAPITAL * 1.3, "risk cap " + t);
    }

    @Test
    void condorsStillFitTheRiskBudgetAtTodaysIndexLevel() {
        List<RegimeLab.Day> days = series(700, i -> 25000 * (1 + 0.003 * Math.sin(i * 1.7)), 15);
        RegimeLab.Result r = RegimeLab.run(days, RegimeLab.NONE, MAIN, OptionCosts.defaults());
        List<RegimeLab.Trade> cs = r.trades.stream().filter(t -> t.kind().equals("CONDOR")).toList();
        assertTrue(cs.size() > 50, "condors " + cs.size() + " skips " + r.skips);
        for (RegimeLab.Trade t : cs) assertTrue(t.maxLoss() <= RegimeLab.RISK * RegimeLab.CAPITAL * 1.3, "worst case " + t);
    }

    @Test
    void trendingMarketUsesMomentumNotCondors() {
        List<RegimeLab.Day> days = series(400, i -> 10000 * Math.pow(1.004, i) * (1 + 0.002 * Math.sin(i)), 15);
        RegimeLab.Result r = RegimeLab.run(days, RegimeLab.NONE, MAIN, OptionCosts.defaults());
        assertTrue(r.trades.stream().anyMatch(t -> t.kind().equals("MOMENTUM")) || r.equity.lastEntry().getValue()[2] > 0, r.skips.toString());
        assertTrue(r.trades.stream().noneMatch(t -> t.kind().equals("CONDOR")), r.trades.toString());
        assertTrue(r.regimeDays.getOrDefault("TREND", 0) > 300);
    }

    @Test
    void controlSellsEveryWeekWithoutChecks() {
        List<RegimeLab.Day> days = series(400, i -> 10000 * Math.pow(1.002, i), 15);
        RegimeLab.Result r = RegimeLab.run(days, RegimeLab.NONE,
                new RegimeLab.Params("CTRL", 1.2, 0.8, false, false, true, false), OptionCosts.defaults());
        assertTrue(r.trades.stream().filter(t -> t.kind().equals("CONDOR")).count() > 50);
    }

    @Test
    void passRuleNeedsEveryCondition() {
        assertTrue(RegimeController.passes(Map.of("net", 1.0, "cagrWithInterestPct", 9.0, "maxDrawdownPct", 10.0, "condorWinRatePct", 80.0)));
        assertFalse(RegimeController.passes(Map.of("net", 1.0, "cagrWithInterestPct", 6.0, "maxDrawdownPct", 10.0, "condorWinRatePct", 80.0)));
        assertFalse(RegimeController.passes(Map.of("net", 1.0, "cagrWithInterestPct", 9.0, "maxDrawdownPct", 16.0, "condorWinRatePct", 80.0)));
        assertFalse(RegimeController.passes(Map.of("net", 1.0, "cagrWithInterestPct", 9.0, "maxDrawdownPct", 10.0, "condorWinRatePct", 70.0)));
    }
}
