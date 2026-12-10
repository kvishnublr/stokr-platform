package com.stokr.mispricing;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stokr.zerodha.ZerodhaSession;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestTemplate;

import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** The real account's positions from Zerodha (read-only: GET /portfolio/positions places nothing). */
@Component
@RequiredArgsConstructor
public class KitePositions {

    private final ZerodhaSession zerodha;
    private final ObjectMapper json;
    private final RestTemplate http = new RestTemplate();

    /** Net positions of the day (open and closed today), F&O and equity. */
    public List<Map<String, Object>> net() throws Exception {
        String token = zerodha.accessToken();
        if (token == null) throw new IllegalStateException("Zerodha is not connected");
        HttpHeaders h = new HttpHeaders();
        h.set("X-Kite-Version", "3");
        h.set("Authorization", "token " + zerodha.apiKey() + ":" + token);
        String res = http.exchange(URI.create("https://api.kite.trade/portfolio/positions"), HttpMethod.GET, new HttpEntity<>(h), String.class).getBody();
        List<Map<String, Object>> out = new ArrayList<>();
        for (JsonNode p : json.readTree(res).path("data").path("net")) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("symbol", p.path("tradingsymbol").asText());
            m.put("exchange", p.path("exchange").asText());
            m.put("product", p.path("product").asText());
            m.put("quantity", p.path("quantity").asInt());
            m.put("averagePrice", p.path("average_price").asDouble());
            m.put("lastPrice", p.path("last_price").asDouble());
            m.put("pnl", p.path("pnl").asDouble());
            m.put("m2m", p.path("m2m").asDouble());
            m.put("buyQty", p.path("buy_quantity").asInt());
            m.put("sellQty", p.path("sell_quantity").asInt());
            out.add(m);
        }
        return out;
    }
}
