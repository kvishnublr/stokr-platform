package com.stokr.mispricing;

import com.stokr.core.data.BhavcopyLoader;
import com.stokr.core.data.MarketDataStore;
import com.stokr.marketdata.MarketCalendar;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.sql.Date;
import java.sql.Timestamp;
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
 * The balanced expiry-day settlement book, traded on paper as real positions. Each settlement-window signal the monitor
 * paper-fills between {@code from} and {@code to} on an expiry day is offered here; the first sighting of each option
 * decides. Only buys; lots are cut to the capital still free and so the book's gain or loss per point of settlement stays
 * within {@code maxPerPoint} rupees (judged from the settlement projected at entry). New entries stop for the day once
 * the open book is down {@code lossLimit} at the bid. Taken options are held to the 15:30 settlement: valued at the
 * minute-close average as soon as it exists and re-valued at NSE's official settlement once the bhavcopy is in.
 * Paper only: nothing here places an order.
 */
@Service
@Slf4j
public class ExpiryBook {

    public record Rules(LocalTime from, LocalTime to, double capital, double maxPerPoint, double lossLimit) {
    }

    /** One paper fill of a settlement-window signal. */
    public record Candidate(Long tradeId, LocalDateTime at, String symbol, boolean buy, int strike, String type, double price,
                            int lotsAvailable, int lot, Double projected) {
        ExpiryStudy.Item item(double settlementGuess) {
            return new ExpiryStudy.Item(at.toLocalDate(), at, (buy ? "Buy " : "Sell ") + strike + " " + type, buy, strike, type,
                    price, lotsAvailable, settlementGuess);
        }
    }

    /** The day's book so far. */
    public static final class DayState {
        double used;
        double exposure;
        boolean stopped;
        final Set<String> seen = new HashSet<>();
        /** Options skipped by a screen, and when: looked at again once {@code relookSeconds} have passed. */
        final Map<String, LocalDateTime> skippedAt = new HashMap<>();

        /** Already bought (or a sell signal), or skipped less than {@code relookSec} ago (0 = never looked at again). */
        boolean waiting(Candidate c, int relookSec) {
            String key = key(c);
            if (seen.contains(key)) return true;
            LocalDateTime last = skippedAt.get(key);
            return last != null && (relookSec <= 0 || c.at().isBefore(last.plusSeconds(relookSec)));
        }
    }

    /** What to do with a candidate; null = not recorded (outside the window, or the option was already decided today). */
    public record Decision(String status, int lots, double perLot, double exposurePerLot, String note) {
    }

    static String key(Candidate c) {
        return (c.buy() ? "B " : "S ") + c.strike() + c.type();
    }

    /** The balanced rule, as in {@link ExpiryStudy#replayBalanced}, for one live candidate. Updates {@code st}. */
    static Decision decide(Rules r, DayState st, Candidate c, OptionCosts k) {
        LocalTime t = c.at().toLocalTime();
        if (t.isBefore(r.from()) || !t.isBefore(r.to())) return null;
        if (!st.seen.add(key(c))) return null;
        if (!c.buy()) return new Decision("SKIPPED", 0, 0, 0, "sell signal (book buys only)");
        if (st.stopped) return new Decision("SKIPPED", 0, 0, 0, "loss limit reached: no new entries today");
        double perLot = c.price() * c.lot() + k.option(true, c.price(), c.lot());
        int byCapital = (int) Math.min(c.lotsAvailable(), Math.floor((r.capital() - st.used) / perLot));
        if (byCapital < 1) return new Decision("SKIPPED", 0, perLot, 0, "no capital left");
        double projected = c.projected() != null ? c.projected() : c.strike();
        double e = ExpiryStudy.exposurePerLot(c.item(projected), projected, c.lot());
        int lots = byCapital;
        while (lots > 0 && Math.abs(st.exposure + lots * e) > Math.max(r.maxPerPoint(), Math.abs(st.exposure)) + 1e-9) lots--;
        if (lots < 1) return new Decision("SKIPPED", 0, perLot, e, "book already leans this way");
        st.used += lots * perLot;
        st.exposure += lots * e;
        String note = lots < byCapital ? "cut to balance" : lots < c.lotsAvailable() ? "cut to capital" : "taken";
        return new Decision("OPEN", lots, perLot, e, note);
    }

    private final JdbcTemplate jdbc;
    private final MarketDataStore bars;
    private final BhavcopyLoader bhavcopy;
    private final ObjectProvider<MispricingMonitor> monitor;
    private final Map<String, DayState> days = new HashMap<>();
    /** Quotes and live settlement state for underlyings the NIFTY monitor does not stream (e.g. SENSEX from its watcher). */
    private final Map<String, java.util.function.Function<String, PositionBook.Quote>> quoteSources = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<String, java.util.function.Supplier<Map<String, Object>>> liveSources = new java.util.concurrent.ConcurrentHashMap<>();

    public void register(String underlying, java.util.function.Function<String, PositionBook.Quote> quotes, java.util.function.Supplier<Map<String, Object>> live) {
        quoteSources.put(underlying, quotes);
        liveSources.put(underlying, live);
    }

    private PositionBook.Quote quote(String u, String symbol) {
        MispricingMonitor m = monitor.getIfAvailable();
        PositionBook.Quote q = "NIFTY".equals(u) && m != null ? m.liveQuote(symbol) : null;
        if (q == null && quoteSources.containsKey(u)) q = quoteSources.get(u).apply(symbol);
        return q;
    }
    private LocalDateTime lastBhavRequest;

    /** Off since 15 Dec 2026: the edge after the realism filters was a few hundred rupees a day against ~9k at risk per trade. */
    @Value("${stokr.mispricing.expiry-book.enabled:false}")
    boolean enabled = false;
    /** Indices whose book trades on paper even while the global switch is off (24 Dec 2026: SENSEX back on, strict rules). */
    @Value("${stokr.mispricing.expiry-book.on-for:SENSEX}")
    String onFor = "SENSEX";

    /** Whether the book for {@code u} trades (on paper); otherwise it only records what it would have done. */
    boolean on(String u) {
        if (enabled) return true;
        if (u == null || onFor == null) return false;
        for (String x : onFor.split(",")) if (x.trim().equalsIgnoreCase(u)) return true;
        return false;
    }
    @Value("${stokr.mispricing.expiry-book.capital:200000}")
    double capital = 200000;
    @Value("${stokr.mispricing.expiry-book.from:15:10}")
    String from = "15:10";
    @Value("${stokr.mispricing.expiry-book.to:15:20}")
    String to = "15:20";
    /** Most the book may gain or lose per point of settlement (scaled to the 2-lakh book). */
    @Value("${stokr.mispricing.expiry-book.max-per-point:260}")
    double maxPerPoint = 260;
    @Value("${stokr.mispricing.expiry-book.max-per-position:75000}")
    double maxPerPosition = 75000;
    /** No buy may let the book lose more than this at any settlement within ±{@code worstCaseRange} points. */
    @Value("${stokr.mispricing.expiry-book.worst-case-limit:2000}")
    double worstCaseLimit = 2000;
    @Value("${stokr.mispricing.expiry-book.worst-case-range:200}")
    double worstCaseRange = 200;
    /** When true the rupee cap applies over ±3 sd of the remaining settlement average (the realistic range) instead of the fixed ±worstCaseRange. */
    @Value("${stokr.mispricing.expiry-book.plausible-range:false}")
    boolean plausibleRange = false;   // strict (the user's option A): the fixed ±worstCaseRange
    /** Options must be in the money at the projected settlement by at least this share of the index (0.1% ~ 26 NIFTY points). */
    /**
     * A skipped option is looked at again after this many seconds. Was "first sighting only": an option skipped at 15:10:00
     * (say for a wide spread) was never reconsidered, so most were judged only when the settlement was least certain.
     */
    @Value("${stokr.mispricing.expiry-book.relook-seconds:60}")
    int relookSeconds = 60;

    @Value("${stokr.mispricing.expiry-book.min-itm-pct:0.001}")
    double minItmPct = 0.001;
    /** The book may not lose more than this share of the capital it uses at any settlement within 3 standard deviations. */
    @Value("${stokr.mispricing.expiry-book.worst-pct:0.10}")
    double worstPct = 0.10;
    @Value("${stokr.mispricing.expiry-book.loss-limit:5000}")
    double lossLimit = 5000;

