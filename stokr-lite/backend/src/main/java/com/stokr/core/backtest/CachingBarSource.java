package com.stokr.core.backtest;

import com.stokr.core.model.Bar;
import com.stokr.core.model.Quote;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Memoises a {@link BarSource} for one job: sweeps and walk-forward replay the same days many times. */
public final class CachingBarSource implements BarSource {

    private final BarSource inner;
    private final Map<String, List<Bar>> minutes = new HashMap<>();
    private final Map<String, List<Bar>> daily = new HashMap<>();
    private final Map<String, Map<LocalDateTime, Map<String, Quote>>> quotes = new HashMap<>();

    public CachingBarSource(BarSource inner) {
        this.inner = inner;
    }

    @Override
    public List<Bar> minuteBars(String symbol, LocalDateTime from, LocalDateTime to) {
        return minutes.computeIfAbsent(symbol + "|" + from + "|" + to, k -> List.copyOf(inner.minuteBars(symbol, from, to)));
    }

    @Override
    public List<Bar> dailyBars(String symbol, LocalDate from, LocalDate to) {
        return daily.computeIfAbsent(symbol + "|" + from + "|" + to, k -> List.copyOf(inner.dailyBars(symbol, from, to)));
    }

    @Override
    public Map<LocalDateTime, Map<String, Quote>> recordedQuotes(String underlying, LocalDate day) {
        return quotes.computeIfAbsent(underlying + "|" + day, k -> inner.recordedQuotes(underlying, day));
    }

    @Override
    public Map<String, Quote> eodOptionQuotes(String underlying, LocalDate day) {
        return inner.eodOptionQuotes(underlying, day); // not cached: large, and each day is read once per run
    }
}
