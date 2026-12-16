package com.stokr.rotation;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.stokr.core.data.KiteHistoricalClient;
import com.stokr.core.data.MarketDataStore;
import com.stokr.core.market.Instruments;
import com.stokr.core.model.Bar;
import com.stokr.marketdata.MarketCalendar;
import com.stokr.zerodha.ZerodhaSession;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Month-end NIFTYBEES rotation, PAPER only: after each close it tops up NIFTYBEES daily bars from Kite and
 * buys or sells the paper position on window days. No broker orders are placed.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RotationService {

    public static final String ETF = "NIFTYBEES";
    public static final String KEY = "NSE:" + ETF;
    static final double LIQUID_YIELD_PCT = 6.5;

    private final KiteHistoricalClient kite;
    private final MarketDataStore store;
    private final ZerodhaSession zerodha;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).build();

    @Value("${stokr.rotation.capital:300000}")
    double capital = 300_000;
    @Value("${stokr.rotation.sma-period:200}")
    int smaPeriod = 200;
    @Value("${stokr.rotation.max-vix:20.0}")
    double maxVix = 20.0;
    @Value("${stokr.rotation.compound:true}")
    boolean compound = true;

    private volatile String etfToken;
    private volatile Map<String, Object> lastRun = Map.of("state", "NOT_RUN_YET");

    public Map<String, Object> lastRun() {
        return lastRun;
    }

    public double capital() {
        return capital;
    }

    public int smaPeriod() {
        return smaPeriod;
    }

    public double maxVix() {
        return maxVix;
    }

    public boolean compound() {
        return compound;
    }

    /** Current trend + VIX regime snapshot for the rotation filter. */
    public Map<String, Object> regimeStatus(LocalDate today) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("smaPeriod", smaPeriod);
        out.put("maxVix", maxVix);
        out.put("compound", compound);
        String reason = regimeGateReason(today);
        out.put("allowed", reason == null);
        if (reason != null) out.put("reason", reason);
        return out;
    }

    /** Returns a human-readable skip reason when trend or VIX fails the regime gate, or null to allow entry. */
    String regimeGateReason(LocalDate today) {
        if (smaPeriod > 0) {
            List<Bar> hist = store.dailyBars(KEY, today.minusDays(Math.max(420, smaPeriod * 2L)), today);
            if (hist.size() >= smaPeriod) {
                double sum = 0;
                for (int i = hist.size() - smaPeriod; i < hist.size(); i++) {
                    sum += hist.get(i).close();
                }
                double sma = sum / smaPeriod;
                double lastClose = hist.get(hist.size() - 1).close();
                if (lastClose < sma) {
                    return String.format("%s %.2f below %d-DMA %.2f", ETF, lastClose, smaPeriod, sma);
                }
            }
        }
        if (maxVix > 0) {
            List<Bar> vixBars = store.dailyBars(Instruments.VIX, today.minusDays(7), today);
            if (!vixBars.isEmpty()) {
                double vix = vixBars.get(vixBars.size() - 1).close();
                if (vix > maxVix) {
                    return String.format("India VIX %.2f > %.1f", vix, maxVix);
                }
            }
        }
        return null;
    }

    @Scheduled(cron = "0 5 16 * * MON-FRI", zone = "Asia/Kolkata")
    public void afterClose() {
        if (MarketCalendar.isTradingDay(LocalDate.now(MarketCalendar.IST))) runNow();
    }

    /** Tops up NIFTYBEES bars, then steps the paper book to today. */
    public synchronized Map<String, Object> runNow() {
        LocalDateTime now = LocalDateTime.now(MarketCalendar.IST);
        try {
            if (!zerodha.ready()) {
                lastRun = Map.of("state", "WAITING", "at", now.toString(), "problem", "Zerodha is not connected");
                return lastRun;
            }
            loadBars(30);
            if (now.toLocalTime().isBefore(java.time.LocalTime.of(15, 35))) { // today's candle is not the close yet
                lastRun = Map.of("state", "DONE", "at", now.toString(), "action", "DATA_ONLY_BEFORE_CLOSE");
                return lastRun;
            }
            Map<String, Object> s = new LinkedHashMap<>(step(now.toLocalDate()));
            s.put("state", "DONE");
            s.put("at", now.toString());
            lastRun = s;
        } catch (Exception e) {
            log.warn("rotation paper run failed: {}", e.getMessage());
            lastRun = Map.of("state", "ERROR", "at", now.toString(), "problem", String.valueOf(e.getMessage()));
        }
        return lastRun;
    }

    /** Loads [today - days, today] of NIFTYBEES daily bars; returns the number of bars stored. */
    public int loadBars(int days) throws Exception {
        LocalDate today = LocalDate.now(MarketCalendar.IST);
        List<Bar> b = kite.fetchToken(token(), MarketDataStore.DAY, today.minusDays(days), today);
        return store.saveBars(KEY, MarketDataStore.DAY, b);
    }

    Map<String, Object> step(LocalDate today) throws Exception {
        RotationBook book = book();
        if (book == null) {
            book = new RotationBook();
            book.capital = capital;
        }
        List<Bar> etf = store.dailyBars(KEY, today.minusDays(10), today);
        Bar last = etf.isEmpty() ? null : etf.get(etf.size() - 1);
        if (last == null || !last.time().toLocalDate().equals(today)) return Map.of("action", "NO_ETF_PRICE_TODAY");
        double px = last.close();
        String action = "NONE";
        if (book.qty > 0 && !today.isBefore(book.sellDate)) {
            double charges = EtfCosts.buy(book.qty * book.buyPrice) + EtfCosts.sell(book.qty * px);
            double net = (px - book.buyPrice) * book.qty - charges;
            int held = MarketCalendar.getTradingDaysElapsed(book.buyDate, today);
            double liquid = book.capital * LIQUID_YIELD_PCT / 100 / 252 * Math.max(1, held);
            book.trades.add(new RotationBook.Trade(book.buyDate, book.buyPrice, today, px, book.qty, round(charges), round(net), round(liquid)));
            if (compound) {
                book.capital = round(Math.max(capital * 0.5, book.capital + net));
            }
            book.qty = 0;
            action = "SOLD";
        } else if (book.qty == 0) {
            for (RotationWindows.Window w : RotationWindows.upcoming(today)) {
                if (w.buy().equals(today)) {
                    String gateReason = regimeGateReason(today);
                    if (gateReason != null) {
                        action = "SKIPPED_REGIME";
                        log.info("rotation skipped window {} -> {}: {}", w.buy(), w.sell(), gateReason);
                        book.lastDay = today;
                        jdbc.update("INSERT INTO paper_books (name, book, updated_at) VALUES ('rotation', ?, ?) ON CONFLICT (name) DO UPDATE SET "
                                        + "book = EXCLUDED.book, updated_at = EXCLUDED.updated_at", json.writeValueAsString(book),
                                Timestamp.valueOf(LocalDateTime.now(MarketCalendar.IST)));
                        return Map.of("action", action, "price", px, "reason", gateReason);
                    }
                    double tradeCap = compound && book.capital > 0 ? book.capital : capital;
                    book.qty = Math.floor(tradeCap / px);
                    book.buyPrice = px;
                    book.buyDate = today;
                    book.sellDate = w.sell();
                    action = "BOUGHT";
                }
            }
        }
        book.lastDay = today;
        jdbc.update("INSERT INTO paper_books (name, book, updated_at) VALUES ('rotation', ?, ?) ON CONFLICT (name) DO UPDATE SET "
                + "book = EXCLUDED.book, updated_at = EXCLUDED.updated_at", json.writeValueAsString(book),
                Timestamp.valueOf(LocalDateTime.now(MarketCalendar.IST)));
        return Map.of("action", action, "price", px);
    }

    public RotationBook book() {
        try {
            List<String> r = jdbc.queryForList("SELECT book FROM paper_books WHERE name = 'rotation'", String.class);
            return r.isEmpty() ? null : json.readValue(r.get(0), RotationBook.class);
        } catch (Exception e) {
            return null;
        }
    }

    /** NIFTYBEES's Kite instrument token, from the NSE instruments list (cached). */
    private String token() throws Exception {
        if (etfToken != null) return etfToken;
        String t = zerodha.accessToken();
        if (t == null) throw new IllegalStateException("Zerodha is not connected");
        HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create("https://api.kite.trade/instruments/NSE"))
                .header("X-Kite-Version", "3").header("Authorization", "token " + zerodha.apiKey() + ":" + t)
                .timeout(Duration.ofSeconds(60)).GET().build(), HttpResponse.BodyHandlers.ofString());
        if (r.statusCode() != 200) throw new IllegalStateException("Kite NSE instruments HTTP " + r.statusCode());
        String tok = equityToken(r.body(), ETF);
        if (tok == null) throw new IllegalStateException(ETF + " not found in Kite's NSE instruments");
        etfToken = tok;
        return tok;
    }

    /** instrument_token of an NSE EQ row in Kite's instruments CSV, or null. */
    public static String equityToken(String csv, String symbol) {
        String[] lines = csv.split("\n");
        if (lines.length == 0) return null;
        Map<String, Integer> col = new HashMap<>();
        String[] h = lines[0].trim().split(",");
        for (int i = 0; i < h.length; i++) col.put(h[i].trim(), i);
        for (int n = 1; n < lines.length; n++) {
            String[] f = lines[n].trim().split(",", -1);
            if (f.length < h.length) continue;
            if ("EQ".equals(f[col.get("instrument_type")]) && "NSE".equals(f[col.get("segment")])
                    && symbol.equals(f[col.get("tradingsymbol")].replace("\"", ""))) return f[col.get("instrument_token")];
        }
        return null;
    }

    private static double round(double v) {
        return Math.round(v * 100) / 100.0;
    }
}