    public ExpiryBook(JdbcTemplate jdbc, MarketDataStore bars, BhavcopyLoader bhavcopy, ObjectProvider<MispricingMonitor> monitor) {
        this.jdbc = jdbc;
        this.bars = bars;
        this.bhavcopy = bhavcopy;
        this.monitor = monitor;
    }

    Rules rules() {
        return new Rules(LocalTime.parse(from), LocalTime.parse(to), capital, maxPerPoint, lossLimit);
    }

    /** Rebuilds the day's state from the stored decisions (after a restart). */
    private DayState state(String u, LocalDate d) {
        return days.computeIfAbsent(u + "|" + d, x -> {
            DayState st = new DayState();
            jdbc.query("SELECT strike, option_type, side, status, capital, exposure_per_point, note, entered_at FROM expiry_positions WHERE day = ? AND underlying = ?", rs -> {
                String key = ("BUY".equals(rs.getString("side")) ? "B " : "S ") + rs.getInt("strike") + rs.getString("option_type");
                if ("SKIPPED".equals(rs.getString("status")) && "BUY".equals(rs.getString("side")) && rs.getTimestamp("entered_at") != null)
                    st.skippedAt.merge(key, rs.getTimestamp("entered_at").toLocalDateTime(), (a, b) -> a.isAfter(b) ? a : b);
                else st.seen.add(key);
                if (!"SKIPPED".equals(rs.getString("status"))) {
                    st.used += rs.getDouble("capital");
                    st.exposure += rs.getDouble("exposure_per_point");
                }
                if (rs.getString("note") != null && rs.getString("note").startsWith("loss limit")) st.stopped = true;
            }, Date.valueOf(d), u);
            return st;
        });
    }

    /**
     * Edge needed as a share of the option's price. Was 2%: the filter audit (8 Dec NIFTY, 10 Dec SENSEX) found it blocked
     * 18 options of which 12 won (+2.5k per lot in total), mostly expensive deep in-the-money ones where 2% of the price is
     * several points; the 3x-spread rule, which did block losers, stays.
     */
    @Value("${stokr.mispricing.expiry-book.min-edge-pct:0.02}")
    double minEdgePct = 0.02;         // strict (the user's option A), back from 1% on 24 Dec 2026

    /** The realistic screen (version F): spread and quote-age filters, edge 3x the spread and {@code minEdgePct} of the price, half the depth. */
    ExpiryRealism.Strict strict() {
        return strict(null);
    }

    ExpiryRealism.Strict strict(Double edgePct) {
        ExpiryRealism.Strict d = ExpiryRealism.Strict.defaults();
        return new ExpiryRealism.Strict(capital, maxPerPosition, 100_000, d.maxSpreadPct(), d.minSpreadAbs(), d.maxQuoteAgeMs(),
                d.minEdgeToSpread(), edgePct != null ? edgePct : minEdgePct, d.depthShare(), d.tick(), minItmPct, true, worstPct);
    }

    /** Called by the monitor for every filled settlement-window paper trade, with the book it was bought from. */
    public synchronized void offer(Candidate c, ExpiryRealism.Market market, OptionCosts k) {
        if (!on("NIFTY")) return;
        try {
            process("NIFTY", c, market, k, "", true);
        } catch (Exception e) {
            log.warn("expiry book: offer failed: {}", e.getMessage());
        }
    }

    /** As {@link #offer} for another index's book (same rules, its own capital). */
    public synchronized void offerFor(String underlying, Candidate c, ExpiryRealism.Market market, OptionCosts k) {
        // switched off: still record what it would have done (as SKIPPED rows, nothing bought) so later expiries can be rerun on real quotes
        try {
            process(underlying, c, market, k, "", true);
        } catch (Exception e) {
            log.warn("expiry book {}: offer failed: {}", underlying, e.getMessage());
        }
    }

    /** One candidate through the window, first-sighting, buy-only, loss-stop, realistic screen and balance rules; stored. */
    private void process(String u, Candidate c, ExpiryRealism.Market market, OptionCosts k, String notePrefix, boolean live) {
        LocalDate d = c.at().toLocalDate();
        DayState st = state(u, d);
        Rules r = rules();
        // other indices trade at other levels: the lean cap and the guard's range follow the index (NIFTY ~26,000 = 1)
        double scale = "NIFTY".equals(u) || c.projected() == null || c.projected() <= 0 ? 1 : 26_000.0 / c.projected();
        if (scale != 1) r = new Rules(r.from(), r.to(), r.capital(), r.maxPerPoint() * scale, r.lossLimit());
        LocalTime t = c.at().toLocalTime();
        if (t.isBefore(r.from()) || !t.isBefore(r.to()) || st.waiting(c, relookSeconds)) return;
        if (live && !st.stopped && lossLimit > 0 && openMtm(u, d, k) <= -lossLimit) {
            st.stopped = true;
            log.warn("expiry book: open positions down {} at the bid, no new entries today", lossLimit);
        }
        String why = null;
        Candidate use = c;
        if (!c.buy()) why = "sell signal (book buys only)";
        else if (st.stopped) why = "loss limit reached: no new entries today";
        else {
            double proj = c.projected() != null ? c.projected() : c.strike();
            ExpiryRealism.Screen scr = ExpiryRealism.screen(strict(), c.strike(), c.type(), proj, market, c.lot(), k);
            if (scr.reason() != null) why = scr.reason();
            else {
                use = new Candidate(c.tradeId(), c.at(), c.symbol(), true, c.strike(), c.type(), scr.fill(),
                        Math.min(c.lotsAvailable(), scr.maxLots()), c.lot(), c.projected());
                // worst case: the whole book with this buy must not lose more than worstCaseLimit at any settlement within ±worstCaseRange
                double range = guardRange(market.sd(), scale);
                int fit = guardLots(heldOf(u, d), use, proj, k, worstCaseLimit, range, worstPct, market.sd());
                if (fit < 1) why = String.format("would let the book lose more than %s within ±%.0f pts, or %.0f%% of its capital within ±3 sd",
                        Math.round(worstCaseLimit), range, worstPct * 100);
                else if (fit < use.lotsAvailable()) use = new Candidate(use.tradeId(), use.at(), use.symbol(), true, use.strike(), use.type(), use.price(),
                        fit, use.lot(), use.projected());
            }
        }
        Decision dec;
        if (why != null) {
            if (c.buy()) st.skippedAt.put(key(c), c.at());
            else st.seen.add(key(c));
            dec = new Decision("SKIPPED", 0, 0, 0, why);
        } else {
            dec = decide(r, st, use, k);
            if (dec == null) return;
        }
        if (!on(u) && live) {
            String would = dec.lots() > 0 ? "would buy " + dec.lots() + " lots: " + dec.note() : dec.note();
            dec = new Decision("SKIPPED", 0, 0, 0, String.format("book off · ask %.2f, spread %.2f · ", market.ask(), market.spread()) + would);
        }
        int units = dec.lots() * c.lot();
        String note = notePrefix + dec.note() + (dec.lots() > 0
                ? String.format(" · paid %.2f (ask %.2f, spread %.2f)", use.price(), market.ask(), market.spread()) : "");
        jdbc.update("""
                INSERT INTO expiry_positions (day, trade_id, entered_at, symbol, strike, option_type, side, lots, lot, entry_price,
                    entry_charges, capital, projected_at_entry, exposure_per_point, status, note, underlying)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""",
                Date.valueOf(d), c.tradeId(), Timestamp.valueOf(c.at()), c.symbol(), c.strike(), c.type(), c.buy() ? "BUY" : "SELL",
                dec.lots(), c.lot(), use.price(), units > 0 ? k.option(true, use.price(), units) : 0, dec.lots() * dec.perLot(),
                c.projected(), dec.lots() * dec.exposurePerLot(), dec.status(), note.length() > 200 ? note.substring(0, 200) : note, u);
        if (dec.lots() > 0 && live) log.info("expiry book " + u + ": bought {} lots {} at {} ({})", dec.lots(), c.symbol(), use.price(), dec.note());
    }

