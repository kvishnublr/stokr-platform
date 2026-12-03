package com.stokr.rotation;

import com.stokr.marketdata.MarketCalendar;

import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Turn-of-month windows: buy NIFTYBEES at the close of the 5th-last trading day of a month and sell
 * at the close of the 3rd trading day of the next month.
 */
public final class RotationWindows {

    public static final int DAYS_BEFORE = 5, DAYS_AFTER = 3;

    public record Window(LocalDate buy, LocalDate sell) {
    }

    private RotationWindows() {
    }

    /** Windows over a list of trading days (sorted). */
    public static List<Window> of(List<LocalDate> tradingDays) {
        Map<YearMonth, List<LocalDate>> byMonth = new TreeMap<>();
        for (LocalDate d : tradingDays) byMonth.computeIfAbsent(YearMonth.from(d), k -> new ArrayList<>()).add(d);
        List<Window> out = new ArrayList<>();
        List<YearMonth> months = new ArrayList<>(byMonth.keySet());
        for (int i = 0; i + 1 < months.size(); i++) {
            List<LocalDate> a = byMonth.get(months.get(i)), b = byMonth.get(months.get(i + 1));
            if (!months.get(i).plusMonths(1).equals(months.get(i + 1)) || a.size() < 10 || b.size() < DAYS_AFTER) continue;
            out.add(new Window(a.get(a.size() - DAYS_BEFORE), b.get(DAYS_AFTER - 1)));
        }
        return out;
    }

    /** Upcoming windows from the exchange calendar (this month and the next two). */
    public static List<Window> upcoming(LocalDate today) {
        List<LocalDate> days = new ArrayList<>();
        YearMonth m = YearMonth.from(today).minusMonths(1);
        for (LocalDate d = m.atDay(1); d.isBefore(m.plusMonths(4).atDay(1)); d = d.plusDays(1)) {
            if (MarketCalendar.isTradingDay(d)) days.add(d);
        }
        return of(days).stream().filter(w -> !w.sell().isBefore(today)).toList();
    }
}
