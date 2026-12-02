package com.stokr.core.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.stokr.core.data.MarketDataStore;
import com.stokr.core.engine.OpenTrade;
import com.stokr.core.live.CoreSettings;
import com.stokr.core.live.LiveTradingService;
import com.stokr.core.market.Instruments;
import com.stokr.core.model.Bar;
import com.stokr.core.model.Leg;
import com.stokr.core.strategy.RangeExpiryCondorStrategy;
import com.stokr.marketdata.MarketCalendar;
import com.stokr.risk.KillSwitchService;
import com.stokr.zerodha.ZerodhaSession;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Everything the condor cockpit, paper-trades and decision pages show. */
@RestController
@RequiredArgsConstructor
public class CondorController {

    private final LiveTradingService live;
    private final CoreSettings settings;
    private final MarketDataStore store;
    private final KillSwitchService killSwitch;
    private final ZerodhaSession zerodha;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    /** Live view: engine state, today's decision and checklist, open condor with live legs, NIFTY bars, month. */
    @GetMapping("/api/condor/live")
    public Map<String, Object> live() {
        LocalDateTime now = LocalDateTime.now(MarketCalendar.IST);
        LocalDate today = now.toLocalDate();
        Map<String, Object> m = new LinkedHashMap<>();
        Map<String, Object> st = live.status();
        m.put("engine", st);
        boolean tradingDay = MarketCalendar.isTradingDay(today);
        LocalTime t = now.toLocalTime();
        m.put("market", Map.of("now", now.withNano(0).toString(), "tradingDay", tradingDay,
                "open", tradingDay && !t.isBefore(LocalTime.of(9, 15)) && t.isBefore(LocalTime.of(15, 30))));
        LocalDate expiry = live.calendar().nearest(Instruments.NIFTY, today);
        m.put("nextExpiry", Map.of("date", expiry.toString(), "tradingDaysAway", live.calendar().tradingDaysTo(today, expiry)));
        m.put("decision", live.lastDecisions().getOrDefault(Instruments.NIFTY, lastLoggedDecision()));
        m.put("positions", live.openTrades().stream().map(CondorController::position).toList());

        List<Bar> bars = live.lastNiftyBars();
        LocalDate barsDay = today;
        if (bars.isEmpty()) {
            for (int i = 0; i < 10 && bars.isEmpty(); i++) {
                barsDay = today.minusDays(i);
                bars = store.minuteBars("NIFTY_50", barsDay.atTime(9, 15), barsDay.atTime(15, 31));
            }
        }
        m.put("nifty", Map.of("day", barsDay.toString(), "bars", bars(bars)));
        double[] vix = live.lastVix();
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("now", Double.isNaN(vix[0]) ? null : vix[0]);
        v.put("prevClose", Double.isNaN(vix[1]) ? null : vix[1]);
        m.put("vix", v);
        m.put("month", st.get("month"));
        m.put("risk", settings.risk());
        m.put("strategy", settings.strategy(RangeExpiryCondorStrategy.ID));
        m.put("killSwitch", killSwitch.isActive());
        m.put("zerodhaConnected", zerodha.ready());
        return m;
    }

