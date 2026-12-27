package com.stokr.etfmom;

import com.stokr.core.data.KiteHistoricalClient;
import com.stokr.core.model.Bar;
import com.stokr.marketdata.MarketCalendar;
import com.stokr.rotation.RotationService;
import com.stokr.zerodha.ZerodhaSession;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Lab only (no trading): monthly cross-asset ETF momentum ({@link EtfMomentumLab}) on Kite daily closes. Cached 6 hours. */
@RestController
@RequiredArgsConstructor
public class EtfMomentumController {

    /** First = the buy-and-hold benchmark. */
    static final List<String> SYMBOLS = List.of("NIFTYBEES", "JUNIORBEES", "BANKBEES", "GOLDBEES", "MON100");
    static final boolean[] EQUITY = {true, true, true, false, false};
    static final LocalDate SPLIT = LocalDate.of(2019, 1, 1);

    private final KiteHistoricalClient kite;
    private final ZerodhaSession zerodha;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).build();

    private volatile Map<String, Object> cache;
    private volatile long cacheAt;

    @GetMapping("/api/etfmom/lab")
    public synchronized Map<String, Object> lab(@RequestParam(defaultValue = "false") boolean refresh) throws Exception {
        if (!refresh && cache != null && System.currentTimeMillis() - cacheAt < 6 * 3600_000L) return cache;
        LocalDate today = LocalDate.now(MarketCalendar.IST);
        String csv = instruments();
        Map<String, TreeMap<LocalDate, Double>> series = new LinkedHashMap<>();
        Map<String, Object> dataInfo = new LinkedHashMap<>();
        List<String> splits = new ArrayList<>();
        for (String s : SYMBOLS) {
            String tok = RotationService.equityToken(csv, s);
            if (tok == null) throw new IllegalStateException(s + " not in Kite's NSE instruments");
            TreeMap<LocalDate, Double> m = new TreeMap<>();
            for (Bar b : kite.fetchToken(tok, "day", LocalDate.of(2005, 1, 1), today)) if (b.close() > 0) m.put(b.time().toLocalDate(), b.close());
            if (m.size() < 300) throw new IllegalStateException(s + ": only " + m.size() + " days of history");
            splits.addAll(EtfMomentumLab.adjustSplits(s, m));
            dataInfo.put(s, Map.of("from", m.firstKey().toString(), "to", m.lastKey().toString(), "days", m.size()));
            series.put(s, m);
        }
        EtfMomentumLab.Data data = EtfMomentumLab.align(SYMBOLS, series, EQUITY);
        int start = EtfMomentumLab.LOOKBACK[2] + 1;
        LocalDate first = data.dates().get(start), end = today.plusDays(1);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("data", dataInfo);
        out.put("splitsAdjusted", splits);
        out.put("periods", Map.of("design", first + " to " + SPLIT.minusDays(1), "check", SPLIT + " on (not used to choose anything)"));
        out.put("passRule", "in the check period, after charges and estimated tax: yearly return above 6.5% (liquid fund), max drawdown "
                + "<= 25%, return per unit of drawdown (Calmar) above NIFTY buy-and-hold, and at least 80% of NIFTY buy-and-hold's return");
        List<EtfMomentumLab.Params> runs = List.of(
                new EtfMomentumLab.Params("DUAL_TOP2", 2, "ABS", false, false),
                new EtfMomentumLab.Params("DUAL_TOP1", 1, "ABS", false, false),
                new EtfMomentumLab.Params("DUAL_TOP3", 3, "ABS", false, false),
                new EtfMomentumLab.Params("TOP2_TREND", 2, "SMA", false, false),
                new EtfMomentumLab.Params("EQUAL_WEIGHT", 0, "NONE", true, false),
                new EtfMomentumLab.Params("NIFTY_HOLD", 0, "NONE", false, true));
        Map<String, EtfMomentumLab.Result> res = new LinkedHashMap<>();
        for (EtfMomentumLab.Params p : runs) res.put(p.name(), EtfMomentumLab.run(data, p, start));
        Map<String, Object> hold = EtfMomentumLab.period(data, res.get("NIFTY_HOLD"), SPLIT, end);
        Map<String, Object> rows = new LinkedHashMap<>();
        List<String> passed = new ArrayList<>();
        for (var e : res.entrySet()) {
            EtfMomentumLab.Result r = e.getValue();
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("design", EtfMomentumLab.period(data, r, first, SPLIT));
            Map<String, Object> check = EtfMomentumLab.period(data, r, SPLIT, end);
            row.put("check", check);
            boolean pass = !e.getKey().equals("NIFTY_HOLD") && passes(check, hold);
            row.put("pass", pass);
            if (pass) passed.add(e.getKey());
            row.put("trades", r.trades);
            row.put("charges", EtfMomentumLab.r2(r.charges));
            Map<String, Object> held = new LinkedHashMap<>();
            for (int j = 0; j < SYMBOLS.size(); j++) held.put(SYMBOLS.get(j), EtfMomentumLab.r2(100 * r.heldMonths[j] / Math.max(1, r.months)));
            held.put("ALL_CASH", EtfMomentumLab.r2(100 * r.heldMonths[SYMBOLS.size()] / Math.max(1, r.months)));
            row.put("monthsHeldPct", held);
            row.put("lastRebalances", r.rebalances.subList(Math.max(0, r.rebalances.size() - 13), r.rebalances.size()));
            rows.put(e.getKey(), row);
        }
        out.put("runs", rows);
        out.put("passed", passed);
        out.put("caveats", List.of("ETF prices only (dividends some ETFs paid are missing, which understates them)",
                "MON100 has traded above its NAV since 2022 because of overseas-investment limits",
                "tax rules of today applied to all years; no loss carry-forward",
                "fills at the close +/- 0.1%"));
        cache = out;
        cacheAt = System.currentTimeMillis();
        return out;
    }

    static boolean passes(Map<String, Object> c, Map<String, Object> hold) {
        if (!(c.get("cagrAfterTaxPct") instanceof Double g) || !(c.get("maxDrawdownPct") instanceof Double dd)
                || !(c.get("calmar") instanceof Double cal)) return false;
        double hg = hold.get("cagrAfterTaxPct") instanceof Double x ? x : Double.MAX_VALUE;
        double hc = hold.get("calmar") instanceof Double y ? y : Double.MAX_VALUE;
        return g > 6.5 && dd <= 25 && cal > hc && g >= 0.8 * hg;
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
