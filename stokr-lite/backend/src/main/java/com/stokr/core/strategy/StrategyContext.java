package com.stokr.core.strategy;

import com.stokr.core.engine.OpenTrade;
import com.stokr.core.engine.TradePlan;
import com.stokr.core.risk.RiskManager;

import java.util.List;
import java.util.Optional;

/** What a strategy may do: look at its own positions, open (subject to risk checks) and close. */
public interface StrategyContext {

    List<OpenTrade> openTrades(String strategyId);

    /** Entries this strategy made today (including ones already closed). */
    int entriesToday(String strategyId, String reference);

    /** Opens the plan if risk allows and quotes are tradable; empty with a logged reason otherwise. */
    Optional<OpenTrade> open(TradePlan plan);

    void close(OpenTrade trade, String reason);

    RiskManager risk();

    void note(String strategyId, String message);
}