    /** Closed paper trades of the engine, newest first, with legs, rules and marks. */
    @GetMapping("/api/condor/trades")
    public List<Map<String, Object>> trades(@RequestParam(required = false) LocalDate from, @RequestParam(required = false) LocalDate to) {
        LocalDate f = from != null ? from : LocalDate.now(MarketCalendar.IST).minusYears(1);
        LocalDate t = to != null ? to : LocalDate.now(MarketCalendar.IST);
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM live_positions WHERE engine_trade_id IS NOT NULL "
                + "AND status = 'CLOSED' AND exited_at >= ? AND exited_at < ? ORDER BY exited_at DESC",
                java.sql.Timestamp.valueOf(f.atStartOfDay()), java.sql.Timestamp.valueOf(t.plusDays(1).atStartOfDay()));
        return rows.stream().map(this::trade).toList();
    }

    /** One paper trade with NIFTY's minute bars for its day and that day's decision. */
    @GetMapping("/api/condor/trades/{id}")
    public Map<String, Object> trade(@PathVariable long id) {
        Map<String, Object> row = jdbc.queryForMap("SELECT * FROM live_positions WHERE id = ? AND engine_trade_id IS NOT NULL", id);
        Map<String, Object> t = trade(row);
        LocalDate day = ((java.sql.Timestamp) row.get("entered_at")).toLocalDateTime().toLocalDate();
        t.put("bars", bars(store.minuteBars("NIFTY_50", day.atTime(9, 15), day.atTime(15, 31))));
        List<Map<String, Object>> d = decisions(day, day);
        t.put("decision", d.isEmpty() ? null : d.get(0));
        return t;
    }

    /** NIFTY minute bars for one day (backtest trade drill-down). */
    @GetMapping("/api/condor/bars")
    public List<Map<String, Object>> bars(@RequestParam LocalDate day) {
        return bars(store.minuteBars("NIFTY_50", day.atTime(9, 15), day.atTime(15, 31)));
    }

    /** What the condor decided each eligible day (traded, sat out and why). */
    @GetMapping("/api/condor/decisions")
    public List<Map<String, Object>> decisions(@RequestParam(required = false) LocalDate from, @RequestParam(required = false) LocalDate to) {
        LocalDate f = from != null ? from : LocalDate.now(MarketCalendar.IST).minusYears(1);
        LocalDate t = to != null ? to : LocalDate.now(MarketCalendar.IST);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : jdbc.queryForList("SELECT day, status, reason, info FROM condor_decisions WHERE day BETWEEN ? AND ? "
                + "ORDER BY day DESC", java.sql.Date.valueOf(f), java.sql.Date.valueOf(t))) {
            Map<String, Object> m = new LinkedHashMap<>(read((String) r.get("info")));
            m.put("day", r.get("day").toString());
            m.put("status", r.get("status"));
            m.put("reason", r.get("reason"));
            out.add(m);
        }
        return out;
    }

    /** Paper results against the latest full-year backtest of the condor. */
    @GetMapping("/api/condor/stats")
    public Map<String, Object> stats() {
        List<Map<String, Object>> trades = trades(LocalDate.now(MarketCalendar.IST).minusYears(5), null);
        Map<String, Object> paper = new LinkedHashMap<>();
        double net = 0, won = 0, lost = 0;
        int wins = 0;
        for (Map<String, Object> t : trades) {
            double n = ((Number) t.get("netPnl")).doubleValue();
            net += n;
            if (n > 0) { wins++; won += n; } else lost -= n;
        }
        int count = trades.size();
        paper.put("trades", count);
        paper.put("netPnl", Math.round(net));
        paper.put("winRatePct", count == 0 ? null : Math.round(wins * 1000.0 / count) / 10.0);
        paper.put("avgWin", wins == 0 ? null : Math.round(won / wins));
        paper.put("avgLoss", count - wins == 0 ? null : Math.round(lost / (count - wins)));
        paper.put("profitFactor", lost == 0 ? null : Math.round(won / lost * 100) / 100.0);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("paper", paper);
        List<Map<String, Object>> bt = jdbc.queryForList("SELECT id, request, summary, finished_at FROM backtest_runs WHERE strategy_id = ? "
                + "AND status = 'DONE' AND mode = 'SINGLE' ORDER BY id DESC LIMIT 30", RangeExpiryCondorStrategy.ID);
        for (Map<String, Object> r : bt) {
            Map<String, Object> req = read((String) r.get("request"));
            try {
                long days = LocalDate.parse((String) req.get("to")).toEpochDay() - LocalDate.parse((String) req.get("from")).toEpochDay();
                if (days < 300) continue;
                Map<String, Object> sum = read((String) r.get("summary"));
                Map<String, Object> b = new LinkedHashMap<>();
                b.put("id", r.get("id"));
                b.put("from", req.get("from"));
                b.put("to", req.get("to"));
                b.put("metrics", sum.get("metrics"));
                b.put("dataQuality", sum.get("dataQuality"));
                m.put("backtest", b);
                break;
            } catch (Exception ignored) {
                // a request without a usable range: try the next run
            }
        }
        return m;
    }

    // ------------------------------------------------------------------ shaping

    static Map<String, Object> position(OpenTrade t) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("id", t.id);
        p.put("underlying", t.reference);
        p.put("entryTime", t.entryTime.toString());
        p.put("pnl", Math.round(t.lastPnl));
        p.put("bestPnl", Math.round(t.peakPnl));
        p.put("worstPnl", Math.round(t.troughPnl));
        p.put("estimatedMark", t.lastMarkSynthetic);
        p.put("lastMarkTime", t.lastMarkTime == null ? null : t.lastMarkTime.toString());
        p.put("plannedRisk", Math.round(t.riskRupees));
        p.put("rules", rules(t.rules.priceStopAbove, t.rules.priceStopBelow, t.rules.maxLoss, t.rules.target,
                t.rules.timeExit == null ? null : t.rules.timeExit.toString()));
        p.put("meta", t.meta);
        List<Map<String, Object>> legs = new ArrayList<>();
        for (int i = 0; i < t.legs.size(); i++) {
            Leg l = t.legs.get(i);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("side", l.side().name());
            m.put("qty", l.quantity());
            m.put("strike", l.contract().strike());
            m.put("type", l.contract().type().name());
            m.put("expiry", l.contract().expiry().toString());
            m.put("entry", t.entryPrices[i]);
            Double now = t.lastMarks == null ? null : t.lastMarks[i];
            m.put("now", now);
            m.put("pnl", now == null ? null : Math.round(l.side().sign * (now - t.entryPrices[i]) * l.quantity()));
            legs.add(m);
        }
        p.put("legs", legs);
        return p;
    }

    private static Map<String, Object> rules(Double above, Double below, Double maxLoss, Double target, String timeExit) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("stopAbove", above);
        r.put("stopBelow", below);
        r.put("maxLoss", maxLoss == null ? null : Math.round(maxLoss));
        r.put("target", target == null ? null : Math.round(target));
        r.put("timeExit", timeExit);
        return r;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> trade(Map<String, Object> row) {
        Map<String, Object> state = read((String) row.get("engine_state"));
        Map<String, Object> meta = state.get("meta") instanceof Map<?, ?> mm ? (Map<String, Object>) mm : Map.of();
        Map<String, Object> rules = state.get("rules") instanceof Map<?, ?> rr ? (Map<String, Object>) rr : Map.of();
        List<Map<String, Object>> legs = new ArrayList<>();
        try {
            for (Map<String, Object> l : (List<Map<String, Object>>) json.readValue((String) row.get("legs_json"), List.class)) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("side", l.get("side"));
                m.put("qty", l.get("qty"));
                m.put("strike", l.get("strike"));
                m.put("type", l.get("optionType"));
                m.put("symbol", l.get("symbol"));
                m.put("entry", l.get("entryPrice"));
                m.put("exit", l.get("exitPrice"));
                legs.add(m);
            }
        } catch (Exception ignored) {
            // older rows without legs
        }
        Map<String, Object> t = new LinkedHashMap<>();
        t.put("id", row.get("id"));
        t.put("underlying", row.get("underlying"));
        t.put("entryTime", String.valueOf(row.get("entered_at")));
        t.put("exitTime", String.valueOf(row.get("exited_at")));
        t.put("exitReason", row.get("exit_reason"));
        t.put("netPnl", ((Number) row.get("current_pnl")).doubleValue());
        t.put("reason", state.get("reason"));
        t.put("plannedRisk", state.get("riskRupees"));
        t.put("bestPnl", state.get("peakPnl"));
        t.put("worstPnl", state.get("troughPnl"));
        t.put("rules", rules(asD(rules.get("priceStopAbove")), asD(rules.get("priceStopBelow")), asD(rules.get("maxLoss")),
                asD(rules.get("target")), rules.get("timeExit") == null ? null : String.valueOf(rules.get("timeExit"))));
        t.put("meta", meta);
        t.put("legs", legs);
        return t;
    }

    private static Double asD(Object o) {
        return o instanceof Number n ? n.doubleValue() : null;
    }

    private static List<Map<String, Object>> bars(List<Bar> bars) {
        List<Map<String, Object>> out = new ArrayList<>(bars.size());
        for (Bar b : bars) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("t", b.time().toLocalTime().toString());
            m.put("o", b.open());
            m.put("h", b.high());
            m.put("l", b.low());
            m.put("c", b.close());
            out.add(m);
        }
        return out;
    }

    private Map<String, Object> lastLoggedDecision() {
        List<Map<String, Object>> d = decisions(LocalDate.now(MarketCalendar.IST), LocalDate.now(MarketCalendar.IST));
        return d.isEmpty() ? Map.of() : d.get(0);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> read(String s) {
        try {
            return s == null ? Map.of() : json.readValue(s, Map.class);
        } catch (Exception e) {
            return Map.of();
        }
    }
}
