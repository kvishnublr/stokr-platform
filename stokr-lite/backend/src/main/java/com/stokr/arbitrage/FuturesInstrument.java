package com.stokr.arbitrage;

import java.time.LocalDate;

/** A stock future from Kite's NFO instrument list: {@code name} is the stock's NSE symbol. */
public record FuturesInstrument(String name, String tradingSymbol, LocalDate expiry, int lotSize) {}
