package com.stokr.core.strategy;

import com.stokr.core.market.MarketView;

import java.util.List;
import java.util.Map;

/**
 * A trading strategy. The same object runs in backtests and live: it reads a {@link MarketView}
 * and asks the {@link StrategyContext} to open or close positions. It never places orders itself.
 */
public interface Strategy {

    enum Frequency {
        /** Called after every 1-minute bar during market hours. */
        MINUTE,
        /** Called once per trading day after the close, with that day's daily bar available. */
        DAILY
    }

    String id();

    Frequency frequency();

    /** Indices or stocks this strategy looks at. */
    List<String> instruments();

    void onBar(MarketView market, StrategyContext ctx);

    /** Current parameter values, for reports and the UI. */
    Map<String, Object> params();
}
