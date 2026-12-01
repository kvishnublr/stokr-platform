package com.stokr.core;

import com.stokr.core.backtest.BarSource;
import com.stokr.core.model.Bar;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.function.Function;

/**
 * Deterministic synthetic market for tests: index minute bars shaped as trend or range days,
 * a flat India VIX, and daily bars derived from the minutes. Stocks get daily bars only.
 */
public final class FakeMarket implements BarSource {

    public enum Shape { TREND_UP, TREND_DOWN, RANGE, GAP_UP }

    private final Map<String, List<Bar>> minutes = new HashMap<>();
    private final Map<String, List<Bar>> daily = new HashMap<>();

    public static List<LocalDate> weekdays(LocalDate from, LocalDate to) {
        List<LocalDate> out = new ArrayList<>();
        for (LocalDate d = from; !d.isAfter(to); d = d.plusDays(1)) {
            if (d.getDayOfWeek() != DayOfWeek.SATURDAY && d.getDayOfWeek() != DayOfWeek.SUNDAY) out.add(d);
        }
        return out;
    }

    /** Adds an index with one shape per day; the first {@code warmup} days are quiet history. */
    public FakeMarket index(String barSymbol, double start, List<LocalDate> days, Function<LocalDate, Shape> shape, long seed) {
        Random rnd = new Random(seed);
        double price = start;
        List<Bar> mins = minutes.computeIfAbsent(barSymbol, k -> new ArrayList<>());
        List<Bar> ds = daily.computeIfAbsent(barSymbol, k -> new ArrayList<>());
        for (LocalDate d : days) {
            Shape s = shape.apply(d);
            double open = s == Shape.GAP_UP ? price * 1.02 : price * (1 + (rnd.nextDouble() - 0.5) * 0.001);
            double p = open, hi = open, lo = open;
            List<Bar> dayBars = new ArrayList<>();
            for (int i = 0; i < 375; i++) {
                LocalDateTime t = d.atTime(LocalTime.of(9, 15)).plusMinutes(i);
                double drift = switch (s) {
                    case TREND_UP -> i < 30 ? 0 : (i < 200 ? 0.00012 : 0.00002);
                    case TREND_DOWN -> i < 30 ? 0 : (i < 200 ? -0.00012 : -0.00002);
                    default -> 0;
                };
                // Range days oscillate gently inside the opening range.
                double wiggle = s == Shape.RANGE ? 0.0006 * Math.sin(i / 4.0) : (rnd.nextDouble() - 0.5) * 0.0003;
                double o = p;
                p = s == Shape.RANGE ? open * (1 + wiggle) : p * (1 + drift + wiggle * 0.3);
                double h = Math.max(o, p) * (1 + 0.00005), l = Math.min(o, p) * (1 - 0.00005);
                dayBars.add(new Bar(t, o, h, l, p, 0));
                hi = Math.max(hi, h);
                lo = Math.min(lo, l);
            }
            mins.addAll(dayBars);
            ds.add(new Bar(d.atStartOfDay(), open, hi, lo, p, 0));
            price = p;
        }
        return this;
    }

    public FakeMarket flatVix(List<LocalDate> days, double level) {
        List<Bar> mins = minutes.computeIfAbsent("INDIA_VIX", k -> new ArrayList<>());
        List<Bar> ds = daily.computeIfAbsent("INDIA_VIX", k -> new ArrayList<>());
        for (LocalDate d : days) {
            for (int i = 0; i < 375; i++) mins.add(new Bar(d.atTime(9, 15).plusMinutes(i), level, level, level, level, 0));
            ds.add(new Bar(d.atStartOfDay(), level, level, level, level, 0));
        }
        return this;
    }

    /** A stock that drifts sideways in a tight base, then breaks out on volume on {@code breakout}. */
    public FakeMarket stock(String symbol, double start, List<LocalDate> days, LocalDate breakout, double afterDrift, long seed) {
        Random rnd = new Random(seed);
        List<Bar> ds = daily.computeIfAbsent(symbol, k -> new ArrayList<>());
        double p = start;
        for (LocalDate d : days) {
            double o = p, c;
            long vol = 100_000 + rnd.nextInt(20_000);
            if (d.isBefore(breakout)) {
                c = start * (1 + 0.03 * Math.sin(ds.size() / 4.0));
            } else if (d.equals(breakout)) {
                c = start * 1.06;
                vol = 400_000;
            } else {
                c = p * (1 + afterDrift);
            }
            double h = Math.max(o, c) * 1.004, l = Math.min(o, c) * 0.996;
            ds.add(new Bar(d.atStartOfDay(), o, h, l, c, vol));
            p = c;
        }
        return this;
    }

    /** Adds daily bars as given. */
    public FakeMarket bars(String symbol, List<Bar> bars) {
        daily.computeIfAbsent(symbol, k -> new ArrayList<>()).addAll(bars);
        return this;
    }

    /** Daily bars whose close is {@code close(i)} for the i-th day; open = previous close, range ±0.5%. */
    public FakeMarket dailyPath(String symbol, List<LocalDate> days, java.util.function.IntToDoubleFunction close) {
        List<Bar> ds = daily.computeIfAbsent(symbol, k -> new ArrayList<>());
        double prev = close.applyAsDouble(0);
        for (int i = 0; i < days.size(); i++) {
            double c = close.applyAsDouble(i);
            double h = Math.max(prev, c) * 1.005, l = Math.min(prev, c) * 0.995;
            ds.add(new Bar(days.get(i).atStartOfDay(), prev, h, l, c, 100_000));
            prev = c;
        }
        return this;
    }

    @Override
    public List<Bar> minuteBars(String symbol, LocalDateTime from, LocalDateTime to) {
        List<Bar> out = new ArrayList<>();
        for (Bar b : minutes.getOrDefault(symbol, List.of())) {
            if (!b.time().isBefore(from) && b.time().isBefore(to)) out.add(b);
        }
        return out;
    }

    @Override
    public List<Bar> dailyBars(String symbol, LocalDate from, LocalDate to) {
        List<Bar> out = new ArrayList<>();
        for (Bar b : daily.getOrDefault(symbol, List.of())) {
            LocalDate d = b.time().toLocalDate();
            if (!d.isBefore(from) && !d.isAfter(to)) out.add(b);
        }
        return out;
    }
}
