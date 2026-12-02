package com.stokr.core.data;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stokr.core.model.Bar;
import com.stokr.external.ZerodhaCandleService;
import com.stokr.external.ZerodhaTokenManager;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestTemplate;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Zerodha Kite historical candles. Requests are split into the windows Kite allows
 * (60 days of minute data, 2000 days of daily data per call) and paced under its 3 requests/second limit.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class KiteHistoricalClient {

    static final String BASE = "https://api.kite.trade";
    static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final DateTimeFormatter PARAM = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /** Index tokens (NSE indices; SENSEX is BSE) and the symbol each is stored under. */
    public static final Map<String, String> INDEX_TOKENS = Map.of(
            "NIFTY_50", "256265",
            "NIFTY_BANK", "260105",
            "INDIA_VIX", "264969",
            "SENSEX", "265");

    private final ZerodhaTokenManager tokens;
    private final ObjectMapper mapper = new ObjectMapper();
    private final RestTemplate http = new RestTemplate();

    @Value("${broker.zerodha.api-key:${ZERODHA_API_KEY:}}")
    private String apiKey;

    public boolean ready() {
        return apiKey != null && !apiKey.isBlank() && tokens.getCurrentAuth() != null;
    }

    public static String tokenFor(String symbol) {
        String t = INDEX_TOKENS.get(symbol);
        return t != null ? t : ZerodhaCandleService.instrumentToken(symbol);
    }

    /** Bars for [from, to] (dates inclusive) at "minute" or "day" resolution. */
    public List<Bar> fetch(String symbol, String timeframe, LocalDate from, LocalDate to) throws InterruptedException {
        String token = tokenFor(symbol);
        if (token == null) throw new IllegalArgumentException("No Kite instrument token for " + symbol);
        boolean minute = "minute".equals(timeframe);
        int window = minute ? 60 : 2000;
        List<Bar> out = new ArrayList<>();
        for (LocalDate start = from; !start.isAfter(to); start = start.plusDays(window)) {
            LocalDate end = start.plusDays(window - 1).isAfter(to) ? to : start.plusDays(window - 1);
            String url = BASE + "/instruments/historical/" + token + "/" + (minute ? "minute" : "day")
                    + "?from=" + start.atStartOfDay().format(PARAM).replace(" ", "%20")
                    + "&to=" + end.atTime(23, 59, 59).format(PARAM).replace(" ", "%20");
            out.addAll(parse(get(url)));
            Thread.sleep(350);
        }
        return out;
    }

    private String get(String url) {
        var auth = tokens.getCurrentAuth();
        if (auth == null) throw new IllegalStateException("Zerodha is not connected (no valid access token)");
        HttpHeaders h = new HttpHeaders();
        h.set("X-Kite-Version", "3");
        h.set("Authorization", "token " + apiKey + ":" + auth.getAccessToken());
        return http.exchange(java.net.URI.create(url), HttpMethod.GET, new HttpEntity<>(h), String.class).getBody();
    }

    /** Parses Kite's {"data":{"candles":[["2026-01-02T09:15:00+0530",o,h,l,c,v],...]}}. */
    List<Bar> parse(String json) {
        List<Bar> bars = new ArrayList<>();
        try {
            JsonNode candles = mapper.readTree(json).path("data").path("candles");
            for (JsonNode c : candles) {
                bars.add(new Bar(parseTime(c.get(0).asText()), c.get(1).asDouble(), c.get(2).asDouble(),
                        c.get(3).asDouble(), c.get(4).asDouble(), c.size() > 5 ? c.get(5).asLong() : 0));
            }
        } catch (Exception e) {
            throw new IllegalStateException("Unreadable Kite candle response: " + e.getMessage(), e);
        }
        return bars;
    }

    static LocalDateTime parseTime(String raw) {
        String s = raw.length() > 5 && (raw.charAt(raw.length() - 5) == '+' || raw.charAt(raw.length() - 5) == '-')
                ? raw.substring(0, raw.length() - 2) + ":" + raw.substring(raw.length() - 2) : raw;
        return OffsetDateTime.parse(s).atZoneSameInstant(IST).toLocalDateTime();
    }
}
