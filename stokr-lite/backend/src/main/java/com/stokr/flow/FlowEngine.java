package com.stokr.flow;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.stokr.arbitrage.KiteInstruments;
import com.stokr.marketdata.MarketCalendar;
import com.stokr.mispricing.MispricingMonitor;
import com.stokr.mispricing.OptionCosts;
import com.stokr.mispricing.TickFeed;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Live PAPER order-flow book on the NIFTY and BANKNIFTY near-month futures. Streams them on the shared Kite connection,
 * builds one-minute bars with an estimated buy/sell split, and on every closed bar asks {@link FlowStrategy} whether a
 * supply/demand level held with order flow behind it. A paper trade fills at the ask (long) or bid (short) of the
 * moment the bar closed; stops and targets are checked on every snapshot and fill at the bid (long) or ask (short)
 * then. One lot each. Never places an order.
 */
@Slf4j
@Component
public class FlowEngine {

    /** Instruments traded: name in Kite's NFO list, volume-profile bucket, backtest slippage in points. */
    public record Spec(String name, double bucket, double slippage) {
    }

    public static final List<Spec> SPECS = List.of(new Spec("NIFTY", 5, 1), new Spec("BANKNIFTY", 10, 3));

    private final JdbcTemplate jdbc;
    private final TickFeed feed;
    private final KiteInstruments instruments;
    private final ObjectProvider<MispricingMonitor> monitor;
    private final FlowHistory history;
    private final ObjectMapper json = new ObjectMapper();
    private final FlowStrategy.Rules rules = FlowStrategy.Rules.defaults();
    private final OptionCosts costs = OptionCosts.defaults();

    @Value("${stokr.flow.enabled:true}")
    boolean enabled = true;
    /** Off: record bars and decisions only; a full setup is logged as SIGNAL with no paper position (default since the variant test). */
    @Value("${stokr.flow.paper-trades:false}")
    boolean paperTrades = false;
    @Value("${stokr.flow.lots:1}")
    int lots = 1;

    private final Map<String, Sym> syms = new LinkedHashMap<>();
    private volatile LocalDate day;
    private volatile String problem;

    public FlowEngine(JdbcTemplate jdbc, TickFeed feed, KiteInstruments instruments, ObjectProvider<MispricingMonitor> monitor, FlowHistory history) {
        this.jdbc = jdbc;
        this.feed = feed;
        this.instruments = instruments;
        this.monitor = monitor;
        this.history = history;
    }

    /** Everything the engine keeps for one future during the day. */
    static final class Sym {
        final Spec spec;
        KiteInstruments.IndexDerivative fut;
        FlowMath.Tick last;
        FlowMath.BarBuilder builder;
        int side;   // last classified side, carried into the next bar
        final List<FlowMath.Bar> bars = new ArrayList<>();
        List<FlowStrategy.Level> levels = List.of();
        boolean levelsReady;
        long levelsTriedAt;
        String levelsNote;
        int trades, losses;
        LocalDateTime lastExit;
        OpenTrade open;
        Map<String, Object> lastDecision;

        Sym(Spec spec) {
            this.spec = spec;
        }
    }

    static final class OpenTrade {
        long id;
        int side, lot, lots;
        double entry, stop, target, risk;
        LocalDateTime at;
        String level;
    }

    public FlowStrategy.Rules rules() {
        return rules;
    }

    // ------------------------------------------------------------------ the loop

