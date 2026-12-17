package com.stokr.research;

import com.stokr.arbitrage.KiteInstruments;
import com.stokr.mispricing.KiteMargins;
import com.stokr.core.data.KiteQuoteClient;
import com.stokr.core.market.BlackScholes;
import com.stokr.core.model.OptionType;
import com.stokr.marketdata.MarketCalendar;
import com.stokr.mispricing.MispricingMonitor;
import com.stokr.mispricing.OptionCosts;
import com.stokr.research.SessionMath.Hedge;
import com.stokr.research.SessionMath.Leg;
import com.stokr.research.SessionMath.Mark;
import com.stokr.research.SessionMath.Q;
import com.stokr.zerodha.ZerodhaSession;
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
import java.time.temporal.ChronoUnit;
import java.util.*;

/**
 * Session-asymmetry experiment, RECORD ONLY: it never places, modifies or suggests an order, and nothing reads its
 * results to trade.
 * <p>
 * Question: is the option premium paid for the trading session (09:20-15:25) larger than the risk actually taken in it,
 * now that about half of NIFTY's daily variance arrives overnight? For every trading day it prices, from real bid/ask
 * recorded each minute, a short ATM straddle and two short iron flies (wings at 1 and 2 expected moves) held
 * <b>DAY</b> 09:20 -> 15:25 and <b>NIGHT</b> 15:25 -> next 09:20, each unhedged, ideally hedged (research only) and hedged
 * with whole futures lots (what a small account can actually do). Results, worst marks, broker margins and context go to
 * {@code session_ledger}; {@link #report()} applies the rules fixed in advance.
 */
@Slf4j
@Service
public class SessionLedger {

    public static final LocalTime DAY_IN = LocalTime.of(9, 20), DAY_OUT = LocalTime.of(15, 25);
    static final int STEP = 50;
    static final String SPOT = "NSE:NIFTY 50", VIX = "NSE:INDIA VIX";
    static final LocalDate NONE_DATE = LocalDate.of(1970, 1, 1);
    static final List<String> STRUCTURES = List.of("STRADDLE", "FLY1", "FLY2");

    private final JdbcTemplate jdbc;
    private final KiteQuoteClient quotes;
    private final KiteInstruments instruments;
    private final KiteMargins margins;
    private final ZerodhaSession zerodha;
    private final ObjectProvider<MispricingMonitor> monitor;

    @Value("${stokr.research.session-ledger.enabled:true}")
    boolean enabled = true;
    @Value("${stokr.research.session-ledger.strike-range:0.05}")
    double strikeRange = 0.05;

    private LocalDate instDay;
    private List<KiteInstruments.IndexDerivative> chain = List.of();
    private double lastSpot = Double.NaN;
    private int recordErrors;

    public SessionLedger(JdbcTemplate jdbc, KiteQuoteClient quotes, KiteInstruments instruments, KiteMargins margins,
                         ZerodhaSession zerodha, ObjectProvider<MispricingMonitor> monitor) {
        this.jdbc = jdbc;
        this.quotes = quotes;
        this.instruments = instruments;
        this.margins = margins;
        this.zerodha = zerodha;
        this.monitor = monitor;
    }

    OptionCosts costs() {
        return OptionCosts.defaults();
    }

    // ------------------------------------------------------------------ recording

    /** Every minute of the session: quotes of the near-money weekly options, futures, index and VIX. */
    @Scheduled(cron = "7 * 9-15 * * MON-FRI", zone = "Asia/Kolkata")
    public void record() {
        if (!enabled) return;
        LocalDateTime now = LocalDateTime.now(MarketCalendar.IST);
        LocalTime t = now.toLocalTime();
        if (!MarketCalendar.isTradingDay(now.toLocalDate()) || t.isBefore(LocalTime.of(9, 15)) || t.isAfter(LocalTime.of(15, 30))) return;
        if (!zerodha.ready()) return;
        try {
            recordMinute(now.truncatedTo(ChronoUnit.MINUTES));
        } catch (Exception e) {
            if (recordErrors++ % 30 == 0) log.warn("session ledger recording failed: {}", e.getMessage());
        }
    }

