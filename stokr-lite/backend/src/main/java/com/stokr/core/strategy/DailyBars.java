package com.stokr.core.strategy;

import com.stokr.core.market.MarketView;
import com.stokr.core.model.Bar;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/** Helpers for strategies that decide once a day near the close. */
final class DailyBars {

    private DailyBars() {}

    /** Completed daily bars plus today's bar (the daily step sees today's bar via intradayBars). */
    static List<Bar> withToday(MarketView m, String instrument, int count) {
        List<Bar> out = new ArrayList<>(m.dailyBars(instrument, count));
        List<Bar> today = m.intradayBars(instrument);
        if (!today.isEmpty()) out.add(today.get(today.size() - 1));
        return out;
    }

    /** The next trading session after {@code day}. */
    static LocalDate nextSession(MarketView m, LocalDate day) {
        for (int d = 1; d <= 10; d++) {
            if (m.expiries().tradingDaysTo(day, day.plusDays(d)) >= 1) return day.plusDays(d);
        }
        return day.plusDays(1);
    }

    /** True when the market is shut on at least one weekday right after {@code day} (a holiday, not just a weekend). */
    static boolean holidayFollows(MarketView m, LocalDate day) {
        LocalDate next = nextSession(m, day);
        for (LocalDate d = day.plusDays(1); d.isBefore(next); d = d.plusDays(1)) {
            if (d.getDayOfWeek().getValue() <= 5) return true;
        }
        return false;
    }
}
