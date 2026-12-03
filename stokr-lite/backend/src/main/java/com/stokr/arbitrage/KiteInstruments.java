package com.stokr.arbitrage;

import com.stokr.zerodha.ZerodhaSession;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Stock futures (symbol, expiry, lot size) from Kite's daily NFO instrument list, cached per day. */
@Slf4j
@Component
@RequiredArgsConstructor
public class KiteInstruments {

    static final Set<String> INDICES = Set.of("NIFTY", "BANKNIFTY", "FINNIFTY", "MIDCPNIFTY", "NIFTYNXT50");

    private final ZerodhaSession zerodha;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).build();
    private volatile LocalDate loadedOn;
    private volatile List<FuturesInstrument> futures = List.of();

    private volatile List<IndexDerivative> indexDerivatives = List.of();

    /** An index option or future from the NFO list (type CE, PE or FUT; strike 0 for futures). */
    public record IndexDerivative(String name, String tradingSymbol, LocalDate expiry, double strike, String type, int lotSize, long token) {}

    public synchronized List<FuturesInstrument> stockFutures(LocalDate today) throws Exception {
        load(today);
        return futures;
    }

    /** Options and futures of one index (e.g. NIFTY) expiring today or later. */
    public synchronized List<IndexDerivative> indexDerivatives(String index, LocalDate today) throws Exception {
        load(today);
        return indexDerivatives.stream().filter(d -> d.name().equals(index)).toList();
    }

    private void load(LocalDate today) throws Exception {
        if (today.equals(loadedOn) && !futures.isEmpty()) return;
        String token = zerodha.accessToken();
        if (token == null) throw new IllegalStateException("Zerodha is not connected");
        HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create("https://api.kite.trade/instruments/NFO"))
                .header("X-Kite-Version", "3").header("Authorization", "token " + zerodha.apiKey() + ":" + token)
                .timeout(Duration.ofSeconds(60)).GET().build(), HttpResponse.BodyHandlers.ofString());
        if (r.statusCode() != 200) throw new IllegalStateException("Kite instruments HTTP " + r.statusCode());
        futures = parse(r.body(), today);
        indexDerivatives = parseIndex(r.body(), today);
        loadedOn = today;
        log.info("NFO instruments: {} stock futures, {} index derivatives", futures.size(), indexDerivatives.size());
    }

    /** Index options and futures (NIFTY, BANKNIFTY, ...) expiring today or later. */
    static List<IndexDerivative> parseIndex(String csv, LocalDate today) {
        List<IndexDerivative> out = new ArrayList<>();
        String[] lines = csv.split("\n");
        if (lines.length == 0) return out;
        Map<String, Integer> col = new HashMap<>();
        String[] h = lines[0].trim().split(",");
        for (int i = 0; i < h.length; i++) col.put(h[i].trim(), i);
        for (int n = 1; n < lines.length; n++) {
            String[] f = lines[n].trim().split(",", -1);
            if (f.length < h.length) continue;
            String seg = f[col.get("segment")];
            if (!"NFO-OPT".equals(seg) && !"NFO-FUT".equals(seg)) continue;
            String name = f[col.get("name")].replace("\"", "");
            if (!INDICES.contains(name) || f[col.get("expiry")].isBlank()) continue;
            LocalDate expiry = LocalDate.parse(f[col.get("expiry")]);
            if (expiry.isBefore(today)) continue;
            String type = "NFO-FUT".equals(seg) ? "FUT" : f[col.get("instrument_type")];
            out.add(new IndexDerivative(name, f[col.get("tradingsymbol")], expiry, Double.parseDouble(f[col.get("strike")]),
                    type, Integer.parseInt(f[col.get("lot_size")]), Long.parseLong(f[col.get("instrument_token")])));
        }
        return out;
    }

    /** Stock futures (not indices) expiring today or later, from the instruments CSV. */
    static List<FuturesInstrument> parse(String csv, LocalDate today) {
        List<FuturesInstrument> out = new ArrayList<>();
        String[] lines = csv.split("\n");
        if (lines.length == 0) return out;
        Map<String, Integer> col = new HashMap<>();
        String[] h = lines[0].trim().split(",");
        for (int i = 0; i < h.length; i++) col.put(h[i].trim(), i);
        for (int n = 1; n < lines.length; n++) {
            String[] f = lines[n].trim().split(",", -1);
            if (f.length < h.length || !"NFO-FUT".equals(f[col.get("segment")])) continue;
            String name = f[col.get("name")].replace("\"", "");
            if (INDICES.contains(name) || f[col.get("expiry")].isBlank()) continue;
            LocalDate expiry = LocalDate.parse(f[col.get("expiry")]);
            if (expiry.isBefore(today)) continue;
            out.add(new FuturesInstrument(name, f[col.get("tradingsymbol")], expiry, Integer.parseInt(f[col.get("lot_size")])));
        }
        return out;
    }
}
