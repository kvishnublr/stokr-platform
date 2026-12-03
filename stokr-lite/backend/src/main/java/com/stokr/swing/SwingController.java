package com.stokr.swing;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.stokr.core.data.MarketDataStore;
import com.stokr.core.model.Bar;
import com.stokr.marketdata.MarketCalendar;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Triple Screen swing strategy and month-end rotation: paper books, data and backtests. */
@RestController
@RequiredArgsConstructor
public class SwingController {

    /** Rule changes the backtest also runs, to see whether the result depends on exact settings. */
    static final List<Map<String, Object>> VARIANTS = List.of(
            Map.of("name", "Stochastic 8 weeks", "stochPeriod", 8),
            Map.of("name", "Oversold below 30", "oversold", 30),
            Map.of("name", "Trail 2.5 ATR", "trailAtr", 2.5),
            Map.of("name", "Trail 4 ATR", "trailAtr", 4.0),
            Map.of("name", "Stop below 3-day low", "swingLowDays", 3),
            Map.of("name", "Risk 0.5% per trade", "riskPct", 0.5),
            Map.of("name", "8 positions max", "maxPositions", 8),
            Map.of("name", "Double slippage", "slippagePct", 0.1));

    private final SwingData data;
    private final SwingPaperService paper;
    private final MarketDataStore store;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    @GetMapping("/api/swing/status")
    public Map<String, Object> status() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("mode", "PAPER");
        m.put("rules", SwingParams.defaults().toMap());
        m.put("data", data.status());
        m.put("lastRun", paper.lastRun());
        SwingBook b = paper.swingBook();
        if (b != null) {
            Map<String, Object> s = new LinkedHashMap<>();
            s.put("startCapital", b.startCapital);
            s.put("equity", Math.round(b.equity()));
            s.put("cash", Math.round(b.cash));
            s.put("lastDay", b.lastDay);
            s.put("positions", b.positions);
            s.put("orders", b.orders);
            List<SwingBook.Trade> closed = new ArrayList<>(b.closed);
            java.util.Collections.reverse(closed);
            s.put("closed", closed);
            s.put("equityCurve", b.equity);
            s.put("stats", SwingBacktester.metrics(copyClosedOnly(b), b.startCapital));
            m.put("paper", s);
        }
        RotationBook r = paper.rotationBook();
        Map<String, Object> rot = new LinkedHashMap<>();
        rot.put("book", r);
        rot.put("upcoming", RotationWindows.upcoming(LocalDate.now(MarketCalendar.IST)));
        m.put("rotation", rot);
        List<Map<String, Object>> last = jdbc.queryForList("SELECT id, created_at FROM swing_backtests ORDER BY id DESC LIMIT 1");
        m.put("latestBacktest", last.isEmpty() ? null : last.get(0));
        return m;
    }

    /** Stats of the closed trades with equity marked at cash plus open positions at their last close. */
    private static SwingBook copyClosedOnly(SwingBook b) {
        SwingBook c = new SwingBook(b.startCapital, b.lastDay);
        c.closed = b.closed;
        c.equity = b.equity;
        c.cash = b.equity();
        return c;
    }

    @PreAuthorize("hasRole('ADMIN')")
    @PostMapping("/api/swing/data/load")
    public ResponseEntity<Map<String, Object>> load(@RequestParam(defaultValue = "10") int years) {
        boolean started = data.start(Math.min(15, Math.max(1, years)) * 366);
        return ResponseEntity.ok(Map.of("started", started, "status", data.status()));
    }

    @PreAuthorize("hasRole('ADMIN')")
    @PostMapping("/api/swing/paper/run")
    public Map<String, Object> runPaper() {
        return paper.runNow();
    }

    public record BacktestRequest(LocalDate from, LocalDate to, Double capital, Map<String, Object> params, Boolean variants) {
    }

    /** Runs the backtest (plus rule variants and the rotation) on stored data and keeps the result. */
    @PostMapping("/api/swing/backtest")
    public Map<String, Object> backtest(@RequestBody(required = false) BacktestRequest req) throws Exception {
        BacktestRequest r = req != null ? req : new BacktestRequest(null, null, null, null, true);
        LocalDate to = r.to() != null ? r.to() : LocalDate.now(MarketCalendar.IST);
        LocalDate from = r.from() != null ? r.from() : to.minusYears(10);
        double capital = r.capital() != null ? r.capital() : 500000;
        SwingParams p = SwingParams.defaults().with(r.params());
        Map<String, List<Bar>> bars = data.bars(from.minusDays(400), to, true); // a year before "from" to warm up the screens
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("rules", p.toMap());
        long t0 = System.currentTimeMillis();
        out.put("main", SwingBacktester.run(bars, p, from, to, capital));
        if (!Boolean.FALSE.equals(r.variants())) {
            List<Map<String, Object>> vs = new ArrayList<>();
            for (Map<String, Object> v : VARIANTS) {
                Map<String, Object> res = SwingBacktester.run(bars, p.with(v), from, to, capital);
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("name", v.get("name"));
                for (String k : List.of("cagrPct", "maxDrawdownPct", "profitFactor", "winRatePct", "trades", "expectancyR", "netPnl"))
                    row.put(k, res.get(k));
                vs.add(row);
            }
            out.put("variants", vs);
        }
        List<Bar> etf = store.dailyBars(SwingData.key(SwingData.ETF), from, to);
        out.put("rotation", SwingBacktester.rotation(etf, 300000, p.liquidYieldPct(), from, to));
        List<Bar> nifty = store.dailyBars("NIFTY_50", from, to);
        if (nifty.size() > 1) {
            double years = (nifty.get(nifty.size() - 1).time().toLocalDate().toEpochDay() - nifty.get(0).time().toLocalDate().toEpochDay()) / 365.25;
            double cagr = Math.pow(nifty.get(nifty.size() - 1).close() / nifty.get(0).close(), 1 / years) - 1;
            out.put("niftyBuyHold", Map.of("from", nifty.get(0).time().toLocalDate().toString(), "cagrPct", Math.round(cagr * 1000) / 10.0));
        }
        out.put("elapsedMs", System.currentTimeMillis() - t0);
        out.put("caveats", List.of(
                "Universe = stocks with futures TODAY: stocks that fell out of F&O are missing (survivorship bias, flatters results).",
                "Daily candles only: fills at the buy-stop or the open; intraday order of high/low is not known.",
                "Charges: STT, stamp, exchange, SEBI, GST, DP; zero brokerage; slippage per side as in the rules."));
        jdbc.update("INSERT INTO swing_backtests (created_at, request, result) VALUES (?, ?, ?)",
                Timestamp.valueOf(LocalDateTime.now(MarketCalendar.IST)), json.writeValueAsString(r), json.writeValueAsString(out));
        return out;
    }

    @GetMapping("/api/swing/backtest/latest")
    public ResponseEntity<String> latest() {
        List<String> r = jdbc.queryForList("SELECT result FROM swing_backtests ORDER BY id DESC LIMIT 1", String.class);
        return r.isEmpty() ? ResponseEntity.noContent().build()
                : ResponseEntity.ok().header("Content-Type", "application/json").body(r.get(0));
    }
}
