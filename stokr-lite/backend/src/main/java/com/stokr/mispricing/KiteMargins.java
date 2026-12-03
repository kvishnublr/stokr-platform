package com.stokr.mispricing;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stokr.zerodha.ZerodhaSession;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestTemplate;

import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Zerodha's own margin calculator for a basket (read-only: POST /margins/basket places nothing). */
@Component
@RequiredArgsConstructor
public class KiteMargins {

    public record Order(String symbol, boolean buy, int qty) {
    }

    private final ZerodhaSession zerodha;
    private final ObjectMapper json;
    private final RestTemplate http = new RestTemplate();

    /** Returns initial (sum of legs) and final (after hedge benefit) margin in rupees. */
    public Map<String, Object> basket(List<Order> orders) throws Exception {
        String token = zerodha.accessToken();
        if (token == null) throw new IllegalStateException("Zerodha is not connected");
        List<Map<String, Object>> body = new ArrayList<>();
        for (Order o : orders) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("exchange", "NFO");
            m.put("tradingsymbol", o.symbol());
            m.put("transaction_type", o.buy() ? "BUY" : "SELL");
            m.put("variety", "regular");
            m.put("product", "NRML");
            m.put("order_type", "MARKET");
            m.put("quantity", o.qty());
            m.put("price", 0);
            m.put("trigger_price", 0);
            body.add(m);
        }
        HttpHeaders h = new HttpHeaders();
        h.set("X-Kite-Version", "3");
        h.set("Authorization", "token " + zerodha.apiKey() + ":" + token);
        h.setContentType(MediaType.APPLICATION_JSON);
        String res = http.exchange(URI.create("https://api.kite.trade/margins/basket?consider_positions=false"), HttpMethod.POST,
                new HttpEntity<>(json.writeValueAsString(body), h), String.class).getBody();
        JsonNode d = json.readTree(res).path("data");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("initial", d.path("initial").path("total").asDouble());
        out.put("final", d.path("final").path("total").asDouble());
        out.put("span", d.path("final").path("span").asDouble());
        out.put("exposure", d.path("final").path("exposure").asDouble());
        out.put("optionPremium", d.path("final").path("option_premium").asDouble());
        return out;
    }
}