    private void recordMinute(LocalDateTime ts) throws Exception {
        LocalDate today = ts.toLocalDate();
        if (!today.equals(instDay)) {
            chain = instruments.indexDerivatives("NIFTY", today);
            instDay = today;
            lastSpot = Double.NaN;
        }
        if (Double.isNaN(lastSpot)) {
            KiteQuoteClient.Raw s = quotes.quotes(List.of(SPOT)).get(SPOT);
            if (s == null || s.ltp() <= 0) return;
            lastSpot = s.ltp();
        }
        List<LocalDate> optExp = chain.stream().filter(d -> !"FUT".equals(d.type()) && d.expiry().isAfter(today))
                .map(KiteInstruments.IndexDerivative::expiry).distinct().sorted().limit(2).toList();
        List<KiteInstruments.IndexDerivative> futs = chain.stream().filter(d -> "FUT".equals(d.type()))
                .sorted(Comparator.comparing(KiteInstruments.IndexDerivative::expiry)).limit(2).toList();
        Map<String, KiteInstruments.IndexDerivative> wanted = new LinkedHashMap<>();
        for (KiteInstruments.IndexDerivative d : chain) {
            if ("FUT".equals(d.type())) continue;
            if (optExp.contains(d.expiry()) && Math.abs(d.strike() / lastSpot - 1) <= strikeRange) wanted.put("NFO:" + d.tradingSymbol(), d);
        }
        for (KiteInstruments.IndexDerivative f : futs) wanted.put("NFO:" + f.tradingSymbol(), f);
        List<String> ask = new ArrayList<>(wanted.keySet());
        ask.add(SPOT);
        ask.add(VIX);
        Map<String, KiteQuoteClient.Raw> got = quotes.quotes(ask);
        List<Object[]> rows = new ArrayList<>();
        Timestamp at = Timestamp.valueOf(ts);
        KiteQuoteClient.Raw s = got.get(SPOT);
        if (s != null && s.ltp() > 0) {
            lastSpot = s.ltp();
            rows.add(new Object[]{at, "SPOT", Date.valueOf(NONE_DATE), 0, "-", s.ltp(), s.ltp(), 0L, 0L, s.ltp()});
        }
        KiteQuoteClient.Raw v = got.get(VIX);
        if (v != null && v.ltp() > 0) rows.add(new Object[]{at, "VIX", Date.valueOf(NONE_DATE), 0, "-", v.ltp(), v.ltp(), 0L, 0L, v.ltp()});
        wanted.forEach((sym, d) -> {
            KiteQuoteClient.Raw r = got.get(sym);
            if (r == null) return;
            boolean fut = "FUT".equals(d.type());
            rows.add(new Object[]{at, fut ? "FUT" : "OPT", Date.valueOf(d.expiry()), fut ? 0 : (int) Math.round(d.strike()), fut ? "-" : d.type(),
                    r.bid(), r.ask(), r.bidQty(), r.askQty(), r.ltp()});
        });
        jdbc.batchUpdate("""
                INSERT INTO session_quotes (ts, kind, expiry, strike, option_type, bid, ask, bid_qty, ask_qty, ltp)
                VALUES (?,?,?,?,?,?,?,?,?,?) ON CONFLICT DO NOTHING""", rows);
        LocalTime t = ts.toLocalTime();
        if ((t.equals(DAY_IN) || t.equals(DAY_OUT)) && !optExp.isEmpty()) recordMargins(ts, optExp, futs, got);
    }

    /** Zerodha's basket margin (read-only calculator) for one lot of each structure and one futures lot, at entry times. */
    private void recordMargins(LocalDateTime ts, List<LocalDate> optExp, List<KiteInstruments.IndexDerivative> futs,
                               Map<String, KiteQuoteClient.Raw> got) {
        try {
            // DAY entry (09:20) uses the nearest expiry after today; NIGHT entry (15:25) the nearest after the next trading day
            LocalDate e = optExp.get(0);
            if (ts.toLocalTime().equals(DAY_OUT)) {
                LocalDate next = ts.toLocalDate().plusDays(1);
                while (!MarketCalendar.isTradingDay(next)) next = next.plusDays(1);
                final LocalDate nx = next;
                e = optExp.stream().filter(x -> x.isAfter(nx)).findFirst().orElse(null);
                if (e == null) return;
            }
            final LocalDate ef = e;
            int k = (int) Math.round(lastSpot / STEP) * STEP;
            Map<String, KiteInstruments.IndexDerivative> bySk = new HashMap<>();
            for (KiteInstruments.IndexDerivative d : chain)
                if (!"FUT".equals(d.type()) && d.expiry().equals(ef)) bySk.put((int) Math.round(d.strike()) + "|" + d.type(), d);
            KiteInstruments.IndexDerivative ce = bySk.get(k + "|CE"), pe = bySk.get(k + "|PE");
            if (ce == null || pe == null) return;
            KiteQuoteClient.Raw qc = got.get("NFO:" + ce.tradingSymbol()), qp = got.get("NFO:" + pe.tradingSymbol());
            if (qc == null || qp == null) return;
            double em = 1.25 * ((qc.bid() + qc.ask()) / 2 + (qp.bid() + qp.ask()) / 2);
            int lot = ce.lotSize();
            for (String st : STRUCTURES) {
                int w = wing(st, em);
                List<KiteMargins.Order> o = new ArrayList<>(List.of(new KiteMargins.Order(ce.tradingSymbol(), false, lot),
                        new KiteMargins.Order(pe.tradingSymbol(), false, lot)));
                if (w > 0) {
                    KiteInstruments.IndexDerivative wc = bySk.get((k + w) + "|CE"), wp = bySk.get((k - w) + "|PE");
                    if (wc == null || wp == null) continue;
                    o.add(0, new KiteMargins.Order(wc.tradingSymbol(), true, lot));
                    o.add(1, new KiteMargins.Order(wp.tradingSymbol(), true, lot));
                }
                saveMargin(ts, st, e, k, w, margins.basket(o));
            }
            if (!futs.isEmpty())
                saveMargin(ts, "FUT", futs.get(0).expiry(), 0, 0, margins.basket(List.of(new KiteMargins.Order(futs.get(0).tradingSymbol(), false, futs.get(0).lotSize()))));
        } catch (Exception ex) {
            log.warn("session ledger margin check failed: {}", ex.getMessage());
        }
    }

