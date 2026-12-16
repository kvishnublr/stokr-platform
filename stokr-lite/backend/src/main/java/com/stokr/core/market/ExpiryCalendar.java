package com.stokr.core.market;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.temporal.TemporalAdjusters;
import java.util.function.Predicate;

/**
 * NIFTY option expiries, including SEBI's expiry-day change so backtests over older data pick the
 * contracts that existed then: weekly on Thursday and monthly on the last Thursday until 2025-08-31,
 * Tuesday and last Tuesday from 2025-09-01. An expiry on a holiday moves to the previous trading day.
 */
public final class ExpiryCalendar {

    static final LocalDate TUESDAY_REGIME = LocalDate.of(2025, 9, 1);

    private final Predicate<LocalDate> isTradingDay;

    public ExpiryCalendar(Predicate<LocalDate> isTradingDay) {
        this.isTradingDay = isTradingDay;
    }

    /** Nearest expiry on or after {@code day} (same-day expiry counts). */
    public LocalDate nearest(String underlying, LocalDate day) {
        LocalDate weekly = weeklyOnOrAfter(day);
        LocalDate monthly = monthlyOnOrAfter(day);
        return weekly.isBefore(monthly) ? weekly : monthly;
    }

    /** Nearest monthly expiry on or after {@code day}. */
    public LocalDate monthly(String underlying, LocalDate day) {
        return monthlyOnOrAfter(day);
    }

    /** First weekly or monthly expiry strictly after {@code after}. */
    public LocalDate nextExpiry(String underlying, LocalDate after) {
        return nearest(underlying, after.plusDays(1));
    }

    /** True when {@code expiry} is the monthly contract (it decides the NSE symbol format). */
    public boolean isMonthly(String underlying, LocalDate expiry) {
        return monthlyOnOrAfter(expiry).equals(expiry);
    }

    /** Trading days from {@code day} to {@code expiry}; 0 on expiry day. */
    public int tradingDaysTo(LocalDate day, LocalDate expiry) {
        int n = 0;
        for (LocalDate d = day.plusDays(1); !d.isAfter(expiry); d = d.plusDays(1)) {
            if (isTradingDay.test(d)) n++;
        }
        return n;
    }

    static DayOfWeek expiryDay(LocalDate day) {
        return day.isBefore(TUESDAY_REGIME) ? DayOfWeek.THURSDAY : DayOfWeek.TUESDAY;
    }

    private LocalDate weeklyOnOrAfter(LocalDate day) {
        for (LocalDate week = day; ; week = week.plusWeeks(1)) {
            LocalDate candidate = adjust(week.with(TemporalAdjusters.nextOrSame(expiryDay(week))));
            if (!candidate.isBefore(day)) return candidate;
        }
    }

    private LocalDate monthlyOnOrAfter(LocalDate day) {
        for (LocalDate month = day.withDayOfMonth(1); ; month = month.plusMonths(1)) {
            LocalDate monthEnd = month.withDayOfMonth(month.lengthOfMonth());
            LocalDate candidate = adjust(month.with(TemporalAdjusters.lastInMonth(expiryDay(monthEnd))));
            if (!candidate.isBefore(day)) return candidate;
        }
    }

    private LocalDate adjust(LocalDate expiry) {
        LocalDate d = expiry;
        for (int i = 0; i < 10 && !isTradingDay.test(d); i++) d = d.minusDays(1);
        return d;
    }
}
