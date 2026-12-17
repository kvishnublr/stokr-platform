package com.stokr.research;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stokr.core.data.KiteQuoteClient;
import com.stokr.marketdata.MarketCalendar;
import com.stokr.research.EtfGapMath.Book;
import com.stokr.research.EtfGapMath.Event;
import com.stokr.zerodha.ZerodhaSession;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestTemplate;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Array;
import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.stream.Collectors;

/**
 * ETF price-gap experiment, RECORD ONLY: it never places, modifies or suggests an order, and no strategy reads its tables.
 * <ul>
 *   <li>{@link #record()} every minute 09:15-15:30: 5-level depth, exchange and last-trade timestamps of ETFs holding the
 *       same asset, plus the NIFTY 50 index as a reference for the Nifty group. One Kite quote call per minute.</li>
 *   <li>{@link #checkPermissions()} each morning: Zerodha's order-margin calculator (read-only) for an intraday (MIS) sell
 *       and buy of each ETF, i.e. whether the short leg is allowed at all.</li>
 *   <li>{@link #fetchNav()} each evening: AMFI's published end-of-day NAVs of exchange-traded schemes (no free intraday
 *       iNAV exists), to compare closing prices with NAV.</li>
 *   <li>{@link #evaluateToday()} after the close: the fixed rules of {@link EtfGapMath} at executable prices.</li>
 * </ul>
 */
@Slf4j
@Service
public class EtfGapRecorder {

    /** Group -> members, anchor first. Fixed 17 Dec 2026 from the 2025-26 delivery data (liquidity, correlation >= 0.97). */
    public static final Map<String, List<String>> GROUPS = new LinkedHashMap<>();

    static {
        GROUPS.put("NIFTY50", List.of("NIFTYBEES", "SETFNIF50", "NIFTYIETF"));
        GROUPS.put("GOLD", List.of("GOLDBEES", "GOLDIETF", "HDFCGOLD", "SETFGOLD", "GOLD1", "TATAGOLD", "AXISGOLD"));
        GROUPS.put("SILVER", List.of("SILVERBEES", "SILVERIETF", "HDFCSILVER", "TATSILV", "SBISILVER", "AXISILVER"));
    }

    static final String INDEX = "NIFTY 50";

    /**
     * MCX basis pairs (added 17 Dec 2026, before any MCX data): the smallest gold and silver futures against the most
     * liquid ETF of the same metal. Contract used on day d: the nearest whose month ends at least {@link #ROLL_DAYS} days
     * after d (GOLDPETAL and SILVERMIC expire near month end), and it must also have been recorded on the baseline day.
     */
    public static final Map<String, String> MCX_PAIRS = new LinkedHashMap<>(Map.of("GOLDPETAL", "GOLDBEES", "SILVERMIC", "SILVERBEES"));
    static final int ROLL_DAYS = 10;
    private LocalDate mcxOn;
    private List<String> mcxSymbols = List.of();
    static final DateTimeFormatter KITE_TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    static final List<String> NAV_URLS = List.of("https://portal.amfiindia.com/spages/NAVAll.txt", "https://www.amfiindia.com/spages/NAVAll.txt");