    private void saveMargin(LocalDateTime ts, String st, LocalDate e, int k, int w, Map<String, Object> m) {
        double v = ((Number) m.getOrDefault("final", 0.0)).doubleValue();
        if (v <= 0) return;
        jdbc.update("INSERT INTO session_margins (ts, structure, expiry, strike, wing, margin) VALUES (?,?,?,?,?,?) ON CONFLICT DO NOTHING",
                Timestamp.valueOf(ts), st, Date.valueOf(e), k, w, v);
    }

    /** Wing distance in points: STRADDLE none; FLY1 one expected move; FLY2 two (rounded up to a strike, at least 100/150). */
    static int wing(String structure, double expectedMove) {
        return switch (structure) {
            case "FLY1" -> Math.max(100, (int) Math.ceil(expectedMove / STEP) * STEP);
            case "FLY2" -> Math.max(150, (int) Math.ceil(2 * expectedMove / STEP) * STEP);
            default -> 0;
        };
    }

    static List<Leg> legs(int k, int w) {
        List<Leg> l = new ArrayList<>(List.of(new Leg(k, OptionType.CE, -1), new Leg(k, OptionType.PE, -1)));
        if (w > 0) {
            l.add(new Leg(k + w, OptionType.CE, 1));
            l.add(new Leg(k - w, OptionType.PE, 1));
        }
        return l;
    }

    // ------------------------------------------------------------------ evaluation

    @Scheduled(cron = "0 50 15 * * MON-FRI", zone = "Asia/Kolkata")
    public void evaluateToday() {
        if (!enabled) return;
        LocalDate today = LocalDate.now(MarketCalendar.IST);
        if (!MarketCalendar.isTradingDay(today)) return;
        try {
            evaluate(today);
        } catch (Exception e) {
            log.warn("session ledger evaluation failed: {}", e.getMessage());
        }
    }

    /** Recomputes every day with quotes in [from, to] (from recorded session quotes, else from option_quote_snapshots). */
    public List<Map<String, Object>> evaluateRange(LocalDate from, LocalDate to) {
        List<Map<String, Object>> out = new ArrayList<>();
        List<LocalDate> ds = jdbc.queryForList("""
                SELECT DISTINCT CAST(ts AS DATE) d FROM session_quotes WHERE ts >= ? AND ts < ?
                UNION SELECT DISTINCT CAST(ts AS DATE) FROM option_quote_snapshots WHERE underlying = 'NIFTY' AND ts >= ? AND ts < ? ORDER BY 1""",
                LocalDate.class, Timestamp.valueOf(from.atStartOfDay()), Timestamp.valueOf(to.plusDays(1).atStartOfDay()),
                Timestamp.valueOf(from.atStartOfDay()), Timestamp.valueOf(to.plusDays(1).atStartOfDay()));
        for (LocalDate d : ds) {
            try {
                out.add(Map.of("day", d.toString(), "rows", evaluate(d)));
            } catch (Exception e) {
                out.add(Map.of("day", d.toString(), "error", String.valueOf(e.getMessage())));
            }
        }
        return out;
    }

    /** DAY of {@code day} and the NIGHT that ends on it; returns the number of rows written. */
    public int evaluate(LocalDate day) {
        int n = 0;
        n += evaluateSession(day, "DAY", day.atTime(DAY_IN), day.atTime(DAY_OUT));
        LocalDate prev = previousDay(day);
        if (prev != null) n += evaluateSession(day, "NIGHT", prev.atTime(DAY_OUT), day.atTime(DAY_IN));
        return n;
    }

    private LocalDate previousDay(LocalDate day) {
        List<LocalDate> p = jdbc.queryForList("""
                SELECT MAX(d) FROM (SELECT MAX(CAST(ts AS DATE)) d FROM session_quotes WHERE ts < ?
                                    UNION ALL SELECT MAX(CAST(ts AS DATE)) FROM option_quote_snapshots WHERE underlying = 'NIFTY' AND ts < ?) x""",
                LocalDate.class, Timestamp.valueOf(day.atStartOfDay()), Timestamp.valueOf(day.atStartOfDay()));
        LocalDate d = p.isEmpty() ? null : p.get(0);
        return d == null || d.isBefore(day.minusDays(6)) ? null : d;
    }

