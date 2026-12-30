package com.stokr.buyback;

import com.stokr.core.data.KiteHistoricalClient;
import com.stokr.core.data.KiteQuoteClient;
import com.stokr.core.model.Bar;
import com.stokr.marketdata.MarketCalendar;
import com.stokr.rotation.RotationService;
import com.stokr.zerodha.ZerodhaSession;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Date;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Buyback paper trading without anyone pressing a button. On the last trading day before the record date (15:15-15:25) it
 * buys just under 2 lakh worth at the ask when the plan still pays at the expected acceptance with the rest sold 10% lower;
 * otherwise it records why it skipped. Once the acceptance ratio is entered and the shares are back (the sell day), it books
 * the accepted part at the buyback price and sells the rest at the bid (or, if the app missed that day, at that day's close).
 * Also replays past offers on Kite's daily prices: what buying the day before the record date really made. Paper only.
 */
@Slf4j
@Service
public class BuybackService {

    static final LocalTime WINDOW_FROM = LocalTime.of(15, 15), WINDOW_TO = LocalTime.of(15, 25);

    private final JdbcTemplate jdbc;
    private final KiteQuoteClient quotes;
    private final KiteHistoricalClient history;
    private final ZerodhaSession zerodha;
    private final BuybackNseSync nseSync;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).build();
    private final Map<String, String> tokens = new ConcurrentHashMap<>();
    private final Map<Long, Map<String, Object>> checks = new ConcurrentHashMap<>();

    @Value("${stokr.buyback.min-auto-expected-net:1000}")
    double minAutoExpectedNet = 1000;
    @Value("${stokr.buyback.max-auto-worst-loss:-5000}")
    double maxAutoWorstLoss = -5000;
    private volatile String instrumentsCsv;
    private volatile LocalDate instrumentsDay;
    private volatile String lastRun = "not run yet";

    @org.springframework.beans.factory.annotation.Autowired
    public BuybackService(JdbcTemplate jdbc, KiteQuoteClient quotes, KiteHistoricalClient history,
                          ZerodhaSession zerodha, BuybackNseSync nseSync) {
        this.jdbc = jdbc;
        this.quotes = quotes;
        this.history = history;
        this.zerodha = zerodha;
        this.nseSync = nseSync;
    }

    BuybackService(JdbcTemplate jdbc, KiteQuoteClient quotes, KiteHistoricalClient history, ZerodhaSession zerodha) {
        this(jdbc, quotes, history, zerodha, new BuybackNseSync(jdbc));
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onReady() {
        try {
            List<String> saved = jdbc.queryForList(
                    "SELECT value FROM core_settings WHERE setting_key = 'buyback.last_run'", String.class);
            if (!saved.isEmpty() && saved.get(0) != null && !saved.get(0).isBlank()) {
                lastRun = saved.get(0);
            }
        } catch (Exception ignored) {}
        Thread t = new Thread(() -> {
            try {
                nseSync.sync();
                run(false);
            } catch (Exception e) {
                log.warn("Buyback startup sync warning: {}", e.getMessage());
            }
        }, "buyback-init");
        t.setDaemon(true);
        t.start();
    }

    private void saveLastRun(String msg) {
        lastRun = msg;
        try {
            jdbc.update("INSERT INTO core_settings (setting_key, enabled, value, updated_at) VALUES ('buyback.last_run', true, ?, NOW()) "
                    + "ON CONFLICT (setting_key) DO UPDATE SET value = EXCLUDED.value, updated_at = NOW()", msg);
        } catch (Exception ignored) {}
    }

    public Map<String, Object> syncNse() {
        Map<String, Object> out = nseSync.sync();
        clearChecks();
        return out;
    }

    @Scheduled(cron = "0 30 8,18 * * MON-FRI", zone = "Asia/Kolkata")
    public void scheduledNseSync() {
        if (!MarketCalendar.isTradingDayToday()) return;
        syncNse();
    }

    @Scheduled(cron = "0 30 9,14 * * MON-FRI", zone = "Asia/Kolkata")
    public void scheduledPreCheck() {
        if (!MarketCalendar.isTradingDayToday()) return;
        try {
            run(false);
        } catch (Exception e) {
            log.warn("buyback pre-check: {}", e.getMessage());
        }
    }

    /** Forget cached replays (an offer was edited). */
    public void clearChecks() {
        checks.clear();
    }

    public Map<String, Object> lastSync() {
        return nseSync == null ? null : nseSync.lastSync();
    }

    public String lastRun() {
        return lastRun;
    }

    @Scheduled(cron = "0 */2 15 * * MON-FRI", zone = "Asia/Kolkata")
    public void scheduled() {
        if (!MarketCalendar.isTradingDayToday()) return;
        try {
            run(false);
        } catch (Exception e) {
            log.warn("buyback paper run: {}", e.getMessage());
            saveLastRun(java.time.LocalDateTime.now(MarketCalendar.IST).withNano(0) + " failed: " + e.getMessage());
        }
    }

    /** Buys due today (inside the window, or always when {@code force}) and settles positions whose sell day has come. */
    public synchronized List<String> run(boolean force) {
        LocalDate today = LocalDate.now(MarketCalendar.IST);
        LocalTime now = LocalTime.now(MarketCalendar.IST);
        boolean inWindow = !now.isBefore(WINDOW_FROM) && now.isBefore(WINDOW_TO);
        List<String> done = new ArrayList<>();
        for (Map<String, Object> o : jdbc.queryForList("SELECT * FROM buyback_offers ORDER BY id")) {
            long id = ((Number) o.get("id")).longValue();
            try {   // one offer failing (no quote, Kite error) must not stop the others
                LocalDate rec = date(o.get("record_date"));
                List<Map<String, Object>> paper = jdbc.queryForList("SELECT * FROM buyback_paper WHERE offer_id = ? ORDER BY id", id);
                if (paper.isEmpty() && rec != null && today.equals(BuybackCalculator.buyBy(rec)) && (inWindow || force)) {
                    done.add(buy(o, today, "AUTO"));
                }
                for (Map<String, Object> p : paper) {
                    if (!"OPEN".equals(p.get("status"))) continue;
                    String r = trySell(o, p, today, inWindow || force);
                    if (r != null) done.add(r);
                }
            } catch (Exception e) {
                log.warn("buyback {}: {}", o.get("symbol"), e.getMessage());
                done.add(o.get("symbol") + " failed: " + e.getMessage());
            }
        }
        saveLastRun(java.time.LocalDateTime.now(MarketCalendar.IST).withNano(0)
                + (done.isEmpty() ? " nothing due" : " " + String.join("; ", done)));
        return done;
    }

    /** Buys on paper now at the ask if the plan pays; otherwise records the skip. */
    public String buy(Map<String, Object> o, LocalDate today, String source) {
        long id = ((Number) o.get("id")).longValue();
        String key = o.get("exchange") + ":" + o.get("symbol");
        KiteQuoteClient.Raw q = quotes.quotes(List.of(key)).get(key);
        if (q == null || q.ltp() <= 0) return o.get("symbol") + ": no live price, not bought";
        double px = q.ask() > 0 ? q.ask() : q.ltp();
        double bb = ((Number) o.get("buyback_price")).doubleValue();
        if (bb <= 0) return o.get("symbol") + ": buyback price not entered yet (verify from NSE PDF)";
        Map<String, Object> plan = BuybackCalculator.evaluate(px, bb, dbl(o.get("entitlement_small")), dbl(o.get("est_acceptance_small")), today,
                date(o.get("record_date")), date(o.get("close_date")), date(o.get("payout_date")));
        BuybackCalculator.Scenario exp = (BuybackCalculator.Scenario) plan.get("expected"), worst = (BuybackCalculator.Scenario) plan.get("worst");
        int n = (int) plan.get("shares");
        LocalDate sell = BuybackCalculator.sellDay(date(o.get("close_date")), date(o.get("payout_date")));
        String why = String.format("ask %.2f, premium %.1f%%, expected %+.0f, worst %+.0f%s", px, (double) plan.get("premiumPct"), exp.net(), worst.net(),
                Boolean.TRUE.equals(o.get("verified")) ? "" : ", offer not verified");
        if ("AUTO".equals(source)) {
            String skipReason = autoSkipReason(o, exp, worst);
            if (skipReason != null) {
                jdbc.update("INSERT INTO buyback_paper (offer_id, shares, buy_price, buy_date, status, source, notes, sell_date) VALUES (?,?,?,?,?,?,?,?)",
                        id, 0, px, Date.valueOf(today), "SKIPPED", source, skipReason + "; " + why, sell == null ? null : Date.valueOf(sell));
                return o.get("symbol") + " skipped (" + skipReason + "; " + why + ")";
            }
        }
        jdbc.update("INSERT INTO buyback_paper (offer_id, shares, buy_price, buy_date, status, source, notes, sell_date) VALUES (?,?,?,?,?,?,?,?)",
                id, n, px, Date.valueOf(today), "OPEN", source, why, sell == null ? null : Date.valueOf(sell));
        return o.get("symbol") + " bought " + n + " @ " + px;
    }

    String autoSkipReason(Map<String, Object> o, BuybackCalculator.Scenario exp, BuybackCalculator.Scenario worst) {
        if (!Boolean.TRUE.equals(o.get("verified"))) return "skipped: offer is not verified";
        if (dbl(o.get("entitlement_small")) == null && dbl(o.get("est_acceptance_small")) == null) {
            return "skipped: entitlement or expected acceptance not entered";
        }
        if (exp.net() <= 0 || exp.net() < minAutoExpectedNet) {
            return String.format("skipped: expected net %.0f below %.0f", exp.net(), minAutoExpectedNet);
        }
        if (worst.net() < maxAutoWorstLoss) {
            return String.format("skipped: worst-case loss %.0f exceeds %.0f", worst.net(), maxAutoWorstLoss);
        }
        return null;
    }

    /** Settles an open position once the acceptance is known and its shares are back. Null when nothing to do yet. */
    String trySell(Map<String, Object> o, Map<String, Object> p, LocalDate today, boolean priceNow) {
        Double acc = dbl(o.get("actual_acceptance"));
        LocalDate sell = BuybackCalculator.sellDay(date(o.get("close_date")), date(o.get("payout_date")));
        if (acc == null || sell == null || today.isBefore(sell)) return null;
        Double exit = null;
        String how;
        if (today.equals(sell)) {
            if (!priceNow) return null;
            String key = o.get("exchange") + ":" + o.get("symbol");
            KiteQuoteClient.Raw q = quotes.quotes(List.of(key)).get(key);
            if (q == null || q.ltp() <= 0) return null;
            exit = q.bid() > 0 ? q.bid() : q.ltp();
            how = "rest sold at the bid " + exit;
        } else {
            Bar b = dayBar((String) o.get("symbol"), sell);
            if (b == null) return null;
            exit = b.close();
            how = "rest sold at the " + sell + " close " + exit + " (app missed the sell day)";
        }
        return settle(o, p, acc, exit, how);
    }

    /** Books a position: accepted at the buyback price, the rest at {@code exit}, after charges and tax. */
    public String settle(Map<String, Object> o, Map<String, Object> p, double acceptance, double exit, String how) {
        int n = ((Number) p.get("shares")).intValue();
        double buy = ((Number) p.get("buy_price")).doubleValue(), bb = ((Number) o.get("buyback_price")).doubleValue();
        BuybackCalculator.Scenario s = BuybackCalculator.settle("actual", n, buy, bb, acceptance, exit);
        jdbc.update("""
                UPDATE buyback_paper SET accepted_shares = ?, exit_price = ?, gross = ?, charges = ?, tax = ?, net = ?, acceptance = ?,
                    status = 'SETTLED', settled_at = NOW(), sell_date = COALESCE(sell_date, ?), notes = LEFT(COALESCE(notes, '') || ' | ' || ?, 400)
                WHERE id = ?""", s.accepted(), exit, s.gross(), s.charges(), s.tax(), s.net(), acceptance,
                Date.valueOf(LocalDate.now(MarketCalendar.IST)), how, ((Number) p.get("id")).longValue());
        return o.get("symbol") + " settled " + s.net();
    }

    /**
     * What buying just under 2 lakh at the close of the last trading day before the record date really made, on Kite's daily
     * prices: the accepted part at the buyback price (actual acceptance when entered, else the plan's), the rest sold at the
     * sell day's close (or the latest close while it has not come yet). Cached for 30 minutes.
     */
    public Map<String, Object> check(Map<String, Object> o) {
        long id = ((Number) o.get("id")).longValue();
        Map<String, Object> c = checks.get(id);
        if (c != null && System.currentTimeMillis() - ((Number) c.get("_at")).longValue() < 30 * 60_000) return c;
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("_at", System.currentTimeMillis());
        LocalDate today = LocalDate.now(MarketCalendar.IST), rec = date(o.get("record_date"));
        double bbCheck = o.get("buyback_price") != null ? ((Number) o.get("buyback_price")).doubleValue() : 0.0;
        if (bbCheck <= 0) {
            m.put("error", "buyback price not entered yet — verify from NSE PDF");
            return m;
        }
        if (rec == null) {
            m.put("error", "record date missing");
            return m;
        }
        LocalDate buy = BuybackCalculator.buyBy(rec), sell = BuybackCalculator.sellDay(date(o.get("close_date")), date(o.get("payout_date")));
        if (buy.isAfter(today)) {
            m.put("error", "the buy day has not come yet");
            return m;
        }
        try {
            String tok = token((String) o.get("symbol"));
            LocalDate to = sell != null && sell.plusDays(10).isBefore(today) ? sell.plusDays(10) : today;
            LocalDate ann = date(o.get("announce_date"));
            LocalDate from = ann != null && ann.minusDays(5).isBefore(buy.minusDays(30)) ? ann.minusDays(5) : buy.minusDays(30);
            List<Bar> bars = history.fetchToken(tok, "day", from, to);
            Bar entry = null, exit = null;
            for (Bar b : bars) {
                LocalDate d = b.time().toLocalDate();
                if (!d.isAfter(buy)) entry = b;
                if (sell != null && !d.isAfter(sell)) exit = b;
            }
            if (sell == null || bars.isEmpty() || bars.get(bars.size() - 1).time().toLocalDate().isBefore(sell)) exit = bars.isEmpty() ? null : bars.get(bars.size() - 1);
            if (entry == null || exit == null) throw new IllegalStateException("no daily prices around the buy day");
            double bb = ((Number) o.get("buyback_price")).doubleValue();
            Double actual = dbl(o.get("actual_acceptance"));
            double acc = actual != null ? actual : BuybackCalculator.baseAcceptance(dbl(o.get("entitlement_small")), dbl(o.get("est_acceptance_small")));
            int n = BuybackCalculator.shares(entry.close());
            BuybackCalculator.Scenario s = BuybackCalculator.settle("history", n, entry.close(), bb, acc, exit.close());
            boolean final_ = actual != null && sell != null && !exit.time().toLocalDate().isBefore(sell);
            m.put("buyDay", entry.time().toLocalDate().toString());
            m.put("entry", entry.close());
            m.put("premiumAtEntryPct", BuybackCalculator.round((bb - entry.close()) / entry.close() * 100));
            m.put("exitDay", exit.time().toLocalDate().toString());
            m.put("exit", exit.close());
            m.put("acceptance", acc);
            m.put("acceptanceSource", actual != null ? "actual" : "plan (result not entered)");
            m.put("shares", n);
            m.put("result", s);
            m.put("final", final_);
            m.put("sellDay", sell == null ? null : sell.toString());
            List<Map<String, Object>> path = new ArrayList<>();
            for (Bar b : bars) path.add(Map.of("d", b.time().toLocalDate().toString(), "close", b.close()));
            m.put("path", path);
            // the same trade under each acceptance we can name: the entitlement floor (everyone tendered), the plan, the result
            Double ent = dbl(o.get("entitlement_small"));
            Map<String, Object> sc = new LinkedHashMap<>();
            sc.put("floor", BuybackCalculator.settle("floor", n, entry.close(), bb, BuybackCalculator.floorAcceptance(ent), exit.close()));
            sc.put("plan", BuybackCalculator.settle("plan", n, entry.close(), bb, BuybackCalculator.baseAcceptance(ent, dbl(o.get("est_acceptance_small"))), exit.close()));
            if (actual != null) sc.put("actual", s);
            m.put("scenarios", sc);
            m.put("floorAssumed", ent == null);
            // acceptance at which the trade breaks even, given the real exit price
            double breakEven = Double.NaN;
            for (int i = 0; i <= 100; i++) {
                if (BuybackCalculator.settle("be", n, entry.close(), bb, i / 100.0, exit.close()).net() >= 0) {
                    breakEven = i / 100.0;
                    break;
                }
            }
            m.put("breakEvenAcceptance", Double.isNaN(breakEven) ? null : breakEven);
            double low = entry.close();
            for (Bar b : bars) if (b.time().toLocalDate().isAfter(entry.time().toLocalDate()) && !b.time().toLocalDate().isAfter(exit.time().toLocalDate())) low = Math.min(low, b.close());
            m.put("worstDipPct", BuybackCalculator.round((low - entry.close()) / entry.close() * 100));
            m.put("capital", BuybackCalculator.round(n * entry.close()));
            m.put("daysHeld", java.time.temporal.ChronoUnit.DAYS.between(entry.time().toLocalDate(), exit.time().toLocalDate()));
            m.put("strategies", strategies(bars, ann, entry, exit, bb, acc,
                    BuybackCalculator.baseAcceptance(dbl(o.get("entitlement_small")), dbl(o.get("est_acceptance_small")))));
        } catch (Exception e) {
            m.put("error", e.getMessage());
        }
        checks.put(id, m);
        return m;
    }

    /** Spend no more than this at the announcement, so the run-up into the record date rarely pushes the holding past 2 lakh. */
    static final double EARLY_BUDGET = 170_000;

    /**
     * The same offer traded three ways on real daily closes: LAST_DAY buys the day before the record date and tenders (the
     * classic); EARLY buys at the close of the first trading day after the announcement and tenders (trimming on the last day
     * whatever would take the holding past 2 lakh); RUNUP buys at the same announcement close and sells everything on the last
     * day before the record date, never tendering (it keeps the run-up and avoids the fall after the record date).
     */
    static Map<String, Object> strategies(List<Bar> bars, LocalDate ann, Bar last, Bar exit, double bb, double acc, double planAcc) {
        Map<String, Object> out = new LinkedHashMap<>();
        LocalDate lastDay = last.time().toLocalDate(), exitDay = exit.time().toLocalDate();
        int n = BuybackCalculator.shares(last.close());
        BuybackCalculator.Scenario a = BuybackCalculator.settle("LAST_DAY", n, last.close(), bb, acc, exit.close());
        Map<String, Object> lastLeg = leg(a, lastDay, last.close(), exitDay, exit.close(), n, n * last.close());
        out.put("LAST_DAY", lastLeg);
        // what the automatic buyer would have done: the last-day trade only when the plan pays at that day's close
        BuybackCalculator.Scenario plan = BuybackCalculator.scenario("plan", n, last.close(), bb, planAcc, BuybackCalculator.EXPECTED_DROP);
        Map<String, Object> auto = new LinkedHashMap<>(lastLeg);
        auto.put("taken", plan.net() > 0);
        auto.put("planNet", plan.net());
        if (plan.net() <= 0) {
            auto.put("net", 0.0);
            auto.put("returnPct", 0.0);
            auto.put("days", 0L);
            auto.put("skippedLoss", a.net());
        }
        out.put("AUTO", auto);
        Bar early = null;
        if (ann != null) for (Bar b : bars) if (b.time().toLocalDate().isAfter(ann)) {
            early = b;
            break;
        }
        if (early == null || !early.time().toLocalDate().isBefore(lastDay)) {
            out.put("note", ann == null ? "announcement date not entered" : "announced too close to the record date for an early entry");
            return out;
        }
        double e = early.close();
        int n0 = (int) Math.floor(EARLY_BUDGET / e);
        int keep = Math.min(n0, BuybackCalculator.shares(last.close()));
        BuybackCalculator.Scenario tender = BuybackCalculator.settle("EARLY", keep, e, bb, acc, exit.close());
        double net = tender.net(), gross = tender.gross(), charges = tender.charges(), tax = tender.tax();
        if (n0 > keep) {   // trim to stay a small shareholder on the record date
            BuybackCalculator.Scenario trim = BuybackCalculator.settle("trim", n0 - keep, e, bb, 0, last.close());
            net += trim.net(); gross += trim.gross(); charges += trim.charges(); tax += trim.tax();
        }
        double cost = n0 * e;
        out.put("EARLY", leg(new BuybackCalculator.Scenario("EARLY", acc, tender.dropPct(), tender.accepted(), BuybackCalculator.round(gross),
                BuybackCalculator.round(charges), BuybackCalculator.round(tax), BuybackCalculator.round(net), BuybackCalculator.round(net / cost * 100)),
                early.time().toLocalDate(), e, exitDay, exit.close(), n0, cost));
        BuybackCalculator.Scenario r = BuybackCalculator.settle("RUNUP", n0, e, bb, 0, last.close());
        out.put("RUNUP", leg(r, early.time().toLocalDate(), e, lastDay, last.close(), n0, cost));
        return out;
    }

    private static Map<String, Object> leg(BuybackCalculator.Scenario s, LocalDate in, double inPx, LocalDate outDay, double outPx, int n, double cost) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("in", in.toString());
        m.put("entry", inPx);
        m.put("out", outDay.toString());
        m.put("exit", outPx);
        m.put("shares", n);
        m.put("capital", BuybackCalculator.round(cost));
        m.put("days", java.time.temporal.ChronoUnit.DAYS.between(in, outDay));
        m.put("net", s.net());
        m.put("returnPct", s.returnPct());
        m.put("accepted", s.accepted());
        return m;
    }

    private Bar dayBar(String symbol, LocalDate d) {
        try {
            for (Bar b : history.fetchToken(token(symbol), "day", d, d)) if (b.time().toLocalDate().equals(d)) return b;
        } catch (Exception e) {
            log.debug("day bar {} {}: {}", symbol, d, e.getMessage());
        }
        return null;
    }

    /** NSE equity instrument token from Kite's instruments list (fetched once a day). */
    String token(String symbol) throws Exception {
        String t = tokens.get(symbol);
        if (t != null) return t;
        LocalDate today = LocalDate.now(MarketCalendar.IST);
        if (instrumentsCsv == null || !today.equals(instrumentsDay)) {
            String at = zerodha.accessToken();
            if (at == null) throw new IllegalStateException("Zerodha is not connected");
            HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create("https://api.kite.trade/instruments/NSE"))
                    .header("X-Kite-Version", "3").header("Authorization", "token " + zerodha.apiKey() + ":" + at)
                    .timeout(Duration.ofSeconds(60)).GET().build(), HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() != 200) throw new IllegalStateException("Kite NSE instruments HTTP " + r.statusCode());
            instrumentsCsv = r.body();
            instrumentsDay = today;
        }
        t = RotationService.equityToken(instrumentsCsv, symbol);
        if (t == null) throw new IllegalStateException(symbol + " not found among Kite's NSE shares");
        tokens.put(symbol, t);
        return t;
    }

    static LocalDate date(Object o) {
        return o == null ? null : o instanceof Date d ? d.toLocalDate() : LocalDate.parse(String.valueOf(o).substring(0, 10));
    }

    static Double dbl(Object v) {
        if (v == null || String.valueOf(v).isBlank()) return null;
        return v instanceof Number n ? n.doubleValue() : Double.parseDouble(String.valueOf(v));
    }
}