    @Scheduled(fixedDelay = 250, initialDelay = 60_000)
    public synchronized void tick() {
        if (!enabled) return;
        LocalDateTime now = LocalDateTime.now(MarketCalendar.IST);
        LocalTime t = now.toLocalTime();
        if (!MarketCalendar.isTradingDay(now.toLocalDate()) || t.isBefore(LocalTime.of(9, 10)) || t.isAfter(LocalTime.of(15, 32))) {
            MispricingMonitor m = monitor.getIfAvailable();
            if (m != null && t.isAfter(LocalTime.of(15, 32))) m.setForeignTokens("flow", List.of());
            return;
        }
        try {
            if (!now.toLocalDate().equals(day)) newDay(now.toLocalDate());
            if (syms.values().stream().anyMatch(s -> s.fut == null)) resolveContracts(now.toLocalDate());
            for (Sym s : syms.values()) {
                if (s.fut == null) continue;
                if (!s.levelsReady && System.currentTimeMillis() - s.levelsTriedAt > 60_000) loadLevels(s, now.toLocalDate());
                step(s, now);
            }
            problem = null;
        } catch (Exception e) {
            problem = e.getMessage();
            log.debug("flow: {}", e.getMessage());
        }
    }

    private void newDay(LocalDate d) {
        day = d;
        closeLeftovers(d);
        syms.clear();
        for (Spec sp : SPECS) syms.put(sp.name(), new Sym(sp));
        resolveContracts(d);
    }

    /**
     * A paper trade still OPEN from an earlier day (the app was down at 15:15) is closed at that day's last recorded bar
     * close, marked LATE, so it never carries over.
     */
    private void closeLeftovers(LocalDate d) {
        for (Map<String, Object> r : jdbc.queryForList("SELECT * FROM flow_trades WHERE status = 'OPEN' AND day < ?", java.sql.Date.valueOf(d))) {
            long id = ((Number) r.get("id")).longValue();
            List<Double> c = jdbc.queryForList("SELECT close FROM flow_bars WHERE symbol = ? AND day = ? ORDER BY ts DESC LIMIT 1", Double.class,
                    r.get("symbol"), r.get("day"));
            double entry = ((Number) r.get("entry")).doubleValue(), px = c.isEmpty() ? entry : c.get(0);
            int side = ((Number) r.get("side")).intValue(), qty = ((Number) r.get("lot")).intValue() * ((Number) r.get("lots")).intValue();
            double pts = side * (px - entry), charges = costs.future(side > 0, entry, qty) + costs.future(side < 0, px, qty);
            jdbc.update("UPDATE flow_trades SET exit_at = ?, exit = ?, exit_reason = 'LATE', points = ?, charges = ?, net = ?, status = 'CLOSED' WHERE id = ?",
                    Timestamp.valueOf(((java.sql.Date) r.get("day")).toLocalDate().atTime(15, 30)), FlowMath.round(px), FlowMath.round(pts),
                    FlowMath.round(charges), FlowMath.round(pts * qty - charges), id);
        }
    }

    /** Near-month future of each index; on its expiry day the next month (the expiring one settles at 15:30). */
    private void resolveContracts(LocalDate d) {
        List<Long> tokens = new ArrayList<>();
        for (Sym s : syms.values()) {
            if (s.fut == null) {
                try {
                    s.fut = instruments.indexDerivatives(s.spec.name(), d).stream()
                            .filter(x -> "FUT".equals(x.type()) && x.expiry().isAfter(d))
                            .min(Comparator.comparing(KiteInstruments.IndexDerivative::expiry)).orElse(null);
                    if (s.fut != null) restore(s, d);
                } catch (Exception e) {
                    problem = "contracts: " + e.getMessage();
                }
            }
            if (s.fut != null) tokens.add(s.fut.token());
        }
        MispricingMonitor m = monitor.getIfAvailable();
        if (m != null && !tokens.isEmpty()) m.setForeignTokens("flow", tokens);
    }

