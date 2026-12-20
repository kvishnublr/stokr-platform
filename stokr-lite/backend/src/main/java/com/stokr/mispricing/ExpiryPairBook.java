package com.stokr.mispricing;

import com.fasterxml.jackson.databind.JsonNode;
import com.stokr.core.data.KiteHistoricalClient;
import com.stokr.core.data.KiteQuoteClient;
import com.stokr.core.data.MarketDataStore;
import com.stokr.core.model.Bar;
import com.stokr.marketdata.MarketCalendar;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.sql.Date;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * PAPER ONLY: the expiry-day deep-ITM call + put pair ({@link PairMath}) on every NIFTY expiry (NSE, Tuesdays) and every
 * SENSEX expiry (BSE, Thursdays). Whether an index expires today comes from Kite's instrument list, so holiday shifts are
 * followed. Each minute 14:30-15:29 it reads live quotes with 5-level depth, records the minute (so a missed day shows),
 * and records the pairs the fixed rules would buy: one lot, filled by walking the real ask depth, floor net >= Rs 100,
 * each strike pair once a day, cash <= Rs 2 lakh a day per index. After the close each pair is settled at the index's
 * official close. Nothing here places, modifies or suggests an order.
 */
@Service
@Slf4j
public class ExpiryPairBook {

    /** An index whose weekly options are watched: where they trade and how its own quote/close is read. */
    record Spec(String name, String optionExchange, String indexInstrument, String indexToken, double minItmPoints, double minItmPct) {
        /** How far in the money each leg must be: fixed points (NIFTY 100, SENSEX 300) or 0.4% of the index (monthly-only indices). */
        double minItm(double spot) {
            return Math.max(minItmPoints, minItmPct * spot);
        }
    }

    /** NIFTY weekly (Tue), SENSEX weekly (Thu); BANKNIFTY, FINNIFTY and MIDCPNIFTY expire monthly (added 20 Dec 2026). */
    static final List<Spec> SPECS = List.of(
            new Spec("NIFTY", "NFO", "NSE:NIFTY 50", "256265", 100, 0),
            new Spec("SENSEX", "BFO", "BSE:SENSEX", "265", 300, 0),
            new Spec("BANKNIFTY", "NFO", "NSE:NIFTY BANK", "260105", 0, 0.004),
            new Spec("FINNIFTY", "NFO", "NSE:NIFTY FIN SERVICE", "257801", 0, 0.004),
            new Spec("MIDCPNIFTY", "NFO", "NSE:NIFTY MID SELECT", "288009", 0, 0.004));
    static final LocalTime FROM = LocalTime.of(14, 30), TO = LocalTime.of(15, 29);
    static final int EXPECTED_SCANS = 60;