    /** The day's bought options so far: strike, isCall, price paid, lots, lot. */
    private List<double[]> heldOf(String u, LocalDate d) {
        List<double[]> held = new ArrayList<>();
        for (Map<String, Object> x : jdbc.queryForList(
                "SELECT strike, option_type, entry_price, lots, lot FROM expiry_positions WHERE day = ? AND underlying = ? AND status <> 'SKIPPED' AND lots > 0", Date.valueOf(d), u))
            held.add(new double[]{((Number) x.get("strike")).doubleValue(), "CE".equals(x.get("option_type")) ? 1 : 0,
                    ((Number) x.get("entry_price")).doubleValue(), ((Number) x.get("lots")).doubleValue(), ((Number) x.get("lot")).doubleValue()});
        return held;
    }

    /** Most lots of {@code c} (up to what it offers) that keep the book's worst settlement result within the limit; 0 if none. */
    /** Range the rupee cap is checked over: ±3 sd of the remaining average when enabled and known, else the fixed range. */
    double guardRange(double sd, double scale) {
        return plausibleRange && !Double.isNaN(sd) ? Math.max(5, 3 * sd) : worstCaseRange / scale;
    }

    static int guardLots(List<double[]> held, Candidate c, double centre, OptionCosts k, double limit, double range) {
        return guardLots(held, c, centre, k, limit, range, 0, Double.NaN);
    }

    /**
     * Most lots of {@code c} so that (1) no settlement within ±{@code range} loses more than {@code limit}, and (2) when
     * {@code pct} > 0, no settlement within ±3 {@code sd} loses more than {@code pct} of the capital the book uses.
     */
    static int guardLots(List<double[]> held, Candidate c, double centre, OptionCosts k, double limit, double range, double pct, double sd) {
        double heldCapital = 0;
        for (double[] h : held) heldCapital += h[2] * h[3] * h[4];
        double near = Double.isNaN(sd) || sd <= 0 ? 0 : Math.max(5, 3 * sd);
        for (int n = c.lotsAvailable(); n >= 1; n--) {
            List<double[]> with = new ArrayList<>(held);
            with.add(new double[]{c.strike(), "CE".equals(c.type()) ? 1 : 0, c.price(), n, c.lot()});
            double worst = Double.MAX_VALUE, worstNear = Double.MAX_VALUE;
            for (double s = Math.floor((centre - range) / 5) * 5; s <= centre + range; s += 5) {
                double v = bookAt(with, s, k);
                worst = Math.min(worst, v);
                if (Math.abs(s - centre) <= near) worstNear = Math.min(worstNear, v);
            }
            if (near > 0) worstNear = Math.min(worstNear, Math.min(bookAt(with, centre - near, k), bookAt(with, centre + near, k)));
            double capitalAfter = heldCapital + c.price() * n * c.lot();
            boolean relOk = pct <= 0 || near <= 0 || worstNear >= -pct * capitalAfter;
            if (worst >= -limit && relOk) return n;
        }
        return 0;
    }

    /** Open positions of the day marked at the live bid, after entry charges and the charges of selling now. */
    private double openMtm(String u, LocalDate d, OptionCosts k) {
        double mtm = 0;
        for (Map<String, Object> r : jdbc.queryForList("SELECT symbol, lots, lot, entry_price, entry_charges FROM expiry_positions WHERE day = ? AND underlying = ? AND status = 'OPEN'", Date.valueOf(d), u)) {
            PositionBook.Quote q = quote(u, (String) r.get("symbol"));
            if (q == null || q.bid() <= 0) continue;
            int units = ((Number) r.get("lots")).intValue() * ((Number) r.get("lot")).intValue();
            double entry = ((Number) r.get("entry_price")).doubleValue();
            mtm += (q.bid() - entry) * units - ((Number) r.get("entry_charges")).doubleValue() - k.option(false, q.bid(), units);
        }
        return mtm;
    }

    /** Settles open positions after 15:30 at the best settlement known, and re-values provisional ones once NSE's is in. */
    @Scheduled(fixedDelay = 60_000, initialDelay = 90_000)
    public void settleDue() {
        MispricingMonitor m = monitor.getIfAvailable();
        OptionCosts k = m != null ? m.costs() : OptionCosts.defaults();
        LocalDateTime now = LocalDateTime.now(MarketCalendar.IST);
        for (Map<String, Object> row : jdbc.queryForList("""
                SELECT DISTINCT day, underlying FROM expiry_positions
                WHERE status = 'OPEN' OR (status = 'SETTLED' AND (settlement_source LIKE '%provisional%' OR settlement_source = 'official index close'))""")) {
            LocalDate d = ((Date) row.get("day")).toLocalDate();
            if (now.isBefore(d.atTime(15, 31))) continue;
            settleDay((String) row.get("underlying"), d, k, now);
        }
    }

    synchronized void settleDay(String u, LocalDate d, OptionCosts k, LocalDateTime now) {
        boolean nifty = "NIFTY".equals(u);
        Double proxy = nifty ? SettlementPrice.proxy(bars, d) : SettlementPrice.proxy(bars, u, d);
        // expiring index derivatives settle at the 15:00-15:30 average (since Dec 2026 the official close comes from a separate
        // closing auction, so it is not the settlement); NSE's bhavcopy publishes NIFTY's, for other indices the minute average is used
        Double official = nifty ? SettlementPrice.official(bars, d, proxy) : null;
        if (nifty && official == null && now.toLocalTime().isAfter(LocalTime.of(18, 0)) || official == null && now.toLocalDate().isAfter(d)) {
            if (lastBhavRequest == null || lastBhavRequest.isBefore(now.minusHours(1))) {
                lastBhavRequest = now;
                try {
                    bhavcopy.start(d, d);
                } catch (Exception e) {
                    log.debug("bhavcopy start: {}", e.getMessage());
                }
            }
        }
        Double s = official != null ? official : proxy;
        if (s == null) return;
        String source = official != null ? "NSE bhavcopy" : nifty ? "minute-close average (provisional)" : "15:00-15:30 index average";
        for (Map<String, Object> r : jdbc.queryForList("""
                SELECT id, strike, option_type, side, lots, lot, entry_price FROM expiry_positions
                WHERE day = ? AND underlying = ? AND (status = 'OPEN' OR (status = 'SETTLED' AND (settlement_source LIKE '%provisional%' OR settlement_source = 'official index close')))""", Date.valueOf(d), u)) {
            String desc = ("BUY".equals(r.get("side")) ? "Buy " : "Sell ") + r.get("strike") + " " + r.get("option_type");
            ExpiryStudy.Scored sc = ExpiryStudy.score(desc, ((Number) r.get("entry_price")).doubleValue(), ((Number) r.get("lots")).intValue(),
                    ((Number) r.get("lot")).intValue(), s, k);
            if (sc == null) continue;
            jdbc.update("""
                    UPDATE expiry_positions SET status = 'SETTLED', settlement = ?, settlement_source = ?, payoff = ?, exercise_stt = ?, net = ?,
                        settled_at = ? WHERE id = ?""",
                    s, source, sc.payoff(), sc.exercise(), sc.net(), Timestamp.valueOf(now), r.get("id"));
        }
    }

    /**
     * Once after start: past expiry days that had settlement-window paper fills but no book yet are replayed through the
     * same rule (projection at each entry from the minute closes known then), so the page shows them. Marked as replays.
     */
    @Scheduled(initialDelay = 60_000, fixedDelay = Long.MAX_VALUE)
    public void backfill() {
        if (!enabled) return;
        try {
            MispricingMonitor m = monitor.getIfAvailable();
            OptionCosts k = m != null ? m.costs() : OptionCosts.defaults();
            LocalDate today = LocalDate.now(MarketCalendar.IST);
            // replays made under the earlier rules are redone under the current ones
            int dropped = jdbc.update("DELETE FROM expiry_positions WHERE underlying = 'NIFTY' AND day IN (SELECT DISTINCT day FROM expiry_positions WHERE note LIKE 'replay: %' OR note LIKE 'replay F: %' OR note LIKE 'replay F2: %')");
            if (dropped > 0) {
                days.clear();
                log.info("expiry book: dropped {} replay rows made under the old rules", dropped);
            }
            for (Date dd : jdbc.queryForList("""
                    SELECT DISTINCT day FROM mispricing_trades WHERE detector = 'SETTLEMENT' AND lots_filled > 0 AND day < ?
                      AND day NOT IN (SELECT DISTINCT day FROM expiry_positions WHERE underlying = 'NIFTY') ORDER BY day""", Date.class, Date.valueOf(today))) {
                LocalDate d = dd.toLocalDate();
                List<com.stokr.core.model.Bar> dayBars = bars.minuteBars("NIFTY_50", d.atTime(14, 50), d.atTime(15, 31));
                int[] missing = {0};
                List<Signal> sigs = loadDay(d, dayBars, missing);
                synchronized (this) {
                    for (Signal g : sigs) process("NIFTY", g.c(), g.m(), k, "replay F3: ", false);
                }
                log.info("expiry book: replayed {} signals for {} under the realistic rules", sigs.size(), d);
                settleDay("NIFTY", d, k, LocalDateTime.now(MarketCalendar.IST));
            }
        } catch (Exception e) {
            log.warn("expiry book backfill failed: {}", e.getMessage());
        }
    }

