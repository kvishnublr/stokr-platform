package com.stokr.arbitrage;

import com.stokr.core.data.KiteQuoteClient;
import com.stokr.core.live.CoreSettings;
import com.stokr.core.risk.RiskConfig;
import com.stokr.risk.KillSwitchService;
import com.stokr.zerodha.ZerodhaSession;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ArbitrageTest {

    @Test
    void chargesAreAboutAQuarterPercentOfTheStockRoundTrip() {
        // Rs 5 lakh of stock: STT 1,000 (stock both ways) + 100.6 (future sale), stamp 85, exchange 47, brokerage 40,
        // SEBI 2, GST 16, DP 18 = ~1,309 (0.26%).
        double c = ArbMath.roundTripCharges(1000, 1006, 1000, 1000, 500);
        assertEquals(1309, c, 5);
    }

    @Test
    void annualisedYieldIsNetOfChargesOnCapitalEmployed() {
        // 0.8% basis, 28 days: ~0.56% net after ~0.24% charges, on 1.15x capital, annualised ~6.3%.
        ArbMath.Opportunity o = ArbMath.evaluate("ABC", "ABC26DECFUT", LocalDate.of(2026, 12, 29), 500, 1, 1000, 1008, 28, true);
        assertEquals(0.8, o.basisPct(), 1e-9);
        assertTrue(o.netPct() > 0.5 && o.netPct() < 0.6, "net " + o.netPct());
        assertEquals(o.netPct() / 1.15 * 365 / 28, o.annualPct(), 0.1);
    }

    @Test
    void instrumentsKeepStockFuturesOnly() {
        String csv = "instrument_token,exchange_token,tradingsymbol,name,last_price,expiry,strike,tick_size,lot_size,instrument_type,segment,exchange\n"
                + "1,1,RELIANCE26DECFUT,\"RELIANCE\",0,2026-12-29,0,0.1,500,FUT,NFO-FUT,NFO\n"
                + "2,2,NIFTY26DECFUT,\"NIFTY\",0,2026-12-29,0,0.1,65,FUT,NFO-FUT,NFO\n"
                + "3,3,RELIANCE26DEC1400CE,\"RELIANCE\",0,2026-12-29,1400,0.05,500,CE,NFO-OPT,NFO\n"
                + "4,4,RELIANCE26NOVFUT,\"RELIANCE\",0,2026-11-24,0,0.1,500,FUT,NFO-FUT,NFO\n";
        List<FuturesInstrument> f = KiteInstruments.parse(csv, LocalDate.of(2026, 12, 2));
        assertEquals(List.of(new FuturesInstrument("RELIANCE", "RELIANCE26DECFUT", LocalDate.of(2026, 12, 29), 500)), f);
    }

    @Test
    void opensOnlyAboveTheThresholdAndWithinCapital() throws Exception {
        KiteInstruments ins = mock(KiteInstruments.class);
        KiteQuoteClient quotes = mock(KiteQuoteClient.class);
        ZerodhaSession z = mock(ZerodhaSession.class);
        CoreSettings settings = mock(CoreSettings.class);
        KillSwitchService kill = mock(KillSwitchService.class);
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(z.ready()).thenReturn(true);
        when(settings.risk()).thenReturn(RiskConfig.defaults());
        when(jdbc.queryForList(startsWith("SELECT * FROM arb_positions WHERE status = 'OPEN'"))).thenReturn(List.of());
        LocalDate today = LocalDate.of(2026, 12, 2);
        when(ins.stockFutures(today)).thenReturn(List.of(
                new FuturesInstrument("RICH", "RICH26DECFUT", LocalDate.of(2026, 12, 29), 100),   // 1.5% basis -> ~14%/yr
                new FuturesInstrument("THIN", "THIN26DECFUT", LocalDate.of(2026, 12, 29), 100))); // 0.5% basis -> below
        when(quotes.quotes(anyCollection())).thenReturn(Map.of(
                "NSE:RICH", new KiteQuoteClient.Raw(999.9, 1000, 1000, 1, 1, 0, 0, 0, 5000, 5000),
                "NFO:RICH26DECFUT", new KiteQuoteClient.Raw(1015, 1015.1, 1015, 1, 1, 0, 0, 0, 5000, 5000),
                "NSE:THIN", new KiteQuoteClient.Raw(999.9, 1000, 1000, 1, 1, 0, 0, 0, 5000, 5000),
                "NFO:THIN26DECFUT", new KiteQuoteClient.Raw(1005, 1005.1, 1005, 1, 1, 0, 0, 0, 5000, 5000)));
        ArbitrageService svc = new ArbitrageService(ins, quotes, z, settings, kill, jdbc);
        svc.enabled = true;
        svc.minNetAnnualPct = 9;
        svc.minDays = 3;
        svc.maxCapitalPct = 60;
        svc.maxPositionPct = 60;
        svc.maxPositions = 3;
        svc.maxSpreadPct = 0.05;
        svc.scan(LocalDateTime.of(today, java.time.LocalTime.of(10, 0)));
        verify(jdbc, times(1)).update(startsWith("INSERT INTO arb_positions"), eq("RICH"), any(), any(), any(), any(), any(), any(),
                any(), any(), any(), any(), any());
    }

    @Test
    void filtersThinDepthBlockedSymbolsAndRollsOverAtExpiry() throws Exception {
        assertTrue(ArbMath.rolloverCharges(1050, 1062, 500) < ArbMath.roundTripCharges(1000, 1010, 1050, 1050, 500));

        KiteInstruments ins = mock(KiteInstruments.class);
        KiteQuoteClient quotes = mock(KiteQuoteClient.class);
        ZerodhaSession z = mock(ZerodhaSession.class);
        CoreSettings settings = mock(CoreSettings.class);
        KillSwitchService kill = mock(KillSwitchService.class);
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(z.ready()).thenReturn(true);
        when(settings.risk()).thenReturn(RiskConfig.defaults());
        LocalDate expiry = LocalDate.of(2026, 12, 31);
        LocalDate nextExpiry = LocalDate.of(2027, 1, 28);
        Map<String, Object> openPos = Map.of(
                "id", 42L,
                "symbol", "HOLD",
                "fut_symbol", "HOLD26DECFUT",
                "expiry", java.sql.Date.valueOf(expiry),
                "qty", 100,
                "spot_entry", 1000.0,
                "fut_entry", 1012.0,
                "capital", 120000.0,
                "expected_net", 900.0
        );
        when(jdbc.queryForList(startsWith("SELECT * FROM arb_positions WHERE status = 'OPEN'"))).thenReturn(List.of(openPos));
        when(ins.stockFutures(expiry)).thenReturn(List.of(
                new FuturesInstrument("HOLD", "HOLD26DECFUT", expiry, 100),
                new FuturesInstrument("HOLD", "HOLD27JANFUT", nextExpiry, 100),
                new FuturesInstrument("ILLIQ", "ILLIQ27JANFUT", nextExpiry, 100),
                new FuturesInstrument("BANNED", "BANNED27JANFUT", nextExpiry, 100)));
        when(quotes.quotes(anyCollection())).thenReturn(Map.of(
                "NSE:HOLD", new KiteQuoteClient.Raw(1050, 1050.1, 1050, 1, 1, 0, 0, 0, 5000, 5000),
                "NFO:HOLD26DECFUT", new KiteQuoteClient.Raw(1050.0, 1050.2, 1050.1, 1, 1, 0, 0, 0, 5000, 5000),
                "NFO:HOLD27JANFUT", new KiteQuoteClient.Raw(1063.0, 1063.2, 1063.0, 1, 1, 0, 0, 0, 5000, 5000),
                "NSE:ILLIQ", new KiteQuoteClient.Raw(999.9, 1000, 1000, 1, 1, 0, 0, 0, 10, 10),
                "NFO:ILLIQ27JANFUT", new KiteQuoteClient.Raw(1020, 1020.1, 1020, 1, 1, 0, 0, 0, 5000, 5000),
                "NSE:BANNED", new KiteQuoteClient.Raw(999.9, 1000, 1000, 1, 1, 0, 0, 0, 5000, 5000),
                "NFO:BANNED27JANFUT", new KiteQuoteClient.Raw(1020, 1020.1, 1020, 1, 1, 0, 0, 0, 5000, 5000)));
        ArbitrageService svc = new ArbitrageService(ins, quotes, z, settings, kill, jdbc);
        svc.enabled = true;
        svc.minNetAnnualPct = 9;
        svc.minDays = 3;
        svc.maxCapitalPct = 60;
        svc.maxPositionPct = 60;
        svc.maxPositions = 3;
        svc.maxSpreadPct = 0.05;
        svc.blockedSymbols = "BANNED";
        svc.scan(LocalDateTime.of(expiry, java.time.LocalTime.of(15, 5)));
        verify(jdbc, times(1)).update(startsWith("UPDATE arb_positions SET fut_symbol = ?"),
                eq("HOLD27JANFUT"), eq(java.sql.Date.valueOf(nextExpiry)), anyDouble(), anyDouble(), anyDouble(), eq(42L));
        verify(jdbc, never()).update(startsWith("UPDATE arb_positions SET status = 'CLOSED'"), any(), any(), any(), any(), any(), any(), any(), any());
        verify(jdbc, never()).update(startsWith("INSERT INTO arb_positions"), eq("ILLIQ"), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
        verify(jdbc, never()).update(startsWith("INSERT INTO arb_positions"), eq("BANNED"), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
    }
}
