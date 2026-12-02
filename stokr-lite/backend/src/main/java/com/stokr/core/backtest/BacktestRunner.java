package com.stokr.core.backtest;

import com.stokr.core.cost.CostModel;
import com.stokr.core.engine.ClosedTrade;
import com.stokr.core.engine.FillModel;
import com.stokr.core.engine.OpenTrade;
import com.stokr.core.engine.TradeListener;
import com.stokr.core.engine.TradePlan;
import com.stokr.core.engine.TradingEngine;
import com.stokr.core.market.ExpiryCalendar;
import com.stokr.core.market.Instruments;
import com.stokr.core.market.SyntheticOptionModel;
import com.stokr.core.model.Bar;
import com.stokr.core.model.Quote;
import com.stokr.core.risk.RiskManager;
import com.stokr.core.strategy.Strategy;
import com.stokr.core.strategy.StrategyRegistry;
import com.stokr.marketdata.MarketCalendar;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Replays history through the same {@link TradingEngine} and strategy code used live.
 * Intraday strategies step once per 1-minute bar; daily strategies once per day near the close.
 */
public final class BacktestRunner {

    /** Daily history loaded before the test window so indicators (ATR, 50-day average) are warm. */
    private static final int WARMUP_CALENDAR_DAYS = 330;
    private static final LocalTime DAILY_DECISION = LocalTime.of(15, 25);
    private static final int MAX_NOTES = 300;

    private final BarSource data;
    private final SyntheticOptionModel model;
    private final CostModel costs;

    public BacktestRunner(BarSource data, SyntheticOptionModel model, CostModel costs) {
        this.data = data;
        this.model = model;
        this.costs = costs;
    }

