package com.stokr.research;

import com.stokr.arbitrage.FuturesInstrument;
import com.stokr.arbitrage.KiteInstruments;
import com.stokr.core.data.KiteHistoricalClient;
import com.stokr.marketdata.MarketCalendar;
import com.stokr.research.PostDropMath.Bar;
import com.stokr.research.PostDropMath.Row;
import com.stokr.zerodha.ZerodhaSession;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Post-drop stock experiment, PAPER ONLY: it never places, modifies or suggests an order, and nothing reads it to trade.
 * Each trading day after the close it records the F&O stock list as it stands (point-in-time eligibility), stores that
 * day's daily bars for those stocks and NIFTYBEES from Kite, and replays {@link PostDropMath}'s fixed rules over every
 * day recorded since the experiment started. The replay is deterministic, so re-running a day changes nothing.
 */
@Slf4j
@Service
public class PostDropLedger {

    static final String MARKET = "NIFTYBEES";

    private final JdbcTemplate jdbc;
    private final KiteInstruments instruments;
    private final KiteHistoricalClient history;
    private final ZerodhaSession zerodha;
    private final HttpClient web = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).build();
    private LocalDate tokensOn;
    private Map<String, String> tokens = Map.of();

    @Value("${stokr.research.post-drop.enabled:true}")
    boolean enabled = true;

    public PostDropLedger(JdbcTemplate jdbc, KiteInstruments instruments, KiteHistoricalClient history, ZerodhaSession zerodha) {
        this.jdbc = jdbc;
        this.instruments = instruments;
        this.history = history;
        this.zerodha = zerodha;
    }

    @Scheduled(cron = "0 25 16 * * MON-FRI", zone = "Asia/Kolkata")
    public void daily() {
        LocalDate d = LocalDate.now(MarketCalendar.IST);
        if (enabled && MarketCalendar.isTradingDay(d)) run(d);
    }

    /** Record today's eligibility and bars, then replay the ledger. */
    public synchronized Map<String, Object> run(LocalDate day) {
        Map<String, Object> out = new LinkedHashMap<>();
        LocalDateTime now = LocalDateTime.now(MarketCalendar.IST).truncatedTo(ChronoUnit.MINUTES);
        long t0 = System.currentTimeMillis();
        int missing = 0, stored = 0;
        try {
            if (!zerodha.ready()) throw new IllegalStateException("Zerodha not connected");
            // a manual run on a weekend/holiday must not record a universe for a day with no market (it showed as 219 missing bars)
            for (LocalDate d : jdbc.queryForList("SELECT DISTINCT day FROM postdrop_universe WHERE day >= ?::date - 30", LocalDate.class, Date.valueOf(day)))
                if (!MarketCalendar.isTradingDay(d)) jdbc.update("DELETE FROM postdrop_universe WHERE day = ?", Date.valueOf(d));
            // eligibility can only be recorded on the day itself (the list changes); never back-filled
            if (day.equals(LocalDate.now(MarketCalendar.IST)) && MarketCalendar.isTradingDay(day)) {
                Set<String> names = instruments.stockFutures(day).stream().map(FuturesInstrument::name).collect(Collectors.toCollection(TreeSet::new));
                jdbc.batchUpdate("INSERT INTO postdrop_universe (day, symbol) VALUES (?,?) ON CONFLICT DO NOTHING",
                        names.stream().map(s -> new Object[]{Date.valueOf(day), s}).toList());
                out.put("eligible", names.size());
            }
            List<String> syms = jdbc.queryForList("SELECT DISTINCT symbol FROM postdrop_universe WHERE day >= ?::date - 10", String.class, Date.valueOf(day));
            List<String> all = new ArrayList<>(syms);
            all.add(MARKET);
            Map<String, String> tok = tokens(day);
            for (String s : all) {
                String token = tok.get(s);
                if (token == null) {
                    missing++;
                    continue;
                }
                LocalDate last = jdbc.queryForObject("SELECT max(day) FROM postdrop_bars WHERE symbol=?", LocalDate.class, s);
                LocalDate from = last == null ? day.minusDays(45) : last.plusDays(1);
                if (from.isAfter(day)) continue;
                try {
                    List<com.stokr.core.model.Bar> bars = history.fetchToken(token, "day", from, day);
                    List<Object[]> rows = bars.stream().map(b -> new Object[]{Date.valueOf(b.time().toLocalDate()), s, b.open(), b.high(), b.low(),
                            b.close(), b.volume()}).toList();
                    jdbc.batchUpdate("""
                            INSERT INTO postdrop_bars (day, symbol, open, high, low, close, volume) VALUES (?,?,?,?,?,?,?)
                            ON CONFLICT (day, symbol) DO UPDATE SET open=EXCLUDED.open, high=EXCLUDED.high, low=EXCLUDED.low,
                            close=EXCLUDED.close, volume=EXCLUDED.volume""", rows);
                    stored += rows.size();
                    if (rows.stream().noneMatch(r -> r[0].equals(Date.valueOf(day)))) missing++;
                } catch (Exception e) {
                    missing++;
                    log.warn("post-drop bars {} failed: {}", s, e.getMessage());
                }
            }
            out.put("barsStored", stored);
            out.put("missingToday", missing);
            out.put("ledgerRows", replay());
            health(now, true, (int) (System.currentTimeMillis() - t0), stored, missing, null);
        } catch (Exception e) {
            out.put("error", String.valueOf(e.getMessage()));
            health(now, false, (int) (System.currentTimeMillis() - t0), stored, missing, e.getMessage());
        }
        return out;
    }

    private void health(LocalDateTime ts, boolean ok, int ms, int items, int missing, String error) {
        try {
            jdbc.update("INSERT INTO research_health (ts, recorder, ok, ms, items, missing, error) VALUES (?,?,?,?,?,?,?) ON CONFLICT DO NOTHING",
                    Timestamp.valueOf(ts), "postdrop", ok, ms, items, missing, error == null ? null : error.substring(0, Math.min(500, error.length())));
        } catch (Exception e) {
            log.warn("research health write failed: {}", e.getMessage());
        }
    }

    /** NSE EQ trading symbol -> Kite instrument token, from the daily instruments list. */
    private Map<String, String> tokens(LocalDate day) throws Exception {
        if (day.equals(tokensOn) && !tokens.isEmpty()) return tokens;
        String t = zerodha.accessToken();
        if (t == null) throw new IllegalStateException("Zerodha is not connected");
        HttpResponse<String> r = web.send(HttpRequest.newBuilder(URI.create("https://api.kite.trade/instruments/NSE"))
                .header("X-Kite-Version", "3").header("Authorization", "token " + zerodha.apiKey() + ":" + t)
                .timeout(Duration.ofSeconds(60)).GET().build(), HttpResponse.BodyHandlers.ofString());
        if (r.statusCode() != 200) throw new IllegalStateException("Kite NSE instruments HTTP " + r.statusCode());
        tokens = equityTokens(r.body());
        tokensOn = day;
        return tokens;
    }

    static Map<String, String> equityTokens(String csv) {
        Map<String, String> out = new HashMap<>();
        String[] lines = csv.split("\n");
        if (lines.length == 0) return out;
        Map<String, Integer> col = new HashMap<>();
        String[] h = lines[0].trim().split(",");
        for (int i = 0; i < h.length; i++) col.put(h[i].trim(), i);
        Integer ty = col.get("instrument_type"), seg = col.get("segment"), sym = col.get("tradingsymbol"), tk = col.get("instrument_token");
        if (ty == null || seg == null || sym == null || tk == null) return out;
        for (int n = 1; n < lines.length; n++) {
            String[] f = lines[n].trim().split(",", -1);
            if (f.length < h.length) continue;
            if ("EQ".equals(f[ty]) && "NSE".equals(f[seg])) out.put(f[sym].replace("\"", ""), f[tk]);
        }
        return out;
    }

    /** Recompute the whole ledger from recorded data. */
    public synchronized int replay() {
        Map<String, NavigableMap<LocalDate, Bar>> bars = new HashMap<>();
        jdbc.query("SELECT * FROM postdrop_bars ORDER BY day", rs -> {
            LocalDate d = rs.getDate("day").toLocalDate();
            bars.computeIfAbsent(rs.getString("symbol"), k -> new TreeMap<>()).put(d, new Bar(d, rs.getDouble("open"), rs.getDouble("high"),
                    rs.getDouble("low"), rs.getDouble("close"), rs.getLong("volume")));
        });
        Map<LocalDate, Set<String>> universe = new TreeMap<>();
        jdbc.query("SELECT day, symbol FROM postdrop_universe", rs -> {
            universe.computeIfAbsent(rs.getDate(1).toLocalDate(), k -> new HashSet<>()).add(rs.getString(2));
        });
        NavigableMap<LocalDate, Bar> market = bars.getOrDefault(MARKET, new TreeMap<>());
        if (universe.isEmpty() || market.isEmpty()) return 0;
        LocalDate start = ((TreeMap<LocalDate, Set<String>>) universe).firstKey();
        List<LocalDate> days = market.keySet().stream().filter(MarketCalendar::isTradingDay).sorted().toList();
        List<Row> rows = PostDropMath.replay(bars, universe, market, days, start);
        jdbc.update("DELETE FROM postdrop_ledger");
        jdbc.batchUpdate("""
                INSERT INTO postdrop_ledger (signal_day, symbol, variant, in_portfolio, excess_ret, vol_ratio, status, entry_day, entry_price, qty,
                  exit_day, exit_price, exit_reason, gross, charges, net, max_adverse, market_ret) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""",
                rows.stream().map(r -> new Object[]{Date.valueOf(r.signalDay()), r.symbol(), r.variant(), r.inPortfolio(), r.excessRet(), r.volRatio(),
                        r.status(), r.entryDay() == null ? null : Date.valueOf(r.entryDay()), r.entryPrice(), r.qty(),
                        r.exitDay() == null ? null : Date.valueOf(r.exitDay()), r.exitPrice(), r.exitReason(), r.gross(), r.charges(), r.net(),
                        r.maxAdverse(), Double.isNaN(r.marketRet()) ? null : r.marketRet()}).toList());
        return rows.size();
    }

    public Map<String, Object> report() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("mode", "PAPER ONLY - nothing is ordered; rules fixed 17 Dec 2026");
        List<Row> rows = jdbc.query("SELECT * FROM postdrop_ledger ORDER BY signal_day, symbol", (rs, i) -> new Row(
                rs.getDate("signal_day").toLocalDate(), rs.getString("symbol"), rs.getString("variant"), rs.getBoolean("in_portfolio"),
                rs.getDouble("excess_ret"), rs.getDouble("vol_ratio"), rs.getString("status"),
                rs.getDate("entry_day") == null ? null : rs.getDate("entry_day").toLocalDate(), rs.getDouble("entry_price"), rs.getInt("qty"),
                rs.getDate("exit_day") == null ? null : rs.getDate("exit_day").toLocalDate(), rs.getDouble("exit_price"), rs.getString("exit_reason"),
                rs.getDouble("gross"), rs.getDouble("charges"), rs.getDouble("net"), rs.getDouble("max_adverse"),
                rs.getObject("market_ret") == null ? Double.NaN : rs.getDouble("market_ret")));
        out.put("verdict", PostDropMath.verdict(rows));
        out.put("eligibleDays", jdbc.queryForList("SELECT day, count(*) AS stocks FROM postdrop_universe GROUP BY day ORDER BY day DESC LIMIT 10"));
        out.put("byVariant", jdbc.queryForList("""
                SELECT variant, in_portfolio, count(*) AS signals, count(*) FILTER (WHERE status='CLOSED') AS closed,
                       round(sum(net) FILTER (WHERE status='CLOSED')::numeric, 0) AS net, round(avg(net) FILTER (WHERE status='CLOSED')::numeric, 0) AS mean,
                       round(min(net) FILTER (WHERE status='CLOSED')::numeric, 0) AS worst, round(min(max_adverse)::numeric, 0) AS worst_mark,
                       count(*) FILTER (WHERE exit_reason='STOP') AS stops
                FROM postdrop_ledger GROUP BY 1,2 ORDER BY 1,2"""));
        out.put("whenMarketFell", jdbc.queryForList("""
                SELECT variant, count(*) AS trades, round(avg(net)::numeric, 0) AS mean, round(min(net)::numeric, 0) AS worst
                FROM postdrop_ledger WHERE status='CLOSED' AND market_ret < -0.03 GROUP BY 1 ORDER BY 1"""));
        out.put("openOrPending", jdbc.queryForList("SELECT * FROM postdrop_ledger WHERE status IN ('OPEN','PENDING') ORDER BY signal_day"));
        out.put("recent", jdbc.queryForList("SELECT * FROM postdrop_ledger ORDER BY signal_day DESC, excess_ret LIMIT 30"));
        out.put("barsPerDay", jdbc.queryForList("""
                SELECT u.day, count(*) AS eligible, count(b.symbol) AS with_bar FROM postdrop_universe u
                LEFT JOIN postdrop_bars b ON b.day = u.day AND b.symbol = u.symbol GROUP BY u.day ORDER BY u.day DESC LIMIT 10"""));
        out.put("health", jdbc.queryForList("SELECT * FROM research_health WHERE recorder='postdrop' ORDER BY ts DESC LIMIT 10"));
        return out;
    }
}