    /** After a restart: today's bars, the day's trade counts and any open paper trade come back from the database. */
    private void restore(Sym s, LocalDate d) {
        s.bars.clear();
        jdbc.query("SELECT to_char(ts, 'YYYY-MM-DD HH24:MI:SS') AS ts, open, high, low, close, volume, buy_vol, sell_vol, oi, vwap FROM flow_bars WHERE symbol = ? AND day = ? ORDER BY ts",
                rs -> {
                    s.bars.add(new FlowMath.Bar(rs.getTimestamp("ts").toLocalDateTime(), rs.getDouble("open"), rs.getDouble("high"), rs.getDouble("low"),
                            rs.getDouble("close"), rs.getLong("volume"), rs.getLong("buy_vol"), rs.getLong("sell_vol"), rs.getLong("oi"), rs.getDouble("vwap")));
                }, s.spec.name(), java.sql.Date.valueOf(d));
        s.trades = 0;
        s.losses = 0;
        s.open = null;
        for (Map<String, Object> r : jdbc.queryForList("SELECT * FROM flow_trades WHERE symbol = ? AND day = ? ORDER BY entry_at", s.spec.name(), java.sql.Date.valueOf(d))) {
            if ("OPEN".equals(r.get("status"))) {
                OpenTrade o = new OpenTrade();
                o.id = ((Number) r.get("id")).longValue();
                o.side = ((Number) r.get("side")).intValue();
                o.lot = ((Number) r.get("lot")).intValue();
                o.lots = ((Number) r.get("lots")).intValue();
                o.entry = ((Number) r.get("entry")).doubleValue();
                o.stop = ((Number) r.get("stop")).doubleValue();
                o.target = ((Number) r.get("target")).doubleValue();
                o.risk = ((Number) r.get("risk_pts")).doubleValue();
                o.at = ((Timestamp) r.get("entry_at")).toLocalDateTime();
                o.level = (String) r.get("level");
                s.open = o;
            } else {
                s.trades++;
                if (r.get("net") != null && ((Number) r.get("net")).doubleValue() < 0) s.losses++;
                if (r.get("exit_at") != null) s.lastExit = ((Timestamp) r.get("exit_at")).toLocalDateTime();
            }
        }
        if (s.open != null) s.trades++;   // an open trade counts toward the day's limit
        List<Map<String, Object>> dec = jdbc.queryForList(
                "SELECT to_char(ts, 'HH24:MI:SS') AS at, status, reason FROM flow_decisions WHERE symbol = ? AND day = ? ORDER BY ts DESC LIMIT 1",
                s.spec.name(), java.sql.Date.valueOf(d));
        if (!dec.isEmpty()) {
            Map<String, Object> ld = new LinkedHashMap<>();
            ld.put("at", dec.get(0).get("at"));
            ld.put("status", dec.get(0).get("status"));
            ld.put("reason", dec.get(0).get("reason"));
            s.lastDecision = ld;
        }
    }

    /** Previous trading day's profile from Kite minute candles, plus the option OI walls (NIFTY). */
    private void loadLevels(Sym s, LocalDate d) {
        s.levelsTriedAt = System.currentTimeMillis();
        try {
            LocalDate prev = previousTradingDay(d);
            List<FlowMath.Bar> pb = history.minuteBars(s.fut.token(), prev, prev).getOrDefault(prev, List.of());
            if (pb.size() < 60) {
                s.levelsNote = "previous day " + prev + ": only " + pb.size() + " minute bars from Kite";
                return;
            }
            List<FlowStrategy.Level> lv = new ArrayList<>(FlowStrategy.previousDayLevels(pb, s.spec.bucket()));
            lv.addAll(history.oiWalls(s.spec.name(), prev, pb.get(pb.size() - 1).close()));
            s.levels = List.copyOf(lv);
            s.levelsReady = true;
            s.levelsNote = "from " + prev;
        } catch (Exception e) {
            s.levelsNote = "levels not loaded yet: " + e.getMessage();
        }
    }

    static LocalDate previousTradingDay(LocalDate d) {
        LocalDate p = d.minusDays(1);
        while (!MarketCalendar.isTradingDay(p)) p = p.minusDays(1);
        return p;
    }

