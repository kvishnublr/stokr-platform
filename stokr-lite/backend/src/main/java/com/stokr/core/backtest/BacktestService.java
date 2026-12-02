package com.stokr.core.backtest;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stokr.core.cost.CostModel;
import com.stokr.core.data.MarketDataStore;
import com.stokr.core.engine.ClosedTrade;
import com.stokr.core.market.SyntheticOptionModel;
import com.stokr.core.risk.RiskConfig;
import com.stokr.core.strategy.StrategyRegistry;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Service;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Queues backtest jobs, runs them one at a time and stores the results in backtest_runs. */
@Slf4j
@Service
@RequiredArgsConstructor
public class BacktestService {

    public static final int MAX_RANGE_DAYS = 3 * 366;
    /** Daily strategies replay one bar per day, so longer ranges stay cheap. */
    public static final int MAX_RANGE_DAYS_DAILY = 6 * 366;
    private static final int MONTE_CARLO_RUNS = 2000;

    private final MarketDataStore store;
    private final com.stokr.core.data.ModelCalibration calibration;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "backtest-worker");
        t.setDaemon(true);
        return t;
    });

    public enum Mode { SINGLE, SWEEP, WALK_FORWARD }

    /** What the UI sends. Risk fields override the defaults when present. */
    public record Request(String strategyId, LocalDate from, LocalDate to, Double capital, Map<String, Object> params,
                          Mode mode, Map<String, List<Object>> grid, Integer folds, Integer slippageTicks,
                          Boolean useRecordedQuotes, Double riskPerTradePct, Double maxDailyLossPct,
                          Double maxWeeklyLossPct, Integer maxOpenPositions, Boolean correctedPricing,
                          Double maxMonthlyLossPct) {}

    /** Runs left RUNNING/QUEUED by a restart can never finish; mark them so the UI does not wait forever. */
    @PostConstruct
    void failAbandoned() {
        try {
            jdbc.update("UPDATE backtest_runs SET status = 'FAILED', error = 'Server restarted during the run', "
                    + "finished_at = now() WHERE status IN ('QUEUED', 'RUNNING')");
        } catch (Exception e) {
            log.warn("could not clean up abandoned backtests: {}", e.getMessage());
        }
    }

    public long submit(Request r, Long userId) {
        validate(r);
        String request = write(r);
        GeneratedKeyHolder key = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement("INSERT INTO backtest_runs (strategy_id, mode, status, request, created_by) "
                    + "VALUES (?, ?, 'QUEUED', ?, ?)", Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, r.strategyId());
            ps.setString(2, mode(r).name());
            ps.setString(3, request);
            ps.setObject(4, userId);
            return ps;
        }, key);
        long id = ((Number) key.getKeys().get("id")).longValue();
        worker.submit(() -> execute(id, r));
        return id;
    }

    void validate(Request r) {
        if (r.strategyId() == null || !StrategyRegistry.exists(r.strategyId())) throw new IllegalArgumentException("Unknown strategy");
        if (r.from() == null || r.to() == null || r.to().isBefore(r.from())) throw new IllegalArgumentException("Invalid date range");
        boolean daily = StrategyRegistry.create(r.strategyId(), r.params()).frequency() == com.stokr.core.strategy.Strategy.Frequency.DAILY;
        long span = r.to().toEpochDay() - r.from().toEpochDay();
        if (span > (daily ? MAX_RANGE_DAYS_DAILY : MAX_RANGE_DAYS)) {
            throw new IllegalArgumentException("Range is limited to " + (daily ? 6 : 3) + " years");
        }
        if (r.capital() != null && r.capital() <= 0) throw new IllegalArgumentException("Capital must be positive");
        if (mode(r) == Mode.WALK_FORWARD && (r.folds() == null || r.folds() < 1 || r.folds() > 6)) {
            throw new IllegalArgumentException("Walk-forward needs 1 to 6 folds");
        }
        StrategyRegistry.create(r.strategyId(), r.params()); // parameters must parse
        ParamGrid.expand(r.params(), r.grid());              // grid must be within the cap
    }

    private static Mode mode(Request r) {
        return r.mode() == null ? Mode.SINGLE : r.mode();
    }

    BacktestConfig config(Request r) {
        RiskConfig d = RiskConfig.defaults();
        RiskConfig risk = new RiskConfig(r.capital() != null ? r.capital() : d.capital(),
                r.riskPerTradePct() != null ? r.riskPerTradePct() / 100 : d.riskPerTradePct(),
                r.maxDailyLossPct() != null ? r.maxDailyLossPct() / 100 : d.maxDailyLossPct(),
                r.maxWeeklyLossPct() != null ? r.maxWeeklyLossPct() / 100 : d.maxWeeklyLossPct(),
                r.maxOpenPositions() != null ? r.maxOpenPositions() : d.maxOpenOptions(),
                r.maxOpenPositions() != null ? r.maxOpenPositions() : d.maxOpenEquity(),
                r.maxOpenPositions() != null ? Math.max(d.maxEntriesPerDay(), r.maxOpenPositions()) : d.maxEntriesPerDay(),
                d.maxLotsPerTrade(), d.flattenOnDailyStop(),
                r.maxMonthlyLossPct() != null ? r.maxMonthlyLossPct() / 100 : d.maxMonthlyLossPct(), d.collateralYieldPct());
        return new BacktestConfig(r.strategyId(), r.params() == null ? Map.of() : r.params(), r.from(), r.to(), risk,
                r.slippageTicks() != null ? r.slippageTicks() : 1, r.useRecordedQuotes() == null || r.useRecordedQuotes());
    }

    private void execute(long id, Request r) {
        jdbc.update("UPDATE backtest_runs SET status = 'RUNNING' WHERE id = ?", id);
        try {
            BacktestConfig cfg = config(r);
            SyntheticOptionModel model = new SyntheticOptionModel();
            Map<String, Double> correction = Map.of();
            if (!Boolean.FALSE.equals(r.correctedPricing())) {
                String index = StrategyRegistry.create(cfg.strategyId(), cfg.params()).instruments().stream()
                        .filter(com.stokr.core.market.Instruments::isIndex).findFirst().orElse(null);
                if (index != null) {
                    // Model prices scaled to match NSE closes (measured over the year before and the test range).
                    correction = calibration.corrections(index, cfg.from().minusDays(365), cfg.to());
                    // No stored bhavcopy for this index (e.g. SENSEX on BSE): NIFTY's measured corrections stand in.
                    if (correction.isEmpty() && !"NIFTY".equals(index)) {
                        correction = calibration.corrections("NIFTY", cfg.from().minusDays(365), cfg.to());
                    }
                    if (!correction.isEmpty()) model = model.withCorrection(correction);
                }
            }
            BacktestRunner runner = new BacktestRunner(new CachingBarSource(store), model, CostModel.zerodha2026());
            Map<String, Object> summary = new LinkedHashMap<>();
            if (!correction.isEmpty()) summary.put("pricingCorrection", correction);
            Map<String, Object> result = new LinkedHashMap<>();
            switch (mode(r)) {
                case SINGLE -> {
                    BacktestResult res = runner.run(cfg);
                    MonteCarlo.Summary mc = MonteCarlo.run(res.trades(), MONTE_CARLO_RUNS, id);
                    summarize(summary, res, mc, Validation.gate(res, mc, null, null));
                    result.put("trades", trades(res.trades()));
                    result.put("equity", res.equity());
                }
                case SWEEP -> {
                    List<Map<String, Object>> combos = ParamGrid.expand(cfg.params(), r.grid());
                    Validation.SweepResult sweep = Validation.sweep(runner, cfg, combos);
                    BacktestResult best = runner.run(cfg.withParams(sweep.rows().get(0).params()));
                    MonteCarlo.Summary mc = MonteCarlo.run(best.trades(), MONTE_CARLO_RUNS, id);
                    summarize(summary, best, mc, Validation.gate(best, mc, null, sweep));
                    summary.put("bestParams", sweep.rows().get(0).params());
                    summary.put("profitableSharePct", sweep.profitableSharePct());
                    result.put("rows", sweep.rows());
                    result.put("trades", trades(best.trades()));
                    result.put("equity", best.equity());
                }
                case WALK_FORWARD -> {
                    List<Map<String, Object>> combos = ParamGrid.expand(cfg.params(), r.grid());
                    Validation.WalkForwardResult wf = Validation.walkForward(runner, cfg, combos, r.folds());
                    BacktestResult full = runner.run(cfg);
                    MonteCarlo.Summary mc = MonteCarlo.run(wf.outOfSampleTrades(), MONTE_CARLO_RUNS, id);
                    summarize(summary, full, mc, Validation.gate(full, mc, wf, null));
                    summary.put("outOfSample", wf.outOfSample());
                    result.put("folds", wf.folds());
                    result.put("trades", trades(wf.outOfSampleTrades()));
                    result.put("equity", wf.outOfSampleEquity());
                }
            }
            jdbc.update("UPDATE backtest_runs SET status = 'DONE', summary = ?, result = ?, finished_at = now() WHERE id = ?",
                    write(summary), write(result), id);
        } catch (Exception e) {
            log.warn("backtest {} failed: {}", id, e.getMessage(), e);
            jdbc.update("UPDATE backtest_runs SET status = 'FAILED', error = ?, finished_at = now() WHERE id = ?",
                    String.valueOf(e.getMessage()), id);
        }
    }

    private void summarize(Map<String, Object> s, BacktestResult res, MonteCarlo.Summary mc, Validation.Gate gate) {
        s.put("metrics", res.metrics());
        s.put("monteCarlo", mc);
        s.put("gate", gate);
        s.put("dataQuality", res.dataQuality());
        s.put("tradingDays", res.tradingDays());
        s.put("rejections", res.rejections());
        s.put("notes", res.notes().size() > 50 ? res.notes().subList(0, 50) : res.notes());
        s.put("params", StrategyRegistry.create(res.config().strategyId(), res.config().params()).params());
        s.put("capital", res.config().risk().capital());
    }

    static List<Map<String, Object>> trades(List<ClosedTrade> trades) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (ClosedTrade t : trades) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", t.id());
            m.put("reference", t.reference());
            m.put("legs", t.legs());
            m.put("entryTime", t.entryTime().toString());
            m.put("exitTime", t.exitTime().toString());
            m.put("entryPrices", t.entryPrices());
            m.put("exitPrices", t.exitPrices());
            m.put("grossPnl", Metrics.round(t.grossPnl()));
            m.put("charges", Metrics.round(t.charges()));
            m.put("netPnl", Metrics.round(t.netPnl()));
            m.put("rMultiple", Double.isNaN(t.rMultiple()) ? null : Metrics.round(t.rMultiple()));
            m.put("holdMinutes", t.holdMinutes());
            m.put("entryReason", t.entryReason());
            m.put("exitReason", t.exitReason());
            m.put("estimated", t.estimated());
            m.put("meta", t.meta());
            out.add(m);
        }
        return out;
    }

    public List<Map<String, Object>> list(int limit) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT id, strategy_id, mode, status, request, summary, error, "
                + "created_at, finished_at FROM backtest_runs ORDER BY id DESC LIMIT ?", Math.min(Math.max(limit, 1), 200));
        for (Map<String, Object> r : rows) {
            r.put("request", read((String) r.get("request")));
            Map<String, Object> s = read((String) r.get("summary"));
            Map<String, Object> brief = new LinkedHashMap<>();
            if (s.get("metrics") instanceof Map<?, ?> m) {
                brief.put("netPnl", m.get("netPnl"));
                brief.put("trades", m.get("trades"));
                brief.put("profitFactor", m.get("profitFactor"));
                brief.put("maxDrawdown", m.get("maxDrawdown"));
            }
            if (s.get("gate") instanceof Map<?, ?> g) brief.put("gatePass", g.get("pass"));
            brief.put("dataQuality", s.get("dataQuality"));
            r.put("summary", brief);
        }
        return rows;
    }

    public Map<String, Object> get(long id) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT id, strategy_id, mode, status, request, summary, result, error, "
                + "created_at, finished_at FROM backtest_runs WHERE id = ?", id);
        if (rows.isEmpty()) throw new IllegalArgumentException("Backtest " + id + " not found");
        Map<String, Object> r = rows.get(0);
        r.put("request", read((String) r.get("request")));
        r.put("summary", read((String) r.get("summary")));
        r.put("result", read((String) r.get("result")));
        return r;
    }

    public void delete(long id) {
        jdbc.update("DELETE FROM backtest_runs WHERE id = ? AND status IN ('DONE', 'FAILED')", id);
    }

    private String write(Object o) {
        try {
            return json.writeValueAsString(o);
        } catch (Exception e) {
            throw new IllegalStateException("Cannot serialise: " + e.getMessage(), e);
        }
    }

    private Map<String, Object> read(String s) {
        if (s == null) return new LinkedHashMap<>();
        try {
            return json.readValue(s, new TypeReference<LinkedHashMap<String, Object>>() {});
        } catch (Exception e) {
            return new LinkedHashMap<>();
        }
    }

    @PreDestroy
    void stop() {
        worker.shutdownNow();
    }
}