    /** A recorded settlement-window paper fill with the book around it (spread from the recorded minute quotes). */
    record Signal(Candidate c, ExpiryRealism.Market m) {
    }

    List<Signal> loadDay(LocalDate d, List<com.stokr.core.model.Bar> dayBars, int[] missingSpread) throws Exception {
        List<Signal> outSig = new ArrayList<>();
        com.fasterxml.jackson.databind.ObjectMapper om = new com.fasterxml.jackson.databind.ObjectMapper();
        java.util.regex.Pattern pat = java.util.regex.Pattern.compile("(Buy|Sell) (\\d+) (CE|PE)");
        // the day's recorded minute quotes in one read: strike|type -> time -> spread
        Map<String, java.util.TreeMap<LocalDateTime, Double>> spreads = new HashMap<>();
        jdbc.query("""
                SELECT ts, strike, option_type, bid, ask FROM option_quote_snapshots
                WHERE expiry = ? AND ts >= ? AND ts < ? AND bid > 0 AND ask > 0""", rs -> {
            spreads.computeIfAbsent(rs.getInt("strike") + rs.getString("option_type"), x -> new java.util.TreeMap<>())
                    .put(rs.getTimestamp("ts").toLocalDateTime(), rs.getDouble("ask") - rs.getDouble("bid"));
        }, Date.valueOf(d), Timestamp.valueOf(d.atTime(14, 55)), Timestamp.valueOf(d.atTime(15, 31)));
        for (Map<String, Object> r : jdbc.queryForList("""
                SELECT id, description, executed_at, lots_filled, legs FROM mispricing_trades
                WHERE day = ? AND detector = 'SETTLEMENT' AND lots_filled > 0 ORDER BY executed_at, id""", Date.valueOf(d))) {
            java.util.regex.Matcher mm = pat.matcher(String.valueOf(r.get("description")));
            if (!mm.find()) continue;
            com.fasterxml.jackson.databind.JsonNode legs = om.readTree(String.valueOf(r.get("legs")));
            if (!legs.isArray() || legs.size() != 1) continue;
            LocalDateTime at = ((Timestamp) r.get("executed_at")).toLocalDateTime();
            LocalTime t = at.toLocalTime();
            if (t.isBefore(LocalTime.of(15, 0)) || !t.isBefore(LocalTime.of(15, 30))) continue;
            double proj = MispricingController.projectedSettlement(dayBars, t, Double.NaN);
            if (Double.isNaN(proj)) continue;
            int strike = Integer.parseInt(mm.group(2));
            String type = mm.group(3);
            double ask = legs.get(0).path("filled").asDouble();
            Candidate c = new Candidate(((Number) r.get("id")).longValue(), at, legs.get(0).path("symbol").asText(), "Buy".equals(mm.group(1)),
                    strike, type, ask, ((Number) r.get("lots_filled")).intValue(), 65, proj);
            var series = spreads.get(strike + type);
            var hit = series == null ? null : series.floorEntry(at);
            double spread = hit == null || hit.getKey().isBefore(at.minusMinutes(2)) ? Double.NaN : hit.getValue();
            long age = legs.get(0).path("ageFilledMs").asLong(-1);
            double fd = Math.max(0, java.time.Duration.between(LocalTime.of(15, 0), t).toSeconds() / 1800.0);
            if (Double.isNaN(spread)) {
                spread = Math.max(0.01 * ask, 0.20);   // no recorded quote: assume a 1% spread
                missingSpread[0]++;
            }
            outSig.add(new Signal(c, new ExpiryRealism.Market(ask - Math.max(0, spread), ask, age < 0 ? null : age,
                    c.lotsAvailable(), ExpiryRealism.fair(strike, type, proj, fd), ExpiryRealism.sdLeft(proj, fd))));
        }
        return outSig;
    }

