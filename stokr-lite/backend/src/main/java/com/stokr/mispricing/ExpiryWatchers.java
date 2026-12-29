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
 * Settlement-window paper trading on every index expiry other than NIFTY (whose monitor does it): SENSEX and BANKEX on BSE,
 * BANKNIFTY, FINNIFTY and MIDCPNIFTY on NSE. On a day one of them expires, from 14:50 its index and its options expiring
 * that day stream on the monitor's connection; from 15:00 the settlement (the index's official close, an average of the
 * last 30 minutes) is projected from the index path, and every option whose ask stays below its expected payoff by the
 * settlement minimum (after charges and exercise STT) for 1.5 s goes to that index's expiry book, which applies the same
 * realistic rules as NIFTY's. After the close the index's minute closes and official close are stored so the book settles.
 * Paper only.
 */
@Service
@Slf4j
public class ExpiryWatchers {

    /** An index: where its options trade, and where (and as what) the index itself is listed. */
    record Spec(String name, String optionExchange, String indexExchange, String indexSymbol, String fallbackToken) {
    }

    static final List<Spec> SPECS = List.of(
            new Spec("SENSEX", "BFO", "BSE", "SENSEX", "265"),
            new Spec("BANKEX", "BFO", "BSE", "BANKEX", "274441"),
            new Spec("BANKNIFTY", "NFO", "NSE", "NIFTY BANK", "260105"),
            new Spec("FINNIFTY", "NFO", "NSE", "NIFTY FIN SERVICE", "257801"),
            new Spec("MIDCPNIFTY", "NFO", "NSE", "NIFTY MID SELECT", "288009"));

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
    private final Map<String, Watcher> watchers = new LinkedHashMap<>();
    private final Map<String, String> csvCache = new HashMap<>();
    private LocalDate csvDay;

    @Value("${stokr.mispricing.expiry-watchers.enabled:true}")
    boolean enabled = true;
    @Value("${stokr.mispricing.min-net-settlement:500}")
    double minNet = 500;
    @Value("${stokr.mispricing.max-lots:10}")
    int maxLots = 10;
    @Value("${stokr.mispricing.expiry-watchers.confirm-ms:1500}")
    long confirmMs = 1500;

    public ExpiryWatchers(ZerodhaSession zerodha, TickFeed feed, ExpiryBook book, ObjectProvider<MispricingMonitor> monitor,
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
        for (Spec s : SPECS) {
            Watcher w = new Watcher(s);
            watchers.put(s.name(), w);
            book.register(s.name(), w::quote, () -> w.live);
        }
    }

    public List<String> names() {
        return SPECS.stream().map(Spec::name).toList();
    }

    @Scheduled(fixedDelay = 500, initialDelay = 45_000)
    public void tick() {
        if (!enabled) return;
        LocalDateTime now = LocalDateTime.now(MarketCalendar.IST);
        if (now.toLocalTime().isBefore(START) || now.getDayOfWeek().getValue() > 5) return;
        for (Watcher w : watchers.values()) {
            try {
                w.tick(now);
            } catch (Exception e) {
                log.warn("expiry watcher {}: {}", w.spec.name(), e.getMessage());
            }
        }
    }