    public BacktestResult run(BacktestConfig cfg) {
        Strategy strategy = StrategyRegistry.create(cfg.strategyId(), cfg.params());
        boolean minute = strategy.frequency() == Strategy.Frequency.MINUTE;

        Collector collector = new Collector();
        RiskManager risk = new RiskManager(cfg.risk());
        AtomicLong seq = new AtomicLong();
        TradingEngine engine = new TradingEngine(List.of(strategy), risk, costs,
                new FillModel(cfg.slippageTicks(), 0.05, true), collector, () -> "BT-" + seq.incrementAndGet());

        Set<String> instruments = new LinkedHashSet<>(strategy.instruments());
        instruments.add("NIFTY"); // regime / reference index
        Map<String, List<Bar>> daily = new HashMap<>();
        LocalDate warmFrom = cfg.from().minusDays(WARMUP_CALENDAR_DAYS);
        for (String i : instruments) daily.put(i, data.dailyBars(Instruments.barSymbol(i), warmFrom, cfg.to()));
        List<Bar> vixDaily = data.dailyBars(Instruments.VIX, warmFrom, cfg.to());

        String reference = minute ? strategy.instruments().get(0) : "NIFTY";
        TreeSet<LocalDate> days = new TreeSet<>();
        for (Bar b : daily.get(reference)) {
            LocalDate d = b.time().toLocalDate();
            if (!d.isBefore(cfg.from()) && !d.isAfter(cfg.to())) days.add(d);
        }
        Set<LocalDate> dataDays = new TreeSet<>();
        for (Bar b : daily.get(reference)) dataDays.add(b.time().toLocalDate());
        LocalDate lastDataDay = dataDays.isEmpty() ? cfg.to() : ((TreeSet<LocalDate>) dataDays).last();
        ExpiryCalendar cal = new ExpiryCalendar(d -> d.isAfter(lastDataDay)
                ? d.getDayOfWeek() != DayOfWeek.SATURDAY && d.getDayOfWeek() != DayOfWeek.SUNDAY && MarketCalendar.isTradingDay(d)
                : dataDays.contains(d));

        List<BacktestResult.EquityPoint> equity = new ArrayList<>();
        double capital = cfg.risk().capital();
        double peak = capital;
        double prevEquity = capital;
        int synthetic = 0, recorded = 0, daysRun = 0;
        HistoricalMarketView last = null;

        for (LocalDate day : days) {
            Map<String, List<Bar>> history = new HashMap<>();
            for (String i : instruments) history.put(i, before(daily.get(i), day));
            history.put(Instruments.VIX, before(vixDaily, day)); // India VIX daily history for strategies
            double vixPrev = lastClose(before(vixDaily, day));

            HistoricalMarketView view;
            if (minute) {
                Map<String, List<Bar>> today = new HashMap<>();
                LocalDateTime open = day.atTime(9, 15), close = day.atTime(15, 30);
                for (String u : strategy.instruments()) today.put(u, data.minuteBars(Instruments.barSymbol(u), open, close));
                List<Bar> vixToday = data.minuteBars(Instruments.VIX, open, close);
                Map<LocalDateTime, Map<String, Quote>> rec = new HashMap<>();
                if (cfg.useRecordedQuotes()) {
                    for (String u : strategy.instruments()) {
                        data.recordedQuotes(u, day).forEach((t, q) -> rec.computeIfAbsent(t, k -> new HashMap<>()).putAll(q));
                    }
                }
                List<Bar> timeline = today.getOrDefault(reference, List.of());
                if (timeline.isEmpty()) continue;
                view = new HistoricalMarketView(day, today, history, vixToday, vixPrev, rec, cal, model, Map.of(),
                        false, 0.0005);
                for (Bar b : timeline) {
                    view.advanceTo(b.time().plusMinutes(1));
                    engine.step(view, Strategy.Frequency.MINUTE);
                }
            } else {
                Map<String, List<Bar>> today = new HashMap<>();
                for (String i : instruments) {
                    Bar b = on(daily.get(i), day);
                    today.put(i, b == null ? List.of() : List.of(b));
                }
                Bar vixBar = on(vixDaily, day);
                // Real end-of-day option prices (bhavcopy) when stored; the model fills any gaps.
                Map<LocalDateTime, Map<String, Quote>> eod = new HashMap<>();
                if (cfg.useRecordedQuotes()) {
                    Map<String, Quote> q = new HashMap<>();
                    for (String u : strategy.instruments()) {
                        if (Instruments.isIndex(u)) q.putAll(data.eodOptionQuotes(u, day));
                    }
                    if (!q.isEmpty()) eod.put(day.atTime(DAILY_DECISION), q);
                }
                view = new HistoricalMarketView(day, today, history, vixBar == null ? List.of() : List.of(vixBar),
                        vixPrev, eod, cal, model, Map.of(), true, 0.0005);
                view.advanceTo(day.atTime(DAILY_DECISION));
                engine.step(view, Strategy.Frequency.DAILY);
            }
            daysRun++;
            synthetic += view.syntheticQuotes;
            recorded += view.recordedQuotesUsed;
            last = view;

            double openPnl = engine.openTrades().stream().mapToDouble(t -> t.lastPnl).sum();
            double eq = capital + collector.realized + openPnl;
            peak = Math.max(peak, eq);
            equity.add(new BacktestResult.EquityPoint(day, round(eq), round(eq - prevEquity), round(eq - peak)));
            prevEquity = eq;
        }
        if (last != null && !engine.openTrades().isEmpty()) {
            engine.closeAll(last, "END_OF_TEST");
            double eq = capital + collector.realized;
            peak = Math.max(peak, eq);
            BacktestResult.EquityPoint lastPoint = equity.remove(equity.size() - 1);
            equity.add(new BacktestResult.EquityPoint(lastPoint.date(), round(eq),
                    round(lastPoint.dayPnl() + eq - lastPoint.equity()), round(eq - peak)));
        }

        String quality;
        if (daysRun == 0) quality = "NO_DATA";
        else if (!minute && synthetic == 0 && recorded == 0) quality = "DAILY_BARS";
        else if (!minute && recorded > 0 && synthetic <= 0.05 * (synthetic + recorded)) quality = "EXACT_EOD";
        else if (!minute && recorded == 0) quality = "ESTIMATED";
        else if (synthetic == 0 && recorded > 0) quality = "EXACT";
        else if (recorded > 0) quality = "MIXED";
        else quality = "ESTIMATED";

        List<String> notes = new ArrayList<>(collector.notes);
        long span = cfg.to().toEpochDay() - cfg.from().toEpochDay() + 1;
        if (cfg.risk().collateralYieldPct() > 0 && daysRun > 0) {
            notes.add(0, String.format("Collateral yield (capital pledged in a liquid ETF at %.1f%%/yr) would add about Rs %,d "
                    + "over this range on top of the trading P&L", cfg.risk().collateralYieldPct() * 100,
                    Math.round(cfg.risk().collateralYield(span))));
        }
        String bench = benchmark(daily.get("NIFTY"), cfg.from(), cfg.to());
        if (bench != null) notes.add(0, bench);
        if (recorded + synthetic > 0) {
            notes.add(0, "Option prices: " + recorded + " real (recorded/bhavcopy), " + synthetic + " model-estimated");
        }
        if (daysRun == 0) notes.add(0, "No market data in this range for " + reference
                + ". Load history first (Data tab).");
        Metrics m = Metrics.compute(collector.closed, equity, capital, cfg.from(), cfg.to());
        return new BacktestResult(cfg, collector.closed, equity, m, quality, daysRun, notes, collector.rejections);
    }

