package com.stokr.core.market;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.temporal.TemporalAdjusters;
import java.util.function.Predicate;

/**
 * NSE index option expiries, including the historical rule changes so that backtests over
 * older data pick the contracts that actually existed then.
 *
 * <ul>
 *   <li>NIFTY weekly: Thursday until 2025-08-31, Tuesday from 2025-09-01 (SEBI expiry-day change).</li>
 *   <li>BANKNIFTY weekly: Wednesday, discontinued after 2024-11-13; monthly only since.</li>
 *   <li>Monthly: last Thursday (BANKNIFTY: last Wednesday until 2024-12-31) until 2025-08-31,
 *       last Tuesday from 2025-09-01.</li>
 *   <li>SENSEX (BSE) weekly and monthly: Friday until 2024-12-31, Tuesday from 2025-01-01,
 *       Thursday from 2025-09-01.</li>
 * </ul>
 * An expiry that falls on a holiday moves to the previous trading day.
 */
public final class ExpiryCalendar {

    static final LocalDate TUESDAY_REGIME = LocalDate.of(2025, 9, 1);
    static final LocalDate SENSEX_TUESDAY_FROM = LocalDate.of(2025, 1, 1);
    static final LocalDate BANKNIFTY_WEEKLY_END = LocalDate.of(2024, 11, 13);
    static final LocalDate BANKNIFTY_WEDNESDAY_MONTHLY_END = LocalDate.of(2024, 12, 31);

    private final Predicate<LocalDate> isTradingDay;

    public ExpiryCalendar(Predicate<LocalDate> isTradingDay) {
        this.isTradingDay = isTradingDay;
    }

    /** Nearest expiry on or after {@code day} (same-day expiry counts). */
    public LocalDate nearest(String underlying, LocalDate day) {
        LocalDate weekly = hasWeekly(underlying, day) ? weeklyOnOrAfter(underlying, day) : null;
        LocalDate monthly = monthlyOnOrAfter(underlying, day);
        if (weekly == null) return monthly;
        return weekly.isBefore(monthly) ? weekly : monthly;
    }

    /** Nearest expiry that is at least {@code minDaysAhead} calendar days after {@code day}. */
    public LocalDate nearestWithMinDays(String underlying, LocalDate day, int minDaysAhead) {
        LocalDate d = day.plusDays(minDaysAhead);
        return nearest(underlying, d);
    }

    public boolean isExpiryDay(String underlying, LocalDate day) {
        return nearest(underlying, day).equals(day);
    }

    /** True when {@code expiry} is the underlying's monthly contract (it decides the NSE symbol format). */
    public boolean isMonthly(String underlying, LocalDate expiry) {
        return monthlyOnOrAfter(underlying, expiry).equals(expiry);
    }

    /** Trading days from {@code day} to {@code expiry}; 0 on expiry day. */
    public int tradingDaysTo(LocalDate day, LocalDate expiry) {
        int n = 0;
        for (LocalDate d = day.plusDays(1); !d.isAfter(expiry); d = d.plusDays(1)) {
            if (isTradingDay.test(d)) n++;
        }
        return n;
    }

    boolean hasWeekly(String underlying, LocalDate day) {
        return switch (underlying) {
            case "NIFTY", "SENSEX" -> true;
            case "BANKNIFTY" -> !day.isAfter(BANKNIFTY_WEEKLY_END);
            default -> false;
        };
    }

    DayOfWeek weeklyDay(String underlying, LocalDate day) {
        return switch (underlying) {
            case "SENSEX" -> sensexDay(day);
            case "BANKNIFTY" -> DayOfWeek.WEDNESDAY;
            default -> day.isBefore(TUESDAY_REGIME) ? DayOfWeek.THURSDAY : DayOfWeek.TUESDAY;
        };
    }

    DayOfWeek monthlyDay(String underlying, LocalDate monthDay) {
        if ("SENSEX".equals(underlying)) return sensexDay(monthDay);
        if (!monthDay.isBefore(TUESDAY_REGIME)) return DayOfWeek.TUESDAY;
        if ("BANKNIFTY".equals(underlying) && !monthDay.isAfter(BANKNIFTY_WEDNESDAY_MONTHLY_END)) return DayOfWeek.WEDNESDAY;
        return DayOfWeek.THURSDAY;
    }

    static DayOfWeek sensexDay(LocalDate day) {
        if (day.isBefore(SENSEX_TUESDAY_FROM)) return DayOfWeek.FRIDAY;
        return day.isBefore(TUESDAY_REGIME) ? DayOfWeek.TUESDAY : DayOfWeek.THURSDAY;
    }

    private LocalDate weeklyOnOrAfter(String underlying, LocalDate day) {
        for (LocalDate week = day; ; week = week.plusWeeks(1)) {
            LocalDate candidate = adjust(week.with(TemporalAdjusters.nextOrSame(weeklyDay(underlying, week))));
            if (!candidate.isBefore(day)) return candidate;
        }
    }

    private LocalDate monthlyOnOrAfter(String underlying, LocalDate day) {
        for (LocalDate month = day.withDayOfMonth(1); ; month = month.plusMonths(1)) {
            LocalDate last = month.with(TemporalAdjusters.lastInMonth(monthlyDay(underlying, month.withDayOfMonth(month.lengthOfMonth()))));
            LocalDate candidate = adjust(last);
            if (!candidate.isBefore(day)) return candidate;
        }
    }

    private LocalDate adjust(LocalDate expiry) {
        LocalDate d = expiry;
        for (int i = 0; i < 10 && !isTradingDay.test(d); i++) d = d.minusDays(1);
        return d;
    }
}