    /** One snapshot: extend the bar, close it on a new minute, manage the open trade. */
    private void step(Sym s, LocalDateTime now) {
        TickFeed.Book b = feed.book(s.fut.token());
        TickFeed.Stats st = feed.tradeStats(s.fut.token());
        LocalDateTime minute = now.truncatedTo(ChronoUnit.MINUTES);
        // close the bar once its minute is over, even if no snapshot arrived in the new minute yet
        if (s.builder != null && minute.isAfter(s.builder.minute()) && now.getSecond() >= 1) {
            s.side = s.builder.lastSide();
            if (!s.builder.empty()) closeBar(s, s.builder.build(), fresh(b) ? b : null, now);
            s.builder = null;
        }
        LocalTime t = now.toLocalTime();
        if (b != null && st != null && b.ltp() > 0 && !t.isBefore(MarketCalendar.OPEN) && t.isBefore(MarketCalendar.CLOSE)) {
            FlowMath.Tick cur = new FlowMath.Tick(st.at(), b.ltp(), b.bid(), b.ask(), st.volume(), st.oi(), st.avgPrice());
            if (s.last == null || cur.atMs() != s.last.atMs()) {
                if (s.builder == null) s.builder = new FlowMath.BarBuilder(minute, s.side);
                s.builder.add(s.last, cur);
                s.last = cur;
            }
        }
        if (s.open != null && fresh(b) && b.bid() > 0 && b.ask() > 0) manage(s, b, now);
    }

    /** A quote younger than 5 s (stops and fills never act on a stale book). */
    static boolean fresh(TickFeed.Book b) {
        return b != null && System.currentTimeMillis() - b.at() < 5000;
    }

    private void closeBar(Sym s, FlowMath.Bar bar, TickFeed.Book book, LocalDateTime now) {
        s.bars.add(bar);
        jdbc.update("""
                INSERT INTO flow_bars (symbol, ts, day, contract, open, high, low, close, volume, buy_vol, sell_vol, oi, vwap)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?) ON CONFLICT (symbol, ts) DO NOTHING""",
                s.spec.name(), Timestamp.valueOf(bar.ts()), java.sql.Date.valueOf(bar.ts().toLocalDate()), s.fut.tradingSymbol(),
                bar.open(), bar.high(), bar.low(), bar.close(), bar.volume(), bar.buyVol(), bar.sellVol(), bar.oi(), bar.vwap());
        if (!s.levelsReady) return;   // no trading without the previous day's levels
        FlowStrategy.Decision d = FlowStrategy.evaluate(s.bars, s.levels, new FlowStrategy.DayState(s.trades, s.losses, s.open != null, s.lastExit), rules, s.fut.lotSize());
        if (d.setup() == null) {
            if (d.reason() != null && (d.reason().startsWith("long at") || d.reason().startsWith("short at"))) record(s, bar, "SKIPPED", d.reason(), null);
            return;
        }
        if (book == null || book.bid() <= 0 || book.ask() <= 0 || now.toLocalTime().isAfter(rules.entryTo().plusMinutes(1))) {
            record(s, bar, "SKIPPED", "setup but no live quote to fill", d.setup().why());
            return;
        }
        double entry = d.setup().side() > 0 ? book.ask() : book.bid();
        Object p = FlowStrategy.plan(d.setup(), entry, s.bars, s.levels, rules, s.fut.lotSize());
        if (!(p instanceof FlowStrategy.Plan plan)) {
            record(s, bar, "SKIPPED", (d.setup().side() > 0 ? "long at " : "short at ") + d.setup().level().name() + ": " + p, d.setup().why());
            return;
        }
        if (!paperTrades) {
            Map<String, Object> why = new LinkedHashMap<>(d.setup().why());
            why.put("bid", book.bid());
            why.put("ask", book.ask());
            why.put("entry", FlowMath.round(plan.entry()));
            why.put("stop", FlowMath.round(plan.stop()));
            why.put("target", FlowMath.round(plan.target()));
            record(s, bar, "SIGNAL", (plan.side() > 0 ? "would go long at " : "would go short at ") + plan.level().name() + " " + FlowMath.round(plan.entry())
                    + ", stop " + FlowMath.round(plan.stop()) + ", target " + FlowMath.round(plan.target()) + " (record only, no paper trade)", why);
            s.lastExit = now;   // same pause as after a trade, so one setup is not logged on every bar
            return;
        }
        OpenTrade o = new OpenTrade();
        o.side = plan.side();
        o.lot = s.fut.lotSize();
        o.lots = lots;
        o.entry = plan.entry();
        o.stop = plan.stop();
        o.target = plan.target();
        o.risk = plan.riskPts();
        o.at = now;
        o.level = plan.level().name();
        Map<String, Object> info = new LinkedHashMap<>(d.setup().why());
        info.put("bid", book.bid());
        info.put("ask", book.ask());
        o.id = jdbc.queryForObject("""
                INSERT INTO flow_trades (day, symbol, contract, side, lots, lot, entry_at, entry, initial_stop, stop, target, risk_pts, level, target_from, info, status)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,'OPEN') RETURNING id""", Long.class,
                java.sql.Date.valueOf(now.toLocalDate()), s.spec.name(), s.fut.tradingSymbol(), o.side, o.lots, o.lot, Timestamp.valueOf(now),
                FlowMath.round(o.entry), FlowMath.round(o.stop), FlowMath.round(o.stop), FlowMath.round(o.target), FlowMath.round(o.risk),
                o.level, plan.targetFrom(), write(info));
        s.open = o;
        s.trades++;
        record(s, bar, "TAKEN", (o.side > 0 ? "long" : "short") + " at " + o.level + " @ " + FlowMath.round(o.entry) + " stop " + FlowMath.round(o.stop)
                + " target " + FlowMath.round(o.target), info);
        log.info("flow paper {} {} at {} entry {} stop {} target {}", s.spec.name(), o.side > 0 ? "LONG" : "SHORT", o.level, o.entry, o.stop, o.target);
    }

