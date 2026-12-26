package com.stokr.flow;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stokr.marketdata.MarketCalendar;
import com.stokr.zerodha.ZerodhaSession;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Data the order-flow book reads besides the live stream: Kite minute candles with open interest (for the previous
 * day's levels and the backtest), and the option-chain open interest walls from the snapshots the core engine records.
 * Read-only.
 */
@Component
@RequiredArgsConstructor
public class FlowHistory {

    private static final DateTimeFormatter PARAM = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final ZerodhaSession zerodha;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).build();

    /** Minute bars (with OI) of one instrument for [from, to], grouped by day, with the buy/sell split estimated from candles. */
    public TreeMap<LocalDate, List<FlowMath.Bar>> minuteBars(long token, LocalDate from, LocalDate to) throws Exception {
        List<LocalDateTime> ts = new ArrayList<>();
        List<double[]> rows = new ArrayList<>();
        for (LocalDate start = from; !start.isAfter(to); start = start.plusDays(55)) {
            LocalDate end = start.plusDays(54).isAfter(to) ? to : start.plusDays(54);
            String url = "https://api.kite.trade/instruments/historical/" + token + "/minute?oi=1&from="
                    + start.atStartOfDay().format(PARAM).replace(" ", "%20") + "&to=" + end.atTime(23, 59, 59).format(PARAM).replace(" ", "%20");
            parse(get(url), ts, rows);
            Thread.sleep(400);
        }
        List<FlowMath.Bar> bars = FlowMath.fromCandles(ts, rows);
        TreeMap<LocalDate, List<FlowMath.Bar>> days = new TreeMap<>();
        for (FlowMath.Bar b : bars) {
            java.time.LocalTime t = b.ts().toLocalTime();
            if (t.isBefore(MarketCalendar.OPEN) || !t.isBefore(MarketCalendar.CLOSE)) continue;
            days.computeIfAbsent(b.ts().toLocalDate(), d -> new ArrayList<>()).add(b);
        }
        return days;
    }

    private String get(String url) throws Exception {
        String token = zerodha.accessToken();
        if (token == null) throw new IllegalStateException("Zerodha is not connected");
        HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(url)).header("X-Kite-Version", "3")
                .header("Authorization", "token " + zerodha.apiKey() + ":" + token).timeout(Duration.ofSeconds(60)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        if (r.statusCode() != 200) throw new IllegalStateException("Kite historical HTTP " + r.statusCode());
        return r.body();
    }

    void parse(String body, List<LocalDateTime> ts, List<double[]> rows) throws Exception {
        for (JsonNode c : json.readTree(body).path("data").path("candles")) {
            String raw = c.get(0).asText();
            String s = raw.length() > 5 && (raw.charAt(raw.length() - 5) == '+' || raw.charAt(raw.length() - 5) == '-')
                    ? raw.substring(0, raw.length() - 2) + ":" + raw.substring(raw.length() - 2) : raw;
            ts.add(OffsetDateTime.parse(s).atZoneSameInstant(MarketCalendar.IST).toLocalDateTime());
            rows.add(new double[]{c.get(1).asDouble(), c.get(2).asDouble(), c.get(3).asDouble(), c.get(4).asDouble(),
                    c.size() > 5 ? c.get(5).asDouble() : 0, c.size() > 6 ? c.get(6).asDouble() : 0});
        }
    }

    /**
     * Option open-interest walls at the close of {@code day} (the last recorded snapshot, nearest expiry after it): the
     * strike with the most put OI (demand) and the most call OI (supply), moved into futures terms by that day's closing
     * basis (future close minus index close). Empty when the snapshots or the index close are missing.
     */
    public List<FlowStrategy.Level> oiWalls(String underlying, LocalDate day, double futureClose) {
        List<FlowStrategy.Level> out = new ArrayList<>();
        if (!"NIFTY".equals(underlying) || futureClose <= 0) return out;
        try {
            List<Map<String, Object>> last = jdbc.queryForList("""
                    SELECT max(ts) AS ts FROM option_quote_snapshots WHERE underlying = ? AND ts >= ? AND ts < ?""",
                    underlying, day.atStartOfDay(), day.plusDays(1).atStartOfDay());
            Object t = last.isEmpty() ? null : last.get(0).get("ts");
            if (t == null) return out;
            List<Map<String, Object>> rows = jdbc.queryForList("""
                    SELECT strike, option_type, oi FROM option_quote_snapshots
                    WHERE underlying = ? AND ts = ? AND expiry = (SELECT min(expiry) FROM option_quote_snapshots WHERE underlying = ? AND ts = ? AND expiry > ?)""",
                    underlying, t, underlying, t, java.sql.Date.valueOf(day));
            Map<String, double[]> best = new HashMap<>();   // type -> {strike, oi}
            for (Map<String, Object> r : rows) {
                String type = String.valueOf(r.get("option_type"));
                if (r.get("oi") == null || r.get("strike") == null) continue;
                double oi = ((Number) r.get("oi")).doubleValue(), k = ((Number) r.get("strike")).doubleValue();
                double[] b = best.get(type);
                if (b == null || oi > b[1]) best.put(type, new double[]{k, oi});
            }
            Double spot = indexClose(day);
            if (spot == null) return out;
            double basis = futureClose - spot;
            if (best.containsKey("PE")) out.add(new FlowStrategy.Level("PUT_OI", best.get("PE")[0] + basis));
            if (best.containsKey("CE")) out.add(new FlowStrategy.Level("CALL_OI", best.get("CE")[0] + basis));
        } catch (Exception ignored) {
            // optional levels: trade without them
        }
        return out;
    }

    /** NIFTY 50's last recorded minute close on {@code day}. */
    Double indexClose(LocalDate day) {
        List<Double> c = jdbc.queryForList("""
                SELECT close FROM market_bars WHERE symbol = 'NIFTY_50' AND timeframe = 'minute' AND ts >= ? AND ts < ?
                ORDER BY ts DESC LIMIT 1""", Double.class, day.atStartOfDay(), day.plusDays(1).atStartOfDay());
        return c.isEmpty() ? null : c.get(0);
    }
}