    /**
     * What-if for one expiry day from its recorded paper fills: (A) the book as it was paper-traded (old rules, filled at the
     * shown ask), (B) the same decisions paying a realistic spread, (C) the stricter rules of {@link ExpiryRealism}. Spreads
     * come from the recorded minute quotes of each option at its entry; nothing is written.
     */
    public Map<String, Object> whatIf(LocalDate d) throws Exception {
        MispricingMonitor m = monitor.getIfAvailable();
        OptionCosts k = m != null ? m.costs() : OptionCosts.defaults();
        Double proxy = SettlementPrice.proxy(bars, d);
        Double official = SettlementPrice.official(bars, d, proxy);
        Double s = official != null ? official : proxy;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("day", d.toString());
        out.put("settlement", s);
        out.put("settlementSource", official != null ? "NSE bhavcopy" : "minute-close average");
        if (s == null) return out;
        List<com.stokr.core.model.Bar> dayBars = bars.minuteBars("NIFTY_50", d.atTime(14, 50), d.atTime(15, 31));
        int[] missingSpread = {0};
        List<Signal> sigs = loadDay(d, dayBars, missingSpread);
        List<Candidate> cands = new ArrayList<>();
        Map<Candidate, ExpiryRealism.Market> mk = new HashMap<>();
        for (Signal g : sigs) {
            cands.add(g.c());
            mk.put(g.c(), g.m());
        }
        out.put("signals", cands.size());
        out.put("spreadAssumed", missingSpread[0]);
        ExpiryRealism.Strict strict = ExpiryRealism.Strict.defaults();
        Rules old = new Rules(LocalTime.parse(from), LocalTime.parse(to), 500_000, 650, lossLimit);
        Rules neu = new Rules(LocalTime.parse(from), LocalTime.parse(to), strict.bookCapital(), 650, lossLimit);
        Rules neuTight = new Rules(LocalTime.parse(from), LocalTime.parse(to), strict.bookCapital(), 130, lossLimit);
        List<Map<String, Object>> scen = new ArrayList<>();
        ExpiryRealism.Strict deepOk5 = new ExpiryRealism.Strict(500_000, 100_000, 100_000, strict.maxSpreadPct(), strict.minSpreadAbs(),
                strict.maxQuoteAgeMs(), strict.minEdgeToSpread(), strict.minEdgePct(), strict.depthShare(), strict.tick());
        ExpiryRealism.Strict deepOk2 = new ExpiryRealism.Strict(200_000, 75_000, 100_000, strict.maxSpreadPct(), strict.minSpreadAbs(),
                strict.maxQuoteAgeMs(), strict.minEdgeToSpread(), strict.minEdgePct(), strict.depthShare(), strict.tick());
        Rules r5 = new Rules(LocalTime.parse(from), LocalTime.parse(to), 500_000, 650, lossLimit);
        Rules r2 = new Rules(LocalTime.parse(from), LocalTime.parse(to), 200_000, 260, lossLimit);
        for (String sc : new String[]{"A", "B", "C", "D", "E", "F"}) {
            boolean strictRun = !"A".equals(sc) && !"B".equals(sc);
            Rules rulesNow = "C".equals(sc) ? neu : "D".equals(sc) ? neuTight : "E".equals(sc) ? r5 : "F".equals(sc) ? r2 : old;
            ExpiryRealism.Strict strictNow = "E".equals(sc) ? deepOk5 : "F".equals(sc) ? deepOk2 : strict;
            DayState st = new DayState();
            List<Map<String, Object>> taken = new ArrayList<>(), skipped = new ArrayList<>();
            List<double[]> held = new ArrayList<>();
            double net = 0, cap = 0, edgeShown = 0;
            int lots = 0;
            for (Candidate c : cands) {
                ExpiryRealism.Market mkt = mk.get(c);
                double itm = ExpiryRealism.itmPoints(c.strike(), c.type(), c.projected());
                double spread = mkt.spread();
                Candidate use = c;
                if ("B".equals(sc)) {
                    use = new Candidate(c.tradeId(), c.at(), c.symbol(), c.buy(), c.strike(), c.type(),
                            ExpiryRealism.fillPrice(c.price(), spread, itm, strict.tick()), c.lotsAvailable(), c.lot(), c.projected());
                }
                if (strictRun) {
                    LocalTime t = c.at().toLocalTime();
                    if (t.isBefore(rulesNow.from()) || !t.isBefore(rulesNow.to()) || st.seen.contains(key(c))) continue;
                    if (!c.buy()) {
                        st.seen.add(key(c));
                        continue;
                    }
                    ExpiryRealism.Screen scr = ExpiryRealism.screen(strictNow, c.strike(), c.type(), c.projected(), mkt, c.lot(), k);
                    if (scr.reason() != null) {
                        st.seen.add(key(c));
                        skipped.add(Map.of("at", t.toString(), "option", c.strike() + " " + c.type(), "ask", c.price(), "spread", PaperBook.round(spread),
                                "reason", scr.reason()));
                        continue;
                    }
                    use = new Candidate(c.tradeId(), c.at(), c.symbol(), true, c.strike(), c.type(), scr.fill(),
                            Math.min(c.lotsAvailable(), scr.maxLots()), c.lot(), c.projected());
                }
                Decision dec = decide(rulesNow, st, use, k);
                if (dec == null) continue;
                if (dec.lots() < 1) {
                    if (strictRun && c.buy()) skipped.add(Map.of("at", c.at().toLocalTime().toString(), "option", c.strike() + " " + c.type(),
                            "ask", c.price(), "spread", PaperBook.round(spread), "reason", dec.note()));
                    continue;
                }
                ExpiryStudy.Scored r = ExpiryStudy.score("Buy " + c.strike() + " " + c.type(), use.price(), dec.lots(), c.lot(), s, k);
                net += r.net();
                cap += dec.lots() * dec.perLot();
                lots += dec.lots();
                held.add(new double[]{c.strike(), "CE".equals(c.type()) ? 1 : 0, use.price(), dec.lots(), c.lot()});
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("at", c.at().toLocalTime().toString());
                row.put("option", "Buy " + c.strike() + " " + c.type());
                row.put("lots", dec.lots());
                row.put("ask", c.price());
                row.put("spread", PaperBook.round(spread));
                row.put("paid", PaperBook.round(use.price()));
                row.put("capital", PaperBook.round(dec.lots() * dec.perLot()));
                row.put("pays", PaperBook.round(r.payoff()));
                row.put("net", PaperBook.round(r.net()));
                row.put("itmPts", PaperBook.round(itm));
                row.put("note", dec.note());
                taken.add(row);
            }
            double worst = Double.MAX_VALUE;
            for (double x = s - 150; x <= s + 150; x += 5) worst = Math.min(worst, bookAt(held, x, k));
            Map<String, Object> v = new LinkedHashMap<>();
            v.put("scenario", sc);
            v.put("label", "A".equals(sc) ? "As paper-traded: old rules, filled at the shown ask"
                    : "B".equals(sc) ? "Same trades, paying a realistic spread"
                    : "C".equals(sc) ? "New rules, lean cap 650/pt" : "D".equals(sc) ? "New rules, lean cap 130/pt"
                    : "E".equals(sc) ? "Strict fills and filters, deep options allowed, 5L, 1L a position"
                    : "Strict fills and filters, deep options allowed, 2L, 75k a position, lean cap 260/pt");
            Map<String, Object> stressV = new LinkedHashMap<>();
            for (int dp : new int[]{-20, -10, 10, 20}) stressV.put((dp > 0 ? "+" : "") + dp, held.isEmpty() ? null : PaperBook.round(bookAt(held, s + dp, k)));
            v.put("ifSettlementMoved", stressV);
            v.put("positions", taken.size());
            v.put("lots", lots);
            v.put("capital", PaperBook.round(cap));
            v.put("net", PaperBook.round(net));
            v.put("returnOnCapitalPct", cap > 0 ? PaperBook.round(net / cap * 100) : null);
            v.put("worstWithin150", held.isEmpty() ? null : PaperBook.round(worst));
            v.put("exposurePerPoint", PaperBook.round(st.exposure));
            v.put("trades", taken);
            if (strictRun) v.put("skipped", skipped);
            scen.add(v);
        }
        out.put("rules", Map.of("bookCapital", strict.bookCapital(), "maxPerPosition", strict.maxPerPosition(), "maxItmPoints", strict.maxItmPoints(),
                "maxSpreadPct", strict.maxSpreadPct() * 100, "maxQuoteAgeMs", strict.maxQuoteAgeMs(), "minEdgeToSpread", strict.minEdgeToSpread(),
                "minEdgePct", strict.minEdgePct() * 100, "depthShare", strict.depthShare(), "slippage", "ask + 1 tick + 25% of spread (50% if >150 pts ITM)"));
        out.put("scenarios", scen);
        return out;
    }

    /**
     * Re-runs a day's stored decisions (every signal in the window, first sighting per option, with the ask, spread and
     * projection kept at the time) through the current rules, without writing anything, and compares with what the book did.
     * Where a spread or the quantity shown was not stored, an assumption is used and counted. Scored at the day's settlement.
     */
    public Map<String, Object> rerun(String u, LocalDate d) {
        return rerun(u, d, false);
    }

    /** As above; {@code plausibleRange} applies the rupee cap over ±3 sd of the remaining average instead of the fixed range. */
    public Map<String, Object> rerun(String u, LocalDate d, boolean plausibleRange) {
        return rerun(u, d, plausibleRange, null);
    }

    /** As above with the edge-to-price filter set to {@code edgePct} (null = the live setting), to compare settings on a past day. */
    public Map<String, Object> rerun(String u, LocalDate d, boolean plausibleRange, Double edgePct) {
        return rerun(u, d, plausibleRange, edgePct, null);
    }

    /** As above with the worst-case rupee limit set to {@code limit} (null = the live setting). */
    public Map<String, Object> rerun(String u, LocalDate d, boolean plausibleRange, Double edgePct, Double limit) {
        return rerun(u, d, plausibleRange, edgePct, limit, null, relookSeconds, true);
    }

