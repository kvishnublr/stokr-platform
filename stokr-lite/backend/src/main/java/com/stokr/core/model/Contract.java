package com.stokr.core.model;

import java.time.LocalDate;

/** An index option contract. */
public record Contract(String underlying, LocalDate expiry, int strike, OptionType type) {

    public String key() {
        return underlying + "|" + expiry + "|" + strike + "|" + type;
    }

    @Override
    public String toString() {
        return underlying + " " + expiry + " " + strike + type;
    }
}
