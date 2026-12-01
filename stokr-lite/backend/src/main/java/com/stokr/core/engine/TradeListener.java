package com.stokr.core.engine;

/** Receives trade lifecycle events (backtest collector, live database store). */
public interface TradeListener {

    default void onOpen(OpenTrade trade) {}

    default void onMark(OpenTrade trade) {}

    default void onClose(OpenTrade trade, ClosedTrade closed) {}

    default void onRejected(TradePlan plan, String reason) {}

    default void onNote(String strategyId, String message) {}
}
