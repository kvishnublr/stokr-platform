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
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * PAPER-only NIFTY option mispricing monitor. Every ~2 seconds in market hours it reads best bid/ask (with size) for
 * the nearest weekly expiry (+/- {@code strikesWeekly} strikes), the monthly expiry (+/- {@code strikesMonthly}),
 * the near future and the index, runs the detectors and records how often real, tradeable gaps appear and how long
 * they last. It never places orders.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MispricingMonitor {

    static final String INDEX = "NIFTY";
    static final String SPOT = "NSE:NIFTY 50";
    static final LocalTime OPEN = LocalTime.of(9, 15, 10), CLOSE = LocalTime.of(15, 29, 55);
    static final LocalTime SETTLE_START = LocalTime.of(15, 0);
    static final int MAX_EVENTS_PER_DETECTOR_PER_DAY = 3000;

    private final KiteInstruments instruments;
    private final KiteQuoteClient quotes;
    private final ZerodhaSession zerodha;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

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
    @Value("${stokr.mispricing.maker-target-net:150}")
    double makerTargetNet;
    @Value("${stokr.mispricing.stt-option-sell:0.0015}")
    double sttOptionSell;
    @Value("${stokr.mispricing.stt-exercise:0.0015}")
    double sttExercise;
    @Value("${stokr.mispricing.stt-future-sell:0.0005}")
    double sttFutureSell;

    private final EventTracker tracker = new EventTracker();
    private MakerSimulator maker;

    // today's state
    private LocalDate day;
    private List<KiteInstruments.IndexDerivative> universe = List.of();
    private double center = Double.NaN, step = 50;
    private LocalDate weekly, monthly;
    private String futureSymbol;
    private final List<double[]> spotPath = new ArrayList<>(); // {epoch second, spot} from 14:55
    private final Map<String, Integer> savedToday = new HashMap<>();
    private int snapshotsToday, errorsToday;
    private String lastError;
    private volatile Map<String, Object> live = Map.of("state", "NOT_STARTED");

    OptionCosts costs() {
        OptionCosts d = OptionCosts.defaults();
        return new OptionCosts(d.brokeragePerOrder(), sttOptionSell, sttExercise, sttFutureSell, d.exchangeOption(), d.exchangeFuture(),
                d.stampOptionBuy(), d.stampFutureBuy(), d.sebi(), d.gst());
    }

    public Map<String, Object> live() {
        return live;
    }

    @Scheduled(fixedDelay = 2000, initialDelay = 30000)
    public void tick() {
        if (!enabled) return;
        LocalDateTime now = LocalDateTime.now(MarketCalendar.IST).truncatedTo(ChronoUnit.MILLIS);
        LocalDate today = now.toLocalDate();
        if (!MarketCalendar.isTradingDay(today) || now.toLocalTime().isBefore(OPEN) || now.toLocalTime().isAfter(CLOSE)) {
            if (tracker.openCount() > 0) save(tracker.closeAll());
            return;
        }
        try {
            snapshot(now);
        } catch (Exception e) {
            errorsToday++;
            lastError = now.toLocalTime().withNano(0) + " " + e.getMessage();
            if (errorsToday % 50 == 1) log.warn("mispricing snapshot failed: {}", e.getMessage());
            saveDay(today);
        }
    }

    synchronized void snapshot(LocalDateTime now) throws Exception {
        LocalDate today = now.toLocalDate();
        if (!today.equals(day)) newDay(today);
        if (!zerodha.ready()) {
            live = Map.of("state", "WAITING", "at", now.toString(), "problem", "Zerodha is not connected");
            return;
        }
        if (universe.isEmpty()) loadUniverse(today);
        if (Double.isNaN(center)) {
            var q = quotes.quotes(List.of(SPOT)).get(SPOT);
            if (q == null || q.ltp() <= 0) throw new IllegalStateException("no NIFTY spot quote");
            center = Math.round(q.ltp() / step) * step;
        }
        Set<String> want = new LinkedHashSet<>();
        want.add(SPOT);
        if (futureSymbol != null) want.add("NFO:" + futureSymbol);
        for (KiteInstruments.IndexDerivative d : watched()) want.add("NFO:" + d.tradingSymbol());
        Map<String, KiteQuoteClient.Raw> q = quotes.quotes(want);
        KiteQuoteClient.Raw sq = q.get(SPOT);
        if (sq == null || sq.ltp() <= 0) throw new IllegalStateException("no NIFTY spot in the quote response");
        double spot = sq.ltp();
        if (Math.abs(spot - center) > 3 * step) center = Math.round(spot / step) * step; // re-centre the strike window
        Chain chain = build(now, spot, q);
        snapshotsToday++;

        if (!now.toLocalTime().isBefore(LocalTime.of(14, 55))) spotPath.add(new double[]{now.toEpochSecond(java.time.ZoneOffset.UTC), spot});

        OptionCosts k = costs();
        List<Detection> found = new ArrayList<>();
        Map<String, Object> settlementState = null;
        for (Chain.Expiry e : chain.expiries()) {
            found.addAll(Detectors.boxes(chain, e, k, rate, boxMaxWidth));
            found.addAll(Detectors.conversions(chain, e, k, rate));
            found.addAll(Detectors.ivOutliers(chain, e, rate, ivMinVolPts, k));
            if (e.date().equals(today) && !now.toLocalTime().isBefore(SETTLE_START)) {
                Detectors.Settlement st = settlementNow(now, spot);
                if (st != null) {
                    found.addAll(Detectors.settlementGaps(chain, e, st, k));
                    settlementState = Map.of("runningAverage", Detectors.round(st.average()), "fractionDone", Detectors.round(st.fractionDone()),
                            "expected", Detectors.round(st.expected()), "sd", Detectors.round(st.sd()), "spot", spot);
                }
            }
        }
        List<Detection> fills = new ArrayList<>();
        for (Chain.Expiry e : chain.expiries()) fills.addAll(maker.step(chain, e, k, rate));

        save(tracker.update(found, now));
        for (Detection f : fills) saveOne(f, now, now, 1, f, f);

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("state", "RUNNING");
        m.put("at", now.toString());
        m.put("spot", spot);
        m.put("future", chain.future() == null ? null : Map.of("symbol", futureSymbol, "bid", chain.future().bid(), "ask", chain.future().ask()));
        m.put("expiries", chain.expiries().stream().map(e -> Map.of("date", e.date().toString(), "strikes", e.strikes().size(),
                "monthly", e.date().equals(monthly))).toList());
        m.put("lot", chain.lot());
        m.put("instruments", want.size());
        m.put("snapshotsToday", snapshotsToday);
        m.put("errorsToday", errorsToday);
        m.put("lastError", lastError);
        m.put("openEvents", tracker.openCount());
        m.put("maker", Map.of("resting", maker.open(), "placed", maker.placed, "filled", maker.filled, "expired", maker.expired));
        m.put("settlement", settlementState);
        Map<String, List<Detection>> top = new LinkedHashMap<>();
        for (String det : List.of(Detection.BOX, Detection.CONVERSION, Detection.SETTLEMENT, Detection.IV_OUTLIER)) {
            top.put(det, found.stream().filter(d -> d.detector().equals(det))
                    .sorted(Comparator.comparingDouble(Detection::netPerLot).reversed()).limit(8).toList());
        }
        m.put("now", top);
        live = m;
        if (snapshotsToday % 30 == 0) saveDay(today);
    }

    private void newDay(LocalDate today) {
        if (tracker.openCount() > 0) save(tracker.closeAll());
        day = today;
        universe = List.of();
        center = Double.NaN;
        spotPath.clear();
        savedToday.clear();
        snapshotsToday = errorsToday = 0;
        lastError = null;
        maker = new MakerSimulator(makerTargetNet, Duration.ofSeconds(60), 60);
    }

    private void loadUniverse(LocalDate today) throws Exception {
        List<KiteInstruments.IndexDerivative> all = instruments.indexDerivatives(INDEX, today);
        weekly = all.stream().filter(d -> !"FUT".equals(d.type())).map(KiteInstruments.IndexDerivative::expiry).min(LocalDate::compareTo).orElse(null);
        var fut = all.stream().filter(d -> "FUT".equals(d.type())).min(Comparator.comparing(KiteInstruments.IndexDerivative::expiry)).orElse(null);
        if (weekly == null || fut == null) throw new IllegalStateException("no NIFTY options/futures in Kite's NFO list");
        monthly = fut.expiry();
        futureSymbol = fut.tradingSymbol();
        List<Double> strikes = all.stream().filter(d -> d.expiry().equals(weekly) && "CE".equals(d.type()))
                .map(KiteInstruments.IndexDerivative::strike).distinct().sorted().toList();
        double best = Double.MAX_VALUE;
        for (int i = 1; i < strikes.size(); i++) best = Math.min(best, strikes.get(i) - strikes.get(i - 1));
        step = best == Double.MAX_VALUE ? 50 : best;
        universe = all;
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

    private Chain build(LocalDateTime now, double spot, Map<String, KiteQuoteClient.Raw> q) {
        int lot = universe.stream().filter(d -> d.expiry().equals(weekly)).map(KiteInstruments.IndexDerivative::lotSize).findFirst().orElse(65);
        Map<LocalDate, TreeMap<Double, Chain.Leg[]>> byExp = new LinkedHashMap<>();
        for (KiteInstruments.IndexDerivative d : watched()) {
            KiteQuoteClient.Raw r = q.get("NFO:" + d.tradingSymbol());
            if (r == null) continue;
            Chain.Leg leg = new Chain.Leg(d.tradingSymbol(), r.bid(), r.ask(), r.bidQty(), r.askQty());
            Chain.Leg[] pair = byExp.computeIfAbsent(d.expiry(), x -> new TreeMap<>()).computeIfAbsent(d.strike(), x -> new Chain.Leg[2]);
            pair["CE".equals(d.type()) ? 0 : 1] = leg;
        }
        List<Chain.Expiry> exps = new ArrayList<>();
        byExp.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(en -> {
            TreeMap<Double, Chain.Strike> strikes = new TreeMap<>();
            en.getValue().forEach((k, v) -> {
                if (v[0] != null && v[1] != null) strikes.put(k, new Chain.Strike(k, v[0], v[1]));
            });
            double minutes = Duration.between(now, en.getKey().atTime(15, 30)).toSeconds() / 60.0;
            exps.add(new Chain.Expiry(en.getKey(), Math.max(minutes, 1) / (365.0 * 24 * 60), strikes));
        });
        KiteQuoteClient.Raw f = futureSymbol == null ? null : q.get("NFO:" + futureSymbol);
        Chain.Leg fut = f == null ? null : new Chain.Leg(futureSymbol, f.bid(), f.ask(), f.bidQty(), f.askQty());
        return new Chain(now, spot, fut, monthly, exps, lot);
    }

    /** Running time-average since 15:00 and the 1-minute volatility of the last 20 minutes of 2-second samples. */
    private Detectors.Settlement settlementNow(LocalDateTime now, double spot) {
        long start = now.toLocalDate().atTime(SETTLE_START).toEpochSecond(java.time.ZoneOffset.UTC);
        long t = now.toEpochSecond(java.time.ZoneOffset.UTC);
        List<double[]> since = spotPath.stream().filter(p -> p[0] >= start).toList();
        if (since.isEmpty()) return null;
        double avg = since.stream().mapToDouble(p -> p[1]).average().orElse(spot);
        double f = Math.min(1, (t - start) / 1800.0);
        List<double[]> recent = spotPath.stream().filter(p -> p[0] >= t - 1200).toList();
        double sumSq = 0, secs = 0;
        for (int i = 1; i < recent.size(); i++) {
            double r = Math.log(recent.get(i)[1] / recent.get(i - 1)[1]);
            sumSq += r * r;
            secs += recent.get(i)[0] - recent.get(i - 1)[0];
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
            jdbc.update("INSERT INTO mispricing_events (day, detector, event_key, description, first_at, last_at, snapshots, best_net, "
                            + "last_net, best_edge_pts, lots, details) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)",
                    Date.valueOf(firstAt.toLocalDate()), first.detector(), first.key(), best.description(), Timestamp.valueOf(firstAt),
                    Timestamp.valueOf(lastAt), snapshots, best.netPerLot(), last.netPerLot(), best.edgePts(), best.lots(),
                    json.writeValueAsString(best.details()));
        } catch (Exception ex) {
            log.warn("mispricing event not saved: {}", ex.getMessage());
        }
    }

    private void saveDay(LocalDate d) {
        try {
            jdbc.update("INSERT INTO mispricing_days (day, snapshots, errors, last_error, updated_at) VALUES (?,?,?,?,?) "
                            + "ON CONFLICT (day) DO UPDATE SET snapshots = EXCLUDED.snapshots, errors = EXCLUDED.errors, "
                            + "last_error = EXCLUDED.last_error, updated_at = EXCLUDED.updated_at",
                    Date.valueOf(d), snapshotsToday, errorsToday, lastError, Timestamp.valueOf(LocalDateTime.now(MarketCalendar.IST)));
        } catch (Exception ex) {
            log.warn("mispricing day stats not saved: {}", ex.getMessage());
        }
    }
}
