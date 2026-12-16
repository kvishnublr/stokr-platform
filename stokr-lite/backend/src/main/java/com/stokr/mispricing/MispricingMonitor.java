package com.stokr.mispricing;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.stokr.arbitrage.KiteInstruments;
import com.stokr.core.data.KiteQuoteClient;
import com.stokr.marketdata.MarketCalendar;
import com.stokr.zerodha.ZerodhaSession;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.sql.Date;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * PAPER-only NIFTY option mispricing monitor. Prices stream in over Kite's WebSocket (full depth); every
 * {@code evalMs} the detectors run on the latest book (REST quotes every 2 s if the stream is down). An opportunity
 * counts only when its net after all charges, at the size every leg shows, clears the threshold for its kind (box
 * Rs 500, conversion Rs 1,000 by default). Each new opportunity is "executed" on paper {@code execDelayMs} later at the
 * prices then, which is what a real order would meet; that realised result is the honest score. Never places orders.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MispricingMonitor {

    static final String INDEX = "NIFTY";
    static final String SPOT = "NSE:NIFTY 50";
    static final long SPOT_TOKEN = 256265;
    static final LocalTime OPEN = LocalTime.of(9, 15, 5), CLOSE = LocalTime.of(15, 29, 58);
    static final LocalTime SETTLE_START = LocalTime.of(15, 0);
    static final int MAX_EVENTS_PER_DETECTOR_PER_DAY = 3000;
    /** Current confirmation rule; paper statistics count only trades made under it (literal also in MispricingController SQL). */
    static final String RULE = "fresh-legs";

    private final KiteInstruments instruments;
    private final KiteQuoteClient quotes;
    private final ZerodhaSession zerodha;
    private final TickFeed feed;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final PaperPositions positions;
    private final ExpiryBook expiryBook;

    @Value("${stokr.mispricing.enabled:true}")
    boolean enabled;
    @Value("${stokr.mispricing.rate:0.065}")
    double rate;
    @Value("${stokr.mispricing.strikes-weekly:15}")
    int strikesWeekly;
    @Value("${stokr.mispricing.strikes-monthly:10}")
    int strikesMonthly;
    @Value("${stokr.mispricing.box-max-width:1000}")
    double boxMaxWidth;
    @Value("${stokr.mispricing.iv-min-vol-pts:1.5}")
    double ivMinVolPts;
    /** Off. Paper-tracked 7-8 Dec 2026 with fresh-quote confirmation: 148 box trades on 8 Dec lost Rs 27,957 all-at-once and
     *  Rs 57,290 leg by leg (only 10 of 3,804 gaps lasted 1.5 s over 7 days); real boxes go to co-located firms. */
    @Value("${stokr.mispricing.boxes-enabled:false}")
    boolean boxesEnabled;
    @Value("${stokr.mispricing.max-lots:10}")
    int maxLots;
    @Value("${stokr.mispricing.min-net-box:500}")
    double minNetBox;
    /** Rs 800 default (calibrated for 2 lots on the 5L reversal slice: ₹400/lot net after all charges). */
    @Value("${stokr.mispricing.min-net-conversion:800}")
    double minNetConversion;
    @Value("${stokr.mispricing.require-sequential-fill:true}")
    boolean requireSequentialFill = true;
    @Value("${stokr.mispricing.min-net-settlement:500}")
    double minNetSettlement;
    /** Band lock (expiry day): minimum net, and how far each strike must be from the index (wider before 15:00). */
    @Value("${stokr.mispricing.min-net-band:300}")
    double minNetBand;
    @Value("${stokr.mispricing.band-distance-window:0}")
    double bandDistanceWindow;
    @Value("${stokr.mispricing.band-distance-day:0}")
    double bandDistanceDay;
    /** Band lock pairs are sized to the displayed depth and at most this many lots. */
    @Value("${stokr.mispricing.band-max-lots:2}")
    int bandMaxLots;
    /** Band locks stop for the day once their legging losses (a leg that could not be matched, closed at once) reach this. */
    @Value("${stokr.mispricing.band-daily-loss-limit:3000}")
    double bandDailyLossLimit;
    private double bandLossToday = 0;
    @Value("${stokr.mispricing.min-net-iv:500}")
    double minNetIv;
    @Value("${stokr.mispricing.exec-delay-ms:700}")
    long execDelayMs;
    /** Gap between the legs of the sequential paper fill (one order after another, as a retail account sends them). */
    @Value("${stokr.mispricing.leg-gap-ms:250}")
    long legGapMs;
    /** An opportunity must stay above the bar this long before it counts: every leg streams ~1 update/s, so a shorter one
     *  is usually legs quoted at different moments of a fast move (it was gone by execution in the first live test). */
    @Value("${stokr.mispricing.confirm-ms:1500}")
    long confirmMs;
    @Value("${stokr.mispricing.stt-option-sell:0.0015}")
    double sttOptionSell;
    @Value("${stokr.mispricing.stt-exercise:0.0015}")
    double sttExercise;
    @Value("${stokr.mispricing.stt-future-sell:0.0005}")
    double sttFutureSell;

    private final EventTracker tracker = new EventTracker();
    private final GapMeter gapMeter = new GapMeter();
    private MakerSimulator maker;

    // today's state
    private LocalDate day;
    private List<KiteInstruments.IndexDerivative> universe = List.of();
    private double center = Double.NaN, step = 50;
    private LocalDate weekly, monthly;
    private KiteInstruments.IndexDerivative future;
    private final List<double[]> spotPath = new ArrayList<>(); // {epoch millis, spot} from 14:55
    /** When the index last changed (wall millis) and to what: a feed that stands still makes spot-based detectors see fake gaps. */
    private long spotChangedAt = 0;
    private boolean spotFrozenLogged = false;
    private double lastSpot = Double.NaN;
    /** Expiry-day detectors (settlement, band lock) pause once the index has not changed for this long. */
    static final long SPOT_FROZEN_MS = 180_000;

    /** True once the index has stood still for {@link #SPOT_FROZEN_MS}: NIFTY never sits on one price for minutes in trading hours. */
    static boolean spotFrozen(long changedAt, long nowMs) {
        return changedAt > 0 && nowMs - changedAt >= SPOT_FROZEN_MS;
    }
    private final Map<String, Integer> savedToday = new HashMap<>();
    private final List<Pending> pending = new ArrayList<>();
    private final Set<String> executed = new HashSet<>();
    private final Map<String, Long> firstSeenMs = new HashMap<>();   // key -> wall clock when the gap first appeared
    private final Map<String, Long> symbolToken = new HashMap<>();
    private String source = "";
    private int evaluationsToday, errorsToday, restSnapshots;
    private long lastRestAt;
    private String lastError;
    private Chain last;
    private volatile Map<String, Object> live = Map.of("state", "NOT_STARTED");
    private boolean seeded;

    record Pending(Detection d, LocalDateTime detectedAt, long dueAt, int lot, Map<String, Long> agesMs) {
    }

    /** A sequential paper fill in progress: leg i is placed at {@code startMs + i * legGapMs}. */
    record SeqJob(long tradeId, Detection d, String description, LocalDateTime detectedAt, LocalDateTime executedAt,
                  long delayMs, int lot, Map<String, Long> seenAgesMs, Map<String, Long> filledAgesMs,
                  SequentialFill fill, long seenMs, long startMs) {
    }

    private final List<SeqJob> seqJobs = new ArrayList<>();

    /** How old each leg's streamed quote is (ms), by symbol; empty on REST snapshots. */
    Map<String, Long> legAges(Detection d, long wall) {
        Map<String, Long> out = new HashMap<>();
        if (!"STREAM".equals(source)) return out;
        for (Detection.LegSpec l : d.legs()) {
            Long token = l.future() ? Long.valueOf(future.token()) : symbolToken.get(l.symbol());
            TickFeed.Book b = token == null ? null : feed.book(token);
            if (b != null) out.put(l.symbol(), wall - b.at());
        }
        return out;
    }

    /** Latest streamed book of one contract by trading symbol, or null if it is not streamed (for marking trades). */
    public PositionBook.Quote liveQuote(String symbol) {
        Long token = symbolToken.get(symbol);
        TickFeed.Book b = token == null ? null : feed.book(token);
        return b == null ? null : new PositionBook.Quote(b.bid(), b.ask(), b.bidQty(), b.askQty(), b.at());
    }

    /** Subscribes these contracts to the stream so they can be marked (kept with the watched set until the day ends). */
    public synchronized void watchSymbols(java.util.Collection<String> symbols) {
        for (String s : symbols) if (symbolToken.containsKey(s)) extraSymbols.add(s);
    }

    private final Set<String> extraSymbols = new LinkedHashSet<>();
    /** Tokens other books ask to stream on the same connection (e.g. SENSEX and its options on its expiry day). */
    private final Map<String, Set<Long>> foreignTokens = new java.util.concurrent.ConcurrentHashMap<>();

    /** Tokens {@code owner} wants streamed (replaces that owner's earlier set; empty to stop). */
    public void setForeignTokens(String owner, java.util.Collection<Long> tokens) {
        if (tokens.isEmpty()) foreignTokens.remove(owner);
        else foreignTokens.put(owner, Set.copyOf(tokens));
        if (!"probe".equals(owner) && !tokens.isEmpty()) foreignTokens.remove("probe");
    }

    /** The legs of a 1-lot reversal at the monthly strike nearest the future (for the margin calculator). */
    public synchronized List<KiteMargins.Order> sampleReversal() throws Exception {
        if (universe.isEmpty() && zerodha.ready()) loadUniverse(LocalDate.now(MarketCalendar.IST));
        if (future == null || universe.isEmpty()) return List.of();
        TickFeed.Book fb = feed.book(future.token());
        double ref = fb != null && fb.ltp() > 0 ? fb.ltp() : center;
        double k = Math.round(ref / step) * step;
        String ce = null, pe = null;
        for (KiteInstruments.IndexDerivative d : universe) {
            if (!d.expiry().equals(monthly) || Math.abs(d.strike() - k) > 1e-6) continue;
            if ("CE".equals(d.type())) ce = d.tradingSymbol();
            if ("PE".equals(d.type())) pe = d.tradingSymbol();
        }
        if (ce == null || pe == null) return List.of();
        int q = future.lotSize();
        return List.of(new KiteMargins.Order(future.tradingSymbol(), true, q), new KiteMargins.Order(ce, false, q), new KiteMargins.Order(pe, true, q));
    }

    OptionCosts costs() {
        OptionCosts d = OptionCosts.defaults();
        return new OptionCosts(d.brokeragePerOrder(), sttOptionSell, sttExercise, sttFutureSell, d.exchangeOption(), d.exchangeFuture(),
                d.stampOptionBuy(), d.stampFutureBuy(), d.sebi(), d.gst());
    }

    Map<String, Double> thresholds() {
        Map<String, Double> t = new LinkedHashMap<>();
        t.put(Detection.BOX, minNetBox);
        t.put(Detection.CONVERSION, minNetConversion);
        t.put(Detection.SETTLEMENT, minNetSettlement);
        t.put(Detection.BAND, minNetBand);
        t.put(Detection.IV_OUTLIER, minNetIv);
        t.put(Detection.MAKER_BOX, minNetBox);
        return t;
    }

    Map<String, Object> settings() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("thresholds", thresholds());
        m.put("maxLots", maxLots);
        m.put("boxesEnabled", boxesEnabled);
        m.put("execDelayMs", execDelayMs);
        m.put("confirmMs", confirmMs);
        m.put("rate", rate);
        m.put("charges", costs());
        return m;
    }

    public Map<String, Object> live() {
        return live;
    }

    @Scheduled(fixedDelay = 250, initialDelay = 30000)
    public void tick() {
        if (!enabled) return;
        LocalDateTime now = LocalDateTime.now(MarketCalendar.IST).truncatedTo(ChronoUnit.MILLIS);
        LocalDate today = now.toLocalDate();
        try {
            positions.expireDue(now);
        } catch (Exception e) {
            log.warn("paper position expiry failed: {}", e.getMessage());
        }
        boolean open = MarketCalendar.isTradingDay(today) && !now.toLocalTime().isBefore(OPEN) && !now.toLocalTime().isAfter(CLOSE);
        if (!open) {
            if (tracker.openCount() > 0) save(tracker.closeAll());
            if (now.toLocalTime().isAfter(CLOSE)) {
                GapMeter.Minute lastMin = gapMeter.flush();
                if (lastMin != null) saveGap(lastMin);
            }
            if ("RUNNING".equals(live.get("state"))) {
                Map<String, Object> closed = new LinkedHashMap<>(live);
                closed.put("state", "CLOSED");
                closed.put("opportunities", List.of());
                live = closed;
            }
            if (now.toLocalTime().isAfter(CLOSE) && feed.stats().get("connected") == Boolean.TRUE) feed.close("market closed");
            return;
        }
        try {
            evaluate(now);
        } catch (Exception e) {
            errorsToday++;
            lastError = now.toLocalTime().withNano(0) + " " + e.getMessage();
            if (errorsToday % 100 == 1) log.warn("mispricing evaluation failed: {}", e.getMessage());
        }
    }

    synchronized void evaluate(LocalDateTime now) throws Exception {
        LocalDate today = now.toLocalDate();
        if (!today.equals(day)) newDay(today);
        if (!zerodha.ready()) {
            live = Map.of("state", "WAITING", "at", now.toString(), "problem", "Zerodha is not connected");
            return;
        }
        if (universe.isEmpty()) loadUniverse(today);
        positions.refreshMargin(() -> {
            try {
                return sampleReversal();
            } catch (Exception e) {
                return List.of();
            }
        });
        if (!seeded) {
            seeded = true;
            positions.seedFromHistory(today, rate, thresholds(), costs(), future.lotSize());
        }
        List<KiteInstruments.IndexDerivative> watched = watched();
        Set<Long> tokens = new HashSet<>();
        tokens.add(SPOT_TOKEN);
        tokens.add(future.token());
        for (KiteInstruments.IndexDerivative d : watched) tokens.add(d.token());
        for (String sym : extraSymbols) {
            Long t = symbolToken.get(sym);
            if (t != null) tokens.add(t);
        }
        for (String sym : positions.symbols()) {
            Long t = symbolToken.get(sym);
            if (t != null) tokens.add(t);
        }
        for (Set<Long> f : foreignTokens.values()) tokens.addAll(f);
        feed.ensure(tokens);

        Chain chain;
        if (feed.live() && feed.book(SPOT_TOKEN) != null) {
            chain = fromFeed(now, watched);
            source = "STREAM";
        } else {
            long ms = System.currentTimeMillis();
            if (ms - lastRestAt < 2000) return; // REST fallback at most every 2 s
            lastRestAt = ms;
            chain = fromRest(now, watched);
            source = "REST";
            restSnapshots++;
        }
        if (chain == null) return;
        last = chain;
        evaluationsToday++;
        double spot = chain.spot();
        if (Double.isNaN(center) || Math.abs(spot - center) > 3 * step) center = Math.round(spot / step) * step;
        long wallNow = System.currentTimeMillis();
        if (Double.isNaN(lastSpot) || spot != lastSpot) {
            lastSpot = spot;
            spotChangedAt = wallNow;
        }
        boolean frozen = spotFrozen(spotChangedAt, wallNow);
        if (frozen && !spotFrozenLogged) {
            log.warn("mispricing: NIFTY {} unchanged for {}s; settlement and band-lock detectors paused until it moves", spot, (wallNow - spotChangedAt) / 1000);
            spotFrozenLogged = true;
        } else if (!frozen) spotFrozenLogged = false;
        // a frozen reading must not enter the settlement average either
        if (!frozen && !now.toLocalTime().isBefore(LocalTime.of(14, 55))) spotPath.add(new double[]{now.toInstant(ZoneOffset.UTC).toEpochMilli(), spot});

        GapMeter.Reading gap = GapMeter.read(chain, rate);
        if (gap != null) {
            GapMeter.Minute done = gapMeter.add(now, gap, spot);
            if (done != null) saveGap(done);
        }

        OptionCosts k = costs();
        List<Detection> all = new ArrayList<>();
        Map<String, Object> settlementState = null;
        for (Chain.Expiry e : chain.expiries()) {
            if (boxesEnabled) all.addAll(Detectors.boxes(chain, e, k, rate, boxMaxWidth, maxLots));
            all.addAll(Detectors.conversions(chain, e, k, rate, maxLots));
            all.addAll(Detectors.ivOutliers(chain, e, rate, ivMinVolPts, k, maxLots));
            if (e.date().equals(today) && !frozen && bandLossToday < bandDailyLossLimit)   // expiry day: band locks (paired, small)
                all.addAll(Detectors.bandLocks(chain, e, spot, now.toLocalTime().isBefore(SETTLE_START) ? bandDistanceDay : bandDistanceWindow, k,
                        Math.min(maxLots, bandMaxLots)));
            if (e.date().equals(today) && !frozen && !now.toLocalTime().isBefore(SETTLE_START)) {
                Detectors.Settlement st = settlementNow(now, spot);
                if (st != null) {
                    all.addAll(Detectors.settlementGaps(chain, e, st, k, maxLots));
                    settlementState = Map.of("runningAverage", Detectors.round(st.average()), "fractionDone", Detectors.round(st.fractionDone()),
                            "expected", Detectors.round(st.expected()), "sd", Detectors.round(st.sd()), "spot", spot);
                }
            }
        }
        Map<String, Double> th = thresholds();
        List<Detection> hits = all.stream().filter(d -> d.netTotal() >= th.getOrDefault(d.detector(), 500.0)).toList();

        // paper execution: once an opportunity has held above the bar for confirmMs, it is "sent" at that moment's prices
        // and re-priced execDelayMs later (what a real order would meet). One execution per continuous opportunity.
        long wall = System.currentTimeMillis();
        for (Detection d : hits) {
            firstSeenMs.putIfAbsent(d.key(), wall);
            if (confirmed(d, wall) && !d.detector().equals(Detection.IV_OUTLIER) && !d.legs().isEmpty() && executed.add(d.key())) {
                pending.add(new Pending(d, now, wall + execDelayMs, chain.lot(), legAges(d, wall)));
            }
        }
        settlePending(chain, now, k);
        stepSequential(chain, k);
        // early unwinds of open paper positions, on the live stream only (REST snapshots are too coarse to confirm)
        if ("STREAM".equals(source)) positions.step(now, wall, sym -> {
            Long t = symbolToken.get(sym);
            TickFeed.Book b = t == null ? null : feed.book(t);
            return b == null ? null : new PositionBook.Quote(b.bid(), b.ask(), b.bidQty(), b.askQty(), b.at());
        }, k, confirmMs, execDelayMs);

        List<Detection> fills = new ArrayList<>();
        if (boxesEnabled) for (Chain.Expiry e : chain.expiries()) fills.addAll(maker.step(chain, e, k, rate));
        save(tracker.update(hits, now));
        executed.removeIf(key -> !tracker.isOpen(key));
        firstSeenMs.keySet().removeIf(key -> !tracker.isOpen(key));
        for (Detection f : fills) saveOne(f, now, now, 1, f, f);

        // live view
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("state", "RUNNING");
        m.put("source", source);
        m.put("at", now.toString());
        m.put("spot", spot);
        m.put("future", chain.future() == null ? null : Map.of("symbol", future.tradingSymbol(), "bid", chain.future().bid(),
                "ask", chain.future().ask(), "basis", Detectors.round(chain.future().mid() - spot)));
        m.put("expiries", chain.expiries().stream().map(e -> Map.of("date", e.date().toString(), "strikes", e.strikes().size(),
                "monthly", e.date().equals(monthly))).toList());
        m.put("lot", chain.lot());
        m.put("instruments", tokens.size());
        m.put("evaluationsToday", evaluationsToday);
        m.put("restSnapshots", restSnapshots);
        m.put("errorsToday", errorsToday);
        m.put("lastError", lastError);
        m.put("feed", feed.stats());
        m.put("openEvents", tracker.openCount());
        m.put("pendingExecutions", pending.size());
        m.put("maker", Map.of("resting", maker.open(), "placed", maker.placed, "filled", maker.filled, "expired", maker.expired));
        m.put("settlement", settlementState);
        m.put("bandLossToday", Detectors.round(bandLossToday));
        m.put("bandStopped", bandLossToday >= bandDailyLossLimit);
        m.put("spotFrozen", spotFrozen(spotChangedAt, System.currentTimeMillis()));
        m.put("spotUnchangedSeconds", spotChangedAt == 0 ? null : (System.currentTimeMillis() - spotChangedAt) / 1000);
        m.put("positions", positions.view(now));
        m.put("opportunities", hits.stream().sorted(Comparator.comparingDouble(Detection::netTotal).reversed()).limit(12)
                .map(d -> {
                    Map<String, Object> v = view(d, tracker.openedAt(d.key()), now);
                    v.put("confirmed", confirmed(d, wall));
                    return v;
                }).toList());
        Map<String, Object> near = new LinkedHashMap<>();
        for (String det : boxesEnabled ? List.of(Detection.BOX, Detection.CONVERSION, Detection.SETTLEMENT, Detection.IV_OUTLIER)
                : List.of(Detection.CONVERSION, Detection.SETTLEMENT, Detection.IV_OUTLIER)) {
            near.put(det, all.stream().filter(d -> d.detector().equals(det) && d.netTotal() < th.get(det))
                    .sorted(Comparator.comparingDouble(Detection::netTotal).reversed()).limit(3).map(d -> view(d, null, now)).toList());
        }
        m.put("nearMisses", near);
        m.put("gap", gap == null ? null : Map.of("mid", gap.mid(), "bestExec", gap.bestExec(), "strikes", gap.strikes(),
                "expiry", gap.expiry().toString(), "daysLeft", gap.daysLeft(),
                "today", gapMeter.today().stream().map(x -> List.of(x.minute().toLocalTime().toString(), x.mid(), x.bestExec())).toList()));
        live = m;
        if (evaluationsToday % 240 == 0) saveDay(today);
    }

    /**
     * Real, not an artefact of legs quoted at different moments: above the bar for {@code confirmMs}, and (on the stream)
     * every leg has had a fresh update since the gap appeared. In the first live test, boxes built on one strike whose
     * quote had not refreshed while NIFTY moved all vanished by execution.
     */
    boolean confirmed(Detection d, long wall) {
        Long first = firstSeenMs.get(d.key());
        if (first == null || wall - first < confirmMs) return false;
        if (!"STREAM".equals(source)) return true; // a REST snapshot prices every leg at the same moment
        for (Detection.LegSpec l : d.legs()) {
            Long token = l.future() ? Long.valueOf(future.token()) : symbolToken.get(l.symbol());
            TickFeed.Book b = token == null ? null : feed.book(token);
            if (b == null || b.at() <= first) return false;
        }
        return true;
    }

    Map<String, Object> view(Detection d, LocalDateTime openedAt, LocalDateTime now) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("detector", d.detector());
        v.put("key", d.key());
        v.put("description", d.description());
        v.put("edgePts", d.edgePts());
        v.put("netPerLot", d.netPerLot());
        v.put("lots", d.lots());
        v.put("netTotal", d.netTotal());
        v.put("ageMs", openedAt == null ? 0 : Duration.between(openedAt, now).toMillis());
        v.put("legs", d.legs().stream().map(l -> Map.of("symbol", l.symbol(), "side", l.buy() ? "BUY" : "SELL", "price", l.price(), "qty", l.qty())).toList());
        v.put("details", d.details());
        return v;
    }

    /** Re-prices due paper executions at the current book: buys at the ask, sells at the bid, size limited by the book. */
    private void settlePending(Chain chain, LocalDateTime now, OptionCosts k) {
        long ms = System.currentTimeMillis();
        Map<String, Chain.Leg> bySymbol = new HashMap<>();
        if (chain.future() != null) bySymbol.put(chain.future().symbol(), chain.future());
        for (Chain.Expiry e : chain.expiries()) for (Chain.Strike s : e.strikes().values()) {
            bySymbol.put(s.call().symbol(), s.call());
            bySymbol.put(s.put().symbol(), s.put());
        }
        Map<String, Long> agesNow = new HashMap<>();
        for (Iterator<Pending> it = pending.iterator(); it.hasNext(); ) {
            Pending p = it.next();
            if (p.dueAt() > ms) continue;
            it.remove();
            Detection d = p.d();
            agesNow.clear();
            agesNow.putAll(legAges(d, ms));
            boolean priced = true;
            long minQty = Long.MAX_VALUE;
            Map<String, Double> px = new HashMap<>();
            for (Detection.LegSpec l : d.legs()) {
                Chain.Leg q = bySymbol.get(l.symbol());
                if (q == null || !q.ok()) {
                    priced = false;
                    break;
                }
                px.put(l.symbol(), l.buy() ? q.ask() : q.bid());
                minQty = Math.min(minQty, l.buy() ? q.askQty() : q.bidQty());
            }
            int lots = priced ? (int) Math.min(d.lots(), minQty / p.lot()) : 0;
            String status = !priced ? "NO_PRICE" : lots < 1 ? "MISSED" : lots < d.lots() ? "PARTIAL" : "FILLED";
            double realized = lots < 1 ? 0 : Ticket.net(d.constant(), d.fixedPerLot(), d.legs(), l -> px.get(l.symbol()), p.lot(), lots, k);
            List<Map<String, Object>> legs = new ArrayList<>();
            List<PaperBook.Leg> bookLegs = new ArrayList<>();
            for (Detection.LegSpec l : d.legs()) {
                double filled = px.getOrDefault(l.symbol(), 0.0);
                long ageSeen = p.agesMs().getOrDefault(l.symbol(), -1L), ageFilled = agesNow.getOrDefault(l.symbol(), -1L);
                legs.add(Map.of("symbol", l.symbol(), "side", l.buy() ? "BUY" : "SELL", "seen", l.price(), "filled", filled, "future", l.future(),
                        "ageSeenMs", ageSeen, "ageFilledMs", ageFilled));
                bookLegs.add(new PaperBook.Leg(l.symbol(), l.buy(), l.future(), l.price(), filled, ageSeen, ageFilled));
            }
            String description = d.description() + " " + d.details().getOrDefault("expiry", "");
            try {
                Long tradeId = jdbc.queryForObject("INSERT INTO mispricing_trades (day, detector, description, detected_at, executed_at, delay_ms, lots_seen, "
                                + "lots_filled, expected_net, realized_net, status, legs, rule) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?) RETURNING id", Long.class,
                        Date.valueOf(now.toLocalDate()), d.detector(), description,
                        Timestamp.valueOf(p.detectedAt()), Timestamp.valueOf(now), Duration.between(p.detectedAt(), now).toMillis(), d.lots(), lots,
                        d.netTotal(), Detectors.round(realized), status, json.writeValueAsString(legs), RULE);
                if (tradeId != null && !d.legs().isEmpty())
                    seqJobs.add(new SeqJob(tradeId, d, description, p.detectedAt(), now, Duration.between(p.detectedAt(), now).toMillis(),
                            p.lot(), new HashMap<>(p.agesMs()), new HashMap<>(), new SequentialFill(d, p.lot()), p.dueAt() - execDelayMs, p.dueAt()));
                if (Detection.SETTLEMENT.equals(d.detector()) && lots >= 1 && d.legs().size() == 1) {
                    Detection.LegSpec l0 = d.legs().get(0);
                    java.util.regex.Matcher mm = java.util.regex.Pattern.compile("(\\d+) (CE|PE)").matcher(d.description());
                    Object proj = d.details().get("expectedSettlement");
                    Chain.Leg q0 = bySymbol.get(l0.symbol());
                    Object fair0 = d.details().get("fair");
                    Long age0 = agesNow.get(l0.symbol());
                    if (mm.find() && q0 != null && fair0 instanceof Number fv)
                        expiryBook.offer(new ExpiryBook.Candidate(tradeId, now, l0.symbol(), l0.buy(), Integer.parseInt(mm.group(1)), mm.group(2),
                                        px.get(l0.symbol()), lots, p.lot(), proj instanceof Number n ? n.doubleValue() : null),
                                new ExpiryRealism.Market(q0.bid(), q0.ask(), age0 == null || age0 < 0 ? null : age0, (int) (q0.askQty() / p.lot()), fv.doubleValue(),
                                        d.details().get("settlementSd") instanceof Number sdv ? sdv.doubleValue() : Double.NaN), k);
                }
                if (!requireSequentialFill || !Detection.CONVERSION.equals(d.detector())) {
                    positions.onExecution(tradeId == null ? 0 : tradeId, d, description, p.detectedAt(), now, Duration.between(p.detectedAt(), now).toMillis(),
                            lots, Detectors.round(realized), status, bookLegs, p.lot(), thresholds().getOrDefault(d.detector(), 500.0), rate, k);
                }
            } catch (Exception ex) {
                log.warn("paper execution not saved: {}", ex.getMessage());
            }
        }
    }

    /** Places the next due leg of every sequential paper fill; saves the ones that are complete. */
    private void stepSequential(Chain chain, OptionCosts k) {
        if (seqJobs.isEmpty()) return;
        long ms = System.currentTimeMillis();
        Map<String, Chain.Leg> bySymbol = new HashMap<>();
        if (chain.future() != null) bySymbol.put(chain.future().symbol(), chain.future());
        for (Chain.Expiry e : chain.expiries()) for (Chain.Strike s : e.strikes().values()) {
            bySymbol.put(s.call().symbol(), s.call());
            bySymbol.put(s.put().symbol(), s.put());
        }
        for (Iterator<SeqJob> it = seqJobs.iterator(); it.hasNext(); ) {
            SeqJob j = it.next();
            SequentialFill f = j.fill();
            if (!f.done() && ms >= j.startMs() + f.next() * legGapMs) {
                Detection.LegSpec nextLeg = f.nextLeg();
                String sym = nextLeg.symbol();
                Chain.Leg q = bySymbol.get(sym);
                if (q == null) {   // strike no longer in the watched window: read the stream directly
                    Long token = nextLeg.future() ? Long.valueOf(future.token()) : symbolToken.get(sym);
                    TickFeed.Book b = token == null ? null : feed.book(token);
                    if (b != null) q = new Chain.Leg(sym, b.bid(), b.ask(), b.bidQty(), b.askQty());
                }
                if ("STREAM".equals(source)) {
                    Long token = nextLeg.future() ? Long.valueOf(future.token()) : symbolToken.get(sym);
                    TickFeed.Book b = token == null ? null : feed.book(token);
                    if (b != null) j.filledAgesMs().put(sym, Math.max(0, ms - b.at()));
                }
                f.fillNext(q, ms - j.seenMs());
            }
            if (!f.done()) continue;
            it.remove();
            SequentialFill.Result r = f.finish(bySymbol, k);
            if (Detection.BAND.equals(f.detector()) && r.leggingLoss() > 0) {
                bandLossToday += r.leggingLoss();
                if (bandLossToday >= bandDailyLossLimit)
                    log.warn("mispricing: band-lock legging losses today {} reached the limit {}; band locks stopped for the day", Detectors.round(bandLossToday), bandDailyLossLimit);
            }
            try {
                jdbc.update("UPDATE mispricing_trades SET seq_status = ?, seq_lots = ?, seq_net = ?, seq_legging = ?, seq_legs = ?, seq_gap_ms = ? WHERE id = ?",
                        r.status(), r.lots(), Detectors.round(r.net()), Detectors.round(r.leggingLoss()), json.writeValueAsString(r.legs()), (int) legGapMs, j.tradeId());
            } catch (Exception ex) {
                log.warn("sequential fill not saved: {}", ex.getMessage());
            }
            if (requireSequentialFill && Detection.CONVERSION.equals(f.detector()) && r.lots() >= 1 && ("FILLED".equals(r.status()) || "PARTIAL".equals(r.status()))) {
                Map<String, Double> seqPx = new HashMap<>();
                for (SequentialFill.LegFill lf : r.legs()) if (lf.price() != null) seqPx.put(lf.symbol(), lf.price());
                List<PaperBook.Leg> seqLegs = new ArrayList<>();
                for (Detection.LegSpec l : j.d().legs()) {
                    double filled = seqPx.getOrDefault(l.symbol(), 0.0);
                    seqLegs.add(new PaperBook.Leg(l.symbol(), l.buy(), l.future(), l.price(), filled,
                            j.seenAgesMs().getOrDefault(l.symbol(), -1L), j.filledAgesMs().getOrDefault(l.symbol(), -1L)));
                }
                positions.onExecution(j.tradeId(), j.d(), j.description(), j.detectedAt(), j.executedAt(), j.delayMs(),
                        r.lots(), Detectors.round(r.tradeNet()), r.status(), seqLegs, j.lot(),
                        thresholds().getOrDefault(j.d().detector(), 500.0), rate, k);
            }
        }
    }

    private void newDay(LocalDate today) {
        if (tracker.openCount() > 0) save(tracker.closeAll());
        GapMeter.Minute lastMin = gapMeter.flush();
        if (lastMin != null) saveGap(lastMin);
        day = today;
        universe = List.of();
        center = Double.NaN;
        spotPath.clear();
        spotChangedAt = 0;
        lastSpot = Double.NaN;
        bandLossToday = 0;
        savedToday.clear();
        pending.clear();
        seqJobs.clear();
        extraSymbols.clear();
        executed.clear();
        firstSeenMs.clear();
        evaluationsToday = errorsToday = restSnapshots = 0;
        lastError = null;
        last = null;
        maker = new MakerSimulator(minNetBox, Duration.ofSeconds(60), 60);
        gapMeter.reset();
    }

    private void saveGap(GapMeter.Minute g) {
        try {
            jdbc.update("INSERT INTO mispricing_gap_minutes (minute, day, expiry, days_left, gap_mid, best_exec, strikes, future, spot) "
                            + "VALUES (?,?,?,?,?,?,?,?,?) ON CONFLICT (minute) DO NOTHING",
                    Timestamp.valueOf(g.minute()), Date.valueOf(g.minute().toLocalDate()), g.expiry() == null ? null : Date.valueOf(g.expiry()),
                    (int) g.daysLeft(), g.mid(), g.bestExec(), g.strikes(), g.future(), g.spot());
        } catch (Exception ex) {
            log.warn("gap minute not saved: {}", ex.getMessage());
        }
    }

    private void loadUniverse(LocalDate today) throws Exception {
        List<KiteInstruments.IndexDerivative> all = instruments.indexDerivatives(INDEX, today);
        weekly = all.stream().filter(d -> !"FUT".equals(d.type())).map(KiteInstruments.IndexDerivative::expiry).min(LocalDate::compareTo).orElse(null);
        future = all.stream().filter(d -> "FUT".equals(d.type())).min(Comparator.comparing(KiteInstruments.IndexDerivative::expiry)).orElse(null);
        if (weekly == null || future == null) throw new IllegalStateException("no NIFTY options/futures in Kite's NFO list");
        monthly = future.expiry();
        List<Double> strikes = all.stream().filter(d -> d.expiry().equals(weekly) && "CE".equals(d.type()))
                .map(KiteInstruments.IndexDerivative::strike).distinct().sorted().toList();
        double best = Double.MAX_VALUE;
        for (int i = 1; i < strikes.size(); i++) best = Math.min(best, strikes.get(i) - strikes.get(i - 1));
        step = best == Double.MAX_VALUE ? 50 : best;
        universe = all;
        symbolToken.clear();
        for (KiteInstruments.IndexDerivative d : all) symbolToken.put(d.tradingSymbol(), d.token());
        if (Double.isNaN(center)) {
            var q = quotes.quotes(List.of(SPOT)).get(SPOT);
            if (q == null || q.ltp() <= 0) throw new IllegalStateException("no NIFTY spot quote");
            center = Math.round(q.ltp() / step) * step;
        }
    }

    /** Options in the strike windows of the weekly and monthly expiries. */
    private List<KiteInstruments.IndexDerivative> watched() {
        List<KiteInstruments.IndexDerivative> out = new ArrayList<>();
        for (KiteInstruments.IndexDerivative d : universe) {
            if ("FUT".equals(d.type())) continue;
            int n = d.expiry().equals(weekly) ? strikesWeekly : d.expiry().equals(monthly) ? strikesMonthly : -1;
            if (n < 0) continue;
            if (Math.abs(d.strike() - center) <= n * step + 1e-6 && Math.abs(Math.round(d.strike() / step) * step - d.strike()) < 1e-6) out.add(d);
        }
        return out;
    }

    private Chain fromFeed(LocalDateTime now, List<KiteInstruments.IndexDerivative> watched) {
        TickFeed.Book s = feed.book(SPOT_TOKEN);
        if (s == null || s.ltp() <= 0) return null;
        Map<KiteInstruments.IndexDerivative, Chain.Leg> legs = new HashMap<>();
        for (KiteInstruments.IndexDerivative d : watched) {
            TickFeed.Book b = feed.book(d.token());
            if (b != null) legs.put(d, new Chain.Leg(d.tradingSymbol(), b.bid(), b.ask(), b.bidQty(), b.askQty()));
        }
        TickFeed.Book f = feed.book(future.token());
        Chain.Leg fut = f == null ? null : new Chain.Leg(future.tradingSymbol(), f.bid(), f.ask(), f.bidQty(), f.askQty());
        return build(now, s.ltp(), legs, fut);
    }

    private Chain fromRest(LocalDateTime now, List<KiteInstruments.IndexDerivative> watched) {
        Set<String> want = new LinkedHashSet<>();
        want.add(SPOT);
        want.add("NFO:" + future.tradingSymbol());
        for (KiteInstruments.IndexDerivative d : watched) want.add("NFO:" + d.tradingSymbol());
        Map<String, KiteQuoteClient.Raw> q = quotes.quotes(want);
        KiteQuoteClient.Raw sq = q.get(SPOT);
        if (sq == null || sq.ltp() <= 0) throw new IllegalStateException("no NIFTY spot in the quote response");
        Map<KiteInstruments.IndexDerivative, Chain.Leg> legs = new HashMap<>();
        for (KiteInstruments.IndexDerivative d : watched) {
            KiteQuoteClient.Raw r = q.get("NFO:" + d.tradingSymbol());
            if (r != null) legs.put(d, new Chain.Leg(d.tradingSymbol(), r.bid(), r.ask(), r.bidQty(), r.askQty()));
        }
        KiteQuoteClient.Raw f = q.get("NFO:" + future.tradingSymbol());
        Chain.Leg fut = f == null ? null : new Chain.Leg(future.tradingSymbol(), f.bid(), f.ask(), f.bidQty(), f.askQty());
        return build(now, sq.ltp(), legs, fut);
    }

    private Chain build(LocalDateTime now, double spot, Map<KiteInstruments.IndexDerivative, Chain.Leg> legs, Chain.Leg fut) {
        Map<LocalDate, TreeMap<Double, Chain.Leg[]>> byExp = new TreeMap<>();
        for (var en : legs.entrySet()) {
            KiteInstruments.IndexDerivative d = en.getKey();
            Chain.Leg[] pair = byExp.computeIfAbsent(d.expiry(), x -> new TreeMap<>()).computeIfAbsent(d.strike(), x -> new Chain.Leg[2]);
            pair["CE".equals(d.type()) ? 0 : 1] = en.getValue();
        }
        List<Chain.Expiry> exps = new ArrayList<>();
        byExp.forEach((exp, m) -> {
            TreeMap<Double, Chain.Strike> strikes = new TreeMap<>();
            m.forEach((k, v) -> {
                if (v[0] != null && v[1] != null) strikes.put(k, new Chain.Strike(k, v[0], v[1]));
            });
            double minutes = Duration.between(now, exp.atTime(15, 30)).toSeconds() / 60.0;
            exps.add(new Chain.Expiry(exp, Math.max(minutes, 1) / (365.0 * 24 * 60), strikes));
        });
        return new Chain(now, spot, fut, monthly, exps, future.lotSize());
    }

    /** Running time-average since 15:00 and the 1-minute volatility of the last 20 minutes of samples. */
    private Detectors.Settlement settlementNow(LocalDateTime now, double spot) {
        long start = now.toLocalDate().atTime(SETTLE_START).toInstant(ZoneOffset.UTC).toEpochMilli();
        long t = now.toInstant(ZoneOffset.UTC).toEpochMilli();
        List<double[]> since = spotPath.stream().filter(p -> p[0] >= start).toList();
        if (since.isEmpty()) return null;
        double avg = since.stream().mapToDouble(p -> p[1]).average().orElse(spot);
        double f = Math.min(1, (t - start) / 1_800_000.0);
        List<double[]> recent = spotPath.stream().filter(p -> p[0] >= t - 1_200_000).toList();
        double sumSq = 0, secs = 0;
        for (int i = 1; i < recent.size(); i++) {
            double r = Math.log(recent.get(i)[1] / recent.get(i - 1)[1]);
            sumSq += r * r;
            secs += (recent.get(i)[0] - recent.get(i - 1)[0]) / 1000.0;
        }
        double volPerMin = secs > 60 ? Math.sqrt(sumSq / secs * 60) : 0.0004;
        return Detectors.settlement(avg, f, spot, Math.max(volPerMin, 0.0002));
    }

    // ------------------------------------------------------------------ storage

    private void save(List<EventTracker.Event> ended) {
        for (EventTracker.Event e : ended) saveOne(e.first, e.firstAt, e.lastAt, e.snapshots, e.best, e.last);
    }

    private void saveOne(Detection first, LocalDateTime firstAt, LocalDateTime lastAt, int snapshots, Detection best, Detection last) {
        int n = savedToday.merge(first.detector(), 1, Integer::sum);
        if (n > MAX_EVENTS_PER_DETECTOR_PER_DAY) return;
        try {
            Map<String, Object> details = new LinkedHashMap<>(best.details());
            details.put("legs", best.legs().stream().map(l -> (l.buy() ? "buy " : "sell ") + l.symbol() + " @" + l.price()).toList());
            jdbc.update("INSERT INTO mispricing_events (day, detector, event_key, description, first_at, last_at, snapshots, best_net, "
                            + "last_net, best_edge_pts, lots, details) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)",
                    Date.valueOf(firstAt.toLocalDate()), first.detector(), first.key(),
                    best.description() + (best.details().get("expiry") == null ? "" : " " + best.details().get("expiry")),
                    Timestamp.valueOf(firstAt), Timestamp.valueOf(lastAt), snapshots, best.netTotal(), last.netTotal(), best.edgePts(), best.lots(),
                    json.writeValueAsString(details));
        } catch (Exception ex) {
            log.warn("mispricing event not saved: {}", ex.getMessage());
        }
    }

    private void saveDay(LocalDate d) {
        try {
            jdbc.update("INSERT INTO mispricing_days (day, snapshots, errors, last_error, updated_at) VALUES (?,?,?,?,?) "
                            + "ON CONFLICT (day) DO UPDATE SET snapshots = EXCLUDED.snapshots, errors = EXCLUDED.errors, "
                            + "last_error = EXCLUDED.last_error, updated_at = EXCLUDED.updated_at",
                    Date.valueOf(d), evaluationsToday, errorsToday, lastError, Timestamp.valueOf(LocalDateTime.now(MarketCalendar.IST)));
        } catch (Exception ex) {
            log.warn("mispricing day stats not saved: {}", ex.getMessage());
        }
    }
}