    private final JdbcTemplate jdbc;
    private final KiteQuoteClient quotes;
    private final ZerodhaSession zerodha;
    private final ObjectMapper json = new ObjectMapper();
    private final RestTemplate http = new RestTemplate();
    private final HttpClient web = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).followRedirects(HttpClient.Redirect.NORMAL).build();

    // Off since 17 Dec 2026: the 2-year candle backtest (scripts/gap_backtest.py) lost money on every pair; code and data kept.
    @Value("${stokr.research.etf-gap.enabled:false}")
    boolean enabled = false;

    public EtfGapRecorder(JdbcTemplate jdbc, KiteQuoteClient quotes, ZerodhaSession zerodha) {
        this.jdbc = jdbc;
        this.quotes = quotes;
        this.zerodha = zerodha;
    }

    public static List<String> symbols() {
        return GROUPS.values().stream().flatMap(List::stream).toList();
    }

    /** All pairs (anchor, member) of every group: "GOLD:GOLDBEES/HDFCGOLD". */
    public static List<String[]> pairs() {
        List<String[]> out = new ArrayList<>();
        GROUPS.forEach((g, m) -> {
            for (int i = 1; i < m.size(); i++) out.add(new String[]{g, m.get(0), m.get(i)});
        });
        return out;
    }

    // ------------------------------------------------------------------ recording

    @Scheduled(cron = "37 * 9-15 * * MON-FRI", zone = "Asia/Kolkata")
    public void record() {
        if (!enabled) return;
        LocalDateTime now = LocalDateTime.now(MarketCalendar.IST);
        LocalTime t = now.toLocalTime();
        if (!MarketCalendar.isTradingDay(now.toLocalDate()) || t.isBefore(LocalTime.of(9, 15)) || t.isAfter(LocalTime.of(15, 30))) return;
        LocalDateTime minute = now.truncatedTo(ChronoUnit.MINUTES);
        if (!zerodha.ready()) {
            health(minute, "etf_quotes", false, 0, 0, symbols().size() + 1, "Zerodha not connected");
            return;
        }
        long t0 = System.currentTimeMillis();
        try {
            List<String> ask = new ArrayList<>(symbols().stream().map(s -> "NSE:" + s).toList());
            ask.add("NSE:" + INDEX);
            ask.addAll(mcxContracts(minute.toLocalDate()));
            Map<String, JsonNode> got = quotes.full(ask);
            LocalDateTime fetched = LocalDateTime.now(MarketCalendar.IST);
            List<Object[]> rows = new ArrayList<>();
            for (String inst : ask) {
                JsonNode q = got.get(inst);
                if (q == null) continue;
                rows.add(row(minute, inst.startsWith("NSE:") ? inst.substring(4) : inst, fetched, q));
            }
            jdbc.batchUpdate("""
                    INSERT INTO etf_quotes (ts, symbol, fetched_at, exch_ts, last_trade_ts, ltp, volume, bid_px, bid_qty, ask_px, ask_qty,
                                            total_buy_qty, total_sell_qty)
                    VALUES (?,?,?,?,?,?,?,?::double precision[],?::bigint[],?::double precision[],?::bigint[],?,?) ON CONFLICT DO NOTHING""", rows);
            health(minute, "etf_quotes", true, (int) (System.currentTimeMillis() - t0), rows.size(), ask.size() - rows.size(), null);
        } catch (Exception e) {
            health(minute, "etf_quotes", false, (int) (System.currentTimeMillis() - t0), 0, symbols().size() + 1, e.getMessage());
        }
    }

    /** "MCX:GOLDPETAL26DECFUT"-style symbols of the two nearest unexpired futures of each MCX_PAIRS base, cached per day. */
    List<String> mcxContracts(LocalDate day) {
        if (day.equals(mcxOn)) return mcxSymbols;
        try {
            String t = zerodha.accessToken();
            if (t == null) return List.of();
            HttpResponse<String> r = web.send(HttpRequest.newBuilder(URI.create("https://api.kite.trade/instruments/MCX"))
                    .header("X-Kite-Version", "3").header("Authorization", "token " + zerodha.apiKey() + ":" + t)
                    .timeout(Duration.ofSeconds(60)).GET().build(), HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() != 200) throw new IllegalStateException("MCX instruments HTTP " + r.statusCode());
            mcxSymbols = nearestFutures(r.body(), day, MCX_PAIRS.keySet(), 2);
        } catch (Exception e) {
            log.warn("MCX contracts unavailable: {}", e.getMessage());
            mcxSymbols = List.of();
        }
        mcxOn = day;
        return mcxSymbols;
    }

    static List<String> nearestFutures(String csv, LocalDate day, Set<String> names, int per) {
        String[] lines = csv.split("\n");
        Map<String, Integer> col = new HashMap<>();
        String[] h = lines[0].trim().split(",");
        for (int i = 0; i < h.length; i++) col.put(h[i].trim(), i);
        Map<String, TreeMap<String, String>> byName = new HashMap<>();
        for (int n = 1; n < lines.length; n++) {
            String[] f = lines[n].trim().split(",", -1);
            if (f.length < h.length || !"FUT".equals(f[col.get("instrument_type")])) continue;
            String name = f[col.get("name")].replace("\"", "");
            String exp = f[col.get("expiry")];
            if (!names.contains(name) || exp.isBlank() || LocalDate.parse(exp).isBefore(day)) continue;
            byName.computeIfAbsent(name, k -> new TreeMap<>()).put(exp, "MCX:" + f[col.get("tradingsymbol")]);
        }
        List<String> out = new ArrayList<>();
        byName.values().forEach(m -> m.values().stream().limit(per).forEach(out::add));
        return out;
    }

    /** Month end of an MCX contract symbol like GOLDPETAL26DECFUT (YY + MON), or null. */
    static LocalDate contractMonthEnd(String symbol) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(\\d{2})(JAN|FEB|MAR|APR|MAY|JUN|JUL|AUG|SEP|OCT|NOV|DEC)FUT$").matcher(symbol);
        if (!m.find()) return null;
        int mon = List.of("JAN", "FEB", "MAR", "APR", "MAY", "JUN", "JUL", "AUG", "SEP", "OCT", "NOV", "DEC").indexOf(m.group(2)) + 1;
        return java.time.YearMonth.of(2000 + Integer.parseInt(m.group(1)), mon).atEndOfMonth();
    }

    /** The MCX contract to pair on {@code day}: nearest month ending >= ROLL_DAYS later, recorded on both days. */
    static String mcxContractFor(String base, LocalDate day, Set<String> today, Set<String> before) {
        return today.stream().filter(s -> s.startsWith("MCX:" + base) && before.contains(s))
                .filter(s -> contractMonthEnd(s) != null && !contractMonthEnd(s).isBefore(day.plusDays(ROLL_DAYS)))
                .min(Comparator.comparing(EtfGapRecorder::contractMonthEnd)).orElse(null);
    }

    static Object[] row(LocalDateTime minute, String symbol, LocalDateTime fetched, JsonNode q) {
        JsonNode buy = q.path("depth").path("buy"), sell = q.path("depth").path("sell");
        return new Object[]{Timestamp.valueOf(minute), symbol, Timestamp.valueOf(fetched), ts(q.path("timestamp").asText(null)),
                ts(q.path("last_trade_time").asText(null)), q.path("last_price").asDouble(), q.path("volume").asLong(),
                arr(buy, "price"), arr(buy, "quantity"), arr(sell, "price"), arr(sell, "quantity"),
                q.path("buy_quantity").asLong(), q.path("sell_quantity").asLong()};
    }

    static Timestamp ts(String s) {
        if (s == null || s.isBlank() || s.equals("null")) return null;
        try {
            return Timestamp.valueOf(LocalDateTime.parse(s.length() > 19 ? s.substring(0, 19) : s, KITE_TS));
        } catch (Exception e) {
            return null;
        }
    }

    static String arr(JsonNode levels, String field) {
        List<String> v = new ArrayList<>();
        if (levels.isArray()) for (JsonNode l : levels) v.add(l.path(field).asText("0"));
        return "{" + String.join(",", v) + "}";
    }

    void health(LocalDateTime ts, String recorder, boolean ok, int ms, int items, int missing, String error) {
        try {
            jdbc.update("INSERT INTO research_health (ts, recorder, ok, ms, items, missing, error) VALUES (?,?,?,?,?,?,?) ON CONFLICT DO NOTHING",
                    Timestamp.valueOf(ts), recorder, ok, ms, items, missing, error == null ? null : error.substring(0, Math.min(500, error.length())));
        } catch (Exception e) {
            log.warn("research health write failed: {}", e.getMessage());
        }
    }

    // ------------------------------------------------------------------ broker permission (read-only margin calculator)

    @Scheduled(cron = "0 21 9 * * MON-FRI", zone = "Asia/Kolkata")
    public void scheduledChecks() {
        if (enabled && MarketCalendar.isTradingDay(LocalDate.now(MarketCalendar.IST)) && zerodha.ready()) checkPermissions();
    }

    /**
     * POST /margins/orders (computes margin, places nothing) for an MIS sell and buy of 1 unit of each ETF and 1 lot of
     * each recorded MCX contract. A pair counts as tradable only if its short leg passed this check that day.
     */
    public List<Map<String, Object>> checkPermissions() {
        LocalDate day = LocalDate.now(MarketCalendar.IST);
        List<Map<String, Object>> out = new ArrayList<>();
        List<String> check = new ArrayList<>(symbols());
        check.addAll(mcxContracts(day));   // "MCX:..." — 1 lot, MIS (intraday, like the forced 15:19 exit)
        for (String s : check) {
            for (String side : List.of("SELL", "BUY")) {
                Map<String, Object> r = new LinkedHashMap<>();
                r.put("symbol", s);
                r.put("side", side);
                boolean ok;
                Double margin = null, leverage = null;
                String detail;
                try {
                    JsonNode d = orderMargin(s, side, "MIS");
                    margin = d.path("total").asDouble();
                    leverage = d.has("leverage") ? d.path("leverage").asDouble() : null;
                    ok = margin > 0;
                    detail = d.toString();
                } catch (HttpStatusCodeException e) {
                    ok = false;
                    detail = e.getStatusCode().value() + " " + e.getResponseBodyAsString();
                } catch (Exception e) {
                    ok = false;
                    detail = e.getMessage();
                }
                if (detail != null && detail.length() > 800) detail = detail.substring(0, 800);
                jdbc.update("""
                        INSERT INTO etf_checks (day, symbol, product, side, ok, margin, leverage, detail) VALUES (?,?,?,?,?,?,?,?)
                        ON CONFLICT (day, symbol, product, side) DO UPDATE SET ok=EXCLUDED.ok, margin=EXCLUDED.margin,
                        leverage=EXCLUDED.leverage, detail=EXCLUDED.detail""", Date.valueOf(day), s, "MIS", side, ok, margin, leverage, detail);
                r.put("ok", ok);
                r.put("margin", margin);
                r.put("leverage", leverage);
                out.add(r);
            }
        }
        return out;
    }

    private JsonNode orderMargin(String symbol, String side, String product) throws Exception {
        String token = zerodha.accessToken();
        if (token == null) throw new IllegalStateException("Zerodha is not connected");
        Map<String, Object> o = new LinkedHashMap<>();
        boolean mcx = symbol.startsWith("MCX:");
        o.put("exchange", mcx ? "MCX" : "NSE");
        o.put("tradingsymbol", mcx ? symbol.substring(4) : symbol);
        o.put("transaction_type", side);
        o.put("variety", "regular");
        o.put("product", product);
        o.put("order_type", "MARKET");
        o.put("quantity", 1);
        o.put("price", 0);
        o.put("trigger_price", 0);
        HttpHeaders h = new HttpHeaders();
        h.set("X-Kite-Version", "3");
        h.set("Authorization", "token " + zerodha.apiKey() + ":" + token);
        h.setContentType(MediaType.APPLICATION_JSON);
        String res = http.exchange(URI.create("https://api.kite.trade/margins/orders"), HttpMethod.POST,
                new HttpEntity<>(json.writeValueAsString(List.of(o)), h), String.class).getBody();
        return json.readTree(res).path("data").path(0);
    }

    // ------------------------------------------------------------------ NAV (AMFI, end of day)

    @Scheduled(cron = "0 30 22 * * *", zone = "Asia/Kolkata")
    public void scheduledNav() {
        if (enabled) fetchNav();
    }

    public Map<String, Object> fetchNav() {
        LocalDateTime now = LocalDateTime.now(MarketCalendar.IST).truncatedTo(ChronoUnit.MINUTES);
        long t0 = System.currentTimeMillis();
        try {
            String body = null;
            List<String> errors = new ArrayList<>();
            for (String url : NAV_URLS) {
                try {
                    HttpResponse<String> r = web.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(60))
                            .header("User-Agent", "Mozilla/5.0").GET().build(), HttpResponse.BodyHandlers.ofString());
                    if (r.statusCode() == 200) {
                        body = r.body();
                        break;
                    }
                    errors.add(url + " HTTP " + r.statusCode());
                } catch (Exception e) {
                    errors.add(url + " " + e.getMessage());
                }
            }
            if (body == null) throw new IllegalStateException(String.join("; ", errors));
            List<Object[]> rows = parseNav(body);
            if (rows.isEmpty()) {
                String sample = body.length() > 300 ? body.substring(0, 300) : body;
                throw new IllegalStateException("no ETF rows parsed from " + body.length() + " chars: " + sample.replaceAll("\\s+", " "));
            }
            jdbc.batchUpdate("INSERT INTO etf_nav (nav_date, scheme_code, isin, name, nav) VALUES (?,?,?,?,?) ON CONFLICT DO NOTHING", rows);
            health(now, "etf_nav", true, (int) (System.currentTimeMillis() - t0), rows.size(), 0, null);
            return Map.of("rows", rows.size());
        } catch (Exception e) {
            health(now, "etf_nav", false, (int) (System.currentTimeMillis() - t0), 0, 0, e.getMessage());
            return Map.of("error", String.valueOf(e.getMessage()));
        }
    }

    /**
     * AMFI NAVAll.txt, ';'-separated. Column positions are read from the header line ("Scheme Code;...;Scheme Name;
     * [Plan;Option;]Net Asset Value;Date"), since AMFI has changed the layout before. Keeps exchange-traded schemes.
     */
    static List<Object[]> parseNav(String body) {
        DateTimeFormatter f = DateTimeFormatter.ofPattern("dd-MMM-yyyy", Locale.ENGLISH);
        List<Object[]> out = new ArrayList<>();
        int code = 0, isin = 1, name = 3, nav = 4, date = 5, width = 6;
        for (String line : body.split("\n")) {
            String[] p = line.trim().split(";", -1);
            if (p.length >= 6 && p[0].trim().equalsIgnoreCase("Scheme Code")) {
                for (int i = 0; i < p.length; i++) {
                    String h = p[i].trim().toLowerCase(Locale.ROOT);
                    if (h.equals("scheme name")) name = i;
                    else if (h.equals("net asset value")) nav = i;
                    else if (h.equals("date")) date = i;
                    else if (h.startsWith("isin div payout")) isin = i;
                }
                width = p.length;
                continue;
            }
            if (p.length < width) continue;
            String nm = p[name].trim(), up = nm.toUpperCase(Locale.ROOT);
            if (!(up.contains("ETF") || up.contains("BEES") || up.contains("EXCHANGE TRADED"))) continue;
            try {
                double v = Double.parseDouble(p[nav].trim());
                LocalDate d = LocalDate.parse(p[date].trim(), f);
                out.add(new Object[]{Date.valueOf(d), p[code].trim(), p[isin].trim(), nm, v});
            } catch (Exception ignored) {
                // section headings, "N.A." NAVs
            }
        }
        return out;
    }

    // ------------------------------------------------------------------ evaluation

    @Scheduled(cron = "0 40 15 * * MON-FRI", zone = "Asia/Kolkata")
    public void evaluateToday() {
        LocalDate d = LocalDate.now(MarketCalendar.IST);
        if (enabled && MarketCalendar.isTradingDay(d)) evaluate(d);
    }

    public List<Map<String, Object>> evaluateRange(LocalDate from, LocalDate to) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (LocalDate d = from; !d.isAfter(to); d = d.plusDays(1)) if (MarketCalendar.isTradingDay(d)) out.add(evaluate(d));
        return out;
    }

    public Map<String, Object> evaluate(LocalDate day) {
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("day", day.toString());
        LocalDate prev = jdbc.query("SELECT max(ts)::date FROM etf_quotes WHERE ts < ?", (rs, i) -> rs.getDate(1),
                Timestamp.valueOf(day.atStartOfDay())).stream().filter(Objects::nonNull).map(Date::toLocalDate).findFirst().orElse(null);
        Map<String, Map<LocalDateTime, Book>> today = books(day);
        Map<String, Map<LocalDateTime, Book>> before = prev == null ? Map.of() : books(prev);
        Set<String> shortable = new HashSet<>(jdbc.queryForList("SELECT symbol FROM etf_checks WHERE day=? AND product='MIS' AND side='SELL' AND ok",
                String.class, Date.valueOf(day)));
        boolean checked = Boolean.TRUE.equals(jdbc.queryForObject("SELECT count(*) > 0 FROM etf_checks WHERE day=?", Boolean.class, Date.valueOf(day)));
        int events = 0, traded = 0;
        Map<String, Object> carry = new LinkedHashMap<>();
        List<String[]> all = new ArrayList<>(pairs());
        MCX_PAIRS.forEach((base, etf) -> {
            String c = mcxContractFor(base, day, today.keySet(), before.keySet());
            if (c != null) all.add(new String[]{"MCX_" + base, c, etf});
        });
        for (String[] p : all) {
            String pair = p[0] + ":" + p[1] + "/" + p[2];
            double beta = EtfGapMath.baseline(aligned(before, p[1], p[2]));
            if (p[1].startsWith("MCX:") && prev != null && !Double.isNaN(beta)) {
                // roll the ETF/future baseline forward by ordinary basis decay (carry implied by the next contract)
                String near = p[1], base = p[0].substring(4);
                String far = before.keySet().stream().filter(s -> s.startsWith("MCX:" + base) && contractMonthEnd(s) != null
                        && contractMonthEnd(s).isAfter(contractMonthEnd(near))).min(Comparator.comparing(EtfGapRecorder::contractMonthEnd)).orElse(null);
                double rate = far == null ? EtfGapMath.DEFAULT_CARRY : EtfGapMath.impliedCarry(EtfGapMath.baseline(aligned(before, near, far)),
                        java.time.temporal.ChronoUnit.DAYS.between(contractMonthEnd(near), contractMonthEnd(far)));
                long days = java.time.temporal.ChronoUnit.DAYS.between(prev, day);
                beta = EtfGapMath.carryAdjust(beta, rate, days);
                carry.put(p[0], Map.of("contract", near, "annualCarry", Math.round(rate * 1e4) / 1e4, "days", days));
            }
            EtfGapMath.Venue vb = "NIFTY50".equals(p[0]) ? EtfGapMath.Venue.EQUITY_ETF : EtfGapMath.Venue.COMMODITY_ETF;
            EtfGapMath.Venue va = p[1].startsWith("MCX:") ? EtfGapMath.Venue.MCX_FUT : vb;
            List<Event> ev = EtfGapMath.day(aligned(today, p[1], p[2]), beta, va, vb);
            jdbc.update("DELETE FROM etf_gap_events WHERE day=? AND pair=?", Date.valueOf(day), pair);
            for (Event e : ev) {
                String shortLeg = "LONG_B".equals(e.side()) ? p[1] : p[2];
                Boolean sh = checked ? shortable.contains(shortLeg) : null;
                jdbc.update("""
                        INSERT INTO etf_gap_events (day, pair, signal_ts, side, edge_bps, status, reason, entry_ts, exit_ts, qty_a, qty_b,
                          entry_a, entry_b, exit_a, exit_b, gross, charges, net, leg_move_bps, exit_reason, shortable, flags)
                        VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?) ON CONFLICT DO NOTHING""",
                        Date.valueOf(day), pair, Timestamp.valueOf(e.signal()), e.side(), e.edgeBps(), e.status(), e.reason(),
                        e.entry() == null ? null : Timestamp.valueOf(e.entry()), e.exit() == null ? null : Timestamp.valueOf(e.exit()),
                        e.qa(), e.qb(), e.entryA(), e.entryB(), e.exitA(), e.exitB(), e.gross(), e.charges(), e.net(), e.legMoveBps(),
                        e.exitReason(), sh, e.flags());
                events++;
                if ("TRADED".equals(e.status())) traded++;
            }
        }
        res.put("baselineDay", prev == null ? null : prev.toString());
        res.put("mcxCarry", carry);
        res.put("signals", events);
        res.put("traded", traded);
        return res;
    }

    private Map<String, Map<LocalDateTime, Book>> books(LocalDate day) {
        Map<String, Map<LocalDateTime, Book>> out = new HashMap<>();
        jdbc.query("SELECT * FROM etf_quotes WHERE ts >= ? AND ts < ? ORDER BY ts", rs -> {
            Book b = book(rs);
            out.computeIfAbsent(rs.getString("symbol"), k -> new HashMap<>()).put(b.minute(), b);
        }, Timestamp.valueOf(day.atStartOfDay()), Timestamp.valueOf(day.plusDays(1).atStartOfDay()));
        return out;
    }

    static Book book(ResultSet rs) throws SQLException {
        return new Book(rs.getTimestamp("ts").toLocalDateTime(), rs.getTimestamp("fetched_at").toLocalDateTime(),
                local(rs.getTimestamp("exch_ts")), local(rs.getTimestamp("last_trade_ts")),
                doubles(rs.getArray("bid_px")), longs(rs.getArray("bid_qty")), doubles(rs.getArray("ask_px")), longs(rs.getArray("ask_qty")));
    }

    private static LocalDateTime local(Timestamp t) {
        return t == null ? null : t.toLocalDateTime();
    }

    private static double[] doubles(Array a) throws SQLException {
        if (a == null) return new double[0];
        Object[] o = (Object[]) a.getArray();
        double[] d = new double[o.length];
        for (int i = 0; i < o.length; i++) d[i] = o[i] == null ? 0 : ((Number) o[i]).doubleValue();
        return d;
    }

    private static long[] longs(Array a) throws SQLException {
        if (a == null) return new long[0];
        Object[] o = (Object[]) a.getArray();
        long[] d = new long[o.length];
        for (int i = 0; i < o.length; i++) d[i] = o[i] == null ? 0 : ((Number) o[i]).longValue();
        return d;
    }

    /** [A, B] per minute over the union of minutes either was recorded in, ordered. */
    static List<Book[]> aligned(Map<String, Map<LocalDateTime, Book>> m, String a, String b) {
        Map<LocalDateTime, Book> ma = m.getOrDefault(a, Map.of()), mb = m.getOrDefault(b, Map.of());
        TreeSet<LocalDateTime> ts = new TreeSet<>(ma.keySet());
        ts.addAll(mb.keySet());
        List<Book[]> out = new ArrayList<>();
        for (LocalDateTime t : ts) out.add(new Book[]{ma.get(t), mb.get(t)});
        return out;
    }

    // ------------------------------------------------------------------ report

    public Map<String, Object> report() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("mode", "RECORD ONLY - nothing is ordered; rules fixed 17 Dec 2026");
        int days = Optional.ofNullable(jdbc.queryForObject("SELECT count(DISTINCT ts::date) FROM etf_quotes", Integer.class)).orElse(0);
        out.put("recordedDays", days);
        List<Map<String, Object>> ev = jdbc.queryForList("SELECT * FROM etf_gap_events ORDER BY day, pair, signal_ts");
        Map<String, Object> groups = new LinkedHashMap<>();
        List<String> names = new ArrayList<>(GROUPS.keySet());
        names.add("MCX_GOLDPETAL");
        names.add("MCX_SILVERMIC");
        names.add("ALL");
        for (String g : names) {
            List<Map<String, Object>> e = ev.stream().filter(r -> g.equals("ALL") || ((String) r.get("pair")).startsWith(g + ":")).toList();
            List<Map<String, Object>> tr = e.stream().filter(r -> "TRADED".equals(r.get("status")) && Boolean.TRUE.equals(r.get("shortable"))).toList();
            int stale = (int) e.stream().filter(r -> "STALE".equals(r.get("status")) || "ASYNC".equals(r.get("status"))).count();
            int fillable = (int) e.stream().filter(r -> "TRADED".equals(r.get("status"))).count();
            Map<String, Object> v = EtfGapMath.verdict(tr.stream().map(r -> ((Date) r.get("day")).toLocalDate()).toList(),
                    tr.stream().map(r -> ((Number) r.get("net")).doubleValue()).toList(), e.size(), fillable, stale, days);
            v.put("byStatus", e.stream().collect(Collectors.groupingBy(r -> (String) r.get("status"), TreeMap::new, Collectors.counting())));
            v.put("tradedButShortNotAllowed", e.stream().filter(r -> "TRADED".equals(r.get("status")) && Boolean.FALSE.equals(r.get("shortable"))).count());
            v.put("tradedPermissionUnknown", e.stream().filter(r -> "TRADED".equals(r.get("status")) && r.get("shortable") == null).count());
            groups.put(g, v);
        }
        out.put("groups", groups);
        out.put("byPair", jdbc.queryForList("""
                SELECT pair, count(*) FILTER (WHERE status='TRADED') AS trades, round(sum(net) FILTER (WHERE status='TRADED')::numeric, 0) AS net,
                       round(avg(net) FILTER (WHERE status='TRADED')::numeric, 0) AS mean_net, round(min(net) FILTER (WHERE status='TRADED')::numeric, 0) AS worst,
                       round(avg(edge_bps)::numeric, 1) AS mean_signal_edge_bps, round(avg(leg_move_bps) FILTER (WHERE status='TRADED')::numeric, 1) AS leg_move_bps,
                       count(*) FILTER (WHERE status IN ('STALE','ASYNC')) AS stale, count(*) FILTER (WHERE status='NOT_FILLABLE') AS not_fillable,
                       bool_and(shortable) AS short_ok
                FROM etf_gap_events GROUP BY pair ORDER BY pair"""));
        // broker margin of both legs of each simulated trade (MIS, that day's read-only margin check), against the Rs 2 lakh limit
        out.put("capitalByPair", jdbc.queryForList("""
                SELECT pair, count(*) AS trades, round(avg(cap)::numeric, 0) AS avg_margin, round(max(cap)::numeric, 0) AS max_margin,
                       bool_and(cap <= 200000) AS fits_2_lakh, count(*) FILTER (WHERE cap IS NULL) AS margin_unknown
                FROM (SELECT e.pair, e.qty_a * ca.margin + e.qty_b * cb.margin AS cap
                      FROM etf_gap_events e
                      LEFT JOIN etf_checks ca ON ca.day = e.day AND ca.product = 'MIS' AND ca.ok
                           AND ca.symbol = split_part(substr(e.pair, strpos(e.pair, ':') + 1), '/', 1)
                           AND ca.side = CASE WHEN e.side = 'LONG_B' THEN 'SELL' ELSE 'BUY' END
                      LEFT JOIN etf_checks cb ON cb.day = e.day AND cb.product = 'MIS' AND cb.ok
                           AND cb.symbol = split_part(substr(e.pair, strpos(e.pair, ':') + 1), '/', 2)
                           AND cb.side = CASE WHEN e.side = 'LONG_B' THEN 'BUY' ELSE 'SELL' END
                      WHERE e.status = 'TRADED') x
                GROUP BY pair ORDER BY pair"""));
        out.put("permissions", jdbc.queryForList("""
                SELECT symbol, side, ok, margin, leverage FROM etf_checks WHERE day = (SELECT max(day) FROM etf_checks) ORDER BY symbol, side"""));
        out.put("minutesPerDay", jdbc.queryForList("""
                SELECT ts::date AS day, symbol, count(*) AS minutes, count(*) FILTER (WHERE exch_ts IS NULL OR fetched_at - exch_ts > interval '10 seconds') AS old_quotes
                FROM etf_quotes WHERE ts >= now() - interval '10 days' GROUP BY 1,2 HAVING count(*) < 370 ORDER BY 1,2"""));
        out.put("health", jdbc.queryForList("""
                SELECT recorder, ts::date AS day, count(*) AS runs, count(*) FILTER (WHERE NOT ok) AS failures,
                       percentile_cont(0.5) WITHIN GROUP (ORDER BY ms) AS ms_p50, percentile_cont(0.95) WITHIN GROUP (ORDER BY ms) AS ms_p95,
                       max(ms) AS ms_max, sum(missing) AS missing_items, max(error) AS last_error
                FROM research_health WHERE ts >= now() - interval '10 days' GROUP BY 1,2 ORDER BY 2,1"""));
        out.put("otherCollection", jdbc.queryForList("""
                SELECT d AS day,
                  (SELECT count(DISTINCT ts) FROM session_quotes WHERE ts >= d AND ts < d + 1) AS session_quote_minutes,
                  (SELECT count(DISTINCT ts) FROM option_quote_snapshots WHERE ts >= d AND ts < d + 1) AS option_snapshot_minutes,
                  (SELECT count(*) FROM market_bars WHERE symbol='NIFTY_50' AND timeframe='minute' AND ts >= d AND ts < d + 1) AS nifty_minute_bars
                FROM generate_series(current_date - 10, current_date, interval '1 day') AS g(d0), LATERAL (SELECT d0::date AS d) x
                ORDER BY 1"""));
        out.put("navRows", jdbc.queryForObject("SELECT count(*) FROM etf_nav", Integer.class));
        return out;
    }
}
