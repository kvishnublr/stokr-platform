package com.stokr.core.market;

import com.stokr.core.model.Bar;
import com.stokr.core.model.Contract;
import com.stokr.core.model.Quote;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

/**
 * Everything a strategy may look at, as of {@link #now()}. Backtests and live trading supply
 * different implementations; strategies never see data from after {@code now()}.
 */
public interface MarketView {

    LocalDateTime now();

    default LocalDate today() { return now().toLocalDate(); }

    /** Today's 1-minute bars for an index or stock, up to and including the bar that just closed. */
    List<Bar> intradayBars(String instrument);

    /** Completed daily bars before today, oldest first, at most {@code count}. */
    List<Bar> dailyBars(String instrument, int count);

    /** Latest traded price; NaN when unknown. */
    double price(String instrument);

    /** India VIX now; NaN when unknown. */
    double vix();

    /** India VIX previous close; NaN when unknown. */
    double vixPrevClose();

    /** Quote for an option; synthetic when no real quote exists (see {@link Quote#synthetic()}). */
    Quote quote(Contract contract);

    /** Quote for a stock; synthetic built from the last price when no book is available. */
    Quote equityQuote(String symbol);

    ExpiryCalendar expiries();

    int lotSize(String underlying);
}
