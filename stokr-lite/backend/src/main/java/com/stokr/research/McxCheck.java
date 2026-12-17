package com.stokr.research;

import com.fasterxml.jackson.databind.JsonNode;
import com.stokr.core.data.KiteQuoteClient;
import com.stokr.zerodha.ZerodhaSession;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalDate;
import java.util.*;

/**
 * Read-only check of MCX access through our Zerodha connection: which exchanges the account has enabled (from the Kite
 * profile; no personal fields are returned), whether the MCX instrument list downloads, and whether quotes for the
 * nearest gold/silver futures come back with live depth. Places nothing.
 */
@RestController
@RequiredArgsConstructor
public class McxCheck {

    private final ZerodhaSession zerodha;
    private final KiteQuoteClient quotes;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).build();
    private final com.fasterxml.jackson.databind.ObjectMapper json = new com.fasterxml.jackson.databind.ObjectMapper();

    @GetMapping("/api/admin/research/mcx-check")
    public Map<String, Object> check() {
        Map<String, Object> out = new LinkedHashMap<>();
        if (!zerodha.ready()) {
            out.put("error", "Zerodha not connected");
            return out;
        }
        try {
            JsonNode p = json.readTree(get("https://api.kite.trade/user/profile")).path("data");
            out.put("accountExchanges", p.path("exchanges"));
            out.put("accountProducts", p.path("products"));
            boolean mcx = false;
            for (JsonNode e : p.path("exchanges")) mcx |= "MCX".equals(e.asText());
            out.put("mcxEnabledOnAccount", mcx);
        } catch (Exception e) {
            out.put("profileError", e.getMessage());
        }
        List<String> wanted = new ArrayList<>();
        try {
            String csv = get("https://api.kite.trade/instruments/MCX");
            String[] lines = csv.split("\n");
            out.put("mcxInstruments", Math.max(0, lines.length - 1));
            Map<String, Integer> col = new HashMap<>();
            String[] h = lines[0].trim().split(",");
            for (int i = 0; i < h.length; i++) col.put(h[i].trim(), i);
            Map<String, String[]> nearest = new TreeMap<>();
            LocalDate today = LocalDate.now(com.stokr.marketdata.MarketCalendar.IST);
            for (int n = 1; n < lines.length; n++) {
                String[] f = lines[n].trim().split(",", -1);
                if (f.length < h.length || !"FUT".equals(f[col.get("instrument_type")])) continue;
                String name = f[col.get("name")].replace("\"", "");
                if (!Set.of("GOLD", "GOLDM", "GOLDPETAL", "SILVER", "SILVERM", "SILVERMIC").contains(name)) continue;
                String exp = f[col.get("expiry")];
                if (exp.isBlank() || LocalDate.parse(exp).isBefore(today)) continue;
                String[] cur = nearest.get(name);
                if (cur == null || exp.compareTo(cur[1]) < 0) nearest.put(name, new String[]{f[col.get("tradingsymbol")], exp, f[col.get("lot_size")]});
            }
            List<Map<String, Object>> fut = new ArrayList<>();
            nearest.forEach((k, v) -> {
                wanted.add("MCX:" + v[0]);
                fut.add(Map.of("name", k, "symbol", v[0], "expiry", v[1], "lot", v[2]));
            });
            out.put("nearestFutures", fut);
        } catch (Exception e) {
            out.put("instrumentsError", e.getMessage());
        }
        if (!wanted.isEmpty()) {
            try {
                Map<String, JsonNode> q = quotes.full(wanted);
                List<Map<String, Object>> got = new ArrayList<>();
                for (String w : wanted) {
                    JsonNode n = q.get(w);
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("symbol", w);
                    m.put("returned", n != null);
                    if (n != null) {
                        m.put("ltp", n.path("last_price").asDouble());
                        m.put("timestamp", n.path("timestamp").asText());
                        m.put("lastTrade", n.path("last_trade_time").asText());
                        m.put("bid", n.path("depth").path("buy").path(0).path("price").asDouble());
                        m.put("ask", n.path("depth").path("sell").path(0).path("price").asDouble());
                        m.put("volume", n.path("volume").asLong());
                    }
                    got.add(m);
                }
                out.put("quotes", got);
            } catch (Exception e) {
                out.put("quoteError", e.getMessage());
            }
        }
        return out;
    }

    private String get(String url) throws Exception {
        String t = zerodha.accessToken();
        if (t == null) throw new IllegalStateException("Zerodha is not connected");
        HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(url)).header("X-Kite-Version", "3")
                .header("Authorization", "token " + zerodha.apiKey() + ":" + t).timeout(Duration.ofSeconds(60)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        if (r.statusCode() != 200) throw new IllegalStateException("HTTP " + r.statusCode() + " " + r.body().substring(0, Math.min(200, r.body().length())));
        return r.body();
    }
}
