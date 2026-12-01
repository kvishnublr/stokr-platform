package com.stokr.core.data;

import com.stokr.core.backtest.BarSource;
import com.stokr.core.model.Bar;
import com.stokr.core.model.Contract;
import com.stokr.core.model.OptionType;
import com.stokr.core.model.Quote;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Stored history (market_bars, option_quote_snapshots, fo_bhavcopy) and the backtest data source over it. */
@Repository
@RequiredArgsConstructor
public class MarketDataStore implements BarSource {

    public static final String MINUTE = "minute";
    public static final String DAY = "day";

    private final JdbcTemplate jdbc;

    private static final RowMapper<Bar> BAR = (rs, i) -> new Bar(rs.getTimestamp("ts").toLocalDateTime(),
            rs.getDouble("open"), rs.getDouble("high"), rs.getDouble("low"), rs.getDouble("close"), rs.getLong("volume"));

    // ------------------------------------------------------------------ BarSource

    @Override
    public List<Bar> minuteBars(String symbol, LocalDateTime from, LocalDateTime to) {
        return jdbc.query("SELECT ts, open, high, low, close, volume FROM market_bars "
                        + "WHERE symbol = ? AND timeframe = 'minute' AND ts >= ? AND ts < ? ORDER BY ts",
                BAR, symbol, Timestamp.valueOf(from), Timestamp.valueOf(to));
    }

    /** Stored daily bars; when a symbol has none, they are built from its minute bars. */
    @Override
    public List<Bar> dailyBars(String symbol, LocalDate from, LocalDate to) {
        List<Bar> stored = jdbc.query("SELECT ts, open, high, low, close, volume FROM market_bars "
                        + "WHERE symbol = ? AND timeframe = 'day' AND ts >= ? AND ts < ? ORDER BY ts",
                BAR, symbol, Timestamp.valueOf(from.atStartOfDay()), Timestamp.valueOf(to.plusDays(1).atStartOfDay()));
        if (!stored.isEmpty()) return stored;
        return jdbc.query("SELECT date_trunc('day', ts) AS ts, "
                        + "(array_agg(open ORDER BY ts))[1] AS open, max(high) AS high, min(low) AS low, "
                        + "(array_agg(close ORDER BY ts DESC))[1] AS close, sum(volume) AS volume "
                        + "FROM market_bars WHERE symbol = ? AND timeframe = 'minute' AND ts >= ? AND ts < ? "
                        + "GROUP BY date_trunc('day', ts) ORDER BY 1",
                BAR, symbol, Timestamp.valueOf(from.atStartOfDay()), Timestamp.valueOf(to.plusDays(1).atStartOfDay()));
    }

    @Override
    public Map<LocalDateTime, Map<String, Quote>> recordedQuotes(String underlying, LocalDate day) {
        Map<LocalDateTime, Map<String, Quote>> out = new HashMap<>();
        jdbc.query("SELECT ts, expiry, strike, option_type, bid, ask, ltp FROM option_quote_snapshots "
                        + "WHERE underlying = ? AND ts >= ? AND ts < ?",
                rs -> {
                    LocalDateTime ts = rs.getTimestamp("ts").toLocalDateTime();
                    Contract c = new Contract(underlying, rs.getDate("expiry").toLocalDate(), rs.getInt("strike"),
                            OptionType.valueOf(rs.getString("option_type")));
                    out.computeIfAbsent(ts, k -> new HashMap<>())
                            .put(c.key(), new Quote(rs.getDouble("bid"), rs.getDouble("ask"), rs.getDouble("ltp"), false, ts));
                },
                underlying, Timestamp.valueOf(day.atStartOfDay()), Timestamp.valueOf(day.plusDays(1).atStartOfDay()));
        return out;
    }

    // ------------------------------------------------------------------ writes

