package com.stokr.core.data;

import com.stokr.marketdata.MarketCalendar;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.zip.ZipInputStream;

/**
 * Downloads NSE's daily F&O bhavcopy and keeps the NIFTY / BANKNIFTY option rows that traded and
 * expire within {@link #MAX_EXPIRY_DAYS} days: real end-of-day option prices for daily backtests.
 * Both formats are read: UDiFF (since July 2024) and the older "fo...bhav.csv" archive. Days already
 * stored are skipped. NSE sometimes refuses automated downloads; failures are reported per day.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class BhavcopyLoader {

    static final String URL = "https://nsearchives.nseindia.com/content/fo/BhavCopy_NSE_FO_0_0_0_%s_F_0000.csv.zip";
    static final String LEGACY_URL = "https://nsearchives.nseindia.com/content/historical/DERIVATIVES/%d/%s/fo%sbhav.csv.zip";
    static final LocalDate UDIFF_FROM = LocalDate.of(2024, 7, 8);
    static final Set<String> SYMBOLS = Set.of("NIFTY", "BANKNIFTY");
    static final int MAX_EXPIRY_DAYS = 60;
    private static final DateTimeFormatter LEGACY_DATE = new java.time.format.DateTimeFormatterBuilder()
            .parseCaseInsensitive().appendPattern("dd-MMM-yyyy").toFormatter(java.util.Locale.ENGLISH);

    private final MarketDataStore store;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20))
            .followRedirects(HttpClient.Redirect.NORMAL).build();
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "bhavcopy-loader");
        t.setDaemon(true);
        return t;
    });
    private volatile Map<String, Object> status = Map.of("state", "IDLE");

    public Map<String, Object> status() {
        return status;
    }

    public synchronized boolean start(LocalDate from, LocalDate to) {
        if ("RUNNING".equals(status.get("state"))) return false;
        status = Map.of("state", "RUNNING", "from", from.toString(), "to", to.toString());
        worker.submit(() -> run(from, to));
        return true;
    }

    private void run(LocalDate from, LocalDate to) {
        int days = 0, rows = 0;
        List<String> errors = new ArrayList<>();
        Set<LocalDate> have = new java.util.HashSet<>(store.bhavcopyDays("NIFTY", from, to));
        for (LocalDate d = from; !d.isAfter(to); d = d.plusDays(1)) {
            if (d.getDayOfWeek() == DayOfWeek.SATURDAY || d.getDayOfWeek() == DayOfWeek.SUNDAY || !MarketCalendar.isTradingDay(d)) continue;
            if (have.contains(d)) continue;
            try {
                rows += store.saveBhavcopy(parse(download(d)));
                days++;
                Thread.sleep(1500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception e) {
                if (errors.size() < 50) errors.add(d + ": " + e.getMessage());
            }
            Map<String, Object> s = new LinkedHashMap<>();
            s.put("state", "RUNNING");
            s.put("at", d.toString());
            s.put("days", days);
            s.put("rows", rows);
            s.put("errors", List.copyOf(errors));
            status = s;
        }
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("state", errors.isEmpty() ? "DONE" : "DONE_WITH_ERRORS");
        s.put("days", days);
        s.put("rows", rows);
        s.put("errors", errors);
        status = s;
    }

    private byte[] download(LocalDate d) throws Exception {
        if (d.isBefore(UDIFF_FROM)) {
            String mon = d.getMonth().getDisplayName(java.time.format.TextStyle.SHORT, java.util.Locale.ENGLISH).toUpperCase();
            String url = String.format(LEGACY_URL, d.getYear(), mon, String.format("%02d%s%d", d.getDayOfMonth(), mon, d.getYear()));
            try {
                return get(url);
            } catch (IllegalStateException e) {
                // fall through to the UDiFF archive
            }
        }
        return get(String.format(URL, d.format(DateTimeFormatter.BASIC_ISO_DATE)));
    }

    private byte[] get(String url) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(60))
                .header("User-Agent", "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124 Safari/537.36")
                .header("Referer", "https://www.nseindia.com/").header("Accept", "*/*").GET().build();
        HttpResponse<byte[]> res = http.send(req, HttpResponse.BodyHandlers.ofByteArray());
        if (res.statusCode() == 404) throw new IllegalStateException("no bhavcopy published (holiday?)");
        if (res.statusCode() != 200) throw new IllegalStateException("HTTP " + res.statusCode());
        return res.body();
    }

    /** Index-option rows (traded, near expiries) of one zipped bhavcopy, UDiFF or legacy format. */
    static List<MarketDataStore.BhavRow> parse(byte[] zip) throws Exception {
        List<MarketDataStore.BhavRow> out = new ArrayList<>();
        try (ZipInputStream z = new ZipInputStream(new ByteArrayInputStream(zip))) {
            if (z.getNextEntry() == null) throw new IllegalStateException("empty archive");
            BufferedReader r = new BufferedReader(new InputStreamReader(z, StandardCharsets.UTF_8));
            String header = r.readLine();
            if (header == null) throw new IllegalStateException("empty file");
            Map<String, Integer> col = new HashMap<>();
            String[] h = header.split(",");
            for (int i = 0; i < h.length; i++) col.put(h[i].trim(), i);
            if (col.containsKey("INSTRUMENT")) return parseLegacy(r, col);
            for (String line; (line = r.readLine()) != null; ) {
                String[] f = line.split(",", -1);
                String type = get(f, col, "FinInstrmTp");
                String sym = get(f, col, "TckrSymb");
                if (!"IDO".equals(type) || !SYMBOLS.contains(sym)) continue;
                add(out, new MarketDataStore.BhavRow(LocalDate.parse(get(f, col, "TradDt")), sym,
                        LocalDate.parse(get(f, col, "XpryDt")), num(get(f, col, "StrkPric")), get(f, col, "OptnTp"),
                        num(get(f, col, "OpnPric")), num(get(f, col, "HghPric")), num(get(f, col, "LwPric")),
                        num(get(f, col, "ClsPric")), num(get(f, col, "SttlmPric")), (long) num(get(f, col, "TtlTradgVol")),
                        (long) num(get(f, col, "OpnIntrst"))));
            }
        }
        return out;
    }

    /** INSTRUMENT,SYMBOL,EXPIRY_DT,STRIKE_PR,OPTION_TYP,OPEN,HIGH,LOW,CLOSE,SETTLE_PR,CONTRACTS,...,OPEN_INT,...,TIMESTAMP */
    private static List<MarketDataStore.BhavRow> parseLegacy(BufferedReader r, Map<String, Integer> col) throws Exception {
        List<MarketDataStore.BhavRow> out = new ArrayList<>();
        for (String line; (line = r.readLine()) != null; ) {
            String[] f = line.split(",", -1);
            String sym = get(f, col, "SYMBOL");
            if (!"OPTIDX".equals(get(f, col, "INSTRUMENT")) || !SYMBOLS.contains(sym)) continue;
            add(out, new MarketDataStore.BhavRow(LocalDate.parse(get(f, col, "TIMESTAMP"), LEGACY_DATE), sym,
                    LocalDate.parse(get(f, col, "EXPIRY_DT"), LEGACY_DATE), num(get(f, col, "STRIKE_PR")),
                    get(f, col, "OPTION_TYP"), num(get(f, col, "OPEN")), num(get(f, col, "HIGH")), num(get(f, col, "LOW")),
                    num(get(f, col, "CLOSE")), num(get(f, col, "SETTLE_PR")), (long) num(get(f, col, "CONTRACTS")),
                    (long) num(get(f, col, "OPEN_INT"))));
        }
        return out;
    }

    /** Keeps rows that traded and expire soon enough to matter (keeps the table small). */
    private static void add(List<MarketDataStore.BhavRow> out, MarketDataStore.BhavRow row) {
        if (row.volume() <= 0 || row.close() <= 0) return;
        if (row.expiry().isAfter(row.date().plusDays(MAX_EXPIRY_DAYS))) return;
        out.add(row);
    }

    /** Evenings after NSE publishes: pick up the last week's files. */
    @org.springframework.scheduling.annotation.Scheduled(cron = "0 30 19 * * MON-FRI", zone = "Asia/Kolkata")
    public void dailyTopUp() {
        LocalDate today = LocalDate.now(MarketCalendar.IST);
        start(today.minusDays(7), today);
    }

    private static String get(String[] f, Map<String, Integer> col, String name) {
        Integer i = col.get(name);
        return i == null || i >= f.length ? "" : f[i].trim();
    }

    private static double num(String s) {
        return s == null || s.isBlank() ? 0 : Double.parseDouble(s);
    }

    @PreDestroy
    void stop() {
        worker.shutdownNow();
    }
}
