package com.stokr.core.backtest;

import com.stokr.core.risk.RiskConfig;

import java.time.LocalDate;
import java.util.Map;

/** One backtest: a strategy with parameters over a date range. */
public record BacktestConfig(String strategyId, Map<String, Object> params, LocalDate from, LocalDate to,
                             RiskConfig risk, int slippageTicks, boolean useRecordedQuotes) {

    public BacktestConfig withParams(Map<String, Object> p) {
        return new BacktestConfig(strategyId, p, from, to, risk, slippageTicks, useRecordedQuotes);
    }

    public BacktestConfig withRange(LocalDate f, LocalDate t) {
        return new BacktestConfig(strategyId, params, f, t, risk, slippageTicks, useRecordedQuotes);
    }
}
