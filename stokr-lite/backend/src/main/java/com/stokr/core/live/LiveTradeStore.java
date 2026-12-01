package com.stokr.core.live;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.stokr.core.cost.CostModel;
import com.stokr.core.engine.ClosedTrade;
import com.stokr.core.engine.OpenTrade;
import com.stokr.core.engine.TradeListener;
import com.stokr.core.engine.TradePlan;
import com.stokr.core.market.ExpiryCalendar;
import com.stokr.core.market.NfoSymbols;
import com.stokr.core.model.Leg;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Component;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;

/**
 * Persists live (paper) trades from the engine: options into live_positions, cash into
 * cash_positions, so the existing history tables keep one record of everything. The engine's
 * own state is stored alongside so open trades resume after a restart.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class LiveTradeStore implements TradeListener {

    static final String BROKER = "PAPER";
    private static final int MAX_EVENTS = 200;

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final List<Map<String, Object>> events = Collections.synchronizedList(new LinkedList<>());
    private ExpiryCalendar calendar;

    void setCalendar(ExpiryCalendar calendar) {
        this.calendar = calendar;
    }

    /** Recent rejections and notes, newest first, for the status page. */
    public List<Map<String, Object>> recentEvents() {
        synchronized (events) {
            return new ArrayList<>(events);
        }
    }

    private void event(String type, String strategyId, String message) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("at", java.time.LocalDateTime.now(com.stokr.marketdata.MarketCalendar.IST).withNano(0).toString());
        e.put("type", type);
        e.put("strategy", strategyId);
        e.put("message", message);
        synchronized (events) {
            events.add(0, e);
            while (events.size() > MAX_EVENTS) events.remove(events.size() - 1);
        }
    }

    // ------------------------------------------------------------------ TradeListener

    @Override
    public void onOpen(OpenTrade t) {
        try {
            if (t.product == CostModel.Product.OPTIONS) insertOption(t); else insertCash(t);
            event("OPEN", t.strategyId, t.reference + ": " + t.reason);
        } catch (Exception e) {
            log.error("could not persist opened trade {} {}: {}", t.strategyId, t.reference, e.getMessage());
            event("ERROR", t.strategyId, "Could not save opened trade: " + e.getMessage());
        }
    }

    @Override
    public void onMark(OpenTrade t) {
        if (t.storeId == null) return;
        try {
            String state = json.writeValueAsString(TradeState.of(t));
            if (t.product == CostModel.Product.OPTIONS) {
                jdbc.update("UPDATE live_positions SET current_pnl = ?, peak_pnl = ?, engine_state = ? WHERE id = ?",
                        round(t.lastPnl), round(t.peakPnl), state, t.storeId);
            } else {
                jdbc.update("UPDATE cash_positions SET current_pnl = ?, stop_loss_price = ?, engine_state = ? WHERE id = ?",
                        round(t.lastPnl), t.rules.priceStopBelow, state, t.storeId);
            }
        } catch (Exception e) {
            log.warn("could not update mark for trade {}: {}", t.id, e.getMessage());
        }
    }

    @Override
    public void onClose(OpenTrade t, ClosedTrade c) {
        try {
            String state = json.writeValueAsString(TradeState.of(t));
            if (t.product == CostModel.Product.OPTIONS) {
                jdbc.update("UPDATE live_positions SET status = 'CLOSED', exit_reason = ?, exited_at = ?, current_pnl = ?, "
                                + "legs_json = ?, engine_state = ? WHERE engine_trade_id = ?",
                        c.exitReason(), Timestamp.valueOf(c.exitTime()), round(c.netPnl()),
                        json.writeValueAsString(legs(t, c.exitPrices())), state, t.id);
            } else {
                jdbc.update("UPDATE cash_positions SET status = 'CLOSED', error_message = ?, exited_at = ?, exit_price = ?, "
                                + "current_pnl = ?, engine_state = ? WHERE engine_trade_id = ?",
                        c.exitReason(), Timestamp.valueOf(c.exitTime()), round(c.exitPrices()[0]), round(c.netPnl()), state, t.id);
            }
            event("CLOSE", t.strategyId, t.reference + " " + c.exitReason() + " net " + Math.round(c.netPnl()));
        } catch (Exception e) {
            log.error("could not persist closed trade {}: {}", t.id, e.getMessage());
            event("ERROR", t.strategyId, "Could not save closed trade: " + e.getMessage());
        }
    }

    @Override
    public void onRejected(TradePlan plan, String reason) {
        event("REJECTED", plan.strategyId(), plan.reference() + ": " + reason);
    }

    @Override
    public void onNote(String strategyId, String message) {
        event("NOTE", strategyId, message);
    }

    // ------------------------------------------------------------------ load

    /** Open trades this engine owns, for resuming after a restart. */
    public List<OpenTrade> loadOpen() {
        List<OpenTrade> out = new ArrayList<>();
        String sql = "SELECT id, engine_state FROM live_positions WHERE status = 'OPEN' AND engine_trade_id IS NOT NULL "
                + "UNION ALL SELECT id, engine_state FROM cash_positions WHERE status = 'OPEN' AND engine_trade_id IS NOT NULL";
        jdbc.query(sql, rs -> {
            try {
                OpenTrade t = json.readValue(rs.getString("engine_state"), TradeState.class).toOpenTrade();
                t.storeId = rs.getLong("id");
                out.add(t);
            } catch (Exception e) {
                log.error("could not restore open trade row {}: {}", rs.getLong("id"), e.getMessage());
            }
        });
        return out;
    }

    /** OPEN positions not owned by this engine (left over from older code); they need a manual decision. */
    public List<Map<String, Object>> unmanagedOpen() {
        List<Map<String, Object>> out = new ArrayList<>();
        out.addAll(jdbc.queryForList("SELECT id, strategy_type, underlying AS instrument, broker, entered_at, current_pnl "
                + "FROM live_positions WHERE status = 'OPEN' AND engine_trade_id IS NULL ORDER BY entered_at"));
        out.addAll(jdbc.queryForList("SELECT id, strategy_type, symbol AS instrument, broker, entered_at, current_pnl "
                + "FROM cash_positions WHERE status = 'OPEN' AND engine_trade_id IS NULL ORDER BY entered_at"));
        return out;
    }

    // ------------------------------------------------------------------ inserts

    private void insertOption(OpenTrade t) throws Exception {
        Leg first = t.legs.get(0);
        int lotSize = t.meta.get("lots") instanceof Number n && n.intValue() > 0 ? first.quantity() / n.intValue() : first.quantity();
        int lots = t.meta.get("lots") instanceof Number n ? n.intValue() : 1;
        String legsJson = json.writeValueAsString(legs(t, null));
        String state = json.writeValueAsString(TradeState.of(t));
        GeneratedKeyHolder key = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement("INSERT INTO live_positions (user_id, broker, underlying, strike, action, "
                    + "strategy_type, expiry_date, lots, lot_size, entry_cost, current_pnl, status, legs_json, max_loss_amount, "
                    + "max_profit_amount, peak_pnl, hold_type, entered_at, created_at, engine_trade_id, engine_state) "
                    + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'OPEN', ?, ?, ?, 0, 'INTRADAY', ?, now(), ?, ?)",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setLong(1, 1L);
            ps.setString(2, BROKER);
            ps.setString(3, t.reference);
            ps.setInt(4, first.contract().strike());
            ps.setString(5, t.reason);
            ps.setString(6, t.strategyId);
            ps.setDate(7, java.sql.Date.valueOf(first.contract().expiry()));
            ps.setInt(8, lots);
            ps.setInt(9, lotSize);
            ps.setDouble(10, round(t.netEntryPremium()));
            ps.setDouble(11, round(t.lastPnl));
            ps.setString(12, legsJson);
            ps.setObject(13, t.rules.maxLoss);
            ps.setObject(14, t.rules.target);
            ps.setTimestamp(15, Timestamp.valueOf(t.entryTime));
            ps.setString(16, t.id);
            ps.setString(17, state);
            return ps;
        }, key);
        t.storeId = idOf(key);
    }

    private void insertCash(OpenTrade t) throws Exception {
        Leg l = t.legs.get(0);
        String state = json.writeValueAsString(TradeState.of(t));
        GeneratedKeyHolder key = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement("INSERT INTO cash_positions (symbol, strategy_type, side, quantity, "
                    + "entry_price, stop_loss_price, current_pnl, status, broker, entered_at, created_at, engine_trade_id, "
                    + "engine_state) VALUES (?, ?, ?, ?, ?, ?, ?, 'OPEN', ?, ?, now(), ?, ?)", Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, l.equitySymbol());
            ps.setString(2, t.strategyId);
            ps.setString(3, l.side().name());
            ps.setInt(4, l.quantity());
            ps.setDouble(5, round(t.entryPrices[0]));
            ps.setObject(6, t.rules.priceStopBelow);
            ps.setDouble(7, round(t.lastPnl));
            ps.setString(8, BROKER);
            ps.setTimestamp(9, Timestamp.valueOf(t.entryTime));
            ps.setString(10, t.id);
            ps.setString(11, state);
            return ps;
        }, key);
        t.storeId = idOf(key);
    }

    private static Long idOf(GeneratedKeyHolder key) {
        Map<String, Object> keys = key.getKeys();
        Object id = keys != null ? keys.get("id") : null;
        return id instanceof Number n ? n.longValue() : null;
    }

    /** Legs in the shape the positions page already reads. */
    private List<Map<String, Object>> legs(OpenTrade t, double[] exitPrices) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (int i = 0; i < t.legs.size(); i++) {
            Leg l = t.legs.get(i);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("symbol", calendar != null ? NfoSymbols.of(l.contract(), calendar) : l.contract().toString());
            m.put("strike", l.contract().strike());
            m.put("optionType", l.contract().type().name());
            m.put("side", l.side().name());
            m.put("qty", l.quantity());
            m.put("entryPrice", t.entryPrices[i]);
            if (exitPrices != null) m.put("exitPrice", exitPrices[i]);
            out.add(m);
        }
        return out;
    }

    private static double round(double v) {
        return Math.round(v * 100) / 100.0;
    }
}
