package com.stokr.core.market;

import com.stokr.core.model.Contract;

import java.time.LocalDate;

/**
 * NSE option trading symbols as Zerodha names them.
 * Monthly: NIFTY26NOV25500CE. Weekly: NIFTY26N1725500CE (year, month code 1-9/O/N/D, day).
 * Whether an expiry is monthly comes from the expiry calendar, so holiday-shifted monthly expiries
 * (e.g. 23 Nov 2026) still get the monthly format.
 */
public final class NfoSymbols {

    private NfoSymbols() {}

    public static String of(Contract c, ExpiryCalendar cal) {
        LocalDate e = c.expiry();
        int yy = e.getYear() % 100;
        String typ = c.type().name();
        if (cal.isMonthly(c.underlying(), e)) {
            String mon = e.getMonth().name().substring(0, 3);
            return String.format("%s%02d%s%d%s", c.underlying(), yy, mon, c.strike(), typ);
        }
        int m = e.getMonthValue();
        String code = m == 10 ? "O" : m == 11 ? "N" : m == 12 ? "D" : String.valueOf(m);
        return String.format("%s%02d%s%02d%d%s", c.underlying(), yy, code, e.getDayOfMonth(), c.strike(), typ);
    }

    /** Exchange-qualified instrument for Kite's quote API. */
    public static String instrument(Contract c, ExpiryCalendar cal) {
        return ("SENSEX".equals(c.underlying()) ? "BFO:" : "NFO:") + of(c, cal);
    }
}
