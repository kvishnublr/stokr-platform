package com.stokr.mispricing;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.NavigableMap;

/** One snapshot of NIFTY: spot, the near future and option strikes of the watched expiries, with best bid/ask. */
public record Chain(LocalDateTime at, double spot, Leg future, LocalDate futureExpiry, List<Expiry> expiries, int lot) {

    /** Best bid/ask with the quantity (units) on each side. */
    public record Leg(String symbol, double bid, double ask, long bidQty, long askQty) {
        public boolean ok() {
            return bid > 0 && ask >= bid;
        }

        public double mid() {
            return (bid + ask) / 2;
        }
    }

    public record Strike(double strike, Leg call, Leg put) {
    }

    /** @param years time to 15:30 on the expiry date, in years */
    public record Expiry(LocalDate date, double years, NavigableMap<Double, Strike> strikes) {
    }
}
