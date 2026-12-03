package com.stokr.swing;

import com.stokr.arbitrage.FuturesInstrument;
import com.stokr.arbitrage.KiteInstruments;
import com.stokr.core.data.KiteHistoricalClient;
import com.stokr.core.data.MarketDataStore;
import com.stokr.core.model.Bar;
import com.stokr.marketdata.MarketCalendar;
import com.stokr.zerodha.ZerodhaSession;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Daily bars for the swing universe (every NSE stock with futures, plus NIFTYBEES), stored in
 * market_bars as "NSE:SYMBOL". The universe and its Kite tokens are kept in swing_universe.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SwingData {

    public static final String ETF = "NIFTYBEES";

    private final KiteInstruments nfo;
    private final KiteHistoricalClient kite;
    private final MarketDataStore store;
    private final ZerodhaSession zerodha;
    private final JdbcTemplate jdbc;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).build();
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "swing-data");
        t.setDaemon(true);
        return t;
    });
    private volatile Map<String, Object> status = Map.of("state", "IDLE");

    public static String key(String symbol) {
        return "NSE:" + symbol;
    }

    public Map<String, Object> status() {
        Map<String, Object> m = new LinkedHashMap<>(status);
        m.put("universe", jdbc.queryForObject("SELECT count(*) FROM swing_universe WHERE kind = 'STOCK'", Integer.class));
        m.putAll(jdbc.queryForMap("SELECT min(ts)::date AS earliest, max(ts)::date AS latest, count(DISTINCT symbol) AS symbols "
                + "FROM market_bars WHERE symbol LIKE 'NSE:%' AND timeframe = 'day'"));
        return m;
    }

    public boolean running() {
        return "RUNNING".equals(status.get("state"));
    }

    /** Starts loading [today - days, today] for the whole universe in the background; false if a load is running. */
    public synchronized boolean start(int days) {
        if (running()) return false;
        status = Map.of("state", "RUNNING", "days", days, "startedAt", LocalDateTime.now(MarketCalendar.IST).toString());
        worker.submit(() -> load(days));
        return true;
    }

    /** Loads synchronously (the paper runner's daily top-up). */
    public synchronized Future<?> startAndGet(int days) {
        status = Map.of("state", "RUNNING", "days", days, "startedAt", LocalDateTime.now(MarketCalendar.IST).toString());
        return worker.submit(() -> load(days));
    }

    private void load(int days) {
        LocalDate today = LocalDate.now(MarketCalendar.IST);
        List<String> errors = new ArrayList<>();
        int done = 0;
        long bars = 0;
        try {
            Map<String, String> uni = refreshUniverse(today);
            for (var e : uni.entrySet()) {
                try {
                    List<Bar> b = kite.fetchToken(e.getValue(), MarketDataStore.DAY, today.minusDays(days), today);
                    bars += store.saveBars(key(e.getKey()), MarketDataStore.DAY, b);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                } catch (Exception ex) {
                    errors.add(e.getKey() + ": " + ex.getMessage());
                    if (!zerodha.ready()) { // token rejected: stop instead of failing every symbol
                        errors.add(0, "Zerodha login needed: Kite rejected the access token");
                        break;
                    }
                }
                done++;
                if (done % 10 == 0) status = progress("RUNNING", days, done, uni.size(), bars, errors);
            }
            status = progress(errors.isEmpty() ? "DONE" : "DONE_WITH_ERRORS", days, done, uni.size(), bars, errors);
        } catch (Exception e) {
            log.warn("swing data load failed: {}", e.getMessage());
            status = progress("ERROR", days, done, 0, bars, List.of(String.valueOf(e.getMessage())));
        }
        log.info("swing data load: {} symbols, {} bars, {} errors", done, bars, errors.size());
    }

    private static Map<String, Object> progress(String state, int days, int done, int total, long bars, List<String> errors) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("state", state);
        m.put("days", days);
        m.put("done", done);
        m.put("total", total);
        m.put("bars", bars);
        m.put("errorCount", errors.size());
        m.put("errors", List.copyOf(errors.subList(0, Math.min(20, errors.size())))); // a copy: the loader keeps adding
        m.put("updatedAt", LocalDateTime.now(MarketCalendar.IST).toString());
        return m;
    }

    /** Stocks with futures today (from the NFO list) mapped to their NSE equity tokens, plus NIFTYBEES. */
    Map<String, String> refreshUniverse(LocalDate today) throws Exception {
        Set<String> names = new TreeSet<>();
        for (FuturesInstrument f : nfo.stockFutures(today)) names.add(f.name());
        Map<String, String> tokens = nseEquityTokens();
        Map<String, String> uni = new LinkedHashMap<>();
        for (String n : names) if (tokens.containsKey(n)) uni.put(n, tokens.get(n));
        if (tokens.containsKey(ETF)) uni.put(ETF, tokens.get(ETF));
        for (var e : uni.entrySet()) {
            jdbc.update("INSERT INTO swing_universe (symbol, token, kind, updated_at) VALUES (?, ?, ?, ?) ON CONFLICT (symbol) "
                            + "DO UPDATE SET token = EXCLUDED.token, kind = EXCLUDED.kind, updated_at = EXCLUDED.updated_at",
                    e.getKey(), e.getValue(), ETF.equals(e.getKey()) ? "ETF" : "STOCK", Timestamp.valueOf(LocalDateTime.now(MarketCalendar.IST)));
        }
        jdbc.update("DELETE FROM swing_universe WHERE updated_at < ?", Timestamp.valueOf(today.atStartOfDay()));
        return uni;
    }

    private Map<String, String> nseEquityTokens() throws Exception {
        String token = zerodha.accessToken();
        if (token == null) throw new IllegalStateException("Zerodha is not connected");
        HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create("https://api.kite.trade/instruments/NSE"))
                .header("X-Kite-Version", "3").header("Authorization", "token " + zerodha.apiKey() + ":" + token)
                .timeout(Duration.ofSeconds(60)).GET().build(), HttpResponse.BodyHandlers.ofString());
        if (r.statusCode() != 200) throw new IllegalStateException("Kite NSE instruments HTTP " + r.statusCode());
        return parseEquityTokens(r.body());
    }

    /** tradingsymbol -> instrument_token for NSE EQ rows of Kite's instruments CSV. */
    static Map<String, String> parseEquityTokens(String csv) {
        Map<String, String> out = new HashMap<>();
        String[] lines = csv.split("\n");
        if (lines.length == 0) return out;
        Map<String, Integer> col = new HashMap<>();
        String[] h = lines[0].trim().split(",");
        for (int i = 0; i < h.length; i++) col.put(h[i].trim(), i);
        for (int n = 1; n < lines.length; n++) {
            String[] f = lines[n].trim().split(",", -1);
            if (f.length < h.length) continue;
            if (!"EQ".equals(f[col.get("instrument_type")]) || !"NSE".equals(f[col.get("segment")])) continue;
            out.put(f[col.get("tradingsymbol")].replace("\"", ""), f[col.get("instrument_token")]);
        }
        return out;
    }

    /** Stored daily bars of every stock in the universe (and optionally the ETF), keyed by symbol. */
    public Map<String, List<Bar>> bars(LocalDate from, LocalDate to, boolean stocks) {
        Map<String, List<Bar>> out = new LinkedHashMap<>();
        List<String> syms = jdbc.queryForList("SELECT symbol FROM swing_universe WHERE kind = ? ORDER BY symbol", String.class,
                stocks ? "STOCK" : "ETF");
        for (String s : syms) out.put(s, store.dailyBars(key(s), from, to));
        return out;
    }

    @PreDestroy
    void stop() {
        worker.shutdownNow();
    }
}
