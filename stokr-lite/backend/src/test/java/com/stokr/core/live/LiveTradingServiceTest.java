package com.stokr.core.live;

import com.stokr.core.data.KiteHistoricalClient;
import com.stokr.core.data.KiteQuoteClient;
import com.stokr.core.data.MarketDataStore;
import com.stokr.core.model.Bar;
import com.stokr.core.risk.RiskConfig;
import com.stokr.risk.KillSwitchService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class LiveTradingServiceTest {

    static final LocalDate DAY = LocalDate.of(2026, 11, 12);

    KiteHistoricalClient history = mock(KiteHistoricalClient.class);
    KiteQuoteClient quotes = mock(KiteQuoteClient.class);
    MarketDataStore store = mock(MarketDataStore.class);
    LiveTradeStore trades = mock(LiveTradeStore.class);
    CoreSettings settings = mock(CoreSettings.class);
    KillSwitchService kill = mock(KillSwitchService.class);
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    LiveTradingService live;

    static List<Bar> bars(LocalDateTime until) {
        List<Bar> out = new ArrayList<>();
        for (LocalDateTime t = DAY.atTime(9, 15); t.isBefore(until); t = t.plusMinutes(1)) {
            out.add(new Bar(t, 25000, 25010, 24990, 25000, 0));
        }
        return out;
    }

    @BeforeEach
    void setUp() throws Exception {
        live = new LiveTradingService(history, quotes, store, trades, settings, kill, jdbc,
                new com.fasterxml.jackson.databind.ObjectMapper());
        ReflectionTestUtils.setField(live, "recorderEnabled", true);
        when(settings.version()).thenReturn(1L);
        when(settings.strategies()).thenReturn(List.of(new CoreSettings.StrategySetting("RANGE_EXPIRY_CONDOR", true, Map.of())));
        when(settings.risk()).thenReturn(RiskConfig.defaults());
        when(trades.loadOpen()).thenReturn(List.of());
        when(store.dailyBars(anyString(), any(), any())).thenReturn(List.of());
    }

    @Test
    void healthyDataRunsAndRecordsTheChain() throws Exception {
        LocalDateTime now = DAY.atTime(10, 0);
        when(history.fetch(anyString(), eq("minute"), any(), any())).thenReturn(bars(now.plusMinutes(1))); // includes the forming bar
        when(quotes.quotes(anyCollection())).thenAnswer(inv -> {
            Map<String, KiteQuoteClient.Raw> m = new java.util.HashMap<>();
            for (Object i : (java.util.Collection<?>) inv.getArgument(0)) m.put((String) i, new KiteQuoteClient.Raw(10, 10.5, 10.2, 100, 1000, 9, 11, 8));
            return m;
        });
        live.step(now);
        assertEquals("RUNNING", live.status().get("state"));
        Map<String, Object> d = live.lastDecisions().get("NIFTY");
        assertNotNull(d, "the condor explains its decision every step");
        assertNotNull(d.get("status"));
        assertNotNull(d.get("reason"));
        assertEquals(DAY.toString(), d.get("day"));
        assertFalse(live.lastNiftyBars().isEmpty());
        verify(store).saveSnapshots(argThat(rows -> rows.size() == 100 && rows.stream().allMatch(r -> r.ts().equals(now))));
    }

    @Test
    void staleBarsBlockEntriesButTheStepStillRuns() throws Exception {
        LocalDateTime now = DAY.atTime(11, 0);
        when(history.fetch(anyString(), eq("minute"), any(), any())).thenReturn(bars(DAY.atTime(10, 40)));
        when(quotes.quotes(anyCollection())).thenReturn(Map.of());
        live.step(now);
        assertEquals("ENTRIES_BLOCKED", live.status().get("state"));
        assertTrue(String.valueOf(live.status().get("problem")).contains("No fresh NIFTY bars"));
    }

    @Test
    void emptyQuoteResponseCountsAsUnhealthy() throws Exception {
        LocalDateTime now = DAY.atTime(10, 0);
        when(history.fetch(anyString(), eq("minute"), any(), any())).thenReturn(bars(now));
        when(quotes.quotes(anyCollection())).thenReturn(Map.of());
        live.step(now);
        assertEquals("ENTRIES_BLOCKED", live.status().get("state"));
        assertTrue(String.valueOf(live.status().get("problem")).contains("Kite returned no quotes"));
    }

    @Test
    void quoteOutageBlocksEntries() throws Exception {
        LocalDateTime now = DAY.atTime(10, 0);
        when(history.fetch(anyString(), eq("minute"), any(), any())).thenReturn(bars(now));
        when(quotes.quotes(anyCollection())).thenThrow(new IllegalStateException("HTTP 403"));
        live.step(now);
        assertEquals("ENTRIES_BLOCKED", live.status().get("state"));
        assertTrue(String.valueOf(live.status().get("problem")).contains("Quote fetch failed"));
    }

    @Test
    void killSwitchBlocksEntries() throws Exception {
        LocalDateTime now = DAY.atTime(10, 0);
        when(history.fetch(anyString(), eq("minute"), any(), any())).thenReturn(bars(now));
        when(quotes.quotes(anyCollection())).thenReturn(Map.of("NFO:X", new KiteQuoteClient.Raw(1, 1.1, 1, 1, 1, 1, 1, 1)));
        when(kill.isActive()).thenReturn(true);
        live.step(now);
        assertEquals("Kill switch is active", live.status().get("problem"));
        assertEquals(true, live.status().get("killSwitch"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void statusExposesEnabledStrategiesAndRiskBudget() {
        Map<String, Object> s = live.status();
        var enabled = (List<Map<String, Object>>) s.get("enabledStrategies");
        assertNotNull(enabled);
        assertEquals(1, enabled.size());
        assertEquals("RANGE_EXPIRY_CONDOR", enabled.get(0).get("id"));
        var risk = (Map<String, Object>) s.get("risk");
        assertNotNull(risk);
        assertEquals(7500L, ((Number) risk.get("monthlyRoom")).longValue());
        assertEquals(7500L, ((Number) risk.get("tradeBudget")).longValue());
    }

    @Test
    void storeDeduplicatesConsecutiveIdenticalNotesOnSameDay() {
        LiveTradeStore realStore = new LiveTradeStore(jdbc, new com.fasterxml.jackson.databind.ObjectMapper());
        realStore.onNote("DELTA_STRANGLE", "NIFTY: no quote");
        realStore.onNote("DELTA_STRANGLE", "NIFTY: no quote");
        assertEquals(1, realStore.recentEvents().size());
        realStore.onNote("DELTA_STRANGLE", "NIFTY: credit below 5");
        assertEquals(2, realStore.recentEvents().size());
    }

    @Test
    void storeSeedsRecentEventsFromDbWhenEmpty() {
        LiveTradeStore realStore = new LiveTradeStore(jdbc, new com.fasterxml.jackson.databind.ObjectMapper());
        when(jdbc.queryForList(contains("FROM live_positions"))).thenReturn(List.of(
                Map.of("strategy_type", "DELTA_STRANGLE", "underlying", "NIFTY", "status", "CLOSED",
                        "exit_reason", "TIME_EXIT", "current_pnl", -101.92,
                        "entered_at", java.sql.Timestamp.valueOf("2026-12-28 09:30:00"),
                        "exited_at", java.sql.Timestamp.valueOf("2026-12-28 15:10:00"),
                        "action", "Winged strangle")));
        var events = realStore.recentEvents();
        assertEquals(1, events.size());
        assertEquals("CLOSE", events.get(0).get("type"));
        assertTrue(String.valueOf(events.get(0).get("message")).contains("TIME_EXIT"));
    }
}