    /**
     * @param fromOverride start of the buying window instead of the configured one (null = configured)
     * @param relookSec    a skipped option is looked at again after this many seconds (0 = first sighting only)
     * @param measuredVol  value options with the index's own per-minute volatility over the 20 minutes before entry
     *                     (from stored minute closes) instead of a fixed 0.04%
     */
    public Map<String, Object> rerun(String u, LocalDate d, boolean plausibleRange, Double edgePct, Double limit,
                                     LocalTime fromOverride, int relookSec, boolean measuredVol) {
        double guardLimit = limit != null ? limit : worstCaseLimit;
        MispricingMonitor m = monitor.getIfAvailable();
        OptionCosts k = m != null ? m.costs() : OptionCosts.defaults();
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM expiry_positions WHERE day = ? AND underlying = ? ORDER BY entered_at, id", Date.valueOf(d), u);
        Double s = rows.stream().map(x -> (Number) x.get("settlement")).filter(java.util.Objects::nonNull).map(Number::doubleValue).findFirst().orElse(null);
        if (s == null) s = "NIFTY".equals(u) ? SettlementPrice.proxy(bars, d) : SettlementPrice.proxy(bars, u, d);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("underlying", u);
        out.put("day", d.toString());
        out.put("settlement", s);
        if (s == null || rows.isEmpty()) return out;
        List<com.stokr.core.model.Bar> idx = List.of();
        try {
            idx = bars.minuteBars("NIFTY".equals(u) ? "NIFTY_50" : u, d.atTime(14, 30), d.atTime(15, 31));
        } catch (Exception e) {
            out.put("barsError", e.getMessage());
        }
        int measured = 0;
        java.util.regex.Pattern askP = java.util.regex.Pattern.compile("ask ([\\d.]+)"), sprP = java.util.regex.Pattern.compile("spread ([\\d.]+)");
        // what the book actually did
        double oldNet = 0, oldCap = 0;
        int oldTaken = 0;
        for (Map<String, Object> x : rows) {
            if ("SKIPPED".equals(x.get("status")) || x.get("net") == null) continue;
            oldTaken++;
            oldNet += ((Number) x.get("net")).doubleValue();
            oldCap += ((Number) x.get("capital")).doubleValue();
        }
        out.put("before", Map.of("positions", oldTaken, "capital", PaperBook.round(oldCap), "net", PaperBook.round(oldNet)));
        // the same signals through the current rules: NIFTY from its recorded fills and minute quotes, others from stored decisions
        List<Signal> sigs = new ArrayList<>();
        if ("NIFTY".equals(u)) {
            try {
                sigs = loadDay(d, bars.minuteBars("NIFTY_50", d.atTime(14, 50), d.atTime(15, 31)), new int[]{0});
                if (measuredVol) {
                    List<Signal> re = new ArrayList<>();
                    for (Signal g : sigs) {
                        double v = minuteVol(idx, g.c().at());
                        if (Double.isNaN(v)) {
                            re.add(g);
                            continue;
                        }
                        measured++;
                        Candidate c0 = g.c();
                        double fd = Math.max(0, java.time.Duration.between(LocalTime.of(15, 0), c0.at().toLocalTime()).toSeconds() / 1800.0);
                        ExpiryRealism.Market m0 = g.m();
                        re.add(new Signal(c0, new ExpiryRealism.Market(m0.bid(), m0.ask(), m0.quoteAgeMs(), m0.lotsShown(),
                                ExpiryRealism.fair(c0.strike(), c0.type(), c0.projected(), fd, v), ExpiryRealism.sdLeft(c0.projected(), fd, v))));
                    }
                    sigs = re;
                }
            } catch (Exception e) {
                out.put("error", e.getMessage());
            }
        }
        DayState st = new DayState();
        Rules r = rules();
        if (fromOverride != null) r = new Rules(fromOverride, r.to(), r.capital(), r.maxPerPoint(), r.lossLimit());
        ExpiryRealism.Strict strict = strict(edgePct);
        List<double[]> held = new ArrayList<>();
        List<Map<String, Object>> taken = new ArrayList<>();
        Map<String, Integer> reasons = new LinkedHashMap<>();
        int assumed = 0;
        double net = 0, cap = 0;
        if (!"NIFTY".equals(u)) for (Map<String, Object> x : rows) {
            String note = String.valueOf(x.get("note"));
            java.util.regex.Matcher am = askP.matcher(note), sm = sprP.matcher(note);
            double ask = am.find() ? Double.parseDouble(am.group(1)) : ((Number) x.get("entry_price")).doubleValue();
            double spread;
            if (sm.find()) spread = Double.parseDouble(sm.group(1));
            else {
                spread = Math.max(0.05, Math.round(ask * 0.0025 / 0.05) * 0.05);
                assumed++;
            }
            Number pj = (Number) x.get("projected_at_entry");
            if (pj == null) continue;
            double proj0 = pj.doubleValue();
            LocalDateTime at0 = ((Timestamp) x.get("entered_at")).toLocalDateTime();
            double fd = Math.max(0, java.time.Duration.between(LocalTime.of(15, 0), at0.toLocalTime()).toSeconds() / 1800.0);
            int strike0 = ((Number) x.get("strike")).intValue(), lot0 = ((Number) x.get("lot")).intValue();
            String type0 = (String) x.get("option_type");
            double v = measuredVol ? minuteVol(idx, at0) : Double.NaN;
            if (!Double.isNaN(v)) measured++;
            else v = ExpiryRealism.DEFAULT_VOL_PER_MIN;
            sigs.add(new Signal(new Candidate(null, at0, (String) x.get("symbol"), "BUY".equals(x.get("side")), strike0, type0, ask, 10, lot0, proj0),
                    new ExpiryRealism.Market(ask - spread, ask, null, 10, ExpiryRealism.fair(strike0, type0, proj0, fd, v), ExpiryRealism.sdLeft(proj0, fd, v))));
        }
        for (Signal g : sigs) {
            Candidate c0 = g.c();
            ExpiryRealism.Market mk = g.m();
            double proj = c0.projected() == null ? Double.NaN : c0.projected();
            if (Double.isNaN(proj)) continue;
            LocalDateTime at = c0.at();
            if (at.toLocalTime().isBefore(r.from()) || !at.toLocalTime().isBefore(r.to())) continue;
            int strike = c0.strike(), lot = c0.lot();
            String type = c0.type();
            boolean buy = c0.buy();
            double ask = mk.ask(), spread = mk.spread();
            Candidate c = new Candidate(null, at, c0.symbol(), buy, strike, type, ask, Math.min(10, c0.lotsAvailable()), lot, proj);
            if (st.waiting(c, relookSec)) continue;
            if (buy) st.skippedAt.put(key(c), at);
            else st.seen.add(key(c));
            double scale = "NIFTY".equals(u) ? 1 : 26_000.0 / proj;
            Rules rr = scale == 1 ? r : new Rules(r.from(), r.to(), r.capital(), r.maxPerPoint() * scale, r.lossLimit());
            if (!buy) {
                reasons.merge("sell signal (book buys only)", 1, Integer::sum);
                continue;
            }
            ExpiryRealism.Screen scr = ExpiryRealism.screen(strict, strike, type, proj, mk, lot, k);
            if (scr.reason() != null) {
                reasons.merge(scr.reason().replaceAll("[\\d.]+", "#"), 1, Integer::sum);
                continue;
            }
            Candidate use = new Candidate(null, at, c.symbol(), true, strike, type, scr.fill(), Math.min(10, scr.maxLots()), lot, proj);
            double rangeNow = plausibleRange && !Double.isNaN(mk.sd()) ? Math.max(5, 3 * mk.sd()) : worstCaseRange / scale;
            int fit = guardLots(held, use, proj, k, guardLimit, rangeNow, worstPct, mk.sd());
            if (fit < 1) {
                reasons.merge("worst-case guard", 1, Integer::sum);
                continue;
            }
            use = new Candidate(null, at, c.symbol(), true, strike, type, scr.fill(), Math.min(use.lotsAvailable(), fit), lot, proj);
            st.skippedAt.remove(key(use));
            Decision dec = decide(rr, st, use, k);
            if (dec == null || dec.lots() < 1) {
                reasons.merge(dec == null ? "outside window / repeat" : dec.note(), 1, Integer::sum);
                continue;
            }
            ExpiryStudy.Scored sc = ExpiryStudy.score("Buy " + strike + " " + type, use.price(), dec.lots(), lot, s, k);
            held.add(new double[]{strike, "CE".equals(type) ? 1 : 0, use.price(), dec.lots(), lot});
            net += sc.net();
            cap += dec.lots() * dec.perLot();
            Map<String, Object> t = new LinkedHashMap<>();
            t.put("at", at.toLocalTime().toString());
            t.put("option", "Buy " + strike + " " + type);
            t.put("lots", dec.lots());
            t.put("ask", ask);
            t.put("spread", spread);
            t.put("paid", PaperBook.round(use.price()));
            t.put("itmPts", PaperBook.round(scr.itm()));
            t.put("pays", PaperBook.round(sc.payoff()));
            t.put("net", PaperBook.round(sc.net()));
            taken.add(t);
        }
        double worst = Double.MAX_VALUE;
        double rng = "NIFTY".equals(u) ? 150 : 150 * s / 26_000.0;
        for (double x = s - rng; x <= s + rng; x += 5) worst = Math.min(worst, bookAt(held, x, k));
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("positions", taken.size());
        after.put("capital", PaperBook.round(cap));
        after.put("net", PaperBook.round(net));
        after.put("worstWithinRange", held.isEmpty() ? null : PaperBook.round(worst));
        after.put("trades", taken);
        after.put("skipReasons", reasons);
        after.put("spreadAssumed", assumed);
        after.put("from", r.from().toString());
        after.put("relookSeconds", relookSec);
        after.put("volMeasured", measured + " of " + sigs.size() + " signals");
        after.put("minEdgePct", strict.minEdgePct() * 100);
        after.put("worstCaseLimit", guardLimit);
        after.put("guardRange", plausibleRange ? "±3 sd of the remaining average" : "±" + worstCaseRange + " pts (scaled)");
        after.put("note", "NIFTY from recorded fills and minute quotes; others from stored decisions (quantity shown not stored: up to 10 lots assumed, halved by the depth rule)");
        out.put("after", after);
        return out;
    }