    private int evaluateSession(LocalDate day, String session, LocalDateTime in, LocalDateTime out) {
        OptionCosts k = costs();
        // the expiry: nearest one strictly after the day the session ends (never held into expiry day itself)
        Source src = load(in, out, day);
        List<Mark> marks = src.marks;
        if ("NIGHT".equals(session) && marks.size() > 2) marks = List.of(marks.get(0), marks.get(marks.size() - 1));
        int written = 0;
        if (marks.size() < 2 || src.expiry == null) {
            for (String st : STRUCTURES) for (Hedge h : Hedge.values())
                written += save(day, session, st, h, null, null, 0, 0, marks.isEmpty() ? null : marks.get(0), null,
                        SessionMath.Result.missing(src.expiry == null ? "no expiry after the session in the quotes" : "no quotes at entry/exit"), null, null, null, src, k);
            return written;
        }
        Mark m0 = marks.get(0);
        int strike = (int) Math.round(m0.spot() / STEP) * STEP;
        Q ce = m0.legs().get(SessionMath.key(strike, OptionType.CE)), pe = m0.legs().get(SessionMath.key(strike, OptionType.PE));
        double straddle = ce != null && pe != null && ce.ok() && pe.ok() ? ce.mid() + pe.mid() : Double.NaN;
        double em = 1.25 * straddle;
        Double iv = null;
        if (!Double.isNaN(straddle)) {
            double y = SessionMath.years(m0.ts(), src.expiry);
            double a = BlackScholes.impliedVol(ce.mid(), m0.spot(), strike, y, SessionMath.RATE, OptionType.CE);
            double b = BlackScholes.impliedVol(pe.mid(), m0.spot(), strike, y, SessionMath.RATE, OptionType.PE);
            if (!Double.isNaN(a) && !Double.isNaN(b)) iv = (a + b) / 2;
        }
        for (String st : STRUCTURES) {
            int w = Double.isNaN(em) ? 0 : wing(st, em);
            for (Hedge h : Hedge.values()) {
                SessionMath.Result r;
                if (Double.isNaN(straddle)) r = SessionMath.Result.missing("no ATM quote at entry");
                else if (!"STRADDLE".equals(st) && w == 0) r = SessionMath.Result.missing("no expected move");
                else r = SessionMath.run(marks, legs(strike, w), src.expiry, src.lot, k, h, 15);
                Double margin = marginAt(m0.ts(), st, strike, w);
                Double futMargin = h == Hedge.FUTLOT && r.ok() && r.maxFutLots() > 0 ? marginAt(m0.ts(), "FUT", 0, 0) : null;
                written += save(day, session, st, h, src.expiry, strike, w, src.lot, m0, marks.get(marks.size() - 1), r, margin, futMargin, iv, src, k);
            }
        }
        return written;
    }

    private Double marginAt(LocalDateTime ts, String st, int strike, int w) {
        List<Double> m = jdbc.queryForList("""
                SELECT margin FROM session_margins WHERE structure = ? AND ts BETWEEN ? AND ? AND (? = 'FUT' OR (strike = ? AND wing = ?))
                ORDER BY ABS(EXTRACT(EPOCH FROM ts - ?)) LIMIT 1""", Double.class, st, Timestamp.valueOf(ts.minusMinutes(3)),
                Timestamp.valueOf(ts.plusMinutes(3)), st, strike, w, Timestamp.valueOf(ts));
        return m.isEmpty() ? null : m.get(0);
    }

