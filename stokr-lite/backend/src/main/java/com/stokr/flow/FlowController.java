package com.stokr.flow;

import com.stokr.arbitrage.KiteInstruments;
import com.stokr.marketdata.MarketCalendar;
import com.stokr.mispricing.OptionCosts;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Order flow (supply / demand) paper book: live state, trades, decisions, bars, and a backtest on Kite history. Read-only. */
@RestController
@RequiredArgsConstructor
public class FlowController {

    private final FlowEngine engine;
    private final FlowHistory history;
    private final KiteInstruments instruments;

    private volatile Map<String, Object> backtestCache;
    private volatile long backtestAt;
    private volatile int backtestDays;

    @GetMapping("/api/flow/status")
    public Map<String, Object> status() {
        Map<String, Object> m = engine.status();
        m.put("summary", engine.summary());
        return m;
    }

    @GetMapping("/api/flow/trades")
    public List<Map<String, Object>> trades(@RequestParam(defaultValue = "30") int days) {
        return engine.trades(Math.max(1, Math.min(365, days)));
    }

    @GetMapping("/api/flow/decisions")
    public List<Map<String, Object>> decisions(@RequestParam(required = false) String day) {
        return engine.decisions(day == null || day.isBlank() ? LocalDate.now(MarketCalendar.IST) : LocalDate.parse(day));
    }

    @GetMapping("/api/flow/bars")
    public List<Map<String, Object>> bars(@RequestParam(defaultValue = "NIFTY") String symbol, @RequestParam(required = false) String day) {
        return engine.bars(symbol.toUpperCase(), day == null || day.isBlank() ? LocalDate.now(MarketCalendar.IST) : LocalDate.parse(day));
    }

    /**
     * The fixed rules replayed on Kite minute candles (with OI) of the current near-month NIFTY and BANKNIFTY futures over
     * the last {@code days} calendar days. Candles have no bid/ask, so the buy/sell split is the bulk-volume estimate;
     * fills are conservative (see {@link FlowBacktest}). Also shown without the OI rule, for comparison only.
     * Cached for 30 minutes.
     */
    @GetMapping("/api/flow/backtest")
    public synchronized Map<String, Object> backtest(@RequestParam(defaultValue = "45") int days) throws Exception {
        int d = Math.max(10, Math.min(120, days));
        if (backtestCache != null && d == backtestDays && System.currentTimeMillis() - backtestAt < 30 * 60_000) return backtestCache;
        Map<String, Object> contracts = new LinkedHashMap<>();
        List<FlowBacktest.Series> series = series(d, contracts);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("calendarDays", d);
        m.put("contracts", contracts);
        m.put("note", "Kite candles: buy/sell split estimated (bulk volume), entry next bar open + slippage, stop first when a bar hits both, "
                + "charges included. The live paper book uses streamed bid/ask instead. Past results do not guarantee future ones.");
        m.put("rules", FlowBacktest.run(series, engine.rules(), OptionCosts.defaults()));
        m.put("withoutOiRule", strip(FlowBacktest.run(series, engine.rules().withoutBias(), OptionCosts.defaults())));
        backtestCache = m;
        backtestAt = System.currentTimeMillis();
        backtestDays = d;
        return m;
    }

    private volatile Map<String, Object> labCache;
    private volatile long labAt;
    private volatile int labDays;

    /**
     * The pre-registered variants of {@link FlowLab} on the near-month futures' minute candles: design period = before
     * the first day of the latest month in the data, check period = that month. Cached for 30 minutes.
     */
    @GetMapping("/api/flow/lab")
    public synchronized Map<String, Object> lab(@RequestParam(defaultValue = "90") int days) throws Exception {
        int d = Math.max(20, Math.min(120, days));
        if (labCache != null && d == labDays && System.currentTimeMillis() - labAt < 30 * 60_000) return labCache;
        Map<String, Object> contracts = new LinkedHashMap<>();
        List<FlowBacktest.Series> series = series(d, contracts);
        LocalDate last = series.stream().filter(x -> !x.days().isEmpty()).map(x -> x.days().lastKey()).max(LocalDate::compareTo)
                .orElse(LocalDate.now(MarketCalendar.IST));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("calendarDays", d);
        m.put("contracts", contracts);
        m.put("note", "Same replay as the backtest. Before the near-month expiry the contract was the next month's (thinner volume and OI).");
        m.putAll(FlowLab.run(series, last.withDayOfMonth(1), OptionCosts.defaults()));
        labCache = m;
        labAt = System.currentTimeMillis();
        labDays = d;
        return m;
    }

    private List<FlowBacktest.Series> series(int d, Map<String, Object> contracts) throws Exception {
        LocalDate today = LocalDate.now(MarketCalendar.IST);
        List<FlowBacktest.Series> series = new ArrayList<>();
        for (FlowEngine.Spec sp : FlowEngine.SPECS) {
            KiteInstruments.IndexDerivative fut = instruments.indexDerivatives(sp.name(), today).stream()
                    .filter(x -> "FUT".equals(x.type()) && !x.expiry().isBefore(today))
                    .min(Comparator.comparing(KiteInstruments.IndexDerivative::expiry)).orElse(null);
            if (fut == null) continue;
            TreeMap<LocalDate, List<FlowMath.Bar>> byDay = history.minuteBars(fut.token(), today.minusDays(d), today);
            Map<LocalDate, List<FlowStrategy.Level>> extra = new HashMap<>();
            LocalDate prev = null;
            for (Map.Entry<LocalDate, List<FlowMath.Bar>> e : byDay.entrySet()) {
                if (prev != null && !byDay.get(prev).isEmpty()) {
                    List<FlowMath.Bar> pb = byDay.get(prev);
                    extra.put(e.getKey(), history.oiWalls(sp.name(), prev, pb.get(pb.size() - 1).close()));
                }
                prev = e.getKey();
            }
            series.add(new FlowBacktest.Series(sp.name(), fut.lotSize(), sp.bucket(), sp.slippage(), byDay, extra));
            contracts.put(sp.name(), Map.of("contract", fut.tradingSymbol(), "lot", fut.lotSize(), "days", byDay.size(),
                    "from", byDay.isEmpty() ? "" : byDay.firstKey().toString(), "to", byDay.isEmpty() ? "" : byDay.lastKey().toString()));
        }
        return series;
    }

    private static Map<String, Object> strip(Map<String, Object> r) {
        Map<String, Object> m = new LinkedHashMap<>(r);
        m.remove("trades_list");
        m.remove("rules");
        return m;
    }
}
