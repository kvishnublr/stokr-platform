package com.stokr.regime;

import com.stokr.core.data.KiteHistoricalClient;
import com.stokr.core.model.Bar;
import com.stokr.marketdata.MarketCalendar;
import com.stokr.mispricing.OptionCosts;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Lab only (no trading): the {@link RegimeLab} allocator replayed from 2015 on Kite daily NIFTY and India VIX, with NSE
 * bhavcopy option closes where stored. Design period 2015-2021, check period 2022 on (never used to choose anything).
 * Cached for 6 hours.
 */
@RestController
@RequiredArgsConstructor
public class RegimeController {

    private final KiteHistoricalClient kite;
    private final JdbcTemplate jdbc;

    static final LocalDate FROM = LocalDate.of(2015, 1, 1), SPLIT = LocalDate.of(2022, 1, 1);

    private volatile Map<String, Object> cache;
    private volatile long cacheAt;

    @GetMapping("/api/regime/lab")
    public synchronized Map<String, Object> lab(@RequestParam(defaultValue = "false") boolean refresh) throws Exception {
        if (!refresh && cache != null && System.currentTimeMillis() - cacheAt < 6 * 3600_000L) return cache;
        LocalDate today = LocalDate.now(MarketCalendar.IST);
        List<RegimeLab.Day> days = days(today);
        LocalDate end = today.plusDays(1);
        OptionCosts k = OptionCosts.defaults();
        RegimeLab.Chain chain = new BhavChain(jdbc);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("data", Map.of("from", days.get(0).d().toString(), "to", days.get(days.size() - 1).d().toString(), "days", days.size(),
                "bhavcopy", coverage()));
        out.put("capital", RegimeLab.CAPITAL);
        out.put("periods", Map.of("design", FROM + " to " + SPLIT.minusDays(1), "check", SPLIT + " on (not used to choose anything)"));
        out.put("passRule", "in the check period: net > 0 after charges, yearly return with idle-cash interest above 6.5% (liquid fund), "
                + "max drawdown <= 15%, condor win rate >= 75%");

        List<RegimeLab.Params> runs = List.of(
                new RegimeLab.Params("MAIN", 1.2, 0.80, true, true, true, false),
                new RegimeLab.Params("CONDOR_ONLY", 1.2, 0.80, true, false, true, false),
                new RegimeLab.Params("NO_MANAGEMENT", 1.2, 0.80, true, true, false, false),
                new RegimeLab.Params("ALWAYS_SELL_CONTROL", 1.2, 0.80, false, false, true, false));
        Map<String, Object> rows = new LinkedHashMap<>();
        List<String> passed = new ArrayList<>();
        RegimeLab.Result main = null;
        for (RegimeLab.Params p : runs) {
            RegimeLab.Result r = RegimeLab.run(days, chain, p, k);
            if (main == null) main = r;
            Map<String, Object> row = new LinkedHashMap<>();
            Map<String, Object> design = RegimeLab.period(r, FROM, SPLIT), check = RegimeLab.period(r, SPLIT, end);
            row.put("design", design);
            row.put("check", check);
            boolean pass = passes(check);
            row.put("pass", pass);
            if (pass) passed.add(p.name());
            row.put("skips", r.skips);
            rows.put(p.name(), row);
        }
        out.put("runs", rows);

        // main version in detail
        Map<String, Object> detail = new LinkedHashMap<>();
        Map<String, Object> years = new LinkedHashMap<>();
        for (int y = FROM.getYear(); y <= today.getYear(); y++) years.put(String.valueOf(y), RegimeLab.period(main, LocalDate.of(y, 1, 1), LocalDate.of(y + 1, 1, 1)));
        detail.put("byYear", years);
        detail.put("covidCrash_Feb15_Apr30_2020", RegimeLab.period(main, LocalDate.of(2020, 2, 15), LocalDate.of(2020, 5, 1)));
        detail.put("electionResult_May27_Jun14_2024", RegimeLab.period(main, LocalDate.of(2024, 5, 27), LocalDate.of(2024, 6, 15)));
        detail.put("regimeDays", main.regimeDays);
        detail.put("legsPricedFromNse", main.realLegs);
        detail.put("legsPricedByModel", main.modelLegs);
        detail.put("modelCheck", calibration(main));
        List<RegimeLab.Trade> recent = main.trades.subList(Math.max(0, main.trades.size() - 60), main.trades.size());
        detail.put("recentTrades", recent);
        out.put("main", detail);

        // walk-forward: each month use the grid setting with the best previous 36 months
        out.put("walkForward", walkForward(days, chain, k, end));
        out.put("passed", passed);
        out.put("buyAndHold", Map.of("design", RegimeLab.hold(days, FROM, SPLIT), "check", RegimeLab.hold(days, SPLIT, end)));
        cache = out;
        cacheAt = System.currentTimeMillis();
        return out;
    }

