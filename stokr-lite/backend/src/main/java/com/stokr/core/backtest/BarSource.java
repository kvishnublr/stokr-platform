package com.stokr.core.backtest;

import com.stokr.core.model.Bar;
import com.stokr.core.model.Contract;
import com.stokr.core.model.Quote;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/** Historical data for backtests. {@code symbol} is the stored bar symbol (see Instruments.barSymbol). */
public interface BarSource {

    /** 1-minute bars in [from, to), oldest first. */
    List<Bar> minuteBars(String symbol, LocalDateTime from, LocalDateTime to);

    /** Daily bars with date in [from, to], oldest first. */
    List<Bar> dailyBars(String symbol, LocalDate from, LocalDate to);

    /** Recorded option quotes for one underlying on one day, keyed by minute then contract key. Empty if none. */
    default Map<LocalDateTime, Map<String, Quote>> recordedQuotes(String underlying, LocalDate day) {
        return Map.of();
    }

    /**
     * End-of-day option prices (NSE bhavcopy) for one underlying on one day, keyed by contract key.
     * Used by daily backtests in place of model prices. Empty if none.
     */
    default Map<String, Quote> eodOptionQuotes(String underlying, LocalDate day) {
        return Map.of();
    }

    /** Contract key helper for {@link #recordedQuotes}. */
    static String key(Contract c) {
        return c.key();
    }
}
