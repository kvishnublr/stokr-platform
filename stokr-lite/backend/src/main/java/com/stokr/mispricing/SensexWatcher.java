package com.stokr.mispricing;

import com.stokr.core.data.KiteHistoricalClient;
import com.stokr.core.data.MarketDataStore;
import com.stokr.core.model.Bar;
import com.stokr.core.model.OptionType;
import com.stokr.marketdata.MarketCalendar;
import com.stokr.zerodha.ZerodhaSession;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * SENSEX expiry days (BSE), paper only. From 14:50 it streams the SENSEX index and its options expiring today on the
 * monitor's connection, projects the settlement (BSE settles SENSEX options at the index's official close, an average of
 * the last 30 minutes) from the index path since 15:00, and offers every option whose ask stays below its expected payoff
 * by the settlement minimum (after charges and exercise STT) for 1.5 s to the SENSEX expiry book, which applies the same
 * realistic rules as NIFTY's (15:10-15:20 window, fills paying the spread, worst-case guard). After the close it stores
 * SENSEX's minute closes and official close so the book can settle.
 */
@Service
@Slf4j
public class SensexWatcher {

    static final String UNDERLYING = "SENSEX";
    static final String INDEX_TOKEN = "265";   // BSE:SENSEX
    private static final LocalTime START = LocalTime.of(14, 50), WINDOW = LocalTime.of(15, 0), CLOSE = LocalTime.of(15, 30);

    record Opt(String symbol, int strike, String type, int lot, long token) {
    }