    private final JdbcTemplate jdbc;
    private final ExpiryWatchers watchers;
    private final KiteQuoteClient quotes;
    private final KiteHistoricalClient history;
    private final Map<String, Double> lastSpot = new HashMap<>();
    private final Map<String, List<ExpiryWatchers.Opt>> optionsToday = new HashMap<>();
    private LocalDate optionsDay;
    private final Map<String, LocalDateTime> lastScanned = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<String, LocalDateTime> attemptMinute = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<String, Integer> attempts = new java.util.concurrent.ConcurrentHashMap<>();
    static final java.time.format.DateTimeFormatter KITE_TS = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread th = new Thread(r, "expiry-pairs");
        th.setDaemon(true);
        return th;
    });

    @Value("${stokr.research.expiry-pairs.enabled:true}")
    boolean enabled = true;
    @Value("${stokr.research.expiry-pairs.cash-per-day:200000}")
    double cashPerDay = 200000;
    @Value("${stokr.research.expiry-pairs.min-net:100}")
    double minNet = 100;

    public ExpiryPairBook(JdbcTemplate jdbc, ExpiryWatchers watchers, KiteQuoteClient quotes, KiteHistoricalClient history) {
        this.jdbc = jdbc;
        this.watchers = watchers;
        this.quotes = quotes;
        this.history = history;
    }

    /** Options of {@code s} expiring today (empty when it does not expire today). Cached per day; a failure is retried. */
    synchronized List<ExpiryWatchers.Opt> options(Spec s, LocalDate today) throws Exception {
        if (!today.equals(optionsDay)) {
            optionsToday.clear();
            lastSpot.clear();
            optionsDay = today;
        }
        List<ExpiryWatchers.Opt> o = optionsToday.get(s.name());
        if (o == null) {
            o = ExpiryWatchers.parse(watchers.instruments(s.optionExchange()), s.name(), s.optionExchange(), today);
            optionsToday.put(s.name(), o);
        }
        return o;
    }

    /**
     * Own timer thread, checked every 10 s: Spring's scheduler is a single shared thread and other jobs pause on it for
     * seconds, which could delay or drop a minute. Each index is scanned once per minute.
     */
    @PostConstruct
    void start() {
        timer.scheduleAtFixedRate(() -> {
            try {
                scanAll();
            } catch (Throwable e) {
                log.warn("expiry pairs timer: {}", e.getMessage());
            }
        }, 30, 10, TimeUnit.SECONDS);
    }

    @PreDestroy
    void stop() {
        timer.shutdownNow();
    }

    void scanAll() {
        if (!enabled) return;
        LocalDateTime now = LocalDateTime.now(MarketCalendar.IST).truncatedTo(ChronoUnit.MINUTES);
        LocalTime t = now.toLocalTime();
        if (t.isBefore(FROM) || t.isAfter(TO) || !MarketCalendar.isTradingDay(now.toLocalDate())) return;
        for (Spec s : SPECS) {
            if (now.equals(lastScanned.get(s.name()))) continue;
            if (!now.equals(attemptMinute.get(s.name()))) {
                attemptMinute.put(s.name(), now);
                attempts.put(s.name(), 0);
            }
            int a = attempts.merge(s.name(), 1, Integer::sum);
            try {
                List<ExpiryWatchers.Opt> opts = options(s, now.toLocalDate());
                if (!opts.isEmpty()) {
                    scan(s, now, opts, true);
                    Thread.sleep(400);   // several indices can expire the same day (last Tuesday): space the quote requests
                }
                lastScanned.put(s.name(), now);
            } catch (Exception e) {
                log.warn("expiry pairs {} attempt {}: {}", s.name(), a, e.getMessage());
                // retried on the next 10-second tick; recorded as a failed minute only after the last try of the minute
                if (a >= 4 || LocalDateTime.now(MarketCalendar.IST).getSecond() >= 45) {
                    scanRow(now, s.name(), null, 0, 0, null, null, 0, 0, String.valueOf(e.getMessage()));
                    lastScanned.put(s.name(), now);
                }
            }
        }
    }

    /**
     * One minute for one index: quote, record the minute, record any pairs the rules buy. With {@code write} false (the
     * admin dry run) nothing is stored and the pairs it would buy are returned instead.
     */
    Map<String, Object> scan(Spec s, LocalDateTime now, List<ExpiryWatchers.Opt> opts, boolean write) throws Exception {
        LocalDate today = now.toLocalDate();
        Double prev = lastSpot.get(s.name());
        if (prev == null) {
            JsonNode iq = quote(List.of(s.indexInstrument())).get(s.indexInstrument());
            if (iq == null || iq.path("last_price").asDouble() <= 0) throw new IllegalStateException("no index quote");
            prev = iq.path("last_price").asDouble();
            Thread.sleep(1100);   // Kite allows about one quote request a second
        }
        List<String> inst = new ArrayList<>();
        inst.add(s.indexInstrument());
        Map<String, ExpiryWatchers.Opt> bySym = new HashMap<>();
        for (ExpiryWatchers.Opt o : opts) {
            boolean call = "CE".equals(o.type());
            double itm = call ? prev - o.strike() : o.strike() - prev;
            if (itm >= s.minItm(prev) * 0.5 && itm <= prev * 0.035) {
                String k = s.optionExchange() + ":" + o.symbol();
                inst.add(k);
                bySym.put(k, o);
            }
        }
        Map<String, JsonNode> q = quote(inst);
        JsonNode iq = q.get(s.indexInstrument());
        double spot = iq == null ? 0 : iq.path("last_price").asDouble();
        if (spot <= 0) throw new IllegalStateException("no index quote");
        String its = iq.path("timestamp").asText("");
        LocalDateTime quoteAt = quoteTime(its);
        if (write) {
            // a frozen feed must not produce pairs: the index quote must be from the last 3 minutes
            if (quoteAt == null || quoteAt.isBefore(now.minusMinutes(3))) throw new IllegalStateException("stale index quote (" + its + ")");
            lastSpot.put(s.name(), spot);
        }
        List<PairMath.Leg> calls = new ArrayList<>(), puts = new ArrayList<>();
        int lot = opts.get(0).lot();
        q.forEach((k, v) -> {
            ExpiryWatchers.Opt o = bySym.get(k);
            PairMath.Leg l = o == null ? null : leg(o, v);
            if (l != null) (("CE".equals(o.type())) ? calls : puts).add(l);
        });
        Set<String> seen = new HashSet<>();
        double[] used = {0};
        jdbc.query("SELECT call_strike, put_strike, cash FROM expiry_pair_trades WHERE day = ? AND underlying = ?", rs -> {
            seen.add(rs.getInt("call_strike") + "/" + rs.getInt("put_strike"));
            used[0] += rs.getDouble("cash");
        }, Date.valueOf(today), s.name());
        OptionCosts k = OptionCosts.defaults();
        // the best raw edge this minute (info): gap minus both best asks, over pairs passing the ITM rule
        double best = Double.NEGATIVE_INFINITY;
        String bestPair = null;
        int qualifying = 0;
        for (PairMath.Leg c : calls) {
            if (c.strike() > spot - s.minItm(spot)) continue;
            for (PairMath.Leg p : puts) {
                if (p.strike() < spot + s.minItm(spot)) continue;
                double e = (p.strike() - c.strike()) - c.asks().get(0).price() - p.asks().get(0).price();
                if (e > best) {
                    best = e;
                    bestPair = c.strike() + "/" + p.strike();
                }
                double pc = PairMath.fill(c.asks(), lot), pp = PairMath.fill(p.asks(), lot);
                if (!Double.isNaN(pc) && !Double.isNaN(pp) && PairMath.floorNet(k, c.strike(), p.strike(), pc, pp, lot) >= minNet) qualifying++;
            }
        }
        List<PairMath.Pair> take = PairMath.select(spot, calls, puts, lot, s.minItm(spot), minNet, k, seen, cashPerDay - used[0]);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("spot", spot);
        out.put("indexQuoteTime", its);
        out.put("indexQuoteTimeParsed", String.valueOf(quoteAt));
        out.put("optionsQuoted", bySym.size());
        out.put("quotesReturned", q.size() - (iq == null ? 0 : 1));
        out.put("calls", calls.size());
        out.put("puts", puts.size());
        out.put("bestEdgePoints", Double.isInfinite(best) ? null : best);
        out.put("bestPair", bestPair);
        out.put("qualifying", qualifying);
        out.put("taken", take.size());
        if (!write) {
            List<String> would = new ArrayList<>();
            for (PairMath.Pair x : take)
                would.add(String.format("C%d @%.2f + P%d @%.2f gap %d edge %.2f pts floor net Rs %.0f cash Rs %.0f", x.call().strike(), x.callPrice(),
                        x.put().strike(), x.putPrice(), x.gap(), x.edgePoints(), x.expectedNet(), x.cash()));
            out.put("wouldBuy", would);
            return out;
        }
        for (PairMath.Pair x : take) {
            jdbc.update("""
                    INSERT INTO expiry_pair_trades (day, underlying, entered_at, call_symbol, put_symbol, call_strike, put_strike, lot, spot,
                        call_price, put_price, call_ask_qty, put_ask_qty, entry_costs, cash, expected_net)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?) ON CONFLICT DO NOTHING""",
                    Date.valueOf(today), s.name(), Timestamp.valueOf(now), x.call().symbol(), x.put().symbol(), x.call().strike(),
                    x.put().strike(), lot, spot, x.callPrice(), x.putPrice(), x.call().asks().stream().mapToLong(PairMath.Level::qty).sum(),
                    x.put().asks().stream().mapToLong(PairMath.Level::qty).sum(), x.entryCosts(), x.cash(), x.expectedNet());
        }
        scanRow(now, s.name(), spot, calls.size(), puts.size(), Double.isInfinite(best) ? null : best, bestPair, qualifying, take.size(), null);
        if (!take.isEmpty()) log.info("expiry pairs {}: {} paper pair(s) at {}", s.name(), take.size(), now.toLocalTime());
        return out;
    }

    /** Kite's quote timestamp ("2026-12-22 14:31:02", or ISO with a T); null when missing or unreadable. */
    static LocalDateTime quoteTime(String ts) {
        try {
            return ts == null || ts.length() < 19 ? null : LocalDateTime.parse(ts.substring(0, 19).replace('T', ' '), KITE_TS);
        } catch (Exception e) {
            return null;
        }
    }

    /** A leg from one Kite full quote: its sell-side depth (best first); null without an ask or without a bid. */
    static PairMath.Leg leg(ExpiryWatchers.Opt o, JsonNode quote) {
        List<PairMath.Level> asks = new ArrayList<>();
        for (JsonNode l : quote.path("depth").path("sell")) {
            double p = l.path("price").asDouble();
            long n = l.path("quantity").asLong();
            if (p > 0 && n > 0) asks.add(new PairMath.Level(p, n));
        }
        JsonNode buy = quote.path("depth").path("buy");
        boolean hasBid = buy.isArray() && buy.size() > 0 && buy.get(0).path("price").asDouble() > 0;
        return asks.isEmpty() || !hasBid ? null : new PairMath.Leg(o.symbol(), o.strike(), o.type(), asks);
    }

    /**
     * Admin dry run, read-only: the whole live path for the index's NEXT expiry (instrument list, quotes, depth, pair
     * rules) without storing anything, plus a settlement-close fetch for the last trading day.
     */
    public Map<String, Object> dryRun(String index) {
        Map<String, Object> out = new LinkedHashMap<>();
        Spec s = SPECS.stream().filter(x -> x.name().equalsIgnoreCase(index)).findFirst().orElse(null);
        if (s == null) return Map.of("error", "unknown index " + index);
        LocalDate today = LocalDate.now(MarketCalendar.IST);
        try {
            String csv = watchers.instruments(s.optionExchange());
            List<ExpiryWatchers.Opt> opts = List.of();
            LocalDate exp = null;
            for (int i = 0; i < 15 && opts.isEmpty(); i++) {
                exp = today.plusDays(i);
                opts = ExpiryWatchers.parse(csv, s.name(), s.optionExchange(), exp);
            }
            if (opts.isEmpty()) return Map.of("error", "no expiry in the next 15 days in Kite's list");
            out.put("expiry", exp + " " + exp.getDayOfWeek());
            out.put("optionsListed", opts.size());
            out.put("lot", opts.get(0).lot());
            out.putAll(scan(s, LocalDateTime.now(MarketCalendar.IST).truncatedTo(ChronoUnit.MINUTES), opts, false));
        } catch (Exception e) {
            out.put("error", String.valueOf(e.getMessage()));
        }
        LocalDate last = today.minusDays(1);
        while (!MarketCalendar.isTradingDay(last)) last = last.minusDays(1);
        out.put("settlementCloseCheck", last + " official close " + officialClose(s, last));
        return out;
    }

    /** Kite full quotes; one retry after 1.5 s (other recorders share the one-request-a-second limit). */
    private Map<String, JsonNode> quote(List<String> inst) throws InterruptedException {
        try {
            return quotes.full(inst);
        } catch (RuntimeException e) {
            Thread.sleep(1500);
            return quotes.full(inst);
        }
    }

    private void scanRow(LocalDateTime ts, String u, Double spot, int calls, int puts, Double best, String bestPair, int qualifying,
                         int taken, String error) {
        try {
            jdbc.update("""
                    INSERT INTO expiry_pair_scans (ts, underlying, spot, calls, puts, best_edge, best_pair, qualifying, taken, error)
                    VALUES (?,?,?,?,?,?,?,?,?,?) ON CONFLICT DO NOTHING""",
                    Timestamp.valueOf(ts), u, spot, calls, puts, best, bestPair, qualifying, taken,
                    error == null ? null : error.substring(0, Math.min(400, error.length())));
        } catch (Exception e) {
            log.warn("expiry pairs scan row: {}", e.getMessage());
        }
    }

    /** From 16:30 (the official close is final by then): settle open pairs and write the day's health row (retried until done). */
    @Scheduled(cron = "0 */10 16-20 * * MON-FRI", zone = "Asia/Kolkata")
    public void settleScheduled() {
        if (!enabled) return;
        LocalDateTime now = LocalDateTime.now(MarketCalendar.IST);
        if (now.toLocalTime().isBefore(LocalTime.of(16, 30))) return;
        settle(now.toLocalDate());
    }

    public synchronized Map<String, Object> settle(LocalDate upTo) {
        Map<String, Object> out = new LinkedHashMap<>();
        OptionCosts k = OptionCosts.defaults();
        for (Spec s : SPECS) {
            List<Map<String, Object>> open = jdbc.queryForList("SELECT * FROM expiry_pair_trades WHERE underlying = ? AND status = 'OPEN' AND day <= ? ORDER BY day",
                    s.name(), Date.valueOf(upTo));
            Map<LocalDate, Double> closes = new HashMap<>();
            int settled = 0;
            for (Map<String, Object> r : open) {
                LocalDate d = ((Date) r.get("day")).toLocalDate();
                Double c = closes.computeIfAbsent(d, x -> officialClose(s, x));
                if (c == null) continue;
                int k1 = ((Number) r.get("call_strike")).intValue(), k2 = ((Number) r.get("put_strike")).intValue(), lot = ((Number) r.get("lot")).intValue();
                double net = PairMath.settledNet(k, c, k1, k2, ((Number) r.get("call_price")).doubleValue(), ((Number) r.get("put_price")).doubleValue(), lot);
                jdbc.update("UPDATE expiry_pair_trades SET settle_price = ?, net = ?, status = 'SETTLED', settled_at = now() WHERE id = ?",
                        c, Math.round(net * 100) / 100.0, r.get("id"));
                settled++;
            }
            out.put(s.name() + "Settled", settled);
            out.put(s.name() + "StillOpen", open.size() - settled);
            health(s, upTo);
        }
        return out;
    }

    /** The index's official close for the day (Kite daily candle), or null when not available yet. */
    Double officialClose(Spec s, LocalDate d) {
        try {
            if (!history.ready()) return null;
            List<Bar> b = history.fetchToken(s.indexToken(), MarketDataStore.DAY, d, d);
            return b.isEmpty() || b.get(b.size() - 1).close() <= 0 ? null : b.get(b.size() - 1).close();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (Exception e) {
            log.debug("expiry pairs close {} {}: {}", s.name(), d, e.getMessage());
            return null;
        }
    }

    /** One research_health row per expiry day per index: minutes scanned vs expected (a missed day becomes visible). */
    private void health(Spec s, LocalDate d) {
        try {
            if (options(s, d).isEmpty()) return;
            Map<String, Object> m = jdbc.queryForMap("""
                    SELECT count(*) FILTER (WHERE error IS NULL) AS ok, count(*) FILTER (WHERE error IS NOT NULL) AS bad, max(error) AS err
                    FROM expiry_pair_scans WHERE underlying = ? AND ts >= ? AND ts < ?""",
                    s.name(), Timestamp.valueOf(d.atStartOfDay()), Timestamp.valueOf(d.plusDays(1).atStartOfDay()));
            int ok = ((Number) m.get("ok")).intValue(), bad = ((Number) m.get("bad")).intValue();
            boolean good = ok >= EXPECTED_SCANS * 0.9;
            jdbc.update("INSERT INTO research_health (ts, recorder, ok, ms, items, missing, error) VALUES (?,?,?,?,?,?,?) ON CONFLICT DO NOTHING",
                    Timestamp.valueOf(d.atTime(15, 30)), "pairs-" + s.name(), good, 0, ok, Math.max(0, EXPECTED_SCANS - ok),
                    good ? null : "scanned " + ok + "/" + EXPECTED_SCANS + " minutes, " + bad + " errors" + (m.get("err") == null ? "" : ": " + m.get("err")));
        } catch (Exception e) {
            log.warn("expiry pairs health {}: {}", s.name(), e.getMessage());
        }
    }

    /** Per index: expiry days, pairs, net, and the verdict by the fixed rules (>= 15 expiry days). */
    public Map<String, Object> report() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("rules", "Paper only. Expiry day 14:30-15:29; call >= minItm below and put >= minItm above the index; 1 lot at the real ask depth; "
                + "floor net >= Rs " + (int) minNet + "; each strike pair once a day; cash <= Rs " + (int) cashPerDay + " a day per index; "
                + "settled at the official close. Verdict at >= 15 expiry days: total > 0, >= 2/3 of days positive, worst pair >= -500, pairs on >= 50% of days.");
        for (Spec s : SPECS) {
            Map<String, Object> m = new LinkedHashMap<>();
            List<Map<String, Object>> days = jdbc.queryForList("""
                    SELECT d, minutes, errors, best_edge, qualifying_minutes,
                           (SELECT count(*) FROM expiry_pair_trades t WHERE t.underlying = ? AND t.day = x.d) AS pairs,
                           (SELECT sum(net) FROM expiry_pair_trades t WHERE t.underlying = ? AND t.day = x.d) AS net,
                           (SELECT min(net) FROM expiry_pair_trades t WHERE t.underlying = ? AND t.day = x.d) AS worst,
                           (SELECT count(*) FROM expiry_pair_trades t WHERE t.underlying = ? AND t.day = x.d AND status = 'OPEN') AS open
                    FROM (SELECT CAST(ts AS DATE) AS d, count(*) FILTER (WHERE error IS NULL) AS minutes, count(*) FILTER (WHERE error IS NOT NULL) AS errors,
                                 max(best_edge) AS best_edge, count(*) FILTER (WHERE qualifying > 0) AS qualifying_minutes
                          FROM expiry_pair_scans WHERE underlying = ? GROUP BY 1) x ORDER BY d""",
                    s.name(), s.name(), s.name(), s.name(), s.name());
            m.put("days", days);
            int n = 0, pos = 0, withPairs = 0, pairs = 0;
            double total = 0, worst = 0;
            for (Map<String, Object> d : days) {
                if (((Number) d.get("minutes")).intValue() == 0) continue;
                n++;
                int p = ((Number) d.get("pairs")).intValue();
                pairs += p;
                if (p > 0) withPairs++;
                double net = d.get("net") == null ? 0 : ((Number) d.get("net")).doubleValue();
                total += net;
                if (net > 0) pos++;
                if (d.get("worst") != null) worst = Math.min(worst, ((Number) d.get("worst")).doubleValue());
            }
            m.put("expiryDays", n);
            m.put("pairs", pairs);
            m.put("totalNet", Math.round(total));
            m.put("worstPair", Math.round(worst));
            int traded = Math.max(1, withPairs);
            String verdict = n < 15 ? "COLLECTING (" + n + "/15 expiry days)"
                    : total > 0 && pos >= Math.ceil(traded * 2.0 / 3) && worst >= -500 && withPairs >= n * 0.5 ? "PASS (paper; real money needs your approval)" : "FAIL";
            m.put("verdict", verdict);
            out.put(s.name(), m);
        }
        return out;
    }

    /** Admin check: which watched index expires next (from Kite's lists), today's lot sizes. Read-only. */
    public Map<String, Object> status() {
        Map<String, Object> out = new LinkedHashMap<>();
        LocalDate today = LocalDate.now(MarketCalendar.IST);
        for (Spec s : SPECS) {
            Map<String, Object> m = new LinkedHashMap<>();
            try {
                String csv = watchers.instruments(s.optionExchange());
                for (int i = 0; i < 15; i++) {
                    List<ExpiryWatchers.Opt> o = ExpiryWatchers.parse(csv, s.name(), s.optionExchange(), today.plusDays(i));
                    if (!o.isEmpty()) {
                        m.put("nextExpiry", today.plusDays(i) + " " + today.plusDays(i).getDayOfWeek());
                        m.put("options", o.size());
                        m.put("lot", o.get(0).lot());
                        break;
                    }
                }
            } catch (Exception e) {
                m.put("error", e.getMessage());
            }
            out.put(s.name(), m);
        }
        out.put("enabled", enabled);
        return out;
    }
}