    private int save(LocalDate day, String session, String st, Hedge h, LocalDate expiry, Integer strike, int w, int lot, Mark in, Mark out,
                     SessionMath.Result r, Double margin, Double futMargin, Double iv, Source src, OptionCosts k) {
        Double designLoss = null;
        if (r.ok() && w > 0) designLoss = (w - r.credit()) * lot + r.charges();
        List<String> flags = new ArrayList<>();
        if (r.ok()) {
            double tailLimit = "STRADDLE".equals(st) ? 10_000 : 4_000;
            if (r.pnl() < -tailLimit) flags.add(String.format("TAIL: lost %.0f in one session", r.pnl()));
            if (r.maxAdverse() < -tailLimit) flags.add(String.format("TAIL: was down %.0f during the session", r.maxAdverse()));
            if (designLoss != null && r.maxAdverse() < -designLoss - 1) flags.add("lost more than wing width - credit (spread on deep in-the-money legs)");
            if (futMargin != null && (margin == null ? 0 : margin) + futMargin > 200_000) flags.add("hedge needs more than 2L of margin");
            if (margin == null && w > 0) flags.add("margin not measured (wing width used)");
            if (!flags.isEmpty() && flags.get(0).startsWith("TAIL"))
                log.warn("SESSION LEDGER TAIL {} {} {} {}: {}", day, session, st, h, flags);
        }
        Double vix = src.vix;
        jdbc.update("""
                INSERT INTO session_ledger (day, session, structure, hedge, status, reason, expiry, strike, wing, lot, entry_at, exit_at,
                    credit, debit, charges, hedge_pnl, hedge_trades, max_fut_lots, pnl, pnl_mid, max_adverse, max_loss_design, margin,
                    fut_margin, spot_in, spot_out, realized_var, atm_iv, vix, dte, source, flags, computed_at)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,NOW())
                ON CONFLICT (day, session, structure, hedge) DO UPDATE SET status = EXCLUDED.status, reason = EXCLUDED.reason,
                    expiry = EXCLUDED.expiry, strike = EXCLUDED.strike, wing = EXCLUDED.wing, lot = EXCLUDED.lot, entry_at = EXCLUDED.entry_at,
                    exit_at = EXCLUDED.exit_at, credit = EXCLUDED.credit, debit = EXCLUDED.debit, charges = EXCLUDED.charges,
                    hedge_pnl = EXCLUDED.hedge_pnl, hedge_trades = EXCLUDED.hedge_trades, max_fut_lots = EXCLUDED.max_fut_lots,
                    pnl = EXCLUDED.pnl, pnl_mid = EXCLUDED.pnl_mid, max_adverse = EXCLUDED.max_adverse, max_loss_design = EXCLUDED.max_loss_design,
                    margin = EXCLUDED.margin, fut_margin = EXCLUDED.fut_margin, spot_in = EXCLUDED.spot_in, spot_out = EXCLUDED.spot_out,
                    realized_var = EXCLUDED.realized_var, atm_iv = EXCLUDED.atm_iv, vix = EXCLUDED.vix, dte = EXCLUDED.dte,
                    source = EXCLUDED.source, flags = EXCLUDED.flags, computed_at = NOW()""",
                Date.valueOf(day), session, st, h.name(), r.ok() ? "OK" : "MISSING", r.reason(), expiry == null ? null : Date.valueOf(expiry),
                strike, w, lot, in == null ? null : Timestamp.valueOf(in.ts()), out == null ? null : Timestamp.valueOf(out.ts()),
                nan(r.credit()), nan(r.debit()), nan(r.charges()), nan(r.hedgePnl()), r.hedgeTrades(), r.maxFutLots(), nan(r.pnl()),
                nan(r.pnlMid()), nan(r.maxAdverse()), designLoss, margin, futMargin, in == null ? null : in.spot(), out == null ? null : out.spot(),
                nan(r.realizedVar()), iv, vix, expiry == null ? null : (int) ChronoUnit.DAYS.between(day, expiry), src.name,
                flags.isEmpty() ? null : String.join("; ", flags).substring(0, Math.min(200, String.join("; ", flags).length())));
        return 1;
    }

    private static Double nan(double v) {
        return Double.isNaN(v) ? null : v;
    }

    // ------------------------------------------------------------------ loading marks

    record Source(String name, List<Mark> marks, LocalDate expiry, int lot, Double vix) {
    }

