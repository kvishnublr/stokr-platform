package com.stokr.core.strategy;

import com.stokr.core.market.MarketView;

import java.util.List;
import java.util.Map;

/**
 * A trading strategy. The same object runs in backtests and live: after every 1-minute bar it reads
 * a {@link MarketView} and asks the {@link StrategyContext} to open or close positions. It never
 * places orders itself.
 */
public interface Strategy {

    String id();

    /** Indices this strategy trades options on. */
    List<String> instruments();

    void onBar(MarketView market, StrategyContext ctx);

    /** Current parameter values, for reports and the UI. */
    Map<String, Object> params();
}
