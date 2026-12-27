package com.stokr.etfmom;

import com.stokr.core.data.KiteHistoricalClient;
import com.stokr.core.model.Bar;
import com.stokr.rotation.RotationService;
import com.stokr.zerodha.ZerodhaSession;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Daily closes of the momentum universe from Kite (tokens from the NSE instruments list, cached), unit splits adjusted. */
@Component
@RequiredArgsConstructor
public class EtfData {

    /** First = the buy-and-hold benchmark. */
    public static final List<String> SYMBOLS = List.of("NIFTYBEES", "JUNIORBEES", "BANKBEES", "GOLDBEES", "MON100");
    public static final boolean[] EQUITY = {true, true, true, false, false};

    private final KiteHistoricalClient kite;
    private final ZerodhaSession zerodha;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).build();
    private final Map<String, String> tokens = new HashMap<>();

    public record Loaded(Map<String, TreeMap<LocalDate, Double>> series, List<String> splits) {
    }

    public synchronized Loaded closes(LocalDate from, LocalDate to) throws Exception {
        if (tokens.size() < SYMBOLS.size()) {
            String csv = instruments();
            for (String s : SYMBOLS) {
                String tok = RotationService.equityToken(csv, s);
                if (tok == null) throw new IllegalStateException(s + " not in Kite's NSE instruments");
                tokens.put(s, tok);
            }
        }
        Map<String, TreeMap<LocalDate, Double>> series = new LinkedHashMap<>();
        List<String> splits = new ArrayList<>();
        for (String s : SYMBOLS) {
            TreeMap<LocalDate, Double> m = new TreeMap<>();
            for (Bar b : kite.fetchToken(tokens.get(s), "day", from, to)) if (b.close() > 0) m.put(b.time().toLocalDate(), b.close());
            if (m.isEmpty()) throw new IllegalStateException(s + ": no daily closes from Kite");
            splits.addAll(EtfMomentumLab.adjustSplits(s, m));
            series.put(s, m);
        }
        return new Loaded(series, splits);
    }

    private String instruments() throws Exception {
        String t = zerodha.accessToken();
        if (t == null) throw new IllegalStateException("Zerodha is not connected");
        HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create("https://api.kite.trade/instruments/NSE"))
                .header("X-Kite-Version", "3").header("Authorization", "token " + zerodha.apiKey() + ":" + t)
                .timeout(Duration.ofSeconds(60)).GET().build(), HttpResponse.BodyHandlers.ofString());
        if (r.statusCode() != 200) throw new IllegalStateException("Kite NSE instruments HTTP " + r.statusCode());
        return r.body();
    }
}