    /** Minute marks between in and out (inclusive), for the nearest expiry strictly after {@code day}. */
    Source load(LocalDateTime in, LocalDateTime out, LocalDate day) {
        Timestamp a = Timestamp.valueOf(in), b = Timestamp.valueOf(out.plusSeconds(59));
        Integer own = jdbc.queryForObject("SELECT COUNT(*) FROM session_quotes WHERE kind = 'OPT' AND ts BETWEEN ? AND ?", Integer.class, a, b);
        boolean useOwn = own != null && own > 0;
        List<LocalDate> ex = jdbc.queryForList(useOwn
                        ? "SELECT MIN(expiry) FROM session_quotes WHERE kind = 'OPT' AND ts BETWEEN ? AND ? AND expiry > ?"
                        : "SELECT MIN(expiry) FROM option_quote_snapshots WHERE underlying = 'NIFTY' AND ts BETWEEN ? AND ? AND expiry > ?",
                LocalDate.class, a, b, Date.valueOf(day));
        LocalDate expiry = ex.isEmpty() ? null : ex.get(0);
        if (expiry == null) return new Source(useOwn ? "session_quotes" : "option_snapshots", List.of(), null, 65, null);
        TreeMap<LocalDateTime, Map<String, Q>> legs = new TreeMap<>();
        TreeMap<LocalDateTime, Double> spot = new TreeMap<>();
        TreeMap<LocalDateTime, Q> fut = new TreeMap<>();
        Double[] vix = {null};
        if (useOwn) {
            jdbc.query("SELECT ts, kind, expiry, strike, option_type, bid, ask FROM session_quotes WHERE ts BETWEEN ? AND ? AND (kind <> 'OPT' OR expiry = ?) ORDER BY ts",
                    rs -> {
                        LocalDateTime t = rs.getTimestamp("ts").toLocalDateTime().truncatedTo(ChronoUnit.MINUTES);
                        switch (rs.getString("kind")) {
                            case "OPT" -> legs.computeIfAbsent(t, x -> new HashMap<>()).put(
                                    SessionMath.key(rs.getInt("strike"), OptionType.valueOf(rs.getString("option_type"))), new Q(rs.getDouble("bid"), rs.getDouble("ask")));
                            case "SPOT" -> spot.put(t, rs.getDouble("ask"));
                            case "VIX" -> {
                                if (vix[0] == null) vix[0] = rs.getDouble("ask");
                            }
                            case "FUT" -> {
                                // nearest future only
                                Q q = new Q(rs.getDouble("bid"), rs.getDouble("ask"));
                                if (!fut.containsKey(t) || rs.getDate("expiry").toLocalDate().isBefore(futExpiry.getOrDefault(t, LocalDate.MAX))) {
                                    fut.put(t, q);
                                    futExpiry.put(t, rs.getDate("expiry").toLocalDate());
                                }
                            }
                            default -> {
                            }
                        }
                    }, a, b, Date.valueOf(expiry));
            futExpiry.clear();
        } else {
            jdbc.query("SELECT ts, strike, option_type, bid, ask FROM option_quote_snapshots WHERE underlying = 'NIFTY' AND expiry = ? AND ts BETWEEN ? AND ?",
                    rs -> {
                        LocalDateTime t = rs.getTimestamp("ts").toLocalDateTime().truncatedTo(ChronoUnit.MINUTES);
                        legs.computeIfAbsent(t, x -> new HashMap<>()).put(
                                SessionMath.key(rs.getInt("strike"), OptionType.valueOf(rs.getString("option_type"))), new Q(rs.getDouble("bid"), rs.getDouble("ask")));
                    }, Date.valueOf(expiry), a, b);
        }
        if (spot.isEmpty()) {
            jdbc.query("SELECT ts, close FROM market_bars WHERE symbol = 'NIFTY_50' AND timeframe = 'minute' AND ts BETWEEN ? AND ?",
                    rs -> {
                        spot.put(rs.getTimestamp("ts").toLocalDateTime(), rs.getDouble("close"));
                    }, a, b);
        }
        if (vix[0] == null) {
            List<Double> v = jdbc.queryForList("SELECT close FROM market_bars WHERE symbol = 'INDIA_VIX' AND timeframe = 'day' AND ts < ? ORDER BY ts DESC LIMIT 1",
                    Double.class, Timestamp.valueOf(day.atStartOfDay()));
            vix[0] = v.isEmpty() ? null : v.get(0);
        }
        // first minute at/after in, last at/before out; every minute between that has a spot
        List<Mark> marks = new ArrayList<>();
        for (Map.Entry<LocalDateTime, Map<String, Q>> e : legs.entrySet()) {
            LocalDateTime t = e.getKey();
            if (t.isBefore(in.truncatedTo(ChronoUnit.MINUTES)) || t.isAfter(out)) continue;
            Map.Entry<LocalDateTime, Double> s = spot.floorEntry(t);
            if (s == null || s.getKey().isBefore(t.minusMinutes(2))) continue;
            marks.add(new Mark(t, s.getValue(), fut.get(t), e.getValue()));
        }
        // entry must be close to the planned time (within 10 minutes), and so must the exit
        if (!marks.isEmpty() && (marks.get(0).ts().isAfter(in.plusMinutes(10)) || marks.get(marks.size() - 1).ts().isBefore(out.minusMinutes(10))))
            marks = List.of();
        return new Source(useOwn ? "session_quotes" : "option_snapshots", marks, expiry, 65, vix[0]);
    }

    private final Map<LocalDateTime, LocalDate> futExpiry = new HashMap<>();

    // ------------------------------------------------------------------ report

    /**
     * Rules fixed before any data (17 Dec 2026). Primary: DAY / FLY2 / NONE (the simplest thing a 2L account can hold).
     * After at least {@link #MIN_DAYS} sessions it PASSES only if all hold:
     * P1 mean net P&L > 0 with t >= 2; P2 positive in at least 2/3 of calendar months; P3 worst day >= -4,000 and max
     * drawdown >= -10,000 (one lot); P4 broker margin <= 1.2L; P5 the mechanism: DAY uses less of the implied daily
     * variance than NIGHT, and DAY is not negative in the top VIX third.
     */
    public static final int MIN_DAYS = 60;