    public int saveBars(String symbol, String timeframe, List<Bar> bars) {
        if (bars.isEmpty()) return 0;
        List<Object[]> args = new ArrayList<>(bars.size());
        for (Bar b : bars) {
            args.add(new Object[]{symbol, timeframe, Timestamp.valueOf(b.time()), b.open(), b.high(), b.low(), b.close(), b.volume()});
        }
        jdbc.batchUpdate("INSERT INTO market_bars (symbol, timeframe, ts, open, high, low, close, volume) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT (symbol, timeframe, ts) DO UPDATE SET "
                + "open = EXCLUDED.open, high = EXCLUDED.high, low = EXCLUDED.low, close = EXCLUDED.close, "
                + "volume = EXCLUDED.volume", args);
        return bars.size();
    }

    public record SnapshotRow(LocalDateTime ts, Contract contract, double bid, double ask, double ltp, long volume, long oi) {}

    public int saveSnapshots(List<SnapshotRow> rows) {
        if (rows.isEmpty()) return 0;
        List<Object[]> args = new ArrayList<>(rows.size());
        for (SnapshotRow r : rows) {
            Contract c = r.contract();
            args.add(new Object[]{Timestamp.valueOf(r.ts()), c.underlying(), java.sql.Date.valueOf(c.expiry()), c.strike(),
                    c.type().name(), r.bid(), r.ask(), r.ltp(), r.volume(), r.oi()});
        }
        jdbc.batchUpdate("INSERT INTO option_quote_snapshots (ts, underlying, expiry, strike, option_type, bid, ask, ltp, volume, oi) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING", args);
        return rows.size();
    }

    /** Recorded option quotes on the hour and half hour (a sample for calibration), oldest first. */
    public List<SnapshotRow> snapshotSample(String underlying, LocalDate from, LocalDate to) {
        return jdbc.query("SELECT ts, expiry, strike, option_type, bid, ask, ltp, volume, oi FROM option_quote_snapshots "
                        + "WHERE underlying = ? AND ts >= ? AND ts < ? AND extract(minute FROM ts) IN (0, 30) ORDER BY ts",
                (rs, i) -> new SnapshotRow(rs.getTimestamp("ts").toLocalDateTime(),
                        new Contract(underlying, rs.getDate("expiry").toLocalDate(), rs.getInt("strike"),
                                OptionType.valueOf(rs.getString("option_type"))),
                        rs.getDouble("bid"), rs.getDouble("ask"), rs.getDouble("ltp"), rs.getLong("volume"), rs.getLong("oi")),
                underlying, Timestamp.valueOf(from.atStartOfDay()), Timestamp.valueOf(to.plusDays(1).atStartOfDay()));
    }

    public int deleteSnapshotsBefore(LocalDate day) {
        return jdbc.update("DELETE FROM option_quote_snapshots WHERE ts < ?", Timestamp.valueOf(day.atStartOfDay()));
    }

    /**
     * Bhavcopy closes as quotes. NSE publishes no closing bid/ask, so a half-spread of 0.5% of the
     * price (at least 5 paise) is assumed around the close; the fill model adds slippage on top.
     */
    @Override
    public Map<String, Quote> eodOptionQuotes(String underlying, LocalDate day) {
        Map<String, Quote> out = new HashMap<>();
        LocalDateTime ts = day.atTime(15, 30);
        for (BhavRow r : bhavcopy(underlying, day)) {
            if (r.close() <= 0 || r.volume() <= 0) continue;
            double half = Math.max(0.05, r.close() * 0.005);
            Contract c = new Contract(underlying, r.expiry(), (int) Math.round(r.strike()), OptionType.valueOf(r.type()));
            out.put(c.key(), new Quote(Math.max(0.05, r.close() - half), r.close() + half, r.close(), false, ts));
        }
        return out;
    }

    public record BhavRow(LocalDate date, String symbol, LocalDate expiry, double strike, String type, double open,
                          double high, double low, double close, double settle, long volume, long oi) {}

