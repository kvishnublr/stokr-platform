package com.stokr.core.data;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stokr.core.model.Quote;
import com.stokr.zerodha.ZerodhaSession;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestTemplate;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Kite full quotes (best bid/ask, last price, volume, OI) for "NSE:SYMBOL" / "NFO:SYMBOL"
 * instruments, at most 500 per request. Throws on failure so the caller can tell
 * "no data" from "market moved".
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class KiteQuoteClient {

    private static final int BATCH = 500;

    private final ZerodhaSession zerodha;
    private final ObjectMapper mapper = new ObjectMapper();
    private final RestTemplate http = new RestTemplate();

    public record Raw(double bid, double ask, double ltp, long volume, long oi, double open, double high, double low,
                      long bidQty, long askQty) {
        public Raw(double bid, double ask, double ltp, long volume, long oi, double open, double high, double low) {
            this(bid, ask, ltp, volume, oi, open, high, low, 0, 0);
        }

        public Quote toQuote(LocalDateTime asOf) {
            return new Quote(bid, ask, ltp, false, asOf);
        }
    }

    public Map<String, Raw> quotes(Collection<String> instruments) {
        Map<String, Raw> out = new HashMap<>();
        List<String> all = new ArrayList<>(instruments);
        for (int i = 0; i < all.size(); i += BATCH) {
            List<String> batch = all.subList(i, Math.min(all.size(), i + BATCH));
            StringBuilder url = new StringBuilder(KiteHistoricalClient.BASE + "/quote?");
            for (String inst : batch) url.append("i=").append(URLEncoder.encode(inst, StandardCharsets.UTF_8)).append('&');
            out.putAll(parse(get(url.toString())));
        }
        return out;
    }

    /** The raw full-quote JSON per instrument (depth, timestamps, ...), for recorders that need more than {@link Raw}. */
    public Map<String, JsonNode> full(Collection<String> instruments) {
        Map<String, JsonNode> out = new HashMap<>();
        List<String> all = new ArrayList<>(instruments);
        for (int i = 0; i < all.size(); i += BATCH) {
            List<String> batch = all.subList(i, Math.min(all.size(), i + BATCH));
            StringBuilder url = new StringBuilder(KiteHistoricalClient.BASE + "/quote?");
            for (String inst : batch) url.append("i=").append(URLEncoder.encode(inst, StandardCharsets.UTF_8)).append('&');
            try {
                mapper.readTree(get(url.toString())).path("data").fields().forEachRemaining(e -> out.put(e.getKey(), e.getValue()));
            } catch (java.io.IOException e) {
                throw new IllegalStateException("Unreadable Kite quote response: " + e.getMessage(), e);
            }
        }
        return out;
    }

    private String get(String url) {
        String token = zerodha.accessToken();
        if (token == null) throw new IllegalStateException("Zerodha is not connected");
        HttpHeaders h = new HttpHeaders();
        h.set("X-Kite-Version", "3");
        h.set("Authorization", "token " + zerodha.apiKey() + ":" + token);
        // A java.net.URI is sent as-is; a String would be treated as a template and encoded again,
        // turning NFO%3A into NFO%253A so Kite silently returns no quotes.
        try {
            return http.exchange(java.net.URI.create(url), HttpMethod.GET, new HttpEntity<>(h), String.class).getBody();
        } catch (org.springframework.web.client.HttpClientErrorException e) {
            if (e.getStatusCode().value() == 403 && e.getResponseBodyAsString().contains("TokenException")) zerodha.tokenRejected(token);
            throw e;
        }
    }

    Map<String, Raw> parse(String json) {
        Map<String, Raw> out = new HashMap<>();
        try {
            JsonNode data = mapper.readTree(json).path("data");
            data.fields().forEachRemaining(e -> {
                JsonNode q = e.getValue();
                JsonNode buy = q.path("depth").path("buy");
                JsonNode sell = q.path("depth").path("sell");
                double bid = buy.isArray() && buy.size() > 0 ? buy.get(0).path("price").asDouble() : 0;
                double ask = sell.isArray() && sell.size() > 0 ? sell.get(0).path("price").asDouble() : 0;
                long bidQty = buy.isArray() && buy.size() > 0 ? buy.get(0).path("quantity").asLong() : 0;
                long askQty = sell.isArray() && sell.size() > 0 ? sell.get(0).path("quantity").asLong() : 0;
                JsonNode ohlc = q.path("ohlc");
                out.put(e.getKey(), new Raw(bid, ask, q.path("last_price").asDouble(), q.path("volume").asLong(),
                        q.path("oi").asLong(), ohlc.path("open").asDouble(), ohlc.path("high").asDouble(),
                        ohlc.path("low").asDouble(), bidQty, askQty));
            });
        } catch (Exception e) {
            throw new IllegalStateException("Unreadable Kite quote response: " + e.getMessage(), e);
        }
        return out;
    }
}