    public Map<String, Object> report() {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM session_ledger ORDER BY day");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("mode", "RECORD ONLY - no orders, nothing trades on this");
        out.put("rules", "Primary DAY/FLY2/NONE. After " + MIN_DAYS + " sessions: P1 mean>0 and t>=2; P2 positive in >=2/3 of months; "
                + "P3 worst day >= -4,000 and max drawdown >= -10,000 per lot; P4 margin <= 1.2L; P5 DAY uses less implied variance than NIGHT and "
                + "is not negative in the top VIX third. Fixed 17 Dec 2026.");
        List<Double> vixes = rows.stream().filter(r -> "OK".equals(r.get("status")) && r.get("vix") != null && "DAY".equals(r.get("session")))
                .map(r -> ((Number) r.get("vix")).doubleValue()).sorted().toList();
        double v1 = vixes.isEmpty() ? 0 : vixes.get(vixes.size() / 3), v2 = vixes.isEmpty() ? 0 : vixes.get(2 * vixes.size() / 3);
        Map<String, Map<String, Object>> variants = new LinkedHashMap<>();
        for (String se : List.of("DAY", "NIGHT"))
            for (String st : STRUCTURES)
                for (Hedge h : Hedge.values()) {
                    List<Map<String, Object>> rs = rows.stream().filter(r -> se.equals(r.get("session")) && st.equals(r.get("structure"))
                            && h.name().equals(r.get("hedge"))).toList();
                    variants.put(se + "/" + st + "/" + h, summarize(rs, v1, v2));
                }
        out.put("vixTerciles", List.of(v1, v2));
        out.put("variants", variants);
        out.put("mechanism", mechanism(rows));
        out.put("verdict", verdict(variants, rows, v2));
        out.put("flags", rows.stream().filter(r -> r.get("flags") != null && String.valueOf(r.get("flags")).startsWith("TAIL"))
                .map(r -> r.get("day") + " " + r.get("session") + "/" + r.get("structure") + "/" + r.get("hedge") + ": " + r.get("flags")).toList());
        out.put("missing", rows.stream().filter(r -> "MISSING".equals(r.get("status")) && "NONE".equals(r.get("hedge")) && "STRADDLE".equals(r.get("structure")))
                .map(r -> r.get("day") + " " + r.get("session") + ": " + r.get("reason")).toList());
        return out;
    }

    static double num(Object o) {
        return o == null ? Double.NaN : ((Number) o).doubleValue();
    }

    static Map<String, Object> summarize(List<Map<String, Object>> rs, double v1, double v2) {
        Map<String, Object> m = new LinkedHashMap<>();
        List<Map<String, Object>> ok = rs.stream().filter(r -> "OK".equals(r.get("status"))).toList();
        m.put("sessions", ok.size());
        m.put("missing", rs.size() - ok.size());
        if (ok.isEmpty()) return m;
        double[] p = ok.stream().mapToDouble(r -> num(r.get("pnl"))).toArray();
        double mean = Arrays.stream(p).average().orElse(0);
        double sd = Math.sqrt(Arrays.stream(p).map(x -> (x - mean) * (x - mean)).sum() / Math.max(1, p.length - 1));
        double cum = 0, peak = 0, dd = 0;
        for (double x : p) {
            cum += x;
            peak = Math.max(peak, cum);
            dd = Math.min(dd, cum - peak);
        }
        m.put("net", round(cum));
        m.put("mean", round(mean));
        m.put("t", p.length > 2 && sd > 0 ? round(mean / sd * Math.sqrt(p.length)) : null);
        m.put("win", round(100.0 * Arrays.stream(p).filter(x -> x > 0).count() / p.length));
        m.put("worstDay", round(Arrays.stream(p).min().orElse(0)));
        m.put("bestDay", round(Arrays.stream(p).max().orElse(0)));
        m.put("maxDrawdown", round(dd));
        m.put("worstMark", round(ok.stream().mapToDouble(r -> num(r.get("max_adverse"))).filter(x -> !Double.isNaN(x)).min().orElse(0)));
        m.put("meanAtMid", round(ok.stream().mapToDouble(r -> num(r.get("pnl_mid"))).filter(x -> !Double.isNaN(x)).average().orElse(Double.NaN)));
        m.put("meanCharges", round(ok.stream().mapToDouble(r -> num(r.get("charges"))).filter(x -> !Double.isNaN(x)).average().orElse(Double.NaN)));
        OptionalDouble mg = ok.stream().mapToDouble(r -> num(r.get("margin"))).filter(x -> !Double.isNaN(x)).max();
        m.put("maxMargin", mg.isPresent() ? round(mg.getAsDouble()) : null);
        OptionalDouble fm = ok.stream().mapToDouble(r -> num(r.get("fut_margin"))).filter(x -> !Double.isNaN(x)).max();
        m.put("maxFuturesMargin", fm.isPresent() ? round(fm.getAsDouble()) : null);
        m.put("sessionsWithFutures", ok.stream().filter(r -> r.get("max_fut_lots") != null && ((Number) r.get("max_fut_lots")).intValue() > 0).count());
        Map<String, double[]> months = new TreeMap<>();
        for (Map<String, Object> r : ok) {
            String k = String.valueOf(r.get("day")).substring(0, 7);
            double[] a = months.computeIfAbsent(k, x -> new double[2]);
            a[0] += num(r.get("pnl"));
            a[1]++;
        }
        Map<String, Object> mo = new LinkedHashMap<>();
        months.forEach((k, a) -> mo.put(k, round(a[0]) + " over " + (int) a[1]));
        m.put("byMonth", mo);
        Map<String, Object> byVix = new LinkedHashMap<>();
        for (String band : List.of("low", "mid", "high")) {
            double[] q = ok.stream().filter(r -> {
                double v = num(r.get("vix"));
                if (Double.isNaN(v)) return false;
                return switch (band) {
                    case "low" -> v < v1;
                    case "mid" -> v >= v1 && v < v2;
                    default -> v >= v2;
                };
            }).mapToDouble(r -> num(r.get("pnl"))).toArray();
            byVix.put(band, q.length == 0 ? "-" : round(Arrays.stream(q).average().orElse(0)) + " mean over " + q.length);
        }
        m.put("byVix", byVix);
        Map<String, Object> byDte = new LinkedHashMap<>();
        for (int[] b : new int[][]{{1, 1}, {2, 3}, {4, 99}}) {
            double[] q = ok.stream().filter(r -> r.get("dte") != null && ((Number) r.get("dte")).intValue() >= b[0] && ((Number) r.get("dte")).intValue() <= b[1])
                    .mapToDouble(r -> num(r.get("pnl"))).toArray();
            byDte.put(b[0] + "-" + (b[1] == 99 ? "+" : b[1]) + " days", q.length == 0 ? "-" : round(Arrays.stream(q).average().orElse(0)) + " mean over " + q.length);
        }
        m.put("byDaysToExpiry", byDte);
        return m;
    }