    public int saveBhavcopy(List<BhavRow> rows) {
        if (rows.isEmpty()) return 0;
        List<Object[]> args = new ArrayList<>(rows.size());
        for (BhavRow r : rows) {
            args.add(new Object[]{java.sql.Date.valueOf(r.date()), r.symbol(), java.sql.Date.valueOf(r.expiry()), r.strike(),
                    r.type(), r.open(), r.high(), r.low(), r.close(), r.settle(), r.volume(), r.oi()});
        }
        jdbc.batchUpdate("INSERT INTO fo_bhavcopy (trade_date, symbol, expiry, strike, option_type, open, high, low, close, "
                + "settle, volume, oi) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING", args);
        return rows.size();
    }

    public List<BhavRow> bhavcopy(String symbol, LocalDate day) {
        return jdbc.query("SELECT * FROM fo_bhavcopy WHERE symbol = ? AND trade_date = ?",
                (rs, i) -> new BhavRow(rs.getDate("trade_date").toLocalDate(), rs.getString("symbol"),
                        rs.getDate("expiry").toLocalDate(), rs.getDouble("strike"), rs.getString("option_type"),
                        rs.getDouble("open"), rs.getDouble("high"), rs.getDouble("low"), rs.getDouble("close"),
                        rs.getDouble("settle"), rs.getLong("volume"), rs.getLong("oi")),
                symbol, java.sql.Date.valueOf(day));
    }

    public List<LocalDate> bhavcopyDays(String symbol, LocalDate from, LocalDate to) {
        return jdbc.queryForList("SELECT DISTINCT trade_date FROM fo_bhavcopy WHERE symbol = ? AND trade_date BETWEEN ? AND ? "
                        + "ORDER BY trade_date", java.sql.Date.class, symbol, java.sql.Date.valueOf(from), java.sql.Date.valueOf(to))
                .stream().map(java.sql.Date::toLocalDate).toList();
    }

    /** Date of the oldest stored bar, or null when there is none. */
    public LocalDate earliestBar(String symbol, String timeframe) {
        Timestamp t = jdbc.queryForObject("SELECT min(ts) FROM market_bars WHERE symbol = ? AND timeframe = ?",
                Timestamp.class, symbol, timeframe);
        return t == null ? null : t.toLocalDateTime().toLocalDate();
    }

    // ------------------------------------------------------------------ coverage

    /** What history is stored: per symbol and timeframe, first/last bar and how many. */
    public List<Map<String, Object>> coverage() {
        List<Map<String, Object>> out = new ArrayList<>();
        jdbc.query("SELECT symbol, timeframe, min(ts) AS first_ts, max(ts) AS last_ts, count(*) AS n "
                + "FROM market_bars GROUP BY symbol, timeframe ORDER BY symbol, timeframe", rs -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("symbol", rs.getString("symbol"));
            m.put("timeframe", rs.getString("timeframe"));
            m.put("from", rs.getTimestamp("first_ts").toLocalDateTime().toString());
            m.put("to", rs.getTimestamp("last_ts").toLocalDateTime().toString());
            m.put("bars", rs.getLong("n"));
            out.add(m);
        });
        jdbc.query("SELECT underlying, min(ts) AS first_ts, max(ts) AS last_ts, count(DISTINCT ts) AS n "
                + "FROM option_quote_snapshots GROUP BY underlying ORDER BY underlying", rs -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("symbol", rs.getString("underlying") + " options");
            m.put("timeframe", "recorded quotes");
            m.put("from", rs.getTimestamp("first_ts").toLocalDateTime().toString());
            m.put("to", rs.getTimestamp("last_ts").toLocalDateTime().toString());
            m.put("bars", rs.getLong("n"));
            out.add(m);
        });
        jdbc.query("SELECT symbol, min(trade_date) AS f, max(trade_date) AS t, count(DISTINCT trade_date) AS n "
                + "FROM fo_bhavcopy GROUP BY symbol ORDER BY symbol", rs -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("symbol", rs.getString("symbol") + " options");
            m.put("timeframe", "NSE bhavcopy (EOD)");
            m.put("from", rs.getDate("f").toLocalDate().toString());
            m.put("to", rs.getDate("t").toLocalDate().toString());
            m.put("bars", rs.getLong("n"));
            out.add(m);
        });
        return out;
    }
}
