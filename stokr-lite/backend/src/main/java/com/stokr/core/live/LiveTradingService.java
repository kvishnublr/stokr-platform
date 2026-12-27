package com.stokr.core.live;

import com.stokr.core.cost.CostModel;
import com.stokr.core.data.KiteHistoricalClient;
import com.stokr.core.data.KiteQuoteClient;
import com.stokr.core.data.MarketDataStore;
import com.stokr.core.engine.FillModel;
import com.stokr.core.engine.OpenTrade;
import com.stokr.core.engine.TradingEngine;
import com.stokr.core.market.ExpiryCalendar;
import com.stokr.core.market.Instruments;
import com.stokr.core.market.NfoSymbols;
import com.stokr.core.market.SyntheticOptionModel;
import com.stokr.core.model.Bar;
import com.stokr.core.model.Contract;
import com.stokr.core.model.Leg;
import com.stokr.core.model.OptionType;
import com.stokr.core.model.Quote;
import com.stokr.core.risk.RiskConfig;
import com.stokr.core.risk.RiskManager;
import com.stokr.core.strategy.Strategy;
import com.stokr.core.strategy.StrategyRegistry;
import com.stokr.marketdata.MarketCalendar;
import com.stokr.risk.KillSwitchService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.DayOfWeek;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.temporal.ChronoUnit;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Runs the enabled strategies live in PAPER mode, once a minute during market hours, through the
 * same {@link TradingEngine} the backtester uses. Fills are simulated at the real bid/ask; no broker
 * orders are placed. Records the NIFTY option chain every minute for exact backtests later.
 *
 * <p>If index bars or quotes go stale, new entries are blocked and an alert is logged; exits keep
 * running on the best available price.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class LiveTradingService {

    static final LocalTime FIRST_STEP = LocalTime.of(9, 16);
    static final LocalTime LAST_STEP = LocalTime.of(15, 30);
    static final int CHAIN_STRIKES_EACH_SIDE = 12;
    static final long MAX_BAR_AGE_MINUTES = 3;
    static final int MAX_ON_DEMAND_FETCHES = 10;
    static final String UNDERLYING = "NIFTY";

    private final KiteHistoricalClient history;
    private final KiteQuoteClient quoteClient;
    private final MarketDataStore store;
    private final LiveTradeStore tradeStore;
    private final CoreSettings settings;
    private final KillSwitchService killSwitch;
    private final JdbcTemplate jdbc;
    private final com.fasterxml.jackson.databind.ObjectMapper json;

    @Value("${stokr.core.live.enabled:true}")
    private boolean liveEnabled;
    @Value("${stokr.core.recorder.enabled:true}")
    private boolean recorderEnabled;
    @Value("${stokr.core.recorder.retention-days:120}")
    private int recorderRetentionDays;

    private final SyntheticOptionModel model = new SyntheticOptionModel();
    private final CostModel costs = CostModel.zerodha2026();
    private final ExpiryCalendar calendar = new ExpiryCalendar(d ->
            d.getDayOfWeek() != DayOfWeek.SATURDAY && d.getDayOfWeek() != DayOfWeek.SUNDAY && MarketCalendar.isTradingDay(d));
    private final Map<String, List<Bar>> dailyCache = new ConcurrentHashMap<>();

    private TradingEngine engine;
    private long engineVersion = -1;
    private LocalDate engineDay;
    private volatile Map<String, Object> status = Map.of("state", "NOT_STARTED");
    /** Today's closed NIFTY / VIX minute bars and the strategies' latest decisions, for the cockpit. */
    private volatile List<Bar> lastNiftyBars = List.of();
    private volatile double[] lastVix = {Double.NaN, Double.NaN};
    private volatile Map<String, Map<String, Object>> lastDecisions = Map.of();

    public Map<String, Object> status() {
        LocalDate today = LocalDate.now(MarketCalendar.IST);
        Map<String, Object> s = new LinkedHashMap<>(status);
        s.putIfAbsent("mode", "PAPER");
        s.put("killSwitch", killSwitch.isActive());
        s.put("enabledStrategies", settings.strategies().stream()
                .filter(CoreSettings.StrategySetting::enabled)
                .map(st -> Map.of("id", st.strategyId(), "params", st.params()))
                .toList());
        try {
            s.put("month", monthSummary(today));
            s.put("risk", riskSummary(today));
        } catch (Exception e) {
            log.warn("month/risk summary failed: {}", e.getMessage());
        }
        s.put("recentEvents", tradeStore.recentEvents());
        return s;
    }

    /** Daily, weekly, and monthly P&L plus remaining risk budget so the UI shows any active lockouts. */
    Map<String, Object> riskSummary(LocalDate today) {
        RiskConfig cfg = settings.risk();
        RiskManager rm;
        List<OpenTrade> open;
        if (engine != null && today.equals(engineDay)) {
            rm = engine.risk();
            open = engine.openTrades();
        } else {
            rm = new RiskManager(cfg);
            seedRealizedFromDb(rm, today);
            open = tradeStore.loadOpen();
        }
        double room = rm.monthlyRoom(today, open);
        double budget = Math.min(cfg.riskPerTrade(), room);
        double reserved = open.stream().mapToDouble(t -> Math.max(0, t.riskRupees)).sum();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("capital", Math.round(cfg.capital()));
        m.put("riskPerTrade", Math.round(cfg.riskPerTrade()));
        m.put("maxDailyLoss", Math.round(cfg.maxDailyLoss()));
        m.put("maxWeeklyLoss", Math.round(cfg.maxWeeklyLoss()));
        m.put("maxMonthlyLoss", Math.round(cfg.maxMonthlyLoss()));
        m.put("dayPnl", Math.round(rm.dayPnl(today, open)));
        m.put("weekPnl", Math.round(rm.weekPnl(today, open)));
        m.put("monthPnl", Math.round(rm.monthPnl(today, open)));
        m.put("monthlyRoom", Math.round(room));
        m.put("tradeBudget", Math.round(budget));
        m.put("openReserved", Math.round(reserved));
        m.put("halted", rm.haltedOn(today));
        m.put("haltReason", rm.haltReason());
        return m;
    }

    /** This month: paper trading P&L (closed + open), collateral yield accrued, and the monthly loss limit used. */
    Map<String, Object> monthSummary(LocalDate today) {
        RiskConfig risk = settings.risk();
        LocalDate first = today.withDayOfMonth(1);
        // From the stored rows (not the engine) so the status page never waits on a running step.
        Double v = jdbc.queryForObject("SELECT coalesce(sum(current_pnl), 0) FROM live_positions WHERE engine_trade_id IS NOT NULL "
                + "AND (status = 'OPEN' OR (status = 'CLOSED' AND exited_at >= ?))", Double.class,
                java.sql.Timestamp.valueOf(first.atStartOfDay()));
        double trading = v == null ? 0 : v;
        double floor = risk.collateralYield(today.toEpochDay() - first.toEpochDay() + 1);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("month", first.toString().substring(0, 7));
        m.put("tradingPnl", Math.round(trading));
        m.put("collateralYield", Math.round(floor));
        m.put("total", Math.round(trading + floor));
        m.put("capital", Math.round(risk.capital()));
        m.put("monthlyLossLimit", Math.round(risk.maxMonthlyLoss()));
        m.put("limitUsedPct", trading >= 0 ? 0 : Math.round(-trading / risk.maxMonthlyLoss() * 100));
        m.put("collateralYieldPctPerYear", risk.collateralYieldPct() * 100);
        return m;
    }

    public List<Bar> lastNiftyBars() { return lastNiftyBars; }

    public double[] lastVix() { return lastVix.clone(); }

    public Map<String, Map<String, Object>> lastDecisions() { return lastDecisions; }

    public ExpiryCalendar calendar() { return calendar; }

    /** Keeps the latest decision per underlying and stores one row per day (the last state of the day wins). */
    private void recordDecisions(LocalDate today) {
        Map<String, Map<String, Object>> all = new LinkedHashMap<>();
        for (Strategy s : engine.strategies()) {
            if (s instanceof com.stokr.core.strategy.Explainable x) all.putAll(x.decisions());
        }
        lastDecisions = all;
        for (var e : all.entrySet()) {
            Map<String, Object> d = e.getValue();
            if ("NOT_TODAY".equals(d.get("status"))) continue;
            try {
                jdbc.update("INSERT INTO condor_decisions (day, underlying, status, reason, info, updated_at) VALUES (?, ?, ?, ?, ?, now()) "
                                + "ON CONFLICT (day, underlying) DO UPDATE SET status = EXCLUDED.status, reason = EXCLUDED.reason, "
                                + "info = EXCLUDED.info, updated_at = now()",
                        java.sql.Date.valueOf(today), e.getKey(), d.get("status"), d.get("reason"), json.writeValueAsString(d));
            } catch (Exception ex) {
                log.warn("could not store the condor decision: {}", ex.getMessage());
            }
        }
    }

    public synchronized List<OpenTrade> openTrades() {
        return engine == null ? tradeStore.loadOpen() : engine.openTrades();
    }

    /** Runs a few seconds after each minute so the previous 1-minute bar is final. */
    @Scheduled(cron = "5 * 9-15 * * MON-FRI", zone = "Asia/Kolkata")
    public synchronized void onMinute() {
        LocalDateTime now = LocalDateTime.now(MarketCalendar.IST).truncatedTo(ChronoUnit.MINUTES);
        LocalDate today = now.toLocalDate();
        if (!liveEnabled || !MarketCalendar.isTradingDay(today)) return;
        if (now.toLocalTime().isBefore(FIRST_STEP) || now.toLocalTime().isAfter(LAST_STEP)) return;
        try {
            step(now);
        } catch (Exception e) {
            log.error("core live step failed at {}: {}", now, e.getMessage(), e);
            setStatus("ERROR", now, "Step failed: " + e.getMessage(), null);
        }
    }

    void step(LocalDateTime now) {
        LocalDate today = now.toLocalDate();
        ensureEngine(today);
        tradeStore.setCalendar(calendar);
        onDemandThisStep.set(0);

        // 1. NIFTY and VIX bars (only bars that have closed).
        List<String> problems = new ArrayList<>();
        List<Bar> bars = closedBars(Instruments.barSymbol(UNDERLYING), today, now);
        if (bars.isEmpty() || Duration.between(bars.get(bars.size() - 1).time(), now).toMinutes() > MAX_BAR_AGE_MINUTES) {
            problems.add("No fresh " + UNDERLYING + " bars");
        }
        List<Bar> vixBars = closedBars(Instruments.VIX, today, now);
        double vix = vixBars.isEmpty() ? Double.NaN : vixBars.get(vixBars.size() - 1).close();
        List<Bar> vixDaily = dailyHistory(Instruments.VIX, today);
        double vixPrev = vixDaily.isEmpty() ? Double.NaN : vixDaily.get(vixDaily.size() - 1).close();

        // 2. One batched quote request: the option chain around the money, plus legs of open trades.
        Map<String, String> instrumentToKey = new HashMap<>();
        Map<String, Contract> chain = new HashMap<>();
        if (!bars.isEmpty()) {
            int atm = Instruments.atmStrike(UNDERLYING, bars.get(bars.size() - 1).close());
            int step = Instruments.strikeStep(UNDERLYING);
            boolean hasMonthly = engine.strategies().stream().anyMatch(s -> "MONTHLY_CREDIT_SPREAD".equals(s.id()));
            boolean hasStrangle = engine.strategies().stream().anyMatch(s -> "DELTA_STRANGLE".equals(s.id()));
            LocalDate e0 = calendar.nearest(UNDERLYING, today);
            LocalDate e1 = calendar.nearest(UNDERLYING, e0.plusDays(1));
            Map<LocalDate, Integer> expiryWidth = new LinkedHashMap<>();
            int weeklyWidth = (hasStrangle || hasMonthly) ? 20 : CHAIN_STRIKES_EACH_SIDE;
            expiryWidth.put(e0, weeklyWidth);
            expiryWidth.put(e1, CHAIN_STRIKES_EACH_SIDE);
            if (hasMonthly) {
                LocalDate m0 = calendar.monthly(UNDERLYING, today);
                expiryWidth.merge(m0, 26, Math::max);
                if (java.time.temporal.ChronoUnit.DAYS.between(today, m0) < 15) {
                    expiryWidth.merge(calendar.monthly(UNDERLYING, m0.plusDays(1)), 24, Math::max);
                }
            }
            for (var entry : expiryWidth.entrySet()) {
                LocalDate e = entry.getKey();
                int width = entry.getValue();
                for (int k = -width; k <= width; k++) {
                    for (OptionType t : OptionType.values()) {
                        Contract c = new Contract(UNDERLYING, e, atm + k * step, t);
                        String inst = NfoSymbols.instrument(c, calendar);
                        instrumentToKey.put(inst, c.key());
                        chain.put(inst, c);
                    }
                }
            }
        }
        for (OpenTrade t : engine.openTrades()) {
            for (Leg l : t.legs) instrumentToKey.put(NfoSymbols.instrument(l.contract(), calendar), l.contract().key());
        }
        Map<String, Quote> quotes = new ConcurrentHashMap<>();
        Map<String, KiteQuoteClient.Raw> raw = Map.of();
        try {
            raw = quoteClient.quotes(instrumentToKey.keySet());
            if (!instrumentToKey.isEmpty() && raw.isEmpty()) {
                problems.add("Kite returned no quotes for " + instrumentToKey.size() + " instruments");
            }
            raw.forEach((inst, r) -> {
                String key = instrumentToKey.get(inst);
                if (key != null) quotes.put(key, r.toQuote(now));
            });
        } catch (Exception e) {
            problems.add("Quote fetch failed: " + e.getMessage());
        }
        if (recorderEnabled && !raw.isEmpty()) record(now, raw, chain);

        // 3. Entries only on healthy data and with the kill switch off; exits always run.
        String dataProblem = problems.isEmpty() ? null : String.join("; ", problems);
        String block = dataProblem != null ? "Data not healthy: " + dataProblem
                : killSwitch.isActive() ? "Kill switch is active" : null;
        engine.blockEntries(block);
        if (dataProblem != null) log.error("CORE_DATA_UNHEALTHY at {}: {} (entries blocked, exits continue)", now, dataProblem);

        LiveMarketView view = new LiveMarketView(now, Map.of(UNDERLYING, bars), i -> dailyHistory(i, today), vix, vixPrev,
                quotes, key -> fetchOne(key, now), calendar, model);
        engine.step(view);
        lastNiftyBars = List.copyOf(bars);
        lastVix = new double[]{vix, vixPrev};
        recordDecisions(today);
        setStatus(block == null ? "RUNNING" : "ENTRIES_BLOCKED", now, block, view);
    }

    private final java.util.concurrent.atomic.AtomicInteger onDemandThisStep = new java.util.concurrent.atomic.AtomicInteger();

    /** A quote missing from the prefetched chain (at most a few per step; Kite allows ~1 quote request a second). */
    private Quote fetchOne(String key, LocalDateTime now) {
        if (onDemandThisStep.incrementAndGet() > MAX_ON_DEMAND_FETCHES) return null;
        String[] p = key.split("\\|");
        String inst = NfoSymbols.instrument(new Contract(p[0], LocalDate.parse(p[1]), Integer.parseInt(p[2]), OptionType.valueOf(p[3])), calendar);
        try {
            Thread.sleep(1000);
            KiteQuoteClient.Raw r = quoteClient.quotes(List.of(inst)).get(inst);
            return r == null ? null : r.toQuote(now);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (Exception e) {
            return null;
        }
    }

    private List<Bar> closedBars(String symbol, LocalDate today, LocalDateTime now) {
        try {
            List<Bar> all = history.fetch(symbol, "minute", today, today);
            List<Bar> closed = new ArrayList<>();
            for (Bar b : all) if (b.time().isBefore(now)) closed.add(b);
            return closed;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return List.of();
        } catch (Exception e) {
            log.warn("could not fetch today's bars for {}: {}", symbol, e.getMessage());
            return List.of();
        }
    }

    private List<Bar> dailyHistory(String instrument, LocalDate today) {
        String sym = Instruments.barSymbol(instrument);
        return dailyCache.computeIfAbsent(today + "|" + sym, k -> store.dailyBars(sym, today.minusDays(400), today.minusDays(1)));
    }

    private void record(LocalDateTime now, Map<String, KiteQuoteClient.Raw> raw, Map<String, Contract> chain) {
        List<MarketDataStore.SnapshotRow> rows = new ArrayList<>();
        chain.forEach((inst, c) -> {
            KiteQuoteClient.Raw r = raw.get(inst);
            if (r != null && r.ltp() > 0) rows.add(new MarketDataStore.SnapshotRow(now, c, r.bid(), r.ask(), r.ltp(), r.volume(), r.oi()));
        });
        try {
            store.saveSnapshots(rows);
        } catch (Exception e) {
            log.warn("option chain recording failed: {}", e.getMessage());
        }
    }

    /** Builds (or rebuilds after a settings change / new day) the engine and resumes open trades. */
    private void ensureEngine(LocalDate today) {
        if (engine != null && engineVersion == settings.version() && today.equals(engineDay)) return;
        List<Strategy> strategies = new ArrayList<>();
        for (CoreSettings.StrategySetting s : settings.strategies()) {
            if (s.enabled()) strategies.add(StrategyRegistry.create(s.strategyId(), s.params()));
        }
        RiskManager risk = new RiskManager(settings.risk());
        TradingEngine e = new TradingEngine(strategies, risk, costs, FillModel.live(), tradeStore,
                () -> "LV-" + UUID.randomUUID());
        for (OpenTrade t : tradeStore.loadOpen()) e.restore(t);
        seedToday(e, risk, today);
        engine = e;
        engineVersion = settings.version();
        engineDay = today;
        dailyCache.keySet().removeIf(k -> !k.startsWith(today.toString()));
        log.info("core live engine ready: {} strategies, {} open trades", strategies.size(), e.openTrades().size());
    }

    /** Restores this week's and month's realized P&L and today's entries so limits survive a restart. */
    private void seedToday(TradingEngine e, RiskManager risk, LocalDate today) {
        seedRealizedFromDb(risk, today);
        jdbc.query("SELECT strategy_type, underlying FROM live_positions WHERE engine_trade_id IS NOT NULL AND entered_at >= ?",
                rs -> { e.seedEntry(today, rs.getString("strategy_type"), rs.getString("underlying")); },
                java.sql.Timestamp.valueOf(today.atStartOfDay()));
    }

    private void seedRealizedFromDb(RiskManager risk, LocalDate today) {
        LocalDate monday = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
        LocalDate first = today.withDayOfMonth(1);
        LocalDate since = monday.isBefore(first) ? monday : first; // weekly and monthly loss limits
        jdbc.query("SELECT exited_at::date AS d, sum(current_pnl) AS pnl FROM live_positions WHERE engine_trade_id IS NOT NULL "
                        + "AND status = 'CLOSED' AND exited_at >= ? GROUP BY exited_at::date",
                rs -> { risk.seedRealized(rs.getDate("d").toLocalDate(), rs.getDouble("pnl")); },
                java.sql.Timestamp.valueOf(since.atStartOfDay()));
    }

    /** Old-retention cleanup for recorded quotes. */
    @Scheduled(cron = "0 10 18 * * *", zone = "Asia/Kolkata")
    public void pruneRecordings() {
        int n = store.deleteSnapshotsBefore(LocalDate.now(MarketCalendar.IST).minusDays(recorderRetentionDays));
        if (n > 0) log.info("pruned {} recorded option quotes older than {} days", n, recorderRetentionDays);
    }

    private void setStatus(String state, LocalDateTime at, String problem, LiveMarketView view) {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("state", state);
        s.put("lastStepAt", at.toString());
        s.put("mode", "PAPER");
        s.put("problem", problem);
        s.put("strategies", engine == null ? List.of() : engine.strategies().stream().map(Strategy::id).toList());
        s.put("openTrades", engine == null ? 0 : engine.openTrades().size());
        s.put("syntheticQuotesUsed", view == null ? 0 : view.syntheticQuotes);
        status = s;
    }
}