    static boolean passes(Map<String, Object> c) {
        Object net = c.get("net"), cagr = c.get("cagrWithInterestPct"), dd = c.get("maxDrawdownPct"), win = c.get("condorWinRatePct");
        return net instanceof Double n && n > 0 && cagr instanceof Double g && g > 6.5 && dd instanceof Double d && d <= 15
                && win instanceof Double w && w >= 75;
    }

    Map<String, Object> walkForward(List<RegimeLab.Day> days, RegimeLab.Chain chain, OptionCosts k, LocalDate end) {
        Map<String, Map<YearMonth, Double>> grid = new LinkedHashMap<>();
        for (double kk : new double[]{1.0, 1.2, 1.5})
            for (double pp : new double[]{0.75, 0.80, 0.85}) {
                String name = "k" + kk + "_p" + pp;
                grid.put(name, RegimeLab.monthly(RegimeLab.run(days, chain, new RegimeLab.Params(name, kk, pp, true, true, true, true), k)));
            }
        List<YearMonth> months = new ArrayList<>(grid.values().iterator().next().keySet());
        Map<String, Integer> picks = new TreeMap<>();
        double[] sum = new double[2], worst = new double[2];
        int[] n = new int[2], up = new int[2];
        Map<String, Double> byYear = new TreeMap<>();
        for (int i = 36; i < months.size(); i++) {
            String best = null;
            double bestSum = Double.NEGATIVE_INFINITY;
            for (var e : grid.entrySet()) {
                double s = 0;
                for (int j = i - 36; j < i; j++) s += e.getValue().getOrDefault(months.get(j), 0.0);
                if (s > bestSum) {
                    bestSum = s;
                    best = e.getKey();
                }
            }
            double pnl = grid.get(best).getOrDefault(months.get(i), 0.0);
            int b = months.get(i).atDay(1).isBefore(SPLIT) ? 0 : 1;
            sum[b] += pnl;
            n[b]++;
            if (pnl > 0) up[b]++;
            worst[b] = Math.min(worst[b], pnl);
            picks.merge(best, 1, Integer::sum);
            byYear.merge(String.valueOf(months.get(i).getYear()), RegimeLab.r2(pnl), Double::sum);
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("note", "Fixed 2% of the starting Rs 5L risked per condor (no drawdown brakes) so months are comparable; "
                + "first 36 months only train it.");
        for (int b = 0; b < 2; b++) {
            Map<String, Object> x = new LinkedHashMap<>();
            x.put("months", n[b]);
            x.put("net", RegimeLab.r2(sum[b]));
            x.put("yearlyReturnPctOn5L", n[b] == 0 ? null : RegimeLab.r2(100 * sum[b] / RegimeLab.CAPITAL / (n[b] / 12.0)));
            x.put("positiveMonthsPct", n[b] == 0 ? null : RegimeLab.r2(100.0 * up[b] / n[b]));
            x.put("worstMonth", RegimeLab.r2(worst[b]));
            m.put(b == 0 ? "design" : "check", x);
        }
        m.put("byYear", byYear);
        m.put("picks", picks);
        Map<String, Object> each = new LinkedHashMap<>();
        grid.forEach((name, mm) -> {
            double d = 0, c = 0;
            for (var e : mm.entrySet()) if (e.getKey().atDay(1).isBefore(SPLIT)) d += e.getValue();
                else c += e.getValue();
            each.put(name, Map.of("design", RegimeLab.r2(d), "check", RegimeLab.r2(c)));
        });
        m.put("eachSetting", each);
        return m;
    }

    static Map<String, Object> calibration(RegimeLab.Result r) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int t = 0; t < 2; t++) {
            final int tt = t;
            double[] ratios = r.calib.stream().filter(x -> x[0] == tt && x[2] > 0.5).mapToDouble(x -> x[1] / x[2]).sorted().toArray();
            m.put(t == 1 ? "soldCalls_nseOverModel" : "soldPuts_nseOverModel", ratios.length == 0 ? null
                    : Map.of("n", ratios.length, "median", RegimeLab.r2(ratios[ratios.length / 2]),
                    "p25", RegimeLab.r2(ratios[ratios.length / 4]), "p75", RegimeLab.r2(ratios[3 * ratios.length / 4])));
        }
        m.put("note", "Model legs are priced at 85% (sold) / 115% (bought) of Black-Scholes at VIX; a median ratio well below 0.85 "
                + "would mean the model years look better than reality.");
        return m;
    }

    List<RegimeLab.Day> days(LocalDate today) throws Exception {
        List<Bar> n = kite.fetch("NIFTY_50", "day", FROM, today), v = kite.fetch("INDIA_VIX", "day", FROM, today);
        Map<LocalDate, Double> vix = new HashMap<>();
        for (Bar b : v) vix.put(b.time().toLocalDate(), b.close());
        List<RegimeLab.Day> out = new ArrayList<>();
        for (Bar b : n) {
            Double x = vix.get(b.time().toLocalDate());
            if (x == null || x <= 0 || b.close() <= 0) continue;
            out.add(new RegimeLab.Day(b.time().toLocalDate(), b.open(), b.high(), b.low(), b.close(), x));
        }
        if (out.size() < 300) throw new IllegalStateException("Not enough daily history from Kite (" + out.size() + " days)");
        return out;
    }

    Map<String, Object> coverage() {
        Map<String, Object> m = new LinkedHashMap<>(jdbc.queryForMap(
                "SELECT to_char(min(trade_date), 'YYYY-MM-DD') AS first, to_char(max(trade_date), 'YYYY-MM-DD') AS last, "
                        + "count(DISTINCT trade_date) AS days FROM fo_bhavcopy WHERE symbol = 'NIFTY'"));
        return m;
    }

    /** NSE bhavcopy closes, one query per trade date (expiries within 10 days), a small LRU of dates. */
    static final class BhavChain implements RegimeLab.Chain {
        private final JdbcTemplate jdbc;
        private final Map<LocalDate, TreeMap<LocalDate, Map<Long, Double>>> lru = new LinkedHashMap<>(128, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<LocalDate, TreeMap<LocalDate, Map<Long, Double>>> e) {
                return size() > 64;
            }
        };

        BhavChain(JdbcTemplate jdbc) {
            this.jdbc = jdbc;
        }

        private TreeMap<LocalDate, Map<Long, Double>> day(LocalDate d) {
            TreeMap<LocalDate, Map<Long, Double>> m = lru.get(d);
            if (m != null) return m;
            TreeMap<LocalDate, Map<Long, Double>> out = new TreeMap<>();
            jdbc.query("SELECT expiry, strike, option_type, close FROM fo_bhavcopy WHERE symbol = 'NIFTY' AND trade_date = ? "
                    + "AND expiry <= ? AND close > 0", rs -> {
                out.computeIfAbsent(rs.getDate(1).toLocalDate(), z -> new HashMap<>())
                        .put(key(rs.getDouble(2), rs.getString(3)), rs.getDouble(4));
            }, java.sql.Date.valueOf(d), java.sql.Date.valueOf(d.plusDays(10)));
            lru.put(d, out);
            return out;
        }

        static long key(double strike, String type) {
            return Math.round(strike * 10) * 2 + ("CE".equals(type) ? 1 : 0);
        }

        @Override
        public Double close(LocalDate d, LocalDate expiry, double strike, String type) {
            Map<Long, Double> m = day(d).get(expiry);
            return m == null ? null : m.get(key(strike, type));
        }

        @Override
        public LocalDate expiryAfter(LocalDate d, int minDays) {
            return day(d).ceilingKey(d.plusDays(minDays));
        }
    }
}