    private final ZerodhaSession zerodha;
    private final TickFeed feed;
    private final ExpiryBook book;
    private final ObjectProvider<MispricingMonitor> monitor;
    private final KiteHistoricalClient history;
    private final MarketDataStore bars;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).build();

    @Value("${stokr.mispricing.sensex.enabled:true}")
    boolean enabled = true;
    @Value("${stokr.mispricing.min-net-settlement:500}")
    double minNet = 500;
    @Value("${stokr.mispricing.max-lots:10}")
    int maxLots = 10;
    @Value("${stokr.mispricing.sensex.confirm-ms:1500}")
    long confirmMs = 1500;

    private LocalDate day;
    private List<Opt> options = List.of();
    private String loadError;
    private final List<double[]> path = new ArrayList<>();     // {epoch ms, spot}
    private final Map<String, Long> firstSeen = new HashMap<>();
    private final Set<String> offered = new HashSet<>();
    private double lastSpot = Double.NaN;
    private long spotChangedAt;
    private boolean closeSaved;
    private volatile Map<String, Object> live = Map.of("state", "IDLE");

    public SensexWatcher(ZerodhaSession zerodha, TickFeed feed, ExpiryBook book, ObjectProvider<MispricingMonitor> monitor,
                         KiteHistoricalClient history, MarketDataStore bars) {
        this.zerodha = zerodha;
        this.feed = feed;
        this.book = book;
        this.monitor = monitor;
        this.history = history;
        this.bars = bars;
    }

    @PostConstruct
    void register() {
        book.register(UNDERLYING, this::quote, () -> live);
    }

    PositionBook.Quote quote(String symbol) {
        for (Opt o : options) {
            if (!o.symbol().equals(symbol)) continue;
            TickFeed.Book b = feed.book(o.token());
            return b == null ? null : new PositionBook.Quote(b.bid(), b.ask(), b.bidQty(), b.askQty(), b.at());
        }
        return null;
    }

    public Map<String, Object> live() {
        return live;
    }

    /** Checks the BFO list now: SENSEX options expiring today and the next expiries (read-only). */
    public synchronized Map<String, Object> probe() {
        Map<String, Object> m = new LinkedHashMap<>();
        LocalDate today = LocalDate.now(MarketCalendar.IST);
        try {
            String token = zerodha.accessToken();
            if (token == null) throw new IllegalStateException("Zerodha is not connected");
            HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create("https://api.kite.trade/instruments/BFO"))
                    .header("X-Kite-Version", "3").header("Authorization", "token " + zerodha.apiKey() + ":" + token)
                    .timeout(Duration.ofSeconds(60)).GET().build(), HttpResponse.BodyHandlers.ofString());
            m.put("http", r.statusCode());
            java.util.TreeMap<LocalDate, Integer> byExpiry = new java.util.TreeMap<>();
            for (int i = 0; i < 21; i++) {
                LocalDate d = today.plusDays(i);
                int n = parse(r.body(), d).size();
                if (n > 0) byExpiry.put(d, n);
            }
            m.put("sensexOptionsByExpiry", byExpiry.entrySet().stream().limit(4).map(e -> e.getKey() + " (" + e.getKey().getDayOfWeek() + "): " + e.getValue()).toList());
            m.put("expiresToday", byExpiry.containsKey(today));
            List<Opt> td = parse(r.body(), today);
            if (!td.isEmpty()) m.put("lotSize", td.get(0).lot());
        } catch (Exception e) {
            m.put("error", e.getMessage());
        }
        TickFeed.Book ib = feed.book(Long.parseLong(INDEX_TOKEN));
        m.put("indexStreamed", ib != null);
        if (ib != null) m.put("indexLtp", ib.ltp());
        // before the watcher starts, stream just the index so this check can confirm it arrives (the watcher resets it at 14:50)
        MispricingMonitor mon = monitor.getIfAvailable();
        if (mon != null && LocalTime.now(MarketCalendar.IST).isBefore(START)) mon.setForeignTokens(List.of(Long.parseLong(INDEX_TOKEN)));
        m.put("live", live);
        return m;
    }

    @Scheduled(fixedDelay = 500, initialDelay = 45_000)
    public synchronized void tick() {
        if (!enabled) return;
        LocalDateTime now = LocalDateTime.now(MarketCalendar.IST);
        LocalDate today = now.toLocalDate();
        LocalTime t = now.toLocalTime();
        if (!today.equals(day)) reset(today);
        if (t.isBefore(START) || today.getDayOfWeek().getValue() > 5) return;
        MispricingMonitor m = monitor.getIfAvailable();
        try {
            if (options.isEmpty() && loadError == null) load(today);
        } catch (Exception e) {
            loadError = e.getMessage();
            log.warn("sensex: instruments not loaded: {}", e.getMessage());
        }
        if (options.isEmpty()) {
            live = Map.of("state", loadError != null ? "ERROR" : "NO_EXPIRY_TODAY", "error", loadError == null ? "" : loadError);
            return;
        }
        if (!t.isBefore(LocalTime.of(15, 31))) {
            if (m != null) m.setForeignTokens(List.of());
            if (!closeSaved) saveClose(today);
            live = Map.of("state", "CLOSED", "options", options.size());
            return;
        }
        TickFeed.Book ib = feed.book(Long.parseLong(INDEX_TOKEN));
        double spot = ib == null ? Double.NaN : ib.ltp();
        // stream the index and options within 2,000 points of it
        Set<Long> tokens = new HashSet<>();
        tokens.add(Long.parseLong(INDEX_TOKEN));
        for (Opt o : options) if (Double.isNaN(spot) || Math.abs(o.strike() - spot) <= 2000) tokens.add(o.token());
        if (m != null) m.setForeignTokens(tokens);
        if (Double.isNaN(spot) || spot <= 0) {
            live = Map.of("state", "WAITING_FOR_INDEX", "options", options.size());
            return;
        }
        long ms = System.currentTimeMillis();
        if (Double.isNaN(lastSpot) || spot != lastSpot) {
            lastSpot = spot;
            spotChangedAt = ms;
        }
        boolean frozen = MispricingMonitor.spotFrozen(spotChangedAt, ms);
        if (!frozen) path.add(new double[]{ms, spot});
        Map<String, Object> lv = new LinkedHashMap<>();
        lv.put("state", t.isBefore(WINDOW) ? "STREAMING" : "SETTLEMENT_WINDOW");
        lv.put("spot", spot);
        lv.put("options", options.size());
        lv.put("streamed", tokens.size());
        lv.put("frozen", frozen);
        if (t.isBefore(WINDOW) || !t.isBefore(CLOSE) || frozen) {
            live = lv;
            return;
        }
        Detectors.Settlement st = settlementNow(now, spot, ms);
        if (st == null) {
            live = lv;
            return;
        }
        Map<String, Object> sm = new LinkedHashMap<>();
        sm.put("runningAverage", Detectors.round(st.average()));
        sm.put("fractionDone", Detectors.round(st.fractionDone()));
        sm.put("expected", Detectors.round(st.expected()));
        sm.put("sd", Detectors.round(st.sd()));
        sm.put("spot", spot);
        lv.put("settlement", sm);
        OptionCosts k = m != null ? m.costs() : OptionCosts.defaults();
        int signals = 0;
        for (Opt o : options) {
            TickFeed.Book b = feed.book(o.token());
            if (b == null || b.ask() <= 0 || b.bid() <= 0 || b.ask() < b.bid()) {
                firstSeen.remove(o.symbol());
                continue;
            }
            double fair = Detectors.expectedPayoff(st.expected(), st.sd(), o.strike(), "CE".equals(o.type()) ? OptionType.CE : OptionType.PE);
            int shown = (int) Math.min(maxLots, b.askQty() / o.lot());
            double perLot = (fair - b.ask()) * o.lot() - k.option(true, b.ask(), o.lot()) - k.exercise(fair, o.lot());
            if (shown < 1 || perLot <= 0 || perLot * shown < minNet) {
                firstSeen.remove(o.symbol());
                continue;
            }
            signals++;
            long first = firstSeen.computeIfAbsent(o.symbol(), x -> ms);
            if (ms - first < confirmMs || offered.contains(o.symbol())) continue;
            offered.add(o.symbol());
            book.offerFor(UNDERLYING, new ExpiryBook.Candidate(null, now, o.symbol(), true, o.strike(), o.type(), b.ask(), shown, o.lot(), st.expected()),
                    new ExpiryRealism.Market(b.bid(), b.ask(), Math.max(0, ms - b.at()), (int) (b.askQty() / o.lot()), fair), k);
        }
        lv.put("signalsNow", signals);
        lv.put("offered", offered.size());
        live = lv;
    }

    private void reset(LocalDate today) {
        day = today;
        options = List.of();
        loadError = null;
        path.clear();
        firstSeen.clear();
        offered.clear();
        lastSpot = Double.NaN;
        spotChangedAt = 0;
        closeSaved = false;
        live = Map.of("state", "IDLE");
    }

    /** Running average since 15:00 and the 1-minute volatility of the last 20 minutes (as the NIFTY monitor does). */
    private Detectors.Settlement settlementNow(LocalDateTime now, double spot, long ms) {
        long start = ms - Duration.between(now.toLocalDate().atTime(WINDOW), now).toMillis();
        List<double[]> since = path.stream().filter(p -> p[0] >= start).toList();
        if (since.isEmpty()) return null;
        double avg = since.stream().mapToDouble(p -> p[1]).average().orElse(spot);
        double f = Math.min(1, (ms - start) / 1_800_000.0);
        List<double[]> recent = path.stream().filter(p -> p[0] >= ms - 1_200_000).toList();
        double sumSq = 0, secs = 0;
        for (int i = 1; i < recent.size(); i++) {
            double r = Math.log(recent.get(i)[1] / recent.get(i - 1)[1]);
            sumSq += r * r;
            secs += (recent.get(i)[0] - recent.get(i - 1)[0]) / 1000.0;
        }
        double vol = secs > 60 ? Math.sqrt(sumSq / secs * 60) : 0.0004;
        return Detectors.settlement(avg, f, spot, Math.max(vol, 0.0002));
    }

    /** SENSEX options expiring today from Kite's BFO instrument list. */
    private void load(LocalDate today) throws Exception {
        String token = zerodha.accessToken();
        if (token == null) throw new IllegalStateException("Zerodha is not connected");
        HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create("https://api.kite.trade/instruments/BFO"))
                .header("X-Kite-Version", "3").header("Authorization", "token " + zerodha.apiKey() + ":" + token)
                .timeout(Duration.ofSeconds(60)).GET().build(), HttpResponse.BodyHandlers.ofString());
        if (r.statusCode() != 200) throw new IllegalStateException("Kite BFO instruments HTTP " + r.statusCode());
        options = parse(r.body(), today);
        log.info("sensex: {} options expiring {}", options.size(), today);
    }

    static List<Opt> parse(String csv, LocalDate expiry) {
        List<Opt> out = new ArrayList<>();
        String[] lines = csv.split("\n");
        if (lines.length == 0) return out;
        Map<String, Integer> col = new HashMap<>();
        String[] h = lines[0].trim().split(",");
        for (int i = 0; i < h.length; i++) col.put(h[i].trim(), i);
        for (int n = 1; n < lines.length; n++) {
            String[] f = lines[n].trim().split(",", -1);
            if (f.length < h.length) continue;
            if (!"BFO-OPT".equals(f[col.get("segment")])) continue;
            if (!UNDERLYING.equals(f[col.get("name")].replace("\"", ""))) continue;
            String e = f[col.get("expiry")];
            if (e.isBlank() || !LocalDate.parse(e).equals(expiry)) continue;
            out.add(new Opt(f[col.get("tradingsymbol")], (int) Double.parseDouble(f[col.get("strike")]), f[col.get("instrument_type")],
                    Integer.parseInt(f[col.get("lot_size")]), Long.parseLong(f[col.get("instrument_token")])));
        }
        return out;
    }

    /** After the close: SENSEX minute closes and the official day close, so the book can settle (retried each tick until in). */
    private void saveClose(LocalDate today) {
        try {
            if (!history.ready()) return;
            List<Bar> min = history.fetchToken(INDEX_TOKEN, MarketDataStore.MINUTE, today, today);
            List<Bar> dayBar = history.fetchToken(INDEX_TOKEN, MarketDataStore.DAY, today, today);
            if (!min.isEmpty()) bars.saveBars(UNDERLYING, MarketDataStore.MINUTE, min);
            if (!dayBar.isEmpty()) bars.saveBars(UNDERLYING, MarketDataStore.DAY, dayBar);
            if (!min.isEmpty() && !dayBar.isEmpty()) {
                closeSaved = true;
                log.info("sensex: saved {} minute closes and the official close {}", min.size(), dayBar.get(dayBar.size() - 1).close());
            }
        } catch (Exception e) {
            log.debug("sensex close not saved yet: {}", e.getMessage());
        }
    }
}
