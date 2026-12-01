package com.stokr.core.model;

import java.time.LocalDateTime;

/** One OHLCV bar; {@code time} is the bar's start in IST wall-clock time. */
public record Bar(LocalDateTime time, double open, double high, double low, double close, long volume) {
}
