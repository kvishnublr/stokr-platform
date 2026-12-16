package com.stokr.buyback;

import com.stokr.core.data.KiteHistoricalClient;
import com.stokr.core.data.KiteQuoteClient;
import com.stokr.core.model.Bar;
import com.stokr.zerodha.ZerodhaSession;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class BuybackStrategiesTest {

    private static List<Bar> bars(double... closes) {
        List<Bar> out = new ArrayList<>();
        LocalDate d = LocalDate.of(2026, 12, 1);
        for (double c : closes) {
            out.add(new Bar(d.atTime(9, 15), c, c, c, c, 1000));
            d = d.plusDays(1);
        }
        return out;
    }

    @Test
    @SuppressWarnings("unchecked")
    void runUpBeatsBuyingOnTheLastDayWhenThePriceFallsBack() {
        // announced 1 Dec (172), runs up to 190 by the last day (4 Dec), falls back to 174 when the rest comes back (8 Dec)
        List<Bar> b = bars(172, 172, 180, 190, 185, 178, 176, 174);
        Map<String, Object> s = BuybackService.strategies(b, LocalDate.of(2026, 12, 1), b.get(3), b.get(7), 250, 0.20, 0.20);
        double last = ((Number) ((Map<String, Object>) s.get("LAST_DAY")).get("net")).doubleValue();
        double early = ((Number) ((Map<String, Object>) s.get("EARLY")).get("net")).doubleValue();
        double runup = ((Number) ((Map<String, Object>) s.get("RUNUP")).get("net")).doubleValue();
        assertTrue(last < 0, "last-day buyer loses: " + last);
        assertTrue(early > last && early > 0, "early buyer gains: " + early);
        assertTrue(runup > 0, "run-up gains: " + runup);
        assertEquals("2026-12-02", ((Map<String, Object>) s.get("EARLY")).get("in"));   // first close after the announcement
        // a 31% gap at 20% acceptance with the rest 10% lower does not pay: the automatic rule skips and avoids the loss
        Map<String, Object> auto = (Map<String, Object>) s.get("AUTO");
        assertEquals(false, auto.get("taken"));
        assertEquals(0.0, ((Number) auto.get("net")).doubleValue(), 1e-9);
        assertEquals(last, ((Number) auto.get("skippedLoss")).doubleValue(), 1e-9);
    }

    @Test
    @SuppressWarnings("unchecked")
    void automaticRuleTakesAWideGap() {
        List<Bar> b = bars(100, 100, 98);   // 60% gap: pays at 20% accepted even with the rest 10% lower
        Map<String, Object> s = BuybackService.strategies(b, null, b.get(1), b.get(2), 160, 0.2, 0.2);
        Map<String, Object> auto = (Map<String, Object>) s.get("AUTO");
        assertEquals(true, auto.get("taken"));
        assertEquals(((Map<String, Object>) s.get("LAST_DAY")).get("net"), auto.get("net"));
    }

    @Test
    void noEarlyLegWithoutAnAnnouncementDate() {
        List<Bar> b = bars(100, 101, 102);
        Map<String, Object> s = BuybackService.strategies(b, null, b.get(1), b.get(2), 120, 0.2, 0.2);
        assertTrue(s.containsKey("LAST_DAY"));
        assertEquals(false, s.containsKey("EARLY"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void earlyHoldingIsTrimmedToStaySmall() {
        List<Bar> b = bars(100, 100, 150, 150);   // the price jumps 50%: 1700 shares would be worth 2.55 lakh
        Map<String, Object> s = BuybackService.strategies(b, LocalDate.of(2026, 12, 1), b.get(2), b.get(3), 200, 0.2, 0.2);
        Map<String, Object> e = (Map<String, Object>) s.get("EARLY");
        assertEquals(1700, e.get("shares"));
        assertTrue(((Number) e.get("accepted")).intValue() <= BuybackCalculator.shares(150) * 0.2 + 1);
    }

    @Test
    void autoBuyEnforcesVerifiedAndAcceptanceGates() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        KiteQuoteClient quotes = mock(KiteQuoteClient.class);
        BuybackService svc = new BuybackService(jdbc, quotes, mock(KiteHistoricalClient.class), mock(ZerodhaSession.class));
        LocalDate today = LocalDate.of(2026, 12, 10);
        when(quotes.quotes(anyCollection())).thenReturn(Map.of(
                "NSE:TEST", new KiteQuoteClient.Raw(99.5, 100.0, 100.0, 1000, 0, 100, 101, 99)));

        Map<String, Object> base = new HashMap<>();
        base.put("id", 1L);
        base.put("exchange", "NSE");
        base.put("symbol", "TEST");
        base.put("buyback_price", 160.0);
        base.put("entitlement_small", 0.25);
        base.put("est_acceptance_small", 0.30);
        base.put("record_date", java.sql.Date.valueOf(today.plusDays(4)));
        base.put("close_date", java.sql.Date.valueOf(today.plusDays(10)));
        base.put("payout_date", java.sql.Date.valueOf(today.plusDays(20)));
        base.put("verified", false);

        String unverified = svc.buy(base, today, "AUTO");
        assertTrue(unverified.contains("not verified"));

        Map<String, Object> missingAcc = new HashMap<>(base);
        missingAcc.put("verified", true);
        missingAcc.put("entitlement_small", null);
        missingAcc.put("est_acceptance_small", null);
        assertTrue(svc.buy(missingAcc, today, "AUTO").contains("not entered"));

        Map<String, Object> valid = new HashMap<>(base);
        valid.put("verified", true);
        assertTrue(svc.buy(valid, today, "AUTO").contains("bought"));
        verify(jdbc).update(startsWith("INSERT INTO buyback_paper"), eq(1L), any(), any(), any(), eq("OPEN"), eq("AUTO"), any(), any());
    }
}