    private static List<Bar> before(List<Bar> bars, LocalDate day) {
        if (bars == null) return List.of();
        int lo = 0, hi = bars.size();
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (bars.get(mid).time().toLocalDate().isBefore(day)) lo = mid + 1; else hi = mid;
        }
        return bars.subList(0, lo);
    }

    private static Bar on(List<Bar> bars, LocalDate day) {
        if (bars == null) return null;
        List<Bar> b = before(bars, day.plusDays(1));
        if (b.isEmpty()) return null;
        Bar last = b.get(b.size() - 1);
        return last.time().toLocalDate().equals(day) ? last : null;
    }

    private static double lastClose(List<Bar> bars) {
        return bars.isEmpty() ? Double.NaN : bars.get(bars.size() - 1).close();
    }

    private static double round(double v) {
        return Math.round(v * 100) / 100.0;
    }

    /** Gathers what happened during the run. */
    private static final class Collector implements TradeListener {
        final List<ClosedTrade> closed = new ArrayList<>();
        final Map<String, Integer> rejections = new TreeMap<>();
        final List<String> notes = new ArrayList<>();
        double realized;

        @Override
        public void onClose(OpenTrade trade, ClosedTrade c) {
            closed.add(c);
            realized += c.netPnl();
        }

        @Override
        public void onRejected(TradePlan plan, String reason) {
            String key = reason.replaceAll("[0-9]+", "N");
            rejections.merge(key.length() > 80 ? key.substring(0, 80) : key, 1, Integer::sum);
        }

        @Override
        public void onNote(String strategyId, String message) {
            if (notes.size() < MAX_NOTES) notes.add(message);
        }
    }

    /** NIFTY buy-and-hold over the same range, for comparison. */
    static String benchmark(List<Bar> nifty, LocalDate from, LocalDate to) {
        double first = Double.NaN, last = Double.NaN, peak = 0, maxDd = 0;
        for (Bar b : nifty == null ? List.<Bar>of() : nifty) {
            LocalDate d = b.time().toLocalDate();
            if (d.isBefore(from) || d.isAfter(to)) continue;
            if (Double.isNaN(first)) first = b.close();
            last = b.close();
            peak = Math.max(peak, b.close());
            maxDd = Math.min(maxDd, b.close() / peak - 1);
        }
        if (Double.isNaN(first)) return null;
        return String.format("Benchmark: NIFTY buy & hold over this range %+.1f%% (max drawdown %.1f%%)",
                (last / first - 1) * 100, maxDd * 100);
    }
}