    /** Per-minute volatility of the index (log returns of minute closes) over the 20 minutes before {@code at}; NaN if under 5 returns. */
    static double minuteVol(List<com.stokr.core.model.Bar> bs, LocalDateTime at) {
        List<Double> c = bs.stream().filter(b -> b.time().isBefore(at) && !b.time().isBefore(at.minusMinutes(21)) && b.close() > 0)
                .map(com.stokr.core.model.Bar::close).toList();
        if (c.size() < 6) return Double.NaN;
        double sumSq = 0;
        for (int i = 1; i < c.size(); i++) sumSq += Math.pow(Math.log(c.get(i) / c.get(i - 1)), 2);
        return Math.max(0.0002, Math.sqrt(sumSq / (c.size() - 1)));
    }

    /**
     * Every expiry day with stored decisions, replayed under several rule sets: the rules as they stood (first sighting,
     * fixed volatility, from 15:10), each fix alone, both, and both with the window opened at 15:00. Nothing is written.
     */
    public Map<String, Object> backtest() {
        List<Map<String, Object>> days = jdbc.queryForList("SELECT DISTINCT underlying, day FROM expiry_positions ORDER BY day, underlying");
        record V(String name, LocalTime from, int relook, boolean vol) {
        }
        List<V> vs = List.of(new V("old: first sighting, fixed vol, 15:10", null, 0, false),
                new V("relook 60s", null, 60, false),
                new V("measured vol", null, 0, true),
                new V("relook + measured vol (new default)", null, 60, true),
                new V("new default, window from 15:00", LocalTime.of(15, 0), 60, true),
                new V("new default, window from 15:05", LocalTime.of(15, 5), 60, true));
        List<Map<String, Object>> out = new ArrayList<>();
        for (V v : vs) {
            double net = 0, worstDay = 0, worstRisk = 0;
            int trades = 0, wins = 0, played = 0, upDays = 0;
            List<String> perDay = new ArrayList<>();
            for (Map<String, Object> dr : days) {
                String u = (String) dr.get("underlying");
                LocalDate d = ((Date) dr.get("day")).toLocalDate();
                Map<String, Object> rr;
                try {
                    rr = rerun(u, d, plausibleRange, null, null, v.from(), v.relook(), v.vol());
                } catch (Exception e) {
                    perDay.add(u + " " + d + ": error " + e.getMessage());
                    continue;
                }
                @SuppressWarnings("unchecked") Map<String, Object> after = (Map<String, Object>) rr.get("after");
                if (after == null) {
                    perDay.add(u + " " + d + ": no settlement or no data");
                    continue;
                }
                played++;
                double n = ((Number) after.get("net")).doubleValue();
                net += n;
                if (n > 0) upDays++;
                worstDay = Math.min(worstDay, n);
                if (after.get("worstWithinRange") != null) worstRisk = Math.min(worstRisk, ((Number) after.get("worstWithinRange")).doubleValue());
                @SuppressWarnings("unchecked") List<Map<String, Object>> tr = (List<Map<String, Object>>) after.get("trades");
                for (Map<String, Object> t : tr) {
                    trades++;
                    if (((Number) t.get("net")).doubleValue() > 0) wins++;
                }
                perDay.add(String.format("%s %s: %d trades, net %.0f, worst within range %s", u, d, tr.size(), n, after.get("worstWithinRange")));
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("variant", v.name());
            m.put("days", played);
            m.put("upDays", upDays);
            m.put("trades", trades);
            m.put("wins", wins);
            m.put("net", PaperBook.round(net));
            m.put("worstDay", PaperBook.round(worstDay));
            m.put("worstWithinRange", PaperBook.round(worstRisk));
            m.put("perDay", perDay);
            out.add(m);
        }
        return Map.of("variants", out, "note", "NIFTY days from recorded paper fills and minute quotes; other indices from stored decisions. "
                + "Capital per day " + Math.round(capital) + ".");
    }

    // ------------------------------------------------------------------ view

    /** The book for {@code day} (default: the latest day with entries) with live marks, plus the history of all days. */
    public Map<String, Object> view(LocalDate day) {
        return view(day, "NIFTY");
    }

    public Map<String, Object> view(LocalDate day, String u) {
        MispricingMonitor m = monitor.getIfAvailable();
        OptionCosts k = m != null ? m.costs() : OptionCosts.defaults();
        LocalDate today = LocalDate.now(MarketCalendar.IST);
        if (day == null) {
            List<Date> last = jdbc.queryForList("SELECT MAX(day) FROM expiry_positions WHERE underlying = ?", Date.class, u);
            day = last.isEmpty() || last.get(0) == null ? today : last.get(0).toLocalDate();
        }
        Map<String, Object> out = new LinkedHashMap<>();
        Rules r = rules();
        Map<String, Object> rules = new LinkedHashMap<>();
        rules.put("enabled", on(u));
        rules.put("activeIndices", enabled
                ? List.of("NIFTY", "SENSEX", "BANKNIFTY", "FINNIFTY", "MIDCPNIFTY", "BANKEX")
                : java.util.Arrays.stream((onFor == null ? "" : onFor).split(",")).map(String::trim).filter(x -> !x.isEmpty()).map(String::toUpperCase).toList());
        rules.put("window", r.from() + "-" + r.to());
        rules.put("capital", r.capital());
        rules.put("maxPerPoint", r.maxPerPoint());
        rules.put("lossLimit", r.lossLimit());
        rules.put("buyOnly", true);
        rules.put("mode", "PAPER");
        rules.put("maxPerPosition", maxPerPosition);
        rules.put("worstCaseLimit", worstCaseLimit);
        rules.put("worstCaseRange", worstCaseRange);
        rules.put("guardRange", plausibleRange ? "±3 sd of the remaining settlement average" : "±" + worstCaseRange + " pts (scaled)");
        rules.put("minItmPct", minItmPct * 100);
        rules.put("minEdgePct", minEdgePct * 100);
        rules.put("worstPct", worstPct * 100);
        rules.put("fills", "ask + 1 tick + 25% of the spread (50% over 150 pts in the money)");
        rules.put("filters", "spread <= 1% of price, quote <= 3 s old, edge >= 3x spread and >= " + (minEdgePct * 100) + "% of price after charges, at most half the quantity shown");
        out.put("rules", rules);
        out.put("day", day.toString());
        out.put("underlying", u);

        // live settlement estimate from the monitor (only during the window)
        Double projected = null, spot = null;
        Map<String, Object> st0 = null;
        Map<String, Object> liveMap = "NIFTY".equals(u) ? (m == null ? null : m.live())
                : liveSources.containsKey(u) ? liveSources.get(u).get() : null;
        if (liveMap != null && day.equals(today) && liveMap.get("settlement") instanceof Map<?, ?> sm) {
            st0 = new LinkedHashMap<>();
            for (var e : sm.entrySet()) st0.put(String.valueOf(e.getKey()), e.getValue());
            if (sm.get("expected") instanceof Number n) projected = n.doubleValue();
            if (sm.get("spot") instanceof Number n) spot = n.doubleValue();
        }
        if (spot == null && liveMap != null && liveMap.get("spot") instanceof Number n) spot = n.doubleValue();
        out.put("liveSettlement", st0);
        out.put("spot", spot);

        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM expiry_positions WHERE day = ? AND underlying = ? ORDER BY entered_at, id", Date.valueOf(day), u);
        if (m != null && "NIFTY".equals(u)) m.watchSymbols(rows.stream().filter(x -> "OPEN".equals(x.get("status"))).map(x -> (String) x.get("symbol")).toList());
        Double settled = rows.stream().map(x -> (Number) x.get("settlement")).filter(java.util.Objects::nonNull).map(Number::doubleValue).findFirst().orElse(null);
        Double centre = settled != null ? settled : projected != null ? projected : spot;
        // the day's settlement for judging skipped decisions, even when nothing was taken (no position carries it then)
        Double judge = settled;
        if (judge == null && (day.isBefore(today) || LocalTime.now(MarketCalendar.IST).isAfter(LocalTime.of(15, 31)))) {
            try {
                judge = "NIFTY".equals(u) ? SettlementPrice.proxy(bars, day) : SettlementPrice.proxy(bars, u, day);
            } catch (Exception e) {
                log.debug("expiry book judge settlement: {}", e.getMessage());
            }
        }
        out.put("judgeSettlement", judge);
        List<Map<String, Object>> positions = new ArrayList<>(), decisions = new ArrayList<>();
        double used = 0, expo = 0, mtm = 0, net = 0, atCentre = 0;
        int taken = 0, lotsTot = 0, wins = 0, marked = 0;
        List<double[]> held = new ArrayList<>();   // strike, isCall, entry, lots, lot
        for (Map<String, Object> x : rows) {
            Map<String, Object> v = new LinkedHashMap<>();
            String status = (String) x.get("status");
            v.put("id", x.get("id"));
            v.put("at", String.valueOf(x.get("entered_at")).replace(' ', 'T'));
            v.put("symbol", x.get("symbol"));
            v.put("strike", x.get("strike"));
            v.put("type", x.get("option_type"));
            v.put("side", x.get("side"));
            v.put("lots", x.get("lots"));
            v.put("lot", x.get("lot"));
            v.put("entry", x.get("entry_price"));
            v.put("status", status);
            v.put("note", x.get("note"));
            v.put("projectedAtEntry", x.get("projected_at_entry"));
            v.put("exposurePerPoint", x.get("exposure_per_point"));
            v.put("capital", x.get("capital"));
            v.put("entryCharges", x.get("entry_charges"));
            if ("SKIPPED".equals(status)) {
                // hindsight, once settled: what one lot bought at the recorded price would have made (judges the filters)
                if (judge != null && x.get("entry_price") instanceof Number ep && ep.doubleValue() > 0 && x.get("lot") instanceof Number lt) {
                    ExpiryStudy.Scored hs = ExpiryStudy.score((("BUY".equals(x.get("side"))) ? "Buy " : "Sell ") + x.get("strike") + " " + x.get("option_type"),
                            ep.doubleValue(), 1, lt.intValue(), judge, k);
                    if (hs != null) v.put("hindsightPerLot", PaperBook.round(hs.net()));
                }
                decisions.add(v);
                continue;
            }
            int lots = ((Number) x.get("lots")).intValue(), lot = ((Number) x.get("lot")).intValue(), units = lots * lot;
            double entry = ((Number) x.get("entry_price")).doubleValue();
            taken++;
            lotsTot += lots;
            used += ((Number) x.get("capital")).doubleValue();
            expo += ((Number) x.get("exposure_per_point")).doubleValue();
            held.add(new double[]{((Number) x.get("strike")).doubleValue(), "CE".equals(x.get("option_type")) ? 1 : 0, entry, lots, lot});
            if ("OPEN".equals(status)) {
                PositionBook.Quote q = quote(u, (String) x.get("symbol"));
                if (q != null && q.bid() > 0) {
                    double ifSold = (q.bid() - entry) * units - ((Number) x.get("entry_charges")).doubleValue() - k.option(false, q.bid(), units);
                    v.put("bid", q.bid());
                    v.put("ask", q.ask());
                    v.put("ifSoldNow", PaperBook.round(ifSold));
                    mtm += ifSold;
                    marked++;
                }
            }
            if (x.get("net") != null) {
                double n = ((Number) x.get("net")).doubleValue();
                net += n;
                if (n > 0) wins++;
                v.put("settlement", x.get("settlement"));
                v.put("settlementSource", x.get("settlement_source"));
                v.put("payoff", x.get("payoff"));
                v.put("exerciseStt", x.get("exercise_stt"));
                v.put("net", PaperBook.round(n));
            }
            if (centre != null) {
                ExpiryStudy.Scored sc = ExpiryStudy.score((("BUY".equals(x.get("side"))) ? "Buy " : "Sell ") + x.get("strike") + " " + x.get("option_type"),
                        entry, lots, lot, centre, k);
                if (sc != null) {
                    v.put("atCentre", PaperBook.round(sc.net()));
                    atCentre += sc.net();
                }
            }
            v.put("held", true);
            positions.add(v);
            decisions.add(v);
        }
        Map<String, Object> sum = new LinkedHashMap<>();
        sum.put("taken", taken);
        sum.put("lots", lotsTot);
        sum.put("capitalUsed", PaperBook.round(used));
        sum.put("capitalFree", PaperBook.round(Math.max(0, r.capital() - used)));
        sum.put("exposurePerPoint", PaperBook.round(expo));
        sum.put("markedToBid", marked > 0 ? PaperBook.round(mtm) : null);
        sum.put("settled", settled != null);
        sum.put("settlement", settled);
        sum.put("settlementSource", rows.stream().map(x -> (String) x.get("settlement_source")).filter(java.util.Objects::nonNull).findFirst().orElse(null));
        sum.put("net", settled != null ? PaperBook.round(net) : null);
        sum.put("wins", wins);
        sum.put("centre", centre);
        sum.put("centreIs", settled != null ? "settlement" : projected != null ? "projected settlement" : "index");
        sum.put("atCentre", centre == null ? null : PaperBook.round(atCentre));
        sum.put("skipped", decisions.size() - taken);
        sum.put("stopped", days.containsKey(u + "|" + day) && days.get(u + "|" + day).stopped);
        out.put("summary", sum);
        out.put("positions", positions);
        out.put("decisions", decisions);
        if (centre != null && !held.isEmpty()) {
            Map<String, Object> stress = new LinkedHashMap<>();
            for (int dPts : new int[]{-50, -20, -10, 10, 20, 50}) stress.put((dPts > 0 ? "+" : "") + dPts, PaperBook.round(bookAt(held, centre + dPts, k)));
            out.put("stress", stress);
            List<Map<String, Object>> curve = new ArrayList<>();
            double lo = centre - 150, hi = centre + 150, worst = Double.MAX_VALUE, best = -Double.MAX_VALUE;
            for (double s = Math.floor(lo / 5) * 5; s <= hi; s += 5) {
                double v = bookAt(held, s, k);
                worst = Math.min(worst, v);
                best = Math.max(best, v);
                curve.add(Map.of("s", s, "net", PaperBook.round(v)));
            }
            out.put("payoff", curve);
            out.put("payoffRange", Map.of("worst", PaperBook.round(worst), "best", PaperBook.round(best)));
        }
        out.put("history", history(u));
        return out;
    }

    /** Net of the held options if settlement is {@code s}. */
    private static double bookAt(List<double[]> held, double s, OptionCosts k) {
        double t = 0;
        for (double[] h : held) {
            ExpiryStudy.Scored sc = ExpiryStudy.score("Buy " + (int) h[0] + " " + (h[1] == 1 ? "CE" : "PE"), h[2], (int) h[3], (int) h[4], s, k);
            if (sc != null) t += sc.net();
        }
        return t;
    }

    /** One row per expiry day traded, newest first, with running totals. */
    List<Map<String, Object>> history(String u) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : jdbc.queryForList("""
                SELECT day, COUNT(*) FILTER (WHERE status <> 'SKIPPED') AS taken, COUNT(*) FILTER (WHERE status = 'SKIPPED') AS skipped,
                       COALESCE(SUM(lots) FILTER (WHERE status <> 'SKIPPED'), 0) AS lots,
                       COALESCE(SUM(capital) FILTER (WHERE status <> 'SKIPPED'), 0) AS capital,
                       COALESCE(SUM(exposure_per_point) FILTER (WHERE status <> 'SKIPPED'), 0) AS exposure,
                       SUM(net) AS net, COUNT(*) FILTER (WHERE net > 0) AS wins, COUNT(*) FILTER (WHERE status = 'OPEN') AS open,
                       MAX(settlement) AS settlement, MAX(settlement_source) AS source
                FROM expiry_positions WHERE underlying = ? GROUP BY day ORDER BY day DESC""", u)) {
            Map<String, Object> v = new LinkedHashMap<>();
            v.put("day", String.valueOf(r.get("day")));
            v.put("taken", r.get("taken"));
            v.put("skipped", r.get("skipped"));
            v.put("lots", r.get("lots"));
            v.put("capital", PaperBook.round(((Number) r.get("capital")).doubleValue()));
            v.put("exposurePerPoint", PaperBook.round(((Number) r.get("exposure")).doubleValue()));
            v.put("net", r.get("net") == null ? null : PaperBook.round(((Number) r.get("net")).doubleValue()));
            v.put("wins", r.get("wins"));
            v.put("open", r.get("open"));
            v.put("settlement", r.get("settlement"));
            v.put("source", r.get("source"));
            out.add(v);
        }
        return out;
    }
}
