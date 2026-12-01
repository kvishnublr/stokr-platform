package com.stokr.core.backtest;

import com.stokr.core.engine.ClosedTrade;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/**
 * Outcome of one backtest. {@code dataQuality} is EXACT when every option price came from
 * recorded quotes, ESTIMATED when any came from the pricing model, NO_DATA when nothing ran.
 */
public record BacktestResult(BacktestConfig config, List<ClosedTrade> trades, List<EquityPoint> equity,
                             Metrics metrics, String dataQuality, int tradingDays, List<String> notes,
                             Map<String, Integer> rejections) {

    public record EquityPoint(LocalDate date, double equity, double dayPnl, double drawdown) {}
}