    private void manage(Sym s, TickFeed.Book b, LocalDateTime now) {
        OpenTrade o = s.open;
        double exitSide = o.side > 0 ? b.bid() : b.ask();     // what closing would get now
        String why = null;
        if (!now.toLocalTime().isBefore(rules.exitAt())) why = "TIME";
        else if (o.side > 0 ? exitSide <= o.stop : exitSide >= o.stop) why = Math.abs(o.stop - o.entry) < 1e-9 ? "BREAKEVEN" : "STOP";
        else if (o.side > 0 ? exitSide >= o.target : exitSide <= o.target) why = "TARGET";
        if (why == null) {
            double fav = o.side * (exitSide - o.entry);
            if (fav >= rules.breakEvenR() * o.risk && o.side * (o.entry - o.stop) > 0) {
                o.stop = o.entry;
                jdbc.update("UPDATE flow_trades SET stop = ? WHERE id = ?", FlowMath.round(o.stop), o.id);
            }
            return;
        }
        int qty = o.lot * o.lots;
        double pts = o.side * (exitSide - o.entry);
        double charges = costs.future(o.side > 0, o.entry, qty) + costs.future(o.side < 0, exitSide, qty);
        double net = pts * qty - charges;
        jdbc.update("UPDATE flow_trades SET exit_at = ?, exit = ?, exit_reason = ?, points = ?, charges = ?, net = ?, status = 'CLOSED' WHERE id = ?",
                Timestamp.valueOf(now), FlowMath.round(exitSide), why, FlowMath.round(pts), FlowMath.round(charges), FlowMath.round(net), o.id);
        s.open = null;
        s.lastExit = now;
        if (net < 0) s.losses++;
        log.info("flow paper {} closed {} at {} net {}", s.spec.name(), why, exitSide, FlowMath.round(net));
    }

