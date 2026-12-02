package com.stokr.core;

import com.stokr.core.market.ExpiryCalendar;
import com.stokr.marketdata.MarketCalendar;
import org.junit.jupiter.api.Test;

import java.time.DayOfWeek;
import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.*;

class ExpiryCalendarTest {

    private final ExpiryCalendar cal = new ExpiryCalendar(d ->
            d.getDayOfWeek() != DayOfWeek.SATURDAY && d.getDayOfWeek() != DayOfWeek.SUNDAY && MarketCalendar.isTradingDay(d));

    private static LocalDate d(String s) { return LocalDate.parse(s); }

    @Test
    void niftyWeeklyIsTuesdaySinceSeptember2025() {
        assertEquals(d("2026-11-17"), cal.nearest("NIFTY", d("2026-11-12")));
        assertEquals(d("2026-11-17"), cal.nearest("NIFTY", d("2026-11-17")), "expiry day counts as nearest");
    }

    @Test
    void holidayExpiryMovesToPreviousTradingDay() {
        // 2026-11-10 (Tuesday) is Diwali Balipratipada.
        assertEquals(d("2026-11-09"), cal.nearest("NIFTY", d("2026-11-05")));
    }

    @Test
    void niftyWeeklyWasThursdayBeforeTheChange() {
        assertEquals(d("2025-08-28"), cal.nearest("NIFTY", d("2025-08-25")));
    }

    @Test
    void bankNiftyIsMonthlyOnlyAfterWeekliesEnded() {
        // November 2026: last Tuesday is 24th (Guru Nanak Jayanti) -> Monday 23rd.
        assertEquals(d("2026-11-23"), cal.nearest("BANKNIFTY", d("2026-11-12")));
        // Still had weeklies (Wednesday) in early November 2024.
        assertEquals(d("2024-11-06"), cal.nearest("BANKNIFTY", d("2024-11-04")));
        // January 2025 monthly: last Thursday.
        assertEquals(d("2025-01-30"), cal.nearest("BANKNIFTY", d("2025-01-06")));
    }

    @Test
    void tradingDaysToExpiry() {
        assertEquals(0, cal.tradingDaysTo(d("2026-11-17"), d("2026-11-17")));
        assertEquals(1, cal.tradingDaysTo(d("2026-11-16"), d("2026-11-17")));
        assertEquals(3, cal.tradingDaysTo(d("2026-11-12"), d("2026-11-17")), "Fri, Mon, Tue");
    }

    @Test
    void sensexExpiryFollowsBseRuleChanges() {
        assertEquals(java.time.DayOfWeek.FRIDAY, cal.nearest("SENSEX", LocalDate.of(2024, 10, 7)).getDayOfWeek());
        assertEquals(java.time.DayOfWeek.TUESDAY, cal.nearest("SENSEX", LocalDate.of(2025, 3, 3)).getDayOfWeek());
        assertEquals(LocalDate.of(2026, 12, 3), cal.nearest("SENSEX", LocalDate.of(2026, 12, 1)));
        assertEquals(LocalDate.of(2026, 12, 1), cal.nearest("NIFTY", LocalDate.of(2026, 12, 1)));
    }
}