    /** Realized variance of each session as a share of one day's implied variance (ATM IV^2 / 252). */
    static Map<String, Object> mechanism(List<Map<String, Object>> rows) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (String se : List.of("DAY", "NIGHT")) {
            double[] f = rows.stream().filter(r -> se.equals(r.get("session")) && "STRADDLE".equals(r.get("structure")) && "NONE".equals(r.get("hedge"))
                            && "OK".equals(r.get("status")) && r.get("atm_iv") != null && r.get("realized_var") != null)
                    .mapToDouble(r -> num(r.get("realized_var")) / (Math.pow(num(r.get("atm_iv")), 2) / 252)).toArray();
            m.put(se, f.length == 0 ? "-" : String.format("realized = %.2f of a day's implied variance on average (median %.2f, n=%d)",
                    Arrays.stream(f).average().orElse(0), median(f), f.length));
            m.put(se + "Mean", f.length == 0 ? null : Arrays.stream(f).average().orElse(0));
        }
        return m;
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> verdict(Map<String, Map<String, Object>> variants, List<Map<String, Object>> rows, double v2) {
        Map<String, Object> p = variants.get("DAY/FLY2/NONE");
        Map<String, Object> v = new LinkedHashMap<>();
        int n = p == null || p.get("sessions") == null ? 0 : (int) p.get("sessions");
        v.put("primary", "DAY/FLY2/NONE");
        v.put("sessions", n + " of " + MIN_DAYS);
        if (n == 0) {
            v.put("status", "COLLECTING");
            return v;
        }
        Double t = (Double) p.get("t");
        boolean p1 = (double) p.get("mean") > 0 && t != null && t >= 2;
        Map<String, Object> mo = (Map<String, Object>) p.get("byMonth");
        long posMonths = mo.values().stream().filter(x -> !String.valueOf(x).startsWith("-")).count();
        boolean p2 = posMonths * 3 >= mo.size() * 2L;
        boolean p3 = (double) p.get("worstDay") >= -4000 && (double) p.get("maxDrawdown") >= -10000;
        Double mg = (Double) p.get("maxMargin");
        boolean p4 = mg != null && mg <= 120_000;
        Map<String, Object> mech = mechanism(rows);
        Double dm = (Double) mech.get("DAYMean"), nm = (Double) mech.get("NIGHTMean");
        String hiVix = String.valueOf(((Map<String, Object>) p.get("byVix")).get("high"));
        boolean p5 = dm != null && nm != null && dm < nm && !hiVix.startsWith("-") && !"-".equals(hiVix);
        v.put("P1 mean>0, t>=2", p1);
        v.put("P2 months positive", posMonths + " of " + mo.size() + " -> " + p2);
        v.put("P3 worst day / drawdown", p3);
        v.put("P4 margin <= 1.2L", mg == null ? "not measured yet" : p4);
        v.put("P5 mechanism", p5);
        v.put("status", n < MIN_DAYS ? "COLLECTING (preliminary only - not evidence)" : (p1 && p2 && p3 && p4 && p5 ? "PASS" : "REJECT"));
        return v;
    }

    static double median(double[] a) {
        double[] s = a.clone();
        Arrays.sort(s);
        return s.length == 0 ? Double.NaN : s.length % 2 == 1 ? s[s.length / 2] : (s[s.length / 2 - 1] + s[s.length / 2]) / 2;
    }

    static double round(double v) {
        return Math.round(v * 100) / 100.0;
    }
}
