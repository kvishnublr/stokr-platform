package com.stokr.core.live;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stokr.core.risk.RiskConfig;
import com.stokr.core.strategy.StrategyRegistry;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Which core strategies run live (paper only) and with which parameters, plus the risk limits.
 * Every strategy starts disabled. Changes bump {@link #version()} so the live runner rebuilds.
 */
@Service
@RequiredArgsConstructor
public class CoreSettings {

    static final String RISK_KEY = "_RISK_";

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final AtomicLong version = new AtomicLong(1);

    public long version() {
        return version.get();
    }

    public record StrategySetting(String strategyId, boolean enabled, Map<String, Object> params) {}

    public List<StrategySetting> strategies() {
        return StrategyRegistry.all().stream().map(i -> strategy(i.id())).toList();
    }

    public StrategySetting strategy(String id) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT enabled, value FROM core_settings WHERE setting_key = ?", id);
        if (rows.isEmpty()) return new StrategySetting(id, false, Map.of());
        return new StrategySetting(id, Boolean.TRUE.equals(rows.get(0).get("enabled")), readMap((String) rows.get(0).get("value")));
    }

    public void saveStrategy(String id, boolean enabled, Map<String, Object> params, Long userId) {
        if (!StrategyRegistry.exists(id)) throw new IllegalArgumentException("Unknown strategy: " + id);
        StrategyRegistry.create(id, params); // validates the parameters parse
        upsert(id, enabled, write(params), userId);
    }

    public RiskConfig risk() {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT value FROM core_settings WHERE setting_key = ?", RISK_KEY);
        if (rows.isEmpty() || rows.get(0).get("value") == null) return RiskConfig.defaults();
        try {
            // Settings saved before a field existed get that field's default, not zero.
            com.fasterxml.jackson.databind.node.ObjectNode n =
                    (com.fasterxml.jackson.databind.node.ObjectNode) json.readTree((String) rows.get(0).get("value"));
            if (!n.has("maxMonthlyLossPct")) n.put("maxMonthlyLossPct", RiskConfig.DEFAULT_MONTHLY_LOSS_PCT);
            if (!n.has("collateralYieldPct")) n.put("collateralYieldPct", RiskConfig.DEFAULT_COLLATERAL_YIELD_PCT);
            return json.treeToValue(n, RiskConfig.class);
        } catch (Exception e) {
            return RiskConfig.defaults();
        }
    }

    public void saveRisk(RiskConfig r, Long userId) {
        if (r.capital() <= 0 || r.riskPerTradePct() <= 0 || r.riskPerTradePct() > 0.05
                || r.maxDailyLossPct() <= 0 || r.maxDailyLossPct() > 0.1 || r.maxWeeklyLossPct() <= 0
                || r.maxOpenOptions() < 0 || r.maxOpenEquity() < 0 || r.maxEntriesPerDay() < 0 || r.maxLotsPerTrade() < 1
                || r.maxMonthlyLossPct() <= 0 || r.maxMonthlyLossPct() > 0.2
                || r.collateralYieldPct() < 0 || r.collateralYieldPct() > 0.15) {
            throw new IllegalArgumentException("Risk settings out of range (risk per trade <= 5%, daily loss <= 10%, "
                    + "monthly loss 0-20%, collateral yield 0-15%)");
        }
        upsert(RISK_KEY, true, write(r), userId);
    }

    private void upsert(String key, boolean enabled, String value, Long userId) {
        jdbc.update("INSERT INTO core_settings (setting_key, enabled, value, updated_by, updated_at) VALUES (?, ?, ?, ?, now()) "
                + "ON CONFLICT (setting_key) DO UPDATE SET enabled = EXCLUDED.enabled, value = EXCLUDED.value, "
                + "updated_by = EXCLUDED.updated_by, updated_at = now()", key, enabled, value, userId);
        version.incrementAndGet();
    }

    private String write(Object o) {
        try {
            return json.writeValueAsString(o);
        } catch (Exception e) {
            throw new IllegalArgumentException("Cannot store settings: " + e.getMessage());
        }
    }

    private Map<String, Object> readMap(String s) {
        if (s == null || s.isBlank()) return Map.of();
        try {
            return json.readValue(s, new TypeReference<LinkedHashMap<String, Object>>() {});
        } catch (Exception e) {
            return Map.of();
        }
    }
}
