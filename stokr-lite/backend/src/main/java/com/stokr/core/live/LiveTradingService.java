package com.stokr.core.live;

import com.stokr.arbitrage.OptionChainService;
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
 * Runs the enabled core strategies live in PAPER mode, once a minute during market hours, through
 * the same {@link TradingEngine} the backtester uses. Fills are simulated at the real bid/ask;
 * no broker orders are placed. Records the option chain every minute for future exact backtests.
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
    static final LocalTime DAILY_STEP = LocalTime.of(15, 25);
    static final int CHAIN_STRIKES_EACH_SIDE = 12;
    static final long MAX_BAR_AGE_MINUTES = 3;
    static final int MAX_ON_DEMAND_FETCHES = 10;
    static final List<String> OPTION_UNDERLYINGS = List.of("NIFTY", "BANKNIFTY", "SENSEX");

    /** Broker-loaded lot size when available, otherwise the current exchange lot (never the stale legacy table). */
    static int lotSize(String underlying) {
        int loaded = OptionChainService.loadedLotSize(underlying);
        return loaded > 0 ? loaded : Instruments.defaultLotSize(underlying);
    }

    private final KiteHistoricalClient history;
    private final KiteQuoteClient quoteClient;
    private final MarketDataStore store;
    private final LiveTradeStore tradeStore;
    private final CoreSettings settings;
    private final KillSwitchService killSwitch;
    private final JdbcTemplate jdbc;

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

    public Map<String, Object> status() {
        Map<String, Object> s = new LinkedHashMap<>(status);
        try {
            s.put("month", monthSummary(LocalDate.now(MarketCalendar.IST)));
        } catch (Exception e) {
            log.warn("month summary failed: {}", e.getMessage());
        }
        s.put("unmanagedOpenPositions", tradeStore.unmanagedOpen());
        s.put("recentEvents", tradeStore.recentEvents());
        return s;
    }

    /** This month: paper trading P&L (closed + open), collateral yield accrued, and the monthly loss limit used. */
    Map<String, Object> monthSummary(LocalDate today) {
        RiskConfig risk = settings.risk();
        LocalDate first = today.withDayOfMonth(1);
        // From the stored rows (not the engine) so the status page never waits on a running step.
        double trading = 0;
        for (String table : List.of("live_positions", "cash_positions")) {
            Double v = jdbc.queryForObject("SELECT coalesce(sum(current_pnl), 0) FROM " + table
                    + " WHERE engine_trade_id IS NOT NULL AND (status = 'OPEN' OR (status = 'CLOSED' AND exited_at >= ?))",
                    Double.class, java.sql.Timestamp.valueOf(first.atStartOfDay()));
            trading += v == null ? 0 : v;
        }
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

        // 1. Index and VIX bars (only bars that have closed).
        Map<String, List<Bar>> todayBars = new HashMap<>();
        List<String> problems = new ArrayList<>();
        for (String u : OPTION_UNDERLYINGS) {
            List<Bar> bars = closedBars(Instruments.barSymbol(u), today, now);
            todayBars.put(u, bars);
            boolean stale = bars.isEmpty() || Duration.between(bars.get(bars.size() - 1).time(), now).toMinutes() > MAX_BAR_AGE_MINUTES;
            // Only an underlying an enabled strategy trades blocks entries; the rest are recorded when available.
            if (stale && traded(u)) problems.add("No fresh " + u + " bars");
            else if (stale) log.debug("no fresh {} bars (recording only)", u);
        }
        List<Bar> vixBars = closedBars(Instruments.VIX, today, now);
        double vix = vixBars.isEmpty() ? Double.NaN : vixBars.get(vixBars.size() - 1).close();
        List<Bar> vixDaily = dailyHistory(Instruments.VIX, today);
        double vixPrev = vixDaily.isEmpty() ? Double.NaN : vixDaily.get(vixDaily.size() - 1).close();

        // 2. One batched quote request: option chains, legs of open trades, and the cash universe at the daily step.
        boolean dailyStep = !now.toLocalTime().isBefore(DAILY_STEP) && now.toLocalTime().isBefore(DAILY_STEP.plusMinutes(1));
        Map<String, String> instrumentToKey = new HashMap<>();
        Map<String, Contract> chain = new HashMap<>();
        for (String u : OPTION_UNDERLYINGS) {
            List<Bar> b = todayBars.get(u);
            if (b.isEmpty()) continue;
            int atm = Instruments.atmStrike(u, b.get(b.size() - 1).close());
            int step = Instruments.strikeStep(u);
            LocalDate e0 = calendar.nearest(u, today);
            for (LocalDate e : new LinkedHashSet<>(List.of(e0, calendar.nearest(u, e0.plusDays(1))))) {
                for (int k = -CHAIN_STRIKES_EACH_SIDE; k <= CHAIN_STRIKES_EACH_SIDE; k++) {
                    for (OptionType t : OptionType.values()) {
                        Contract c = new Contract(u, e, atm + k * step, t);
                        String inst = NfoSymbols.instrument(c, calendar);
                        instrumentToKey.put(inst, c.key());
                        chain.put(inst, c);
                    }
                }
            }
        }
        for (OpenTrade t : engine.openTrades()) {
            for (Leg l : t.legs) addLeg(l, instrumentToKey);
        }
        List<Strategy> dailyStrategies = engine.strategies().stream().filter(s -> s.frequency() == Strategy.Frequency.DAILY).toList();
        if (dailyStep) {
            for (Strategy s : dailyStrategies) {
                for (String sym : s.instruments()) instrumentToKey.put("NSE:" + sym, "EQ|" + sym);
            }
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

        Map<String, List<Bar>> stepBars = new HashMap<>(todayBars);
        int[] onDemand = {0};
        LiveMarketView view = new LiveMarketView(now, stepBars, i -> dailyHistory(i, today), vix, vixPrev, quotes,
                key -> fetchOne(key, now, onDemand), calendar, model, LiveTradingService::lotSize);
        engine.step(view, Strategy.Frequency.MINUTE);

        if (dailyStep && !dailyStrategies.isEmpty()) {
            for (Strategy s : dailyStrategies) {
                for (String sym : s.instruments()) {
                    KiteQuoteClient.Raw r = raw.get("NSE:" + sym);
                    if (r != null && r.ltp() > 0) {
                        stepBars.put(sym, List.of(new Bar(today.atStartOfDay(), r.open(), r.high(), r.low(), r.ltp(), r.volume())));
                    }
                }
            }
            // Daily strategies compare against the index's own daily bar for today.
            List<Bar> nifty = todayBars.get("NIFTY");
            if (!nifty.isEmpty()) stepBars.put("NIFTY", List.of(dayBar(today, nifty)));
            engine.step(view, Strategy.Frequency.DAILY);
        }
        setStatus(block == null ? "RUNNING" : "ENTRIES_BLOCKED", now, block, view);
    }

    private void addLeg(Leg l, Map<String, String> instrumentToKey) {
        if (l.isOption()) instrumentToKey.put(NfoSymbols.instrument(l.contract(), calendar), l.contract().key());
        else instrumentToKey.put("NSE:" + l.equitySymbol(), "EQ|" + l.equitySymbol());
    }

    private Quote fetchOne(String key, LocalDateTime now, int[] budget) {
        if (budget[0]++ >= MAX_ON_DEMAND_FETCHES) return null;
        try {
            Thread.sleep(1000); // Kite allows ~1 quote request per second
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
        String inst;
        if (key.startsWith("EQ|")) {
            inst = "NSE:" + key.substring(3);
        } else {
            String[] p = key.split("\\|");
            inst = NfoSymbols.instrument(new Contract(p[0], LocalDate.parse(p[1]), Integer.parseInt(p[2]), OptionType.valueOf(p[3])), calendar);
        }
        try {
            KiteQuoteClient.Raw r = quoteClient.quotes(List.of(inst)).get(inst);
            return r == null ? null : r.toQuote(now);
        } catch (Exception e) {
            return null;
        }
    }

    private boolean traded(String underlying) {
        return engine != null && engine.strategies().stream().anyMatch(st -> st.instruments().contains(underlying));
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
        String sym = Instruments.isIndex(instrument) ? Instruments.barSymbol(instrument) : instrument;
        return dailyCache.computeIfAbsent(today + "|" + sym, k -> store.dailyBars(sym, today.minusDays(400), today.minusDays(1)));
    }

    private static Bar dayBar(LocalDate day, List<Bar> minutes) {
        double h = Double.NEGATIVE_INFINITY, l = Double.POSITIVE_INFINITY;
        for (Bar b : minutes) {
            h = Math.max(h, b.high());
            l = Math.min(l, b.low());
        }
        return new Bar(day.atStartOfDay(), minutes.get(0).open(), h, l, minutes.get(minutes.size() - 1).close(), 0);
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

    /** Restores this week's realized P&L and today's entries so loss limits and once-a-day rules survive a restart. */
    private void seedToday(TradingEngine e, RiskManager risk, LocalDate today) {
        LocalDate monday = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
        LocalDate first = today.withDayOfMonth(1);
        LocalDate since = monday.isBefore(first) ? monday : first; // weekly and monthly loss limits
        String closedSql = "SELECT exited_at::date AS d, sum(current_pnl) AS pnl FROM %s WHERE engine_trade_id IS NOT NULL "
                + "AND status = 'CLOSED' AND exited_at >= ? GROUP BY exited_at::date";
        for (String table : List.of("live_positions", "cash_positions")) {
            jdbc.query(String.format(closedSql, table), rs -> {
                risk.seedRealized(rs.getDate("d").toLocalDate(), rs.getDouble("pnl"));
            }, java.sql.Timestamp.valueOf(since.atStartOfDay()));
        }
        String entriesSql = "SELECT strategy_type, %s AS ref FROM %s WHERE engine_trade_id IS NOT NULL AND entered_at >= ?";
        for (String[] t : List.of(new String[]{"underlying", "live_positions"}, new String[]{"symbol", "cash_positions"})) {
            jdbc.query(String.format(entriesSql, t[0], t[1]), rs -> {
                e.seedEntry(today, rs.getString("strategy_type"), rs.getString("ref"));
            }, java.sql.Timestamp.valueOf(today.atStartOfDay()));
        }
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