    /** Kite's instrument list of one exchange (NFO, BFO, NSE, BSE), fetched once a day. */
    private synchronized String csv(String exchange) throws Exception {
        LocalDate today = LocalDate.now(MarketCalendar.IST);
        if (!today.equals(csvDay)) {
            csvCache.clear();
            csvDay = today;
        }
        String c = csvCache.get(exchange);
        if (c != null) return c;
        String token = zerodha.accessToken();
        if (token == null) throw new IllegalStateException("Zerodha is not connected");
        HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create("https://api.kite.trade/instruments/" + exchange))
                .header("X-Kite-Version", "3").header("Authorization", "token " + zerodha.apiKey() + ":" + token)
                .timeout(Duration.ofSeconds(90)).GET().build(), HttpResponse.BodyHandlers.ofString());
        if (r.statusCode() != 200) throw new IllegalStateException("Kite " + exchange + " instruments HTTP " + r.statusCode());
        csvCache.put(exchange, r.body());
        return r.body();
    }

    /** Kite's instrument list of one exchange (fetched once a day and shared), for other expiry-day recorders. */
    public String instruments(String exchange) throws Exception {
        return csv(exchange);
    }

    /** Options of {@code name} on {@code exchange} (NFO/BFO) expiring on {@code expiry}. */
    static List<Opt> parse(String csv, String name, String exchange, LocalDate expiry) {
        List<Opt> out = new ArrayList<>();
        String[] lines = csv.split("\n");
        if (lines.length == 0) return out;
        Map<String, Integer> col = new HashMap<>();
        String[] h = lines[0].trim().split(",");
        for (int i = 0; i < h.length; i++) col.put(h[i].trim(), i);
        String seg = exchange + "-OPT";
        for (int n = 1; n < lines.length; n++) {
            String[] f = lines[n].trim().split(",", -1);
            if (f.length < h.length || !seg.equals(f[col.get("segment")])) continue;
            if (!name.equals(f[col.get("name")].replace("\"", ""))) continue;
            String e = f[col.get("expiry")];
            if (e.isBlank() || !LocalDate.parse(e).equals(expiry)) continue;
            out.add(new Opt(f[col.get("tradingsymbol")], (int) Double.parseDouble(f[col.get("strike")]), f[col.get("instrument_type")],
                    Integer.parseInt(f[col.get("lot_size")]), Long.parseLong(f[col.get("instrument_token")])));
        }
        return out;
    }

    /** The index's instrument token from its exchange's list (segment INDICES), or null. */
    static String indexToken(String csv, String indexSymbol) {
        String[] lines = csv.split("\n");
        if (lines.length == 0) return null;
        Map<String, Integer> col = new HashMap<>();
        String[] h = lines[0].trim().split(",");
        for (int i = 0; i < h.length; i++) col.put(h[i].trim(), i);
        for (int n = 1; n < lines.length; n++) {
            String[] f = lines[n].trim().split(",", -1);
            if (f.length < h.length || !"INDICES".equals(f[col.get("segment")])) continue;
            if (indexSymbol.equals(f[col.get("tradingsymbol")].replace("\"", ""))) return f[col.get("instrument_token")];
        }
        return null;
    }

    /** Pure read-only upcoming expiries per watched index (no TickFeed mutations or intraday history fetches). */
    public Map<String, String> upcomingExpiries() {
        Map<String, String> out = new LinkedHashMap<>();
        LocalDate today = LocalDate.now(MarketCalendar.IST);
        for (Watcher w : watchers.values()) {
            try {
                String c = csv(w.spec.optionExchange());
                for (int i = 0; i < 31; i++) {
                    LocalDate d = today.plusDays(i);
                    List<Opt> o = parse(c, w.spec.name(), w.spec.optionExchange(), d);
                    if (!o.isEmpty()) {
                        out.put(w.spec.name(), d + " " + d.getDayOfWeek().toString().substring(0, 3) + " (" + o.size() + ", lot " + o.get(0).lot() + ")");
                        break;
                    }
                }
            } catch (Exception ignored) {
                // ignore when Zerodha is offline
            }
        }
        return out;
    }

    /** Read-only check: for each index, options by expiry in the next 3 weeks, today's lot size, and whether the index streams. */
    public Map<String, Object> probe() {
        Map<String, Object> out = new LinkedHashMap<>();
        LocalDate today = LocalDate.now(MarketCalendar.IST);
        List<Long> indexTokens = new ArrayList<>();
        for (Watcher w : watchers.values()) {
            Map<String, Object> m = new LinkedHashMap<>();
            try {
                String c = csv(w.spec.optionExchange());
                List<String> next = new ArrayList<>();
                for (int i = 0; i < 31 && next.size() < 3; i++) {
                    LocalDate d = today.plusDays(i);
                    List<Opt> o = parse(c, w.spec.name(), w.spec.optionExchange(), d);
                    if (!o.isEmpty()) next.add(d + " " + d.getDayOfWeek().toString().substring(0, 3) + " (" + o.size() + ", lot " + o.get(0).lot() + ")");
                }
                m.put("expiries", next);
                m.put("expiresToday", !parse(c, w.spec.name(), w.spec.optionExchange(), today).isEmpty());
                String it = w.indexToken();
                m.put("indexToken", it);
                TickFeed.Book b = it == null ? null : feed.book(Long.parseLong(it));
                m.put("indexLtp", b == null ? null : b.ltp());
                if (it != null) indexTokens.add(Long.parseLong(it));
                // on its expiry day: also stream the two strikes either side of the index and show their books,
                // and check the index's minute history (what settlement will use) is reachable
                List<Opt> td = parse(c, w.spec.name(), w.spec.optionExchange(), today);
                if (!td.isEmpty() && b != null && b.ltp() > 0) {
                    double spot = b.ltp();
                    List<Opt> near = td.stream().sorted(java.util.Comparator.comparingDouble(o -> Math.abs(o.strike() - spot))).limit(4).toList();
                    List<String> books = new ArrayList<>();
                    long ms = System.currentTimeMillis();
                    for (Opt o : near) {
                        indexTokens.add(o.token());
                        TickFeed.Book ob = feed.book(o.token());
                        books.add(o.symbol() + (ob == null ? " not streamed yet"
                                : String.format(" bid %.2f x%d ask %.2f x%d (%d ms old)", ob.bid(), ob.bidQty(), ob.ask(), ob.askQty(), ms - ob.at())));
                    }
                    m.put("nearOptions", books);
                    try {
                        List<Bar> mb = history.ready() ? history.fetchToken(it, MarketDataStore.MINUTE, today, today) : List.of();
                        m.put("historyMinutesToday", mb.size());
                        if (!mb.isEmpty()) m.put("historyLast", mb.get(mb.size() - 1).time() + " " + mb.get(mb.size() - 1).close());
                    } catch (Exception he) {
                        m.put("historyError", he.getMessage());
                    }
                }
            } catch (Exception e) {
                m.put("error", e.getMessage());
            }
            m.put("live", w.live);
            out.put(w.spec.name(), m);
        }
        // before the watchers start, stream just the indices so this check can confirm they arrive (reset at 14:50)
        MispricingMonitor mon = monitor.getIfAvailable();
        if (mon != null && LocalTime.now(MarketCalendar.IST).isBefore(START)) mon.setForeignTokens("probe", indexTokens);
        return out;
    }

    /** One index's expiry-day watcher. */
    final class Watcher {
        final Spec spec;
        private LocalDate day;
        private List<Opt> options = List.of();
        private String loadError;
        private String token;
        private final List<double[]> path = new ArrayList<>();
        private final Map<String, Long> firstSeen = new HashMap<>();
        private final Map<String, Long> offeredAt = new HashMap<>();
        private double lastSpot = Double.NaN;
        private long spotChangedAt;
        private boolean closeSaved;
        volatile Map<String, Object> live = Map.of("state", "IDLE");

        Watcher(Spec spec) {
            this.spec = spec;
        }

        String indexToken() {
            if (token != null) return token;
            try {
                String t = ExpiryWatchers.indexToken(csv(spec.indexExchange()), spec.indexSymbol());
                token = t != null ? t : spec.fallbackToken();
            } catch (Exception e) {
                token = spec.fallbackToken();
            }
            return token;
        }

        PositionBook.Quote quote(String symbol) {
            for (Opt o : options) {
                if (!o.symbol().equals(symbol)) continue;
                TickFeed.Book b = feed.book(o.token());
                return b == null ? null : new PositionBook.Quote(b.bid(), b.ask(), b.bidQty(), b.askQty(), b.at());
            }
            return null;
        }

        synchronized void tick(LocalDateTime now) throws Exception {
            LocalDate today = now.toLocalDate();
            LocalTime t = now.toLocalTime();
            if (!today.equals(day)) reset(today);
            MispricingMonitor m = monitor.getIfAvailable();
            String owner = "expiry-" + spec.name();
            if (options.isEmpty() && loadError == null) {
                try {
                    options = parse(csv(spec.optionExchange()), spec.name(), spec.optionExchange(), today);
                    if (!options.isEmpty()) log.info("expiry watcher {}: {} options expiring today, lot {}", spec.name(), options.size(), options.get(0).lot());
                    if (options.isEmpty()) loadError = "";   // nothing expires today: stay idle
                } catch (Exception e) {
                    loadError = e.getMessage();
                }
            }
            if (options.isEmpty()) {
                live = Map.of("state", loadError != null && !loadError.isEmpty() ? "ERROR" : "NO_EXPIRY_TODAY", "error", loadError == null ? "" : loadError);
                return;
            }
            if (!t.isBefore(LocalTime.of(15, 31))) {
                if (m != null) m.setForeignTokens(owner, List.of());
                if (!closeSaved) saveClose(today);
                live = Map.of("state", "CLOSED", "options", options.size(), "closeSaved", closeSaved);
                return;
            }
            long it = Long.parseLong(indexToken());
            TickFeed.Book ib = feed.book(it);
            double spot = ib == null ? Double.NaN : ib.ltp();
            Set<Long> tokens = new HashSet<>();
            tokens.add(it);
            for (Opt o : options) if (Double.isNaN(spot) || Math.abs(o.strike() - spot) <= spot * 0.025) tokens.add(o.token());
            if (m != null) m.setForeignTokens(owner, tokens);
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
                long relookMs = Math.max(15_000L, book.relookSeconds * 1000L);
                Long prevOffer = offeredAt.get(o.symbol());
                if (ms - first < confirmMs || (prevOffer != null && ms - prevOffer < relookMs)) continue;
                // only offers inside the book's entry window count (earlier ones would be ignored by the book and never retried)
                ExpiryBook.Rules br = book.rules();
                if (t.isBefore(br.from()) || !t.isBefore(br.to())) continue;
                offeredAt.put(o.symbol(), ms);
                book.offerFor(spec.name(), new ExpiryBook.Candidate(null, now, o.symbol(), true, o.strike(), o.type(), b.ask(), shown, o.lot(), st.expected()),
                        new ExpiryRealism.Market(b.bid(), b.ask(), Math.max(0, ms - b.at()), (int) (b.askQty() / o.lot()), fair, st.sd()), k);
            }
            lv.put("signalsNow", signals);
            lv.put("offered", offeredAt.size());
            live = lv;
        }

        private void reset(LocalDate today) {
            day = today;
            options = List.of();
            loadError = null;
            path.clear();
            firstSeen.clear();
            offeredAt.clear();
            lastSpot = Double.NaN;
            spotChangedAt = 0;
            closeSaved = false;
            live = Map.of("state", "IDLE");
        }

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

        /** After the close: the index's minute closes and official close (retried each tick until both are in). */
        private void saveClose(LocalDate today) {
            try {
                if (!history.ready()) return;
                List<Bar> min = history.fetchToken(indexToken(), MarketDataStore.MINUTE, today, today);
                List<Bar> dayBar = history.fetchToken(indexToken(), MarketDataStore.DAY, today, today);
                if (!min.isEmpty()) bars.saveBars(spec.name(), MarketDataStore.MINUTE, min);
                if (!dayBar.isEmpty()) bars.saveBars(spec.name(), MarketDataStore.DAY, dayBar);
                if (!min.isEmpty() && !dayBar.isEmpty()) {
                    closeSaved = true;
                    log.info("expiry watcher {}: saved {} minute closes, official close {}", spec.name(), min.size(), dayBar.get(dayBar.size() - 1).close());
                }
            } catch (Exception e) {
                log.debug("expiry watcher {}: close not saved yet: {}", spec.name(), e.getMessage());
            }
        }
    }
}