    private void record(Sym s, FlowMath.Bar bar, String status, String reason, Map<String, Object> info) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("at", bar.ts().toLocalTime().toString());
        d.put("status", status);
        d.put("reason", reason);
        s.lastDecision = d;
        jdbc.update("INSERT INTO flow_decisions (day, ts, symbol, status, reason, info) VALUES (?,?,?,?,?,?)",
                java.sql.Date.valueOf(bar.ts().toLocalDate()), Timestamp.valueOf(bar.ts()), s.spec.name(), status, reason, info == null ? null : write(info));
    }

    private String write(Object o) {
        try {
            return json.writeValueAsString(o);
        } catch (Exception e) {
            return null;
        }
    }

    // ------------------------------------------------------------------ views

    /** Live state for the page: per future the contract, last bar, bias, levels, open trade with its live value. */
    public synchronized Map<String, Object> status() {
        Map<String, Object> m = new LinkedHashMap<>();
        LocalDateTime now = LocalDateTime.now(MarketCalendar.IST);
        m.put("enabled", enabled);
        m.put("mode", paperTrades ? "PAPER" : "RECORD_ONLY");
        m.put("paperTrades", paperTrades);
        m.put("day", day == null ? null : day.toString());
        m.put("feedLive", feed.live());
        m.put("problem", problem);
        m.put("marketOpen", MarketCalendar.isTradingDay(now.toLocalDate()) && !now.toLocalTime().isBefore(MarketCalendar.OPEN)
                && now.toLocalTime().isBefore(MarketCalendar.CLOSE));
        List<Map<String, Object>> list = new ArrayList<>();
        for (Sym s : syms.values()) {
            Map<String, Object> x = new LinkedHashMap<>();
            x.put("symbol", s.spec.name());
            x.put("contract", s.fut == null ? null : s.fut.tradingSymbol());
            x.put("lot", s.fut == null ? null : s.fut.lotSize());
            TickFeed.Book b = s.fut == null ? null : feed.book(s.fut.token());
            x.put("ltp", b == null ? null : b.ltp());
            x.put("bid", b == null ? null : b.bid());
            x.put("ask", b == null ? null : b.ask());
            x.put("quoteAgeMs", b == null ? null : System.currentTimeMillis() - b.at());
            x.put("bars", s.bars.size());
            if (!s.bars.isEmpty()) {
                FlowMath.Bar lb = s.bars.get(s.bars.size() - 1);
                x.put("lastBar", lb);
                x.put("vwap", FlowMath.round(lb.vwap()));
                x.put("bias", FlowStrategy.bias(s.bars, rules));
                x.put("lastBarDeltaPct", Math.round(lb.deltaRatio() * 1000.0) / 10.0);
                double avgVol = FlowStrategy.avgVolume(s.bars, rules.volLookback());
                x.put("lastBarVolX", avgVol > 0 ? FlowMath.round(lb.volume() / avgVol) : null);
                long buy = 0, sell = 0;
                double dHi = Double.NEGATIVE_INFINITY, dLo = Double.POSITIVE_INFINITY;
                for (FlowMath.Bar bb : s.bars) {
                    buy += bb.buyVol();
                    sell += bb.sellVol();
                    dHi = Math.max(dHi, bb.high());
                    dLo = Math.min(dLo, bb.low());
                }
                x.put("dayBuyVol", buy);
                x.put("daySellVol", sell);
                x.put("dayOpen", s.bars.get(0).open());
                x.put("dayHigh", dHi);
                x.put("dayLow", dLo);
                List<Map<String, Object>> lv = new ArrayList<>();
                for (FlowStrategy.Level l : FlowStrategy.allLevels(s.bars, s.levels, rules)) lv.add(levelMap(l));
                lv.sort(Comparator.comparing(a -> -((Double) a.get("price"))));
                x.put("levels", lv);
            } else {
                List<Map<String, Object>> lv = new ArrayList<>();
                for (FlowStrategy.Level l : s.levels) lv.add(levelMap(l));
                lv.sort(Comparator.comparing(a -> -((Double) a.get("price"))));
                x.put("levels", lv);
            }
            x.put("oiWallsAvailable", "NIFTY".equals(s.spec.name()));
            x.put("levelsNote", s.levelsNote);
            x.put("tradesToday", s.trades);
            x.put("lossesToday", s.losses);
            x.put("lastDecision", s.lastDecision);
            if (s.open != null) {
                OpenTrade o = s.open;
                Map<String, Object> op = new LinkedHashMap<>();
                op.put("id", o.id);
                op.put("side", o.side > 0 ? "LONG" : "SHORT");
                op.put("entry", o.entry);
                op.put("stop", o.stop);
                op.put("target", o.target);
                op.put("level", o.level);
                op.put("at", o.at.toString());
                if (b != null && b.bid() > 0) {
                    double px = o.side > 0 ? b.bid() : b.ask();
                    int qty = o.lot * o.lots;
                    double gross = o.side * (px - o.entry) * qty;
                    double chargesEst = costs.future(o.side > 0, o.entry, qty) + costs.future(o.side < 0, px, qty);
                    op.put("mark", px);
                    op.put("unrealizedGross", FlowMath.round(gross));
                    op.put("chargesEst", FlowMath.round(chargesEst));
                    op.put("unrealized", FlowMath.round(gross - chargesEst));
                }
                x.put("open", op);
            }
            list.add(x);
        }
        m.put("instruments", list);
        m.put("rules", rules.describe());
        return m;
    }

    public List<Map<String, Object>> trades(int days) {
        LocalDate from = LocalDate.now(MarketCalendar.IST).minusDays(Math.max(0, days - 1));
        return jdbc.queryForList("""
                SELECT id, to_char(day, 'YYYY-MM-DD') AS day, symbol, contract, side, lots, lot,
                       to_char(entry_at, 'YYYY-MM-DD HH24:MI:SS') AS entry_at, entry, initial_stop, stop, target, risk_pts, level, target_from,
                       to_char(exit_at, 'YYYY-MM-DD HH24:MI:SS') AS exit_at, exit, exit_reason, points, charges, net, status
                FROM flow_trades WHERE day >= ? ORDER BY entry_at DESC LIMIT 300""", java.sql.Date.valueOf(from));
    }

    public List<Map<String, Object>> decisions(LocalDate d) {
        return jdbc.queryForList("SELECT to_char(ts, 'YYYY-MM-DD HH24:MI:SS') AS ts, symbol, status, reason, info FROM flow_decisions WHERE day = ? ORDER BY ts DESC LIMIT 200",
                java.sql.Date.valueOf(d));
    }

    public List<Map<String, Object>> bars(String symbol, LocalDate d) {
        return jdbc.queryForList("SELECT to_char(ts, 'YYYY-MM-DD HH24:MI:SS') AS ts, open, high, low, close, volume, buy_vol, sell_vol, oi, vwap FROM flow_bars WHERE symbol = ? AND day = ? ORDER BY ts",
                symbol, java.sql.Date.valueOf(d));
    }

    /** Totals of all closed paper trades. */
    public Map<String, Object> summary() {
        Map<String, Object> m = new LinkedHashMap<>(jdbc.queryForMap("""
                SELECT count(*) AS trades, count(*) FILTER (WHERE net > 0) AS wins, coalesce(sum(net), 0) AS net,
                       count(DISTINCT day) AS days, to_char(min(day), 'YYYY-MM-DD') AS since
                FROM flow_trades WHERE status = 'CLOSED'"""));
        m.put("open", jdbc.queryForObject("SELECT count(*) FROM flow_trades WHERE status = 'OPEN'", Long.class));
        return m;
    }

    static Map<String, Object> levelMap(FlowStrategy.Level l) {
        String tier = switch (l.name()) {
            case "PDH", "PDL", "P_POC", "CALL_OI", "PUT_OI", "VWAP" -> "MAJOR";
            case "OR_HIGH", "OR_LOW" -> "KEY";
            default -> "SECONDARY";
        };
        return Map.of("name", l.name(), "price", FlowMath.round(l.price()), "tier", tier);
    }

    Set<String> names() {
        return syms.keySet();
    }
}
