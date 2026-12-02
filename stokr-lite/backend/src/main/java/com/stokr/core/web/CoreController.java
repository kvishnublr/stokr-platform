package com.stokr.core.web;

import com.stokr.config.SecurityUtils;
import com.stokr.core.engine.OpenTrade;
import com.stokr.core.live.CoreSettings;
import com.stokr.core.live.LiveTradingService;
import com.stokr.core.risk.RiskConfig;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Live (paper) status, open positions, trade history and the strategy / risk settings. */
@RestController
@RequiredArgsConstructor
public class CoreController {

    private final LiveTradingService live;
    private final CoreSettings settings;
    private final JdbcTemplate jdbc;

    @GetMapping("/api/core/status")
    public Map<String, Object> status() {
        return live.status();
    }

    @GetMapping("/api/core/positions")
    public List<Map<String, Object>> positions() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (OpenTrade t : live.openTrades()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", t.id);
            m.put("strategy", t.strategyId);
            m.put("instrument", t.reference);
            m.put("product", t.product.name());
            m.put("legs", t.legLabels());
            m.put("entryPrices", t.entryPrices);
            m.put("entryTime", t.entryTime.toString());
            m.put("pnl", Math.round(t.lastPnl));
            m.put("peakPnl", Math.round(t.peakPnl));
            m.put("estimatedMark", t.lastMarkSynthetic);
            m.put("reason", t.reason);
            m.put("rules", t.rules);
            out.add(m);
        }
        return out;
    }

    /** Closed trades from both history tables, newest first. {@code engine} tells v10 trades from older ones. */
    @GetMapping("/api/core/trades")
    public List<Map<String, Object>> trades(@RequestParam LocalDate from, @RequestParam LocalDate to,
                                            @RequestParam(defaultValue = "false") boolean coreOnly) {
        String filter = coreOnly ? " AND engine_trade_id IS NOT NULL" : "";
        String sql = "SELECT 'OPTIONS' AS product, id, strategy_type AS strategy, underlying AS instrument, broker, entered_at, "
                + "exited_at, exit_reason, current_pnl AS pnl, legs_json AS detail, engine_trade_id IS NOT NULL AS engine, engine_state AS state "
                + "FROM live_positions WHERE status IN ('CLOSED', 'EXITED') AND exited_at >= ? AND exited_at < ?" + filter
                + " UNION ALL SELECT 'CASH', id, strategy_type, symbol, broker, entered_at, exited_at, error_message, "
                + "current_pnl, CONCAT(quantity, ' @ ', entry_price, ' -> ', exit_price), engine_trade_id IS NOT NULL, engine_state "
                + "FROM cash_positions WHERE status IN ('CLOSED', 'EXITED') AND exited_at >= ? AND exited_at < ?" + filter
                + " ORDER BY exited_at DESC LIMIT 2000";
        var f = java.sql.Timestamp.valueOf(from.atStartOfDay());
        var t = java.sql.Timestamp.valueOf(to.plusDays(1).atStartOfDay());
        return jdbc.queryForList(sql, f, t, f, t);
    }

    @GetMapping("/api/core/settings")
    public Map<String, Object> getSettings() {
        return Map.of("strategies", settings.strategies(), "risk", settings.risk(), "mode", "PAPER");
    }

    public record StrategyUpdate(boolean enabled, Map<String, Object> params) {}

    @PutMapping("/api/admin/core/strategies/{id}")
    public CoreSettings.StrategySetting updateStrategy(@PathVariable String id, @RequestBody StrategyUpdate u) {
        settings.saveStrategy(id, u.enabled(), u.params() == null ? Map.of() : u.params(), SecurityUtils.currentUserId());
        return settings.strategy(id);
    }

    @PutMapping("/api/admin/core/risk")
    public RiskConfig updateRisk(@RequestBody RiskConfig r) {
        settings.saveRisk(r, SecurityUtils.currentUserId());
        return settings.risk();
    }
}
